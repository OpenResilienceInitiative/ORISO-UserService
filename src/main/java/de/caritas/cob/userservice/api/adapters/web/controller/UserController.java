package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.adapters.web.dto.AbsenceDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyAdminContactDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ChatDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ChatInfoResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ChatMembersResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSearchResultDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateChatResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateEnquiryMessageResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.DeleteTwoFactorAuthDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.DeleteUserAccountDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.EmailDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.EnquiryMessageDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GetChatSeriesOccurrences200ResponseInner;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupChatJoinRequestAdmitDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupChatJoinRequestDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupChatJoinRequestStatusDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.InternalChatInvitationDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.InternalChatRecipientDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.InternalSubsetChatDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.InternalSubsetChatResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.LanguageResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.MagicLinkConsumeDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.MagicLinkRequestDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.MagicLinkSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.MasterKeyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.MobileTokenDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.NewRegistrationDto;
import de.caritas.cob.userservice.api.adapters.web.dto.NewRegistrationResponseDto;
import de.caritas.cob.userservice.api.adapters.web.dto.OccurrenceOverrideRequest;
import de.caritas.cob.userservice.api.adapters.web.dto.OneTimePasswordDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.PasswordDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.PasswordResetConfirmDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.PasswordResetRequestDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.PatchUserDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ReassignmentNotificationDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.RoleRequest;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsentDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionDataDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.TanDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.TransferOwnershipRequest;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateChatResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDataResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.mapping.ConsultantDtoMapper;
import de.caritas.cob.userservice.api.adapters.web.mapping.UserDtoMapper;
import de.caritas.cob.userservice.api.admin.facade.AdminUserFacade;
import de.caritas.cob.userservice.api.admin.service.consultant.update.ConsultantUpdateService;
import de.caritas.cob.userservice.api.config.VideoChatConfig;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.facade.CreateNewSessionFacade;
import de.caritas.cob.userservice.api.facade.CreateUserFacade;
import de.caritas.cob.userservice.api.facade.userdata.AskerDataProvider;
import de.caritas.cob.userservice.api.facade.userdata.ConsultantDataFacade;
import de.caritas.cob.userservice.api.facade.userdata.ConsultantDataProvider;
import de.caritas.cob.userservice.api.facade.userdata.KeycloakUserDataProvider;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Chat.ChatModality;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.port.in.AccountManaging;
import de.caritas.cob.userservice.api.port.in.IdentityManaging;
import de.caritas.cob.userservice.api.port.in.Messaging;
import de.caritas.cob.userservice.api.port.out.SearchFilter;
import de.caritas.cob.userservice.api.service.AgencyAdminContactService;
import de.caritas.cob.userservice.api.service.ConsultantAgencyService;
import de.caritas.cob.userservice.api.service.ConsultantPublicSlugService;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.SessionDataService;
import de.caritas.cob.userservice.api.service.archive.SessionArchiveService;
import de.caritas.cob.userservice.api.service.archive.SessionDeleteService;
import de.caritas.cob.userservice.api.service.auth.MagicLinkLoginService;
import de.caritas.cob.userservice.api.service.chat.ChatOccurrenceCommandService;
import de.caritas.cob.userservice.api.service.chat.ChatOccurrenceQueryService;
import de.caritas.cob.userservice.api.service.chat.GroupChatRoleService;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.notification.RequestedContactSheetService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.generated.api.adapters.web.controller.UsersApi;
import io.swagger.annotations.Api;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Controller for user api requests */
@Slf4j
@RestController
@Validated
@RequiredArgsConstructor
@Api(tags = "user-controller")
public class UserController implements UsersApi {
  private final @NonNull de.caritas.cob.userservice.api.service.livechat
          .LiveChatAccountConversionService
      liveChatConversionService;
  private final @NonNull de.caritas.cob.userservice.api.service.enquiry.EnquiryRejectionService
      enquiryRejectionService;

  @Override
  public ResponseEntity<
          de.caritas.cob.userservice.api.adapters.web.dto.GetOwnLiveChatConversion200Response>
      getOwnLiveChatConversion() {
    var status = liveChatConversionService.status();
    var body =
        new de.caritas.cob.userservice.api.adapters.web.dto.GetOwnLiveChatConversion200Response(
            status.userId(),
            authenticatedUser.getUsername(),
            de.caritas.cob.userservice.api.adapters.web.dto.GetOwnLiveChatConversion200Response
                .StateEnum.fromValue(status.state()));
    body.intentId(status.intentId());
    body.setFinishedOrigin(status.finishedOrigin());
    body.setUserId(status.userId());
    return ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(body);
  }

  @Override
  public ResponseEntity<
          de.caritas.cob.userservice.api.adapters.web.dto.ConvertOwnLiveChatAccount200Response>
      convertOwnLiveChatAccount(
          de.caritas.cob.userservice.api.adapters.web.dto.ConvertOwnLiveChatAccountRequest
              request) {
    if (!Boolean.TRUE.equals(request.getRecoveryKeySaved())) {
      throw new de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException(
          "Recovery key confirmation is required");
    }
    liveChatConversionService.convert(
        request.getExpectedUserId(), request.getIntentId().toString(), request.getPassword());
    return ResponseEntity.ok()
        .cacheControl(org.springframework.http.CacheControl.noStore())
        .body(
            new de.caritas.cob.userservice.api.adapters.web.dto
                .ConvertOwnLiveChatAccount200Response(authenticatedUser.getUsername()));
  }

  @Override
  public ResponseEntity<Void> rejectEnquiry(@PathVariable Long sessionId) {
    return enquiryRejectionService.rejectEnquiry(sessionId)
        ? ResponseEntity.noContent().build()
        : ResponseEntity.status(503).build();
  }

  private final @NonNull de.caritas.cob.userservice.api.service.furthercounselling
          .FurtherCounsellingRecommendationService
      furtherCounsellingRecommendationService;

