package de.caritas.cob.userservice.api.service.sessionappointment;

import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Expiry of advice seekers' appointment requests (ORISO-Frontend#2287, Frank 17 Nov 2026): a
 * request nobody answered by its start is declined automatically. From its start on it neither
 * takes the counsellor's time nor counts as the conversation's one appointment, also before this
 * sweep ran (the queries say so themselves). The advice seeker is told like after a counsellor's
 * decline, by a notice in the conversation: the backend holds no room keys, so the row keeps {@code
 * noticePending} until a participant's client claims and posts it.
 *
 * <p>The start times are sealed (ADR-042 §4), so the open requests are read without a lock and
 * checked in memory; only the started ones are then locked, by id and in id order, in a second
 * transaction that reads them fresh and checks them again. Locking every open request would collide
 * with bookings, which lock the counsellor's row first.
 */
@Service
public class AppointmentRequestExpiry {

  private final SessionAppointmentRepository appointments;
  private final TransactionTemplate transaction;

  public AppointmentRequestExpiry(
      SessionAppointmentRepository appointments, PlatformTransactionManager transactionManager) {
    this.appointments = appointments;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  /** Declines the requests whose start is {@code now} or earlier; returns how many. */
  public int declineUnanswered(Instant now) {
    List<UUID> started =
        transaction.execute(
            status ->
                appointments.findWithStatus(Status.REQUESTED).stream()
                    .filter(request -> hasStarted(request, now))
                    .map(SessionAppointment::getId)
                    .toList());
    if (started == null || started.isEmpty()) {
      return 0;
    }
    Integer declined =
        transaction.execute(
            status -> {
              var due =
                  appointments.lockWithStatus(started, Status.REQUESTED).stream()
                      .filter(request -> hasStarted(request, now))
                      .toList();
              for (var request : due) {
                request.setStatus(Status.DECLINED);
                request.setAutoDeclined(true);
                request.setNoticePending(true);
              }
              return due.size();
            });
    return declined == null ? 0 : declined;
  }

  private static boolean hasStarted(SessionAppointment request, Instant now) {
    return !request.getStartTime().isAfter(now);
  }
}
