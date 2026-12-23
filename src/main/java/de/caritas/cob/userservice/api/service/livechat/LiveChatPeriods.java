package de.caritas.cob.userservice.api.service.livechat;

import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingKey;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import java.time.Clock;
import java.time.LocalDateTime;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * The two Live Chat periods of the "Löschen" card (ADR-049 D7, ORISO-Admin#1366): when a forgotten
 * chat ends, and when an ended one is deleted.
 */
@Component
@RequiredArgsConstructor
public class LiveChatPeriods {

  private final @NonNull DeletionSettingsService settings;
  private final @NonNull Clock clock;

  /** From the end of a chat to its deletion. */
  public LiveChatSchedule deletion() {
    return schedule(DeletionSettingKey.LIVE_CHAT_RETENTION);
  }

  /** From the last status change of a running chat to its end. */
  public LiveChatSchedule end() {
    return schedule(DeletionSettingKey.LIVE_CHAT_END_AFTER);
  }

  private LiveChatSchedule schedule(DeletionSettingKey key) {
    // The moment before the values: a chat that ends while they are read is left to the next run.
    var now = LocalDateTime.now(clock);
    return new LiveChatSchedule(settings.timelineOf(key), now);
  }
}
