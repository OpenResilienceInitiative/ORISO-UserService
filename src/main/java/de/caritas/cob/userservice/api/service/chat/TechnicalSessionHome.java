package de.caritas.cob.userservice.api.service.chat;

import de.caritas.cob.userservice.api.admin.service.asker.GroupChatSystemAccounts;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.ChatMatrixRoomRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * The technical session next to a group chat belongs to the Träger of the chat's owner: the
 * technical users of a Träger, and the rooms of their sessions, go when that Träger is deleted.
 */
@Component
@RequiredArgsConstructor
public class TechnicalSessionHome {

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull UserRepository userRepository;
  private final @NonNull GroupChatParticipantRepository participantRepository;
  private final @NonNull ChatMatrixRoomRepository chatMatrixRoomRepository;

  /**
   * Call after a chat got a new owner, in the same transaction. A technical session of another
   * Träger moves to the owner and the technical user of the owner's Träger. Only a session in a
   * room of this chat counts: a participation's {@code chatId} is not always a session id.
   */
  public void followOwner(Chat chat) {
    var owner = chat == null ? null : chat.getChatOwner();
    if (owner == null || owner.getTenantId() == null) {
      return;
    }
    TenantContext.supplyAcrossTenants(
        () -> {
          var sessionIds = new LinkedHashSet<Long>();
          participantRepository.findBySeriesId(chat.getId()).stream()
              .map(GroupChatParticipant::getChatId)
              .filter(Objects::nonNull)
              .forEach(sessionIds::add);
          if (chat.getMatrixRoomId() != null) {
            sessionRepository
                .findByMatrixRoomId(chat.getMatrixRoomId())
                .map(Session::getId)
                .ifPresent(sessionIds::add);
          }
          sessionIds.stream()
              .map(sessionRepository::findById)
              .flatMap(Optional::stream)
              .filter(GroupChatSystemAccounts::isTechnicalSession)
              .filter(session -> isInRoomOf(chat, session))
              .filter(session -> !owner.getTenantId().equals(session.getTenantId()))
              .forEach(
                  session -> {
                    session.setConsultant(owner);
                    session.setTenantId(owner.getTenantId());
                    session.setUser(
                        GroupChatSystemAccounts.resolveOrCreate(
                            userRepository, owner.getTenantId()));
                    sessionRepository.save(session);
                  });
          return null;
        });
  }

  /** The chat's current room, or one recorded for an earlier occurrence. */
  private boolean isInRoomOf(Chat chat, Session session) {
    var room = session.getMatrixRoomId();
    return room != null
        && (room.equals(chat.getMatrixRoomId())
            || chatMatrixRoomRepository
                .findByRoomId(room)
                .map(recorded -> chat.getId().equals(recorded.getSeries().getId()))
                .orElse(false));
  }
}
