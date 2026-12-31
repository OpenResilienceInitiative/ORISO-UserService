package de.caritas.cob.userservice.api.service.session;

import static de.caritas.cob.userservice.api.model.AgencyEnquiryRevocationTask.WAITING_FOR_ROOM_DECISION;
import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.model.AgencyEnquiryRevocationTask;
import de.caritas.cob.userservice.api.model.AgencyEnquiryRoomDecision;
import de.caritas.cob.userservice.api.model.AgencyEnquiryRoomDecision.Outcome;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.AgencyEnquiryRevocationTaskRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository.PublicationRevocationCandidate;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionRoomGateway;
import de.caritas.cob.userservice.api.service.agency.AgencyMatrixCredentialClient;
import de.caritas.cob.userservice.api.service.session.AgencySilentMembershipService.InitialRoomContact;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** Reconciles open-enquiry room access with the persisted agency assignment. */
@Service
@RequiredArgsConstructor
@Slf4j
public class AgencyEnquiryRevocations {

  static final Duration RETRY_DELAY = Duration.ofMinutes(1);

  /**
   * #1850: how long the request that created a direct room may still be joining the department,
   * counted from the room save. The in-request fan-out starts no join after {@link
   * AgencyPreAssignmentRoomService#DEPARTMENT_IN_REQUEST_BUDGET} (10 s); the join in flight is a
   * few Matrix calls with connect and read timeouts (3 s + 10 s each) and one counsellor save, so
   * it is over within a few minutes even when every call runs into its timeout. Later joins come
   * from the background backfill, which checks the roster under the counsellor's lock for each
   * join.
   */
  static final Duration REQUEST_FAN_OUT_BOUND = Duration.ofMinutes(15);

  static final int BATCH_SIZE = 8;
  private static final Duration BATCH_BUDGET = Duration.ofSeconds(30);
  private static final Duration RECOVERY_BUDGET = Duration.ofSeconds(15);
  private static final Duration FAN_OUT_CHECK_BUDGET = Duration.ofSeconds(10);

  private final AgencyEnquiryRevocationTaskRepository tasks;
  private final ConsultantAgencyRepository assignments;
  private final ConsultantRepository consultants;
  private final SessionRepository sessions;
  private final AgencyEnquiryRoomRetirements retiredRooms;
  private final AgencyEnquiryRoomDecisions roomDecisions;
  private final SessionOwnershipService ownership;
  private final AgencyMatrixCredentialClient agencyCredentials;
  private final SessionRoomGateway rooms;
  private final PlatformTransactionManager transactionManager;
  private final Clock clock;

  /** The pending Matrix work commits or rolls back with the database detach. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void stage(ConsultantAgency removed) {
    var consultant = removed.getConsultant();
    if (consultant == null || isBlank(consultant.getMatrixUserId())) {
      return;
    }

    // Record the departure before the session query can wait on an accepting transaction.
    Long departureOrder = removed.getTenantId() == null ? null : roomDecisions.nextEvent();
    var recorded =
        tasks.pendingRoomBindings(removed.getId()).stream()
            .map(binding -> new RoomBinding(binding.getSessionId(), binding.getRoomId()))
            .collect(Collectors.toCollection(HashSet::new));
    var pending = new ArrayList<AgencyEnquiryRevocationTask>();
    for (var binding :
        sessions.lockOpenEnquiryBindings(
            removed.getAgencyId(), AgencyOpenEnquiryMembership.OPEN_STATUSES)) {
      if (recorded.add(new RoomBinding(binding.getSessionId(), binding.getRoomId()))) {
        pending.add(taskFor(removed, binding.getSessionId(), binding.getRoomId(), null));
      }
    }
    // FE#2710: a direct case is owned from creation but holds the department as silent members.
    // A departing counsellor leaves those rooms like an open enquiry's; the retry below lets them
    // leave with their own token, since an owned room has no agency operator.
    for (var binding :
        sessions.findDirectCaseRoomBindings(
            removed.getAgencyId(),
            consultant.getId(),
            AgencyOpenEnquiryMembership.DIRECT_CASE_STATUSES)) {
      if (recorded.add(new RoomBinding(binding.getSessionId(), binding.getRoomId()))) {
        pending.add(taskFor(removed, binding.getSessionId(), binding.getRoomId(), null));
      }
    }
    if (departureOrder != null) {
      for (var decision : roomDecisions.affectedBy(removed, departureOrder)) {
        if (recorded.add(new RoomBinding(decision.getSessionId(), decision.getRoomId()))) {
          pending.add(taskFor(removed, decision.getSessionId(), decision.getRoomId(), decision));
        }
      }
    }
    if (!pending.isEmpty()) {
      tasks.saveAll(pending);
    }
  }

  /** The publication transaction holds the roster locks for all of these contacts. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void stageDuringPublication(Session session, List<InitialRoomContact> contacts) {
    if (contacts.isEmpty()) {
      return;
    }
    stageRevocations(session, contacts, revocationCandidates(session, contacts));
  }

  /** Relation id per contact who has left the session's agency, by consultant id. */
  private Map<String, Long> revocationCandidates(
      Session session, List<InitialRoomContact> contacts) {
    var consultantIds =
        contacts.stream().map(InitialRoomContact::consultantId).collect(Collectors.toSet());
    return assignments
        .findPublicationRevocationCandidates(
            session.getAgencyId(), consultantIds, session.getId(), session.getMatrixRoomId())
        .stream()
        .collect(
            Collectors.toMap(
                PublicationRevocationCandidate::getConsultantId,
                PublicationRevocationCandidate::getRelationId,
                (first, ignored) -> first,
                HashMap::new));
  }

