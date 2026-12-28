package de.caritas.cob.userservice.api.adapters.matrix;

import static org.mockito.Mockito.mock;

import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateUserResponseDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixInviteUserRequestDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixInviteUserResponseDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixLoginRequestDTO;
import de.caritas.cob.userservice.api.config.observability.LiveChatDiagnosticMetrics;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriUtils;

/**
 * A Synapse that remembers who is in which room. It sits behind the real {@link
 * MatrixSynapseService} and {@link MatrixRoomClient} (as their {@link RestTemplate}), so a test
 * exercises the production gateway code end to end and Matrix answers the way the homeserver does,
 * instead of a mock that says "yes" to every join.
 *
 * <p>Rules it enforces (all taken from the Matrix spec / Synapse source):
 *
 * <ul>
 *   <li>Rooms are invite-only. A join works for a member or an invited user and is refused (403)
 *       otherwise.
 *   <li>An invite needs a joined inviter with power {@code >= invite} (0 by default); inviting a
 *       member is refused ({@code "is already in the room"}).
 *   <li>A power-level change needs a joined sender with power {@code >= 100} (the {@code
 *       m.room.power_levels} event level), cannot raise anyone above the sender and cannot touch
 *       someone at or above the sender (self excepted).
 *   <li>Leaving needs no power; kicking needs {@code >= kick} and more power than the target.
 *   <li>Leaving keeps the user's entry in the power-level {@code users} map, as in Synapse.
 *   <li>{@code POST /_synapse/admin/v1/join/{room}}: the calling admin invites the target first, so
 *       the admin has to be joined and may invite.
 *   <li>{@code POST /_synapse/admin/v1/rooms/{room}/make_room_admin}: acts through the
 *       highest-power local user in the {@code users} map who is currently joined, copies that
 *       power level to the target, and answers 400 when nobody qualifies or the user lacks the
 *       power to change power levels.
 * </ul>
 */
public final class FakeSynapseHomeserver extends RestTemplate {

  public static final String SERVER_NAME = "oriso.test";
  public static final String ADMIN_LOCALPART = "matrixadm";

  private static final String ADMIN_PASSWORD = "admin-secret";
  private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
      new com.fasterxml.jackson.databind.ObjectMapper();
  private static final int POWER_LEVELS_EVENT_LEVEL = 100;
  private static final int KICK_LEVEL = 50;
  private static final int INVITE_LEVEL = 0;

  private final Set<String> accounts = new LinkedHashSet<>();
  private final Map<String, String> displayNames = new HashMap<>();
  private final Set<String> deactivatedAccounts = new LinkedHashSet<>();
  private final Set<String> erasedAccounts = new LinkedHashSet<>();
  private final Set<String> lockedAccounts = new LinkedHashSet<>();
  private boolean erasedStatusUnreported;
  private int adminUserUpdates;
  private boolean userLookupsFail;
  private final Map<String, Room> rooms = new LinkedHashMap<>();
  private final MatrixConfig config = new MatrixConfig();
  private int roomCounter;
  private int adminJoinRequests;
  private int makeRoomAdminRequests;
  private Runnable beforeNextMakeRoomAdmin;
  private int stateReads;
  private boolean adminJoinFailsAfterInvite;
  private boolean leavesAreRefused;
  private String powerLevelWritesFailFor;
  private String stateOverwriter;
  private Runnable afterStateWritesByTheAdmin;
  private int stateWritesUntilThen;
  private final List<String> impersonated = new ArrayList<>();

  private static final class Room {
    private final Set<String> joined = new LinkedHashSet<>();
    private final Set<String> invited = new LinkedHashSet<>();
    private final Set<String> left = new LinkedHashSet<>();
    private final Map<String, Integer> users = new LinkedHashMap<>();
    private int usersDefault;
    private int eventsDefault;
    private int stateDefault = 50;
    private int inviteLevel = INVITE_LEVEL;
    private int kickLevel = KICK_LEVEL;
    private int banLevel = KICK_LEVEL;
    private final Map<String, Integer> events =
        new HashMap<>(Map.of("m.room.power_levels", POWER_LEVELS_EVENT_LEVEL));
    private final Map<String, Map<String, Object>> customState = new HashMap<>();
    private final List<Map<String, Object>> stateBefore = new ArrayList<>();
    private final List<Map<String, Object>> stateAfter = new ArrayList<>();
  }

