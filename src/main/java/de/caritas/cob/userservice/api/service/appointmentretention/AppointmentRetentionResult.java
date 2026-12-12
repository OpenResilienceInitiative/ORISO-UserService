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

  /** Name suffix of the rules that delete appointments the statistics have not counted. */
  public static final String UNCOUNTED = ".uncounted";

  /**
   * Appointments deleted (or due) without being counted in the statistics: their counts are lost.
   */
  public long uncounted() {
    return counts.entrySet().stream()
        .filter(entry -> entry.getKey().endsWith(UNCOUNTED))
        .mapToLong(Map.Entry::getValue)
        .sum();
  }

  public long total() {
    return counts.values().stream().mapToLong(Long::longValue).sum();
  }
}
