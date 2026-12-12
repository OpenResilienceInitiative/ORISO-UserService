package de.caritas.cob.userservice.api.service.appointmentcrypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Field-level encryption of appointment values (ADR-042 §4, UserService#1880): AES-256-GCM with a
 * random nonce per value, the tenant, row id and column name bound as associated data, so a value
 * cannot be copied to another row or column. Stored as {@code key version (4 bytes) ‖ nonce (12) ‖
 * ciphertext with tag}.
 */
public class AppointmentFieldCipher {

  private static final int VERSION_BYTES = 4;
  private static final SecureRandom RANDOM = new SecureRandom();

  private final AppointmentKeyring keyring;

  public AppointmentFieldCipher(AppointmentKeyring keyring) {
    this.keyring = keyring;
  }

  public byte[] encrypt(long tenantId, String rowId, String column, byte[] plaintext) {
    return encrypt(currentKey(tenantId), tenantId, rowId, column, plaintext);
  }

  /** The key new values of the tenant are sealed with; resolve it once per row. */
  public DataKey currentKey(long tenantId) {
    return keyring.current(tenantId);
  }

  /**
   * Seals with the given key, so all fields of one row carry the same version even when a rotation
   * commits while the row is being sealed.
   */
  public byte[] encrypt(DataKey key, long tenantId, String rowId, String column, byte[] plaintext) {
    var nonce = new byte[MasterKey.NONCE_BYTES];
    RANDOM.nextBytes(nonce);
    try {
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, key.key(), new GCMParameterSpec(MasterKey.TAG_BITS, nonce));
      cipher.updateAAD(associatedData(tenantId, rowId, column));
      var sealed = cipher.doFinal(plaintext);
      return ByteBuffer.allocate(VERSION_BYTES + nonce.length + sealed.length)
          .putInt(key.version())
          .put(nonce)
          .put(sealed)
          .array();
    } catch (GeneralSecurityException e) {
      throw new AppointmentCryptoException("Could not encrypt an appointment value", e);
    }
  }

  public byte[] decrypt(long tenantId, String rowId, String column, byte[] stored) {
    var version = keyVersionOf(stored);
    var key = keyring.version(tenantId, version);
    try {
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
          Cipher.DECRYPT_MODE,
          key.key(),
          new GCMParameterSpec(MasterKey.TAG_BITS, stored, VERSION_BYTES, MasterKey.NONCE_BYTES));
      cipher.updateAAD(associatedData(tenantId, rowId, column));
      var offset = VERSION_BYTES + MasterKey.NONCE_BYTES;
      return cipher.doFinal(stored, offset, stored.length - offset);
    } catch (GeneralSecurityException e) {
      throw new AppointmentCryptoException(
          "An appointment value does not open: changed, copied or another key", e);
    }
  }

  /** The data key version a stored value was written with. */
  public static int keyVersionOf(byte[] stored) {
    if (stored == null || stored.length <= VERSION_BYTES + MasterKey.NONCE_BYTES) {
      throw new AppointmentCryptoException("A stored appointment value is malformed");
    }
    return ByteBuffer.wrap(stored, 0, VERSION_BYTES).getInt();
  }

  private static byte[] associatedData(long tenantId, String rowId, String column) {
    if (rowId == null || rowId.contains("|") || column.contains("|")) {
      // The separator inside a part would let two different rows share associated data.
      throw new AppointmentCryptoException("A row id or column must not contain '|'");
    }
    return ("oriso-appointment|" + tenantId + "|" + rowId + "|" + column)
        .getBytes(StandardCharsets.UTF_8);
  }
}