  public FakeSynapseHomeserver() {
    config.setApiUrl("https://" + SERVER_NAME);
    config.setServerName(SERVER_NAME);
    config.setAdminUsername(ADMIN_LOCALPART);
    config.setAdminPassword(ADMIN_PASSWORD);
    config.setRegistrationSharedSecret("fake-registration-secret");
    accounts.add(adminMxid());
  }

  // wiring

  /** The production gateway, talking to this homeserver. */
  public MatrixSynapseService gateway() {
    var redactor = MatrixIdentifierRedactor.withKey("fake-synapse");
    var roomClient =
        new MatrixRoomClient(config, this, mock(LiveChatDiagnosticMetrics.class), redactor);
    return new MatrixSynapseService(
        config, this, this, roomClient, mock(MatrixMediaClient.class), redactor);
  }

  /** The Matrix configuration the gateway is built with. */
  public MatrixConfig config() {
    return config;
  }

  public static String adminMxid() {
    return "@" + ADMIN_LOCALPART + ":" + SERVER_NAME;
  }

  public static String mxid(String localpart) {
    return "@" + localpart + ":" + SERVER_NAME;
  }

  // seeding the world

  public FakeSynapseHomeserver account(String mxid) {
    accounts.add(mxid);
    return this;
  }

  /**
   * Adds an {@code m.room.power_levels} event with a non-empty state key to the room's state,
   * listed before or after the authoritative one. Synapse ignores it for authorisation.
   */
  public FakeSynapseHomeserver strayPowerLevels(
      String roomId, Map<String, Object> content, boolean listedLast) {
    var event =
        Map.<String, Object>of(
            "type", "m.room.power_levels", "state_key", "stray", "content", content);
    (listedLast ? room(roomId).stateAfter : room(roomId).stateBefore).add(event);
    return this;
  }

  /**
   * A session room as ORISO provisions it: invite-only, created by {@code creator} (power 100,
   * joined).
   */
  public String createRoom(String creator) {
    account(creator);
    String roomId = "!room" + (++roomCounter) + ":" + SERVER_NAME;
    var room = new Room();
    room.joined.add(creator);
    room.users.put(creator, 100);
    rooms.put(roomId, room);
    return roomId;
  }

  /** Seeds a member as if they had been invited and had accepted. */
  public FakeSynapseHomeserver member(String roomId, String mxid, int power) {
    account(mxid);
    var room = room(roomId);
    room.joined.add(mxid);
    room.left.remove(mxid);
    if (power != 0) {
      room.users.put(mxid, power);
    }
    return this;
  }

  /** This person writes over every ORISO state event right after it, if their level allows it. */
  public FakeSynapseHomeserver stateIsOverwrittenBy(String mxid) {
    stateOverwriter = mxid;
    return this;
  }

  /**
   * Runs right after the given number of ORISO state events, e.g. to let Matrix fail from there.
   */
  public FakeSynapseHomeserver afterStateWrites(int writes, Runnable action) {
    stateWritesUntilThen = writes;
    afterStateWritesByTheAdmin = action;
    return this;
  }

  /** The member leaves on their own, like the repair queue's LEAVE task does. */
  public FakeSynapseHomeserver memberLeaves(String roomId, String mxid) {
    var room = room(roomId);
    room.joined.remove(mxid);
    room.invited.remove(mxid);
    room.left.add(mxid);
    return this;
  }

  // what a test asserts on

  public boolean isMember(String roomId, String mxid) {
    return room(roomId).joined.contains(mxid);
  }

  public int powerOf(String roomId, String mxid) {
    var room = room(roomId);
    return room.users.getOrDefault(mxid, room.usersDefault);
  }

  /**
   * Whether a message from this user would be accepted: joined and power {@code >= events_default}.
   */
  public boolean canPost(String roomId, String mxid) {
    var room = room(roomId);
    return room.joined.contains(mxid) && powerOf(roomId, mxid) >= room.eventsDefault;
  }

  /** Whether an event of this type from this user would be accepted. */
  public boolean canSend(String roomId, String mxid, String type) {
    var room = room(roomId);
    return room.joined.contains(mxid)
        && powerOf(roomId, mxid) >= room.events.getOrDefault(type, room.eventsDefault);
  }

  /** The room's {@code m.room.power_levels} content. */
  public Map<String, Object> powerLevels(String roomId) {
    return powerLevelsContent(room(roomId));
  }

