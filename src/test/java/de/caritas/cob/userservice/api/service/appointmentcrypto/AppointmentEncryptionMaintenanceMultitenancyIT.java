package de.caritas.cob.userservice.api.service.appointmentcrypto;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Review on #1884: with multitenancy on, the scheduler runs the backfill without a tenant context.
 * The tenant filter then hid every session, each row's tenant read as NULL, and existing rows were
 * sealed under tenant 0's key for good. The backfill must seal a row under its own tenant, and
 * leave a row whose tenant cannot be resolved in plaintext rather than guess one.
 */
@DataJpaTest
@TestPropertySource(properties = {"spring.profiles.active=testing", "multitenancy.enabled=true"})
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({
  AppointmentEncryptionListener.class,
  AppointmentEncryptionMaintenanceMultitenancyIT.Keys.class
})
class AppointmentEncryptionMaintenanceMultitenancyIT {

  private static final long TENANT = 7L;
  private static final BlockerFingerprint FINGERPRINT = BlockerFingerprint.withKey(new byte[32]);

  /** Imported only by this test; deliberately not a scanned configuration. */
  static class Keys {
    @Bean
    Clock multitenantMaintenanceItClock() {
      return Clock.fixed(Instant.parse("2026-12-11T10:00:00Z"), ZoneOffset.UTC);
    }

    @Bean
    InMemoryDataKeyStore multitenantMaintenanceItKeyStore() {
      return new InMemoryDataKeyStore();
    }

    @Bean
    AppointmentKeyring multitenantMaintenanceItKeyring(InMemoryDataKeyStore store, Clock clock) {
      var bytes = new byte[32];
      new SecureRandom().nextBytes(bytes);
      return new AppointmentKeyring(
          MasterKey.of(Base64.getEncoder().encodeToString(bytes), "it"), store, clock);
    }

    @Bean
    AppointmentFieldCipher multitenantMaintenanceItCipher(AppointmentKeyring keyring) {
      return new AppointmentFieldCipher(keyring);
    }
  }

  @Autowired private EntityManager entityManager;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private AppointmentKeyring keyring;
  @Autowired private Clock clock;

  private Object originalTenant;
  private final UUID id = UUID.randomUUID();

  @BeforeEach
  void rememberSessionTenant() {
    originalTenant =
        new TransactionTemplate(transactionManager)
            .execute(
                status ->
                    entityManager
                        .createNativeQuery("SELECT tenant_id FROM session WHERE id = 1")
                        .getSingleResult());
  }

  @AfterEach
  void restore() {
    inTransaction(
        () -> {
          entityManager
              .createNativeQuery("DELETE FROM session_appointment WHERE id = :id")
              .setParameter("id", id.toString())
              .executeUpdate();
          entityManager
              .createNativeQuery("UPDATE session SET tenant_id = :tenant WHERE id = 1")
              .setParameter("tenant", originalTenant)
              .executeUpdate();
        });
  }

  @Test
  void backfillShouldSealAnExistingRowUnderItsOwnTenantWithoutATenantContext() {
    insertPlaintextAppointmentOnSessionOfTenant(TENANT);

    var sealed = maintenance().run(1000).sealed();

    assertThat(sealed).isGreaterThanOrEqualTo(1);
    assertThat(keyTenantOf(id)).isEqualTo(TENANT);
  }

  @Test
  void backfillShouldLeaveARowWhoseTenantIsUnknownInPlaintext() {
    insertPlaintextAppointmentOnSessionOfTenant(null);

    maintenance().run(1000);

    assertThat(keyVersionOf(id)).isNull();
  }

  private AppointmentEncryptionMaintenance maintenance() {
    return new AppointmentEncryptionMaintenance(
        entityManager, transactionManager, keyring, clock, Duration.ofDays(2), FINGERPRINT, true);
  }

  private void insertPlaintextAppointmentOnSessionOfTenant(Long tenant) {
    inTransaction(
        () -> {
          entityManager
              .createNativeQuery("UPDATE session SET tenant_id = :tenant WHERE id = 1")
              .setParameter("tenant", tenant)
              .executeUpdate();
          entityManager
              .createNativeQuery(
                  "INSERT INTO session_appointment (id, session_id, start_time, end_time, "
                      + "status, kind, auto_declined, notice_pending, stat_recorded) VALUES "
                      + "(:id, 1, '2026-12-12 10:00:00', '2026-12-12 11:00:00', 'SCHEDULED', "
                      + "'VIDEO', false, false, false)")
              .setParameter("id", id.toString())
              .executeUpdate();
        });
  }

  private Long keyTenantOf(UUID appointment) {
    var value = columnOf(appointment, "key_tenant_id");
    return value == null ? null : ((Number) value).longValue();
  }

  private Object keyVersionOf(UUID appointment) {
    return columnOf(appointment, "key_version");
  }

  private Object columnOf(UUID appointment, String column) {
    return new TransactionTemplate(transactionManager)
        .execute(
            status ->
                entityManager
                    .createNativeQuery(
                        "SELECT " + column + " FROM session_appointment WHERE id = :id")
                    .setParameter("id", appointment.toString())
                    .getSingleResult());
  }

  private void inTransaction(Runnable work) {
    new TransactionTemplate(transactionManager).executeWithoutResult(status -> work.run());
  }
}
