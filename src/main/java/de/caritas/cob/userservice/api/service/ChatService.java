package de.caritas.cob.userservice.api.service;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.apache.commons.lang3.BooleanUtils.isTrue;

import de.caritas.cob.userservice.api.actions.chat.MatrixChatShutdownService;
import de.caritas.cob.userservice.api.adapters.web.dto.ChatDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupChatParticipantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateChatResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserChatDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.facade.ChatConverter;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ColleagueChatDisplayName;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Chat.ChatInterval;
import de.caritas.cob.userservice.api.model.Chat.ChatModality;
import de.caritas.cob.userservice.api.model.ChatAgency;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.GroupAppointmentMailOutbox.RecipientRole;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserChat;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.chat.GroupChatConsultantAccess;
import de.caritas.cob.userservice.api.service.chat.GroupChatInviteTokenService;
import de.caritas.cob.userservice.api.service.chat.GroupChatParticipantReconciliationService;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyRevocation;
import de.caritas.cob.userservice.api.service.notification.GroupAppointmentMailQueue;
import de.caritas.cob.userservice.api.service.notification.GroupAppointmentSeriesEventProducer;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Chat service class */
@Service
@RequiredArgsConstructor
@Slf4j
public class ChatService {

  private final de.caritas.cob.userservice.api.service.calendar.CalendarRoomAccess calendarAccess;
  private final @NonNull ChatRepository chatRepository;
  private final @NonNull de.caritas.cob.userservice.api.service.matrixgroup
          .GroupMatrixLifecycleCleanup
      participationHistory;
  private final @NonNull ChatAgencyRepository chatAgencyRepository;
  private final @NonNull de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure
      callIdentityErasure;
  private final @NonNull UserChatRepository userChatRepository;
  private final @NonNull ConsultantService consultantService;
  private final @NonNull GroupChatParticipantRepository groupChatParticipantRepository;
  private final @NonNull de.caritas.cob.userservice.api.port.out.ChatOccurrenceExceptionRepository
      chatOccurrenceExceptionRepository;
  private final @NonNull GroupChatParticipantReconciliationService participantReconciliationService;
  private final @NonNull GroupAppointmentSeriesEventProducer appointmentEvents;

  private final @NonNull AgencyService agencyService;
  private final @NonNull GroupChatConsultantAccess groupChatConsultantAccess;
  private final @NonNull MembersOnlyChatAccess membersOnlyChatAccess;
  private final @NonNull MembersOnlyRevocation membersOnlyRevocation;
  private final @NonNull MatrixChatShutdownService matrixChatShutdownService;
  private final @NonNull GroupChatInviteTokenService groupChatInviteTokenService;
  private final @NonNull ConsultantDisplayNameResolver consultantDisplayNameResolver;

  /**
   * Returns a list of current chats for the provided {@link Consultant}
   *
   * @return list of chats as {@link ConsultantSessionResponseDTO}
   */
  public List<ConsultantSessionResponseDTO> getChatsForConsultant(Consultant consultant) {
    Set<Long> agencyIds =
        consultant.getConsultantAgencies().stream()
            .map(ConsultantAgency::getAgencyId)
            .collect(Collectors.toSet());
    log.info(
        "🔍 ChatService.getChatsForConsultant - consultant: {}, agencyIds: {}",
        consultant.getUsername(),
        agencyIds);

    var chats =
        withMembersOnlyChatsOf(
            consultant,
            null,
            chatRepository.findByAgencyIds(agencyIds).stream()
                .filter(chat -> isVisibleToConsultant(chat, consultant))
                .toList());
    log.info("🔍 ChatService: Found {} chats for agencyIds {}", chats.size(), agencyIds);
    chats.forEach(
        chat ->
            log.info(
                "   - Chat ID: {}, Topic: {}, MatrixRoomId: {}, Owner: {}, Active: {}",
                chat.getId(),
                chat.getTopic(),
                chat.getMatrixRoomId(),
                chat.getChatOwner() != null ? chat.getChatOwner().getId() : null,
                chat.isActive()));

    var chatAgenciesByChatId = loadChatAgenciesByChatId(chats);

    return toConsultantResponses(chats, chatAgenciesByChatId);
  }