  /** An explicit event level, like a client or an earlier feature may have left one. */
  public FakeSynapseHomeserver eventLevel(String roomId, String type, int level) {
    room(roomId).events.put(type, level);
    return this;
  }

  /** The level of everybody without an entry of their own. */
  public FakeSynapseHomeserver usersDefault(String roomId, int level) {
    room(roomId).usersDefault = level;
    return this;
  }

  /** Seeds a user who is invited but has not joined, with a power level. */
  public FakeSynapseHomeserver invited(String roomId, String mxid, int power) {
    account(mxid);
    room(roomId).invited.add(mxid);
    room(roomId).users.put(mxid, power);
    return this;
  }

  /** A state event of the given type, written by {@code sender}. */
  public FakeSynapseHomeserver customState(
      String roomId, String type, String sender, Map<String, Object> content) {
    room(roomId)
        .customState
        .put(type, Map.of("type", type, "state_key", "", "sender", sender, "content", content));
    return this;
  }

  /** Every write of the power levels by this user is answered with 500. */
  public FakeSynapseHomeserver powerLevelWritesFailFor(String mxid) {
    powerLevelWritesFailFor = mxid;
    return this;
  }

  /**
   * The admin join endpoint invites the target and then answers 500 before the join step ran, like
   * a Synapse that dies or times out between its two membership events.
   */
  public FakeSynapseHomeserver adminJoinFailsAfterInvite() {
    adminJoinFailsAfterInvite = true;
    return this;
  }

  /**
   * Seeds an account registered with the given profile display name, as an earlier provisioning
   * left it.
   */
  public FakeSynapseHomeserver account(String mxid, String displayName) {
    accounts.add(mxid);
    displayNames.put(mxid, displayName);
    return this;
  }

  /**
   * Deactivates an account the way {@code /_synapse/admin/v1/deactivate} with erase does: the
   * profile is cleared and the account is marked erased.
   */
  public FakeSynapseHomeserver deactivated(String mxid) {
    accounts.add(mxid);
    deactivatedAccounts.add(mxid);
    erasedAccounts.add(mxid);
    displayNames.remove(mxid);
    return this;
  }

  /**
   * The admin user lookup leaves out the {@code erased} field, as a Synapse that does not report it
   * would.
   */
  public FakeSynapseHomeserver erasedStatusUnreported() {
    erasedStatusUnreported = true;
    return this;
  }

  /** Deactivates an account without erasing it: its profile stays as it was. */
  public FakeSynapseHomeserver deactivatedKeepingProfile(String mxid) {
    accounts.add(mxid);
    deactivatedAccounts.add(mxid);
    return this;
  }

  /** The admin user lookup ({@code GET /_synapse/admin/v2/users/...}) answers 500. */
  public FakeSynapseHomeserver userLookupsFail() {
    userLookupsFail = true;
    return this;
  }

  /** The profile display name of an account, as {@code /joined_members} would report it. */
  public String displayNameOf(String mxid) {
    return displayNames.get(mxid);
  }

  public boolean isDeactivated(String mxid) {
    return deactivatedAccounts.contains(mxid);
  }

  public boolean isErased(String mxid) {
    return erasedAccounts.contains(mxid);
  }

  /** How often the admin user resource was written ({@code PUT /_synapse/admin/v2/users/...}). */
  public int adminUserUpdates() {
    return adminUserUpdates;
  }

  /** Every membership leave (own or kick) is answered with 500. */
  public FakeSynapseHomeserver leavesAreRefused() {
    leavesAreRefused = true;
    return this;
  }

  /** Accounts the admin logged in as, in order (Synapse admin login-as-user). */
  public List<String> impersonatedAccounts() {
    return List.copyOf(impersonated);
  }

  public boolean isInvited(String roomId, String mxid) {
    return room(roomId).invited.contains(mxid);
  }

  /** How often the admin force-join endpoint was called. */
  public int adminJoinRequests() {
    return adminJoinRequests;
  }

  /** How often the admin read a room's state (Synapse admin API). */
  public int stateReads() {
    return stateReads;
  }

  /** Runs once, after the next make_room_admin request arrived and before it is answered. */
  public FakeSynapseHomeserver beforeNextMakeRoomAdmin(Runnable racing) {
    this.beforeNextMakeRoomAdmin = racing;
    return this;
  }

  /** How often the make_room_admin endpoint was called. */
  public int makeRoomAdminRequests() {
    return makeRoomAdminRequests;
  }

