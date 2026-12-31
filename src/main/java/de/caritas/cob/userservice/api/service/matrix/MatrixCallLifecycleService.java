package de.caritas.cob.userservice.api.service.matrix;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.facade.ChatConverter;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.MatrixCallBinding;
import de.caritas.cob.userservice.api.model.MatrixCallDevice;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.chat.GroupChatConsultantAccess;
import de.caritas.cob.userservice.api.service.lifecycle.SessionInteractionService;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.workflow.accountinactivity.AccountInactivityService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** A media room has no Session of its own; its persisted binding supplies the trusted context. */
@Service
@RequiredArgsConstructor
public class MatrixCallLifecycleService {
  /** How long past a circle's moderator deadline an event-less pass waits for a late sync. */
  static final long SYNC_SETTLE_MILLIS = 10_000L;

  private final MatrixCallBindingRepository bindings;
  private final de.caritas.cob.userservice.api.port.out.EnquiryRejectionRepository rejections;
  private final MatrixSynapseService matrix;
  private final MatrixCallConversationResolver conversations;
  private final UserRepository users;
  private final ConsultantRepository consultants;
  private final EventNotificationService notifications;
  private final AccountInactivityService accountLifecycle;
  private final MatrixCallGuestService callGuests;
  private final SessionInteractionService sessionInteractions;
  private final ChatRepository chats;
  private final org.springframework.beans.factory.ObjectProvider<GroupChatConsultantAccess>
      groupAccess;

  @org.springframework.beans.factory.annotation.Value("${matrix.calls.observation-retry-ms:30000}")
  private long observationRetryMillis = 30000;

  /**
   * How long after the invite ran out a never-observed session call is given up (FE#2209 review).
   */
  public static final long NEVER_OBSERVED_MARGIN_MILLIS = 10 * 60 * 1000L;

  /**
   * FE#2209 review: a session call whose call room was never observed and in which nobody was ever
   * seen ends once its invite ran out by {@link #NEVER_OBSERVED_MARGIN_MILLIS}. Without this, share
   * links and guest seats would outlive it. Rechecked under the row lock.
   */
  @Transactional
  public boolean finishNeverObserved(String room, long now) {
    var binding = bindings.lockByMediaRoomId(room).orElse(null);
    if (binding == null
        || binding.getEndedAt() != null
        || binding.getSessionId() == null
        || binding.getStartedAt() != null
        || binding.getMediaObservedAt() != null
        || binding.getInviteExpiresAt() + NEVER_OBSERVED_MARGIN_MILLIS > now) return false;
    binding.finishByLifecycle(now);
    callGuests.revokeOutstanding(binding);
    return true;
  }

  @Transactional
  public void loseObservation(String room) {
    bindings
        .lockByMediaRoomId(room)
        .filter(binding -> binding.getEndedAt() == null)
        .ifPresent(binding -> binding.loseMediaObservation());
  }

  /**
   * FE#2209 round 11 (F1): a live room whose sync batch is dropped. Besides the unobserved marker,
   * every device's membership is capped at the loss time: the next incremental batch re-observes
   * the room, but it cannot carry a departure the dropped batch held, so a stale membership must
   * not count again once the room is observed. Presence then needs a new membership event. A leave
   * keeps {@link #loseObservation}: the rejoin delivers the room's full current state.
   */
  @Transactional
  public void loseBatch(String room) {
    long now = System.currentTimeMillis();
    bindings
        .lockByMediaRoomId(room)
        .filter(binding -> binding.getEndedAt() == null)
        .ifPresent(
            binding -> {
              binding.loseMediaObservation();
              binding.losePresence(now);
            });
  }

  @Transactional
  public void restoreObservation(String room) {
    var binding = bindings.lockByMediaRoomId(room).orElse(null);
    long now = System.currentTimeMillis();
    if (binding == null
        || binding.getEndedAt() != null
        || binding.getMediaObservedAt() != null
        || (binding.getNextObservationAttemptAt() != null
            && binding.getNextObservationAttemptAt() > now)) return;
    binding.deferObservationAttempt(now + Math.max(1, observationRetryMillis));
    var conversation = conversations.resolveForWriting(binding.getSourceRoomId()).orElse(null);
    if (conversation == null
        || !Objects.equals(conversation.getTenantId(), binding.getTenantId())
        || !Objects.equals(conversation.getSessionId(), binding.getSessionId())
        || !Objects.equals(conversation.getChatId(), binding.getChatId())) return;
    var members = matrix.getCallRoomMembers(binding.getSourceRoomId()).orElse(null);
    if (members == null) return;
    for (String member : members) {
      var candidate = identity(member, binding.getTenantId(), binding.getSessionId()).orElse(null);
      if (candidate == null || !isActiveRecipient(candidate.id())) continue;
      var state = matrix.getCallRoomBinding(room, member).orElse(null);
      if (state == null
          || !binding.getCallId().equals(state.get("call_id"))
          || !binding.getSourceRoomId().equals(state.get("source_room_id"))) continue;
      if (matrix.ensureAdminInRoom(room, member)) return;
    }
    // Joining alone is not observation. Only the subsequent sync state may enable expiry.
  }