  /** FE#1876 S2: the assigned counsellor recommends further counselling on a topic. */
  @Override
  public ResponseEntity<Void> recommendFurtherCounselling(
      @PathVariable Long sessionId,
      @RequestBody
          de.caritas.cob.userservice.api.adapters.web.dto.FurtherCounsellingRecommendationDTO
              recommendation) {
    furtherCounsellingRecommendationService.recommend(
        sessionId, recommendation.getTopicId(), recommendation.getNote());
    return ResponseEntity.noContent().build();
  }

  /** FE#1876 S6: the asker ends the newer of two accepted same-topic conversations. */
  @Override
  public ResponseEntity<Void> endTopicDuplicate(@PathVariable Long sessionId) {
    sessionArchiveService.endTopicDuplicate(sessionId);
    return ResponseEntity.noContent().build();
  }

  private final @NotNull UserAccountService userAccountProvider;
  private final @NotNull UserRegistrationControllerDelegate userRegistrationControllerDelegate;
  private final @NotNull UserSessionControllerDelegate userSessionControllerDelegate;
  private final @NotNull UserAccountControllerDelegate userAccountControllerDelegate;
  private final @NotNull UserConsultantControllerDelegate userConsultantControllerDelegate;
  private final @NotNull UserSupportControllerDelegate userSupportControllerDelegate;
  private final @NotNull UserTwoFactorAuthControllerDelegate userTwoFactorAuthControllerDelegate;
  private final @NotNull UserChatControllerDelegate userChatControllerDelegate;
  private final @NotNull CreateUserFacade createUserFacade;
  private final @NotNull CreateNewSessionFacade createNewSessionFacade;
  private final @NotNull ConsultantDataFacade consultantDataFacade;
  private final @NotNull SessionDataService sessionDataService;
  private final @NotNull SessionArchiveService sessionArchiveService;
  private final @NonNull IdentityManaging identityManager;
  private final @NonNull AccountManaging accountManager;
  private final @NonNull Messaging messenger;
  private final @NonNull ConsultantDtoMapper consultantDtoMapper;
  private final @NonNull UserDtoMapper userDtoMapper;
  private final @NonNull ConsultantService consultantService;
  private final @NonNull ConsultantPublicSlugService consultantPublicSlugService;
  private final @NonNull ConsultantUpdateService consultantUpdateService;
  private final @NonNull ConsultantDataProvider consultantDataProvider;
  private final @NonNull AskerDataProvider askerDataProvider;
  private final @NonNull VideoChatConfig videoChatConfig;
  private final @NonNull KeycloakUserDataProvider keycloakUserDataProvider;
  private final @NonNull MagicLinkLoginService magicLinkLoginService;
  private final @NonNull ConsultantAgencyService consultantAgencyService;

  private final @NotNull AdminUserFacade adminUserFacade;

  private final @NonNull SessionDeleteService sessionDeleteService;
  private final @NonNull EventNotificationService eventNotificationService;
  private final @NonNull UsernameTranscoder usernameTranscoder;
  private final @NotNull ChatOccurrenceQueryService chatOccurrenceQueryService;
  private final @NotNull ChatOccurrenceCommandService chatOccurrenceCommandService;
  private final @NotNull GroupChatRoleService groupChatRoleService;
  private final @NotNull GroupChatJoinRequestControllerDelegate groupChatJoinRequestDelegate;
  private final @NotNull AuthenticatedUser authenticatedUser;
  private final @NonNull AgencyAdminContactService agencyAdminContactService;
  private final @NonNull RequestedContactSheetService requestedContactSheetService;
  private final @NotNull IdentitySuggestionControllerDelegate identitySuggestionControllerDelegate;
  private final @NonNull DirectLinkControllerDelegate directLinkControllerDelegate;
  private final @NonNull MediaAiConsentControllerDelegate mediaAiConsentControllerDelegate;

