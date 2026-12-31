package de.caritas.cob.userservice.api.admin.service.consultant;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.INITIAL;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.IN_ARCHIVE;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.IN_PROGRESS;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW;

import com.google.common.collect.Lists;
import de.caritas.cob.userservice.api.AccountManager;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAdminResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantTopicDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateAdminConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.mapping.ConsultantTopicsByAgencyMapper;
import de.caritas.cob.userservice.api.admin.service.asker.GroupChatSystemAccounts;
import de.caritas.cob.userservice.api.admin.service.consultant.create.CreateConsultantSaga;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.ConsultantPreDeletionService;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.GroupsAtOtherCentres;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.CircleDecision;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.Outcome;
import de.caritas.cob.userservice.api.admin.service.consultant.update.ConsultantUpdateService;
import de.caritas.cob.userservice.api.exception.httpresponses.DistributedTransactionException;
import de.caritas.cob.userservice.api.exception.httpresponses.NoContentException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.api.service.deletionsettings.StaffCircleRule;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher.DeletedSession;
import de.caritas.cob.userservice.api.service.session.SessionOwnershipService;
import de.caritas.cob.userservice.api.service.teamdiscussion.TeamDiscussionRoomCleanupService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionAuditService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionLifecycleService;
import de.caritas.cob.userservice.topicservice.generated.web.model.TopicDTO;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Service class for admin operations on {@link Consultant} objects. */
@Service
@RequiredArgsConstructor
@Slf4j
public class ConsultantAdminService {

  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull de.caritas.cob.userservice.api.picture.ConsultantPictureStore pictureStore;
  private final @NonNull CreateConsultantSaga createConsultantSaga;
  private final @NonNull ConsultantUpdateService consultantUpdateService;
  private final @NonNull ConsultantPreDeletionService consultantPreDeletionService;

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess
      membersOnlyChatAccess;
  private final @NonNull de.caritas.cob.userservice.api.service.chat.MembersOnlyRevocation
      membersOnlyRevocation;
  private final @NonNull SessionOwnershipService sessionOwnershipService;
  private final @NonNull CaseHandoverRequestRepository caseHandoverRequestRepository;
  private final @NonNull SessionSupervisorRepository sessionSupervisorRepository;
  private final @NonNull de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure
      callIdentityErasure;
  private final @NonNull LifecycleEventPublisher lifecycleEventPublisher;

  private final @NonNull AuthenticatedUser authenticatedUser;

  private final @NonNull AccountManager accountManager;

  private final @NonNull DeletionLifecycleService deletionLifecycleService;
  private final @NonNull DeletionAuditService deletionAuditService;

  private final @NonNull StaffCircleService staffCircleService;
  private final @NonNull GroupsAtOtherCentres groupsAtOtherCentres;
  private final @NonNull TeamDiscussionRoomCleanupService roomCleanupService;

  private final @NonNull ConsultantTopicRepository consultantTopicRepository;
  private final @NonNull TopicService topicService;

  /**
   * Finds a {@link Consultant} by the given consultant id and throws a {@link NoContentException}
   * if no consultant for given id exists.
   *
   * @param consultantId the consultant id to search for
   * @return a generated {@link ConsultantResponseDTO}
   */
  public ConsultantAdminResponseDTO findConsultantById(String consultantId) {
    Consultant consultant =
        this.consultantRepository
            .findByIdAndDeleteDateIsNull(consultantId)
            .orElseThrow(
                () ->
                    new NoContentException(
                        String.format("Consultant with id %s not found", consultantId)));
    var response =
        ConsultantResponseDTOBuilder.getInstance(consultant)
            .includeAdminRemarks(canAccessAdminRemarks())
            .buildResponseDTO();
    enrichWithDisplayName(consultantId, response);
    enrichWithTopics(consultantId, response);
    return response;
  }

  /**
   * Admin remarks (#994) are only readable and writable for tenant-level admins (tenant admin /
   * platform admin) — never for restricted agency admins and never on app-layer endpoints.
   */
  private boolean canAccessAdminRemarks() {
    return authenticatedUser.hasTenantLevelAdminRole();
  }