  private void stageRevocations(
      Session session, List<InitialRoomContact> contacts, Map<String, Long> removals) {
    var pending = new ArrayList<AgencyEnquiryRevocationTask>();
    for (var contact : contacts) {
      // At most one correction per current binding. Keep the first exact Matrix identity.
      var relationId = removals.remove(contact.consultantId());
      if (relationId != null) {
        pending.add(
            buildTask(
                relationId,
                session.getAgencyId(),
                session.getId(),
                session.getMatrixRoomId(),
                contact.consultantId(),
                contact.matrixUserId(),
                null,
                LocalDateTime.now(clock)));
      }
    }
    if (!pending.isEmpty()) {
      tasks.saveAll(pending);
    }
  }

  /**
   * FE#2710: a direct room has no publication transaction, so its fan-out is reconciled here, once
   * the room id is committed. Taking the roster locks of the contacts orders this after any
   * concurrent departure: a counsellor removed while the fan-out joined them gets a revocation
   * task, and a departure that commits later finds the committed room itself ({@link #stage}).
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void stageAfterDirectRoomFanOut(Session session, List<InitialRoomContact> contacts) {
    if (contacts.isEmpty()) {
      return;
    }
    reconcileDirectRoomFanOut(session, contacts);
  }

  /**
   * #1850: makes the roster check of a direct room's department fan-out due, to be saved with the
   * room id. Until the check has run, {@link #retryDue} repeats it from the room's members. The
   * request's own fan-out is pending with it: until the request's check has passed, or {@link
   * #REQUEST_FAN_OUT_BOUND} is over, the sweep cannot know that its roster holds every join of the
   * request, so it stages what it sees but never completes the check.
   */
  public void markDirectRoomFanOutUnreconciled(Session session) {
    var now = LocalDateTime.now(clock);
    session.setDepartmentFanOutReconcileDueAt(now.plus(RETRY_DELAY));
    session.setDepartmentFanOutRequestPendingUntil(now.plus(REQUEST_FAN_OUT_BOUND));
    session.setDepartmentFanOutGeneration(session.getDepartmentFanOutGeneration() + 1);
  }

  /**
   * #1850: the request that created the room contacted no counsellor, so none of its joins can
   * still arrive and the sweep need not wait for it. Runs after a surrounding commit, in a
   * transaction of its own. Best effort: on failure the pending window simply runs out.
   */
  public void endDirectRoomFanOutRequest(Session session) {
    try {
      inNewTransaction(
          () -> sessions.endDirectRoomFanOutRequest(session.getId(), session.getMatrixRoomId()));
      session.setDepartmentFanOutRequestPendingUntil(null);
    } catch (RuntimeException failure) {
      log.warn(
          "Could not end the department fan-out of session {} ({})",
          session.getId(),
          failure.getClass().getSimpleName());
    }
  }

