package de.caritas.cob.userservice.api.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import de.caritas.cob.userservice.mailservice.generated.web.model.Dialect;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Set;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.NonNull;
import lombok.Setter;
import lombok.ToString;
import lombok.ToString.Exclude;
import org.hibernate.annotations.Filter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

/** Represents a user */
@Entity
@Table(name = "user")
@NoArgsConstructor
@AllArgsConstructor(access = lombok.AccessLevel.PACKAGE)
@Builder
@Getter
@Setter
@ToString
@EntityListeners(AuditingEntityListener.class)
@Filter(name = TenantFilter.NAME, condition = TenantFilter.USER_CONDITION)
public class User implements AskerOwned, NotificationsAware {

  @Override
  public String ownerAskerId() {
    return userId;
  }

  @Id
  @Column(name = "user_id", updatable = false, nullable = false)
  @Size(max = 36)
  @NonNull
  private String userId;

  @Column(name = "id_old", updatable = false)
  private Long oldId;

  @Column(name = "username", updatable = false, nullable = false)
  @Size(max = 255)
  @NonNull
  private String username;

  @Column(name = "email", nullable = false)
  @Size(max = 255)
  @NonNull
  private String email;

  @Column(name = "matrix_user_id")
  private String matrixUserId;

  @Column(name = "chat_recovery_mode", updatable = false)
  private String chatRecoveryMode;

  @Column(name = "chat_recovery_policy_revision", updatable = false)
  private Long chatRecoveryPolicyRevision;

  public String getEffectiveChatRecoveryMode() {
    return chatRecoveryMode == null ? "RECOVERY_KEY" : chatRecoveryMode;
  }

  public long getEffectiveChatRecoveryPolicyRevision() {
    return chatRecoveryPolicyRevision == null ? 0L : chatRecoveryPolicyRevision;
  }

  @Column(name = "language_formal", nullable = false, columnDefinition = "tinyint")
  @JdbcTypeCode(SqlTypes.TINYINT)
  private boolean languageFormal;

  @OneToMany(mappedBy = "user")
  @Exclude
  private Set<Session> sessions;

  @OneToMany(mappedBy = "user")
  @Exclude
  private Set<UserAgency> userAgencies;

  @Column(name = "mobile_token", columnDefinition = "longtext")
  @JdbcTypeCode(SqlTypes.LONGVARCHAR)
  private String mobileToken;

  @OneToMany(mappedBy = "user")
  @Exclude
  private Set<UserMobileToken> userMobileTokens;

  @Column(name = "delete_date", columnDefinition = "datetime")
  private LocalDateTime deleteDate;

  @Enumerated(EnumType.STRING)
  @Column(name = "deletion_lifecycle_state", length = 32)
  private DeletionLifecycleState deletionLifecycleState = DeletionLifecycleState.ACTIVE;

  @Column(name = "deletion_read_only_until", columnDefinition = "datetime")
  private LocalDateTime deletionReadOnlyUntil;

  @Column(name = "deletion_paused_until", columnDefinition = "datetime")
  private LocalDateTime deletionPausedUntil;

  @Column(name = "deletion_pause_reason", length = 512)
  private String deletionPauseReason;

  @Column(name = "deletion_paused_by", length = 64)
  private String deletionPausedBy;

  @Column(name = "deletion_pause_created_at", columnDefinition = "datetime")
  private LocalDateTime deletionPauseCreatedAt;

  /** Why the last nightly run kept this row: step and fixed reason, never content (#1521). */
  @Column(name = "deletion_failure_reason", length = 512)
  private String deletionFailureReason;

  @Column(name = "deletion_failed_at", columnDefinition = "datetime")
  private LocalDateTime deletionFailedAt;

  /**
   * When the advice seeker's first enquiry was sent (ORISO-Frontend#1605). Unlike the session's
   * message date it survives the deletion of that session, so an account that once wrote is never
   * taken for a registration without a first message. Written only by {@link
   * de.caritas.cob.userservice.api.port.out.SessionRepository#recordFirstMessageOfUser}, so a stale
   * copy of this entity can never clear it.
   */
  @Column(
      name = "first_message_date",
      columnDefinition = "datetime",
      insertable = false,
      updatable = false)
  private LocalDateTime firstMessageDate;

  @Column(name = "reactivation_operation_id", length = 36)
  private String reactivationOperationId;

  @Column(name = "reactivation_operation_started_at", columnDefinition = "datetime")
  private LocalDateTime reactivationOperationStartedAt;

