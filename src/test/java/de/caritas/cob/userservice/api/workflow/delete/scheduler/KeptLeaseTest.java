package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService.ClaimLease;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Review of ORISO-UserService#2025: no other run may take over while a step still works. */
class KeptLeaseTest {

  private static final Duration DURATION = Duration.ofSeconds(1);

  private final ScheduledTaskClaimService claims = mock(ScheduledTaskClaimService.class);

  /** The lease as the database keeps it: only its current version can be renewed, in time. */
  private final AtomicReference<ClaimLease> stored = new AtomicReference<>(leaseFor(DURATION));

  @Test
  void aStepLongerThanTheLeaseKeepsIt() throws InterruptedException {
    givenTheStoredLease();
    var first = stored.get();

    try (var lease = new KeptLease(claims, first, DURATION)) {
      assertThat(lease.isStillHeld()).isTrue();
      Thread.sleep(DURATION.multipliedBy(2));

      assertThat(LocalDateTime.now()).isAfter(first.claimedUntil());
      assertThat(stored.get().claimedUntil()).isAfter(LocalDateTime.now());
      assertThat(lease.isStillHeld()).isTrue();
    }

    verify(claims).release(stored.get());
  }

  @Test
  void aLeaseLostDuringAStepIsNotAskedForAgain() {
    var first = stored.get();
    when(claims.renew(any(), any())).thenReturn(Optional.empty());

    try (var lease = new KeptLease(claims, first, Duration.ofMillis(80))) {
      verify(claims, timeout(2000)).renew(first, Duration.ofMillis(80));

      assertThat(lease.isStillHeld()).isFalse();
    }

    verify(claims).renew(any(), any());
    // Its own version only, never the lease of the run that took over.
    verify(claims).release(first);
  }

  @Test
  void aStepThatHangsForGoodLosesTheLeaseInTheEnd() throws InterruptedException {
    when(claims.renew(any(), any())).thenAnswer(call -> Optional.of(call.getArgument(0)));

    try (var lease = new KeptLease(claims, stored.get(), Duration.ofMillis(20))) {
      Thread.sleep(1500);

      verify(claims, atMost(4 * KeptLease.LONGEST_STEP_IN_LEASES)).renew(any(), any());
    }
  }

  @Test
  void aFailedRenewalIsTriedAgain() {
    var duration = Duration.ofMillis(200);
    var renewed = leaseFor(Duration.ofHours(1));
    when(claims.renew(any(), eq(duration)))
        .thenThrow(new IllegalStateException("database away"))
        .thenReturn(Optional.of(renewed));

    try (var lease = new KeptLease(claims, stored.get(), duration)) {
      verify(claims, timeout(2000).atLeast(2)).renew(any(), eq(duration));
      assertThat(lease.isStillHeld()).isTrue();
    }

    verify(claims).release(renewed);
    verify(claims, never()).release(stored.get());
  }

  private void givenTheStoredLease() {
    when(claims.renew(any(), any()))
        .thenAnswer(
            call -> {
              var current = stored.get();
              if (!current.equals(call.getArgument(0))
                  || !current.claimedUntil().isAfter(LocalDateTime.now())) {
                return Optional.empty();
              }
              stored.set(leaseFor(call.getArgument(1)));
              return Optional.of(stored.get());
            });
  }

  private static ClaimLease leaseFor(Duration duration) {
    return new ClaimLease("task", LocalDateTime.now().plus(duration));
  }
}
