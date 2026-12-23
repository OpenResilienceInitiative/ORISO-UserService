package de.caritas.cob.userservice.api.workflow.calendarconflict.scheduler;

import static org.apache.commons.lang3.BooleanUtils.isTrue;

import de.caritas.cob.userservice.api.service.calendar.CalendarConflictSweep;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Settles open calendar conflicts every five minutes (ADR-020, ORISO-UserService#1000): the latest
 * a conflict cancels its appointment is 15 minutes before the start, so the run must be well below
 * that. One replica runs each sweep; the sweep itself is safe to repeat.
 *
 * <p>Off unless {@code calendar.conflict-sweep.enabled=true}: the app does not show the conflict,
 * its deadline or the {@code appointment.cancelled.conflict} notice yet (review of #1978), so
 * nothing is cancelled automatically until that part is released with it. Conflicts are still
 * recorded and returned by the calendar.
 */
@Component
@RequiredArgsConstructor
public class CalendarConflictSweepScheduler {

  static final String TASK_NAME = "calendar-conflict-sweep";

  private final CalendarConflictSweep sweep;
  private final TenantContextProvider tenantContextProvider;
  private final ScheduledTaskClaimService taskClaimService;
  private final Clock clock;

  @Value("${calendar.conflict-sweep.enabled:false}")
  private Boolean enabled;

  @Scheduled(cron = "${calendar.conflict-sweep.cron:0 */5 * * * ?}")
  public void settleConflicts() {
    if (!isTrue(enabled)) {
      return;
    }
    if (!taskClaimService.tryClaim(TASK_NAME, Duration.ofMinutes(4))) {
      return;
    }
    tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
    try {
      sweep.run(Instant.now(clock));
    } finally {
      TenantContext.clear();
    }
  }
}
