package de.caritas.cob.userservice.api.tenant;

import de.caritas.cob.userservice.api.config.auth.KeycloakRoles;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import java.util.function.Supplier;
import org.springframework.security.core.context.SecurityContextHolder;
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
    if (!(SecurityContextHolder.getContext().getAuthentication()
            instanceof JwtAuthenticationToken caller)
        || !caller.isAuthenticated()) {
      return NOBODY;
    }
    var platformRoles =
        KeycloakRoles.of(caller.getToken().getClaims()).stream()
            .map(UserRole::getRoleByValue)
            .flatMap(java.util.Optional::stream)
            .toList();
    var userId = caller.getToken().getSubject();
    boolean onlyAdviceSeeker =
        !platformRoles.isEmpty() && platformRoles.stream().allMatch(role -> role == UserRole.USER);
    return onlyAdviceSeeker && userId != null ? userId : NOBODY;
  }
}
