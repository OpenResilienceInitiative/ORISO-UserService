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

import de.caritas.cob.userservice.api.service.archive.ChatRoomStateRepair;
import de.caritas.cob.userservice.api.service.archive.CircleCancellationNotices;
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

/** ORISO-Frontend#2974, ADR-049: chats that cannot be deleted never hold up the others. */
@ExtendWith(MockitoExtension.class)
class PendingSessionDeletionSchedulerTest {

  private static final ScheduledTaskClaimService.ClaimLease LEASE =
      new ScheduledTaskClaimService.ClaimLease(
          PendingSessionDeletionScheduler.TASK_NAME, LocalDateTime.parse("2026-12-23T10:02:00"));

  @Mock private PendingSessionDeletionPurgeService purgeService;
  @Mock private PendingCircleDeletionPurgeService circlePurgeService;
  @Mock private ChatRoomStateRepair roomStateRepair;
  @Mock private CircleCancellationNotices cancellationNotices;
  @Mock private ScheduledTaskClaimService claims;

  private final List<Long> tried = new ArrayList<>();
  private Set<Long> failing = Set.of();
  private int triesWithinTheLease = Integer.MAX_VALUE;
  private PendingSessionDeletionScheduler scheduler;

  @BeforeEach
  void setUp() {
    scheduler =
        new PendingSessionDeletionScheduler(
            purgeService, circlePurgeService, roomStateRepair, cancellationNotices, claims);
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

  /** They are written from the circle's rows, which the purge removes. */
  @Test
  void purgeDue_writesOwedNoticesBeforeTheCirclesGo() {
    when(cancellationNotices.owedCircles()).thenReturn(List.of(42L));
    when(circlePurgeService.dueCircleIds()).thenReturn(List.of(42L));

    scheduler.purgeDue();

    var order = inOrder(cancellationNotices, circlePurgeService);
    order.verify(cancellationNotices).publishOwed(42L);
    order.verify(circlePurgeService).purge(42L);
  }

  /** ORISO-Frontend#2730: chats and deleted circles leave the archive in the same run. */
  @Test
  void purgeDue_purgesDueCirclesAndChats() {
    when(circlePurgeService.dueCircleIds()).thenReturn(List.of(42L));

    runWith(1L);

    var order = inOrder(purgeService, circlePurgeService);
    order.verify(circlePurgeService).purge(42L);
    order.verify(purgeService).purge(1L);
    assertThat(TenantContext.getCurrentTenant()).isNull();
  }

  /** Failing chats alone use up the lease of every run; the circle still gets its turn. */
  @Test
  void purgeDue_neverLetsAChatBacklogHoldUpACircle() {
    failing = Set.of(1L, 2L);
    circlesTakeTheirTurn(1);
    assertThat(runWith(1L, 2L)).containsExactly(1L);

    circlesTakeTheirTurn(1, 42L);
    assertThat(runWith(1L, 2L)).containsExactly(42L);
  }

  /** And the other way round: failing circles and chats take turns. */
  @Test
  void purgeDue_neverLetsASlowCircleHoldUpAChat() {
    failing = Set.of(1L);
    circlesTakeTheirTurn(1, 42L);
    assertThat(runWith(1L)).containsExactly(42L);
    assertThat(runWith(1L)).containsExactly(1L);
    assertThat(runWith(1L)).containsExactly(42L);
  }

  /** Chats and circles have ids of their own: a failing circle never pushes back the chat 1. */
  @Test
  void purgeDue_tellsAChatFromACircleWithTheSameId() {
    circlesTakeTheirTurn(1, 1L);
    assertThat(runWith(1L)).containsExactly(1L);
    verify(purgeService, never()).purge(anyLong());

    runWith(1L);

    verify(purgeService).purge(1L);
    verify(circlePurgeService).purge(1L);
  }

  /** One slow circle uses up the whole lease in every run; the next one still gets its turn. */
  @Test
  void purgeDue_triesTheNextCircleFirst_afterASlowOneUsedUpTheLease() {
    circlesTakeTheirTurn(1, 42L, 43L);
    assertThat(runWith()).containsExactly(42L);

    assertThat(runWith()).containsExactly(43L);
    verify(claims, times(2)).release(LEASE);
  }

  @Test
  void purgeDue_startsNoCircle_whenTheLeaseIsAlreadyLost() {
    circlesTakeTheirTurn(0, 42L, 43L);

    assertThat(runWith()).isEmpty();

    verify(circlePurgeService, never()).purge(anyLong());
    verify(claims).release(LEASE);
    assertThat(TenantContext.getCurrentTenant()).isNull();
  }

  private void circlesTakeTheirTurn(int withinTheLease, Long... due) {
    triesWithinTheLease = withinTheLease;
    when(circlePurgeService.dueCircleIds()).thenReturn(List.of(due));
    lenient()
        .when(circlePurgeService.purge(anyLong()))
        .thenAnswer(
            call -> {
              tried.add(call.getArgument(0));
              return false;
            });
  }

  private List<Long> runWith(Long... due) {
    tried.clear();
    when(purgeService.dueSessionIds()).thenReturn(List.of(due));
    scheduler.purgeDue();
    return List.copyOf(tried);
  }

  /** CodeRabbit on #2025: a deletion that did not commit must not leave its room read-only. */
  @Test
  void purgeDue_repairsTheRoomsOfChangesThatDidNotCommit() {
    when(roomStateRepair.waitingRooms()).thenReturn(List.of("!stuck:oriso.test"));

    assertThat(runWith(1L)).containsExactly(1L);

    verify(roomStateRepair).repair("!stuck:oriso.test");
  }

  /** CodeRabbit on #2025: slow deletions use up the lease of every run. */
  @Test
  void purgeDue_repairsOneRoom_evenWhenTheDeletionsUseUpTheLease() {
    when(roomStateRepair.waitingRooms()).thenReturn(List.of("!first:oriso.test", "!next:x"));
    failing = Set.of(1L);
    triesWithinTheLease = 1;

    assertThat(runWith(1L, 2L)).containsExactly(1L);

    verify(roomStateRepair).repair("!first:oriso.test");
    verify(roomStateRepair, never()).repair("!next:x");
  }
}
