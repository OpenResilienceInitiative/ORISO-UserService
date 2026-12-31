package de.caritas.cob.userservice.api.adapters.matrix;

import static org.springframework.util.StringUtils.hasText;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateRoomRequestDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateRoomResponseDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixInviteUserRequestDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixInviteUserResponseDTO;
import de.caritas.cob.userservice.api.config.observability.LiveChatDiagnosticMetrics;
import de.caritas.cob.userservice.api.config.observability.LiveChatDiagnosticMetrics.Outcome;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateRoomException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateRoomRateLimitedException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixInviteRateLimitedException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixInviteUserException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixJoinRateLimitedException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixJoinTemporarilyUnavailableException;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

@Slf4j
@Service
@RequiredArgsConstructor
public class MatrixRoomClient {

  private static final String ENDPOINT_CREATE_ROOM = "/_matrix/client/r0/createRoom";
  private static final String ROOM_CREATE_EVENT = "m.room.create";
  private static final String SUPPORT_ROOM_ORIGIN_NONCE = "org.oriso.support.origin_nonce";
  private static final String POWER_LEVELS_EVENT = "m.room.power_levels";
  private static final String ROOM_ENCRYPTION_EVENT_TYPE = "m.room.encryption";
  private static final String MEGOLM_ALGORITHM = "m.megolm.v1.aes-sha2";
  private static final String ENDPOINT_INVITE_USER = "/_matrix/client/r0/rooms/{roomId}/invite";
  private static final String ENDPOINT_JOIN_ROOM = "/_matrix/client/r0/rooms/{roomId}/join";
  private static final String ENDPOINT_LEAVE_ROOM = "/_matrix/client/r0/rooms/{roomId}/leave";
  private static final String ENDPOINT_BAN_ROOM = "/_matrix/client/r0/rooms/{roomId}/ban";
  private static final String ENDPOINT_UNBAN_ROOM = "/_matrix/client/r0/rooms/{roomId}/unban";
  private static final String ENDPOINT_POWER_LEVELS =
      "/_matrix/client/r0/rooms/{roomId}/state/m.room.power_levels";
  private static final String ENDPOINT_MEMBERSHIP =
      "/_matrix/client/r0/rooms/{roomId}/state/m.room.member/{userId}";
  private static final String ENDPOINT_ADMIN_JOIN = "/_synapse/admin/v1/join/{roomId}";
  private static final String ENDPOINT_ADMIN_MAKE_ROOM_ADMIN =
      "/_synapse/admin/v1/rooms/{roomId}/make_room_admin";
  private static final int MEMBERS_ONLY_INVITE_LEVEL = 100;

  /** The room event that blurs a passage of a message (ORISO-Frontend#2229); position only. */
  static final String PASSAGE_BLUR_EVENT = "org.oriso.passage_blur";

  /** The Matrix moderator level: room moderators hold it, advice seekers and supervisors do not. */
  static final int MODERATOR_POWER_LEVEL = 50;

  private static final int INVITE_USER_MAX_ATTEMPTS = 3;
  private static final long DEFAULT_INVITE_RETRY_DELAY_MS = 1000L;
  private static final String CREATE_FAILURE = "Could not create room in Matrix";
  private static final String INVITE_FAILURE = "Could not invite user to room in Matrix";
  private static final String ALREADY_IN_ROOM = "already in the room";
  private static final String ALREADY_INVITED = "already invited";
  // Invites can run under a session row lock; a server-chosen delay must not hold it for long.
  static final long MAX_INVITE_RETRY_DELAY_MS = 2000L;
  private static final Pattern RETRY_AFTER_MS_PATTERN =
      Pattern.compile("\"retry_after_ms\"\\s*:\\s*(\\d+)");

  private final MatrixConfig matrixConfig;
  private final RestTemplate restTemplate;
  private final LiveChatDiagnosticMetrics diagnosticMetrics;
  private final MatrixIdentifierRedactor redactor;

  private static final String ENDPOINT_ROOM_STATE = "/_matrix/client/v3/rooms/{roomId}/state";
  private static final String ENDPOINT_ROOM_JOIN_RULES = ENDPOINT_ROOM_STATE + "/m.room.join_rules";
  private static final long MAX_SAFE_POWER = 9007199254740991L;
  private static final java.util.Set<String> CLOSED_CONTENT_EVENTS =
      java.util.Set.of(
          "m.room.message",
          "m.room.encrypted",
          "m.reaction",
          "m.room.redaction",
          "m.call.member",
          "org.matrix.msc3401.call.member",
          "org.oriso.call.invite",
          "m.call.invite",
          "m.call.answer",
          "m.call.candidates",
          "m.call.hangup",
          "m.call.reject",
          "m.call.select_answer",
          "m.call.negotiate",
          "m.call.replaces",
          "m.call.sdp_stream_metadata_changed",
          "m.call.notify");

  /** Verify a bounded technical-operator closure without changing any person's privileges. */
  public boolean closeRoomForMessagesVerified(
      String roomId, String operatorUserId, String accessToken) {
    if (roomId == null
        || roomId.isBlank()
        || operatorUserId == null
        || operatorUserId.isBlank()
        || accessToken == null
        || accessToken.isBlank()) return false;
    String stage = "identity";
    try {
      var headers = getClientHttpHeaders(accessToken);
      headers.setContentType(MediaType.APPLICATION_JSON);
      var identity =
          restTemplate
              .exchange(
                  buildUrl("/_matrix/client/v3/account/whoami"),
                  HttpMethod.GET,
                  new HttpEntity<>(headers),
                  Map.class)
              .getBody();
      if (identity == null || !operatorUserId.equals(identity.get("user_id"))) return false;
      stage = "initial-state";
      var before = closureState(roomId, operatorUserId, headers);
      // highestOtherPower is bounded by MAX_SAFE_POWER, so this cannot overflow.
      long threshold = before.highestOtherPower() + 1L;
      if (threshold > MAX_SAFE_POWER) return false;
      var updated = new HashMap<String, Object>(before.power());
      var events = new HashMap<String, Object>(objectMap(updated.get("events")));
      var protectedEvents = new java.util.HashSet<>(CLOSED_CONTENT_EVENTS);
      events.keySet().stream()
          .filter(MatrixRoomClient::isCallContent)
          .forEach(protectedEvents::add);
      // Any other explicit override another member can still use (m.sticker, polls, ...) would
      // bypass events_default. Room state (m.room.*) keeps its own moderation levels.
      for (var entry : events.entrySet()) {
        if (!entry.getKey().startsWith("m.room.")
            && power(events, entry.getKey(), 0, before.version()) <= before.highestOtherPower())
          protectedEvents.add(entry.getKey());
      }
      long defaultRequired = power(updated, "events_default", 0, before.version());
      threshold = Math.max(threshold, defaultRequired);
      for (String type : protectedEvents) {
        threshold = Math.max(threshold, power(events, type, 0, before.version()));
      }
      if (!before.infiniteOperator() && threshold > before.operatorPower()) return false;
      long powerEventRequired =
          power(
              events,
              POWER_LEVELS_EVENT,
              power(updated, "state_default", 50, before.version()),
              before.version());
      if (!before.infiniteOperator() && powerEventRequired > before.operatorPower()) return false;
      updated.put("events_default", threshold);
      for (String type : protectedEvents) events.put(type, threshold);
      // Another member able to write power levels could add a new low content type afterwards.
      events.put(POWER_LEVELS_EVENT, Math.max(threshold, powerEventRequired));
      updated.put("events", events);
      stage = "write";
      restTemplate.exchange(
          buildUrl(ENDPOINT_POWER_LEVELS, Map.of("roomId", roomId)),
          HttpMethod.PUT,
          new HttpEntity<>(updated, headers),
          Map.class);
      stage = "readback";
      var after = closureState(roomId, operatorUserId, headers);
      // Independent state readback must preserve identity/power facts and certify every write kind.
      if (before.version() != after.version()
          || !before.creators().equals(after.creators())
          || !objectMap(before.power().get("users")).equals(objectMap(after.power().get("users")))
          || !java.util.Objects.equals(
              before.power().get("users_default"), after.power().get("users_default")))
        return false;
      long blockedAbove = Math.max(before.highestOtherPower(), after.highestOtherPower());
      if (power(after.power(), "events_default", 0, after.version()) <= blockedAbove) return false;
      var actualEvents = objectMap(after.power().get("events"));
      protectedEvents.addAll(
          actualEvents.keySet().stream()
              .filter(type -> isCallContent(type) || !type.startsWith("m.room."))
              .toList());
      for (String type : protectedEvents) {
        long fallback =
            type.equals("m.call.member") || type.equals("org.matrix.msc3401.call.member")
                ? power(after.power(), "state_default", 50, after.version())
                : power(after.power(), "events_default", 0, after.version());
        if (power(actualEvents, type, fallback, after.version()) <= blockedAbove) return false;
      }
      long powerEventAfter =
          power(
              actualEvents,
              POWER_LEVELS_EVENT,
              power(after.power(), "state_default", 50, after.version()),
              after.version());
      return powerEventAfter > blockedAbove;
    } catch (RuntimeException ex) {
      // Provider bodies and credentials are deliberately excluded from diagnostic logging.
      log.warn(
          "Matrix enquiry closure could not be verified: stage={}, failure={}",
          stage,
          ex.getClass().getSimpleName());
      return false;
    }
  }

