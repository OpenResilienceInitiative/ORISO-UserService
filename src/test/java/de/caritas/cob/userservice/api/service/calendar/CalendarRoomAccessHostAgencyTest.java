package de.caritas.cob.userservice.api.service.calendar;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.CalendarGroupAppointment;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment.Answer;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * #1953 review: a private group appointment may seat advice seekers of several agencies. The room
 * keeps its current agency while a seat that still counts holds it, accepted or pending. Otherwise
 * it is linked to the agency of the most recently created active session, accepted seats before
 * pending ones; equal creation times go to the higher session id. Declined seats, closed or deleted
 * sessions and sessions without an agency never decide.
 */
class CalendarRoomAccessHostAgencyTest {

  private static final long TENANT = 1L;
  private static final int TYPE = 7;
  private static final LocalDateTime MONDAY = LocalDateTime.of(2026, 12, 14, 9, 0);

  private CalendarGroupAppointment appointment;
  private Chat chat;
  private Consultant owner;
  private final List<Session> roster = new ArrayList<>();
  private Long linked;

  @BeforeEach
  void setUp() {
    owner = new Consultant();
    owner.setId("owner");
    owner.setTenantId(TENANT);
    appointment = new CalendarGroupAppointment();
    appointment.setTenantId(TENANT);
    appointment.setOwnerId("owner");
    chat = new Chat();
    chat.setConsultingTypeId(TYPE);
  }

  @Test
  void hostAgency_Should_TakeTheMostRecentlyCreatedSession_When_AgenciesDiffer() {
    seat(10L, 100L, MONDAY.plusDays(2), Answer.CONFIRMED);
    seat(30L, 300L, MONDAY, Answer.CONFIRMED);
    seat(20L, 200L, MONDAY.plusDays(1), Answer.CONFIRMED);

    assertThat(hostAgency()).contains(100L);
  }

  @Test
  void hostAgency_Should_PreferAcceptedSeatsOverNewerPendingOnes() {
    seat(10L, 100L, MONDAY.plusDays(2), Answer.PENDING);
    seat(20L, 200L, MONDAY, Answer.CONFIRMED);

    assertThat(hostAgency()).contains(200L);
  }

  @Test
  void hostAgency_Should_FallBackToPendingSeats_When_NoOneAcceptedYet() {
    seat(10L, 100L, MONDAY, Answer.PENDING);
    seat(20L, 200L, MONDAY.plusDays(1), Answer.PENDING);

    assertThat(hostAgency()).contains(200L);
  }

  @Test
  void hostAgency_Should_KeepTheLinkedAgency_While_AnAcceptedSeatHoldsIt() {
    seat(10L, 100L, MONDAY, Answer.CONFIRMED);
    seat(20L, 200L, MONDAY.plusDays(1), Answer.CONFIRMED);
    linked = 100L;

    assertThat(hostAgency()).contains(100L);
  }

  @Test
  void hostAgency_Should_KeepAPendingLink_While_NoOneAccepted() {
    seat(10L, 100L, MONDAY, Answer.PENDING);
    seat(20L, 200L, MONDAY.plusDays(1), Answer.PENDING);
    linked = 100L;

    assertThat(hostAgency()).contains(100L);
  }

  @Test
  void hostAgency_Should_KeepAPendingLink_Even_When_SomeoneElseAccepted() {
    seat(10L, 100L, MONDAY.plusDays(1), Answer.PENDING);
    seat(20L, 200L, MONDAY, Answer.CONFIRMED);
    linked = 100L;

    assertThat(hostAgency()).contains(100L);
  }

  @Test
  void hostAgency_Should_ReplaceTheLinkedAgency_When_NoSeatThatCountsHoldsItAnyMore() {
    seat(10L, 100L, MONDAY.plusDays(2), Answer.DECLINED);
    seat(20L, 200L, MONDAY.plusDays(1), Answer.CONFIRMED);
    seat(30L, 300L, MONDAY, Answer.CONFIRMED).setStatus(Session.SessionStatus.DONE);

    linked = 100L;
    assertThat(hostAgency()).contains(200L);
    linked = 300L;
    assertThat(hostAgency()).contains(200L);
    linked = 999L;
    assertThat(hostAgency()).contains(200L);
  }

