package de.caritas.cob.userservice.api.model;

import de.caritas.cob.userservice.api.service.agencyinvitelink.DirectInvitationAccessMode;
import de.caritas.cob.userservice.api.service.appointmentcrypto.EncryptedColumn;
import de.caritas.cob.userservice.api.service.appointmentcrypto.FieldEncrypted;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Outside the tenant filter on purpose: a link is redeemed on a public route that has no tenant
 * yet, so the admin reads name the caller's tenant in their queries instead.
 */
@Entity
@Table(name = "agency_invite_link")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString
public class AgencyInviteLink implements FieldEncrypted {

  /** Free text a counsellor types (UserService#1947): sealed like the appointment values. */
  private static final List<EncryptedColumn<?>> ENCRYPTED =
      List.of(
          EncryptedColumn.<AgencyInviteLink>text(
              "name",
              "storedName",
              "nameEncrypted",
              e -> current(e.storedName, e.nameEncrypted, e.name),
              (e, v) -> e.name = v),
          EncryptedColumn.<AgencyInviteLink>text(
              "notes",
              "storedNotes",
              "notesEncrypted",
              e -> current(e.storedNotes, e.notesEncrypted, e.notes),
              (e, v) -> e.notes = v));

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  @Column(name = "id", nullable = false)
  private Long id;

  /** Opens the link: kept out of {@code toString}, so it cannot reach a log. */
  @ToString.Exclude
  @Column(name = "token", nullable = false, unique = true, length = 64)
  private String token;

  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;

  /**
   * The topic this invite link is bound to. Always required for links created by the new flow.
   * Column is nullable in the schema only so legacy rows produced before changeset 0052 can keep
   * existing without being backfilled — the application layer rejects creates with a null topic.
   */
  @Column(name = "topic_id")
  private Long topicId;

  /** {@code TENANT} / {@code COUNSELLOR} / {@code EXTERNAL_INBOUND}. */
  @Column(name = "link_kind", nullable = false, length = 32)
  private String linkKind;

  /**
   * {@code LIVE_CHAT} for admin links; {@code CHAT} / {@code AUDIO} / {@code VIDEO} for direct
   * links.
   */
  @Column(name = "chat_type", nullable = false, length = 32)
  private String chatType;

  /** {@code FULL} for now; reserved for future anonymity modes. */
  @Column(name = "anonymity", nullable = false, length = 16)
  private String anonymity;

  /** Free text, stored encrypted (#1947): kept out of {@code toString}. */
  @Transient @ToString.Exclude private String notes;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @ToString.Exclude
  @Column(name = "notes", length = 500)
  private String storedNotes;

  /** UTF-8 can take 4 bytes a character: 500 characters plus key version, nonce and tag. */
  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @ToString.Exclude
  @Column(name = "notes_enc", length = 2100)
  private byte[] notesEncrypted;

  /** Required only when {@link #linkKind} = {@code COUNSELLOR}. */
  @Column(name = "consultant_id", length = 36)
  private String consultantId;

  /**
   * @deprecated Agency is no longer carried on invite links. Kept nullable for legacy rows; will be
   *     dropped in a phase-2 cleanup.
   */
  @Deprecated
  @Column(name = "agency_id")
  private Long agencyId;

  /**
   * @deprecated Agency-derived consulting type is no longer stored on the link. Kept nullable for
   *     legacy rows; will be dropped in a phase-2 cleanup.
   */
  @Deprecated
  @Column(name = "consulting_type_id")
  private Integer consultingTypeId;

  @Column(name = "created_by_user_id", nullable = false, length = 36)
  private String createdByUserId;

  @Column(name = "created_by_username")
  private String createdByUsername;

  @Column(name = "create_date", nullable = false)
  private LocalDateTime createDate;

  @Column(name = "expires_at")
  private LocalDateTime expiresAt;

  @Column(name = "used_at")
  private LocalDateTime usedAt;

  @Column(name = "used_by_session_id")
  private Long usedBySessionId;

  @Column(name = "status", nullable = false, length = 20)
  private String status;

  /**
   * Counsellor-chosen label of a direct link, e.g. "Flyer Schule" (#1475). Free text, stored
   * encrypted (#1947): kept out of {@code toString}.
   */
  @Transient @ToString.Exclude private String name;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @ToString.Exclude
  @Column(name = "name", length = 100)
  private String storedName;

  @Getter(AccessLevel.NONE)
  @Setter(AccessLevel.NONE)
  @ToString.Exclude
  @Column(name = "name_enc", length = 450)
  private byte[] nameEncrypted;

  /**
   * Bound into the sealed values in place of the id: the database assigns the id only on insert,
   * after the values are sealed, and the token can be replaced.
   */
  @Setter(AccessLevel.NONE)
  @ToString.Exclude
  @Column(name = "crypto_row_id", length = 36)
  private String cryptoRowId;

  /** The data key name and notes are sealed with; empty while they are stored in plaintext. */
  @Setter(AccessLevel.NONE)
  @Column(name = "key_tenant_id")
  private Long keyTenantId;

  @Setter(AccessLevel.NONE)
  @Column(name = "key_version")
  private Integer keyVersion;

  /**
   * Optional date and time a counsellor noted for a direct link, in UTC (ORISO-Frontend#2142).
   * Informational only: the link works before and after it.
   */
  @Column(name = "scheduled_at")
  private LocalDateTime scheduledAt;

