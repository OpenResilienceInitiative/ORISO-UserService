package de.caritas.cob.userservice.api.service.matrixrtc;

/**
 * What the call policy needs to know about the conversation behind a Matrix room.
 *
 * @param consultingTypeId the form of counselling the conversation belongs to; {@code null} when
 *     there is none to tell
 * @param followsConsultingType whether the form of counselling decides if calls are offered. False
 *     for a supervision room (staff to staff) and for a team discussion whose parent session is
 *     gone: there is nothing to read, and such a room was never closed by it.
 * @param calendarMembers who a private group appointment room admits to its call; null for any
 *     other room
 * @param callAgencies the agencies whose call settings a private group appointment room combines
 *     (strictest wins, Frank 21 Dec 2026); null or empty when no agency narrows the call
 */
record MatrixRtcPolicyContext(
    Long tenantId,
    ChatType chatType,
    Integer consultingTypeId,
    boolean followsConsultingType,
    java.util.Set<String> calendarMembers,
    java.util.Set<Long> callAgencies) {
  MatrixRtcPolicyContext(
      Long tenantId, ChatType chatType, Integer consultingTypeId, boolean followsConsultingType) {
    this(tenantId, chatType, consultingTypeId, followsConsultingType, null, null);
  }

  enum ChatType {
    ANONYMOUS,
    ONE_ON_ONE,
    GROUP,
    SUPERVISION
  }
}
