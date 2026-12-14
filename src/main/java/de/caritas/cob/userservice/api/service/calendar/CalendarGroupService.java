package de.caritas.cob.userservice.api.service.calendar;

import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarRoomDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupAppointmentCreateDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment.Answer;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment.Kind;
import de.caritas.cob.userservice.api.port.out.CalendarGroupRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CalendarGroupService {
  private final AuthenticatedUser caller;
  private final CalendarGroupRepository groups;
  private final CalendarGroupReader reader;
  private final SessionRepository sessions;
  private final ConsultantRepository consultants;
  private final CounsellorFreeTime freeTime;
  private final CalendarGroupRooms rooms;
  private final Clock clock;

  public boolean digital() {
    return rooms.enabled(caller.getTenantId());
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public CalendarEntryDTO create(GroupAppointmentCreateDTO request) {
    lockOwner();
    var g = new CalendarGroupAppointment();
    g.setTenantId(caller.getTenantId());
    g.setOwnerId(caller.getUserId());
    return schedule(g, request);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public CalendarEntryDTO update(UUID id, GroupAppointmentCreateDTO request) {
    lockOwner();
    var g = owned(id);
    upcoming(g);
    return schedule(g, request);
  }

  private void lockOwner() {
    if (!caller.isConsultant() || caller.getTenantId() == null) throw missing();
    consultants.lockConsultant(caller.getUserId());
    consultants.findByIdAndDeleteDateIsNull(caller.getUserId()).orElseThrow(this::missing);
  }

  private CalendarEntryDTO schedule(CalendarGroupAppointment g, GroupAppointmentCreateDTO request) {
    var start = request.getStart().toInstant();
    var end = request.getEnd().toInstant();
    if (!start.isAfter(clock.instant())
        || !end.isAfter(start)
        || end.isAfter(start.plus(Duration.ofDays(1))))
      throw new BadRequestException("Choose a future slot of at most one day.");
    var kind = Kind.valueOf(request.getKind().name());
    var ids = new HashSet<>(request.getSessionIds());
    boolean update = g.getId() != null;
    if (ids.contains(null)
        || ids.size() < (update ? 1 : 2)
        || ids.size() > 100
        || ids.size() != request.getSessionIds().size())
      throw new BadRequestException("Choose distinct sessions.");
    var roster = update ? g.getSeats().keySet() : ids;
    var members = resolve(g, roster);
    // Accept the roster from a cached owner view as well as today's visible participants.
    // Every live participant must stay; no new session can be added by moving an appointment.
    if (update
        && (!roster.containsAll(ids) || members.stream().anyMatch(s -> !ids.contains(s.getId()))))
      throw new BadRequestException("Create a new appointment to change its members.");
    if (kind != Kind.ONSITE) {
      if (!digital()) throw new ForbiddenException("Private digital appointments disabled.");
      var types = members.stream().map(Session::getConsultingTypeId).distinct().toList();
      if (types.size() != 1 || types.getFirst() == null)
        throw new BadRequestException("Digital appointments require one consulting type.");
    }
    // The busy time the slot search counts, not every entry of the own calendar.
    if (!freeTime.isFreeBesides(caller.getUserId(), start, end, g.getId()))
      throw new ConflictException("This time is already booked.");
    if (!start.equals(g.getStart()) || !end.equals(g.getEnd()) || kind != g.getKind()) {
      for (var session : members) {
        var seat =
            g.getSeats()
                .computeIfAbsent(session.getId(), ignored -> new CalendarGroupAppointment.Seat());
        seat.setAskerId(session.getUser().getUserId());
        seat.setAnswer(Answer.PENDING);
      }
    }
    g.setStart(start);
    g.setEnd(end);
    g.setKind(kind);
    g.setTitle(request.getTitle());
    var entry = view(groups.save(g), true);
    return entry.noticeSessionIds(noticeSessionIds(g, entry.getSessionIds().stream()));
  }

  private List<Session> resolve(CalendarGroupAppointment g, Set<Long> ids) {
    boolean update = g.getId() != null;
    var members = new ArrayList<Session>();
    var askers = new HashSet<String>();
    for (var session : sessions.findAllById(ids)) {
      if (!CalendarRoomAccess.eligible(g, session)) {
        // As in eligibleSession: one closed or reassigned conversation keeps the others' seats.
        if (update) continue;
        throw missing();
      }
      if (!askers.add(session.getUser().getUserId()))
        throw new BadRequestException("Choose distinct advice seekers.");
      members.add(session);
    }
    if (update ? members.isEmpty() : members.size() != ids.size() || members.size() < 2)
      throw missing();
    return members;
  }

  /** One person's closed or reassigned conversation never invalidates another person's seat. */
  private Session eligibleSession(CalendarGroupAppointment g, boolean owner) {
    var ids =
        g.getSeats().entrySet().stream()
            .filter(e -> e.getValue().getAnswer() != Answer.DECLINED)
            .filter(e -> owner || caller.getUserId().equals(e.getValue().getAskerId()))
            .map(java.util.Map.Entry::getKey)
            .toList();
    for (var session : sessions.findAllById(ids)) {
      if (CalendarRoomAccess.eligible(g, session)) return session;
    }
    throw missing();
  }

  @Transactional
  public List<Long> cancel(UUID id, boolean includeNoticeRecipients) {
    var g = owned(id);
    upcoming(g);
    var recipients =
        includeNoticeRecipients
            ? noticeSessionIds(
                g,
                groups.rosterSessions(g.getSeats().keySet(), g.getTenantId()).stream()
                    .filter(session -> CalendarRoomAccess.eligible(g, session))
                    .map(Session::getId))
            : List.<Long>of();
    groups.delete(g);
    return recipients;
  }

  private static List<Long> noticeSessionIds(
      CalendarGroupAppointment g, java.util.stream.Stream<Long> eligibleIds) {
    return eligibleIds
        .filter(id -> g.getSeats().get(id).getAnswer() != Answer.DECLINED)
        .sorted()
        .toList();
  }

  @Transactional
  public CalendarEntryDTO accept(UUID id) {
    return view(answer(id, Answer.CONFIRMED), false);
  }

  @Transactional
  public void decline(UUID id) {
    answer(id, Answer.DECLINED);
  }

  private CalendarGroupAppointment answer(UUID id, Answer answer) {
    var g = locked(id);
    if (caller.isConsultant()) throw missing();
    var seat = g.invitation(caller.getUserId()).orElseThrow(this::missing);
    if (seat.getAnswer() != Answer.PENDING || !g.getEnd().isAfter(clock.instant()))
      throw new ConflictException("Invitation is no longer pending.");
    eligibleSession(g, false);
    seat.setAnswer(answer);
    return g;
  }

  @Transactional
  public CalendarRoomDTO join(UUID id, boolean consent) {
    var g = locked(id);
    var owner = caller.isConsultant() && caller.getUserId().equals(g.getOwnerId());
    if (!owner
        && (caller.isConsultant()
            || g.invitation(caller.getUserId())
                .filter(s -> s.getAnswer() == Answer.CONFIRMED)
                .isEmpty())) throw missing();
    if (!digital() || !consent || g.getKind() == Kind.ONSITE)
      throw new ForbiddenException(
          "Sharing a Matrix identity requires tenant approval and consent.");
    if (clock.instant().isBefore(g.getStart()) || !clock.instant().isBefore(g.getEnd()))
      throw new ConflictException("Outside appointment time.");
    var session = eligibleSession(g, owner);
    return rooms.join(g, session, owner);
  }

  private CalendarGroupAppointment locked(UUID id) {
    return groups
        .lock(id)
        .filter(g -> g.getTenantId().equals(caller.getTenantId()))
        .orElseThrow(this::missing);
  }

  private CalendarGroupAppointment owned(UUID id) {
    var g = locked(id);
    if (!caller.isConsultant() || !g.getOwnerId().equals(caller.getUserId())) throw missing();
    return g;
  }

  private void upcoming(CalendarGroupAppointment g) {
    if (!g.getStart().isAfter(clock.instant()))
      throw new ConflictException("The appointment already started.");
  }

  private CalendarEntryDTO view(CalendarGroupAppointment g, boolean owner) {
    var id = caller.getUserId();
    return CalendarService.own(reader.project(List.of(g), id, owner).getFirst(), id, false);
  }

  private NotFoundException missing() {
    return new NotFoundException("Appointment not found.");
  }
}