  @Transactional
  public boolean handleRoom(String room, Map<String, Object> roomData) {
    var binding = bindings.lockByMediaRoomId(room).orElse(null);
    if (binding == null) return false;
    handleLockedRoom(binding, roomData);
    return true;
  }

  /**
   * FE#2209 round 9 (F2): stamps a sweep candidate as swept, in a transaction of its own that
   * commits before the pass, so the next sweep takes other candidates first even when the pass
   * fails. Locks only the binding and commits, so the pass that follows takes the locks again in
   * the usual order (binding, then session).
   */
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public boolean recordSweep(String room, long now) {
    var binding = bindings.lockByMediaRoomId(room).orElse(null);
    if (binding == null) return false;
    binding.recordSweep(now);
    return true;
  }

  /**
   * FE#2209 round 8 (F2): the reconcile sweep's pass of a running session call whose rule may have
   * lapsed: the same pass as an event-less {@link #handleRoom}. The sweep stamp is written before,
   * by {@link #recordSweep}. Lock order unchanged: binding, then session.
   */
  @Transactional
  public boolean sweepRunningSessionCall(String room, long now) {
    var binding = bindings.lockByMediaRoomId(room).orElse(null);
    if (binding == null) return false;
    handleLockedRoom(binding, Map.of());
    return true;
  }

  private void handleLockedRoom(
      de.caritas.cob.userservice.api.model.MatrixCallBinding binding,
      Map<String, Object> roomData) {
    handleBoundRoom(binding, roomData);
    // US#1477: a guest's call-room seat ends with the call; a failed removal retries on the
    // next event for this room.
    callGuests.revokeOutstanding(binding);
    // Security review 5901360577: a running 1:1 session call loses its seats once its rule stops
    // holding (authority lost: at once; no counsellor in the call: after the absence grace), with
    // the memberships of this batch applied and the binding still locked.
    callGuests.revokeOnceTheSessionCallRuleLapsed(binding, System.currentTimeMillis());
  }

