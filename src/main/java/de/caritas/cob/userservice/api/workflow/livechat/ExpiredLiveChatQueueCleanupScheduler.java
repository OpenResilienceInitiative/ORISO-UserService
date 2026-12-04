package de.caritas.cob.userservice.api.workflow.livechat;

import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Runs {@link ExpiredLiveChatQueueCleanup} every minute, on one replica at a time. */
@Component
@RequiredArgsConstructor
public class ExpiredLiveChatQueueCleanupScheduler {

  private static final String TASK_NAME = "expired-live-chat-queue-cleanup";

  private final @NonNull ExpiredLiveChatQueueCleanup cleanup;
  private final @NonNull TenantContextProvider tenantContextProvider;
  private final @NonNull ScheduledTaskClaimService taskClaimService;

  @Value("${live.chat.queue.expiredGuestCleanup.claim.duration:PT50S}")
  private Duration claimDuration;

  @Scheduled(cron = "${live.chat.queue.expiredGuestCleanup.cron:0 * * * * ?}")
  public void deleteExpiredGuests() {
    if (!taskClaimService.tryClaim(TASK_NAME, claimDuration)) {
      return;
    }
    tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
    cleanup.deleteExpiredGuests();
  }
}
