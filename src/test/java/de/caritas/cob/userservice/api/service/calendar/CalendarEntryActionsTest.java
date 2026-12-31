package de.caritas.cob.userservice.api.service.calendar;

import static de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryAction.ACCEPT;
import static de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryAction.CANCEL;
import static de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryAction.CONFIRM;
import static de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryAction.DECLINE;
import static de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryAction.DELETE;
import static de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryAction.MOVE;
import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryStatus;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarEntryType;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarInviteeDTO;
import de.caritas.cob.userservice.api.model.SessionAppointment.Kind;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ORISO-UserService#1000: every calendar entry says where it stands and what its reader may do,
 * instead of leaving the app to derive both from `movable`, `requested` and the entry type.
 */
class CalendarEntryActionsTest {

  private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");
  private static final Instant START = NOW.plusSeconds(3600);
  private static final Instant END = NOW.plusSeconds(7200);

  @Test
  void anUpcomingOneToOne_Should_BeConfirmed_And_MovableAndCancellableByItsCounsellor() {
    var entry = appointment(START, END, 7L, false, null);

    assertThat(CalendarService.statusOf(entry)).isEqualTo(CalendarEntryStatus.CONFIRMED);
    assertThat(CalendarService.actionsOf(entry, true, false, NOW)).containsExactly(MOVE, CANCEL);
  }

  @Test
  void aRunningOneToOne_Should_StillBeCancellable_ButNotMovable() {
    var entry = appointment(NOW.minusSeconds(600), END, 7L, false, null);

    assertThat(CalendarService.actionsOf(entry, false, false, NOW)).containsExactly(CANCEL);
  }

  @Test
  void anEndedAppointment_Should_OfferNothing_ToAnybody() {
    var entry = appointment(NOW.minusSeconds(7200), NOW.minusSeconds(3600), 7L, false, null);

    assertThat(CalendarService.actionsOf(entry, false, false, NOW)).isEmpty();
    assertThat(CalendarService.actionsOf(entry, false, true, NOW)).isEmpty();
  }

  @Test
  void aRequest_Should_BeRequested_And_OnlyBeAnswered() {
    var entry = appointment(START, END, 7L, true, null);

    assertThat(CalendarService.statusOf(entry)).isEqualTo(CalendarEntryStatus.REQUESTED);
    assertThat(CalendarService.actionsOf(entry, false, false, NOW))
        .containsExactly(CONFIRM, DECLINE);
  }

  @Test
  void anUnopenedInvitation_Should_OfferCancel_And_NoDrag_BecauseItMovesWithItsInvitation() {
    var entry = appointment(START, END, null, false, null);

    assertThat(CalendarService.actionsOf(entry, false, false, NOW)).containsExactly(CANCEL);
  }

  @Test
  void anAdviceSeeker_Should_OnlyCancelTheirOwnOneToOne() {
    assertThat(
            CalendarService.actionsOf(appointment(START, END, 7L, false, null), false, true, NOW))
        .containsExactly(CANCEL);
    assertThat(CalendarService.actionsOf(entry(CalendarEntryType.GROUP), false, true, NOW))
        .isEmpty();
  }

  @Test
  void anUnansweredInvitationOfAColleague_Should_BePending_And_BeAcceptedOrDeclined() {
    var entry = appointment(START, END, null, false, meeting(false, true, 1));

    assertThat(CalendarService.statusOf(entry)).isEqualTo(CalendarEntryStatus.PENDING);
    assertThat(CalendarService.actionsOf(entry, false, false, NOW))
        .containsExactly(ACCEPT, DECLINE);
  }

  @Test
  void aPair_Should_BeCancellableFromEitherSide_ATeamOnlyByItsOrganizer() {
    var pairInvitee = appointment(START, END, null, false, meeting(true, true, 1));
    var teamInvitee = appointment(START, END, null, false, meeting(true, true, 3));
    var teamOrganizer = appointment(START, END, null, false, meeting(false, false, 3));

    assertThat(CalendarService.actionsOf(pairInvitee, false, false, NOW)).containsExactly(CANCEL);
    assertThat(CalendarService.actionsOf(teamInvitee, false, false, NOW)).isEmpty();
    assertThat(CalendarService.statusOf(teamOrganizer)).isEqualTo(CalendarEntryStatus.PENDING);
    assertThat(CalendarService.actionsOf(teamOrganizer, false, false, NOW)).containsExactly(CANCEL);
  }

  @Test
  void aBlocker_Should_BeBlocked_And_MovedOrDeletedByItsOwner() {
    var entry = entry(CalendarEntryType.BLOCKER);

    assertThat(CalendarService.statusOf(entry)).isEqualTo(CalendarEntryStatus.BLOCKED);
    assertThat(CalendarService.actionsOf(entry, true, false, NOW)).containsExactly(MOVE, DELETE);
  }

