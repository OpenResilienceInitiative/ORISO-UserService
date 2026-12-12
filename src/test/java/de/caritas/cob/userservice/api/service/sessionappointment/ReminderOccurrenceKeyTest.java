package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ReminderOccurrenceKeyTest {
  @Test
  void pinningTheExistingKeyKeepsClaimAndFeedIdentityWhenStatisticsRotate() {
    var appointment = UUID.fromString("898add42-140c-4734-8574-6cb4240cdaaa");
    var start = Instant.parse("2026-12-10T12:15:00.123456Z");
    var legacy = configured("initial-statistics-key", "", false);
    var rotated = configured("rotated-statistics-key", "initial-statistics-key", true);
    assertThat(rotated.forClaim(appointment, start)).isEqualTo(legacy.forClaim(appointment, start));
    assertThat(rotated.forStart(appointment, start)).isEqualTo(legacy.forStart(appointment, start));
    assertThat(rotated.forClaim(appointment, start.plusNanos(1000)))
        .isNotEqualTo(legacy.forClaim(appointment, start));
  }

  private static ReminderOccurrenceKey configured(
      String statistics, String pinned, boolean opaque) {
    try (var context =
        new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
      org.springframework.boot.test.util.TestPropertyValues.of(
              "statistics.message-count.hmac-secret=" + statistics,
              "personal.reminder.hmac-secret=" + pinned,
              "personal.reminder.opaque-claims-enabled=" + opaque)
          .applyTo(context);
      context.register(ReminderOccurrenceKey.class);
      context.refresh();
      return context.getBean(ReminderOccurrenceKey.class);
    }
  }

  @Test
  void opaqueClaimsRequireAPinnedSecretAndEncryptionRequiresOpaqueClaims() {
    assertThatThrownBy(() -> new ReminderOccurrenceKey("statistics", "", true, false))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> new ReminderOccurrenceKey("statistics", "pinned", false, true))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void replicasAgreeButTheAppointmentAndTimeAloneCannotReproduceTheKey() {
    var appointment = UUID.randomUUID();
    var start = Instant.parse("2026-12-10T12:15:00Z");
    var signer = new ReminderOccurrenceKey("shared-test-key", "", false, false);
    var key = signer.forStart(appointment, start);
    assertThat(
            new ReminderOccurrenceKey("shared-test-key", "", false, false)
                .forStart(appointment, start))
        .isEqualTo(key);
    assertThat(
            new ReminderOccurrenceKey("another-test-key", "", false, false)
                .forStart(appointment, start))
        .isNotEqualTo(key);
    assertThat(signer.forStart(UUID.randomUUID(), start)).isNotEqualTo(key);
    assertThat(signer.forStart(appointment, start.plusSeconds(60))).isNotEqualTo(key);
    assertThatThrownBy(() -> new ReminderOccurrenceKey(" ", "", false, false))
        .isInstanceOf(IllegalStateException.class);
  }
}
