package de.caritas.cob.userservice.api.service.livechat;

import de.caritas.cob.userservice.api.service.deletionsettings.SettingTimeline;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/**
 * One Live Chat period as one run or one request sees it: the stored values and the moment of the
 * reading. Selection and the check under locks use the same instance, so both decide the same way.
 */
public final class LiveChatSchedule {

  /**
   * The jobs run every minute. A chat is due one run early, so that the period is the latest moment
   * and not the earliest.
   */
  static final Duration JOB_INTERVAL = Duration.ofMinutes(1);

  private final SettingTimeline periods;
  private final LocalDateTime now;

  public LiveChatSchedule(SettingTimeline periods, LocalDateTime now) {
    this.periods = periods;
    this.now = now;
  }

  /**
   * Whether the period that began at {@code start} (the last status change) is over. A period that
   * began in the second of the reading or later is left to the next run: the values may have
   * changed since, and the database stores the start in whole seconds.
   */
  public boolean isDue(LocalDateTime start) {
    if (start != null && !start.isBefore(now.truncatedTo(ChronoUnit.SECONDS))) {
      return false;
    }
    return endOf(start).filter(end -> !end.minus(JOB_INTERVAL).isAfter(now)).isPresent();
  }

  /** The promised latest moment for a period that begins at {@code start}. */
  public Optional<LocalDateTime> endOf(LocalDateTime start) {
    return start == null ? Optional.empty() : periods.at(start).map(start::plus);
  }
}
