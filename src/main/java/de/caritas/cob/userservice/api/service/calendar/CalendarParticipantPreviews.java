package de.caritas.cob.userservice.api.service.calendar;

import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryType;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarInviteeDTO;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CalendarRoomMembership;
import de.caritas.cob.userservice.api.port.out.CalendarRosterRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Called exclusively on the authorized own-calendar projection, never a colleague's busy view. */
@Component
@RequiredArgsConstructor
class CalendarParticipantPreviews {
  private final CalendarRosterRepository rosters;
  private final ConsultantRepository consultants;
  private final CalendarRoomMembership membership;
  private final UserRepository users;
  private final ConsultantDisplayNameResolver names;
  private final UsernameTranscoder usernames = new UsernameTranscoder();

  void enrich(List<CalendarEntryDTO> entries, String viewer, boolean counsellor) {
    var series = new HashMap<Long, List<CalendarEntryDTO>>();
    var meetings = new ArrayList<CalendarEntryDTO>();
    for (var entry : entries) {
      if (entry.getType() == CalendarEntryType.GROUP) {
        // CalendarEntryReader's stable occurrence ID is chat-{series}-{index}.
        long id = Long.parseLong(entry.getId().split("-")[1]);
        series.computeIfAbsent(id, ignored -> new ArrayList<>()).add(entry);
      } else if (counsellor
          && entry.getInvitees() != null
          && (Boolean.TRUE.equals(entry.getGroupAppointment()) || entry.getInvitees().size() > 1)) {
        meetings.add(entry);
      }
    }
    if (series.isEmpty() && meetings.isEmpty()) return;
    var privateIds =
        meetings.stream()
            .filter(m -> Boolean.TRUE.equals(m.getGroupAppointment()))
            .map(m -> UUID.fromString(m.getId()))
            .collect(Collectors.toSet());
    var seats = new HashMap<UUID, Map<String, String>>();
    if (!privateIds.isEmpty())
      rosters
          .privateSeats(privateIds, viewer)
          .forEach(
              seat ->
                  seats
                      .computeIfAbsent(seat.getAppointment(), unused -> new HashMap<>())
                      .put(seat.getSessionId().toString(), seat.getAccount()));
    if (!series.isEmpty()) occurrences(series, viewer, counsellor);
    if (meetings.isEmpty()) return;
    TenantContext.supplyAcrossTenants(
        () -> {
          var ids = new HashSet<String>();
          meetings.forEach(
              m -> {
                ids.add(organizer(m));
                if (!Boolean.TRUE.equals(m.getGroupAppointment()))
                  m.getInvitees().forEach(person -> ids.add(person.getId()));
              });
          var people = new HashMap<String, Consultant>();
          if (!ids.isEmpty())
            consultants.findByIdInAndDeleteDateIsNull(ids).forEach(c -> people.put(c.getId(), c));
          for (var meeting : meetings) {
            var preview = new Preview();
            var owner = organizer(meeting);
            preview.add(staffLabel(owner, people.get(owner), true));
            for (var person : meeting.getInvitees()) {
              if ("DECLINED".equals(person.getStatus())) continue;
              if (Boolean.TRUE.equals(meeting.getGroupAppointment())) {
                var account =
                    seats
                        .getOrDefault(UUID.fromString(meeting.getId()), Map.of())
                        .get(person.getId());
                if (account != null && person.getDisplayName() != null)
                  preview.add(
                      new CalendarInviteeDTO()
                          .id(account)
                          .displayName(person.getDisplayName())
                          .avatarId(person.getAvatarId()));
              } else {
                preview.add(staffLabel(person.getId(), people.get(person.getId()), true));
              }
            }
            preview.apply(meeting);
          }
          return null;
        });
  }

  private CalendarInviteeDTO staffLabel(String id, Consultant person, boolean counsellor) {
    var dto = new CalendarInviteeDTO().id(id);
    if (person == null) return dto;
    return dto.displayName(
            counsellor
                ? names.resolveColleagueDisplayName(person)
                : names.resolveClientDisplayName(person))
        .avatarId(person.getAvatarId())
        .avatarKind(person.getAvatarKind() == null ? null : person.getAvatarKind().name());
  }

  private static String organizer(CalendarEntryDTO entry) {
    return Boolean.TRUE.equals(entry.getInvited()) ? entry.getColleagueId() : entry.getOwnerId();
  }

  private void occurrences(
      Map<Long, List<CalendarEntryDTO>> entries, String viewer, boolean counsellor) {
    var viewerMatrix =
        counsellor
            ? consultants.findByIdAndDeleteDateIsNull(viewer).map(Consultant::getMatrixUserId)
            : users.findByUserIdAndDeleteDateIsNull(viewer).map(User::getMatrixUserId);
    if (viewerMatrix.filter(id -> !id.isBlank()).isEmpty()) return;
    var series =
        counsellor
            ? TenantContext.supplyAcrossTenants(
                () -> rosters.forConsultant(entries.keySet(), viewer))
            : rosters.assignedToAsker(entries.keySet(), viewer);
    var rooms =
        series.stream()
            .map(CalendarRosterRepository.JoinedSeries::getRoom)
            .collect(Collectors.toSet());
    if (rooms.isEmpty()) return;
    var members = membership.joinedMembers(viewerMatrix.get(), rooms);
    var scopes =
        series.stream()
            .filter(s -> members.getOrDefault(s.getRoom(), Set.of()).contains(viewerMatrix.get()))
            .collect(Collectors.groupingBy(CalendarRosterRepository.JoinedSeries::getMembersOnly));
    scopes.forEach(
        (membersOnly, items) -> {
          var matrixIds =
              items.stream()
                  .flatMap(s -> members.get(s.getRoom()).stream())
                  .collect(Collectors.toSet());
          var accounts =
              membersOnly
                  ? TenantContext.supplyAcrossTenants(() -> accounts(matrixIds, counsellor))
                  : accounts(matrixIds, counsellor);
          for (var item : items) {
            var roster =
                members.get(item.getRoom()).stream()
                    .map(accounts::get)
                    .filter(java.util.Objects::nonNull)
                    .sorted(
                        java.util.Comparator.comparing(Person::staff)
                            .reversed()
                            .thenComparing(Person::id))
                    .toList();
            if (roster.stream().noneMatch(p -> p.staff() == counsellor && p.id().equals(viewer)))
              continue;
            var preview = new Preview();
            roster.forEach(person -> preview.add(person.label()));
            entries.get(item.getSeries()).forEach(preview::apply);
          }
        });
  }

  private record Person(String id, boolean staff, CalendarInviteeDTO label) {}

  private Map<String, Person> accounts(Set<String> ids, boolean counsellor) {
    var people = new HashMap<String, Person>();
    var duplicate = new HashSet<String>();
    for (var c : consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(ids)) {
      if (people.put(
              c.getMatrixUserId(),
              new Person(c.getId(), true, staffLabel(c.getId(), c, counsellor)))
          != null) duplicate.add(c.getMatrixUserId());
    }
    for (var u : users.findAllByMatrixUserIdInAndDeleteDateIsNull(ids)) {
      if (u.getUserId().startsWith("group-chat-system")) continue;
      var label =
          counsellor
              ? new CalendarInviteeDTO()
                  .id(u.getUserId())
                  .displayName(usernames.decodeUsername(u.getUsername()))
                  .avatarId(u.getAvatarId())
              : null;
      if (people.put(u.getMatrixUserId(), new Person(u.getUserId(), false, label)) != null)
        duplicate.add(u.getMatrixUserId());
    }
    people.keySet().removeAll(duplicate);
    return people;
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
