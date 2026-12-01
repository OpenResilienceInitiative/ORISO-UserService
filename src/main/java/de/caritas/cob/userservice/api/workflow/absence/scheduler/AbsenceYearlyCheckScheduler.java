package de.caritas.cob.userservice.api.workflow.absence.scheduler;

import de.caritas.cob.userservice.api.service.absence.AbsenceYearlyCheck;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * ORISO-Frontend#2500: on 3 January the counselling-centre admins learn which of their counsellors
 * have an absence without dates still running. One replica sends it; the claim outlives the run, so
 * a second replica firing the same morning sends nothing.
 */
@Component
@Profile("!testing")
@RequiredArgsConstructor
@Slf4j
public class AbsenceYearlyCheckScheduler {

  static final String TASK_NAME = "absence-yearly-check";

  private final @NonNull AbsenceYearlyCheck check;
  private final @NonNull TenantContextProvider tenantContextProvider;
  private final @NonNull ScheduledTaskClaimService taskClaimService;

  @Scheduled(cron = "${absence.yearly-check.cron:0 0 8 3 1 *}", zone = "Europe/Berlin")
  public void sendYearlyCheck() {
    if (!taskClaimService.tryClaim(TASK_NAME, Duration.ofHours(12))) {
      return;
    }
    tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
    try {
      log.info("The yearly absence check sent {} mail(s)", check.run());
    } finally {
      TenantContext.clear();
    }
  }
}
