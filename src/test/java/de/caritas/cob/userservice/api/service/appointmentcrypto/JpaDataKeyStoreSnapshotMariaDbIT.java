package de.caritas.cob.userservice.api.service.appointmentcrypto;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.port.out.AppointmentDataKeyRepository;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MariaDBContainer;

/**
 * CodeRabbit on #1884, on MariaDB at REPEATABLE READ: a transaction whose snapshot began before
 * another replica stored a new data key version can still be handed a row sealed with it by a
 * locking read. Looking that version up must not fail for the snapshot's sake.
 */
@DataJpaTest
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class JpaDataKeyStoreSnapshotMariaDbIT {

  private static final long TENANT = 47L;

  private static final MariaDBContainer<?> DATABASE =
      new MariaDBContainer<>(System.getProperty("it.mariadb.image", "mariadb:10.11"))
          .withDatabaseName("userservice");

  static {
    DATABASE.start();
  }

  @DynamicPropertySource
  static void databaseProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", DATABASE::getJdbcUrl);
    registry.add("spring.datasource.username", DATABASE::getUsername);
    registry.add("spring.datasource.password", DATABASE::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "org.mariadb.jdbc.Driver");
    registry.add("spring.liquibase.enabled", () -> "true");
    registry.add(
        "spring.liquibase.change-log", () -> "classpath:db/changelog/userservice-master.xml");
    registry.add("spring.liquibase.contexts", () -> "dev,seed");
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    registry.add(
        "spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.MariaDBDialect");
    registry.add("spring.jpa.defer-datasource-initialization", () -> "false");
    registry.add("spring.sql.init.mode", () -> "never");
    registry.add(
        "spring.datasource.hikari.transaction-isolation", () -> "TRANSACTION_REPEATABLE_READ");
  }

  @Autowired private AppointmentDataKeyRepository repository;
  @Autowired private EntityManager entityManager;
  @Autowired private PlatformTransactionManager transactionManager;

  @AfterEach
  void removeKeys() {
    repository.delete(TENANT, 1);
  }

  @Test
  void aVersionCommittedAfterTheCallersSnapshotShouldBeFound() {
    var store = new JpaDataKeyStore(repository, entityManager, transactionManager);
    var key =
        new StoredDataKey(TENANT, 1, new byte[60], "m1", Instant.parse("2026-12-09T00:00:00Z"));

    var found =
        new TransactionTemplate(transactionManager)
            .execute(
                status -> {
                  // The snapshot begins here, before the other replica stores the version.
                  assertThat(repository.versions(TENANT)).isEmpty();
                  assertThat(
                          CompletableFuture.supplyAsync(() -> store.insert(key))
                              .orTimeout(15, TimeUnit.SECONDS)
                              .join())
                      .isTrue();
                  assertThat(repository.find(TENANT, 1))
                      .as("the caller's own snapshot does not see the version")
                      .isEmpty();
                  return store.find(TENANT, 1);
                });

    assertThat(found).as("the version is read where it is committed").isPresent();
  }
}
