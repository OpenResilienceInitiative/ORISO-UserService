package de.caritas.cob.userservice.api.model;

import static de.caritas.cob.userservice.api.model.Consultant.EMAIL_ANALYZER;
import static java.util.Objects.isNull;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import de.caritas.cob.userservice.mailservice.generated.web.model.Dialect;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.OneToMany;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.NonNull;
import lombok.Setter;
import org.apache.lucene.analysis.core.LowerCaseFilterFactory;
import org.apache.lucene.analysis.standard.ClassicTokenizerFactory;
import org.hibernate.annotations.Filter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.SQLRestriction;
import org.hibernate.search.annotations.Analyzer;
import org.hibernate.search.annotations.AnalyzerDef;
import org.hibernate.search.annotations.Field;
import org.hibernate.search.annotations.Indexed;
import org.hibernate.search.annotations.IndexedEmbedded;
import org.hibernate.search.annotations.SortableField;
import org.hibernate.search.annotations.TokenFilterDef;
import org.hibernate.search.annotations.TokenizerDef;
import org.hibernate.type.SqlTypes;
import org.springframework.lang.Nullable;

/** Represents a consultant */
@Entity
@org.hibernate.annotations.DynamicUpdate
@Table(
    name = "consultant",
    indexes = {
      @Index(
          columnList = "first_name, last_name, email, delete_date",
          name = "idx_first_name_last_name_email_delete_date",
          unique = true),
    })
@AllArgsConstructor
@NoArgsConstructor
@Getter
@Setter
@Builder
@Indexed
@AnalyzerDef(
    name = EMAIL_ANALYZER,
    tokenizer = @TokenizerDef(factory = ClassicTokenizerFactory.class),
    filters = {
      @TokenFilterDef(factory = LowerCaseFilterFactory.class),
    })
@Filter(name = TenantFilter.NAME, condition = TenantFilter.CONDITION)
public class Consultant implements TenantAware, NotificationsAware {

  protected static final String EMAIL_ANALYZER = "emailAnalyzer";

  /** Explicit management pause; independent identity and lifecycle restrictions stay intact. */
  @org.hibernate.annotations.ColumnDefault("false")
  @Column(name = "managed_paused", nullable = false)
  private boolean managedPaused;

  @Id
  @Column(name = "consultant_id", updatable = false, nullable = false)
  @Size(max = 36)
  @NonNull
  private String id;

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

  @Column(name = "username", updatable = false, nullable = false)
  @Size(max = 255)
  @NonNull
  @Field
  @SortableField
  private String username;

  @Column(name = "first_name", nullable = false)
  @Size(max = 255)
  @NonNull
  @Field
  @SortableField
  private String firstName;

  @Column(name = "last_name", nullable = false)
  @Size(max = 255)
  @NonNull
  @Field
  @SortableField
  private String lastName;

  @Column(name = "email", nullable = false)
  @Size(max = 255)
  @NonNull
  @Field
  @Analyzer(definition = EMAIL_ANALYZER)
  @SortableField
  private String email;

  @Column(name = "is_absent", nullable = false, columnDefinition = "tinyint")
  @JdbcTypeCode(SqlTypes.TINYINT)
  @Field
  private boolean absent;

  @Column(name = "is_team_consultant", nullable = false, columnDefinition = "tinyint")
  @JdbcTypeCode(SqlTypes.TINYINT)
  private boolean teamConsultant;

  @Column(name = "is_supervisor", nullable = false, columnDefinition = "tinyint default 0")
  @JdbcTypeCode(SqlTypes.TINYINT)
  private boolean supervisor;

