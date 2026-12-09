package de.caritas.cob.userservice.api.service.statistics;

import de.caritas.cob.userservice.api.model.ConsultantAppointmentStat;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.ConsultantAppointmentStatRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes the appointment counters of the counsellor statistics (ADR-042 §3, UserService#1880).
 *
 * <p>A scheduled appointment is counted as realised once it has ended, a cancelled one as cancelled
 * at once, each on the Berlin day of its start, under the counsellor its conversation has at that
 * moment; that counsellor's id is kept on the row, so a later retraction takes it from the same
 * counter. The row keeps the id, never the pseudonym: the session already names its counsellor, so
 * the id reveals nothing new, while the pseudonym beside the session would let a database reader
 * map it to the counsellor and their message statistics. The row is marked as counted in the same
 * transaction, so a counter and its mark commit together. Until then the statistics count the row
 * itself, so the numbers never jump. The first run counts every appointment stored before the
 * counters existed: that is the one-off backfill.
 *
 * <p>A tenant that has not opted in to statistics ({@link StatisticsFeatureGate}) keeps no
 * counters: its appointments are only marked, like the message statistics that are never counted
 * for it. Switching statistics on later does not count them retroactively.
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
  private final StatisticsFeatureGate statisticsFeatureGate;

  /**
   * Counts one batch of settled appointments; returns how many rows it looked at. Callers repeat it
   * until it returns 0.
   */
  @Transactional
  public int recordBatch(Instant now) {
    var ids = appointments.findIdsToRecordInStatistics(now, PageRequest.of(0, BATCH_SIZE));
    for (var id : ids) {
      appointments
          .findByIdForUpdate(id)
          .filter(appointment -> isSettled(appointment, now))
          .ifPresent(this::record);
    }
    return ids.size();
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
    // Only an existing counter goes down: a deleted counsellor's counter is not created again.
    counterOf(appointment)
        .ifPresent(
            counter ->
                counters.subtract(
                    counter.hmac(),
                    counter.tenantId(),
                    counter.day(),
                    counter.kind(),
                    counter.cancelled() ? 0 : 1,
                    counter.cancelled() ? 1 : 0));
    appointment.setStatRecorded(false);
    appointment.setStatConsultantId(null);
  }

  private static boolean isSettled(SessionAppointment appointment, Instant now) {
    if (appointment.isStatRecorded() || appointment.getSession() == null) {
      return false;
    }
    // A counsellor being deleted loses their counters; counting now would create them again.
    var counsellor = appointment.getSession().getConsultant();
    if (counsellor != null && counsellor.getDeleteDate() != null) {
      return false;
    }
    return appointment.getStatus() == Status.CANCELLED
        || (appointment.getStatus() == Status.SCHEDULED && !appointment.getEndTime().isAfter(now));
  }

  private void record(SessionAppointment appointment) {
    var session = appointment.getSession();
    if (session.getConsultant() != null
        && session.getTenantId() != null
        && statisticsFeatureGate.isEnabledForTenant(session.getTenantId())) {
      appointment.setStatConsultantId(session.getConsultant().getId());
    }
    counterOf(appointment)
        .ifPresent(
            counter ->
                counters.add(
                    counter.hmac(),
                    counter.tenantId(),
                    counter.day(),
                    counter.kind(),
                    counter.cancelled() ? 0 : 1,
                    counter.cancelled() ? 1 : 0));
    appointment.setStatRecorded(true);
  }

  private record Counter(
      String hmac, Long tenantId, LocalDate day, String kind, boolean cancelled) {}

  /**
   * The counter of the counsellor the appointment was counted for. One without a counsellor or
   * tenant is never in any counsellor's statistics, so it only gets its mark.
   */
  private Optional<Counter> counterOf(SessionAppointment appointment) {
    var session = appointment.getSession();
    var counsellor = appointment.getStatConsultantId();
    if (session == null || counsellor == null || session.getTenantId() == null) {
      return Optional.empty();
    }
    return Optional.of(
        new Counter(
            hasher.hash(counsellor),
            session.getTenantId(),
            dayOf(appointment.getStartTime()),
            appointment.getKind() == null
                ? ConsultantAppointmentStat.UNKNOWN_KIND
                : appointment.getKind().name(),
            appointment.getStatus() == Status.CANCELLED));
  }

  static LocalDate dayOf(Instant start) {
    return start.atZone(STATISTICS_ZONE).toLocalDate();
  }
}