  private record ClosureState(
      Map<String, Object> power,
      int version,
      java.util.Set<String> creators,
      long operatorPower,
      boolean infiniteOperator,
      long highestOtherPower) {}

  private ClosureState closureState(String roomId, String operator, HttpHeaders headers) {
    var state =
        restTemplate
            .exchange(
                buildUrl(ENDPOINT_ROOM_STATE, Map.of("roomId", roomId)),
                HttpMethod.GET,
                new HttpEntity<>(headers),
                java.util.List.class)
            .getBody();
    if (state == null) throw new IllegalStateException("Missing state");
    Map<String, Object> creation = null;
    Map<String, Object> levels = null;
    String creator = null;
    var members = new java.util.HashSet<String>();
    for (Object raw : state) {
      var event = objectMap(raw);
      String type = String.valueOf(event.get("type"));
      String key = String.valueOf(event.get("state_key"));
      var content = objectMap(event.get("content"));
      if ("m.room.create".equals(type) && key.isEmpty()) {
        if (creation != null) throw new IllegalStateException("Duplicate create state");
        creation = content;
        creator = (String) event.get("sender");
      } else if ("m.room.power_levels".equals(type) && key.isEmpty()) {
        if (levels != null) throw new IllegalStateException("Duplicate power state");
        levels = content;
      } else if ("m.room.member".equals(type) && "join".equals(content.get("membership"))) {
        members.add(key);
      }
    }
    if (creation == null || creator == null || creator.isBlank() || !members.contains(operator))
      throw new IllegalStateException("Incomplete creator/operator state");
    String versionValue = String.valueOf(creation.getOrDefault("room_version", "1"));
    if (!versionValue.matches("[1-9]|1[0-2]"))
      throw new IllegalStateException("Unsupported room version");
    int version = Integer.parseInt(versionValue);
    if (version < 1 || version > 12) throw new IllegalStateException("Unsupported room version");
    var creators = new java.util.HashSet<String>();
    creators.add(creator);
    if (version == 12 && creation.containsKey("additional_creators")) {
      if (!(creation.get("additional_creators") instanceof java.util.List<?> extra))
        throw new IllegalStateException("Invalid creators");
      for (Object id : extra) {
        if (!(id instanceof String value) || value.isBlank())
          throw new IllegalStateException("Invalid creator");
        creators.add(value);
      }
    }
    if (version == 12 && creators.stream().anyMatch(id -> !operator.equals(id)))
      throw new IllegalStateException("Another infinite-power creator");
    if (levels == null) {
      // Pre-v12 absence grants the room creator 100; other members remain at zero.
      levels = new HashMap<>();
      if (version < 12) levels.put("users", Map.of(creator, 100));
    }
    var users = objectMap(levels.get("users"));
    if (version == 12 && creators.stream().anyMatch(users::containsKey))
      throw new IllegalStateException("Creator in power map");
    long defaultPower = power(levels, "users_default", 0, version);
    long operatorPower = power(users, operator, defaultPower, version);
    long highest = defaultPower;
    var possibleWriters = new java.util.HashSet<>(members);
    possibleWriters.addAll(users.keySet());
    possibleWriters.remove(operator);
    for (String member : possibleWriters)
      highest = Math.max(highest, power(users, member, defaultPower, version));
    return new ClosureState(
        levels,
        version,
        java.util.Set.copyOf(creators),
        operatorPower,
        version == 12 && creators.contains(operator),
        highest);
  }

  private static boolean isCallContent(String type) {
    return type.startsWith("m.call.")
        || type.startsWith("org.matrix.msc3401.call.")
        || type.startsWith("org.oriso.call.");
  }

  private static Map<String, Object> objectMap(Object value) {
    if (value == null) return Map.of();
    if (!(value instanceof Map<?, ?> raw)) throw new IllegalStateException("Invalid state object");
    var result = new HashMap<String, Object>();
    raw.forEach(
        (key, entry) -> {
          if (!(key instanceof String text)) throw new IllegalStateException("Invalid state key");
          result.put(text, entry);
        });
    return result;
  }

  private static long power(Map<String, Object> map, String key, long fallback, int version) {
    Object raw = map.get(key);
    if (raw == null) return fallback;
    java.math.BigDecimal numeric;
    if (raw instanceof Number number) numeric = new java.math.BigDecimal(number.toString());
    else if (version <= 9 && raw instanceof String text) numeric = new java.math.BigDecimal(text);
    else throw new IllegalStateException("Invalid power level");
    long value = numeric.longValueExact();
    if (value < -MAX_SAFE_POWER || value > MAX_SAFE_POWER)
      throw new IllegalStateException("Invalid power range");
    return value;
  }

  /**
   * Only a room moderator may blur a passage of a message, and every moderator may lift any blur
   * (ORISO-Frontend#2229). A blur is the room event {@code org.oriso.passage_blur}; lifting it
   * redacts that event, which for someone else's blur needs the room's {@code redact} level. Both
   * are set to the Matrix moderator level: the assigned counsellor and a group's owner hold more,
   * advice seekers (0) and supervisors (10) less.
   *
   * <p>Written into the room's current power levels rather than a create-room override: Synapse
   * merges that override shallowly, so an {@code events} entry there would replace the default
   * event map ({@code m.room.power_levels: 100}, {@code m.room.encryption: 100}, ...). The blur
   * level never drops below what the room already demands of it, so a closed room stays closed.
   * Idempotent; writes nothing when the room already has the rule. Never throws.
   *
   * @param roomId the Matrix room ID
   * @param accessToken token of a member who may change the room's power levels
   * @return true when the room has the rule afterwards
   */
  public boolean requireModeratorForPassageBlur(String roomId, String accessToken) {
    try {
      var power = readPowerLevels(roomId, accessToken);
      var events = new HashMap<String, Object>(objectMap(power.get("events")));
      int blurLevel =
          Math.max(
              MODERATOR_POWER_LEVEL,
              level(events.getOrDefault(PASSAGE_BLUR_EVENT, power.get("events_default")), 0));
      int redactLevel = level(power.get("redact"), MODERATOR_POWER_LEVEL);
      if (level(events.get(PASSAGE_BLUR_EVENT), -1) == blurLevel
          && redactLevel == MODERATOR_POWER_LEVEL) {
        return true;
      }
      events.put(PASSAGE_BLUR_EVENT, blurLevel);
      power.put("events", events);
      power.put("redact", MODERATOR_POWER_LEVEL);
      restTemplate.put(
          buildUrl(ENDPOINT_POWER_LEVELS, Map.of("roomId", roomId)),
          new HttpEntity<>(power, getClientHttpHeaders(accessToken)));
      return true;
    } catch (RuntimeException ex) {
      log.warn("Matrix passage-blur rule could not be applied: {}", failureType(ex));
      return false;
    }
  }

  /** A power level as Matrix sends it: a number, or a numeric string in rooms up to version 9. */
  private static int level(Object raw, int fallback) {
    if (raw instanceof Number number) {
      return Math.toIntExact(number.longValue());
    }
    if (raw instanceof String text && !text.isBlank()) {
      return Integer.parseInt(text.trim());
    }
    return fallback;
  }

  public ResponseEntity<MatrixCreateRoomResponseDTO> createRoom(
      String roomName, String roomAlias, String accessToken) throws MatrixCreateRoomException {

    return createRoom(roomName, roomAlias, accessToken, false);
  }

  public ResponseEntity<MatrixCreateRoomResponseDTO> createRoom(
      String roomName, String roomAlias, String accessToken, boolean encryptionEnabled)
      throws MatrixCreateRoomException {
    return createRoom(roomName, roomAlias, accessToken, encryptionEnabled, false, null);
  }

  /**
   * A members-only chat holds exactly its selected members. The room is created with the invite
   * power level at the creator's (admin) level, so a member cannot invite an arbitrary Matrix user;
   * the default level is 0. Applies to new rooms only, existing rooms are not changed.
   */
  public ResponseEntity<MatrixCreateRoomResponseDTO> createMembersOnlyRoom(
      String roomName, String roomAlias, String accessToken, boolean encryptionEnabled)
      throws MatrixCreateRoomException {
    return createRoom(roomName, roomAlias, accessToken, encryptionEnabled, true, null);
  }

