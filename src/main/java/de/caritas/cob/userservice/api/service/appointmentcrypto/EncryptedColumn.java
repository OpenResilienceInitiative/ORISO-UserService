package de.caritas.cob.userservice.api.service.appointmentcrypto;

import java.time.Instant;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * One encrypted value of an entity (ADR-042 §4, UserService#1880). The entity keeps the value in a
 * transient field that the code uses; {@code storedProperty} is the old plaintext column, written
 * only while encryption is off, and {@code encryptedProperty} the column that holds {@code key
 * version ‖ nonce ‖ ciphertext} while it is on.
 *
 * @param column the name bound into the associated data; never change it for stored rows
 * @param storedProperty the mapped plaintext property
 * @param encryptedProperty the mapped {@code byte[]} property
 * @param read reads the value the code set
 * @param write puts a loaded value back for the code
 * @param encode turns the value into the encrypted text
 * @param decode turns the decrypted text into the value
 * @param mandatory the value must be set: the plaintext column was NOT NULL before, and the
 *     database cannot check a sealed value any more
 */
public record EncryptedColumn<E>(
    String column,
    String storedProperty,
    String encryptedProperty,
    Function<E, Object> read,
    BiConsumer<E, Object> write,
    Function<Object, String> encode,
    Function<String, Object> decode,
    boolean mandatory) {

  /**
   * An instant in the precision the time columns keep ({@code DATETIME(6)}): microseconds. Set
   * through every encrypted entity's time setter, so a sealed value and a plaintext column read
   * back the same instant, and a value compared with a stored one is not finer than it (CodeRabbit
   * on #1884).
   */
  public static Instant atStoredPrecision(Instant instant) {
    return instant == null ? null : instant.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
  }

  public static <E> EncryptedColumn<E> instant(
      String column,
      String storedProperty,
      String encryptedProperty,
      Function<E, Instant> read,
      BiConsumer<E, Instant> write) {
    return new EncryptedColumn<>(
        column,
        storedProperty,
        encryptedProperty,
        read::apply,
        (entity, value) -> write.accept(entity, (Instant) value),
        Object::toString,
        Instant::parse,
        true);
  }

  public static <E> EncryptedColumn<E> text(
      String column,
      String storedProperty,
      String encryptedProperty,
      Function<E, String> read,
      BiConsumer<E, String> write) {
    return new EncryptedColumn<>(
        column,
        storedProperty,
        encryptedProperty,
        read::apply,
        (entity, value) -> write.accept(entity, (String) value),
        String.class::cast,
        text -> text,
        false);
  }

  public static <E, T extends Enum<T>> EncryptedColumn<E> enumerated(
      String column,
      String storedProperty,
      String encryptedProperty,
      Class<T> type,
      Function<E, T> read,
      BiConsumer<E, T> write) {
    return new EncryptedColumn<>(
        column,
        storedProperty,
        encryptedProperty,
        read::apply,
        (entity, value) -> write.accept(entity, type.cast(value)),
        value -> ((Enum<?>) value).name(),
        name -> Enum.valueOf(type, name),
        false);
  }

  /** The same column, but its value must be set. */
  public EncryptedColumn<E> required() {
    return new EncryptedColumn<>(
        column, storedProperty, encryptedProperty, read, write, encode, decode, true);
  }

  @SuppressWarnings("unchecked")
  Object readFrom(Object entity) {
    return read.apply((E) entity);
  }

  @SuppressWarnings("unchecked")
  void writeTo(Object entity, Object value) {
    write.accept((E) entity, value);
  }
}
