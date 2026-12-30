package de.caritas.cob.userservice.api.facade;

import static org.apache.commons.lang3.BooleanUtils.isFalse;
import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.actions.chat.ChatReCreator;
import de.caritas.cob.userservice.api.actions.chat.MatrixChatShutdownService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ChatPermissionVerifier;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.api.service.ChatService;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.archive.CircleDeletionGuard;
import de.caritas.cob.userservice.api.service.chat.GroupChatRoleService;
import de.caritas.cob.userservice.api.service.chat.GroupCounsellingDpaPolicy;
import de.caritas.cob.userservice.api.service.chat.GroupWaitingRoomService;
import de.caritas.cob.userservice.api.service.chat.RecurringGroupStopCoordinator;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.service.user.UserService;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** Facade for capsuling to join a chat. */
@Service
@RequiredArgsConstructor
public class JoinAndLeaveChatFacade {

  private final ChatService chatService;
  private final ChatPermissionVerifier chatPermissionVerifier;
  private final ConsultantService consultantService;
  private final UserService userService;
  private final ChatReCreator chatReCreator;
  private final GroupChatMembershipService groupChatMembershipService;
  private final MatrixChatShutdownService matrixChatShutdownService;
  private final GroupChatRoleService groupChatRoleService;
  private final GroupCounsellingDpaPolicy groupCounsellingDpaPolicy;
  private final MatrixSynapseService matrixSynapseService;
  private final RecurringGroupStopCoordinator recurringStops;
  private final GroupWaitingRoomService groupWaitingRoom;
  private final UserChatRepository userChatRepository;

  public void joinChat(Long chatId, AuthenticatedUser authenticatedUser) {
    Chat chat = getChat(chatId);
    if (chat.isAppointmentRoom())
      throw new de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException(
          "Use the calendar invitation.");
    this.chatPermissionVerifier.verifyPermissionForChat(chat);
    if (ChatConverter.conversationTypeOf(chat) == ConversationType.SELF_HELP) {
      recurringStops.withLockedOccurrence(
          chat,
          locked -> {
            this.chatPermissionVerifier.verifyPermissionForChat(locked);
            joinCurrentOccurrence(locked, authenticatedUser, chatId);
            return null;
          });
      return;
    }
    joinCurrentOccurrence(chat, authenticatedUser, chatId);
  }

  private void joinCurrentOccurrence(
      Chat chat, AuthenticatedUser authenticatedUser, Long requestedChatId) {
    // Checked again on the occurrence this join works on (the locked row for a circle):
    // nobody is added to the room of a circle the moderation has not started.
    CircleDeletionGuard.requireNotDeleted(chat);
    requireStarted(chat);
    requireMatrixRoom(chat);
    String matrixUserId = retrieveMatrixUserId(authenticatedUser);
    if (!isBlank(matrixUserId)
        && ChatConverter.conversationTypeOf(chat) == ConversationType.SELF_HELP) {
      // A current JOIN establishes continuation for this caller in every occurrence.
      var joinedMembers =
          matrixSynapseService
              .getRoomMembers(groupChatMembershipService.resolveMatrixRoomId(chat))
              .orElseThrow(this::unavailableMembership);
      if (joinedMembers.stream()
          .anyMatch(
              member ->
                  member == null
                      || !member.startsWith("@")
                      || member.indexOf(':') < 2
                      || member.endsWith(":"))) {
        throw unavailableMembership();
      }
      if (joinedMembers.contains(matrixUserId)) {
        return;
      }
      requireAdmissionToCallCircle(chat, authenticatedUser, requestedChatId);
      if (isNewAdviceSeeker(chat, authenticatedUser)) {
        groupCounsellingDpaPolicy.requireNewAdviceSeeker(chat, matrixUserId);
      } else {
        groupCounsellingDpaPolicy.requireAuthorizedEnrolment(chat, matrixUserId);
      }
    }
    if (isBlank(matrixUserId)) {
      throw new InternalServerErrorException(
          String.format("User with id %s has no Matrix user ID.", authenticatedUser.getUserId()));
    }
    if (!groupChatMembershipService.addMemberToRoom(chat, matrixUserId)) {
      // Matrix refuses to re-invite a banned member; say so instead of failing with 500.
      if (groupChatMembershipService.isBannedFromRoom(chat, matrixUserId).orElse(false)) {
        throw new CustomValidationHttpStatusException(
            HttpStatusExceptionReason.USER_BANNED_FROM_CHAT, HttpStatus.FORBIDDEN);
      }
      throw new InternalServerErrorException(
          String.format(
              "User with id %s could not join the Matrix group chat.",
              authenticatedUser.getUserId()));
    }
  }

