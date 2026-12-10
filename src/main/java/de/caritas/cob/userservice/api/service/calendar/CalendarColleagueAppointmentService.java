package de.caritas.cob.userservice.api.service.calendar;

import de.caritas.cob.userservice.api.adapters.web.dto.CalendarAutoAcceptDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ColleagueAppointmentCreateDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.InternalSubsetChatDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.facade.InternalSubsetChatFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.CalendarAutoAccept;
import de.caritas.cob.userservice.api.model.CalendarColleagueAppointment;
import de.caritas.cob.userservice.api.model.CalendarColleagueAppointment.Status;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.port.out.CalendarAutoAcceptRepository;
import de.caritas.cob.userservice.api.port.out.CalendarColleagueAppointmentRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Internal appointments with independent answers. A pair shares its existing room. Larger rosters
 * have their own room. Responses affect attendance; removal by the organizer revokes chat
 * membership. Cancelling leaves the conversation history.
 */
@Service
@RequiredArgsConstructor
public class CalendarColleagueAppointmentService {

  static final int MAX_AUTO_ACCEPT = 200;
  private static final String NOT_FOUND = "Appointment not found.";

  private final AuthenticatedUser caller;
  private final CalendarColleagueAppointmentRepository appointments;
  private final CalendarAutoAcceptRepository autoAccept;
  private final CalendarColleagueScope colleagues;
  private final ConsultantRepository consultants;
  private final InternalSubsetChatFacade rooms;
  private final de.caritas.cob.userservice.api.facade.InternalChatInvitationFacade invitations;
  private final de.caritas.cob.userservice.api.service.chat.GroupChatRoleService roles;
  private final de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService cleanup;
  private final de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository participants;
  private final de.caritas.cob.userservice.api.port.out.ChatRepository chats;
  private final Clock clock;

  /** Makes one appointment and opens its chat when everyone is reachable. */
  @Transactional
  public CalendarEntryDTO create(ColleagueAppointmentCreateDTO request) {
    requireConsultant();
    var appointment = new CalendarColleagueAppointment();
    appointment.setOrganizerId(caller.getUserId());
    appointment.setCreatedAt(Instant.now(clock));
    return schedule(appointment, request);
  }

  @Transactional
  public CalendarEntryDTO update(UUID id, ColleagueAppointmentCreateDTO request) {
    requireConsultant();
    var appointment = ofCaller(id);
    if (!appointment.getOrganizerId().equals(caller.getUserId()))
      throw new NotFoundException(NOT_FOUND);
    if (!appointment.getStartTime().isAfter(Instant.now(clock))
        || appointment.getStatus() == Status.CANCELLED
        || appointment.getStatus() == Status.DECLINED)
      throw new ConflictException("Only an upcoming appointment can be changed.");
    return schedule(appointment, request);
  }

