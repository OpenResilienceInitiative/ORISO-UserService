package de.caritas.cob.userservice.api.port.out;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import org.springframework.data.domain.Pageable;

/**
 * Time filters applied in memory (ADR-042 §4, UserService#1880). Appointment times are stored
 * encrypted, so the database selects by counsellor, conversation, asker and status, and the times
 * are compared here. Retention keeps those sets small.
 */
public final class AppointmentTimeFilter {

  private AppointmentTimeFilter() {}

  /** Overlaps {@code [from, to)}: starts before {@code to} and ends after {@code from}. */
  public static <T> Predicate<T> overlaps(
      Function<T, Instant> start, Function<T, Instant> end, Instant from, Instant to) {
    return row -> start.apply(row).isBefore(to) && end.apply(row).isAfter(from);
  }

  /** Starts in {@code [from, to)}. */
  public static <T> Predicate<T> startsIn(Function<T, Instant> start, Instant from, Instant to) {
    return row -> !start.apply(row).isBefore(from) && start.apply(row).isBefore(to);
  }

  /** The rows that pass, by start (then id order as loaded), one page of them. */
  public static <T> List<T> select(
      List<T> rows, Predicate<T> filter, Function<T, Instant> start, Pageable pageable) {
    return page(
        rows.stream().filter(filter).sorted(Comparator.comparing(start)).toList(), pageable);
  }

  public static <T> List<T> page(List<T> sorted, Pageable pageable) {
    if (pageable == null || pageable.isUnpaged()) {
      return sorted;
    }
    return sorted.stream().skip(pageable.getOffset()).limit(pageable.getPageSize()).toList();
  }
}
