package de.caritas.cob.userservice.api.service.calendar;

import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryType;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarInviteeDTO;
import de.caritas.cob.userservice.api.model.CalendarColleagueAppointment;
import de.caritas.cob.userservice.api.model.CalendarColleagueAppointment.Status;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.CalendarColleagueAppointmentRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Reads the appointments between two counsellors (ORISO-Frontend#2305) as calendar entries of one
 * of them. It decides nothing about who may see what; {@link CalendarService} does.
 */
@Component
@RequiredArgsConstructor
public class CalendarColleagueAppointmentReader {

  private static final Set<Status> SHOWN = Set.of(Status.PENDING, Status.CONFIRMED);
  private static final Set<Status> FIXED = Set.of(Status.CONFIRMED);

  private final CalendarColleagueAppointmentRepository appointments;
  private final ConsultantRepository consultants;

  /** The appointments of {@code consultantId}; with {@code confirmedOnly} the fixed ones only. */
  List<CalendarEntry> entriesOf(
      String consultantId, Instant from, Instant to, boolean confirmedOnly) {
    // The other counsellor may belong to another Träger where the calendar reach allows it.
    List<CalendarColleagueAppointment> found =
        TenantContext.supplyAcrossTenants(
            () ->
                appointments.findOverlapping(
                    consultantId, confirmedOnly ? FIXED : SHOWN, from, to));
    return project(found, consultantId);
  }

  List<CalendarEntry> project(List<CalendarColleagueAppointment> found, String consultantId) {
    if (found.isEmpty()) return List.of();
    var ids = new java.util.HashSet<String>();
    for (var a : found) {
      ids.add(a.getOrganizerId());
      ids.addAll(a.answers().keySet());
    }
    var people = new HashMap<String, Consultant>();
    TenantContext.supplyAcrossTenants(() -> consultants.findByIdInAndDeleteDateIsNull(ids))
        .forEach(c -> people.put(c.getId(), c));
    return found.stream().map(a -> entryOf(a, consultantId, people)).toList();
  }

  static CalendarInviteeDTO person(String id, Consultant c) {
    var dto = new CalendarInviteeDTO().id(id).displayName("");
    if (c != null)
      dto.displayName(CalendarColleagueScope.nameOf(c))
          .avatarId(c.getAvatarId())
          .avatarKind(c.getAvatarKind() == null ? null : c.getAvatarKind().name());
    return dto;
  }

  static CalendarEntry entryOf(
      CalendarColleagueAppointment appointment,
      String consultantId,
      Map<String, Consultant> people) {
    var other = appointment.otherThan(consultantId);
    var otherName = person(other, people.get(other)).getDisplayName();
    var invitees =
        appointment.answers().entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .map(a -> person(a.getKey(), people.get(a.getKey())).status(a.getValue().name()))
            .toList();
    return new CalendarEntry(
        appointment.getId().toString(),
        CalendarEntryType.APPOINTMENT,
        appointment.getStartTime(),
        appointment.getEndTime(),
        appointment.getKind(),
        otherName,
        null,
        null,
        false,
        new CalendarEntry.Meeting(
            appointment.otherThan(consultantId),
            otherName,
            appointment.statusFor(consultantId) == Status.CONFIRMED,
            !appointment.getOrganizerId().equals(consultantId),
            appointment.getMatrixRoomId(),
            appointment.getChatId(),
            invitees));
  }
}
