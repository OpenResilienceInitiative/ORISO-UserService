package de.caritas.cob.userservice.api.service.calendar;

import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment.Answer;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.CalendarGroupRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import java.time.Clock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The same live roster governs room listings, call admission and remote membership repair. */
@Service
@RequiredArgsConstructor
public class CalendarRoomAccess {
  private final CalendarGroupRepository groups;
  private final SessionRepository sessions;
  private final UserChatRepository users;
  private final Clock clock;
  private final MatrixConfig config;

  @Value("${calendar.groups.matrix-identity-tenants:}")
  private Set<String> allowed;

  boolean enabled(Long tenant) {
    return tenant != null && allowed.contains(tenant.toString()) && config.isEncryptionEnabled();
  }

  public static boolean concerns(Chat chat) {
    return chat.isAppointmentRoom() && chat.getConversationType() == ConversationType.SELF_HELP;
  }

  @Transactional(readOnly = true)
  public Map<String, String> admitted(Chat chat) {
    return groups.findByChatId(chat.getId()).map(g -> admitted(g, chat)).orElse(Map.of());
  }

  Map<String, String> admitted(CalendarGroupAppointment g, Chat chat) {
    if (!chat.isActive()
        || !enabled(g.getTenantId())
        || clock.instant().isBefore(g.getStart())
        || !clock.instant().isBefore(g.getEnd())
        || !Objects.equals(chat.getMatrixRoomId(), g.getMatrixRoomId())
        || !g.getOwnerId().equals(chat.getChatOwner().getId())) return Map.of();
    var joined = new HashSet<String>();
    users.findByChat(chat).forEach(row -> joined.add(row.getUser().getUserId()));
    var admitted = new HashMap<String, String>();
    for (var session : sessions.findAllById(g.getSeats().keySet())) {
      if (!eligible(g, session)
          || !Objects.equals(chat.getConsultingTypeId(), session.getConsultingTypeId())) continue;
      var seat = g.getSeats().get(session.getId());
      if (seat.getAnswer() == Answer.DECLINED) continue;
      String owner = session.getConsultant().getMatrixUserId();
      if (owner == null || owner.isBlank()) return Map.of();
      admitted.put(g.getOwnerId(), owner);
      String id = session.getUser().getMatrixUserId();
      if (seat.getAnswer() == Answer.CONFIRMED
          && joined.contains(seat.getAskerId())
          && id != null
          && !id.isBlank()) admitted.put(seat.getAskerId(), id);
    }
    return Map.copyOf(admitted);
  }

  static boolean eligible(CalendarGroupAppointment g, Session session) {
    var asker = session.getUser();
    var owner = session.getConsultant();
    var previous = g.getSeats().get(session.getId());
    return asker != null
        && owner != null
        && session.getDeleteDate() == null
        && asker.getDeleteDate() == null
        && owner.getDeleteDate() == null
        && g.getTenantId().equals(session.getTenantId())
        && g.getTenantId().equals(asker.getTenantId())
        && g.getTenantId().equals(owner.getTenantId())
        && session.getStatus() == Session.SessionStatus.IN_PROGRESS
        && g.getOwnerId().equals(owner.getId())
        && (previous == null || previous.getAskerId().equals(asker.getUserId()));
  }
}
