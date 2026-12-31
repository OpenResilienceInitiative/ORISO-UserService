package de.caritas.cob.userservice.api.service.livechat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.service.deletionsettings.SettingTimeline;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class LiveChatPeriodsTest {

  private static final Instant BEFORE_READING = Instant.parse("2026-12-22T12:00:00Z");

  @Test
  void leavesAChatToTheNextRun_When_itEndedWhileTheValuesWereRead() {
    var time = new AtomicReference<>(BEFORE_READING);
    var clock = mock(Clock.class);
    when(clock.instant()).thenAnswer(call -> time.get());
    when(clock.getZone()).thenReturn(ZoneOffset.UTC);
    var settings = mock(DeletionSettingsService.class);
    when(settings.timelineOf(any()))
        .thenAnswer(
            call -> {
              time.set(BEFORE_READING.plusSeconds(5));
              return SettingTimeline.always(Duration.ZERO);
            });

    var schedule = new LiveChatPeriods(settings, clock).deletion();

    // An admin may have raised the period after the reading and before this chat ended.
    var endedWhileReading = LocalDateTime.ofInstant(BEFORE_READING.plusSeconds(2), ZoneOffset.UTC);
    assertThat(schedule.isDue(endedWhileReading)).isFalse();
  }
}
