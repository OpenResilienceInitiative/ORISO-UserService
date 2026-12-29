package de.caritas.cob.userservice.api.service;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.apache.commons.lang3.BooleanUtils.isTrue;

import de.caritas.cob.userservice.api.actions.chat.MatrixChatShutdownService;
import de.caritas.cob.userservice.api.adapters.web.dto.ChatDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateChatResponseDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.facade.ChatConverter;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Chat.ChatInterval;
import de.caritas.cob.userservice.api.model.Chat.ChatModality;
import de.caritas.cob.userservice.api.model.ChatAgency;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupAppointmentMailOutbox.RecipientRole;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserChat;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.api.service.archive.CircleDeletionGuard;
import de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService;
import de.caritas.cob.userservice.api.service.chat.GroupChatParticipantReconciliationService;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyRevocation;
import de.caritas.cob.userservice.api.service.notification.GroupAppointmentMailQueue;
import de.caritas.cob.userservice.api.service.notification.GroupAppointmentSeriesEventProducer;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Slf4j
public class ChatService {

  private final @NonNull ChatRepository chatRepository;
  private final @NonNull de.caritas.cob.userservice.api.service.matrixgroup
          .GroupMatrixLifecycleCleanup
      participationHistory;
  private final @NonNull ChatAgencyRepository chatAgencyRepository;
  private final @NonNull de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure
      callIdentityErasure;
  private final @NonNull UserChatRepository userChatRepository;
  private final @NonNull GroupChatParticipantRepository groupChatParticipantRepository;
  private final @NonNull de.caritas.cob.userservice.api.port.out.ChatOccurrenceExceptionRepository
      chatOccurrenceExceptionRepository;
  private final @NonNull GroupChatParticipantReconciliationService participantReconciliationService;
  private final @NonNull GroupAppointmentSeriesEventProducer appointmentEvents;

  private final @NonNull MembersOnlyRevocation membersOnlyRevocation;
  private final @NonNull MatrixChatShutdownService matrixChatShutdownService;
  private final @NonNull GroupChatMatrixCleanupService matrixCleanup;

  /**
   * Saves a {@link Chat} to MariaDB
   *
   * @param chat {@link Chat}
   * @return {@link Chat} (will never be null)
   */
  public Chat saveChat(Chat chat) {
    if (chat.getConversationType() == null) {
      chat.setConversationType(ChatConverter.conversationTypeOf(chat));
    }
    // Every chat mutation goes through here, so this is the one place to stamp it.
    chat.setUpdateDate(nowInUtc());
    return chatRepository.save(chat);
  }

  /** Opens the chat unless it was opened or deleted since the caller read it. */
  @Transactional
  public Chat openChat(Chat observed) {
    var chat = lockCircle(observed);
    if (isTrue(chat.isActive())) {
      throw new ConflictException(
          String.format("Chat with id %s is already started.", chat.getId()));
    }
    chat.setActive(true);
    return saveChat(chat);
  }

  /** Only a self-help circle can wait for its deletion; the deletion takes the same locks. */
  private Chat lockCircle(Chat observed) {
    return ChatConverter.conversationTypeOf(observed) == ConversationType.SELF_HELP
        ? matrixCleanup.lockUndeleted(observed)
        : observed;
  }

  /**
   * Saves a {@link ChatAgency} to MariaDB
   *
   * @param chatAgency {@link ChatAgency}
   * @return {@link ChatAgency} (will never be null)
   */
  public ChatAgency saveChatAgencyRelation(ChatAgency chatAgency) {
    return chatAgencyRepository.save(chatAgency);
  }

  @Transactional
  public UserChat saveUserChatRelation(UserChat userChat) {
    // Nobody is added to a circle whose deletion committed after the caller read it.
    lockCircle(userChat.getChat());

    if (userChatRepository.findByChatAndUser(userChat.getChat(), userChat.getUser()).isEmpty()) {
      return userChatRepository.save(userChat);
    } else {
      throw new ConflictException("User is already assigned to chat");
    }
  }

