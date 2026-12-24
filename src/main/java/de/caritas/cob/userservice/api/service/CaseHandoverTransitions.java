package de.caritas.cob.userservice.api.service;

import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.model.CaseHandoverConsentMode;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Direction;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Status;
import java.time.LocalDateTime;

/**
 * Status and audit rules for requests already authorized by the caller. No I/O. Locking, checking
 * current policy and membership, and persisting a change belong to the surrounding transaction.
 */
final class CaseHandoverTransitions {
  static final String OUTCOME_ACCESS_GRANTED = "ACCESS_GRANTED";
  static final String OUTCOME_NOT_REQUESTED = "NOT_REQUESTED";

  private CaseHandoverTransitions() {}

  record Decision(Status status, String auditOutcome) {
    void applyTo(CaseHandoverRequest request) {
      request.setStatus(status);
      request.setAuditOutcome(auditOutcome);
    }
  }

  /** A direct request and an accepted offer enter the same state for the same consent rule. */
  static Decision forConsent(CaseHandoverConsentMode consent) {
    return switch (consent) {
      case OPT_IN -> new Decision(Status.PENDING_CLIENT_CONSENT, "PENDING_CLIENT_CONSENT");
      case OPT_OUT ->
          new Decision(
              Status.GRANTED_PENDING_CLIENT_OPTOUT, "ACCESS_GRANTED_PENDING_CLIENT_OPTOUT");
      case NONE -> new Decision(Status.GRANTED, OUTCOME_ACCESS_GRANTED);
    };
  }

  /** A retry changes nothing, so the caller also skips the save and timeline notifications. */
  static boolean withdraw(CaseHandoverRequest request, LocalDateTime now) {
    if (request.getStatus() == Status.WITHDRAWN) {
      return false;
    }
    boolean pull = request.getDirection() == Direction.PULL;
    Status pending = pull ? Status.PENDING : Status.PENDING_RECIPIENT_ACCEPTANCE;
    if (request.getStatus() != pending && request.getStatus() != Status.PENDING_CLIENT_CONSENT) {
      throw new ConflictException(
          pull
              ? "This case handover request was already decided"
              : "This case handover offer was already decided");
    }
    request.setStatus(Status.WITHDRAWN);
    request.setAuditOutcome(pull ? "ACCESS_REQUEST_WITHDRAWN" : "OFFER_WITHDRAWN");
    request.setResolvedAt(now);
    return true;
  }

  /** Recheck the locked row after Matrix removal. An extended grant may no longer be due. */
  static boolean expireIfDue(CaseHandoverRequest request, LocalDateTime now) {
    if (!isExpiredCoAccess(
        request.getStatus(), effectiveAccessType(request), request.getExpiresAt(), now)) {
      return false;
    }
    request.setStatus(Status.EXPIRED);
    request.setAuditOutcome("ACCESS_EXPIRED");
    request.setResolvedAt(now);
    return true;
  }

  static AccessType accessType(String reasonCode) {
    return CaseHandoverReasonCodes.ADVICE_REQUESTED.equals(
            CaseHandoverReasonCodes.canonical(reasonCode))
        ? AccessType.CO_ACCESS
        : AccessType.TAKEOVER;
  }

  static AccessType effectiveAccessType(CaseHandoverRequest request) {
    return effectiveAccessType(request.getAccessType(), request.getReasonCode());
  }

  static AccessType effectiveAccessType(AccessType recordedType, String reasonCode) {
    return recordedType != null ? recordedType : accessType(reasonCode);
  }

  static boolean hasGrantedAccess(Status status) {
    return status == Status.GRANTED || status == Status.GRANTED_PENDING_CLIENT_OPTOUT;
  }

  /** Request and repair share time boundaries. Repair can also honor a newer, ended grant. */
  static boolean isLiveCoAccess(CaseHandoverRequest request, LocalDateTime now) {
    return effectiveAccessType(request) == AccessType.CO_ACCESS && hasUnexpiredGrant(request, now);
  }

  static boolean hasUnexpiredGrant(CaseHandoverRequest request, LocalDateTime now) {
    return hasGrantedAccess(request.getStatus()) && !due(request.getExpiresAt(), now);
  }

  private static boolean due(LocalDateTime expiresAt, LocalDateTime now) {
    return expiresAt != null && !expiresAt.isAfter(now);
  }

  static boolean isExpiredCoAccess(
      Status status, AccessType accessType, LocalDateTime expiresAt, LocalDateTime now) {
    return hasGrantedAccess(status) && accessType == AccessType.CO_ACCESS && due(expiresAt, now);
  }
}
