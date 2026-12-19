package de.caritas.cob.userservice.api.config.auth;

import de.caritas.cob.userservice.generated.api.adapters.web.controller.UsersApi;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collection;
import java.util.Map;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/** The limited platform scope for the separate statistics-reader realm role (ADR-035). */
public final class StatisticsReaderAccess {

  private static final PathPatternRequestMatcher.Builder PATH =
      PathPatternRequestMatcher.withDefaults();
  static final RequestMatcher PROFILE = PATH.matcher(HttpMethod.GET, UsersApi.PATH_GET_USER_DATA);
  static final RequestMatcher PASSWORD =
      PATH.matcher(HttpMethod.PUT, UsersApi.PATH_UPDATE_PASSWORD);

  // The reader can enroll an authenticator app. Email enrollment can change the account email.
  static final RequestMatcher APP_SECOND_FACTOR =
      new OrRequestMatcher(
          PATH.matcher(HttpMethod.PUT, UsersApi.PATH_ACTIVATE_TWO_FACTOR_AUTH_BY_APP),
          PATH.matcher(HttpMethod.DELETE, UsersApi.PATH_DEACTIVATE_TWO_FACTOR_AUTH_BY_APP));

  private static final RequestMatcher PLATFORM_ROUTES =
      new OrRequestMatcher(
          PROFILE,
          PASSWORD,
          APP_SECOND_FACTOR,
          PATH.matcher(HttpMethod.POST, "/users/account-inactivity/activity"),
          PATH.matcher(HttpMethod.POST, "/service/users/account-inactivity/activity"),
          PATH.matcher(HttpMethod.GET, "/useradmin/statistics/dashboard"),
          PATH.matcher(HttpMethod.GET, "/service/useradmin/statistics/dashboard"),
          PATH.matcher(HttpMethod.GET, "/useradmin/statistics/tutorials"),
          PATH.matcher(HttpMethod.GET, "/service/useradmin/statistics/tutorials"));

  private StatisticsReaderAccess() {}

  public static boolean allowsPlatformTenant(
      Map<String, Object> claims, HttpServletRequest request) {
    return hasRealmRole(claims) && PLATFORM_ROUTES.matches(request);
  }

  static boolean hasRealmRole(Map<String, Object> claims) {
    // Match the exact realm role used by AuthenticatedUser and the statistics 2FA gate.
    return claims.get("realm_access") instanceof Map<?, ?> realmAccess
        && realmAccess.get("roles") instanceof Collection<?> realmRoles
        && realmRoles.contains(UserRole.STATISTICS_READER.getValue());
  }
}
