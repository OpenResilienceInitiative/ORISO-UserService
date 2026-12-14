package de.caritas.cob.userservice.api.service.appointmentcrypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * UserService#1880 checkpoint 3, ADR-042 §4: AES-256-GCM per value, a random nonce each time, the
 * row id and column bound as associated data, stored as key version ‖ nonce ‖ ciphertext.
 */
class AppointmentFieldCipherTest {

  private static final long TENANT = 7L;
  private static final java.time.Clock CLOCK =
      java.time.Clock.fixed(
          java.time.Instant.parse("2026-12-07T04:00:00Z"), java.time.ZoneOffset.UTC);

  private MasterKey masterKey;

  private InMemoryDataKeyStore store;
  private AppointmentKeyring keyring;
  private AppointmentFieldCipher cipher;

  @BeforeEach
  void setUp() {
    var masterKey = new byte[32];
    new SecureRandom().nextBytes(masterKey);
    store = new InMemoryDataKeyStore();
    this.masterKey = MasterKey.of(Base64.getEncoder().encodeToString(masterKey), "m1");
    keyring = new AppointmentKeyring(this.masterKey, store, CLOCK);
    cipher = new AppointmentFieldCipher(keyring);
  }

  @Test
  void encryptThenDecryptShouldGiveTheValueBack() {
    var stored = cipher.encrypt(TENANT, "row-1", "start_time", bytes("2026-12-09T10:00:00Z"));

    assertThat(text(cipher.decrypt(TENANT, "row-1", "start_time", stored)))
        .isEqualTo("2026-12-09T10:00:00Z");
  }

  @Test
  void theStoredValueShouldStartWithTheKeyVersionAndNeverContainThePlaintext() {
    var stored = cipher.encrypt(TENANT, "row-1", "start_time", bytes("2026-12-09T10:00:00Z"));

    assertThat(AppointmentFieldCipher.keyVersionOf(stored)).isEqualTo(1);
    assertThat(stored).hasSize(4 + 12 + "2026-12-09T10:00:00Z".length() + 16);
    assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain("2026-12-09");
  }

  @Test
  void twoEncryptionsOfOneValueShouldDiffer() {
    var first = cipher.encrypt(TENANT, "row-1", "kind", bytes("VIDEO"));
    var second = cipher.encrypt(TENANT, "row-1", "kind", bytes("VIDEO"));

    assertThat(first).isNotEqualTo(second);
  }

  @Test
  void aValueCopiedToAnotherRowOrColumnShouldNotDecrypt() {
    var stored = cipher.encrypt(TENANT, "row-1", "start_time", bytes("2026-12-09T10:00:00Z"));

    assertThatThrownBy(() -> cipher.decrypt(TENANT, "row-2", "start_time", stored))
        .isInstanceOf(AppointmentCryptoException.class);
    assertThatThrownBy(() -> cipher.decrypt(TENANT, "row-1", "end_time", stored))
        .isInstanceOf(AppointmentCryptoException.class);
    assertThatThrownBy(() -> cipher.decrypt(8L, "row-1", "start_time", stored))
        .isInstanceOf(AppointmentCryptoException.class);
  }

  @Test
  void valuesWrittenBeforeARotationShouldStillDecryptAndNewOnesUseTheNewVersion() {
    var old = cipher.encrypt(TENANT, "row-1", "kind", bytes("PHONE"));

    keyring.rotate(TENANT);
    var fresh = cipher.encrypt(TENANT, "row-1", "kind", bytes("PHONE"));

    assertThat(AppointmentFieldCipher.keyVersionOf(fresh)).isEqualTo(2);
    assertThat(text(cipher.decrypt(TENANT, "row-1", "kind", old))).isEqualTo("PHONE");
    assertThat(text(cipher.decrypt(TENANT, "row-1", "kind", fresh))).isEqualTo("PHONE");
    // A restarted instance: nothing cached, version 1 comes from the store.
    var cold = new AppointmentFieldCipher(new AppointmentKeyring(masterKey, store, CLOCK));
    assertThat(text(cold.decrypt(TENANT, "row-1", "kind", old))).isEqualTo("PHONE");
  }

