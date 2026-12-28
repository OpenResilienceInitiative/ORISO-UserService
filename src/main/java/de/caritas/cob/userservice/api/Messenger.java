package de.caritas.cob.userservice.api;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static java.util.Objects.isNull;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.config.observability.LiveChatDiagnosticMetrics;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.in.Messaging;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.archive.CircleDeletionGuard;
import de.caritas.cob.userservice.api.service.availability.ConsultantActivityRegistry;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService.ResolvedRoomMember;
import de.caritas.cob.userservice.api.service.session.AnonymousSessionRegistration;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Slf4j
@RequiredArgsConstructor
public class Messenger implements Messaging {

  /** Later than any arrival, so the queue count covers the whole queue. */
  private static final LocalDateTime END_OF_QUEUE = LocalDateTime.of(9999, 12, 31, 0, 0);

  private final UserRepository userRepository;
  private final ConsultantRepository consultantRepository;
  private final ChatRepository chatRepository;
  private final SessionRepository sessionRepository;
  private final UserServiceMapper mapper;
  private final GroupChatMembershipService groupChatMembershipService;
  private final MatrixSynapseService matrixSynapseService;
  private final ConsultantActivityRegistry consultantActivityRegistry;
  private final LiveChatDiagnosticMetrics diagnosticMetrics;
  private final de.caritas.cob.userservice.api.service.livechat.LiveChatQueuePolicy
      liveChatQueuePolicy;
  private final MembersOnlyChatAccess membersOnlyChatAccess;
  private final de.caritas.cob.userservice.api.service.matrixrtc.CallParticipantEviction
      callParticipantEviction;

  /**
   * How long a live-chat queue entry stays visible without a sign of life from the guest who is
   * waiting behind it (ORISO-Frontend#1404).
   *
   * <p>Deliberately its own property rather than the deactivate-workflow period it used to borrow:
   * that one also deactivates the Keycloak account behind a session and covers IN_PROGRESS chats,
   * so shortening it would end running conversations after a few quiet minutes. This one only
   * decides what the queue shows.
   */
  @Value("${live.chat.queue.activePeriodMinutes:15}")
  private long liveChatQueueActivePeriodMinutes;

  /**
   * Don't rewrite {@code updateDate} on every single poll. The waiting room polls every 4s; one
   * write per guest per this many seconds is enough to keep an entry alive within a window measured
   * in minutes, and keeps the queue from turning into a write loop.
   */
  @Value("${live.chat.queue.heartbeatThrottleSeconds:3}")
  private long liveChatQueueHeartbeatThrottleSeconds;

  /**
   * A waiting guest silent for this long is asleep: they keep their place for {@code
   * live.chat.queue.activePeriodMinutes}, but do not hold up the guests behind them when a
   * counsellor accepts (Staging demo, Dec 2026).
   */
  @Value("${live.chat.queue.asleepAfterSeconds:15}")
  private long liveChatQueueAsleepAfterSeconds;

  /**
   * A guest who has not touched the visible waiting page for this long is inactive, counted from
   * their last activity (Staging demo, Dec 2026). The page asks "Sind Sie noch da?" half a minute
   * before.
   */
  @Value("${live.chat.queue.idleAfterSeconds:180}")
  private long liveChatQueueIdleAfterSeconds;

  @Value("${consultant.availability.activeWindowMs:120000}")
  private long consultantAvailabilityActiveWindowMs;

  @Override
  public boolean banUserFromChat(String adviceSeekerId, long chatId) {
    var adviceSeeker = userRepository.findByUserIdAndDeleteDateIsNull(adviceSeekerId).orElseThrow();
    var chat = chatRepository.findById(chatId).orElseThrow();
    // A ban takes the archived conversation away from the member.
    CircleDeletionGuard.requireNotDeleted(chat);

    var matrixRoomId = groupChatMembershipService.resolveMatrixRoomId(chat);
    if (StringUtils.isNotBlank(matrixRoomId)) {
      return banUserFromMatrixRoom(adviceSeeker, chat, matrixRoomId);
    }

    log.warn("Cannot ban user from chat {}: no Matrix room id", chatId);
    return false;
  }

  /**
   * Bans the adviceseeker from the chat's Matrix room, acting as the chat owner (a consultant with
   * ban power in the room). A Matrix ban both removes the user and blocks re-join.
   *
   * @return true when the ban succeeded (or the user was already gone), false when it could not be
   *     performed — the controller maps false to "user not found in chat".
   */
  private boolean banUserFromMatrixRoom(User adviceSeeker, Chat chat, String matrixRoomId) {
    if (StringUtils.isBlank(adviceSeeker.getMatrixUserId())) {
      log.warn(
          "Cannot ban adviceseeker {} from Matrix room {}: no Matrix user id",
          adviceSeeker.getUserId(),
          matrixRoomId);
      return false;
    }
    var chatOwner = chat.getChatOwner();
    if (chatOwner == null || StringUtils.isBlank(chatOwner.getMatrixUserId())) {
      log.warn(
          "Cannot ban adviceseeker {} from Matrix room {}: chat {} has no moderator with a Matrix"
              + " user id",
          adviceSeeker.getUserId(),
          matrixRoomId,
          chat.getId());
      return false;
    }
    var banned =
        matrixSynapseService.banUserFromRoomAsModerator(
            matrixRoomId, adviceSeeker.getMatrixUserId(), chatOwner.getMatrixUserId());
    if (banned) {
      // The ban stops new call tokens; a call already running drops them here
      // (ORISO-Admin#1518 follow-up). Never fails the ban.
      callParticipantEviction.evictFromRunningCalls(matrixRoomId, adviceSeeker.getMatrixUserId());
    }
    return banned;
  }