  /**
   * Deletes the {@link UserChat} relation between the given chat and user, if one exists. Used when
   * a user leaves a group chat so the assignment does not linger after the leave.
   *
   * @param chat the {@link Chat} that was left
   * @param user the {@link User} who left
   */
  public void deleteUserChatRelation(Chat chat, User user) {
    userChatRepository.findByChatAndUser(chat, user).ifPresent(userChatRepository::delete);
  }

  /**
   * Returns an {@link Optional} of {@link Chat} for the provided chat ID.
   *
   * @param chatId chat ID
   * @return {@link Optional} of {@link Chat}
   */
  public Optional<Chat> getChat(Long chatId) {
    return chatRepository.findByIdWithPermissionRelations(chatId);
  }

  /**
   * Returns an {@link Optional} of {@link Chat} for the provided Matrix room ID.
   *
   * @param matrixRoomId Matrix room ID
   * @return {@link Optional} of {@link Chat}
   */
  public Optional<Chat> getChatByMatrixRoomId(String matrixRoomId) {
    return chatRepository.findByMatrixRoomId(matrixRoomId);
  }

  @Transactional
  public void deleteChat(Chat chat) {
    deleteChatRecords(chat);
    if (chat.isMembersOnly()) {
      // Last, inside this transaction: a room that cannot be purged still holds everyone, so the
      // whole deletion rolls back and can be repeated. Ordinary chats are shut down by the caller,
      // best effort.
      matrixChatShutdownService.shutdownRoom(chat);
    }
  }

  /**
   * Deletes the chat and what hangs on it in the database only, for a caller that has dealt with
   * the Matrix room itself (the rollback of a failed creation).
   */
  @Transactional
  public void deleteChatRecords(Chat chat) {
    participationHistory.deleteSeries(chat);
    // Needs the participations: they name the case of a members-only chat.
    membersOnlyRevocation.retireCaseOf(chat);
    // A recurring chat's moved or skipped dates restrict the delete like its participants
    // (ORISO-Admin#1523).
    chatOccurrenceExceptionRepository.deleteAll(
        chatOccurrenceExceptionRepository.findBySeries_Id(chat.getId()));
    groupChatParticipantRepository.deleteBySeriesId(chat.getId());
    // #1627: the chat's call observations have no foreign key; its call bindings, with their
    // guest seats, go with the chat row (ON DELETE CASCADE).
    callIdentityErasure.eraseChatCalls(chat.getId());
    chatRepository.delete(chat);
  }

