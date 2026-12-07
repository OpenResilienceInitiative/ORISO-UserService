package de.caritas.cob.userservice.api.service.appointmentcrypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.SecureRandom;
import java.time.Clock;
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
    masterKey = randomMasterKey("m1");
    store = new InMemoryDataKeyStore();
    keyring = new AppointmentKeyring(masterKey, store, Clock.systemUTC());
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
    var onSnapshot = new AppointmentKeyring(masterKey, snapshot, Clock.systemUTC());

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
    var other = new AppointmentKeyring(masterKey, store, Clock.systemUTC());

    var first = keyring.current(5L);
    var second = other.current(5L);

    assertThat(first.version()).isEqualTo(second.version());
    assertThat(first.key().getEncoded()).isEqualTo(second.key().getEncoded());
  }

  @Test
  void afterAMasterKeyChangeOldDataKeysShouldOpenWithThePreviousKeyAndBeRewrapped() {
    var written = new AppointmentFieldCipher(keyring).encrypt(3L, "row", "kind", new byte[] {9});
    var newMaster = randomMasterKey("m2");
    var during = new AppointmentKeyring(newMaster, masterKey, store, Clock.systemUTC());

    assertThat(new AppointmentFieldCipher(during).decrypt(3L, "row", "kind", written))
        .containsExactly(9);
    assertThat(during.rewrapUnderCurrentMasterKey()).isEqualTo(1);
    assertThat(during.rewrapUnderCurrentMasterKey()).as("nothing left to re-wrap").isZero();

    var after = new AppointmentKeyring(newMaster, store, Clock.systemUTC());
    after.checkMasterKeys();
    assertThat(new AppointmentFieldCipher(after).decrypt(3L, "row", "kind", written))
        .containsExactly(9);
  }

  @Test
  void theStartupCheckShouldRefuseDataKeysOfAMasterKeyThatIsNotConfigured() {
    keyring.current(3L);
    var changedWithoutPrevious =
        new AppointmentKeyring(randomMasterKey("m2"), store, Clock.systemUTC());

    assertThatThrownBy(changedWithoutPrevious::checkMasterKeys)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("previous-master-key");
  }

  @Test
  void theStartupCheckShouldRefuseAWrongKeyUnderTheRightId() {
    keyring.current(3L);
    var wrongKeySameId = new AppointmentKeyring(randomMasterKey("m1"), store, Clock.systemUTC());

    assertThatThrownBy(wrongKeySameId::checkMasterKeys).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void aTenantWhoseRotationFailsShouldNotStopTheOthers() {
    var failing =
        new InMemoryDataKeyStore() {
          @Override
          public synchronized boolean insert(StoredDataKey key) {
            if (key.tenantId() == 1L && key.version() > 1) {
              throw new IllegalStateException("database gone for this tenant");
            }
            return super.insert(key);
          }
        };
    var onFailing = new AppointmentKeyring(masterKey, failing, Clock.systemUTC());
    onFailing.current(1L);
    onFailing.current(2L);
    failing.age(1L, 1, NOW.minus(Duration.ofDays(400)));
    failing.age(2L, 1, NOW.minus(Duration.ofDays(400)));

    assertThat(onFailing.rotateDue(NOW, Duration.ofDays(365), null)).isEqualTo(1);
    assertThat(failing.newest(2L).orElseThrow().version()).isEqualTo(2);
  }

  private static MasterKey randomMasterKey(String id) {
    var bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    return MasterKey.of(Base64.getEncoder().encodeToString(bytes), id);
  }
}
