package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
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
import java.util.List;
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

  /** What the rows look like when they are locked again; by default as read. */
  private final java.util.Map<UUID, SessionAppointment> stored = new java.util.HashMap<>();

  @BeforeEach
  void setUp() {
    announcement =
        new AppointmentInteractionAnnouncement(appointments, publisher, transactionManager);
    lenient()
        .when(appointments.lockAllByIdForUpdate(anyCollection()))
        .thenAnswer(
            call -> {
              Collection<UUID> ids = call.getArgument(0);
              return ids.stream().map(stored::get).filter(java.util.Objects::nonNull).toList();
            });
  }

  @Test
  void anAppointmentMovedIntoTheFutureAfterItWasRead_Should_NeitherBeAnnouncedNorClaimed() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    candidates(appointment);
    var moved = endedAt(NOW.plus(Duration.ofDays(1)));
    moved.setId(appointment.getId());
    stored.put(appointment.getId(), moved);

    assertThat(announcement.announceEnded(NOW)).isZero();

    verify(appointments, never()).claimInteractionAnnouncement(any(), any());
    verify(publisher, never()).sessionInteraction(any());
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
    when(appointments.claimInteractionAnnouncement(other.getId(), NOW)).thenReturn(1);

    assertThat(announcement.announceEnded(NOW)).isOne();

    verify(appointments, never()).claimInteractionAnnouncement(orphaned.getId(), NOW);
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
  void theAnnouncement_Should_CarryTheTimesOfTheLockedRow() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    candidates(appointment);
    var changed = endedAt(NOW.minus(Duration.ofMinutes(10)));
    changed.setId(appointment.getId());
    stored.put(appointment.getId(), changed);
    when(appointments.claimInteractionAnnouncement(appointment.getId(), NOW)).thenReturn(1);

    announcement.announceEnded(NOW);

    var interaction = ArgumentCaptor.forClass(SessionInteraction.class);
    verify(publisher).sessionInteraction(interaction.capture());
    assertThat(interaction.getValue().occurredAt()).isEqualTo(changed.getStartTime());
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
  void aChangedStart_Should_ClearTheAnnouncementMark() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    appointment.setInteractionAnnouncedAt(NOW);

    appointment.setStartTime(appointment.getStartTime().minusSeconds(600));

    assertThat(appointment.getInteractionAnnouncedAt()).isNull();
  }

  @Test
  void aClaimedAppointment_Should_BeAnnouncedForTheCounsellorAtItsStart() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    candidates(appointment);
    when(appointments.claimInteractionAnnouncement(appointment.getId(), NOW)).thenReturn(1);

    assertThat(announcement.announceEnded(NOW)).isOne();

    var interaction = ArgumentCaptor.forClass(SessionInteraction.class);
    verify(publisher).sessionInteraction(interaction.capture());
    assertThat(interaction.getValue())
        .isEqualTo(
            new SessionInteraction(
                3L,
                42L,
                7L,
                "counsellor-1",
                "appointment",
                appointment.getStartTime(),
                60,
                "phone"));
  }

  @Test
  void anAppointmentStillToEnd_Should_NeitherBeAnnouncedNorMarked() {
    var future = endedAt(NOW.plus(Duration.ofMinutes(5)));
    var endingNow = endedAt(NOW);
    candidates(future, endingNow);
    when(appointments.claimInteractionAnnouncement(endingNow.getId(), NOW)).thenReturn(1);

    assertThat(announcement.announceEnded(NOW)).isOne();

    verify(appointments, never()).claimInteractionAnnouncement(future.getId(), NOW);
    verify(appointments, never()).markInteractionPassedOver(anyList(), any());
    var interaction = ArgumentCaptor.forClass(SessionInteraction.class);
    verify(publisher).sessionInteraction(interaction.capture());
    assertThat(interaction.getValue().occurredAt()).isEqualTo(endingNow.getStartTime());
  }

  @Test
  void anAppointmentThatEndedBeforeTheLookback_Should_BeMarkedPassedOverAndNotAnnounced() {
    var old = endedAt(NOW.minus(Duration.ofHours(25)));
    var atTheEdge = endedAt(NOW.minus(Duration.ofHours(24)));
    candidates(old, atTheEdge);

    assertThat(announcement.announceEnded(NOW)).isZero();

    verify(appointments).markInteractionPassedOver(List.of(old.getId(), atTheEdge.getId()), NOW);
    verify(appointments, never()).claimInteractionAnnouncement(any(), any());
    verify(publisher, never()).sessionInteraction(any());
  }

  @Test
  void anAppointmentWithoutKind_Should_BeAnnouncedWithItsDurationOnly() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    appointment.setKind(null);
    appointment.setStartTime(appointment.getEndTime().minusSeconds(45 * 60 + 59));
    candidates(appointment);
    when(appointments.claimInteractionAnnouncement(appointment.getId(), NOW)).thenReturn(1);

    announcement.announceEnded(NOW);

    var interaction = ArgumentCaptor.forClass(SessionInteraction.class);
    verify(publisher).sessionInteraction(interaction.capture());
    assertThat(interaction.getValue().durationMinutes()).isEqualTo(45);
    assertThat(interaction.getValue().appointmentKind()).isNull();
  }

  @Test
  void anAppointmentClaimedElsewhere_Should_NotBeAnnouncedAgain() {
    var appointment = endedAt(NOW.minus(Duration.ofMinutes(5)));
    candidates(appointment);
    when(appointments.claimInteractionAnnouncement(appointment.getId(), NOW)).thenReturn(0);

    assertThat(announcement.announceEnded(NOW)).isZero();

    verify(publisher, never()).sessionInteraction(any());
  }

  @Test
  void endedAppointments_Should_BeAnnouncedOldestEndFirst() {
    var later = endedAt(NOW.minus(Duration.ofMinutes(5)));
    var earlier = endedAt(NOW.minus(Duration.ofMinutes(50)));
    candidates(later, earlier);
    when(appointments.claimInteractionAnnouncement(any(), eq(NOW))).thenReturn(1);

    assertThat(announcement.announceEnded(NOW)).isEqualTo(2);

    var order = inOrder(appointments);
    order.verify(appointments).claimInteractionAnnouncement(earlier.getId(), NOW);
    order.verify(appointments).claimInteractionAnnouncement(later.getId(), NOW);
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
    when(appointments.claimInteractionAnnouncement(onTheSecondPage.getId(), NOW)).thenReturn(1);

    assertThat(announcement.announceEnded(NOW)).isOne();
  }

  @Test
  void oneRun_Should_AnnounceAtMostOneBatchAndLeaveTheNewestForTheNext() {
    var ended = new ArrayList<SessionAppointment>();
    for (int i = 0; i <= AppointmentInteractionAnnouncement.BATCH_SIZE; i++) {
      ended.add(endedAt(NOW.minus(Duration.ofMinutes(5)).minusSeconds(i)));
    }
    when(appointments.findUnannouncedScheduled(anyCollection(), any(Pageable.class)))
        .thenReturn(ended);
    ended.forEach(row -> stored.put(row.getId(), row));
    when(appointments.findUnannouncedScheduledAfter(any(), anyCollection(), any(Pageable.class)))
        .thenReturn(List.of());
    when(appointments.claimInteractionAnnouncement(any(), eq(NOW))).thenReturn(1);

    assertThat(announcement.announceEnded(NOW))
        .isEqualTo(AppointmentInteractionAnnouncement.BATCH_SIZE);

    verify(appointments, never()).claimInteractionAnnouncement(ended.getFirst().getId(), NOW);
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
