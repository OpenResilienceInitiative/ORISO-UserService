package de.caritas.cob.userservice.api.service.appointmentcrypto;

/**
 * An appointment value could not be encrypted or decrypted: a wrong or missing key, or a value that
 * was changed or copied. The message never names the value.
 */
public class AppointmentCryptoException extends RuntimeException {

  public AppointmentCryptoException(String message) {
    super(message);
  }

  public AppointmentCryptoException(String message, Throwable cause) {
    super(message, cause);
  }
}
