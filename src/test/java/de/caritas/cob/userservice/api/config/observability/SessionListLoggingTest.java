package de.caritas.cob.userservice.api.config.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

class SessionListLoggingTest {
  private static final String WEB = "org.springframework.web";
  private static final String MVC = WEB + ".servlet.mvc.method.annotation";
  private static final String PRIVATE_TOPIC = "private-session-topic";

  @ParameterizedTest
  @ValueSource(strings = {"dev", "staging", "testing", "prod"})
  void springDoesNotWriteListContentsOrQueryValuesToTheLog(String profile) throws Exception {
    var config =
        PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));
    PropertiesLoaderUtils.fillProperties(
        config, new ClassPathResource("application-" + profile + ".properties"));
    assertThat(level(config, WEB + ".client.RestTemplate", null)).isEqualTo(Level.INFO);
    assertThat(level(config, WEB + ".HttpLogging", null)).isEqualTo(Level.INFO);
    var web = (Logger) LoggerFactory.getLogger(WEB);
    var mvc = (Logger) LoggerFactory.getLogger(MVC);
    var previousWeb = web.getLevel();
    var previousMvc = mvc.getLevel();
    var events = new ListAppender<ILoggingEvent>();
    events.start();
    web.addAppender(events);
    try {
      web.setLevel(level(config, WEB, Level.INFO));
      mvc.setLevel(level(config, MVC, null));
      @RestController
      class ListFixture {
        @GetMapping("/sessions")
        public List<Map<String, String>> sessions() {
          return List.of(Map.of("topic", PRIVATE_TOPIC));
        }
      }
      var result =
          MockMvcBuilders.standaloneSetup(new ListFixture())
              .build()
              .perform(get("/sessions?room=private-room-id"))
              .andExpect(status().isOk())
              .andReturn();
      assertThat(result.getResponse().getContentAsString()).contains(PRIVATE_TOPIC);
      for (var event : events.list) {
        assertThat(event.getFormattedMessage()).doesNotContain(PRIVATE_TOPIC, "private-room-id");
      }
    } finally {
      mvc.setLevel(previousMvc);
      web.setLevel(previousWeb);
      web.detachAppender(events);
      events.stop();
    }
  }

  private static Level level(Properties config, String key, Level fallback) {
    return Level.toLevel(config.getProperty("logging.level." + key), fallback);
  }
}
