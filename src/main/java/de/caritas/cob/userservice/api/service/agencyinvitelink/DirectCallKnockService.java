package de.caritas.cob.userservice.api.service.agencyinvitelink;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.GroupChatJoinRequest;
import de.caritas.cob.userservice.api.model.GroupChatJoinRequest.DeclineReply;
import de.caritas.cob.userservice.api.model.GroupChatJoinRequest.Status;
import de.caritas.cob.userservice.api.model.GroupChatJoinRequest.Via;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.AgencyInviteLinkRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatJoinRequestRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.chat.GroupWaitingRoomService;
import de.caritas.cob.userservice.api.service.matrix.MatrixCallGuestService;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionCallBindingService;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Knock-first admission for audio and video direct links (#1475, ADR-029 §2), on the knock model of
 * the self-help groups: a person knocks on the call in their own 1:1 conversation, and the
 * counsellor of that conversation admits or declines, one by one or all at once.
 *
 * <p>Call share links (#1487) use the same queue: a guest knocks on one running call through its
 * link ({@link Via#CALL_LINK}), and every counsellor in that call decides, not only the one who
 * created the link (Frank, 2026-10-28). Membership is the share link's own rule ({@link
 * MatrixCallGuestService#counsellorCall}): in the call room, same Träger. Fail closed.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DirectCallKnockService {

  private final @NonNull GroupChatJoinRequestRepository repository;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull AgencyInviteLinkRepository inviteLinkRepository;
  private final @NonNull MatrixCallBindingRepository callBindings;
  private final @NonNull MatrixCallGuestService callGuests;
  private final @NonNull UserRepository users;
  private final @NonNull ConsultantRepository consultants;
  private final @NonNull EventNotificationService eventNotifications;
  private final @NonNull DirectInvitePolicy directInvitePolicy;
  private final @NonNull GroupWaitingRoomService waitingRooms;
  private final @NonNull org.springframework.transaction.PlatformTransactionManager
      transactionManager;

  /** The counsellor's clock may run a little ahead of or behind the server's. */
  private static final Duration CALL_BACK_CLOCK_SKEW = Duration.ofMinutes(5);

  private static final Set<Via> CALL_KNOCKS =
      EnumSet.of(Via.DIRECT_LINK, Via.CALL_LINK, Via.WAITING_ROOM);
  private static final Comparator<GroupChatJoinRequest> BY_REQUESTED_AT =
      Comparator.comparing(GroupChatJoinRequest::getRequestedAt)
          .thenComparing(GroupChatJoinRequest::getId);

  /** A person who left without cancelling must not stay in the counsellor's list for ever. */
  @Value("${direct-links.knock.pending-minutes:120}")
  private long pendingMinutes = 120;

  /**
   * FE#2357: the waiting page asks for its knock every few seconds, and each ask marks the knock as
   * seen. A knock not seen for this long belongs to a page that was closed or lost its connection:
   * the counsellor no longer sees it and cannot let it in. It stays pending, so a page that comes
   * back is listed again. Longer than the one-minute timer throttling of a background tab.
   */
  @Value("${direct-links.knock.seen-seconds:90}")
  private long seenSeconds = 90;

  /**
   * Let in once: an admission holds for the whole conversation and is returned on every later
   * visit. Otherwise one open knock per person and conversation: knocking again returns it, and
   * after a decline the next visit knocks anew. The conversation row is locked first, so two
   * parallel visits cannot both find no knock and insert two. A new knock tells the counsellor
   * (FE#1952); returning an open knock or an admission does not ring again.
   */
  @Transactional
  public GroupChatJoinRequest knock(
      Long sessionId, User user, Long inviteLinkId, InviteLinkChatType medium) {
    var session =
        sessionRepository
            .findByIdForUpdate(sessionId)
            .orElseThrow(() -> new NotFoundException("Session %s not found", sessionId));
    return admissionOf(sessionId, user)
        .or(
            () ->
                repository
                    .findPendingCallKnocksForUpdate(sessionId, user.getUserId(), Via.DIRECT_LINK)
                    .stream()
                    .findFirst()
                    .filter(this::stillWaitingOrSupersede)
                    .map(this::markSeen))
        .orElseGet(() -> openKnock(session, user, inviteLinkId, medium));
  }

  /**
   * A direct invitation with "Anklopfen" switched off (ORISO-Frontend#2252): the person is let in
   * without waiting, recorded as an admission by the conversation's counsellor so every later visit
   * finds it like a decided knock. Nobody is rung.
   */
  @Transactional
  public GroupChatJoinRequest admitWithoutKnock(
      Long sessionId, User user, Long inviteLinkId, InviteLinkChatType medium) {
    var session =
        sessionRepository
            .findByIdForUpdate(sessionId)
            .orElseThrow(() -> new NotFoundException("Session %s not found", sessionId));
    return admissionOf(sessionId, user)
        .orElseGet(
            () -> {
              var now = LocalDateTime.now();
              // A knock from before "Anklopfen" was switched off no longer waits.
              repository
                  .findPendingCallKnocksForUpdate(sessionId, user.getUserId(), Via.DIRECT_LINK)
                  .forEach(
                      waiting -> {
                        waiting.setStatus(Status.CANCELLED);
                        waiting.setDecidedAt(now);
                        repository.save(waiting);
                      });
              return repository.save(
                  GroupChatJoinRequest.builder()
                      .via(Via.DIRECT_LINK)
                      .sessionId(session.getId())
                      .userId(user.getUserId())
                      .inviteLinkId(inviteLinkId)
                      .medium(medium.name())
                      .status(Status.ADMITTED)
                      .requestedAt(now)
                      .decidedAt(now)
                      .decidedBy(
                          session.getConsultant() == null ? null : session.getConsultant().getId())
                      .build());
            });
  }

  private GroupChatJoinRequest openKnock(
      Session session, User user, Long inviteLinkId, InviteLinkChatType medium) {
    var knock =
        repository.save(
            GroupChatJoinRequest.builder()
                .via(Via.DIRECT_LINK)
                .sessionId(session.getId())
                .userId(user.getUserId())
                .inviteLinkId(inviteLinkId)
                .medium(medium.name())
                .status(Status.PENDING)
                .requestedAt(LocalDateTime.now())
                .waitingSeenAt(LocalDateTime.now())
                .build());
    tellCounsellorAfterCommit(session, knock);
    return knock;
  }

  /**
   * The entry is written in its own transaction, so it waits for the knock to commit: a knock that
   * rolls back must not ring the counsellor for a person who is not waiting. At afterCommit the
   * writer's REQUIRES_NEW boundary still persists; a failure there never reaches the person.
   */
  private void tellCounsellorAfterCommit(Session session, GroupChatJoinRequest knock) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      eventNotifications.createCallKnockRequestedNotification(session, knock);
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            try {
              eventNotifications.createCallKnockRequestedNotification(session, knock);
            } catch (RuntimeException notificationFailure) {
              log.warn(
                  "Knock {} committed, but its notification for session {} failed",
                  knock.getId(),
                  session.getId(),
                  notificationFailure);
            }
          }
        });
  }

  /**
   * A guest knocks on one running call through its share link (#1487). Same rules as {@link
   * #knock}; the caller holds the lock on the link row, so parallel visits insert one knock. The
   * knock never names the conversation of the call: the guest must not learn it.
   */
  public GroupChatJoinRequest knockOnCallLink(Long linkId, User user, String medium) {
    return repository
        .findFirstByInviteLinkIdAndUserIdAndViaAndStatusOrderByIdDesc(
            linkId, user.getUserId(), Via.CALL_LINK, Status.PENDING)
        .filter(this::stillWaiting)
        .map(this::markSeen)
        .orElseGet(
            () ->
                repository.save(
                    GroupChatJoinRequest.builder()
                        .via(Via.CALL_LINK)
                        .userId(user.getUserId())
                        .inviteLinkId(linkId)
                        .medium(medium)
                        .status(Status.PENDING)
                        .requestedAt(LocalDateTime.now())
                        .waitingSeenAt(LocalDateTime.now())
                        .build()));
  }

  /**
   * Let in once (#1487): the guest's admission on this link holds until the call ends. Locked, so a
   * counsellor's decline (which locks the same row first) waits for a seating in progress and then
   * sees and revokes its seat, or the seating sees the decline.
   */
  public Optional<GroupChatJoinRequest> callLinkAdmission(Long linkId, User user) {
    return repository
        .findCallLinkKnocksForUpdate(
            linkId,
            user.getUserId(),
            Via.CALL_LINK,
            Status.ADMITTED,
            org.springframework.data.domain.PageRequest.of(0, 1))
        .stream()
        .findFirst();
  }

  /** "Anklopfen" switched off (#1487): everybody waiting on the link is let in at once. */
  public List<GroupChatJoinRequest> admitWaitingOnCallLink(Long linkId, String decidedBy) {
    return closeWaitingOnCallLink(linkId, Status.ADMITTED, decidedBy);
  }

  /**
   * "Anklopfen" switched back on (#1487): earlier admissions no longer let anybody in again. Guests
   * already in the call keep their seat; a guest who joins anew knocks.
   */
  public List<GroupChatJoinRequest> cancelAdmissionsOnCallLink(Long linkId) {
    var now = LocalDateTime.now();
    return repository
        .findByInviteLinkIdAndViaAndStatus(linkId, Via.CALL_LINK, Status.ADMITTED)
        .stream()
        .map(
            knock -> {
              knock.setStatus(Status.CANCELLED);
              knock.setDecidedAt(now);
              return repository.save(knock);
            })
        .toList();
  }

  /** A counsellor removed the guest from the call (#1487): no open or granted knock remains. */
  public void declineGuestOnCallLink(Long linkId, String userId, String decidedBy) {
    var now = LocalDateTime.now();
    repository.findByInviteLinkIdAndUserIdAndVia(linkId, userId, Via.CALL_LINK).stream()
        .filter(knock -> knock.isPending() || knock.getStatus() == Status.ADMITTED)
        .forEach(
            knock -> {
              knock.setStatus(Status.DECLINED);
              knock.setDecidedAt(now);
              knock.setDecidedBy(decidedBy);
              repository.save(knock);
            });
  }

  /** The call of the link ended (#1487): nobody keeps waiting for it. */
  public List<GroupChatJoinRequest> cancelWaitingOnCallLink(Long linkId) {
    return closeWaitingOnCallLink(linkId, Status.CANCELLED, null);
  }

  private List<GroupChatJoinRequest> closeWaitingOnCallLink(
      Long linkId, Status outcome, String decidedBy) {
    var now = LocalDateTime.now();
    var waiting =
        repository.findByInviteLinkIdAndViaAndStatus(linkId, Via.CALL_LINK, Status.PENDING);
    // All of them wait on one link: one check says whether anybody may be let in.
    if (outcome == Status.ADMITTED && !waiting.isEmpty()) {
      requireStillAllowed(waiting.getFirst());
    }
    return waiting.stream()
        .map(
            knock -> {
              knock.setStatus(outcome);
              knock.setDecidedAt(now);
              knock.setDecidedBy(decidedBy);
              return repository.save(knock);
            })
        .toList();
  }

  /**
   * ORISO-Frontend#2356: the counsellor's latest knock on the call that started at {@code
   * callStartedAt}, locked. A knock from before that call is stale: an admission or a decline
   * counts for one call only, never for a later call of the same conversation. The caller holds the
   * conversation's row lock (lock order binding, conversation, knocks).
   */
  public Optional<GroupChatJoinRequest> latestStaffKnock(
      Long sessionId, String consultantId, LocalDateTime callStartedAt) {
    return repository
        .findCallKnocksOfPersonForUpdate(
            sessionId,
            consultantId,
            Via.STAFF_LINK,
            org.springframework.data.domain.PageRequest.of(0, 1))
        .stream()
        .findFirst()
        .filter(knock -> !knock.getRequestedAt().isBefore(callStartedAt));
  }

  /** Whether a waiting staff knock is recent enough to still show in the counsellor's list. */
  public boolean stillWaitingStaffKnock(GroupChatJoinRequest knock) {
    if (!knock.isPending() || !stillWaiting(knock)) {
      return false;
    }
    // The staff page asks again through staff-join: that visit is its "still here" (FE#2357).
    markSeen(knock);
    return true;
  }

  /**
   * ORISO-Frontend#2356: a counsellor who holds the link knocks on the running call. Earlier open
   * knocks of theirs in this conversation no longer wait. Tells the conversation's counsellor.
   */
  public GroupChatJoinRequest openStaffKnock(
      Session session, String consultantId, Long inviteLinkId, InviteLinkChatType medium) {
    cancelWaitingStaffKnocks(session.getId(), consultantId, null);
    var knock =
        repository.save(
            GroupChatJoinRequest.builder()
                .via(Via.STAFF_LINK)
                .sessionId(session.getId())
                .userId(consultantId)
                .inviteLinkId(inviteLinkId)
                .medium(medium.name())
                .status(Status.PENDING)
                .requestedAt(LocalDateTime.now())
                .waitingSeenAt(LocalDateTime.now())
                .build());
    tellCounsellorAfterCommit(session, knock);
    return knock;
  }

  /** ORISO-Frontend#2356, "Anklopfen" off: let in without waiting, nobody is rung. */
  public GroupChatJoinRequest admitStaffWithoutKnock(
      Session session, String consultantId, Long inviteLinkId, InviteLinkChatType medium) {
    cancelWaitingStaffKnocks(session.getId(), consultantId, null);
    var now = LocalDateTime.now();
    return repository.save(
        GroupChatJoinRequest.builder()
            .via(Via.STAFF_LINK)
            .sessionId(session.getId())
            .userId(consultantId)
            .inviteLinkId(inviteLinkId)
            .medium(medium.name())
            .status(Status.ADMITTED)
            .requestedAt(now)
            .decidedAt(now)
            .decidedBy(session.getConsultant() == null ? null : session.getConsultant().getId())
            .build());
  }

  /**
   * ORISO-Frontend#2356: the counsellor left the waiting page. Their open knocks through this link
   * are cancelled; a decided knock is left as it is. Returns how many were cancelled.
   */
  @Transactional
  public int cancelWaitingStaffKnocks(Long inviteLinkId, String consultantId) {
    var now = LocalDateTime.now();
    // Locked on the first read: an admission or decline committed meanwhile is not PENDING any
    // more and is left as it is (a decline must keep holding).
    var waiting =
        repository.findPendingKnocksOfLinkForUpdate(inviteLinkId, consultantId, Via.STAFF_LINK);
    for (var knock : waiting) {
      knock.setStatus(Status.CANCELLED);
      knock.setDecidedAt(now);
      knock.setDecidedBy(consultantId);
      repository.save(knock);
    }
    return waiting.size();
  }

  private void cancelWaitingStaffKnocks(Long sessionId, String consultantId, Long except) {
    var now = LocalDateTime.now();
    repository.findPendingCallKnocksForUpdate(sessionId, consultantId, Via.STAFF_LINK).stream()
        .filter(knock -> !Objects.equals(knock.getId(), except))
        .forEach(
            knock -> {
              knock.setStatus(Status.CANCELLED);
              knock.setDecidedAt(now);
              repository.save(knock);
            });
  }

  /**
   * ORISO-Frontend#2356: a staff knock is on one running call. Once that call is over (no running
   * call of the conversation started before the knock), nobody can be let in any more and the knock
   * drops off the counsellor's list.
   */
  private boolean onRunningCall(GroupChatJoinRequest knock) {
    if (knock.getSessionId() == null) {
      return false;
    }
    long now = System.currentTimeMillis();
    return callBindings.findBySessionIdIn(List.of(knock.getSessionId())).stream()
        .anyMatch(
            binding ->
                binding.isLive(now)
                    && !knock.getRequestedAt().isBefore(StaffCallClock.startOf(binding)));
  }

  /** The waiting page's poll: a pending knock is marked as seen (FE#2357). */
  @Transactional
  public GroupChatJoinRequest getOwn(Long knockId, User user) {
    var knock = requireOwn(knockId, user);
    return knock.isPending() ? markSeen(knock) : knock;
  }

  /** The person's admission in this conversation, else their latest knock there. */
  public GroupChatJoinRequest ownFor(Long sessionId, User user) {
    return admissionOf(sessionId, user)
        .or(
            () ->
                repository.findFirstBySessionIdAndUserIdAndViaOrderByIdDesc(
                    sessionId, user.getUserId(), Via.DIRECT_LINK))
        .orElseThrow(() -> new NotFoundException("No call knock in session %s", sessionId));
  }

  private Optional<GroupChatJoinRequest> admissionOf(Long sessionId, User user) {
    return repository.findFirstBySessionIdAndUserIdAndViaAndStatusOrderByIdDesc(
        sessionId, user.getUserId(), Via.DIRECT_LINK, Status.ADMITTED);
  }

  /** Idempotent: only a pending knock changes. */
  @Transactional
  public GroupChatJoinRequest cancelOwn(Long knockId, User user) {
    // Locked like decide: a cancel racing an admission must not overwrite it.
    var knock =
        repository
            .findByIdForUpdate(knockId)
            .filter(k -> CALL_KNOCKS.contains(k.getVia()))
            .filter(k -> Objects.equals(k.getUserId(), user.getUserId()))
            .orElseThrow(() -> new NotFoundException("Call knock %s not found", knockId));
    if (knock.isPending()) {
      knock.setStatus(Status.CANCELLED);
      knock.setDecidedAt(LocalDateTime.now());
      knock.setDecidedBy(user.getUserId());
      return repository.save(knock);
    }
    return knock;
  }

  /**
   * Without sessionId and matrixRoomId: all of the counsellor's waiting knocks, as before
   * (call-link knocks only of links they created). With either, only the current call's:
   * direct-link knocks of that conversation and call-link knocks (#1487) of any share link of a
   * call in that room. Either way a call-link knock is shown only to a counsellor who is in its
   * call.
   */
  public List<GroupChatJoinRequest> pendingFor(
      Consultant consultant, Long sessionId, String matrixRoomId) {
    var scope = callScope(sessionId, matrixRoomId);
    var since = waitingSince();
    return Stream.of(
            waitingRoomOf(consultant, scope).stream(),
            scope.directLinks()
                ? repository
                    .findCallKnocksForConsultant(
                        consultant.getId(),
                        Via.DIRECT_LINK,
                        Status.PENDING,
                        since,
                        scope.sessionId())
                    .stream()
                    .filter(this::seenLately)
                : Stream.<GroupChatJoinRequest>empty(),
            // ORISO-Frontend#2356: counsellors who hold the link and knock on the running call.
            scope.directLinks()
                ? repository
                    .findCallKnocksForConsultant(
                        consultant.getId(),
                        Via.STAFF_LINK,
                        Status.PENDING,
                        since,
                        scope.sessionId())
                    .stream()
                    .filter(this::seenLately)
                    .filter(this::onRunningCall)
                : Stream.<GroupChatJoinRequest>empty(),
            scope.callLinks()
                ? repository
                    .findCallLinkKnocksForConsultant(
                        consultant.getId(), Via.CALL_LINK, Status.PENDING, since, scope.roomId())
                    .stream()
                    .filter(this::seenLately)
                    .filter(inCallOf(consultant))
                : Stream.<GroupChatJoinRequest>empty())
        .flatMap(knocks -> knocks)
        .sorted(BY_REQUESTED_AT)
        .toList();
  }

  @Transactional
  public GroupChatJoinRequest admit(Long knockId, Consultant consultant) {
    return decide(knockId, consultant, Status.ADMITTED);
  }

  @Transactional
  public GroupChatJoinRequest decline(Long knockId, Consultant consultant) {
    return decline(knockId, consultant, null, null);
  }

  /**
   * Declines with an optional ready-made reply and call-back time (ORISO-Frontend#2584). The person
   * reads both on their waiting page, so a repeated decline keeps the first answer.
   */
  @Transactional
  public GroupChatJoinRequest decline(
      Long knockId, Consultant consultant, DeclineReply reply, OffsetDateTime callBackAt) {
    if (callBackAt != null) {
      if (reply == null) {
        throw new BadRequestException("callBackAt needs a replyCode");
      }
      if (callBackAt.isBefore(OffsetDateTime.now().minus(CALL_BACK_CLOCK_SKEW))) {
        throw new BadRequestException("callBackAt is in the past");
      }
    }
    var knock = decide(knockId, consultant, Status.DECLINED);
    if (reply == null || knock.getDeclineReply() != null) {
      return knock;
    }
    knock.setDeclineReply(reply);
    knock.setCallBackAt(
        callBackAt == null
            ? null
            : callBackAt.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime());
    return repository.save(knock);
  }

  /**
   * Only the current call: letting in every knock of every conversation at once is refused.
   *
   * <p>Lock rule (FE#2209 round 4): the call bindings that exist when admit-all looks them up are
   * locked one by one by primary key, then the conversation (session row), then the knocks. Admit-
   * all never takes a range or gap lock on the call bindings: the first bind of a call holds the
   * session lock and then inserts the binding, so a gap lock held while waiting for that session
   * would deadlock with the insert. A binding inserted after the lookup is not locked here; it
   * belongs to a call that has no share link and no knock yet, so admit-all has nothing of it to
   * let in.
   *
   * <p>Round 5 enforces that assumption: a knock whose call binding was not locked first (its call,
   * link and knock appeared after the lookup) would lock that binding only after the session,
   * through the in-call check. Instead the attempt is rolled back ({@link
   * MatrixSessionCallBindingService.LockOrderRetry}) and run once more, whose lookup then locks
   * that binding first. A knock whose call appears again after the retry's lookup stays pending.
   * Not {@code @Transactional}: each attempt runs in its own transaction.
   */
  public List<GroupChatJoinRequest> admitAll(
      Consultant consultant, Long sessionId, String matrixRoomId) {
    var transaction =
        new org.springframework.transaction.support.TransactionTemplate(transactionManager);
    try {
      return transaction.execute(
          status -> admitAllInLockOrder(consultant, sessionId, matrixRoomId, false));
    } catch (MatrixSessionCallBindingService.LockOrderRetry late) {
      return transaction.execute(
          status -> admitAllInLockOrder(consultant, sessionId, matrixRoomId, true));
    }
  }

  private List<GroupChatJoinRequest> admitAllInLockOrder(
      Consultant consultant, Long sessionId, String matrixRoomId, boolean lastAttempt) {
    var scope = callScope(sessionId, matrixRoomId);
    if (!scope.scoped()) {
      throw new BadRequestException("admit-all needs sessionId or matrixRoomId");
    }
    // FE#2209 lock order: the calls whose knocks may be let in, then the conversation, then the
    // knocks. Round 4: only bindings that exist are locked, each by primary key, never a range or
    // gap of the call-binding index (see the javadoc).
    var lockedFirst = new java.util.HashSet<Long>();
    if (scope.callLinks()) {
      for (Long bindingId :
          scope.roomId() != null
              ? callBindings.findIdsBySourceRoomId(scope.roomId())
              : inviteLinkRepository.findActiveCallBindingIdsOfConsultant(consultant.getId())) {
        callBindings.lockById(bindingId);
        lockedFirst.add(bindingId);
      }
    }
    // A group-call room has no 1:1 conversation to lock; its knocks are locked row by row below.
    if (scope.sessionId() != null) {
      lockConversation(scope.sessionId());
    }
    var now = LocalDateTime.now();
    // Loaded under lock in one query, so a knock cancelled or declined meanwhile is not pending
    // any more; no earlier unlocked read can leave a stale entity in the persistence context.
    var since = waitingSince();
    var checkedLinks = new java.util.HashSet<Long>();
    return Stream.of(
            // Loaded under lock in one query, like the knocks below: somebody who left meanwhile
            // is not pending any more and is not let in.
            scope.roomId() == null
                ? Stream.<GroupChatJoinRequest>empty()
                : waitingRooms.waitingInForUpdate(consultant, scope.roomId()).stream(),
            scope.directLinks()
                ? repository
                    .findCallKnocksForConsultantForUpdate(
                        consultant.getId(),
                        Via.DIRECT_LINK,
                        Status.PENDING,
                        since,
                        scope.sessionId())
                    .stream()
                    .filter(this::seenLately)
                : Stream.<GroupChatJoinRequest>empty(),
            scope.directLinks()
                ? repository
                    .findCallKnocksForConsultantForUpdate(
                        consultant.getId(),
                        Via.STAFF_LINK,
                        Status.PENDING,
                        since,
                        scope.sessionId())
                    .stream()
                    .filter(this::seenLately)
                    .filter(this::onRunningCall)
                : Stream.<GroupChatJoinRequest>empty(),
            scope.callLinks()
                ? repository
                    .findCallLinkKnocksForConsultantForUpdate(
                        consultant.getId(), Via.CALL_LINK, Status.PENDING, since, scope.roomId())
                    .stream()
                    .filter(this::seenLately)
                    .filter(inLockedCallOf(consultant, lockedFirst, lastAttempt))
                : Stream.<GroupChatJoinRequest>empty())
        .flatMap(knocks -> knocks)
        .sorted(BY_REQUESTED_AT)
        .map(
            knock -> {
              if (checkedLinks.add(knock.getInviteLinkId())) {
                requireStillAllowed(knock);
              }
              knock.setStatus(Status.ADMITTED);
              knock.setDecidedAt(now);
              knock.setDecidedBy(consultant.getId());
              return repository.save(knock);
            })
        .toList();
  }

  /**
   * A withdrawn "Direkteinladung erlauben" must not let a queued knock in. Conversations that
   * already exist stay (documented); a knock without its link has no medium to judge and is left.
   */
  private void requireStillAllowed(GroupChatJoinRequest knock) {
    var link =
        knock.getInviteLinkId() == null
            ? null
            : inviteLinkRepository.findById(knock.getInviteLinkId()).orElse(null);
    if (link != null
        && InviteLinkChatType.isDirectMedium(link.getChatType())
        && !directInvitePolicy.allows(
            link.getTenantId(),
            link.getAgencyId(),
            InviteLinkChatType.valueOf(link.getChatType()))) {
      throw new ForbiddenException("Direct invitations are not allowed here");
    }
  }

  private GroupChatJoinRequest decide(Long knockId, Consultant consultant, Status outcome) {
    // FE#2209 round 3 lock order: the call's binding, then the conversation, then the knock.
    inviteLinkRepository.findCallBindingIdOfKnock(knockId).ifPresent(callBindings::lockById);
    repository.findSessionIdById(knockId).ifPresent(this::lockConversation);
    var knock =
        repository
            .findByIdForUpdate(knockId)
            .filter(k -> decides(k, consultant))
            .orElseThrow(() -> new NotFoundException("Call knock %s not found", knockId));
    if (knock.getStatus() == outcome) {
      return knock;
    }
    if (knock.getVia() == Via.CALL_LINK
        && knock.getStatus() == Status.ADMITTED
        && outcome == Status.DECLINED) {
      return revokeCallLinkAdmission(knock, consultant);
    }
    if (knock.getVia() == Via.STAFF_LINK
        && knock.getStatus() == Status.ADMITTED
        && outcome == Status.DECLINED) {
      return revokeStaffAdmission(knock, consultant);
    }
    if (!knock.isPending()) {
      throw new ConflictException("Call knock is already " + knock.getStatus());
    }
    if (outcome == Status.ADMITTED) {
      // FE#2357: a list opened before the person left must not let in somebody who is gone.
      if (knock.getVia() != Via.WAITING_ROOM && !seenLately(knock)) {
        throw new ConflictException(
            "The person is no longer waiting", HttpStatusExceptionReason.CALL_KNOCK_NOT_WAITING);
      }
      requireStillAllowed(knock);
    }
    knock.setStatus(outcome);
    knock.setDecidedAt(LocalDateTime.now());
    knock.setDecidedBy(consultant.getId());
    return repository.save(knock);
  }

  /**
   * Declining an admitted call-link guest takes the admission back (#1487): the guest loses the
   * call-room seat at once and cannot come back through the link for this call.
   */
  private GroupChatJoinRequest revokeCallLinkAdmission(
      GroupChatJoinRequest knock, Consultant consultant) {
    knock.setStatus(Status.DECLINED);
    knock.setDecidedAt(LocalDateTime.now());
    knock.setDecidedBy(consultant.getId());
    var binding =
        inviteLinkRepository
            .findById(knock.getInviteLinkId())
            .map(link -> link.getCallBindingId())
            .flatMap(callBindings::findById)
            .orElse(null);
    var guestMatrixId =
        users
            .findByUserIdAndDeleteDateIsNull(knock.getUserId())
            .map(User::getMatrixUserId)
            .orElse(null);
    var moderator =
        consultants
            .findByIdAndDeleteDateIsNull(consultant.getId())
            .map(Consultant::getMatrixUserId)
            .orElse(null);
    if (binding != null) {
      callGuests.revokeSeat(binding, guestMatrixId, moderator);
    }
    return repository.save(knock);
  }

  /**
   * ORISO-Frontend#2356: declining an admitted counsellor guest takes the admission back, as for a
   * share-link guest. They lose the call-room seat of every running call of the conversation at
   * once, and the DECLINED knock keeps them out for the rest of that call.
   */
  private GroupChatJoinRequest revokeStaffAdmission(
      GroupChatJoinRequest knock, Consultant consultant) {
    knock.setStatus(Status.DECLINED);
    knock.setDecidedAt(LocalDateTime.now());
    knock.setDecidedBy(consultant.getId());
    // The guest may be a counsellor of another Träger: read them across tenants.
    var guestMatrixId =
        TenantContext.supplyAcrossTenants(
            () ->
                consultants
                    .findByIdAndDeleteDateIsNull(knock.getUserId())
                    .map(Consultant::getMatrixUserId)
                    .orElse(null));
    var moderator =
        consultants
            .findByIdAndDeleteDateIsNull(consultant.getId())
            .map(Consultant::getMatrixUserId)
            .orElse(null);
    // An admission holds for one call: only the call it was given for loses the seat, never a
    // later call of the same conversation the counsellor was let into anew.
    long now = System.currentTimeMillis();
    callBindings.findBySessionIdIn(List.of(knock.getSessionId())).stream()
        .filter(binding -> binding.isLive(now))
        .filter(binding -> !knock.getRequestedAt().isBefore(StaffCallClock.startOf(binding)))
        .forEach(binding -> callGuests.revokeSeat(binding, guestMatrixId, moderator));
    return repository.save(knock);
  }

  private boolean decides(GroupChatJoinRequest knock, Consultant consultant) {
    return switch (knock.getVia()) {
      case DIRECT_LINK, STAFF_LINK -> isCounsellorOf(knock.getSessionId(), consultant);
      case CALL_LINK -> isInCallOfLink(knock.getInviteLinkId(), consultant);
      case WAITING_ROOM -> waitingRooms.mayAdmit(knock, consultant);
      default -> false;
    };
  }

  /**
   * ORISO-Frontend#2237: in a group's call, the people in the group's waiting room knock too, so
   * the call's "Reinlassen" lets them in (Frank, 2026-11-12: only in the running call).
   */
  private List<GroupChatJoinRequest> waitingRoomOf(Consultant consultant, CallScope scope) {
    return scope.roomId() == null ? List.of() : waitingRooms.waitingIn(consultant, scope.roomId());
  }

  /** One membership lookup per share link, however many guests knock on it. */
  private Predicate<GroupChatJoinRequest> inCallOf(Consultant consultant) {
    var byLink = new HashMap<Long, Boolean>();
    return knock ->
        knock.getInviteLinkId() != null
            && byLink.computeIfAbsent(
                knock.getInviteLinkId(), linkId -> isInCallOfLink(linkId, consultant));
  }

  /**
   * Admit-all's in-call check, only for calls whose binding it locked first (round 5). A link that
   * is not visible yet, or whose binding was not locked first, appeared after the lookup: the
   * attempt is retried in lock order, or on the last attempt the knock stays pending.
   */
  private Predicate<GroupChatJoinRequest> inLockedCallOf(
      Consultant consultant, java.util.Set<Long> lockedFirst, boolean lastAttempt) {
    var byLink = new HashMap<Long, Boolean>();
    return knock ->
        knock.getInviteLinkId() != null
            && byLink.computeIfAbsent(
                knock.getInviteLinkId(),
                linkId -> {
                  var link = inviteLinkRepository.findById(linkId).orElse(null);
                  Long bindingId = link == null ? null : link.getCallBindingId();
                  boolean late =
                      link == null || (bindingId != null && !lockedFirst.contains(bindingId));
                  if (late) {
                    if (!lastAttempt) throw new MatrixSessionCallBindingService.LockOrderRetry();
                    return false;
                  }
                  return isInCallOfLink(linkId, consultant);
                });
  }

  /**
   * Any counsellor in the link's running call decides, whoever created the link, and only while the
   * link is active. Same rule as changing the link; Matrix unreachable counts as not in it.
   */
  private boolean isInCallOfLink(Long linkId, Consultant consultant) {
    return linkId != null
        && consultant.getTenantId() != null
        && inviteLinkRepository
            .findById(linkId)
            .filter(link -> InviteLinkKind.CALL.name().equals(link.getLinkKind()))
            .filter(link -> InviteLinkStatus.ACTIVE.name().equals(link.getStatus()))
            .filter(link -> consultant.getTenantId().equals(link.getTenantId()))
            .map(link -> link.getCallBindingId())
            .flatMap(callBindings::findById)
            .map(
                binding ->
                    callGuests.counsellorCall(
                        consultant.getTenantId(),
                        consultant.getId(),
                        binding.getSourceRoomId(),
                        binding.getCallId()))
            .map(call -> call.outcome() == MatrixCallGuestService.Outcome.ADMITTED)
            .orElse(false);
  }

  /**
   * Admissions take the conversation lock that knock takes, in the same order (conversation, then
   * knock), so an admission cannot slip between knock's admission check and its pending lookup.
   */
  private void lockConversation(Long sessionId) {
    // Fresh (round 5): the in-call and authority checks after this lock read the session's assigned
    // counsellor, which an earlier unlocked read could have left stale in this transaction.
    sessionRepository
        .lockFresh(sessionId)
        .orElseThrow(() -> new NotFoundException("Session %s not found", sessionId));
  }

  /**
   * The current call: its conversation and the conversation's Matrix room. Unscoped when neither is
   * given. A room without a 1:1 conversation is still a call scope when a call runs in it, so a
   * share link of a group call is found (#1487); it then matches no direct-link knock.
   */
  private CallScope callScope(Long sessionId, String matrixRoomId) {
    if (matrixRoomId == null || matrixRoomId.isBlank()) {
      if (sessionId == null) {
        return CallScope.ANY;
      }
      var room = sessionRepository.findById(sessionId).map(Session::getMatrixRoomId).orElse(null);
      return new CallScope(sessionId, room, true, room != null);
    }
    var roomSession = sessionRepository.findByMatrixRoomId(matrixRoomId).map(Session::getId);
    if (roomSession.isEmpty() && !callBindings.existsBySourceRoomId(matrixRoomId)) {
      throw new NotFoundException("No conversation for room %s", matrixRoomId);
    }
    if (sessionId != null && !sessionId.equals(roomSession.orElse(null))) {
      throw new BadRequestException("sessionId and matrixRoomId name different conversations");
    }
    return new CallScope(roomSession.orElse(null), matrixRoomId, roomSession.isPresent(), true);
  }

  /** {@code sessionId}/{@code roomId} null with the flag on means unscoped. */
  private record CallScope(Long sessionId, String roomId, boolean directLinks, boolean callLinks) {
    static final CallScope ANY = new CallScope(null, null, true, true);

    boolean scoped() {
      return this != ANY;
    }
  }

  private boolean isCounsellorOf(Long sessionId, Consultant consultant) {
    return sessionId != null
        && sessionRepository
            .findById(sessionId)
            .map(Session::getConsultant)
            .map(owner -> Objects.equals(owner.getId(), consultant.getId()))
            .orElse(false);
  }

  private GroupChatJoinRequest requireOwn(Long knockId, User user) {
    return repository
        .findById(knockId)
        .filter(k -> CALL_KNOCKS.contains(k.getVia()))
        .filter(k -> Objects.equals(k.getUserId(), user.getUserId()))
        .orElseThrow(() -> new NotFoundException("Call knock %s not found", knockId));
  }

  /**
   * A stale knock is cancelled before a new one opens, so an old waiting-room view cannot admit it
   * and the call policy and the conversation endpoints judge the same, latest knock.
   */
  private boolean stillWaitingOrSupersede(GroupChatJoinRequest knock) {
    if (stillWaiting(knock)) {
      return true;
    }
    knock.setStatus(Status.CANCELLED);
    knock.setDecidedAt(LocalDateTime.now());
    repository.save(knock);
    return false;
  }

  private boolean stillWaiting(GroupChatJoinRequest knock) {
    return !knock.getRequestedAt().isBefore(waitingSince());
  }

  /**
   * Writes only waiting_seen_at (the entity is {@code @DynamicUpdate}): a poll read before a
   * counsellor's decision committed cannot put the decided knock back to pending.
   */
  private GroupChatJoinRequest markSeen(GroupChatJoinRequest knock) {
    knock.setWaitingSeenAt(LocalDateTime.now());
    return repository.save(knock);
  }

  /** A knock made before FE#2357 was never marked: it counts as seen when it was made. */
  private boolean seenLately(GroupChatJoinRequest knock) {
    var seen = knock.getWaitingSeenAt() != null ? knock.getWaitingSeenAt() : knock.getRequestedAt();
    return !seen.isBefore(LocalDateTime.now().minusSeconds(seenSeconds));
  }

  private LocalDateTime waitingSince() {
    return LocalDateTime.now().minusMinutes(pendingMinutes);
  }
}