  /**
   * A members-only chat (#1418) belongs to the people in it, wherever they work: it reaches a
   * member whose counselling centre or Träger is not the one the chat was created for, which the
   * agency-based lookup alone would miss. Anybody else never gets it here.
   *
   * @param only restricts the lookup to these chat ids; {@code null} for all
   */
  private List<Chat> withMembersOnlyChatsOf(
      Consultant consultant, Set<Long> only, List<Chat> found) {
    var seriesIds =
        groupChatParticipantRepository.findByConsultantId(consultant.getId()).stream()
            .map(participant -> participant.getSeriesId())
            .filter(Objects::nonNull)
            .filter(id -> only == null || only.contains(id))
            .collect(Collectors.toCollection(HashSet::new));
    found.stream().map(Chat::getId).forEach(seriesIds::remove);
    if (seriesIds.isEmpty()) {
      return found;
    }
    var extra =
        TenantContext.supplyAcrossTenants(() -> chatRepository.findByIdsWithChatAgencies(seriesIds))
            .stream()
            .filter(Chat::isMembersOnly)
            .toList();
    if (extra.isEmpty()) {
      return found;
    }
    return Stream.concat(found.stream(), extra.stream()).toList();
  }

  private boolean isVisibleToConsultant(Chat chat, Consultant consultant) {
    var explicitParticipants = groupChatParticipantRepository.findBySeriesId(chat.getId());
    // A members-only chat belongs to its participants alone: until they are saved, it is nobody's.
    return (explicitParticipants.isEmpty() && !membersOnlyChatAccess.concerns(chat))
        || explicitParticipants.stream()
            .anyMatch(participant -> consultant.getId().equals(participant.getConsultantId()));
  }

  private ConsultantSessionResponseDTO convertChatToConsultantSessionResponseDTO(
      Chat chat, Set<ChatAgency> chatAgencies, String inviteToken) {
    var userChat = createUserChat(chat, chatAgencies);
    userChat.setInviteToken(inviteToken);
    return new ConsultantSessionResponseDTO()
        .chat(userChat)
        .consultant(
            new SessionConsultantForConsultantDTO()
                .id(chat.getChatOwner().getId())
                .firstName(chat.getChatOwner().getFirstName())
                .lastName(chat.getChatOwner().getLastName())
                .username(chat.getChatOwner().getUsername())
                .avatarKind(
                    chat.getChatOwner().getAvatarKind() == null
                        ? null
                        : chat.getChatOwner().getAvatarKind().name())
                .avatarId(chat.getChatOwner().getAvatarId()));
  }

  /** Legacy Series tokens are minted in one locked batch before mapping any consultant response. */
  private List<ConsultantSessionResponseDTO> toConsultantResponses(
      List<Chat> chats, Map<Long, Set<ChatAgency>> chatAgenciesByChatId) {
    var missingTokenIds =
        chats.stream()
            .filter(chat -> chat.getInviteToken() == null)
            .map(Chat::getId)
            .filter(Objects::nonNull)
            .toList();
    var mintedTokens = groupChatInviteTokenService.tokensFor(missingTokenIds);
    return chats.stream()
        .map(
            chat ->
                convertChatToConsultantSessionResponseDTO(
                    chat,
                    chatAgenciesByChatId.getOrDefault(chat.getId(), Set.of()),
                    chat.getInviteToken() != null
                        ? chat.getInviteToken()
                        : mintedTokens.get(chat.getId())))
        .collect(Collectors.toList());
  }

