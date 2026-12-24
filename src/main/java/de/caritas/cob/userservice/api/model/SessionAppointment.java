package de.caritas.cob.userservice.api.model;

import de.caritas.cob.userservice.api.service.appointmentcrypto.EncryptedColumn;
import de.caritas.cob.userservice.api.service.appointmentcrypto.FieldEncrypted;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PostLoad;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.GenericGenerator;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.hibernate.type.SqlTypes;

/**
 * A 1:1 appointment of one conversation (ADR-020). Owned by UserService alone. Holds times and
 * references only. Start, end and kind are stored encrypted while appointment encryption is on
 * (ADR-042 §4, UserService#1880): the database neither compares nor sorts them, every query selects
 * by the other columns and filters the times in memory.
 */
@Entity
@Table(name = "session_appointment")
@Getter
@Setter
@NoArgsConstructor
public class SessionAppointment implements FieldEncrypted {

  /**
   * {@link #statConsultantId} of an appointment counted for a counsellor who has since been deleted
   * (UserService#1880): it is in no counter and, unlike a row marked without a counsellor, not
   * counted live for whoever holds the conversation now, so deleting a counsellor never moves their
   * appointments into a colleague's statistics. Not a counsellor id: those are UUIDs.
   */
  public static final String DELETED_COUNSELLOR = "deleted";

  /**
   * REQUESTED: an advice seeker's booking that waits for the counsellor (ORISO-Frontend#2287); it
   * takes the time like a scheduled one. Confirmed it is SCHEDULED, declined DECLINED. A request
   * nobody answered by its start is declined automatically (Frank, 17 Nov 2026).
   */
  public enum Status {
    SCHEDULED,
    CANCELLED,
    REQUESTED,
    DECLINED
  }

  /** How the appointment takes place (ADR-032); null on rows made before the kind existed. */
  public enum Kind {
    ONSITE,
    VIDEO,
    PHONE,
    CHAT
  }

  @Id
  @GeneratedValue(generator = "UUID")
  @GenericGenerator(name = "UUID", strategy = "org.hibernate.id.UUIDGenerator")
  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(columnDefinition = "char(36)")
  private UUID id;

  /**
   * The conversation. Empty only for the appointment of a direct invitation nobody opened yet
   * (ORISO-Frontend#2252): the first person who opens it creates the appointment conversation.
   */
  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(
      name = "session_id",
      foreignKey = @ForeignKey(name = "fk_session_appointment_session"))
  @OnDelete(action = OnDeleteAction.CASCADE)
  private Session session;

  private static final List<EncryptedColumn<?>> ENCRYPTED =
      List.of(
          EncryptedColumn.<SessionAppointment>instant(
              "start_time",
              "storedStartTime",
              "startTimeEncrypted",
              SessionAppointment::getStartTime,
              (a, v) -> a.startTime = v),
          EncryptedColumn.<SessionAppointment>instant(
              "end_time",
              "storedEndTime",
              "endTimeEncrypted",
              SessionAppointment::getEndTime,
              (a, v) -> a.endTime = v),
          EncryptedColumn.<SessionAppointment, Kind>enumerated(
              "kind",
              "storedKind",
              "kindEncrypted",
              Kind.class,
              SessionAppointment::getKind,
              (a, v) -> a.kind = v));

  @Transient private Instant startTime;

  @Transient private Instant endTime;

  @Transient private Kind kind;

