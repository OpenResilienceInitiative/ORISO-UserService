package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.service.PendingCircleDeletionPurgeService;
import de.caritas.cob.userservice.api.workflow.delete.service.PendingSessionDeletionPurgeService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * ORISO-Frontend#2974, ORISO-Frontend#2730, ADR-049: chats and deleted circles leave the archive in
 * the same run, and those that cannot be deleted never hold up the others.
 */
@ExtendWith(MockitoExtension.class)
class PendingSessionDeletionSchedulerTest {

  private static final ScheduledTaskClaimService.ClaimLease LEASE =
      new ScheduledTaskClaimService.ClaimLease(
          PendingSessionDeletionScheduler.TASK_NAME, LocalDateTime.parse("2026-12-23T10:02:00"));

  @Mock private PendingSessionDeletionPurgeService purgeService;
  @Mock private PendingCircleDeletionPurgeService circlePurgeService;
  @Mock private ScheduledTaskClaimService claims;

  private final List<Long> tried = new ArrayList<>();
  private Set<Long> failing = Set.of();
  private int triesWithinTheLease = Integer.MAX_VALUE;
  private PendingSessionDeletionScheduler scheduler;

  @BeforeEach
  void setUp() {
    scheduler = new PendingSessionDeletionScheduler(purgeService, circlePurgeService, claims);
    ReflectionTestUtils.setField(scheduler, "claimDuration", Duration.ofMinutes(2));
    lenient()
        .when(
            claims.tryClaimLease(
                eq(PendingSessionDeletionScheduler.TASK_NAME), any(Duration.class)))
        .thenReturn(Optional.of(LEASE));
    lenient()
        .when(claims.runIfHeld(eq(LEASE), any(Runnable.class)))
        .thenAnswer(
            call -> {
              if (tried.size() >= triesWithinTheLease) {
                return false;
              }
              call.<Runnable>getArgument(1).run();
              return true;
            });
    lenient()
        .when(purgeService.purge(anyLong()))
        .thenAnswer(
            call -> {
              tried.add(call.getArgument(0));
              return !failing.contains(call.<Long>getArgument(0));
            });
  }

  @Test
  void purgeDue_deletesTheOldestFirst_andReleasesTheLease() {
    assertThat(runWith(1L, 2L)).containsExactly(1L, 2L);

    verify(claims).release(LEASE);
  }

  @Test
  void purgeDue_doesNothing_whileAnotherReplicaHoldsTheLease() {
    when(claims.tryClaimLease(any(), any())).thenReturn(Optional.empty());

    scheduler.purgeDue();

    verifyNoInteractions(purgeService, circlePurgeService);
  }

  @Test
  void purgeDue_purgesDueChatsAndThenDueCircles() {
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
    triesWithinTheLease = 0;
    when(purgeService.dueSessionIds()).thenReturn(List.of(1L, 2L));
    when(circlePurgeService.dueCircleIds()).thenReturn(List.of(42L));

    scheduler.purgeDue();

    verify(claims).runIfHeld(eq(LEASE), any(Runnable.class));
    verify(purgeService, never()).purge(anyLong());
    verify(circlePurgeService, never()).purge(anyLong());
    verify(claims).release(LEASE);
  }

  /** The same id on both sides: a failing chat goes last, the circle with its id does not. */
  @Test
  void purgeDue_deletesADueCircleFirst_afterAFailingChatUsedUpTheLease() {
    failing = Set.of(1L);
    triesWithinTheLease = 1;
    when(circlePurgeService.dueCircleIds()).thenReturn(List.of(1L));
    assertThat(runWith(1L)).containsExactly(1L);
    verify(circlePurgeService, never()).purge(anyLong());

    runWith(1L);

    var order = inOrder(purgeService, circlePurgeService);
    order.verify(purgeService).purge(1L);
    order.verify(circlePurgeService).purge(1L);
  }

  /** A circle that cannot be deleted does not hold up the others either. */
  @Test
  void purgeDue_triesAFailingCircleLast() {
    when(circlePurgeService.dueCircleIds()).thenReturn(List.of(41L, 42L));
    when(circlePurgeService.purge(41L)).thenReturn(false);
    when(circlePurgeService.purge(42L)).thenReturn(true);
    runWith();
    runWith();

    var order = inOrder(circlePurgeService);
    order.verify(circlePurgeService).purge(41L);
    order.verify(circlePurgeService, times(2)).purge(42L);
    order.verify(circlePurgeService).purge(41L);
  }

  /** The lease ends before the run is through: the next run must get past the failing chats. */
  @Test
  void purgeDue_deletesTheOthersFirst_afterAFailingChatUsedUpTheLease() {
    failing = Set.of(1L, 2L);
    triesWithinTheLease = 2;
    assertThat(runWith(1L, 2L, 3L)).containsExactly(1L, 2L);

    assertThat(runWith(1L, 2L, 3L)).containsExactly(3L, 1L);
  }

  /** Failing chats take turns, so one of them never keeps another from its next try. */
  @Test
  void purgeDue_triesTheFailingChatThatWaitedLongestFirst() {
    failing = Set.of(1L, 2L, 3L);
    triesWithinTheLease = 2;
    assertThat(runWith(1L, 2L, 3L)).containsExactly(1L, 2L);
    assertThat(runWith(1L, 2L, 3L)).containsExactly(3L, 1L);
    assertThat(runWith(1L, 2L, 3L)).containsExactly(2L, 3L);
  }

  /** Undone and deleted again: the chat starts afresh and is no longer put last. */
  @Test
  void purgeDue_forgetsAFailure_onceTheChatIsNoLongerDue() {
    failing = Set.of(1L);
    runWith(1L);
    runWith(2L);

    assertThat(runWith(1L, 3L)).containsExactly(1L, 3L);
  }

  private List<Long> runWith(Long... due) {
    tried.clear();
    when(purgeService.dueSessionIds()).thenReturn(List.of(due));
    scheduler.purgeDue();
    return List.copyOf(tried);
  }
}
