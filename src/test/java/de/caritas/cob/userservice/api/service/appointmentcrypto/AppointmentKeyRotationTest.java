package de.caritas.cob.userservice.api.service.appointmentcrypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ADR-042 §4 rotation: yearly, and at once on suspicion. New writes use the newest version; older
 * versions stay for the values written with them.
 */
class AppointmentKeyRotationTest {

  private static final Instant NOW = Instant.parse("2026-12-07T04:00:00Z");
  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  private InMemoryDataKeyStore store;
  private MasterKey masterKey;
  private AppointmentKeyring keyring;

  @BeforeEach
  void setUp() {
    masterKey = randomMasterKey("m1");
    store = new InMemoryDataKeyStore();
    keyring = new AppointmentKeyring(masterKey, store, CLOCK);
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
  void findingTheDueTenantsShouldNotReadEachTenantsKeyOnItsOwn() {
    var perTenantReads = new java.util.concurrent.atomic.AtomicInteger();
    var allTenantReads = new java.util.concurrent.atomic.AtomicInteger();
    var counting =
        new InMemoryDataKeyStore() {
          @Override
          public synchronized java.util.Optional<StoredDataKey> newest(long tenantId) {
            perTenantReads.incrementAndGet();
            return super.newest(tenantId);
          }

          @Override
          public synchronized java.util.Optional<StoredDataKey> newestCommitted(long tenantId) {
            perTenantReads.incrementAndGet();
            return super.newestCommitted(tenantId);
          }

          @Override
          public synchronized java.util.Optional<StoredDataKey> find(long tenantId, int version) {
            perTenantReads.incrementAndGet();
            return super.find(tenantId, version);
          }

          @Override
          public synchronized java.util.List<NewestDataKey> newestPerTenant() {
            allTenantReads.incrementAndGet();
            return super.newestPerTenant();
          }
        };
    var onCounting = new AppointmentKeyring(masterKey, counting, CLOCK);
    for (var tenantId = 1L; tenantId <= 5L; tenantId++) {
      onCounting.current(tenantId);
      onCounting.rotate(tenantId);
      // Only the newest version counts: an old version 1 does not make the tenant due.
      counting.age(tenantId, 1, NOW.minus(Duration.ofDays(800)));
    }
    perTenantReads.set(0);

    assertThat(onCounting.rotateDue(NOW, Duration.ofDays(365), null)).isZero();
    assertThat(perTenantReads).as("no query per tenant (N+1)").hasValue(0);
    assertThat(allTenantReads).as("one query for all tenants").hasValue(1);
  }

  @Test
  void aTenantAnotherReplicaRotatedDuringTheRunShouldNotBeRotatedAgain() {
    // The run outlasted its task claim; another replica took over and rotated tenant 1 after
    // this run had read the newest versions.
    var takenOver =
        new InMemoryDataKeyStore() {
          @Override
          public synchronized java.util.List<NewestDataKey> newestPerTenant() {
            var seen = super.newestPerTenant();
            new AppointmentKeyring(masterKey, this, CLOCK).rotate(1L);
            return seen;
          }
        };
    var onTakenOver = new AppointmentKeyring(masterKey, takenOver, CLOCK);
    onTakenOver.current(1L);
    takenOver.age(1L, 1, NOW.minus(Duration.ofDays(400)));

    assertThat(onTakenOver.rotateDue(NOW, Duration.ofDays(365), null)).isZero();
    assertThat(takenOver.newest(1L).orElseThrow().version()).isEqualTo(2);
  }

  @Test
  void theFirstKeyShouldBeFoundAlthoughTheCallersSnapshotPredatesIt() {
    // MariaDB REPEATABLE READ: the caller's first read fixes a snapshot without a key; the key
    // made in its own transaction is visible only to a fresh read (Codex review on #1884).
    var snapshot = new SnapshotDataKeyStore();
    var onSnapshot = new AppointmentKeyring(masterKey, snapshot, CLOCK);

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
    var other = new AppointmentKeyring(masterKey, store, CLOCK);

    var first = keyring.current(5L);
    var second = other.current(5L);

    assertThat(first.version()).isEqualTo(second.version());
    assertThat(first.key().getEncoded()).isEqualTo(second.key().getEncoded());
  }

  @Test
  void twoInstancesThatBothSawNoKeyShouldBothUseTheWinnersKey() {
    // Both callers read "no key" before either insert; the second insert loses.
    var racing =
        new InMemoryDataKeyStore() {
          private int blindReads = 2;
          private int lostInserts;

          @Override
          public synchronized java.util.Optional<StoredDataKey> newest(long tenantId) {
            if (blindReads > 0) {
              blindReads--;
              return java.util.Optional.empty();
            }
            return super.newest(tenantId);
          }

          @Override
          public synchronized java.util.Optional<StoredDataKey> newestCommitted(long tenantId) {
            return super.newest(tenantId);
          }

          @Override
          public synchronized boolean insert(StoredDataKey key) {
            var won = super.insert(key);
            if (!won) {
              lostInserts++;
            }
            return won;
          }
        };
    var first = new AppointmentKeyring(masterKey, racing, CLOCK).current(5L);
    var second = new AppointmentKeyring(masterKey, racing, CLOCK).current(5L);

    assertThat(racing.lostInserts).as("the second insert lost").isEqualTo(1);
    assertThat(second.version()).isEqualTo(1);
    assertThat(second.key().getEncoded()).isEqualTo(first.key().getEncoded());
    assertThat(racing.find(5L, 2)).isEmpty();
  }

  @Test
  void theStartupCheckShouldOpenOlderVersionsWrappedByThePreviousMasterKey() {
    keyring.current(3L);
    var newMaster = randomMasterKey("m2");
    new AppointmentKeyring(newMaster, masterKey, store, CLOCK).rotate(3L);
    // Version 2 is wrapped by m2 and opens; version 1 is still wrapped by m1.
    var wrongPreviousSameId =
        new AppointmentKeyring(newMaster, randomMasterKey("m1"), store, CLOCK);

    assertThatThrownBy(wrongPreviousSameId::checkMasterKeys)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("do not open");
    new AppointmentKeyring(newMaster, masterKey, store, CLOCK).checkMasterKeys();
  }

  @Test
  void oneDataKeyThatFailsToRewrapShouldNotStopTheOthers() {
    var failing =
        new InMemoryDataKeyStore() {
          @Override
          public synchronized void replaceWrapping(StoredDataKey rewrapped) {
            if (rewrapped.tenantId() == 1L) {
              throw new IllegalStateException("database gone for this key");
            }
            super.replaceWrapping(rewrapped);
          }
        };
    var before = new AppointmentKeyring(masterKey, failing, CLOCK);
    before.current(1L);
    before.current(2L);
    var newMaster = randomMasterKey("m2");
    var during = new AppointmentKeyring(newMaster, masterKey, failing, CLOCK);

    assertThat(during.rewrapUnderCurrentMasterKey()).isEqualTo(1);
    assertThat(failing.find(2L, 1).orElseThrow().masterKeyId()).isEqualTo("m2");
    assertThat(failing.find(1L, 1).orElseThrow().masterKeyId()).isEqualTo("m1");
  }

  @Test
  void afterAMasterKeyChangeOldDataKeysShouldOpenWithThePreviousKeyAndBeRewrapped() {
    var written = new AppointmentFieldCipher(keyring).encrypt(3L, "row", "kind", new byte[] {9});
    var newMaster = randomMasterKey("m2");
    var during = new AppointmentKeyring(newMaster, masterKey, store, CLOCK);

    assertThat(new AppointmentFieldCipher(during).decrypt(3L, "row", "kind", written))
        .containsExactly(9);
    assertThat(during.rewrapUnderCurrentMasterKey()).isEqualTo(1);
    assertThat(during.rewrapUnderCurrentMasterKey()).as("nothing left to re-wrap").isZero();

    var after = new AppointmentKeyring(newMaster, store, CLOCK);
    after.checkMasterKeys();
    assertThat(new AppointmentFieldCipher(after).decrypt(3L, "row", "kind", written))
        .containsExactly(9);
  }

  @Test
  void theStartupCheckShouldRefuseDataKeysOfAMasterKeyThatIsNotConfigured() {
    keyring.current(3L);
    var changedWithoutPrevious = new AppointmentKeyring(randomMasterKey("m2"), store, CLOCK);

    assertThatThrownBy(changedWithoutPrevious::checkMasterKeys)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("previous-master-key");
  }

  @Test
  void aPreviousIdEqualToTheCurrentOneShouldBeRefused() {
    assertThatThrownBy(() -> new AppointmentKeyring(masterKey, randomMasterKey("m1"), store, CLOCK))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("must differ from master-key-id");
  }

  /**
   * Ids the column's collation takes for one (case, accents, trailing spaces) are compared byte for
   * byte (review on #1882): a key of such a previous id is re-wrapped. The SQL side is proven by
   * {@code AppointmentDataKeyMariaDbIT}.
   */
  @Test
  void aPreviousIdDifferingOnlyInCaseAccentsOrTrailingSpacesShouldBeRewrapped() {
    var pairs = new String[][] {{"M1", "m1"}, {"m1 ", "m1"}, {"schl\u00FCssel-2", "schlussel-2"}};
    for (var pair : pairs) {
      var own = new InMemoryDataKeyStore();
      var previous = randomMasterKey(pair[0]);
      new AppointmentKeyring(previous, own, CLOCK).current(1L);
      var changed = new AppointmentKeyring(randomMasterKey(pair[1]), previous, own, CLOCK);
      changed.checkMasterKeys();

      assertThat(changed.rewrapUnderCurrentMasterKey()).as(pair[0]).isEqualTo(1);
      assertThat(own.find(1L, 1).orElseThrow().masterKeyId()).isEqualTo(pair[1]);
    }
  }

  @Test
  void theStartupCheckShouldRefuseAWrongKeyUnderTheRightId() {
    keyring.current(3L);
    var wrongKeySameId = new AppointmentKeyring(randomMasterKey("m1"), store, CLOCK);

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
    var onFailing = new AppointmentKeyring(masterKey, failing, CLOCK);
    onFailing.current(1L);
    onFailing.current(2L);
    failing.age(1L, 1, NOW.minus(Duration.ofDays(400)));
    failing.age(2L, 1, NOW.minus(Duration.ofDays(400)));

    assertThat(onFailing.rotateDue(NOW, Duration.ofDays(365), null)).isEqualTo(1);
    assertThat(failing.newest(2L).orElseThrow().version()).isEqualTo(2);
  }

  @Test
  void aStoredDataKeyShouldKeepItsOwnCopyOfTheWrappedBytes() {
    var bytes = new byte[] {1, 2};
    var stored = new StoredDataKey(1L, 1, bytes, "m1", NOW);

    bytes[0] = 9;
    stored.wrappedKey()[1] = 9;

    assertThat(stored.wrappedKey()).containsExactly(1, 2);
  }

  @Test
  void onlyAnIntegrityViolationShouldCountAsALostInsertRace() {
    var duplicate =
        new jakarta.persistence.PersistenceException(
            new java.sql.SQLException("Duplicate entry", "23000"));
    var other =
        new jakarta.persistence.PersistenceException(
            new java.sql.SQLException("Lock wait timeout", "HY000"));

    assertThat(JpaDataKeyStore.isIntegrityViolation(duplicate)).isTrue();
    assertThat(JpaDataKeyStore.isIntegrityViolation(other)).isFalse();
  }

  private static MasterKey randomMasterKey(String id) {
    var bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    return MasterKey.of(Base64.getEncoder().encodeToString(bytes), id);
  }
}
