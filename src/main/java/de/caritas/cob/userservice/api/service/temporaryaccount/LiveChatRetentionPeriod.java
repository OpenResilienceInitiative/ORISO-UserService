package de.caritas.cob.userservice.api.service.temporaryaccount;

import de.caritas.cob.userservice.api.model.TemporaryAccountSettings;
import de.caritas.cob.userservice.api.port.out.TemporaryAccountSettingsRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * How long an ended live chat stays before the anonymous clean-up deletes it (ORISO-Admin#1366).
 * The platform admin chooses it in hours; until then the deployment's {@code
 * user.anonymous.deleteworkflow.periodMinutes} applies. The clean-up runs hourly, so a chat becomes
 * due one hour before the chosen period ends and is gone by then at the latest.
 */
@Component
public class LiveChatRetentionPeriod {

  private static final int MINUTES_PER_HOUR = 60;

  private final TemporaryAccountSettingsRepository repository;
  private final int deploymentMinutes;

  public LiveChatRetentionPeriod(
      TemporaryAccountSettingsRepository repository,
      @Value("${user.anonymous.deleteworkflow.periodMinutes:2820}") int deploymentMinutes) {
    this.repository = repository;
    this.deploymentMinutes = deploymentMinutes;
  }

  /** Minutes after its last status change from which a chat is due. */
  public int minutes() {
    return repository
        .findById(TemporaryAccountSettings.SINGLETON_ID)
        .map(TemporaryAccountSettings::getLiveChatRetentionHours)
        .map(hours -> (hours - 1) * MINUTES_PER_HOUR)
        .orElse(deploymentMinutes);
  }

  /** The period in hours as the platform admin sees it. */
  int effectiveHours(TemporaryAccountSettings settings) {
    return settings.getLiveChatRetentionHours() != null
        ? settings.getLiveChatRetentionHours()
        : Math.ceilDiv(deploymentMinutes, MINUTES_PER_HOUR) + 1;
  }
}
