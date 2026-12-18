package de.caritas.cob.userservice.api.service.consultant;

import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService.ClaimLease;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class MatrixDisplayNameReconciliationSchedulerTest {

  private static final Duration CLAIM = Duration.ofHours(23);

  private final MatrixDisplayNameReconciliation reconciliation =
      mock(MatrixDisplayNameReconciliation.class);
  private final ScheduledTaskClaimService claims = mock(ScheduledTaskClaimService.class);
  private final ClaimLease lease =
      new ClaimLease(MatrixDisplayNameReconciliationScheduler.TASK_NAME, LocalDateTime.now());

  @Test
  void runsDryByDefault_andKeepsTheClaimForTheInterval() {
    when(claims.tryClaimLease(MatrixDisplayNameReconciliationScheduler.TASK_NAME, CLAIM))
        .thenReturn(Optional.of(lease));

    new MatrixDisplayNameReconciliationScheduler(reconciliation, claims, true, CLAIM).reconcile();

    verify(reconciliation).run(true);
    // Not released: a second replica firing the same day must find the claim taken.
    verify(claims, never()).release(lease);
  }

  @Test
  void appliesOnlyWhenDryRunIsSwitchedOff() {
    when(claims.tryClaimLease(MatrixDisplayNameReconciliationScheduler.TASK_NAME, CLAIM))
        .thenReturn(Optional.of(lease));

    new MatrixDisplayNameReconciliationScheduler(reconciliation, claims, false, CLAIM).reconcile();

    verify(reconciliation).run(false);
  }

  @Test
  void doesNothingWhileAnotherReplicaHoldsTheClaim() {
    when(claims.tryClaimLease(MatrixDisplayNameReconciliationScheduler.TASK_NAME, CLAIM))
        .thenReturn(Optional.empty());

    new MatrixDisplayNameReconciliationScheduler(reconciliation, claims, false, CLAIM).reconcile();

    verify(reconciliation, never()).run(anyBoolean());
  }

  @Test
  void isOffUnlessEnabled_andDryUnlessSwitchedOff() {
    var runner =
        new ApplicationContextRunner()
            // As in the application: "PT30M" binds to a Duration.
            .withInitializer(
                context ->
                    context
                        .getBeanFactory()
                        .setConversionService(
                            org.springframework.boot.convert.ApplicationConversionService
                                .getSharedInstance()))
            .withBean(MatrixDisplayNameReconciliation.class, () -> reconciliation)
            .withBean(ScheduledTaskClaimService.class, () -> claims)
            .withUserConfiguration(MatrixDisplayNameReconciliationScheduler.class);

    runner.run(
        context ->
            org.assertj.core.api.Assertions.assertThat(context)
                .doesNotHaveBean(MatrixDisplayNameReconciliationScheduler.class));
    runner
        .withPropertyValues("matrix.displayname-reconciliation.enabled=true")
        .run(
            context -> {
              org.assertj.core.api.Assertions.assertThat(context)
                  .hasSingleBean(MatrixDisplayNameReconciliationScheduler.class);
              when(claims.tryClaimLease(
                      org.mockito.ArgumentMatchers.eq(
                          MatrixDisplayNameReconciliationScheduler.TASK_NAME),
                      org.mockito.ArgumentMatchers.any()))
                  .thenReturn(Optional.of(lease));
              context.getBean(MatrixDisplayNameReconciliationScheduler.class).reconcile();
              verify(reconciliation).run(true);
            });
  }
}
