package de.caritas.cob.userservice.api.service.appointmentcrypto;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.port.out.AppointmentDataKeyRepository;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The appointment data key queries on the real MariaDB schema (UserService#1880, review of #1882):
 * master key ids the column's collation weighs alike stay apart, and each tenant's newest version
 * is found.
 *
 * <p>The start check and the re-wrap scan the whole table, so each test empties it: {@code
 * LIQUIBASE_IT_DB_URL} must name a throwaway database, as the CI MariaDB contract does.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AppointmentDataKeyMariaDbIT {

  private static final long TENANT = 918_801L;
  private static final long OTHER_TENANT = 918_802L;
  private static final Instant NOW = Instant.parse("2026-12-09T00:00:00Z");

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url", () -> System.getenv("LIQUIBASE_IT_DB_URL"));
    r.add(
        "spring.datasource.username",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_USERNAME", "root"));
    r.add(
        "spring.datasource.password",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_PASSWORD", "root"));
    r.add("spring.liquibase.enabled", () -> "true");
    r.add("spring.liquibase.change-log", () -> "classpath:db/changelog/userservice-master.xml");
    r.add("spring.liquibase.contexts", () -> "dev,seed");
    r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    r.add("multitenancy.enabled", () -> "false");
  }

  @Autowired private AppointmentDataKeyRepository repository;
  @Autowired private EntityManager entityManager;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private JdbcTemplate jdbc;

  private JpaDataKeyStore store;

  @BeforeEach
  @AfterEach
  void removeKeys() {
    jdbc.update("DELETE FROM appointment_data_key");
    store = new JpaDataKeyStore(repository, entityManager, transactionManager);
  }

  /**
   * Pairs the column's utf8mb4 collation takes for one id: emoji of the same weight, accents, case,
   * trailing spaces.
   */
  static Stream<Arguments> idsTheCollationTakesForOne() {
    return Stream.of(
        Arguments.of("key\uD83D\uDE00", "key\uD83D\uDE01"),
        Arguments.of("schl\u00FCssel-2", "schlussel-2"),
        Arguments.of("m1", "M1"),
        Arguments.of("m1", "m1 "));
  }

  @ParameterizedTest
  @MethodSource("idsTheCollationTakesForOne")
  void aKeyOfThePreviousMasterKeyShouldBeRewrappedAlthoughTheColumnTakesBothIdsForOne(
      String previousId, String currentId) {
    var previous = randomMasterKey(previousId);
    var current = randomMasterKey(currentId);
    new AppointmentKeyring(previous, store, clock()).current(TENANT);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM appointment_data_key"
                    + " WHERE tenant_id = ? AND master_key_id = ?",
                Integer.class,
                TENANT,
                currentId))
        .as("precondition: the column's collation takes both ids for one")
        .isEqualTo(1);

    assertThat(store.wrappedByOtherThan(currentId))
        .extracting(StoredDataKey::tenantId)
        .contains(TENANT);
    var keyring = new AppointmentKeyring(current, previous, store, clock());
    keyring.checkMasterKeys();

    assertThat(keyring.rewrapUnderCurrentMasterKey()).isEqualTo(1);
    assertThat(store.find(TENANT, 1).orElseThrow().masterKeyId()).isEqualTo(currentId);
    assertThat(store.wrappedByOtherThan(currentId))
        .extracting(StoredDataKey::tenantId)
        .doesNotContain(TENANT);
    new AppointmentKeyring(current, store, clock()).checkMasterKeys();
  }

  @Test
  void newestPerTenantShouldReturnEachTenantsNewestVersion() {
    var keyring = new AppointmentKeyring(randomMasterKey("m1"), store, clock());
    keyring.current(TENANT);
    keyring.rotate(TENANT);
    keyring.rotate(TENANT);
    keyring.current(OTHER_TENANT);

    assertThat(store.newestPerTenant())
        .filteredOn(n -> n.tenantId() == TENANT || n.tenantId() == OTHER_TENANT)
        .containsExactly(
            new NewestDataKey(TENANT, 3, NOW), new NewestDataKey(OTHER_TENANT, 1, NOW));
  }

  private static Clock clock() {
    return Clock.fixed(NOW, ZoneOffset.UTC);
  }

  private static MasterKey randomMasterKey(String id) {
    var bytes = new byte[MasterKey.KEY_BYTES];
    new SecureRandom().nextBytes(bytes);
    return MasterKey.of(Base64.getEncoder().encodeToString(bytes), id);
  }
}
