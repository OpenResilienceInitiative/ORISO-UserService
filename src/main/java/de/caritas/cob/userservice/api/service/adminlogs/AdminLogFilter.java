package de.caritas.cob.userservice.api.service.adminlogs;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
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
 * <p>Times in the log tables are stored in UTC ({@code Clock.systemUTC()}), so the bounds are kept
 * as UTC wall-clock values:
 *
 * <ul>
 *   <li>A plain date ({@code 2026-12-02}) is a whole calendar day in Europe/Berlin, the zone the
 *       admins work in. {@code from} starts at that day's 00:00, {@code to} includes the whole day.
 *   <li>An ISO-8601 instant with offset ({@code 2026-12-02T08:00:00Z}) is exact. Both ends are
 *       inclusive to the second (the columns hold whole seconds).
 * </ul>
 *
 * Tenant and agency only ever narrow the caller's reach, see {@link AdminLogScope}.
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
    LocalDateTime start = isBlank(from) ? null : lowerBound(from.trim());
    LocalDateTime end = isBlank(to) ? null : upperBoundExclusive(to.trim());
    if (start != null && end != null && !start.isBefore(end)) {
      throw new BadRequestException("Log filter 'from' lies after 'to'");
    }
    return new AdminLogFilter(start, end, tenantId, agencyId, typesOf(types, allowedTypes));
  }

  private static LocalDateTime lowerBound(String value) {
    LocalDate day = tryDate(value);
    if (day != null) {
      return utc(day.atStartOfDay(ADMIN_ZONE).toInstant());
    }
    Instant instant = instant(value, "from");
    Instant second = instant.truncatedTo(ChronoUnit.SECONDS);
    // A stored whole second before the instant is no longer "from" it.
    return utc(second.equals(instant) ? second : second.plusSeconds(1));
  }

  private static LocalDateTime upperBoundExclusive(String value) {
    LocalDate day = tryDate(value);
    if (day != null) {
      return utc(day.plusDays(1).atStartOfDay(ADMIN_ZONE).toInstant());
    }
    return utc(instant(value, "to").truncatedTo(ChronoUnit.SECONDS).plusSeconds(1));
  }

  private static LocalDate tryDate(String value) {
    try {
      return LocalDate.parse(value);
    } catch (DateTimeParseException notADate) {
      return null;
    }
  }

  private static Instant instant(String value, String name) {
    try {
      return OffsetDateTime.parse(value).toInstant();
    } catch (DateTimeParseException unreadable) {
      throw new BadRequestException(
          "Log filter '" + name + "' must be an ISO date or an ISO instant with offset");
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