  @Override
  public void setAvailability(String consultantId, boolean available) {
    if (available) {
      consultantActivityRegistry.markAvailable(consultantId);
    } else {
      consultantActivityRegistry.markUnavailable(consultantId);
    }
  }

  @Override
  public boolean getAvailability(String consultantId) {
    return consultantActivityRegistry
        .filterActive(List.of(consultantId), consultantAvailabilityActiveWindowMs)
        .contains(consultantId);
  }

  @Override
  public long countPendingEnquiriesAheadOf(
      Long agencyId,
      Integer consultingTypeId,
      Long mainTopicId,
      LocalDateTime beforeDate,
      Long beforeId) {
    if (beforeDate == null || beforeId == null || consultingTypeId == null) {
      diagnosticMetrics.recordInvalidQueueRequest();
      return 0L;
    }
    // Only awake guests ahead are counted: they are the ones a counsellor takes first. A sleeping
    // guest who comes back counts again, from their own place (Staging demo, Dec 2026).
    long depth =
        queryEarlierPending(
            agencyId, consultingTypeId, mainTopicId, beforeDate, beforeId, awakeCutoff());
    diagnosticMetrics.recordQueueDepth(depth);
    return depth;
  }

  private long queryEarlierPending(
      Long agencyId,
      Integer consultingTypeId,
      Long mainTopicId,
      LocalDateTime beforeDate,
      Long beforeId,
      LocalDateTime lastSeenCutoff) {
    // Public topic queues are shared across Träger. Leave the legacy agency/no-topic lookup local.
    Long queueAgencyId = mainTopicId == null ? agencyId : null;
    java.util.function.Supplier<Long> count =
        () ->
            sessionRepository.countPendingEnquiriesAheadOf(
                SessionStatus.NEW,
                beforeDate,
                beforeId,
                consultingTypeId,
                mainTopicId,
                queueAgencyId,
                lastSeenCutoff,
                RegistrationType.ANONYMOUS);
    return mainTopicId != null ? TenantContext.supplyAcrossTenants(count) : count.get();
  }

