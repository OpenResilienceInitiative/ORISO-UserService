package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher.SessionInteraction;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * ORISO-UserService#1837: ended appointments become session.interaction events. The end is
 * encrypted (ADR-042 §4), so the candidates come by status and announcement mark, in id order, and
 * whether one has ended is decided in memory.
 */
@ExtendWith(MockitoExtension.class)
class AppointmentInteractionAnnouncementTest {

  private static final Instant NOW = Instant.parse("2026-12-02T15:05:00Z");

  @Mock private SessionAppointmentRepository appointments;
  @Mock private LifecycleEventPublisher publisher;
  @Mock private PlatformTransactionManager transactionManager;
  private AppointmentInteractionAnnouncement announcement;

  /** The rows as stored, so as locked again; by default as read. */
  private final Map<UUID, SessionAppointment> stored = new LinkedHashMap<>();

  /** The marks behave as the conditional updates do; the ITs prove the queries themselves. */
  @BeforeEach
  void setUp() {
    announcement =
        new AppointmentInteractionAnnouncement(appointments, publisher, transactionManager);
    lenient()
        .when(appointments.lockAllByIdForUpdate(anyCollection()))
        .thenAnswer(
            call -> {
              Collection<UUID> ids = call.getArgument(0);
              return ids.stream().map(stored::get).filter(Objects::nonNull).toList();
            });
    lenient()
        .when(appointments.markInteractionOwed(any(), anyString(), any()))
        .thenAnswer(
            call -> {
              var row = stored.get(call.<UUID>getArgument(0));
              row.setInteractionEventId(call.getArgument(1));
              row.setInteractionRetryAt(call.getArgument(2));
              return 1;
            });
    lenient()
        .when(appointments.findIdsOwingInteraction(any(), any(Pageable.class)))
        .thenAnswer(
            call ->
                stored.values().stream()
                    .filter(row -> isOwedAt(row, call.getArgument(0)))
                    .sorted(Comparator.comparing(SessionAppointment::getInteractionRetryAt))
                    .limit(call.<Pageable>getArgument(1).getPageSize())
                    .map(SessionAppointment::getId)
                    .toList());
    lenient()
        .when(appointments.reserveInteraction(any(), anyString(), any(), any()))
        .thenAnswer(
            call -> {
              var row = stored.get(call.<UUID>getArgument(0));
              if (!isOwedAt(row, call.getArgument(2))) {
                return 0;
              }
              row.setInteractionRetryAt(call.getArgument(3));
              return 1;
            });
    lenient()
        .when(appointments.markInteractionAnnounced(any(), anyString(), any()))
        .thenAnswer(
            call -> {
              var row = stored.get(call.<UUID>getArgument(0));
              if (!call.getArgument(1).equals(row.getInteractionEventId())) {
                return 0;
              }
              row.setInteractionAnnouncedAt(call.getArgument(2));
              return 1;
            });
    lenient().when(publisher.deliverSessionInteraction(anyString(), any())).thenReturn(true);
  }

  private static boolean isOwedAt(SessionAppointment row, Instant now) {
    return row.getInteractionAnnouncedAt() == null
        && row.getInteractionEventId() != null
        && !row.getInteractionRetryAt().isAfter(now);
  }

  @Test
  void anUnconfirmedEvent_Should_StayOwedAndBeSentAgainWithTheSameId() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    candidates(appointment);
    when(publisher.deliverSessionInteraction(anyString(), any())).thenReturn(false, true);

    assertThat(announcement.announceEnded(NOW)).isZero();
    assertThat(appointment.getInteractionAnnouncedAt()).isNull();

