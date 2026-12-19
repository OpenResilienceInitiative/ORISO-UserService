package de.caritas.cob.userservice.api.port.out;

import java.util.Map;
import java.util.Set;

/** Current joined membership in requested rooms that are visible to the caller. */
public interface CalendarRoomMembership {
  Map<String, Set<String>> joinedMembers(String viewerMatrixId, Set<String> rooms);
}