  /**
   * "Supervision (auto-assigned)" (grill 2026-07-13): this counsellor's STANDING supervisor — the
   * consultant id of the colleague who is automatically attached, read-only, to every Agency
   * Counselling case this counsellor accepts. Set by an agency admin; at most one at a time (one
   * supervisor may hold this relationship with many counsellors). Null = no standing supervision.
   *
   * <p>Deliberately a plain id, not a self-referencing {@code @ManyToOne} — the relationship is
   * only ever resolved on the accept path, and a self-join on Consultant would add fetch/cycle
   * hazards to a heavily-loaded entity for no gain. Distinct from {@link #supervisor} ({@code
   * is_supervisor}), which is the capability flag "may this consultant BE a supervisor at all".
   */
  @Column(name = "assigned_supervisor_id")
  @Size(max = 36)
  private String assignedSupervisorId;

  /** The PUBLIC display name — the name advice seekers see. */
  @Column(name = "display_name")
  private String displayName;

  /**
   * Optional internal display name shown on internal surfaces only (team lists, internal group
   * chats, supervision). Advice-seeker surfaces must keep using {@link #getDisplayName()}.
   */
  @Column(name = "internal_display_name")
  @Size(max = 255)
  private String internalDisplayName;

  @Column(name = "salutation", length = 64)
  private String salutation;

  @Column(name = "position")
  @Size(max = 255)
  private String position;

  @Column(name = "title")
  @Size(max = 255)
  private String title;

  /**
   * Free-text remarks about this consultant, visible to tenant-level admins (tenant admin /
   * platform admin) only. Must never be exposed to restricted agency admins or app-layer endpoints.
   */
  @Lob
  @Column(name = "admin_remarks", columnDefinition = "longtext")
  @JdbcTypeCode(SqlTypes.LONGVARCHAR)
  private String adminRemarks;

  /**
   * Counsellor avatar choice (#1046). Both columns are nullable: existing rows carry no choice and
   * keep rendering the initials fallback, so no migration of existing data is required. Always
   * written through {@link ConsultantAvatars#apply} so a half choice cannot be persisted.
   */
  @Column(name = "avatar_id", length = 64)
  private String avatarId;

  @Enumerated(EnumType.STRING)
  @Column(name = "avatar_kind", length = 16)
  private ConsultantAvatarKind avatarKind;

  @Column(name = "public_slug", length = 128)
  private String publicSlug;

  @Column(name = "pending_public_slug", length = 128)
  private String pendingPublicSlug;

  @Enumerated(EnumType.STRING)
  @Column(name = "public_slug_status", length = 32)
  private PublicSlugStatus publicSlugStatus;

  @Column(name = "public_slug_reviewed_at", columnDefinition = "datetime")
  private LocalDateTime publicSlugReviewedAt;

  @Lob
  @Column(name = "absence_message", columnDefinition = "longtext")
  @JdbcTypeCode(SqlTypes.LONGVARCHAR)
  private String absenceMessage;

  /** First day of a planned absence (ORISO-Frontend#2303); null = from now. */
  @Column(name = "absence_start")
  private LocalDate absenceStart;

  /** Last day of a planned absence, inclusive; null = until switched off. */
  @Column(name = "absence_end")
  private LocalDate absenceEnd;

  /**
   * When the absence was switched on, UTC (ORISO-Frontend#2500): the yearly check names it as
   * "absent since". Null while it is off, and for an absence switched on before it was recorded.
   */
  @Column(name = "absent_since")
  private LocalDateTime absentSince;

  @Column(name = "language_formal", nullable = false, columnDefinition = "tinyint")
  @JdbcTypeCode(SqlTypes.TINYINT)
  private boolean languageFormal;

  @OneToMany(mappedBy = "consultant", cascade = CascadeType.ALL, orphanRemoval = true)
  private Set<Language> languages;

  @Column(name = "id_old", updatable = false)
  @Nullable
  private Long idOld;

  @OneToMany(mappedBy = "consultant")
  private Set<Session> sessions;

  @OneToMany(mappedBy = "consultant")
  @IndexedEmbedded
  @SQLRestriction("delete_date IS NULL")
  private Set<ConsultantAgency> consultantAgencies;