  private CalendarEntryDTO schedule(
      CalendarColleagueAppointment appointment, ColleagueAppointmentCreateDTO request) {
    requireConsultant();
    var me = caller.getUserId();
    if (request.getStart() == null || request.getEnd() == null || request.getKind() == null) {
      throw new BadRequestException("An appointment names a start, an end and a kind.");
    }
    var start = request.getStart().toInstant();
    var end = request.getEnd().toInstant();
    if (!end.isAfter(start)) {
      throw new BadRequestException("The end of an appointment must be after its start.");
    }
    if (!start.isAfter(Instant.now(clock))) {
      throw new BadRequestException("An appointment must start in the future.");
    }
    var ids = new LinkedHashSet<String>();
    if (request.getColleagueIds() != null) ids.addAll(request.getColleagueIds());
    if (request.getColleagueId() != null) ids.add(request.getColleagueId());
    if (ids.isEmpty() || ids.size() > 100 || ids.contains(null) || ids.contains(me))
      throw new BadRequestException("Choose between one and 100 other counsellors.");
    var people =
        new java.util.LinkedHashMap<String, de.caritas.cob.userservice.api.model.Consultant>();
    for (var id : ids) {
      var colleague =
          colleagues
              .find(me, id)
              .orElseThrow(
                  () ->
                      request.getColleagueId() != null
                          ? new NotFoundException("Colleague not found.")
                          : new ForbiddenException("Outside calendar reach."));
      people.put(id, colleague.consultant());
    }
    var creator =
        consultants
            .findByIdAndDeleteDateIsNull(me)
            .orElseThrow(() -> new ForbiddenException("Inactive counsellor."));
    var kind = SessionAppointment.Kind.valueOf(request.getKind().name());
    boolean withChat =
        rooms.reachableColleagues(creator, List.copyOf(people.values())).containsAll(ids);
    if (!withChat && kind != SessionAppointment.Kind.ONSITE)
      throw new ForbiddenException("Without internal chat only on-site appointments are possible.");
    var previous =
        appointment.getId() == null
            ? java.util.Map.<String, Status>of()
            : java.util.Map.copyOf(appointment.answers());
    boolean moved =
        !start.equals(appointment.getStartTime())
            || !end.equals(appointment.getEndTime())
            || kind != appointment.getKind();
    var answers = new java.util.LinkedHashMap<String, Status>();
    for (var id : ids) {
      var answer = moved ? null : previous.get(id);
      if (answer == null)
        answer =
            Boolean.TRUE.equals(
                    TenantContext.supplyAcrossTenants(
                        () -> autoAccept.existsByConsultantIdAndColleagueId(id, me)))
                ? Status.CONFIRMED
                : Status.PENDING;
      answers.put(id, answer);
    }
    synchronizeRoom(appointment, creator, previous.keySet(), people, withChat);
    appointment.setInviteeId(ids.getFirst());
    appointment.setStartTime(start);
    appointment.setEndTime(end);
    appointment.setKind(kind);
    appointment.getAttendees().clear();
    appointment.getAttendees().putAll(answers);
    appointment.summarize();
    people.put(me, creator);
    return CalendarService.own(
        CalendarColleagueAppointmentReader.entryOf(appointments.save(appointment), me, people),
        me,
        false);
  }

  private void synchronizeRoom(
      CalendarColleagueAppointment appointment,
      de.caritas.cob.userservice.api.model.Consultant creator,
      java.util.Set<String> previous,
      java.util.Map<String, de.caritas.cob.userservice.api.model.Consultant> people,
      boolean withChat) {
    var ids = people.keySet();
    var chatId = appointment.getChatId();
    // A team appointment keeps its team room, also when it shrinks to one colleague: that
    // colleague stays a member and only the removed members leave.
    boolean teamRoom =
        chatId != null
            && (previous.size() > 1
                || chats
                    .findById(chatId)
                    .map(de.caritas.cob.userservice.api.model.Chat::isAppointmentRoom)
                    .orElse(false));
    boolean team = withChat && (ids.size() > 1 || teamRoom);
    if (teamRoom) {
      cleanup.lockOwner(creator);
      var owner =
          new de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService.GroupOwner(
              chatId, creator.getId(), creator.getTenantId());
      for (var id : previous) {
        if ((!team || !ids.contains(id)) && isMember(chatId, id)) {
          var marker = cleanup.recordRemoval(owner, id, appointment.getMatrixRoomId());
          roles.removeParticipant(chatId, creator.getId(), id);
          cleanup.clear(marker);
        }
      }
      if (team) {
        for (var id : ids)
          if (!previous.contains(id)) {
            var marker =
                cleanup.recordJoin(
                    owner, id, appointment.getMatrixRoomId(), people.get(id).getMatrixUserId());
            invitations.inviteForAppointment(creator, chatId, id);
            cleanup.clear(marker);
          }
        return;
      }
    }
    if (withChat) {
      var dto = new InternalSubsetChatDTO().consultantIds(List.copyOf(ids));
      var room = team ? rooms.openAppointment(dto, creator) : rooms.open(dto, creator);
      appointment.setChatId(room.chatId());
      appointment.setMatrixRoomId(room.matrixRoomId());
    } else {
      appointment.setChatId(null);
      appointment.setMatrixRoomId(null);
    }
  }

  /**
   * Whether {@code consultantId} still takes part in the room with an active Matrix identity. One
   * whose account is gone, or who left the room another way, has nothing left to remove.
   */
  private boolean isMember(Long chatId, String consultantId) {
    return participants.findBySeriesIdAndConsultantId(chatId, consultantId).isPresent()
        && TenantContext.supplyAcrossTenants(
                () -> consultants.findByIdAndDeleteDateIsNull(consultantId))
            .map(de.caritas.cob.userservice.api.model.Consultant::getMatrixUserId)
            .filter(matrixId -> !matrixId.isBlank())
            .isPresent();
  }