  /**
   * Mirror of {@link #guestAccountMode} for older releases (#1662): true while the link may create
   * temporary accounts. Written by {@link #applyGuestAccountMode}; read only for rows without a
   * mode.
   */
  @Builder.Default
  @Column(name = "temporary_account", nullable = false)
  private boolean temporaryAccount = false;

  @Column(name = "update_date")
  private LocalDateTime updateDate;

  /**
   * Call share links (#1487): guests wait for the counsellor ("Anklopfen") instead of joining
   * straight away. Read only for {@code link_kind = CALL}.
   */
  @Builder.Default
  @Column(name = "knock", nullable = false)
  private boolean knock = true;

  /** Call share links (#1487): the one running call ({@code matrix_call_binding.id}). */
  @Column(name = "call_binding_id", unique = true)
  private Long callBindingId;

  /**
   * Direct invitation with an appointment (ORISO-Frontend#2252): the {@code session_appointment}
   * everybody who opens the link meets at. Its session is the shared appointment conversation once
   * the first person opened the link (or the 1:1 the invitation was created from).
   */
  @JdbcTypeCode(SqlTypes.CHAR)
  @Column(name = "appointment_id", columnDefinition = "char(36)")
  private UUID appointmentId;

  /** With an appointment only: minutes the link stays valid after its end (0..2880). */
  @Column(name = "validity_after_end_minutes")
  private Integer validityAfterEndMinutes;

  /**
   * Who may enter (ORISO-Frontend#2252). Since #1662 a mirror of {@link #guestAccountMode} for
   * older releases, see {@link #effectiveAccessMode()}.
   */
  @Enumerated(EnumType.STRING)
  @Column(name = "access_mode", length = 16)
  private DirectInvitationAccessMode accessMode;

  /**
   * Which account a person without one gets (#1662). Empty for rows the migration did not reach:
   * read through {@link #effectiveGuestAccountMode()}.
   */
  @Enumerated(EnumType.STRING)
  @Column(name = "guest_account_mode", length = 16)
  private GuestAccountMode guestAccountMode;

  /** The invitation was created from an existing 1:1 and adds people to it (#2252). */
  @Builder.Default
  @Column(name = "joins_existing_session", nullable = false)
  private boolean joinsExistingSession = false;

  /**
   * Every token "Neuen Link senden" replaced (#2252): each still finds the invitation, which then
   * answers "expired", so a person with any older link can ask for a new one again.
   */
  @jakarta.persistence.ElementCollection(fetch = jakarta.persistence.FetchType.LAZY)
  @jakarta.persistence.CollectionTable(
      name = "agency_invite_link_replaced_token",
      joinColumns = @jakarta.persistence.JoinColumn(name = "invite_link_id"))
  @Column(name = "token", length = 64, nullable = false, unique = true)
  @Builder.Default
  @ToString.Exclude
  private java.util.Set<String> replacedTokens = new java.util.HashSet<>();

  /** Clearing the sealed copy too makes a change to null reach the database. */
  public void setName(String name) {
    this.name = name;
    this.storedName = name;
    this.nameEncrypted = null;
  }

  /** Clearing the sealed copy too makes a change to null reach the database. */
  public void setNotes(String notes) {
    this.notes = notes;
    this.storedNotes = notes;
    this.notesEncrypted = null;
  }

  /**
   * JPA callbacks run before the encryption listener reads the row. The builder sets only the
   * values the code uses, so a new row copies them to the plaintext columns; the listener empties
   * those again while encryption is on.
   */
  @PrePersist
  void beforeInsert() {
    assignCryptoRowId();
    storedName = name;
    storedNotes = notes;
  }

  /** A row an older release inserted after the migration filled the existing rows. */
  @PreUpdate
  void assignCryptoRowId() {
    if (cryptoRowId == null) {
      cryptoRowId = UUID.randomUUID().toString();
    }
  }

  @PostLoad
  void loadStoredValues() {
    name = storedName;
    notes = storedNotes;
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
    if (cryptoRowId == null) {
      throw new IllegalStateException("Invite link " + id + " has no crypto_row_id");
    }
    return cryptoRowId;
  }

  @Override
  public Long cryptoTenantId() {
    return tenantId;
  }

  @Override
  public List<EncryptedColumn<?>> encryptedColumns() {
    return ENCRYPTED;
  }

  /** The link's guest account mode; a row without one reads as the #1662 migration sets it. */
  public GuestAccountMode effectiveGuestAccountMode() {
    if (guestAccountMode != null) {
      return guestAccountMode;
    }
    if (accessMode != null) {
      return GuestAccountMode.of(accessMode);
    }
    if ("CALL".equals(linkKind)) {
      return temporaryAccount ? GuestAccountMode.TEMPORARY : GuestAccountMode.PERMANENT;
    }
    // A direct link from before #2252 that created temporary accounts let the person choose.
    return temporaryAccount ? GuestAccountMode.GUEST_CHOOSES : GuestAccountMode.PERMANENT;
  }

  public DirectInvitationAccessMode effectiveAccessMode() {
    return effectiveGuestAccountMode().toAccessMode();
  }

  /** Sets the mode and the two fields an older release still reads. */
  public void applyGuestAccountMode(GuestAccountMode mode) {
    this.guestAccountMode = mode;
    this.accessMode = mode.toAccessMode();
    this.temporaryAccount = mode.offersTemporaryAccounts();
  }
}
