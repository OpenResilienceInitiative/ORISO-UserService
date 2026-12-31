package de.caritas.cob.userservice.api.service;

import static de.caritas.cob.userservice.api.service.CaseHandoverTransitions.accessType;
import static de.caritas.cob.userservice.api.service.CaseHandoverTransitions.hasGrantedAccess;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.CaseHandoverConsentMode;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Status;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.service.CaseHandoverService.CaseHandoverReason;
import de.caritas.cob.userservice.api.service.notification.AskerNotificationChannelPolicy;
import java.time.LocalDateTime;

/** Interpret legacy and tenant reason settings without changing authorization or persistence. */
final class CaseHandoverReasonRules {
  private CaseHandoverReasonRules() {}

  static final String ADVICE_NEEDED = CaseHandoverReasonCodes.ADVICE_REQUESTED;
  static final String TENANT_POLICY_AUTHORITY = "tenant-service-resolved";
  static final int DEFAULT_ADVICE_ACCESS_DURATION_MINUTES = 180;

  static CaseHandoverConsentMode resolveConsent(
      CaseHandoverConsentMode explicit, boolean requested) {
    if (explicit != null) {
      return explicit;
    }
    return requested ? CaseHandoverConsentMode.OPT_IN : CaseHandoverConsentMode.NONE;
  }

  static Integer durationFor(String code, Integer configured) {
    if (!ADVICE_NEEDED.equals(code)) {
      return null;
    }
    return configured == null ? DEFAULT_ADVICE_ACCESS_DURATION_MINUTES : configured;
  }

  static boolean isAccessAllowed(CaseHandoverReason reason) {
    return !Boolean.FALSE.equals(reason.getAccessAllowed());
  }

  static CaseHandoverConsentMode effectiveClientConsent(
      Session session, CaseHandoverReason reason) {
    return session.isAlwaysAskBeforeAdditionalAccess()
            && AskerNotificationChannelPolicy.conversationType(session)
                == ConversationType.AGENCY_COUNSELLING
        ? CaseHandoverConsentMode.OPT_IN
        : effectiveClientConsent(reason);
  }

  static CaseHandoverConsentMode effectiveClientConsent(CaseHandoverReason reason) {
    return resolveConsent(reason.getClientConsent(), reason.isClientConsentRequired());
  }

  static Integer maxAccessDurationMinutes(CaseHandoverReason reason) {
    return durationFor(reason.getCode(), reason.getMaxAccessDurationMinutes());
  }

  static LocalDateTime expiresAt(
      CaseHandoverReason reason, Status status, LocalDateTime grantedAt) {
    return hasGrantedAccess(status) && accessType(reason.getCode()) == AccessType.CO_ACCESS
        ? grantedAt.plusMinutes(maxAccessDurationMinutes(reason))
        : null;
  }

  static Integer validateMaxAccessDuration(String reasonCode, Integer durationMinutes) {
    if (!ADVICE_NEEDED.equals(CaseHandoverReasonCodes.canonical(reasonCode))) {
      return null;
    }
    int duration =
        durationMinutes == null ? DEFAULT_ADVICE_ACCESS_DURATION_MINUTES : durationMinutes;
    if (duration < 15 || duration % 15 != 0) {
      throw new BadRequestException(
          "Advice Needed access duration must be at least 15 minutes in 15-minute steps");
    }
    return duration;
  }
}
