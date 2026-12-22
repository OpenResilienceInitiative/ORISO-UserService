package de.caritas.cob.userservice.api.service.sessionlist;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupChatParticipantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserChatDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.facade.ChatConverter;
import de.caritas.cob.userservice.api.helper.ColleagueChatDisplayName;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.CustomLocalDateTime;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;

/**
 * Maps a single authorised selection. No database or remote calls are made while iterating rows.
 */
@RequiredArgsConstructor
final class ChatListMapper {
  private final Map<Long, List<GroupChatParticipant>> rosters;
  private final Map<Long, List<Long>> agencyIdsByChat;
  private final Map<Long, AgencyDTO> agenciesById;
  private final Map<Long, List<String>> legacyModerators;
  private final Map<String, Consultant> localProfiles;
  private final Map<String, Consultant> membersOnlyProfiles;
  private final ConsultantDisplayNameResolver consultantDisplayNameResolver;

  /** Whether the owner's real name and username may go out with this chat (CrossTraegerNames). */
  private final Predicate<Chat> ownerNamed;

  UserSessionResponseDTO forUser(Chat chat) {
    return new UserSessionResponseDTO().chat(createUserChat(chat));
  }

  ConsultantSessionResponseDTO forConsultant(Chat chat, String inviteToken) {
    var userChat = createUserChat(chat);
    var owner = chat.getChatOwner();
    var named = ownerNamed.test(chat);
    userChat.setInviteToken(inviteToken);
    return new ConsultantSessionResponseDTO()
        .chat(userChat)
        .consultant(
            new SessionConsultantForConsultantDTO()
                .id(owner.getId())
                .firstName(named ? owner.getFirstName() : null)
                .lastName(named ? owner.getLastName() : null)
                .username(named ? owner.getUsername() : null)
                .avatarKind(owner.getAvatarKind() == null ? null : owner.getAvatarKind().name())
                .avatarId(owner.getAvatarId()));
  }

  private UserChatDTO createUserChat(Chat chat) {
    var participants = rosters.getOrDefault(chat.getId(), List.of());
    var agencyIds = agencyIdsByChat.getOrDefault(chat.getId(), List.of());
    var agencies = agencyIds.stream().map(agenciesById::get).collect(Collectors.toList());
    var moderators =
        participants.isEmpty()
            ? agencyIds.stream()
                .flatMap(id -> legacyModerators.getOrDefault(id, List.of()).stream())
                .distinct()
                .toArray(String[]::new)
            : participants.stream()
                .filter(
                    p ->
                        p.getRole() == ParticipantRole.OWNER
                            || p.getRole() == ParticipantRole.CO_MODERATOR)
                .map(GroupChatParticipant::getConsultantId)
                .toArray(String[]::new);

    // startDate/startTime go out as wall-clock time in chat.timezone, like they come in.
    var localStart = chat.localStartDate();
    var result =
        new UserChatDTO(
            chat.getId(),
            chat.getTopic(),
            localStart.toLocalDate(),
            localStart.toLocalTime().withNano(0),
            chat.getDuration(),
            chat.isRepetitive(),
            chat.isActive(),
            chat.getConsultingTypeId(),
            null,
            null,
            false,
            chat.getMatrixRoomId(),
            null,
            false,
            moderators,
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
    var profiles = chat.isMembersOnly() ? membersOnlyProfiles : localProfiles;
    result.setParticipants(
        participants.stream().map(p -> participantDto(chat, p, profiles)).toList());
    // ORISO-Frontend#2730, ADR-049: read-only until this date, then deleted.
    result.setDeletionDueAt(CustomLocalDateTime.toIsoTime(chat.getDeletionDueAt()));
    result.setSourceLanguage(chat.getSourceLanguage());
    result.setHintMessageTranslations(chat.getHintMessageTranslations());
    result.setGroupChatRulesTranslations(chat.getGroupChatRulesTranslations());
    if (ChatConverter.conversationTypeOf(chat) == ConversationType.SELF_HELP) {
      result.setGuestAccountMode(chat.getGuestAccountMode());
    }
    return result;
  }

  private GroupChatParticipantDTO participantDto(
      Chat chat, GroupChatParticipant participant, Map<String, Consultant> profiles) {
    var id = participant.getConsultantId();
    var consultant = profiles.get(id);
    return new GroupChatParticipantDTO()
        .consultantId(id)
        .role(GroupChatParticipantDTO.RoleEnum.fromValue(participant.getRole().name()))
        .displayName(consultant == null ? id : resolveParticipantDisplayName(chat, consultant))
        .avatarKind(
            consultant == null || consultant.getAvatarKind() == null
                ? null
                : consultant.getAvatarKind().name())
        .avatarId(consultant == null ? null : consultant.getAvatarId());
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
}