  /**
   * Updates topic, duration, repetitive and start date of the provided {@link Chat}.
   *
   * @param chatId chat ID
   * @param chatDTO {@link ChatDTO}
   * @param authenticatedUser {@link AuthenticatedUser}
   * @return {@link UpdateChatResponseDTO}
   */
  @Transactional
  public UpdateChatResponseDTO updateChat(
      Long chatId, ChatDTO chatDTO, AuthenticatedUser authenticatedUser) {

    Chat chat =
        getChat(chatId)
            .orElseThrow(
                () ->
                    new BadRequestException(
                        String.format("Chat with id %s does not exist", chatId)));

    if (!authenticatedUser.getUserId().equals(chat.getChatOwner().getId())) {
      throw new ForbiddenException("Only the chat owner is allowed to change chat settings");
    }
    CircleDeletionGuard.requireNotDeleted(chat);
    if (isTrue(chat.isActive())) {
      throw new ConflictException(
          String.format(
              "Chat with id %s is active. Therefore changing the chat settings is not supported.",
              chatId));
    }

    // Before the first write: a deletion that committed after the read above is seen here, and one
    // that comes later waits for this edit.
    participantReconciliationService.lockForEdit(chat);

    int oldRepeatCount = appointmentEvents.seedBeforeEdit(chat);
    Set<String> oldCounselorIds =
        groupChatParticipantRepository.findBySeriesId(chatId).stream()
            .map(member -> member.getConsultantId())
            .collect(Collectors.toSet());

    // Timezone drives the recurrence math (occurrenceStart: DST/monthly/yearly). Persist a new
    // one when the client sends it (validated like the create path), and preserve the existing
    // zone when the DTO omits it rather than silently resetting to UTC.
    ZoneId zone = chat.zoneId();
    if (chatDTO.getTimezone() != null && !chatDTO.getTimezone().isBlank()) {
      try {
        zone = ZoneId.of(chatDTO.getTimezone());
      } catch (DateTimeException invalidTimezone) {
        throw new BadRequestException(
            "Invalid timezone: " + chatDTO.getTimezone(), invalidTimezone);
      }
    }
    // Materialize required values before reconciliation can write to Matrix. Same contract as
    // create: the request carries wall-clock time in the chat's zone.
    LocalDateTime startDate = Chat.toUtc(chatDTO.getStartDate(), chatDTO.getStartTime(), zone);
    int duration = chatDTO.getDuration();

    participantReconciliationService.reconcile(chat, chatDTO.getConsultantIds());

    if (chatDTO.getTimezone() != null && !chatDTO.getTimezone().isBlank()) {
      chat.setTimezone(chatDTO.getTimezone());
    }
    chat.setTopic(chatDTO.getTopic());
    chat.setDuration(duration);
    // Defaulting must match the create path (ChatConverter.convertToEntity) so editing a
    // repetitive series without re-sending repeatCount does not silently drop it to a single
    // occurrence: default 12 for repetitive, derive repetitive + interval from repeatCount > 1.
    int repeatCount =
        chatDTO.getRepeatCount() != null
            ? chatDTO.getRepeatCount()
            : (isTrue(chatDTO.getRepetitive()) ? 12 : 1);
    chat.setRepeatCount(repeatCount);
    chat.setRepetitive(repeatCount > 1);
    chat.setChatInterval(
        repeatCount > 1
            ? (chatDTO.getChatInterval() != null ? chatDTO.getChatInterval() : ChatInterval.WEEKLY)
            : null);
    chat.setChatModality(chatDTO.getModality() != null ? chatDTO.getModality() : ChatModality.TEXT);
    chat.setStartDate(startDate);
    chat.setInitialStartDate(startDate);
    // The schedule anchor moved, so virtual occurrences must restart from index 0 —
    // otherwise nextStart() would skip the first occurrences of the edited series.
    chat.setCurrentOccurrenceIndex(0);
    chat.setHintMessage(chatDTO.getHintMessage());
    chat.setSourceLanguage(chatDTO.getSourceLanguage());
    chat.setHintMessageTranslations(chatDTO.getHintMessageTranslations());
    chat.setGroupChatRulesTranslations(chatDTO.getGroupChatRulesTranslations());
    // #1662: an older app sends no mode; the circle keeps the one it has.
    if (chatDTO.getGuestAccountMode() != null) {
      chat.setGuestAccountMode(chatDTO.getGuestAccountMode());
    }

    this.saveChat(chat);
    Set<GroupAppointmentMailQueue.Member> newlyJoinedMembers =
        groupChatParticipantRepository.findBySeriesId(chatId).stream()
            .map(member -> member.getConsultantId())
            .filter(id -> !oldCounselorIds.contains(id))
            .map(id -> new GroupAppointmentMailQueue.Member(RecipientRole.COUNSELOR, id))
            .collect(Collectors.toSet());
    appointmentEvents.recordAfterEdit(chat, oldRepeatCount, newlyJoinedMembers);
    newlyJoinedMembers.forEach(
        member -> appointmentEvents.recordMemberJoined(chat, member.role(), member.id()));

    return new UpdateChatResponseDTO().matrixRoomId(chat.getMatrixRoomId());
  }
}
