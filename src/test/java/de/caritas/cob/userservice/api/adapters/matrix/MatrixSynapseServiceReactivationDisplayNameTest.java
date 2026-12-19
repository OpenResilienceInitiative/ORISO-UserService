package de.caritas.cob.userservice.api.adapters.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateUserResponseDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixReactivateUserRequestDTO;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

/**
 * US#1779: since invited and imported counsellors now get a chat account at creation, the
 * reactivation of a released username is reached from those paths too. A reactivated account must
 * carry the new counsellor's public display name, not none, and a refused reactivation must not
 * leave a live account that no caller references.
 */
@ExtendWith(MockitoExtension.class)
class MatrixSynapseServiceReactivationDisplayNameTest {

  @Mock private RestTemplate rest;
  private MatrixSynapseService service;

  @BeforeEach
  void setUp() {
    var config = new MatrixConfig();
    config.setApiUrl("https://matrix.example.com");
    config.setServerName("matrix.example.com");
    config.setRegistrationSharedSecret("shared-secret");
    service =
        new MatrixSynapseService(
            config, rest, rest, null, null, MatrixIdentifierRedactor.withKey(null), () -> 0L);
    // A valid cached admin token, so the test needs no admin login round trip.
    ReflectionTestUtils.setField(service, "cachedAdminToken", "admin-token");
    ReflectionTestUtils.setField(service, "adminTokenExpiry", Long.MAX_VALUE);

    when(rest.getForEntity(anyString(), eq(String.class)))
        .thenReturn(ResponseEntity.ok("{\"nonce\":\"n-1\"}"));
    when(rest.postForEntity(anyString(), any(), eq(MatrixCreateUserResponseDTO.class)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.BAD_REQUEST,
                "in use",
                HttpHeaders.EMPTY,
                "{\"errcode\":\"M_USER_IN_USE\"}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8));
    // Lenient: the technical-account cases answer this lookup differently.
    org.mockito.Mockito.lenient()
        .when(
            rest.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("deactivated", true)));
  }

  /**
   * Synapse v1.158.0 sets a display name in the admin PUT before it reactivates, and erasure
   * deletes the profile row, so a display name in the reactivation request fails on the missing row
   * (synapse/storage/databases/main/profile.py, _check_profile_size). The name therefore goes in a
   * separate call once reactivation has recreated the profile.
   */
  @Test
  void createUserId_Should_reactivateFirst_andThenPublishTheDisplayName() throws Exception {
    when(rest.exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of()));
    when(rest.exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(String.class)))
        .thenReturn(ResponseEntity.ok("{}"));

    String userId = service.createUserId("otter", "pw", "Beratung 7");