  private void enrichWithTopics(String consultantId, ConsultantAdminResponseDTO response) {
    response
        .getEmbedded()
        .setTopicsByAgency(
            ConsultantTopicsByAgencyMapper.topicsByAgencyOf(
                    consultantTopicRepository, List.of(consultantId))
                .getOrDefault(consultantId, Collections.emptyList()));
    var topicIds = consultantTopicRepository.findTopicIdsByConsultantId(consultantId);
    if (topicIds.isEmpty()) {
      response.getEmbedded().setTopics(Collections.emptyList());
      return;
    }
    Map<Long, TopicDTO> topicsById = topicService.getAllTopicsMap();
    List<ConsultantTopicDTO> topics =
        topicIds.stream()
            .map(
                id -> {
                  TopicDTO topic = topicsById.get(id);
                  return new ConsultantTopicDTO()
                      .id(id)
                      .name(topic != null ? topic.getName() : null);
                })
            .collect(Collectors.toList());
    response.getEmbedded().setTopics(topics);
  }

  private void enrichWithDisplayName(String consultantId, ConsultantAdminResponseDTO response) {
    accountManager
        .findConsultant(consultantId)
        .ifPresent(
            map -> {
              var displayName = getDisplayNameFromUserMap(map);
              response.getEmbedded().setDisplayName(displayName);
              // publicName is an alias of the PUBLIC display name (#996) — it used to be
              // dead scaffolding hardcoded to null.
              response.getEmbedded().setPublicName(displayName);
            });
  }

  private static String getDisplayNameFromUserMap(Map<String, Object> map) {
    return map.containsKey("displayName") ? (String) map.get("displayName") : null;
  }

  /**
   * Creates a new {@link Consultant} based on the {@link CreateConsultantDTO} input.
   *
   * @param createConsultantDTO the input data used for {@link Consultant} creation
   * @return the generated and persisted {@link Consultant} representation as {@link
   *     ConsultantAdminResponseDTO}
   */
  public ConsultantAdminResponseDTO createNewConsultant(CreateConsultantDTO createConsultantDTO)
      throws DistributedTransactionException {
    if (!canAccessAdminRemarks()) {
      createConsultantDTO.setAdminRemarks(null);
    }
    var response = createConsultantSaga.createNewConsultant(createConsultantDTO);
    if (canAccessAdminRemarks()) {
      response.getEmbedded().setAdminRemarks(createConsultantDTO.getAdminRemarks());
    }
    // Same public-name contract as findConsultantById: every consultant admin response carries
    // displayName + publicName (#996 review).
    enrichWithDisplayName(response.getEmbedded().getId(), response);
    enrichWithTopics(response.getEmbedded().getId(), response);
    return response;
  }

  /**
   * Updates a new {@link Consultant} based on the {@link UpdateConsultantDTO} input.
   *
   * @param consultantId the id of consultant to be updated
   * @param updateConsultantDTO the input data used for {@link Consultant} update
   * @return the generated and persisted {@link Consultant} representation as {@link
   *     ConsultantAdminResponseDTO}
   */
  public ConsultantAdminResponseDTO updateConsultant(
      String consultantId, UpdateAdminConsultantDTO updateConsultantDTO) {
    if (!canAccessAdminRemarks()) {
      updateConsultantDTO.setAdminRemarks(null);
    }
    Consultant updatedConsultant =
        this.consultantUpdateService.updateConsultant(consultantId, updateConsultantDTO);

    ConsultantAdminResponseDTO consultantAdminResponseDTO =
        ConsultantResponseDTOBuilder.getInstance(updatedConsultant)
            .includeAdminRemarks(canAccessAdminRemarks())
            .buildResponseDTO();

    // Same public-name contract as findConsultantById: every consultant admin response carries
    // displayName + publicName (#996 review).
    enrichWithDisplayName(consultantId, consultantAdminResponseDTO);
    enrichWithTopics(consultantId, consultantAdminResponseDTO);
    return consultantAdminResponseDTO;
  }

  /**
   * Marks the {@link Consultant} as deleted, whatever circles they lead: for the deletion of a
   * whole Träger or counselling centre, where the circles go too, except those at a centre of
   * another Träger (ORISO-Frontend#3066).
   *
   * @param consultantId the consultant id
   * @param forceDeleteSessions
   */
  @Transactional
  public void markConsultantForDeletion(String consultantId, Boolean forceDeleteSessions) {
    var groupsElsewhere = groupsAtOtherCentres.decide(consultantId, true);
    markWithTimeToCancel(
        consultantId,
        pictureStore.lockActiveConsultant(consultantId),
        forceDeleteSessions,
        groupsElsewhere);
  }

  /**
   * The same for an admin's request about one counsellor that says nothing about their circles;
   * refused where the platform requires a takeover and circles are left.
   */
  @Transactional
  public void markConsultantForDeletionWithoutDecision(
      String consultantId, boolean forceDeleteSessions) {
    var groupsElsewhere = groupsAtOtherCentres.decide(consultantId, false);
    markWithTimeToCancel(
        consultantId,
        staffCircleService.lockForDeletionWithoutDecision(consultantId),
        forceDeleteSessions,
        groupsElsewhere);
  }

