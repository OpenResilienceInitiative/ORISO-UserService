package de.caritas.cob.userservice.api.service;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Replays the same worker contract against the migrated schema and real DATETIME precision. */
@Testcontainers
class CaseHandoverPowerRestoreMariaDbIT extends CaseHandoverPowerRestoreTest {
  @Container
  private static final MariaDBContainer<?> DATABASE =
      new MariaDBContainer<>("mariadb:10.11").withDatabaseName("userservice");

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) {
    properties.add("spring.datasource.url", DATABASE::getJdbcUrl);
    properties.add("spring.datasource.username", DATABASE::getUsername);
    properties.add("spring.datasource.password", DATABASE::getPassword);
    properties.add("spring.datasource.driver-class-name", DATABASE::getDriverClassName);
    properties.add(
        "spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.MariaDBDialect");
    properties.add("spring.sql.init.mode", () -> "never");
    properties.add("spring.jpa.defer-datasource-initialization", () -> "false");
    properties.add("spring.liquibase.enabled", () -> "true");
    properties.add("spring.liquibase.contexts", () -> "dev,seed");
    properties.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
  }
}
