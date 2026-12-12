package de.caritas.cob.userservice.api.service.appointmentcrypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The master key of ADR-042 §4: kept outside the database (a Kubernetes secret, read only by the
 * UserService pod) and used only to wrap and unwrap the tenants' data keys. Each environment has
 * its own. Losing it loses every encrypted appointment, so it is backed up apart from the database.
 *
 * <p>A wrapped key is {@code nonce ‖ AES-256-GCM(dataKey)}, with tenant, version and master key id
 * bound as associated data: a wrapped key cannot be moved to another tenant or version.
 */
public final class MasterKey {

  static final int KEY_BYTES = 32;
  static final int NONCE_BYTES = 12;
  static final int TAG_BITS = 128;
  private static final SecureRandom RANDOM = new SecureRandom();

  private final SecretKey key;
  private final String id;

  private MasterKey(SecretKey key, String id) {
    this.key = key;
    this.id = id;
  }

  /** Reads a base64 256-bit key; refuses anything else, so a broken secret stops the start. */
  public static MasterKey of(String base64, String id) {
    if (base64 == null || base64.isBlank()) {
      throw new IllegalStateException(
          "appointment.encryption.master-key must be set (APPOINTMENT_ENCRYPTION_MASTER_KEY)");
    }
    if (id == null || id.isBlank() || id.length() > 32) {
      throw new IllegalStateException(
          "appointment.encryption.master-key-id must be 1 to 32 characters");
    }
    byte[] bytes;
    try {
      bytes = Base64.getDecoder().decode(base64.trim());
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException("appointment.encryption.master-key is not base64");
    }
    if (bytes.length != KEY_BYTES) {
      throw new IllegalStateException("appointment.encryption.master-key must be 256 bits");
    }
    return new MasterKey(new SecretKeySpec(bytes, "AES"), id);
  }

  public String id() {
    return id;
  }

  /** A key for another purpose, derived from this one (HMAC-SHA-256 of the purpose). */
  byte[] derive(String purpose) {
    try {
      var mac = javax.crypto.Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key.getEncoded(), "HmacSHA256"));
      return mac.doFinal(purpose.getBytes(StandardCharsets.UTF_8));
    } catch (GeneralSecurityException e) {
      throw new AppointmentCryptoException("Could not derive a key", e);
    }
  }

  byte[] wrap(long tenantId, int version, byte[] dataKey) {
    var nonce = new byte[NONCE_BYTES];
    RANDOM.nextBytes(nonce);
    try {
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
      cipher.updateAAD(associatedData(tenantId, version));
      var sealed = cipher.doFinal(dataKey);
      return ByteBuffer.allocate(NONCE_BYTES + sealed.length).put(nonce).put(sealed).array();
    } catch (GeneralSecurityException e) {
      throw new AppointmentCryptoException("Could not wrap a data key", e);
    }
  }

  byte[] unwrap(long tenantId, int version, byte[] wrapped) {
    if (wrapped == null || wrapped.length <= NONCE_BYTES) {
      throw new AppointmentCryptoException("A stored data key is malformed");
    }
    try {
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
          Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, wrapped, 0, NONCE_BYTES));
      cipher.updateAAD(associatedData(tenantId, version));
      return cipher.doFinal(wrapped, NONCE_BYTES, wrapped.length - NONCE_BYTES);
    } catch (GeneralSecurityException e) {
      throw new AppointmentCryptoException(
          "A data key does not open with this master key; wrong environment or key?", e);
    }
  }

  private byte[] associatedData(long tenantId, int version) {
    return ("oriso-appointment-data-key|" + tenantId + "|" + version + "|" + id)
        .getBytes(StandardCharsets.UTF_8);
  }

  @Override
  public String toString() {
    return "MasterKey[id=" + id + "]";
  }
}
