package de.caritas.cob.userservice.api.adapters.keycloak;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import ch.qos.logback.classic.Level;
import de.caritas.cob.userservice.api.adapters.keycloak.dto.KeycloakLoginResponseDTO;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.port.out.IdentityAuthentication.SecondFactorCheck;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.testutils.LogbackCaptor;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KeycloakAuthClientTest {

  private static final String USERNAME = "testuser";
  private static final String PASSWORD = "oldP@66w0rd!";
  private static final String REFRESH_TOKEN = "s09djf0w9ejf09wsejf09wjef";

  @InjectMocks private KeycloakAuthClient keycloakAuthClient;

  @Mock private RestTemplate restTemplate;
  @Mock private AuthenticatedUser authenticatedUser;
  @Mock private IdentityClientConfig identityClientConfig;
  @Mock private ServiceTokenRenewal serviceTokenRenewal;
  private LogbackCaptor logCaptor;

  @BeforeEach
  void setUp() {
    when(identityClientConfig.getOpenIdConnectUrl(anyString()))
        .thenReturn("https://keycloak/token-or-logout");
    setField(keycloakAuthClient, "keycloakClientId", "app");
    logCaptor = LogbackCaptor.forClass(KeycloakAuthClient.class);
  }

  @AfterEach
  void tearDown() {
    logCaptor.detach();
  }

  @Test
  void loginUser_Should_ReturnResponseBody_When_KeycloakLoginSucceeds() {
    var loginResponse = new KeycloakLoginResponseDTO();
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenReturn(new ResponseEntity<>(loginResponse, HttpStatus.OK));

    assertThat(keycloakAuthClient.loginUser(USERNAME, PASSWORD), is(loginResponse));
  }

  @Test
  void loginUser_Should_ThrowBadRequest_When_KeycloakLoginFails() {
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenThrow(new RestClientResponseException("error", 500, "text", null, null, null));

    assertThrows(BadRequestException.class, () -> keycloakAuthClient.loginUser(USERNAME, PASSWORD));
  }

  @Test
  void verifyIgnoringOtp_Should_ReturnTrue_When_MissingTotpButPasswordCorrect() {
    var exception = mock(HttpClientErrorException.class);
    when(exception.getStatusCode()).thenReturn(HttpStatus.BAD_REQUEST);
    when(exception.getResponseBodyAsString())
        .thenReturn("{\"error\":\"invalid_grant\",\"error_description\":\"Missing totp\"}");
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenThrow(exception);

    assertTrue(keycloakAuthClient.verifyIgnoringOtp(USERNAME, PASSWORD));
  }

  @Test
  void verifyIgnoringOtp_Should_ReturnFalse_When_MissingTotpAppearsOutsideTheJsonContract() {
    var exception = mock(HttpClientErrorException.class);
    when(exception.getStatusCode()).thenReturn(HttpStatus.BAD_REQUEST);
    when(exception.getResponseBodyAsString())
        .thenReturn(
            "{\"error\":\"invalid_grant\",\"error_description\":\"Account disabled; Missing totp enrollment\"}");
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenThrow(exception);

    assertThat(keycloakAuthClient.verifyIgnoringOtp(USERNAME, PASSWORD), is(false));
  }

  @Test
  void verifyIgnoringOtp_ShouldDecodeEncodedUsernameBeforeKeycloakLogin() {
    var loginResponse = mock(KeycloakLoginResponseDTO.class);
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenReturn(new ResponseEntity<>(loginResponse, HttpStatus.OK));
    var encodedUsername =
        new de.caritas.cob.userservice.api.helper.UsernameTranscoder()
            .encodeUsername("blinky.fish@example.org");

    assertTrue(keycloakAuthClient.verifyIgnoringOtp(encodedUsername, PASSWORD));

    @SuppressWarnings("rawtypes")
    var requestCaptor = ArgumentCaptor.forClass(HttpEntity.class);
    verify(restTemplate, atLeastOnce())
        .postForEntity(anyString(), requestCaptor.capture(), eq(KeycloakLoginResponseDTO.class));
    @SuppressWarnings("unchecked")
    var body = (MultiValueMap<String, String>) requestCaptor.getValue().getBody();
    assertThat(body.getFirst("username"), is("blinky.fish@example.org"));
  }

  @Test
  void verifyIgnoringOtp_Should_ReturnFalse_When_OtherBadRequest() {
    var exception = mock(HttpClientErrorException.class);
    when(exception.getStatusCode()).thenReturn(HttpStatus.BAD_REQUEST);
    when(exception.getResponseBodyAsString()).thenReturn("Invalid credentials");
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenThrow(exception);

    assertThat(keycloakAuthClient.verifyIgnoringOtp(USERNAME, PASSWORD), is(false));
  }

  @Test
  void verifyIgnoringOtp_Should_ReturnTrueAndLogout_When_LoginSucceedsWithRefreshToken() {
    var loginResponse = mock(KeycloakLoginResponseDTO.class);
    when(loginResponse.getRefreshToken()).thenReturn(REFRESH_TOKEN);
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenReturn(new ResponseEntity<>(loginResponse, HttpStatus.OK));
    when(authenticatedUser.getAccessToken()).thenReturn("token");
    when(restTemplate.postForEntity(anyString(), any(), eq(Void.class)))
        .thenReturn(new ResponseEntity<>(HttpStatus.NO_CONTENT));

    assertTrue(keycloakAuthClient.verifyIgnoringOtp(USERNAME, PASSWORD));

    verify(restTemplate).postForEntity(anyString(), any(), eq(Void.class));
  }

  @Test
  void verifyIgnoringOtp_Should_ReturnTrueWithoutLogout_When_ResponseBodyIsNull() {
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenReturn(ResponseEntity.status(HttpStatus.OK).body(null));

    assertTrue(keycloakAuthClient.verifyIgnoringOtp(USERNAME, PASSWORD));

    verify(restTemplate, never()).postForEntity(anyString(), any(), eq(Void.class));
  }

  @Test
  void verifyIgnoringOtp_Should_ReturnTrueWithoutLogout_When_RefreshTokenIsNull() {
    var loginResponse = mock(KeycloakLoginResponseDTO.class);
    when(loginResponse.getRefreshToken()).thenReturn(null);
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenReturn(new ResponseEntity<>(loginResponse, HttpStatus.OK));

    assertTrue(keycloakAuthClient.verifyIgnoringOtp(USERNAME, PASSWORD));

    verify(restTemplate, never()).postForEntity(anyString(), any(), eq(Void.class));
  }

  @Test
  void logoutUser_Should_ReturnTrue_When_KeycloakReturnsNoContent() {
    when(authenticatedUser.getAccessToken()).thenReturn("token");
    when(restTemplate.postForEntity(anyString(), any(), eq(Void.class)))
        .thenReturn(new ResponseEntity<>(HttpStatus.NO_CONTENT));

    assertTrue(keycloakAuthClient.logoutUser(REFRESH_TOKEN));
  }

  @Test
  void logoutUser_Should_ReturnFalseAndLogError_When_KeycloakReturnsUnexpectedStatus() {
    when(authenticatedUser.getAccessToken()).thenReturn("token");
    when(restTemplate.postForEntity(anyString(), any(), eq(Void.class)))
        .thenReturn(new ResponseEntity<>(HttpStatus.BAD_REQUEST));

    assertThat(keycloakAuthClient.logoutUser(REFRESH_TOKEN), is(false));
    assertTrue(logCaptor.contains(Level.ERROR, "Keycloak error: Could not log out user"));
  }

  @Test
  void logoutUser_Should_ReturnFalseAndLogError_When_KeycloakLogoutThrowsException() {
    when(authenticatedUser.getAccessToken()).thenReturn("token");
    when(restTemplate.postForEntity(anyString(), any(), eq(Void.class)))
        .thenThrow(new RestClientException("keycloak unavailable"));

    assertThat(keycloakAuthClient.logoutUser(REFRESH_TOKEN), is(false));
    assertTrue(logCaptor.contains(Level.ERROR, "Keycloak error: Could not log out user"));
  }

  @Test
  void verifyWithOtp_Should_ReturnTrueAndLogout_When_LoginWithOtpSucceeds() {
    var loginResponse = new KeycloakLoginResponseDTO();
    loginResponse.setRefreshToken(REFRESH_TOKEN);
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenReturn(ResponseEntity.ok(loginResponse));
    when(restTemplate.postForEntity(anyString(), any(), eq(Void.class)))
        .thenReturn(ResponseEntity.noContent().build());

    assertTrue(keycloakAuthClient.verifyWithOtp(USERNAME, PASSWORD, "123456"));
  }

  @Test
  void verifyWithOtp_Should_ReturnFalse_When_LoginIsRejected() {
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenThrow(new HttpClientErrorException(HttpStatus.UNAUTHORIZED));

    assertThat(keycloakAuthClient.verifyWithOtp(USERNAME, PASSWORD, "123456"), is(false));
  }

  @Test
  void verifyWithOtp_Should_ReturnFalse_When_OtpIsMissingOrWrong() {
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenThrow(
            HttpClientErrorException.create(
                HttpStatus.BAD_REQUEST,
                "Bad Request",
                org.springframework.http.HttpHeaders.EMPTY,
                "{\"error_description\":\"Missing totp\"}".getBytes(),
                null));

    assertThat(keycloakAuthClient.verifyWithOtp(USERNAME, PASSWORD, ""), is(false));
  }

  @Test
  void verifyWithOtp_Should_ReturnFalse_When_KeycloakFails() {
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenThrow(new HttpServerErrorException(HttpStatus.INTERNAL_SERVER_ERROR));

    assertThat(keycloakAuthClient.verifyWithOtp(USERNAME, PASSWORD, "123456"), is(false));
  }

  @Test
  @SuppressWarnings("unchecked")
  void verifyPasswordAndOtp_Should_SendCodeAndLogOut_When_KeycloakAcceptsBoth() {
    var loginResponse = new KeycloakLoginResponseDTO();
    loginResponse.setRefreshToken(REFRESH_TOKEN);
    var request = ArgumentCaptor.forClass(HttpEntity.class);
    when(restTemplate.postForEntity(
            anyString(), request.capture(), eq(KeycloakLoginResponseDTO.class)))
        .thenReturn(ResponseEntity.ok(loginResponse));
    when(restTemplate.postForEntity(anyString(), any(), eq(Void.class)))
        .thenReturn(ResponseEntity.noContent().build());

    assertThat(
        keycloakAuthClient.verifyPasswordAndOtp(USERNAME, PASSWORD, "123456"),
        is(SecondFactorCheck.VERIFIED));

    var form = (MultiValueMap<String, String>) request.getValue().getBody();
    assertThat(form.getFirst("otp"), is("123456"));
    verify(restTemplate).postForEntity(anyString(), any(), eq(Void.class));
  }

  @Test
  void verifyPasswordAndOtp_Should_ReportRejected_When_PasswordOrCodeIsWrong() {
    givenTokenEndpointAnswers(
        HttpStatus.UNAUTHORIZED,
        "{\"error\":\"invalid_grant\",\"error_description\":\"Invalid user credentials\"}");

    assertThat(
        keycloakAuthClient.verifyPasswordAndOtp(USERNAME, PASSWORD, "123456"),
        is(SecondFactorCheck.REJECTED));
    verify(restTemplate, never()).postForEntity(anyString(), any(), eq(Void.class));
  }

  @Test
  void verifyPasswordAndOtp_Should_ReportCodeSent_When_EmailFactorIsChallenged() {
    givenTokenEndpointAnswers(
        HttpStatus.BAD_REQUEST,
        "{\"error\":\"invalid_grant\",\"error_description\":\"Missing totp\","
            + "\"otpType\":\"EMAIL\",\"resendAvailableInSeconds\":60}");

    assertThat(
        keycloakAuthClient.verifyPasswordAndOtp(USERNAME, PASSWORD, ""),
        is(SecondFactorCheck.CODE_SENT));
  }

  @Test
  void verifyPasswordAndOtp_Should_ReportRejected_When_AppFactorCodeIsMissing() {
    givenTokenEndpointAnswers(
        HttpStatus.BAD_REQUEST,
        "{\"error\":\"invalid_grant\",\"error_description\":\"Missing totp\","
            + "\"otpType\":\"APP\"}");

    assertThat(
        keycloakAuthClient.verifyPasswordAndOtp(USERNAME, PASSWORD, ""),
        is(SecondFactorCheck.REJECTED));
  }

  @Test
  void verifyPasswordAndOtp_Should_ReportRejected_When_EmailMarkerComesWithAnotherError() {
    givenTokenEndpointAnswers(
        HttpStatus.BAD_REQUEST,
        "{\"error\":\"invalid_grant\",\"error_description\":\"Invalid code\","
            + "\"otpType\":\"EMAIL\"}");

    assertThat(
        keycloakAuthClient.verifyPasswordAndOtp(USERNAME, PASSWORD, ""),
        is(SecondFactorCheck.REJECTED));
  }

  @Test
  void verifyPasswordAndOtp_Should_ReportTooManyAttempts_When_KeycloakLocksTheFactor() {
    givenTokenEndpointAnswers(
        HttpStatus.TOO_MANY_REQUESTS,
        "{\"error\":\"invalid_grant\","
            + "\"error_description\":\"Maximal number of failed attempts reached\","
            + "\"otpType\":\"EMAIL\"}");

    assertThat(
        keycloakAuthClient.verifyPasswordAndOtp(USERNAME, PASSWORD, "123456"),
        is(SecondFactorCheck.TOO_MANY_ATTEMPTS));
  }

  @Test
  void verifyPasswordAndOtp_Should_Propagate_When_KeycloakFails() {
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenThrow(new HttpServerErrorException(HttpStatus.INTERNAL_SERVER_ERROR));

    assertThrows(
        HttpServerErrorException.class,
        () -> keycloakAuthClient.verifyPasswordAndOtp(USERNAME, PASSWORD, "123456"));
  }

  private void givenTokenEndpointAnswers(HttpStatus status, String body) {
    when(restTemplate.postForEntity(anyString(), any(), eq(KeycloakLoginResponseDTO.class)))
        .thenThrow(
            HttpClientErrorException.create(
                status,
                status.getReasonPhrase(),
                org.springframework.http.HttpHeaders.EMPTY,
                body.getBytes(),
                null));
  }
}
