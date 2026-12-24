package de.caritas.cob.userservice.api.service.temporaryaccount;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.TemporaryAccountSettings;
import de.caritas.cob.userservice.api.port.out.TemporaryAccountSettingsRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class LiveChatRetentionPeriodTest {

  private final TemporaryAccountSettingsRepository repository =
      mock(TemporaryAccountSettingsRepository.class);

  @Test
  void usesTheDeploymentsPeriodUntilThePlatformAdminChoosesOne() {
    when(repository.findById(1L)).thenReturn(Optional.empty());
    assertThat(new LiveChatRetentionPeriod(repository, 2820).minutes()).isEqualTo(2820);

    when(repository.findById(1L)).thenReturn(Optional.of(TemporaryAccountSettings.defaults()));
    assertThat(new LiveChatRetentionPeriod(repository, 1200).minutes()).isEqualTo(1200);
  }

  @Test
  void takesOffTheHourUntilTheNextRunSoTheChosenPeriodIsTheLatestDeletion() {
    var settings = TemporaryAccountSettings.defaults();
    settings.setLiveChatRetentionHours(24);
    when(repository.findById(1L)).thenReturn(Optional.of(settings));

    assertThat(new LiveChatRetentionPeriod(repository, 2820).minutes()).isEqualTo(23 * 60);
  }

  @Test
  void tellsTheEffectiveHours() {
    var period = new LiveChatRetentionPeriod(repository, 2820);

    assertThat(period.effectiveHours(TemporaryAccountSettings.defaults())).isEqualTo(48);
  }
}
