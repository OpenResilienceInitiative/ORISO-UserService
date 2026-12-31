package de.caritas.cob.userservice.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.caritas.cob.userservice.api.model.CaseHandoverConsentMode;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Status;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CaseHandoverGrantRulesTest {
  private static final String LEGACY = "COUNSELLOR_ASKED_FOR_ADVICE";
  private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 21, 12, 0);

  @ParameterizedTest
  @CsvSource({
    "GRANTED, , 1, true",
    "GRANTED_PENDING_CLIENT_OPTOUT, CO_ACCESS, 0, false",
    "GRANTED, CO_ACCESS, -1, false",
    "GRANTED, TAKEOVER, 1, false",
    "GRANTED, CO_ACCESS, , true",
    "WITHDRAWN, CO_ACCESS, 1, false"
  })
  void liveCoAccessUsesExplicitTypeBeforeLegacyReason(
      Status status, AccessType type, Integer seconds, boolean live) {
    var grant =
        CaseHandoverRequest.builder()
            .reasonCode(LEGACY)
            .accessType(type)
            .status(status)
            .expiresAt(seconds == null ? null : NOW.plusSeconds(seconds))
            .build();
    assertThat(CaseHandoverTransitions.isLiveCoAccess(grant, NOW)).isEqualTo(live);
  }

  @Test
  void legacyPolicyResolvesConsentBeforeBooleanAndUsesDefaultDuration() {
    var reason =
        CaseHandoverService.CaseHandoverReason.builder()
            .code(CaseHandoverReasonCodes.canonical(LEGACY))
            .clientConsentRequired(true)
            .clientConsent(CaseHandoverConsentMode.NONE)
            .build();
    assertThat(CaseHandoverReasonRules.effectiveClientConsent(reason))
        .isEqualTo(CaseHandoverConsentMode.NONE);
    assertThat(CaseHandoverReasonRules.maxAccessDurationMinutes(reason)).isEqualTo(180);
    assertThat(CaseHandoverReasonRules.expiresAt(reason, Status.GRANTED, NOW))
        .isEqualTo(NOW.plusHours(3));
    assertThat(CaseHandoverReasonRules.expiresAt(reason, Status.PENDING_CLIENT_CONSENT, NOW))
        .isNull();
    assertThatThrownBy(() -> CaseHandoverReasonRules.validateMaxAccessDuration(LEGACY, 16))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException.class);
  }
}