  private void handleBoundRoom(
      de.caritas.cob.userservice.api.model.MatrixCallBinding binding,
      Map<String, Object> roomData) {
    if (binding.getEndedAt() != null) return;
    var session = conversations.resolve(binding.getSourceRoomId()).orElse(null);
    if (session == null
        || !Objects.equals(session.getSessionId(), binding.getSessionId())
        || !Objects.equals(session.getChatId(), binding.getChatId())
        || !Objects.equals(session.getTenantId(), binding.getTenantId())) return;
    var members = matrix.getCallRoomMembers(binding.getSourceRoomId()).orElse(null);
    if (members == null) {
      // CodeRabbit 4585785745: a lookup that answers "unknown" (a definitive Synapse error; the
      // transient ones throw already) must not count as a handled batch, or the departures in it
      // are dropped and a stale membership keeps the call open. The live pass fails, so the batch
      // is replayed and, within the replay bound, the room is marked unobserved (fail closed).
      // An event-less pass (reconcile sweeps) has nothing to drop and returns as before.
      if (!memberships(roomData).isEmpty()) throw new CallRoomMembersUnknown();
      return;
    }
    boolean retainedClosure = !conversations.lockCurrentForWriting(session);
    if (retainedClosure && !startedBeforeRejection(binding)) {
      // No call history is retained here; close silently so expiry stops reselecting the row.
      binding.finishByLifecycle(System.currentTimeMillis());
      return;
    }
    long now = System.currentTimeMillis();
    if (roomData.get("state") instanceof Map<?, ?>
        || roomData.get("timeline") instanceof Map<?, ?>) {
      binding.recordMediaObservation(now);
    }
    var events = memberships(roomData);
    var moderators = circleModerators(binding, members, events);
    // Matrix may deliver a departure and a later return together, even after the
    // reconnect window elapsed. Decide in server-time order, before overwriting a device.
    if (!moderators.isEmpty()) {
      events.sort(java.util.Comparator.comparingLong(MatrixRtcMembershipEvent::eventTimestamp));
    }
    for (var event : events) {
      if (retainedClosure && !event.departed()) continue;
      var previous = binding.getDevices().get(event.stateKey());
      // Round 11 (F2): a departure or a shorter membership of a device row the same sender holds
      // only removes presence, so it applies whatever the room membership and the identity lookup
      // say (an ambiguous Matrix id resolves to nobody). Fail closed.
      boolean known =
          members.contains(event.sender())
              && identity(event.sender(), binding.getTenantId(), binding.getSessionId())
                  .isPresent();
      boolean shortens =
          previous != null
              && previous.getSenderMatrixId().equals(event.sender())
              && (event.departed() || event.expiresAt() < previous.getExpiresAt());
      if (event.eventTimestamp() > now || (!known && !shortens)) continue;
      if (previous != null
          && (!previous.getSenderMatrixId().equals(event.sender())
              || previous.getEventId().equals(event.eventId())
              || previous.getEventTimestamp() > event.eventTimestamp()
              || (previous.getEventTimestamp() == event.eventTimestamp()
                  && !previous.getEventId().equals(event.replacesEventId())))) continue;
      boolean attended = previous != null && previous.isAttended();
      if (known && !event.departed() && event.expiresAt() > now) {
        attended = true;
        binding.recordAttendance(event.eventTimestamp());
      }
      binding
          .getDevices()
          .put(
              event.stateKey(),
              new MatrixCallDevice(
                  event.sender(),
                  event.eventTimestamp(),
                  known ? event.expiresAt() : Math.min(event.expiresAt(), previous.getExpiresAt()),
                  attended,
                  event.eventId()));
      if (moderators.contains(event.sender())
          && (binding.getModeratorDeadline() == null
              || event.eventTimestamp() < binding.getModeratorDeadline())) {
        updateCircleDeadline(binding, moderators);
      }
    }
    binding.capModeratorDeadline();
    var deadline = binding.getModeratorDeadline();
    // US#1957 review: an event-less pass (the expiry sweep) can run before the sync delivers a
    // return made just inside the window, so it waits a settle margin before ending the call.
    boolean moderatorExpired =
        deadline != null && deadline + (events.isEmpty() ? SYNC_SETTLE_MILLIS : 0) <= now;
    // Announce the observed start to the persisted invitation audience, rechecking access.
    // Reconcile each batch so an original invitee restored while the call runs is not lost.
    if (!moderatorExpired && !retainedClosure && binding.getStartedAt() != null) {
      binding.getInvitedMatrixIds().stream()
          .filter(members::contains)
          .filter(member -> !member.equals(binding.getCallerMatrixId()))
          .map(member -> identity(member, binding.getTenantId(), binding.getSessionId()))
          .flatMap(Optional::stream)
          .distinct()
          .filter(recipient -> isActiveRecipient(recipient.id()))
          .forEach(
              recipient ->
                  notifications.createCallStartedNotification(
                      session,
                      recipient.id(),
                      recipient.consultant(),
                      binding.getCallId(),
                      binding.getMediaRoomId(),
                      binding.isVideo()));
    }
    // Apply the entire room batch before evaluating the last departure.
    if (binding.getMediaObservedAt() != null
        && (binding.getStartedAt() != null || binding.getInviteExpiresAt() <= now)
        && (deadline != null
            ? moderatorExpired
            : binding.getDevices().values().stream()
                .noneMatch(device -> device.getExpiresAt() > now))) {
      long lastPresenceEnd =
          binding.getStartedAt() == null
              ? binding.getInviteExpiresAt()
              : binding.getDevices().values().stream()
                  .mapToLong(MatrixCallDevice::getExpiresAt)
                  .max()
                  .orElse(now);
      binding.finishByLifecycle(moderatorExpired ? deadline : lastPresenceEnd);
      if (moderatorExpired) {
        // Revocation below covers guest seats. Regular members also need their live
        // connection removed after commit, even if they never request another token.
        binding.getDevices().values().stream()
            .filter(device -> device.getExpiresAt() > deadline)
            .map(MatrixCallDevice::getSenderMatrixId)
            .distinct()
            .forEach(id -> callGuests.evictFromLiveKit(binding.getMediaRoomId(), id));
      }
      if (retainedClosure) return;
      var attended = attendedRecipients(binding, members);
      announceSessionCall(binding, attended);
      attended.stream()
          .filter(recipient -> isActiveRecipient(recipient.id()))
          .forEach(
              recipient ->
                  notifications.createCallEndedNotification(
                      session,
                      recipient.id(),
                      recipient.consultant(),
                      binding.getCallId(),
                      binding.getMediaRoomId(),
                      binding.getStartedAt(),
                      binding.getEndedAt()));
      var attendees =
          binding.getDevices().values().stream()
              .filter(MatrixCallDevice::isAttended)
              .map(MatrixCallDevice::getSenderMatrixId)
              .collect(java.util.stream.Collectors.toSet());
      binding.getInvitedMatrixIds().stream()
          .filter(members::contains)
          .filter(member -> !attendees.contains(member))
          .filter(member -> !member.equals(binding.getCallerMatrixId()))
          .map(member -> identity(member, binding.getTenantId(), binding.getSessionId()))
          .flatMap(Optional::stream)
          .distinct()
          .filter(recipient -> isActiveRecipient(recipient.id()))
          .forEach(
              recipient ->
                  notifications.createCallMissedNotification(
                      session,
                      recipient.id(),
                      recipient.consultant(),
                      binding.getCallId(),
                      binding.getMediaRoomId(),
                      binding.isVideo()));
    }
  }

