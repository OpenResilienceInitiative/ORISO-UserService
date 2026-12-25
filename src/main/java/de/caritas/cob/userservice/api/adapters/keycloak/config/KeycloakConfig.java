package de.caritas.cob.userservice.api.adapters.keycloak.config;

import static java.util.Objects.nonNull;

import de.caritas.cob.userservice.api.config.RestTemplateTimeouts;
import de.caritas.cob.userservice.api.config.observability.OutboundHttpMetrics;
import de.caritas.cob.userservice.api.exception.keycloak.KeycloakException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.Data;
import org.hibernate.validator.constraints.URL;
import org.keycloak.admin.client.Keycloak;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Scope;
import org.springframework.context.annotation.ScopedProxyMode;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.WebApplicationContext;

@Data
@Configuration
@Validated
@ConfigurationProperties(prefix = "keycloak")
public class KeycloakConfig {

  private static final String USERNAME_CLAIM = "username";
  private static final String TENANT_ID_CLAIM = "tenantId";

  @Bean("keycloakRestTemplate")
  public RestTemplate keycloakRestTemplate(
      RestTemplateBuilder restTemplateBuilder, OutboundHttpMetrics outboundHttpMetrics) {
    var restTemplate =
        restTemplateBuilder
            .requestFactoryBuilder(ClientHttpRequestFactoryBuilder.jdk())
            .connectTimeout(RestTemplateTimeouts.CONNECT_TIMEOUT)
            .readTimeout(RestTemplateTimeouts.READ_TIMEOUT)
            .build();
    outboundHttpMetrics.customize(restTemplate);
    return restTemplate;
  }

  @Bean
  @Scope(scopeName = WebApplicationContext.SCOPE_REQUEST, proxyMode = ScopedProxyMode.TARGET_CLASS)
  public AuthenticatedUser authenticatedUser(
      HttpServletRequest request, UsernameTranscoder usernameTranscoder) {
    var userPrincipal = request.getUserPrincipal();
    var authenticatedUser = new AuthenticatedUser();

    if (nonNull(userPrincipal)) {
      try {
        if (userPrincipal instanceof JwtAuthenticationToken authToken) {
          Jwt jwt = authToken.getToken();
          Map<String, Object> claimMap = jwt.getClaims();
          String usernameClaim =
              resolveUsernameClaim(
                  claimMap,
                  resolveClaimValue(
                      claimMap.getOrDefault(principalAttribute, authToken.getName())));
          authenticatedUser.setUsername(usernameTranscoder.decodeUsername(usernameClaim));
          authenticatedUser.setUserId(jwt.getSubject());
          authenticatedUser.setAccessToken(jwt.getTokenValue());
          authenticatedUser.setRoles(extractRealmRoles(jwt));
          var tenantIdClaim = resolveTenantIdClaim(claimMap);
          if (nonNull(tenantIdClaim)) {
            authenticatedUser.setTenantId(Long.valueOf(tenantIdClaim));
          }
        }
      } catch (Exception exception) {
        throw new KeycloakException("Keycloak data missing.", exception);
      }

      var authorities =
          SecurityContextHolder.getContext().getAuthentication().getAuthorities().stream()
              .map(Object::toString)
              .collect(Collectors.toSet());
      authenticatedUser.setGrantedAuthorities(authorities);
    }

    return authenticatedUser;
  }

  @SuppressWarnings("unchecked")
  private Set<String> extractRealmRoles(Jwt jwt) {
    Object realmAccess = jwt.getClaims().get("realm_access");
    if (realmAccess instanceof Map<?, ?> realmAccessMap) {
      Object rolesClaim = realmAccessMap.get("roles");
      if (rolesClaim instanceof Collection<?> roles) {
        return roles.stream().map(Object::toString).collect(Collectors.toSet());
      }
    }
    return new HashSet<>();
  }

  String resolveUsernameClaim(Map<String, Object> claimMap, String preferredUsername) {
    var username = resolveClaimValue(claimMap.get(USERNAME_CLAIM));
    return hasText(username) ? username : resolveClaimValue(preferredUsername);
  }

  String resolveTenantIdClaim(Map<String, Object> claimMap) {
    return resolveClaimValue(claimMap.get(TENANT_ID_CLAIM));
  }

  private String resolveClaimValue(Object claimValue) {
    if (claimValue instanceof Collection<?>) {
      return ((Collection<?>) claimValue)
          .stream().map(this::resolveClaimValue).filter(this::hasText).findFirst().orElse(null);
    }
    return claimValue == null ? null : claimValue.toString();
  }

  private boolean hasText(String value) {
    return value != null && !value.isBlank();
  }

  @Bean
  public Keycloak keycloak(OutboundHttpMetrics outboundHttpMetrics) {
    return new KeycloakAdminClientTransport(outboundHttpMetrics)
        .create(adminClientServerUrl(), realm, config);
  }

  String adminClientServerUrl() {
    return hasText(internalAdminUrl) ? internalAdminUrl : authServerUrl;
  }

  @URL private String authServerUrl;

  /** Optional internal address for admin API calls only; issuer checks keep authServerUrl. */
  @URL private String internalAdminUrl;

  @NotBlank private String realm;

  @NotBlank private String resource;

  @NotBlank private String principalAttribute;

  @NotNull private Boolean cors;

  private KeycloakCustomConfig config;
}
