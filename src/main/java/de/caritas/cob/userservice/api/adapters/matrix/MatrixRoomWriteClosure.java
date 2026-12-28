package de.caritas.cob.userservice.api.adapters.matrix;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;

/**
 * ORISO-Frontend#2974 and #2730, ADR-049: a deleted chat is read, but no person writes into it any
 * more, whatever client they use.
 *
 * <p>Raising {@code events_default} alone does not do that: whoever holds the owner level (100), a
 * previous owner included, still posts, and a lower entry in {@code events} bypasses the default.
 * So every person who holds 100 is demoted with their own token (Matrix lets nobody else demote a
 * peer), every content, state and event level goes to 100, and only the technical admin keeps it.
 * Removing and banning have thresholds of their own and go to 100 as well: a moderator could
 * otherwise still take the chat away from its readers, with a reason that everybody sees.
 *
 * <p>The power levels as they were are kept in the room itself, in a state event only the admin's
 * copy of which counts. So an undo restores them, and a closure that is repeated after a crash
 * never takes the closed levels for the original ones. Before the marker is written, its event type
 * goes to the owner level, so that a moderator cannot write over it while the closure still runs.
 * An owner still can until they are demoted; so it is written once more after that, before anything
 * is closed for the others.
 */
@Slf4j
final class MatrixRoomWriteClosure {

  static final String MARKER_EVENT = "org.oriso.write_closure";

  private static final String PREVIOUS = "previous";
  private static final String USERS = "users";
  private static final String EVENTS = "events";
  private static final String USERS_DEFAULT = "users_default";
  private static final String EVENTS_DEFAULT = "events_default";
  private static final String STATE_DEFAULT = "state_default";
  private static final String INVITE = "invite";
  private static final String KICK = "kick";
  private static final String BAN = "ban";
  private static final int CLOSED = 100;

  private final MatrixSynapseService synapse;
  private final MatrixRoomClient rooms;
  private final String adminId;

  MatrixRoomWriteClosure(MatrixSynapseService synapse, MatrixRoomClient rooms, String adminId) {
    this.synapse = synapse;
    this.rooms = rooms;
    this.adminId = adminId;
  }

  /** Whether the technical admin's closure marker is active in this room state. */
  boolean isClosure(List<Map<?, ?>> state) {
    return previousLevels(state) != null;
  }

  /**
   * @return true only when the room's state confirms that no person can write; on false the levels
   *     are put back as far as possible
   */
  boolean close(String roomId) {
    var state = synapse.readRoomState(roomId);
    if (state.isEmpty()) {
      return false;
    }
    Map<String, Object> changedFrom = null;
    try {
      var memberships = memberships(state.get());
      if (nobodyButTheAdminIsIn(memberships)) {
        return true;
      }
      var creators = MatrixRoomClient.unlimitedCreators(state.get());
      if (creators.stream().anyMatch(id -> !adminId.equals(id) && present(memberships, id))) {
        // Room version 12: a creator's power cannot be lowered by anybody.
        log.warn("A room with a creator of unlimited power cannot be closed for writing");
        return false;
      }
      var original = MatrixSynapseService.powerLevelsOf(state.get());
      var stored = previousLevels(state.get());
      var adminToken = synapse.getAdminToken();
      if (adminToken == null || !adminTakesTheOwnerLevel(roomId, memberships, original)) {
        return false;
      }
      changedFrom = stored != null ? stored : original;
      reserveTheMarker(roomId, adminToken);
      rooms.putRoomState(roomId, MARKER_EVENT, Map.of(PREVIOUS, changedFrom), adminToken);
      demoteEveryOtherOwner(roomId, memberships, original);
      rooms.putRoomState(roomId, MARKER_EVENT, Map.of(PREVIOUS, changedFrom), adminToken);
      raiseEveryLevel(roomId, memberships, adminToken);
      if (isClosed(roomId)) {
        return true;
      }
      log.warn("Matrix did not confirm that the room takes no more messages");
    } catch (RuntimeException failure) {
      log.warn("A room could not be closed for writing ({})", failure.getClass().getSimpleName());
    }
    if (changedFrom != null) {
      // An owner may have written over the marker before losing the owner level.
      reopen(roomId, changedFrom);
    }
    return false;
  }

  /**
   * Puts back what {@link #close} changed. A level changed by somebody else meanwhile stays.
   *
   * @return true when nothing is left to restore
   */
  boolean reopen(String roomId) {
    return reopen(roomId, null);
  }