  /** The invited counsellor fixes the appointment. */
  @Transactional
  public CalendarEntryDTO accept(UUID appointmentId) {
    var appointment = invitationOfCaller(appointmentId);
    appointment.getAttendees().put(caller.getUserId(), Status.CONFIRMED);
    appointment.summarize();
    appointments.save(appointment);
    var viewer = caller.getUserId();
    return CalendarService.own(
        new CalendarColleagueAppointmentReader(appointments, consultants)
            .project(List.of(appointment), viewer)
            .getFirst(),
        viewer,
        false);
  }

  /** Declining a team appointment does not decline for anyone else. */
  @Transactional
  public void decline(UUID appointmentId) {
    var appointment = invitationOfCaller(appointmentId);
    appointment.getAttendees().put(caller.getUserId(), Status.DECLINED);
    appointment.summarize();
    appointments.save(appointment);
  }

  /** Only the organizer may cancel for a team. A pair keeps its two-sided cancellation. */
  @Transactional
  public void cancel(UUID appointmentId) {
    requireConsultant();
    var appointment = ofCaller(appointmentId);
    if (appointment.getStatus() == Status.CANCELLED || appointment.getStatus() == Status.DECLINED) {
      return;
    }
    if (appointment.answers().size() > 1
        && !caller.getUserId().equals(appointment.getOrganizerId()))
      throw new NotFoundException(NOT_FOUND);
    appointment.setStatus(Status.CANCELLED);
    appointments.save(appointment);
  }

  /** The colleagues whose appointments the caller accepts automatically, by id. */
  @Transactional(readOnly = true)
  public CalendarAutoAcceptDTO autoAccept() {
    requireConsultant();
    return new CalendarAutoAcceptDTO()
        .colleagueIds(
            autoAccept.findByConsultantId(caller.getUserId()).stream()
                .map(CalendarAutoAccept::getColleagueId)
                .sorted()
                .toList());
  }

  /** Replaces the list; every colleague must be inside the caller's calendar reach. */
  @Transactional
  public CalendarAutoAcceptDTO replaceAutoAccept(CalendarAutoAcceptDTO request) {
    requireConsultant();
    var me = caller.getUserId();
    var ids = new LinkedHashSet<>(Objects.requireNonNullElse(request.getColleagueIds(), List.of()));
    if (ids.size() > MAX_AUTO_ACCEPT) {
      throw new BadRequestException("At most " + MAX_AUTO_ACCEPT + " colleagues.");
    }
    for (var id : ids) {
      if (id == null || colleagues.find(me, id).isEmpty()) {
        throw new BadRequestException("Every colleague must be inside the calendar reach.");
      }
    }
    autoAccept.deleteByConsultantId(me);
    autoAccept.saveAll(
        ids.stream()
            .map(
                id -> {
                  var row = new CalendarAutoAccept();
                  row.setConsultantId(me);
                  row.setColleagueId(id);
                  return row;
                })
            .toList());
    return autoAccept();
  }

  private CalendarColleagueAppointment invitationOfCaller(UUID appointmentId) {
    requireConsultant();
    var appointment = ofCaller(appointmentId);
    if (!appointment.answers().containsKey(caller.getUserId())) {
      throw new NotFoundException(NOT_FOUND);
    }
    if (appointment.getStatus() == Status.CANCELLED
        || appointment.statusFor(caller.getUserId()) != Status.PENDING) {
      throw new ConflictException("The appointment no longer waits for an answer.");
    }
    return appointment;
  }

  /** An appointment of the caller; another's answers like one that does not exist. */
  private CalendarColleagueAppointment ofCaller(UUID appointmentId) {
    return TenantContext.supplyAcrossTenants(() -> appointments.findByIdForUpdate(appointmentId))
        .filter(appointment -> appointment.involves(caller.getUserId()))
        .orElseThrow(() -> new NotFoundException(NOT_FOUND));
  }

  private void requireConsultant() {
    if (!caller.isConsultant()) {
      throw new ForbiddenException("Only a counsellor makes appointments with colleagues.");
    }
  }
}
