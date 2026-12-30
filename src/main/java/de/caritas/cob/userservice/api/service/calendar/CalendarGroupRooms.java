package de.caritas.cob.userservice.api.service.calendar;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarRoomDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatAgency;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.UserChat;
import de.caritas.cob.userservice.api.port.out.CalendarGroupRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.api.service.matrixrtc.CallParticipantEviction;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@RequiredArgsConstructor
@Slf4j
public class CalendarGroupRooms {
  private final MatrixConfig config;
  private final MatrixSynapseService matrix;
  private final ChatRepository chats;
  private final ChatAgencyRepository chatAgencies;
  private final UserChatRepository users;
  private final GroupChatParticipantRepository staff;
  private final CalendarGroupRepository groups;
  private final MatrixCallBindingRepository calls;
  private final CallParticipantEviction eviction;
  private final PlatformTransactionManager transactions;
  private final de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService cleanup;
  private final Clock clock;

  private final CalendarRoomAccess access;
  private final de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService membership;
  private final de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure
      callIdentityErasure;

  boolean enabled(Long tenant) {
    return access.enabled(tenant);
  }

  /** Called under the appointment lock. The technical owner alone holds invitation power. */
  CalendarRoomDTO join(CalendarGroupAppointment g, Session session, boolean owner) {
    String member =
        owner ? session.getConsultant().getMatrixUserId() : session.getUser().getMatrixUserId();
    if (member == null || member.isBlank()) throw new ConflictException("Matrix identity missing.");
    if (g.getChatId() == null && !owner)
      throw new ConflictException("The counsellor must open the room first.");
    var chat =
        g.getChatId() == null ? create(g, session) : chats.findById(g.getChatId()).orElseThrow();
    if (!java.util.Objects.equals(chat.getConsultingTypeId(), session.getConsultingTypeId()))
      throw new ConflictException("The consulting type of this session changed.");
    var room = g.getMatrixRoomId();
    var joined =
        matrix
            .getRoomMembers(room)
            .orElseThrow(() -> new ConflictException("Room membership unavailable."));
    var admitted = access.admitted(g, chat);
    if (admitted.isEmpty()) throw new ConflictException("The room is no longer available.");
    reconcileMembers(chat, admitted, member);
    if (!joined.contains(member)) {
      try {
        matrix.inviteUserToRoom(room, member, matrix.getAdminToken());
        String token = matrix.loginAsUserAccessToken(member);
        if (token == null || !matrix.joinRoom(room, token)) throw new IllegalStateException();
      } catch (Exception failure) {
        throw new ConflictException("Cannot join this appointment.");
      }
    }
    if (!owner && users.findByChatAndUser(chat, session.getUser()).isEmpty()) {
      users.save(UserChat.builder().chat(chat).user(session.getUser()).build());
    }
    if (owner) linkAgency(g, chat);
    return new CalendarRoomDTO().chatId(g.getChatId()).matrixRoomId(room);
  }

  /**
   * Links the room to the one agency whose call settings apply, chosen by {@link
   * CalendarRoomAccess#hostAgency}: the current link stays while a seat that still counts holds its
   * agency; otherwise accepted seats come first, then the most recently created session, then the
   * higher session id. Each opening by the host applies the rule under the appointment lock, so a
   * room created before #1951, or one whose agency no longer holds a seat, is corrected then; share
   * links issued for a replaced agency end. Without a seat that counts the link stays as it is. The
   * appointment roster remains the only source of admission.
   */
  private void linkAgency(CalendarGroupAppointment g, Chat chat) {
    var links = chatAgencies.findByChat_Id(chat.getId());
    var linked = links.size() == 1 ? links.getFirst().getAgencyId() : null;
    var agency = access.hostAgency(g, chat, linked);
    if (agency.isEmpty() || agency.get().equals(linked)) return;
    if (!links.isEmpty()) chatAgencies.deleteAll(links);
    chatAgencies.save(new ChatAgency(chat, agency.get()));
  }