  @OneToMany(mappedBy = "consultant")
  private Set<ConsultantMobileToken> consultantMobileTokens;

  @OneToMany(mappedBy = "consultant", cascade = CascadeType.ALL, orphanRemoval = true)
  private Set<ConsultantTopic> consultantTopics;

  @Column(name = "create_date")
  private LocalDateTime createDate;

  @Column(name = "update_date")
  private LocalDateTime updateDate;

  @Column(name = "delete_date")
  private LocalDateTime deleteDate;

  @Enumerated(EnumType.STRING)
  @Column(name = "deletion_lifecycle_state", length = 32)
  @Builder.Default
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

  /** An admin deleted the account at once: it cannot be brought back (ORISO-Frontend#2974). */
  @org.hibernate.annotations.ColumnDefault("false")
  @Column(name = "deletion_immediate", nullable = false)
  private boolean deletionImmediate;

  /**
   * Whether the groups at another Träger's centre are handed over when this account goes, decided
   * when it was marked for deletion (ORISO-Frontend#3066). Null: not marked, or marked before this
   * was recorded.
   */
  @Column(name = "hand_over_groups_elsewhere")
  private Boolean handOverGroupsElsewhere;

  /** The Matrix account of an account deleted at once is out of every room already. */
  @org.hibernate.annotations.ColumnDefault("false")
  @Column(name = "matrix_account_closed", nullable = false)
  private boolean matrixAccountClosed;

  @Column(name = "encourage_2fa", nullable = false, columnDefinition = "bit default true")
  private Boolean encourage2fa;

  /**
   * Whether this counsellor must establish a second factor before using the account. A hard gate,
   * unlike {@link #encourage2fa}. Set for logins provisioned through the admin API, where the
   * administrator chooses the initial password. Defaults to false, so it never applies
   * retroactively.
   */
  @Column(name = "two_factor_required", nullable = false, columnDefinition = "bit default false")
  @Builder.Default
  private Boolean twoFactorRequired = false;

  /** Column default CREATE keeps the old behaviour for every existing counsellor. */
  @Enumerated(EnumType.STRING)
  @Column(
      name = "topic_permission",
      nullable = false,
      length = 32,
      columnDefinition = "varchar(32) default 'CREATE'")
  @Builder.Default
  private TopicPermission topicPermission = TopicPermission.CREATE;

  /**
   * Whether this counsellor must replace their password before using the account. Set for logins
   * provisioned through the admin API, where the password is shared with at least one other person.
   * Cleared when the counsellor changes it. Defaults to false.
   */
  @Column(
      name = "password_change_required",
      nullable = false,
      columnDefinition = "bit default false")
  @Builder.Default
  private Boolean passwordChangeRequired = false;

  /**
   * Whether this counsellor controls live-chat availability from the navigation rail instead of My
   * Profile. A per-counsellor preference, stored here so it follows them across browsers and
   * devices. Defaults to false.
   */
  @Column(name = "live_chat_via_sidebar", nullable = false, columnDefinition = "bit default false")
  @Builder.Default
  private Boolean liveChatViaSidebar = false;

