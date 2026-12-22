package de.caritas.cob.userservice.api.service.temporaryaccount;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.TemporaryAccountSettings;
import de.caritas.cob.userservice.api.port.out.TemporaryAccountSettingsRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class LiveChatEndPeriodTest {

  private final TemporaryAccountSettingsRepository repository =
      mock(TemporaryAccountSettingsRepository.class);

  @Test
  void usesTheDeploymentsPeriodUntilThePlatformAdminChoosesOne() {
    when(repository.findById(1L)).thenReturn(Optional.empty());
    assertThat(new LiveChatEndPeriod(repository, 360).minutes()).isEqualTo(360);

    when(repository.findById(1L)).thenReturn(Optional.of(TemporaryAccountSettings.defaults()));
    assertThat(new LiveChatEndPeriod(repository, 90).minutes()).isEqualTo(90);
  }

  @Test
  void usesTheChosenHours() {
    var settings = TemporaryAccountSettings.defaults();
    settings.setLiveChatEndAfterHours(3);
    when(repository.findById(1L)).thenReturn(Optional.of(settings));

    assertThat(new LiveChatEndPeriod(repository, 360).minutes()).isEqualTo(180);
  }
}
