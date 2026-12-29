package de.caritas.cob.userservice.api.service.notification;

import de.caritas.cob.userservice.api.facade.ChatConverter;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatOccurrenceException;
import de.caritas.cob.userservice.api.model.ChatOccurrenceException.ExceptionType;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupAppointmentMailOutbox.RecipientRole;
import de.caritas.cob.userservice.api.port.out.ChatOccurrenceExceptionRepository;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Connects the existing self-help Series to the durable appointment-mail queue. */
@Service
@RequiredArgsConstructor
public class GroupAppointmentSeriesEventProducer {
  private final GroupAppointmentMailQueue queue;
  private final ChatOccurrenceExceptionRepository exceptions;

  public void recordCreated(Chat series) {
    if (!isSelfHelp(series)) {
      return;
    }
    var byStart = exceptionsByOriginalStart(series);
    int nextActiveIndex = -1;
    LocalDateTime nextActiveStart = null;
    var now = LocalDateTime.now(ZoneOffset.UTC);
    for (int index = 0; index < series.getRepeatCount(); index++) {
      var original = series.occurrenceStart(index);
      var effective = effectiveStart(original, byStart.get(original));
      if (effective != null
          && effective.isAfter(now)
          && (nextActiveStart == null || effective.isBefore(nextActiveStart))) {
        nextActiveIndex = index;
        nextActiveStart = effective;
      }
    }
    for (int index = 0; index < series.getRepeatCount(); index++) {
      var original = series.occurrenceStart(index);
      queue.recordOccurrence(
          series,
          index,
          original,
          effectiveStart(original, byStart.get(original)),
          index == nextActiveIndex);
    }
  }

  /** Snapshot the old schedule before ChatService mutates the managed Series entity. */
  public int seedBeforeEdit(Chat series) {
    if (!isSelfHelp(series)) {
      return 0;
    }
    var byStart = exceptionsByOriginalStart(series);
    for (int index = 0; index < series.getRepeatCount(); index++) {
      var original = series.occurrenceStart(index);
      queue.seedOccurrence(
          series, index, original, effectiveStart(original, byStart.get(original)));
    }
    return series.getRepeatCount();
  }

  public void recordAfterEdit(Chat series, int oldRepeatCount) {
    recordAfterEdit(series, oldRepeatCount, Set.of());
  }

  public void recordAfterEdit(
      Chat series, int oldRepeatCount, Set<GroupAppointmentMailQueue.Member> newlyJoinedMembers) {
    if (!isSelfHelp(series)) {
      return;
    }
    var byStart = exceptionsByOriginalStart(series);
    for (int index = 0; index < series.getRepeatCount(); index++) {
      var original = series.occurrenceStart(index);
      var effective = effectiveStart(original, byStart.get(original));
      if (newlyJoinedMembers.isEmpty()) {
        queue.recordOccurrence(series, index, original, effective, false);
      } else {
        queue.recordOccurrence(series, index, original, effective, false, newlyJoinedMembers);
      }
    }
    for (int index = series.getRepeatCount(); index < oldRepeatCount; index++) {
      if (newlyJoinedMembers.isEmpty()) {
        queue.recordRemovedOccurrence(series, index);
      } else {
        queue.recordRemovedOccurrence(series, index, newlyJoinedMembers);
      }
    }
  }

  /**
   * The owner deleted the circle (ORISO-Frontend#2730): every date still to come is cancelled, and
   * everybody in the circle gets one cancellation mail, for the next date.
   *
   * @return whether there was a date to cancel
   */
  public boolean recordSeriesDeleted(Chat series) {
    if (!isSelfHelp(series)) {
      return false;
    }
    seedBeforeEdit(series);
    var byStart = exceptionsByOriginalStart(series);
    var now = LocalDateTime.now(ZoneOffset.UTC);
    var upcoming = new TreeMap<LocalDateTime, List<Integer>>();
    for (int index = 0; index < series.getRepeatCount(); index++) {
      var original = series.occurrenceStart(index);
      var effective = effectiveStart(original, byStart.get(original));
      if (effective != null && effective.isAfter(now)) {
        upcoming.computeIfAbsent(effective, start -> new ArrayList<>()).add(index);
      }
    }
    var notify = true;
    for (var indexes : upcoming.values()) {
      for (int index : indexes) {
        // Only a cancellation that really went out ends the asking: a date that has started in
        // the meantime sends none, and the next date must not stay silent because of it.
        if (queue.cancelOccurrence(series, index, notify)) {
          notify = false;
        }
      }
    }
    return !upcoming.isEmpty();
  }

  /** Existing Series are baselined silently; only the newly admitted member gets confirmation. */
  public void recordMemberJoined(Chat series, RecipientRole role, String memberId) {
    if (!isSelfHelp(series)) {
      return;
    }
    var byStart = exceptionsByOriginalStart(series);
    for (int index = 0; index < series.getRepeatCount(); index++) {
      var original = series.occurrenceStart(index);
      queue.seedOccurrence(
          series, index, original, effectiveStart(original, byStart.get(original)));
    }
    queue.recordMemberJoined(series, new GroupAppointmentMailQueue.Member(role, memberId));
  }

  private Map<LocalDateTime, ChatOccurrenceException> exceptionsByOriginalStart(Chat series) {
    return exceptions.findBySeries_Id(series.getId()).stream()
        .collect(
            Collectors.toMap(
                ChatOccurrenceException::getOriginalOccurrenceStartUtc, Function.identity()));
  }

  private static LocalDateTime effectiveStart(
      LocalDateTime originalStartUtc, ChatOccurrenceException exception) {
    if (exception == null) {
      return originalStartUtc;
    }
    if (exception.getExceptionType() == ExceptionType.SKIP) {
      return null;
    }
    return exception.getOverrideStartUtc() == null
        ? originalStartUtc
        : exception.getOverrideStartUtc();
  }

  private static boolean isSelfHelp(Chat series) {
    return series != null
        && series.getId() != null
        && ChatConverter.conversationTypeOf(series) == ConversationType.SELF_HELP;
  }
}
