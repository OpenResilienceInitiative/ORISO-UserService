package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * A blocker a counsellor saved over a confirmed 1:1 appointment (ADR-020, ORISO-UserService#1000).
 * Saving the blocker never removes the appointment; it opens this conflict, and the counsellor has
 * until the deadline to move or cancel one of the two. An open conflict whose deadline passed
 * cancels the appointment once. The row stays with its reason: it is the record of why an
 * appointment was called off.
 *
 * <p>It holds no time of the appointment, which is stored encrypted (ADR-042 §4): the deadline is
 * worked out from the appointment's start whenever it is needed.
 */
@Entity
@Table(
    name = "calendar_conflict",
    indexes = {
      @Index(name = "idx_calendar_conflict_status", columnList = "status"),
      @Index(name = "idx_calendar_conflict_consultant", columnList = "consultant_id, status"),
      @Index(name = "idx_calendar_conflict_blocker", columnList = "blocker_id")
    })
@Getter
@Setter
@NoArgsConstructor
public class CalendarConflict {

  public enum Status {
    OPEN,
    RESOLVED,
    AUTO_CANCELLED
  }

  /** Why a conflict was closed. */
  public enum Reason {
    BLOCKER_REMOVED,
    NO_LONGER_OVERLAPPING,
    APPOINTMENT_NOT_SCHEDULED,
    /** The case went to another counsellor; the blocker is no longer the responsible one's. */
    COUNSELLOR_CHANGED,
    /**
     * The appointment started before the conflict was settled; a past meeting is never cancelled.
     */
    APPOINTMENT_STARTED,
    DEADLINE_PASSED
  }

  /** One week (product decision in the issue). */
  public static final int DEFAULT_RESOLVE_WITHIN_MINUTES = 7 * 24 * 60;

  public static final int MIN_RESOLVE_WITHIN_MINUTES = 15;

  /** An appointment is never called off later than this before its start. */
  public static final Duration LATEST_BEFORE_START = Duration.ofMinutes(15);

  @Id
  @GeneratedValue(strategy = GenerationType.UUID)
  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(columnDefinition = "char(36)")
  private UUID id;

  @Column(name = "consultant_id", length = 36, nullable = false)
  private String consultantId;

  @Column(name = "tenant_id")
  private Long tenantId;

  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(name = "blocker_id", columnDefinition = "char(36)", nullable = false)
  private UUID blockerId;

  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(name = "appointment_id", columnDefinition = "char(36)", nullable = false)
  private UUID appointmentId;

  @Enumerated(EnumType.STRING)
  @Column(length = 16, nullable = false)
  private Status status;

  @Enumerated(EnumType.STRING)
  @Column(length = 32)
  private Reason reason;

  /** The counsellor's setting when the conflict was found; a later change does not move it. */
  @Column(name = "resolve_within_minutes", nullable = false)
  private int resolveWithinMinutes;

  @Column(name = "create_date", nullable = false)
  private Instant createDate;

  @Column(name = "close_date")
  private Instant closeDate;

  /**
   * When an unresolved conflict cancels the appointment: the configured time after the conflict was
   * found, but never later than 15 minutes before the appointment starts.
   */
  public Instant deadline(Instant appointmentStart) {
    return deadline(createDate, resolveWithinMinutes, appointmentStart);
  }

  public static Instant deadline(Instant created, int withinMinutes, Instant appointmentStart) {
    var configured = created.plus(Duration.ofMinutes(withinMinutes));
    var latest = appointmentStart.minus(LATEST_BEFORE_START);
    return configured.isBefore(latest) ? configured : latest;
  }

  public void close(Status closed, Reason why, Instant now) {
    this.status = closed;
    this.reason = why;
    this.closeDate = now;
  }
}
