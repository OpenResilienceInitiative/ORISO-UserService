package de.caritas.cob.userservice.api.service.livechat;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.service.deletionsettings.SettingTimeline;
import java.time.Duration;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class LiveChatScheduleTest {

  private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 22, 12, 0);

  private final LiveChatSchedule schedule =
      new LiveChatSchedule(SettingTimeline.always(Duration.ofHours(48)), NOW);

  @Test
  void isDueOneRunBeforeThePromisedMoment() {
    assertThat(schedule.isDue(NOW.minusHours(48).plusMinutes(1))).isTrue();
    assertThat(schedule.isDue(NOW.minusHours(48).plusMinutes(1).plusSeconds(1))).isFalse();
  }

  @Test
  void isDueInTheNextRun_When_thePeriodIsImmediately() {
    var immediately = new LiveChatSchedule(SettingTimeline.always(Duration.ZERO), NOW);

    assertThat(immediately.isDue(NOW.minusSeconds(1))).isTrue();
  }

  @Test
  void leavesAChatOfTheSameSecondToTheNextRun_becauseTheValueMayJustHaveChanged() {
    var immediately =
        new LiveChatSchedule(SettingTimeline.always(Duration.ZERO), NOW.plusNanos(400_000_000));

    // The database stores whole seconds: this chat may have ended after the values were read.
    assertThat(immediately.isDue(NOW)).isFalse();
    assertThat(immediately.isDue(NOW.plusSeconds(1))).isFalse();
  }

  @Test
  void isNeverDue_When_offOrWithoutAStart() {
    var off = new LiveChatSchedule(SettingTimeline.always(null), NOW);

    assertThat(off.isDue(NOW.minusYears(1))).isFalse();
    assertThat(off.endOf(NOW)).isEmpty();
    assertThat(schedule.isDue(null)).isFalse();
  }

  @Test
  void tellsTheLatestMoment() {
    assertThat(schedule.endOf(NOW)).contains(NOW.plusHours(48));
  }
}