  public Set<String> members(String roomId) {
    return Set.copyOf(room(roomId).joined);
  }

  // RestTemplate surface used by the gateway

  @Override
  @SuppressWarnings("unchecked")
  public <T> ResponseEntity<T> postForEntity(
      String url, Object request, Class<T> responseType, Object... uriVariables) {
    return (ResponseEntity<T>) handle(HttpMethod.POST, URI.create(url), request, responseType);
  }

  @Override
  @SuppressWarnings("unchecked")
  public <T> ResponseEntity<T> postForEntity(URI url, Object request, Class<T> responseType) {
    return (ResponseEntity<T>) handle(HttpMethod.POST, url, request, responseType);
  }

  @Override
  @SuppressWarnings("unchecked")
  public <T> ResponseEntity<T> exchange(
      URI url, HttpMethod method, HttpEntity<?> requestEntity, Class<T> responseType) {
    return (ResponseEntity<T>) handle(method, url, requestEntity, responseType);
  }

  @Override
  @SuppressWarnings("unchecked")
  public <T> ResponseEntity<T> getForEntity(
      String url, Class<T> responseType, Object... uriVariables) {
    var path = segments(URI.create(url));
    if (path.equals(List.of("_synapse", "admin", "v1", "register"))) {
      return (ResponseEntity<T>) ResponseEntity.ok("{\"nonce\":\"fake-nonce\"}");
    }
    throw new IllegalStateException("FakeSynapseHomeserver has no GET route for " + url);
  }

  @Override
  public void put(URI url, Object request) {
    handle(HttpMethod.PUT, url, request, Map.class);
  }

  // the homeserver

  private ResponseEntity<?> handle(
      HttpMethod method, URI url, Object request, Class<?> responseType) {
    List<String> path = segments(url);
    HttpEntity<?> entity = request instanceof HttpEntity<?> e ? e : new HttpEntity<>(request);
    Object body = entity.getBody();
    String caller = callerOf(entity);

    if (method == HttpMethod.POST && path.equals(List.of("_matrix", "client", "r0", "login"))) {
      return login((MatrixLoginRequestDTO) body);
    }
    if (method == HttpMethod.POST && path.equals(List.of("_synapse", "admin", "v1", "register"))) {
      return register(json(body));
    }
    if (path.size() == 6
        && path.get(0).equals("_synapse")
        && path.get(3).equals("users")
        && path.get(5).equals("login")) {
      requireAdmin(caller);
      String target = path.get(4);
      if (!accounts.contains(target)) {
        throw error(HttpStatus.NOT_FOUND, "M_NOT_FOUND", "User not found");
      }
      impersonated.add(target);
      return ResponseEntity.ok(Map.of("access_token", tokenOf(target)));
    }
    if (path.size() >= 4 && path.get(0).equals("_synapse")) {
      return admin(method, path, body, caller);
    }
    if (path.size() >= 6 && path.get(1).equals("client") && path.get(3).equals("rooms")) {
      return clientRoom(method, path, body, caller, responseType);
    }
    throw new IllegalStateException("FakeSynapseHomeserver has no route for " + method + " " + url);
  }

  private ResponseEntity<?> login(MatrixLoginRequestDTO login) {
    String user = login.getUser();
    String mxid = user.startsWith("@") ? user : "@" + user + ":" + SERVER_NAME;
    if (!mxid.equals(adminMxid()) || !ADMIN_PASSWORD.equals(login.getPassword())) {
      throw error(HttpStatus.FORBIDDEN, "M_FORBIDDEN", "Invalid username or password");
    }
    return ResponseEntity.ok(Map.of("access_token", tokenOf(mxid)));
  }