  /** Plaintext; written only while encryption is off. Dropped in a later release. */
  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "start_time")
  private Instant storedStartTime;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "end_time")
  private Instant storedEndTime;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Enumerated(EnumType.STRING)
  @Column(name = "kind", length = 16)
  private Kind storedKind;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "start_time_enc", length = 96)
  private byte[] startTimeEncrypted;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "end_time_enc", length = 96)
  private byte[] endTimeEncrypted;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "kind_enc", length = 96)
  private byte[] kindEncrypted;

  /** The data key the values are sealed with; empty while they are stored in plaintext. */
  @Setter(AccessLevel.NONE)
  @Column(name = "key_tenant_id")
  private Long keyTenantId;

  @Setter(AccessLevel.NONE)
  @Column(name = "key_version")
  private Integer keyVersion;

  @Enumerated(EnumType.STRING)
  @Column(length = 16, nullable = false)
  private Status status;

  /** A request declined automatically because nobody answered it by its start (#2287). */
  @Column(name = "auto_declined", nullable = false)
  private boolean autoDeclined;

  /**
   * The conversation notice of an automatic decline is still to be posted. The backend holds no
   * room keys, so the first participant's client that sees the flag claims and posts it.
   */
  @Column(name = "notice_pending", nullable = false)
  private boolean noticePending;

  /**
   * The appointment is counted in the counsellor statistics' counters (ADR-042 §3,
   * UserService#1880): a scheduled one once it has ended, a cancelled one at once. Until then the
   * statistics count the row itself.
   */
  @Column(name = "stat_recorded", nullable = false)
  private boolean statRecorded;

  /**
   * The id of the counsellor the appointment was counted for; null when it is in no counsellor's
   * counters. A retraction takes it from this counsellor's counter, also after the conversation
   * moved to another counsellor. The id, not the statistics pseudonym: beside the session the
   * pseudonym would map to its counsellor (UserService#1027), the id reveals nothing the session
   * does not already show. Replaced by {@link #DELETED_COUNSELLOR} when the counsellor is deleted.
   */
  @Column(name = "stat_consultant_id", length = 36)
  private String statConsultantId;

  /**
   * When the statistics recorder first held the appointment back because its tenant's statistics
   * switch could not be read; null when it never was, and cleared once it is counted. The retention
   * purge deletes an uncounted appointment only after it has been held back for the statistics
   * grace period (ADR-042, UserService#1880). Processing metadata, no personal data.
   */
  @Column(name = "stat_held_since")
  private Instant statHeldSince;

  /**
   * When the message broker confirmed the {@code session.interaction} lifecycle event of the ended
   * appointment (ORISO-UserService#1837), or when it was passed over because it had ended before
   * the announcement's lookback; empty while it is neither, and cleared when the start or end
   * changes. Processing metadata, not encrypted: the announcement selects its candidates by it, as
   * the end itself is encrypted (ADR-042 §4).
   */
  @Column(name = "interaction_announced_at")
  private Instant interactionAnnouncedAt;

  /**
   * The id of the lifecycle event this ended appointment still owes, or was announced with. Set
   * together with {@link #interactionRetryAt} before the first attempt, so an event the broker did
   * not take is sent again, with the same id each time.
   */
  @Column(name = "interaction_event_id", length = 36)
  private String interactionEventId;

  /**
   * When the owed event may be sent (again). A replica moves it ahead before it sends, so no other
   * one sends the event at the same time.
   */
  @Column(name = "interaction_retry_at")
  private Instant interactionRetryAt;

  private void clearInteractionAnnouncement() {
    this.interactionAnnouncedAt = null;
    this.interactionEventId = null;
    this.interactionRetryAt = null;
  }

  /**
   * Also marks the row changed, so the next flush seals the new value. A moved appointment is
   * announced again once it has ended at its new time (#1837).
   */
  public void setStartTime(Instant startTime) {
    startTime = EncryptedColumn.atStoredPrecision(startTime);
    if (!Objects.equals(this.startTime, startTime)) {
      clearInteractionAnnouncement();
    }
    this.startTime = startTime;
    this.storedStartTime = startTime;
  }

  public void setEndTime(Instant endTime) {
    endTime = EncryptedColumn.atStoredPrecision(endTime);
    if (!Objects.equals(this.endTime, endTime)) {
      clearInteractionAnnouncement();
    }
    this.endTime = endTime;
    this.storedEndTime = endTime;
  }

  public void setKind(Kind kind) {
    this.kind = kind;
    this.storedKind = kind;
  }

  @PostLoad
  void loadStoredValues() {
    startTime = storedStartTime;
    endTime = storedEndTime;
    kind = storedKind;
  }

  @Override
  public String cryptoRowId() {
    return String.valueOf(id);
  }

  @Override
  public Long cryptoTenantId() {
    return session != null ? session.getTenantId() : TenantContext.getCurrentTenant();
  }

  @Override
  public List<EncryptedColumn<?>> encryptedColumns() {
    return ENCRYPTED;
  }
}
