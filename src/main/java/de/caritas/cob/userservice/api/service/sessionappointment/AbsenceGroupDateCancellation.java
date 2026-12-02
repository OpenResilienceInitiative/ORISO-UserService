package de.caritas.cob.userservice.api.service.sessionappointment;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatOccurrenceException.ExceptionType;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.port.out.ChatOccurrenceExceptionRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.service.chat.ChatOccurrence;
import de.caritas.cob.userservice.api.service.chat.ChatOccurrenceCommandService;
import de.caritas.cob.userservice.api.service.chat.ChatOccurrenceProjector;
import de.caritas.cob.userservice.api.service.sessionappointment.AbsenceAppointmentCancellation.Window;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * ORISO-Frontend#2500: a group date inside a counsellor's absence is cancelled for its participants
 * when nobody else can run it, that is when every other owner or co-moderator of the group is away
 * at that time too, or there is none. With another moderator there, the date and the group's
 * members stay as they are. The date is skipped the way a moderator skips it, so participants get
 * the usual cancellation notice and e-mail, and a skipped date is not found again.
 */
@Service
@RequiredArgsConstructor
public class AbsenceGroupDateCancellation {

  /** ponytail: one projection per group; dates past it fall into a later week's sweep. */
  private static final int PROJECTION_LIMIT = 100;

  private static final Set<ParticipantRole> MODERATORS =
      EnumSet.of(ParticipantRole.OWNER, ParticipantRole.CO_MODERATOR);

  private final @NonNull GroupChatParticipantRepository participants;
  private final @NonNull ChatRepository chats;
  private final @NonNull ChatOccurrenceExceptionRepository exceptions;
  private final @NonNull ChatOccurrenceCommandService occurrences;
  private final @NonNull ConsultantRepository consultants;
  private final ChatOccurrenceProjector projector = new ChatOccurrenceProjector();

  /** One date of a group the counsellor moderates. */
  record GroupDate(Long seriesId, LocalDateTime originalStart, Instant start) {}

  /** The dates of the groups the counsellor moderates that start inside the window. Reads only. */
  List<GroupDate> datesOf(Consultant consultant, Window window) {
    var dates = new ArrayList<GroupDate>();
    for (var membership : participants.findByConsultantId(consultant.getId())) {
      if (membership.getSeriesId() == null || !MODERATORS.contains(membership.getRole())) {
        continue;
      }
      Chat series = chats.findById(membership.getSeriesId()).orElse(null);
      if (series == null || !series.hasDates()) {
        continue;
      }
      for (ChatOccurrence date : datesIn(series, window)) {
        dates.add(
            new GroupDate(
                series.getId(), date.originalStart(), date.start().toInstant(ZoneOffset.UTC)));
      }
    }
    return dates;
  }

  /**
   * Cancels one date unless another moderator can run it. Runs in the caller's transaction, which
   * the roster lock needs: a concurrent run waits and then finds the date skipped.
   */
  boolean cancelIfNobodyElse(GroupDate date, Consultant consultant, Instant now) {
    boolean covered =
        participants.findBySeriesIdForUpdate(date.seriesId()).stream()
            .filter(member -> MODERATORS.contains(member.getRole()))
            .map(GroupChatParticipant::getConsultantId)
            .filter(id -> !id.equals(consultant.getId()))
            .map(this::moderator)
            .flatMap(Optional::stream)
            .anyMatch(other -> !awayAt(other, date.start(), now));
    boolean alreadySkipped =
        exceptions
            .findBySeries_IdAndOriginalOccurrenceStartUtc(date.seriesId(), date.originalStart())
            .filter(exception -> exception.getExceptionType() == ExceptionType.SKIP)
            .isPresent();
    if (covered || alreadySkipped) {
      return false;
    }
    occurrences.skip(date.seriesId(), consultant.getId(), date.originalStart());
    return true;
  }

  /** A moderator of another Träger still counts, so this read crosses Träger. */
  private Optional<Consultant> moderator(String consultantId) {
    return TenantContext.supplyAcrossTenants(
        () -> consultants.findByIdAndDeleteDateIsNull(consultantId));
  }

  private List<ChatOccurrence> datesIn(Chat series, Window window) {
    return projector.project(
        series,
        exceptions.findBySeries_Id(series.getId()),
        utc(window.from()),
        utc(window.to()),
        PROJECTION_LIMIT);
  }

  private static boolean awayAt(Consultant moderator, Instant start, Instant now) {
    return AbsenceAppointmentCancellation.window(moderator, now)
        .filter(away -> !start.isBefore(away.from()) && start.isBefore(away.to()))
        .isPresent();
  }

  private static LocalDateTime utc(Instant instant) {
    return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
  }
}