  @Test
  void everyFieldOfOneRowShouldUseTheKeyResolvedForTheRowEvenAcrossARotation() {
    // One row, one key version: the row's key_version names every field (Codex review on #1884).
    var rowKey = cipher.currentKey(TENANT);
    var start = cipher.encrypt(rowKey, TENANT, "row-1", "start_time", bytes("a"));

    keyring.rotate(TENANT);
    var end = cipher.encrypt(rowKey, TENANT, "row-1", "end_time", bytes("b"));

    assertThat(AppointmentFieldCipher.keyVersionOf(start)).isEqualTo(1);
    assertThat(AppointmentFieldCipher.keyVersionOf(end)).isEqualTo(1);
    assertThat(text(cipher.decrypt(TENANT, "row-1", "end_time", end))).isEqualTo("b");
  }

  @Test
  void anotherMasterKeyShouldNotUnwrapTheStoredDataKeys() {
    var stored = cipher.encrypt(TENANT, "row-1", "kind", bytes("PHONE"));
    var otherMaster = new byte[32];
    new SecureRandom().nextBytes(otherMaster);
    var otherKeyring =
        new AppointmentKeyring(
            MasterKey.of(Base64.getEncoder().encodeToString(otherMaster), "m1"), store, CLOCK);

    assertThatThrownBy(
            () -> new AppointmentFieldCipher(otherKeyring).decrypt(TENANT, "row-1", "kind", stored))
        .isInstanceOf(AppointmentCryptoException.class);
  }

  @Test
  void aMasterKeyWithAnotherIdShouldNotOpenTheStoredDataKeys() {
    var stored = cipher.encrypt(TENANT, "row-1", "kind", bytes("PHONE"));
    var otherMaster = new byte[32];
    new SecureRandom().nextBytes(otherMaster);
    var otherKeyring =
        new AppointmentKeyring(
            MasterKey.of(Base64.getEncoder().encodeToString(otherMaster), "m9"), store, CLOCK);

    assertThatThrownBy(
            () -> new AppointmentFieldCipher(otherKeyring).decrypt(TENANT, "row-1", "kind", stored))
        .isInstanceOf(AppointmentCryptoException.class)
        .hasMessageContaining("another master key");
  }

  @Test
  void aChangedCiphertextNonceOrVersionShouldNotDecrypt() {
    var stored = cipher.encrypt(TENANT, "row-1", "kind", bytes("PHONE"));
    keyring.rotate(TENANT);

    var flippedCiphertext = stored.clone();
    flippedCiphertext[4 + 12] ^= 1;
    var changedNonce = stored.clone();
    changedNonce[4] ^= 1;
    var otherVersion = stored.clone();
    otherVersion[3] = 2;

    for (var tampered : new byte[][] {flippedCiphertext, changedNonce, otherVersion}) {
      assertThatThrownBy(() -> cipher.decrypt(TENANT, "row-1", "kind", tampered))
          .isInstanceOf(AppointmentCryptoException.class);
    }
  }

  @Test
  void aStoredValueShorterThanTheTagShouldBeRefused() {
    var stored = cipher.encrypt(TENANT, "row-1", "kind", bytes("PHONE"));
    var truncated = java.util.Arrays.copyOf(stored, 4 + 12 + 5);

    assertThatThrownBy(() -> cipher.decrypt(TENANT, "row-1", "kind", truncated))
        .isInstanceOf(AppointmentCryptoException.class);
  }

  @Test
  void theStoredDataKeyShouldBeWrappedNotPlain() {
    cipher.encrypt(TENANT, "row-1", "kind", bytes("PHONE"));

    var stored = store.find(TENANT, 1).orElseThrow();
    assertThat(stored.wrappedKey()).hasSize(12 + 32 + 16);
    assertThat(stored.masterKeyId()).isEqualTo("m1");
  }

  @Test
  void aMasterKeyThatIsNot256BitsShouldBeRefused() {
    assertThatThrownBy(() -> MasterKey.of(Base64.getEncoder().encodeToString(new byte[16]), "m1"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> MasterKey.of("", "m1")).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> MasterKey.of("not base64 !", "m1"))
        .isInstanceOf(IllegalStateException.class);
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static String text(byte[] value) {
    return new String(value, StandardCharsets.UTF_8);
  }

  @Test
  void aRowIdWithTheSeparatorShouldBeRefusedSoAssociatedDataStaysUnambiguous() {
    assertThatThrownBy(() -> cipher.encrypt(TENANT, "row|kind", "start_time", bytes("x")))
        .isInstanceOf(AppointmentCryptoException.class);
  }
}
