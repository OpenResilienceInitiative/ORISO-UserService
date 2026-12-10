package de.caritas.cob.userservice.api.adapters.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateUserResponseDTO;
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
 * carry the new counsellor's public display name, not none.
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
    when(rest.exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of("deactivated", true)));
    when(rest.exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(Map.of()));
  }

  @Test
  void createUserId_Should_publishTheDisplayName_When_aReleasedUsernameIsReactivated()
      throws Exception {
    when(rest.exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(String.class)))
        .thenReturn(ResponseEntity.ok("{}"));

    String userId = service.createUserId("otter", "pw", "Beratung 7");

    assertThat(userId).isEqualTo("@otter:matrix.example.com");
    @SuppressWarnings("rawtypes")
    ArgumentCaptor<HttpEntity> request = ArgumentCaptor.forClass(HttpEntity.class);
    verify(rest).exchange(any(URI.class), eq(HttpMethod.PUT), request.capture(), eq(String.class));
    assertThat(((Map<?, ?>) request.getValue().getBody()).get("displayname"))
        .isEqualTo("Beratung 7");
  }

  @Test
  void createUserId_Should_fail_When_theReactivatedAccountsDisplayNameCannotBeSet() {
    when(rest.exchange(any(URI.class), eq(HttpMethod.PUT), any(HttpEntity.class), eq(String.class)))
        .thenReturn(ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("{}"));

    assertThatThrownBy(() -> service.createUserId("otter", "pw", "Beratung 7"))
        .isInstanceOf(MatrixCreateUserException.class);
  }
}