  /**
   * #1850: the in-request roster check failed. Makes the check due again soon, in a transaction of
   * its own (this runs after a surrounding commit). The check does not depend on this write: the
   * request's fan-out stays pending, so the sweep cannot complete the check from a roster read
   * before the request's joins were over. Best effort: a failure here never costs the advice seeker
   * their room.
   */
  public void restoreDirectRoomFanOutCheck(Session session) {
    var dueAt = LocalDateTime.now(clock).plus(RETRY_DELAY);
    try {
      inNewTransaction(
          () ->
              sessions.restoreDirectRoomFanOutReconcile(
                  session.getId(), session.getMatrixRoomId(), dueAt));
      session.setDepartmentFanOutReconcileDueAt(dueAt);
    } catch (RuntimeException failure) {
      log.error(
          "Could not make the department fan-out check of session {} due again ({})",
          session.getId(),
          failure.getClass().getSimpleName());
    }
  }

  /**
   * Stages a revocation for every contact who has left the agency and marks the room's fan-out
   * checked, in one transaction: either both commit or the check stays due.
   */
  private void reconcileDirectRoomFanOut(Session session, List<InitialRoomContact> contacts) {
    lockContacts(contacts);
    stageDuringPublication(session, contacts);
    sessions.markDirectRoomFanOutReconciled(
        session.getId(), session.getMatrixRoomId(), session.getAgencyId());
  }

  /**
   * The sweep's form of {@link #reconcileDirectRoomFanOut}: its contacts come from Matrix ids, and
   * consultant.matrix_user_id is not unique (FE#2209 round 10). A Matrix account stays only when a
   * record holding it has a confirmed active relation to the agency or it is the account of the
   * case owner read under the session lock; every other contact who has left the agency loses the
   * room. A record that merely shares the account, without a relation to the agency, keeps nothing.
   */
  private void reconcileSweptDirectRoomFanOut(
      Session session, List<InitialRoomContact> contacts, LocalDateTime rosterReadAt) {
    lockContacts(contacts);
    var kept = new HashSet<String>();
    // The members were read outside this transaction, and so was the session: the owner is read
    // under the session row lock, taken after the roster locks as a departure and a task do.
    lockedOwnerMatrixUserId(session.getId()).ifPresent(kept::add);
    var removals = revocationCandidates(session, contacts);
    contacts.stream()
        .map(InitialRoomContact::matrixUserId)
        .filter(Objects::nonNull)
        .distinct()
        .filter(
            matrixUserId ->
                assignments.existsByConsultantMatrixUserIdAndAgencyIdAndDeleteDateIsNull(
                    matrixUserId, session.getAgencyId()))
        .forEach(kept::add);
    var departed =
        contacts.stream().filter(contact -> !kept.contains(contact.matrixUserId())).toList();
    if (!departed.isEmpty()) {
      stageRevocations(session, departed, removals);
    }
    if (requestFanOutMayFollow(session, rosterReadAt)) {
      // The request that created the room may join counsellors after this roster was read: the
      // check stays due until a roster read after its fan-out (#1850 review).
      sessions.deferDirectRoomFanOutReconcile(
          session.getId(), LocalDateTime.now(clock).plus(RETRY_DELAY));
      return;
    }
    // The session, its check included, was read before the members: a check written since then,
    // by another sweep or by the request, stays as it is (#1850 review).
    sessions.completeSweptDirectRoomFanOutCheck(
        session.getId(),
        session.getMatrixRoomId(),
        session.getAgencyId(),
        session.getDepartmentFanOutGeneration());
  }

  private static boolean requestFanOutMayFollow(Session session, LocalDateTime rosterReadAt) {
    var pendingUntil = session.getDepartmentFanOutRequestPendingUntil();
    return pendingUntil != null && rosterReadAt.isBefore(pendingUntil);
  }

  private Optional<String> lockedOwnerMatrixUserId(Long sessionId) {
    return sessions
        .lockAndFindConsultantIdOf(sessionId)
        .flatMap(consultants::findById)
        .map(Consultant::getMatrixUserId)
        .filter(matrixUserId -> !isBlank(matrixUserId));
  }

  private void lockContacts(List<InitialRoomContact> contacts) {
    contacts.stream()
        .map(InitialRoomContact::consultantId)
        .distinct()
        .sorted()
        .forEach(consultants::lockConsultant);
  }

  private record RoomBinding(Long sessionId, String roomId) {}