  private Chat create(CalendarGroupAppointment g, Session session) {
    cleanup.lockOwner(session.getConsultant());
    var chat = new Chat();
    chat.setTopic("Gruppentermin");
    chat.setChatOwner(session.getConsultant());
    chat.setConsultingTypeId(session.getConsultingTypeId());
    chat.setMembersOnly(true);
    chat.setAppointmentRoom(true);
    chat.setActive(true);
    chat.setConversationType(ConversationType.SELF_HELP);
    chat.setChatModality(
        switch (g.getKind()) {
          case VIDEO -> Chat.ChatModality.VIDEO;
          case PHONE -> Chat.ChatModality.AUDIO;
          default -> Chat.ChatModality.TEXT;
        });
    chat.setStartDate(LocalDateTime.ofInstant(g.getStart(), ZoneOffset.UTC));
    chat.setInitialStartDate(chat.getStartDate());
    chat.setDuration(Math.max(1, (int) Duration.between(g.getStart(), g.getEnd()).toMinutes()));
    chat = chats.save(chat);
    var owner =
        new de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService.GroupOwner(
            chat.getId(), g.getOwnerId(), g.getTenantId());
    var alias = "appointment-" + java.util.UUID.randomUUID();
    var intent = cleanup.recordAlias(owner, "#" + alias + ":" + config.getServerName());
    String room;
    try {
      room = matrix.createPrivateAppointmentRoom(alias).getBody().getRoomId();
      if (room == null || room.isBlank()) throw new IllegalStateException();
    } catch (Exception failure) {
      throw new ConflictException("Cannot create a private room.");
    }
    var marker = cleanup.bindRoom(intent, owner, room);
    chat.setMatrixRoomId(room);
    cleanup.clear(marker);
    g.setChatId(chat.getId());
    g.setMatrixRoomId(room);
    staff.save(
        GroupChatParticipant.builder()
            .chatId(chat.getId())
            .seriesId(chat.getId())
            .consultantId(g.getOwnerId())
            .role(GroupChatParticipant.ParticipantRole.OWNER)
            .build());
    return chat;
  }

  /** The binding is the durable retry marker. Each purge has its own locked transaction. */
  @Scheduled(fixedDelay = 15000)
  public void closeExpired() {
    TenantContext.supplyAcrossTenants(
        () -> {
          for (var id : groups.openRooms()) {
            try {
              if (settled(id)) continue;
              new TransactionTemplate(transactions)
                  .executeWithoutResult(tx -> groups.lock(id).ifPresent(this::close));
            } catch (RuntimeException failure) {
              log.warn("Retrying calendar room cleanup for {}", id);
            }
          }
          return null;
        });
  }

  /**
   * Whether a running room holds no one it should not, read without the appointment lock: Synapse
   * is asked after a short read-only transaction, so a slow Synapse holds up neither a join of the
   * same appointment nor a connection. Only a room with someone to remove, or one to close, is
   * locked and handled by {@link #close}, which reads everything again under the lock.
   */
  private boolean settled(java.util.UUID id) {
    var read = new TransactionTemplate(transactions);
    read.setReadOnly(true);
    var allowed = new java.util.HashSet<String>();
    var rooms =
        read.execute(
            tx -> {
              var g = groups.findById(id).orElse(null);
              if (g == null || g.getMatrixRoomId() == null) return java.util.List.<String>of();
              var chat = g.getChatId() == null ? null : chats.findById(g.getChatId()).orElse(null);
              if (chat == null
                  || !clock.instant().isBefore(g.getEnd())
                  || !enabled(g.getTenantId())) return null;
              var admitted = access.admitted(g, chat);
              if (admitted.isEmpty()
                  || users.findByChat(chat).stream()
                      .anyMatch(u -> !admitted.containsKey(u.getUser().getUserId()))) return null;
              allowed.addAll(admitted.values());
              allowed.add("@" + config.getAdminUsername() + ":" + config.getServerName());
              var all = new java.util.ArrayList<String>();
              all.add(g.getMatrixRoomId());
              all.addAll(calls.findCalendarMediaRooms(g.getMatrixRoomId()));
              return all;
            });
    if (rooms == null) return false;
    for (int i = 0; i < rooms.size(); i++) {
      // The appointment room first, then its media rooms; one confirmed gone holds no one.
      if (i > 0 && matrix.isRoomConfirmedGone(rooms.get(i))) continue;
      if (!allowed.containsAll(matrix.getRoomMembers(rooms.get(i)).orElseThrow())) return false;
    }
    return true;
  }

