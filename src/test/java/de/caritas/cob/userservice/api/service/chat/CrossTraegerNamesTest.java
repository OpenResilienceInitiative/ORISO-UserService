package de.caritas.cob.userservice.api.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/** ORISO-Frontend#3066: who reads the name of a counsellor of another Träger in a session. */
class CrossTraegerNamesTest {

  private static final Long HOME = 41L;
  private static final Long OTHER = 42L;

  private final CrossTraegerNames names =
      CrossTraegerNamesFixture.tenantFiltered(mock(MembersOnlyChatAccess.class));

  @BeforeEach
  void callerIsAtHome() {
    TenantContext.setCurrentTenant(HOME);
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
    SecurityContextHolder.clearContext();
  }

  @Test
  void theOwnerReadsTheCounsellorOfTheConversationsTraeger() {
    signIn("owner", "user");

    assertThat(names.namedToOwnerAtAnotherTraeger(session("owner", OTHER, OTHER))).isTrue();
  }

  @Test
  void anotherPersonInTheConversationDoesNot() {
    signIn("later-person", "user");

    assertThat(names.namedToOwnerAtAnotherTraeger(session("owner", OTHER, OTHER))).isFalse();
  }

  @Test
  void anOwnerWhoIsAlsoStaffDoesNot() {
    signIn("owner", "user", "consultant");

    assertThat(names.namedToOwnerAtAnotherTraeger(session("owner", OTHER, OTHER))).isFalse();
  }

  @Test
  void nobodySignedInDoesNot() {
    assertThat(names.namedToOwnerAtAnotherTraeger(session("owner", OTHER, OTHER))).isFalse();
  }

  @Test
  void aCounsellorFromOutsideTheConversationsTraegerStaysUnnamed() {
    signIn("owner", "user");

    assertThat(names.namedToOwnerAtAnotherTraeger(session("owner", OTHER, 43L))).isFalse();
    assertThat(names.namedToOwnerAtAnotherTraeger(session("owner", HOME, OTHER))).isFalse();
    assertThat(names.namedToOwnerAtAnotherTraeger(session("owner", null, null))).isFalse();
  }

  private static Session session(String owner, Long sessionTenant, Long counsellorTenant) {
    var user = new User();
    user.setUserId(owner);
    var counsellor = new Consultant();
    counsellor.setTenantId(counsellorTenant);
    var session = new Session();
    session.setUser(user);
    session.setTenantId(sessionTenant);
    session.setConsultant(counsellor);
    return session;
  }

  private static void signIn(String userId, String... roles) {
    var token =
        Jwt.withTokenValue("synthetic-token")
            .header("alg", "none")
            .subject(userId)
            .claim("realm_access", Map.of("roles", List.of(roles)))
            .build();
    SecurityContextHolder.getContext()
        .setAuthentication(new JwtAuthenticationToken(token, List.of()));
  }
}
