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
 * Time a counsellor is not available (ADR-032). {@link Source#ORISO} is a blocker the counsellor
 * entered here, optionally with a note and as part of a series; {@link Source#EXTERNAL} is a busy
 * time imported from the counsellor's own calendar, of which only start and end are kept.
 */
@Entity
@Table(
    name = "calendar_blocker",
    indexes =
        @Index(
            name = "idx_calendar_blocker_consultant_start",
            columnList = "consultant_id, start_time"))
@Getter
@Setter
@NoArgsConstructor
public class CalendarBlocker implements FieldEncrypted {

  public enum Source {
    ORISO,
    EXTERNAL
  }

  private static final List<EncryptedColumn<?>> ENCRYPTED =
      List.of(
          EncryptedColumn.<CalendarBlocker>instant(
              "start_time",
              "storedStartTime",
              "startTimeEncrypted",
              CalendarBlocker::getStartTime,
              (e, v) -> e.startTime = v),
          EncryptedColumn.<CalendarBlocker>instant(
              "end_time",
              "storedEndTime",
              "endTimeEncrypted",
              CalendarBlocker::getEndTime,
              (e, v) -> e.endTime = v),
          EncryptedColumn.<CalendarBlocker>text(
              "note",
              "storedNote",
              "noteEncrypted",
              CalendarBlocker::getNote,
              (e, v) -> e.note = v));

  @Id
  @GeneratedValue(strategy = GenerationType.UUID)
  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(columnDefinition = "char(36)")
  private UUID id;

  @Column(name = "consultant_id", length = 36, nullable = false)
  private String consultantId;

  @Column(name = "tenant_id")
  private Long tenantId;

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

  @Column(name = "all_day", nullable = false)
  private boolean allDay;

  @Transient private String note;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "note", length = 255)
  private String storedNote;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "note_enc", length = 1100)
  private byte[] noteEncrypted;

  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(name = "series_id", columnDefinition = "char(36)")
  private UUID seriesId;

  @Enumerated(EnumType.STRING)
  @Column(length = 16, nullable = false)
  private Source source;

  @Column(name = "create_date", nullable = false)
  private Instant createDate;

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

  public void setNote(String note) {
    this.note = note;
    this.storedNote = note;
  }

  @PostLoad
  void loadStoredValues() {
    startTime = storedStartTime;
    endTime = storedEndTime;
    note = storedNote;
  }

  @Override
  public String cryptoRowId() {
    return String.valueOf(id);
  }

  @Override
  public Long cryptoTenantId() {
    return tenantId != null ? tenantId : TenantContext.getCurrentTenant();
  }

  @Override
  public List<EncryptedColumn<?>> encryptedColumns() {
    return ENCRYPTED;
  }
}
