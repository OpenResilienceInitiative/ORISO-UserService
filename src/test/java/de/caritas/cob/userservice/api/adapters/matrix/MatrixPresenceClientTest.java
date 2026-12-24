package de.caritas.cob.userservice.api.adapters.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

class MatrixPresenceClientTest {

  private static final String USER = "@counsellor:matrix.example.com";
  private static final String TOKEN = "admin-token";

  private final RestTemplate restTemplate = mock(RestTemplate.class);
  private final MatrixConfig matrixConfig = new MatrixConfig();
  private final AtomicLong now = new AtomicLong(1_000L);
  private MatrixPresenceClient client;

  @BeforeEach
  void setUp() {
    matrixConfig.setApiUrl("https://matrix.example.com");
    matrixConfig.setPresenceActiveThresholdMs(300_000L);
    client =
        new MatrixPresenceClient(
            matrixConfig, restTemplate, MatrixIdentifierRedactor.withKey("test-secret"), now::get);
  }

  @ParameterizedTest
  @CsvSource({
    "online, true, 999999, true",
    "unavailable, true, , true",
    "online, false, 300000, true",
    "online, false, 300001, false",
    "unavailable, false, 1, true",
    "unavailable, false, , false",
    "online, false, , true",
    "offline, true, 1, false"
  })
  void availabilityFollowsActivityAndNotOnlyTheState(
      String state, boolean active, Long lastActiveAgo, boolean available) {
    var body = new java.util.HashMap<String, Object>();
    body.put("presence", state);
    body.put("currently_active", active);
    body.put("last_active_ago", lastActiveAgo);
    answerWith(body);

    assertThat(client.findAvailable(List.of(USER), TOKEN))
        .contains(available ? Set.of(USER) : Set.of());
  }

  @Test
  void asksWithTheGivenTokenForTheEncodedUser() {
    answerWith(Map.of("presence", "online"));

    assertThat(client.findState(USER, TOKEN)).contains("online");

    var uri = ArgumentCaptor.forClass(URI.class);
    @SuppressWarnings("unchecked")
    ArgumentCaptor<HttpEntity<Void>> request = ArgumentCaptor.forClass(HttpEntity.class);
    verify(restTemplate)
        .exchange(uri.capture(), eq(HttpMethod.GET), request.capture(), eq(Map.class));
    assertThat(uri.getValue())
        .hasToString(
            "https://matrix.example.com/_matrix/client/r0/presence/"
                + "%40counsellor%3Amatrix.example.com/status");
    assertThat(request.getValue().getHeaders().getFirst(HttpHeaders.AUTHORIZATION))
        .isEqualTo("Bearer " + TOKEN);
  }

  @Test
  void anAnswerIsReusedForTenSecondsOnly() {
    answerWith(Map.of("presence", "online"));

    client.findState(USER, TOKEN);
    now.addAndGet(9_999L);
    client.findState(USER, TOKEN);
    verifyLookups(1);

    now.addAndGet(1L);
    client.findState(USER, TOKEN);
    verifyLookups(2);
  }

  @Test
  void aFailedLookupIsNotRemembered() {
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new IllegalStateException("down"))
        .thenReturn(ResponseEntity.ok(Map.of("presence", "online")));

    assertThat(client.findAvailable(List.of(USER), TOKEN)).isEmpty();
    assertThat(client.findAvailable(List.of(USER), TOKEN)).contains(Set.of(USER));
  }

  @Test
  void anAnswerWithoutPresenceCountsAsUnknown() {
    answerWith(Map.of());

    assertThat(client.findState(USER, TOKEN)).isEmpty();
    assertThat(client.findAvailable(List.of(USER), TOKEN)).isEmpty();
  }

  @Test
  void blankUsersAreNeverLookedUp() {
    assertThat(client.findAvailable(Arrays.asList(null, " "), TOKEN)).isEmpty();
    assertThat(client.findAvailable(List.of(), TOKEN)).contains(Set.of());
    assertThat(client.findAvailable(null, TOKEN)).contains(Set.of());
    verifyNoInteractions(restTemplate);
  }

  private void answerWith(Map<String, Object> body) {
    when(restTemplate.exchange(
            any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(ResponseEntity.ok(body));
  }

  private void verifyLookups(int count) {
    verify(restTemplate, times(count))
        .exchange(any(URI.class), eq(HttpMethod.GET), any(HttpEntity.class), eq(Map.class));
  }
}
