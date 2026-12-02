package de.caritas.cob.userservice.api.workflow.absence.scheduler;

import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.service.sessionappointment.AbsenceAppointmentCancellation;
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
 * ORISO-Frontend#2500: every hour, the absences still switched on cancel what falls into them
 * before the next Monday. An absence without dates thus extends into each new week as it begins,
 * and a booking made inside an absence is cancelled within the hour. One replica runs it at a time,
 * and a second run finds nothing left to cancel.
 */
@Component
@Profile("!testing")
@RequiredArgsConstructor
@Slf4j
public class AbsenceAppointmentSweepScheduler {

  static final String TASK_NAME = "absence-appointment-sweep";

  private final @NonNull ConsultantRepository consultants;
  private final @NonNull AbsenceAppointmentCancellation cancellation;
  private final @NonNull TenantContextProvider tenantContextProvider;
  private final @NonNull ScheduledTaskClaimService taskClaimService;

  @Scheduled(cron = "${absence.appointment-sweep.cron:0 5 * * * *}", zone = "Europe/Berlin")
  public void sweep() {
    if (!taskClaimService.tryClaim(TASK_NAME, Duration.ofMinutes(30))) {
      return;
    }
    tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
    try {
      int cancelled = 0;
      for (var consultant : consultants.findByAbsentIsTrueAndDeleteDateIsNull()) {
        try {
          cancelled += cancellation.sweep(consultant);
        } catch (RuntimeException failure) {
          log.warn(
              "The absence sweep failed for one counsellor; the next run retries ({})",
              failure.getClass().getSimpleName());
        }
      }
      if (cancelled > 0) {
        log.info("The absence sweep cancelled {} appointment(s)", cancelled);
      }
    } finally {
      TenantContext.clear();
    }
  }
}
