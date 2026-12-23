package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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

/** ORISO-Frontend#2974, ADR-049: chats that cannot be deleted never hold up the others. */
@ExtendWith(MockitoExtension.class)
class PendingSessionDeletionSchedulerTest {

  private static final ScheduledTaskClaimService.ClaimLease LEASE =
      new ScheduledTaskClaimService.ClaimLease(
          PendingSessionDeletionScheduler.TASK_NAME, LocalDateTime.parse("2026-12-23T10:02:00"));

  @Mock private PendingSessionDeletionPurgeService purgeService;
  @Mock private ScheduledTaskClaimService claims;

  private final List<Long> tried = new ArrayList<>();
  private Set<Long> failing = Set.of();
  private int triesWithinTheLease = Integer.MAX_VALUE;
  private PendingSessionDeletionScheduler scheduler;

  @BeforeEach
  void setUp() {
    scheduler = new PendingSessionDeletionScheduler(purgeService, claims);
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

    verifyNoInteractions(purgeService);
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