  /** ORISO-Frontend #2976: the caller's own consent to the AI image check in one room. */
  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.MediaAiConsentDTO>
      getMediaAiConsent(@RequestParam String roomId) {
    return mediaAiConsentControllerDelegate.getMediaAiConsent(roomId);
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.MediaAiConsentDTO>
      giveMediaAiConsent(
          @RequestBody
              de.caritas.cob.userservice.api.adapters.web.dto.MediaAiConsentUpdateDTO request) {
    return mediaAiConsentControllerDelegate.giveMediaAiConsent(request);
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.MediaAiConsentDTO>
      revokeMediaAiConsent(@RequestParam String roomId) {
    return mediaAiConsentControllerDelegate.revokeMediaAiConsent(roomId);
  }

  /** ORISO-Frontend #2976: whose pictures in this room may go to the AI check; members only. */
  @Override
  public ResponseEntity<
          List<de.caritas.cob.userservice.api.adapters.web.dto.MediaAiSenderConsentDTO>>
      getMediaAiConsentsOfRoom(@RequestParam String roomId) {
    return mediaAiConsentControllerDelegate.getMediaAiConsentsOfRoom(roomId);
  }

  /** ORISO-Frontend #2976: whether one picture may go to the AI check; members only. */
  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.MediaAiPictureConsentDTO>
      getMediaAiConsentOfPicture(
          @RequestParam String roomId,
          @RequestParam String eventId,
          @RequestParam String contentUri,
          @RequestParam(required = false) String originEventId) {
    return mediaAiConsentControllerDelegate.getMediaAiConsentOfPicture(
        roomId, eventId, contentUri, originEventId);
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.TemporaryAccountDTO>
      getOwnTemporaryAccount() {
    return directLinkControllerDelegate.getOwnTemporaryAccount();
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.TemporaryAccountDTO>
      decideTemporaryAccountMessageRetention(
          de.caritas.cob.userservice.api.adapters.web.dto.TemporaryAccountRetentionDecisionDTO
              decision) {
    return directLinkControllerDelegate.decideTemporaryAccountMessageRetention(decision);
  }

  @Override
  public ResponseEntity<
          java.util.List<de.caritas.cob.userservice.api.adapters.web.dto.DirectLinkDTO>>
      getOwnDirectLinks() {
    return directLinkControllerDelegate.getOwnDirectLinks();
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.DirectLinkDTO>
      createDirectLink(
          de.caritas.cob.userservice.api.adapters.web.dto.CreateDirectLinkDTO createDirectLinkDTO) {
    return directLinkControllerDelegate.createDirectLink(createDirectLinkDTO);
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.DirectLinkDTO>
      updateDirectLink(
          Long linkId,
          de.caritas.cob.userservice.api.adapters.web.dto.UpdateDirectLinkDTO updateDirectLinkDTO) {
    return directLinkControllerDelegate.updateDirectLink(linkId, updateDirectLinkDTO);
  }

  @Override
  public ResponseEntity<Void> deleteDirectLink(Long linkId) {
    return directLinkControllerDelegate.deleteDirectLink(linkId);
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.DirectLinkDTO>
      renewDirectInvitation(
          Long linkId,
          de.caritas.cob.userservice.api.adapters.web.dto.RenewDirectInvitationDTO body) {
    return directLinkControllerDelegate.renewDirectInvitation(linkId, body);
  }

  @Override
  public ResponseEntity<Void> requestDirectInvitationRenewal(String token) {
    return directLinkControllerDelegate.requestDirectInvitationRenewal(token);
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.DirectLinkDTO>
      createSessionDirectInvitation(
          Long sessionId,
          de.caritas.cob.userservice.api.adapters.web.dto.CreateSessionDirectInvitationDTO body) {
    return directLinkControllerDelegate.createSessionDirectInvitation(sessionId, body);
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.DirectLinkConversationDTO>
      startDirectLinkConversation(String token) {
    return directLinkControllerDelegate.startDirectLinkConversation(token);
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.DirectLinkStaffJoinDTO>
      joinDirectLinkCallAsCounsellor(String token, Long waitingFor) {
    return directLinkControllerDelegate.joinDirectLinkCallAsCounsellor(token, waitingFor);
  }

  @Override
  public ResponseEntity<Void> leaveDirectLinkCallWaitingAsCounsellor(String token) {
    return directLinkControllerDelegate.leaveDirectLinkCallWaitingAsCounsellor(token);
  }

  @Override
  public ResponseEntity<
          java.util.List<de.caritas.cob.userservice.api.adapters.web.dto.CallKnockDTO>>
      getPendingCallKnocks(Long sessionId, String matrixRoomId) {
    return directLinkControllerDelegate.getPendingCallKnocks(sessionId, matrixRoomId);
  }

  @Override
  public ResponseEntity<
          java.util.List<de.caritas.cob.userservice.api.adapters.web.dto.CallKnockDTO>>
      admitAllCallKnocks(Long sessionId, String matrixRoomId) {
    return directLinkControllerDelegate.admitAllCallKnocks(sessionId, matrixRoomId);
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.CallKnockDTO>
      admitCallKnock(Long knockId) {
    return directLinkControllerDelegate.admitCallKnock(knockId);
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.CallKnockDTO>
      declineCallKnock(
          Long knockId,
          de.caritas.cob.userservice.api.adapters.web.dto.DeclineCallKnockDTO declineCallKnockDTO) {
    return directLinkControllerDelegate.declineCallKnock(knockId, declineCallKnockDTO);
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.CallKnockDTO>
      waitInGroupChat(Long chatId) {
    return directLinkControllerDelegate.waitInGroupChat(chatId);
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.CallKnockDTO>
      getOwnCallKnock(Long knockId) {
    return directLinkControllerDelegate.getOwnCallKnock(knockId);
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.CallKnockDTO>
      getOwnCallKnockForSession(Long sessionId) {
    return directLinkControllerDelegate.getOwnCallKnockForSession(sessionId);
  }

  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.CallKnockDTO>
      cancelOwnCallKnock(Long knockId) {
    return directLinkControllerDelegate.cancelOwnCallKnock(knockId);
  }

  @Override
  public ResponseEntity<Void> sendContactSheetEmail(Long sessionId) {
    requestedContactSheetService.send(sessionId, authenticatedUser.getUserId());
    return ResponseEntity.noContent().build();
  }

  @Override
  public ResponseEntity<
          java.util.List<de.caritas.cob.userservice.api.adapters.web.dto.GuestIdentitySuggestion>>
      suggestGuestIdentities(
          de.caritas.cob.userservice.api.adapters.web.dto.GuestIdentitySuggestionRequest
              guestIdentitySuggestionRequest) {
    return identitySuggestionControllerDelegate.suggestGuestIdentities(
        guestIdentitySuggestionRequest);
  }

  @Override
  public ResponseEntity<Void> userExists(String username) {
    return userRegistrationControllerDelegate.userExists(username);
  }

  @GetMapping("/users/availability/{username}")
  public ResponseEntity<Void> usernameAvailability(@PathVariable String username) {
    boolean usernameAvailable;
    try {
      usernameAvailable = identityManager.isUsernameAvailable(username);
    } catch (RuntimeException exception) {
      log.warn(
          "Could not check username availability ({}). Treating it as available so registration is not blocked.",
          exception.getClass().getSimpleName());
      usernameAvailable = true;
    }
    return usernameAvailable
        ? ResponseEntity.noContent().build()
        : ResponseEntity.status(HttpStatus.CONFLICT).build();
  }

  @org.springframework.web.bind.annotation.PostMapping("/users/magic-link/request")
  public ResponseEntity<Void> requestMagicLink(@Valid @RequestBody MagicLinkRequestDTO requestDTO) {
    return userRegistrationControllerDelegate.requestMagicLink(requestDTO);
  }

  @org.springframework.web.bind.annotation.PostMapping("/users/magic-link/consume")
  public ResponseEntity<MagicLinkSessionResponseDTO> consumeMagicLink(
      @Valid @RequestBody MagicLinkConsumeDTO consumeDTO) {
    return userRegistrationControllerDelegate.consumeMagicLink(consumeDTO);
  }

  @org.springframework.web.bind.annotation.PostMapping("/users/password-reset/request")
  public ResponseEntity<Void> requestPasswordReset(
      @Valid @RequestBody PasswordResetRequestDTO requestDTO) {
    return userRegistrationControllerDelegate.requestPasswordReset(requestDTO);
  }

  @org.springframework.web.bind.annotation.PostMapping("/users/password-reset/confirm")
  public ResponseEntity<Void> confirmPasswordReset(
      @Valid @RequestBody PasswordResetConfirmDTO confirmDTO) {
    return userRegistrationControllerDelegate.confirmPasswordReset(confirmDTO);
  }

  /**
   * Creates an user account and returns a 201 CREATED on success.
   *
   * @param user the {@link UserDTO}
   * @return {@link ResponseEntity} with possible registration conflict information in header
   */
  @org.springframework.web.bind.annotation.PostMapping(
      value = {"/users/askers/new", "/service/users/askers/new"},
      consumes = MediaType.APPLICATION_JSON_VALUE)
  @Override
  public ResponseEntity<Void> registerUser(@RequestBody UserDTO user) {
    return userRegistrationControllerDelegate.registerUser(user);
  }

  /**
   * Creates a new session or chat-agency relation depending on the provided consulting type.
   *
   * @param newRegistrationDto {@link NewRegistrationDto}
   * @return {@link ResponseEntity} containing {@link NewRegistrationResponseDto}
   */
  @Override
  public ResponseEntity<NewRegistrationResponseDto> registerNewConsultingType(
      @RequestBody NewRegistrationDto newRegistrationDto) {
    return userRegistrationControllerDelegate.registerNewConsultingType(newRegistrationDto);
  }

  /**
   * Creates a new session or chat-agency relation depending on the provided topic.
   *
   * @param newRegistrationDto {@link NewRegistrationDto}
   * @return {@link ResponseEntity} containing {@link NewRegistrationResponseDto}
   */
  @Override
  public ResponseEntity<NewRegistrationResponseDto> registerNewSession(
      NewRegistrationDto newRegistrationDto) {
    return userRegistrationControllerDelegate.registerNewSession(newRegistrationDto);
  }

  /**
   * Assigns the given session to the calling consultant.
   *
   * @param sessionId Session ID (required)
   * @return {@link ResponseEntity} containing {@link HttpStatus}
   */
  @Override
  public ResponseEntity<Void> acceptEnquiry(@PathVariable Long sessionId) {
    return userRegistrationControllerDelegate.acceptEnquiry(sessionId);
  }

  /**
   * Checks permission before the browser sends its encrypted first enquiry. Finalization rechecks
   * permission independently.
   */
  @Override
  public ResponseEntity<Void> checkEnquiryPermission(@PathVariable Long sessionId) {
    return userRegistrationControllerDelegate.checkEnquiryPermission(sessionId);
  }

  /**
   * @param sessionId Session Id (required)
   * @param enquiryMessage Enquiry message (required)
   * @return {@link ResponseEntity} containing {@link CreateEnquiryMessageResponseDTO}
   */
  @Override
  public ResponseEntity<CreateEnquiryMessageResponseDTO> createEnquiryMessage(
      @PathVariable Long sessionId, @RequestBody EnquiryMessageDTO enquiryMessage) {
    return userRegistrationControllerDelegate.createEnquiryMessage(sessionId, enquiryMessage);
  }

  @Override
  public ResponseEntity<Void> deleteSessionAndInactiveUser(@PathVariable Long sessionId) {
    return userRegistrationControllerDelegate.deleteSessionAndInactiveUser(sessionId);
  }

  /**
   * Returns a list of sessions for the currently authenticated/logged in user.
   *
   * @return {@link ResponseEntity} of {@link UserSessionListResponseDTO}
   */
  @Override
  public ResponseEntity<UserSessionListResponseDTO> getSessionsForAuthenticatedUser() {
    return userSessionControllerDelegate.getSessionsForAuthenticatedUser();
  }

  /**
   * Returns a list of sessions for the currently authenticated/logged in user and given Matrix room
   * IDs.
   *
   * @param roomIds Matrix room IDs
   * @return {@link ResponseEntity} of {@link UserSessionListResponseDTO}
   */
  @Override
  public ResponseEntity<GroupSessionListResponseDTO> getSessionsForRoomIds(
      @RequestParam List<String> roomIds) {
    return userSessionControllerDelegate.getSessionsForRoomIds(roomIds);
  }

  // MATRIX MIGRATION: Added manual mapping since generated interface hasn't updated yet
  // Mapped to both direct path and /service/ prefix (API gateway) so both routes resolve
  @GetMapping(
      value = {"/users/sessions/room/{sessionId}", "/service/users/sessions/room/{sessionId}"},
      produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<GroupSessionListResponseDTO> getSessionForId(@PathVariable Long sessionId) {
    return userSessionControllerDelegate.getSessionForId(sessionId);
  }

  @Override
  public ResponseEntity<GroupSessionListResponseDTO> getChatById(Long chatId) {
    return userSessionControllerDelegate.getChatById(chatId);
  }

  /**
   * Updates the absence (and its message) for the calling consultant.
   *
   * @param absence {@link AbsenceDTO}
   * @return {@link ResponseEntity} containing {@link HttpStatus}
   */
  @Override
  public ResponseEntity<Void> updateAbsence(@RequestBody AbsenceDTO absence) {
    return userAccountControllerDelegate.updateAbsence(absence);
  }

  /**
   * Gets the user data for the current logged-in user depending on his user role.
   *
   * @return {@link ResponseEntity} containing {@link UserDataResponseDTO}
   */
  @Override
  public ResponseEntity<UserDataResponseDTO> getUserData() {
    return userAccountControllerDelegate.getUserData();
  }

  @Override
  public ResponseEntity<Void> patchUser(PatchUserDTO patchUserDTO) {
    return userAccountControllerDelegate.patchUser(patchUserDTO);
  }

  /**
   * Updates the data for the current logged in consultant.
   *
   * @param updateConsultantDTO (required) the request {@link UpdateConsultantDTO}
   * @return {@link ResponseEntity}
   */
  @Override
  public ResponseEntity<Void> updateConsultantData(UpdateConsultantDTO updateConsultantDTO) {
    return userAccountControllerDelegate.updateConsultantData(updateConsultantDTO);
  }

  /**
   * Returns the languages of all consultants working for the given agency.
   *
   * <p>Public by design: anonymous registration reads this list before an account exists. Mapped to
   * both the direct path and the /service/ prefix because the API gateway forwards /service
   * unchanged and the deployed frontend calls the prefixed route.
   *
   * @param agencyId (required) the agency to read the consultant languages of
   * @return {@link ResponseEntity} containing {@link LanguageResponseDTO}
   */
  @GetMapping(
      value = {"/users/consultants/languages", "/service/users/consultants/languages"},
      produces = MediaType.APPLICATION_JSON_VALUE)
  @Override
  public ResponseEntity<LanguageResponseDTO> getLanguages(
      @RequestParam(value = "agencyId", required = true) Long agencyId) {
    return userConsultantControllerDelegate.getLanguages(agencyId);
  }

  /**
   * Returns a list of sessions for the currently authenticated consultant depending on the
   * submitted sessionStatus.
   *
   * @param offset Number of items where to start in the query (0 = first item) (required)
   * @param count Number of items which are being returned (required)
   * @param filter Information on how to filter the list (required)
   * @param status Session status type (optional)
   * @return {@link ResponseEntity} containing {@link ConsultantSessionListResponseDTO}
   */
  @Override
  public ResponseEntity<ConsultantSessionListResponseDTO> getSessionsForAuthenticatedConsultant(
      Integer offset, Integer count, @RequestParam String filter, @RequestParam Integer status) {
    return userSessionControllerDelegate.getSessionsForAuthenticatedConsultant(
        offset, count, filter, status);
  }

  /**
   * Returns a list of team consulting sessions for the currently authenticated consultant.
   *
   * @param offset Number of items where to start in the query (0 = first item) (required)
   * @param count Number of items which are being returned (required)
   * @param filter Information on how to filter the list (required)
   * @return {@link ResponseEntity} containing {@link ConsultantSessionListResponseDTO}
   */
  @Override
  public ResponseEntity<ConsultantSessionListResponseDTO> getTeamSessionsForAuthenticatedConsultant(
      Integer offset, Integer count, @RequestParam String filter) {
    return userSessionControllerDelegate.getTeamSessionsForAuthenticatedConsultant(
        offset, count, filter);
  }

  /**
   * Imports a file list of consultants. Technical user authorization required.
   *
   * @return {@link ResponseEntity} containing {@link HttpStatus}
   */
  @Override
  public ResponseEntity<Void> importConsultants() {
    return userSupportControllerDelegate.importConsultants();
  }

  /**
   * Sends email notification for reassign request to advice seeker if the property isConfirmed of
   * {@link ReassignmentNotificationDTO} is null or false. Send email confirmation notification to
   * consultant if property isConfirmed of {@link * ReassignmentNotificationDTO} is true.
   *
   * @param reassignmentNotificationDTO (required)
   * @return {@link ResponseEntity} containing {@link HttpStatus}
   */
  @Override
  public ResponseEntity<Void> sendReassignmentNotification(
      @RequestBody ReassignmentNotificationDTO reassignmentNotificationDTO) {
    return userSupportControllerDelegate.sendReassignmentNotification(reassignmentNotificationDTO);
  }

  /**
   * Returns all consultants of the provided agency id as a list of {@link ConsultantResponseDTO}.
   *
   * @param agencyId Agency Id (required)
   * @return {@link ResponseEntity} containing {@link List} of {@link ConsultantResponseDTO}
   */
  @Override
  public ResponseEntity<List<ConsultantResponseDTO>> getConsultants(@RequestParam Long agencyId) {
    return userConsultantControllerDelegate.getConsultants(agencyId);
  }

  @Override
  public ResponseEntity<ConsultantSearchResultDTO> searchConsultants(
      String query,
      Integer page,
      Integer perPage,
      String field,
      String order,
      Long tenantId,
      List<Long> agencyId) {
    return userConsultantControllerDelegate.searchConsultants(
        query, page, perPage, field, order, new SearchFilter(tenantId, agencyId));
  }

  /**
   * Assigns a session (the provided session id) to the provided consultant id.
   *
   * @param sessionId Session Id (required)
   * @param consultantId Consultant Id (required)
   * @return {@link ResponseEntity} containing {@link HttpStatus}
   */
  @Override
  public ResponseEntity<Void> assignSession(
      @PathVariable Long sessionId, @PathVariable String consultantId) {
    return userSessionControllerDelegate.assignSession(sessionId, consultantId);
  }

  @Override
  public ResponseEntity<Void> removeFromSession(Long sessionId, UUID consultantId) {
    return userSessionControllerDelegate.removeFromSession(sessionId, consultantId);
  }

  /**
   * Changes the (Keycloak) password of the currently authenticated user.
   *
   * @param passwordDTO (required) {@link PasswordDTO}
   * @return {@link ResponseEntity} containing {@link HttpStatus}
   */
  @Override
  public ResponseEntity<Void> updatePassword(@RequestBody PasswordDTO passwordDTO) {
    return userAccountControllerDelegate.updatePassword(passwordDTO);
  }

  /**
   * Updates the master key fragment for the en-/decryption of messages.
   *
   * @param masterKey {@link MasterKeyDTO} (required)
   * @return {@link ResponseEntity} containing {@link HttpStatus}
   */
  @Override
  public ResponseEntity<Void> updateKey(@RequestBody MasterKeyDTO masterKey) {
    return userAccountControllerDelegate.updateKey(masterKey);
  }

  /**
   * Creates a new chat with the given details and returns the generated chat link.
   *
   * <p>The old version (v1) assumed, that the consultant is assigned to exactly one agency.
   *
   * @param chatDTO {@link ChatDTO} (required)
   * @return {@link ResponseEntity} containing {@link CreateChatResponseDTO}
   */
  @Override
  public ResponseEntity<CreateChatResponseDTO> createChatV1(@RequestBody ChatDTO chatDTO) {
    return userChatControllerDelegate.createChatV1(chatDTO);
  }

  /**
   * Creates a new chat with the given details and returns the generated chat link.
   *
   * <p>The new version (v2) creates chat_agency relations for all agencies the consultant is
   * assigned, but ignores the consulting_type stored in the chat.
   *
   * @param chatDTO {@link ChatDTO} (required)
   * @return {@link ResponseEntity} containing {@link CreateChatResponseDTO}
   */
  @Override
  public ResponseEntity<CreateChatResponseDTO> createChatV2(@RequestBody ChatDTO chatDTO) {
    return userChatControllerDelegate.createChatV2(chatDTO);
  }

  /**
   * Opens the members-only room for a subset of selected colleagues: a dedicated encrypted room
   * with exactly the caller and the selection, created or reused (ORISO-UserService#1418).
   *
   * @param request {@link InternalSubsetChatDTO} (required)
   * @return {@link ResponseEntity} containing {@link InternalSubsetChatResponseDTO}
   */
  @Override
  public ResponseEntity<List<InternalChatRecipientDTO>> listInternalSubsetChatRecipients(
      Long agencyId) {
    return userChatControllerDelegate.listInternalSubsetChatRecipients(agencyId);
  }

  @Override
  public ResponseEntity<InternalSubsetChatResponseDTO> openInternalSubsetChat(
      @RequestBody InternalSubsetChatDTO request) {
    return userChatControllerDelegate.openInternalSubsetChat(request);
  }

  /** Colleagues who can join a running members-only chat (ORISO-UserService#1580). */
  @Override
  public ResponseEntity<List<InternalChatRecipientDTO>> listInternalChatInvitationRecipients(
      Long chatId) {
    return userChatControllerDelegate.listInternalChatInvitationRecipients(chatId);
  }

  /** Invites a colleague into a running members-only chat (ORISO-UserService#1580). */
  @Override
  public ResponseEntity<Void> inviteInternalChatParticipant(
      Long chatId, @RequestBody InternalChatInvitationDTO request) {
    return userChatControllerDelegate.inviteInternalChatParticipant(chatId, request);
  }

  @Override
  public ResponseEntity<List<AgencyAdminContactDTO>> getAgencyAdminContacts(Long agencyId) {
    return ResponseEntity.ok(
        agencyAdminContactService.contactsFor(authenticatedUser.getUserId(), agencyId));
  }

  /** The contact person of one of the caller's counselling centres (ORISO-Admin#1534). */
  @Override
  public ResponseEntity<de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAgencyContactDTO>
      getConsultantAgencyContactPerson(Long agencyId) {
    return ResponseEntity.ok(
        agencyAdminContactService.contactPersonFor(authenticatedUser.getUserId(), agencyId));
  }

  @Override
  public ResponseEntity<List<GetChatSeriesOccurrences200ResponseInner>> getChatSeriesOccurrences(
      Long seriesId, OffsetDateTime from, OffsetDateTime to, Integer limit) {
    var occurrences =
        chatOccurrenceQueryService.getOccurrences(
            seriesId, toUtcLocalDateTime(from), toUtcLocalDateTime(to), limit);
    return ResponseEntity.ok(
        occurrences.stream()
            .map(
                occurrence ->
                    new GetChatSeriesOccurrences200ResponseInner()
                        .seriesId(occurrence.seriesId())
                        .occurrenceIndex(occurrence.occurrenceIndex())
                        .originalStart(occurrence.originalStart().atOffset(ZoneOffset.UTC))
                        .start(occurrence.start().atOffset(ZoneOffset.UTC))
                        .duration(occurrence.duration())
                        .capacity(occurrence.capacity())
                        .modality(
                            GetChatSeriesOccurrences200ResponseInner.ModalityEnum.fromValue(
                                occurrence.modality().name())))
            .toList());
  }

  @Override
  public ResponseEntity<Void> skipChatSeriesOccurrence(
      Long seriesId, OffsetDateTime originalStartUtc) {
    chatOccurrenceCommandService.skip(
        seriesId, authenticatedUser.getUserId(), toUtcLocalDateTime(originalStartUtc));
    return ResponseEntity.noContent().build();
  }

  @Override
  public ResponseEntity<Void> overrideChatSeriesOccurrence(
      Long seriesId, OccurrenceOverrideRequest request) {
    var overrideStart = request.getOverrideStartUtc();
    var modality = request.getModality();
    chatOccurrenceCommandService.override(
        seriesId,
        authenticatedUser.getUserId(),
        toUtcLocalDateTime(request.getOriginalStartUtc()),
        overrideStart == null ? null : toUtcLocalDateTime(overrideStart),
        request.getDuration(),
        request.getCapacity(),
        modality == null ? null : ChatModality.valueOf(modality.getValue()));
    return ResponseEntity.noContent().build();
  }

  @Override
  public ResponseEntity<Void> changeChatSeriesParticipantRole(
      Long seriesId, String consultantId, RoleRequest request) {
    groupChatRoleService.changeRole(
        seriesId,
        authenticatedUser.getUserId(),
        consultantId,
        ParticipantRole.valueOf(request.getRole().getValue()));
    return ResponseEntity.noContent().build();
  }

  @Override
  public ResponseEntity<Void> repairChatSeriesModeratorPower(Long seriesId) {
    groupChatRoleService.repairModeratorPower(seriesId, authenticatedUser.getUserId());
    return ResponseEntity.noContent().build();
  }

  @Override
  public ResponseEntity<Void> removeChatSeriesParticipant(Long seriesId, String consultantId) {
    groupChatRoleService.removeParticipant(seriesId, authenticatedUser.getUserId(), consultantId);
    return ResponseEntity.noContent().build();
  }

  @Override
  public ResponseEntity<List<ConsultantResponseDTO>> getChatSeriesConsultants() {
    return userConsultantControllerDelegate.getTenantConsultants();
  }

  @Override
  public ResponseEntity<GroupChatJoinRequestStatusDTO> createChatSeriesJoinRequest(
      Long seriesId, String xInviteToken, String inviteToken) {
    return groupChatJoinRequestDelegate.knock(
        seriesId, GroupChatInviteTokenTransport.resolve(xInviteToken, inviteToken));
  }

  @Override
  public ResponseEntity<GroupChatJoinRequestStatusDTO> getOwnChatSeriesJoinRequest(Long seriesId) {
    return groupChatJoinRequestDelegate.getOwn(seriesId);
  }

  @Override
  public ResponseEntity<Void> cancelOwnChatSeriesJoinRequest(Long seriesId) {
    return groupChatJoinRequestDelegate.cancelOwn(seriesId);
  }

  @Override
  public ResponseEntity<List<GroupChatJoinRequestDTO>> getPendingChatSeriesJoinRequests() {
    return groupChatJoinRequestDelegate.getPending();
  }

  @Override
  public ResponseEntity<Void> admitChatSeriesJoinRequest(
      Long seriesId, Long requestId, GroupChatJoinRequestAdmitDTO groupChatJoinRequestAdmitDTO) {
    return groupChatJoinRequestDelegate.admit(seriesId, requestId, groupChatJoinRequestAdmitDTO);
  }

  @Override
  public ResponseEntity<Void> declineChatSeriesJoinRequest(Long seriesId, Long requestId) {
    return groupChatJoinRequestDelegate.decline(seriesId, requestId);
  }

  @Override
  public ResponseEntity<Void> transferChatSeriesOwnership(
      Long seriesId, TransferOwnershipRequest request) {
    groupChatRoleService.transferPrimaryOwnership(
        seriesId, authenticatedUser.getUserId(), request.getConsultantId());
    return ResponseEntity.noContent().build();
  }

  private static java.time.LocalDateTime toUtcLocalDateTime(OffsetDateTime value) {
    return value.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
  }

  /**
   * Starts a chat.
   *
   * @param chatId Chat Id (required)
   * @return {@link ResponseEntity} containing {@link HttpStatus}
   */
  @Override
  public ResponseEntity<Void> startChat(@PathVariable Long chatId) {
    return userChatControllerDelegate.startChat(chatId);
  }

  /**
   * Gets the chat info of provided chat ID.
   *
   * @param chatId Chat Id (required)
   * @return {@link ResponseEntity} containing {@link ChatInfoResponseDTO}
   */
  @Override
  public ResponseEntity<ChatInfoResponseDTO> getChat(Long chatId, Boolean includeCallerBan) {
    return userChatControllerDelegate.getChat(chatId, includeCallerBan);
  }

  /**
   * Assign a chat, resolved using its Matrix room ID or stable numeric series ID.
   *
   * @param matrixRoomId Matrix room ID or stable numeric series ID (required)
   * @param xInviteToken secret part of the invite link, required with a numeric series ID; wins
   *     over the query parameter (ORISO-Frontend#1684)
   * @param inviteToken deprecated query transport of the same secret
   * @return {@link ResponseEntity} containing {@link HttpStatus}
   */
  @Override
  public ResponseEntity<Void> assignChat(
      String matrixRoomId, String xInviteToken, String inviteToken) {
    return userChatControllerDelegate.assignChat(
        matrixRoomId, GroupChatInviteTokenTransport.resolve(xInviteToken, inviteToken));
  }

  /**
   * Join a chat.
   *
   * @param chatId Chat Id (required)
   * @return {@link ResponseEntity} containing {@link HttpStatus}
   */
  @Override
  public ResponseEntity<Void> joinChat(@PathVariable Long chatId) {
    return userChatControllerDelegate.joinChat(chatId);
  }

  @Override
  public ResponseEntity<Void> verifyCanModerateChat(@PathVariable Long chatId) {
    return userChatControllerDelegate.verifyCanModerateChat(chatId);
  }

  /**
   * Stops the given chat and closes its Matrix room.
   *
   * @param chatId Chat Id (required)
   * @return {@link ResponseEntity} containing {@link HttpStatus}
   */
  @Override
  public ResponseEntity<Void> stopChat(Long chatId) {
    return userChatControllerDelegate.stopChat(chatId);
  }

  /** Deletes a self-help circle through the archive (ORISO-Frontend#2730, ADR-049). */
  @Override
  public ResponseEntity<Void> deleteChat(Long chatId) {
    return userChatControllerDelegate.deleteChat(chatId);
  }

  /**
   * Gets the members of a chat.
   *
   * @param chatId Chat Id (required)
   * @return {@link ResponseEntity} containing {@link ChatMembersResponseDTO}
   */
  @Override
  public ResponseEntity<ChatMembersResponseDTO> getChatMembers(@PathVariable Long chatId) {
    return userChatControllerDelegate.getChatMembers(chatId);
  }

  /**
   * Leave a chat.
   *
   * @param chatId Chat Id (required)
   * @return {@link ResponseEntity} containing {@link HttpStatus}
   */
  @Override
  public ResponseEntity<Void> leaveChat(@PathVariable Long chatId) {
    return userChatControllerDelegate.leaveChat(chatId);
  }

  /**
   * Updates the settings of the given chat.
   *
   * @param chatId Chat Id (required)
   * @param chatDTO {@link ChatDTO} (required)
   * @return {@link ResponseEntity} containing {@link UpdateChatResponseDTO}
   */
  @Override
  public ResponseEntity<UpdateChatResponseDTO> updateChat(
      @PathVariable Long chatId, @RequestBody ChatDTO chatDTO) {
    return userChatControllerDelegate.updateChat(chatId, chatDTO);
  }

  @Override
  public ResponseEntity<Void> banFromChat(String matrixUserId, Long chatId) {
    return userChatControllerDelegate.banFromChat(matrixUserId, chatId);
  }

  /**
   * Get a specific {@link ConsultantSessionDTO} for a consultant.
   *
   * @param sessionId Session id (required)
   * @return {@link ResponseEntity} containing {@link ConsultantSessionDTO}
   */
  @Override
  public ResponseEntity<ConsultantSessionDTO> fetchSessionForConsultant(
      @PathVariable Long sessionId) {
    return userSessionControllerDelegate.fetchSessionForConsultant(sessionId);
  }

  /**
   * Remembers that the calling consultant has opened the given waiting enquiry.
   *
   * @param sessionId Session id (required)
   * @return {@link ResponseEntity} without content
   */
  @Override
  public ResponseEntity<Void> markEnquiryOpened(@PathVariable Long sessionId) {
    return userSessionControllerDelegate.markEnquiryOpened(sessionId);
  }

  /**
   * Updates or sets the email address for the current authenticated user.
   *
   * @param emailAddress the email address to set
   * @return {@link ResponseEntity}
   */
  @Override
  public ResponseEntity<Void> updateEmailAddress(String emailAddress) {
    return userAccountControllerDelegate.updateEmailAddress(emailAddress);
  }

  /**
   * Sets the user's email address to its default.
   *
   * @return {@link ResponseEntity}
   */
  @Override
  public ResponseEntity<Void> deleteEmailAddress() {
    return userAccountControllerDelegate.deleteEmailAddress();
  }

  /**
   * Flags an user account for deletion and deactivates the Keycloak account.
   *
   * @param deleteUserAccountDTO (required) {@link DeleteUserAccountDTO}
   * @return {@link ResponseEntity}
   */
  @Override
  public ResponseEntity<Void> deactivateAndFlagUserAccountForDeletion(
      DeleteUserAccountDTO deleteUserAccountDTO) {
    return userAccountControllerDelegate.deactivateAndFlagUserAccountForDeletion(
        deleteUserAccountDTO);
  }

  /**
   * Updates or sets the mobile client token for the current authenticated user.
   *
   * @param mobileTokenDTO (required) the mobile device identifier {@link MobileTokenDTO}
   * @return {@link ResponseEntity}
   */
  @Override
  public ResponseEntity<Void> updateMobileToken(MobileTokenDTO mobileTokenDTO) {
    return userAccountControllerDelegate.updateMobileToken(mobileTokenDTO);
  }

  /**
   * Adds a mobile client token for the current authenticated user.
   *
   * @param mobileTokenDTO (required) the mobile device identifier {@link MobileTokenDTO}
   * @return {@link ResponseEntity}
   */
  @Override
  public ResponseEntity<Void> addMobileAppToken(MobileTokenDTO mobileTokenDTO) {
    return userAccountControllerDelegate.addMobileAppToken(mobileTokenDTO);
  }

  /**
   * Updates the session data for the given session.
   *
   * @param sessionId (required) session ID
   * @param sessionDataDTO (required) {@link SessionDataDTO}
   * @return {@link ResponseEntity}
   */
  @Override
  public ResponseEntity<Void> updateSessionData(
      @PathVariable Long sessionId, SessionDataDTO sessionDataDTO) {
    return userSupportControllerDelegate.updateSessionData(sessionId, sessionDataDTO);
  }

  /**
   * Put a session into the archive.
   *
   * @param sessionId (required) session ID
   * @return {@link ResponseEntity}
   */
  @Override
  public ResponseEntity<Void> archiveSession(@PathVariable Long sessionId) {
    return userSessionControllerDelegate.archiveSession(sessionId);
  }

  /**
   * Dearchive a session.
   *
   * @param sessionId (required) session ID
   * @return {@link ResponseEntity}
   */
  @Override
  public ResponseEntity<Void> dearchiveSession(@PathVariable Long sessionId) {
    return userSessionControllerDelegate.dearchiveSession(sessionId);
  }

  /**
   * Records which legal-text version this counselling room is cleared for — Gate 2 of ADR-022. The
   * pointer is overwritten on re-consent; no consent log is written.
   *
   * @param sessionId (required) session ID
   * @param sessionConsentDTO (required) the legal-text version the help-seeker agreed to
   * @return {@link ResponseEntity}
   */
  @Override
  public ResponseEntity<Void> recordSessionConsent(
      @PathVariable Long sessionId, SessionConsentDTO sessionConsentDTO) {
    return userSessionControllerDelegate.recordSessionConsent(sessionId, sessionConsentDTO);
  }

  @Override
  public ResponseEntity<Void> startTwoFactorAuthByEmailSetup(EmailDTO emailDTO) {
    return userTwoFactorAuthControllerDelegate.startTwoFactorAuthByEmailSetup(emailDTO);
  }

  @Override
  @SuppressWarnings("deprecation") // kept for clients that still send the code in the path
  public ResponseEntity<Void> finishTwoFactorAuthByEmailSetup(String tan) {
    return userTwoFactorAuthControllerDelegate.finishTwoFactorAuthByEmailSetup(tan);
  }

  @Override
  public ResponseEntity<Void> finishTwoFactorAuthByEmailSetupWithBody(TanDTO tanDTO) {
    return userTwoFactorAuthControllerDelegate.finishTwoFactorAuthByEmailSetup(tanDTO.getTan());
  }

  /**
   * Activates 2FA by mobile app for the calling user.
   *
   * @param oneTimePasswordDTO (required) {@link OneTimePasswordDTO}
   * @return {@link ResponseEntity} containing {@link HttpStatus}
   */
  @Override
  public ResponseEntity<Void> activateTwoFactorAuthByApp(OneTimePasswordDTO oneTimePasswordDTO) {
    return userTwoFactorAuthControllerDelegate.activateTwoFactorAuthByApp(oneTimePasswordDTO);
  }

  /**
   * Deactivates 2FA (app or e-mail) for the calling user after password and current code check.
   *
   * @param deleteTwoFactorAuthDTO (required) password and code of the active factor
   * @return {@link ResponseEntity} containing {@link HttpStatus}
   */
  @Override
  public ResponseEntity<Void> deactivateTwoFactorAuthByApp(
      DeleteTwoFactorAuthDTO deleteTwoFactorAuthDTO) {
    return userTwoFactorAuthControllerDelegate.deactivateTwoFactorAuthByApp(deleteTwoFactorAuthDTO);
  }

  /**
   * Returns all agencies of given consultant.
   *
   * @param consultantId Consultant Id (required)
   * @return {@link ResponseEntity} containing all agencies of consultant
   */
  @Override
  public ResponseEntity<ConsultantResponseDTO> getConsultantPublicData(String consultantId) {
    var consultantIdString = consultantId.trim();
    var consultant =
        consultantPublicSlugService
            .resolveActiveConsultant(consultantIdString)
            .orElseThrow(
                () -> new NotFoundException("Consultant with id %s not found", consultantIdString));
    var onlineAgencies = consultantAgencyService.getOnlineAgenciesOfConsultant(consultant.getId());
    var consultantDto =
        consultantDtoMapper.consultantResponseDtoOf(consultant, onlineAgencies, false);

    return new ResponseEntity<>(consultantDto, HttpStatus.OK);
  }
}
