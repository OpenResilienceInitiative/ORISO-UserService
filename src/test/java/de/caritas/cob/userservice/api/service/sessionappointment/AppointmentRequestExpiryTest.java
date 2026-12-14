package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The expiry locks only the requests that have started, by id (ADR-042 §4 review on #1884): a lock
 * on every open request would collide with bookings, which lock the counsellor's row first.
 */
class AppointmentRequestExpiryTest {

  private static final Instant NOW = Instant.parse("2026-12-07T10:00:00Z");

  private final SessionAppointmentRepository appointments =
      mock(SessionAppointmentRepository.class);
  private final AppointmentRequestExpiry expiry =
      new AppointmentRequestExpiry(appointments, mock(PlatformTransactionManager.class));

  @Test
  void onlyStartedRequestsShouldBeLockedAndDeclined() {
    var started = request(NOW.minusSeconds(60));
    var future = request(NOW.plusSeconds(3600));
    when(appointments.findWithStatus(Status.REQUESTED)).thenReturn(List.of(started, future));
    when(appointments.lockWithStatus(List.of(started.getId()), Status.REQUESTED))
        .thenReturn(List.of(started));

    assertThat(expiry.declineUnanswered(NOW)).isEqualTo(1);
    assertThat(started.getStatus()).isEqualTo(Status.DECLINED);
    assertThat(started.isNoticePending()).isTrue();
    assertThat(future.getStatus()).isEqualTo(Status.REQUESTED);
  }

  @Test
  void withoutStartedRequestsNothingShouldBeLocked() {
    when(appointments.findWithStatus(Status.REQUESTED))
        .thenReturn(List.of(request(NOW.plusSeconds(60))));

    assertThat(expiry.declineUnanswered(NOW)).isZero();
    verify(appointments, never()).lockWithStatus(any(), any());
  }

  @Test
  void aRequestMovedLaterMeanwhileShouldStay() {
    var stale = request(NOW.minusSeconds(60));
    var movedSinceTheRead = request(NOW.plusSeconds(3600));
    movedSinceTheRead.setId(stale.getId());
    when(appointments.findWithStatus(Status.REQUESTED)).thenReturn(List.of(stale));
    when(appointments.lockWithStatus(List.of(stale.getId()), Status.REQUESTED))
        .thenReturn(List.of(movedSinceTheRead));

    assertThat(expiry.declineUnanswered(NOW)).isZero();
    assertThat(movedSinceTheRead.getStatus()).isEqualTo(Status.REQUESTED);
  }

  private static SessionAppointment request(Instant start) {
    var appointment = new SessionAppointment();
    appointment.setId(UUID.randomUUID());
    appointment.setStatus(Status.REQUESTED);
    appointment.setStartTime(start);
    appointment.setEndTime(start.plusSeconds(3600));
    return appointment;
  }
}
