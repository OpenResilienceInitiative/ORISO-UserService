package de.caritas.cob.userservice.api.service.deletionsettings;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.service.deletionsettings.SettingTimeline.Until;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class SettingTimelineTest {

  private static final LocalDateTime SAVED = LocalDateTime.of(2026, 12, 22, 12, 0);
  private static final Duration TWO_DAYS = Duration.ofDays(2);

  @Test
  void theOldValueStaysForWhatStartedBeforeTheChange_andTheNewOneAppliesAfterIt() {
    var shortened = new SettingTimeline(List.of(new Until(SAVED, TWO_DAYS)), Duration.ZERO);

    assertThat(shortened.at(SAVED.minusSeconds(1))).contains(TWO_DAYS);
    assertThat(shortened.at(SAVED.plusSeconds(1))).contains(Duration.ZERO);
  }

  /** Both moments are stored in whole seconds, so their order within one second is unknown. */
  @Test
  void theLongerValueApplies_When_startAndChangeAreInTheSameSecond() {
    var shortened = new SettingTimeline(List.of(new Until(SAVED, TWO_DAYS)), Duration.ZERO);
    var extended = new SettingTimeline(List.of(new Until(SAVED, Duration.ZERO)), TWO_DAYS);
    var switchedOn = new SettingTimeline(List.of(new Until(SAVED, null)), Duration.ZERO);

    assertThat(shortened.at(SAVED)).contains(TWO_DAYS);
    assertThat(shortened.at(SAVED.plusNanos(900_000_000))).contains(TWO_DAYS);
    assertThat(extended.at(SAVED)).contains(TWO_DAYS);
    assertThat(switchedOn.at(SAVED)).isEmpty();
  }

  @Test
  void theLongestValueApplies_When_severalChangesAreInTheSecondOfTheStart() {
    var timeline =
        new SettingTimeline(
            List.of(
                new Until(SAVED, Duration.ofHours(1)),
                new Until(SAVED, TWO_DAYS),
                new Until(SAVED.plusHours(1), Duration.ZERO)),
            Duration.ofDays(9));

    assertThat(timeline.at(SAVED)).contains(TWO_DAYS);
  }
}
