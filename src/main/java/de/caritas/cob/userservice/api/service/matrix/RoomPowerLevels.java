package de.caritas.cob.userservice.api.service.matrix;

import java.util.Map;

/** Interpret the same Matrix power state for takeover and later owner recovery. */
public final class RoomPowerLevels {
  private RoomPowerLevels() {}

  public static int eventsDefaultOf(Map<String, Object> levels) {
    return powerLevelOf(levels.get("events_default"), 0);
  }

  public static int powerOfMember(Map<String, Object> levels, String member) {
    Map<?, ?> users = levels.get("users") instanceof Map<?, ?> map ? map : Map.of();
    return powerLevelOf(users.get(member), powerLevelOf(levels.get("users_default"), 0));
  }

  public static int requiredToChangePower(Map<String, Object> levels) {
    int fallback = powerLevelOf(levels.get("state_default"), 50);
    return levels.get("events") instanceof Map<?, ?> events
        ? powerLevelOf(events.get("m.room.power_levels"), fallback)
        : fallback;
  }

  private static int powerLevelOf(Object value, int fallback) {
    if (value instanceof Number number) {
      return number.intValue();
    }
    try {
      return value == null ? fallback : Integer.parseInt(String.valueOf(value));
    } catch (NumberFormatException malformed) {
      return fallback;
    }
  }
}
