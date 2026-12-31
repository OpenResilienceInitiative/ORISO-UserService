package de.caritas.cob.userservice.api.service.archive;

import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.model.Chat;
import org.springframework.http.HttpStatus;

/**
 * ORISO-Frontend#2730, ADR-049: a self-help circle its owner deleted is only read until it is gone.
 * Every path that would start, join, change or end it asks here first.
 */
public final class CircleDeletionGuard {

  private CircleDeletionGuard() {}

  /** Answers 409 GROUP_CHAT_DELETION_PENDING for a deleted circle that waits in the archive. */
  public static void requireNotDeleted(Chat chat) {
    if (chat != null && chat.isDeletionPending()) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.GROUP_CHAT_DELETION_PENDING, HttpStatus.CONFLICT);
    }
  }
}
