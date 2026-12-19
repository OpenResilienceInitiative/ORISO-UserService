package de.caritas.cob.userservice.api.exception.httpresponses;

/**
 * The caller may use the endpoint but cannot see this session. Only the single-room lookup conceals
 * its existence. Other operations retain the normal forbidden response.
 */
public final class AskerSessionNotVisibleException extends ForbiddenException {

  private static final long serialVersionUID = 1L;

  public AskerSessionNotVisibleException() {
    super("The session is not visible to this asker");
  }
}
