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
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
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
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;
import org.hibernate.type.SqlTypes;

/**
 * A counsellor's proposal to move a colleague's 1:1 appointment (ADR-032, move proposals v1). The
 * colleague whose conversation it is decides. Times and references only: no asker, no content.
 *
 * <p>{@code entryStart} and {@code entryEnd} keep the appointment's time when the proposal was
 * made: once the appointment has another time, the proposal is void. The row goes with its
 * appointment, and with the account of either counsellor.
 */
@Entity
@Table(
    name = "calendar_move_proposal",
    indexes = {
      @Index(name = "idx_calendar_move_proposal_approver", columnList = "approver_id, status"),
      @Index(name = "idx_calendar_move_proposal_proposer", columnList = "proposer_id, status"),
      @Index(name = "idx_calendar_move_proposal_appointment", columnList = "appointment_id, status")
    })
@Getter
@Setter
@NoArgsConstructor
public class CalendarMoveProposal implements FieldEncrypted {

  public enum Status {
    OPEN,
    ACCEPTED,
    DECLINED,
    WITHDRAWN,
    SUPERSEDED
  }

  private static final List<EncryptedColumn<?>> ENCRYPTED =
      List.of(
          EncryptedColumn.<CalendarMoveProposal>instant(
              "proposed_start",
              "storedProposedStart",
              "proposedStartEncrypted",
              CalendarMoveProposal::getProposedStart,
              (e, v) -> e.proposedStart = v),
          EncryptedColumn.<CalendarMoveProposal>instant(
              "proposed_end",
              "storedProposedEnd",
              "proposedEndEncrypted",
              CalendarMoveProposal::getProposedEnd,
              (e, v) -> e.proposedEnd = v),
          EncryptedColumn.<CalendarMoveProposal>instant(
              "entry_start",
              "storedEntryStart",
              "entryStartEncrypted",
              CalendarMoveProposal::getEntryStart,
              (e, v) -> e.entryStart = v),
          EncryptedColumn.<CalendarMoveProposal>instant(
              "entry_end",
              "storedEntryEnd",
              "entryEndEncrypted",
              CalendarMoveProposal::getEntryEnd,
              (e, v) -> e.entryEnd = v),
          EncryptedColumn.<CalendarMoveProposal>text(
              "reason",
              "storedReason",
              "reasonEncrypted",
              e -> current(e.storedReason, e.reasonEncrypted, e.reason),
              (e, v) -> e.reason = v));

  @Id
  @GeneratedValue(strategy = GenerationType.UUID)
  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(columnDefinition = "char(36)")
  private UUID id;

  @ManyToOne(fetch = FetchType.LAZY, optional = false)
  @JoinColumn(
      name = "appointment_id",
      nullable = false,
      foreignKey = @ForeignKey(name = "fk_calendar_move_proposal_appointment"))
  @OnDelete(action = OnDeleteAction.CASCADE)
  private SessionAppointment appointment;

  @Column(name = "proposer_id", length = 36, nullable = false)
  private String proposerId;

  @Column(name = "approver_id", length = 36, nullable = false)
  private String approverId;

  @Transient private Instant proposedStart;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "proposed_start")
  private Instant storedProposedStart;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "proposed_start_enc", length = 96)
  private byte[] proposedStartEncrypted;

  @Transient private Instant proposedEnd;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "proposed_end")
  private Instant storedProposedEnd;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "proposed_end_enc", length = 96)
  private byte[] proposedEndEncrypted;

  @Transient private Instant entryStart;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "entry_start")
  private Instant storedEntryStart;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "entry_start_enc", length = 96)
  private byte[] entryStartEncrypted;

  @Transient private Instant entryEnd;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "entry_end")
  private Instant storedEntryEnd;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "entry_end_enc", length = 96)
  private byte[] entryEndEncrypted;

  @Enumerated(EnumType.STRING)
  @Column(length = 16, nullable = false)
  private Status status;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "decided_at")
  private Instant decidedAt;

  /** Why the proposer asks (ORISO-UserService#1663); null when they gave none. */
  @Transient private String reason;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "reason", length = 500)
  private String storedReason;

  /** UTF-8 can take 4 bytes a character: 500 characters plus key version, nonce and tag. */
  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @Column(name = "reason_enc", length = 2100)
  private byte[] reasonEncrypted;

  /** The data key the values are sealed with; empty while they are stored in plaintext. */
  @Setter(AccessLevel.NONE)
  @Column(name = "key_tenant_id")
  private Long keyTenantId;

  @Setter(AccessLevel.NONE)
  @Column(name = "key_version")
  private Integer keyVersion;

  public void setProposedStart(Instant proposedStart) {
    proposedStart = EncryptedColumn.atStoredPrecision(proposedStart);
    this.proposedStart = proposedStart;
    this.storedProposedStart = proposedStart;
  }

  public void setProposedEnd(Instant proposedEnd) {
    proposedEnd = EncryptedColumn.atStoredPrecision(proposedEnd);
    this.proposedEnd = proposedEnd;
    this.storedProposedEnd = proposedEnd;
  }

  public void setEntryStart(Instant entryStart) {
    entryStart = EncryptedColumn.atStoredPrecision(entryStart);
    this.entryStart = entryStart;
    this.storedEntryStart = entryStart;
  }

  public void setEntryEnd(Instant entryEnd) {
    entryEnd = EncryptedColumn.atStoredPrecision(entryEnd);
    this.entryEnd = entryEnd;
    this.storedEntryEnd = entryEnd;
  }

  /**
   * Clearing the sealed copy as well makes a change to null reach the database: the plaintext
   * column of a sealed row is already empty, so it alone would not mark the row as changed.
   */
  public void setReason(String reason) {
    this.reason = reason;
    this.storedReason = reason;
    this.reasonEncrypted = null;
  }

  @PostLoad
  void loadStoredValues() {
    proposedStart = storedProposedStart;
    proposedEnd = storedProposedEnd;
    entryStart = storedEntryStart;
    entryEnd = storedEntryEnd;
    reason = storedReason;
  }

  /**
   * The value to seal: what a setter or a merge put in the mapped column, or, for a row loaded
   * sealed and not changed since, the opened value. A merge copies only mapped columns, not the
   * transient value the code reads.
   */
  private static <V> V current(V stored, byte[] sealed, V opened) {
    return stored != null || sealed == null ? stored : opened;
  }

  @Override
  public String cryptoRowId() {
    return String.valueOf(id);
  }

  @Override
  public Long cryptoTenantId() {
    if (appointment != null && appointment.getKeyTenantId() != null) {
      return appointment.getKeyTenantId();
    }
    return appointment != null && appointment.cryptoTenantId() != null
        ? appointment.cryptoTenantId()
        : TenantContext.getCurrentTenant();
  }

  @Override
  public List<EncryptedColumn<?>> encryptedColumns() {
    return ENCRYPTED;
  }
}
