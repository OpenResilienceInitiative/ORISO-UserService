package de.caritas.cob.userservice.api.model;

import de.caritas.cob.userservice.api.service.appointmentcrypto.EncryptedColumn;
import de.caritas.cob.userservice.api.service.appointmentcrypto.FieldEncrypted;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PostLoad;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * An appointment between two counsellors (ORISO-Frontend#2305): no advice seeker and no counselling
 * conversation. It belongs to the private internal chat of the two, which is where they meet for
 * {@code VIDEO} and {@code CHAT}.
 */
@Entity
@Table(
    name = "calendar_colleague_appointment",
    indexes = {
      @Index(
          name = "idx_calendar_colleague_appointment_organizer",
          columnList = "organizer_id, start_time"),
      @Index(
          name = "idx_calendar_colleague_appointment_invitee",
          columnList = "invitee_id, start_time")
    })
@Getter
@Setter
@NoArgsConstructor
public class CalendarColleagueAppointment implements FieldEncrypted {

  public enum Status {
    /** Waits for the invited counsellor. */
    PENDING,
    CONFIRMED,
    DECLINED,
    CANCELLED
  }

  private static final List<EncryptedColumn<?>> ENCRYPTED =
      List.of(
          EncryptedColumn.<CalendarColleagueAppointment>instant(
              "start_time",
              "storedStartTime",
              "startTimeEncrypted",
              CalendarColleagueAppointment::getStartTime,
              (e, v) -> e.startTime = v),
          EncryptedColumn.<CalendarColleagueAppointment>instant(
              "end_time",
              "storedEndTime",
              "endTimeEncrypted",
              CalendarColleagueAppointment::getEndTime,
              (e, v) -> e.endTime = v),
          EncryptedColumn.<CalendarColleagueAppointment, SessionAppointment.Kind>enumerated(
                  "kind",
                  "storedKind",
                  "kindEncrypted",
                  SessionAppointment.Kind.class,
                  CalendarColleagueAppointment::getKind,
                  (e, v) -> e.kind = v)
              .required());

  @Id
  @GeneratedValue(strategy = GenerationType.UUID)
  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(columnDefinition = "char(36)")
  private UUID id;

  @Column(name = "organizer_id", length = 36, nullable = false)
  private String organizerId;

  @Column(name = "invitee_id", length = 36, nullable = false)
  private String inviteeId;

  /** The internal chat of the two; kept when the chat is gone, the appointment still stands. */
  @Column(name = "chat_id")
  private Long chatId;

  @Column(name = "matrix_room_id")
  private String matrixRoomId;

  @Transient private Instant startTime;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "start_time")
  private Instant storedStartTime;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "start_time_enc", length = 96)
  private byte[] startTimeEncrypted;

  @Transient private Instant endTime;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "end_time")
  private Instant storedEndTime;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "end_time_enc", length = 96)
  private byte[] endTimeEncrypted;

  @Transient private SessionAppointment.Kind kind;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Enumerated(EnumType.STRING)
  @Column(name = "kind", length = 16)
  private SessionAppointment.Kind storedKind;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "kind_enc", length = 96)
  private byte[] kindEncrypted;

  @Enumerated(EnumType.STRING)
  @Column(length = 16, nullable = false)
  private Status status;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @jakarta.persistence.ElementCollection
  @jakarta.persistence.CollectionTable(
      name = "calendar_attendee",
      joinColumns = @jakarta.persistence.JoinColumn(name = "appointment_id"))
  // Liquibase fk_calendar_attendee cascades too; this keeps the H2 test schema equal.
  @org.hibernate.annotations.OnDelete(action = org.hibernate.annotations.OnDeleteAction.CASCADE)
  @jakarta.persistence.MapKeyColumn(name = "consultant_id", length = 36)
  @Enumerated(EnumType.STRING)
  @Column(name = "status", length = 16)
  private java.util.Map<String, Status> attendees = new java.util.LinkedHashMap<>();

  /** Existing single invitations remain readable without rewriting historical rows. */
  public java.util.Map<String, Status> answers() {
    return attendees.isEmpty() ? java.util.Map.of(inviteeId, status) : attendees;
  }

  public Status statusFor(String viewer) {
    return answers().getOrDefault(viewer, status);
  }

  public void summarize() {
    if (attendees.size() == 1) status = attendees.get(inviteeId);
    else if (attendees.containsValue(Status.PENDING)) status = Status.PENDING;
    else if (attendees.containsValue(Status.CONFIRMED)) status = Status.CONFIRMED;
    // Nobody waits and nobody comes: every invitee declined.
    else status = Status.DECLINED;
  }

  /**
   * Takes one invitee out of an appointment shared with other invitees, as when their account is
   * deleted: the appointment stands for the others, and a cancelled one stays cancelled.
   */
  public void removeAttendee(String consultantId) {
    attendees.remove(consultantId);
    if (consultantId.equals(inviteeId)) inviteeId = attendees.keySet().iterator().next();
    if (status != Status.CANCELLED) summarize();
  }

  public boolean involves(String consultantId) {
    return organizerId.equals(consultantId) || answers().containsKey(consultantId);
  }

  /** The counsellor on the other side, seen from {@code consultantId}. */
  public String otherThan(String consultantId) {
    return organizerId.equals(consultantId) ? inviteeId : organizerId;
  }

  /** The data key the values are sealed with; empty while they are stored in plaintext. */
  @Setter(AccessLevel.NONE)
  @Column(name = "key_tenant_id")
  private Long keyTenantId;

  @Setter(AccessLevel.NONE)
  @Column(name = "key_version")
  private Integer keyVersion;

  public void setStartTime(Instant startTime) {
    startTime = EncryptedColumn.atStoredPrecision(startTime);
    this.startTime = startTime;
    this.storedStartTime = startTime;
  }

  public void setEndTime(Instant endTime) {
    endTime = EncryptedColumn.atStoredPrecision(endTime);
    this.endTime = endTime;
    this.storedEndTime = endTime;
  }

  public void setKind(SessionAppointment.Kind kind) {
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
    return TenantContext.getCurrentTenant();
  }

  @Override
  public List<EncryptedColumn<?>> encryptedColumns() {
    return ENCRYPTED;
  }
}
