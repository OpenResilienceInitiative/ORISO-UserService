package de.caritas.cob.userservice.api.service.temporaryaccount;

import de.caritas.cob.userservice.api.model.TemporaryAccountSettings;
import de.caritas.cob.userservice.api.port.out.TemporaryAccountSettingsRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * After how long a live chat nobody ended is ended by the hourly clean-up (ORISO-Admin#1366),
 * counted from the last change of the session, in practice from its acceptance: messages do not
 * touch the session. The platform admin chooses it in hours; until then the deployment's {@code
 * user.anonymous.deactivateworkflow.periodMinutes} applies.
 */
@Component
public class LiveChatEndPeriod {

  private static final int MINUTES_PER_HOUR = 60;

  private final TemporaryAccountSettingsRepository repository;
  private final int deploymentMinutes;

  public LiveChatEndPeriod(
      TemporaryAccountSettingsRepository repository,
      @Value("${user.anonymous.deactivateworkflow.periodMinutes:360}") int deploymentMinutes) {
    this.repository = repository;
    this.deploymentMinutes = deploymentMinutes;
  }

  public int minutes() {
    return repository
        .findById(TemporaryAccountSettings.SINGLETON_ID)
        .map(TemporaryAccountSettings::getLiveChatEndAfterHours)
        .map(hours -> hours * MINUTES_PER_HOUR)
        .orElse(deploymentMinutes);
  }

  /** The period in hours as the platform admin sees it. */
  int effectiveHours(TemporaryAccountSettings settings) {
    return settings.getLiveChatEndAfterHours() != null
        ? settings.getLiveChatEndAfterHours()
        : Math.ceilDiv(deploymentMinutes, MINUTES_PER_HOUR);
  }
}
