package de.caritas.cob.userservice.api.service.consultant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.consultant.TransactionalStep;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.DistributedTransactionInfo;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService.ClaimLease;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** US#1779: completes the chat account of counsellors created without one. */
@ExtendWith(MockitoExtension.class)
class ConsultantChatIdentityBackfillSchedulerTest {

  private static final ClaimLease LEASE =
      new ClaimLease(
          ConsultantChatIdentityBackfillScheduler.TASK, LocalDateTime.now().plusMinutes(10));

  @Mock private ConsultantChatIdentityService chatIdentities;
  @Mock private ScheduledTaskClaimService claims;

  private ConsultantChatIdentityBackfillScheduler scheduler;

  @BeforeEach
  void setUp() {
    scheduler = new ConsultantChatIdentityBackfillScheduler(chatIdentities, claims, 2);
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  private void givenTheLeaseIsHeld() {
    when(claims.tryClaimLease(ConsultantChatIdentityBackfillScheduler.TASK, Duration.ofMinutes(10)))
        .thenReturn(Optional.of(LEASE));
    when(claims.runIfHeld(any(), any())).thenReturn(true);
  }

  @Test
  void backfill_Should_repairEachConsultantOfTheBatch_inTheTechnicalTenant() {
    givenTheLeaseIsHeld();
    when(chatIdentities.findIdsWithoutChatIdentityAfter("", 2)).thenReturn(List.of("a", "b"));
    doAnswer(
            ignored -> {
              assertThat(TenantContext.getCurrentTenant())
                  .isEqualTo(TenantContext.TECHNICAL_TENANT_ID);
              return null;
            })
        .when(chatIdentities)
        .provisionMissingChatIdentityWithoutAdopting(anyString());

    scheduler.backfill();

    verify(chatIdentities).provisionMissingChatIdentityWithoutAdopting("a");
    verify(chatIdentities).provisionMissingChatIdentityWithoutAdopting("b");
    verify(claims).release(LEASE);
    assertThat(TenantContext.getCurrentTenant()).isNull();
  }

  @Test
  void backfill_Should_checkTheLeaseBeforeEachRepair_butNotHoldItAroundTheChatServerCall() {
    givenTheLeaseIsHeld();
    when(chatIdentities.findIdsWithoutChatIdentityAfter("", 2)).thenReturn(List.of("a"));

    scheduler.backfill();

    var order = inOrder(claims, chatIdentities);
    order.verify(claims).runIfHeld(any(), any());
    order.verify(chatIdentities).provisionMissingChatIdentityWithoutAdopting("a");
    order.verify(claims).release(LEASE);
  }

  @Test
  void backfill_Should_doNothing_When_anotherReplicaHoldsTheLease() {
    when(claims.tryClaimLease(ConsultantChatIdentityBackfillScheduler.TASK, Duration.ofMinutes(10)))
        .thenReturn(Optional.empty());

    scheduler.backfill();

    verifyNoInteractions(chatIdentities);
  }

  @Test
  void backfill_Should_continueWithTheNextConsultant_andAdvanceTheCursor_When_oneRepairFails() {
    givenTheLeaseIsHeld();
    when(chatIdentities.findIdsWithoutChatIdentityAfter("", 2)).thenReturn(List.of("a", "b"));
    when(chatIdentities.findIdsWithoutChatIdentityAfter("b", 2)).thenReturn(List.of("c"));
    when(chatIdentities.provisionMissingChatIdentityWithoutAdopting("a"))
        .thenThrow(new IllegalStateException("chat server down"));

    scheduler.backfill();
    scheduler.backfill();

    verify(chatIdentities).provisionMissingChatIdentityWithoutAdopting("b");
    verify(chatIdentities).provisionMissingChatIdentityWithoutAdopting("c");
    verify(chatIdentities, times(1)).provisionMissingChatIdentityWithoutAdopting("a");
    verify(claims, times(2)).release(LEASE);
  }

  @Test
  void backfill_Should_startOverAfterTheLastBatch_andRetryTransientFailures() {
    givenTheLeaseIsHeld();
    when(chatIdentities.findIdsWithoutChatIdentityAfter("", 2)).thenReturn(List.of("a"));
    when(chatIdentities.findIdsWithoutChatIdentityAfter("a", 2)).thenReturn(List.of());
    when(chatIdentities.provisionMissingChatIdentityWithoutAdopting("a"))
        .thenThrow(new IllegalStateException("chat server down"));

    scheduler.backfill(); // tries a
    scheduler.backfill(); // end reached, cursor reset
    scheduler.backfill(); // tries a again

    verify(chatIdentities, times(2)).provisionMissingChatIdentityWithoutAdopting("a");
  }

  @Test
  void backfill_Should_notRetryAConsultantWhoseChatAccountIsHeldByAnotherConsultant() {
    givenTheLeaseIsHeld();
    when(chatIdentities.findIdsWithoutChatIdentityAfter("", 2)).thenReturn(List.of("a"));
    when(chatIdentities.findIdsWithoutChatIdentityAfter("a", 2)).thenReturn(List.of());
    when(chatIdentities.provisionMissingChatIdentityWithoutAdopting("a"))
        .thenThrow(new ConflictException("held by another consultant"));

    scheduler.backfill();
    scheduler.backfill();
    scheduler.backfill();

    verify(chatIdentities, times(1)).provisionMissingChatIdentityWithoutAdopting("a");
  }

  @Test
  void backfill_Should_stopTheBatch_When_theLeaseIsLost() {
    when(claims.tryClaimLease(ConsultantChatIdentityBackfillScheduler.TASK, Duration.ofMinutes(10)))
        .thenReturn(Optional.of(LEASE));
    when(claims.runIfHeld(any(), any())).thenReturn(false);
    when(chatIdentities.findIdsWithoutChatIdentityAfter("", 2)).thenReturn(List.of("a", "b"));

    scheduler.backfill();

    verify(chatIdentities, never()).provisionMissingChatIdentityWithoutAdopting(anyString());
    verify(claims).release(LEASE);
  }

  @Test
  void backfill_Should_keepTheBatchFailure_When_releasingTheLeaseAlsoFails() {
    when(claims.tryClaimLease(ConsultantChatIdentityBackfillScheduler.TASK, Duration.ofMinutes(10)))
        .thenReturn(Optional.of(LEASE));
    when(chatIdentities.findIdsWithoutChatIdentityAfter("", 2))
        .thenThrow(new IllegalStateException("database down"));
    doThrow(new IllegalStateException("release failed")).when(claims).release(LEASE);

    // The cause of the failed round is what an operator needs; a failed release only delays the
    // next claim until the lease expires.
    assertThatThrownBy(() -> scheduler.backfill()).hasMessage("database down");
    assertThat(TenantContext.getCurrentTenant()).isNull();
  }

  /** A lease lost between two repairs stops the batch there; the next round resumes after it. */
  @Test
  void backfill_Should_stopBetweenTwoRepairs_When_theLeaseIsLost_andResumeAfterTheLastRepaired() {
    when(claims.tryClaimLease(ConsultantChatIdentityBackfillScheduler.TASK, Duration.ofMinutes(10)))
        .thenReturn(Optional.of(LEASE));
    when(claims.runIfHeld(any(), any())).thenReturn(true, false, true);
    when(chatIdentities.findIdsWithoutChatIdentityAfter("", 2)).thenReturn(List.of("a", "b"));
    when(chatIdentities.findIdsWithoutChatIdentityAfter("a", 2)).thenReturn(List.of("b"));

    scheduler.backfill();
    verify(chatIdentities).provisionMissingChatIdentityWithoutAdopting("a");
    verify(chatIdentities, never()).provisionMissingChatIdentityWithoutAdopting("b");

    scheduler.backfill();
    verify(chatIdentities).provisionMissingChatIdentityWithoutAdopting("b");
    verify(chatIdentities, times(1)).provisionMissingChatIdentityWithoutAdopting("a");
  }

  /**
   * The backfill runs unattended, so it must never adopt a chat account it did not create: the
   * account behind a username may belong to a deleted advice seeker, a technical account or a
   * colleague (US#1779). Such a consultant goes to an administrator.
   */
  @Test
  void backfill_Should_neverAdopt_andLeaveAnExistingAccountToAnAdministrator() {
    givenTheLeaseIsHeld();
    when(chatIdentities.findIdsWithoutChatIdentityAfter("", 2)).thenReturn(List.of("a"));
    when(chatIdentities.findIdsWithoutChatIdentityAfter("a", 2)).thenReturn(List.of());
    when(chatIdentities.provisionMissingChatIdentityWithoutAdopting("a"))
        .thenThrow(new ConflictException("an account exists that the backfill did not create"));

    scheduler.backfill();
    scheduler.backfill();
    scheduler.backfill();

    verify(chatIdentities, times(1)).provisionMissingChatIdentityWithoutAdopting("a");
    verify(chatIdentities, never()).provisionMissingChatIdentity(anyString());
  }

  /** The one account the backfill may adopt: the one it minted itself and failed to store. */
  @Test
  void backfill_Should_adoptOnlyTheAccountItMintedItself_When_storingItFailed() {
    givenTheLeaseIsHeld();
    when(chatIdentities.findIdsWithoutChatIdentityAfter("", 2)).thenReturn(List.of("a"));
    when(chatIdentities.findIdsWithoutChatIdentityAfter("a", 2)).thenReturn(List.of());
    when(chatIdentities.provisionMissingChatIdentityWithoutAdopting("a"))
        .thenThrow(
            new ChatIdentityNotStoredException(
                new IllegalStateException("commit failed"),
                DistributedTransactionInfo.builder()
                    .name("repairConsultantChatIdentity")
                    .completedTransactionalOperations(
                        new java.util.ArrayList<>(
                            List.of(TransactionalStep.CREATE_ACCOUNT_IN_MATRIX)))
                    .failedStep(TransactionalStep.SAVE_CONSULTANT_IN_MARIADB)
                    .build()));

    scheduler.backfill(); // mints a, storing fails
    scheduler.backfill(); // end reached, cursor reset
    scheduler.backfill(); // adopts its own mint

    verify(chatIdentities, times(1)).provisionMissingChatIdentityWithoutAdopting("a");
    verify(chatIdentities, times(1)).provisionMissingChatIdentity("a");
  }

  @Test
  void theJobIsOffUnlessAnOperatorSwitchesItOn() {
    Supplier<ApplicationContextRunner> runner =
        () ->
            new ApplicationContextRunner()
                .withBean(ConsultantChatIdentityService.class, () -> chatIdentities)
                .withBean(ScheduledTaskClaimService.class, () -> claims)
                .withUserConfiguration(ConsultantChatIdentityBackfillScheduler.class);

    runner
        .get()
        .run(
            context ->
                assertThat(context).doesNotHaveBean(ConsultantChatIdentityBackfillScheduler.class));
    runner
        .get()
        .withPropertyValues("consultant.chat-identity.backfill.enabled=true")
        .run(
            context ->
                assertThat(context).hasSingleBean(ConsultantChatIdentityBackfillScheduler.class));
  }
}