    assertThat(userId).isEqualTo("@otter:matrix.example.com");
    @SuppressWarnings("rawtypes")
    ArgumentCaptor<HttpEntity> reactivationAndPassword = ArgumentCaptor.forClass(HttpEntity.class);
    var order = org.mockito.Mockito.inOrder(rest);
    order
        .verify(rest, times(2))
        .exchange(
            any(URI.class), eq(HttpMethod.PUT), reactivationAndPassword.capture(), eq(Map.class));
    @SuppressWarnings("rawtypes")
    ArgumentCaptor<HttpEntity> nameUpdate = ArgumentCaptor.forClass(HttpEntity.class);
    order
        .verify(rest)
        .exchange(any(URI.class), eq(HttpMethod.PUT), nameUpdate.capture(), eq(String.class));
    var reactivation =
        (MatrixReactivateUserRequestDTO) reactivationAndPassword.getAllValues().get(0).getBody();
    assertThat(reactivation.isDeactivated()).isFalse();
    // The request type cannot carry a name at all, so it cannot be reintroduced by accident.
    assertThat(MatrixReactivateUserRequestDTO.class.getDeclaredFields())
        .extracting(java.lang.reflect.Field::getName)
        .containsExactly("deactivated");
    assertThat(((Map<?, ?>) nameUpdate.getValue().getBody()).get("displayname"))
        .isEqualTo("Beratung 7");
  }

  /**
   * A refused display name must not orphan the reactivated account (it would block every later
   * create for this username, askers included): the account keeps its new holder, only the alias is
   * missing.
   */
  @Test
  void createUserId_Should_keepTheReactivatedAccount_When_theDisplayNameIsRefused()
      throws Exception {
    when(rest.exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of()));
    when(rest.exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(String.class)))
        .thenReturn(ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("{}"));

    assertThat(service.createUserId("otter", "pw", "Beratung 7"))
        .isEqualTo("@otter:matrix.example.com");
  }

  @Test
  void createUserId_Should_failAndLeaveTheAccountDeactivated_When_theReactivationIsRefused() {
    when(rest.exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.BAD_REQUEST,
                "refused",
                HttpHeaders.EMPTY,
                new byte[0],
                StandardCharsets.UTF_8));

    assertThatThrownBy(() -> service.createUserId("otter", "pw", "Beratung 7"))
        .isInstanceOf(MatrixCreateUserException.class);
    // One PUT only (the refused reactivation): no password reset, no separate name update, so
    // the account stays deactivated and a retry can reactivate it again.
    verify(rest, times(1))
        .exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class));
  }

  /** A technical account (server admin, bot or support) never becomes a person's (US#1779). */
  @Test
  void createUserId_Should_refuseToReactivateATechnicalAccount() {
    when(rest.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("deactivated", true, "user_type", "bot")));

    assertThatThrownBy(() -> service.createUserId("otter", "pw", "Beratung 7"))
        .isInstanceOf(MatrixCreateUserException.class);
    verify(rest, org.mockito.Mockito.never())
        .exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class));
  }

  @Test
  void createUserId_Should_refuseToReactivateAServerAdmin() {
    when(rest.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("deactivated", true, "admin", true)));

    assertThatThrownBy(() -> service.createUserId("otter", "pw", "Beratung 7"))
        .isInstanceOf(MatrixCreateUserException.class);
    verify(rest, org.mockito.Mockito.never())
        .exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class));
  }

  /**
   * Reactivated but without the new password, nobody can log in to the account and every later
   * create for the username answers "already active". It goes back to deactivated instead.
   */
  @Test
  void createUserId_Should_deactivateAgain_When_thePasswordCannotBeSet() {
    when(rest.exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of()))
        .thenThrow(new org.springframework.web.client.ResourceAccessException("timeout"))
        .thenReturn(ResponseEntity.ok(Map.of()));

    assertThatThrownBy(() -> service.createUserId("otter", "pw", "Beratung 7"))
        .isInstanceOf(MatrixCreateUserException.class);
    @SuppressWarnings("rawtypes")
    ArgumentCaptor<HttpEntity> puts = ArgumentCaptor.forClass(HttpEntity.class);
    verify(rest, times(3))
        .exchange(any(URI.class), eq(HttpMethod.PUT), puts.capture(), eq(Map.class));
    var again = (MatrixReactivateUserRequestDTO) puts.getAllValues().get(2).getBody();
    assertThat(again.isDeactivated()).isTrue();
  }

  /** Without a name of its own the account shows its localpart, never an earlier holder's. */
  @Test
  void createUserId_Should_publishTheLocalpart_When_noDisplayNameIsGiven() throws Exception {
    when(rest.exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of()));
    when(rest.exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(String.class)))
        .thenReturn(ResponseEntity.ok("{}"));

    service.createUserId("Otter", "pw", null);

    @SuppressWarnings("rawtypes")
    ArgumentCaptor<HttpEntity> nameUpdate = ArgumentCaptor.forClass(HttpEntity.class);
    verify(rest)
        .exchange(any(URI.class), eq(HttpMethod.PUT), nameUpdate.capture(), eq(String.class));
    assertThat(((Map<?, ?>) nameUpdate.getValue().getBody()).get("displayname")).isEqualTo("otter");
  }
}
