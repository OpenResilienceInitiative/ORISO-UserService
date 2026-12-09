package de.caritas.cob.userservice.api.service.appointmentretention;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class AppointmentRetentionServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-07T03:40:00Z");
  private static final ScheduledTaskClaimService.ClaimLease LEASE =
      new ScheduledTaskClaimService.ClaimLease(
          AppointmentRetentionService.TASK_NAME, LocalDateTime.parse("2026-12-07T05:40:00"));

  @Mock private AppointmentRetentionPurger purger;
  @Mock private ScheduledTaskClaimService claims;

  private AppointmentRetentionService service;

  @BeforeEach
  void setUp() {
    service = new AppointmentRetentionService(purger, claims, Clock.fixed(NOW, ZoneOffset.UTC));
    ReflectionTestUtils.setField(service, "enabled", true);
    ReflectionTestUtils.setField(service, "dryRun", true);
    ReflectionTestUtils.setField(service, "batchSize", 500);
    ReflectionTestUtils.setField(service, "claimDuration", Duration.ofHours(2));
    for (var field : new String[] {"tookPlace", "colleagueAppointment", "occurrenceState"}) {
      ReflectionTestUtils.setField(service, field, Duration.ofDays(90));
    }
    for (var field :
        new String[] {
          "cancelledOrDeclined",
          "noticePendingExtra",
          "moveProposalDecided",
          "blocker",
          "mailOutbox"
        }) {
      ReflectionTestUtils.setField(service, field, Duration.ofDays(30));
    }
    ReflectionTestUtils.setField(service, "statisticsGrace", Duration.ofDays(7));
    ReflectionTestUtils.setField(service, "uncountedCap", Duration.ofDays(30));
  }

  @Test
  void theConfiguredPeriodsShouldBeTheDefaultsOfAdr042() {
    assertThat(service.periods()).isEqualTo(AppointmentRetentionPeriods.defaults());
  }

  /** Each configured field lands in its own period: a swap of two would fail here (review). */
  @Test
  void eachConfiguredPeriodShouldReachItsOwnComponent() {
    var fields =
        new String[] {
          "tookPlace",
          "cancelledOrDeclined",
          "noticePendingExtra",
          "moveProposalDecided",
          "colleagueAppointment",
          "blocker",
          "mailOutbox",
          "occurrenceState",
          "statisticsGrace",
          "uncountedCap"
        };
    for (int i = 0; i < fields.length; i++) {
      ReflectionTestUtils.setField(service, fields[i], Duration.ofDays(i + 1L));
    }

    assertThat(service.periods())
        .isEqualTo(
            new AppointmentRetentionPeriods(
                Duration.ofDays(1),
                Duration.ofDays(2),
                Duration.ofDays(3),
                Duration.ofDays(4),
                Duration.ofDays(5),
                Duration.ofDays(6),
                Duration.ofDays(7),
                Duration.ofDays(8),
                Duration.ofDays(9),
                Duration.ofDays(10)));
  }

  @Test
  void runOnceShouldPurgeWithTheConfiguredModeWhenItHoldsTheClaim() {
    when(claims.tryClaimLease(eq(AppointmentRetentionService.TASK_NAME), any()))
        .thenReturn(Optional.of(LEASE));
    when(purger.purge(NOW, AppointmentRetentionPeriods.defaults(), true, 500))
        .thenReturn(new AppointmentRetentionResult(true, Map.of("calendar_blocker", 3L)));

    var result = service.runOnce("daily");

    assertThat(result).hasValueSatisfying(r -> assertThat(r.total()).isEqualTo(3L));
    verify(claims).release(LEASE);
  }

  @Test
  void theStartUpRunShouldPurgeEvenWhileAnotherInstanceHoldsTheClaim() {
    // After a restore every replica deletes before it takes traffic; the deletes are idempotent.
    when(purger.purge(any(), any(), anyBoolean(), anyInt()))
        .thenReturn(new AppointmentRetentionResult(true, Map.of()));

    assertThat(service.runAtStartUp()).isPresent();
    verifyNoInteractions(claims);
  }

  /** A failed purge still frees the claim, and a failed release does not hide the purge failure. */
  @Test
  void aFailedPurgeShouldReleaseTheClaimAndKeepAFailedReleaseAsSuppressed() {
    when(claims.tryClaimLease(eq(AppointmentRetentionService.TASK_NAME), any()))
        .thenReturn(Optional.of(LEASE));
    var purgeFailure = new IllegalStateException("purge failed");
    var releaseFailure = new IllegalStateException("release failed");
    when(purger.purge(any(), any(), anyBoolean(), anyInt())).thenThrow(purgeFailure);
    doThrow(releaseFailure).when(claims).release(LEASE);

    assertThatThrownBy(() -> service.runOnce("daily"))
        .isSameAs(purgeFailure)
        .satisfies(e -> assertThat(e.getSuppressed()).containsExactly(releaseFailure));
  }

  @Test
  void aClaimDurationThatIsNotPositiveShouldStopTheStart() {
    for (var duration : new Duration[] {null, Duration.ZERO, Duration.ofMinutes(-1)}) {
      ReflectionTestUtils.setField(service, "claimDuration", duration);

      assertThatThrownBy(service::checkPeriods)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("claim-duration");
    }
  }

  @Test
  void aBatchSizeThatIsNotPositiveShouldStopTheStart() {
    ReflectionTestUtils.setField(service, "batchSize", 0);

    assertThatThrownBy(service::checkPeriods)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("batch-size");
  }

  @Test
  void aPeriodThatIsNotPositiveShouldStopTheStart() {
    ReflectionTestUtils.setField(service, "tookPlace", Duration.ZERO);

    assertThatThrownBy(service::checkPeriods)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("tookPlace");
  }

  @Test
  void aStatisticsGraceThatIsNotPositiveShouldStopTheStart() {
    ReflectionTestUtils.setField(service, "statisticsGrace", Duration.ZERO);

    assertThatThrownBy(service::checkPeriods)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("statisticsGrace");
  }

  @Test
  void anUncountedCapThatIsNotPositiveShouldStopTheStart() {
    ReflectionTestUtils.setField(service, "uncountedCap", Duration.ZERO);

    assertThatThrownBy(service::checkPeriods)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("uncountedCap");
  }

  @Test
  void runOnceShouldDoNothingWhenAnotherInstanceHoldsTheClaim() {
    when(claims.tryClaimLease(eq(AppointmentRetentionService.TASK_NAME), any()))
        .thenReturn(Optional.empty());

    assertThat(service.runOnce("daily")).isEmpty();
    verifyNoInteractions(purger);
  }

  @Test
  void runOnceShouldDoNothingWhenSwitchedOff() {
    ReflectionTestUtils.setField(service, "enabled", false);

    assertThat(service.runOnce("daily")).isEmpty();
    verifyNoInteractions(claims, purger);
  }

  @Test
  void aRealRunShouldBeAskedForWhenDryRunIsOff() {
    ReflectionTestUtils.setField(service, "dryRun", false);
    when(claims.tryClaimLease(eq(AppointmentRetentionService.TASK_NAME), any()))
        .thenReturn(Optional.of(LEASE));
    when(purger.purge(any(), any(), anyBoolean(), anyInt()))
        .thenReturn(new AppointmentRetentionResult(false, Map.of()));

    service.runOnce("daily");

    verify(purger).purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);
  }
}