  /**
   * @param known the levels before the closure, when the room no longer has them; else null
   */
  private boolean reopen(String roomId, Map<String, Object> known) {
    var state = synapse.readRoomState(roomId);
    if (state.isEmpty()) {
      return false;
    }
    try {
      var stored = previousLevels(state.get());
      var previous = stored != null ? stored : known;
      if (previous == null) {
        return !hasLostItsMarker(state.get());
      }
      var adminToken = synapse.getAdminToken();
      if (adminToken == null) {
        return false;
      }
      var current = read(roomId, adminToken);
      for (var key : List.of(EVENTS_DEFAULT, STATE_DEFAULT, INVITE, KICK, BAN, USERS_DEFAULT)) {
        int closedValue = key.equals(USERS_DEFAULT) ? 0 : CLOSED;
        var before = previous.get(key);
        if (current.containsKey(key)
            && level(current.get(key), 0) == closedValue
            && !Objects.equals(before, current.get(key))) {
          if (before == null) {
            current.remove(key);
          } else {
            current.put(key, before);
          }
        }
      }
      var events = map(current.get(EVENTS));
      var previousEvents = map(previous.get(EVENTS));
      if (!previousEvents.containsKey(MARKER_EVENT)
          && level(events.get(MARKER_EVENT), 0) == CLOSED) {
        events.remove(MARKER_EVENT);
      }
      previousEvents.forEach(
          (type, before) -> {
            if (events.containsKey(type) && level(events.get(type), 0) == CLOSED) {
              events.put(type, before);
            }
          });
      current.put(EVENTS, events);
      var users = map(current.get(USERS));
      var previousUsers = map(previous.get(USERS));
      previousUsers.forEach(
          (user, before) -> {
            if (!adminId.equals(user)
                && level(before, 0) >= CLOSED
                && level(users.get(user), 0) < CLOSED) {
              users.put(user, before);
            }
          });
      if (level(previous.get(USERS_DEFAULT), 0) >= CLOSED) {
        // These owners had no entry of their own; the closure gave them one with level 0.
        users
            .entrySet()
            .removeIf(
                entry ->
                    !adminId.equals(entry.getKey())
                        && !previousUsers.containsKey(entry.getKey())
                        && level(entry.getValue(), 0) == 0);
      }
      current.put(USERS, users);
      rooms.putPowerLevels(roomId, current, adminToken);
      // The marker goes while the admin may still write state; the admin's own level goes last.
      rooms.putRoomState(roomId, MARKER_EVENT, Map.of(), adminToken);
      restoreTheAdminLevel(roomId, current, previousUsers.get(adminId), adminToken);
      return true;
    } catch (RuntimeException failure) {
      log.warn("A closed room could not be opened again ({})", failure.getClass().getSimpleName());
      return false;
    }
  }

  /**
   * Takes back a level that {@code make_room_admin} handed to a person while the room was being
   * closed: their entry becomes what it was in {@code stateBefore}, read before the grant. Written
   * with the person's own token first, as Matrix lets nobody else lower a peer; the admin's is
   * tried after it, for a level below the admin's own. Never throws.
   *
   * @return true when the person holds no more than before the grant
   */
  boolean withdrawGrant(String roomId, String userId, List<Map<?, ?>> stateBefore) {
    try {
      var before = MatrixSynapseService.powerLevelsOf(stateBefore);
      if (levelOf(before, userId) >= CLOSED) {
        // Nothing was handed out; an owner of before is the closure's own to lower.
        return true;
      }
      var previous = map(before.get(USERS)).get(userId);
      var userToken = synapse.loginAsUserAccessToken(userId);
      // make_room_admin only invites a person who was not in; only a joined member may write.
      if (userToken != null && rooms.getPowerLevels(roomId, userToken).isEmpty()) {
        rooms.joinRoom(roomId, userToken);
      }
      for (var token : new String[] {userToken, synapse.getAdminToken()}) {
        if (token != null && putBack(roomId, userId, previous, token)) {
          return true;
        }
      }
    } catch (RuntimeException failure) {
      log.warn("A granted level could not be withdrawn ({})", failure.getClass().getSimpleName());
      return false;
    }
    log.warn("A level granted in a room closed for deletion could not be withdrawn");
    return false;
  }

