package de.caritas.cob.userservice.api.service.appointmentretention;

import java.util.Map;

/** Rows deleted (or, in a dry run, due) per rule; counts only, never content. */
public record AppointmentRetentionResult(boolean dryRun, Map<String, Long> counts) {

  public long total() {
    return counts.values().stream().mapToLong(Long::longValue).sum();
  }
}
