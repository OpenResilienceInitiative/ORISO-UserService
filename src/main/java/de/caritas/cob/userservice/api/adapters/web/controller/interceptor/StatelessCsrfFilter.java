package de.caritas.cob.userservice.api.adapters.web.controller.interceptor;

import static java.util.Objects.isNull;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

import de.caritas.cob.userservice.api.config.CsrfSecurityProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/** This custom filter checks CSRF cookie and header token for equality. */
@Slf4j
public class StatelessCsrfFilter extends OncePerRequestFilter {

  private final RequestMatcher requireCsrfProtectionMatcher;
  private final AccessDeniedHandler accessDeniedHandler = new AccessDeniedHandlerImpl();
  private final CsrfSecurityProperties csrfSecurityProperties;

  public StatelessCsrfFilter(CsrfSecurityProperties csrfSecurityProperties) {
    this.csrfSecurityProperties = csrfSecurityProperties;
    this.requireCsrfProtectionMatcher = new DefaultRequiresCsrfMatcher(this.csrfSecurityProperties);
  }

  @Override
  public void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    if (request.getRequestURI() != null && request.getRequestURI().contains("supervisors")) {
      log.info(
          "CSRF filter saw request: uri={}, method={}",
          request.getRequestURI(),
          request.getMethod());
    }

