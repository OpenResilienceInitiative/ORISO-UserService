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
            MasterKey.of(Base64.getEncoder().encodeToString(bytes), "m1"),
            store,
            java.time.Clock.systemUTC());
    var cipher = new AppointmentFieldCipher(keyring);

    var stored = cipher.encrypt(41L, "row", "kind", new byte[] {1, 2, 3});
    keyring.rotate(41L);

    assertThat(store.newest(41L).orElseThrow().version()).isEqualTo(2);
    assertThat(store.newestPerTenant())
        .as("one row per tenant, its newest version")
        .filteredOn(newest -> newest.tenantId() == 41L)
        .extracting(NewestDataKey::version)
        .containsExactly(2);
    assertThat(cipher.decrypt(41L, "row", "kind", stored)).containsExactly(1, 2, 3);
    var cold =
        new AppointmentFieldCipher(
            new AppointmentKeyring(
                MasterKey.of(Base64.getEncoder().encodeToString(bytes), "m1"),
                store,
                java.time.Clock.systemUTC()));
    assertThat(cold.decrypt(41L, "row", "kind", stored))
        .as("a fresh keyring reads version 1 from the table")
        .containsExactly(1, 2, 3);
    assertThat(
            store.insert(
                new StoredDataKey(
                    41L, 2, new byte[60], "m1", Instant.parse("2026-12-07T00:00:00Z"))))
        .isFalse();
  }

  /**
   * CodeRabbit on #1884: the key cleanup asks for a version outside any transaction, and one that
   * another replica has just removed reaches the locking fallback. It answers "not there" instead
   * of failing for want of a transaction.
   */
  @Test
  void aMissingVersionShouldBeAbsentAlsoOutsideATransaction() {
    var store = new JpaDataKeyStore(repository, entityManager, transactionManager);

    assertThat(store.find(4242L, 7)).isEmpty();
  }

  @Test
  void aVersionAnotherInstanceStoredBetweenCheckAndInsertShouldLoseQuietly() {
    // The losing replica's own check saw nothing; the primary key then refuses its insert.
    var blind =
        new AppointmentDataKeyRepository() {
          @Override
          public java.util.Optional<de.caritas.cob.userservice.api.model.AppointmentDataKey> find(
              Long tenantId, Integer version) {
            return java.util.Optional.empty();
          }

          @Override
          public java.util.Optional<de.caritas.cob.userservice.api.model.AppointmentDataKey>
              findCommitted(Long tenantId, Integer version) {
            return java.util.Optional.empty();
          }

          @Override
          public java.util.List<de.caritas.cob.userservice.api.model.AppointmentDataKey>
              newestFirst(Long tenantId, org.springframework.data.domain.Pageable pageable) {
            return repository.newestFirst(tenantId, pageable);
          }

          @Override
          public java.util.List<de.caritas.cob.userservice.api.model.AppointmentDataKey> all() {
            return repository.all();
          }

          @Override
          public java.util.List<AppointmentDataKeyRepository.NewestVersion> newestPerTenant() {
            return repository.newestPerTenant();
          }

          @Override
          public java.util.List<de.caritas.cob.userservice.api.model.AppointmentDataKey>
              wrappedByOtherThan(String masterKeyId) {
            return repository.wrappedByOtherThan(masterKeyId);
          }

          @Override
          public java.util.List<Integer> versions(Long tenantId) {
            return repository.versions(tenantId);
          }

          @Override
          public int delete(Long tenantId, Integer version) {
            return repository.delete(tenantId, version);
          }

          @Override
          public int replaceWrapping(
              Long tenantId, Integer version, byte[] wrappedKey, String masterKeyId) {
            return repository.replaceWrapping(tenantId, version, wrappedKey, masterKeyId);
          }
        };
    var key = new StoredDataKey(43L, 1, new byte[60], "m1", Instant.parse("2026-12-07T00:00:00Z"));
    assertThat(new JpaDataKeyStore(repository, entityManager, transactionManager).insert(key))
        .isTrue();

    assertThat(new JpaDataKeyStore(blind, entityManager, transactionManager).insert(key)).isFalse();
  }

  @Test
  void aKeyShouldBeRewrappedInPlace() {
    var store = new JpaDataKeyStore(repository, entityManager, transactionManager);
    store.insert(
        new StoredDataKey(44L, 1, new byte[60], "old", Instant.parse("2026-12-07T00:00:00Z")));
    // Another tenant's version 1 under the same old master key must stay as it is.
    var othersBytes = new byte[60];
    othersBytes[0] = 7;
    store.insert(
        new StoredDataKey(45L, 1, othersBytes, "old", Instant.parse("2026-12-07T00:00:00Z")));

    assertThat(store.wrappedByOtherThan("new")).extracting(StoredDataKey::tenantId).contains(44L);
    var replacement = new byte[61];
    new SecureRandom().nextBytes(replacement);
    replacement[0] = 1;
    store.replaceWrapping(
        new StoredDataKey(44L, 1, replacement, "new", Instant.parse("2026-12-07T00:00:00Z")));

    var stored = store.find(44L, 1).orElseThrow();
    assertThat(stored.masterKeyId()).isEqualTo("new");
    assertThat(stored.wrappedKey()).containsExactly(replacement);
    var others = store.find(45L, 1).orElseThrow();
    assertThat(others.masterKeyId()).as("other tenant untouched").isEqualTo("old");
    assertThat(others.wrappedKey()).containsExactly(othersBytes);
  }
}
