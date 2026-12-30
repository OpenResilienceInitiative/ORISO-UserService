package de.caritas.cob.userservice.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CaseHandoverRetentionSchedulerTest {

  private final CaseHandoverRetentionService service = mock(CaseHandoverRetentionService.class);
  private final ScheduledTaskClaimService claims = mock(ScheduledTaskClaimService.class);
  private final CaseHandoverRetentionScheduler scheduler =
      new CaseHandoverRetentionScheduler(service, claims);

  @BeforeEach
  void setUp() {
    setField(scheduler, "claimDuration", Duration.ofSeconds(50));
  }

  @Test
  void purgesUnderTheTechnicalTenantWhenItHoldsTheClaim_andClearsTheContext() {
    when(claims.tryClaim("case-handover-retention", Duration.ofSeconds(50))).thenReturn(true);
    var tenantDuringRun = new AtomicReference<Long>();
    doAnswer(
            ignored -> {
              tenantDuringRun.set(TenantContext.getCurrentTenant());
              return 0;
            })
        .when(service)
        .purgeExpired();

    scheduler.purgeExpiredRequests();

    verify(service).purgeExpired();
    assertThat(tenantDuringRun.get()).isEqualTo(TenantContext.TECHNICAL_TENANT_ID);
    assertThat(TenantContext.contextIsSet()).isFalse();
  }

  @Test
  void doesNothingWhenAnotherReplicaHoldsTheClaim() {
    when(claims.tryClaim("case-handover-retention", Duration.ofSeconds(50))).thenReturn(false);

    scheduler.purgeExpiredRequests();

    verifyNoInteractions(service);
  }
}
