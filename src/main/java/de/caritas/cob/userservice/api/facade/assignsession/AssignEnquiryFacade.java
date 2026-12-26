package de.caritas.cob.userservice.api.facade.assignsession;

import static de.caritas.cob.userservice.api.model.Session.SessionStatus.INITIAL;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.IN_PROGRESS;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW;
import static java.util.Objects.nonNull;
import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.facade.EmailNotificationFacade;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.facade.TeamDiscussionFacade;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.MatrixIds;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.in.Messaging;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRoomGateway;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyMatrixCredentialClient;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.session.AgencyEnquiryRoomRetirements;
import de.caritas.cob.userservice.api.service.session.SessionOwnershipService.OwnershipChange;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteDatabaseConsultantAction;
import java.util.UUID;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Facade to encapsulate the steps for accepting an enquiry and/or assigning a enquiry to a
 * consultant.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AssignEnquiryFacade {

  /** users_default of an enquiry room: the level every silent department member holds. */
  private static final int OPEN_ENQUIRY_MEMBER_POWER_LEVEL = 0;

  private final @NonNull SessionService sessionService;
  private final @NonNull de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy
      dpaPolicy;
  private final @NonNull SessionRoomGateway sessionRoomGateway;
  private final @NonNull SessionToConsultantVerifier sessionToConsultantVerifier;
  private final @NonNull EmailNotificationFacade emailNotificationFacade;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull UserRepository userRepository;
  private final @NonNull UserHelper userHelper;
  private final @NonNull UsernameTranscoder usernameTranscoder;
  private final @NonNull ConsultantDisplayNameResolver consultantDisplayNameResolver;
  private final @NonNull AgencyMatrixCredentialClient agencyMatrixCredentialClient;
  private final @NonNull AgencyEnquiryRoomRetirements roomRetirements;
  private final @NonNull EventNotificationService eventNotificationService;
  private final @NonNull AnonymousEnquiryDepartmentResolver anonymousEnquiryDepartmentResolver;

  /**
   * "Supervision (auto-assigned)" (grill 2026-07-13): attaches the accepting counsellor's standing
   * supervisor once the case is theirs. Only the registered/Matrix path uses it — Live Chat ({@link
   * #assignAnonymousEnquiry}) is out of scope for supervision per ADR-002 and has no Matrix room to
   * observe.
   */
  private final @NonNull SessionSupervisorFacade sessionSupervisorFacade;

  private final @NonNull TeamDiscussionFacade teamDiscussionFacade;
  private final @NonNull de.caritas.cob.userservice.api.service.matrix.InquiryAcceptanceNoticeStore
      acceptanceNotices;
  private final @NonNull de.caritas.cob.userservice.api.service.matrix
          .InquiryAcceptanceNoticeDelivery
      acceptanceDelivery;

  private final @NonNull de.caritas.cob.userservice.api.service.furthercounselling
          .TopicDuplicateService
      topicDuplicateService;
  private final @NonNull Messaging messaging;
  private final @NonNull de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService
      teamSessionReadOnly;

  /**
   * Assigns the given {@link Session} to the given {@link Consultant} and removes consultants who
   * no longer have permission from its Matrix room.
   *
   * @param session the session to assign the consultant
   * @param consultant the consultant to assign
   */
  public void assignRegisteredEnquiry(Session session, Consultant consultant) {
    assignRegisteredEnquiry(session, consultant, false);
  }

  public void assignRegisteredEnquiry(
      Session session,
      Consultant consultant,
      boolean skipConsultantAssignmentAndSessionInProgressCheck) {
    boolean initialAcceptance = session.getStatus() == INITIAL || session.getStatus() == NEW;
    assignEnquiry(session, consultant, skipConsultantAssignmentAndSessionInProgressCheck);
    if (initialAcceptance) {
      acceptanceNotices
          .recordSuccessfulInitialAcceptance(session)
          .ifPresent(this::dispatchAcceptanceAfterCommit);
      noticeTopicDuplicateAfterCommit(session.getId());
    }
    // The case is now committed to this counsellor (assignEnquiry rolls back and rethrows on any
    // failure), so it is safe to layer standing supervision on top. This call never throws.
    sessionSupervisorFacade.attachStandingSupervisorIfAssigned(session.getId(), consultant);
    // ADR-016 hard close: the pre-acceptance Team-Besprechung archives the moment the case is
    // accepted. Best-effort by the same contract — never blocks the acceptance.
    teamDiscussionFacade.archiveDiscussionIfPresent(session);
    // FE#2494 *4: in Teamberatung only the accepting counsellor writes; colleagues stay readers.
    teamSessionReadOnly.enforceAfterCommit(session.getId());
    eventNotificationService.createInquiryAcceptedNotification(session, consultant);
    retireOpenEnquiryNotificationsAfterCommit(session, consultant.getId());
  }

  private void dispatchAcceptanceAfterCommit(Long sessionId) {
    if (!org.springframework.transaction.support.TransactionSynchronizationManager
        .isSynchronizationActive()) {
      acceptanceDelivery.dispatchSafely(sessionId);
      return;
    }
    org.springframework.transaction.support.TransactionSynchronizationManager
        .registerSynchronization(
            new org.springframework.transaction.support.TransactionSynchronization() {
              @Override
              public void afterCommit() {
                acceptanceDelivery.dispatchSafely(sessionId);
              }
            });
  }

  /**
   * ORISO-Frontend#1472: removes the other consultants' "New client request" entries only once the
   * acceptance has committed, in its own transaction. Running it inside the acceptance transaction
   * would let a failed cleanup mark that transaction rollback-only and undo the acceptance.
   */
  private void retireOpenEnquiryNotificationsAfterCommit(Session session, String consultantId) {
    Runnable retire =
        () -> {
          try {
            eventNotificationService.retireOpenEnquiryNotifications(session, consultantId);
          } catch (RuntimeException ex) {
            log.warn(
                "Could not retire open enquiry notifications for session {}", session.getId(), ex);
          }
        };
    if (!org.springframework.transaction.support.TransactionSynchronizationManager
        .isSynchronizationActive()) {
      retire.run();
      return;
    }
    org.springframework.transaction.support.TransactionSynchronizationManager
        .registerSynchronization(
            new org.springframework.transaction.support.TransactionSynchronization() {
              @Override
              public void afterCommit() {
                retire.run();
              }
            });
  }

  /**
   * FE#1876 S5: once the acceptance is committed, tell the asker's older same-topic conversations.
   * Best-effort — a failed notice never rolls the acceptance back.
   */
  private void noticeTopicDuplicateAfterCommit(Long sessionId) {
    Runnable notice =
        () -> {
          try {
            topicDuplicateService.notifyDuplicateStarted(sessionId);
          } catch (RuntimeException exception) {
            log.warn(
                "Topic duplicate notice for accepted session {} failed ({})",
                sessionId,
                exception.getClass().getSimpleName());
          }
        };
    if (!org.springframework.transaction.support.TransactionSynchronizationManager
        .isSynchronizationActive()) {
      notice.run();
      return;
    }
    org.springframework.transaction.support.TransactionSynchronizationManager
        .registerSynchronization(
            new org.springframework.transaction.support.TransactionSynchronization() {
              @Override
              public void afterCommit() {
                notice.run();
              }
            });
  }

  /**
   * Assigns the given {@link Session} session to the given {@link Consultant} and provisions the
   * Matrix room.
   *
   * @param session the session to assign the consultant
   * @param consultant the consultant to assign
   */
  public void assignAnonymousEnquiry(Session session, Consultant consultant) {
    /* Consent is deliberately not an assignment precondition. The advice seeker is informed in
    the entry room after the counselling centre is known and decides whether to continue at their
    own risk when that centre has no published policy. A server-side assignment guard created a
    deadlock: the centre had to accept before its notice could be shown, while acceptance required
    the notice to have been accepted. The current product decision is disclosure, not a write or
    assignment lock. */
    assignEnquiry(session, consultant, false, true);
    teamSessionReadOnly.enforceAfterCommit(session.getId());
    eventNotificationService.createInquiryAcceptedNotification(session, consultant);
    retireOpenEnquiryNotificationsAfterCommit(session, consultant.getId());
  }

  private void assignEnquiry(Session session, Consultant consultant) {
    assignEnquiry(session, consultant, false);
  }

  private void assignEnquiry(
      Session session,
      Consultant consultant,
      boolean skipConsultantAssignmentAndSessionInProgressChecks) {
    assignEnquiry(session, consultant, skipConsultantAssignmentAndSessionInProgressChecks, false);
  }

  private void assignEnquiry(
      Session session,
      Consultant consultant,
      boolean skipConsultantAssignmentAndSessionInProgressChecks,
      boolean bindDepartment) {
    var consultantSessionDTO =
        ConsultantSessionDTO.builder().consultant(consultant).session(session).build();
    if (!skipConsultantAssignmentAndSessionInProgressChecks) {
      sessionToConsultantVerifier.verifySessionIsNotInProgress(consultantSessionDTO);
    }
    sessionToConsultantVerifier.verifyPreconditionsForAssignment(
        consultantSessionDTO, skipConsultantAssignmentAndSessionInProgressChecks);
    messaging.requireFirstLiveChatEnquiry(session);

    // ADR-022 decision 1 / ADR-003: a topic-based anonymous enquiry carries no agency until it is
    // accepted. Bind the accepting counsellor's department here, before the assignment save, so
    // agency, consultant and status are persisted together.
    var servingAgencyId = session.getAgencyId();
    if (bindDepartment && servingAgencyId == null) {
      servingAgencyId =
          anonymousEnquiryDepartmentResolver.resolveAgencyId(session, consultant).orElse(null);
    }
    if (session.getStatus() == INITIAL || session.getStatus() == NEW) {
      try {
        if (servingAgencyId != null) {
          dpaPolicy.requireForAgency(servingAgencyId);
        } else if (bindDepartment) {
          // A topic queue may have no matching department. The accepting organisation serves it.
          dpaPolicy.requireForConcreteTenant(consultant.getTenantId());
        } else {
          dpaPolicy.requireForAgency((Long) null);
        }
      } catch (CustomValidationHttpStatusException refusal) {
        // #1799: an AVV refusal of the first acceptance was otherwise invisible in the log.
        log.warn(
            "AVV refused accepting session {} (agency {}): status={}, reason={}",
            session.getId(),
            servingAgencyId,
            refusal.getHttpStatus(),
            refusal.getCustomHttpHeaders().getFirst("X-Reason"));
        throw refusal;
      }
    }
    boolean replacesHoldingRoom = AgencyEnquiryRoomRetirements.isInitialHoldingRoom(session);
    var departmentBound =
        bindDepartment && session.getAgencyId() == null && servingAgencyId != null;
    if (departmentBound) {
      session.setAgencyId(servingAgencyId);
    }
    var previousConsultant = session.getConsultant();
    var previousStatus = session.getStatus();
    var assignment =
        sessionService.updateConsultantAndStatusForSession(session, consultant, IN_PROGRESS);

    if (replacesHoldingRoom) {
      roomRetirements.startExternalWork(session, assignment);
    }

    // Set once the counsellor was promoted to owner in the kept room, so a failed accept can
    // withdraw that promotion again (FE#2710 review).
    String promotedWithToken = null;
    // Create Matrix room and invite user
    Runnable createReplacement =
        () -> createNewMatrixRoomOrFail(session, consultant, assignment, replacesHoldingRoom);
    try {
      var user = session.getUser();
      ensureUserMatrixAccount(user);
      ensureConsultantMatrixAccount(consultant);

      log.info(
          "Matrix account status for session {}: user_matrix_id={}, consultant_matrix_id={}",
          session.getId(),
          user.getMatrixUserId(),
          consultant.getMatrixUserId());

      if (!isBlank(user.getMatrixUserId()) && !isBlank(consultant.getMatrixUserId())) {
        String existingRoomId = session.getMatrixRoomId();

        if (existingRoomId != null && !existingRoomId.isBlank()) {
          log.info(
              "Reusing existing Matrix room {} for session {} (agency-user room)",
              existingRoomId,
              session.getId());

          try {
            // Get agency service account credentials (agency created the room, so we need their
            // token)
            var agencyCredentialsOpt =
                agencyMatrixCredentialClient.fetchMatrixCredentials(session.getAgencyId());

            if (agencyCredentialsOpt.isEmpty()) {
              log.warn(
                  "No agency Matrix credentials found for agency {}, falling back to create new room",
                  session.getAgencyId());
              createReplacement.run();
              return;
            }

            var agencyCredentials = agencyCredentialsOpt.get();
            if (isBlank(agencyCredentials.getMatrixUserId())) {
              log.warn(
                  "Agency Matrix credentials incomplete for agency {}, falling back to create new room",
                  session.getAgencyId());
              createReplacement.run();
              return;
            }

            if (!MatrixIds.isUserId(agencyCredentials.getMatrixUserId())) {
              log.warn("Invalid agency Matrix user ID, falling back to create new room");
              createReplacement.run();
              return;
            }

            // Login as agency service account (room creator)
            String agencyToken =
                sessionRoomGateway.loginAsUser(agencyCredentials.getMatrixUserId());

            if (isBlank(agencyToken)) {
              throw roomReuseFailed(session, existingRoomId, "agency service account login");
            }

            // Use agency token to invite consultant to existing room. A counsellor of the
            // department already sits in it as a silent member (ADR-002); inviting them again only
            // spends their Matrix invite allowance and can stall the accept for minutes (FE#1799).
            if (sessionRoomGateway.isJoinedMember(existingRoomId, consultant.getMatrixUserId())) {
              log.info(
                  "Consultant {} is already a member of room {}, no invite needed",
                  consultant.getUsername(),
                  existingRoomId);
            } else {
              try {
                sessionRoomGateway.inviteUser(
                    existingRoomId, consultant.getMatrixUserId(), agencyToken);
                log.info(
                    "Agency invited consultant {} to existing room {}",
                    consultant.getUsername(),
                    existingRoomId);
              } catch (Exception e) {
                log.warn(
                    "Failed to invite consultant to room using agency token: {}", e.getMessage());
                // Continue anyway - might already be invited
              }
            }

            // Use agency token to set consultant as admin (power level 100)
            promotedWithToken = agencyToken;
            boolean powerLevelSet =
                sessionRoomGateway.setUserPowerLevel(
                    existingRoomId, consultant.getMatrixUserId(), 100, agencyToken);
            if (powerLevelSet) {
              log.info(
                  "Set consultant {} as admin (power level 100) in room {} using agency token",
                  consultant.getUsername(),
                  existingRoomId);
            } else {
              log.warn(
                  "Failed to set power level for consultant {} in room {}",
                  consultant.getUsername(),
                  existingRoomId);
            }

            // Login consultant and join room
            String consultantToken = sessionRoomGateway.loginAsUser(consultant.getMatrixUserId());

            if (isBlank(consultantToken)) {
              throw roomReuseFailed(session, existingRoomId, "consultant token mint");
            }

            // Auto-join consultant to room
            boolean consultantJoined = sessionRoomGateway.joinRoom(existingRoomId, consultantToken);
            if (!consultantJoined) {
              throw roomReuseFailed(session, existingRoomId, "consultant join");
            }

            log.info(
                "Consultant {} successfully joined existing room {} (all messages preserved)",
                consultant.getUsername(),
                existingRoomId);

            // Remove the agency service account from the reused room. The room now retains two
            // foreground members - the accepting consultant and the advice seeker - and the
            // department's other counsellors as silent members (ADR-002 §1, seeded by #905 and
            // reconciled on late-joiners by #1074). The agency service account was only needed
            // for pre-assignment provisioning.
            boolean agencyRemoved =
                sessionRoomGateway.removeUserFromRoom(
                    existingRoomId, agencyCredentials.getMatrixUserId(), agencyToken);
            if (agencyRemoved) {
              log.info(
                  "Removed agency service account {} from room {} (foreground: accepting"
                      + " consultant and advice seeker; silent: the department's other"
                      + " counsellors)",
                  agencyCredentials.getMatrixUserId(),
                  existingRoomId);
            } else {
              log.warn(
                  "Failed to remove agency service account {} from room {}",
                  agencyCredentials.getMatrixUserId(),
                  existingRoomId);
            }
          } catch (InternalServerErrorException | ServiceUnavailableException e) {
            throw e;
          } catch (Exception e) {
            log.error(
                "Failed to reuse existing room {} for session {}: {}",
                existingRoomId,
                session.getId(),
                e.getMessage(),
                e);
            throw roomReuseFailed(session, existingRoomId, "unexpected error");
          }
          if (replacesHoldingRoom && existingRoomId.equals(session.getMatrixRoomId())) {
            roomRetirements.reuseRoom(session, assignment);
          }
        } else {
          // NO EXISTING ROOM - Create new room (backward compatibility)
          log.info(
              "No existing room found for session {}, creating new Matrix room", session.getId());
          createReplacement.run();
        }
      } else {
        throw new InternalServerErrorException(
            String.format(
                "Matrix room creation failed for session %s: missing Matrix user id (user=%s, consultant=%s)",
                session.getId(), user.getMatrixUserId(), consultant.getMatrixUserId()));
      }
    } catch (Exception e) {
      // Never throws, so it runs even if the database compensation below fails.
      withdrawOwnerLevel(session, consultant, promotedWithToken);
      rollbackSessionUpdate(
          session, assignment, previousConsultant, previousStatus, departmentBound);
      log.error(
          "Matrix room creation failed for session: {}, rolling back assignment",
          session.getId(),
          e);
      if (e instanceof InternalServerErrorException) {
        throw (InternalServerErrorException) e;
      }
      if (e instanceof ServiceUnavailableException) {
        throw (ServiceUnavailableException) e;
      }
      throw new InternalServerErrorException(
          String.format("Matrix room creation failed for session %s", session.getId()), e);
    }

    emailNotificationFacade.sendInquiryAcceptedNotification(
        session.getUser(), consultant, TenantContext.getCurrentTenantData(), session);
  }

  /**
   * FE#2710: the existing enquiry room holds the conversation history and, per ADR-002, the
   * department's silent members. When a step of reusing it fails transiently (Matrix login, token
   * mint, join, unexpected error) the accept is rolled back and reported as retryable (503) instead
   * of moving the case into a fresh room without history or team. A replacement room is only
   * created when the agency has no usable Matrix service account at all.
   */
  private ServiceUnavailableException roomReuseFailed(
      Session session, String existingRoomId, String step) {
    log.warn(
        "Reusing room {} for session {} failed at step '{}'; accept is rolled back and may be"
            + " retried",
        existingRoomId,
        session.getId(),
        step);
    return new ServiceUnavailableException(
        String.format(
            "Accepting session %s failed temporarily (%s); please retry", session.getId(), step));
  }

  /**
   * FE#2710 review: a failed accept reopens the enquiry, so the counsellor goes back to the level
   * every department member holds in an open enquiry room. Left at owner level, they would keep
   * admin rights in a case a colleague may accept, and the agency account (also level 100) could no
   * longer kick them when they leave the agency. Best effort: never masks the original failure.
   */
  private void withdrawOwnerLevel(Session session, Consultant consultant, String agencyToken) {
    if (agencyToken == null || isBlank(session.getMatrixRoomId())) {
      return;
    }
    try {
      if (!sessionRoomGateway.setUserPowerLevel(
          session.getMatrixRoomId(),
          consultant.getMatrixUserId(),
          OPEN_ENQUIRY_MEMBER_POWER_LEVEL,
          agencyToken)) {
        log.warn(
            "Could not withdraw the owner level of consultant {} in room {} after a failed accept",
            consultant.getId(),
            session.getMatrixRoomId());
      }
    } catch (RuntimeException e) {
      log.warn(
          "Could not withdraw the owner level of consultant {} in room {} after a failed accept: {}",
          consultant.getId(),
          session.getMatrixRoomId(),
          e.getClass().getSimpleName());
    }
  }

  private void rollbackSessionUpdate(
      Session session,
      de.caritas.cob.userservice.api.service.session.SessionOwnershipService.OwnershipChange
          assignment,
      Consultant previousConsultant,
      SessionStatus previousStatus,
      boolean departmentBound) {
    if (nonNull(session)) {
      if (departmentBound) {
        session.setAgencyId(null);
      }
      sessionService.compensateConsultantAssignment(
          session.getId(), assignment, previousConsultant, previousStatus, departmentBound);
    }
  }

  /**
   * Creates a new Matrix room for consultant and user (fallback when no existing room).
   *
   * @param session the session
   * @param consultant the consultant
   */
  private void createNewMatrixRoomOrFail(
      Session session,
      Consultant consultant,
      OwnershipChange assignment,
      boolean replacesHoldingRoom) {
    if (!createNewMatrixRoom(session, consultant, assignment, replacesHoldingRoom)) {
      throw new InternalServerErrorException(
          String.format("Matrix room creation failed for session %s", session.getId()));
    }
  }

  private boolean createNewMatrixRoom(
      Session session,
      Consultant consultant,
      OwnershipChange assignment,
      boolean replacesHoldingRoom) {
    String previousRoomId = session.getMatrixRoomId();
    try {
      var roomName = "Session " + session.getId() + " - " + consultant.getUsername();
      var roomAlias = buildUniqueSessionRoomAlias(session.getId(), consultant.getId());

      String roomId =
          sessionRoomGateway.createRoomAsUser(roomName, roomAlias, consultant.getMatrixUserId());

      if (roomId == null) {
        log.error(
            "Matrix createRoom returned no room id for session {}, keeping previous room {}",
            session.getId(),
            previousRoomId);
        return false;
      }

      String consultantToken = sessionRoomGateway.loginAsUser(consultant.getMatrixUserId());

      if (isBlank(consultantToken)) {
        log.error(
            "Could not mint consultant Matrix token after creating room {} for session {}",
            roomId,
            session.getId());
        return false;
      }

      sessionRoomGateway.inviteUser(roomId, session.getUser().getMatrixUserId(), consultantToken);

      String userToken = sessionRoomGateway.loginAsUser(session.getUser().getMatrixUserId());
      if (isBlank(userToken)) {
        log.error(
            "Could not mint user Matrix token after inviting user {} to room {}",
            session.getUser().getUsername(),
            roomId);
        return false;
      }

      boolean userJoined = sessionRoomGateway.joinRoom(roomId, userToken);
      if (userJoined) {
        log.info(
            "User {} auto-accepted room invitation for room: {}",
            session.getUser().getUsername(),
            roomId);
      } else {
        log.warn(
            "User {} failed to auto-accept room invitation for room: {}",
            session.getUser().getUsername(),
            roomId);
        return false;
      }

      boolean consultantJoined = sessionRoomGateway.joinRoom(roomId, consultantToken);
      if (consultantJoined) {
        log.info("Consultant {} confirmed in room: {}", consultant.getUsername(), roomId);
      } else {
        log.warn("Consultant {} failed to confirm room: {}", consultant.getUsername(), roomId);
        return false;
      }

      if (replacesHoldingRoom) {
        roomRetirements.replaceRoom(session, assignment, roomId);
      } else {
        session.setMatrixRoomId(roomId);
        sessionService.saveSession(session);
      }

      // Best-effort: the notification listener syncs as the technical admin and must
      // be a member of the room to see message events at all.
      try {
        sessionRoomGateway.ensureAdminInRoom(roomId, consultant.getMatrixUserId());
      } catch (Exception adminJoinError) {
        log.warn("Could not add Matrix admin to room {}: {}", roomId, adminJoinError.getMessage());
      }

      log.info(
          "Successfully created new Matrix room: {} with ID: {} for session: {}",
          roomName,
          roomId,
          session.getId());
      return true;
    } catch (Exception e) {
      log.error(
          "Failed to create new Matrix room for session {} (kept previous room {}): {}",
          session.getId(),
          previousRoomId,
          e.getMessage(),
          e);
      return false;
    }
  }

  private void ensureUserMatrixAccount(User user) {
    if (user == null || !isBlank(user.getMatrixUserId())) {
      return;
    }

    var matrixLocalpart = usernameTranscoder.decodeUsername(user.getUsername());
    var matrixUserId =
        createOrResolveMatrixUserId(matrixLocalpart, matrixLocalpart, null, user.getUserId());
    if (!isBlank(matrixUserId)) {
      user.setMatrixUserId(matrixUserId);
      userRepository.save(user);
      log.info("Ensured Matrix account for user {} with ID: {}", user.getUserId(), matrixUserId);
    }
  }

  private void ensureConsultantMatrixAccount(Consultant consultant) {
    if (consultant == null || !isBlank(consultant.getMatrixUserId())) {
      return;
    }

    var matrixLocalpart = usernameTranscoder.decodeUsername(consultant.getUsername());
    var displayName = consultantDisplayNameResolver.resolveMatrixDisplayName(consultant);
    var matrixUserId =
        createOrResolveMatrixUserId(matrixLocalpart, displayName, consultant.getId(), null);
    if (!isBlank(matrixUserId)) {
      consultant.setMatrixUserId(matrixUserId);
      consultantRepository.save(consultant);
      log.info(
          "Ensured Matrix account for consultant {} with ID: {}",
          consultant.getUsername(),
          matrixUserId);
    }
  }

  private String createOrResolveMatrixUserId(
      String matrixLocalpart, String displayName, String consultantId, String userId) {
    boolean tryFallback = false;
    try {
      var matrixUserId =
          sessionRoomGateway.createUser(
              matrixLocalpart, userHelper.getRandomPassword(), displayName);
      if (!isBlank(matrixUserId)) {
        return matrixUserId;
      }
      // Body is null or userId missing — creation silently failed, do not attempt resolution
      log.warn(
          "Matrix user creation returned no userId for localpart {}, skipping fallback",
          matrixLocalpart);
      return null;
    } catch (
        de.caritas.cob.userservice.api.exception.matrix.MatrixAccountNotReactivatedException e) {
      // A deactivated account that is erased, or may be: never handed to anyone again, and the
      // login probe below would succeed for it although it is deactivated (Frank's decision of 21
      // Dec 2026).
      log.warn("The deactivated chat account behind this username is not reused");
      return null;
    } catch (de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException e) {
      // The server rejected the registration, most likely because the account already exists.
      // Try to verify and reuse it via a login probe.
      log.warn(
          "Failed to create Matrix user {} (may already exist), attempting to resolve: {}",
          matrixLocalpart,
          e.getMessage());
      tryFallback = true;
    } catch (Exception e) {
      // Some other error (network, serialisation, …) — swallow and leave the caller to decide
      // what to do with a missing Matrix ID.  Do NOT attempt the login probe here, because a
      // generic failure does not imply the account exists.
      log.warn(
          "Failed to create Matrix user {}, skipping fallback: {}",
          matrixLocalpart,
          e.getMessage());
    }

    if (tryFallback) {
      var candidateUserId = sessionRoomGateway.userIdFor(matrixLocalpart);
      // Only an account the homeserver confirms as active: the login probe alone also answers for
      // a deactivated, even erased, account (Frank's decision of 21 Dec 2026).
      if (sessionRoomGateway.isUsableAccount(candidateUserId)
          && !isBlank(sessionRoomGateway.loginAsUser(candidateUserId))) {
        if (isHeldByAnother(candidateUserId, consultantId, userId)) {
          log.warn("The existing Matrix account belongs to someone else; not renaming or using it");
          return null;
        }
        // The account behind the localpart may still show an earlier holder's name (#1203): it is
        // only attached once it carries the name this provisioning asked for.
        if (!sessionRoomGateway.updateUserDisplayName(candidateUserId, displayName)) {
          log.warn("An existing Matrix account could not be renamed; not adopting it");
          return null;
        }
        log.info(
            "Resolved existing Matrix account for localpart {}: {}",
            matrixLocalpart,
            candidateUserId);
        return candidateUserId;
      }
    }

    return null;
  }

  /**
   * A username can be freed while its former holder still owns the chat account (#1203). The holder
   * may be a deleted advice seeker whose account is still active (#1973) or belong to any Träger,
   * because chat account ids are shared by all of them.
   */
  private boolean isHeldByAnother(String matrixUserId, String consultantId, String userId) {
    return TenantContext.supplyAcrossTenants(
        () ->
            consultantRepository.findByMatrixUserId(matrixUserId).stream()
                    .filter(holder -> !holder.getId().equals(consultantId))
                    .anyMatch(holder -> !DeleteDatabaseConsultantAction.hasReleasedUsername(holder))
                || (userId == null
                    ? userRepository.existsByMatrixUserId(matrixUserId)
                    : userRepository.existsByMatrixUserIdAndUserIdNot(matrixUserId, userId)));
  }

  private String buildUniqueSessionRoomAlias(Long sessionId, String consultantId) {
    String safeConsultantId =
        isBlank(consultantId) ? "unknown" : consultantId.replaceAll("[^a-zA-Z0-9]", "");
    return "session_"
        + sessionId
        + "_"
        + safeConsultantId
        + "_"
        + UUID.randomUUID().toString().substring(0, 8);
  }
}
