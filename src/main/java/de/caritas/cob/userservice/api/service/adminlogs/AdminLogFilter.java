package de.caritas.cob.userservice.api.service.adminlogs;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The filters every admin log offers (ORISO-Admin#1368): Von/Bis, Träger, Beratungsstelle, Typ.
 *
 * <p>Bounds are compared with the stored values as UTC wall-clock times. That is an assumption, not
 * a guarantee: {@code case_handover_request.created_at} is written from the UTC {@code Clock} bean,
 * but {@code session_supervisor.added_date}/{@code removed_date} are written with {@code
 * LocalDateTime.now()} (JVM default zone; {@code SessionSupervisorFacade}, {@code
 * MembersOnlyRevocation}). Neither the Dockerfile nor the properties set a zone, so containers run
 * in UTC; a {@code TZ} override in the deployment would shift supervision bounds by its offset.
 * Follow-up: write those columns from a UTC {@code Clock}.
 *
 * <ul>
 *   <li>A plain date ({@code 2026-12-02}) is a whole calendar day in Europe/Berlin, the zone the
 *       admins work in. {@code from} starts at that day's 00:00, {@code to} includes the whole day.
 *   <li>An ISO-8601 instant with offset ({@code 2026-12-02T08:00:00.5Z}) is exact as {@code from}.
 *       As {@code to} the whole second it names stays in.
 *   <li>Years outside 1970 to 9999 and anything unreadable answer 400.
 * </ul>
 *
 * Tenant and agency only ever narrow the caller's reach (see {@code AdminLogScope} where a log uses
 * it).
 *
 * @param from first stored time to keep, or {@code null}
 * @param toExclusive first stored time no longer kept, or {@code null}
 * @param tenantId requested Träger, or {@code null}
 * @param agencyId requested Beratungsstelle, or {@code null}
 * @param types requested types (upper case); empty keeps all
 */
public record AdminLogFilter(
    LocalDateTime from,
    LocalDateTime toExclusive,
    Long tenantId,
    Long agencyId,
    Set<String> types) {

  /** Dates outside these years are refused (400), never passed on to the database. */
  static final int MIN_YEAR = 1970;

  static final int MAX_YEAR = 9999;

  /** The zone a plain date is read in. */
  public static final ZoneId ADMIN_ZONE = ZoneId.of("Europe/Berlin");

  public AdminLogFilter {
    types = types == null ? Set.of() : Set.copyOf(types);
  }

  public static AdminLogFilter none() {
    return new AdminLogFilter(null, null, null, null, Set.of());
  }

  /**
   * @param types repeated and/or comma-separated values, case-insensitive
   * @param allowedTypes the values this log knows
   * @throws BadRequestException for an unreadable date, {@code from} after {@code to}, or an
   *     unknown type
   */
  public static AdminLogFilter of(
      String from,
      String to,
      Long tenantId,
      Long agencyId,
      Collection<String> types,
      Set<String> allowedTypes) {
    Bound lower = isBlank(from) ? null : bound(from.trim(), "from");
    Bound upper = isBlank(to) ? null : bound(to.trim(), "to");
    LocalDateTime start = lower == null ? null : lower.start();
    LocalDateTime end = upper == null ? null : upper.endExclusive();
    // Compare what was asked for, not the widened bounds: a sub-second window is fine, a "from"
    // later than "to" is not, even within one second.
    if (lower != null && upper != null && lower.start().isAfter(upper.lastIncluded())) {
      throw new BadRequestException("Log filter 'from' lies after 'to'");
    }
    return new AdminLogFilter(start, end, tenantId, agencyId, typesOf(types, allowedTypes));
  }

  /**
   * One parsed bound in stored (UTC) time.
   *
   * @param start the first stored time it covers
   * @param lastIncluded the last point it names itself (end of the day, or the instant)
   * @param endExclusive the first stored time no longer covered as an upper bound
   */
  private record Bound(
      LocalDateTime start, LocalDateTime lastIncluded, LocalDateTime endExclusive) {}

  private static Bound bound(String value, String name) {
    try {
      LocalDate day = tryDate(value);
      if (day != null) {
        requireYear(day.getYear(), name);
        LocalDateTime start = utc(day.atStartOfDay(ADMIN_ZONE).toInstant());
        LocalDateTime next = utc(day.plusDays(1).atStartOfDay(ADMIN_ZONE).toInstant());
        return new Bound(start, next.minusNanos(1), next);
      }
      OffsetDateTime parsed = OffsetDateTime.parse(value);
      requireYear(parsed.getYear(), name);
      Instant instant = parsed.toInstant();
      requireYear(instant.atOffset(ZoneOffset.UTC).getYear(), name);
      // Exact (the columns hold microseconds); as an upper bound the whole second stays in.
      LocalDateTime endExclusive = utc(instant.truncatedTo(ChronoUnit.SECONDS).plusSeconds(1));
      if ("to".equals(name)) {
        // The bound sent to the database stays within the allowed years too.
        requireYear(endExclusive.getYear(), name);
      }
      return new Bound(utc(instant), utc(instant), endExclusive);
    } catch (BadRequestException refused) {
      throw refused;
    } catch (DateTimeException unreadable) {
      throw new BadRequestException(
          "Log filter '" + name + "' must be an ISO date or an ISO instant with offset");
    }
  }

  private static void requireYear(int year, String name) {
    if (year < MIN_YEAR || year > MAX_YEAR) {
      throw new BadRequestException(
          "Log filter '" + name + "' must lie between " + MIN_YEAR + " and " + MAX_YEAR);
    }
  }

  private static LocalDate tryDate(String value) {
    try {
      return LocalDate.parse(value);
    } catch (DateTimeParseException notADate) {
      return null;
    }
  }

  private static LocalDateTime utc(Instant instant) {
    return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  private static Set<String> typesOf(Collection<String> values, Set<String> allowedTypes) {
    if (values == null) {
      return Set.of();
    }
    Set<String> types =
        values.stream()
            .filter(Objects::nonNull)
            .flatMap(value -> Arrays.stream(value.split(",")))
            .map(String::trim)
            .filter(value -> !value.isEmpty())
            .map(value -> value.toUpperCase(Locale.ROOT))
            .collect(Collectors.toUnmodifiableSet());
    if (!allowedTypes.containsAll(types)) {
      throw new BadRequestException("Unknown log type; allowed: " + allowedTypes);
    }
    return types;
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
