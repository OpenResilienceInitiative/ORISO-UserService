package de.caritas.cob.userservice.api.adapters.matrix;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.port.out.MatrixPictureLookup;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

/** Reads single messages and media records through the Synapse admin API; keeps nothing. */
@Component
@RequiredArgsConstructor
@Slf4j
class MatrixPictureLookupClient implements MatrixPictureLookup {

  private static final String ENDPOINT_EVENT = "/_synapse/admin/v1/fetch_event/{eventId}";
  private static final String ENDPOINT_MEDIA = "/_synapse/admin/v1/media/{server}/{mediaId}";
  private static final Pattern EVENT_ID = Pattern.compile("\\$[A-Za-z0-9._~=+/:-]{1,254}");
  private static final Pattern CONTENT_URI =
      Pattern.compile("mxc://([A-Za-z0-9.:\\[\\]-]{1,255})/([A-Za-z0-9_-]{1,255})");
  private static final Set<String> MESSAGE_TYPES = Set.of("m.room.encrypted", "m.room.message");

  private final MatrixConfig config;
  private final RestTemplate restTemplate;
  private final MatrixSynapseService synapse;
  private final ObjectMapper json;

  @Override
  public Optional<SentMessage> findMessage(String eventId) {
    if (eventId == null || !EVENT_ID.matcher(eventId).matches()) {
      return Optional.empty();
    }
    return read(ENDPOINT_EVENT, Map.of("eventId", eventId))
        .map(body -> body.path("event"))
        .filter(event -> MESSAGE_TYPES.contains(event.path("type").asText("")))
        // A state event of the same type is no message.
        .filter(event -> !event.has("state_key"))
        .filter(event -> event.path("origin_server_ts").isIntegralNumber())
        .map(
            event ->
                new SentMessage(
                    event.path("room_id").asText(""),
                    event.path("sender").asText(""),
                    Instant.ofEpochMilli(event.path("origin_server_ts").longValue())))
        .filter(message -> !message.roomId().isBlank() && !message.sender().isBlank());
  }

  @Override
  public Optional<String> findUploader(String contentUri) {
    var uri = CONTENT_URI.matcher(contentUri == null ? "" : contentUri);
    // The uploader is only known for files of our own server.
    if (!uri.matches() || !uri.group(1).equals(config.getServerName())) {
      return Optional.empty();
    }
    return read(ENDPOINT_MEDIA, Map.of("server", uri.group(1), "mediaId", uri.group(2)))
        // textValue: a JSON null must not become the text "null".
        .map(body -> body.path("media_info").path("user_id").textValue())
        .filter(uploader -> !uploader.isBlank());
  }

  private Optional<JsonNode> read(String endpoint, Map<String, String> variables) {
    try {
      var token = synapse.getAdminToken();
      if (token == null || token.isBlank()) {
        return Optional.empty();
      }
      var headers = new HttpHeaders();
      headers.setBearerAuth(token);
      var url = MatrixUrlBuilder.buildUrl(config, endpoint, variables);
      var body =
          restTemplate
              .exchange(url, HttpMethod.GET, new HttpEntity<Void>(headers), String.class)
              .getBody();
      return body == null ? Optional.empty() : Optional.ofNullable(json.readTree(body));
    } catch (Exception failure) {
      // Exceptions and upstream bodies can contain room, account and media identifiers.
      log.warn("Matrix picture lookup unavailable ({})", failure.getClass().getSimpleName());
      return Optional.empty();
    }
  }
}
