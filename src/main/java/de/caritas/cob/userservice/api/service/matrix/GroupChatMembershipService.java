package de.caritas.cob.userservice.api.service.matrix;

import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixIdentifierRedactor;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixRoomClient.LeaveResponse;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.exception.matrix.MatrixInviteUserException;
import de.caritas.cob.userservice.api.helper.ColleagueChatDisplayName;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.MatrixIds;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Answers "who is still in this group chat?" from the Matrix room state.
 *
 * <p>The Matrix room membership (Synapse admin API) is the source of truth because it is the only
 * membership record that is reliably maintained in the Matrix-only world: consultants join the room
 * on chat creation, askers join through their Matrix clients. The database relations are write-only
 * snapshots ({@code group_chat_participant} records creation-time invitees only, {@code user_chat}
 * was never cleaned up on leave) and would under-count, risking wrong deletion.
 *
 * <p>All decisions fail safe: when the room state cannot be determined, the chat is treated as
 * still having members, so it is never deleted on uncertainty.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GroupChatMembershipService {

  /**
   * Prefix of the technical group chat system users created by {@code
   * CreateChatFacade#resolveOrCreateGroupChatSystemUser} ({@code group-chat-system} and {@code
   * group-chat-system-<tenantId>}). These accounts must never count as chat members.
   */
  private static final String GROUP_CHAT_SYSTEM_USER_PREFIX = "group-chat-system";

  private final MatrixSynapseService matrixSynapseService;
  private final ConsultantRepository consultantRepository;
  private final UserRepository userRepository;
  private final MatrixIdentifierRedactor redactor;
  private final ConsultantDisplayNameResolver consultantDisplayNameResolver;

  /**
   * Best-effort removal of the leaving member from the chat's Matrix room. Failures are logged but
   * never abort the leave operation.
   *
   * @param chat the group chat being left
   * @param leavingMatrixUserId the full Matrix user ID of the leaving member, may be null
   */
  public void removeLeavingMemberFromRoom(Chat chat, String leavingMatrixUserId) {
    var matrixRoomId = resolveMatrixRoomId(chat);
    removeMemberFromRoom(matrixRoomId, leavingMatrixUserId);
  }

  /** Removal is successful only when Matrix confirms that no membership remains. */
  public boolean removeLeavingMemberFromRoomAndConfirm(Chat chat, String memberId) {
    var roomId = resolveMatrixRoomId(chat);
    return removeMemberFromRoomAndConfirm(roomId, memberId);
  }

  public boolean removeMemberFromRoomAndConfirm(String roomId, String memberId) {
    var membership = isMemberInRoom(roomId, memberId);
    if (membership.isPresent() && !membership.get()) return true;
    removeMemberFromRoom(roomId, memberId);
    return isMemberInRoom(roomId, memberId).map(present -> !present).orElse(false);
  }

  /** A roster exit must also clear a pending invite. An unreadable state remains unconfirmed. */
  public Departure removeRosterMemberAndConfirm(String roomId, String memberId) {
    if (isBlank(roomId) || isBlank(memberId)) {
      return Departure.NOT_SENT;
    }
    if (matrixSynapseService.isOutOfRoom(roomId, memberId).orElse(false)) {
      return Departure.CONFIRMED;
    }
    String token;
    try {
      token = matrixSynapseService.loginAsUserAccessToken(memberId);
    } catch (RuntimeException exception) {
      log.warn(
          "Could not obtain a Matrix token for a roster departure ({})",
          exception.getClass().getSimpleName());
      return Departure.NOT_SENT;
    }
    if (isBlank(token)) {
      return Departure.NOT_SENT;
    }
    var response = matrixSynapseService.requestRoomDeparture(roomId, token);
    if (matrixSynapseService.isOutOfRoom(roomId, memberId).orElse(false)) {
      return Departure.CONFIRMED;
    }
    if (response == LeaveResponse.ACCEPTED) {
      return Departure.ACKNOWLEDGED;
    }
    if (response == LeaveResponse.REJECTED || response == LeaveResponse.FORBIDDEN_OR_MISSING) {
      return Departure.REJECTED;
    }
    return Departure.UNKNOWN;
  }

  public enum Departure {
    CONFIRMED,
    ACKNOWLEDGED,
    NOT_SENT,
    REJECTED,
    UNKNOWN
  }

  /**
   * Invites a member to a group chat's Matrix room and accepts the invitation on their behalf.
   *
   * @return {@code true} only when the member is joined (or was already joined)
   */
  public boolean addMemberToRoom(Chat chat, String memberMatrixUserId) {
    var matrixRoomId = resolveMatrixRoomId(chat);
    var ownerMatrixUserId =
        chat == null || chat.getChatOwner() == null ? null : chat.getChatOwner().getMatrixUserId();
    return addMemberToRoom(matrixRoomId, ownerMatrixUserId, memberMatrixUserId);
  }

  /** Returns empty when Matrix cannot establish the member's state; callers must retry safely. */
  public Optional<Boolean> isMemberInRoom(Chat chat, String memberMatrixUserId) {
    var matrixRoomId = resolveMatrixRoomId(chat);
    return isMemberInRoom(matrixRoomId, memberMatrixUserId);
  }

  public Optional<Boolean> isMemberInRoom(String matrixRoomId, String memberMatrixUserId) {
    if (isBlank(matrixRoomId) || isBlank(memberMatrixUserId)) {
      return Optional.empty();
    }
    return matrixSynapseService
        .getRoomMembers(matrixRoomId)
        .map(members -> members.contains(memberMatrixUserId));
  }

  /**
   * Invites and joins a member when the target room is not yet persisted on the {@link Chat}.
   * Repetitive chats use this while constructing their next occurrence, before the old room is
   * replaced in the database.
   */
  public boolean addMemberToRoom(
      String matrixRoomId, String ownerMatrixUserId, String memberMatrixUserId) {
    if (isBlank(matrixRoomId) || isBlank(memberMatrixUserId) || isBlank(ownerMatrixUserId)) {
      return false;
    }

    try {
      var ownerToken = matrixSynapseService.loginAsUserAccessToken(ownerMatrixUserId);
      if (isBlank(ownerToken)) {
        return false;
      }

      try {
        matrixSynapseService.inviteUserToRoom(matrixRoomId, memberMatrixUserId, ownerToken);
      } catch (MatrixInviteUserException e) {
        var message = e.getMessage();
        if (message == null
            || (!message.contains("already in the room") && !message.contains("already invited"))) {
          log.warn(
              "Could not invite member {} to Matrix room {}: {}",
              redactor.pseudonym(memberMatrixUserId),
              matrixRoomId,
              redactor.scrub(message));
          return false;
        }
      }

      var memberToken = matrixSynapseService.loginAsUserAccessToken(memberMatrixUserId);
      return !isBlank(memberToken) && matrixSynapseService.joinRoom(matrixRoomId, memberToken);
    } catch (Exception e) {
      log.warn(
          "Could not join member {} to Matrix room {}: {}",
          redactor.pseudonym(memberMatrixUserId),
          matrixRoomId,
          redactor.scrub(e.getMessage()));
      return false;
    }
  }

  /**
   * Makes sure the group's owner is joined to the room and may invite into it, before anyone is
   * invited in the owner's name.
   *
   * <p>A room prepared for the next occurrence was created by whoever owned the group then. After
   * an ownership change the current owner is an ordinary member of it, or not in it at all, and
   * Matrix refuses their invites. The technical Matrix admin closes that gap: {@code
   * make_room_admin} acts through the joined member who holds the most power (the former owner),
   * gives the current owner the same power and invites them when they are not joined yet. Where no
   * joined member holds power any more, a force-join is tried instead; the final power check then
   * decides.
   *
   * <p>Never throws and logs no Matrix user ID.
   *
   * @return {@code true} only when the owner is joined and holds the power to invite
   */
  public boolean ensureOwnerCanInvite(String matrixRoomId, String ownerMatrixUserId) {
    if (isBlank(matrixRoomId) || isBlank(ownerMatrixUserId)) {
      return false;
    }

    try {
      var members = matrixSynapseService.getRoomMembers(matrixRoomId);
      if (members.isEmpty()) {
        return false;
      }
      var ownerToken = matrixSynapseService.loginAsUserAccessToken(ownerMatrixUserId);
      if (isBlank(ownerToken)) {
        return false;
      }
      var joined = members.get().contains(ownerMatrixUserId);
      if (joined && holdsInvitePower(matrixRoomId, ownerMatrixUserId, ownerToken)) {
        return true;
      }

      var raised = matrixSynapseService.makeRoomAdmin(matrixRoomId, ownerMatrixUserId);
      if (!joined
          && !(raised && matrixSynapseService.joinRoom(matrixRoomId, ownerToken))
          && !matrixSynapseService.forceJoinUserToRoom(
              matrixRoomId, ownerMatrixUserId, members.get())) {
        log.warn("Could not join the group owner to Matrix room {}", matrixRoomId);
        return false;
      }
      if (!holdsInvitePower(matrixRoomId, ownerMatrixUserId, ownerToken)) {
        log.warn("The group owner holds no power to invite into Matrix room {}", matrixRoomId);
        return false;
      }
      return true;
    } catch (Exception e) {
      log.warn(
          "Could not make the group owner a member of Matrix room {}: {}",
          matrixRoomId,
          redactor.scrub(e.getMessage()));
      return false;
    }
  }

  /** Unreadable power levels count as no power, so the caller repairs or fails closed. */
  private boolean holdsInvitePower(String matrixRoomId, String matrixUserId, String token) {
    var levels = matrixSynapseService.getPowerLevels(matrixRoomId, token);
    if (levels.isEmpty()) {
      return false;
    }
    var content = levels.get();
    var power = content.get("users_default");
    if (content.get("users") instanceof Map<?, ?> users && users.get(matrixUserId) != null) {
      power = users.get(matrixUserId);
    }
    return level(power) >= level(content.get("invite"));
  }

  /** Matrix treats a missing power level as 0. */
  private static long level(Object value) {
    return value instanceof Number number ? number.longValue() : 0;
  }

  /**
   * Best-effort removal of a member from a Matrix room, using the member's own admin-minted access
   * token to leave the room. Failures are logged but never thrown, so the caller's flow continues.
   *
   * <p>Leaving is idempotent (already-gone counts as success) and needs no moderator token.
   *
   * @param matrixRoomId the Matrix room ID, may be blank
   * @param memberMatrixUserId the full Matrix user ID to remove, may be blank
   */
  public void removeMemberFromRoom(String matrixRoomId, String memberMatrixUserId) {
    leaveRoomAsMember(matrixRoomId, memberMatrixUserId);
  }

  /**
   * Takes a participant out of the chat's Matrix room. For a members-only chat the room is the
   * access: a participant who stays joined keeps reading an encrypted room whose database record
   * says they are gone. So there a failed leave is not swallowed but reported as {@code 502 Bad
   * Gateway}; the caller runs in the transaction that deletes the participation, which therefore
   * rolls back and can simply be repeated. For any other chat the removal stays best effort.
   *
   * @param chat the group chat the participant is removed from
   * @param memberMatrixUserId the full Matrix user ID of the participant, may be blank
   */
  public void removeParticipantFromRoom(Chat chat, String memberMatrixUserId) {
    var matrixRoomId = resolveMatrixRoomId(chat);
    var left = leaveRoomAsMember(matrixRoomId, memberMatrixUserId);
    if (!left && chat != null && chat.isMembersOnly()) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.INTERNAL_CHAT_MEMBERSHIP_FAILED, HttpStatus.BAD_GATEWAY);
    }
  }

  /**
   * Takes a member out of a room by room id (a supervision side room has no {@link Chat}) and
   * reports a failed leave as {@code 502 Bad Gateway}, like {@link #removeParticipantFromRoom} for
   * a members-only chat. Call inside the transaction that ends the member's access, so a failure
   * rolls it back and the request can be repeated.
   */
  public void removeMemberFromRoomOrFail(String matrixRoomId, String memberMatrixUserId) {
    if (!leaveRoomAsMember(matrixRoomId, memberMatrixUserId)) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.INTERNAL_CHAT_MEMBERSHIP_FAILED, HttpStatus.BAD_GATEWAY);
    }
  }

  /**
   * Leaves with the member's own admin-minted token. Idempotent (already-gone counts as success)
   * and never throws.
   *
   * @return {@code false} only when the member may still be joined; {@code true} when they left,
   *     were gone already, or there was no room or member to leave
   */
  private boolean leaveRoomAsMember(String matrixRoomId, String memberMatrixUserId) {
    if (isBlank(matrixRoomId) || isBlank(memberMatrixUserId)) {
      return true;
    }
    try {
      var memberToken = matrixSynapseService.loginAsUserAccessToken(memberMatrixUserId);
      if (memberToken == null) {
        log.warn(
            "Could not mint Matrix token for {}; member stays in room {}",
            redactor.pseudonym(memberMatrixUserId),
            matrixRoomId);
        return false;
      }
      if (!matrixSynapseService.leaveRoom(matrixRoomId, memberToken)) {
        log.warn(
            "Could not remove member {} from Matrix room {}",
            redactor.pseudonym(memberMatrixUserId),
            matrixRoomId);
        return false;
      }
      return true;
    } catch (Exception e) {
      log.warn(
          "Matrix room leave failed for member {} in room {}: {}",
          redactor.pseudonym(memberMatrixUserId),
          matrixRoomId,
          redactor.scrub(e.getMessage()));
      return false;
    }
  }

  /**
   * Determines whether any human member (consultant or adviceseeker) other than the leaving user is
   * still joined to the chat's Matrix room. Technical accounts (Synapse admin, agency service
   * accounts, group chat system users) do not count.
   *
   * @param chat the group chat being left
   * @param leavingMatrixUserId the full Matrix user ID of the leaving member, may be null
   * @return true when other human members remain or the room state cannot be determined (fail
   *     safe), false only when the room is verifiably empty of other human members
   */
  public boolean hasRemainingHumanMembers(Chat chat, String leavingMatrixUserId) {
    var matrixRoomId = resolveMatrixRoomId(chat);
    if (isBlank(matrixRoomId)) {
      log.warn(
          "Chat {} has no Matrix room id; keeping the chat because remaining members cannot be"
              + " determined",
          chat.getId());
      return true;
    }

    var members = matrixSynapseService.getRoomMembers(matrixRoomId);
    if (members.isEmpty()) {
      log.warn(
          "Could not read members of Matrix room {} for chat {}; keeping the chat",
          matrixRoomId,
          chat.getId());
      return true;
    }

    // The answer decides whether the chat and its room are deleted. A colleague admitted from
    // another Träger (recipient scope PLATFORM) must count as present, so the accounts are looked
    // up across Träger; under the leaver's own Träger they would read as unknown accounts.
    return TenantContext.supplyAcrossTenants(
        () ->
            members.get().stream()
                .filter(memberId -> !memberId.equals(leavingMatrixUserId))
                .anyMatch(this::isHumanAppMember));
  }

  /**
   * A human member of a group chat room, resolved from a Matrix user ID to the matching application
   * account (consultant or adviceseeker). Technical accounts are never represented here.
   *
   * @param matrixUserId the full Matrix user ID (e.g. {@code @user:server})
   * @param accountId the application account ID ({@link Consultant#getId()} or {@link
   *     User#getUserId()})
   * @param username the application username, decoded where relevant
   * @param displayName the display name to show in the UI, or {@code null} when unknown
   * @param consultant {@code true} for a consultant, {@code false} for an adviceseeker
   */
  public record ResolvedRoomMember(
      String matrixUserId,
      String accountId,
      String username,
      String displayName,
      boolean consultant,
      String avatarKind,
      String avatarId) {}

  /**
   * Resolves the current human members of a Matrix room to their application accounts.
   *
   * <p>Performs exactly one Synapse call ({@link MatrixSynapseService#getRoomMembers}) followed by
   * cheap database look-ups per member — never a Synapse call per member — so it is safe to use on
   * hot paths. Technical accounts (Synapse admin, agency service accounts, group chat system users)
   * are filtered out.
   *
   * <p>Returns an empty list when the room state cannot be determined. Callers that use the result
   * for a read-only purpose (member lists, notification fan-out) can treat empty as "nobody to act
   * on"; callers that use it to drive a destructive decision must NOT — they should first consult
   * {@link #hasRemainingHumanMembers} or otherwise guard against the empty-on-uncertainty case.
   *
   * @param matrixRoomId the Matrix room ID, may be blank
   * @return the resolved human members, or an empty list when unknown / no human members
   */
  public List<ResolvedRoomMember> resolveHumanMembers(String matrixRoomId) {
    return resolveHumanMembers(matrixRoomId, false);
  }

  /**
   * As {@link #resolveHumanMembers(String)}, with the naming rule of the room's audience.
   *
   * @param matrixRoomId the Matrix room ID, may be blank
   * @param colleagueOnly {@code true} only for an internal group chat of colleagues ({@link
   *     ColleagueChatDisplayName#isColleagueOnly}): counsellors are then listed by name. Otherwise
   *     an advice seeker may read the list, and a counsellor is shown under display name or
   *     username, never the real name (ORISO-UserService#1203).
   * @return the resolved human members, or an empty list when unknown / no human members
   */
  public List<ResolvedRoomMember> resolveHumanMembers(String matrixRoomId, boolean colleagueOnly) {
    if (isBlank(matrixRoomId)) {
      return List.of();
    }

    var members = matrixSynapseService.getRoomMembers(matrixRoomId);
    if (members.isEmpty()) {
      log.warn(
          "Could not read members of Matrix room {}; treating as no resolvable members",
          matrixRoomId);
      return List.of();
    }

    return members.get().stream()
        .map(member -> resolveMember(member, colleagueOnly))
        .filter(java.util.Objects::nonNull)
        .toList();
  }

  private ResolvedRoomMember resolveMember(String matrixUserId) {
    return resolveMember(matrixUserId, false);
  }

  private ResolvedRoomMember resolveMember(String matrixUserId, boolean colleagueOnly) {
    // The caller already proved this exact MXID is in this room. Tenant filtering must not
    // silently drop a legitimately invited external participant during rotation or retention.
    try {
      return TenantContext.supplyAcrossTenants(
          () -> resolveJoinedIdentity(matrixUserId, colleagueOnly));
    } catch (RuntimeException ambiguousOrUnavailable) {
      throw new CustomValidationHttpStatusException(
          de.caritas.cob.userservice.api.exception.httpresponses.customheader
              .HttpStatusExceptionReason.DPA_POLICY_UNAVAILABLE,
          HttpStatus.BAD_GATEWAY);
    }
  }

  private ResolvedRoomMember resolveJoinedIdentity(String matrixUserId, boolean colleagueOnly) {
    var consultant = consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(matrixUserId);
    var user = userRepository.findByMatrixUserIdAndDeleteDateIsNull(matrixUserId);
    if (consultant.isPresent() && user.isPresent())
      throw new IllegalStateException("Ambiguous room-member identity");
    if (consultant.isPresent()) {
      var c = consultant.get();
      return new ResolvedRoomMember(
          matrixUserId,
          c.getId(),
          c.getUsername(),
          // Advice seekers read this list (/users/chat/{id}/members), so the public rule applies:
          // display name or username, never the real name (ORISO-UserService#1203). Colleagues
          // among themselves see names.
          colleagueOnly
              ? ColleagueChatDisplayName.of(c)
              : consultantDisplayNameResolver.resolveMatrixDisplayName(c),
          true,
          c.getAvatarKind() == null ? null : c.getAvatarKind().name(),
          c.getAvatarId());
    }

    if (user.isPresent() && !isGroupChatSystemUser(user.get())) {
      var u = user.get();
      return new ResolvedRoomMember(
          matrixUserId,
          u.getUserId(),
          u.getUsername(),
          u.getUsername(),
          false,
          null,
          u.getAvatarId());
    }

    // Unknown Matrix ID (technical account, deleted account, or foreign homeserver user).
    return null;
  }

  private boolean isHumanAppMember(String matrixUserId) {
    return resolveMember(matrixUserId) != null;
  }

  private boolean isGroupChatSystemUser(User user) {
    return user.getUserId() != null && user.getUserId().startsWith(GROUP_CHAT_SYSTEM_USER_PREFIX);
  }

  /** Whether the member is banned from the chat's room; empty when unknown. */
  public Optional<Boolean> isBannedFromRoom(Chat chat, String memberMatrixUserId) {
    var matrixRoomId = resolveMatrixRoomId(chat);
    if (isBlank(matrixRoomId) || isBlank(memberMatrixUserId)) {
      return Optional.empty();
    }
    return matrixSynapseService.isBannedFromRoom(matrixRoomId, memberMatrixUserId);
  }

  /**
   * Resolves the Matrix room ID of a group chat.
   *
   * @param chat the group chat, may be null
   * @return the Matrix room ID, or {@code null} when the chat has no Matrix room
   */
  public String resolveMatrixRoomId(Chat chat) {
    if (chat == null) {
      return null;
    }
    return MatrixIds.isRoomId(chat.getMatrixRoomId()) ? chat.getMatrixRoomId() : null;
  }

  /**
   * Resolves the Matrix room ID of a session.
   *
   * @param session the session, may be null
   * @return the Matrix room ID, or {@code null} when the session has no Matrix room
   */
  public String resolveMatrixRoomId(Session session) {
    if (session == null) {
      return null;
    }
    return MatrixIds.isRoomId(session.getMatrixRoomId()) ? session.getMatrixRoomId() : null;
  }
}