    if (requireCsrfProtectionMatcher.matches(request)) {
      final String csrfTokenValue =
          request.getHeader(this.csrfSecurityProperties.getHeader().getProperty());
      String csrfCookieValue = retrieveCsrfCookieValue(request);

      if (isNull(csrfTokenValue) || !csrfTokenValue.equals(csrfCookieValue)) {
        log.warn(
            "CSRF rejected request: uri={}, method={}, header={}, cookie={}",
            request.getRequestURI(),
            request.getMethod(),
            csrfTokenValue,
            csrfCookieValue);
        accessDeniedHandler.handle(
            request, response, new AccessDeniedException("Missing or non-matching CSRF-token"));
        return;
      }
    }
    filterChain.doFilter(request, response);
  }

  private String retrieveCsrfCookieValue(HttpServletRequest request) {
    final Cookie[] cookies = request.getCookies();
    return isNull(cookies)
        ? null
        : Stream.of(cookies)
            .filter(
                cookie ->
                    cookie.getName().equals(this.csrfSecurityProperties.getCookie().getProperty()))
            .map(Cookie::getValue)
            .findFirst()
            .orElse(null);
  }

  @RequiredArgsConstructor
  private static final class DefaultRequiresCsrfMatcher implements RequestMatcher {

    // CSRF checks are only needed for state-changing requests.
    private final Pattern allowedMethods = Pattern.compile("^(GET|HEAD|TRACE|OPTIONS)$");
    private final @NonNull CsrfSecurityProperties csrfSecurityProperties;

    @Override
    public boolean matches(HttpServletRequest request) {
      return !(isWhiteListUrl(request) || isWhiteListHeader(request) || isAllowedMethod(request));
    }

    private boolean isWhiteListUrl(HttpServletRequest request) {
      // The MatrixRTC gateway is a cluster-internal machine client, not a browser session. It
      // authenticates this one exact endpoint with its dedicated policy token, so it cannot
      // provide the browser CSRF cookie/header pair. Keep the exemption exact: sibling internal
      // endpoints must still pass the normal CSRF check.
      if ("POST".equals(request.getMethod())
          && "/internal/matrix/group-join-policy".equals(request.getRequestURI())) return true;
      // The AddonService is a machine client as well and holds only a technical service token.
      // getRequestURI() includes the servlet context path, so accept the route with and without
      // the /service prefix, exactly.
      if ("POST".equals(request.getMethod())
          && ("/users/event-notifications/addon".equals(request.getRequestURI())
              || "/service/users/event-notifications/addon".equals(request.getRequestURI()))) {
        return true;
      }
      if ("/internal/matrixrtc/call-policy".equals(request.getRequestURI())
          || "/internal/matrixrtc/media-access".equals(request.getRequestURI())) {
        return true;
      }
      // Magic link endpoints are public login bootstrap endpoints and must work without a CSRF
      // token.
      if (request.getRequestURI() != null
          && request.getRequestURI().toLowerCase().contains("/users/magic-link/")) {
        return true;
      }
      // Password reset endpoints are public login bootstrap endpoints too (ORISO-Helm#72) and
      // must work without a CSRF token — the requester has no session yet. Scope the exemption to
      // the two exact routes (optionally under a /service prefix), never an arbitrary substring.
      if (request.getRequestURI() != null) {
        String lowerUri = request.getRequestURI().toLowerCase();
        // Public, read-only name suggestions are used before any session exists.
        if ("POST".equals(request.getMethod())
            && (lowerUri.equals("/users/identity-suggestions")
                || lowerUri.equals("/service/users/identity-suggestions"))) {
          return true;
        }
        if (lowerUri.endsWith("/users/password-reset/request")
            || lowerUri.endsWith("/users/password-reset/confirm")) {
          return true;
        }
        // ORISO-Frontend#3064: a deleted account has no session; its password is the credential.
        if (lowerUri.endsWith("/users/account/deletion/restore")) {
          return true;
        }
        // Account-invite acceptance is another public bootstrap endpoint. The random invite token
        // is the bearer secret; the recipient does not have a login session or CSRF cookie yet.
        if (lowerUri.matches(".*/users/account-invites/[^/]+/(accept|setup)$")) {
          return true;
        }
        // The DPA signed-notice hint is a machine callback from TenantService, not a browser
        // request: DpaSignedNoticeHintService posts with restTemplate.postForLocation(url, null),
        // so it carries no cookie and no header pair and would be rejected with 403 before ever
        // reaching the controller — and TenantService swallows that 403, so the notice would fail
        // silently. Exempting it adds no exposure: the route is already permitAll, carries no body
        // and no authority, and UserService reads every fact back over the authenticated
        // technical-user channel and deduplicates through the exactly-once ledger. Kept exact, like
        // the MatrixRTC exemption above: sibling tenant routes still pass the normal check.
        if (lowerUri.matches(".*/users/tenants/[^/]+/dpa-signed-notices$")) {
          return true;
        }
      }
      // Invite-link redeem is a public bootstrap endpoint too — anyone opening the shared link
      // hits it before any session / CSRF cookie exists. Kept to context/redeem: the signed-in
      // direct-link conversation route (#1475) passes the normal check.
      if (request.getRequestURI() != null
          && request
              .getRequestURI()
              .toLowerCase()
              .matches(".*/users/invitelinks/[^/]+/(context|redeem)$")) {
        return true;
      }
      // Registration is public and may be called with or without the /service prefix.
      if (request.getRequestURI() != null
          && request.getRequestURI().toLowerCase().contains("/users/askers/new")) {
        return true;
      }
      // Client-side error intake (OBS-P3) must accept crash reports from a browser that has no
      // session/CSRF cookie yet, e.g. an error thrown before login completes.
      if (request.getRequestURI() != null
          && request.getRequestURI().toLowerCase().contains("/error-reports")) {
        return true;
      }
      List<String> csrfWhitelist =
          new ArrayList<>(Arrays.asList(csrfSecurityProperties.getWhitelist().getConfigUris()));
      csrfWhitelist.addAll(Arrays.asList(csrfSecurityProperties.getWhitelist().getAdminUris()));
      final String requestUri = request.getRequestURI().toLowerCase();
      return csrfWhitelist.parallelStream()
          .anyMatch(whitelistUri -> requestUri.startsWith(whitelistUri.toLowerCase()));
    }

    private boolean isWhiteListHeader(HttpServletRequest request) {
      return isNotBlank(
          request.getHeader(this.csrfSecurityProperties.getWhitelist().getHeader().getProperty()));
    }

    private boolean isAllowedMethod(HttpServletRequest request) {
      return allowedMethods.matcher(request.getMethod()).matches();
    }
  }
}