  private String[] getChatModerators(Chat chat, Set<ChatAgency> chatAgencies) {
    var explicitParticipants = groupChatParticipantRepository.findBySeriesId(chat.getId());
    if (!explicitParticipants.isEmpty()) {
      return explicitParticipants.stream()
          .filter(
              participant ->
                  participant.getRole() == ParticipantRole.OWNER
                      || participant.getRole() == ParticipantRole.CO_MODERATOR)
          .map(participant -> participant.getConsultantId())
          .toArray(String[]::new);
    }
    return consultantService.findConsultantsByAgencyIds(chatAgencies).stream()
        .map(Consultant::getMatrixUserId)
        .toArray(String[]::new);
  }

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

  /**
   * Saves a {@link ChatAgency} to MariaDB
   *
   * @param chatAgency {@link ChatAgency}
   * @return {@link ChatAgency} (will never be null)
   */
  public ChatAgency saveChatAgencyRelation(ChatAgency chatAgency) {
    return chatAgencyRepository.save(chatAgency);
  }

  /**
   * Saves a {@link UserChat} relation
   *
   * @param userChat {@link UserChat}
   * @return saved {@link UserChat}
   */
  public UserChat saveUserChatRelation(UserChat userChat) {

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
   * Returns the list of current chats for the provided userId.
   *
   * <p>The chats are collected from the user_agency relation (V1) and the user_chat relation (V2).
   *
   * @param userId the id of the user
   * @return list of user chats as {@link UserSessionResponseDTO}
   */
  public List<UserSessionResponseDTO> getChatsForUserId(String userId) {
    List<Chat> chats =
        chatRepository.findByUserId(userId).stream()
            // A members-only chat is never an advice seeker's, not even before its members are
            // saved.
            .filter(chat -> !membersOnlyChatAccess.concerns(chat))
            .filter(chat -> groupChatParticipantRepository.findBySeriesId(chat.getId()).isEmpty())
            .toList();
    List<Chat> assignedChats =
        chatRepository.findAssignedByUserId(userId).stream()
            .filter(
                chat ->
                    de.caritas.cob.userservice.api.service.calendar.CalendarRoomAccess.concerns(
                            chat)
                        ? calendarAccess.admitted(chat).containsKey(userId)
                        : !membersOnlyChatAccess.concerns(chat))
            .toList();
    var allChats = new ArrayList<>(chats);
    assignedChats.stream()
        .filter(
            assigned ->
                allChats.stream().noneMatch(existing -> existing.getId().equals(assigned.getId())))
        .forEach(allChats::add);
    var chatAgenciesByChatId = loadChatAgenciesByChatId(allChats);
    return allChats.stream()
        .map(
            chat ->
                convertChatToUserSessionResponseDTO(
                    chat, chatAgenciesByChatId.getOrDefault(chat.getId(), Set.of())))
        .collect(Collectors.toList());
  }

  public List<UserSessionResponseDTO> getChatSessionsByIds(Set<Long> chatIds) {
    var chats =
        StreamSupport.stream(chatRepository.findAllById(chatIds).spliterator(), false)
            .collect(Collectors.toList());
    var chatAgenciesByChatId = loadChatAgenciesByChatId(chats);
    return chats.stream()
        .map(
            chat ->
                convertChatToUserSessionResponseDTO(
                    chat, chatAgenciesByChatId.getOrDefault(chat.getId(), Set.of())))
        .collect(Collectors.toList());
  }

  private UserSessionResponseDTO convertChatToUserSessionResponseDTO(
      Chat chat, Set<ChatAgency> chatAgencies) {
    return new UserSessionResponseDTO().chat(createUserChat(chat, chatAgencies));
  }

  private UserSessionResponseDTO convertChatToUserSessionResponseDTO(Chat chat) {
    return convertChatToUserSessionResponseDTO(chat, loadChatAgencies(chat.getId()));
  }

  private UserChatDTO createUserChat(Chat chat) {
    return createUserChat(chat, loadChatAgencies(chat.getId()));
  }

  private UserChatDTO createUserChat(Chat chat, Set<ChatAgency> chatAgencies) {
    if (chatAgencies.size() > 1) {
      log.warn(
          "Chat with id {} has more than one agency assigned. " + "This should not be the case.",
          chat.getId());
    }
    var agencies =
        chatAgencies.stream()
            .map(chatAgency -> agencyService.getAgency(chatAgency.getAgencyId()))
            .collect(Collectors.toList());

    // startDate/startTime go out as wall-clock time in chat.timezone, like they come in.
    var localStart = chat.localStartDate();
    var result =
        new UserChatDTO(
            chat.getId(),
            chat.getTopic(),
            localStart.toLocalDate(),
            localStart.toLocalTime().withNano(0),
            chat.getDuration(),
            isTrue(chat.isRepetitive()),
            isTrue(chat.isActive()),
            chat.getConsultingTypeId(),
            null,
            null,
            false,
            chat.getMatrixRoomId(),
            null,
            false,
            getChatModerators(chat, chatAgencies),
            chat.getStartDate(),
            null,
            chat.getCreateDate() != null ? chat.getCreateDate().toString() : null,
            agencies,
            chat.getHintMessage());
    result.setRepeatCount(chat.getRepeatCount());
    result.setCurrentOccurrenceIndex(chat.getCurrentOccurrenceIndex());
    result.setChatInterval(chat.getChatInterval());
    result.setModality(chat.getChatModality());
    result.setConversationType(chat.getConversationType());
    result.setTimezone(chat.getTimezone());
    result.setParticipants(getSeriesParticipants(chat));
    result.setSourceLanguage(chat.getSourceLanguage());
    result.setHintMessageTranslations(chat.getHintMessageTranslations());
    result.setGroupChatRulesTranslations(chat.getGroupChatRulesTranslations());
    if (ChatConverter.conversationTypeOf(chat)
        == de.caritas.cob.userservice.api.model.ConversationType.SELF_HELP) {
      result.setGuestAccountMode(chat.getGuestAccountMode());
    }
    return result;
  }

  private List<GroupChatParticipantDTO> getSeriesParticipants(Chat chat) {
    return groupChatParticipantRepository.findBySeriesId(chat.getId()).stream()
        .map(
            participant -> {
              // Only the name and avatar every participant sees, whichever Traeger they work for.
              var consultant =
                  membersOnlyChatAccess.readingAcrossTraeger(
                      chat, () -> consultantService.getConsultant(participant.getConsultantId()));
              return new GroupChatParticipantDTO()
                  .consultantId(participant.getConsultantId())
                  .role(GroupChatParticipantDTO.RoleEnum.fromValue(participant.getRole().name()))
                  .displayName(
                      consultant
                          .map(c -> resolveParticipantDisplayName(chat, c))
                          .orElse(participant.getConsultantId()))
                  .avatarKind(
                      consultant.map(Consultant::getAvatarKind).map(Enum::name).orElse(null))
                  .avatarId(consultant.map(Consultant::getAvatarId).orElse(null));
            })
        .toList();
  }

  /**
   * The participant list reaches the advice seeker's own chat list ({@code /users/sessions/askers},
   * {@code /users/sessions/room}), so the public rule applies: display name, else the username the
   * Matrix ID already shows, never the real name (ORISO-UserService#1203). Only a members-only
   * internal group chat of colleagues, which no advice seeker joins, lists colleagues by name.
   */
  private String resolveParticipantDisplayName(Chat chat, Consultant consultant) {
    if (ColleagueChatDisplayName.isColleagueOnly(chat)) {
      return ColleagueChatDisplayName.of(consultant);
    }
    var name = consultantDisplayNameResolver.resolveMatrixDisplayName(consultant);
    return name == null || name.isBlank() ? consultant.getId() : name;
  }

  private Set<ChatAgency> loadChatAgencies(Long chatId) {
    return new HashSet<>(chatAgencyRepository.findByChat_Id(chatId));
  }

  private Map<Long, Set<ChatAgency>> loadChatAgenciesByChatId(List<Chat> chats) {
    var chatIds = chats.stream().map(Chat::getId).collect(Collectors.toSet());
    if (chatIds.isEmpty()) {
      return Map.of();
    }

    return chatAgencyRepository.findByChat_IdIn(chatIds).stream()
        .collect(
            Collectors.groupingBy(
                chatAgency -> chatAgency.getChat().getId(), Collectors.toCollection(HashSet::new)));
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

  /**
   * Returns the chat sessions with the given IDs that the consultant may see. Chats of another
   * Träger the consultant is not part of are left out (#1237).
   *
   * @param chatIds Set of chat IDs
   * @param consultant the consultant asking
   * @return List of {@link ConsultantSessionResponseDTO}
   */
  public List<ConsultantSessionResponseDTO> getChatSessionsForConsultantByIds(
      Set<Long> chatIds, Consultant consultant) {
    log.info("🔍 ChatService.getChatSessionsForConsultantByIds - chatIds: {}", chatIds);

    var chats =
        groupChatConsultantAccess.filterAccessible(
            withMembersOnlyChatsOf(
                consultant, chatIds, chatRepository.findByIdsWithChatAgencies(chatIds)),
            consultant);

    log.info("🔍 ChatService: Found {} chats in database", chats.size());
    chats.forEach(
        chat ->
            log.info(
                "   - Chat ID: {}, Topic: {}, Matrix room ID: {}, Owner: {}, Active: {}",
                chat.getId(),
                chat.getTopic(),
                chat.getMatrixRoomId(),
                chat.getChatOwner() != null ? chat.getChatOwner().getId() : null,
                chat.isActive()));

    var chatAgenciesByChatId = loadChatAgenciesByChatId(chats);

    var result = toConsultantResponses(chats, chatAgenciesByChatId);

    log.info("🔍 ChatService: Converted to {} ConsultantSessionResponseDTO", result.size());

    return result;
  }

  /**
   * Returns an {@link List} of {@link UserSessionResponseDTO} for the provided Matrix room IDs.
   *
   * @param matrixRoomIds Matrix room IDs
   * @return {@link List<UserSessionResponseDTO>}
   */
  public List<UserSessionResponseDTO> getChatSessionsByRoomIds(Set<String> matrixRoomIds) {
    var chats = chatRepository.findByMatrixRoomIdIn(matrixRoomIds);
    var chatAgenciesByChatId = loadChatAgenciesByChatId(chats);
    return chats.stream()
        .map(
            chat ->
                convertChatToUserSessionResponseDTO(
                    chat, chatAgenciesByChatId.getOrDefault(chat.getId(), Set.of())))
        .collect(Collectors.toList());
  }

  /**
   * Returns the chat sessions with the given Matrix room IDs that the consultant may see (#1237).
   */
  public List<ConsultantSessionResponseDTO> getChatSessionsForConsultantByRoomIds(
      Set<String> matrixRoomIds, Consultant consultant) {
    var chats =
        groupChatConsultantAccess
            .filterAccessible(chatRepository.findByMatrixRoomIdIn(matrixRoomIds), consultant)
            .stream()
            .filter(
                c ->
                    !de.caritas.cob.userservice.api.service.calendar.CalendarRoomAccess.concerns(c)
                        || calendarAccess.admitted(c).containsKey(consultant.getId()))
            .toList();
    var chatAgenciesByChatId = loadChatAgenciesByChatId(chats);
    return toConsultantResponses(chats, chatAgenciesByChatId);
  }

  /**
   * Delete a {@link Chat}
   *
   * @param chat the {@link Chat}
   */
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
    if (isTrue(chat.isActive())) {
      throw new ConflictException(
          String.format(
              "Chat with id %s is active. Therefore changing the chat settings is not supported.",
              chatId));
    }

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
