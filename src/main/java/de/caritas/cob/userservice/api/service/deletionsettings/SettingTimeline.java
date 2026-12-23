package de.caritas.cob.userservice.api.service.deletionsettings;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Which value of a deletion setting applied when. A change affects only what starts after it was
 * saved (ADR-049 D2), so a job asks for the value at the start of the period it applies.
 */
public final class SettingTimeline {

  /** The value that applied until {@code changedAt}; a null duration means "off". */
  record Until(LocalDateTime changedAt, Duration value) {}

  private final List<Until> past;
  private final Duration current;

  /**
   * @param past the replaced values, oldest first
   * @param current the value that applies now; null means "off"
   */
  SettingTimeline(List<Until> past, Duration current) {
    this.past = List.copyOf(past);
    this.current = current;
  }

  /** A setting that never changed. */
  public static SettingTimeline always(Duration value) {
    return new SettingTimeline(List.of(), value);
  }

  /**
   * The value for something that started at {@code start}; empty when it was off then. Starts and
   * changes are stored in whole seconds. Within one second their order is unknown, and the longer
   * value applies: a deletion cannot be undone.
   */
  public Optional<Duration> at(LocalDateTime start) {
    var second = start.truncatedTo(ChronoUnit.SECONDS);
    var candidates = new ArrayList<Duration>();
    for (var until : past) {
      var changed = until.changedAt().truncatedTo(ChronoUnit.SECONDS);
      if (!changed.isBefore(second)) {
        candidates.add(until.value());
      }
      if (changed.isAfter(second)) {
        return longest(candidates);
      }
    }
    candidates.add(current);
    return longest(candidates);
  }

  /** "Off" is the longest of all. */
  private static Optional<Duration> longest(List<Duration> values) {
    return values.contains(null) ? Optional.empty() : values.stream().max(Duration::compareTo);
  }
}