  private Set<String> circleModerators(
      MatrixCallBinding binding, List<String> members, List<MatrixRtcMembershipEvent> events) {
    if (binding.getChatId() == null
        || !binding.isVideo()
        || events.isEmpty()
        || binding.getMediaObservedAt() == null) return Set.of();
    var chat = chats.findById(binding.getChatId()).orElse(null);
    if (chat == null
        || chat.isAppointmentRoom()
        || chat.getChatModality() != Chat.ChatModality.VIDEO
        || ChatConverter.conversationTypeOf(chat) != ConversationType.SELF_HELP) return Set.of();
    var ids = new java.util.HashSet<String>();
    binding.getDevices().values().forEach(device -> ids.add(device.getSenderMatrixId()));
    events.forEach(event -> ids.add(event.sender()));
    ids.retainAll(members);
    // A confirmed departure can follow removal from the source room. Only an
    // attended device already held by this sender may lose presence in that case.
    for (var event : events) {
      var previous = binding.getDevices().get(event.stateKey());
      if (event.departed()
          && previous != null
          && previous.isAttended()
          && previous.getSenderMatrixId().equals(event.sender())) ids.add(event.sender());
    }
    return SoleCounsellor.allOf(consultants, ids, binding.getTenantId()).values().stream()
        .filter(c -> mayModerate(binding, chat, c))
        .map(de.caritas.cob.userservice.api.model.Consultant::getMatrixUserId)
        .collect(java.util.stream.Collectors.toSet());
  }

  boolean canResumeAsModerator(MatrixCallBinding binding, String matrixId, String actorId) {
    if (binding.getChatId() == null) return false;
    return SoleCounsellor.of(consultants, matrixId, binding.getTenantId())
        .filter(c -> actorId.equals(c.getId()))
        .filter(
            c ->
                chats
                    .findById(binding.getChatId())
                    .filter(chat -> mayModerate(binding, chat, c))
                    .isPresent())
        .isPresent();
  }

  private boolean mayModerate(
      MatrixCallBinding binding,
      Chat chat,
      de.caritas.cob.userservice.api.model.Consultant consultant) {
    return consultant.getId() != null
        && isActiveRecipient(consultant.getId())
        && !callGuests.isSeatedGuest(binding, consultant.getMatrixUserId())
        && groupAccess.getObject().mayModerate(chat, consultant);
  }

  /** Only confirmed attendance starts the clock. Other authorised devices extend it. */
  private static void updateCircleDeadline(MatrixCallBinding binding, Set<String> moderators) {
    binding.getDevices().values().stream()
        .filter(MatrixCallDevice::isAttended)
        .filter(device -> moderators.contains(device.getSenderMatrixId()))
        .mapToLong(MatrixCallDevice::getExpiresAt)
        .max()
        .ifPresent(binding::recordModeratorPresenceEnd);
  }

