package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.DraftMessage;
import jakarta.persistence.EntityManager;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.UUID;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MariaDBContainer;

/**
 * Permanent schema drift guard (Liquibase Re-Enablement Plan 2026-07-04, package L1).
 *
 * <p>Contract: point {@code LIQUIBASE_IT_DB_URL} at an EMPTY MariaDB database that is named {@code
 * userservice} — the base schema file ({@code 0001_initsql/initTables.sql}) hardcodes the {@code
 * userservice.} schema prefix, so other database names fail. Liquibase then applies the single
 * master changelog ({@code db/changelog/userservice-master.xml}) from scratch and Hibernate
 * validates the resulting schema against ALL mapped JPA entities ({@code ddl-auto=validate}). If a
 * schema change is introduced through an entity without a matching changeset (or with an
 * incompatible type), the application context fails to start and this test goes red.
 *
 * <p>Run locally, e.g.:
 *
 * <pre>
 *   docker run -d --name drift-mariadb -p 3312:3306 -e MARIADB_ROOT_PASSWORD=root \
 *     -e MARIADB_DATABASE=userservice mariadb:11.0.6
 *   LIQUIBASE_IT_DB_URL=jdbc:mariadb://127.0.0.1:3312/userservice \
 *     ./mvnw test -Dtest=DatabaseChangelogDriftIT -DfailIfNoTests=true
 * </pre>
 *
 * <p>Optional: {@code LIQUIBASE_IT_DB_USERNAME} / {@code LIQUIBASE_IT_DB_PASSWORD} (default {@code
 * root} / {@code root}).
 *
 * <p>Deliberately does NOT use the {@code testing} Spring profile — that profile is H2/create-drop
 * based and would bypass both Liquibase and MariaDB semantics. (The project's Testcontainers 1.17.6
 * dependency predates current Docker Desktop API versions and cannot bootstrap containers, hence
 * the env-var-provided database.)
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
class DatabaseChangelogDriftIT {

  private static final String NOTIFICATION_READ_DAY_CHANGELOG =
      "db/changelog/changeset/20261121_event_notification_read_day/changeSet.xml";

  @DynamicPropertySource
  private static void databaseProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", () -> System.getenv("LIQUIBASE_IT_DB_URL"));
    registry.add(
        "spring.datasource.username",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_USERNAME", "root"));
    registry.add(
        "spring.datasource.password",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_PASSWORD", "root"));
    registry.add("spring.liquibase.enabled", () -> "true");
    registry.add(
        "spring.liquibase.change-log", () -> "classpath:db/changelog/userservice-master.xml");
    // exercise the widest context set (dev incl. seed/demo changesets)
    registry.add("spring.liquibase.contexts", () -> "dev,seed");
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
  }

  @Autowired private EntityManager entityManager;

  @Test
  void freshDatabaseBuiltFromChangelogShouldSatisfyJpaEntityModel() {
    // Reaching this point means: Liquibase applied userservice-master.xml AND Hibernate
    // schema validation passed for every mapped entity.
    assertThat(entityManager).isNotNull();
    Number changesets =
        (Number)
            entityManager
                .createNativeQuery("SELECT COUNT(*) FROM DATABASECHANGELOG")
                .getSingleResult();
    // 59 changesets applied as of package L1 (2026-07-04); only ever grows.
    assertThat(changesets.longValue())
        .as("number of applied Liquibase changesets")
        .isGreaterThanOrEqualTo(59);
  }

  /**
   * ORISO-Frontend#1605, decision of 19 Dec 2026: the deletion of registrations without a first
   * message only reaches accounts registered since the changeset ran, recorded on the UTC clock.
   */
  @Test
  void recordsWhenTheRegistrationDeletionRuleWasDeployed() {
    Number minutesAgo =
        (Number)
            entityManager
                .createNativeQuery(
                    "SELECT TIMESTAMPDIFF(MINUTE, active_since, UTC_TIMESTAMP(6))"
                        + " FROM feature_activation"
                        + " WHERE feature = 'registration-without-first-message-deletion'")
                .getSingleResult();
    // The database was built empty for this run, so the changeset ran moments ago.
    assertThat(minutesAgo.longValue()).isBetween(0L, 120L);
  }

  @Test
  void migratedMariaDbColumnStoresProtectedCiphertextBeyondTheLegacyTextLimit() {
    Object type =
        entityManager
            .createNativeQuery(
                """
                SELECT DATA_TYPE FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE()
                  AND TABLE_NAME = 'draft_message' AND COLUMN_NAME = 'text'
                """)
            .getSingleResult();
    assertThat(type).isEqualTo("mediumtext");

    String scope = "draft.v1." + "a".repeat(43);
    String ciphertext = "draft.v1." + "b".repeat(16) + "." + "c".repeat(90_000);
    var now = LocalDateTime.now();
    var row =
        DraftMessage.builder()
            .userId(UUID.randomUUID().toString())
            .scopeKey(scope)
            .protectedScopeKey(scope)
            .text(ciphertext)
            .createDate(now)
            .updateDate(now)
            .build();
    entityManager.persist(row);
    entityManager.flush();
    entityManager.clear();

    assertThat(entityManager.find(DraftMessage.class, row.getId()).getText()).isEqualTo(ciphertext);
  }

  @Test
  void readDayMigrationPreservesNullAndNormalizesHistoricalAndLegacyWrites() throws Exception {
    try (var database =
        new MariaDBContainer<>(System.getProperty("it.mariadb.image", "mariadb:10.11"))
            .withDatabaseName("userservice")) {
      database.start();
      try (var connection =
              DriverManager.getConnection(
                  database.getJdbcUrl(), database.getUsername(), database.getPassword());
          var sql = connection.createStatement()) {
        sql.execute(
            """
            CREATE TABLE event_notification (
              id BIGINT PRIMARY KEY,
              recipient_user_id VARCHAR(36) NOT NULL,
              read_date DATETIME(3),
              create_date DATETIME(3) NOT NULL,
              INDEX idx_event_notification_recipient_read (recipient_user_id, read_date)
            )
            """);
        sql.execute(
            """
            INSERT INTO event_notification VALUES
              (1, 'recipient', '2026-11-19 23:59:59.999', '2026-11-18 12:30:45.678'),
              (2, 'recipient', NULL, '2026-11-18 12:30:45.678'),
              (3, 'recipient', NULL, '2026-11-18 12:30:45.678')
            """);

        var liquibaseDatabase =
            DatabaseFactory.getInstance()
                .findCorrectDatabaseImplementation(new JdbcConnection(connection));
        try (var migration =
            new Liquibase(
                NOTIFICATION_READ_DAY_CHANGELOG,
                new ClassLoaderResourceAccessor(),
                liquibaseDatabase)) {
          migration.update(new Contexts(), new LabelExpression());
          sql.execute(
              """
              INSERT INTO event_notification VALUES
                (4, 'recipient', '2026-11-21 19:30:45.678', '2026-11-20 12:30:45.678')
              """);
          try (var update =
              connection.prepareStatement(
                  "UPDATE event_notification SET read_date = ? WHERE id = 3")) {
            update.setObject(1, LocalDateTime.of(2026, 11, 20, 23, 59, 59, 999_000_000));
            assertThat(update.executeUpdate()).isEqualTo(1);
          }
          try (var rows =
              sql.executeQuery(
                  "SELECT read_date, create_date FROM event_notification ORDER BY id")) {
            assertThat(rows.getMetaData().getColumnTypeName(1)).isEqualToIgnoringCase("datetime");
            assertThat(rows.getMetaData().getScale(1)).isEqualTo(3);
            assertThat(rows.next()).isTrue();
            assertThat(rows.getObject(1, LocalDateTime.class))
                .isEqualTo(LocalDateTime.of(2026, 11, 19, 0, 0));
            assertThat(rows.getObject(2, LocalDateTime.class))
                .isEqualTo(LocalDateTime.of(2026, 11, 18, 12, 30, 45, 678_000_000));
            assertThat(rows.next()).isTrue();
            assertThat(rows.getObject(1)).isNull();
            assertThat(rows.next()).isTrue();
            assertThat(rows.getObject(1, LocalDateTime.class))
                .isEqualTo(LocalDateTime.of(2026, 11, 20, 0, 0));
            assertThat(rows.next()).isTrue();
            assertThat(rows.getObject(1, LocalDateTime.class))
                .isEqualTo(LocalDateTime.of(2026, 11, 21, 0, 0));
            assertThat(rows.next()).isFalse();
          }

          migration.rollback(3, new Contexts(), new LabelExpression());
          sql.execute(
              "UPDATE event_notification SET read_date = '2026-11-20 11:30:00' WHERE id = 3");
          try (var rows =
              sql.executeQuery(
                  "SELECT read_date FROM event_notification WHERE id IN (1, 3) ORDER BY id")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getObject(1, LocalDateTime.class))
                .isEqualTo(LocalDateTime.of(2026, 11, 19, 0, 0));
            assertThat(rows.next()).isTrue();
            assertThat(rows.getObject(1, LocalDateTime.class))
                .isEqualTo(LocalDateTime.of(2026, 11, 20, 11, 30));
          }
        }
      }
    }
  }
}
