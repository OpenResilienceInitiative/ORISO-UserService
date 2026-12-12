package de.caritas.cob.userservice.api.model;

/** Who asked for a session's pending deletion (ORISO-Frontend#2974, ADR-049). */
public enum SessionDeletionRequester {
  /** The advice seeker deleted the chat; only they can undo it, and only during the window. */
  ADVICE_SEEKER
}
