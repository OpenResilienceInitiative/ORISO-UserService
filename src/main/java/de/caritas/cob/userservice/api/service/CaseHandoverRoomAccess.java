package de.caritas.cob.userservice.api.service;

import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Status;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Owns the Matrix membership and read-only steps of a handover and their rollback callbacks. The
 * caller owns consent, session ownership and the surrounding transaction.
 */
@RequiredArgsConstructor
@Slf4j
final class CaseHandoverRoomAccess {
  private final MatrixSynapseService matrixSynapseService;
  private final CaseHandoverMatrixRepairService matrixRepairService;
  private final CaseHandoverRequestRepository caseHandoverRequestRepository;
  private final TeamSessionReadOnlyService teamSessionReadOnlyService;
  private final Clock clock;

  /**
   * Session rooms are created with the private_chat preset, so events_default is 0 and every member
   * may post. A co-access requester sits below that for the lifetime of the grant: they read the
   * case, Synapse refuses anything they send (#200, ADR-002 "read-only co-access").
   */
  private static final int CO_ACCESS_POWER_LEVEL = -1;

  static final int MEMBER_POWER_LEVEL = 0;

  boolean join(
      Session session,
      Consultant requester,
      Consultant previousConsultant,
      AccessType accessType,
      UUID operationId,
      String previousConsultantToken,
      String requesterToken,
      boolean wasMemberBefore) {
    String roomId = session.getMatrixRoomId();
    if (!matrixSynapseService.joinRoom(roomId, requesterToken)) {
      return false;
    }
    registerMatrixJoinRollbackCompensation(
        roomId,
        requester.getMatrixUserId(),
        session.getId(),
        requester.getId(),
        previousConsultant.getMatrixUserId(),
        previousConsultantToken,
        wasMemberBefore);

    // Fail closed: a co-access that could write to the advice seeker must not be granted at all.
    if (accessType == AccessType.CO_ACCESS) {
      var originalPower =
          matrixSynapseService.makeUserReadOnly(
              roomId,
              requester.getMatrixUserId(),
              CO_ACCESS_POWER_LEVEL,
              previousConsultant.getMatrixUserId(),
              previousConsultantToken,
              requesterToken);
      if (originalPower.isEmpty()) {
        throw new InternalServerErrorException(
            "Case handover co-access could not be made read-only");
      }
      if (wasMemberBefore) {
        matrixRepairService.registerPowerRollback(
            roomId,
            requester.getMatrixUserId(),
            session.getId(),
            requester.getId(),
            originalPower.get(),
            session.getOwnershipRevision(),
            operationId);
      }
    }
    return true;
  }

  void revokeOnObjection(CaseHandoverRequest request) {
    if (!removeCoAccessRequesterFromMatrixRoom(request)) {
      throw new InternalServerErrorException("Could not revoke declined Case Handover access");
    }
    registerMatrixRemovalRollbackCompensation(request);
  }

  boolean removeCoAccessRequesterFromMatrixRoom(CaseHandoverRequest request) {
    boolean membershipAdded = Boolean.TRUE.equals(request.getMatrixMembershipAdded());
    try {
      Session accessSession = request.getSession();
      Consultant requester = request.getRequesterConsultant();
      if (accessSession == null || isBlank(accessSession.getMatrixRoomId())) {
        return true;
      }
      if (requester == null || isBlank(requester.getMatrixUserId())) {
        return true;
      }
      String roomId = accessSession.getMatrixRoomId();
      String requesterId = requester.getMatrixUserId();
      boolean anotherGrantStillNeedsAccess =
          membershipAdded
              ? transferMembershipOwnershipToAnotherActiveGrant(request)
              : findAnotherActiveGrant(request).isPresent();
      if (anotherGrantStillNeedsAccess) {
        return true;
      }
      Consultant operator = coAccessOperator(request, accessSession, requester);
      if (operator == null || isBlank(operator.getMatrixUserId())) {
        return false;
      }
      String operatorToken =
          matrixSynapseService.loginAsUserAccessToken(operator.getMatrixUserId());
      if (isBlank(operatorToken)) {
        return false;
      }
      // Undo the read-only level first, also for a requester who is removed below: a stale -1
      // would silence them again whenever they rejoin, even as the case owner. FE#2710: a standing
      // silent member of a case that is read-only for colleagues stays a reader, though.
      int restoredLevel =
          !membershipAdded && teamSessionReadOnlyService.keepsReaderLevel(accessSession, requester)
              ? CO_ACCESS_POWER_LEVEL
              : MEMBER_POWER_LEVEL;
      if (!matrixSynapseService.setUserPowerLevel(
          roomId, requesterId, restoredLevel, operatorToken)) {
        return false;
      }
      if (!membershipAdded) {
        return true;
      }
      var membersBefore = matrixSynapseService.getRoomMembers(roomId);
      if (membersBefore.isEmpty()) {
        return false;
      }
      if (!membersBefore.get().contains(requesterId)) {
        return true;
      }
      if (matrixSynapseService.removeUserFromRoom(roomId, requesterId, operatorToken)) {
        return restoreIfAnotherGrantBecameActive(request, roomId, requesterId);
      }
      boolean absent =
          matrixSynapseService
              .getRoomMembers(roomId)
              .map(members -> !members.contains(requesterId))
              .orElse(false);
      return absent && restoreIfAnotherGrantBecameActive(request, roomId, requesterId);
    } catch (RuntimeException exception) {
      log.warn(
          "Could not reconcile Matrix access for Case Handover request {} ({})",
          request.getId(),
          exception.getClass().getSimpleName());
      return false;
    }
  }

