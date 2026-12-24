package de.caritas.cob.userservice.api.service.session;

import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRoomGateway;
import de.caritas.cob.userservice.api.service.consultant.ConsultantChatIdentityService;
import de.caritas.cob.userservice.api.service.session.AgencySilentMembershipService.DepartmentFanOut;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Provisions a Matrix room for a session that was created via the direct-consultant registration
 * path (the {@code ?cid=<consultantId>} sharing link). Mirrors the room-creation logic that {@code
 * AssignEnquiryFacade} performs when a consultant accepts an enquiry, but runs at registration time
 * so both parties can start chatting immediately — no enquiry queue involved.
 *
 * <p>FE#2710 (ADR-002 §1, ADR-019): a direct room carries the agency's other counsellors as silent
 * members from the start, exactly like the holding room of an enquiry, so that their devices hold
 * the Megolm keys and a later handover keeps the history readable. The fan-out reuses {@link
 * AgencySilentMembershipService} and {@link AgencyDepartmentMembershipBackfill}; once the case is
 * marked, {@link TeamSessionReadOnlyService} makes those members readers.
 *
 * <p>Who invites: the existing fan-out invites with the token of the account that created the room
 * and administers it while it is unowned (the agency service account). A direct room is created by
 * its counsellor, who owns it from the first second, so the counsellor's token invites here, in the
 * request and in the background backfill. The agency service account is deliberately not brought
 * in: an accepted room drops it too ({@code AssignEnquiryFacade}), a leaver leaves an owned room
 * with their own token ({@code AgencyEnquiryRevocations}), and late joiners are not added to owned
 * cases, so no step needs an agency operator in this room. This also keeps direct rooms working for
 * agencies without a Matrix service account.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DirectSessionMatrixRoomService {

  /**
   * How long the background worker leaves a new room to the request that created it: long enough
   * for the advice seeker's invite and the joins that follow it.
   */
  static final Duration REQUEST_HEAD_START = Duration.ofSeconds(10);

  private final @NonNull SessionRoomGateway sessionRoomGateway;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull SessionService sessionService;
  private final @NonNull UserHelper userHelper;
  private final @NonNull ConsultantDisplayNameResolver consultantDisplayNameResolver;
  private final @NonNull de.caritas.cob.userservice.api.helper.UsernameTranscoder
      usernameTranscoder;
  private final @NonNull AgencySilentMembershipService agencySilentMembershipService;
  private final @NonNull AgencyDepartmentMembershipBackfill departmentMembershipBackfill;
  private final @NonNull MatrixRateLimitPause rateLimitPause;
  private final @NonNull AgencyEnquiryRevocations revocations;

  /**
   * Creates a Matrix room between {@code consultant} and the session's user, invites both parties,
   * and saves the room id on the session. No-ops if the session already has a Matrix room. Swallows
   * failures so that a Matrix outage does not break the registration flow — the caller still gets a
   * session object back.
   */
  public void provisionRoomForDirectSession(Session session, Consultant consultant) {
    if (session == null || consultant == null) {
      return;
    }
    if (session.getMatrixRoomId() != null && !session.getMatrixRoomId().isBlank()) {

      return;
    }

    try {
      ensureConsultantMatrixAccount(consultant);
      var user = session.getUser();
      if (user == null || user.getMatrixUserId() == null) {
        log.warn("Direct-session provisioning needs an advice seeker Matrix account");
        return;
      }
      if (!ConsultantChatIdentityService.hasChatIdentity(consultant)) {
        log.warn("Direct-session provisioning needs a consultant chat identity");
        return;
      }

      var roomName = "Session " + session.getId() + " - " + consultant.getUsername();
      var roomAlias = "session_" + session.getId();

      var roomId =
          sessionRoomGateway.createRoomAsUser(roomName, roomAlias, consultant.getMatrixUserId());
      if (roomId == null) {
        log.error("Direct-session creation returned no Matrix room");
        return;
      }

      session.setMatrixRoomId(roomId);
      if (holdsDepartment(session)) {
        // #1850: due with the room id, so a failed roster check below is repeated by the sweep.
        revocations.markDirectRoomFanOutUnreconciled(session);
      }
      sessionService.saveSession(session);

      var consultantToken = sessionRoomGateway.loginAsUser(consultant.getMatrixUserId());
      if (consultantToken == null) {
        log.error("Consultant login failed after direct-session room creation");
        return;
      }

      // Department first, as in the holding room (ADR-002 §1): the advice seeker's client must
      // never see a membership list without the department before its first message.
      var joined = joinDepartment(session, roomId, consultant, consultantToken);
      var departmentFanOut = joined.orElse(DepartmentFanOut.NONE);
      reconcileRosterDepartures(session, departmentFanOut, joined.isPresent());
      // Store the deferred joins now, before the advice seeker's invite, so a restart during the
      // remaining Matrix calls does not lose them. Inside a surrounding transaction (an
      // appointment conversation) they follow its commit instead; see enqueueDeferredDepartment.
      enqueueDeferredDepartment(session, consultant, departmentFanOut);

      try {
        sessionRoomGateway.inviteUser(roomId, user.getMatrixUserId(), consultantToken);
      } catch (Exception ex) {
        log.warn("Direct-session invitation failed ({})", ex.getClass().getSimpleName());
      }

      var userToken = sessionRoomGateway.loginAsUser(user.getMatrixUserId());
      if (userToken == null) {
        log.warn("Matrix login failed during direct-session auto-join");
      } else if (!sessionRoomGateway.joinRoom(roomId, userToken)) {
        log.warn("Direct-session auto-join failed");
      }

      if (!sessionRoomGateway.joinRoom(roomId, consultantToken)) {
        log.warn("Could not confirm consultant membership during direct-session provisioning");
      }

      // Best-effort: the notification listener syncs as the technical admin and must
      // be a member of the room to see message events at all.
      try {
        sessionRoomGateway.ensureAdminInRoom(roomId, consultant.getMatrixUserId());
      } catch (Exception adminJoinError) {
        log.warn(
            "Direct-session notification listener could not join ({})",
            adminJoinError.getClass().getSimpleName());
      }

    } catch (Exception ex) {
      log.error("Direct-session room provisioning failed ({})", ex.getClass().getSimpleName());
    }
  }

  /**
   * Best effort: a failure here never costs the advice seeker their room. The tasks are stored in a
   * transaction of their own, so a failed insert cannot roll back a surrounding one (an appointment
   * conversation, whose room and invite exist in Matrix already). Inside such a transaction the new
   * session is not committed yet, so the tasks follow its commit; without one they are stored now,
   * before the advice seeker's invite.
   */
  private void enqueueDeferredDepartment(
      Session session, Consultant owner, DepartmentFanOut fanOut) {
    if (fanOut.deferred().isEmpty()) {
      return;
    }
    var inviterId = owner.getMatrixUserId();
    var consultantIds = fanOut.deferred().stream().map(Consultant::getId).toList();
    // Stored before the advice seeker's invite, the tasks would be due at once and the worker
    // would compete with this request for the room's invite allowance. After a commit the request
    // has made its Matrix calls already.
    var headStart =
        TransactionSynchronizationManager.isSynchronizationActive()
            ? Duration.ZERO
            : REQUEST_HEAD_START;
    Runnable store =
        () -> {
          try {
            departmentMembershipBackfill.enqueueInOwnTransaction(
                session, inviterId, consultantIds, headStart);
          } catch (RuntimeException ex) {
            log.error(
                "Could not store deferred department joins ({})", ex.getClass().getSimpleName());
          }
        };
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      store.run();
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            store.run();
          }
        });
  }

  /**
   * Joins the agency's other counsellors without waiting on Synapse; the rest is returned as
   * deferred for the background backfill. Best effort: a failure here leaves a 1:1 room, as before
   * FE#2710, and never costs the advice seeker their conversation. Empty when the fan-out failed,
   * so its outcome is unknown: it may have sent joins before it failed.
   */
  private Optional<DepartmentFanOut> joinDepartment(
      Session session, String roomId, Consultant owner, String ownerToken) {
    // Only a case that is read-only for colleagues gets them as silent members. A direct session
    // created before FE#2710 that is only now given its room stays a 1:1 room, as it was.
    if (!holdsDepartment(session)) {
      return Optional.of(DepartmentFanOut.NONE);
    }
    try {
      var fanOut =
          agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
              session.getAgencyId(),
              roomId,
              ownerToken,
              AgencyPreAssignmentRoomService.DEPARTMENT_IN_REQUEST_BUDGET,
              Set.of(owner.getId()));
      if (fanOut == null) {
        return Optional.of(DepartmentFanOut.NONE);
      }
      if (fanOut.retryAfterMs() > 0) {
        rateLimitPause.pause(
            Math.min(
                fanOut.retryAfterMs(),
                AgencyPreAssignmentRoomService.MAX_WAIT_BEFORE_ASKER_INVITE_MS));
      }
      return Optional.of(fanOut);
    } catch (RuntimeException ex) {
      log.error(
          "Department membership failed, continuing with a direct room ({})",
          ex.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  private static boolean holdsDepartment(Session session) {
    return session.getAgencyId() != null && session.getTeamReadOnlySince() != null;
  }

  /**
   * The holding room reconciles its fan-out in its publication transaction; a direct room has none.
   * A counsellor removed from the agency while this request joined them would otherwise keep
   * reading the case, so the contacts are checked against the roster once the room id is committed.
   * Best effort: a failure never costs the advice seeker their room. The check stays due on the
   * session until it has run, so {@link AgencyEnquiryRevocations#retryDue} repeats a failed one
   * from the room's members (#1850). This request's fan-out stays pending until its own check has
   * passed, so the sweep never completes the check from a roster read before these joins.
   *
   * @param completed false when the fan-out failed and may have sent joins before it did
   */
  private void reconcileRosterDepartures(
      Session session, DepartmentFanOut fanOut, boolean completed) {
    Runnable reconcile;
    if (!fanOut.contacts().isEmpty()) {
      reconcile =
          () -> {
            try {
              revocations.stageAfterDirectRoomFanOut(session, fanOut.contacts());
            } catch (RuntimeException ex) {
              // The fan-out stays pending, so the sweep keeps the check due until it has read the
              // room after these joins; restoring the marker makes that check come soon. The
              // restore is only a speed-up, so its own failure never reaches the advice seeker.
              try {
                revocations.restoreDirectRoomFanOutCheck(session);
              } catch (RuntimeException restoreFailure) {
                log.warn(
                    "Direct-session roster check could not be made due early ({})",
                    restoreFailure.getClass().getSimpleName());
              }
              log.error(
                  "Direct-session roster reconciliation failed ({})",
                  ex.getClass().getSimpleName());
            }
          };
    } else if (completed && holdsDepartment(session)) {
      // #1850: no counsellor was contacted, so no join of this request can arrive later.
      reconcile = () -> revocations.endDirectRoomFanOutRequest(session);
    } else {
      return;
    }
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      reconcile.run();
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            reconcile.run();
          }
        });
  }

  private void ensureConsultantMatrixAccount(Consultant consultant) {
    if (consultant.getMatrixUserId() != null) {
      return;
    }
    String generatedMatrixPassword = userHelper.getRandomPassword();
    try {
      var matrixUserId =
          sessionRoomGateway.createUser(
              usernameTranscoder.decodeUsername(consultant.getUsername()),
              generatedMatrixPassword,
              consultantDisplayNameResolver.resolveMatrixDisplayName(consultant));
      if (matrixUserId != null) {
        consultant.setMatrixUserId(matrixUserId);
        consultantRepository.save(consultant);
      }
    } catch (Exception ex) {
      log.error(
          "Direct-session consultant account creation failed ({})", ex.getClass().getSimpleName());
    }
  }
}
