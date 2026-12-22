package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.adapters.web.dto.ChatDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ChatInfoResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ChatMembersResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateChatResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.InternalChatInvitationDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.InternalChatRecipientDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.InternalSubsetChatDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.InternalSubsetChatResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateChatResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.mapping.UserDtoMapper;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.facade.AssignChatFacade;
import de.caritas.cob.userservice.api.facade.CreateChatFacade;
import de.caritas.cob.userservice.api.facade.DeleteCircleFacade;
import de.caritas.cob.userservice.api.facade.GetChatFacade;
import de.caritas.cob.userservice.api.facade.GetChatMembersFacade;
import de.caritas.cob.userservice.api.facade.InternalChatInvitationFacade;
import de.caritas.cob.userservice.api.facade.InternalSubsetChatFacade;
import de.caritas.cob.userservice.api.facade.JoinAndLeaveChatFacade;
import de.caritas.cob.userservice.api.facade.StartChatFacade;
import de.caritas.cob.userservice.api.facade.StopChatFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.MatrixIds;
import de.caritas.cob.userservice.api.port.in.AccountManaging;
import de.caritas.cob.userservice.api.port.in.Messaging;
import de.caritas.cob.userservice.api.service.ChatService;
import de.caritas.cob.userservice.api.service.chat.GroupChatFeatureGate;
import de.caritas.cob.userservice.api.service.chat.GroupChatPermissionService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class UserChatControllerDelegate {

  private final @NonNull UserAccountService userAccountProvider;
  private final @NonNull ChatService chatService;
  private final @NonNull StartChatFacade startChatFacade;
  private final @NonNull GetChatFacade getChatFacade;
  private final @NonNull JoinAndLeaveChatFacade joinAndLeaveChatFacade;
  private final @NonNull AssignChatFacade assignChatFacade;
  private final @NonNull CreateChatFacade createChatFacade;
  private final @NonNull InternalSubsetChatFacade internalSubsetChatFacade;
  private final @NonNull InternalChatInvitationFacade internalChatInvitationFacade;
  private final @NonNull StopChatFacade stopChatFacade;
  private final @NonNull DeleteCircleFacade deleteCircleFacade;
  private final @NonNull GetChatMembersFacade getChatMembersFacade;
  private final @NonNull AccountManaging accountManager;
  private final @NonNull Messaging messenger;
  private final @NonNull UserDtoMapper userDtoMapper;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull GroupChatFeatureGate groupChatFeatureGate;
  private final @NonNull GroupChatPermissionService groupChatPermissionService;

  ResponseEntity<CreateChatResponseDTO> createChatV1(ChatDTO chatDTO) {
    var callingConsultant = this.userAccountProvider.retrieveValidatedConsultant();
    groupChatFeatureGate.requireEnabled(callingConsultant, chatDTO);
    var response = createChatFacade.createChatV1(chatDTO, callingConsultant);

    return new ResponseEntity<>(response, HttpStatus.CREATED);
  }

  ResponseEntity<CreateChatResponseDTO> createChatV2(ChatDTO chatDTO) {
    var callingConsultant = this.userAccountProvider.retrieveValidatedConsultant();
    groupChatFeatureGate.requireEnabled(callingConsultant, chatDTO);
    var response = createChatFacade.createChatV2(chatDTO, callingConsultant);
    return new ResponseEntity<>(response, HttpStatus.CREATED);
  }

  ResponseEntity<List<InternalChatRecipientDTO>> listInternalSubsetChatRecipients(Long agencyId) {
    var creator = userAccountProvider.retrieveValidatedConsultant();
    var recipients = internalSubsetChatFacade.recipients(creator, agencyId);
    return recipients.isEmpty()
        ? ResponseEntity.noContent().build()
        : ResponseEntity.ok(recipients);
  }

  ResponseEntity<InternalSubsetChatResponseDTO> openInternalSubsetChat(
      InternalSubsetChatDTO request) {
    var callingConsultant = this.userAccountProvider.retrieveValidatedConsultant();
    var opened = internalSubsetChatFacade.open(request, callingConsultant);
    var response =
        new InternalSubsetChatResponseDTO()
            .matrixRoomId(opened.matrixRoomId())
            .chatId(opened.chatId());
    return new ResponseEntity<>(response, opened.created() ? HttpStatus.CREATED : HttpStatus.OK);
  }

  ResponseEntity<List<InternalChatRecipientDTO>> listInternalChatInvitationRecipients(Long chatId) {
    var caller = userAccountProvider.retrieveValidatedConsultant();
    var recipients = internalChatInvitationFacade.recipients(caller, chatId);
    return recipients.isEmpty()
        ? ResponseEntity.noContent().build()
        : ResponseEntity.ok(recipients);
  }

  ResponseEntity<Void> inviteInternalChatParticipant(
      Long chatId, InternalChatInvitationDTO request) {
    var caller = userAccountProvider.retrieveValidatedConsultant();
    var added =
        internalChatInvitationFacade.invite(
            caller, chatId, request == null ? null : request.getConsultantId());
    return new ResponseEntity<>(added ? HttpStatus.CREATED : HttpStatus.OK);
  }

  ResponseEntity<Void> startChat(Long chatId) {
    var chat =
        chatService
            .getChat(chatId)
            .orElseThrow(
                () ->
                    new BadRequestException(
                        String.format("Chat with id %s not found for starting chat.", chatId)));

    var callingConsultant = this.userAccountProvider.retrieveValidatedConsultant();
    startChatFacade.startChat(chat, callingConsultant);

    return new ResponseEntity<>(HttpStatus.OK);
  }

  ResponseEntity<ChatInfoResponseDTO> getChat(Long chatId, Boolean includeCallerBan) {
    var response = getChatFacade.getChat(chatId, includeCallerBan);
    return new ResponseEntity<>(response, HttpStatus.OK);
  }

  ResponseEntity<Void> assignChat(String chatReference, String inviteToken) {
    if (chatReference.matches("\\d+")) {
      try {
        assignChatFacade.assignChat(Long.parseLong(chatReference), inviteToken, authenticatedUser);
      } catch (NumberFormatException exception) {
        throw new BadRequestException("Numeric chat id is outside the supported range.");
      }
    } else if (MatrixIds.isRoomId(chatReference)) {
      assignChatFacade.assignChat(chatReference, authenticatedUser);
    } else {
      throw new BadRequestException(
          "A valid Matrix room ID or numeric chat series ID is required.");
    }

    return new ResponseEntity<>(HttpStatus.OK);
  }

  ResponseEntity<Void> joinChat(Long chatId) {
    joinAndLeaveChatFacade.joinChat(chatId, authenticatedUser);
    return new ResponseEntity<>(HttpStatus.OK);
  }

  ResponseEntity<Void> verifyCanModerateChat(Long chatId) {
    joinAndLeaveChatFacade.verifyCanModerate(chatId);
    return new ResponseEntity<>(HttpStatus.OK);
  }

  ResponseEntity<Void> stopChat(Long chatId) {
    var chat =
        chatService
            .getChat(chatId)
            .orElseThrow(
                () ->
                    new BadRequestException(
                        String.format(
                            "Chat with id %s not found while trying to stop the chat.", chatId)));

    var callingConsultant = this.userAccountProvider.retrieveValidatedConsultant();
    stopChatFacade.stopChat(chat, callingConsultant);

    return new ResponseEntity<>(HttpStatus.OK);
  }

  ResponseEntity<Void> deleteChat(Long chatId) {
    deleteCircleFacade.deleteCircle(chatId, this.userAccountProvider.retrieveValidatedConsultant());

    return ResponseEntity.noContent().build();
  }

  ResponseEntity<ChatMembersResponseDTO> getChatMembers(Long chatId) {
    var chatMembersResponseDTO = getChatMembersFacade.getChatMembers(chatId);

    return new ResponseEntity<>(chatMembersResponseDTO, HttpStatus.OK);
  }

  ResponseEntity<Void> leaveChat(Long chatId) {
    joinAndLeaveChatFacade.leaveChat(chatId, authenticatedUser);

    return new ResponseEntity<>(HttpStatus.OK);
  }

  ResponseEntity<UpdateChatResponseDTO> updateChat(Long chatId, ChatDTO chatDTO) {
    var updateChatResponseDTO = chatService.updateChat(chatId, chatDTO, authenticatedUser);
    return new ResponseEntity<>(updateChatResponseDTO, HttpStatus.OK);
  }

  ResponseEntity<Void> banFromChat(String matrixUserId, Long chatId) {
    var chat =
        chatService
            .getChat(chatId)
            .orElseThrow(() -> new NotFoundException("Chat (%s) not found", chatId));
    // The ban runs as the chat owner in Matrix, so only a moderator may ask for it (#1237).
    // Checked before the identity lookup so a 404/403 difference cannot probe Matrix ids.
    groupChatPermissionService.requireCanModerate(
        chat, userAccountProvider.retrieveValidatedConsultant());
    var adviceSeeker =
        accountManager
            .findAdviceSeekerByMatrixUserId(matrixUserId)
            .orElseThrow(
                () -> {
                  throw new NotFoundException("Matrix user (%s) not found", matrixUserId);
                });

    var adviceSeekerId = adviceSeeker.getUserId();
    if (!messenger.banUserFromChat(adviceSeekerId, chatId)) {
      throw new NotFoundException("User (%s) not found in Chat (%s)", adviceSeekerId, chatId);
    }

    return ResponseEntity.noContent().build();
  }
}
