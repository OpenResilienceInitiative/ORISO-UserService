package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.service.PendingCircleDeletionPurgeService;
import de.caritas.cob.userservice.api.workflow.delete.service.PendingSessionDeletionPurgeService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService.ClaimLease;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#2730: chats and deleted circles leave the archive in the same run. */
@ExtendWith(MockitoExtension.class)
class PendingSessionDeletionSchedulerTest {

  private static final ClaimLease LEASE =
      new ClaimLease(PendingSessionDeletionScheduler.TASK_NAME, LocalDateTime.MAX);

  @Mock PendingSessionDeletionPurgeService purgeService;
  @Mock PendingCircleDeletionPurgeService circlePurgeService;
  @Mock ScheduledTaskClaimService claims;
  @InjectMocks PendingSessionDeletionScheduler scheduler;

  @Test
  void purgeDue_purgesDueChatsAndThenDueCircles() {
    givenTheLeaseIsHeld();
    when(purgeService.dueSessionIds()).thenReturn(List.of(1L));
    when(circlePurgeService.dueCircleIds()).thenReturn(List.of(42L));

    scheduler.purgeDue();

    var order = inOrder(purgeService, circlePurgeService);
    order.verify(purgeService).purge(1L);
    order.verify(circlePurgeService).purge(42L);
    verify(claims).release(LEASE);
    assertThat(TenantContext.getCurrentTenant()).isNull();
  }

  @Test
  void purgeDue_stopsWhenTheLeaseIsLost() {
    when(claims.tryClaimLease(any(), any())).thenReturn(Optional.of(LEASE));
    when(claims.runIfHeld(eq(LEASE), any())).thenReturn(false);
    when(purgeService.dueSessionIds()).thenReturn(List.of(1L, 2L));

    scheduler.purgeDue();

    verifyNoInteractions(circlePurgeService);
    verify(claims).release(LEASE);
  }

  @Test
  void purgeDue_doesNothingWhileAnotherReplicaRuns() {
    when(claims.tryClaimLease(any(), any())).thenReturn(Optional.empty());

    scheduler.purgeDue();

    verifyNoInteractions(purgeService, circlePurgeService);
  }

  private void givenTheLeaseIsHeld() {
    when(claims.tryClaimLease(any(), any())).thenReturn(Optional.of(LEASE));
    when(claims.runIfHeld(eq(LEASE), any()))
        .thenAnswer(
            call -> {
              call.<Runnable>getArgument(1).run();
              return true;
            });
  }
}
