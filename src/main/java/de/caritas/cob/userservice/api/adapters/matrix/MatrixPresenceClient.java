package de.caritas.cob.userservice.api.adapters.matrix;

import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.web.client.RestTemplate;

/**
 * Reads who is active on the Matrix homeserver. {@link MatrixSynapseService} owns the admin token
 * and hands it in, so this class never logs in itself.
 */
@Slf4j
@RequiredArgsConstructor
class MatrixPresenceClient {

  private static final String ENDPOINT_PRESENCE = "/_matrix/client/r0/presence/{userId}/status";
  private static final long PRESENCE_CACHE_TTL_MS = 10_000L;

  private final MatrixConfig matrixConfig;
  private final RestTemplate restTemplate;
  private final MatrixIdentifierRedactor redactor;
  private final LongSupplier nowSupplier;

  // Short-lived, so the polled availability endpoint does not hit Synapse once per consultant on
  // every request.
  private final Map<String, CachedPresence> presenceCache = new ConcurrentHashMap<>();

  private record CachedPresence(String state, boolean available, long expiresAt) {}

  /** Presence state ("online", "unavailable", "offline"); empty when the lookup failed. */
  Optional<String> findState(String matrixUserId, String adminToken) {
    return readPresence(matrixUserId, adminToken).map(CachedPresence::state);
  }

  /**
   * The given users who are active right now. Empty when no lookup succeeded, so callers can fall
   * back; a present (possibly empty) set is an authoritative answer.
   */
  Optional<Set<String>> findAvailable(Collection<String> matrixUserIds, String adminToken) {
    if (matrixUserIds == null || matrixUserIds.isEmpty()) {
      return Optional.of(Set.of());
    }

    Set<String> available = new HashSet<>();
    int resolved = 0;
    for (String matrixUserId : matrixUserIds) {
      var presence = readPresence(matrixUserId, adminToken);
      if (presence.isEmpty()) {
        continue;
      }
      resolved++;
      if (presence.get().available()) {
        available.add(matrixUserId);
      }
    }

    log.info(
        "Matrix presence: candidates={}, resolved={}, available={}",
        matrixUserIds.size(),
        resolved,
        available.size());

    return resolved > 0 ? Optional.of(available) : Optional.empty();
  }

  private Optional<CachedPresence> readPresence(String matrixUserId, String adminToken) {
    if (matrixUserId == null || matrixUserId.isBlank()) {
      return Optional.empty();
    }

    long now = nowSupplier.getAsLong();
    CachedPresence cached = presenceCache.get(matrixUserId);
    if (cached != null && !MatrixSynapseService.isExpired(cached.expiresAt(), now)) {
      return Optional.of(cached);
    }

    try {
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_PRESENCE, Map.of("userId", matrixUserId));
      var headers = new HttpHeaders();
      headers.setBearerAuth(adminToken);
      var response =
          restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), Map.class);

      var body = response.getBody();
      if (body == null || body.get("presence") == null) {
        return Optional.empty();
      }
      String state = String.valueOf(body.get("presence"));
      boolean available =
          computeAvailable(
              state,
              Boolean.TRUE.equals(body.get("currently_active")),
              asLong(body.get("last_active_ago")));
      var presence = new CachedPresence(state, available, now + PRESENCE_CACHE_TTL_MS);
      // Cache only successful lookups; failures stay uncached so they retry next poll
      // (preserving the "every lookup failed -> fall back" semantics in callers).
      presenceCache.put(matrixUserId, presence);
      return Optional.of(presence);
    } catch (Exception ex) {
      log.warn(
          "Matrix presence lookup failed for {}: {}",
          redactor.pseudonym(matrixUserId),
          redactor.scrub(ex.getMessage()));
      return Optional.empty();
    }
  }

  /**
   * A consultant is treated as available when actively connected, or when their last Matrix
   * activity is recent enough. {@code offline} is never available, and a lingering {@code
   * online}/{@code unavailable} with stale {@code last_active_ago} is correctly excluded.
   */
  private boolean computeAvailable(String state, boolean currentlyActive, Long lastActiveAgo) {
    if ("offline".equals(state)) {
      return false;
    }
    if (currentlyActive) {
      return true;
    }
    if (lastActiveAgo != null) {
      return lastActiveAgo <= matrixConfig.getPresenceActiveThresholdMs();
    }
    // No activity timestamp from Synapse — only trust an explicit "online".
    return "online".equals(state);
  }

  private static Long asLong(Object value) {
    return value instanceof Number number ? number.longValue() : null;
  }
}
