package de.caritas.cob.userservice.api.service.appointmentretention;

import java.time.Duration;

/**
 * How long appointment data is kept after its end (ADR-042 §2 and §6, UserService#1880). Working
 * defaults, not a legal gate: each period is a configuration value, so a Träger that documents a
 * longer need gets it for its environment without a code change. The periods apply to the whole
 * installation, not per tenant.
 *
 * @param tookPlace 1:1 appointments that took place, after their end (90 days)
 * @param cancelledOrDeclined cancelled and declined appointments and declined requests (30 days)
 * @param noticePendingExtra how much longer a row whose auto-decline notice is still pending is
 *     kept, at most (30 days)
 * @param moveProposalDecided move proposals after their decision (30 days); otherwise they go with
 *     their appointment
 * @param colleagueAppointment colleague appointments and their attendees (90 days)
 * @param blocker blockers and imported busy times, including the note (30 days)
 * @param mailOutbox group appointment mail outbox rows after sending or final failure (30 days).
 *     Mail that never reached a final status goes after twice this period: a {@code PENDING} row
 *     counted from when it was due, a {@code SENDING} row from its claim, else from when it was due
 *     (60 days by default)
 * @param occurrenceState group occurrence state rows after the occurrence (90 days)
 * @param statisticsGrace how long a 1:1 appointment past its period may stay held back by the
 *     statistics recorder, counted from the first hold-back (7 days); after that it goes uncounted,
 *     so retention never waits for the statistics for ever (ADR-042, retention first)
 * @param uncountedCap hard limit for a 1:1 appointment the statistics never held back nor counted
 *     (say behind a page that fails every run): it goes uncounted once past its period plus {@code
 *     statisticsGrace} plus this (30 days)
 */
public record AppointmentRetentionPeriods(
    Duration tookPlace,
    Duration cancelledOrDeclined,
    Duration noticePendingExtra,
    Duration moveProposalDecided,
    Duration colleagueAppointment,
    Duration blocker,
    Duration mailOutbox,
    Duration occurrenceState,
    Duration statisticsGrace,
    Duration uncountedCap) {

  public AppointmentRetentionPeriods {
    requirePositive("tookPlace", tookPlace);
    requirePositive("cancelledOrDeclined", cancelledOrDeclined);
    requirePositive("noticePendingExtra", noticePendingExtra);
    requirePositive("moveProposalDecided", moveProposalDecided);
    requirePositive("colleagueAppointment", colleagueAppointment);
    requirePositive("blocker", blocker);
    requirePositive("mailOutbox", mailOutbox);
    requirePositive("occurrenceState", occurrenceState);
    requirePositive("statisticsGrace", statisticsGrace);
    requirePositive("uncountedCap", uncountedCap);
  }

  private static void requirePositive(String name, Duration period) {
    if (period == null || period.isZero() || period.isNegative()) {
      throw new IllegalStateException(
          "appointment.retention period "
              + name
              + " must be positive; it would delete current data");
    }
  }

  public static AppointmentRetentionPeriods defaults() {
    return new AppointmentRetentionPeriods(
        Duration.ofDays(90),
        Duration.ofDays(30),
        Duration.ofDays(30),
        Duration.ofDays(30),
        Duration.ofDays(90),
        Duration.ofDays(30),
        Duration.ofDays(30),
        Duration.ofDays(90),
        Duration.ofDays(7),
        Duration.ofDays(30));
  }
}
