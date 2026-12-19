package de.caritas.cob.userservice.api.service.session;

import de.caritas.cob.userservice.api.config.AgencyMembershipBackfillExecutorConfig;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("!testing")
class AgencyDepartmentMembershipScheduler {
  private final AgencyDepartmentMembershipBackfill membership;
  private final Executor executor;

  AgencyDepartmentMembershipScheduler(
      AgencyDepartmentMembershipBackfill membership,
      @Qualifier(AgencyMembershipBackfillExecutorConfig.EXECUTOR_BEAN) Executor executor) {
    this.membership = membership;
    this.executor = executor;
  }

  @Scheduled(fixedDelayString = "${matrix.membership.backfill.retry-delay-ms:2000}")
  public void retryPendingJoins() {
    try {
      executor.execute(
          () -> TenantContext.runIn(TenantContext.TECHNICAL_TENANT_ID, membership::retryDue));
    } catch (RejectedExecutionException busy) {
      // The current sweep owns the only worker. The next tick will pick up persisted work.
    }
  }
}