  private boolean putBack(String roomId, String userId, Object previous, String token) {
    try {
      var current = read(roomId, token);
      var users = map(current.get(USERS));
      if (!Objects.equals(users.get(userId), previous)) {
        if (previous == null) {
          users.remove(userId);
        } else {
          users.put(userId, previous);
        }
        current.put(USERS, users);
        rooms.putPowerLevels(roomId, current, token);
      }
      return true;
    } catch (RuntimeException refused) {
      return false;
    }
  }

  /** Best effort: the room is open already, and the technical admin is no person who writes. */
  private void restoreTheAdminLevel(
      String roomId, Map<String, Object> current, Object before, String adminToken) {
    var users = map(current.get(USERS));
    if (Objects.equals(before, users.get(adminId))) {
      return;
    }
    if (before == null) {
      users.remove(adminId);
    } else {
      users.put(adminId, before);
    }
    current.put(USERS, users);
    try {
      rooms.putPowerLevels(roomId, current, adminToken);
    } catch (RuntimeException failure) {
      log.warn("The admin kept the owner level ({})", failure.getClass().getSimpleName());
    }
  }

  private boolean adminTakesTheOwnerLevel(
      String roomId, Map<String, String> memberships, Map<String, Object> levels) {
    var joinedByLevel =
        memberships.entrySet().stream()
            .filter(member -> "join".equals(member.getValue()))
            .map(Map.Entry::getKey)
            .filter(id -> !adminId.equals(id))
            .sorted(Comparator.comparingLong((String id) -> levelOf(levels, id)).reversed())
            .toList();
    if (!"join".equals(memberships.get(adminId))
        && joinedByLevel.stream().noneMatch(id -> synapse.ensureAdminInRoom(roomId, id))) {
      return false;
    }
    if (levelOf(levels, adminId) >= CLOSED) {
      return true;
    }
    for (var owner : joinedByLevel) {
      if (levelOf(levels, owner) < CLOSED) {
        break;
      }
      var token = synapse.loginAsUserAccessToken(owner);
      if (token == null) {
        continue;
      }
      var raise = rooms.raiseUserPowerLevel(roomId, adminId, owner, CLOSED, token);
      if (raise == MatrixRoomClient.PowerRaise.RAISED
          || raise == MatrixRoomClient.PowerRaise.ALREADY_HELD) {
        return true;
      }
    }
    var adminToken = synapse.getAdminToken();
    // Directly, not through the gateway: that one refuses a room which is already being closed.
    return rooms.makeRoomAdmin(roomId, adminId, adminToken)
        && rooms.findUserPowerLevel(roomId, adminId, adminToken).orElse(0) >= CLOSED;
  }

  /**
   * State events need 50 by default, so any moderator could replace the only copy of the levels.
   */
  private void reserveTheMarker(String roomId, String adminToken) {
    var current = read(roomId, adminToken);
    var events = map(current.get(EVENTS));
    if (level(events.get(MARKER_EVENT), 0) >= CLOSED) {
      return;
    }
    events.put(MARKER_EVENT, CLOSED);
    current.put(EVENTS, events);
    rooms.putPowerLevels(roomId, current, adminToken);
  }

  private void demoteEveryOtherOwner(
      String roomId, Map<String, String> memberships, Map<String, Object> levels) {
    var owners = new ArrayList<String>();
    memberships.keySet().stream()
        .filter(id -> !adminId.equals(id) && present(memberships, id))
        .filter(id -> levelOf(levels, id) >= CLOSED)
        .sorted()
        .forEach(owners::add);
    for (var owner : owners) {
      var token = synapse.loginAsUserAccessToken(owner);
      if (token == null) {
        throw new IllegalStateException("An owner could not be demoted");
      }
      // Only a joined member may write; whoever was only invited joins for it.
      if ("invite".equals(memberships.get(owner)) && !rooms.joinRoom(roomId, token)) {
        throw new IllegalStateException("An invited owner could not be demoted");
      }
      var current = read(roomId, token);
      var users = map(current.get(USERS));
      users.put(owner, 0);
      current.put(USERS, users);
      rooms.putPowerLevels(roomId, current, token);
    }
  }

