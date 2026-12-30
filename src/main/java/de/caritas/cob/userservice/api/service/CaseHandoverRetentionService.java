package de.caritas.cob.userservice.api.service;

import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Status;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.CaseHandoverMatrixRepairTaskRepository;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingKey;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes finished case handover records once they are older than the retention period (#1115). The
 * period is {@code deletion.caseHandover.retention} in the "Löschen" card (ADR-049 D7), 12 months
 * after creation by default. The explanation can carry details of the counselling case.
 *
 * <p>A record that still drives a workflow stays: a pending decision, a granted co-access (the
 * expiry sweep finishes it), a takeover its previous owner can still reclaim, and every record of a
 * counsellor whose Matrix repair task is still queued. Lookups that read the latest record of a
 * case and counsellor, or the latest takeover of a case, must never see an older record become
 * current, so the latest one stays as long as an older one of the same kind stays.
 *
 * <p>A client retry whose original record is gone is handled as a new command: the stored ownership
 * revision check refuses it once the case changed hands.
 */
@Slf4j
@Service
public class CaseHandoverRetentionService {

  private static final Set<Status> FINISHED =
      Set.of(
          Status.RECIPIENT_DECLINED,
          Status.DENIED,
          Status.CLIENT_CONSENT_DECLINED,
          Status.EXPIRED,
          Status.RECLAIMED,
          Status.WITHDRAWN);

  /** What the case lookup asks for; a granted takeover can be finished as well. */
  private static final Set<Status> DELETABLE =
      Stream.concat(FINISHED.stream(), Stream.of(Status.GRANTED))
          .collect(Collectors.toUnmodifiableSet());

  /** Repository order of "latest": created last, then highest id. */
  private static final Comparator<CaseHandoverRequest> CREATION_ORDER =
      Comparator.comparing(
              CaseHandoverRequest::getCreatedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
          .thenComparing(CaseHandoverRequest::getId);

  private final CaseHandoverRequestRepository requests;
  private final CaseHandoverMatrixRepairTaskRepository repairTasks;
  private final Clock clock;
  private final TransactionTemplate transactions;

  private final DeletionSettingsService deletionSettings;

  public CaseHandoverRetentionService(
      @NonNull CaseHandoverRequestRepository requests,
      @NonNull CaseHandoverMatrixRepairTaskRepository repairTasks,
      @NonNull DeletionSettingsService deletionSettings,
      @NonNull Clock clock,
      @NonNull PlatformTransactionManager transactionManager) {
    this.requests = requests;
    this.repairTasks = repairTasks;
    this.deletionSettings = deletionSettings;
    this.clock = clock;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  /** Does nothing while the setting is off. Returns the number of deleted records. */
  public int purgeExpired() {
    var retention = deletionSettings.periodOf(DeletionSettingKey.CASE_HANDOVER_RETENTION);
    if (retention.isEmpty()) {
      return 0;
    }
    LocalDateTime cutoff = LocalDateTime.now(clock).minus(retention.get());
    int deleted = 0;
    for (Long sessionId : requests.findSessionIdsWithRequestsCreatedBefore(cutoff, DELETABLE)) {
      Integer count = transactions.execute(status -> purgeSession(sessionId, cutoff));
      deleted += count == null ? 0 : count;
    }
    // Aggregate count only: the record content is what this job removes.
    if (deleted > 0) {
      log.info(
          "Case handover retention deleted {} records older than {}", deleted, retention.get());
    }
    return deleted;
  }

  private int purgeSession(Long sessionId, LocalDateTime cutoff) {
    List<CaseHandoverRequest> rows = requests.findBySessionIdForUpdate(sessionId);
    Set<String> repairPending =
        new HashSet<>(repairTasks.findRequesterConsultantIdsBySessionId(sessionId));
    Set<CaseHandoverRequest> kept =
        rows.stream()
            .filter(
                row ->
                    row.getCreatedAt() == null
                        || !row.getCreatedAt().isBefore(cutoff)
                        || !isFinished(row)
                        || repairPending.contains(requesterId(row)))
            .collect(Collectors.toCollection(HashSet::new));

    Collection<List<CaseHandoverRequest>> byCounsellor =
        rows.stream().collect(Collectors.groupingBy(this::requesterId)).values();
    List<CaseHandoverRequest> grantedTakeovers =
        rows.stream().filter(this::isGrantedTakeover).toList();
    boolean changed;
    do {
      changed = keepLatestWhileOlderStays(grantedTakeovers, kept);
      for (List<CaseHandoverRequest> group : byCounsellor) {
        changed |= keepLatestWhileOlderStays(group, kept);
      }
    } while (changed);

    List<Long> ids =
        rows.stream().filter(row -> !kept.contains(row)).map(CaseHandoverRequest::getId).toList();
    if (!ids.isEmpty()) {
      requests.deleteAllByIdInBatch(ids);
    }
    return ids.size();
  }

  /** Returns true when it had to keep the latest record of the group. */
  private boolean keepLatestWhileOlderStays(
      List<CaseHandoverRequest> group, Set<CaseHandoverRequest> kept) {
    if (group.isEmpty()) {
      return false;
    }
    CaseHandoverRequest latest = group.stream().max(CREATION_ORDER).orElseThrow();
    return !kept.contains(latest) && group.stream().anyMatch(kept::contains) && kept.add(latest);
  }

  private boolean isFinished(CaseHandoverRequest row) {
    if (FINISHED.contains(row.getStatus())) {
      return true;
    }
    // A granted takeover ends once it can no longer be reclaimed (CaseHandoverService#reclaim).
    return row.getStatus() == Status.GRANTED
        && effectiveAccessType(row) == AccessType.TAKEOVER
        && (CaseHandoverService.PERMANENT_HANDOVER_REASONS.contains(
                CaseHandoverReasonCodes.canonical(row.getReasonCode()))
            // The previous counsellor's account is deleted, so nobody can reclaim it.
            || row.getDeletedPreviousConsultantId() != null
            || !isOwner(row.getSession(), requesterId(row)));
  }

  private boolean isGrantedTakeover(CaseHandoverRequest row) {
    return (row.getStatus() == Status.GRANTED
            || row.getStatus() == Status.GRANTED_PENDING_CLIENT_OPTOUT)
        && effectiveAccessType(row) == AccessType.TAKEOVER;
  }

  public static AccessType effectiveAccessType(CaseHandoverRequest row) {
    if (row.getAccessType() != null) {
      return row.getAccessType();
    }
    return CaseHandoverReasonCodes.ADVICE_REQUESTED.equals(
            CaseHandoverReasonCodes.canonical(row.getReasonCode()))
        ? AccessType.CO_ACCESS
        : AccessType.TAKEOVER;
  }

  private static boolean isOwner(Session session, String consultantId) {
    return session.getConsultant() != null
        && Objects.equals(session.getConsultant().getId(), consultantId);
  }

  private String requesterId(CaseHandoverRequest row) {
    return row.getRequesterConsultant() == null
        ? Objects.toString(row.getDeletedRequesterId(), "")
        : row.getRequesterConsultant().getId();
  }
}
