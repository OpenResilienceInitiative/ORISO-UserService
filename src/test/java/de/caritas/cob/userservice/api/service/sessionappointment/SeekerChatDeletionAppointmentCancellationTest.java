package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.notification.SeekerChatDeletionCancellationMailSender;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionAuditService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

/**
 * ORISO-Frontend#2974, Frank's decision of 19 Dec 2026 ("Sofort absagen + Mail"): when an advice
 * seeker deletes a chat, its open appointments are cancelled at once, each with an entry in the
 * deletion log, and the counsellor gets one cancellation mail.
 */
@ExtendWith(MockitoExtension.class)
class SeekerChatDeletionAppointmentCancellationTest {

  private static final Instant NOW = Instant.parse("2026-12-19T10:00:00Z");
  private static final long SESSION_ID = 7L;
  private static final long TENANT_ID = 3L;

  @Mock private SessionAppointmentRepository appointments;
  @Mock private AppointmentStatisticsRecorder statistics;
  @Mock private DeletionAuditService audit;
  @Mock private ApplicationEventPublisher events;

  private SeekerChatDeletionAppointmentCancellation cancellation;
  private Session session;

  @BeforeEach
  void setUp() {
    cancellation =
        new SeekerChatDeletionAppointmentCancellation(
            appointments, statistics, audit, events, Clock.fixed(NOW, ZoneOffset.UTC));
    var consultant = new Consultant();
    consultant.setId("counsellor-1");
    session = new Session();
    session.setId(SESSION_ID);
    session.setTenantId(TENANT_ID);
    session.setConsultant(consultant);
  }

  @Test
  void
      cancelOpenOf_Should_cancelTheUpcomingScheduledAndRequestedAppointments_logEach_andMailOnce() {
    var scheduled = appointment(Status.SCHEDULED, NOW.plusSeconds(3600));
    var requested = appointment(Status.REQUESTED, NOW.plusSeconds(86400));
    when(appointments.lockOpenOfSession(SESSION_ID)).thenReturn(List.of(scheduled, requested));

    assertThat(cancellation.cancelOpenOf(session)).isEqualTo(2);

    assertThat(scheduled.getStatus()).isEqualTo(Status.CANCELLED);
    assertThat(requested.getStatus()).isEqualTo(Status.CANCELLED);
    verify(statistics).retract(scheduled);
    verify(statistics).retract(requested);
    for (var cancelled : List.of(scheduled, requested)) {
      verify(audit)
          .recordAsCurrentActor(
              DeletionAuditTargetType.SESSION_APPOINTMENT,
              cancelled.getId().toString(),
              TENANT_ID,
              DeletionAuditOutcome.CANCELLED);
    }
    verify(events).publishEvent(new SeekerChatDeletionCancellationMailSender.Mail("counsellor-1"));
  }

  @Test
  void cancelOpenOf_Should_leaveAnAppointmentThatHasEnded_andARequestWhoseStartHasCome() {
    var ended = appointment(Status.SCHEDULED, NOW.minusSeconds(7200));
    var expiredRequest = appointment(Status.REQUESTED, NOW.minusSeconds(60));
    when(appointments.lockOpenOfSession(SESSION_ID)).thenReturn(List.of(ended, expiredRequest));

    assertThat(cancellation.cancelOpenOf(session)).isZero();

    assertThat(ended.getStatus()).isEqualTo(Status.SCHEDULED);
    assertThat(expiredRequest.getStatus()).isEqualTo(Status.REQUESTED);
    verifyNoInteractions(statistics, audit, events);
  }

  @Test
  void cancelOpenOf_Should_sendNoMail_When_nothingIsOpen() {
    when(appointments.lockOpenOfSession(SESSION_ID)).thenReturn(List.of());

    assertThat(cancellation.cancelOpenOf(session)).isZero();

    verifyNoInteractions(events, audit);
  }

  @Test
  void cancelOpenOf_Should_cancelButMailNobody_When_theChatHasNoCounsellor() {
    session.setConsultant(null);
    var scheduled = appointment(Status.SCHEDULED, NOW.plusSeconds(3600));
    when(appointments.lockOpenOfSession(SESSION_ID)).thenReturn(List.of(scheduled));

    assertThat(cancellation.cancelOpenOf(session)).isEqualTo(1);

    assertThat(scheduled.getStatus()).isEqualTo(Status.CANCELLED);
    verify(events, never()).publishEvent(any());
  }

  private SessionAppointment appointment(Status status, Instant start) {
    var appointment = new SessionAppointment();
    appointment.setId(UUID.randomUUID());
    appointment.setSession(session);
    appointment.setStatus(status);
    appointment.setStartTime(start);
    appointment.setEndTime(start.plusSeconds(3600));
    return appointment;
  }
}
