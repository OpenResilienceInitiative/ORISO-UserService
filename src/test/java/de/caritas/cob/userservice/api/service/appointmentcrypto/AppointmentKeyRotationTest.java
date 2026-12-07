package de.caritas.cob.userservice.api.service.appointmentcrypto;

import static org.assertj.core.api.Assertions.assertThat;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ADR-042 §4 rotation: yearly, and at once on suspicion. New writes use the newest version; older
 * versions stay for the values written with them.
 */
class AppointmentKeyRotationTest {

  private static final Instant NOW = Instant.parse("2026-12-07T04:00:00Z");

  private InMemoryDataKeyStore store;
  private MasterKey masterKey;
  private AppointmentKeyring keyring;

  @BeforeEach
  void setUp() {
    var bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    masterKey = MasterKey.of(Base64.getEncoder().encodeToString(bytes), "m1");
    store = new InMemoryDataKeyStore();
    keyring = new AppointmentKeyring(masterKey, store);
  }

  @Test
  void aKeyOlderThanTheRotationPeriodShouldBeRotated() {
    keyring.current(1L);
    keyring.current(2L);
    store.age(1L, 1, NOW.minus(Duration.ofDays(366)));
    store.age(2L, 1, NOW.minus(Duration.ofDays(10)));

    var rotated = keyring.rotateDue(NOW, Duration.ofDays(365), null);

    assertThat(rotated).isEqualTo(1);
    assertThat(keyring.current(1L).version()).isEqualTo(2);
    assertThat(keyring.current(2L).version()).isEqualTo(1);
  }

  @Test
  void onSuspicionEveryKeyMadeBeforeTheGivenMomentShouldBeRotated() {
    keyring.current(1L);
    keyring.current(2L);
    store.age(1L, 1, NOW.minus(Duration.ofDays(3)));
    store.age(2L, 1, NOW.minus(Duration.ofDays(1)));

    var rotated = keyring.rotateDue(NOW, Duration.ofDays(365), NOW.minus(Duration.ofHours(1)));

    assertThat(rotated).isEqualTo(2);
    assertThat(keyring.rotateDue(NOW, Duration.ofDays(365), NOW.minus(Duration.ofHours(1))))
        .as("a second run finds the new keys fresh")
        .isZero();
  }

  @Test
  void theFirstKeyShouldBeFoundAlthoughTheCallersSnapshotPredatesIt() {
    // MariaDB REPEATABLE READ: the caller's first read fixes a snapshot without a key; the key
    // made in its own transaction is visible only to a fresh read (Codex review on #1884).
    var snapshot = new SnapshotDataKeyStore();
    var onSnapshot = new AppointmentKeyring(masterKey, snapshot);

    var key = onSnapshot.current(7L);

    assertThat(key.version()).isEqualTo(1);
    assertThat(onSnapshot.rotate(7L).version()).isEqualTo(2);
  }

  /** {@link #newest} answers from the snapshot taken at the first read, like REPEATABLE READ. */
  private static final class SnapshotDataKeyStore extends InMemoryDataKeyStore {
    private java.util.Optional<StoredDataKey> frozen;

    @Override
    public synchronized java.util.Optional<StoredDataKey> newest(long tenantId) {
      if (frozen == null) {
        frozen = super.newest(tenantId);
      }
      return frozen;
    }

    @Override
    public synchronized java.util.Optional<StoredDataKey> newestCommitted(long tenantId) {
      return super.newest(tenantId);
    }
  }

  @Test
  void twoInstancesCreatingTheFirstKeyAtOnceShouldEndWithOneKey() {
    var other = new AppointmentKeyring(masterKey, store);

    var first = keyring.current(5L);
    var second = other.current(5L);

    assertThat(first.version()).isEqualTo(second.version());
    assertThat(first.key().getEncoded()).isEqualTo(second.key().getEncoded());
  }
}
