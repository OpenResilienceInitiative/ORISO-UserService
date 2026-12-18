package de.caritas.cob.userservice.api.adapters.matrix;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.port.out.CalendarRoomMembership;
import java.net.URI;
import java.util.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Device-less, caller-scoped membership snapshots; no sync token or roster survives the request.
 */
@Component
@RequiredArgsConstructor
@Slf4j
class CalendarMatrixMembership implements CalendarRoomMembership {
  private final MatrixConfig config;
  private final RestTemplate restTemplate;
  private final MatrixSynapseService synapse;
  private final ObjectMapper json;

  @Override
  public Map<String, Set<String>> joinedMembers(String viewerMatrixId, Set<String> rooms) {
    if (rooms.isEmpty()) return Map.of();
    var result = new HashMap<String, Set<String>>();
    try {
      var token = synapse.loginAsUserAccessToken(viewerMatrixId);
      if (token == null || token.isBlank()) return Map.of();
      var headers = new HttpHeaders();
      headers.setBearerAuth(token);
      var request = new HttpEntity<Void>(headers);
      // Initial syncs can replay stale joins. Open an empty cursor and request full state since it.
      var marker = read(uri(null, List.of()), request).path("next_batch").asText("");
      if (!marker.isBlank()) readRooms(marker, rooms.stream().sorted().toList(), request, result);
    } catch (RuntimeException | JsonProcessingException failure) {
      // Exceptions and upstream bodies can contain room, account and device identifiers.
      log.warn("Calendar room membership unavailable ({})", failure.getClass().getSimpleName());
    }
    return result;
  }

  private void readRooms(
      String marker, List<String> rooms, HttpEntity<Void> request, Map<String, Set<String>> result)
      throws JsonProcessingException {
    var url = uri(marker, rooms);
    if (url.toASCIIString().length() > 7000) {
      if (rooms.size() > 1) {
        int mid = rooms.size() / 2;
        readRooms(marker, rooms.subList(0, mid), request, result);
        readRooms(marker, rooms.subList(mid, rooms.size()), request, result);
      }
      return;
    }
    var joins = read(url, request).path("rooms").path("join");
    for (var room : rooms) {
      var events = joins.path(room).path("state").path("events");
      if (!events.isArray()) continue;
      var members = new HashSet<String>();
      for (var event : events) {
        if (!"m.room.member".equals(event.path("type").asText())
            || !"join".equals(event.path("content").path("membership").asText())) continue;
        var id = event.path("state_key").asText("");
        if (id.startsWith("@") && id.indexOf(':') > 1 && !id.endsWith(":")) members.add(id);
      }
      result.put(room, Set.copyOf(members));
    }
  }

  private JsonNode read(URI uri, HttpEntity<Void> request) throws JsonProcessingException {
    var body = restTemplate.exchange(uri, HttpMethod.GET, request, String.class).getBody();
    return body == null ? json.createObjectNode() : json.readTree(body);
  }

  private URI uri(String marker, List<String> rooms) throws JsonProcessingException {
    var none = Map.of("types", List.of());
    var roomNone = Map.of("types", List.of(), "rooms", rooms);
    var state =
        marker == null
            ? roomNone
            : Map.of("types", List.of("m.room.member"), "rooms", rooms, "lazy_load_members", false);
    var room =
        Map.of(
            "rooms",
            rooms,
            "include_leave",
            false,
            "state",
            state,
            "timeline",
            Map.of("types", List.of(), "rooms", rooms, "limit", 0),
            "account_data",
            roomNone,
            "ephemeral",
            roomNone);
    var filter =
        Map.of(
            "event_fields",
            marker == null ? List.of("type") : List.of("type", "state_key", "content.membership"),
            "presence",
            none,
            "account_data",
            none,
            "room",
            room);
    var url =
        UriComponentsBuilder.fromUriString(config.getApiUrl("/_matrix/client/v3/sync"))
            .queryParam("full_state", "true")
            .queryParam("timeout", 0)
            .queryParam("set_presence", "offline")
            .queryParam("filter", "{filter}");
    var params = new HashMap<String, String>();
    params.put("filter", json.writeValueAsString(filter));
    if (marker != null) {
      url.queryParam("since", "{since}");
      params.put("since", marker);
    }
    return url.encode().buildAndExpand(params).toUri();
  }
}