  private AgencyEnquiryRevocationTask taskFor(
      ConsultantAgency removed, Long sessionId, String roomId, AgencyEnquiryRoomDecision decision) {
    var retryAt =
        decision != null && decision.getOutcome() == Outcome.PENDING
            ? WAITING_FOR_ROOM_DECISION
            : LocalDateTime.now(clock);
    return buildTask(
        removed.getId(),
        removed.getAgencyId(),
        sessionId,
        roomId,
        removed.getConsultant().getId(),
        removed.getConsultant().getMatrixUserId(),
        decision == null ? null : decision.getId(),
        retryAt);
  }

  private AgencyEnquiryRevocationTask buildTask(
      Long relationId,
      Long agencyId,
      Long sessionId,
      String roomId,
      String consultantId,
      String memberId,
      Long roomDecisionId,
      LocalDateTime retryAt) {
    return AgencyEnquiryRevocationTask.builder()
        .consultantAgencyId(relationId)
        .consultantId(consultantId)
        .agencyId(agencyId)
        .sessionId(sessionId)
        .roomId(roomId)
        .memberId(memberId)
        .roomDecisionId(roomDecisionId)
        .retryAt(retryAt)
        .build();
  }

  public void retryDue() {
    // First, so the revocations this stages are carried out by the same sweep. Guarded, so a
    // failure here never stops the revocation tasks below.
    try {
      reconcileDueDirectRoomFanOuts();
    } catch (RuntimeException failure) {
      log.warn(
          "Could not check due direct-room department fan-outs ({})",
          failure.getClass().getSimpleName());
    }
    long startedAt = System.nanoTime();
    Map<Long, Optional<String>> agencyTokens = new HashMap<>();
    for (var id : tasks.dueIds(LocalDateTime.now(clock), PageRequest.of(0, BATCH_SIZE))) {
      if (System.nanoTime() - startedAt >= BATCH_BUDGET.toNanos()) {
        break;
      }
      attemptSafely(id, agencyTokens);
    }
    // Keep a separate budget so ordinary departure retries cannot starve recovery.
    long recoveryStartedAt = System.nanoTime();
    for (var preparation : roomDecisions.expiredPreparations(BATCH_SIZE)) {
      if (System.nanoTime() - recoveryStartedAt >= RECOVERY_BUDGET.toNanos()) {
        break;
      }
      try {
        ownership.recoverExpiredRoomPreparation(preparation);
      } catch (RuntimeException failure) {
        log.warn(
            "Failed to recover enquiry room preparation {} ({})",
            preparation.getId(),
            failure.getClass().getSimpleName());
      }
    }
    try {
      roomDecisions.purgeErasedBatch(BATCH_SIZE);
    } catch (RuntimeException failure) {
      log.warn(
          "Could not purge erased enquiry room decisions ({})", failure.getClass().getSimpleName());
    }
  }

  /**
   * #1850: a direct room whose in-request roster check failed has no revocation task, and the
   * fan-out contacts are gone. The check is repeated from who is in the room now: every member who
   * has left the agency since gets a revocation task, the same rule a departure applies to the
   * agency's direct rooms ({@link #stage}). Its own, short budget, so a slow Matrix cannot starve
   * the tasks or outlast the sweep's lease.
   */
  private void reconcileDueDirectRoomFanOuts() {
    long startedAt = System.nanoTime();
    for (var sessionId :
        sessions.findDirectRoomFanOutsDue(
            LocalDateTime.now(clock), PageRequest.of(0, BATCH_SIZE))) {
      if (System.nanoTime() - startedAt >= FAN_OUT_CHECK_BUDGET.toNanos()) {
        break;
      }
      try {
        retryDirectRoomFanOut(sessionId);
      } catch (RuntimeException failure) {
        log.warn(
            "Failed to check the department fan-out of direct-session room of session {} ({})",
            sessionId,
            failure.getClass().getSimpleName());
        deferDirectRoomFanOut(sessionId);
      }
    }
  }

