package de.caritas.cob.userservice.api.workflow.appointmentinteraction.scheduler;

import static org.apache.commons.lang3.BooleanUtils.isTrue;

import de.caritas.cob.userservice.api.service.sessionappointment.AppointmentInteractionAnnouncement;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * ORISO-UserService#1837: announces the appointments that have ended every few minutes and sends
 * again what the broker did not confirm before. One replica runs at a time, and each event is
 * reserved on its appointment's row, so no two replicas send the same one at once.
 */
@Component
@Profile("!testing")
@RequiredArgsConstructor
@Slf4j
public class AppointmentInteractionScheduler {

  static final String TASK_NAME = "appointment-interaction-announcement";

  private final @NonNull AppointmentInteractionAnnouncement announcement;
  private final @NonNull TenantContextProvider tenantContextProvider;
  private final @NonNull ScheduledTaskClaimService taskClaimService;
  private final @NonNull Clock clock;

  @Value("${appointment.interaction-announcement.enabled:true}")
  private Boolean enabled;

  /** Without lifecycle events nothing would be sent, so the appointments are left alone. */
  @Value("${lifecycle.events.enabled:true}")
  private Boolean lifecycleEventsEnabled;

  @Scheduled(cron = "${appointment.interaction-announcement.cron:0 */5 * * * *}")
  public void announceEndedAppointments() {
    if (!isTrue(enabled)
        || !isTrue(lifecycleEventsEnabled)
        || !taskClaimService.tryClaim(TASK_NAME, Duration.ofMinutes(4))) {
      return;
    }
    tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
    try {
      int announced = announcement.announceEnded(Instant.now(clock));
      if (announced > 0) {
        log.info("Announced {} ended appointment(s) as session interactions", announced);
      }
    } finally {
      TenantContext.clear();
    }
  }
}