  /**
   * Creates a private encrypted support room with its origin recorded in immutable create state.
   */
  public String createSupportRoom(String localAlias, String originNonce, String creatorAccessToken)
      throws MatrixCreateRoomException {
    if (!hasText(localAlias) || !hasText(originNonce) || !hasText(creatorAccessToken)) {
      throw new MatrixCreateRoomException("Incomplete Matrix support room request");
    }
    return createRoom("Support", localAlias, creatorAccessToken, true, false, originNonce)
        .getBody()
        .getRoomId();
  }

  /** Reads the full state as the creator so the homeserver supplies the authenticated sender. */
  public boolean verifySupportRoomOrigin(
      String roomId, String expectedCreator, String originNonce, String creatorAccessToken) {
    if (!hasText(roomId)
        || !hasText(expectedCreator)
        || !hasText(originNonce)
        || !hasText(creatorAccessToken)) {
      return false;
    }
    try {
      var response =
          restTemplate.exchange(
              buildUrl(ENDPOINT_ROOM_STATE, Map.of("roomId", roomId)),
              HttpMethod.GET,
              new HttpEntity<>(getClientHttpHeaders(creatorAccessToken)),
              java.util.List.class);
      if (response.getStatusCode() != HttpStatus.OK || response.getBody() == null) return false;
      Map<?, ?> creation = null;
      for (Object raw : response.getBody()) {
        if (!(raw instanceof Map<?, ?> event) || !(event.get("type") instanceof String type)) {
          return false;
        }
        if (!ROOM_CREATE_EVENT.equals(type)) continue;
        if (creation != null || !"".equals(event.get("state_key"))) return false;
        creation = event;
      }
      return creation != null
          && expectedCreator.equals(creation.get("sender"))
          && (!creation.containsKey("room_id") || roomId.equals(creation.get("room_id")))
          && (!creation.containsKey("unsigned")
              || (creation.get("unsigned") instanceof Map<?, ?> unsigned
                  && !unsigned.containsKey("redacted_because")))
          && creation.get("content") instanceof Map<?, ?> content
          && originNonce.equals(content.get(SUPPORT_ROOM_ORIGIN_NONCE));
    } catch (RuntimeException ex) {
      log.warn("Matrix support room origin could not be verified: {}", failureType(ex));
      return false;
    }
  }

  /** Applies the passage rule only after confirming that the room still requires an invitation. */
  public boolean ensureSupportRoomModeration(String roomId, String creatorAccessToken) {
    if (!hasText(roomId) || !hasText(creatorAccessToken)) return false;
    try {
      var response =
          restTemplate.exchange(
              buildUrl(ENDPOINT_ROOM_JOIN_RULES, Map.of("roomId", roomId)),
              HttpMethod.GET,
              new HttpEntity<>(getClientHttpHeaders(creatorAccessToken)),
              Map.class);
      return response.getStatusCode() == HttpStatus.OK
          && response.getBody() != null
          && "invite".equals(response.getBody().get("join_rule"))
          && requireModeratorForPassageBlur(roomId, creatorAccessToken);
    } catch (RuntimeException ex) {
      log.warn("Matrix support room join rule could not be verified: {}", failureType(ex));
      return false;
    }
  }

  private ResponseEntity<MatrixCreateRoomResponseDTO> createRoom(
      String roomName,
      String roomAlias,
      String accessToken,
      boolean encryptionEnabled,
      boolean membersOnly,
      String originNonce)
      throws MatrixCreateRoomException {

    try {
      var headers = getClientHttpHeaders(accessToken);
      headers.setContentType(MediaType.APPLICATION_JSON);

      var roomCreateRequest = new MatrixCreateRoomRequestDTO();
      roomCreateRequest.setName(roomName);
      roomCreateRequest.setRoomAliasName(roomAlias);
      roomCreateRequest.setPreset("private_chat");
      roomCreateRequest.setVisibility("private");
      if (originNonce != null) {
        roomCreateRequest.setCreationContent(Map.of(SUPPORT_ROOM_ORIGIN_NONCE, originNonce));
      }

      roomCreateRequest.setInitialState(buildInitialState(encryptionEnabled, membersOnly));
      if (membersOnly) {
        roomCreateRequest.setPowerLevelContentOverride(Map.of("invite", MEMBERS_ONLY_INVITE_LEVEL));
      }

      HttpEntity<MatrixCreateRoomRequestDTO> request = new HttpEntity<>(roomCreateRequest, headers);

      var url = buildUrl(ENDPOINT_CREATE_ROOM);

      var response = restTemplate.postForEntity(url, request, MatrixCreateRoomResponseDTO.class);
      if ((originNonce != null && !response.getStatusCode().is2xxSuccessful())
          || response.getBody() == null
          || response.getBody().getRoomId() == null
          || response.getBody().getRoomId().isBlank()) {
        throw new IllegalStateException("Matrix create-room response did not contain a room ID");
      }
      // Without the rule an advice seeker's client could blur; such a room is not handed out.
      if (!requireModeratorForPassageBlur(response.getBody().getRoomId(), accessToken)) {
        diagnosticMetrics.recordRoomCreation(encryptionEnabled, Outcome.FAILURE);
        // The room exists already: hand its ID on, so the caller's cleanup can remove it.
        throw new de.caritas.cob.userservice.api.exception.matrix.MatrixRoomRuleException(
            "Matrix room moderation rules could not be applied", response.getBody().getRoomId());
      }

      diagnosticMetrics.recordRoomCreation(encryptionEnabled, Outcome.SUCCESS);
      if (originNonce == null) {
        log.info(
            "Successfully created Matrix room {}",
            redactor.roomPseudonym(response.getBody().getRoomId()));
      }

      return response;
    } catch (de.caritas.cob.userservice.api.exception.matrix.MatrixRoomRuleException ex) {
      // Already counted as a failure; keep the room ID so the caller can clean the room up.
      if (originNonce != null) throw supportRoomCreationFailure(ex);
      throw ex;
    } catch (Exception ex) {
      diagnosticMetrics.recordRoomCreation(encryptionEnabled, Outcome.FAILURE);
      if (originNonce != null) throw supportRoomCreationFailure(ex);
      log.error("{} ({})", CREATE_FAILURE, failureType(ex));
      if (ex instanceof HttpClientErrorException response && isRateLimited(response)) {
        throw new MatrixCreateRoomRateLimitedException(
            CREATE_FAILURE, serverRetryAfterMs(response));
      }
      throw new MatrixCreateRoomException(CREATE_FAILURE);
    }
  }

  private MatrixCreateRoomException supportRoomCreationFailure(Exception failure) {
    log.warn("Matrix support room could not be created: {}", failureType(failure));
    return new MatrixCreateRoomException("Could not create Matrix support room");
  }

  private java.util.List<MatrixCreateRoomRequestDTO.InitialStateEvent> buildInitialState(
      boolean encryptionEnabled, boolean membersOnly) {
    var events = new java.util.ArrayList<MatrixCreateRoomRequestDTO.InitialStateEvent>();
    if (encryptionEnabled) {
      var encryption = new MatrixCreateRoomRequestDTO.InitialStateEvent();
      encryption.setType(ROOM_ENCRYPTION_EVENT_TYPE);
      encryption.setStateKey("");
      encryption.setContent(Map.of("algorithm", MEGOLM_ALGORITHM));
      events.add(encryption);
    }
    if (membersOnly) {
      var history = new MatrixCreateRoomRequestDTO.InitialStateEvent();
      history.setType("m.room.history_visibility");
      history.setStateKey("");
      history.setContent(Map.of("history_visibility", "joined"));
      events.add(history);
    }
    return events;
  }

  public ResponseEntity<MatrixInviteUserResponseDTO> inviteUserToRoom(
      String roomId, String userId, String accessToken) throws MatrixInviteUserException {

    var headers = getClientHttpHeaders(accessToken);
    headers.setContentType(MediaType.APPLICATION_JSON);

    var inviteRequest = new MatrixInviteUserRequestDTO();
    inviteRequest.setUserId(userId);

    HttpEntity<MatrixInviteUserRequestDTO> request = new HttpEntity<>(inviteRequest, headers);

    var url = buildUrl(ENDPOINT_INVITE_USER, Map.of("roomId", roomId));
    var memberRef = redactor.pseudonym(userId);
    var roomRef = redactor.roomPseudonym(roomId);

    for (int attempt = 1; attempt <= INVITE_USER_MAX_ATTEMPTS; attempt++) {
      try {
        var response = restTemplate.postForEntity(url, request, MatrixInviteUserResponseDTO.class);

        log.info("Successfully invited Matrix user {} to room {}", memberRef, roomRef);

        return response;
      } catch (HttpClientErrorException ex) {
        if (!isRateLimited(ex)) {
          throw inviteFailure(memberRef, roomRef, ex);
        }
        if (attempt == INVITE_USER_MAX_ATTEMPTS) {
          throw inviteRateLimited(memberRef, roomRef, ex);
        }
        waitBeforeInviteRetry(memberRef, roomRef, attempt, retryAfterMs(ex));
      } catch (Exception ex) {
        throw inviteFailure(memberRef, roomRef, ex);
      }
    }

    throw new MatrixInviteUserException(INVITE_FAILURE);
  }