  private void retryDirectRoomFanOut(Long sessionId) {
    var session = sessions.findById(sessionId).orElse(null);
    if (session == null || isBlank(session.getMatrixRoomId())) {
      return;
    }
    // Taken before the members are read: only joins before this instant can be in the roster.
    var rosterReadAt = LocalDateTime.now(clock);
    List<InitialRoomContact> contacts = List.of();
    if (session.getAgencyId() != null) {
      // Read Matrix outside the transaction, as the operator token above.
      var members = rooms.findActiveMembers(session.getMatrixRoomId()).orElse(null);
      if (members == null) {
        log.warn(
            "Could not read the members of the direct-session room of session {}; checking later",
            sessionId);
        deferDirectRoomFanOut(sessionId);
        return;
      }
      contacts = members.isEmpty() ? List.of() : contactsAmong(members);
    }
    var checked = contacts;
    inNewTransaction(() -> reconcileSweptDirectRoomFanOut(session, checked, rosterReadAt));
  }

  private List<InitialRoomContact> contactsAmong(java.util.Set<String> members) {
    return consultants.findByMatrixUserIdIn(members).stream()
        .filter(consultant -> members.contains(consultant.getMatrixUserId()))
        .map(consultant -> new InitialRoomContact(consultant.getId(), consultant.getMatrixUserId()))
        .toList();
  }

  private void deferDirectRoomFanOut(Long sessionId) {
    try {
      inNewTransaction(
          () ->
              sessions.deferDirectRoomFanOutReconcile(
                  sessionId, LocalDateTime.now(clock).plus(RETRY_DELAY)));
    } catch (RuntimeException failure) {
      log.warn(
          "Could not defer the department fan-out check of session {} ({})",
          sessionId,
          failure.getClass().getSimpleName());
    }
  }

  private void inNewTransaction(Runnable work) {
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.executeWithoutResult(status -> work.run());
  }

  private void attemptSafely(Long taskId, Map<Long, Optional<String>> agencyTokens) {
    try {
      var snapshot = tasks.findById(taskId).orElse(null);
      if (snapshot == null) {
        return;
      }
      // Resolve the agency operator outside both critical sections.
      var token =
          agencyTokens
              .computeIfAbsent(
                  snapshot.getAgencyId(), agencyId -> Optional.ofNullable(agencyToken(agencyId)))
              .orElse(null);
      var transaction = new TransactionTemplate(transactionManager);
      transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
      transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
      transaction.executeWithoutResult(status -> attemptLocked(snapshot, token));
    } catch (RuntimeException failure) {
      log.warn(
          "Failed to reconcile open-enquiry access revocation task {} ({})",
          taskId,
          failure.getClass().getSimpleName());
    }
  }

  private void attemptLocked(AgencyEnquiryRevocationTask snapshot, String token) {
    // Roster changes take this lock too. A re-grant either precedes this decision or waits for the
    // kick to finish, then its normal post-commit membership sync runs.
    lockHoldersOfMatrixAccount(snapshot);
    var task = tasks.findByIdForUpdate(snapshot.getId()).orElse(null);
    if (task == null || task.getRetryAt().isAfter(LocalDateTime.now(clock))) {
      return;
    }
    if (assignments.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(
        task.getConsultantId(), task.getAgencyId())) {
      tasks.delete(task);
      return;
    }
    // #1850: consultant.matrix_user_id is not unique (FE#2209 round 10). Staging may keep a shared
    // account once, but each task runs alone: decide here whether any record still holds it.
    if (!isBlank(task.getMemberId())
        && assignments.existsByConsultantMatrixUserIdAndAgencyIdAndDeleteDateIsNull(
            task.getMemberId(), task.getAgencyId())) {
      log.info(
          "Revocation task {} is obsolete: another record holding its Matrix account is still"
              + " assigned to agency {}",
          task.getId(),
          task.getAgencyId());
      tasks.delete(task);
      return;
    }
    // The original room may have been accepted while a kick was pending. An accepted room keeps
    // silent members but drops the agency operator. Never remove the case owner in that room.
    var session = sessions.findByIdForUpdate(task.getSessionId()).orElse(null);
    if (session == null || !Objects.equals(task.getAgencyId(), session.getAgencyId())) {
      retryUnlessConfirmedOut(task);
      return;
    }
    if (isCurrentOwner(task, session)) {
      tasks.delete(task);
      return;
    }

    boolean sameRoom = Objects.equals(task.getRoomId(), session.getMatrixRoomId());
    if (task.getRoomDecisionId() != null && !decisionAllowsRevocation(task, session, sameRoom)) {
      return;
    }
    if (!sameRoom && !retiredRooms.provesRetirement(task, session)) {
      retryUnlessConfirmedOut(task);
      return;
    }

    var open =
        sameRoom && AgencyOpenEnquiryMembership.isOpenToDepartment(session, task.getAgencyId());
    if (matrixConfirmedOut(task, token, open)) {
      tasks.delete(task);
    } else {
      defer(task);
    }
  }

