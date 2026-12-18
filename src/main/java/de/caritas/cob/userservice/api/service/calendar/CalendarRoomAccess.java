package de.caritas.cob.userservice.api.service.calendar;

import static de.caritas.cob.userservice.api.helper.BatchLookup.inBatches;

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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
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

  /**
   * Resolve a list against the same live seat rules as call admission. A session can occur in
   * several meetings. A join in one room never admits its guest to another.
   */
  @Transactional(readOnly = true)
  public Set<Long> admittedChatIds(List<Chat> rooms, String viewer) {
    var byId =
        rooms.stream()
            .filter(CalendarRoomAccess::concerns)
            .collect(Collectors.toMap(Chat::getId, Function.identity(), (first, next) -> first));
    // As on a single room lookup, one chat must identify exactly one appointment. Check
    // ambiguity before filtering by time so an old binding cannot accidentally grant access.
    var bindings =
        inBatches(byId.keySet().stream(), groups::findForChatIds)
            .collect(Collectors.groupingBy(CalendarGroupAppointment::getChatId));
    var active =
        bindings.values().stream()
            .filter(rows -> rows.size() == 1)
            .map(List::getFirst)
            .filter(group -> live(group, byId.get(group.getChatId())))
            .toList();
    var joined =
        inBatches(
                active.stream()
                    .filter(group -> !viewer.equals(group.getOwnerId()))
                    .map(CalendarGroupAppointment::getChatId),
                ids -> users.findJoinedChatIds(viewer, ids))
            .collect(Collectors.toSet());
    var byTenant =
        active.stream()
            .filter(
                group -> viewer.equals(group.getOwnerId()) || joined.contains(group.getChatId()))
            .collect(Collectors.groupingBy(CalendarGroupAppointment::getTenantId));
    var visible = new HashSet<Long>();
    byTenant.forEach(
        (tenant, appointments) -> {
          var seatIds = appointments.stream().flatMap(group -> group.getSeats().keySet().stream());
          var roster =
              inBatches(seatIds, ids -> groups.rosterSessions(Set.copyOf(ids), tenant))
                  .collect(Collectors.toMap(Session::getId, Function.identity()));
          for (var group : appointments) {
            var id = group.getChatId();
            var seats =
                group.getSeats().keySet().stream()
                    .map(roster::get)
                    .filter(Objects::nonNull)
                    .toList();
            Set<String> guests = joined.contains(id) ? Set.of(viewer) : Set.of();
            if (admitted(group, byId.get(id), seats, guests).containsKey(viewer)) visible.add(id);
          }
        });
    return visible;
  }

  private boolean live(CalendarGroupAppointment g, Chat chat) {
    var now = clock.instant();
    return chat != null
        && chat.isActive()
        && enabled(g.getTenantId())
        && !now.isBefore(g.getStart())
        && now.isBefore(g.getEnd())
        && Objects.equals(chat.getMatrixRoomId(), g.getMatrixRoomId())
        && chat.getChatOwner() != null
        && g.getOwnerId().equals(chat.getChatOwner().getId());
  }

  Map<String, String> admitted(CalendarGroupAppointment g, Chat chat) {
    if (!live(g, chat)) return Map.of();
    var joined = new HashSet<String>();
    users.findByChat(chat).forEach(row -> joined.add(row.getUser().getUserId()));
    return admitted(g, chat, sessions.findAllById(g.getSeats().keySet()), joined);
  }

  private static Map<String, String> admitted(
      CalendarGroupAppointment g, Chat chat, Iterable<Session> seats, Set<String> joined) {
    var admitted = new HashMap<String, String>();
    for (var session : seats) {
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