  private void markWithTimeToCancel(
      String consultantId,
      Consultant locked,
      Boolean forceDeleteSessions,
      GroupsAtOtherCentres.Decision groupsElsewhere) {
    markForDeletion(
        consultantId,
        locked,
        forceDeleteSessions,
        groupsElsewhere,
        () -> {},
        consultant ->
            deletionLifecycleService.beginConsultantDeletion(
                consultant, authenticatedUser.getUserId()));
  }

  /**
   * Deletes the account at once, together with the admin's decision for every self-help circle and
   * internal team chat of the counsellor (ORISO-Frontend#2974). There is no way back: the next
   * minute run deletes it.
   *
   * @return what happened to them, to tell the people concerned once this has committed
   */
  @Transactional
  public Outcome deleteConsultantNow(
      String consultantId,
      boolean forceDeleteSessions,
      StaffCircleRule shownRule,
      List<CircleDecision> circleDecisions) {
    var groupsElsewhere = groupsAtOtherCentres.decide(consultantId, false);
    var plan = staffCircleService.prepare(consultantId, shownRule, circleDecisions);
    var outcome = new AtomicReference<Outcome>();
    markForDeletion(
        consultantId,
        plan.leaving(),
        forceDeleteSessions,
        groupsElsewhere,
        () -> outcome.set(staffCircleService.carryOut(plan)),
        consultant ->
            deletionLifecycleService.beginImmediateConsultantDeletion(
                consultant, authenticatedUser.getUserId(), plan.archivedUntil()));
    return outcome.get();
  }

  /**
   * The caller holds the counsellor's row, and has asked what becomes of the groups at other
   * centres before that: the question goes to another service.
   */
  private void markForDeletion(
      String consultantId,
      Consultant consultant,
      Boolean forceDeleteSessions,
      GroupsAtOtherCentres.Decision groupsElsewhere,
      Runnable circles,
      Consumer<Consultant> beginDeletion) {
    // One date for the counsellor and the relations removed with it: that pair marks the agencies
    // it belonged to when deleted, as opposed to those it had left before.
    var deletedAt = nowInUtc();
    this.consultantPreDeletionService.performPreDeletionSteps(
        consultant, forceDeleteSessions, deletedAt);

    // Settled now, so the hard deletion does what the sessions deleted here are based on.
    consultant.setHandOverGroupsElsewhere(groupsElsewhere.handsOver());

    if (Boolean.TRUE.equals(forceDeleteSessions)) {
      deleteAndUnassignSessions(consultant, groupsElsewhere);
      log.info(
          "User with id {}, who has roles {}, has deleted in-progress and archived sessions of consultant with id {}",
          authenticatedUser.getUserId(),
          authenticatedUser.getRoles(),
          consultantId);
    }

    circles.run();

    // Private rooms are left now, in this transaction and while the chat account still works.
    membersOnlyRevocation.revokeAllAccessOf(consultant);

    consultant.setDeleteDate(deletedAt);
    beginDeletion.accept(consultant);
    pictureStore.removeForConsultantDeletion(consultantId);
    consultant.setStatus(ConsultantStatus.IN_DELETION);
    this.consultantRepository.save(consultant);

    // Last: Keycloak is not rolled back with this transaction, so the login is only taken away
    // once nothing that can still fail (the strict leaves of the private rooms) is left.
    this.consultantPreDeletionService.deactivateIdentity(consultant);

    // After the last fallible step; the log row carries ids only, never the counsellor's name.
    deletionAuditService.recordAsCurrentActor(
        DeletionAuditTargetType.CONSULTANT,
        consultantId,
        consultant.getTenantId(),
        DeletionAuditOutcome.SCHEDULED);
  }

  public void pauseConsultantDeletion(
      String consultantId, String reason, Integer months, String pausedBy) {
    var consultant =
        this.consultantRepository
            .findById(consultantId)
            .orElseThrow(
                () -> new NotFoundException("Consultant with id %s does not exist", consultantId));
    if (consultant.getDeleteDate() == null) {
      throw new NotFoundException("Consultant with id %s is not marked for deletion", consultantId);
    }
    deletionLifecycleService.pauseConsultantDeletion(consultant, reason, months, pausedBy);
    this.consultantRepository.save(consultant);
  }

