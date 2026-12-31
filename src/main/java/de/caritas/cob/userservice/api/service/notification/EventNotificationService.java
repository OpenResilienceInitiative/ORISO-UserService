package de.caritas.cob.userservice.api.service.notification;

import static java.util.Objects.nonNull;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.CustomLocalDateTime;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.EventNotification;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.EventNotificationRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.matrix.MatrixFeedUpdateSignalService;
import de.caritas.cob.userservice.api.workflow.delete.service.IdentityTombstoneService;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.Getter;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class EventNotificationService {

  public static final String CATEGORY_SYSTEM = "system";
  public static final String CATEGORY_MESSAGE = "message";
  public static final String ADDON_NOTIFICATION_EVENT = "ADDON_NOTIFICATION";

  /** Matches the {@code deduplication_key} column length (VARCHAR(191), changeset 0063). */
  static final int MAX_DEDUPLICATION_KEY_LENGTH = 191;

  private static final String SYSTEM_NOTIFICATION_PREFIX = "[SYSTEM_NOTIFICATION]";
  private static final long ACTIVE_VIEW_TTL_NANOS = Duration.ofSeconds(30).toNanos();

  /** The sender name when nobody readable can be named (ADR-002 §2, #1201). */
  private static final String UNKNOWN_SENDER_NAME = "Someone";

  private static final UsernameTranscoder USERNAME_TRANSCODER = new UsernameTranscoder();

  private final @NonNull EventNotificationRepository eventNotificationRepository;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull UserRepository userRepository;
  private final @NonNull ConsultantRepository consultantRepository;
  // Optional so slim contexts that only need notifications still start; production always has it.
  private final @NonNull org.springframework.beans.factory.ObjectProvider<
          MatrixCaseReplyActorAuthorizer>
      caseWriterAuthorizer;
  private final @NonNull IdentityTombstoneService identityTombstoneService;
  private final @NonNull EventNotificationDeduplicationWriter deduplicationWriter;
  private final @NonNull MatrixFeedUpdateSignalService feedUpdateSignalService;
  private final @NonNull ConsultantDisplayNameResolver consultantDisplayNameResolver;
  private final Map<String, ActiveViewState> activeViewByUserId = new ConcurrentHashMap<>();
  private final ObjectMapper paramsObjectMapper = new ObjectMapper();
  private volatile LongSupplier monotonicNanos = System::nanoTime;

  @Transactional
  public void createInquiryAcceptedNotification(Session session, Consultant consultant) {
    if (session == null || session.getUser() == null || session.getUser().getUserId() == null) {
      return;
    }

    String consultantName = resolveConsultantName(consultant);
    Map<String, Object> params = baseParams(session);
    params.put("consultantName", consultantName);
    createEvent(
        session.getUser().getUserId(),
        "inquiry.accepted",
        CATEGORY_SYSTEM,
        "Inquiry accepted",
        String.format("Your request was accepted by %s. Chat is now active.", consultantName),
        serializeParams(params),
        buildSessionActionPath(session),
        session.getId(),
        session.getTenantId());
  }

  /** FE#1876: bell type for the existing counsellor when a same-topic conversation starts. */
  public static final String TOPIC_DUPLICATE_STARTED_EVENT = "topic_duplicate.started";

  /**
   * FE#1876: bell entry for the existing conversation's counsellor, at most once per (existing,
   * new) pair. The params carry ids only; the new centre is not named.
   *
   * @return true only when this call persisted the entry; false when it already existed or there is
   *     no counsellor to notify
   */
  public boolean createTopicDuplicateStartedNotification(Session existing, Long newSessionId) {
    if (existing == null
        || existing.getId() == null
        || newSessionId == null
        || existing.getConsultant() == null
        || existing.getConsultant().getId() == null
        || existing.getConsultant().getId().isBlank()) {
      return false;
    }
    String recipientId = existing.getConsultant().getId();
    String key = topicDuplicateStartedKey(existing, newSessionId);
    Map<String, Object> params = baseParams(existing);
    params.put("topicId", existing.getMainTopicId());
    return persistOnce(
        key,
        recipientId,
        TOPIC_DUPLICATE_STARTED_EVENT,
        CATEGORY_SYSTEM,
        "Another counselling on the same topic",
        String.format(
            "Another counselling on the topic of chat #%s has started.", existing.getId()),
        serializeParams(params),
        buildSessionActionPathForRecipient(existing, recipientId, null),
        existing.getId(),
        existing.getTenantId());
  }

  /**
   * FE#1876: releases the once-per-pair marker when the room notice was not delivered, so a later
   * acceptance run can deliver it. Commits on its own, like the write.
   */
  public void removeTopicDuplicateStartedNotification(Session existing, Long newSessionId) {
    if (existing == null
        || existing.getId() == null
        || newSessionId == null
        || existing.getConsultant() == null
        || existing.getConsultant().getId() == null
        || existing.getConsultant().getId().isBlank()) {
      return;
    }
    deduplicationWriter.deleteInNewTransaction(
        existing.getConsultant().getId(), topicDuplicateStartedKey(existing, newSessionId));
  }

  private static String topicDuplicateStartedKey(Session existing, Long newSessionId) {
    return TOPIC_DUPLICATE_STARTED_EVENT + ":" + existing.getId() + ":" + newSessionId;
  }

  @Transactional
  public void createSupervisorAddedNotification(
      Session session, String recipientUserId, String supervisorName) {
    Map<String, Object> params = baseParams(session);
    putIfPresent(params, "supervisorName", supervisorName);
    createEvent(
        recipientUserId,
        "supervisor.added",
        CATEGORY_SYSTEM,
        "Consultant added to your chat",
        String.format(
            "%s was added as a consultant supervisor to your chat #%s.",
            safeValue(supervisorName, "A supervisor"), session.getId()),
        serializeParams(params),
        buildSessionActionPath(session),
        session.getId(),
        session.getTenantId());
  }

  /**
   * WP-06 Slice 2b: notify the consultant who was just assigned as supervisor. Extracted from
   * SessionSupervisorController so every event_notification producer goes through this service and
   * carries structured params uniformly.
   */
  @Transactional
  public void createSupervisorAssignedNotification(Session session, String recipientConsultantId) {
    if (session == null || recipientConsultantId == null || recipientConsultantId.isBlank()) {
      return;
    }
    createEvent(
        recipientConsultantId,
        "supervisor.assigned",
        CATEGORY_SYSTEM,
        "Supervisor assignment",
        String.format("You were added as supervisor to chat #%s.", session.getId()),
        serializeParams(baseParams(session)),
        buildSessionActionPath(session, null, true),
        session.getId(),
        session.getTenantId());
  }

  /** ORISO-Frontend#2500: the advice seeker's appointment was cancelled by the absence. */
  public static final String APPOINTMENT_CANCELLED_ABSENCE_EVENT = "appointment.cancelled.absence";

  /** ORISO-Frontend#2500: the counsellor's record of what their absence cancelled. */
  public static final String ABSENCE_APPOINTMENTS_CANCELLED_EVENT =
      "absence.appointments.cancelled";

  /**
   * ORISO-Frontend#2500: tells the advice seeker in the app that an appointment does not take place
   * because their counsellor is away. Only the appointment's id and the reason travel: the feed is
   * stored in plaintext, so the time is not written here; the Frontend loads it through the
   * appointment endpoint when it shows the card (ORISO-UserService#1874).
   */
  @Transactional
  public void createAppointmentCancelledForAbsenceNotification(SessionAppointment appointment) {
    Session session = appointment == null ? null : appointment.getSession();
    if (session == null || session.getUser() == null) {
      return;
    }
    Map<String, Object> params = baseParams(session);
    if (appointment.getId() != null) {
      params.put("appointmentId", appointment.getId().toString());
    }
    params.put("reason", "COUNSELLOR_ABSENT");
    createEvent(
        session.getUser().getUserId(),
        APPOINTMENT_CANCELLED_ABSENCE_EVENT,
        CATEGORY_SYSTEM,
        "Appointment cancelled",
        "Your appointment does not take place because your counsellor is away.",
        serializeParams(params),
        buildSessionActionPath(session),
        session.getId(),
        session.getTenantId());
  }

  /** ORISO-UserService#1000: an unresolved blocker conflict cancelled the appointment. */
  public static final String APPOINTMENT_CANCELLED_CONFLICT_EVENT =
      "appointment.cancelled.conflict";

  /**
   * ORISO-UserService#1000 (ADR-020): tells both sides in the app that an appointment does not take
   * place because the counsellor blocked its time and did not resolve the conflict before its
   * deadline. The advice seeker only learns that it was cancelled; the counsellor also why. As
   * above, no time is written here (ORISO-UserService#1874).
   */
  @Transactional
  public void createAppointmentCancelledForConflictNotifications(SessionAppointment appointment) {
    Session session = appointment == null ? null : appointment.getSession();
    if (session == null) {
      return;
    }
    Map<String, Object> params = baseParams(session);
    if (appointment.getId() != null) {
      params.put("appointmentId", appointment.getId().toString());
    }
    params.put("reason", "BLOCKER_CONFLICT_UNRESOLVED");
    if (session.getUser() != null) {
      createEvent(
          session.getUser().getUserId(),
          APPOINTMENT_CANCELLED_CONFLICT_EVENT,
          CATEGORY_SYSTEM,
          "Appointment cancelled",
          "Your appointment does not take place. Your counsellor is not available at that time.",
          serializeParams(params),
          buildSessionActionPath(session),
          session.getId(),
          session.getTenantId());
    }
    if (session.getConsultant() != null) {
      createEvent(
          session.getConsultant().getId(),
          APPOINTMENT_CANCELLED_CONFLICT_EVENT,
          CATEGORY_SYSTEM,
          "Appointment cancelled",
          "An appointment was cancelled because it overlapped a blocker and the conflict was not"
              + " resolved in time.",
          serializeParams(params),
          buildSessionActionPath(session),
          session.getId(),
          session.getTenantId());
    }
  }

  /** ORISO-Frontend#2500: one entry for the counsellor per run that cancelled something. */
  @Transactional
  public void createAbsenceCancellationRecord(Consultant consultant, int cancelled) {
    if (consultant == null || cancelled <= 0) {
      return;
    }
    Map<String, Object> params = new LinkedHashMap<>();
    params.put("cancelled", cancelled);
    createEvent(
        consultant.getId(),
        ABSENCE_APPOINTMENTS_CANCELLED_EVENT,
        CATEGORY_SYSTEM,
        "Appointments cancelled",
        String.format("Your absence cancelled %d appointment(s).", cancelled),
        serializeParams(params),
        null,
        null,
        consultant.getTenantId());
  }

  @Transactional
  public void createSupervisorRemovedNotification(
      Session session, String recipientUserId, String supervisorName) {
    if (session == null || recipientUserId == null || recipientUserId.isBlank()) {
      return;
    }
    Map<String, Object> params = baseParams(session);
    putIfPresent(params, "supervisorName", supervisorName);
    createEvent(
        recipientUserId,
        "supervisor.removed",
        CATEGORY_SYSTEM,
        "Supervisor removed",
        String.format(
            "%s was removed from supervision for chat #%s.",
            safeValue(supervisorName, "A supervisor"), session.getId()),
        serializeParams(params),
        buildSessionActionPath(session),
        session.getId(),
        session.getTenantId());
  }

  /**
   * ORISO-Frontend#2494 *6: one entry for the advice seeker when the counsellor replaced the
   * supervisor and chose to tell them. A caller addressing the advice seeker passes {@code
   * ConsultantDisplayNameResolver#resolveClientDisplayName}: the public display name or null, never
   * a real name (ADR-002 §2) and never a login (ORISO-Frontend#2934). Null names fall back to "A
   * supervisor" / "the previous supervisor" and are left out of the params. Staff callers pass
   * internal names.
   */
  @Transactional
  public void createSupervisorReplacedNotification(
      Session session, String recipientUserId, String previousName, String supervisorName) {
    if (session == null || recipientUserId == null || recipientUserId.isBlank()) {
      return;
    }
    Map<String, Object> params = baseParams(session);
    putIfPresent(params, "supervisorName", supervisorName);
    putIfPresent(params, "previousSupervisorName", previousName);
    createEvent(
        recipientUserId,
        "supervisor.replaced",
        CATEGORY_SYSTEM,
        "Supervisor changed",
        String.format(
            "%s now supervises chat #%s in place of %s.",
            safeValue(supervisorName, "A supervisor"),
            session.getId(),
            safeValue(previousName, "the previous supervisor")),
        serializeParams(params),
        buildSessionActionPathForRecipient(session, recipientUserId, null),
        session.getId(),
        session.getTenantId());
  }

  /**
   * ADR-002 §2 / ORISO-UserService#1201: the recipient of this entry is the <b>advice seeker</b>,
   * so it carries no counsellor name — neither the previous one nor the current one.
   *
   * <p>It took two names before. Naming both is a wider disclosure than the rename itself: it
   * publishes a rename <em>history</em>, and when no pseudonym was stored those two names were the
   * counsellor's real name, old and new. The advice seeker's actual question is only "why is this
   * person suddenly called something else", which the neutral sentence answers; the current name is
   * already visible in the room, so repeating it here adds nothing and costs the guarantee.
   *
   * <p>The names are absent from the signature, not merely unused, so a caller cannot pass one.
   */
  @Transactional
  public void createCounselorRenamedNotification(Session session, String recipientUserId) {
    if (session == null || recipientUserId == null || recipientUserId.isBlank()) {
      return;
    }
    Map<String, Object> params = baseParams(session);
    params.put("changedAt", LocalDateTime.now(ZoneOffset.UTC).toString());
    createEvent(
        recipientUserId,
        "counselor.renamed",
        CATEGORY_SYSTEM,
        "Counselor name updated",
        String.format(
            "The name shown for your counselor in chat #%s has changed.", session.getId()),
        serializeParams(params),
        buildSessionActionPath(session),
        session.getId(),
        session.getTenantId());
  }

  /**
   * WP-06 Slice 2 (Tier 1): persist a "New client request" timeline event ({@code request.new}) for
   * each eligible consultant when a new enquiry is created. The recipient population mirrors the
   * consultants already notified by email — the Activity Timeline is the consultant's inbox.
   *
   * <p>Carries structured params (ADR-AT-01) for client-side rendering, plus a title/text fallback
   * so today's frontend renders the same card until it reads params. Best-effort: persisting a
   * notification must never break enquiry creation, so per-recipient failures are swallowed and
   * logged.
   */
  @Transactional
  /**
   * ADR-018 §11 / ORISO-UserService#926: <b>exactly one</b> Activity Timeline entry for the whole
   * Erstantwort, targeting the chat.
   *
   * <p>One entry, not one per open action. A person who has just written a first message about
   * something hard should not receive three to-do items in response — that was the explicit
   * rejection recorded in ADR-018 §11.
   *
   * <p>This is also the "narrow exception" the issue asks for, and it is narrow by construction
   * rather than by a flag: system notifications are filtered out of the timeline on the <b>Matrix
   * ingestion</b> path ({@code legacySystemNotificationMarker}), where an unfiltered system message
   * would produce a timeline row for every internal event in every room. That filter stays exactly
   * as strict as it is. The Erstantwort instead writes its own single row here, from the enquiry
   * facade, so nothing else slips through with it.
   *
   * <p>Failures are swallowed: a missing timeline row must never fail the enquiry.
   *
   * @param session the session whose advice seeker received the Erstantwort
   */
  public void createFirstResponseNotification(Session session) {
    if (session == null || session.getUser() == null) {
      return;
    }
    var recipientUserId = session.getUser().getUserId();
    if (recipientUserId == null || recipientUserId.isBlank()) {
      return;
    }
    try {
      createEvent(
          recipientUserId,
          "first_response.received",
          CATEGORY_SYSTEM,
          "Ihre ersten Schritte",
          "Wir haben Ihnen im Chat die wichtigsten Informationen geschrieben.",
          /* The frontend resolves the room reference out of `params`. Without them
          the entry still renders but has no chat to open, which for the single
          timeline entry the Erstantwort is allowed to produce means the person is
          told something happened and given no way back to it. */
          serializeParams(baseParams(session)),
          buildAskerSessionActionPath(session),
          session.getId(),
          session.getTenantId());
    } catch (RuntimeException ex) {
      log.warn(
          "Could not persist first_response.received notification for session {}",
          session.getId(),
          ex);
    }
  }

  /** The advice seeker's own view of their conversation — never the consultant preview list. */
  private String buildAskerSessionActionPath(Session session) {
    String listPath = "/sessions/user/view";
    if (session == null || session.getId() == null) {
      return listPath;
    }
    var roomRef = session.getMatrixRoomId();
    if (roomRef == null || roomRef.isBlank()) {
      return listPath;
    }
    return listPath + "/" + roomRef + "/" + session.getId();
  }

  public void createNewClientRequestNotifications(
      Session session, Collection<String> recipientConsultantIds) {
    if (session == null || recipientConsultantIds == null) {
      return;
    }
    String actionPath = buildEnquiryActionPath(session);
    String params = buildNewClientRequestParams(session);
    recipientConsultantIds.stream()
        .filter(id -> id != null && !id.isBlank())
        .distinct()
        .forEach(
            consultantId -> {
              try {
                createEvent(
                    consultantId,
                    "request.new",
                    CATEGORY_SYSTEM,
                    "New client request",
                    "A new client request is waiting.",
                    params,
                    actionPath,
                    session.getId(),
                    session.getTenantId());
              } catch (RuntimeException ex) {
                log.warn(
                    "Could not persist request.new notification for consultant {} (session {})",
                    consultantId,
                    session.getId(),
                    ex);
              }
            });
  }

  /** Enquiry events that announce an open request to every eligible consultant. */
  static final Set<String> OPEN_ENQUIRY_EVENT_TYPES =
      Set.of("request.new", "waiting_room.client.joined");

  /**
   * ORISO-Frontend#1472: once a consultant has accepted an enquiry, the "New client request" and
   * "Client joined the waiting room" entries of the other consultants are stale — opening them only
   * tells the colleague that someone else took the case. Remove them and nudge those clients to
   * refresh their feed. The accepting consultant keeps their own entry; it leads into their case.
   *
   * <p>Best-effort: cleaning up the timeline must never fail the acceptance. Callers run it after
   * the acceptance has committed; it always opens its own transaction so it never joins (and can
   * never mark rollback-only) the caller's.
   */
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public void retireOpenEnquiryNotifications(Session session, String acceptingConsultantId) {
    if (session == null
        || session.getId() == null
        || acceptingConsultantId == null
        || acceptingConsultantId.isBlank()) {
      return;
    }
    try {
      List<String> otherRecipients =
          eventNotificationRepository.findOtherRecipientsOfSessionEvents(
              session.getId(), OPEN_ENQUIRY_EVENT_TYPES, acceptingConsultantId);
      if (otherRecipients.isEmpty()) {
        return;
      }
      eventNotificationRepository.deleteOpenEnquiryEvents(
          session.getId(), OPEN_ENQUIRY_EVENT_TYPES, acceptingConsultantId);
      otherRecipients.forEach(this::signalFeedUpdatedSafely);
    } catch (RuntimeException ex) {
      log.warn("Could not retire open enquiry notifications for session {}", session.getId(), ex);
    }
  }

  /**
   * WP-06 Slice 3 (Tier 3): persist a {@code waiting_room.client.joined} timeline event for each
   * eligible consultant when a client enters the anonymous live-chat waiting room (a new anonymous
   * enquiry). Mirrors the recipients already reached by the {@code NEW_ANONYMOUS_ENQUIRY} live
   * event — the Activity Timeline is the consultant's inbox — and carries the same structured
   * params (ADR-AT-01) plus a title/text fallback. Best-effort: a failed notification must never
   * break anonymous-conversation creation, so per-recipient failures are swallowed and logged.
   */
  @Transactional
  public void createWaitingRoomClientJoinedNotifications(
      Session session, Collection<String> recipientConsultantIds) {
    if (session == null || recipientConsultantIds == null) {
      return;
    }
    String actionPath = buildEnquiryActionPath(session);
    String params = buildNewClientRequestParams(session);
    recipientConsultantIds.stream()
        .filter(id -> id != null && !id.isBlank())
        .distinct()
        .forEach(
            consultantId -> {
              try {
                createEvent(
                    consultantId,
                    "waiting_room.client.joined",
                    CATEGORY_SYSTEM,
                    "Client joined the waiting room",
                    "A client is waiting in the live chat.",
                    params,
                    actionPath,
                    session.getId(),
                    session.getTenantId());
              } catch (RuntimeException ex) {
                log.warn(
                    "Could not persist waiting_room.client.joined notification for consultant {} "
                        + "(session {})",
                    consultantId,
                    session.getId(),
                    ex);
              }
            });
  }

  /** ORISO-Frontend#1952: bell type for a knock on a direct-link call. */
  public static final String CALL_KNOCK_REQUESTED_EVENT = "call.knock.requested";

  /**
   * ORISO-Frontend#1952: someone opened the counsellor's audio or video direct link and knocks on
   * the call in their conversation. Without this the counsellor heard nothing: the knock only sat
   * in a list read inside a running call. The entry goes to the counsellor of the conversation (the
   * link owner, ADR-029 §2), plays the calls-family tone, and one click starts (or rejoins) the
   * call in that conversation, where the counsellor lets the person in. The roomRef param names
   * that conversation's room; the action path is the fallback that opens it.
   *
   * <p>Once per knock (the knock id is the deduplication key), written in its own transaction like
   * every once-only entry, so it is in the feed when the feed-update signal reaches the client. The
   * params carry the medium and the conversation, never who knocks. Best-effort: a failed entry
   * never fails the knock. REQUIRES_NEW: the caller runs this in afterCommit, where the knock's
   * finished transaction is still bound and a joined transaction would never commit.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void createCallKnockRequestedNotification(
      Session session, de.caritas.cob.userservice.api.model.GroupChatJoinRequest knock) {
    if (session == null
        || session.getId() == null
        || knock == null
        || knock.getId() == null
        || session.getConsultant() == null
        || session.getConsultant().getId() == null
        || session.getConsultant().getId().isBlank()) {
      return;
    }
    Map<String, Object> params = baseParams(session);
    putIfPresent(params, "medium", knock.getMedium());
    try {
      createEventOnce(
          CALL_KNOCK_REQUESTED_EVENT + ":" + knock.getId(),
          session.getConsultant().getId(),
          CALL_KNOCK_REQUESTED_EVENT,
          CATEGORY_SYSTEM,
          "Someone is knocking",
          "Someone wants to join your call.",
          serializeParams(params),
          buildSessionActionPath(session, null, true),
          session.getId(),
          session.getTenantId());
    } catch (RuntimeException ex) {
      log.warn(
          "Could not persist call.knock.requested notification for knock {} (session {})",
          knock.getId(),
          session.getId(),
          ex);
    }
  }

  public static final String DELETION_SCHEDULED_EVENT = "session.deletion_scheduled";

  /**
   * ORISO-Frontend#3064: the advice seeker deleted this chat or their account; the counsellor can
   * read the chat until {@code readableUntil} (UTC). Names nobody: the text says only what happened
   * and until when.
   */
  public void createDeletionScheduledNotification(
      Session session, java.time.LocalDateTime readableUntil) {
    if (session == null
        || session.getId() == null
        || readableUntil == null
        || session.getConsultant() == null
        || session.getConsultant().getId() == null
        || session.getConsultant().getId().isBlank()) {
      return;
    }
    Map<String, Object> params = baseParams(session);
    params.put("readableUntil", CustomLocalDateTime.toIsoTime(readableUntil));
    createEventOnce(
        deletionScheduledKey(session.getId()),
        session.getConsultant().getId(),
        DELETION_SCHEDULED_EVENT,
        CATEGORY_SYSTEM,
        "Chat will be deleted",
        "An advice seeker deleted a chat. You can still read it for a limited time.",
        serializeParams(params),
        buildSessionActionPath(session, null, true),
        session.getId(),
        session.getTenantId());
  }

  /** The deletion was called off or carried out: the date in the notice no longer holds. */
  public void removeDeletionScheduledNotification(String consultantId, Long sessionId) {
    if (consultantId != null && sessionId != null) {
      deduplicationWriter.deleteInNewTransaction(consultantId, deletionScheduledKey(sessionId));
    }
  }

  private static String deletionScheduledKey(Long sessionId) {
    return DELETION_SCHEDULED_EVENT + ":" + sessionId;
  }

  public static final String DIRECT_INVITATION_RENEWAL_REQUESTED_EVENT =
      "direct_invitation.renewal_requested";

  /**
   * "Neuen Link anfragen" (ORISO-Frontend#2252): a person in a direct invitation's conversation
   * asks its counsellor for a new link. One notice per person and token; the card offers "Neuen
   * Link senden" with {@code linkId}. A notice that could not be stored throws, so the request
   * never answers "sent" for nothing.
   */
  public void createDirectInvitationRenewalRequestedNotification(
      Session session, Long linkId, String requesterUserId, String token) {
    if (session == null
        || session.getId() == null
        || linkId == null
        || session.getConsultant() == null
        || session.getConsultant().getId() == null
        || session.getConsultant().getId().isBlank()) {
      // Nobody to tell: the request must not read as delivered.
      throw new IllegalStateException("The invitation's conversation has no counsellor");
    }
    Map<String, Object> params = baseParams(session);
    params.put("linkId", linkId);
    createEventOnce(
        truncateKey(
            DIRECT_INVITATION_RENEWAL_REQUESTED_EVENT
                + ":"
                + linkId
                + ":"
                + requesterUserId
                + ":"
                + Integer.toHexString(token == null ? 0 : token.hashCode())),
        session.getConsultant().getId(),
        DIRECT_INVITATION_RENEWAL_REQUESTED_EVENT,
        CATEGORY_SYSTEM,
        "New link requested",
        "Someone asks for a new link to your appointment.",
        serializeParams(params),
        buildSessionActionPath(session, null, true),
        session.getId(),
        session.getTenantId());
  }

  private static String truncateKey(String key) {
    return key.length() <= MAX_DEDUPLICATION_KEY_LENGTH
        ? key
        : key.substring(0, MAX_DEDUPLICATION_KEY_LENGTH);
  }

  private String buildNewClientRequestParams(Session session) {
    Map<String, Object> params = baseParams(session);
    if (session.getAgencyId() != null) {
      params.put("agencyId", session.getAgencyId());
    }
    if (session.getMainTopicId() != null) {
      params.put("topicId", session.getMainTopicId());
    }
    params.put("consultingTypeId", session.getConsultingTypeId());
    return serializeParams(params);
  }

  // WP-06 Slice 2b: structured params for message/thread events. Per ADR-AT-01 these carry only
  // non-content metadata (sender label, content class, recipient role, thread id) — NEVER the
  // message preview/body, which stays client-hydrated from the Matrix room.
  private String buildMessageParams(
      Session session,
      String senderName,
      String contentClass,
      String recipientRole,
      String matrixEventId) {
    Map<String, Object> params = baseParams(session);
    putIfPresent(params, "senderName", senderName);
    putIfPresent(params, "contentClass", contentClass);
    putIfPresent(params, "recipientRole", recipientRole);
    putIfPresent(params, "matrixEventId", matrixEventId);
    return serializeParams(params);
  }

  private String buildThreadReplyParams(
      Session session,
      String senderName,
      String contentClass,
      String threadRootId,
      String recipientRole,
      String matrixEventId) {
    Map<String, Object> params = baseParams(session);
    putIfPresent(params, "senderName", senderName);
    putIfPresent(params, "contentClass", contentClass);
    putIfPresent(params, "threadRootId", threadRootId);
    putIfPresent(params, "recipientRole", recipientRole);
    putIfPresent(params, "matrixEventId", matrixEventId);
    return serializeParams(params);
  }

  /**
   * Seed a params map with the session id every timeline event references, plus the Matrix room
   * reference when the session has one (#846) — the frontend resolves rooms from params instead of
   * string-splitting actionPath.
   */
  private Map<String, Object> baseParams(Session session) {
    Map<String, Object> params = new LinkedHashMap<>();
    if (session != null)
      params.put(
          "conversationType", AskerNotificationChannelPolicy.conversationType(session).name());
    if (session != null && session.getId() != null) {
      params.put("sessionId", session.getId());
    }
    if (session != null
        && session.getMatrixRoomId() != null
        && !session.getMatrixRoomId().isBlank()) {
      params.put("roomRef", session.getMatrixRoomId());
    }
    return params;
  }

  private void putIfPresent(Map<String, Object> params, String key, String value) {
    if (value != null && !value.isBlank()) {
      params.put(key, value);
    }
  }

  /**
   * Structured params for a session-scoped event whose card needs nothing beyond the session itself
   * (#1010, task 1a).
   *
   * @param session the session the event belongs to
   * @return serialized params, or {@code null} if the session carries nothing to reference
   */
  public String buildSessionScopedParams(Session session) {
    return serializeParams(baseParams(session));
  }

  /**
   * Structured params for the case-handover events (#1010, task 1a).
   *
   * <p>Deliberately carries no free text. The counsellor-written explanation used to be formatted
   * into the notification's {@code text} column and kept there indefinitely, which made {@code
   * event_notification} the one place where counselling content sat in plaintext. It stays
   * available on demand through the handover-request API — {@code caseHandoverRequestId} is part of
   * the params and of the action path — so nothing is lost by not storing a copy here.
   *
   * @param session the session being handed over
   * @param requesterName display name of the requesting counsellor
   * @param reasonCode machine-readable reason, for client-side i18n
   * @param reasonLabel human-readable reason drawn from the configured reason policy
   * @param caseHandoverRequestId the handover request, or {@code null} when not applicable
   * @return serialized params
   */
  public String buildCaseHandoverParams(
      Session session,
      String requesterName,
      String reasonCode,
      String reasonLabel,
      Long caseHandoverRequestId) {
    return buildCaseHandoverParams(
        session, requesterName, reasonCode, reasonLabel, caseHandoverRequestId, null);
  }

  public String buildCaseHandoverParams(
      Session session,
      String requesterName,
      String reasonCode,
      String reasonLabel,
      Long caseHandoverRequestId,
      String clientConsent) {
    return buildCaseHandoverParams(
        session,
        requesterName,
        reasonCode,
        reasonLabel,
        caseHandoverRequestId,
        clientConsent,
        null);
  }

  /**
   * As above, plus the request's frozen {@code accessType} ({@code TAKEOVER} or {@code CO_ACCESS})
   * so the advice seeker's card can tell a takeover from temporary access (ORISO-Frontend#2714).
   */
  public String buildCaseHandoverParams(
      Session session,
      String requesterName,
      String reasonCode,
      String reasonLabel,
      Long caseHandoverRequestId,
      String clientConsent,
      String accessType) {
    Map<String, Object> params = baseParams(session);
    putIfPresent(params, "requesterName", requesterName);
    putIfPresent(params, "reasonCode", reasonCode);
    putIfPresent(params, "reasonLabel", reasonLabel);
    if (caseHandoverRequestId != null) {
      params.put("caseHandoverRequestId", caseHandoverRequestId);
    }
    putIfPresent(params, "clientConsent", clientConsent);
    putIfPresent(params, "accessType", accessType);
    return serializeParams(params);
  }

  /**
   * ORISO-Frontend#2934: the case went back to a counsellor who had it before. Marked {@code
   * handBack} so the advice seeker's notification centre words it as "back", not as a new
   * counsellor. {@code requesterName} is the public display name or null, never the login.
   */
  public String buildCaseHandBackParams(Session session, String requesterName) {
    Map<String, Object> params = baseParams(session);
    putIfPresent(params, "requesterName", requesterName);
    params.put("accessType", "TAKEOVER");
    params.put("handBack", true);
    return serializeParams(params);
  }

  /**
   * FE#2494 *4: a Teamberatung colleague asks to take the case over. Only the access type goes out,
   * so the advice seeker's card can say "möchte Ihren Fall übernehmen"; the reason stays
   * staff-only.
   */
  public String buildCaseHandoverTakeoverParams(
      Session session, String requesterName, Long caseHandoverRequestId, String clientConsent) {
    Map<String, Object> params = baseParams(session);
    putIfPresent(params, "requesterName", requesterName);
    if (caseHandoverRequestId != null) {
      params.put("caseHandoverRequestId", caseHandoverRequestId);
    }
    putIfPresent(params, "clientConsent", clientConsent);
    params.put("accessType", "TAKEOVER");
    return serializeParams(params);
  }

  /** Redacted recipient-offer metadata. Free-text reason and explanation stay out of events. */
  public String buildCaseHandoverOfferParams(
      Session session, String initiatorName, Long caseHandoverRequestId) {
    Map<String, Object> params = baseParams(session);
    putIfPresent(params, "initiatorName", initiatorName);
    if (caseHandoverRequestId != null) {
      params.put("caseHandoverRequestId", caseHandoverRequestId);
    }
    return serializeParams(params);
  }

  private String serializeParams(Map<String, Object> params) {
    if (params == null || params.isEmpty()) {
      return null;
    }
    try {
      return paramsObjectMapper.writeValueAsString(params);
    } catch (JsonProcessingException ex) {
      log.warn("Could not serialize event_notification params", ex);
      return null;
    }
  }

  @Transactional
  public void createMessageNotificationFromRoom(
      String roomId, String senderUserId, String messagePreview) {
    createMessageNotificationFromRoom(roomId, senderUserId, messagePreview, false, null);
  }

  @Transactional
  public void createMessageNotificationFromRoom(
      String roomId, String senderUserId, PrivacyEnvelope envelope) {
    createMessageNotificationFromRoom(roomId, senderUserId, null, false, envelope);
  }

  @Transactional
  public void createMessageNotificationFromRoom(
      String roomId, String senderUserId, String messagePreview, boolean supervisorMessage) {
    createMessageNotificationFromRoom(
        roomId, senderUserId, messagePreview, supervisorMessage, null);
  }

  /**
   * ADR-002 §2 / ORISO-UserService#1201: there is deliberately no {@code senderDisplayName}
   * parameter. This notification is addressed to the other party, and the sender's name is not the
   * sender's to choose: {@code senderUserId} comes from the authenticated principal, so the server
   * can always look the sender up and apply the publication rule itself.
   */
  @Transactional
  public void createMessageNotificationFromRoom(
      String roomId,
      String senderUserId,
      String messagePreview,
      boolean supervisorMessage,
      PrivacyEnvelope envelope) {
    if (roomId == null || roomId.isBlank()) {
      return;
    }

    Optional<Session> sessionOpt = sessionRepository.findByMatrixRoomId(roomId);
    if (sessionOpt.isEmpty()) {
      return;
    }
    if (legacySystemNotificationMarker(messagePreview) != null) {
      return;
    }

    Session session = sessionOpt.get();
    String senderLabel = resolveSenderName(senderUserId);
    String text = buildMessageNotificationText(senderLabel, envelope);
    String contentClass = envelope != null ? envelope.getContentClass() : null;
    String matrixEventId = envelope != null ? envelope.getMessageId() : null;

    if (!supervisorMessage
        && session.getUser() != null
        && session.getUser().getUserId() != null
        && !session.getUser().getUserId().equals(senderUserId)
        && !shouldSuppressNotification(session.getUser().getUserId(), roomId, null)) {
      createMessageEventDeduplicated(
          "message.new",
          matrixEventId,
          session.getUser().getUserId(),
          "New message",
          text,
          buildMessageParams(session, senderLabel, contentClass, "user", matrixEventId),
          buildSessionActionPathForRecipient(session, session.getUser().getUserId(), null),
          session.getId(),
          session.getTenantId());
    }

    if (session.getConsultant() != null
        && session.getConsultant().getId() != null
        && !session.getConsultant().getId().equals(senderUserId)
        && !shouldSuppressNotification(session.getConsultant().getId(), roomId, null)) {
      createMessageEventDeduplicated(
          "message.new",
          matrixEventId,
          session.getConsultant().getId(),
          "New message",
          text,
          buildMessageParams(session, senderLabel, contentClass, "consultant", matrixEventId),
          buildSessionActionPathForRecipient(session, session.getConsultant().getId(), null),
          session.getId(),
          session.getTenantId());
    }
  }

  @Transactional
  public void createThreadReplyNotificationFromRoom(
      String roomId, String senderUserId, String threadRootId, PrivacyEnvelope envelope) {
    createThreadReplyNotificationFromRoom(
        roomId, senderUserId, null, threadRootId, false, null, envelope);
  }

  @Transactional
  public void createThreadReplyNotificationFromRoom(
      String roomId, String senderUserId, String messagePreview, String threadRootId) {
    createThreadReplyNotificationFromRoom(
        roomId, senderUserId, messagePreview, threadRootId, false, null, null);
  }

  @Transactional
  public void createThreadReplyNotificationFromRoom(
      String roomId,
      String senderUserId,
      String messagePreview,
      String threadRootId,
      boolean supervisorMessage,
      String threadParentPreview) {
    createThreadReplyNotificationFromRoom(
        roomId,
        senderUserId,
        messagePreview,
        threadRootId,
        supervisorMessage,
        threadParentPreview,
        null);
  }

  /** No {@code senderDisplayName} parameter, for the reason given on the message variant. */
  @Transactional
  public void createThreadReplyNotificationFromRoom(
      String roomId,
      String senderUserId,
      String messagePreview,
      String threadRootId,
      boolean supervisorMessage,
      String threadParentPreview,
      PrivacyEnvelope envelope) {
    if (roomId == null || roomId.isBlank()) {
      return;
    }

    Optional<Session> sessionOpt = sessionRepository.findByMatrixRoomId(roomId);
    if (sessionOpt.isEmpty()) {
      return;
    }
    if (legacySystemNotificationMarker(messagePreview) != null) {
      return;
    }

    Session session = sessionOpt.get();
    String senderLabel = resolveSenderName(senderUserId);
    String text = buildThreadReplyNotificationText(senderLabel, envelope);
    String contentClass = envelope != null ? envelope.getContentClass() : null;
    String matrixEventId = envelope != null ? envelope.getMessageId() : null;

    if (!supervisorMessage
        && session.getUser() != null
        && session.getUser().getUserId() != null
        && !session.getUser().getUserId().equals(senderUserId)
        && !shouldSuppressNotification(session.getUser().getUserId(), roomId, threadRootId)) {
      createMessageEventDeduplicated(
          "thread.reply.new",
          matrixEventId,
          session.getUser().getUserId(),
          "New thread reply",
          text,
          buildThreadReplyParams(
              session, senderLabel, contentClass, threadRootId, "user", matrixEventId),
          buildSessionActionPathForRecipient(session, session.getUser().getUserId(), threadRootId),
          session.getId(),
          session.getTenantId());
    }

    if (session.getConsultant() != null
        && session.getConsultant().getId() != null
        && !session.getConsultant().getId().equals(senderUserId)
        && !shouldSuppressNotification(session.getConsultant().getId(), roomId, threadRootId)) {
      createMessageEventDeduplicated(
          "thread.reply.new",
          matrixEventId,
          session.getConsultant().getId(),
          "New thread reply",
          text,
          buildThreadReplyParams(
              session, senderLabel, contentClass, threadRootId, "consultant", matrixEventId),
          buildSessionActionPathForRecipient(
              session, session.getConsultant().getId(), threadRootId),
          session.getId(),
          session.getTenantId());
    }
  }

  /**
   * ORISO-UserService#1510: the row of each counsellor @-mentioned in this message says so. It is
   * the same message row, under the same key, so a person never gets two rows for one message. Call
   * this before the ordinary fan-out, which then finds the row written. Where the Matrix listener
   * won the race, the row it wrote is marked instead. A mentioned colleague is not always the
   * conversation's counsellor, so the link always opens the counsellor view.
   */
  @Transactional
  public void createMentionNotifications(
      String roomId,
      String senderUserId,
      String threadRootId,
      PrivacyEnvelope envelope,
      Set<String> recipientUserIds) {
    String matrixEventId = envelope != null ? envelope.getMessageId() : null;
    if (roomId == null || roomId.isBlank() || matrixEventId == null || matrixEventId.isBlank()) {
      return;
    }
    Session session = sessionRepository.findByMatrixRoomId(roomId).orElse(null);
    if (session == null) {
      return;
    }
    boolean threadReply = threadRootId != null && !threadRootId.isBlank();
    String eventType = threadReply ? "thread.reply.new" : "message.new";
    String deduplicationKey = eventType + ":" + matrixEventId;
    if (deduplicationKey.length() > MAX_DEDUPLICATION_KEY_LENGTH) {
      return;
    }
    String senderLabel = resolveSenderName(senderUserId);
    String text =
        threadReply
            ? buildThreadReplyNotificationText(senderLabel, envelope)
            : buildMessageNotificationText(senderLabel, envelope);
    for (String recipientUserId : recipientUserIds) {
      if (shouldSuppressMention(recipientUserId, roomId, threadRootId)) {
        continue;
      }
      boolean written =
          persistOnce(
              deduplicationKey,
              recipientUserId,
              eventType,
              CATEGORY_MESSAGE,
              threadReply ? "New thread reply" : "New message",
              text,
              buildMentionParams(
                  session, senderLabel, envelope.getContentClass(), threadRootId, matrixEventId),
              buildSessionActionPath(session, threadRootId, true),
              session.getId(),
              session.getTenantId());
      if (!written
          && deduplicationWriter.markMentionedInNewTransaction(
              recipientUserId, deduplicationKey, session.getId())) {
        signalFeedUpdatedSafely(recipientUserId);
      }
    }
  }

  private String buildMentionParams(
      Session session,
      String senderName,
      String contentClass,
      String threadRootId,
      String matrixEventId) {
    Map<String, Object> params = baseParams(session);
    putIfPresent(params, "senderName", senderName);
    putIfPresent(params, "contentClass", contentClass);
    putIfPresent(params, "threadRootId", threadRootId);
    putIfPresent(params, "recipientRole", "consultant");
    putIfPresent(params, "matrixEventId", matrixEventId);
    params.put("mentioned", true);
    return serializeParams(params);
  }

  @Transactional(readOnly = true)
  public NotificationFeedResponse getFeed(String recipientUserId, int page, int perPage) {
    return getFeed(recipientUserId, page, perPage, Set.of());
  }

  /**
   * Feed page plus the unread total. With {@code excludeEventTypes} the total leaves those event
   * types out (#1377 display filter, slice 7): the client hides some kinds and the rail badge must
   * be exact rather than "server total minus what happens to be loaded". The rows of the page are
   * never filtered — the client applies its own filter to them — and the response echoes the
   * excluded types so a client can tell an exact total from one an older server ignored.
   */
  @Transactional(readOnly = true)
  public NotificationFeedResponse getFeed(
      String recipientUserId, int page, int perPage, Set<String> excludeEventTypes) {
    int safePage = Math.max(0, page);
    int safePerPage = Math.max(1, Math.min(perPage, 100));
    Set<String> excluded = normaliseEventTypes(excludeEventTypes);

    var pageable = PageRequest.of(safePage, safePerPage);
    List<NotificationItem> items =
        eventNotificationRepository
            .findByRecipientUserIdOrderByCreateDateDescIdDesc(recipientUserId, pageable)
            .stream()
            .map(this::toItem)
            .collect(Collectors.toList());

    return NotificationFeedResponse.builder()
        .items(items)
        .unreadCount(countUnread(recipientUserId, excluded))
        .excludedEventTypes(List.copyOf(excluded))
        .page(safePage)
        .perPage(safePerPage)
        .build();
  }

  /** Unread total, optionally without the given event types (#1377 slice 7). */
  @Transactional(readOnly = true)
  public long countUnread(String recipientUserId, Set<String> excludeEventTypes) {
    Set<String> excluded = normaliseEventTypes(excludeEventTypes);
    if (excluded.isEmpty()) {
      return eventNotificationRepository.countByRecipientUserIdAndReadDateIsNull(recipientUserId);
    }
    return eventNotificationRepository.countByRecipientUserIdAndReadDateIsNullAndEventTypeNotIn(
        recipientUserId, excluded);
  }

  /**
   * Marks every unread row of the given event types read, loaded or not (#1377 slice 7: the
   * client's "hidden ⇒ read" rule no longer stops at the pages it has loaded).
   *
   * @return number of rows marked read
   */
  @Transactional
  public int markAsReadByEventTypes(String recipientUserId, Set<String> eventTypes) {
    Set<String> types = normaliseEventTypes(eventTypes);
    if (types.isEmpty()) {
      return 0;
    }
    return eventNotificationRepository.markReadByEventTypes(
        recipientUserId, types, currentReadDay());
  }

  /** Trimmed, non-blank, de-duplicated; {@code null} reads as empty. */
  private static Set<String> normaliseEventTypes(Set<String> eventTypes) {
    if (eventTypes == null || eventTypes.isEmpty()) {
      return Set.of();
    }
    return eventTypes.stream()
        .filter(type -> type != null && !type.isBlank())
        .map(String::trim)
        .collect(Collectors.toCollection(java.util.TreeSet::new));
  }

  @Transactional
  public void markAsRead(String recipientUserId, Long notificationId) {
    eventNotificationRepository
        .findByIdAndRecipientUserId(notificationId, recipientUserId)
        .ifPresent(
            item -> {
              if (item.getReadDate() == null) {
                item.setReadDate(currentReadDay());
                eventNotificationRepository.save(item);
              }
            });
  }

  @Transactional
  public void markAllAsRead(String recipientUserId) {
    var unread =
        eventNotificationRepository.findByRecipientUserIdAndReadDateIsNull(recipientUserId);
    if (unread.isEmpty()) {
      return;
    }
    var readDay = currentReadDay();
    unread.forEach(item -> item.setReadDate(readDay));
    eventNotificationRepository.saveAll(unread);
  }

  private static LocalDateTime currentReadDay() {
    return LocalDate.now(ZoneOffset.UTC).atStartOfDay();
  }

  @Transactional
  public void clearFeed(String recipientUserId) {
    eventNotificationRepository.deleteByRecipientUserId(recipientUserId);
  }

  public void updateActiveView(String userId, String roomId, String threadRootId, boolean active) {
    updateActiveView(userId, roomId, threadRootId, active, false);
  }

  /**
   * @param mainChatHidden a side panel fills the screen instead of the room's main chat (phone
   *     layout), so a mention in that chat is not seen
   */
  public void updateActiveView(
      String userId, String roomId, String threadRootId, boolean active, boolean mainChatHidden) {
    if (userId == null || userId.isBlank()) {
      return;
    }
    if (!active) {
      activeViewByUserId.remove(userId);
      return;
    }
    if (roomId == null || roomId.isBlank()) {
      activeViewByUserId.remove(userId);
      return;
    }
    activeViewByUserId.put(
        userId,
        new ActiveViewState(roomId, threadRootId, mainChatHidden, monotonicNanos.getAsLong()));
  }

  void setMonotonicNanosForTesting(LongSupplier monotonicNanos) {
    this.monotonicNanos = monotonicNanos;
  }

  @Transactional
  public void createEvent(
      String recipientUserId,
      String eventType,
      String category,
      String title,
      String text,
      String actionPath,
      Long sourceSessionId,
      Long tenantId) {
    createEvent(
        recipientUserId,
        eventType,
        category,
        title,
        text,
        null,
        actionPath,
        sourceSessionId,
        tenantId);
  }

  /**
   * #942: message-type events carry a deterministic deduplication key derived from the Matrix event
   * id, so the Matrix sync listener and the frontend's {@code POST /message-events} for the same
   * message collapse into one row per recipient. Without an event id (legacy callers) the event
   * persists unconditionally, as before.
   */
  private void createMessageEventDeduplicated(
      String eventType,
      String matrixEventId,
      String recipientUserId,
      String title,
      String text,
      String params,
      String actionPath,
      Long sourceSessionId,
      Long tenantId) {
    if (matrixEventId != null && !matrixEventId.isBlank()) {
      String deduplicationKey = eventType + ":" + matrixEventId;
      if (deduplicationKey.length() <= MAX_DEDUPLICATION_KEY_LENGTH) {
        createEventOnce(
            deduplicationKey,
            recipientUserId,
            eventType,
            CATEGORY_MESSAGE,
            title,
            text,
            params,
            actionPath,
            sourceSessionId,
            tenantId);
        return;
      }
      // An oversized key would fail the insert with a truncation error that the
      // dedup path misreads as "already persisted" — persist unconditionally instead.
      log.warn(
          "Deduplication key for event type {} exceeds {} chars; persisting without deduplication",
          eventType,
          MAX_DEDUPLICATION_KEY_LENGTH);
    }
    createEvent(
        recipientUserId,
        eventType,
        CATEGORY_MESSAGE,
        title,
        text,
        params,
        actionPath,
        sourceSessionId,
        tenantId);
  }

  /**
   * Low-level builder. WP-06 / ADR-AT-01: {@code params} carries structured JSON the client renders
   * visible strings from; {@code title}/{@code text} remain a fallback until the frontend renders
   * purely from params.
   */
  @Transactional
  public void createEvent(
      String recipientUserId,
      String eventType,
      String category,
      String title,
      String text,
      String params,
      String actionPath,
      Long sourceSessionId,
      Long tenantId) {
    if (recipientUserId == null || recipientUserId.isBlank()) {
      return;
    }
    eventNotificationRepository.save(
        buildEvent(
            recipientUserId,
            eventType,
            category,
            title,
            text,
            params,
            actionPath,
            sourceSessionId,
            tenantId,
            null));
    // P2 feed-update signal (ADR-020): nudge the recipient's clients to refresh the Activity
    // Timeline now instead of on the next 15 s poll. Best-effort and content-free.
    signalFeedUpdatedSafely(recipientUserId);
  }

  @Transactional
  public Long createAddonNotification(
      String recipientUserId,
      Long tenantId,
      String title,
      String text,
      String params,
      String actionPath,
      Long sourceSessionId) {
    var saved =
        eventNotificationRepository.save(
            buildEvent(
                recipientUserId,
                ADDON_NOTIFICATION_EVENT,
                CATEGORY_SYSTEM,
                title,
                text,
                params,
                actionPath,
                sourceSessionId,
                tenantId,
                null));
    signalFeedUpdatedSafely(recipientUserId);
    return saved.getId();
  }

  /** Keeps invite identity stable across repeated sync batches and application restarts. */
  @Transactional
  public void createCallInvitationNotification(
      de.caritas.cob.userservice.api.service.matrix.MatrixCallConversation session,
      String recipientId,
      boolean consultantRecipient,
      String senderId,
      String callId,
      String mediaRoomId,
      boolean video) {
    if (!isSessionCallParticipant(session, recipientId)) {
      return;
    }
    var params = callParams(session, callId, mediaRoomId);
    params.put("callType", video ? "video" : "audio");
    params.put("callerName", resolveSenderName(senderId));
    String key = callEventKey("call.invited", session.getMatrixRoomId(), callId);
    createEventOnce(
        key,
        recipientId,
        "call.invited",
        CATEGORY_SYSTEM,
        "Call invitation",
        "You were invited to a call.",
        serializeParams(params),
        session.actionPath(consultantRecipient),
        session.getSessionId(),
        session.getTenantId());
  }

  /**
   * One retained start per original invitee and call, independent of devices and listener restarts.
   */
  @Transactional
  public void createCallStartedNotification(
      de.caritas.cob.userservice.api.service.matrix.MatrixCallConversation session,
      String recipientId,
      boolean consultantRecipient,
      String callId,
      String mediaRoomId,
      boolean video) {
    if (!isSessionCallParticipant(session, recipientId)) {
      return;
    }
    var params = callParams(session, callId, mediaRoomId);
    params.put("callType", video ? "video" : "audio");
    String key = callEventKey("call.started", session.getMatrixRoomId(), callId);
    createEventOnce(
        key,
        recipientId,
        "call.started",
        CATEGORY_SYSTEM,
        "Call started",
        "The call has started.",
        serializeParams(params),
        session.actionPath(consultantRecipient),
        session.getSessionId(),
        session.getTenantId());
  }

  @Transactional
  public void createCallEndedNotification(
      de.caritas.cob.userservice.api.service.matrix.MatrixCallConversation session,
      String recipientId,
      boolean consultantRecipient,
      String callId,
      String mediaRoomId,
      long startedAt,
      long endedAt) {
    if (!isSessionCallParticipant(session, recipientId)) {
      return;
    }
    var params = callParams(session, callId, mediaRoomId);
    params.put("durationSeconds", Long.toString(Math.max(0, endedAt - startedAt) / 1000));
    String key = callEventKey("call.ended", session.getMatrixRoomId(), callId);
    createEventOnce(
        key,
        recipientId,
        "call.ended",
        CATEGORY_SYSTEM,
        "Call ended",
        "The call has ended.",
        serializeParams(params),
        session.actionPath(consultantRecipient),
        session.getSessionId(),
        session.getTenantId());
  }

  @Transactional
  public void createCallMissedNotification(
      de.caritas.cob.userservice.api.service.matrix.MatrixCallConversation session,
      String recipientId,
      boolean consultantRecipient,
      String callId,
      String mediaRoomId,
      boolean video) {
    if (!isSessionCallParticipant(session, recipientId)) {
      return;
    }
    var params = callParams(session, callId, mediaRoomId);
    params.put("callType", video ? "video" : "audio");
    String key = callEventKey("call.missed", session.getMatrixRoomId(), callId);
    createEventOnce(
        key,
        recipientId,
        "call.missed",
        CATEGORY_SYSTEM,
        "Missed call",
        "You missed a call.",
        serializeParams(params),
        session.actionPath(consultantRecipient),
        session.getSessionId(),
        session.getTenantId());
  }

  /**
   * A 1:1 session room also holds the department's other counsellors as silent members (ADR-002
   * §1). A call there is the session's own: only its advice seeker and its assigned counsellor get
   * call activity. Before this gate every silent member received an "internal group call"
   * invitation for a case they cannot open (Activity showed only "Open chat", which led nowhere). A
   * group chat's call keeps notifying every member.
   */
  /**
   * A 1:1 session room also holds the agency's silent counsellors (ADR-002 §1). Call activity of a
   * session reaches a counsellor only while they may write in the case: its assigned counsellor or
   * a permitted team writer (the same rule as a case reply). Advice seekers and group chats are not
   * gated here.
   */
  private boolean isSessionCallParticipant(
      de.caritas.cob.userservice.api.service.matrix.MatrixCallConversation conversation,
      String recipientId) {
    if (conversation.getSessionId() == null) {
      return true;
    }
    if (recipientId == null || recipientId.isBlank()) {
      return false;
    }
    var counsellor = consultantRepository.findById(recipientId);
    if (counsellor.isEmpty()) {
      return true;
    }
    if (conversation.getMatrixRoomId() == null) {
      return false;
    }
    // Same lookup as MatrixCallConversationResolver: the call's source room names the session.
    return sessionRepository
        .findByMatrixRoomId(conversation.getMatrixRoomId())
        .filter(session -> Objects.equals(session.getId(), conversation.getSessionId()))
        .filter(session -> Objects.equals(session.getTenantId(), conversation.getTenantId()))
        // The authorizer leaves tenant and identity checks to its caller (as isCurrentWriter does).
        .filter(
            session ->
                counsellor.get().getDeleteDate() == null
                    && Objects.equals(counsellor.get().getTenantId(), session.getTenantId()))
        .map(session -> isCaseWriter(session, counsellor.get()))
        .orElse(false);
  }

  /** Without the case-writer rule (a slim context), only the assigned counsellor qualifies. */
  private boolean isCaseWriter(
      de.caritas.cob.userservice.api.model.Session session,
      de.caritas.cob.userservice.api.model.Consultant counsellor) {
    var authorizer = caseWriterAuthorizer.getIfAvailable();
    return authorizer != null
        ? authorizer.isCurrentAssignedOrTeamWriter(session, counsellor)
        : session.isAdvisedBy(counsellor);
  }

  private Map<String, Object> callParams(
      de.caritas.cob.userservice.api.service.matrix.MatrixCallConversation conversation,
      String callId,
      String mediaRoomId) {
    var params = conversation.notificationParams();
    params.put("callId", callId);
    params.put("callRoomId", mediaRoomId);
    return params;
  }

  private String callEventKey(String eventType, String sourceRoom, String callId) {
    // Keep the persisted identity exactly stable, including Java's UTF-16 room length.
    String identity = sourceRoom.length() + ":" + sourceRoom + ":" + callId;
    try {
      return eventType
          + ":"
          + java.util.HexFormat.of()
              .formatHex(
                  java.security.MessageDigest.getInstance("SHA-256")
                      .digest(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  /** Persists an event at most once for a producer-owned key and recipient. */
  @Transactional
  public void createEventOnce(
      String deduplicationKey,
      String recipientUserId,
      String eventType,
      String category,
      String title,
      String text,
      String params,
      String actionPath,
      Long sourceSessionId,
      Long tenantId) {
    persistOnce(
        deduplicationKey,
        recipientUserId,
        eventType,
        category,
        title,
        text,
        params,
        actionPath,
        sourceSessionId,
        tenantId);
  }

  /** The dispatcher holds the appointment lock until the reminder claim and feed row commit. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void recordPersonalReminder(
      String key, String recipient, String title, String path, Long sessionId, Long tenantId) {
    if (eventNotificationRepository.existsByRecipientUserIdAndDeduplicationKey(recipient, key)) {
      return;
    }
    eventNotificationRepository.save(
        buildEvent(
            recipient,
            "appointment.reminder",
            CATEGORY_SYSTEM,
            title,
            title,
            "{}",
            path,
            sessionId,
            tenantId,
            key));
    // The signal service schedules its nudge after this transaction commits.
    signalFeedUpdatedSafely(recipient);
  }

  /** Called with the scheduler's lock transaction suspended. Only the writer uses a connection. */
  void createGroupReminderOnce(
      String deduplicationKey,
      String recipientUserId,
      String title,
      String text,
      String params,
      Long seriesId) {
    persistAndSignal(
        buildEvent(
            recipientUserId,
            GroupChatLifecycleNotificationService.EVENT_GROUP_CHAT_REMINDER,
            CATEGORY_SYSTEM,
            title,
            text,
            params,
            null,
            seriesId,
            null,
            deduplicationKey),
        deduplicationWriter::persistIfAbsentInNewTransaction);
  }

  /** Same as {@link #createEventOnce}; true only when this call persisted the event. */
  private boolean persistOnce(
      String deduplicationKey,
      String recipientUserId,
      String eventType,
      String category,
      String title,
      String text,
      String params,
      String actionPath,
      Long sourceSessionId,
      Long tenantId) {
    if (recipientUserId == null
        || recipientUserId.isBlank()
        || deduplicationKey == null
        || deduplicationKey.isBlank()
        || eventNotificationRepository.existsByRecipientUserIdAndDeduplicationKey(
            recipientUserId, deduplicationKey)) {
      return false;
    }

    return persistAndSignal(
        buildEvent(
            recipientUserId,
            eventType,
            category,
            title,
            text,
            params,
            actionPath,
            sourceSessionId,
            tenantId,
            deduplicationKey),
        event -> {
          deduplicationWriter.persistInNewTransaction(event);
          return true;
        });
  }

  private boolean persistAndSignal(EventNotification event, Predicate<EventNotification> persist) {
    try {
      if (!persist.test(event)) {
        return false;
      }
      // The independent writer has committed before the feed is signaled.
      signalFeedUpdatedSafely(event.getRecipientUserId());
      return true;
    } catch (DataIntegrityViolationException duplicate) {
      // Another scheduler replica won the unique-key race. The desired event already exists.
      log.debug(
          "Notification {} already persisted for recipient {}",
          event.getDeduplicationKey(),
          event.getRecipientUserId());
      return false;
    }
  }

  /**
   * Fires the P2 feed-update signal without ever letting it break the flow that created the
   * notification — the same best-effort contract commit {@code 8b75eddd} gave the retired
   * LiveService hook.
   */
  private void signalFeedUpdatedSafely(String recipientUserId) {
    try {
      feedUpdateSignalService.signalFeedUpdated(recipientUserId);
    } catch (Exception ex) {
      log.warn("Feed-update signal failed: {}", ex.getClass().getSimpleName());
    }
  }

  private EventNotification buildEvent(
      String recipientUserId,
      String eventType,
      String category,
      String title,
      String text,
      String params,
      String actionPath,
      Long sourceSessionId,
      Long tenantId,
      String deduplicationKey) {
    return EventNotification.builder()
        .recipientUserId(recipientUserId)
        .eventType(eventType)
        .category(nonNull(category) ? category : CATEGORY_SYSTEM)
        .title(nonNull(title) ? title : "Notification")
        .text(nonNull(text) ? text : "")
        .params(params)
        .actionPath(actionPath)
        .sourceSessionId(sourceSessionId)
        .deduplicationKey(deduplicationKey)
        .readDate(null)
        .createDate(LocalDateTime.now())
        .tenantId(tenantId)
        .build();
  }

  private NotificationItem toItem(EventNotification item) {
    return NotificationItem.builder()
        .id(item.getId())
        .eventType(item.getEventType())
        .category(item.getCategory())
        .title(item.getTitle())
        .text(item.getText())
        .params(item.getParams())
        .actionPath(item.getActionPath())
        .sourceSessionId(item.getSourceSessionId())
        .readAt(
            item.getReadDate() != null
                ? item.getReadDate()
                    .toLocalDate()
                    .atStartOfDay()
                    .atOffset(ZoneOffset.UTC)
                    .toString()
                : null)
        .createdAt(
            item.getCreateDate() != null
                ? item.getCreateDate().atOffset(ZoneOffset.UTC).toString()
                : null)
        .build();
  }

  /**
   * The name a notification may use for whoever sent the message.
   *
   * <p>ADR-002 §2 / ORISO-UserService#1201: this used to accept a {@code senderDisplayName} from
   * the caller and return it unchanged whenever it was non-blank and did not look encoded. The only
   * caller that ever supplied one was the REST controller, straight out of the request body — so a
   * client decided what a <em>third party</em> would be told the sender is called, and the app in
   * fact sent {@code displayName || userName || firstName + " " + lastName} there. The override is
   * gone: the sender's id comes from the authenticated principal, so the server looks the sender up
   * and applies the rule itself. An unidentifiable sender is "Someone", not whatever was posted.
   */
  private String resolveSenderName(String senderUserId) {
    if (senderUserId == null || senderUserId.isBlank()) {
      return UNKNOWN_SENDER_NAME;
    }
    return consultantRepository
        .findByIdAndDeleteDateIsNull(senderUserId)
        .map(this::resolveConsultantName)
        .or(
            () ->
                userRepository
                    .findByUserIdAndDeleteDateIsNull(senderUserId)
                    .flatMap(user -> askerUsernameOf(user.getUsername())))
        .or(() -> identityTombstoneService.resolveDisplayLabel(senderUserId))
        .orElse(UNKNOWN_SENDER_NAME);
  }

  /**
   * The counsellor name that may appear in a notification.
   *
   * <p>ADR-002 §2 / #1201: every caller of this feeds an <b>advice seeker</b> — the {@code
   * inquiry.accepted} entry, the message notification and the thread-reply notification — so the
   * real name is not an option here. It used to be: the ladder read {@code displayName ?? fullName
   * ?? username}, and the middle rung meant that for every counsellor with no stored pseudonym the
   * "fallback" was silently their real name.
   *
   * <p>The decision itself belongs to {@link ConsultantDisplayNameResolver}, the single place that
   * knows which name may be published, so it is delegated rather than restated.
   */
  private String resolveConsultantName(Consultant consultant) {
    if (consultant == null) {
      return "Counselor";
    }
    return safeValue(
        consultantDisplayNameResolver.resolveMatrixDisplayName(consultant), "Counselor");
  }

  private String buildMessageNotificationText(String senderLabel, PrivacyEnvelope envelope) {
    return String.format("%s sent a new %s.", senderLabel, contentLabel(envelope));
  }

  private String buildThreadReplyNotificationText(String senderLabel, PrivacyEnvelope envelope) {
    return String.format(
        "%s replied in a thread with a new %s.", senderLabel, contentLabel(envelope));
  }

  private String contentLabel(PrivacyEnvelope envelope) {
    if (envelope == null || envelope.getContentClass() == null) {
      return "message";
    }
    switch (envelope.getContentClass()) {
      case "IMAGE":
        return "image";
      case "FILE":
        return "file";
      case "AUDIO":
        return "audio message";
      case "VIDEO":
        return "video message";
      case "NOTICE":
        return "notice";
      default:
        return "message";
    }
  }

  /** Retains only the marker used to suppress legacy system notifications. */
  public static String legacySystemNotificationMarker(String preview) {
    return preview != null && preview.startsWith(SYSTEM_NOTIFICATION_PREFIX)
        ? SYSTEM_NOTIFICATION_PREFIX
        : null;
  }

  /**
   * An advice seeker's name in a notification: their username, the User-ID handle such as {@code
   * robbe_aven_9676} (Frank, 4 Dec 2026; ADR-039: the username is the advice seeker's only name).
   * Stored usernames are encoded ({@code enc.<base32>}); the old rule turned every one of them into
   * "User". Empty when the value cannot be decoded into a readable handle, or when it is an account
   * handle (mail address, its {@code _at_} spelling, a Matrix id) — those are never shown, as in
   * the Frontend's {@code askerNameOf}.
   */
  private Optional<String> askerUsernameOf(String stored) {
    if (stored == null || stored.isBlank()) {
      return Optional.empty();
    }
    try {
      String decoded = USERNAME_TRANSCODER.decodeUsername(stored.trim()).trim();
      return Optional.of(decoded).filter(EventNotificationService::isReadableHandle);
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }

  private static boolean isReadableHandle(String value) {
    return !value.isEmpty()
        && !value.contains("@")
        && !value.toLowerCase(Locale.ROOT).contains("_at_")
        && !value.regionMatches(true, 0, "enc.", 0, 4)
        && value.codePoints().noneMatch(c -> c < 0x20 || c == 0x7f || c == 0xfffd);
  }

  /**
   * Public room-level probe for sibling producers (US#473 team-discussion fan-out): true when the
   * recipient is actively viewing the room and the notification should be dropped.
   */
  public boolean isNotificationSuppressed(String recipientUserId, String roomId) {
    return shouldSuppressNotification(recipientUserId, roomId, null);
  }

  /** Only a mention breaks through a hidden main chat; plain messages stay as quiet as before. */
  private boolean shouldSuppressMention(
      String recipientUserId, String roomId, String threadRootId) {
    ActiveViewState activeView = activeViewByUserId.get(recipientUserId);
    boolean mainChatMention = threadRootId == null || threadRootId.isBlank();
    if (mainChatMention
        && activeView != null
        && activeView.mainChatHidden
        && roomId.equals(activeView.roomId)) {
      return false;
    }
    return shouldSuppressNotification(recipientUserId, roomId, threadRootId);
  }

  private boolean shouldSuppressNotification(
      String recipientUserId, String roomId, String threadRootId) {
    while (true) {
      ActiveViewState activeView = activeViewByUserId.get(recipientUserId);
      if (activeView == null || roomId == null || roomId.isBlank()) {
        return false;
      }
      if (monotonicNanos.getAsLong() - activeView.lastHeartbeatNanos >= ACTIVE_VIEW_TTL_NANOS) {
        if (activeViewByUserId.remove(recipientUserId, activeView)) {
          return false;
        }
        // A concurrent heartbeat replaced the expired entry. Re-evaluate that
        // fresh state so an active recipient remains correctly suppressed.
        continue;
      }
      if (!roomId.equals(activeView.roomId)) {
        return false;
      }

      // For room-level messages, suppress when recipient is on that room.
      if (threadRootId == null || threadRootId.isBlank()) {
        return true;
      }

      // For thread replies, suppress only when recipient is actively inside same thread.
      return threadRootId.equals(activeView.threadRootId);
    }
  }

  private String buildSessionActionPath(Session session) {
    return buildSessionActionPath(session, null);
  }

  /**
   * Deep link for enquiry-state events ({@code request.new}, {@code waiting_room.client.joined},
   * #846): un-accepted enquiries render under the consultant's sessionPreview list, not
   * sessionView. A waiting-room client has no Matrix room yet — link to the enquiry list itself
   * instead of returning null (which the frontend turned into the bare sessions root).
   */
  private String buildEnquiryActionPath(Session session) {
    String listPath = "/sessions/consultant/sessionPreview";
    if (session == null || session.getId() == null) {
      return listPath;
    }
    String roomRef =
        session.getMatrixRoomId() != null && !session.getMatrixRoomId().isBlank()
            ? session.getMatrixRoomId()
            : null;
    if (roomRef == null) {
      return listPath;
    }
    return listPath + "/" + roomRef + "/" + session.getId();
  }

  private String buildSessionActionPathForRecipient(
      Session session, String recipientUserId, String threadRootId) {
    if (session == null || session.getId() == null) {
      return null;
    }
    boolean isConsultantRecipient =
        session.getConsultant() != null
            && session.getConsultant().getId() != null
            && session.getConsultant().getId().equals(recipientUserId);
    return buildSessionActionPath(session, threadRootId, isConsultantRecipient);
  }

  private String buildSessionActionPath(Session session, String threadRootId) {
    return buildSessionActionPath(session, threadRootId, false);
  }

  private String buildSessionActionPath(
      Session session, String threadRootId, boolean consultantPath) {
    if (session == null || session.getId() == null) {
      return null;
    }
    String roomRef = null;
    if (session.getMatrixRoomId() != null && !session.getMatrixRoomId().isBlank()) {
      roomRef = session.getMatrixRoomId();
    }
    if (roomRef == null) {
      return null;
    }
    String pathPrefix =
        consultantPath ? "/sessions/consultant/sessionView/" : "/sessions/user/view/";
    String path = pathPrefix + roomRef + "/" + session.getId();
    if (threadRootId != null && !threadRootId.isBlank()) {
      return path
          + "?threadRootId="
          + java.net.URLEncoder.encode(threadRootId, java.nio.charset.StandardCharsets.UTF_8);
    }
    return path;
  }

  private String safeValue(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value;
  }

  @Getter
  @Builder
  public static class NotificationFeedResponse {
    private final List<NotificationItem> items;
    private final long unreadCount;
    private final int page;
    private final int perPage;

    /**
     * Event types left out of {@link #unreadCount} (#1377 slice 7). Empty when the total covers
     * everything; a client that asked for exclusions and gets an empty list back is talking to a
     * server that does not support them.
     */
    private final List<String> excludedEventTypes;
  }

  /** #1377 slice 7: the unread total without hidden kinds. */
  @Getter
  @Builder
  public static class UnreadCountResponse {
    private final long unreadCount;
    private final List<String> excludedEventTypes;
  }

  /** #1377 slice 7: how many rows a bulk read touched. */
  @Getter
  @Builder
  public static class MarkReadResponse {
    private final int updated;
    private final List<String> eventTypes;
  }

  @Getter
  @Builder
  public static class NotificationItem {
    private final Long id;
    private final String eventType;
    private final String category;
    private final String title;
    private final String text;

    /** WP-06 / ADR-AT-01: structured JSON params for client-side string rendering. */
    private final String params;

    private final String actionPath;
    private final Long sourceSessionId;
    private final String createdAt;
    private final String readAt;
  }

  private static class ActiveViewState {
    private final String roomId;
    private final String threadRootId;
    private final boolean mainChatHidden;
    private final long lastHeartbeatNanos;

    private ActiveViewState(
        String roomId, String threadRootId, boolean mainChatHidden, long lastHeartbeatNanos) {
      this.roomId = roomId;
      this.threadRootId = threadRootId;
      this.mainChatHidden = mainChatHidden;
      this.lastHeartbeatNanos = lastHeartbeatNanos;
    }
  }
}
