package de.caritas.cob.userservice.api.service.statistics;

import de.caritas.cob.userservice.api.model.ConsultantAppointmentStat;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.ConsultantAppointmentStatRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes the appointment counters of the counsellor statistics (ADR-042 §3, UserService#1880).
 *
 * <p>A scheduled appointment is counted as realised once it has ended, a cancelled one as cancelled
 * at once, each on the Berlin day of its start, under the counsellor its conversation has at that
 * moment. The row is marked as counted in the same transaction, so a counter and its mark commit
 * together. Until then the statistics count the row itself, so the numbers never jump. The first
 * run counts every appointment stored before the counters existed: that is the one-off backfill.
 *
 * <p>Safe with replicas: each row is locked and checked again before it is counted, so two
 * instances never count one appointment twice.
 */
@Service
@RequiredArgsConstructor
public class AppointmentStatisticsRecorder {

  static final int BATCH_SIZE = 200;
  private static final ZoneId STATISTICS_ZONE = ConsultantStatisticsService.STATISTICS_ZONE;

  private final SessionAppointmentRepository appointments;
  private final ConsultantAppointmentStatRepository counters;
  private final ConsultantIdentityHasher hasher;
  private final SessionAppointmentSummaryWriter summaries;

  /**
   * The settled appointments not yet counted. Their times are encrypted (ADR-042 §4), so the
   * candidates are loaded and checked in memory once per run.
   */
  @Transactional(readOnly = true)
  public List<UUID> dueIds(Instant now) {
    return appointments.findIdsToRecordInStatistics(now);
  }

  /** Counts these appointments, each locked and checked again; returns how many it looked at. */
  @Transactional
  public int record(List<UUID> ids, Instant now) {
    for (var id : ids) {
      appointments
          .findByIdForUpdate(id)
          .filter(appointment -> isSettled(appointment, now))
          .ifPresent(this::record);
    }
    return ids.size();
  }

  /** Counts up to {@value #BATCH_SIZE} settled appointments; returns how many it looked at. */
  @Transactional
  public int recordBatch(Instant now) {
    var due = dueIds(now);
    return record(due.subList(0, Math.min(BATCH_SIZE, due.size())), now);
  }

  /**
   * Takes a counted appointment out of the counters again before its outcome, time or kind changes,
   * for example when a counsellor cancels an appointment that took place. It is counted anew once
   * it is settled again. Runs in the caller's transaction.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void retract(SessionAppointment appointment) {
    if (!appointment.isStatRecorded()) {
      return;
    }
    add(appointment, -1);
    summaries.add(appointment, -1);
    appointment.setStatRecorded(false);
  }

  private static boolean isSettled(SessionAppointment appointment, Instant now) {
    if (appointment.isStatRecorded() || appointment.getSession() == null) {
      return false;
    }
    return appointment.getStatus() == Status.CANCELLED
        || (appointment.getStatus() == Status.SCHEDULED && !appointment.getEndTime().isAfter(now));
  }

  private void record(SessionAppointment appointment) {
    add(appointment, 1);
    summaries.add(appointment, 1);
    appointment.setStatRecorded(true);
  }

  /**
   * Adds the appointment to its counter. One without a counsellor or tenant is never in any
   * counsellor's statistics, so it only gets its mark.
   */
  private void add(SessionAppointment appointment, int delta) {
    var session = appointment.getSession();
    if (session == null || session.getConsultant() == null || session.getTenantId() == null) {
      return;
    }
    var cancelled = appointment.getStatus() == Status.CANCELLED;
    counters.add(
        hasher.hash(session.getConsultant().getId()),
        session.getTenantId(),
        dayOf(appointment.getStartTime()),
        appointment.getKind() == null
            ? ConsultantAppointmentStat.UNKNOWN_KIND
            : appointment.getKind().name(),
        cancelled ? 0 : delta,
        cancelled ? delta : 0);
  }

  static LocalDate dayOf(Instant start) {
    return start.atZone(STATISTICS_ZONE).toLocalDate();
  }
}