  /**
   * The account that undoes a co-access in Matrix: the case's current owner, who holds the room's
   * owner level. FE#2710: after a later takeover the granting counsellor is a reader in a case that
   * is read-only for colleagues, and their token can no longer change levels or remove anyone. The
   * granting counsellor stays the operator only when the case has no other owner (or the requester
   * owns it now), as before.
   */
  private static Consultant coAccessOperator(
      CaseHandoverRequest request, Session accessSession, Consultant requester) {
    Consultant owner = accessSession.getConsultant();
    if (owner != null
        && !isBlank(owner.getMatrixUserId())
        && !owner.getMatrixUserId().equals(requester.getMatrixUserId())) {
      return owner;
    }
    return request.getPreviousConsultant() != null ? request.getPreviousConsultant() : owner;
  }

  private Optional<CaseHandoverRequest> findAnotherActiveGrant(CaseHandoverRequest request) {
    LocalDateTime now = LocalDateTime.now(clock);
    return caseHandoverRequestRepository
        .findActiveGrantExcluding(
            request.getSession().getId(),
            request.getRequesterConsultant().getId(),
            request.getId(),
            List.of(Status.GRANTED, Status.GRANTED_PENDING_CLIENT_OPTOUT),
            now,
            PageRequest.of(0, 1))
        .stream()
        .findFirst();
  }

  private boolean transferMembershipOwnershipToAnotherActiveGrant(CaseHandoverRequest request) {
    return findAnotherActiveGrant(request)
        .map(
            activeGrant -> {
              if (!Boolean.TRUE.equals(activeGrant.getMatrixMembershipAdded())) {
                activeGrant.setMatrixMembershipAdded(true);
                caseHandoverRequestRepository.save(activeGrant);
              }
              return true;
            })
        .orElse(false);
  }

  private boolean restoreIfAnotherGrantBecameActive(
      CaseHandoverRequest request, String roomId, String requesterId) {
    Optional<CaseHandoverRequest> activeGrant = findAnotherActiveGrant(request);
    if (activeGrant.isEmpty()) {
      return true;
    }
    String requesterToken = matrixSynapseService.loginAsUserAccessToken(requesterId);
    if (!isBlank(requesterToken) && matrixSynapseService.joinRoom(roomId, requesterToken)) {
      activeGrant.get().setMatrixMembershipAdded(true);
      caseHandoverRequestRepository.save(activeGrant.get());
      return true;
    }
    matrixRepairService.enqueueJoin(
        roomId,
        requesterId,
        request.getSession().getId(),
        request.getRequesterConsultant().getId());
    return false;
  }

  /** Restores a handover-created membership if declining consent later rolls the database back. */
  private void registerMatrixRemovalRollbackCompensation(CaseHandoverRequest request) {
    if (!Boolean.TRUE.equals(request.getMatrixMembershipAdded())
        || !TransactionSynchronizationManager.isSynchronizationActive()) {
      return;
    }
    Session session = request.getSession();
    Consultant requester = request.getRequesterConsultant();
    if (session == null
        || requester == null
        || isBlank(session.getMatrixRoomId())
        || isBlank(requester.getMatrixUserId())) {
      return;
    }
    String roomId = session.getMatrixRoomId();
    String requesterId = requester.getMatrixUserId();
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status != TransactionSynchronization.STATUS_ROLLED_BACK) {
              return;
            }
            try {
              String token = matrixSynapseService.loginAsUserAccessToken(requesterId);
              if (isBlank(token) || !matrixSynapseService.joinRoom(roomId, token)) {
                log.error(
                    "Rolled-back Case Handover decline could not restore Matrix membership for session {}",
                    session.getId());
                matrixRepairService.enqueueJoin(
                    roomId, requesterId, session.getId(), requester.getId());
              }
            } catch (RuntimeException exception) {
              log.error(
                  "Rolled-back Case Handover decline could not restore Matrix membership ({})",
                  exception.getClass().getSimpleName());
              matrixRepairService.enqueueJoin(
                  roomId, requesterId, session.getId(), requester.getId());
            }
          }
        });
  }

  /**
   * The Matrix join above runs inside the granting transaction. If that transaction rolls back
   * after the join (session save, notification write or commit failure), the database grant
   * disappears but the Matrix membership would survive. This compensation removes the requester
   * again on rollback - only when the join actually added them, so a counsellor who was already a
   * room member (ADR-002 department membership) is never kicked out of their own room.
   */
  void registerMatrixJoinRollbackCompensation(
      String roomId,
      String requesterId,
      Long sessionId,
      String requesterConsultantId,
      String operatorId,
      String operatorToken,
      boolean wasMemberBefore) {
    if (wasMemberBefore || !TransactionSynchronizationManager.isSynchronizationActive()) {
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status != TransactionSynchronization.STATUS_ROLLED_BACK) {
              return;
            }
            try {
              if (!matrixSynapseService.removeUserFromRoom(roomId, requesterId, operatorToken)) {
                log.error(
                    "Rolled-back Case Handover left Matrix membership for session {}; durable repair queued",
                    sessionId);
                matrixRepairService.enqueueRemoval(
                    roomId, requesterId, operatorId, sessionId, requesterConsultantId);
              }
            } catch (RuntimeException exception) {
              log.error(
                  "Rolled-back Case Handover Matrix cleanup failed; durable repair queued ({})",
                  exception.getClass().getSimpleName());
              matrixRepairService.enqueueRemoval(
                  roomId, requesterId, operatorId, sessionId, requesterConsultantId);
            }
          }
        });
  }
}
