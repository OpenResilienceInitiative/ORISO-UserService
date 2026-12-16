package de.caritas.cob.userservice.api.workflow.appointmentkeyrotation.scheduler;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.service.appointmentcrypto.AppointmentKeyring;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** {@code rotate-before} is checked at start, not at the first nightly run (UserService#1880). */
class AppointmentKeyRotationSchedulerTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-07T04:00:00Z"), ZoneOffset.UTC);

  private final AppointmentKeyring keyring = mock(AppointmentKeyring.class);
  private final ScheduledTaskClaimService claims = mock(ScheduledTaskClaimService.class);

  @Test
  void aMalformedRotateBeforeShouldStopTheStart() {
    assertThatThrownBy(() -> scheduler("yesterday"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("rotate-before");
  }

  @Test
  void aRotateBeforeInTheFutureShouldStopTheStart() {
    assertThatThrownBy(() -> scheduler("2026-12-08T00:00:00Z"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("future");
  }

  @Test
  void anEmptyOrPastRotateBeforeShouldBeAccepted() {
    assertThatCode(() -> scheduler("")).doesNotThrowAnyException();
    assertThatCode(() -> scheduler("2026-12-06T12:00:00Z")).doesNotThrowAnyException();
  }

  @Test
  void aRunShouldRewrapUnderTheCurrentMasterKeyBeforeRotating() {
    when(claims.tryClaim(any(), any())).thenReturn(true);

    scheduler("2026-12-06T12:00:00Z").rotateDueKeys();

    var order = inOrder(keyring);
    order.verify(keyring).rewrapUnderCurrentMasterKey();
    order
        .verify(keyring)
        .rotateDue(
            eq(Instant.parse("2026-12-07T04:00:00Z")),
            eq(Duration.ofDays(365)),
            eq(Instant.parse("2026-12-06T12:00:00Z")));
  }

  @Test
  void aRunWithoutTheClaimShouldTouchNoKey() {
    when(claims.tryClaim(any(), any())).thenReturn(false);

    scheduler("").rotateDueKeys();

    verifyNoInteractions(keyring);
  }

  @Test
  void aFailingRewrapShouldNotStopTheRotation() {
    when(claims.tryClaim(any(), any())).thenReturn(true);
    when(keyring.rewrapUnderCurrentMasterKey()).thenThrow(new IllegalStateException("db gone"));

    assertThatCode(() -> scheduler("").rotateDueKeys()).doesNotThrowAnyException();

    verify(keyring)
        .rotateDue(eq(Instant.parse("2026-12-07T04:00:00Z")), eq(Duration.ofDays(365)), eq(null));
  }

  private AppointmentKeyRotationScheduler scheduler(String rotateBefore) {
    return new AppointmentKeyRotationScheduler(
        keyring, claims, CLOCK, Duration.ofDays(365), rotateBefore);
  }
}
