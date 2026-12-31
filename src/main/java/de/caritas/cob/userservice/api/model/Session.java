package de.caritas.cob.userservice.api.model;

import static java.util.Objects.nonNull;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.neovisionaries.i18n.LanguageCode;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.NonNull;
import lombok.Setter;
import lombok.ToString;
import lombok.ToString.Exclude;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.Fetch;
import org.hibernate.annotations.FetchMode;
import org.hibernate.annotations.Filter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.lang.Nullable;

@Entity
@DynamicUpdate
@Builder
@Table(name = "session")
@AllArgsConstructor
@NoArgsConstructor
@Getter
@Setter
@ToString
@Filter(name = TenantFilter.NAME, condition = TenantFilter.SESSION_CONDITION)
public class Session implements AskerOwned, SessionRoom {

  @Override
  public String ownerAskerId() {
    return user == null ? null : user.getUserId();
  }

  public enum RegistrationType {
    REGISTERED,
    ANONYMOUS
  }

  @AllArgsConstructor
  @Getter
  @JsonFormat(shape = JsonFormat.Shape.NUMBER)
  public enum SessionStatus {
    INITIAL(0),
    NEW(1),
    IN_PROGRESS(2),
    DONE(3),
    IN_ARCHIVE(4),
    REJECTED(5);

    private final int value;

    public static Optional<SessionStatus> valueOf(int value) {
      return Arrays.stream(SessionStatus.values())
          .filter(legNo -> legNo.value == value)
          .findFirst();
    }

    public static boolean isStatusValueInProgress(int value) {
      return value == IN_PROGRESS.getValue();
    }
  }

  /** Represents a session of a user */
  public Session(
      User user,
      int consultingTypeId,
      @NonNull String postcode,
      Long agencyId,
      @NonNull SessionStatus status,
      boolean teamSession) {
    this.user = user;
    this.consultingTypeId = consultingTypeId;
    this.postcode = postcode;
    this.agencyId = agencyId;
    this.status = status;
    this.teamSession = teamSession;
    this.registrationType = RegistrationType.REGISTERED;
  }