  /**
   * The counsellor's favourite defaults (ORISO-Frontend#2558): calendarView, circleFormat and
   * listFilter, by name. Stored on the profile so they follow the counsellor across browsers and
   * devices. Null until the first preference is set.
   */
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "ui_preferences", columnDefinition = "json")
  private Map<String, String> uiPreferences;

  /**
   * Whether the display (Anzeige) item is pinned in the navigation rail (FE#1134). Stored on the
   * profile so it follows the counsellor across browsers and devices. Defaults to true.
   */
  @Column(name = "display_via_sidebar", nullable = false, columnDefinition = "bit default true")
  @Builder.Default
  private Boolean displayViaSidebar = true;

  /**
   * Whether the language (Sprache) item is pinned in the navigation rail. Stored on the profile so
   * it follows the counsellor across browsers and devices. Defaults to true.
   */
  @Column(name = "language_via_sidebar", nullable = false, columnDefinition = "bit default true")
  @Builder.Default
  private Boolean languageViaSidebar = true;

  @Column(
      name = "magic_link_login_enabled",
      nullable = false,
      columnDefinition = "bit default false")
  private Boolean magicLinkLoginEnabled;

  @Column(
      name = "notify_enquiries_repeating",
      nullable = false,
      columnDefinition = "bit default true")
  private Boolean notifyEnquiriesRepeating;

  @Column(
      name = "notify_new_chat_message_from_advice_seeker",
      nullable = false,
      columnDefinition = "bit default true")
  private Boolean notifyNewChatMessageFromAdviceSeeker;

  @Column(name = "tenant_id")
  @Field
  private Long tenantId;

  @Column(name = "status", length = 11)
  @Enumerated(EnumType.STRING)
  @Field
  private ConsultantStatus status = ConsultantStatus.IN_PROGRESS;

  /** Product tours are opt-in: the counsellor switches them on under Profile -> Help (#1526). */
  @Column(name = "walk_through_enabled", nullable = false, columnDefinition = "tinyint default 0")
  @JdbcTypeCode(SqlTypes.TINYINT)
  @Builder.Default
  private Boolean walkThroughEnabled = false;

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

  @JsonIgnore
  public String getFullName() {
    return (this.firstName + " " + this.lastName).trim();
  }

  /**
   * THE central fallback rule for the dual-name model (#996): internal contexts (team lists,
   * internal group chats, supervision, case handover between colleagues) resolve {@code
   * internalDisplayName ?? displayName}. A blank internal name counts as absent. Advice-seeker
   * surfaces must never call this — they keep using {@link #getDisplayName()} (the public name).
   *
   * @return the internal display name, falling back to the public display name (may be null when
   *     neither is set — callers keep their existing full-name/username fallbacks)
   */
  @JsonIgnore
  public String getInternalDisplayNameOrFallback() {
    return hasInternalDisplayName(internalDisplayName) ? internalDisplayName : displayName;
  }

  /**
   * The same #996 rule for colleague-only lists that show the public name next to it (case handover
   * candidates, FE#1725): the fallback is the real name, never the public one.
   *
   * @return the internal display name, else first + last name, else null
   */
  @JsonIgnore
  public String getInternalDisplayNameOrRealName() {
    return resolveInternalDisplayNameOrRealName(internalDisplayName, firstName, lastName);
  }

  public static String resolveInternalDisplayNameOrRealName(
      String internalDisplayName, String firstName, String lastName) {
    if (hasInternalDisplayName(internalDisplayName)) {
      return internalDisplayName;
    }
    String realName =
        Stream.of(firstName, lastName)
            .filter(part -> part != null && !part.isBlank())
            .map(String::trim)
            .collect(Collectors.joining(" "));
    return realName.isEmpty() ? null : realName;
  }

  private static boolean hasInternalDisplayName(String internalDisplayName) {
    return internalDisplayName != null && !internalDisplayName.isBlank();
  }

  @JsonIgnore
  public void setLanguages(Set<Language> languages) {
    if (isNull(this.languages)) {
      this.languages = languages;
    } else {
      this.languages.clear();
      if (!isNull(languages)) {
        this.languages.addAll(languages);
      }
    }
  }

  /**
   * Sets the spoken languages and keeps the stored row of every language that stays. Replacing a
   * managed {@link Language} with a new object of the same id (consultant, code) makes Hibernate
   * fail the save, so a second save of an unchanged list used to be rejected.
   */
  public void replaceLanguages(Set<LanguageCode> languageCodes) {
    if (isNull(this.languages)) {
      this.languages = new HashSet<>();
    }
    this.languages.removeIf(language -> !languageCodes.contains(language.getLanguageCode()));
    var kept = this.languages.stream().map(Language::getLanguageCode).collect(Collectors.toSet());
    languageCodes.stream()
        .filter(languageCode -> !kept.contains(languageCode))
        .map(languageCode -> new Language(this, languageCode))
        .forEach(this.languages::add);
  }

  @JsonIgnore
  public Set<Language> getLanguages() {
    if (isNull(languages) || languages.isEmpty()) {
      var defaultLanguage = new Language();
      defaultLanguage.setConsultant(this);
      defaultLanguage.setLanguageCode(LanguageCode.de);

      var set = new HashSet<Language>();
      set.add(defaultLanguage);

      return set;
    } else {

      return languages;
    }
  }

  /**
   * Replaces the full set of topics assigned to this consultant. Topics no longer present are
   * removed (orphan-removed) and only genuinely new topic ids are added; ids that stay are left
   * untouched so the same (consultant_id, topic_id) row is never deleted and re-inserted in one
   * flush (which would violate the uk_consultant_topic unique key). A {@code null} argument leaves
   * the current set untouched (used by flows that do not manage topics).
   */
  @JsonIgnore
  public void replaceTopics(Collection<Long> topicIds) {
    if (isNull(topicIds)) {
      return;
    }
    if (isNull(this.consultantTopics)) {
      this.consultantTopics = new HashSet<>();
    }
    var target = topicIds.stream().filter(Objects::nonNull).distinct().collect(Collectors.toSet());

    // Remove only the topics being dropped (orphanRemoval deletes them). Topics that remain in the
    // target set are left untouched so we never DELETE+INSERT the same (consultant_id, topic_id)
    // row in one flush, which would violate the uk_consultant_topic unique key (Hibernate orders
    // INSERTs before orphan DELETEs).
    this.consultantTopics.removeIf(ct -> !target.contains(ct.getTopicId()));

    var existing =
        this.consultantTopics.stream().map(ConsultantTopic::getTopicId).collect(Collectors.toSet());
    var now = LocalDateTime.now();
    target.stream()
        .filter(topicId -> !existing.contains(topicId))
        .forEach(
            topicId ->
                this.consultantTopics.add(
                    ConsultantTopic.builder()
                        .consultant(this)
                        .topicId(topicId)
                        .createDate(now)
                        .updateDate(now)
                        .build()));
  }

  /**
   * Replaces the full set of topics per counselling centre (#1264). Rows that stay are left
   * untouched for the same unique-key reason as {@link #replaceTopics}; legacy rows without a
   * centre are dropped. A {@code null} argument leaves the current set untouched.
   */
  @JsonIgnore
  public void replaceTopicsPerAgency(Map<Long, ? extends Collection<Long>> topicIdsByAgencyId) {
    if (isNull(topicIdsByAgencyId)) {
      return;
    }
    if (isNull(this.consultantTopics)) {
      this.consultantTopics = new HashSet<>();
    }
    var now = LocalDateTime.now();
    var target = new HashSet<ConsultantTopic>();
    topicIdsByAgencyId.forEach(
        (agencyId, topicIds) ->
            topicIds.stream()
                .filter(Objects::nonNull)
                .forEach(
                    topicId ->
                        target.add(
                            ConsultantTopic.builder()
                                .consultant(this)
                                .agencyId(agencyId)
                                .topicId(topicId)
                                .createDate(now)
                                .updateDate(now)
                                .build())));
    this.consultantTopics.removeIf(ct -> !target.contains(ct));
    target.removeAll(this.consultantTopics);
    this.consultantTopics.addAll(target);
  }

  /**
   * Adds topics for one counselling centre (#1264) and keeps every existing row, also the same
   * topic at other centres. A {@code null} or empty collection adds nothing.
   */
  @JsonIgnore
  public void addTopicsForAgency(Long agencyId, Collection<Long> topicIds) {
    if (isNull(topicIds) || topicIds.isEmpty()) {
      return;
    }
    if (isNull(this.consultantTopics)) {
      this.consultantTopics = new HashSet<>();
    }
    var now = LocalDateTime.now();
    topicIds.stream()
        .filter(Objects::nonNull)
        .distinct()
        .map(
            topicId ->
                ConsultantTopic.builder()
                    .consultant(this)
                    .agencyId(agencyId)
                    .topicId(topicId)
                    .createDate(now)
                    .updateDate(now)
                    .build())
        .filter(row -> !this.consultantTopics.contains(row))
        .forEach(this.consultantTopics::add);
  }

  /**
   * Create paths (#1264): stores the topics per centre when the flow selected centres, otherwise
   * keeps the legacy rows without a centre.
   */
  @JsonIgnore
  public void assignInitialTopics(
      Collection<Long> topicIds, Map<Long, ? extends Collection<Long>> topicIdsByAgencyId) {
    if (topicIdsByAgencyId != null && !topicIdsByAgencyId.isEmpty()) {
      replaceTopicsPerAgency(topicIdsByAgencyId);
    } else {
      replaceTopics(topicIds);
    }
  }

  @JsonIgnore
  public boolean isInAgency(long agencyId) {
    if (isNull(consultantAgencies)) {
      return false;
    }

    return consultantAgencies.stream()
        .map(ConsultantAgency::getAgencyId)
        .collect(Collectors.toSet())
        .contains(agencyId);
  }

  @JsonIgnore
  @Transient
  public Dialect getDialect() {
    return isLanguageFormal() ? Dialect.FORMAL : Dialect.INFORMAL;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof Consultant)) {
      return false;
    }
    Consultant that = (Consultant) o;
    return id.equals(that.id);
  }

  @Override
  public int hashCode() {
    return Objects.hash(id);
  }

  @Override
  public String toString() {
    return "Consultant [id="
        + id
        + ", matrixUserId="
        + matrixUserId
        + ", username="
        + username
        + "]";
  }

  public interface ConsultantBase {

    String getId();

    String getFirstName();

    String getLastName();

    String getEmail();

    LocalDateTime getUpdateDate();
  }

  /** The days of a planned absence are days in this zone (calendar.zone). */
  public static final ZoneId ABSENCE_ZONE = ZoneId.of("Europe/Berlin");

  /**
   * Absent today (ORISO-Frontend#2303): the switch is on and today lies in the planned range, if
   * any. Every reader of the absence asks this, so a range starts and ends without a scheduler.
   */
  public boolean isAbsent() {
    return isAbsentOn(LocalDate.now(ABSENCE_ZONE));
  }

  /** Absent on the given day: switched on, and the day within the optional range. */
  public boolean isAbsentOn(LocalDate day) {
    return absent
        && (absenceStart == null || !day.isBefore(absenceStart))
        && (absenceEnd == null || !day.isAfter(absenceEnd));
  }

  /** Whether the absence is switched on at all, planned or current, regardless of the date. */
  public boolean isAbsenceSwitchedOn() {
    return absent;
  }

  /**
   * Every write of the switch goes through here (ORISO-Frontend#2500): switching on starts {@link
   * #absentSince}, keeping it on keeps it, switching off clears it.
   */
  public void setAbsent(boolean absent) {
    if (!absent) {
      absentSince = null;
    } else if (!this.absent) {
      absentSince = LocalDateTime.now(ZoneOffset.UTC);
    }
    this.absent = absent;
  }

  /** A counsellor created already absent (the builder skips the setter) starts it now. */
  @PrePersist
  void startAbsentSinceOfANewAbsentCounsellor() {
    if (absent && absentSince == null) {
      absentSince = LocalDateTime.now(ZoneOffset.UTC);
    }
  }

  /** Over: switched off, or past its last day. A planned one that has not begun is not over. */
  public boolean isAbsenceOverOn(LocalDate day) {
    return !absent || (absenceEnd != null && day.isAfter(absenceEnd));
  }
}
