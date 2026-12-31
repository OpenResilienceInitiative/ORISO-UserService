package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import de.caritas.cob.userservice.api.adapters.web.controller.interceptor.ApiResponseEntityExceptionHandler;
import de.caritas.cob.userservice.api.service.LogService;
import de.caritas.cob.userservice.testutils.DeployedLogEncoder;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.ServletWebRequest;

/**
 * Real MariaDB errors, logged by the driver, the exception handler and LogService, contain no
 * stored or submitted value in the deployed log format (#1802). Uses a temporary table only.
 */
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
class DatabaseValueLogMaskingMariaDbIT {

  private static final String DRIVER_LOGGER = "org.mariadb.jdbc.message.server.ErrorPacket";
  private static final List<String> FAILING =
      List.of(
          "INSERT INTO masking VALUES ('SYNTHUSER', 'SYNTHROOM', NULL, NULL)",
          "INSERT INTO masking VALUES ('a', 'b', 'SYNTHDATE', NULL)",
          "INSERT INTO masking VALUES ('c', 'd', NULL, 'SYNTHNUMBER')",
          "UPDATE masking SET amount = 1 WHERE amount + 'SYNTHDOUBLE' IS NULL");

  @Test
  void valuesInMariaDbErrors_Should_NotBeLogged() throws Exception {
    var encoder = new DeployedLogEncoder();
    var driver = (Logger) LoggerFactory.getLogger(DRIVER_LOGGER);
    Level priorLevel = driver.getLevel();
    var root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    var logs = new ListAppender<ILoggingEvent>();
    logs.start();
    root.addAppender(logs);
    try (Connection c = connect();
        var statement = c.createStatement()) {
      statement.execute("SET SESSION sql_mode = 'STRICT_ALL_TABLES'");
      statement.execute(
          "CREATE TEMPORARY TABLE masking (user_id VARCHAR(40), room VARCHAR(40), at DATETIME, amount INT, UNIQUE KEY uk_masking (user_id, room))");
      statement.execute("INSERT INTO masking VALUES ('SYNTHUSER', 'SYNTHROOM', NULL, 1)");
      // Connector/J 3.5.11 moved ErrorPacket from WARN to DEBUG. Exercise the real driver
      // event without changing the deployed log levels or enabling other JDBC diagnostics.
      driver.setLevel(Level.DEBUG);
      for (String sql : FAILING) {
        SQLException failure = failure(statement, sql);
        assertThat(failure.getMessage()).as("the raw error of: %s", sql).contains("SYNTH");
        var wrapped =
            new ConstraintViolationException("[" + failure.getMessage() + "]", failure, null);
        new ApiResponseEntityExceptionHandler()
            .handleJPAConstraintViolationException(
                wrapped, new ServletWebRequest(new MockHttpServletRequest()));
        LogService.logInternalServerError(wrapped);
      }
    } finally {
      driver.setLevel(priorLevel);
      root.detachAppender(logs);
    }

    var rendered = logs.list.stream().map(encoder::render).toList();
    assertThat(logs.list)
        .extracting(ILoggingEvent::getLoggerName)
        .contains(
            DRIVER_LOGGER,
            ApiResponseEntityExceptionHandler.class.getName(),
            LogService.class.getName());
    assertThat(logs.list)
        .filteredOn(event -> DRIVER_LOGGER.equals(event.getLoggerName()))
        .hasSize(FAILING.size());
    assertThat(rendered).noneMatch(line -> line.contains("SYNTH"));
    assertThat(rendered).anyMatch(line -> line.contains("1062") && line.contains("uk_masking"));
  }

  private static SQLException failure(java.sql.Statement statement, String sql) {
    try {
      statement.execute(sql);
    } catch (SQLException expected) {
      return expected;
    }
    throw new AssertionError("MariaDB accepted: " + sql);
  }

  private static Connection connect() throws SQLException {
    return DriverManager.getConnection(
        System.getenv("LIQUIBASE_IT_DB_URL"),
        System.getenv().getOrDefault("LIQUIBASE_IT_DB_USERNAME", "root"),
        System.getenv().getOrDefault("LIQUIBASE_IT_DB_PASSWORD", "root"));
  }
}
