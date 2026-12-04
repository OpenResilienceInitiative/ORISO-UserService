package de.caritas.cob.userservice.api.conversation.provider;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

/** What the counsellor sees of a waiting guest: awake or asleep, and how long the place is held. */
class LiveChatQueuePresenceTest {

  private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 3, 12, 0, 0);
  private final LiveChatQueuePresence presence = new LiveChatQueuePresence(15, 15);

  @Test
  void aGuestSeenSecondsAgoIsAwake() {
    var dto = presence.of(NOW.minusSeconds(5), NOW);
    assertThat(dto.getAsleep(), is(false));
    assertThat(dto.getSecondsUntilRemoved(), is(15 * 60 - 5));
  }

  @Test
  void aGuestSilentForLongerThanFifteenSecondsIsAsleep_withTheTimeLeft() {
    var dto = presence.of(NOW.minusSeconds(40), NOW);
    assertThat(dto.getAsleep(), is(true));
    assertThat(dto.getSecondsUntilRemoved(), is(15 * 60 - 40));
  }

  @Test
  void onlyGuestsSilentForMoreThanTheExactThresholdAreAsleep() {
    assertThat(presence.of(NOW.minusSeconds(15), NOW).getAsleep(), is(false));
    assertThat(presence.of(NOW.minusSeconds(15).minusNanos(1), NOW).getAsleep(), is(true));
  }

  @Test
  void theCountdownNeverGoesBelowZero() {
    assertThat(presence.of(NOW.minusMinutes(20), NOW).getSecondsUntilRemoved(), is(0));
  }

  @Test
  void noSignOfLifeAtAllGivesNoPresence() {
    assertThat(presence.of(null, NOW), is(nullValue()));
  }
}
