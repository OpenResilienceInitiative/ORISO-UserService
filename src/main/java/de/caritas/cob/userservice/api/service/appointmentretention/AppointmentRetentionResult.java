package de.caritas.cob.userservice.api.service.appointmentretention;

import java.util.Map;

/**
 * Rows deleted (or, in a dry run, due) per rule, and past appointments kept only because the
 * statistics have not counted them yet; counts only, never content.
 */
public record AppointmentRetentionResult(
    boolean dryRun, Map<String, Long> counts, long heldForStatistics) {

  public AppointmentRetentionResult(boolean dryRun, Map<String, Long> counts) {
    this(dryRun, counts, 0);
  }

  public long total() {
    return counts.values().stream().mapToLong(Long::longValue).sum();
  }
}
