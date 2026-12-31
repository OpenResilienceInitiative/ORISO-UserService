package de.caritas.cob.userservice.api.service.donotdisturb;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.UserDoNotDisturb;
import de.caritas.cob.userservice.api.port.out.UserDoNotDisturbRepository;
import de.caritas.cob.userservice.api.testutil.NonUtcDefaultZone;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Global per-user Do-Not-Disturb: active while {@code dndUntil} is in the future, auto-reverts when
 * it passes (no cleanup job).
 */
@ExtendWith(MockitoExtension.class)
class DoNotDisturbServiceTest {

  private static final String USER = "user-1";

  // Five hours ahead of UTC, the zone the app sends dndUntil in.
  @RegisterExtension final NonUtcDefaultZone zone = new NonUtcDefaultZone("Etc/GMT-5");

  @InjectMocks private DoNotDisturbService service;
  @Mock private UserDoNotDisturbRepository repository;

  @Test
  void isInDoNotDisturb_true_whenDndUntilInFuture() {
    when(repository.findByUserId(USER))
        .thenReturn(
            Optional.of(
                UserDoNotDisturb.builder().userId(USER).dndUntil(nowInUtc().plusHours(1)).build()));
    assertThat(service.isInDoNotDisturb(USER)).isTrue();
  }

  @Test
  void isInDoNotDisturb_false_whenDndUntilInPast_autoReverts() {
    when(repository.findByUserId(USER))
        .thenReturn(
            Optional.of(
                UserDoNotDisturb.builder()
                    .userId(USER)
                    .dndUntil(nowInUtc().minusMinutes(1))
                    .build()));
    assertThat(service.isInDoNotDisturb(USER)).isFalse();
  }

  @Test
  void isInDoNotDisturb_false_whenNoRecord() {
    when(repository.findByUserId(USER)).thenReturn(Optional.empty());
    assertThat(service.isInDoNotDisturb(USER)).isFalse();
  }

  @Test
  void isInDoNotDisturb_false_whenDndUntilNull() {
    when(repository.findByUserId(USER))
        .thenReturn(Optional.of(UserDoNotDisturb.builder().userId(USER).dndUntil(null).build()));
    assertThat(service.isInDoNotDisturb(USER)).isFalse();
  }

  @Test
  void isInDoNotDisturb_false_whenUserIdBlank() {
    assertThat(service.isInDoNotDisturb(null)).isFalse();
    assertThat(service.isInDoNotDisturb(" ")).isFalse();
  }

  @Test
  void getDndUntil_returnsStoredValue() {
    var until = nowInUtc().plusHours(2);
    when(repository.findByUserId(USER))
        .thenReturn(Optional.of(UserDoNotDisturb.builder().userId(USER).dndUntil(until).build()));
    assertThat(service.getDndUntil(USER)).isEqualTo(until);
  }

  @Test
  void setDndUntil_upsertsRecord() {
    when(repository.findByUserId(USER)).thenReturn(Optional.empty());
    var until = nowInUtc().plusHours(8);

    service.setDndUntil(USER, until);

    verify(repository).save(any(UserDoNotDisturb.class));
  }

  @Test
  void clear_setsDndUntilNull() {
    when(repository.findByUserId(USER))
        .thenReturn(
            Optional.of(
                UserDoNotDisturb.builder().userId(USER).dndUntil(nowInUtc().plusHours(1)).build()));

    service.clear(USER);

    verify(repository).save(any(UserDoNotDisturb.class));
  }
}
