package de.caritas.cob.userservice.api.service.email;

/**
 * An invitation's data-protection notice (US#1029) would name no controller, because neither a
 * sender organisation nor the platform operator is entered in the Admin (Dokument-Stammdaten).
 * Sending fails closed on it like on any other preparation error; the Admin preview reports it as a
 * conflict the operator can resolve by entering the master data.
 */
public class DataControllerMissingException extends IllegalStateException {

  private static final long serialVersionUID = 1L;

  public DataControllerMissingException(String message) {
    super(message);
  }
}