  @Id
  @SequenceGenerator(name = "id_seq", allocationSize = 1, sequenceName = "sequence_session")
  @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "id_seq")
  @Column(name = "Id", updatable = false, nullable = false)
  private Long id;

  @ManyToOne
  @JoinColumn(name = "user_id", nullable = false)
  private User user;

  @ManyToOne
  @JoinColumn(name = "consultant_id")
  @Fetch(FetchMode.SELECT)
  private Consultant consultant;

  /**
   * Monotonic identity-change counter used to distinguish separate ownership periods.
   *
   * <p>The {@code default 0} is not decoration: changeset 0094 gives the real column one, and the
   * integration schema Hibernate generates has to match it. Without the default every seeded {@code
   * INSERT INTO session} in UserServiceDatabase.sql — which names no ownership column — violates
   * NOT NULL, the application context fails to start, and every context-booting IT errors out for a
   * reason that has nothing to do with the test.
   */
  @Builder.Default
  @Column(
      name = "ownership_revision",
      nullable = false,
      columnDefinition = "bigint not null default 0")
  private long ownershipRevision = 0L;

  /** Rejects stale whole-entity saves, including saves that would restore an older owner. */
  @Version
  @Builder.Default
  @Column(name = "row_version", nullable = false, columnDefinition = "bigint not null default 0")
  private long rowVersion = 0L;

  @Column(
      name = "consulting_type",
      updatable = false,
      nullable = false,
      columnDefinition = "tinyint")
  @JdbcTypeCode(SqlTypes.TINYINT)
  private int consultingTypeId;

  @Column(
      name = "registration_type",
      updatable = false,
      nullable = false,
      columnDefinition = "varchar(20) not null default 'REGISTERED'")
  @Enumerated(EnumType.STRING)
  @NonNull
  private RegistrationType registrationType;

  @Enumerated(EnumType.STRING)
  @Column(name = "conversation_type", length = 32)
  private ConversationType conversationType;

  @Column(name = "postcode", nullable = false)
  @Size(max = 5)
  @NonNull
  private String postcode;

  @Column(name = "agency_id")
  private Long agencyId;

  @Enumerated(EnumType.STRING)
  @Column(columnDefinition = "varchar(2) not null default 'de'", length = 2, nullable = false)
  private LanguageCode languageCode;

  @NonNull
  @Column(columnDefinition = "tinyint")
  @JdbcTypeCode(SqlTypes.TINYINT)
  private SessionStatus status;

  @Column(name = "message_date")
  @Nullable
  private LocalDateTime enquiryMessageDate;

  @Column(name = "matrix_room_id")
  private String matrixRoomId;

  @OneToMany(fetch = FetchType.LAZY, cascade = CascadeType.ALL, mappedBy = "session")
  @org.hibernate.annotations.BatchSize(size = 200)
  @Exclude
  private List<SessionData> sessionData;

  @Column(name = "is_team_session", columnDefinition = "tinyint(4) default '0'")
  @JdbcTypeCode(SqlTypes.TINYINT)
  private boolean teamSession;

  /**
   * FE#2494 *4: the case sharing model this case was created under; a later centre switch does not
   * change it. Null only for a case created before the column, until the snapshot job stamps it.
   */
  @Enumerated(EnumType.STRING)
  // Write-once: only SessionRepository#stampCaseSharingModel sets it, so a stale whole-entity save
  // can never write NULL or another model over the stamp.
  @Column(name = "case_sharing_model", length = 32, updatable = false)
  @Nullable
  private CaseSharingModel caseSharingModel;

  /**
   * FE#2494 *4: when the case became read-only for colleagues (accepted or reassigned as a
   * Teamberatung case). Null for a case accepted before that existed: it stays as it is.
   */
  @Column(name = "team_read_only_since", columnDefinition = "datetime")
  @Nullable
  private LocalDateTime teamReadOnlySince;

  /**
   * #1850: when the roster check of this direct room's department fan-out is due. Written with the
   * room id, cleared once {@code AgencyEnquiryRevocations} has checked the fan-out against
   * departures. Null for a room without a department fan-out, or one already checked.
   */
  @Column(name = "department_fanout_reconcile_due_at", columnDefinition = "datetime")
  @Nullable
  private LocalDateTime departmentFanOutReconcileDueAt;

  /**
   * #1850: moves on every write of the fan-out check, so the sweep completes a check only if
   * nothing has written it since the sweep read it, even within the same second.
   */
  @Builder.Default
  @Column(
      name = "department_fanout_generation",
      nullable = false,
      columnDefinition = "bigint not null default 0")
  private long departmentFanOutGeneration = 0L;

  /**
   * #1850: until when the request that created the direct room may still be joining the department.
   * Written with the room id and cleared by the request once its own roster check has run; until
   * then the sweep stages revocations but never completes the check. Null when no request fan-out
   * is outstanding.
   */
  @Column(name = "department_fanout_request_pending_until", columnDefinition = "datetime")
  @Nullable
  private LocalDateTime departmentFanOutRequestPendingUntil;

  @Column(nullable = false, columnDefinition = "bit default false")
  private Boolean isConsultantDirectlySet;

  @Column(name = "create_date", columnDefinition = "datetime")
  private LocalDateTime createDate;

  @Column(name = "update_date", columnDefinition = "datetime")
  private LocalDateTime updateDate;

  /**
   * Set when the session is to be deleted while its account stays: an overdue live chat of a guest
   * who kept the account, or when the session's Beratungsstelle is deleted while its advice seeker
   * keeps the account (ORISO-Admin#1524). The nightly deletion job purges the session and its
   * Matrix room.
   */
  @Column(name = "delete_date", columnDefinition = "datetime")
  private LocalDateTime deleteDate;

  /**
   * ORISO-Frontend#2974 / ADR-049: when a deletion the advice seeker asked for is carried out.
   * Until then the session sits read-only in the archive ({@link SessionStatus#IN_ARCHIVE}); the
   * advice seeker can still undo it. Null when no such deletion is pending.
   */
  @Column(name = "deletion_due_at", columnDefinition = "datetime")
  @Nullable
  private LocalDateTime deletionDueAt;

  /** Who asked for the pending deletion; null when none is pending. */
  @Column(name = "deletion_requested_by", length = 16)
  @Enumerated(EnumType.STRING)
  @Nullable
  private SessionDeletionRequester deletionRequestedBy;

  /** The status an undo of the pending deletion restores; null when none is pending. */
  @Column(name = "status_before_deletion", columnDefinition = "tinyint")
  @JdbcTypeCode(SqlTypes.TINYINT)
  @Nullable
  private SessionStatus statusBeforeDeletion;

  /** Whether a deletion is pending: the session waits read-only in the archive (ADR-049). */
  public boolean isDeletionPending() {
    return deletionDueAt != null;
  }

  @Column(name = "tenant_id")
  private Long tenantId;

  @Column(name = "main_topic_id")
  private Long mainTopicId;

  @Column(name = "user_gender")
  private String userGender;

  @Column(name = "user_age")
  private Integer userAge;

  @Column(name = "counselling_relation")
  private String counsellingRelation;

  @Column(name = "referer")
  private String referer;

  /**
   * The ratsuchende's supervision opt-out (grill 2026-07-13, supersedes the ADR-008 item-4 binary
   * per-reason consent flag). Supervision is allowed by default (false); when the client switches
   * this on, no supervisor may be attached to the case and any active supervisors are removed.
   *
   * <p>The column is NOT NULL, so a new session must never leave this null:
   * {@code @Builder.Default} (and the field initializer for the no-args constructor) keep it {@code
   * false} at creation, since Hibernate includes the column in every INSERT and the DB default only
   * applies to omitted columns.
   */
  @Builder.Default
  @Column(name = "is_supervision_opted_out", columnDefinition = "bit default false")
  private Boolean supervisionOptedOut = false;

  /**
   * Future additional access requires individual approval when enabled; never grants access.
   * Updated only by the dedicated preference writer so stale entity merges cannot revert it.
   */
  @Builder.Default
  @Column(
      name = "always_ask_before_additional_access",
      updatable = false,
      nullable = false,
      columnDefinition = "bit default false")
  private boolean alwaysAskBeforeAdditionalAccess = false;

  /**
   * ADR-022 decision 2 — the Gate 2 consent pointer: the id of the legal-text version (owned by
   * ORISO-AgencyService, ADR-021 decision 3) this room is currently cleared for. {@code null} means
   * the gate has not been passed.
   *
   * <p><b>This is a pointer, not a log. Do not turn it into one.</b> It is <i>overwritten</i> on
   * re-consent. There must be no append-only history, no timestamp/actor columns beside it and no
   * per-user consent event table anywhere. ADR-022 rejected a consent event log explicitly, because
   * it would create a behavioural record about anonymous help-seekers that does not exist today —
   * for evidentiary value the publication history in ORISO-AgencyService already provides. The
   * field exists for <b>control flow</b> only: whether the composer may open. It is never evidence.
   *
   * <p>The referenced target is a public document version, so this adds no new category of personal
   * data. Deliberately no foreign key — the version lives in another service.
   */
  @Column(name = "consented_legal_version_id")
  private Long consentedLegalVersionId;

  /**
   * ORISO-Frontend#1952: the medium ({@code CHAT}, {@code AUDIO}, {@code VIDEO}) of the counsellor
   * direct link (#1475, ADR-029) this conversation was opened through; null for every other
   * conversation. A label for the counsellor's list, not a modality: ADR-006 keeps {@link
   * #conversationType}. Written once, only by {@code SessionRepository#recordDirectLinkOrigin}, so
   * a stale entity save cannot erase it.
   */
  @Column(name = "direct_link_medium", length = 16, updatable = false)
  private String directLinkMedium;

  /**
   * ORISO-Frontend#2170: the name of the counsellor direct link this conversation was opened
   * through ("Flyer Schule"), as the link had it then; null when there was none. The call of the
   * conversation is called that. A snapshot, not a reference: the conversation survives a rename or
   * deletion of the link, like {@link #directLinkMedium}. Written once, only by {@code
   * SessionRepository#recordDirectLinkName}, so a stale entity save cannot erase it.
   */
  @Column(name = "direct_link_name", length = 100, updatable = false)
  private String directLinkName;

  /**
   * ORISO-Frontend#2252: the shared conversation of a direct invitation with an appointment, never
   * a 1:1. Kept on the conversation itself, so it holds after the invitation is deleted. Written
   * once, only by {@code SessionRepository#markDirectInvitationConversation}, so a stale entity
   * save cannot erase it.
   */
  @org.hibernate.annotations.ColumnDefault("false")
  @Column(name = "direct_invitation_conversation", nullable = false, updatable = false)
  @Builder.Default
  private boolean directInvitationConversation = false;

  /**
   * ORISO-UserService#1050: the conversation was registered anonymous-style (a live-chat guest, or
   * a registered account that asked for a guest-style chat), so it may be offered by topic across
   * counselling centres. Decided once when the conversation is created and never derived from the
   * postcode afterwards: an ordinary registration stays with its centre whatever postcode it has.
   */
  @org.hibernate.annotations.ColumnDefault("false")
  @Column(name = "anonymous_style", nullable = false, updatable = false)
  @Builder.Default
  private boolean anonymousStyle = false;

  /**
   * ORISO-Frontend#1315: when the advice seeker was told in her room that a supervisor of the
   * counselling centre reads along (standing supervision, ADR-008 addendum 2026-09-05); null while
   * she was not. At most one such notice per session: a re-assignment or a case handover finds it
   * set. Written only by {@code SessionRepository#claimSupervisionActiveNotice} and cleared only by
   * {@code #releaseSupervisionActiveNotice}, so a stale entity save cannot erase it.
   */
  @Column(name = "supervision_active_notice_at", updatable = false)
  private LocalDateTime supervisionActiveNoticeAt;

  @OneToMany(
      targetEntity = SessionTopic.class,
      mappedBy = "session",
      fetch = FetchType.LAZY,
      cascade = CascadeType.ALL,
      orphanRemoval = true)
  private List<SessionTopic> sessionTopics;

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof Session)) {
      return false;
    }
    Session session = (Session) o;
    return id.equals(session.id);
  }

  @Override
  public int hashCode() {
    return Objects.hash(id);
  }

  /**
   * Whether <b>this pointer</b> can carry Gate 2 consent for this room — an allowlist, so a new
   * modality has to be classified here deliberately instead of silently inheriting the gate.
   *
   * <p>True exactly where the session's own {@code user} <i>is</i> the help-seeker: 1:1 counselling
   * ({@code AGENCY_COUNSELLING}), live chat ({@code LIVE_CHAT}), and legacy rooms that predate
   * ADR-006 and carry no modality at all.
   *
   * <p><b>Group chats are deliberately excluded, including {@code SELF_HELP}, even though ADR-022
   * scopes self-help groups into Gate 2.</b> {@code CreateChatFacade#createMatrixGroupChat} gives
   * those sessions a tenant <i>system</i> user, because {@code user_id} is NOT NULL; the real
   * participants join through the chat path. One pointer on that shared session therefore cannot
   * express per-participant consent — the first participant to agree would clear the gate for
   * everybody — and its owner is not a person who could agree in the first place. Consent for
   * self-help groups needs a per-participant carrier, which is separate work; this construct must
   * not be stretched to fake it.
   */
  @JsonIgnore
  public boolean isConsentGateApplicable() {
    return conversationType == null
        || conversationType == ConversationType.AGENCY_COUNSELLING
        || conversationType == ConversationType.LIVE_CHAT;
  }

  /**
   * FE#2494 *4: a Teamberatung 1:1 case, the only kind whose colleagues become readers. The stamped
   * case sharing model decides; only a case not stamped yet falls back to the team flag it was
   * created with. Group chats also carry {@code teamSession} (see {@code CreateChatFacade}) and
   * legacy live chats have no modality; neither is a counselling case.
   */
  @JsonIgnore
  public boolean isTeamCounsellingCase() {
    if (!isOneToOneCase()) {
      return false;
    }
    return caseSharingModel == null
        ? teamSession
        : caseSharingModel == CaseSharingModel.TEAM_COUNSELLING;
  }

  /**
   * A 1:1 counselling case. A known modality is authoritative; a legacy row without one is a live
   * chat when it was registered anonymously or carries the anonymous postcode, as in {@code
   * SessionRepository.LIVE_CHAT_MODALITY}.
   */
  @JsonIgnore
  public boolean isOneToOneCase() {
    if (conversationType != null) {
      return conversationType == ConversationType.AGENCY_COUNSELLING;
    }
    return registrationType != RegistrationType.ANONYMOUS && !"00000".equals(postcode);
  }

  @JsonIgnore
  public boolean isAdvisedBy(Consultant consultant) {
    return nonNull(this.consultant) && nonNull(consultant) && this.consultant.equals(consultant);
  }

  @JsonIgnore
  public boolean isAdvisedBy(String consultantId) {
    return nonNull(consultant) && nonNull(consultantId) && consultantId.equals(consultant.getId());
  }

  @JsonIgnore
  public boolean isAdvised(String adviceSeekerId) {
    return nonNull(user) && nonNull(adviceSeekerId) && adviceSeekerId.equals(user.getUserId());
  }
}