  private ResponseEntity<?> admin(
      HttpMethod method, List<String> path, Object body, String caller) {
    requireAdmin(caller);
    // /_synapse/admin/v2/users/{userId}
    if (path.size() == 5 && path.get(2).equals("v2") && path.get(3).equals("users")) {
      return adminUser(method, path.get(4), json(body));
    }
    // /_synapse/admin/v1/deactivate/{userId}: erase clears the profile and marks the account erased
    if (method == HttpMethod.POST && path.size() == 5 && path.get(3).equals("deactivate")) {
      String mxid = path.get(4);
      if (!accounts.contains(mxid)) {
        throw error(HttpStatus.NOT_FOUND, "M_NOT_FOUND", "User not found");
      }
      deactivatedAccounts.add(mxid);
      if (Boolean.TRUE.equals(json(body).get("erase"))) {
        erasedAccounts.add(mxid);
        displayNames.remove(mxid);
      }
      return ResponseEntity.ok("{\"id_server_unbind_result\":\"success\"}");
    }
    // /_synapse/admin/v1/rooms/{room}/members
    if (method == HttpMethod.GET && path.get(3).equals("rooms") && path.get(5).equals("members")) {
      var members = new ArrayList<>(room(path.get(4)).joined);
      return ResponseEntity.ok(Map.of("members", members, "total", members.size()));
    }
    // /_synapse/admin/v1/rooms/{room}/state
    if (method == HttpMethod.GET && path.get(3).equals("rooms") && path.get(5).equals("state")) {
      stateReads++;
      var room = room(path.get(4));
      var state = new ArrayList<Map<String, Object>>(room.stateBefore);
      state.add(
          Map.of(
              "type", "m.room.power_levels", "state_key", "", "content", powerLevelsContent(room)));
      room.joined.forEach(user -> state.add(memberEvent(user, "join")));
      room.invited.forEach(user -> state.add(memberEvent(user, "invite")));
      room.left.forEach(user -> state.add(memberEvent(user, "leave")));
      state.addAll(room.stateAfter);
      state.addAll(room.customState.values());
      return ResponseEntity.ok(Map.of("state", state));
    }
    // /_synapse/admin/v1/join/{room}
    if (method == HttpMethod.POST && path.get(3).equals("join")) {
      adminJoinRequests++;
      return forceJoin(path.get(4), (String) asMap(body).get("user_id"), caller);
    }
    // /_synapse/admin/v1/rooms/{room}/make_room_admin
    if (method == HttpMethod.POST
        && path.get(3).equals("rooms")
        && path.get(5).equals("make_room_admin")) {
      makeRoomAdminRequests++;
      var racing = beforeNextMakeRoomAdmin;
      beforeNextMakeRoomAdmin = null;
      if (racing != null) {
        racing.run();
      }
      return makeRoomAdmin(path.get(4), (String) asMap(body).get("user_id"));
    }
    throw new IllegalStateException("FakeSynapseHomeserver has no admin route for " + path);
  }

  /**
   * Shared-secret registration. Like Synapse it reads the JSON key {@code displayname} and defaults
   * the profile to the localpart without one; a taken localpart, deactivated or not, is refused
   * with {@code M_USER_IN_USE}.
   */
  private ResponseEntity<?> register(Map<String, Object> body) {
    String localpart = String.valueOf(body.get("username")).toLowerCase(java.util.Locale.ROOT);
    String mxid = mxid(localpart);
    if (accounts.contains(mxid)) {
      throw error(HttpStatus.BAD_REQUEST, "M_USER_IN_USE", "User ID already taken.");
    }
    accounts.add(mxid);
    Object displayName = body.get("displayname");
    displayNames.put(mxid, displayName == null ? localpart : String.valueOf(displayName));
    var response = new MatrixCreateUserResponseDTO();
    response.setUserId(mxid);
    return ResponseEntity.ok(response);
  }

