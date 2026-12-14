package de.caritas.cob.userservice.api.model;

import de.caritas.cob.userservice.api.service.appointmentcrypto.BlockerFingerprint;
import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * One of the counsellor's own blockers a one-off Sprechstunde was released over
 * (ORISO-Frontend#2494): the blocker as it was when the counsellor confirmed releasing the one-off
 * over it. Only such a blocker gives way to the one-off; a blocker entered later, or this one moved
 * since, still takes the time.
 */
@Embeddable
@Getter
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode
public class CalendarConsultationOnceBlocker {

  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(name = "blocker_id", columnDefinition = "char(36)", nullable = false)
  private UUID blockerId;

  /** Plaintext, only while appointment encryption is off. */
  @Column(name = "start_time")
  private Instant startTime;

  @Column(name = "end_time")
  private Instant endTime;

  /** With appointment encryption on: the keyed fingerprint instead of the times. */
  @Column(name = "fingerprint", length = 32)
  private byte[] fingerprint;

  /**
   * The blocker as it is now, in the precision the database keeps: as a fingerprint when one is
   * given (encryption on), else as its times.
   */
  public static CalendarConsultationOnceBlocker of(
      CalendarBlocker blocker, BlockerFingerprint fingerprint) {
    if (fingerprint != null) {
      return new CalendarConsultationOnceBlocker(
          blocker.getId(),
          null,
          null,
          fingerprint.of(blocker.getId().toString(), blocker.getStartTime(), blocker.getEndTime()));
    }
    return new CalendarConsultationOnceBlocker(
        blocker.getId(), micros(blocker.getStartTime()), micros(blocker.getEndTime()), null);
  }

  /** Whether the blocker [start, end) of this id is this one, unmoved. */
  public boolean isUnchanged(
      String id, Instant start, Instant end, BlockerFingerprint fingerprintOfNow) {
    if (!blockerId.toString().equals(id)) {
      return false;
    }
    if (fingerprint != null) {
      return fingerprintOfNow != null
          && java.security.MessageDigest.isEqual(fingerprint, fingerprintOfNow.of(id, start, end));
    }
    return startTime != null && startTime.equals(micros(start)) && endTime.equals(micros(end));
  }

  private static Instant micros(Instant instant) {
    return instant.truncatedTo(ChronoUnit.MICROS);
  }
}
