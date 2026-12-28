package de.caritas.cob.userservice.api.service.calendar;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AppointmentKind;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarColleagueDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarColleaguesDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryAction;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryConflictDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryStatus;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryType;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.calendar.CalendarColleagueScope.Colleague;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

/**
 * The calendar read model (ADR-032, ORISO-UserService#1000): one's own calendar, the colleagues
 * whose calendar one may look at, and the redacted calendar of one of them.
 *
 * <p>A colleague outside the caller's scope answers like one who does not exist (404), and what is
 * shown of a colleague's calendar is built field by field here: times, type and kind, and the
 * asker's username only where that colleague's Träger shows it. Never the session, a blocker's note
 * or a group's topic.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CalendarService {

  static final Duration MAX_WINDOW = Duration.ofDays(62);
  static final int COLLEAGUE_LIMIT = 200;
  private static final String NOT_FOUND = "Calendar not found.";
  private static final Comparator<CalendarEntry> BY_START =
      Comparator.comparing(CalendarEntry::start).thenComparing(CalendarEntry::id);

  private final AuthenticatedUser caller;
  private final CalendarEntryReader reader;
  private final CalendarColleagueAppointmentReader meetings;
  private final CalendarColleagueScope colleagues;
  private final CalendarChatReach chatReach;
  private final AgencyService agencyService;
  private final CalendarParticipantPreviews previews;
  private final Clock clock;
  private final CalendarConflictService conflicts;

  /** The caller's own calendar: a counsellor's with blockers and busy times, an asker's without. */
  public List<CalendarEntryDTO> ownEntries(OffsetDateTime from, OffsetDateTime to) {
    var window = Window.of(from, to);
    var me = caller.getUserId();
    if (!caller.isConsultant()) {
      var entries = new ArrayList<CalendarEntry>();
      entries.addAll(reader.appointmentsOfAsker(me, window.from(), window.to()));
      entries.addAll(reader.groupOccurrencesOfAsker(me, window.from(), window.to()));
      var asOf = Instant.now(clock);
      var result =
          entries.stream()
              .sorted(BY_START)
              .map(entry -> own(entry, me, false, true, asOf))
              .toList();
      previews.enrich(result, me, false);
      return result;
    }
    var now = Instant.now(clock);
    var entries = new ArrayList<>(entriesOfConsultant(me, window));
    entries.addAll(meetingsOf(me, window, false));
    // Requests waiting for this counsellor: in their own view only, provisionally (#2287).
    // A request whose start has come is expired, also before the sweep declines it.
    reader.requestsOfConsultant(me, window.from(), window.to()).stream()
        .filter(request -> request.start().isAfter(now))
        .forEach(entries::add);
    entries.sort(BY_START);
    var result =
        entries.stream().map(entry -> own(entry, me, isMovable(entry, now), false, now)).toList();
    previews.enrich(result, me, true);
    attachConflicts(result, conflicts.openOf(me));
    return result;
  }

  /**
   * #1000: an open conflict is named on both of its entries, each pointing at the other. Entries
   * outside the window simply do not carry it.
   */
  static void attachConflicts(
      List<CalendarEntryDTO> entries, List<CalendarConflictService.Open> open) {
    for (var conflict : open) {
      var id = conflict.conflict().getId().toString();
      var appointmentId = conflict.conflict().getAppointmentId().toString();
      var blockerId = conflict.conflict().getBlockerId().toString();
      var resolveBy = conflict.deadline().atOffset(ZoneOffset.UTC);
      for (var entry : entries) {
        if (entry.getType() == CalendarEntryType.APPOINTMENT
            && appointmentId.equals(entry.getId())) {
          entry.addConflictsItem(
              new CalendarEntryConflictDTO().id(id).conflictsWith(blockerId).resolveBy(resolveBy));
        } else if (entry.getType() == CalendarEntryType.BLOCKER
            && blockerId.equals(entry.getId())) {
          entry.addConflictsItem(
              new CalendarEntryConflictDTO()
                  .id(id)
                  .conflictsWith(appointmentId)
                  .resolveBy(resolveBy));
        }
      }
    }
  }

  /** The colleagues in the caller's scope, with the setting that selected them. */
  public CalendarColleaguesDTO colleagues(String search) {
    requireConsultant();
    var listing = colleagues.list(caller.getUserId(), search, COLLEAGUE_LIMIT);
    var agencyNames = agencyNamesOf(listing.colleagues());
    // Unknown reach leaves the field out; the app then offers every kind and the server decides.
    var chats =
        chatReach.of(
            caller.getUserId(), listing.colleagues().stream().map(Colleague::consultant).toList());
    return new CalendarColleaguesDTO()
        .visibilityScope(
            CalendarColleaguesDTO.VisibilityScopeEnum.valueOf(
                listing.policy().visibilityScope().name()))
        .showAskerUsernames(listing.policy().showAskerUsernames())
        .colleagues(
            listing.colleagues().stream()
                .map(
                    colleague ->
                        new CalendarColleagueDTO()
                            .id(colleague.consultant().getId())
                            .displayName(colleague.name())
                            .secondaryLabel(secondaryLabelOf(colleague))
                            .agencyName(
                                colleague.agencyId() == null
                                    ? ""
                                    : agencyNames.getOrDefault(colleague.agencyId(), ""))
                            .relation(
                                CalendarColleagueDTO.RelationEnum.valueOf(
                                    colleague.relation().name()))
                            // The avatar the colleague chose, as in their own userData
                            // (ORISO-Frontend#2754); both absent means initials.
                            .avatarKind(
                                colleague.consultant().getAvatarKind() == null
                                    ? null
                                    : colleague.consultant().getAvatarKind().name())
                            .avatarId(colleague.consultant().getAvatarId())
                            .internalChat(
                                chats
                                    .map(ids -> ids.contains(colleague.consultant().getId()))
                                    .orElse(null)))
                .toList());
  }

  /** The redacted calendar of one colleague; 404 unless that colleague is in the caller's scope. */
  public List<CalendarEntryDTO> colleagueEntries(
      String consultantId, OffsetDateTime from, OffsetDateTime to) {
    requireConsultant();
    var window = Window.of(from, to);
    var colleague =
        colleagues
            .find(caller.getUserId(), consultantId)
            .orElseThrow(() -> new NotFoundException(NOT_FOUND));
    // The scope check above is the authorisation; the rows may lie in the colleague's Träger.
    List<CalendarEntry> entries =
        TenantContext.supplyAcrossTenants(
            () -> {
              var all = new ArrayList<>(entriesOfConsultant(consultantId, window));
              all.addAll(meetingsOf(consultantId, window, true));
              all.sort(BY_START);
              return all;
            });
    return entries.stream()
        .map(entry -> redacted(entry, consultantId, colleague.showAskerUsernames()))
        .toList();
  }

  private List<CalendarEntry> entriesOfConsultant(String consultantId, Window window) {
    var entries = new ArrayList<CalendarEntry>();
    entries.addAll(reader.appointmentsOfConsultant(consultantId, window.from(), window.to()));
    entries.addAll(reader.groupOccurrencesOfConsultant(consultantId, window.from(), window.to()));
    entries.addAll(reader.blockersOf(consultantId, window.from(), window.to()));
    entries.addAll(reader.absenceOf(consultantId, window.from(), window.to()));
    entries.sort(BY_START);
    return entries;
  }

  /**
   * Appointments with colleagues: one's own calendar shows the waiting ones too, a colleague's view
   * only those that are fixed.
   */
  private List<CalendarEntry> meetingsOf(
      String consultantId, Window window, boolean confirmedOnly) {
    return meetings.entriesOf(consultantId, window.from(), window.to(), confirmedOnly);
  }

  private static boolean isMovable(CalendarEntry entry, Instant now) {
    if (entry.requested()) {
      return false; // a request is confirmed or declined, not moved
    }
    return switch (entry.type()) {
        // An unopened direct invitation (no conversation yet) moves with its invitation (#2252).
        // An appointment with a colleague is moved by cancelling it and making a new one (#2305).
      case APPOINTMENT ->
          entry.sessionId() != null && entry.meeting() == null && entry.start().isAfter(now);
      case BLOCKER -> true;
      case GROUP, BUSY, ABSENCE -> false;
    };
  }

  /** A counsellor's own entry as of now: the answer to a write the counsellor just made. */
  static CalendarEntryDTO own(CalendarEntry entry, String ownerId, boolean movable) {
    return own(entry, ownerId, movable, false, Instant.now());
  }

  /**
   * @param asker the entry is read by the advice seeker it belongs to, not by a counsellor
   * @param now the moment the allowed actions are decided for
   */
  static CalendarEntryDTO own(
      CalendarEntry entry, String ownerId, boolean movable, boolean asker, Instant now) {
    var dto =
        ownWithoutMeeting(entry, ownerId, movable)
            .status(statusOf(entry))
            .allowedActions(actionsOf(entry, movable, asker, now));
    var meeting = entry.meeting();
    if (meeting != null) {
      if (meeting.group())
        dto.participantCount(meeting.count())
            .groupAppointment(true)
            .sessionIds(meeting.sessionIds());
      dto.colleagueId(meeting.colleagueId())
          .colleagueName(meeting.colleagueName())
          .colleagueStatus(
              meeting.confirmed()
                  ? CalendarEntryDTO.ColleagueStatusEnum.CONFIRMED
                  : CalendarEntryDTO.ColleagueStatusEnum.PENDING)
          .invited(meeting.invited())
          .matrixRoomId(meeting.matrixRoomId())
          .chatId(meeting.chatId())
          .invitees(meeting.invitees());
    }
    return dto;
  }

  private static CalendarEntryDTO ownWithoutMeeting(
      CalendarEntry entry, String ownerId, boolean movable) {
    return new CalendarEntryDTO()
        .participants(null)
        .invitees(null)
        .sessionIds(null)
        .noticeSessionIds(null)
        .conflicts(null)
        .id(entry.id())
        .type(entry.type())
        .start(entry.start().atOffset(ZoneOffset.UTC))
        .end(entry.end().atOffset(ZoneOffset.UTC))
        .ownerId(ownerId)
        .kind(kindOf(entry))
        .title(entry.title())
        .sessionId(entry.sessionId())
        .seriesId(entry.seriesId())
        .allDay(allDayOf(entry))
        .requested(entry.requested() ? Boolean.TRUE : null)
        .movable(movable);
  }

  /** Names every field a colleague gets; whatever is not set here does not leave the service. */
  static CalendarEntryDTO redacted(
      CalendarEntry entry, String ownerId, boolean showAskerUsernames) {
    var appointment = entry.type() == CalendarEntryType.APPOINTMENT;
    return new CalendarEntryDTO()
        .participants(null)
        .invitees(null)
        .sessionIds(null)
        .noticeSessionIds(null)
        .conflicts(null)
        .id(entry.id())
        .type(entry.type() == CalendarEntryType.BUSY ? CalendarEntryType.BLOCKER : entry.type())
        .start(entry.start().atOffset(ZoneOffset.UTC))
        .end(entry.end().atOffset(ZoneOffset.UTC))
        .ownerId(ownerId)
        .kind(appointment ? kindOf(entry) : null)
        // Who meets whom is not shown to third colleagues (ORISO-Frontend#2305).
        .title(appointment && showAskerUsernames && entry.meeting() == null ? entry.title() : null)
        // A colleague's absence (ORISO-Frontend#2303) reads as whole days, without its message.
        .allDay(entry.type() == CalendarEntryType.ABSENCE ? Boolean.TRUE : null)
        // A colleague sees that the time is taken, never whether it still waits for an answer.
        .status(
            entry.type() == CalendarEntryType.APPOINTMENT || entry.type() == CalendarEntryType.GROUP
                ? CalendarEntryStatus.CONFIRMED
                : CalendarEntryStatus.BLOCKED)
        .allowedActions(List.of())
        .movable(false);
  }

  /** Where an entry stands, in one word for every kind of entry (ORISO-UserService#1000). */
  static CalendarEntryStatus statusOf(CalendarEntry entry) {
    return switch (entry.type()) {
      case BLOCKER, BUSY, ABSENCE -> CalendarEntryStatus.BLOCKED;
      case GROUP -> CalendarEntryStatus.CONFIRMED;
      case APPOINTMENT -> {
        if (entry.requested()) {
          yield CalendarEntryStatus.REQUESTED;
        }
        yield entry.meeting() != null && !entry.meeting().confirmed()
            ? CalendarEntryStatus.PENDING
            : CalendarEntryStatus.CONFIRMED;
      }
    };
  }

  /**
   * What the reader may do with an entry right now (ORISO-UserService#1000). It names only what the
   * write endpoints accept from this reader at this moment, and they decide again when the action
   * arrives: a list that is too short hides a button, one that is too long would offer a button
   * that fails.
   */
  static List<CalendarEntryAction> actionsOf(
      CalendarEntry entry, boolean movable, boolean asker, Instant now) {
    var upcoming = entry.end().isAfter(now);
    return switch (entry.type()) {
      case BLOCKER ->
          asker ? List.of() : List.of(CalendarEntryAction.MOVE, CalendarEntryAction.DELETE);
      case GROUP, BUSY, ABSENCE -> List.of();
      case APPOINTMENT -> {
        if (!upcoming) {
          yield List.of();
        }
        var meeting = entry.meeting();
        if (asker) {
          // An advice seeker answers a pending invitation to a private group until it ends
          // (CalendarGroupService.answer), and calls off their own 1:1, never a group's.
          if (meeting != null) {
            yield meeting.group() && meeting.invited() && !meeting.confirmed()
                ? List.of(CalendarEntryAction.ACCEPT, CalendarEntryAction.DECLINE)
                : List.of();
          }
          yield entry.sessionId() != null ? List.of(CalendarEntryAction.CANCEL) : List.of();
        }
        if (entry.requested()) {
          yield List.of(CalendarEntryAction.CONFIRM, CalendarEntryAction.DECLINE);
        }
        if (meeting != null) {
          if (meeting.invited() && !meeting.confirmed()) {
            yield List.of(CalendarEntryAction.ACCEPT, CalendarEntryAction.DECLINE);
          }
          // A private group is called off before it starts only (CalendarGroupService.cancel
          // answers 409 afterwards).
          if (meeting.group() && !entry.start().isAfter(now)) {
            yield List.of();
          }
          // Only the organizer calls off for a team; a pair cancels from either side.
          yield !meeting.invited() || !isTeam(meeting)
              ? List.of(CalendarEntryAction.CANCEL)
              : List.of();
        }
        // An unopened direct invitation has no conversation yet: it moves with its invitation
        // and is cancelled through its own path (UserService#2035).
        if (entry.sessionId() == null) {
          yield List.of(CalendarEntryAction.CANCEL);
        }
        yield movable
            ? List.of(CalendarEntryAction.MOVE, CalendarEntryAction.CANCEL)
            : List.of(CalendarEntryAction.CANCEL);
      }
    };
  }

  private static boolean isTeam(CalendarEntry.Meeting meeting) {
    return meeting.group() || (meeting.invitees() != null && meeting.invitees().size() > 1);
  }

  private static Boolean allDayOf(CalendarEntry entry) {
    return switch (entry.type()) {
      case BLOCKER -> entry.allDay();
      case ABSENCE -> true;
      default -> null;
    };
  }

  /**
   * The username tells colleagues of one name apart (ORISO-UserService#1663). Within the Träger the
   * consultant lists show it already; another Träger's colleague is told apart by their counselling
   * centre, so the username does not leave the Träger.
   */
  // Provisioning stores usernames encoded ("enc.…"); colleagues read the login name.
  private static final UsernameTranscoder USERNAMES = new UsernameTranscoder();

  private static String secondaryLabelOf(Colleague colleague) {
    return colleague.relation() == CalendarColleagueScope.Relation.OTHER_TENANT
        ? null
        : Optional.ofNullable(StringUtils.trimToNull(colleague.consultant().getUsername()))
            .map(USERNAMES::decodeUsername)
            .orElse(null);
  }

  private static AppointmentKind kindOf(CalendarEntry entry) {
    SessionAppointment.Kind kind = entry.kind();
    return kind == null ? null : AppointmentKind.valueOf(kind.name());
  }

  /**
   * One lookup per Träger. A name is decoration: when the AgencyService does not answer, the
   * colleagues are listed without it.
   */
  private Map<Long, String> agencyNamesOf(List<Colleague> listed) {
    var idsByTenant = new HashMap<Long, Set<Long>>();
    for (var colleague : listed) {
      if (colleague.agencyId() != null) {
        idsByTenant
            .computeIfAbsent(colleague.consultant().getTenantId(), tenant -> new TreeSet<>())
            .add(colleague.agencyId());
      }
    }
    var names = new HashMap<Long, String>();
    idsByTenant.forEach(
        (tenantId, ids) -> {
          try {
            List<AgencyDTO> agencies =
                Objects.equals(tenantId, caller.getTenantId())
                    ? agencyService.getAgencies(List.copyOf(ids))
                    : agencyService.getPublicAgenciesForTenant(tenantId, List.copyOf(ids));
            if (agencies != null) {
              agencies.stream()
                  .filter(agency -> agency != null && agency.getId() != null)
                  .forEach(
                      agency -> names.put(agency.getId(), Objects.toString(agency.getName(), "")));
            }
          } catch (RuntimeException failure) {
            log.warn(
                "Agency names for the calendar colleague list could not be read: {}",
                failure.getClass().getSimpleName());
          }
        });
    return names;
  }

  private void requireConsultant() {
    if (!caller.isConsultant()) {
      throw new ForbiddenException("Only a counsellor looks at colleagues' calendars.");
    }
  }

  /** A window of at most {@link #MAX_WINDOW}, start before end. */
  record Window(Instant from, Instant to) {

    static Window of(OffsetDateTime from, OffsetDateTime to) {
      if (from == null || to == null || !from.isBefore(to)) {
        throw new BadRequestException("The calendar window must start before it ends.");
      }
      if (Duration.between(from, to).compareTo(MAX_WINDOW) > 0) {
        throw new BadRequestException("The calendar window must not exceed 62 days.");
      }
      return new Window(from.toInstant(), to.toInstant());
    }
  }
}
