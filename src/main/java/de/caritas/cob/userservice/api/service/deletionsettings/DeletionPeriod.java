package de.caritas.cob.userservice.api.service.deletionsettings;

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/**
 * A deletion period as the "Löschen" card stores and shows it (ADR-049 D7): an ISO-8601 duration in
 * whole seconds, {@code PT0S} for "immediately", or {@code OFF} for "never delete automatically".
 *
 * @param duration the period; {@code null} means off
 */
public record DeletionPeriod(Duration duration) {

  static final String OFF_VALUE = "OFF";
  public static final DeletionPeriod OFF = new DeletionPeriod(null);

  public boolean isOff() {
    return duration == null;
  }

  /** Empty when the text is neither {@code OFF} nor a duration in whole seconds. */
  static Optional<DeletionPeriod> parse(String text) {
    if (OFF_VALUE.equals(text)) {
      return Optional.of(OFF);
    }
    if (text == null) {
      return Optional.empty();
    }
    try {
      var duration = Duration.parse(text);
      return duration.getNano() == 0 ? Optional.of(new DeletionPeriod(duration)) : Optional.empty();
    } catch (DateTimeParseException e) {
      return Optional.empty();
    }
  }

  /**
   * One notation per period, so the card and the log read the same: the largest of days, hours,
   * minutes and seconds that divides it without a rest.
   */
  public String format() {
    if (isOff()) {
      return OFF_VALUE;
    }
    var seconds = duration.toSeconds();
    if (seconds == 0) {
      return "PT0S";
    }
    if (seconds % 86_400 == 0) {
      return "P" + seconds / 86_400 + "D";
    }
    if (seconds % 3_600 == 0) {
      return "PT" + seconds / 3_600 + "H";
    }
    return seconds % 60 == 0 ? "PT" + seconds / 60 + "M" : "PT" + seconds + "S";
  }
}