  /**
   * One invite attempt that never sleeps. A rate-limited invite surfaces as {@link
   * MatrixInviteRateLimitedException} with the server's uncapped {@code retry_after_ms}, so a
   * caller on a request thread can defer the work instead of holding the request open.
   */
  public ResponseEntity<MatrixInviteUserResponseDTO> inviteUserToRoomOnce(
      String roomId, String userId, String accessToken) throws MatrixInviteUserException {

    var headers = getClientHttpHeaders(accessToken);
    headers.setContentType(MediaType.APPLICATION_JSON);

    var inviteRequest = new MatrixInviteUserRequestDTO();
    inviteRequest.setUserId(userId);

    var url = buildUrl(ENDPOINT_INVITE_USER, Map.of("roomId", roomId));
    var memberRef = redactor.pseudonym(userId);
    var roomRef = redactor.roomPseudonym(roomId);

    try {
      var response =
          restTemplate.postForEntity(
              url, new HttpEntity<>(inviteRequest, headers), MatrixInviteUserResponseDTO.class);
      log.info("Successfully invited Matrix user {} to room {}", memberRef, roomRef);
      return response;
    } catch (HttpClientErrorException ex) {
      if (isRateLimited(ex)) {
        throw inviteRateLimited(memberRef, roomRef, ex);
      }
      throw inviteFailure(memberRef, roomRef, ex);
    } catch (Exception ex) {
      throw inviteFailure(memberRef, roomRef, ex);
    }
  }

  private MatrixInviteRateLimitedException inviteRateLimited(
      String memberRef, String roomRef, HttpClientErrorException failure) {
    var delay = serverRetryAfterMs(failure);
    log.warn(
        "Matrix invite for user {} to room {} was rate limited at HTTP {}; retry after {} ms",
        memberRef,
        roomRef,
        failure.getStatusCode().value(),
        delay);
    return new MatrixInviteRateLimitedException("Matrix invite was rate limited", delay);
  }

  private MatrixInviteUserException inviteFailure(
      String memberRef, String roomRef, Exception failure) {
    log.error(
        "Could not invite Matrix user {} to room {} ({})",
        memberRef,
        roomRef,
        failureType(failure));
    if (failure instanceof HttpClientErrorException response) {
      var body = response.getResponseBodyAsString();
      // Some membership callers treat these two responses as successful idempotent invites.
      if (body.contains(ALREADY_IN_ROOM)) {
        return new MatrixInviteUserException("Matrix user is " + ALREADY_IN_ROOM);
      }
      if (body.contains(ALREADY_INVITED)) {
        return new MatrixInviteUserException("Matrix user was " + ALREADY_INVITED);
      }
    }
    return new MatrixInviteUserException(INVITE_FAILURE);
  }

  private boolean isRateLimited(HttpClientErrorException ex) {
    return ex.getStatusCode().value() == 429
        || ex.getResponseBodyAsString().contains("M_LIMIT_EXCEEDED");
  }

  private long retryAfterMs(HttpClientErrorException ex) {
    return Math.min(serverRetryAfterMs(ex), MAX_INVITE_RETRY_DELAY_MS);
  }

  private long serverRetryAfterMs(HttpClientErrorException ex) {
    var matcher = RETRY_AFTER_MS_PATTERN.matcher(ex.getResponseBodyAsString());
    if (matcher.find()) {
      try {
        return Long.parseLong(matcher.group(1));
      } catch (NumberFormatException ignored) {
        return DEFAULT_INVITE_RETRY_DELAY_MS;
      }
    }
    return DEFAULT_INVITE_RETRY_DELAY_MS;
  }

  private void waitBeforeInviteRetry(
      String memberRef, String roomRef, int attempt, long retryAfterMs)
      throws MatrixInviteUserException {
    log.warn(
        "Matrix invite for user {} to room {} was rate limited; retrying attempt {} of {} after {} ms",
        memberRef,
        roomRef,
        attempt + 1,
        INVITE_USER_MAX_ATTEMPTS,
        retryAfterMs);
    try {
      Thread.sleep(retryAfterMs);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new MatrixInviteUserException("Interrupted while retrying Matrix invite", ex);
    }
  }

  public boolean joinRoom(String roomId, String accessToken) {
    try {
      return joinRoomOnce(roomId, accessToken);
    } catch (MatrixJoinRateLimitedException | MatrixJoinTemporarilyUnavailableException ignored) {
      return false;
    }
  }

  public boolean joinRoomOnce(String roomId, String accessToken)
      throws MatrixJoinRateLimitedException, MatrixJoinTemporarilyUnavailableException {
    var roomRef = redactor.roomPseudonym(roomId);
    try {
      var headers = getClientHttpHeaders(accessToken);
      headers.setContentType(MediaType.APPLICATION_JSON);

      HttpEntity<String> request = new HttpEntity<>("{}", headers);

      var url = buildUrl(ENDPOINT_JOIN_ROOM, Map.of("roomId", roomId));

      var response = restTemplate.postForEntity(url, request, Map.class);

      if (response.getStatusCode().is2xxSuccessful()) {
        log.info("Successfully joined Matrix room {}", roomRef);
        return true;
      } else {
        if (response.getStatusCode().is5xxServerError()) {
          throw new MatrixJoinTemporarilyUnavailableException();
        }
        log.warn(
            "Failed to join Matrix room {} (HTTP {})", roomRef, response.getStatusCode().value());
        return false;
      }
    } catch (Exception ex) {
      if (ex instanceof HttpClientErrorException response) {
        int status = response.getStatusCode().value();
        if (status == 429) {
          long headerSeconds =
              MatrixSynapseService.retryAfterHeaderSeconds(
                  response.getResponseHeaders(), System.currentTimeMillis());
          long headerMillis =
              headerSeconds > Long.MAX_VALUE / 1000 ? Long.MAX_VALUE : headerSeconds * 1000;
          long retryAfterMs = Math.max(headerMillis, serverRetryAfterMs(response));
          log.warn(
              "Matrix join for room {} was rate limited at HTTP {}; retry after {} ms",
              roomRef,
              status,
              retryAfterMs);
          throw new MatrixJoinRateLimitedException(
              "Matrix room join was rate limited", retryAfterMs);
        }
        if (status == 403 && response.getResponseBodyAsString().contains(ALREADY_IN_ROOM)) {
          log.info("User already in Matrix room {}, skipping join", roomRef);
          return true;
        }
      }
      if (ex instanceof MatrixJoinTemporarilyUnavailableException
          || ex instanceof ResourceAccessException
          || (ex instanceof RestClientResponseException response
              && response.getStatusCode().is5xxServerError())) {
        log.warn("Matrix join temporarily unavailable for room {} ({})", roomRef, failureType(ex));
        throw new MatrixJoinTemporarilyUnavailableException();
      }
      log.error("Could not join Matrix room {} ({})", roomRef, failureType(ex));
      return false;
    }
  }

  /**
   * Leaves a Matrix room with the given user's own access token (the canonical self-leave, {@code
   * POST /rooms/{roomId}/leave}).
   *
   * <p>Best-effort: never throws. Leaving a room the user is not (or no longer) a member of is
   * treated as success, because the desired end state ("user is not in the room") already holds.
   *
   * @param roomId the Matrix room ID
   * @param accessToken the access token of the leaving user
   * @return true when the user is not in the room afterwards, false when the leave failed
   */
  public boolean leaveRoom(String roomId, String accessToken) {
    var outcome = requestRoomDeparture(roomId, accessToken);
    return outcome == LeaveResponse.ACCEPTED || outcome == LeaveResponse.FORBIDDEN_OR_MISSING;
  }

