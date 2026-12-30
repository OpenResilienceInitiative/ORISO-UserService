package de.caritas.cob.userservice.api.adapters.keycloak;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;

/**
 * The one place that renews a rejected service token (#1068). Whoever issues a service token says
 * here how to get another one; a request carrying that token and answered with 401 is sent once
 * more with a new token. Call sites have no renewal logic of their own.
 *
 * <p>Only tokens this service issued to itself are remembered, so a logged-in person's token is
 * never exchanged. The request is repeated as it was, writes included: a 401 normally means the
 * receiver refused it up front. A receiver that answers 401 only after it has changed something
 * must make that change safe to repeat, as the ID reservations do.
 */
@Component
@Slf4j
public class ServiceTokenRenewal implements ClientHttpRequestInterceptor {

  /** Enough for every token in flight; an evicted one only loses its renewal. */
  private static final int REMEMBERED_TOKENS = 512;

  private static final String BEARER = "Bearer ";

  private final Map<String, Supplier<String>> renewals =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Supplier<String>> eldest) {
          return size() > REMEMBERED_TOKENS;
        }
      };

  /** A later registration for the same token wins, so a stricter issuer can take over. */
  public synchronized void remember(String token, Supplier<String> renewal) {
    renewals.put(token, renewal);
  }

  private synchronized Supplier<String> renewalFor(String authorization) {
    return authorization != null && authorization.startsWith(BEARER)
        ? renewals.get(authorization.substring(BEARER.length()))
        : null;
  }

  @Override
  public ClientHttpResponse intercept(
      HttpRequest request, byte[] body, ClientHttpRequestExecution execution) throws IOException {
    var response = execution.execute(request, body);
    if (response.getStatusCode().value() != HttpStatus.UNAUTHORIZED.value()) {
      return response;
    }
    var renewal = renewalFor(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
    if (renewal == null) {
      return response;
    }
    String renewed;
    try {
      renewed = renewal.get();
    } catch (RuntimeException failure) {
      // The provider's failure text can carry credentials; the caller gets the original 401.
      log.warn("Could not renew a rejected service token ({})", failure.getClass().getSimpleName());
      return response;
    }
    response.close();
    log.info("Renewed a rejected service token, sending {} again", request.getMethod());
    request.getHeaders().setBearerAuth(renewed);
    return execution.execute(request, body);
  }
}
