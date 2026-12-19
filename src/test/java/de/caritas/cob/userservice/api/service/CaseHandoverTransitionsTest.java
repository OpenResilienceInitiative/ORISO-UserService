package de.caritas.cob.userservice.api.service;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Status;
import java.time.LocalDateTime;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CaseHandoverTransitionsTest {
  private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 17, 12, 0);

  @ParameterizedTest
  @CsvSource({
    "GRANTED, CO_ACCESS, 0, true",
    "GRANTED_PENDING_CLIENT_OPTOUT, CO_ACCESS, -1, true",
    "GRANTED, , 0, true",
    "GRANTED, TAKEOVER, -1, false",
    "GRANTED, CO_ACCESS, 1, false",
    "WITHDRAWN, CO_ACCESS, -1, false"
  })
  void expiryRechecksTheLockedGrantIncludingLegacyAdviceAndExtensions(
      Status status, AccessType type, int remainingSeconds, boolean due) {
    var grant =
        CaseHandoverRequest.builder()
            .status(status)
            .reasonCode("COUNSELLOR_ASKED_FOR_ADVICE")
            .accessType(type)
            .expiresAt(NOW.plusSeconds(remainingSeconds))
            .auditOutcome("original")
            .build();

    assertThat(CaseHandoverTransitions.expireIfDue(grant, NOW)).isEqualTo(due);
    if (due) {
      assertThat(grant.getStatus()).isEqualTo(Status.EXPIRED);
      assertThat(grant.getAuditOutcome()).isEqualTo("ACCESS_EXPIRED");
      assertThat(grant.getResolvedAt()).isEqualTo(NOW);
      assertThat(CaseHandoverTransitions.expireIfDue(grant, NOW.plusMinutes(1))).isFalse();
      assertThat(grant.getResolvedAt()).isEqualTo(NOW);
    } else {
      assertThat(grant.getStatus()).isEqualTo(status);
      assertThat(grant.getAuditOutcome()).isEqualTo("original");
      assertThat(grant.getResolvedAt()).isNull();
    }
  }
}
