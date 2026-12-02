package de.caritas.cob.userservice.api.service.calendar;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarRoomDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.UserChat;
import de.caritas.cob.userservice.api.port.out.CalendarGroupRepository;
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
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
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
  private final UserChatRepository users;
  private final GroupChatParticipantRepository staff;
  private final CalendarGroupRepository groups;
  private final MatrixCallBindingRepository calls;
  private final CallParticipantEviction eviction;
  private final PlatformTransactionManager transactions;
  private final de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService cleanup;
  private final Clock clock;

  @Value("${calendar.groups.matrix-identity-tenants:}")
  private Set<String> allowed;

  boolean enabled(Long tenant) {
    return tenant != null && allowed.contains(tenant.toString()) && config.isEncryptionEnabled();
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
    var permitted = new java.util.HashSet<String>();
    permitted.add("@" + config.getAdminUsername() + ":" + config.getServerName());
    permitted.add(session.getConsultant().getMatrixUserId());
    for (var seat : users.findByChat(chat)) {
      if (g.invitation(seat.getUser().getUserId())
          .filter(s -> s.getAnswer() == CalendarGroupAppointment.Answer.CONFIRMED)
          .isPresent()) permitted.add(seat.getUser().getMatrixUserId());
    }
    permitted.add(member);
    if (!permitted.containsAll(joined)) throw new ConflictException("Unexpected room membership.");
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
    return new CalendarRoomDTO().chatId(g.getChatId()).matrixRoomId(room);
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
          for (var id : groups.expired(clock.instant())) {
            try {
              new TransactionTemplate(transactions)
                  .executeWithoutResult(tx -> groups.lock(id).ifPresent(this::close));
            } catch (RuntimeException failure) {
              log.warn("Retrying calendar room cleanup for {}", id);
            }
          }
          return null;
        });
  }

  private void close(CalendarGroupAppointment g) {
    var room = g.getMatrixRoomId();
    if (room == null) return;
    for (var media : calls.findRunningMediaRoomIds(room)) {
      if (matrix.isRoomConfirmedGone(media)) continue;
      for (var member : matrix.getRoomMembers(media).orElseThrow())
        eviction.evictFromCallRoom(media, member);
      if (!matrix.purgeRoom(media)) throw new IllegalStateException();
    }
    if (!matrix.purgeRoom(room)) throw new IllegalStateException();
    chats
        .findById(g.getChatId())
        .ifPresent(
            chat -> {
              users.deleteAll(users.findByChat(chat));
              staff.deleteBySeriesId(chat.getId());
              chats.delete(chat);
            });
    g.setChatId(null);
    g.setMatrixRoomId(null);
  }
}