  @Override
  @Transactional(readOnly = true)
  public void requireFirstLiveChatEnquiry(Session session) {
    if (session.getStatus() != SessionStatus.NEW
        || session.getConsultant() != null
        || session.getMainTopicId() == null
        || session.getCreateDate() == null
        || session.getId() == null
        || !isTopicLiveChat(session)
        || liveChatQueuePolicy.freeChoiceEnabled()) {
      return;
    }
    // The accept transactions use READ_COMMITTED. An older assignment that has not committed
    // is still waiting for this read. A locking scan would contend with both target-row locks.
    var earlier =
        queryEarlierPending(
            session.getAgencyId(),
            session.getConsultingTypeId(),
            session.getMainTopicId(),
            session.getCreateDate(),
            session.getId(),
            // Only awake guests hold up the next one; a sleeping guest keeps their place.
            awakeCutoff());
    if (earlier > 0 || isAsleepWhileAnAwakeGuestWaits(session)) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.LIVE_CHAT_QUEUE_NOT_FIRST, HttpStatus.CONFLICT);
    }
  }

  /**
   * The first AWAKE guest is taken (Frank, 9 Dec 2026): a guest who is away keeps their place but
   * is skipped. Nobody awake is ahead of them, so they would pass the check above; while anyone
   * awake waits in the same queue, they are not the one to take. With nobody awake, they may be.
   */
  private boolean isAsleepWhileAnAwakeGuestWaits(Session session) {
    var awakeCutoff = awakeCutoff();
    var lastSeen = session.getUpdateDate();
    if (lastSeen != null && !lastSeen.isBefore(awakeCutoff)) {
      return false;
    }
    // Everyone in this queue: the guest themselves is asleep, so the awake count leaves them out.
    return queryEarlierPending(
            session.getAgencyId(),
            session.getConsultingTypeId(),
            session.getMainTopicId(),
            END_OF_QUEUE,
            Long.MAX_VALUE,
            awakeCutoff)
        > 0;
  }

  private static boolean isTopicLiveChat(Session session) {
    if (session.getConversationType() != null) {
      return session.getConversationType() == ConversationType.LIVE_CHAT;
    }
    // Stored facts only, never the User-ID text (ORISO-UserService#1697).
    return AnonymousSessionRegistration.matches(session);
  }

  private LocalDateTime awakeCutoff() {
    // Session timestamps are stored in UTC, independently of the server's local time zone.
    return nowInUtc().minusSeconds(liveChatQueueAsleepAfterSeconds);
  }

  /**
   * Mark a waiting live-chat enquiry as still wanted by its guest.
   *
   * <p>A queue entry is only as trustworthy as the last sign of life behind it. Closing the tab,
   * reloading, or walking away leaves the enquiry in NEW forever — the client cannot reliably say
   * goodbye, which is why {@code anonymousChatSessionCleanup} has no unload hook. So the queue asks
   * the opposite question: who is still here? The waiting room polls the enquiry details every 4s,
   * and that poll lands here; anything that stops polling for {@code
   * live.chat.queue.activePeriodMinutes} drops out of the consultant's list, is not revived, and
   * its guest is deleted by {@code ExpiredLiveChatQueueCleanup}.
   *
   * <p>Only ever touches an unassigned NEW session, so it cannot disturb a chat a consultant has
   * already taken. Callers must have established that the caller owns the session.
   */
  @Override
  public boolean touchLiveChatQueueHeartbeat(Long sessionId, Integer idleSeconds) {
    if (sessionId == null) {
      return false;
    }
    var now = nowInUtc();
    var holdCutoff = now.minusMinutes(liveChatQueueActivePeriodMinutes);
    if (sessionRepository.countExpiredLiveChatQueueEntry(sessionId, SessionStatus.NEW, holdCutoff)
        > 0) {
      return true;
    }
    if (idleSeconds != null && idleSeconds >= liveChatQueueIdleAfterSeconds) {
      var observedHeartbeat =
          sessionRepository.findWaitingLiveChatHeartbeat(sessionId, SessionStatus.NEW).orElse(null);
      if (observedHeartbeat != null && observedHeartbeat.isBefore(holdCutoff)) {
        return true;
      }
      // Backdate only the heartbeat we read. A newer active poll takes precedence, even when
      // the database stores timestamps at whole-second precision.
      var lastActivity = now.minusSeconds(idleSeconds);
      sessionRepository.backdateLiveChatQueueHeartbeat(
          sessionId,
          SessionStatus.NEW,
          lastActivity.isBefore(holdCutoff) ? holdCutoff : lastActivity,
          holdCutoff,
          observedHeartbeat);
      return false;
    }
    sessionRepository.touchLiveChatQueueHeartbeat(
        sessionId,
        SessionStatus.NEW,
        now,
        now.minusSeconds(liveChatQueueHeartbeatThrottleSeconds),
        holdCutoff);
    return false;
  }

  @Override
  public boolean removeConsultantFromSession(Long sessionId, String consultantId) {
    var session = sessionRepository.findById(sessionId).orElseThrow();
    var consultant = consultantRepository.findByIdAndDeleteDateIsNull(consultantId).orElseThrow();

    // Who is in a members-only chat is decided by its participants, through the chat's own leave
    // and remove endpoints; taking someone out of the room here would leave the two apart.
    membersOnlyChatAccess.requireOrdinary(
        session,
        "Participants of a members-only chat are removed through the chat, not through its session");

    if (!session.isAdvisedBy(consultant) && !isResponsible(session, consultant)) {
      if (isInChat(session, consultant)) {
        var matrixRoomId = groupChatMembershipService.resolveMatrixRoomId(session);
        groupChatMembershipService.removeMemberFromRoom(matrixRoomId, consultant.getMatrixUserId());
      }
    }

    return true;
  }

  private boolean isResponsible(Session session, Consultant consultant) {
    return session.isTeamSession() && consultant.isInAgency(session.getAgencyId());
  }

  /**
   * Whether the consultant is currently a member of the session's chat room.
   *
   * <p>Membership comes from the session's Matrix room.
   *
   * <p>Fail-safe: when the room state cannot be determined we return {@code false}, so an uncertain
   * lookup never triggers the downstream removal.
   */
  boolean isInChat(Session session, Consultant consultant) {
    if (session == null || consultant == null) {
      return false;
    }
    var matrixRoomId = groupChatMembershipService.resolveMatrixRoomId(session);
    if (isNull(matrixRoomId) || isNull(consultant.getMatrixUserId())) {
      return false;
    }

    return groupChatMembershipService.resolveHumanMembers(matrixRoomId).stream()
        .map(ResolvedRoomMember::matrixUserId)
        .anyMatch(id -> id.equals(consultant.getMatrixUserId()));
  }

  @Override
  public boolean markAsDirectConsultant(Long sessionId) {
    return sessionRepository
        .findById(sessionId)
        .map(
            session -> {
              session.setIsConsultantDirectlySet(true);
              var updatedSession = sessionRepository.save(session);
              return Boolean.TRUE.equals(updatedSession.getIsConsultantDirectlySet());
            })
        .orElse(false);
  }

  @Override
  public Optional<Map<String, Object>> findSession(Long sessionId) {
    var session = sessionRepository.findById(sessionId);

    return mapper.mapOf(session);
  }

  @Override
  public boolean existsChat(long chatId) {
    return findChat(chatId).isPresent();
  }

  @Override
  public Optional<Chat> findChat(long chatId) {
    return chatRepository.findById(chatId);
  }
}