  /** Synapse admin API v2 user resource: read the account, or update profile and status. */
  private ResponseEntity<?> adminUser(HttpMethod method, String mxid, Map<String, Object> body) {
    if (userLookupsFail) {
      throw HttpServerErrorException.create(
          HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error", null, new byte[0], null);
    }
    if (method == HttpMethod.GET) {
      if (!accounts.contains(mxid)) {
        throw error(HttpStatus.NOT_FOUND, "M_NOT_FOUND", "User not found");
      }
      var user = new HashMap<String, Object>();
      user.put("name", mxid);
      user.put("displayname", displayNames.get(mxid));
      user.put("deactivated", deactivatedAccounts.contains(mxid));
      // Neither deactivating nor reactivating touches the lock, as in Synapse.
      user.put("locked", lockedAccounts.contains(mxid));
      if (!erasedStatusUnreported) {
        user.put("erased", erasedAccounts.contains(mxid));
      }
      return ResponseEntity.ok(user);
    }
    if (method == HttpMethod.PUT) {
      adminUserUpdates++;
      if (body.containsKey("locked")) {
        if (Boolean.TRUE.equals(body.get("locked"))) {
          lockedAccounts.add(mxid);
        } else {
          lockedAccounts.remove(mxid);
        }
      }
      accounts.add(mxid);
      if (Boolean.FALSE.equals(body.get("deactivated"))
          && deactivatedAccounts.contains(mxid)
          && body.get("password") == null) {
        throw error(
            HttpStatus.BAD_REQUEST,
            "M_UNKNOWN",
            "Must provide a password to re-activate an account.");
      }
      // Synapse applies the profile before the deactivation status.
      if (body.containsKey("displayname")) {
        displayNames.put(mxid, (String) body.get("displayname"));
      }
      if (body.containsKey("deactivated")) {
        if (Boolean.TRUE.equals(body.get("deactivated"))) {
          deactivatedAccounts.add(mxid);
        } else {
          // Synapse clears the erased flag when it reactivates an account, so the erased person's
          // messages would show under their name again.
          deactivatedAccounts.remove(mxid);
          erasedAccounts.remove(mxid);
        }
      }
      return ResponseEntity.ok(Map.of());
    }
    throw new IllegalStateException("FakeSynapseHomeserver has no user route for " + method);
  }

  /** The request body as the homeserver receives it: its JSON keys, not the Java field names. */
  @SuppressWarnings("unchecked")
  private static Map<String, Object> json(Object body) {
    if (body == null) {
      return Map.of();
    }
    return JSON.convertValue(body, Map.class);
  }

  private static Map<String, Object> memberEvent(String user, String membership) {
    return Map.of(
        "type", "m.room.member", "state_key", user, "content", Map.of("membership", membership));
  }

  private ResponseEntity<?> forceJoin(String roomId, String target, String admin) {
    var room = room(roomId);
    if (!accounts.contains(target)) {
      throw error(HttpStatus.NOT_FOUND, "M_NOT_FOUND", "User not found");
    }
    // Synapse sends an invite as the calling admin for every non-public room.
    requireMayInvite(room, admin);
    if (room.joined.contains(target)) {
      throw error(HttpStatus.FORBIDDEN, "M_FORBIDDEN", "User is already in the room.");
    }
    if (adminJoinFailsAfterInvite) {
      room.invited.add(target);
      throw HttpServerErrorException.create(
          HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error", null, new byte[0], null);
    }
    join(room, target);
    return ResponseEntity.ok(Map.of("room_id", roomId));
  }

  private ResponseEntity<?> makeRoomAdmin(String roomId, String target) {
    var room = room(roomId);
    String actor =
        room.users.entrySet().stream()
            .filter(entry -> room.joined.contains(entry.getKey()))
            .max(Map.Entry.comparingByValue())
            .map(Map.Entry::getKey)
            .orElseThrow(
                () -> error(HttpStatus.BAD_REQUEST, "M_UNKNOWN", "No local admin user in room"));
    int actorPower = room.users.get(actor);
    if (actorPower < POWER_LEVELS_EVENT_LEVEL) {
      throw error(
          HttpStatus.BAD_REQUEST,
          "M_UNKNOWN",
          "No local admin user in room with power to update power levels.");
    }
    room.users.put(target, actorPower);
    if (!room.joined.contains(target) && !room.invited.contains(target)) {
      room.invited.add(target);
    }
    return ResponseEntity.ok(Map.of());
  }

  private ResponseEntity<?> clientRoom(
      HttpMethod method, List<String> path, Object body, String caller, Class<?> responseType) {
    String roomId = path.get(4);
    String action = path.get(5);
    var room = room(roomId);
    if (caller == null) {
      throw error(HttpStatus.UNAUTHORIZED, "M_MISSING_TOKEN", "Missing access token");
    }

    if (method == HttpMethod.POST && action.equals("invite")) {
      String target = ((MatrixInviteUserRequestDTO) body).getUserId();
      requireMayInvite(room, caller);
      if (room.joined.contains(target)) {
        throw error(HttpStatus.FORBIDDEN, "M_FORBIDDEN", target + " is already in the room.");
      }
      room.invited.add(target);
      return ResponseEntity.ok(
          responseType == MatrixInviteUserResponseDTO.class
              ? new MatrixInviteUserResponseDTO()
              : Map.of());
    }
    if (method == HttpMethod.POST && action.equals("join")) {
      if (!room.joined.contains(caller) && !room.invited.contains(caller)) {
        throw error(HttpStatus.FORBIDDEN, "M_FORBIDDEN", "You are not invited to this room.");
      }
      join(room, caller);
      return ResponseEntity.ok(Map.of("room_id", roomId));
    }
    if (action.equals("state") && path.get(6).equals("m.room.power_levels")) {
      requireJoined(room, caller);
      if (method == HttpMethod.GET) {
        return ResponseEntity.ok(powerLevelsContent(room));
      }
      if (caller.equals(powerLevelWritesFailFor)) {
        throw HttpServerErrorException.create(
            HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error", null, new byte[0], null);
      }
      putPowerLevels(room, caller, asMap(body));
      return ResponseEntity.ok(Map.of());
    }
    if (method == HttpMethod.PUT && action.equals("state") && path.get(6).startsWith("org.")) {
      requireJoined(room, caller);
      if (!maySendState(room, caller, path.get(6))) {
        throw error(HttpStatus.FORBIDDEN, "M_FORBIDDEN", "You may not send state events");
      }
      customState(roomId, path.get(6), caller, asMap(body));
      if (stateOverwriter != null && maySendState(room, stateOverwriter, path.get(6))) {
        customState(roomId, path.get(6), stateOverwriter, Map.of());
      }
      if (afterStateWritesByTheAdmin != null && --stateWritesUntilThen == 0) {
        afterStateWritesByTheAdmin.run();
      }
      return ResponseEntity.ok(Map.of());
    }
    if (method == HttpMethod.PUT && action.equals("state") && path.get(6).equals("m.room.member")) {
      String target = path.get(7);
      if (!"leave".equals(asMap(body).get("membership"))) {
        throw new IllegalStateException("FakeSynapseHomeserver only models membership=leave");
      }
      leaveOrKick(room, caller, target);
      return ResponseEntity.ok(Map.of());
    }
    throw new IllegalStateException("FakeSynapseHomeserver has no room route for " + path);
  }

  private static boolean maySendState(Room room, String sender, String type) {
    return room.users.getOrDefault(sender, room.usersDefault)
        >= room.events.getOrDefault(type, room.stateDefault);
  }

  private void putPowerLevels(Room room, String sender, Map<String, Object> content) {
    int senderPower = room.users.getOrDefault(sender, room.usersDefault);
    // Like every state event: the level of its own type decides, when the room names one.
    if (senderPower < room.events.getOrDefault("m.room.power_levels", POWER_LEVELS_EVENT_LEVEL)) {
      throw error(
          HttpStatus.FORBIDDEN, "M_FORBIDDEN", "You don't have permission to change power levels");
    }
    Map<String, Integer> next = new HashMap<>();
    asMap(content.get("users"))
        .forEach((user, level) -> next.put(user, ((Number) level).intValue()));
    Set<String> touched = new LinkedHashSet<>(next.keySet());
    touched.addAll(room.users.keySet());
    for (String user : touched) {
      Integer before = room.users.get(user);
      Integer after = next.get(user);
      if (java.util.Objects.equals(before, after)) {
        continue;
      }
      if (after != null && after > senderPower) {
        throw error(HttpStatus.FORBIDDEN, "M_FORBIDDEN", "Cannot set a level above your own");
      }
      if (before != null && before >= senderPower && !user.equals(sender)) {
        throw error(HttpStatus.FORBIDDEN, "M_FORBIDDEN", "Cannot change a level at or above yours");
      }
    }
    var events = new HashMap<String, Integer>();
    asMap(content.get("events"))
        .forEach((type, level) -> events.put(type, ((Number) level).intValue()));
    requireNotAbove(senderPower, room.eventsDefault, level(content, "events_default", 0));
    requireNotAbove(senderPower, room.stateDefault, level(content, "state_default", 50));
    requireNotAbove(senderPower, room.inviteLevel, level(content, "invite", INVITE_LEVEL));
    requireNotAbove(senderPower, room.kickLevel, level(content, "kick", KICK_LEVEL));
    requireNotAbove(senderPower, room.banLevel, level(content, "ban", KICK_LEVEL));
    requireNotAbove(senderPower, room.usersDefault, level(content, "users_default", 0));
    var types = new LinkedHashSet<>(events.keySet());
    types.addAll(room.events.keySet());
    types.forEach(type -> requireNotAbove(senderPower, room.events.get(type), events.get(type)));
    room.users.clear();
    room.users.putAll(next);
    room.events.clear();
    room.events.putAll(events);
    room.eventsDefault = level(content, "events_default", 0);
    room.stateDefault = level(content, "state_default", 50);
    room.inviteLevel = level(content, "invite", INVITE_LEVEL);
    room.kickLevel = level(content, "kick", KICK_LEVEL);
    room.banLevel = level(content, "ban", KICK_LEVEL);
    room.usersDefault = level(content, "users_default", 0);
  }

  private static int level(Map<String, Object> content, String key, int fallback) {
    return content.get(key) instanceof Number number ? number.intValue() : fallback;
  }

  private static void requireNotAbove(int sender, Integer before, Integer after) {
    if (!java.util.Objects.equals(before, after)
        && ((before != null && before > sender) || (after != null && after > sender))) {
      throw error(HttpStatus.FORBIDDEN, "M_FORBIDDEN", "Cannot change a level above your own");
    }
  }

  private void leaveOrKick(Room room, String sender, String target) {
    if (leavesAreRefused) {
      throw error(HttpStatus.INTERNAL_SERVER_ERROR, "M_UNKNOWN", "Internal server error");
    }
    if (sender.equals(target)) {
      room.joined.remove(target);
      room.invited.remove(target);
      room.left.add(target);
      return;
    }
    requireJoined(room, sender);
    int senderPower = room.users.getOrDefault(sender, room.usersDefault);
    int targetPower = room.users.getOrDefault(target, room.usersDefault);
    if (senderPower < room.kickLevel || senderPower <= targetPower) {
      throw error(HttpStatus.FORBIDDEN, "M_FORBIDDEN", "You cannot kick this user");
    }
    room.joined.remove(target);
    room.invited.remove(target);
    room.left.add(target);
  }

  private Map<String, Object> powerLevelsContent(Room room) {
    var content = new HashMap<String, Object>();
    content.put("users", new HashMap<String, Object>(room.users));
    content.put("users_default", room.usersDefault);
    content.put("events_default", room.eventsDefault);
    content.put("state_default", room.stateDefault);
    content.put("invite", room.inviteLevel);
    content.put("kick", room.kickLevel);
    content.put("ban", room.banLevel);
    content.put("redact", 50);
    content.put("events", new HashMap<String, Object>(room.events));
    return content;
  }

  // helpers

  private void requireMayInvite(Room room, String inviter) {
    requireJoined(room, inviter);
    if (room.users.getOrDefault(inviter, room.usersDefault) < room.inviteLevel) {
      throw error(HttpStatus.FORBIDDEN, "M_FORBIDDEN", "You don't have permission to invite");
    }
  }

  private void requireJoined(Room room, String user) {
    if (!room.joined.contains(user)) {
      throw error(HttpStatus.FORBIDDEN, "M_FORBIDDEN", "User is not in the room");
    }
  }

  private void requireAdmin(String caller) {
    if (!adminMxid().equals(caller)) {
      throw error(HttpStatus.FORBIDDEN, "M_FORBIDDEN", "You are not a server admin");
    }
  }

  private static void join(Room room, String user) {
    room.invited.remove(user);
    room.left.remove(user);
    room.joined.add(user);
  }

  private Room room(String roomId) {
    var room = rooms.get(roomId);
    if (room == null) {
      throw error(HttpStatus.NOT_FOUND, "M_NOT_FOUND", "Unknown room");
    }
    return room;
  }

  /** Tokens are {@code token-for:<mxid>}: the fake resolves the caller without a session table. */
  private static String tokenOf(String mxid) {
    return "token-for:" + mxid;
  }

  private String callerOf(HttpEntity<?> entity) {
    String header = entity.getHeaders().getFirst("Authorization");
    if (header == null || !header.startsWith("Bearer token-for:")) {
      return null;
    }
    String mxid = header.substring("Bearer token-for:".length());
    return accounts.contains(mxid) ? mxid : null;
  }

  private static List<String> segments(URI url) {
    var result = new ArrayList<String>();
    for (String segment : url.getRawPath().split("/")) {
      if (!segment.isEmpty()) {
        result.add(UriUtils.decode(segment, StandardCharsets.UTF_8));
      }
    }
    return result;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Object body) {
    return body instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
  }

  private static HttpClientErrorException error(HttpStatus status, String errcode, String message) {
    return HttpClientErrorException.create(
        status,
        status.getReasonPhrase(),
        null,
        ("{\"errcode\":\"" + errcode + "\",\"error\":\"" + message + "\"}")
            .getBytes(StandardCharsets.UTF_8),
        StandardCharsets.UTF_8);
  }
}
