package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.port.out.MediaAiConsentRepository;
import de.caritas.cob.userservice.api.service.mediaaiconsent.MediaAiConsentStore;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Real-slice regression for the per-room consent to the AI image check (ORISO-Frontend #2976):
 * JWT-authenticated MockMvc against the running Spring context and the JPA persistence layer.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("testing")
class MediaAiConsentControllerE2EIT {

  private static final String PATH = "/users/media-ai-consent";
  private static final String ROOM = "!AbCdEfGhIjKlMnOpQr:matrix.oriso.example";
  private static final String OTHER_ROOM = "!ZyXwVuTsRqPoNmLkJi:matrix.oriso.example";
  private static final String CSRF_HEADER = "X-CSRF-Token";
  private static final String CSRF_VALUE = "test";
  private static final Cookie CSRF_COOKIE = new Cookie("CSRF-TOKEN", CSRF_VALUE);

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private MediaAiConsentRepository repository;
  @Autowired private MediaAiConsentStore store;

  @MockitoBean private AuthenticatedUser authenticatedUser;

  @AfterEach
  void cleanUp() {
    repository.deleteAll();
  }

  @Test
  void everyOperationRequiresAuthentication() throws Exception {
    mockMvc.perform(get(PATH).param("roomId", ROOM)).andExpect(status().isUnauthorized());
    mockMvc
        .perform(
            put(PATH)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(ROOM)))
        .andExpect(status().isUnauthorized());
    mockMvc
        .perform(
            delete(PATH).param("roomId", ROOM).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());
    assertThat(repository.count()).isZero();
  }

  @Test
  void aCallerWithoutAnEndUserOrCounsellorRoleIsForbidden() throws Exception {
    when(authenticatedUser.getUserId()).thenReturn("statistics-reader-1");

    mockMvc
        .perform(
            authenticated(put(PATH), AuthorityValue.STATISTICS_READER)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(ROOM)))
        .andExpect(status().isForbidden());
    assertThat(repository.count()).isZero();
  }

  @Test
  void nothingStoredIsTheEmptyStateNotAnError() throws Exception {
    when(authenticatedUser.getUserId()).thenReturn("asker-1");

    mockMvc
        .perform(authenticated(get(PATH), AuthorityValue.USER_DEFAULT).param("roomId", ROOM))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.roomId", is(ROOM)))
        .andExpect(jsonPath("$.consented", is(false)))
        .andExpect(jsonPath("$.consentedAt", nullValue()))
        .andExpect(jsonPath("$.revokedAt", nullValue()));
  }

  @Test
  void consentIsIdempotentRevocableAndRenewable() throws Exception {
    when(authenticatedUser.getUserId()).thenReturn("anonymous-1");
    var role = AuthorityValue.ANONYMOUS_DEFAULT;

    var first = json(consent(role, ROOM));
    assertThat(first.get("consented").asBoolean()).isTrue();
    assertThat(first.get("revokedAt").isNull()).isTrue();
    var consentedAt = Instant.parse(first.get("consentedAt").asText());

    var repeated = json(consent(role, ROOM));
    assertThat(repeated.get("consented").asBoolean()).isTrue();
    assertThat(Instant.parse(repeated.get("consentedAt").asText())).isEqualTo(consentedAt);
    assertThat(repository.count()).isEqualTo(1);

    var revoked = json(revoke(role, ROOM));
    assertThat(revoked.get("consented").asBoolean()).isFalse();
    assertThat(Instant.parse(revoked.get("consentedAt").asText())).isEqualTo(consentedAt);
    var revokedAt = Instant.parse(revoked.get("revokedAt").asText());

    var revokedAgain = json(revoke(role, ROOM));
    assertThat(revokedAgain.get("consented").asBoolean()).isFalse();
    assertThat(Instant.parse(revokedAgain.get("revokedAt").asText())).isEqualTo(revokedAt);

    mockMvc
        .perform(authenticated(get(PATH), role).param("roomId", ROOM))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.consented", is(false)))
        .andExpect(jsonPath("$.revokedAt", notNullValue()));

    var renewed = json(consent(role, ROOM));
    assertThat(renewed.get("consented").asBoolean()).isTrue();
    assertThat(renewed.get("revokedAt").isNull()).isTrue();
    assertThat(Instant.parse(renewed.get("consentedAt").asText())).isAfterOrEqualTo(revokedAt);
    assertThat(repository.count()).isEqualTo(1);
  }

  @Test
  void consentIsKeptPerPersonAndPerRoom() throws Exception {
    when(authenticatedUser.getUserId()).thenReturn("consultant-1");
    consent(AuthorityValue.CONSULTANT_DEFAULT, ROOM);

    mockMvc
        .perform(
            authenticated(get(PATH), AuthorityValue.CONSULTANT_DEFAULT).param("roomId", OTHER_ROOM))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.consented", is(false)));

    when(authenticatedUser.getUserId()).thenReturn("asker-2");
    mockMvc
        .perform(authenticated(get(PATH), AuthorityValue.USER_DEFAULT).param("roomId", ROOM))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.consented", is(false)));
  }

  @Test
  void revokingWithoutAConsentStoresNothing() throws Exception {
    when(authenticatedUser.getUserId()).thenReturn("asker-3");

    mockMvc
        .perform(authenticated(delete(PATH), AuthorityValue.USER_DEFAULT).param("roomId", ROOM))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.roomId", is(ROOM)))
        .andExpect(jsonPath("$.consented", is(false)))
        .andExpect(jsonPath("$.consentedAt", nullValue()))
        .andExpect(jsonPath("$.revokedAt", nullValue()));
    assertThat(repository.count()).isZero();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        " ",
        "room",
        "!nocolon",
        "!:matrix.example",
        "!abc:",
        "@user:matrix.example",
        "#alias:matrix.example",
        "!abc:matrix example",
        "!a b:matrix.example"
      })
  void malformedRoomIdsAreRejected(String roomId) throws Exception {
    when(authenticatedUser.getUserId()).thenReturn("asker-4");

    mockMvc
        .perform(authenticated(get(PATH), AuthorityValue.USER_DEFAULT).param("roomId", roomId))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            authenticated(put(PATH), AuthorityValue.USER_DEFAULT)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(roomId)))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(authenticated(delete(PATH), AuthorityValue.USER_DEFAULT).param("roomId", roomId))
        .andExpect(status().isBadRequest());
    assertThat(repository.count()).isZero();
  }

  @Test
  void aMissingOrOverlongRoomIdIsRejected() throws Exception {
    when(authenticatedUser.getUserId()).thenReturn("asker-5");
    var overlong = "!" + "a".repeat(250) + ":matrix.example";

    mockMvc
        .perform(authenticated(get(PATH), AuthorityValue.USER_DEFAULT))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            authenticated(put(PATH), AuthorityValue.USER_DEFAULT)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            authenticated(put(PATH), AuthorityValue.USER_DEFAULT)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(overlong)))
        .andExpect(status().isBadRequest());
    assertThat(repository.count()).isZero();
  }

  @Test
  void theStoreCapsNewRoomsPerPersonButKeepsRenewingKnownOnes() {
    var now = Instant.parse("2026-12-22T10:00:00Z");
    store.consent("capped-1", ROOM, now, 2);
    store.consent("capped-1", OTHER_ROOM, now, 2);

    assertThatThrownBy(() -> store.consent("capped-1", "!third:matrix.oriso.example", now, 2))
        .isInstanceOf(BadRequestException.class);
    store.revoke("capped-1", ROOM, now.plusSeconds(1));
    var renewed = store.consent("capped-1", ROOM, now.plusSeconds(2), 2);

    assertThat(renewed.getRevokedAt()).isNull();
    assertThat(renewed.getConsentedAt()).isEqualTo(now.plusSeconds(2));
    assertThat(repository.count()).isEqualTo(2);
  }

  private String consent(String role, String roomId) throws Exception {
    return mockMvc
        .perform(
            authenticated(put(PATH), role)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(roomId)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.roomId", is(roomId)))
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  private String revoke(String role, String roomId) throws Exception {
    return mockMvc
        .perform(authenticated(delete(PATH), role).param("roomId", roomId))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.roomId", is(roomId)))
        .andReturn()
        .getResponse()
        .getContentAsString();
  }

  private MockHttpServletRequestBuilder authenticated(
      MockHttpServletRequestBuilder request, String authority) {
    return request
        .cookie(CSRF_COOKIE)
        .header(CSRF_HEADER, CSRF_VALUE)
        .with(jwt().authorities(new SimpleGrantedAuthority(authority)));
  }

  private String body(String roomId) throws Exception {
    return objectMapper.writeValueAsString(Map.of("roomId", roomId));
  }

  private JsonNode json(String content) throws Exception {
    return objectMapper.readTree(content);
  }
}
