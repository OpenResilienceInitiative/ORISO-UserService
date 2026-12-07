package de.caritas.cob.userservice.api.service.appointmentretention;

import java.time.Duration;

/**
 * How long appointment data is kept after its end (ADR-042 §2 and §6, UserService#1880). Working
 * defaults, not a legal gate: each period is a configuration value, so a Träger that documents a
 * longer need gets it without a code change.
 *
 * @param tookPlace 1:1 appointments that took place, after their end (90 days)
 * @param cancelledOrDeclined cancelled and declined appointments and declined requests (30 days)
 * @param noticePendingExtra how much longer a row whose auto-decline notice is still pending is
 *     kept, at most (30 days)
 * @param moveProposalDecided move proposals after their decision (30 days); otherwise they go with
 *     their appointment
 * @param colleagueAppointment colleague appointments and their attendees (90 days)
 * @param blocker blockers and imported busy times, including the note (30 days)
 * @param mailOutbox group appointment mail outbox rows after sending or final failure (30 days)
 * @param occurrenceState group occurrence state rows after the occurrence (90 days)
 */
public record AppointmentRetentionPeriods(
    Duration tookPlace,
    Duration cancelledOrDeclined,
    Duration noticePendingExtra,
    Duration moveProposalDecided,
    Duration colleagueAppointment,
    Duration blocker,
    Duration mailOutbox,
    Duration occurrenceState) {

  public static AppointmentRetentionPeriods defaults() {
    return new AppointmentRetentionPeriods(
        Duration.ofDays(90),
        Duration.ofDays(30),
        Duration.ofDays(30),
        Duration.ofDays(30),
        Duration.ofDays(90),
        Duration.ofDays(30),
        Duration.ofDays(30),
        Duration.ofDays(90));
  }
}
