package de.caritas.cob.userservice.api.service.calendar;

import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryType;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarInviteeDTO;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.CalendarRosterRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Called exclusively on the authorized own-calendar projection, never a colleague's busy view. */
@Component
@RequiredArgsConstructor
class CalendarParticipantPreviews {
  private final CalendarRosterRepository rosters;
  private final ConsultantRepository consultants;
  private final UsernameTranscoder usernames = new UsernameTranscoder();

  void enrich(List<CalendarEntryDTO> entries, boolean counsellor) {
    var series = new HashMap<Long, List<CalendarEntryDTO>>();
    var meetings = new ArrayList<CalendarEntryDTO>();
    for (var entry : entries) {
      if (entry.getType() == CalendarEntryType.GROUP) {
        // CalendarEntryReader's stable occurrence ID is chat-{series}-{index}.
        long id = Long.parseLong(entry.getId().split("-")[1]);
        series.computeIfAbsent(id, ignored -> new ArrayList<>()).add(entry);
      } else if (counsellor && entry.getInvitees() != null && entry.getInvitees().size() > 1) {
        meetings.add(entry);
      }
    }
    if (series.isEmpty() && meetings.isEmpty()) return;
    TenantContext.supplyAcrossTenants(
        () -> {
          var staff = staffOf(series.keySet());
          var ids = new HashSet<String>();
          staff.values().forEach(ids::addAll);
          meetings.forEach(m -> ids.add(organizer(m)));
          var people = new HashMap<String, Consultant>();
          if (!ids.isEmpty())
            consultants.findByIdInAndDeleteDateIsNull(ids).forEach(c -> people.put(c.getId(), c));
          for (var meeting : meetings) {
            var preview = new Preview();
            var owner = organizer(meeting);
            preview.add(CalendarColleagueAppointmentReader.person(owner, people.get(owner)));
            for (var person : meeting.getInvitees()) {
              if (!"DECLINED".equals(person.getStatus())) preview.add(person);
            }
            preview.apply(meeting);
          }
          if (!series.isEmpty()) occurrences(series, staff, people, counsellor);
          return null;
        });
  }

  private static String organizer(CalendarEntryDTO entry) {
    return Boolean.TRUE.equals(entry.getInvited()) ? entry.getColleagueId() : entry.getOwnerId();
  }

  private Map<Long, Set<String>> staffOf(Set<Long> ids) {
    var staff = new HashMap<Long, Set<String>>();
    if (!ids.isEmpty()) {
      ids.forEach(id -> staff.put(id, new LinkedHashSet<>()));
      rosters.owners(ids).forEach(row -> staff.get(row.getSeries()).add(row.getId()));
      rosters.staff(ids).forEach(row -> staff.get(row.getSeries()).add(row.getId()));
    }
    return staff;
  }

  private void occurrences(
      Map<Long, List<CalendarEntryDTO>> series,
      Map<Long, Set<String>> staff,
      Map<String, Consultant> people,
      boolean counsellor) {
    var previews = new HashMap<Long, Preview>();
    series
        .keySet()
        .forEach(
            id -> {
              var preview = new Preview();
              for (var account : staff.get(id)) {
                var c = people.get(account);
                if (c == null) continue;
                var label = CalendarColleagueAppointmentReader.person(account, c);
                if (!counsellor) {
                  var name = c.getDisplayName();
                  label.displayName(
                      name == null || name.isBlank()
                          ? usernames.decodeUsername(c.getUsername())
                          : name);
                }
                preview.add(label);
              }
              previews.put(id, preview);
            });
    for (var row : rosters.members(series.keySet())) {
      var preview = previews.get(row.getSeries());
      preview.add(
          counsellor
              ? new CalendarInviteeDTO()
                  .id(row.getId())
                  .displayName(usernames.decodeUsername(row.getUsername()))
                  .avatarId(row.getAvatarId())
              : null);
    }
    series.forEach((id, entries) -> entries.forEach(previews.get(id)::apply));
  }

  private static final class Preview {
    private int count;
    private final List<CalendarInviteeDTO> visible = new ArrayList<>(3);

    void add(CalendarInviteeDTO participant) {
      count++;
      if (participant != null && visible.size() < 3) visible.add(participant);
    }

    void apply(CalendarEntryDTO entry) {
      entry.participantCount(count).participants(List.copyOf(visible));
    }
  }
}