  @Test
  void groupDatesImportedBusyTimesAndAbsences_Should_OfferNothing() {
    for (var type :
        List.of(CalendarEntryType.GROUP, CalendarEntryType.BUSY, CalendarEntryType.ABSENCE)) {
      assertThat(CalendarService.actionsOf(entry(type), false, false, NOW)).isEmpty();
    }
    assertThat(CalendarService.statusOf(entry(CalendarEntryType.GROUP)))
        .isEqualTo(CalendarEntryStatus.CONFIRMED);
    assertThat(CalendarService.statusOf(entry(CalendarEntryType.BUSY)))
        .isEqualTo(CalendarEntryStatus.BLOCKED);
    assertThat(CalendarService.statusOf(entry(CalendarEntryType.ABSENCE)))
        .isEqualTo(CalendarEntryStatus.BLOCKED);
  }

  @Test
  void aColleaguesView_Should_SayTakenOrBlocked_And_OfferNothing() {
    var waiting = appointment(START, END, 7L, true, null);

    var redacted = CalendarService.redacted(waiting, "colleague", true);
    var blocker = CalendarService.redacted(entry(CalendarEntryType.BUSY), "colleague", true);

    // Whether an appointment still waits for an answer is not a colleague's business.
    assertThat(redacted.getStatus()).isEqualTo(CalendarEntryStatus.CONFIRMED);
    assertThat(redacted.getAllowedActions()).isEmpty();
    assertThat(blocker.getStatus()).isEqualTo(CalendarEntryStatus.BLOCKED);
    assertThat(blocker.getAllowedActions()).isEmpty();
  }

  @Test
  void theOwnView_Should_CarryStatusAndActions() {
    var dto = CalendarService.own(appointment(START, END, 7L, false, null), "me", true, false, NOW);

    assertThat(dto.getStatus()).isEqualTo(CalendarEntryStatus.CONFIRMED);
    assertThat(dto.getAllowedActions()).containsExactly(MOVE, CANCEL);
    assertThat(dto.getMovable()).isTrue();
  }

  /** Review of #1977: the list matches what CalendarGroupService.answer accepts. */
  @Test
  void anAdviceSeeker_Should_AnswerAPendingPrivateGroupInvitation_UntilItEnds() {
    var pending = appointment(START, END, null, false, group(false, true));
    var running = appointment(NOW.minusSeconds(60), END, null, false, group(false, true));
    var accepted = appointment(START, END, null, false, group(true, true));

    assertThat(CalendarService.actionsOf(pending, false, true, NOW))
        .containsExactly(ACCEPT, DECLINE);
    assertThat(CalendarService.actionsOf(running, false, true, NOW))
        .containsExactly(ACCEPT, DECLINE);
    // Answered, the advice seeker neither answers again nor calls the group off.
    assertThat(CalendarService.actionsOf(accepted, false, true, NOW)).isEmpty();
    assertThat(CalendarService.actionsOf(pending, false, true, END)).isEmpty();
  }

  /** Review of #1977: CalendarGroupService.cancel answers 409 once the group has started. */
  @Test
  void theOrganizerOfAPrivateGroup_Should_CancelItBeforeItStartsOnly() {
    var upcoming = appointment(START, END, null, false, group(true, false));
    var atStart = appointment(NOW, END, null, false, group(true, false));
    var running = appointment(NOW.minusSeconds(60), END, null, false, group(true, false));

    assertThat(CalendarService.actionsOf(upcoming, false, false, NOW)).containsExactly(CANCEL);
    assertThat(CalendarService.actionsOf(atStart, false, false, NOW)).isEmpty();
    assertThat(CalendarService.actionsOf(running, false, false, NOW)).isEmpty();
  }

  private static CalendarEntry.Meeting group(boolean confirmed, boolean invited) {
    return new CalendarEntry.Meeting(
        null, null, confirmed, invited, null, null, java.util.List.of(), true, null, 2);
  }

  private static CalendarEntry appointment(
      Instant start,
      Instant end,
      Long sessionId,
      boolean requested,
      CalendarEntry.Meeting meeting) {
    return new CalendarEntry(
        "id",
        CalendarEntryType.APPOINTMENT,
        start,
        end,
        Kind.VIDEO,
        "title",
        sessionId,
        null,
        false,
        requested,
        meeting);
  }

  private static CalendarEntry entry(CalendarEntryType type) {
    return new CalendarEntry("id", type, START, END, null, "title", null, null);
  }

  private static CalendarEntry.Meeting meeting(boolean confirmed, boolean invited, int invitees) {
    return new CalendarEntry.Meeting(
        "other",
        "Other",
        confirmed,
        invited,
        null,
        null,
        java.util.stream.IntStream.range(0, invitees)
            .mapToObj(index -> new CalendarInviteeDTO().id("c" + index).displayName(""))
            .toList());
  }
}