  @Test
  void hostAgency_Should_NotDependOnTheRosterOrder() {
    seat(10L, 100L, MONDAY.plusDays(2), Answer.CONFIRMED);
    seat(20L, 200L, MONDAY, Answer.CONFIRMED);
    var reversed = new ArrayList<>(roster);
    java.util.Collections.reverse(reversed);

    assertThat(CalendarRoomAccess.hostAgency(appointment, chat, null, reversed)).contains(100L);
    assertThat(hostAgency()).contains(100L);
  }

  @Test
  void hostAgency_Should_PreferTheHigherSessionId_When_CreatedAtTheSameTime() {
    seat(41L, 200L, MONDAY, Answer.CONFIRMED);
    seat(40L, 100L, MONDAY, Answer.CONFIRMED);

    assertThat(hostAgency()).contains(200L);
  }

  @Test
  void hostAgency_Should_TreatAMissingCreationTimeAsOldest() {
    seat(90L, 100L, null, Answer.CONFIRMED);
    seat(10L, 200L, MONDAY, Answer.CONFIRMED);

    assertThat(hostAgency()).contains(200L);
  }

  @Test
  void hostAgency_Should_IgnoreDeclinedClosedAndDeletedSessions() {
    seat(10L, 100L, MONDAY, Answer.CONFIRMED);
    seat(20L, 200L, MONDAY.plusDays(1), Answer.DECLINED);
    seat(30L, 300L, MONDAY.plusDays(2), Answer.CONFIRMED).setStatus(Session.SessionStatus.DONE);
    seat(40L, 400L, MONDAY.plusDays(3), Answer.CONFIRMED).setDeleteDate(MONDAY);
    seat(50L, 500L, MONDAY.plusDays(4), Answer.CONFIRMED).getUser().setDeleteDate(MONDAY);

    assertThat(hostAgency()).contains(100L);
  }

  @Test
  void hostAgency_Should_IgnoreSessionsOfAnotherConsultingType() {
    seat(10L, 100L, MONDAY, Answer.CONFIRMED);
    seat(20L, 200L, MONDAY.plusDays(1), Answer.CONFIRMED).setConsultingTypeId(TYPE + 1);

    assertThat(hostAgency()).contains(100L);
  }

  @Test
  void hostAgency_Should_SkipSessionsWithoutAnAgency() {
    seat(10L, 100L, MONDAY, Answer.CONFIRMED);
    seat(20L, null, MONDAY.plusDays(1), Answer.CONFIRMED);

    assertThat(hostAgency()).contains(100L);
  }

  @Test
  void hostAgency_Should_BeEmpty_When_NoActiveSessionHasAnAgency() {
    seat(10L, null, MONDAY, Answer.CONFIRMED);
    seat(20L, 200L, MONDAY.plusDays(1), Answer.DECLINED);

    assertThat(hostAgency()).isEmpty();
    linked = 200L;
    assertThat(hostAgency()).isEmpty();
    roster.clear();
    assertThat(hostAgency()).isEmpty();
  }

  private java.util.Optional<Long> hostAgency() {
    return CalendarRoomAccess.hostAgency(appointment, chat, linked, roster);
  }

  private Session seat(Long id, Long agency, LocalDateTime created, Answer answer) {
    var asker = new User();
    asker.setUserId("asker-" + id);
    asker.setTenantId(TENANT);
    var session = new Session();
    session.setId(id);
    session.setUser(asker);
    session.setConsultant(owner);
    session.setTenantId(TENANT);
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    session.setConsultingTypeId(TYPE);
    session.setAgencyId(agency);
    session.setCreateDate(created);
    var seat = new CalendarGroupAppointment.Seat();
    seat.setAskerId(asker.getUserId());
    seat.setAnswer(answer);
    appointment.getSeats().put(id, seat);
    roster.add(session);
    return session;
  }
}