  /**
   * Retains how the homeserver answered so a caller can distinguish rejection from a lost reply.
   */
  public LeaveResponse requestRoomDeparture(String roomId, String accessToken) {
    var roomRef = redactor.roomPseudonym(roomId);
    try {
      var headers = getClientHttpHeaders(accessToken);
      headers.setContentType(MediaType.APPLICATION_JSON);

      HttpEntity<String> request = new HttpEntity<>("{}", headers);

      var url = buildUrl(ENDPOINT_LEAVE_ROOM, Map.of("roomId", roomId));

      var response = restTemplate.postForEntity(url, request, Map.class);

      if (response.getStatusCode().is2xxSuccessful()) {
        log.info("Successfully left Matrix room {}", roomRef);
        return LeaveResponse.ACCEPTED;
      }
      log.warn(
          "Failed to leave Matrix room {} (HTTP {})", roomRef, response.getStatusCode().value());
      return classifyFailedLeave(response.getStatusCode().value());
    } catch (HttpClientErrorException ex) {
      if (alreadyAbsent(ex)) {
        log.info(
            "User was not in Matrix room {} (status {}); nothing to leave",
            roomRef,
            ex.getStatusCode().value());
        return LeaveResponse.FORBIDDEN_OR_MISSING;
      }
      log.error("Could not leave Matrix room {} ({})", roomRef, failureType(ex));
      return classifyFailedLeave(ex.getStatusCode().value());
    } catch (Exception ex) {
      log.error("Could not leave Matrix room {} ({})", roomRef, failureType(ex));
      return LeaveResponse.UNCERTAIN;
    }
  }

  private static LeaveResponse classifyFailedLeave(int status) {
    return status >= 400 && status < 500 && status != 408
        ? LeaveResponse.REJECTED
        : LeaveResponse.UNCERTAIN;
  }

  public enum LeaveResponse {
    ACCEPTED,
    FORBIDDEN_OR_MISSING,
    REJECTED,
    UNCERTAIN
  }

  /**
   * Bans a user from a Matrix room ({@code POST /rooms/{roomId}/ban}). A ban both removes the user
   * from the room and prevents them from re-joining until unbanned.
   *
   * <p>Best-effort: never throws. A ban of a user who is already banned is treated as success.
   *
   * @param roomId the Matrix room ID
   * @param userId the full Matrix user ID to ban
   * @param accessToken access token of a user with permission to ban (room moderator/admin)
   * @return true when the user is banned afterwards, false when the ban failed
   */
  public boolean banUserFromRoom(String roomId, String userId, String accessToken) {
    var memberRef = redactor.pseudonym(userId);
    var roomRef = redactor.roomPseudonym(roomId);
    try {
      var headers = getClientHttpHeaders(accessToken);
      headers.setContentType(MediaType.APPLICATION_JSON);

      Map<String, Object> body = new HashMap<>();
      body.put("user_id", userId);

      HttpEntity<Map<String, Object>> request = new HttpEntity<>(body, headers);

      var url = buildUrl(ENDPOINT_BAN_ROOM, Map.of("roomId", roomId));

      var response = restTemplate.postForEntity(url, request, Map.class);
      if (response.getStatusCode().is2xxSuccessful()) {
        log.info("Successfully banned Matrix user {} from room {}", memberRef, roomRef);
        return true;
      }
      log.warn(
          "Failed to ban Matrix user {} from room {} (HTTP {})",
          memberRef,
          roomRef,
          response.getStatusCode().value());
      return false;
    } catch (Exception ex) {
      log.error(
          "Could not ban Matrix user {} from room {} ({})", memberRef, roomRef, failureType(ex));
      return false;
    }
  }

  /**
   * Lifts a ban previously placed with {@link #banUserFromRoom} ({@code POST
   * /rooms/{roomId}/unban}). Best-effort: never throws.
   *
   * @param roomId the Matrix room ID
   * @param userId the full Matrix user ID to unban
   * @param accessToken access token of a user with permission to unban
   * @return true when the unban succeeded, false otherwise
   */
  public boolean unbanUserFromRoom(String roomId, String userId, String accessToken) {
    var memberRef = redactor.pseudonym(userId);
    var roomRef = redactor.roomPseudonym(roomId);
    try {
      var headers = getClientHttpHeaders(accessToken);
      headers.setContentType(MediaType.APPLICATION_JSON);

      Map<String, Object> body = new HashMap<>();
      body.put("user_id", userId);

      HttpEntity<Map<String, Object>> request = new HttpEntity<>(body, headers);

      var url = buildUrl(ENDPOINT_UNBAN_ROOM, Map.of("roomId", roomId));

      var response = restTemplate.postForEntity(url, request, Map.class);
      if (response.getStatusCode().is2xxSuccessful()) {
        log.info("Successfully unbanned Matrix user {} from room {}", memberRef, roomRef);
        return true;
      }
      log.warn(
          "Failed to unban Matrix user {} from room {} (HTTP {})",
          memberRef,
          roomRef,
          response.getStatusCode().value());
      return false;
    } catch (Exception ex) {
      if (ex instanceof HttpClientErrorException response && alreadyAbsent(response)) {
        log.info(
            "Matrix user {} was not banned in room {} (status {}); nothing to unban",
            memberRef,
            roomRef,
            response.getStatusCode().value());
        return true;
      }
      log.error(
          "Could not unban Matrix user {} from room {} ({})", memberRef, roomRef, failureType(ex));
      return false;
    }
  }

  private static boolean alreadyAbsent(HttpClientErrorException response) {
    int status = response.getStatusCode().value();
    return status == 403 || status == 404;
  }

