package de.caritas.cob.userservice.api.config.observability;

import io.micrometer.common.KeyValue;
import org.springframework.http.server.observation.DefaultServerRequestObservationConvention;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.stereotype.Component;

/** Keeps the concrete request path out of spans; the {@code uri} tag still names the route. */
@Component
final class BoundedServerRequestObservationConvention
    extends DefaultServerRequestObservationConvention {

  private static final KeyValue HTTP_URL = KeyValue.of("http.url", "redacted");

  @Override
  protected KeyValue httpUrl(ServerRequestObservationContext context) {
    return HTTP_URL;
  }
}
