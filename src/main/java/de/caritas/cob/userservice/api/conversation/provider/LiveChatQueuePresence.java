package de.caritas.cob.userservice.api.conversation.provider;

import de.caritas.cob.userservice.api.adapters.web.dto.LiveChatQueuePresenceDTO;
import java.time.Duration;
import java.time.LocalDateTime;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * What a counsellor sees of a waiting live-chat guest (Staging demo, Dec 2026): awake, or asleep
 * with the time their place is still held. One time for both sides: the same window decides when
 * the entry leaves the queue.
 */
@Component
public class LiveChatQueuePresence {

  private final long holdSeconds;
  private final long asleepAfterSeconds;

  public LiveChatQueuePresence(
      @Value("${live.chat.queue.activePeriodMinutes:15}") long holdMinutes,
      @Value("${live.chat.queue.asleepAfterSeconds:15}") long asleepAfterSeconds) {
    this.holdSeconds = holdMinutes * 60;
    this.asleepAfterSeconds = asleepAfterSeconds;
  }

  /** Entries silent since before this moment have lost their place. */
  public LocalDateTime holdCutoff(LocalDateTime now) {
    return now.minusSeconds(holdSeconds);
  }

  /**
   * @param lastSeen the guest's last stored sign of life (the session's updateDate, UTC)
   * @param now the current moment in UTC
   * @return null when there is no sign of life at all
   */
  public LiveChatQueuePresenceDTO of(LocalDateTime lastSeen, LocalDateTime now) {
    if (lastSeen == null || now == null) {
      return null;
    }
    long silentSeconds = Math.max(0, Duration.between(lastSeen, now).getSeconds());
    long left = Math.max(0, holdSeconds - silentSeconds);
    return new LiveChatQueuePresenceDTO()
        .asleep(lastSeen.isBefore(now.minusSeconds(asleepAfterSeconds)))
        .secondsUntilRemoved((int) left);
  }
}
