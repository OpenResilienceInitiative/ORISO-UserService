package de.caritas.cob.userservice.api.adapters.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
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
 * US#1779: the chat account repair never reactivates. It needs to tell a deactivated account (needs
 * an administrator) from a chat server that is unavailable (retry later).
 */
@ExtendWith(MockitoExtension.class)
class MatrixSynapseServiceDeactivatedAccountTest {

  @Mock private RestTemplate rest;
  private MatrixSynapseService service;

  @BeforeEach
  void setUp() {
    var config = new MatrixConfig();
    config.setAdminUsername("oriso-admin");
    config.setApiUrl("https://matrix.example.com");
    config.setServerName("matrix.example.com");
    service =
        new MatrixSynapseService(
            config, rest, rest, null, null, MatrixIdentifierRedactor.withKey(null), () -> 0L);
    ReflectionTestUtils.setField(service, "cachedAdminToken", "admin-token");
    ReflectionTestUtils.setField(service, "adminTokenExpiry", Long.MAX_VALUE);
  }

  private void adminViewAnswers(ResponseEntity<Map> answer) {
    when(rest.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(answer);
  }

  @Test
  void isDeactivated_Should_beTrue_When_theHomeserverHoldsADeactivatedAccount() {
    adminViewAnswers(ResponseEntity.ok(Map.of("deactivated", true)));

    assertThat(service.isDeactivated("otter")).isTrue();
  }

  @Test
  void isDeactivated_Should_beFalse_When_theAccountIsActive() {
    adminViewAnswers(ResponseEntity.ok(Map.of("deactivated", false)));

    assertThat(service.isDeactivated("otter")).isFalse();
  }

  @Test
  void isDeactivated_Should_beFalse_When_thereIsNoAccount() {
    when(rest.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.NOT_FOUND,
                "not found",
                HttpHeaders.EMPTY,
                "{}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8));

    assertThat(service.isDeactivated("otter")).isFalse();
  }

  /** Unknown is not deactivated: the caller then treats it as transient and retries. */
  @Test
  void isDeactivated_Should_beFalse_When_theLookupFails() {
    when(rest.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new org.springframework.web.client.ResourceAccessException("down"));

    assertThat(service.isDeactivated("otter")).isFalse();
  }

  @Test
  void isDeactivated_Should_beFalse_When_theLocalpartIsBlank() {
    assertThat(service.isDeactivated(" ")).isFalse();
  }

  // --- isTechnicalAccount: a repair must never adopt a technical account (US#1779) ---

  @Test
  void isTechnicalAccount_Should_beTrue_ForTheAdminThisServiceLogsInAs_WithoutAskingTheServer() {
    assertThat(service.isTechnicalAccount("@Oriso-Admin:matrix.example.com")).isTrue();
    verifyNoInteractions(rest);
  }

  @Test
  void isTechnicalAccount_Should_beTrue_ForAServerAdmin() {
    adminViewAnswers(ResponseEntity.ok(Map.of("admin", true)));

    assertThat(service.isTechnicalAccount("@otter:matrix.example.com")).isTrue();
  }

  @Test
  void isTechnicalAccount_Should_beTrue_ForABotOrSupportAccount() {
    adminViewAnswers(ResponseEntity.ok(Map.of("admin", false, "user_type", "bot")));

    assertThat(service.isTechnicalAccount("@otter:matrix.example.com")).isTrue();
  }

  @Test
  void isTechnicalAccount_Should_beFalse_ForAPersonsAccount() {
    var person = new java.util.HashMap<String, Object>();
    person.put("admin", false);
    person.put("user_type", null);
    adminViewAnswers(ResponseEntity.ok(person));

    assertThat(service.isTechnicalAccount("@otter:matrix.example.com")).isFalse();
  }

  @Test
  void isTechnicalAccount_Should_fail_When_theLookupFails() {
    when(rest.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new org.springframework.web.client.ResourceAccessException("down"));

    assertThatThrownBy(() -> service.isTechnicalAccount("@otter:matrix.example.com"))
        .isInstanceOf(IllegalStateException.class);
  }
}
