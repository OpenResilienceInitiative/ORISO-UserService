package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixPictureLookup;
import de.caritas.cob.userservice.api.port.out.MatrixPictureLookup.SentMessage;
import de.caritas.cob.userservice.api.port.out.MediaAiConsentRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.mediaaiconsent.MediaAiConsentStore;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Real-slice regression for the per-room consent to the AI image check (ORISO-Frontend #2976):
 * JWT-authenticated MockMvc against the running Spring context and the JPA persistence layer.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("testing")
class MediaAiConsentControllerE2EIT {

  private static final String PATH = "/users/media-ai-consent";
  private static final String ROOM_PATH = "/users/media-ai-consent/room";
  private static final String PICTURE_PATH = "/users/media-ai-consent/picture";
  private static final String ROOM = "!AbCdEfGhIjKlMnOpQr:matrix.oriso.example";
  private static final String OTHER_ROOM = "!ZyXwVuTsRqPoNmLkJi:matrix.oriso.example";
  private static final String CSRF_HEADER = "X-CSRF-Token";
  private static final String CSRF_VALUE = "test";
  private static final Cookie CSRF_COOKIE = new Cookie("CSRF-TOKEN", CSRF_VALUE);

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private MediaAiConsentRepository repository;
  @Autowired private MediaAiConsentStore store;

  @Autowired private UserRepository users;
  @Autowired private ConsultantRepository consultants;

  @MockitoBean private AuthenticatedUser authenticatedUser;
  @MockitoSpyBean private MatrixSynapseService matrix;
  @MockitoBean private MatrixPictureLookup pictures;
  @Autowired private PlatformTransactionManager transactions;

  @BeforeEach
  void setUp() {
    List.of(
            "asker-1",
            "asker-2",
            "asker-3",
            "asker-4",
            "asker-5",
            "anonymous-1",
            "capped-1",
            "going-1")
        .forEach(id -> users.save(asker(id)));
    consultants.save(counsellor("consultant-1"));
    // Every person has rooms of their own, so asking for the wrong person's rooms shows.
    doReturn(Optional.of(List.of())).when(matrix).findJoinedRoomsForMatrixUser(anyString());
    inRooms("consultant-1", ROOM);
    inRooms("asker-1", ROOM);
    inRooms("asker-2", OTHER_ROOM);
  }

  @AfterEach
  void cleanUp() {
    repository.deleteAll();
    users.deleteAllById(
        List.of(
            "asker-1",
            "asker-2",
            "asker-3",
            "asker-4",
            "asker-5",
            "anonymous-1",
            "capped-1",
            "going-1"));
    consultants.deleteById("consultant-1");
  }

  @Test
  void aPersonWhoseAccountIsGoingOrGoneCannotLeaveAConsentBehind() {
    // The deletion removes the consents before it removes the account; one written in between
    // would outlive the person.
    var going = users.findById("going-1").orElseThrow();
    going.setDeleteDate(LocalDateTime.of(2026, 12, 22, 9, 0));
    users.save(going);

    assertThatThrownBy(() -> store.consent("going-1", ROOM, 10))
        .isInstanceOf(ConflictException.class);
    assertThatThrownBy(() -> store.consent("gone-1", ROOM, 10))
        .isInstanceOf(ConflictException.class);

    assertThat(repository.count()).isZero();
  }

  @Test
  void aMemberSeesWhoseConsentIsActiveInTheRoom() throws Exception {
    when(authenticatedUser.getUserId()).thenReturn("asker-1");
    consent(AuthorityValue.USER_DEFAULT, ROOM);
    when(authenticatedUser.getUserId()).thenReturn("asker-2");
    consent(AuthorityValue.USER_DEFAULT, ROOM);
    revoke(AuthorityValue.USER_DEFAULT, ROOM);
    when(authenticatedUser.getUserId()).thenReturn("asker-3");
    consent(AuthorityValue.USER_DEFAULT, OTHER_ROOM);
    when(authenticatedUser.getUserId()).thenReturn("consultant-1");
    consent(AuthorityValue.CONSULTANT_DEFAULT, ROOM);

    var answer =
        json(
            mockMvc
                .perform(
                    authenticated(get(ROOM_PATH), AuthorityValue.CONSULTANT_DEFAULT)
                        .param("roomId", ROOM))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString());

    // No internal ids, no revoked consent, nothing from another room.
    assertThat(answer.findValuesAsText("matrixUserId"))
        .containsExactlyInAnyOrder(
            "@asker-1:matrix.oriso.example", "@consultant-1:matrix.oriso.example");
    assertThat(answer.get(0).size()).isEqualTo(2);
    assertThat(Instant.parse(answer.get(0).get("consentedAt").asText()))
        .isBeforeOrEqualTo(Instant.now());
    verify(matrix).findJoinedRoomsForMatrixUser("@consultant-1:matrix.oriso.example");
  }

  @Test
  void aForwardedPictureNeedsTheConsentOfThePersonWhoSentTheOriginal() throws Exception {
    // asker-2 sent the picture in OTHER_ROOM, asker-1 forwarded it to ROOM.
    when(authenticatedUser.getUserId()).thenReturn("asker-1");
    consent(AuthorityValue.USER_DEFAULT, ROOM);
    var sentAt = Instant.now().plusSeconds(60);
    when(pictures.findMessage("$copy"))
        .thenReturn(Optional.of(new SentMessage(ROOM, "@asker-1:matrix.oriso.example", sentAt)));
    when(pictures.findMessage("$original"))
        .thenReturn(
            Optional.of(new SentMessage(OTHER_ROOM, "@asker-2:matrix.oriso.example", sentAt)));
    when(pictures.findUploader("mxc://matrix.oriso.example/pic"))
        .thenReturn(Optional.of("@asker-2:matrix.oriso.example"));

    when(authenticatedUser.getUserId()).thenReturn("consultant-1");
    assertPictureCovered(false);
    when(authenticatedUser.getUserId()).thenReturn("asker-2");
    consent(AuthorityValue.USER_DEFAULT, OTHER_ROOM);
    when(authenticatedUser.getUserId()).thenReturn("consultant-1");
    assertPictureCovered(true);
    when(authenticatedUser.getUserId()).thenReturn("asker-2");
    revoke(AuthorityValue.USER_DEFAULT, OTHER_ROOM);
    when(authenticatedUser.getUserId()).thenReturn("consultant-1");
    assertPictureCovered(false);
  }

  @Test
  void onlyMembersMayAskAboutAPicture() throws Exception {
    mockMvc.perform(pictureRequest()).andExpect(status().isUnauthorized());
    when(authenticatedUser.getUserId()).thenReturn("asker-2");
    mockMvc
        .perform(authenticated(pictureRequest(), AuthorityValue.USER_DEFAULT))
        .andExpect(status().isForbidden());
    mockMvc
        .perform(authenticated(pictureRequest(), AuthorityValue.STATISTICS_READER))
        .andExpect(status().isForbidden());
    verify(pictures, never()).findMessage(anyString());
  }

  private void assertPictureCovered(boolean covered) throws Exception {
    mockMvc
        .perform(authenticated(pictureRequest(), AuthorityValue.CONSULTANT_DEFAULT))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()", is(1)))
        .andExpect(jsonPath("$.covered", is(covered)));
  }

  private static MockHttpServletRequestBuilder pictureRequest() {
    return get(PICTURE_PATH)
        .param("roomId", ROOM)
        .param("eventId", "$copy")
        .param("contentUri", "mxc://matrix.oriso.example/pic")
        .param("originEventId", "$original");
  }

  @Test
  void aConsentThatHadToWaitDoesNotStartBeforeARevocationStoredMeanwhile() throws Exception {
    store.consent("asker-1", ROOM, 10);
    var revokedAt = new AtomicReference<Instant>();
    var waiting =
        new TransactionTemplate(transactions)
            .execute(
                ignored -> {
                  users.findByUserIdForUpdate("asker-1");
                  var consent =
                      CompletableFuture.supplyAsync(() -> store.consent("asker-1", ROOM, 10));
                  assertThatThrownBy(() -> consent.get(300, TimeUnit.MILLISECONDS))
                      .isInstanceOf(TimeoutException.class);
                  repository.revokeActive("asker-1", ROOM, Instant.now());
                  revokedAt.set(
                      repository
                          .findByUserIdAndRoomId("asker-1", ROOM)
                          .orElseThrow()
                          .getRevokedAt());
                  return consent;
                });

    var renewed = waiting.get(10, TimeUnit.SECONDS);

    assertThat(renewed.getRevokedAt()).isNull();
    // Sampled before the wait it would be at least 300 ms older.
    assertThat(renewed.getConsentedAt()).isAfterOrEqualTo(revokedAt.get());
  }

  @Test
  void aRevocationWaitsForAConsentOfTheSameAccountAndWorksWhileTheAccountIsGoing()
      throws Exception {
    store.consent("going-1", ROOM, 10);
    var waiting =
        new TransactionTemplate(transactions)
            .execute(
                ignored -> {
                  var going = users.findByUserIdForUpdate("going-1").orElseThrow();
                  var revocation =
                      CompletableFuture.supplyAsync(() -> store.revoke("going-1", ROOM));
                  assertThatThrownBy(() -> revocation.get(300, TimeUnit.MILLISECONDS))
                      .isInstanceOf(TimeoutException.class);
                  going.setDeleteDate(LocalDateTime.of(2026, 12, 22, 9, 0));
                  users.save(going);
                  return revocation;
                });

    assertThat(waiting.get(10, TimeUnit.SECONDS).orElseThrow().getRevokedAt()).isNotNull();
  }

  @Test
  void someoneOutsideTheRoomLearnsNothingAboutItsConsents() throws Exception {
    when(authenticatedUser.getUserId()).thenReturn("asker-1");
    consent(AuthorityValue.USER_DEFAULT, ROOM);
    when(authenticatedUser.getUserId()).thenReturn("asker-2");
    mockMvc
        .perform(authenticated(get(ROOM_PATH), AuthorityValue.USER_DEFAULT).param("roomId", ROOM))
        .andExpect(status().isForbidden());
    verify(matrix).findJoinedRoomsForMatrixUser("@asker-2:matrix.oriso.example");
  }

  @Test
  void anUnknownMembershipIsAnErrorNotAnEmptyAnswer() throws Exception {
    when(authenticatedUser.getUserId()).thenReturn("asker-1");
    doReturn(Optional.empty()).when(matrix).findJoinedRoomsForMatrixUser(anyString());

    mockMvc
        .perform(authenticated(get(ROOM_PATH), AuthorityValue.USER_DEFAULT).param("roomId", ROOM))
        .andExpect(status().isServiceUnavailable());
    verify(matrix).findJoinedRoomsForMatrixUser("@asker-1:matrix.oriso.example");
  }

  @Test
  void theRoomsConsentsNeedATokenAndAWellFormedRoomId() throws Exception {
    mockMvc.perform(get(ROOM_PATH).param("roomId", ROOM)).andExpect(status().isUnauthorized());
    when(authenticatedUser.getUserId()).thenReturn("asker-1");
    mockMvc
        .perform(authenticated(get(ROOM_PATH), AuthorityValue.USER_DEFAULT).param("roomId", "room"))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            authenticated(get(ROOM_PATH), AuthorityValue.STATISTICS_READER).param("roomId", ROOM))
        .andExpect(status().isForbidden());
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
    var first = store.consent("capped-1", ROOM, 2);
    store.consent("capped-1", OTHER_ROOM, 2);

    assertThatThrownBy(() -> store.consent("capped-1", "!third:matrix.oriso.example", 2))
        .isInstanceOf(BadRequestException.class);
    var revoked = store.revoke("capped-1", ROOM).orElseThrow();
    var renewed = store.consent("capped-1", ROOM, 2);

    assertThat(renewed.getRevokedAt()).isNull();
    assertThat(renewed.getConsentedAt())
        .isAfter(first.getConsentedAt())
        .isAfterOrEqualTo(revoked.getRevokedAt());
    assertThat(repository.count()).isEqualTo(2);
  }

  private void inRooms(String accountId, String... rooms) {
    doReturn(Optional.of(List.of(rooms)))
        .when(matrix)
        .findJoinedRoomsForMatrixUser("@" + accountId + ":matrix.oriso.example");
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

  private static User asker(String id) {
    return User.builder()
        .userId(id)
        .username(id)
        .email(id + "@oriso.example")
        .matrixUserId("@" + id + ":matrix.oriso.example")
        .encourage2fa(true)
        .magicLinkLoginEnabled(false)
        .languageCode(LanguageCode.de)
        .build();
  }

  private static Consultant counsellor(String id) {
    return Consultant.builder()
        .id(id)
        .username(id)
        .firstName("Test")
        .lastName("Counsellor")
        .email(id + "@oriso.example")
        .matrixUserId("@" + id + ":matrix.oriso.example")
        .encourage2fa(true)
        .magicLinkLoginEnabled(false)
        .notifyEnquiriesRepeating(true)
        .notifyNewChatMessageFromAdviceSeeker(true)
        .walkThroughEnabled(true)
        .status(ConsultantStatus.IN_PROGRESS)
        .languageCode(LanguageCode.de)
        .build();
  }
}
