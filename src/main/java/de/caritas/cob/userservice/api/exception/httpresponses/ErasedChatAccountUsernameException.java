package de.caritas.cob.userservice.api.exception.httpresponses;

import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import org.springframework.http.HttpStatus;

/**
 * The username is held by an erased chat account, which is never reactivated (Frank's decision of
 * 21 Dec 2026). Answered like any taken name, {@code 409 USERNAME_NOT_AVAILABLE}; the own type lets
 * a batch caller such as the CSV import tell it from other refusals and skip just that row.
 */
public class ErasedChatAccountUsernameException extends CustomValidationHttpStatusException {

  public ErasedChatAccountUsernameException() {
    super(HttpStatusExceptionReason.USERNAME_NOT_AVAILABLE, HttpStatus.CONFLICT);
  }
}
