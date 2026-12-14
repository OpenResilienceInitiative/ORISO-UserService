package de.caritas.cob.userservice.api.workflow.appointmentencryption.scheduler;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.service.appointmentcrypto.AppointmentEncryptionMaintenance;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService.ClaimLease;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Code review on #1884: the run holds a lease released when it ends, so a 15-minute cron is not
 * held back by a 30-minute claim window.
 */
@ExtendWith(MockitoExtension.class)
class AppointmentEncryptionMaintenanceSchedulerTest {

  @Mock private AppointmentEncryptionMaintenance maintenance;
  @Mock private ScheduledTaskClaimService taskClaimService;
  @InjectMocks private AppointmentEncryptionMaintenanceScheduler scheduler;

  private final ClaimLease lease =
      new ClaimLease("appointment-encryption-maintenance", LocalDateTime.of(2026, 12, 11, 12, 30));

  @Test
  void sealOutstandingRows_Should_ReleaseTheLease_WhenTheRunEnds() {
    ReflectionTestUtils.setField(scheduler, "rowsPerRun", 50);
    when(taskClaimService.tryClaimLease(
            eq("appointment-encryption-maintenance"), any(Duration.class)))
        .thenReturn(Optional.of(lease));

    scheduler.sealOutstandingRows();

    verify(maintenance).run(50);
    verify(taskClaimService).release(lease);
    verify(taskClaimService, never()).tryClaim(any(), any());
  }

  @Test
  void sealOutstandingRows_Should_ReleaseTheLease_WhenTheRunFails() {
    ReflectionTestUtils.setField(scheduler, "rowsPerRun", 50);
    when(taskClaimService.tryClaimLease(any(), any())).thenReturn(Optional.of(lease));
    when(maintenance.run(50)).thenThrow(new IllegalStateException("boom"));

    assertThatThrownBy(scheduler::sealOutstandingRows).isInstanceOf(IllegalStateException.class);

    verify(taskClaimService).release(lease);
  }

  @Test
  void sealOutstandingRows_Should_NotRun_WhenAnotherReplicaHoldsTheLease() {
    when(taskClaimService.tryClaimLease(any(), any())).thenReturn(Optional.empty());

    scheduler.sealOutstandingRows();

    verify(maintenance, never()).run(anyInt());
    verify(taskClaimService, never()).release(any());
  }
}
