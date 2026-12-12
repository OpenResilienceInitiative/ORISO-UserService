package de.caritas.cob.userservice.api.model;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.service.appointmentcrypto.BlockerFingerprint;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * With appointment encryption on, a blocker a one-off was released over is kept as a keyed
 * fingerprint, never as plaintext times (ADR-042 §4, review on #1884).
 */
class CalendarConsultationOnceBlockerTest {

  private static final Instant START = Instant.parse("2026-12-09T10:00:00Z");
  private static final Instant END = Instant.parse("2026-12-09T11:00:00Z");

  private final BlockerFingerprint fingerprint = BlockerFingerprint.withKey(new byte[32]);

  @Test
  void withAFingerprintNoTimesShouldBeStored() {
    var kept = CalendarConsultationOnceBlocker.of(blocker(), fingerprint);

    assertThat(kept.getStartTime()).isNull();
    assertThat(kept.getEndTime()).isNull();
    assertThat(kept.getFingerprint()).hasSize(32);
  }

  @Test
  void theUnmovedBlockerShouldMatchAndAMovedOneNot() {
    var blocker = blocker();
    var kept = CalendarConsultationOnceBlocker.of(blocker, fingerprint);
    var id = blocker.getId().toString();

    assertThat(kept.isUnchanged(id, START, END, fingerprint)).isTrue();
    assertThat(kept.isUnchanged(id, START.plusSeconds(1800), END, fingerprint)).isFalse();
    assertThat(kept.isUnchanged(id, START, END, BlockerFingerprint.withKey(new byte[] {1})))
        .as("another master key: the blocker takes its time again")
        .isFalse();
    assertThat(kept.isUnchanged(id, START, END, null))
        .as("encryption switched off again: fail safe")
        .isFalse();
  }

  @Test
  void withoutEncryptionTheTimesShouldBeKeptAsToday() {
    var blocker = blocker();
    var kept = CalendarConsultationOnceBlocker.of(blocker, null);

    assertThat(kept.getStartTime()).isEqualTo(START);
    assertThat(kept.getFingerprint()).isNull();
    assertThat(kept.isUnchanged(blocker.getId().toString(), START, END, null)).isTrue();
  }

  private static CalendarBlocker blocker() {
    var blocker = new CalendarBlocker();
    blocker.setId(UUID.randomUUID());
    blocker.setStartTime(START);
    blocker.setEndTime(END);
    return blocker;
  }
}
