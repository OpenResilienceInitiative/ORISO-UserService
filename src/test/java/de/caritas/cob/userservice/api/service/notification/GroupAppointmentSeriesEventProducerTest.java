package de.caritas.cob.userservice.api.service.notification;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Chat.ChatInterval;
import de.caritas.cob.userservice.api.model.ChatOccurrenceException;
import de.caritas.cob.userservice.api.model.ChatOccurrenceException.ExceptionType;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.port.out.ChatOccurrenceExceptionRepository;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class GroupAppointmentSeriesEventProducerTest {
  @Mock GroupAppointmentMailQueue queue;
  @Mock ChatOccurrenceExceptionRepository exceptions;
  @InjectMocks GroupAppointmentSeriesEventProducer producer;

  @Test
  void extendingAnExistingSeriesDoesNotConfirmEveryNewDate() {
    var firstUtc = LocalDateTime.now(java.time.ZoneOffset.UTC).plusDays(5);
    var series =
        Chat.builder()
            .id(42L)
            .topic("Self-help circle")
            .initialStartDate(firstUtc)
            .startDate(firstUtc)
            .timezone("Europe/Berlin")
            .repeatCount(4)
            .chatInterval(ChatInterval.DAILY)
            .conversationType(ConversationType.SELF_HELP)
            .build();
    when(exceptions.findBySeries_Id(42L)).thenReturn(List.of());

    producer.recordAfterEdit(series, 1);

    for (int index = 0; index < 4; index++) {
      var start = series.occurrenceStart(index);
      verify(queue).recordOccurrence(series, index, start, start, false);
    }
  }

  @Test
  void recordsTheLocalMorningTimeAcrossTheBerlinDstBoundary() {
    var firstUtc = LocalDateTime.parse("2027-03-27T08:00:00");
    var secondUtc = LocalDateTime.parse("2027-03-28T07:00:00");
    var series =
        Chat.builder()
            .id(42L)
            .topic("hidden from mail")
            .initialStartDate(firstUtc)
            .startDate(firstUtc)
            .timezone("Europe/Berlin")
            .repeatCount(2)
            .chatInterval(ChatInterval.DAILY)
            .conversationType(ConversationType.SELF_HELP)
            .build();
    when(exceptions.findBySeries_Id(42L)).thenReturn(List.of());

    producer.recordCreated(series);

    verify(queue).recordOccurrence(series, 0, firstUtc, firstUtc, true);
    verify(queue).recordOccurrence(series, 1, secondUtc, secondUtc, false);
  }

  @Test
  void aLegacyRepeatingGroupStillProducesItsAppointmentDates() {
    var firstUtc = LocalDateTime.parse("2027-03-27T08:00:00");
    var series =
        Chat.builder()
            .id(42L)
            .topic("Legacy circle")
            .initialStartDate(firstUtc)
            .startDate(firstUtc)
            .timezone("Europe/Berlin")
            .repeatCount(2)
            .chatInterval(ChatInterval.DAILY)
            .build();
    when(exceptions.findBySeries_Id(42L)).thenReturn(List.of());

    producer.recordCreated(series);

    verify(queue).recordOccurrence(series, 0, firstUtc, firstUtc, true);
    verify(queue)
        .recordOccurrence(
            series,
            1,
            LocalDateTime.parse("2027-03-28T07:00:00"),
            LocalDateTime.parse("2027-03-28T07:00:00"),
            false);
  }

  @Test
  void aSkippedFirstDateMakesTheNextLiveDateTheOnlyImmediateConfirmation() {
    var firstUtc = LocalDateTime.parse("2027-03-27T08:00:00");
    var secondUtc = LocalDateTime.parse("2027-03-28T07:00:00");
    var series =
        Chat.builder()
            .id(42L)
            .topic("hidden from mail")
            .initialStartDate(firstUtc)
            .startDate(firstUtc)
            .timezone("Europe/Berlin")
            .repeatCount(2)
            .chatInterval(ChatInterval.DAILY)
            .conversationType(ConversationType.SELF_HELP)
            .build();
    when(exceptions.findBySeries_Id(42L))
        .thenReturn(List.of(ChatOccurrenceException.skip(series, firstUtc)));

    producer.recordCreated(series);

    verify(queue).recordOccurrence(series, 0, firstUtc, null, false);
    verify(queue).recordOccurrence(series, 1, secondUtc, secondUtc, true);
  }

  @Test
  void aMovedFirstDateConfirmsTheEarlierEffectiveSecondDate() {
    var firstUtc = LocalDateTime.now(java.time.ZoneOffset.UTC).plusDays(5);
    var movedFirstUtc = firstUtc.plusDays(2);
    var series =
        Chat.builder()
            .id(42L)
            .topic("hidden from mail")
            .initialStartDate(firstUtc)
            .startDate(firstUtc)
            .timezone("Europe/Berlin")
            .repeatCount(2)
            .chatInterval(ChatInterval.DAILY)
            .conversationType(ConversationType.SELF_HELP)
            .build();
    // Not firstUtc.plusDays(1): a daily series keeps its local wall-clock time, so in the
    // week of a Berlin clock change one day later is 23 or 25 UTC hours, not 24. Asking the
    // series is what the producer does, and it stops this test going red for one week every
    // spring and autumn — the fixed-date cases above pin that arithmetic itself.
    var secondUtc = series.occurrenceStart(1);
    when(exceptions.findBySeries_Id(42L))
        .thenReturn(
            List.of(
                ChatOccurrenceException.builder()
                    .series(series)
                    .originalOccurrenceStartUtc(firstUtc)
                    .exceptionType(ExceptionType.OVERRIDE)
                    .overrideStartUtc(movedFirstUtc)
                    .build()));

    producer.recordCreated(series);

    verify(queue).recordOccurrence(series, 0, firstUtc, movedFirstUtc, false);
    verify(queue).recordOccurrence(series, 1, secondUtc, secondUtc, true);
  }

  /** ORISO-Frontend#2730: one mail for the whole circle, not one per date. */
  @Test
  void deletingACircleCancelsEveryComingDateAndTellsTheMembersOnce() {
    var series = daily(LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(1).plusHours(3), 3);
    when(exceptions.findBySeries_Id(42L)).thenReturn(List.of());
    when(queue.cancelOccurrence(series, 1, true)).thenReturn(true);

    org.assertj.core.api.Assertions.assertThat(producer.recordSeriesDeleted(series)).isTrue();

    verify(queue, org.mockito.Mockito.never())
        .cancelOccurrence(
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.eq(0),
            org.mockito.ArgumentMatchers.anyBoolean());
    verify(queue).cancelOccurrence(series, 1, true);
    verify(queue).cancelOccurrence(series, 2, false);
  }

  /** #2019: a first date that sends no mail must not silence the dates after it. */
  @Test
  void deletingACircleAsksAgainUntilOneCancellationWentOut() {
    var series = daily(LocalDateTime.now(java.time.ZoneOffset.UTC).plusHours(3), 3);
    when(exceptions.findBySeries_Id(42L)).thenReturn(List.of());
    when(queue.cancelOccurrence(series, 0, true)).thenReturn(false);
    when(queue.cancelOccurrence(series, 1, true)).thenReturn(true);

    producer.recordSeriesDeleted(series);

    verify(queue).cancelOccurrence(series, 0, true);
    verify(queue).cancelOccurrence(series, 1, true);
    verify(queue).cancelOccurrence(series, 2, false);
  }

  @Test
  void deletingACircleDoesNotAnnounceADateThatWasAlreadyCancelled() {
    var first = LocalDateTime.now(java.time.ZoneOffset.UTC).plusDays(2);
    var series = daily(first, 2);
    when(exceptions.findBySeries_Id(42L))
        .thenReturn(List.of(ChatOccurrenceException.skip(series, first)));

    producer.recordSeriesDeleted(series);

    verify(queue).cancelOccurrence(series, 1, true);
    verify(queue, org.mockito.Mockito.times(1))
        .cancelOccurrence(
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.anyInt(),
            org.mockito.ArgumentMatchers.anyBoolean());
  }

  private static Chat daily(LocalDateTime first, int dates) {
    return Chat.builder()
        .id(42L)
        .topic("hidden from mail")
        .initialStartDate(first)
        .startDate(first)
        .timezone("Europe/Berlin")
        .repeatCount(dates)
        .chatInterval(ChatInterval.DAILY)
        .conversationType(ConversationType.SELF_HELP)
        .build();
  }
}