  /**
   * Cancels a consultant deletion during the safeguard window: clears the deletion state, restores
   * the agency relations removed with the account and turns the login back on. Not restored
   * (removed irreversibly by the deletion): private-room memberships, the public slug and the
   * picture, and sessions deleted with {@code forceDeleteSessions}.
   */
  @Transactional
  public void cancelConsultantDeletion(String consultantId) {
    var consultant =
        this.consultantRepository
            .findPictureOwnerForUpdate(consultantId)
            .orElseThrow(() -> new NotFoundException("Consultant not found"));
    var deletedAt = consultant.getDeleteDate();
    deletionLifecycleService.cancelConsultantDeletion(consultant);
    consultantPreDeletionService.restoreAgencyRelations(consultant, deletedAt);
    consultant.setStatus(ConsultantStatus.CREATED);
    this.consultantRepository.save(consultant);
    log.info(
        "Deletion of consultant {} was cancelled by {}",
        consultantId,
        authenticatedUser.getUserId());

    // Last: Keycloak is not rolled back with this transaction.
    this.consultantPreDeletionService.activateIdentity(consultant);

    // Written after this transaction commits, like the SCHEDULED row; ids only.
    deletionAuditService.recordAsCurrentActor(
        DeletionAuditTargetType.CONSULTANT,
        consultantId,
        consultant.getTenantId(),
        DeletionAuditOutcome.CANCELLED);
  }

  private void deleteAndUnassignSessions(
      Consultant consultant, GroupsAtOtherCentres.Decision groupsElsewhere) {
    deleteSessionsInProgressOrArchived(consultant, groupsElsewhere);
    unassignNewOrInitialSessions(consultant);
  }

  private void unassignNewOrInitialSessions(Consultant consultant) {
    sessionOwnershipService.clearOwnerFromSessions(consultant, Lists.newArrayList(NEW, INITIAL));
  }

  /**
   * The chat with the advice seeker and the side rooms of its supervisions. A technical session
   * names the room of a group chat, which goes with that chat.
   */
  private Stream<String> roomsToPurge(Session session, List<SessionSupervisor> supervisions) {
    var clientRoom =
        GroupChatSystemAccounts.isTechnicalSession(session) ? null : session.getMatrixRoomId();
    return Stream.concat(
            Stream.ofNullable(clientRoom),
            supervisions.stream()
                .map(SessionSupervisor::getMatrixRoomId)
                // Rows older than ADR-008 name the client room.
                .filter(room -> room != null && !room.equals(session.getMatrixRoomId())))
        .filter(StringUtils::isNotBlank)
        .distinct();
  }

  private void deleteSessionsInProgressOrArchived(
      Consultant consultant, GroupsAtOtherCentres.Decision groupsElsewhere) {
    var sessions =
        sessionRepository.findByConsultantAndStatusIn(
            consultant, Lists.newArrayList(IN_PROGRESS, IN_ARCHIVE));
    // Read before the first case goes: each deletion detaches the rows still loaded.
    var supervisions =
        sessions.isEmpty()
            ? Map.<Long, List<SessionSupervisor>>of()
            : sessionSupervisorRepository
                .findBySessionIdIn(sessions.stream().map(Session::getId).toList())
                .stream()
                .collect(Collectors.groupingBy(row -> row.getSession().getId()));
    sessions.forEach(
        session -> {
          // A group chat at another Träger's centre is handed over when the account goes; its
          // technical session goes along.
          if (groupsAtOtherCentres.keepsTechnicalSession(session, consultant, groupsElsewhere)) {
            return;
          }
          // The case of a members-only chat lives with the chat: it goes to a remaining
          // participant, or is retired, never deleted under a chat that still exists.
          if (membersOnlyChatAccess.concerns(session)
              && membersOnlyRevocation.keepCaseOnDeletionOf(session, consultant)) {
            return;
          }
          var deletedSession = DeletedSession.of(session);
          caseHandoverRequestRepository.deleteAllBySessionId(session.getId());
          // The rows go with this transaction, and a purged room does not come back.
          roomsToPurge(session, supervisions.getOrDefault(session.getId(), List.of()))
              .forEach(room -> roomCleanupService.purgeAfterCommit(session.getId(), room));
          sessionSupervisorRepository.deleteAllBySessionId(session.getId());
          // #1627: call observations have no foreign key on the session; its call bindings
          // go with the session row (ON DELETE CASCADE).
          callIdentityErasure.eraseSessionCalls(java.util.List.of(session.getId()));
          sessionRepository.delete(session);
          // Sent after this transaction commits, like the asker deletion paths (ADR-034).
          lifecycleEventPublisher.sessionDeleted(deletedSession);
        });
  }
}
