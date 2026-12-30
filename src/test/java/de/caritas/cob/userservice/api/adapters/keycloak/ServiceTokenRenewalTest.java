package de.caritas.cob.userservice.api.adapters.keycloak;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.sun.net.httpserver.HttpServer;
import de.caritas.cob.userservice.api.config.auth.IdentityConfig;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

/**
 * Real HTTP on both sides: a token endpoint and a service that rejects tokens it no longer takes.
 */
class ServiceTokenRenewalTest {

  private final AtomicInteger logins = new AtomicInteger();
  private final List<String> received = new ArrayList<>();
  private String acceptedToken = "service-token-1";
  private boolean tokenEndpointDown;

  private HttpServer server;
  private String base;
  private RestTemplate http;
  private KeycloakAuthClient authentication;

  @BeforeEach
  void setup() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/token",
        exchange -> {
          exchange.getRequestBody().readAllBytes();
          if (tokenEndpointDown) {
            exchange.sendResponseHeaders(503, -1);
          } else {
            var body =
                ("{\"access_token\":\"service-token-"
                        + logins.incrementAndGet()
                        + "\",\"expires_in\":300}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
          }
          exchange.close();
        });
    server.createContext(
        "/service",
        exchange -> {
          var bearer = exchange.getRequestHeaders().getFirst("Authorization");
          var sent = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          received.add(bearer + " " + sent);
          exchange.sendResponseHeaders(("Bearer " + acceptedToken).equals(bearer) ? 204 : 401, -1);
          exchange.close();
        });
    server.start();
    base = "http://127.0.0.1:" + server.getAddress().getPort();

    var renewal = new ServiceTokenRenewal();
    var config = new IdentityConfig();
    config.setOpenidConnectUrl(base);
    authentication =
        new KeycloakAuthClient(new RestTemplate(), mock(AuthenticatedUser.class), config, renewal);
    ReflectionTestUtils.setField(authentication, "keycloakClientId", "app");
    http = new RestTemplate();
    http.getInterceptors().add(renewal);
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  @Test
  void aRejectedServiceTokenIsRenewedOnceAndTheCallIsSentAgainWithTheSameBody() {
    var token = login();
    acceptedToken = "service-token-2";

    var response = post(token, "payload");

    assertThat(response).isEqualTo(204);
    assertThat(received)
        .containsExactly("Bearer service-token-1 payload", "Bearer service-token-2 payload");
    assertThat(logins.get()).isEqualTo(2);
  }

  @Test
  void aSecondRejectionReachesTheCallerWithoutAnotherRenewal() {
    var token = login();
    acceptedToken = "none";

    assertThatThrownBy(() -> post(token, "payload"))
        .isInstanceOf(HttpClientErrorException.Unauthorized.class);

    assertThat(received).hasSize(2);
    assertThat(logins.get()).isEqualTo(2);
  }

  @Test
  void aTokenTheServiceDidNotIssueIsNeverExchanged() {
    assertThatThrownBy(() -> post("token-of-a-logged-in-person", "payload"))
        .isInstanceOf(HttpClientErrorException.Unauthorized.class);

    assertThat(received).hasSize(1);
    assertThat(logins.get()).isZero();
  }

  @Test
  void theOriginalRejectionReachesTheCallerWhenNoNewTokenCanBeHad() {
    var token = login();
    acceptedToken = "none";
    tokenEndpointDown = true;

    assertThatThrownBy(() -> post(token, "payload"))
        .isInstanceOf(HttpClientErrorException.Unauthorized.class);

    assertThat(received).hasSize(1);
  }

  private String login() {
    return authentication.loginService("backend-technical", "synthetic-secret").getAccessToken();
  }

  private int post(String token, String body) {
    var headers = new HttpHeaders();
    headers.setBearerAuth(token);
    return http.exchange(
            base + "/service", HttpMethod.POST, new HttpEntity<>(body, headers), Void.class)
        .getStatusCode()
        .value();
  }
}
