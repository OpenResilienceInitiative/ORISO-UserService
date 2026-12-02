package de.caritas.cob.userservice.api.service.statistics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/**
 * UserService#1028: the legacy statistics events (registration with age, gender, postcode and the
 * plain user id; session assignment, archive and deletion; account deletion) went to the RabbitMQ
 * exchange {@code statistics.topic}, which nothing consumes. They are removed, not switched off, so
 * a deployment that still sets {@code STATISTICS_ENABLED=true} has nothing left to turn on.
 * Statistics for add-ons follow ADR-034 (pulled by the AddonService, aggregated and anonymous).
 */
class LegacyStatisticsEventsRemovedTest {

  private static final String LEGACY = "de.caritas.cob.userservice.api.service.statistics.";

  @Test
  void theLegacyPublisherAndItsEventsShouldNotExist() {
    for (String name :
        new String[] {
          "StatisticsService",
          "event.StatisticsEvent",
          "event.RegistrationStatisticsEvent",
          "event.AssignSessionStatisticsEvent",
          "event.ArchiveOrDeleteSessionStatisticsEvent",
          "event.DeleteAccountStatisticsEvent"
        }) {
      assertThatThrownBy(() -> Class.forName(LEGACY + name))
          .as(name)
          .isInstanceOf(ClassNotFoundException.class);
    }
  }

  @Test
  void theConfigurationShouldNotNameTheLegacyExchangeOrItsSwitch() throws IOException {
    var properties = new Properties();
    try (InputStream in = getClass().getResourceAsStream("/application.properties")) {
      properties.load(in);
    }

    assertThat(properties)
        .doesNotContainKeys("statistics.enabled", "statistics.rabbitmq.exchange.name");
  }
}