  private void raiseEveryLevel(String roomId, Map<String, String> memberships, String adminToken) {
    var current = read(roomId, adminToken);
    current.put(EVENTS_DEFAULT, Math.max(CLOSED, level(current.get(EVENTS_DEFAULT), 0)));
    for (var key : List.of(STATE_DEFAULT, KICK, BAN)) {
      current.put(key, Math.max(CLOSED, level(current.get(key), 50)));
    }
    var events = map(current.get(EVENTS));
    events.replaceAll((type, value) -> level(value, 0) < CLOSED ? CLOSED : value);
    current.put(EVENTS, events);
    if (level(current.get(USERS_DEFAULT), 0) >= CLOSED) {
      // The admin may hold the owner level only by this default and must keep it for the undo.
      var users = map(current.get(USERS));
      users.putIfAbsent(adminId, CLOSED);
      current.put(USERS, users);
      current.put(USERS_DEFAULT, 0);
    }
    // A former owner who has left keeps the entry: nobody but the admin may bring them back.
    if (map(current.get(USERS)).keySet().stream()
        .anyMatch(
            id ->
                !adminId.equals(id)
                    && !present(memberships, id)
                    && levelOf(current, id) >= CLOSED)) {
      current.put(INVITE, Math.max(CLOSED, level(current.get(INVITE), 0)));
    }
    rooms.putPowerLevels(roomId, current, adminToken);
  }

  private boolean isClosed(String roomId) {
    var state = synapse.readRoomState(roomId);
    if (state.isEmpty()) {
      return false;
    }
    var levels = MatrixSynapseService.powerLevelsOf(state.get());
    var memberships = memberships(state.get());
    // Without the marker there would be no way back.
    return previousLevels(state.get()) != null
        && level(levels.get(EVENTS_DEFAULT), 0) >= CLOSED
        && Stream.of(STATE_DEFAULT, KICK, BAN).allMatch(key -> level(levels.get(key), 50) >= CLOSED)
        && level(levels.get(USERS_DEFAULT), 0) < CLOSED
        && map(levels.get(EVENTS)).values().stream().allMatch(value -> level(value, 0) >= CLOSED)
        && memberships.keySet().stream()
            .filter(id -> !adminId.equals(id) && present(memberships, id))
            .allMatch(id -> levelOf(levels, id) < CLOSED);
  }

  /**
   * A closure stopped halfway and an owner had written over the levels it kept: nobody knows what
   * to put back, so the room must not count as opened.
   */
  private boolean hasLostItsMarker(List<Map<?, ?>> state) {
    var events = map(MatrixSynapseService.powerLevelsOf(state).get(EVENTS));
    return level(events.get(MARKER_EVENT), 0) >= CLOSED
        && state.stream()
            .anyMatch(
                event ->
                    MARKER_EVENT.equals(event.get("type"))
                        && "".equals(event.get("state_key"))
                        && !adminId.equals(event.get("sender")));
  }

  private Map<String, Object> previousLevels(List<Map<?, ?>> state) {
    for (var event : state) {
      if (MARKER_EVENT.equals(event.get("type"))
          && "".equals(event.get("state_key"))
          && adminId.equals(event.get("sender"))
          && event.get("content") instanceof Map<?, ?> content
          && content.get(PREVIOUS) instanceof Map<?, ?> previous) {
        return map(previous);
      }
    }
    return null;
  }

  private Map<String, Object> read(String roomId, String token) {
    return rooms
        .getPowerLevels(roomId, token)
        .map(HashMap<String, Object>::new)
        .orElseThrow(() -> new IllegalStateException("Power levels unreadable"));
  }

  private boolean nobodyButTheAdminIsIn(Map<String, String> memberships) {
    return memberships.keySet().stream()
        .noneMatch(id -> !adminId.equals(id) && present(memberships, id));
  }

  private static boolean present(Map<String, String> memberships, String id) {
    return Set.of("join", "invite").contains(String.valueOf(memberships.get(id)));
  }

  private static Map<String, String> memberships(List<Map<?, ?>> state) {
    var result = new HashMap<String, String>();
    for (var event : state) {
      if ("m.room.member".equals(event.get("type"))
          && event.get("state_key") instanceof String user
          && event.get("content") instanceof Map<?, ?> content) {
        result.put(user, String.valueOf(content.get("membership")));
      }
    }
    return result;
  }

  private static long levelOf(Map<String, Object> levels, String user) {
    return level(map(levels.get(USERS)).get(user), level(levels.get(USERS_DEFAULT), 0));
  }

  private static long level(Object raw, long fallback) {
    return MatrixRoomClient.powerLevel(raw, fallback);
  }

  /** A copy that may be changed; an absent object is empty. */
  private static Map<String, Object> map(Object value) {
    var result = new HashMap<String, Object>();
    if (value instanceof Map<?, ?> raw) {
      raw.forEach((key, entry) -> result.put(String.valueOf(key), entry));
    }
    return result;
  }
}