    var next = NOW.plus(Duration.ofMinutes(5));
    assertThat(announcement.announceEnded(next)).isOne();
    assertThat(appointment.getInteractionAnnouncedAt()).isEqualTo(next);
    var ids = ArgumentCaptor.forClass(String.class);
    verify(publisher, times(2)).deliverSessionInteraction(ids.capture(), any());
    assertThat(ids.getAllValues()).hasSize(2).containsOnly(appointment.getInteractionEventId());
  }

  @Test
  void anOwedEvent_Should_BeSentHoweverLongTheOutageLasted() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    candidates(appointment);
    when(publisher.deliverSessionInteraction(anyString(), any())).thenReturn(false, true);
    announcement.announceEnded(NOW);

    assertThat(announcement.announceEnded(NOW.plus(Duration.ofDays(5)))).isOne();

    verify(appointments, never()).markInteractionPassedOver(anyList(), any());
  }

  @Test
  void aFailedSend_Should_EndTheRunButKeepEveryAppointmentOwed() {
    var first = endedAt(NOW.minus(Duration.ofMinutes(10)));
    var second = endedAt(NOW.minus(Duration.ofMinutes(5)));
    candidates(first, second);
    when(publisher.deliverSessionInteraction(anyString(), any())).thenReturn(false);

    assertThat(announcement.announceEnded(NOW)).isZero();

    verify(publisher).deliverSessionInteraction(anyString(), any());
    assertThat(List.of(first, second))
        .allSatisfy(row -> assertThat(row.getInteractionEventId()).isNotNull());
    // The one that failed goes last next time, so it cannot hold up the others.
    assertThat(second.getInteractionRetryAt()).isBefore(first.getInteractionRetryAt());
  }

  @Test
  void anEventReservedByAnotherReplica_Should_NotBeSentMeanwhile() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    candidates(appointment);
    when(publisher.deliverSessionInteraction(anyString(), any()))
        .thenAnswer(
            sending -> {
              assertThat(announcement.announceEnded(NOW.plusSeconds(30))).isZero();
              return true;
            });

    assertThat(announcement.announceEnded(NOW)).isOne();

    verify(publisher).deliverSessionInteraction(anyString(), any());
  }

  @Test
  void aSlowRecording_Should_NotShortenTheReservation() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    stored.put(appointment.getId(), appointment);
    when(appointments.findUnannouncedScheduled(anyCollection(), any(Pageable.class)))
        .thenAnswer(
            reading -> {
              Thread.sleep(50);
              return List.of(appointment);
            });

    announcement.announceEnded(NOW);

    assertThat(appointment.getInteractionRetryAt())
        .isAfterOrEqualTo(
            NOW.plus(AppointmentInteractionAnnouncement.RETRY_AFTER).plus(Duration.ofMillis(50)));
  }

  @Test
  void anAppointmentMovedWhileItsEventIsSent_Should_StayOpenForItsNewEnd() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    candidates(appointment);
    when(publisher.deliverSessionInteraction(anyString(), any()))
        .thenAnswer(
            sending -> {
              appointment.setEndTime(NOW.plus(Duration.ofDays(1)));
              return true;
            });

    announcement.announceEnded(NOW);

    assertThat(appointment.getInteractionAnnouncedAt()).isNull();
    assertThat(appointment.getInteractionEventId()).isNull();
  }

  @Test
  void anAppointmentMovedIntoTheFutureAfterItWasRead_Should_NeitherBeAnnouncedNorClaimed() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    candidates(appointment);
    var moved = endedAt(NOW.plus(Duration.ofDays(1)));
    moved.setId(appointment.getId());
    stored.put(appointment.getId(), moved);

    assertThat(announcement.announceEnded(NOW)).isZero();

    verify(appointments, never()).markInteractionOwed(any(), any(), any());
    verify(publisher, never()).deliverSessionInteraction(any(), any());
  }

  @Test
  void anAppointmentWhoseConversationLostItsCounsellor_Should_BeSkippedAndTheRestAnnounced() {
    var orphaned = endedAt(NOW.minus(Duration.ofMinutes(10)));
    var other = endedAt(NOW.minus(Duration.ofMinutes(5)));
    candidates(orphaned, other);
    var nowWithout = endedAt(orphaned.getEndTime());
    nowWithout.setId(orphaned.getId());
    nowWithout.getSession().setConsultant(null);
    stored.put(orphaned.getId(), nowWithout);

    assertThat(announcement.announceEnded(NOW)).isOne();

    verify(appointments, never()).markInteractionOwed(eq(orphaned.getId()), any(), any());
  }

  @Test
  void anOldAppointmentMovedIntoTheFutureAfterItWasRead_Should_NotBeMarkedPassedOver() {
    var old = endedAt(NOW.minus(Duration.ofHours(30)));
    candidates(old);
    var moved = endedAt(NOW.plus(Duration.ofDays(1)));
    moved.setId(old.getId());
    stored.put(old.getId(), moved);

    announcement.announceEnded(NOW);

    verify(appointments, never()).markInteractionPassedOver(anyList(), any());
  }

  @Test
  void theAnnouncement_Should_CarryTheCounsellorOfTheLockedRow() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    candidates(appointment);
    var changed = endedAt(NOW.minus(Duration.ofMinutes(10)));
    changed.setId(appointment.getId());
    changed.getSession().getConsultant().setId("counsellor-2");
    stored.put(appointment.getId(), changed);

    announcement.announceEnded(NOW);

    var interaction = ArgumentCaptor.forClass(SessionInteraction.class);
    verify(publisher).deliverSessionInteraction(anyString(), interaction.capture());
    assertThat(interaction.getValue().consultantId()).isEqualTo("counsellor-2");
  }

  @Test
  void aChangedEnd_Should_ClearTheAnnouncementMark() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    appointment.setInteractionAnnouncedAt(NOW);

    appointment.setEndTime(appointment.getEndTime());
    assertThat(appointment.getInteractionAnnouncedAt()).isEqualTo(NOW);

    appointment.setEndTime(NOW.plus(Duration.ofDays(1)));
    assertThat(appointment.getInteractionAnnouncedAt()).isNull();
  }

  @Test
  void aChangedEnd_Should_ClearTheOwedEvent() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    appointment.setInteractionEventId("event-1");
    appointment.setInteractionRetryAt(NOW);

    appointment.setEndTime(NOW.plus(Duration.ofDays(1)));

    assertThat(appointment.getInteractionEventId()).isNull();
    assertThat(appointment.getInteractionRetryAt()).isNull();
  }

  @Test
  void aChangedStart_Should_ClearTheAnnouncementMark() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    appointment.setInteractionAnnouncedAt(NOW);

    appointment.setStartTime(appointment.getStartTime().minusSeconds(600));

    assertThat(appointment.getInteractionAnnouncedAt()).isNull();
  }

  @Test
  void aClaimedAppointment_Should_BeAnnouncedForTheCounsellorByIdsOnly() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    candidates(appointment);

    assertThat(announcement.announceEnded(NOW)).isOne();

    var interaction = ArgumentCaptor.forClass(SessionInteraction.class);
    verify(publisher).deliverSessionInteraction(anyString(), interaction.capture());
    assertThat(interaction.getValue())
        .isEqualTo(
            SessionInteraction.appointment(
                3L, 42L, 7L, "counsellor-1", appointment.getId().toString()));
    // ADR-042 §4: no start, duration or kind; the add-on reads them through the appointment API.
    assertThat(interaction.getValue().occurredAt()).isNull();
  }

  @Test
  void anAppointmentStillToEnd_Should_NeitherBeAnnouncedNorMarked() {
    var future = endedAt(NOW.plus(Duration.ofMinutes(5)));
    var endingNow = endedAt(NOW);
    candidates(future, endingNow);

    assertThat(announcement.announceEnded(NOW)).isOne();

    verify(appointments, never()).markInteractionOwed(eq(future.getId()), any(), any());
    verify(appointments, never()).markInteractionPassedOver(anyList(), any());
    var interaction = ArgumentCaptor.forClass(SessionInteraction.class);
    verify(publisher).deliverSessionInteraction(anyString(), interaction.capture());
    assertThat(interaction.getValue().appointmentId()).isEqualTo(endingNow.getId().toString());
  }

  @Test
  void anAppointmentThatEndedBeforeTheLookback_Should_BeMarkedPassedOverAndNotAnnounced() {
    var old = endedAt(NOW.minus(Duration.ofHours(25)));
    var atTheEdge = endedAt(NOW.minus(Duration.ofHours(24)));
    candidates(old, atTheEdge);

    assertThat(announcement.announceEnded(NOW)).isZero();

    verify(appointments).markInteractionPassedOver(List.of(old.getId(), atTheEdge.getId()), NOW);
    verify(appointments, never()).markInteractionOwed(any(), any(), any());
    verify(publisher, never()).deliverSessionInteraction(any(), any());
  }

  @Test
  void theCandidates_Should_BeReadPageByPageInIdOrder() {
    var firstPage =
        IntStream.range(0, AppointmentInteractionAnnouncement.PAGE_SIZE)
            .mapToObj(i -> endedAt(NOW.plus(Duration.ofDays(1))))
            .toList();
    var onTheSecondPage = endedAt(NOW.minus(Duration.ofMinutes(5)));
    when(appointments.findUnannouncedScheduled(anyCollection(), any(Pageable.class)))
        .thenReturn(firstPage);
    when(appointments.findUnannouncedScheduledAfter(
            eq(firstPage.getLast().getId()), anyCollection(), any(Pageable.class)))
        .thenReturn(List.of(onTheSecondPage));
    stored.put(onTheSecondPage.getId(), onTheSecondPage);

    assertThat(announcement.announceEnded(NOW)).isOne();
  }

  @Test
  void oneRun_Should_AnnounceAtMostOneBatchAndTheRestInTheNext() {
    var ended = new ArrayList<SessionAppointment>();
    for (int i = 0; i <= AppointmentInteractionAnnouncement.BATCH_SIZE; i++) {
      ended.add(endedAt(NOW.minus(Duration.ofMinutes(5)).minusSeconds(i)));
    }
    when(appointments.findUnannouncedScheduled(anyCollection(), any(Pageable.class)))
        .thenReturn(ended);
    ended.forEach(row -> stored.put(row.getId(), row));
    when(appointments.findUnannouncedScheduledAfter(any(), anyCollection(), any(Pageable.class)))
        .thenReturn(List.of());

    assertThat(announcement.announceEnded(NOW))
        .isEqualTo(AppointmentInteractionAnnouncement.BATCH_SIZE);

    assertThat(announcement.announceEnded(NOW.plusSeconds(1))).isOne();
  }

  @Test
  @SuppressWarnings("unchecked")
  void groupConversations_Should_BeLeftOutByTheQuery() {
    var groupTypes = ArgumentCaptor.forClass(Collection.class);
    when(appointments.findUnannouncedScheduled(groupTypes.capture(), any(Pageable.class)))
        .thenReturn(List.of());

    announcement.announceEnded(NOW);

    assertThat(groupTypes.getValue())
        .containsExactlyInAnyOrder(ConversationType.INTERNAL_GROUP, ConversationType.SELF_HELP);
  }

  private void candidates(SessionAppointment... rows) {
    when(appointments.findUnannouncedScheduled(anyCollection(), any(Pageable.class)))
        .thenReturn(List.of(rows));
    for (var row : rows) {
      stored.putIfAbsent(row.getId(), row);
    }
  }

  private static SessionAppointment endedAt(Instant end) {
    var consultant = new Consultant();
    consultant.setId("counsellor-1");
    var session = new Session();
    session.setId(42L);
    session.setTenantId(3L);
    session.setAgencyId(7L);
    session.setConsultant(consultant);
    var appointment = new SessionAppointment();
    appointment.setId(UUID.randomUUID());
    appointment.setSession(session);
    appointment.setStatus(Status.SCHEDULED);
    appointment.setStartTime(end.minus(Duration.ofMinutes(60)));
    appointment.setEndTime(end);
    appointment.setKind(SessionAppointment.Kind.PHONE);
    return appointment;
  }
}
