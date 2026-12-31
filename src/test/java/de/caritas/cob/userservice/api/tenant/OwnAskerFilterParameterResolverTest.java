package de.caritas.cob.userservice.api.tenant;

import static de.caritas.cob.userservice.api.tenant.OwnAskerFilterParameterResolver.isActingWithFurtherRole;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/** Who sees own rows of other Träger: a pure advice seeker, nobody else (ORISO-Frontend#3066). */
class OwnAskerFilterParameterResolverTest {

  private final OwnAskerFilterParameterResolver resolver = new OwnAskerFilterParameterResolver();

  @AfterEach
  void signOut() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void anAdviceSeekerIsTheOwnerOfTheirRows() {
    signInWith(List.of("user", "offline_access"));
    assertThat(resolver.get()).isEqualTo("caller");
    assertThat(isActingWithFurtherRole("caller")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "consultant",
        "tenant-admin",
        "single-tenant-admin",
        "agency-admin",
        "restricted-agency-admin",
        "user-admin",
        "topic-admin",
        "technical",
        "anonymous"
      })
  void anyOtherPlatformRoleGetsNoWiderView(String role) {
    signInWith(List.of(role));
    assertThat(resolver.get()).isEmpty();
    assertThat(isActingWithFurtherRole("caller")).isFalse();

    signInWith(List.of("user", role));
    assertThat(resolver.get()).isEmpty();
    assertThat(isActingWithFurtherRole("caller")).isTrue();
    assertThat(isActingWithFurtherRole("somebody-else")).isFalse();
  }

  /** Authorization also reads client roles and {@code ROLE_} names, so the boundary must too. */
  @Test
  void aStaffRoleCountsWhereverTheTokenNamesIt() {
    signInWithClaims(
        Map.of(
            "realm_access", Map.of("roles", List.of("user")),
            "resource_access", Map.of("app", Map.of("roles", List.of("consultant")))));
    assertThat(resolver.get()).isEmpty();
    assertThat(isActingWithFurtherRole("caller")).isTrue();

    signInWith(List.of("user", "ROLE_TENANT_ADMIN"));
    assertThat(resolver.get()).isEmpty();
    assertThat(isActingWithFurtherRole("caller")).isTrue();
  }

  @Test
  void anAdviceSeekerNamedOnlyByAClientRoleIsTheOwnerToo() {
    signInWithClaims(Map.of("resource_access", Map.of("app", Map.of("roles", List.of("user")))));
    assertThat(resolver.get()).isEqualTo("caller");
    assertThat(isActingWithFurtherRole("caller")).isFalse();
  }

  @Test
  void noKnownRoleNoCallerAndAGuestMatchNothing() {
    signInWith(List.of("offline_access"));
    assertThat(resolver.get()).isEmpty();

    SecurityContextHolder.clearContext();
    assertThat(resolver.get()).isEmpty();

    SecurityContextHolder.getContext()
        .setAuthentication(
            new AnonymousAuthenticationToken(
                "key", "caller", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
    assertThat(resolver.get()).isEmpty();
  }

  private static void signInWith(List<String> roles) {
    signInWithClaims(Map.of("realm_access", Map.of("roles", roles)));
  }

  private static void signInWithClaims(Map<String, Object> claims) {
    var token =
        Jwt.withTokenValue("token")
            .header("alg", "none")
            .subject("caller")
            .claims(all -> all.putAll(claims))
            .build();
    SecurityContextHolder.getContext()
        .setAuthentication(
            new JwtAuthenticationToken(token, AuthorityUtils.createAuthorityList("ANY")));
  }
}
