package de.caritas.cob.userservice.api.tenant;

import de.caritas.cob.userservice.api.port.out.SessionRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

/**
 * An advice seeker's token names the Träger they registered with, but their conversation may belong
 * to another one (ORISO-Frontend#3066). A request that names such a conversation by {@code
 * sessionId} is handled in the conversation's Träger, so its counsellors, settings and mails are
 * found. Only for the acting advice seeker's own conversation; everybody else keeps the Träger of
 * their token.
 */
@RequiredArgsConstructor
class AskerSessionTenantInterceptor implements HandlerInterceptor {

  private static final String SESSION_ID = "sessionId";
  private static final String CALLER_TENANT =
      AskerSessionTenantInterceptor.class.getName() + ".caller";

  private final SessionRepository sessions;
  private final ServingTenant servingTenant;
  private final OwnAskerFilterParameterResolver ownAsker;

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    var sessionId = sessionIdOf(request);
    var askerId = ownAsker.get();
    if (sessionId == null || OwnAskerFilterParameterResolver.NOBODY.equals(askerId)) {
      return true;
    }
    sessions
        .findTenantIdOfOwnSession(sessionId, askerId)
        .flatMap(servingTenant::other)
        .ifPresent(
            tenant -> {
              request.setAttribute(CALLER_TENANT, TenantContext.getCurrentTenantData());
              TenantContext.setCurrentTenantData(tenant);
            });
    return true;
  }

  @Override
  public void afterCompletion(
      HttpServletRequest request, HttpServletResponse response, Object handler, Exception failure) {
    if (request.getAttribute(CALLER_TENANT) instanceof TenantData caller) {
      request.removeAttribute(CALLER_TENANT);
      TenantContext.setCurrentTenantData(caller);
    }
  }

  private static Long sessionIdOf(HttpServletRequest request) {
    if (!(request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE)
            instanceof Map<?, ?> variables)
        || !(variables.get(SESSION_ID) instanceof String value)) {
      return null;
    }
    try {
      return Long.valueOf(value);
    } catch (NumberFormatException notASession) {
      return null;
    }
  }
}
