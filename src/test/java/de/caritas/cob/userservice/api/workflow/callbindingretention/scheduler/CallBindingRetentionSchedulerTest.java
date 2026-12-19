package de.caritas.cob.userservice.api.workflow.callbindingretention.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.tenant.TenantContext;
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

    var order = org.mockito.Mockito.inOrder(tenants, service);
    order.verify(tenants).setTechnicalContextIfMultiTenancyIsEnabled();
    order.verify(service).purgeExpired();
  }

  @Test
  void clearsTheTechnicalContextFromThePooledThreadAfterThePurge() {
    when(claims.tryClaim("matrix-call-binding-retention", Duration.ofHours(12))).thenReturn(true);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
              return null;
            })
        .when(tenants)
        .setTechnicalContextIfMultiTenancyIsEnabled();
    when(service.purgeExpired())
        .thenAnswer(
            invocation -> {
              // The purge runs under the technical context ...
              assertThat(TenantContext.isTechnicalOrSuperAdminContext()).isTrue();
              throw new IllegalStateException("db");
            });

    try {
      org.assertj.core.api.Assertions.assertThatThrownBy(scheduler::purgeExpiredBindings)
          .hasMessage("db");
    } finally {
      // ... and the pooled thread is left without it, also after a failure.
      assertThat(TenantContext.contextIsSet()).isFalse();
      TenantContext.clear();
    }
  }

  @Test
  void doesNothingWhenAnotherInstanceHoldsTheClaim() {
    when(claims.tryClaim("matrix-call-binding-retention", Duration.ofHours(12))).thenReturn(false);

    scheduler.purgeExpiredBindings();

    verifyNoInteractions(service, tenants);
  }
}