  @Column(name = "tenant_id")
  private Long tenantId;

  @CreatedDate
  @Column(name = "create_date", columnDefinition = "datetime")
  private LocalDateTime createDate;

  @LastModifiedDate
  @Column(name = "update_date", columnDefinition = "datetime")
  private LocalDateTime updateDate;

  @Column(name = "encourage_2fa", nullable = false, columnDefinition = "bit default true")
  private Boolean encourage2fa;

  @Column(
      name = "magic_link_login_enabled",
      nullable = false,
      columnDefinition = "bit default false")
  private Boolean magicLinkLoginEnabled;

  @Enumerated(EnumType.STRING)
  @Column(length = 2, nullable = false, columnDefinition = "varchar(2) default 'de'")
  private LanguageCode languageCode;

  @Column(name = "terms_and_conditions_confirmation", columnDefinition = "datetime")
  private LocalDateTime termsAndConditionsConfirmation;

  @Column(name = "data_privacy_confirmation", columnDefinition = "datetime")
  private LocalDateTime dataPrivacyConfirmation;

  @Column(name = "notifications_enabled", columnDefinition = "tinyint", nullable = false)
  @JdbcTypeCode(SqlTypes.TINYINT)
  private boolean notificationsEnabled;

  // The real column is varchar(4000) (see the userservice schema); without a
  // length here Hibernate generates varchar(255) for the test DDL, and the
  // settings JSON overflows it as soon as the notification matrix grows.
  @Column(name = "notifications_settings", length = 4000)
  private String notificationsSettings;

  /**
   * Joined a self-help group "without an account" (FE#1499): the browser holds the only login, so
   * the account is deleted once no login can still be alive ({@code
   * user.temporary.deleteWorkflow}).
   */
  @Column(name = "temporary_account", nullable = false, columnDefinition = "bit default false")
  private boolean temporaryAccount;

  /**
   * Lifetimes and retention copied at creation for a temporary account from a direct link (ADR-029,
   * #1476). Null for every other account, including self-help-group guests.
   */
  @jakarta.persistence.Embedded private TemporaryAccountSnapshot temporaryAccountSnapshot;

  /**
   * #1662: the guest account mode a temporary guest entered under (the link's or circle's mode as
   * capped at registration). "Konto behalten" is judged by it, so a later switch of the link only
   * affects new guests. Null for permanent accounts and for temporary accounts created before it
   * was stored.
   */
  @Enumerated(EnumType.STRING)
  @Column(name = "guest_account_mode_at_entry", length = 16)
  private GuestAccountMode guestAccountModeAtEntry;

  /**
   * The animal the advice seeker chose in their profile (#1240), as its lower-case file stem. Null
   * shows the default the app derives from the user id.
   */
  @Column(name = "avatar_id", length = 40)
  private String avatarId;

  /**
   * Whether the display (Anzeige) item is pinned in the navigation rail (FE#1134). Stored on the
   * profile so it follows the advice seeker across browsers and devices. Defaults to true.
   */
  @Column(name = "display_via_sidebar", nullable = false, columnDefinition = "bit default true")
  @Builder.Default
  private Boolean displayViaSidebar = true;

  /**
   * Whether the language (Sprache) item is pinned in the navigation rail. Stored on the profile so
   * it follows the advice seeker across browsers and devices. Defaults to true.
   */
  @Column(name = "language_via_sidebar", nullable = false, columnDefinition = "bit default true")
  @Builder.Default
  private Boolean languageViaSidebar = true;

  public User(
      @Size(max = 36) @NonNull String userId,
      Long oldId,
      @Size(max = 255) @NonNull String username,
      @Size(max = 255) @NonNull String email,
      boolean languageFormal) {
    this.userId = userId;
    this.oldId = oldId;
    this.username = username;
    this.email = email;
    this.languageFormal = languageFormal;
    setEncourage2fa(true);
    setMagicLinkLoginEnabled(false);
    setDisplayViaSidebar(true);
    setLanguageViaSidebar(true);
    setLanguageCode(LanguageCode.de);
    this.termsAndConditionsConfirmation = LocalDateTime.now();
    this.dataPrivacyConfirmation = LocalDateTime.now();
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof User)) {
      return false;
    }
    User user = (User) o;
    return userId.equals(user.userId);
  }

  @Override
  public int hashCode() {
    return Objects.hash(userId);
  }

  @JsonIgnore
  @Transient
  public Dialect getDialect() {
    return isLanguageFormal() ? Dialect.FORMAL : Dialect.INFORMAL;
  }
}
