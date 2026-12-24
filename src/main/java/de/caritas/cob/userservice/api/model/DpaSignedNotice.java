package de.caritas.cob.userservice.api.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.LocalDateTime;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;

/**
 * Persistent claim ledger for contract notices (ORISO-UserService#1005/#1353): one claim per
 * tenant, signed DPA version and recipient role. The unique constraint is the concurrency guarantee
 * — of two parallel signature hints exactly one inserts the row and sends the mail; the loser sees
 * the constraint violation and stays silent. Claims are released on failed or uncertain SMTP
 * handovers so the existing retry policy can prefer duplicate delivery over a lost notice.
 */
@Entity
@Table(
    name = "dpa_signed_notice",
    uniqueConstraints = {
      @UniqueConstraint(
          name = "uq_dpa_signed_notice_tenant_version_role",
          columnNames = {"tenant_id", "dpa_version", "notice_role"}),
      @UniqueConstraint(
          name = "uq_dpa_admin_source_event",
          columnNames = {"admin_source_event_id"})
    })
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
// recipientEmail is personal data and entity toString reaches logs (same rule as AccountInvite)
@ToString(exclude = {"recipientEmail"})
public class DpaSignedNotice {

  public enum NoticeRole {
    ADMIN,
    SIGNER
  }

  public enum AdminHeldReason {
    /** The administrator's address changed before the mail could go out. */
    RECIPIENT_CHANGED
  }

  @Enumerated(EnumType.STRING)
  @Column(name = "notice_role", nullable = false, length = 16)
  @Builder.Default
  private NoticeRole noticeRole = NoticeRole.ADMIN;

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  @Column(name = "id", nullable = false)
  private Long id;

  @Column(name = "tenant_id", nullable = false)
  private Long tenantId;

  /** The signed DPA version as reported by TenantService (activation timestamp string). */
  @Column(name = "dpa_version", nullable = false, length = 64)
  private String dpaVersion;

  @Column(name = "recipient_email", nullable = false, length = 255)
  private String recipientEmail;

  @Column(name = "signed_at", columnDefinition = "datetime")
  private LocalDateTime signedAt;

  @Column(name = "sent_at", columnDefinition = "datetime")
  private LocalDateTime sentAt;

  /** Exact signing timestamp from the verified owner response, for new ADMIN work only. */
  @Column(name = "admin_recovery_signature_at", length = 64, updatable = false)
  private String adminRecoverySignatureAt;

  /** Exact TenantService signature row, present only for independently verified outbox work. */
  @Column(name = "admin_source_event_id", updatable = false)
  private Long adminSourceEventId;

  @Column(name = "admin_source_signed_at_epoch_millis", updatable = false)
  private Long adminSourceSignedAtEpochMillis;

  /** Non-null only while the verified ADMIN claim has not begun its mail handoff. */
  @Column(name = "admin_next_attempt_at")
  private LocalDateTime adminNextAttemptAt;

  /**
   * When the running ADMIN handoff started (UTC). A row with neither a next attempt nor a sent date
   * is held, unless this lies only moments back: then the mail is on its way right now.
   */
  @Column(name = "admin_handoff_at")
  private LocalDateTime adminHandoffAt;

  /** Why an unsent ADMIN claim left automatic recovery; null means its delivery is unclear. */
  @Enumerated(EnumType.STRING)
  @Column(name = "admin_held_reason", length = 32)
  private AdminHeldReason adminHeldReason;

  @Column(name = "create_date", nullable = false, columnDefinition = "datetime")
  private LocalDateTime createDate;
}
