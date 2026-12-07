package de.caritas.cob.userservice.api.service.appointmentcrypto;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.port.out.AppointmentDataKeyRepository;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The wrapped data keys in the real table (UserService#1880 checkpoint 3). */
@DataJpaTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class JpaDataKeyStoreIT {

  @Autowired private AppointmentDataKeyRepository repository;
  @Autowired private EntityManager entityManager;
  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  void keysShouldBeStoredWrappedInVersionsAndASecondInsertOfOneVersionShouldLose() {
    var store = new JpaDataKeyStore(repository, entityManager, transactionManager);
    var bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    var keyring =
        new AppointmentKeyring(
            MasterKey.of(Base64.getEncoder().encodeToString(bytes), "m1"), store);
    var cipher = new AppointmentFieldCipher(keyring);

    var stored = cipher.encrypt(41L, "row", "kind", new byte[] {1, 2, 3});
    keyring.rotate(41L);

    assertThat(store.newest(41L).orElseThrow().version()).isEqualTo(2);
    assertThat(store.tenantsWithKeys()).contains(41L);
    assertThat(cipher.decrypt(41L, "row", "kind", stored)).containsExactly(1, 2, 3);
    assertThat(
            store.insert(
                new StoredDataKey(
                    41L, 2, new byte[60], "m1", Instant.parse("2026-12-07T00:00:00Z"))))
        .isFalse();
  }
}
