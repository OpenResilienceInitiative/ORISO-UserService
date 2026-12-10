package de.caritas.cob.userservice.api.workflow.supervisionretention.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.api.workflow.supervisionretention.service.SupervisionRetentionService;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class SupervisionRetentionSchedulerTest {

  @InjectMocks private SupervisionRetentionScheduler underTest;

  @Mock private SupervisionRetentionService retentionService;
  @Mock private TenantContextProvider tenantContextProvider;
  @Mock private ScheduledTaskClaimService taskClaimService;

  @BeforeEach
  void setUp() {
    setField(underTest, "claimDuration", Duration.ofHours(12));
    when(retentionService.isEnabled()).thenReturn(true);
  }

  @Test
  void purgeExpiredSupervisions_purgesUnderTheTechnicalTenantContext() {
    when(taskClaimService.tryClaim(SupervisionRetentionScheduler.TASK_NAME, Duration.ofHours(12)))
        .thenReturn(true);

    underTest.purgeExpiredSupervisions();

    var inOrder = inOrder(tenantContextProvider, retentionService);
    inOrder.verify(tenantContextProvider).setTechnicalContextIfMultiTenancyIsEnabled();
    inOrder.verify(retentionService).purgeExpired();
    // Its own claim key, so it never blocks or is blocked by another retention job.
    assertThat(SupervisionRetentionScheduler.TASK_NAME).isEqualTo("supervision-notes-retention");
  }

  /** Every replica runs the same cron, so exactly one of them may do the purging. */
  @Test
  void purgeExpiredSupervisions_skipsAllDownstreamCalls_When_claimIsLost() {
    when(taskClaimService.tryClaim(SupervisionRetentionScheduler.TASK_NAME, Duration.ofHours(12)))
        .thenReturn(false);

    underTest.purgeExpiredSupervisions();

    verifyNoInteractions(tenantContextProvider);
    verify(retentionService).isEnabled();
    verifyNoMoreInteractions(retentionService);
  }

  /** The technical context must not leak into the next task on the pooled scheduler thread. */
  @Test
  void purgeExpiredSupervisions_clearsTheTenantContextAfterwards_evenWhenThePurgeThrows() {
    when(taskClaimService.tryClaim(SupervisionRetentionScheduler.TASK_NAME, Duration.ofHours(12)))
        .thenReturn(true);
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
    doThrow(new IllegalStateException("boom")).when(retentionService).purgeExpired();

    assertThatThrownBy(underTest::purgeExpiredSupervisions)
        .isInstanceOf(IllegalStateException.class);

    assertThat(TenantContext.contextIsSet()).isFalse();
  }

  /** A disabled job must not even take the claim. */
  @Test
  void purgeExpiredSupervisions_doesNotClaim_When_theJobIsDisabled() {
    when(retentionService.isEnabled()).thenReturn(false);

    underTest.purgeExpiredSupervisions();

    verifyNoInteractions(taskClaimService, tenantContextProvider);
    verify(retentionService).isEnabled();
    verifyNoMoreInteractions(retentionService);
  }
}