  /**
   * Locks every record holding the task's Matrix account, in the same id order as {@link
   * #lockContacts}, so that no re-grant of any of them can commit between the check and the kick.
   */
  private void lockHoldersOfMatrixAccount(AgencyEnquiryRevocationTask snapshot) {
    var holders = new TreeSet<String>();
    holders.add(snapshot.getConsultantId());
    if (!isBlank(snapshot.getMemberId())) {
      consultants.findByMatrixUserId(snapshot.getMemberId()).stream()
          .map(Consultant::getId)
          .forEach(holders::add);
    }
    holders.forEach(consultants::lockConsultant);
  }

  /** The owner is kept by record and by Matrix account: a shared account is the owner's too. */
  private boolean isCurrentOwner(AgencyEnquiryRevocationTask task, Session session) {
    var owner = session.getConsultant();
    if (owner == null) {
      return false;
    }
    if (task.getConsultantId().equals(owner.getId())) {
      return true;
    }
    if (!isBlank(task.getMemberId()) && task.getMemberId().equals(owner.getMatrixUserId())) {
      log.info(
          "Revocation task {} is obsolete: its Matrix account is the case owner's in session {}",
          task.getId(),
          task.getSessionId());
      return true;
    }
    return false;
  }

  private boolean decisionAllowsRevocation(
      AgencyEnquiryRevocationTask task, Session current, boolean sameRoom) {
    var decision = roomDecisions.forTask(task, current).orElse(null);
    if (decision == null) {
      retryUnlessConfirmedOut(task);
      return false;
    }
    return switch (decision.getOutcome()) {
      case REOPENED -> true;
      case REPLACED -> {
        if (sameRoom) {
          retryUnlessConfirmedOut(task);
        }
        yield !sameRoom;
      }
      case REUSED -> {
        tasks.delete(task);
        yield false;
      }
      case PENDING -> {
        if (decision.matches(current)) {
          defer(task);
        } else {
          retryUnlessConfirmedOut(task);
        }
        yield false;
      }
    };
  }

  private void retryUnlessConfirmedOut(AgencyEnquiryRevocationTask task) {
    try {
      if (rooms.isConfirmedOutOfRoom(task.getRoomId(), task.getMemberId())) {
        tasks.delete(task);
        return;
      }
    } catch (RuntimeException failure) {
      log.warn("Could not verify absence for enquiry revocation task {}", task.getId());
    }
    defer(task);
  }

  private void defer(AgencyEnquiryRevocationTask task) {
    task.retryAt(LocalDateTime.now(clock).plus(RETRY_DELAY));
    log.warn("Open-enquiry access revocation task {} remains due", task.getId());
  }

  private boolean matrixConfirmedOut(AgencyEnquiryRevocationTask task, String token, boolean open) {
    try {
      if (open
          && !isBlank(token)
          && rooms.removeUserFromRoom(task.getRoomId(), task.getMemberId(), token)) {
        return true;
      }
      if (rooms.isConfirmedOutOfRoom(task.getRoomId(), task.getMemberId())) {
        return true;
      }
      if (open) {
        return false;
      }
      var memberToken = rooms.loginAsUser(task.getMemberId());
      if (!isBlank(memberToken)) {
        rooms.leaveRoom(task.getRoomId(), memberToken);
      }
      return rooms.isConfirmedOutOfRoom(task.getRoomId(), task.getMemberId());
    } catch (RuntimeException failure) {
      log.warn(
          "Matrix could not confirm revocation task {} ({})",
          task.getId(),
          failure.getClass().getSimpleName());
      return false;
    }
  }

  private String agencyToken(Long agencyId) {
    try {
      return agencyCredentials
          .fetchMatrixCredentials(agencyId)
          .filter(credentials -> !isBlank(credentials.getMatrixUserId()))
          .map(credentials -> rooms.loginAsUser(credentials.getMatrixUserId()))
          .orElse(null);
    } catch (RuntimeException failure) {
      log.warn(
          "Could not resolve a Matrix operator for enquiry revocation ({})",
          failure.getClass().getSimpleName());
      return null;
    }
  }
}
