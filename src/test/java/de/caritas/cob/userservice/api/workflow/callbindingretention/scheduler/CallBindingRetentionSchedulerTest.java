package de.caritas.cob.userservice.api.workflow.callbindingretention.scheduler;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.callbindingretention.service.CallBindingRetentionService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CallBindingRetentionSchedulerTest {
  private final CallBindingRetentionService service = mock(CallBindingRetentionService.class);
  private final TenantContextProvider tenants = mock(TenantContextProvider.class);
  private final ScheduledTaskClaimService claims = mock(ScheduledTaskClaimService.class);
  private final CallBindingRetentionScheduler scheduler =
      new CallBindingRetentionScheduler(service, tenants, claims);

  @BeforeEach
  void setUp() {
    setField(scheduler, "claimDuration", Duration.ofHours(12));
  }

  @Test
  void purgesUnderTheTechnicalTenantContextWhenItHoldsTheClaim() {
    when(claims.tryClaim("matrix-call-binding-retention", Duration.ofHours(12))).thenReturn(true);

    scheduler.purgeExpiredBindings();

    verify(tenants).setTechnicalContextIfMultiTenancyIsEnabled();
    verify(service).purgeExpired();
  }

  @Test
  void doesNothingWhenAnotherInstanceHoldsTheClaim() {
    when(claims.tryClaim("matrix-call-binding-retention", Duration.ofHours(12))).thenReturn(false);

    scheduler.purgeExpiredBindings();

    verifyNoInteractions(service, tenants);
  }
}
