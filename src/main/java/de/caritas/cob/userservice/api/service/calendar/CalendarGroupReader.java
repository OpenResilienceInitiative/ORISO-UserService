package de.caritas.cob.userservice.api.service.calendar;

import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryType;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarInviteeDTO;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment.Answer;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.CalendarGroupRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class CalendarGroupReader {
  private final CalendarGroupRepository groups;

  List<CalendarEntry> entries(String viewer, Instant from, Instant to, boolean owner) {
    Long tenant = de.caritas.cob.userservice.api.tenant.TenantContext.getCurrentTenant();
    if (tenant == null) return List.of();
    var rows =
        owner ? groups.owned(viewer, from, to, tenant) : groups.invited(viewer, from, to, tenant);
    // The technical context serves busy time and slot searches across tenants.
    if (tenant == 0L)
      return rows.stream()
          .map(
              g ->
                  new CalendarEntry(
                      g.getId().toString(),
                      CalendarEntryType.APPOINTMENT,
                      g.getStart(),
                      g.getEnd(),
                      g.getKind(),
                      null,
                      null,
                      null))
          .toList();
    return project(rows, viewer, owner);
  }

  List<CalendarEntry> project(List<CalendarGroupAppointment> rows, String viewer, boolean owner) {
    if (rows.isEmpty()) return List.of();
    var allIds = new HashSet<Long>();
    rows.forEach(g -> allIds.addAll(g.getSeats().keySet()));
    var sessions = new HashMap<Long, Session>();
    if (!allIds.isEmpty())
      groups
          .rosterSessions(allIds, rows.getFirst().getTenantId())
          .forEach(s -> sessions.put(s.getId(), s));

    var entries = new ArrayList<CalendarEntry>();
    for (var g : rows) {
      var ids =
          g.getSeats().keySet().stream()
              .filter(
                  id ->
                      sessions.containsKey(id) && CalendarRoomAccess.eligible(g, sessions.get(id)))
              .sorted()
              .toList();
      var viewerSeat =
          ids.stream()
              .map(g.getSeats()::get)
              .filter(s -> s.getAskerId().equals(viewer) && s.getAnswer() != Answer.DECLINED)
              .findFirst();
      if (!owner && viewerSeat.isEmpty()) continue;
      var invitees =
          owner
              ? ids.stream()
                  .map(
                      id -> {
                        var user = sessions.get(id).getUser();
                        return new CalendarInviteeDTO()
                            .id(id.toString())
                            .status(g.getSeats().get(id).getAnswer().name())
                            .displayName(
                                new UsernameTranscoder().decodeUsername(user.getUsername()))
                            .avatarId(user.getAvatarId());
                      })
                  .toList()
              : null;
      var confirmed =
          owner
              ? ids.stream().noneMatch(id -> g.getSeats().get(id).getAnswer() == Answer.PENDING)
              : viewerSeat.orElseThrow().getAnswer() == Answer.CONFIRMED;
      var count =
          1
              + (int)
                  ids.stream()
                      .filter(id -> g.getSeats().get(id).getAnswer() != Answer.DECLINED)
                      .count();
      entries.add(
          new CalendarEntry(
              g.getId().toString(),
              CalendarEntryType.APPOINTMENT,
              g.getStart(),
              g.getEnd(),
              g.getKind(),
              owner ? g.getTitle() : null,
              null,
              null,
              false,
              new CalendarEntry.Meeting(
                  null,
                  null,
                  confirmed,
                  !owner,
                  null,
                  null,
                  invitees,
                  true,
                  owner ? ids : null,
                  count)));
    }
    return entries;
  }
}
