package de.caritas.cob.userservice.api.port.out;

/** Provider-neutral identity authentication contract. */
public interface IdentityAuthentication {

  IdentityLogin login(String username, String password);

  /** Confidential backend grant. Its result has no human refresh-session token. */
  IdentityLogin loginService(String clientId, String clientSecret);

  boolean logout(String refreshToken);

  /** Ends a caller-owned session without requiring a current HTTP request. */
  default boolean logout(String refreshToken, String accessToken) {
    return logout(refreshToken);
  }

  boolean verifyPasswordIgnoringSecondFactor(String username, String password);

  /**
   * Checks the password together with a code of the active second factor, as a login would. A
   * session the check opens is closed again.
   *
   * <p>Fails closed for adapters that do not implement it.
   */
  default SecondFactorCheck verifyPasswordAndSecondFactor(
      String username, String password, String otp) {
    return SecondFactorCheck.REJECTED;
  }

  enum SecondFactorCheck {
    /** Password and code accepted. */
    VERIFIED,
    /** Password accepted, the active factor is e-mail and no code was given: one was sent. */
    CODE_SENT,
    /** Wrong password, or a wrong, expired, used or missing code. */
    REJECTED,
    /** Too many codes requested or too many wrong codes. */
    TOO_MANY_ATTEMPTS
  }
}