  /** Keep stale rows until both Matrix departures are confirmed, so failed cleanup retries. */
  private void reconcileMembers(Chat chat, java.util.Map<String, String> admitted, String joining) {
    var allowed = new java.util.HashSet<>(admitted.values());
    allowed.add("@" + config.getAdminUsername() + ":" + config.getServerName());
    if (joining != null) allowed.add(joining);
    var room = chat.getMatrixRoomId();
    var stale =
        users.findByChat(chat).stream()
            .filter(u -> !admitted.containsKey(u.getUser().getUserId()))
            .toList();
    var removed = new java.util.HashSet<>(matrix.getRoomMembers(room).orElseThrow());
    stale.forEach(u -> removed.add(u.getUser().getMatrixUserId()));
    removed.remove(null);
    removed.removeAll(allowed);
    boolean confirmed = true;
    for (var media : calls.findCalendarMediaRooms(room)) {
      boolean gone = matrix.isRoomConfirmedGone(media);
      var uninvited = new java.util.HashSet<>(removed);
      if (!gone) uninvited.addAll(matrix.getRoomMembers(media).orElseThrow());
      uninvited.removeAll(allowed);
      for (var id : uninvited) {
        confirmed &= eviction.confirmEviction(media, id);
        if (!gone) revoke(media, id);
      }
    }
    for (var id : removed) revoke(room, id);
    if (!confirmed) throw new ConflictException("Media eviction still pending.");
    users.deleteAll(stale);
  }

  private void revoke(String room, String id) {
    if (!membership.removeMemberFromRoomAndConfirm(room, id))
      throw new ConflictException("Room membership could not be reconciled.");
  }

  private void close(CalendarGroupAppointment g) {
    var room = g.getMatrixRoomId();
    if (room == null) return;
    if (clock.instant().isBefore(g.getEnd()) && enabled(g.getTenantId())) {
      var current = chats.findById(g.getChatId());
      if (current.isPresent()) {
        var admitted = access.admitted(g, current.get());
        if (!admitted.isEmpty()) {
          reconcileMembers(current.get(), admitted, null);
          return;
        }
      }
    }
    var targets = new java.util.HashSet<String>();
    chats
        .findById(g.getChatId())
        .ifPresent(
            chat -> {
              targets.add(chat.getChatOwner().getMatrixUserId());
              users.findByChat(chat).forEach(u -> targets.add(u.getUser().getMatrixUserId()));
            });
    targets.remove(null);
    boolean confirmed = true;
    for (var media : calls.findCalendarMediaRooms(room)) {
      boolean gone = matrix.isRoomConfirmedGone(media);
      var members = new java.util.HashSet<>(targets);
      if (!gone) members.addAll(matrix.getRoomMembers(media).orElseThrow());
      for (var member : members) confirmed &= eviction.confirmEviction(media, member);
      if (!gone && !matrix.purgeRoom(media)) throw new IllegalStateException();
    }
    if (!matrix.purgeRoom(room) || !confirmed) throw new IllegalStateException();
    chats
        .findById(g.getChatId())
        .ifPresent(
            chat -> {
              users.deleteAll(users.findByChat(chat));
              staff.deleteBySeriesId(chat.getId());
              // #1627: call observations have no foreign key on the chat.
              callIdentityErasure.eraseChatCalls(chat.getId());
              chats.delete(chat);
            });
    g.setChatId(null);
    g.setMatrixRoomId(null);
  }
}
