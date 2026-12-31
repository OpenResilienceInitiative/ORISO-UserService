package de.caritas.cob.userservice.api.tenant;

import de.caritas.cob.userservice.api.config.auth.KeycloakRoles;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

/**
 * Supplies the tenant filter's own-rows argument: the caller's user id while an advice seeker acts,
 * so they see their own conversations in every Träger (ORISO-Frontend#3066). Fails closed: a thread
 * without a caller, a guest, and any account that also holds a platform role other than {@code
 * user} get a value that matches no row.
 */
@Component
public class OwnAskerFilterParameterResolver implements Supplier<String> {

  /** No row has an empty owner id. */
  public static final String NOBODY = "";

  @Override
  public String get() {
    var caller = caller();
    if (caller.isEmpty()) {
      return NOBODY;
    }
    var userId = caller.get().getSubject();
    boolean onlyAdviceSeeker = platformRoles(caller.get()).equals(Set.of(UserRole.USER));
    return onlyAdviceSeeker && userId != null ? userId : NOBODY;
  }

  /**
   * Whether {@code userId} is acting and holds {@code user} together with another platform role: an
   * advice seeker whom {@link #get()} does not show their own conversations of other Träger.
   */
  public static boolean isActingWithFurtherRole(String userId) {
    return caller()
        .filter(token -> userId != null && userId.equals(token.getSubject()))
        .map(OwnAskerFilterParameterResolver::platformRoles)
        .filter(roles -> roles.contains(UserRole.USER) && roles.size() > 1)
        .isPresent();
  }

  private static Optional<Jwt> caller() {
    return SecurityContextHolder.getContext().getAuthentication()
                instanceof JwtAuthenticationToken caller
            && caller.isAuthenticated()
        ? Optional.of(caller.getToken())
        : Optional.empty();
  }

  private static Set<UserRole> platformRoles(Jwt token) {
    return KeycloakRoles.of(token.getClaims()).stream()
        .map(UserRole::getRoleByValue)
        .flatMap(Optional::stream)
        .collect(Collectors.toSet());
  }
}
