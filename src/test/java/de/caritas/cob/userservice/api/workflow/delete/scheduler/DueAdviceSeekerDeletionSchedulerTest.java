package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteUserAccountService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletedCounsellorMatrixAccountService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService.ClaimLease;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#2974: an account goes when its window is over, not only the night after. */
@ExtendWith(MockitoExtension.class)
class DueAdviceSeekerDeletionSchedulerTest {

  private static final Duration CLAIM_DURATION = Duration.ofHours(1);
  private static final ClaimLease LEASE = leaseUntil(0);

  @Mock DeleteUserAccountService deleteUserAccountService;
  @Mock DeletedCounsellorMatrixAccountService matrixAccounts;
  @Mock TenantContextProvider tenantContextProvider;
  @Mock ScheduledTaskClaimService claims;
  @InjectMocks DueAdviceSeekerDeletionScheduler scheduler;

  @BeforeEach
  void setUp() {
    setField(scheduler, "claimDuration", CLAIM_DURATION);
  }

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  @Test
  void deleteDue_runsInTheTechnicalContextAndGivesTheLeaseBack() {
    givenTheLease();
    givenTheTechnicalContext();
    doAnswer(
            call -> {
              assertThat(TenantContext.getCurrentTenant())
                  .isEqualTo(TenantContext.TECHNICAL_TENANT_ID);
              return null;
            })
        .when(deleteUserAccountService)
        .deleteDueAdviceSeekers(any());

    scheduler.deleteDue();

    verify(deleteUserAccountService).deleteDueAdviceSeekers(any());
    verify(claims).release(LEASE);
    assertThat(TenantContext.getCurrentTenant()).isNull();
  }

  /** Until that has worked, a deleted counsellor may still read in Matrix. */
  @Test
  void deleteDue_closesTheMatrixAccountsLeftOpenBeforeAnythingElse() {
    givenTheLease();

    scheduler.deleteDue();

    var order = inOrder(matrixAccounts, deleteUserAccountService);
    order.verify(matrixAccounts).closeOpenAccounts(any());
    order.verify(deleteUserAccountService).deleteDueAdviceSeekers(any());
  }

  /** An admin deletes a counsellor's account at once, not the night after. */
  @Test
  void deleteDue_deletesDueCounsellorsUnderTheSameLease() {
    givenTheLease();
    when(claims.renew(LEASE, CLAIM_DURATION)).thenReturn(Optional.empty());
    doAnswer(
            call -> {
              assertThat(call.<BooleanSupplier>getArgument(0).getAsBoolean()).isFalse();
              return null;
            })
        .when(deleteUserAccountService)
        .deleteDueConsultants(any());

    scheduler.deleteDue();

    verify(deleteUserAccountService).deleteDueConsultants(any());
    verify(claims).release(LEASE);
  }

  @Test
  void deleteDue_renewsForCounsellorsWhatTheAdviceSeekersLeft() {
    var second = leaseUntil(1);
    var third = leaseUntil(2);
    givenTheLease();
    when(claims.renew(LEASE, CLAIM_DURATION)).thenReturn(Optional.of(second));
    when(claims.renew(second, CLAIM_DURATION)).thenReturn(Optional.of(third));
    duringTheRun(stillOwned -> assertThat(stillOwned.getAsBoolean()).isTrue());
    doAnswer(
            call -> {
              assertThat(call.<BooleanSupplier>getArgument(0).getAsBoolean()).isTrue();
              return null;
            })
        .when(deleteUserAccountService)
        .deleteDueConsultants(any());

    scheduler.deleteDue();

    verify(claims).renew(second, CLAIM_DURATION);
    verify(claims).release(third);
  }

  /**
   * The nightly run recovers interrupted claims as soon as this lease is free. With one lease for
   * the whole run, an account started just before its end would still be in deletion then.
   */
  @Test
  void deleteDue_startsEveryAccountWithAFullLease() {
    var second = leaseUntil(1);
    var third = leaseUntil(2);
    givenTheLease();
    when(claims.renew(LEASE, CLAIM_DURATION)).thenReturn(Optional.of(second));
    when(claims.renew(second, CLAIM_DURATION)).thenReturn(Optional.of(third));
    duringTheRun(
        stillOwned -> {
          assertThat(stillOwned.getAsBoolean()).isTrue();
          assertThat(stillOwned.getAsBoolean()).isTrue();
        });

    scheduler.deleteDue();

    verify(claims).release(third);
  }

  @Test
  void deleteDue_tellsTheRunWhenTheLeaseIsLost() {
    givenTheLease();
    when(claims.renew(LEASE, CLAIM_DURATION)).thenReturn(Optional.empty());
    duringTheRun(stillOwned -> assertThat(stillOwned.getAsBoolean()).isFalse());

    scheduler.deleteDue();

    // Releases only its own version, never the lease of the run that took over.
    verify(claims).release(LEASE);
  }

  @Test
  void deleteDue_givesTheLeaseBack_whenTheRunFails() {
    givenTheLease();
    givenTheTechnicalContext();
    doThrow(new IllegalStateException("mail server down"))
        .when(deleteUserAccountService)
        .deleteDueAdviceSeekers(any());

    assertThatThrownBy(scheduler::deleteDue).isInstanceOf(IllegalStateException.class);

    verify(claims).release(LEASE);
    assertThat(TenantContext.getCurrentTenant()).isNull();
  }

  @Test
  void deleteDue_doesNothingWhileAnotherReplicaRuns() {
    when(claims.tryClaimLease(any(), any())).thenReturn(Optional.empty());

    scheduler.deleteDue();

    verifyNoInteractions(deleteUserAccountService, tenantContextProvider);
  }

  private void givenTheLease() {
    when(claims.tryClaimLease(DueAdviceSeekerDeletionScheduler.TASK_NAME, CLAIM_DURATION))
        .thenReturn(Optional.of(LEASE));
  }

  private void givenTheTechnicalContext() {
    doAnswer(
            call -> {
              TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
              return null;
            })
        .when(tenantContextProvider)
        .setTechnicalContextIfMultiTenancyIsEnabled();
  }

  private void duringTheRun(Consumer<BooleanSupplier> run) {
    doAnswer(
            call -> {
              run.accept(call.getArgument(0));
              return null;
            })
        .when(deleteUserAccountService)
        .deleteDueAdviceSeekers(any());
  }

  private static ClaimLease leaseUntil(int hour) {
    return new ClaimLease(
        DueAdviceSeekerDeletionScheduler.TASK_NAME, LocalDateTime.of(2026, 12, 23, hour, 0));
  }
}
