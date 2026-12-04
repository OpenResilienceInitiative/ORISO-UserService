package de.caritas.cob.userservice.api.service.calendar;

import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryType;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarInviteeDTO;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment.Answer;
import de.caritas.cob.userservice.api.port.out.CalendarGroupRepository;
import java.time.Instant;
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
    var labels = new HashMap<Long, CalendarGroupRepository.Label>();
    if (owner && !rows.isEmpty()) {
      var ids = new HashSet<Long>();
      rows.forEach(g -> ids.addAll(g.getSeats().keySet()));
      if (!ids.isEmpty()) groups.labels(ids, viewer).forEach(l -> labels.put(l.getId(), l));
    }
    return rows.stream()
        .map(
            g -> {
              var ids = owner ? g.getSeats().keySet().stream().sorted().toList() : null;
              var invitees =
                  owner
                      ? ids.stream()
                          .map(
                              id -> {
                                var dto =
                                    new CalendarInviteeDTO()
                                        .id(id.toString())
                                        .status(g.getSeats().get(id).getAnswer().name());
                                var label = labels.get(id);
                                return label == null
                                        || !g.getSeats()
                                            .get(id)
                                            .getAskerId()
                                            .equals(label.getAsker())
                                    ? dto
                                    : dto.displayName(
                                            new UsernameTranscoder()
                                                .decodeUsername(label.getUsername()))
                                        .avatarId(label.getAvatarId());
                              })
                          .toList()
                      : null;
              var confirmed =
                  owner
                      ? g.getSeats().values().stream()
                          .noneMatch(s -> s.getAnswer() == Answer.PENDING)
                      : g.invitation(viewer).orElseThrow().getAnswer() == Answer.CONFIRMED;
              int count =
                  1
                      + (int)
                          g.getSeats().values().stream()
                              .filter(s -> s.getAnswer() != Answer.DECLINED)
                              .count();
              return new CalendarEntry(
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
                      null, null, confirmed, !owner, null, null, invitees, true, ids, count));
            })
        .toList();
  }
}