  /**
   * ORISO-UserService#1747: in an audio or video self-help circle an advice seeker knocks and a
   * moderator lets them in (ORISO-Frontend#2237). The client only joins after that, but the server
   * has to hold the line too: otherwise anyone with the invitation link could call {@code /join}
   * and skip the waiting room. Counsellors and people already in the room are not affected.
   */
  private void requireAdmissionToCallCircle(
      Chat chat, AuthenticatedUser authenticatedUser, Long requestedChatId) {
    if (authenticatedUser.isConsultant() || !GroupWaitingRoomService.requiresAdmission(chat)) {
      return;
    }
    if (!groupWaitingRoom.isAdmitted(requestedChatId, authenticatedUser.getUserId())) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.GROUP_ADMISSION_REQUIRED, HttpStatus.FORBIDDEN);
    }
  }

  /** Counsellors are colleagues, and an enrolled advice seeker already belongs to the group. */
  private boolean isNewAdviceSeeker(Chat chat, AuthenticatedUser authenticatedUser) {
    return !authenticatedUser.isConsultant()
        && userService
            .getUserViaAuthenticatedUser(authenticatedUser)
            .map(user -> userChatRepository.findByChatAndUser(chat, user).isEmpty())
            .orElse(false);
  }

  private CustomValidationHttpStatusException unavailableMembership() {
    return new CustomValidationHttpStatusException(
        HttpStatusExceptionReason.DPA_POLICY_UNAVAILABLE, HttpStatus.BAD_GATEWAY);
  }

  public void verifyCanModerate(Long chatId) {
    Chat chat = getChat(chatId);
    this.chatPermissionVerifier.verifyCanModerateChat(chat);
  }

  /**
   * Leave a chat.
   *
   * <p>The "was this the last member?" decision is answered from the Matrix room state via {@link
   * GroupChatMembershipService}.
   *
   * @param chatId the id of the chat
   * @param authenticatedUser the authenticated user
   */
  public void leaveChat(Long chatId, AuthenticatedUser authenticatedUser) {
    Chat chat = getChat(chatId);
    // Only the private room of advice seekers is left through the calendar; colleagues leave the
    // team room of an appointment like any internal chat.
    if (de.caritas.cob.userservice.api.service.calendar.CalendarRoomAccess.concerns(chat))
      throw new de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException(
          "Use the calendar invitation.");
    this.chatPermissionVerifier.verifyPermissionForChat(chat);
    // The last person to leave closes the circle and its room, which the window has to keep.
    CircleDeletionGuard.requireNotDeleted(chat);
    requireMatrixRoom(chat);
    if (chat.isRepetitive()
        && ChatConverter.conversationTypeOf(chat) == ConversationType.SELF_HELP) {
      LastDeparture last =
          recurringStops.withLockedOccurrence(
              chat,
              locked -> {
                // The deletion may have committed between the check above and this lock.
                CircleDeletionGuard.requireNotDeleted(locked);
                this.chatPermissionVerifier.verifyPermissionForChat(locked);
                requireMatrixRoom(locked);
                var leaver = leaveAndFindLast(locked, authenticatedUser);
                return leaver == null ? null : new LastDeparture(locked, leaver);
              });
      if (last != null) {
        if (last.chat().nextStart() != null) {
          recurringStops.stopAfterLastLeave(last.chat(), last.matrixUserId());
        } else {
          recurringStops.withLockedOccurrence(
              last.chat(),
              locked -> {
                CircleDeletionGuard.requireNotDeleted(locked);
                if (!groupChatMembershipService.hasRemainingHumanMembers(
                    locked, last.matrixUserId())) finishLastLeave(locked);
                return null;
              });
        }
      }
      return;
    }
    if (ChatConverter.conversationTypeOf(chat) == ConversationType.SELF_HELP) {
      // Only a self-help circle can wait for its deletion; the deletion takes the same locks.
      recurringStops.withLockedCircle(
          chat,
          locked -> {
            if (leaveAndFindLast(locked, authenticatedUser) != null) finishLastLeave(locked);
            return null;
          });
      return;
    }
    if (leaveAndFindLast(chat, authenticatedUser) != null) finishLastLeave(chat);
  }

  private record LastDeparture(Chat chat, String matrixUserId) {}

  private String leaveAndFindLast(Chat chat, AuthenticatedUser authenticatedUser) {
    Optional<Consultant> leavingConsultant =
        consultantService.getConsultantViaAuthenticatedUser(authenticatedUser);
    Optional<User> leavingUser =
        leavingConsultant.isPresent()
            ? Optional.empty()
            : userService.getUserViaAuthenticatedUser(authenticatedUser);
    String leavingMatrixUserId =
        leavingConsultant
            .map(Consultant::getMatrixUserId)
            .or(() -> leavingUser.map(User::getMatrixUserId))
            .orElse(null);
    if (isBlank(leavingMatrixUserId)) {
      throw new InternalServerErrorException(
          String.format("User with id %s has no Matrix user ID.", authenticatedUser.getUserId()));
    }
    if (chat.isRepetitive()) {
      chatReCreator.removeFromPreparedRoom(chat, leavingMatrixUserId);
    }
    if (leavingConsultant.isPresent()) {
      groupChatRoleService.leaveSeries(chat, leavingConsultant.get());
    } else {
      groupChatMembershipService.removeLeavingMemberFromRoom(chat, leavingMatrixUserId);
      leavingUser.ifPresent(leaver -> chatService.deleteUserChatRelation(chat, leaver));
    }

    return groupChatMembershipService.hasRemainingHumanMembers(chat, leavingMatrixUserId)
        ? null
        : leavingMatrixUserId;
  }

  private void finishLastLeave(Chat chat) {
    if (chat.isRepetitive()) {
      if (chat.nextStart() != null) {
        var matrixRoomId = chatReCreator.recreateMessengerChat(chat);
        chatReCreator.updateAsNextChat(chat, matrixRoomId);
      } else {
        matrixChatShutdownService.shutdownRoom(chat);
        chat.setActive(false);
        chatService.saveChat(chat);
      }
    } else {
      chatService.deleteChat(chat);
      if (!chat.isMembersOnly()) {
        // A members-only room was purged strictly by deleteChat, in its transaction. A second purge
        // here could fail after everything is gone and report an error for a stop that worked.
        matrixChatShutdownService.shutdownRoom(chat);
      }
    }
  }

  private Chat getChat(Long chatId) {
    Chat chat =
        chatService
            .getChat(chatId)
            .orElseThrow(() -> new NotFoundException("Chat with id %s not found", chatId));

    // A deletion also stops the circle; its own reason tells the client that it will not start.
    CircleDeletionGuard.requireNotDeleted(chat);
    requireStarted(chat);
    return chat;
  }

  /**
   * Live circle, 4 Dec 2026: an advice seeker who pressed "Beitreten" in the waiting room before
   * the start must not land in the circle's room. A join or leave of a chat that is not running is
   * a 409 with {@link HttpStatusExceptionReason#GROUP_CHAT_NOT_STARTED}, so the client can keep the
   * person waiting instead of showing an error. A waiting-room admission does not change this.
   */
  private static void requireStarted(Chat chat) {
    if (isFalse(chat.isActive())) {
      throw new ConflictException(
          String.format(
              "User could not join/leave Chat with id %s, because it's not started.", chat.getId()),
          HttpStatusExceptionReason.GROUP_CHAT_NOT_STARTED);
    }
  }

  private void requireMatrixRoom(Chat chat) {
    if (isBlank(groupChatMembershipService.resolveMatrixRoomId(chat))) {
      throw new InternalServerErrorException(
          String.format("Chat with id %s has no Matrix room id.", chat.getId()));
    }
  }

  private String retrieveMatrixUserId(AuthenticatedUser authenticatedUser) {
    return consultantService
        .getConsultantViaAuthenticatedUser(authenticatedUser)
        .map(Consultant::getMatrixUserId)
        .orElseGet(
            () ->
                userService
                    .getUserViaAuthenticatedUser(authenticatedUser)
                    .map(User::getMatrixUserId)
                    .orElse(null));
  }
}