  /**
   * An explicit end closes the binding before any lifecycle pass sees the last departure, so the
   * attendance recorded until then is announced from here, after the end committed.
   */
  @Transactional
  public void announceExplicitEnd(String room) {
    var binding = bindings.lockByMediaRoomId(room).orElse(null);
    if (binding == null
        || binding.getEndedAt() == null
        || binding.getSessionId() == null
        || binding.getChatId() != null) return;
    var session = conversations.resolve(binding.getSourceRoomId()).orElse(null);
    if (session == null
        || !Objects.equals(session.getSessionId(), binding.getSessionId())
        || session.getChatId() != null
        || !Objects.equals(session.getTenantId(), binding.getTenantId())) return;
    var members = matrix.getCallRoomMembers(binding.getSourceRoomId()).orElse(null);
    if (members == null || !conversations.lockCurrentForWriting(session)) return;
    announceSessionCall(binding, attendedRecipients(binding, members));
  }

  private List<Recipient> attendedRecipients(
      de.caritas.cob.userservice.api.model.MatrixCallBinding binding, List<String> members) {
    return binding.getDevices().values().stream()
        .filter(MatrixCallDevice::isAttended)
        .map(MatrixCallDevice::getSenderMatrixId)
        .distinct()
        .filter(members::contains)
        .map(sender -> identity(sender, binding.getTenantId(), binding.getSessionId()))
        .flatMap(Optional::stream)
        .distinct()
        .toList();
  }

  private void announceSessionCall(
      de.caritas.cob.userservice.api.model.MatrixCallBinding binding, List<Recipient> attended) {
    if (binding.getSessionId() == null || binding.getChatId() != null) return;
    attended.stream()
        .filter(Recipient::consultant)
        .forEach(
            counsellor ->
                sessionInteractions.callEnded(
                    binding.getSessionId(),
                    counsellor.id(),
                    binding.getCallId(),
                    binding.isVideo(),
                    Instant.ofEpochMilli(binding.getEndedAt())));
  }

  private boolean startedBeforeRejection(
      de.caritas.cob.userservice.api.model.MatrixCallBinding binding) {
    if (binding.getSessionId() == null || binding.getStartedAt() == null) return false;
    return rejections
        .findById(binding.getSessionId())
        .filter(
            decision ->
                Objects.equals(decision.getTenantId(), binding.getTenantId())
                    && Objects.equals(decision.getPrimaryRoomId(), binding.getSourceRoomId())
                    && binding.getStartedAt()
                        <= decision
                            .getRejectedAt()
                            .toInstant(java.time.ZoneOffset.UTC)
                            .toEpochMilli())
        .isPresent();
  }

  /** A call-room pass with membership events whose conversation members are unknown. No ids. */
  static final class CallRoomMembersUnknown extends RuntimeException {
    CallRoomMembersUnknown() {
      super("Call room members unknown; the membership events are not applied", null, false, false);
    }
  }

  private List<MatrixRtcMembershipEvent> memberships(Map<String, Object> room) {
    var result = new ArrayList<MatrixRtcMembershipEvent>();
    for (String section : List.of("state", "timeline")) {
      if (!(room.get(section) instanceof Map<?, ?> data)
          || !(data.get("events") instanceof List<?> events)) continue;
      for (Object raw : events) {
        if (!(raw instanceof Map<?, ?> value)) continue;
        var event = new java.util.HashMap<String, Object>();
        value.forEach(
            (key, item) -> {
              if (key instanceof String name) event.put(name, item);
            });
        MatrixRtcMembershipEvent.parse(event).ifPresent(result::add);
      }
    }
    return result;
  }

  boolean isActiveRecipient(String identityId) {
    // Suspension can leave domain rows and stale Matrix membership in place.
    // Accounts without a lifecycle row retain their established eligibility.
    return accountLifecycle
        .snapshot(identityId)
        .map(account -> account.status() == AccountInactivityService.Status.ACTIVE)
        .orElse(true);
  }

  private Optional<Recipient> identity(String matrixId, Long tenant, Long sessionId) {
    return users
        .findByMatrixUserIdAndDeleteDateIsNull(matrixId)
        .filter(user -> Objects.equals(user.getTenantId(), tenant) && user.getUserId() != null)
        .or(() -> SessionSeekers.withMatrixId(users, sessionId, matrixId))
        .map(user -> new Recipient(user.getUserId(), false))
        .or(
            // Round 10 (F1): duplicate-tolerant; an id two accounts of the Träger share is nobody.
            () ->
                SoleCounsellor.of(consultants, matrixId, tenant)
                    .filter(user -> user.getId() != null)
                    .map(user -> new Recipient(user.getId(), true)));
  }

  private record Recipient(String id, boolean consultant) {}
}