  /**
   * Demotes a reader with the owner's authority first. Matrix forbids demoting an equal-powered
   * peer, but permits that peer to lower their own power (room authorization rule9.6). Only that
   * precise permission rejection permits a self-demotion; transport failures remain failures.
   * Returns the captured power so a rolled-back grant can restore a standing member.
   */
  public Optional<Integer> makeUserReadOnly(
      String roomId,
      String userId,
      int readerPower,
      String ownerId,
      String ownerToken,
      String memberToken) {
    try {
      var power = readPowerLevels(roomId, ownerToken);
      int originalPower = userPower(power, userId);
      try {
        writePowerLevels(roomId, userId, readerPower, ownerToken, power);
      } catch (HttpClientErrorException rejected) {
        if (rejected.getStatusCode().value() != 403
            || !"M_FORBIDDEN"
                .equals(
                    new ObjectMapper()
                        .readTree(rejected.getResponseBodyAsString())
                        .path("errcode")
                        .asText())
            || originalPower != userPower(power, ownerId)
            || readerPower >= originalPower) {
          return Optional.empty();
        }
        // Refresh before the fallback: never replay a snapshot that could undo another member's
        // rights, or change a requester whose own power changed meanwhile.
        var current = readPowerLevels(roomId, memberToken);
        if (userPower(current, userId) != originalPower
            || userPower(current, ownerId) != originalPower) {
          return Optional.empty();
        }
        writePowerLevels(roomId, userId, readerPower, memberToken, current);
      }
      return Optional.of(originalPower);
    } catch (Exception failure) {
      log.warn(
          "Could not establish Matrix read-only access ({})", failure.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  /** Restore only this demotion; a later power change is not ours to overwrite. */
  public boolean restoreUserPowerLevel(
      String roomId, String userId, int expectedPower, int originalPower, String ownerToken) {
    try {
      var current = readPowerLevels(roomId, ownerToken);
      if (userPower(current, userId) != expectedPower) {
        return true;
      }
      writePowerLevels(roomId, userId, originalPower, ownerToken, current);
      return true;
    } catch (Exception failure) {
      log.warn(
          "Could not restore rolled-back Matrix power ({})", failure.getClass().getSimpleName());
      return false;
    }
  }

  /**
   * The power level of {@code userId}, read with {@code token}. Empty when Matrix refuses or cannot
   * be reached. Never throws. Logs the exception type only, never a user or room ID.
   */
  public Optional<Integer> findUserPowerLevel(String roomId, String userId, String token) {
    try {
      return Optional.of(userPower(readPowerLevels(roomId, token), userId));
    } catch (Exception failure) {
      log.warn("Could not read a Matrix power level ({})", failure.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  /** What {@link #raiseUserPowerLevel} found and did. */
  public enum PowerRaise {
    /** The user already held at least the requested level; nothing was written. */
    ALREADY_HELD,
    /** The level was written. */
    RAISED,
    /** The token holder has less than the requested level themselves, so they cannot give it. */
    NOT_PERMITTED,
    /** The room's power levels could not be read or written. */
    FAILED
  }

  /**
   * Gives {@code userId} at least {@code power}, acting with the token of {@code holderId}. Matrix
   * lets nobody hand out more than they hold, so a holder below {@code power} gets {@link
   * PowerRaise#NOT_PERMITTED} without a write. Idempotent: a user who already holds the level is
   * not written again.
   *
   * <p>Best-effort: never throws. Logs the exception type only, never a user or room ID.
   */
  public PowerRaise raiseUserPowerLevel(
      String roomId, String userId, String holderId, int power, String holderToken) {
    try {
      var current = readPowerLevels(roomId, holderToken);
      if (userPower(current, userId) >= power) {
        return PowerRaise.ALREADY_HELD;
      }
      if (userPower(current, holderId) < power) {
        return PowerRaise.NOT_PERMITTED;
      }
      writePowerLevels(roomId, userId, power, holderToken, current);
      return PowerRaise.RAISED;
    } catch (Exception failure) {
      log.warn("Could not raise a Matrix power level ({})", failure.getClass().getSimpleName());
      return PowerRaise.FAILED;
    }
  }

  /**
   * As {@link #raiseUserPowerLevel} with the token of a room version 12 creator, who holds
   * unlimited power without being listed in {@code users}. Never throws.
   */
  public PowerRaise raiseUserPowerLevelAsCreator(
      String roomId, String userId, int power, String creatorToken) {
    try {
      var current = readPowerLevels(roomId, creatorToken);
      if (userPower(current, userId) >= power) {
        return PowerRaise.ALREADY_HELD;
      }
      writePowerLevels(roomId, userId, power, creatorToken, current);
      return PowerRaise.RAISED;
    } catch (Exception failure) {
      log.warn("Could not raise a Matrix power level ({})", failure.getClass().getSimpleName());
      return PowerRaise.FAILED;
    }
  }

  /** What {@link #syncModeratorPower} found and did. */
  public enum ModeratorPowerSync {
    /** Every listed user already held the right level; nothing was written. */
    UNCHANGED,
    /** The new levels were written. */
    WRITTEN,
    /** The holder may not make this change (Synapse would refuse it); nothing was written. */
    NOT_PERMITTED,
    /** The room's power levels could not be read or written. */
    FAILED
  }

  /**
   * Gives every user flagged {@code true} at least the moderator level (50) and takes it back from
   * every user flagged {@code false} who holds exactly that level (ORISO-Frontend#2229). Nobody
   * above the moderator level is ever lowered, so the room creator keeps 100. A user does not have
   * to be joined: a level written before an invited moderator joins holds once they are in.
   *
   * <p>One read-modify-write with the token of {@code holderId}. Synapse lets a member change power
   * levels only from the {@code m.room.power_levels} event level on, never above their own level
   * and never for someone at or above it; a holder who could not make the whole change gets {@link
   * ModeratorPowerSync#NOT_PERMITTED} without a write.
   *
   * <p>Never throws. Logs the exception type only, never a user ID.
   *
   * @param moderators Matrix user ID to whether the user is a moderator of the room
   * @param creators the room's creators with unlimited power (room version 12, see {@link
   *     #unlimitedCreators}); never written into {@code users}
   */
  public ModeratorPowerSync syncModeratorPower(
      String roomId,
      Map<String, Boolean> moderators,
      String holderId,
      String holderToken,
      java.util.Set<String> creators) {
    try {
      var power = readPowerLevels(roomId, holderToken);
      var changes = moderatorPowerChanges(power, moderators, creators);
      if (changes.isEmpty()) {
        return ModeratorPowerSync.UNCHANGED;
      }
      if (!mayChangePowerLevels(power, holderId, changes, creators)) {
        return ModeratorPowerSync.NOT_PERMITTED;
      }
      var users = new HashMap<>(extractUsers(power));
      users.putAll(changes);
      power.put("users", users);
      restTemplate.put(
          buildUrl(ENDPOINT_POWER_LEVELS, Map.of("roomId", roomId)),
          new HttpEntity<>(power, getClientHttpHeaders(holderToken)));
      return ModeratorPowerSync.WRITTEN;
    } catch (RuntimeException failure) {
      log.warn(
          "Could not sync the Matrix moderator level in room {} ({})",
          roomId,
          failure.getClass().getSimpleName());
      return ModeratorPowerSync.FAILED;
    }
  }

  /** {@link #syncModeratorPower(String, Map, String, String, java.util.Set)} without creators. */
  public ModeratorPowerSync syncModeratorPower(
      String roomId, Map<String, Boolean> moderators, String holderId, String holderToken) {
    return syncModeratorPower(roomId, moderators, holderId, holderToken, java.util.Set.of());
  }

  /**
   * The creators of a room version 12 room: the sender of {@code m.room.create} and its {@code
   * additional_creators}. They hold unlimited power and Synapse refuses a {@code
   * m.room.power_levels} event that names them in {@code users}. Empty for room versions up to 11,
   * where the creator is an ordinary {@code users} entry, and for state that cannot be read.
   *
   * @param state the room's state events
   */
  static java.util.Set<String> unlimitedCreators(java.util.List<? extends Map<?, ?>> state) {
    if (state == null) {
      return java.util.Set.of();
    }
    for (var event : state) {
      if (!"m.room.create".equals(event.get("type")) || !"".equals(event.get("state_key"))) {
        continue;
      }
      if (!(event.get("content") instanceof Map<?, ?> content)
          || !"12".equals(String.valueOf(content.get("room_version")))) {
        return java.util.Set.of();
      }
      var creators = new java.util.HashSet<String>();
      if (event.get("sender") instanceof String sender && !sender.isBlank()) {
        creators.add(sender);
      }
      if (content.get("additional_creators") instanceof java.util.List<?> extra) {
        extra.stream()
            .filter(String.class::isInstance)
            .map(String.class::cast)
            .filter(id -> !id.isBlank())
            .forEach(creators::add);
      }
      return java.util.Set.copyOf(creators);
    }
    return java.util.Set.of();
  }

  /**
   * A power level as Synapse accepts it: an integer within the canonical JSON range (beyond Java's
   * {@code int}), or a numeric string in rooms up to version 9.
   *
   * @throws IllegalStateException for anything Synapse would not accept as a level
   */
  static long powerLevel(Object raw, long fallback) {
    if (raw == null) {
      return fallback;
    }
    try {
      java.math.BigDecimal numeric;
      if (raw instanceof Number number) {
        numeric = new java.math.BigDecimal(number.toString());
      } else if (raw instanceof String text && !text.isBlank()) {
        numeric = new java.math.BigDecimal(text.trim());
      } else {
        throw new IllegalStateException("Invalid power level");
      }
      long value = numeric.longValueExact();
      if (value < -MAX_SAFE_POWER || value > MAX_SAFE_POWER) {
        throw new IllegalStateException("Invalid power range");
      }
      return value;
    } catch (ArithmeticException | NumberFormatException invalid) {
      throw new IllegalStateException("Invalid power level");
    }
  }

  /**
   * The {@code users} entries {@link #syncModeratorPower} has to write into {@code power}: a
   * moderator below the moderator level is raised to it, a former moderator who holds exactly it
   * falls back to 0. Creators with unlimited power are left out. Empty when the room is already
   * right.
   */
  static Map<String, Integer> moderatorPowerChanges(
      Map<String, Object> power, Map<String, Boolean> moderators, java.util.Set<String> creators) {
    var users = objectMap(power.get("users"));
    long usersDefault = powerLevel(power.get("users_default"), 0);
    var changes = new HashMap<String, Integer>();
    moderators.forEach(
        (userId, moderator) -> {
          if (creators.contains(userId)) {
            return;
          }
          long current = powerLevel(users.get(userId), usersDefault);
          if (Boolean.TRUE.equals(moderator) && current < MODERATOR_POWER_LEVEL) {
            changes.put(userId, MODERATOR_POWER_LEVEL);
          } else if (!Boolean.TRUE.equals(moderator) && current == MODERATOR_POWER_LEVEL) {
            changes.put(userId, 0);
          }
        });
    return changes;
  }

  /** {@link #moderatorPowerChanges(Map, Map, java.util.Set)} for a room without such creators. */
  static Map<String, Integer> moderatorPowerChanges(
      Map<String, Object> power, Map<String, Boolean> moderators) {
    return moderatorPowerChanges(power, moderators, java.util.Set.of());
  }

  /**
   * Synapse's auth rules for an {@code m.room.power_levels} event that changes {@code users}. A
   * creator of a room version 12 room holds unlimited power.
   */
  private static boolean mayChangePowerLevels(
      Map<String, Object> power,
      String holderId,
      Map<String, Integer> changes,
      java.util.Set<String> creators) {
    var users = objectMap(power.get("users"));
    long usersDefault = powerLevel(power.get("users_default"), 0);
    long holder =
        creators.contains(holderId)
            ? Long.MAX_VALUE
            : powerLevel(users.get(holderId), usersDefault);
    long required =
        powerLevel(
            objectMap(power.get("events")).get("m.room.power_levels"),
            powerLevel(power.get("state_default"), MODERATOR_POWER_LEVEL));
    if (holder < required) {
      return false;
    }
    return changes.entrySet().stream()
        .allMatch(
            change ->
                change.getValue() <= holder
                    && (change.getKey().equals(holderId)
                        || powerLevel(users.get(change.getKey()), usersDefault) < holder));
  }

  /**
   * One invite attempt, without the retry loop of {@link #inviteUserToRoom} and without logging the
   * invited user: callers that run in a repair queue retry on their own and must keep Matrix user
   * IDs out of the log (KDG).
   *
   * @return true when the user is invited or already in the room, false otherwise
   */
  /** Outcome of {@link #inviteObserverQuietly}. */
  public enum QuietInvite {
    /** Invited now, or already invited or joined. */
    INVITED,
    /** Synapse answered 429; try again later. */
    RATE_LIMITED,
    /** Refused or failed for another reason. */
    REFUSED
  }

  /**
   * Like {@link #inviteUserQuietly}, but tells a rate limit apart from a refusal, so a repair task
   * can stay queued instead of continuing without the invite (ORISO-Frontend#2386). Logs neither
   * the user, the room nor the provider body.
   */
  public QuietInvite inviteObserverQuietly(String roomId, String userId, String accessToken) {
    try {
      var headers = getClientHttpHeaders(accessToken);
      headers.setContentType(MediaType.APPLICATION_JSON);
      var inviteRequest = new MatrixInviteUserRequestDTO();
      inviteRequest.setUserId(userId);
      var response =
          restTemplate.postForEntity(
              buildUrl(ENDPOINT_INVITE_USER, Map.of("roomId", roomId)),
              new HttpEntity<>(inviteRequest, headers),
              Map.class);
      return response.getStatusCode().is2xxSuccessful() ? QuietInvite.INVITED : QuietInvite.REFUSED;
    } catch (HttpClientErrorException ex) {
      if (isRateLimited(ex)) {
        log.warn("Matrix invite into a room was rate limited");
        return QuietInvite.RATE_LIMITED;
      }
      if (ex.getStatusCode().value() == 403
          && ex.getResponseBodyAsString().contains("already in the room")) {
        return QuietInvite.INVITED;
      }
      log.warn("Matrix invite into a room was refused with status {}", ex.getStatusCode());
      return QuietInvite.REFUSED;
    } catch (Exception ex) {
      log.warn("Matrix invite into a room failed ({})", ex.getClass().getSimpleName());
      return QuietInvite.REFUSED;
    }
  }

  /**
   * {@link #setUserPowerLevel} for repair queues: same update, but the log names neither the user,
   * the room nor the provider body (ORISO-Frontend#2386).
   */
  public boolean setUserPowerLevelQuietly(
      String roomId, String userId, int powerLevel, String accessToken) {
    try {
      putUserPowerLevel(roomId, userId, powerLevel, accessToken);
      return true;
    } catch (HttpClientErrorException ex) {
      log.warn("Matrix power level could not be set (status {})", ex.getStatusCode());
      return false;
    } catch (Exception ex) {
      log.warn("Matrix power level could not be set ({})", ex.getClass().getSimpleName());
      return false;
    }
  }

  private void putUserPowerLevel(String roomId, String userId, int powerLevel, String accessToken) {
    var url = buildUrl(ENDPOINT_POWER_LEVELS, Map.of("roomId", roomId));
    HttpHeaders headers = getClientHttpHeaders(accessToken);
    ResponseEntity<Map> current =
        restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<Void>(headers), Map.class);
    if (current.getBody() == null) {
      throw new IllegalStateException("power levels unreadable");
    }
    @SuppressWarnings("unchecked")
    Map<String, Object> powerLevels = new HashMap<>(current.getBody());
    Map<String, Object> updatedUsers = new HashMap<>(extractUsers(powerLevels));
    updatedUsers.put(userId, powerLevel);
    powerLevels.put("users", updatedUsers);
    restTemplate.put(url, new HttpEntity<>(powerLevels, headers));
  }

  public boolean inviteUserQuietly(String roomId, String userId, String accessToken) {
    try {
      var headers = getClientHttpHeaders(accessToken);
      headers.setContentType(MediaType.APPLICATION_JSON);
      var inviteRequest = new MatrixInviteUserRequestDTO();
      inviteRequest.setUserId(userId);
      var response =
          restTemplate.postForEntity(
              buildUrl(ENDPOINT_INVITE_USER, Map.of("roomId", roomId)),
              new HttpEntity<>(inviteRequest, headers),
              Map.class);
      return response.getStatusCode().is2xxSuccessful();
    } catch (HttpClientErrorException ex) {
      if (ex.getStatusCode().value() == 403
          && ex.getResponseBodyAsString().contains(ALREADY_IN_ROOM)) {
        return true;
      }
      log.warn("Matrix invite into a room was refused with status {}", ex.getStatusCode());
      return false;
    } catch (Exception ex) {
      log.warn("Matrix invite into a room failed ({})", ex.getClass().getSimpleName());
      return false;
    }
  }

  /**
   * Reads the room's {@code m.room.power_levels} content with the given member's token. Empty when
   * Matrix refuses or cannot be reached, so a caller can tell "unknown" from a real answer.
   */
  public Optional<Map<String, Object>> getPowerLevels(String roomId, String accessToken) {
    try {
      return Optional.of(readPowerLevels(roomId, accessToken));
    } catch (Exception failure) {
      log.warn(
          "Could not read the power levels of Matrix room {} ({})",
          redactor.roomPseudonym(roomId),
          failureType(failure));
      return Optional.empty();
    }
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> readPowerLevels(String roomId, String token) {
    var response =
        restTemplate.exchange(
            buildUrl(ENDPOINT_POWER_LEVELS, Map.of("roomId", roomId)),
            HttpMethod.GET,
            new HttpEntity<>(getClientHttpHeaders(token)),
            Map.class);
    if (response.getBody() == null) {
      throw new IllegalStateException("Matrix returned no power levels");
    }
    return new HashMap<>(response.getBody());
  }

  private int userPower(Map<String, Object> power, String userId) {
    return Integer.parseInt(
        String.valueOf(
            extractUsers(power).getOrDefault(userId, power.getOrDefault("users_default", 0))));
  }

  private void writePowerLevels(
      String roomId, String userId, int value, String token, Map<String, Object> power) {
    var users = new HashMap<>(extractUsers(power));
    users.put(userId, value);
    power.put("users", users);
    restTemplate.put(
        buildUrl(ENDPOINT_POWER_LEVELS, Map.of("roomId", roomId)),
        new HttpEntity<>(power, getClientHttpHeaders(token)));
  }

  /** Replaces the room's power levels; Matrix's refusal reaches the caller as an exception. */
  void putPowerLevels(String roomId, Map<String, Object> content, String token) {
    restTemplate.put(
        buildUrl(ENDPOINT_POWER_LEVELS, Map.of("roomId", roomId)),
        new HttpEntity<>(content, getClientHttpHeaders(token)));
  }

  /** Writes a state event with the empty state key; a refusal reaches the caller. */
  void putRoomState(String roomId, String type, Map<String, Object> content, String token) {
    restTemplate.put(
        buildUrl(
            "/_matrix/client/v3/rooms/{roomId}/state/{eventType}",
            Map.of("roomId", roomId, "eventType", type)),
        new HttpEntity<>(content, getClientHttpHeaders(token)));
  }

  public boolean setUserPowerLevel(
      String roomId, String userId, int powerLevel, String accessToken) {
    var memberRef = redactor.pseudonym(userId);
    var roomRef = redactor.roomPseudonym(roomId);
    try {
      var url = buildUrl(ENDPOINT_POWER_LEVELS, Map.of("roomId", roomId));

      HttpHeaders headers = getClientHttpHeaders(accessToken);
      HttpEntity<Void> getRequest = new HttpEntity<>(headers);

      ResponseEntity<Map> currentResponse =
          restTemplate.exchange(url, HttpMethod.GET, getRequest, Map.class);

      if (currentResponse.getBody() == null) {
        log.error("Failed to get current power levels for room {}", roomRef);
        return false;
      }

      @SuppressWarnings("unchecked")
      Map<String, Object> powerLevels = new HashMap<>(currentResponse.getBody());

      Map<String, Object> users = extractUsers(powerLevels);

      Map<String, Object> updatedUsers = new HashMap<>(users);
      updatedUsers.put(userId, powerLevel);
      powerLevels.put("users", updatedUsers);

      HttpEntity<Map<String, Object>> updateRequest = new HttpEntity<>(powerLevels, headers);
      restTemplate.put(url, updateRequest);

      log.info("Set power level {} for user {} in room {}", powerLevel, memberRef, roomRef);
      return true;
    } catch (Exception e) {
      log.error(
          "Failed to set power level for user {} in room {} ({})",
          memberRef,
          roomRef,
          failureType(e));
      return false;
    }
  }

  /**
   * Sets the room-wide {@code events_default} power level. With member power level 0 and {@code
   * events_default} raised above it, no ordinary member can post any more — the protocol-level
   * read-only switch used when a Team-Besprechung is archived (US#473 / ADR-016).
   */
  public boolean setRoomEventsDefaultPowerLevel(String roomId, int powerLevel, String accessToken) {
    var roomRef = redactor.roomPseudonym(roomId);
    try {
      var url = buildUrl(ENDPOINT_POWER_LEVELS, Map.of("roomId", roomId));

      HttpHeaders headers = getClientHttpHeaders(accessToken);
      HttpEntity<Void> getRequest = new HttpEntity<>(headers);

      ResponseEntity<Map> currentResponse =
          restTemplate.exchange(url, HttpMethod.GET, getRequest, Map.class);

      if (currentResponse.getBody() == null) {
        log.error("Failed to get current power levels for room {}", roomRef);
        return false;
      }

      @SuppressWarnings("unchecked")
      Map<String, Object> powerLevels = new HashMap<>(currentResponse.getBody());
      powerLevels.put("events_default", powerLevel);

      HttpEntity<Map<String, Object>> updateRequest = new HttpEntity<>(powerLevels, headers);
      restTemplate.put(url, updateRequest);

      log.info("Set events_default power level {} in room {}", powerLevel, roomRef);
      return true;
    } catch (Exception e) {
      log.error("Failed to set events_default in room {} ({})", roomRef, failureType(e));
      return false;
    }
  }

  /**
   * Removes a user's explicit entry from the room's power levels, so a former call guest keeps no
   * elevated right (US#1477). Writes only when an entry exists.
   */
  public boolean clearUserPowerLevel(String roomId, String userId, String accessToken) {
    try {
      var url = buildUrl(ENDPOINT_POWER_LEVELS, Map.of("roomId", roomId));
      HttpHeaders headers = getClientHttpHeaders(accessToken);
      ResponseEntity<Map> current =
          restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
      if (current.getBody() == null) return false;
      @SuppressWarnings("unchecked")
      Map<String, Object> powerLevels = new HashMap<>(current.getBody());
      Map<String, Object> users = extractUsers(powerLevels);
      if (!users.containsKey(userId)) return true;
      users.remove(userId);
      powerLevels.put("users", users);
      restTemplate.put(url, new HttpEntity<>(powerLevels, headers));
      return true;
    } catch (Exception e) {
      log.warn(
          "Could not clear power level in room {} ({})",
          redactor.roomPseudonym(roomId),
          failureType(e));
      return false;
    }
  }

  /** Kicks a user, which also retracts a pending invite (POST /rooms/{roomId}/kick). */
  public boolean kickUserFromRoom(String roomId, String userId, String accessToken) {
    try {
      var url = buildUrl("/_matrix/client/v3/rooms/{roomId}/kick", Map.of("roomId", roomId));
      HttpHeaders headers = getClientHttpHeaders(accessToken);
      headers.setContentType(MediaType.APPLICATION_JSON);
      restTemplate.postForEntity(
          url, new HttpEntity<>(Map.of("user_id", userId), headers), Map.class);
      return true;
    } catch (Exception e) {
      log.warn(
          "Could not kick a user from room {} ({})",
          redactor.roomPseudonym(roomId),
          failureType(e));
      return false;
    }
  }

  /** Reads the user's m.room.member state in the room; empty when it cannot be read. */
  public java.util.Optional<String> getRoomMembership(
      String roomId, String userId, String accessToken) {
    try {
      var url =
          buildUrl(
              "/_matrix/client/v3/rooms/{roomId}/state/m.room.member/{userId}",
              Map.of("roomId", roomId, "userId", userId));
      ResponseEntity<Map> response =
          restTemplate.exchange(
              url, HttpMethod.GET, new HttpEntity<>(getClientHttpHeaders(accessToken)), Map.class);
      return response.getBody() != null && response.getBody().get("membership") instanceof String m
          ? java.util.Optional.of(m)
          : java.util.Optional.empty();
    } catch (Exception e) {
      log.warn(
          "Could not read a membership in room {} ({})",
          redactor.roomPseudonym(roomId),
          failureType(e));
      return java.util.Optional.empty();
    }
  }

  public boolean removeUserFromRoom(String roomId, String userId, String accessToken) {
    var memberRef = redactor.pseudonym(userId);
    var roomRef = redactor.roomPseudonym(roomId);
    try {
      var url = buildUrl(ENDPOINT_MEMBERSHIP, Map.of("roomId", roomId, "userId", userId));

      Map<String, Object> membershipEvent = new HashMap<>();
      membershipEvent.put("membership", "leave");

      HttpHeaders headers = getClientHttpHeaders(accessToken);
      HttpEntity<Map<String, Object>> request = new HttpEntity<>(membershipEvent, headers);

      restTemplate.put(url, request);

      log.info("Removed user {} from room {}", memberRef, roomRef);
      return true;
    } catch (Exception e) {
      log.error("Failed to remove user {} from room {} ({})", memberRef, roomRef, failureType(e));
      return false;
    }
  }

  /**
   * Joins a local user into a room without that user's or a room member's token ({@code POST
   * /_synapse/admin/v1/join/{roomId}}, Synapse admin API). Synapse invites the user as the calling
   * admin first when the room is not public, so the admin has to be a room member with permission
   * to invite.
   *
   * <p>Best-effort: never throws. Logs a room pseudonym and a bounded outcome.
   *
   * @param roomId the Matrix room ID
   * @param userId the full Matrix user ID of the local user to join
   * @param adminToken access token of the technical Matrix admin
   * @return true when Synapse accepted the join, false otherwise
   */
  public boolean forceJoinUser(String roomId, String userId, String adminToken) {
    return postAdminUserAction(ENDPOINT_ADMIN_JOIN, "force-join", roomId, userId, adminToken);
  }

  /**
   * Grants a user the highest power level a local room member holds ({@code POST
   * /_synapse/admin/v1/rooms/{roomId}/make_room_admin}, Synapse admin API). It acts through the
   * local member with the most power, so it fails when none of them can still change power levels.
   *
   * <p>Best-effort: never throws. Logs a room pseudonym and a bounded outcome.
   *
   * @param roomId the Matrix room ID
   * @param userId the full Matrix user ID to raise
   * @param adminToken access token of the technical Matrix admin
   * @return true when Synapse accepted the request, false otherwise
   */
  public boolean makeRoomAdmin(String roomId, String userId, String adminToken) {
    return postAdminUserAction(
        ENDPOINT_ADMIN_MAKE_ROOM_ADMIN, "make-room-admin", roomId, userId, adminToken);
  }

  private boolean postAdminUserAction(
      String endpoint, String action, String roomId, String userId, String adminToken) {
    var roomRef = redactor.roomPseudonym(roomId);
    try {
      var headers = getClientHttpHeaders(adminToken);
      headers.setContentType(MediaType.APPLICATION_JSON);
      HttpEntity<Map<String, Object>> request =
          new HttpEntity<>(Map.of("user_id", userId), headers);

      var response =
          restTemplate.postForEntity(
              buildUrl(endpoint, Map.of("roomId", roomId)), request, Map.class);
      if (response.getStatusCode().is2xxSuccessful()) {
        log.info("Matrix admin {} succeeded for room {}", action, roomRef);
        return true;
      }
      log.warn(
          "Matrix admin {} for room {} answered HTTP {}",
          action,
          roomRef,
          response.getStatusCode().value());
      return false;
    } catch (Exception ex) {
      log.warn("Matrix admin {} for room {} failed ({})", action, roomRef, failureType(ex));
      return false;
    }
  }

  private HttpHeaders getClientHttpHeaders(String accessToken) {
    var headers = new HttpHeaders();
    headers.set("Authorization", "Bearer " + accessToken);
    return headers;
  }

  private Map<String, Object> extractUsers(Map<String, Object> powerLevels) {
    Object users = powerLevels.get("users");
    if (users instanceof Map) {
      Map<?, ?> usersMap = (Map<?, ?>) users;
      Map<String, Object> result = new HashMap<>();
      usersMap.forEach((key, value) -> result.put(String.valueOf(key), value));
      return result;
    }
    return new HashMap<>();
  }

  private URI buildUrl(String endpoint) {
    return MatrixUrlBuilder.buildUrl(matrixConfig, endpoint);
  }

  private URI buildUrl(String endpoint, Map<String, ?> uriVariables) {
    return MatrixUrlBuilder.buildUrl(matrixConfig, endpoint, uriVariables);
  }

  /** The failure type only: a RestTemplate message can carry the URL with a Matrix user ID. */
  private static String failureType(Exception e) {
    return e instanceof RestClientResponseException response
        ? e.getClass().getSimpleName() + " " + response.getStatusCode().value()
        : e.getClass().getSimpleName();
  }
}
