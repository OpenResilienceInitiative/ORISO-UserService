package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.controller.DeletionSettingsController.UpdateDTO;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.service.deletionsettings.ConfigurationChangeService;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService.Change;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * ADR-049: how a save that loses against a concurrent save answers. The real lock conflict (two
 * first saves of a missing row deadlocking) cannot be produced reliably on H2, so the mapping is
 * tested here, on the controller alone.
 */
@ExtendWith(MockitoExtension.class)
class DeletionSettingsControllerTest {

  @Mock private AuthenticatedUser authenticatedUser;
  @Mock private DeletionSettingsService deletionSettingsService;
  @Mock private ConfigurationChangeService configurationChangeService;

  private DeletionSettingsController controller;

  private final UpdateDTO update =
      new UpdateDTO(List.of(new Change("deletion.chatType.MAIL.readWindow", "P7D")), null);

  @BeforeEach
  void setUp() {
    controller =
        new DeletionSettingsController(
            authenticatedUser, deletionSettingsService, configurationChangeService);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
  }

  @Test
  void update_answers409_whenTheSaveLostALockAgainstAConcurrentSave() {
    when(deletionSettingsService.update(any(), any()))
        .thenThrow(new CannotAcquireLockException("deadlock"));

    var thrown =
        catchThrowableOfType(
            ResponseStatusException.class, () -> controller.updateDeletionSettings(update));

    assertThat(thrown.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(thrown.getReason()).isEqualTo("Reload the current settings before saving");
  }

  @Test
  void update_answers409_forAnyPessimisticLockingFailure() {
    when(deletionSettingsService.update(any(), any()))
        .thenThrow(new PessimisticLockingFailureException("lock wait timeout"));

    var thrown =
        catchThrowableOfType(
            ResponseStatusException.class, () -> controller.updateDeletionSettings(update));

    assertThat(thrown.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(thrown.getReason()).isEqualTo("Reload the current settings before saving");
  }
}
