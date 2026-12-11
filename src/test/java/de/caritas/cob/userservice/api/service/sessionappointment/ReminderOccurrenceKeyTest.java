package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ReminderOccurrenceKeyTest {
  @Test
  void replicasAgreeButTheAppointmentAndTimeAloneCannotReproduceTheKey() {
    var appointment = UUID.randomUUID();
    var start = Instant.parse("2026-12-10T12:15:00Z");
    var signer = new ReminderOccurrenceKey("shared-test-key");
    var key = signer.forStart(appointment, start);
    assertThat(new ReminderOccurrenceKey("shared-test-key").forStart(appointment, start))
        .isEqualTo(key);
    assertThat(new ReminderOccurrenceKey("another-test-key").forStart(appointment, start))
        .isNotEqualTo(key);
    assertThat(signer.forStart(UUID.randomUUID(), start)).isNotEqualTo(key);
    assertThat(signer.forStart(appointment, start.plusSeconds(60))).isNotEqualTo(key);
    assertThatThrownBy(() -> new ReminderOccurrenceKey(" "))
        .isInstanceOf(IllegalStateException.class);
  }
}
