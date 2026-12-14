package de.caritas.cob.userservice.api.service.appointmentcrypto;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.port.out.AppointmentDataKeyRepository;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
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
 * ADR-042 §4 with the real key table: an appointment changed in a transaction is sealed while
 * Hibernate flushes it, and the key lookups of that seal must not flush the same session again
 * (CodeRabbit on #1884). The other encryption tests use the in-memory key store, which never
 * queries.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({AppointmentEncryptionListener.class, AppointmentEncryptionJpaKeyStoreIT.Keys.class})
class AppointmentEncryptionJpaKeyStoreIT {

  private static final long TENANT = 6L;

  /** Imported only by this test; deliberately not a scanned configuration. */
  static class Keys {
    @Bean
    JpaDataKeyStore jpaKeyStoreItStore(
        AppointmentDataKeyRepository repository,
        EntityManager entityManager,
        PlatformTransactionManager transactionManager) {
      return new JpaDataKeyStore(repository, entityManager, transactionManager);
    }

    @Bean
    AppointmentKeyring jpaKeyStoreItKeyring(JpaDataKeyStore store) {
      var bytes = new byte[32];
      new SecureRandom().nextBytes(bytes);
      return new AppointmentKeyring(
          MasterKey.of(Base64.getEncoder().encodeToString(bytes), "it"), store, Clock.systemUTC());
    }

    @Bean
    AppointmentFieldCipher jpaKeyStoreItCipher(AppointmentKeyring keyring) {
      return new AppointmentFieldCipher(keyring);
    }
  }

  @Autowired private EntityManager entityManager;
  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  void aRescheduleShouldBeSealedWithKeysReadFromTheTableDuringTheFlush() {
    var id = UUID.randomUUID();
    var transaction = new TransactionTemplate(transactionManager);
    transaction.executeWithoutResult(
        status -> {
          entityManager
              .createNativeQuery("UPDATE session SET tenant_id = :tenant WHERE id = 1")
              .setParameter("tenant", TENANT)
              .executeUpdate();
          entityManager
              .createNativeQuery(
                  "INSERT INTO session_appointment (id, session_id, start_time, end_time, "
                      + "status, kind, auto_declined, notice_pending, stat_recorded) VALUES "
                      + "(:id, 1, '2026-12-08 10:00:00', '2026-12-08 11:00:00', 'SCHEDULED', "
                      + "'VIDEO', false, false, false)")
              .setParameter("id", id.toString())
              .executeUpdate();
        });

    // Several changed rows in one flush: the seal of the first queries the key table while the
    // flush still has the others queued.
    var other = UUID.randomUUID();
    transaction.executeWithoutResult(
        status ->
            entityManager
                .createNativeQuery(
                    "INSERT INTO session_appointment (id, session_id, start_time, end_time, "
                        + "status, kind, auto_declined, notice_pending, stat_recorded) VALUES "
                        + "(:id, 1, '2026-12-09 10:00:00', '2026-12-09 11:00:00', 'SCHEDULED', "
                        + "'VIDEO', false, false, false)")
                .setParameter("id", other.toString())
                .executeUpdate());
    transaction.executeWithoutResult(
        status -> {
          for (var row : new UUID[] {id, other}) {
            var appointment = entityManager.find(SessionAppointment.class, row);
            appointment.setStartTime(appointment.getStartTime().plus(Duration.ofDays(1)));
            appointment.setEndTime(appointment.getEndTime().plus(Duration.ofDays(1)));
          }
        });

    var keys =
        transaction.execute(
            status ->
                entityManager
                    .createNativeQuery(
                        "SELECT COUNT(*) FROM session_appointment WHERE id IN (:a, :b) "
                            + "AND key_tenant_id = :tenant AND start_time_enc IS NOT NULL")
                    .setParameter("a", id.toString())
                    .setParameter("b", other.toString())
                    .setParameter("tenant", TENANT)
                    .getSingleResult());
    assertThat(((Number) keys).longValue()).isEqualTo(2);
    transaction.executeWithoutResult(
        status ->
            entityManager
                .createNativeQuery("DELETE FROM session_appointment WHERE id IN (:a, :b)")
                .setParameter("a", id.toString())
                .setParameter("b", other.toString())
                .executeUpdate());
  }
}
