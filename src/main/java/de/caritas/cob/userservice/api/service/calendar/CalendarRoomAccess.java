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
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.StreamSupport;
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

  /**
   * The agency a private group appointment room is linked to, which decides its call settings
   * (#1951). One appointment may seat advice seekers of several agencies, so the choice must not
   * depend on the order the database returns the roster in. The rule:
   *
   * <ol>
   *   <li>Only seats that still count take part: the session is eligible as for admission, of the
   *       room's consulting type, not declined, and has an agency.
   *   <li>The room keeps its {@code linked} agency while such a seat holds it, accepted or pending,
   *       so the agency does not switch because someone else answered later.
   *   <li>Otherwise accepted seats come before pending ones, then the most recently created session
   *       wins (a missing creation time counts as oldest), then the higher session id.
   * </ol>
   *
   * Empty when no seat counts; the caller then leaves the room's link as it is.
   */
  Optional<Long> hostAgency(CalendarGroupAppointment g, Chat chat, Long linked) {
    return hostAgency(g, chat, linked, sessions.findAllById(g.getSeats().keySet()));
  }

  static Optional<Long> hostAgency(
      CalendarGroupAppointment g, Chat chat, Long linked, Iterable<Session> roster) {
    var counting =
        StreamSupport.stream(roster.spliterator(), false)
            .filter(session -> session.getAgencyId() != null)
            .filter(session -> g.getSeats().containsKey(session.getId()))
            .filter(session -> answer(g, session) != Answer.DECLINED)
            .filter(
                session ->
                    Objects.equals(chat.getConsultingTypeId(), session.getConsultingTypeId()))
            .filter(session -> eligible(g, session))
            .toList();
    if (linked != null && counting.stream().anyMatch(s -> linked.equals(s.getAgencyId())))
      return Optional.of(linked);
    return counting.stream()
        .max(
            Comparator.comparing((Session s) -> answer(g, s) == Answer.CONFIRMED)
                .thenComparing(
                    Session::getCreateDate,
                    Comparator.nullsFirst(Comparator.<LocalDateTime>naturalOrder()))
                .thenComparing(
                    Session::getId, Comparator.nullsFirst(Comparator.<Long>naturalOrder())))
        .map(Session::getAgencyId);
  }

  private static Answer answer(CalendarGroupAppointment g, Session session) {
    return g.getSeats().get(session.getId()).getAnswer();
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
