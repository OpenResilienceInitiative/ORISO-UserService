package de.caritas.cob.userservice.api.service.sessionlist;

import static de.caritas.cob.userservice.api.helper.BatchLookup.inBatches;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRow;
import de.caritas.cob.userservice.api.port.out.ChatListRow;
import de.caritas.cob.userservice.api.port.out.ChatModeratorRow;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.UserChatLink;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.calendar.CalendarRoomAccess;
import de.caritas.cob.userservice.api.service.chat.CrossTraegerNames;
import de.caritas.cob.userservice.api.service.chat.GroupChatConsultantAccess;
import de.caritas.cob.userservice.api.service.chat.GroupChatInviteTokenService;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Reads chat lists. The roster used for visibility also supplies roles and participant rows. */
@Service
@RequiredArgsConstructor
public class ChatListService {

  private final ChatRepository chatRepository;
  private final GroupChatParticipantRepository groupChatParticipantRepository;
  private final ChatAgencyRepository chatAgencyRepository;
  private final ConsultantRepository consultants;
  private final AgencyService agencyService;
  private final GroupChatConsultantAccess groupChatConsultantAccess;
  private final MembersOnlyChatAccess membersOnlyChatAccess;
  private final CalendarRoomAccess calendarAccess;
  private final GroupChatInviteTokenService groupChatInviteTokenService;
  private final ConsultantDisplayNameResolver consultantDisplayNameResolver;
  private final CrossTraegerNames crossTraegerNames;

  public List<ChatListRow> candidates(Consultant consultant) {
    var agencies = ConsultantSessionReader.agencies(consultant);
    var rows = chatRepository.findVisibleListRows(consultant.getId(), agencies);
    // Membership and a same-tenant centre can be checked from the projection. Only live calendar
    // admission and wider tenant scopes need additional data before counting.
    var checks =
        rows.stream()
            .filter(
                row ->
                    row.calendarRoom()
                        || (!row.rostered()
                            && (row.ownerId() == null
                                || !groupChatConsultantAccess.sameTenant(
                                    row.ownerTenantId(), consultant))))
            .collect(Collectors.toMap(ChatListRow::id, ChatListRow::matrixRoomId));
    if (checks.isEmpty()) return rows;
    var admitted =
        visiblePage(consultant, checks).chats().stream()
            .map(Chat::getId)
            .collect(Collectors.toSet());
    return rows.stream()
        .filter(row -> !checks.containsKey(row.id()) || admitted.contains(row.id()))
        .toList();
  }

  /** Match both id and room. A replaced room must not inherit the previous room's session. */
  public List<ConsultantSessionResponseDTO> getChatsForConsultant(
      Consultant consultant, Map<Long, String> requestedRooms) {
    if (requestedRooms.isEmpty()) {
      return List.of();
    }
    var page = visiblePage(consultant, requestedRooms);
    return toConsultantResponses(page.chats(), page.rosters());
  }

  /** The deleted circles the counsellor still reads in the archive (ORISO-Frontend#2730). */
  public List<ConsultantSessionResponseDTO> getDeletedCirclesForConsultant(Consultant consultant) {
    var rows =
        chatRepository.findVisibleDeletionPendingRows(
            consultant.getId(), ConsultantSessionReader.agencies(consultant));
    return getChatsForConsultant(
        consultant,
        rows.stream()
            // Without a room there is nothing to read in the archive.
            .filter(row -> row.matrixRoomId() != null)
            .collect(Collectors.toMap(ChatListRow::id, ChatListRow::matrixRoomId)));
  }

  private record VisiblePage(List<Chat> chats, Map<Long, List<GroupChatParticipant>> rosters) {}

  private VisiblePage visiblePage(Consultant consultant, Map<Long, String> requestedRooms) {
    var agencyIds = ConsultantSessionReader.agencies(consultant);
    var candidates =
        inBatches(
                requestedRooms.keySet().stream(),
                ids -> chatRepository.findVisibleListPage(consultant.getId(), agencyIds, ids))
            .filter(
                chat -> Objects.equals(requestedRooms.get(chat.getId()), chat.getMatrixRoomId()))
            .toList();
    var current = calendarVisible(candidates, consultant.getId());
    var rosters = loadRosters(current);
    var visible =
        current.stream()
            .filter(
                chat -> {
                  var participants = rosters.getOrDefault(chat.getId(), List.of());
                  // An empty roster on a members-only chat grants access to nobody.
                  return participants.isEmpty()
                      ? !membersOnlyChatAccess.concerns(chat)
                          && groupChatConsultantAccess.admitsAgencyChat(chat, consultant)
                      : includesViewer(participants, consultant);
                })
            .toList();
    return new VisiblePage(visible, rosters);
  }

  private List<Chat> calendarVisible(List<Chat> candidates, String viewer) {
    var rooms = candidates.stream().filter(CalendarRoomAccess::concerns).toList();
    if (rooms.isEmpty()) return candidates;
    var allowed = calendarAccess.admittedChatIds(rooms, viewer);
    return candidates.stream()
        .filter(chat -> !CalendarRoomAccess.concerns(chat) || allowed.contains(chat.getId()))
        .toList();
  }

  /**
   * A members-only chat (#1418) belongs to the people in it, wherever they work: it reaches a
   * member whose counselling centre or Träger is not the one the chat was created for, which the
   * agency-based lookup alone would miss. Anybody else never gets it here.
   */
  private List<Chat> withMembersOnlyChatsOf(
      Consultant consultant, Set<Long> requestedIds, List<Chat> found) {
    var missing = new HashSet<>(requestedIds);
    found.stream().map(Chat::getId).forEach(missing::remove);
    var seriesIds =
        inBatches(
                missing.stream(),
                ids ->
                    groupChatParticipantRepository.findBySeriesIdInAndConsultantId(
                        ids, consultant.getId()))
            .map(GroupChatParticipant::getSeriesId)
            .collect(Collectors.toSet());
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

  public List<ConsultantSessionResponseDTO> getChatSessionsForConsultantByIds(
      Set<Long> chatIds, Consultant consultant) {
    if (chatIds.isEmpty()) return List.of();
    var found = chatRepository.findByIdsWithChatAgencies(chatIds);
    var page = directPage(withMembersOnlyChatsOf(consultant, chatIds, found), consultant);
    return toConsultantResponses(page.chats(), page.rosters());
  }

  public List<ConsultantSessionResponseDTO> getChatSessionsForConsultantByRoomIds(
      Set<String> matrixRoomIds, Consultant consultant) {
    if (matrixRoomIds.isEmpty()) return List.of();
    var page = directPage(chatRepository.findByMatrixRoomIdIn(matrixRoomIds), consultant);
    // Duplicate legacy links are resolved after access checks and before any invite is minted.
    var selected =
        ConsultantConversation.chatsByRoom(page.chats(), Chat::getMatrixRoomId, Chat::getId);
    return toConsultantResponses(List.copyOf(selected.values()), page.rosters());
  }

  private VisiblePage directPage(List<Chat> candidates, Consultant consultant) {
    var admitted = groupChatConsultantAccess.filterAccessible(candidates, consultant);
    var current = calendarVisible(admitted, consultant.getId());
    var rosters = loadRosters(current);
    // The roster used to build the response may be newer than the initial admission query.
    var visible =
        current.stream()
            .filter(
                chat ->
                    !membersOnlyChatAccess.concerns(chat)
                        || includesViewer(
                            rosters.getOrDefault(chat.getId(), List.of()), consultant))
            .toList();
    return new VisiblePage(visible, rosters);
  }

  private static boolean includesViewer(
      List<GroupChatParticipant> participants, Consultant consultant) {
    return participants.stream().anyMatch(p -> consultant.getId().equals(p.getConsultantId()));
  }

  public List<UserSessionResponseDTO> getChatsForUserId(String userId) {
    return visibleUserChats(userId, chat -> true);
  }

  public List<UserSessionResponseDTO> getChatsForUserByIds(String userId, Set<Long> ids) {
    if (ids.isEmpty()) return List.of();
    return visibleUserChats(userId, link -> ids.contains(link.chatId()));
  }

  public List<UserSessionResponseDTO> getChatsForUserByRoomIds(String userId, Set<String> roomIds) {
    if (roomIds.isEmpty()) return List.of();
    return visibleUserChats(
        userId, link -> link.roomId() != null && roomIds.contains(link.roomId()));
  }

  /**
   * #1237: neither an id nor a room id grants access. Apply the same rules as the full list before
   * loading any participant profiles or agency metadata.
   */
  private List<UserSessionResponseDTO> visibleUserChats(
      String userId, Predicate<UserChatLink> requested) {
    var links = new LinkedHashMap<Long, UserChatLink>();
    for (var link : chatRepository.findUserChatLinks(userId)) {
      if (requested.test(link)) {
        links.merge(link.chatId(), link, (first, next) -> next.assigned() ? next : first);
      }
    }
    var byId =
        inBatches(links.keySet().stream(), ids -> chatRepository.findVisibleUserPage(userId, ids))
            .collect(Collectors.toMap(Chat::getId, Function.identity()));
    var candidates =
        links.values().stream()
            .map(link -> byId.get(link.chatId()))
            .filter(Objects::nonNull)
            .filter(
                chat -> Objects.equals(links.get(chat.getId()).roomId(), chat.getMatrixRoomId()))
            .filter(
                chat -> {
                  if (CalendarRoomAccess.concerns(chat)) {
                    return links.get(chat.getId()).assigned();
                  }
                  return !membersOnlyChatAccess.concerns(chat);
                })
            .toList();
    var current = calendarVisible(candidates, userId);
    var rosters = loadRosters(current);
    var visible =
        current.stream()
            .filter(
                chat -> links.get(chat.getId()).assigned() || !rosters.containsKey(chat.getId()))
            .toList();
    return toUserResponses(visible, rosters);
  }

  private Map<Long, List<GroupChatParticipant>> loadRosters(List<Chat> chats) {
    return inBatches(
            chats.stream().map(Chat::getId),
            groupChatParticipantRepository::findBySeriesIdInOrderById)
        .collect(Collectors.groupingBy(GroupChatParticipant::getSeriesId));
  }

  /** Mint legacy tokens once, for visible consultant rows only. */
  private List<ConsultantSessionResponseDTO> toConsultantResponses(
      List<Chat> chats, Map<Long, List<GroupChatParticipant>> rosters) {
    if (chats.isEmpty()) {
      return List.of();
    }
    var mapper = mapperFor(chats, rosters);
    var missingTokenIds =
        chats.stream()
            .filter(chat -> chat.getInviteToken() == null)
            .map(Chat::getId)
            .filter(Objects::nonNull)
            .distinct()
            .toList();
    var minted =
        missingTokenIds.isEmpty()
            ? Map.<Long, String>of()
            : groupChatInviteTokenService.tokensFor(missingTokenIds);
    return chats.stream()
        .map(
            chat ->
                mapper.forConsultant(
                    chat,
                    chat.getInviteToken() != null
                        ? chat.getInviteToken()
                        : minted.get(chat.getId())))
        .toList();
  }

  private List<UserSessionResponseDTO> toUserResponses(
      List<Chat> chats, Map<Long, List<GroupChatParticipant>> rosters) {
    if (chats.isEmpty()) {
      return List.of();
    }
    var mapper = mapperFor(chats, rosters);
    return chats.stream().map(mapper::forUser).toList();
  }

  private ChatListMapper mapperFor(
      List<Chat> chats, Map<Long, List<GroupChatParticipant>> rosters) {
    var links =
        inBatches(chats.stream().map(Chat::getId), chatAgencyRepository::findAgencyIdsByChatIds)
            .collect(
                Collectors.groupingBy(
                    ChatAgencyRow::chatId,
                    Collectors.mapping(ChatAgencyRow::agencyId, Collectors.toList())));
    var agencies =
        inBatches(
                links.values().stream().flatMap(Collection::stream).sorted(),
                agencyService::getAgencies)
            .filter(Objects::nonNull)
            .collect(Collectors.toMap(AgencyDTO::getId, Function.identity(), (a, b) -> a));
    var legacyAgencies =
        links.entrySet().stream()
            .filter(e -> !rosters.containsKey(e.getKey()))
            .flatMap(e -> e.getValue().stream());
    var legacyModerators =
        inBatches(legacyAgencies, consultants::findChatModerators)
            .collect(
                Collectors.groupingBy(
                    ChatModeratorRow::agencyId,
                    Collectors.mapping(ChatModeratorRow::matrixUserId, Collectors.toList())));

    // One id can occur in both scopes. A profile loaded across Träger must never fill a
    // missing tenant-scoped profile in an ordinary chat.
    var scope = chats.stream().collect(Collectors.partitioningBy(Chat::isMembersOnly));
    return new ChatListMapper(
        rosters,
        links,
        agencies,
        legacyModerators,
        profiles(scope.get(false), rosters),
        profiles(scope.get(true), rosters),
        consultantDisplayNameResolver,
        chat -> crossTraegerNames.shownIn(chat, chat.getChatOwner()));
  }

  private Map<String, Consultant> profiles(
      List<Chat> sameScope, Map<Long, List<GroupChatParticipant>> rosters) {
    if (sameScope.isEmpty()) {
      return Map.of();
    }
    var ids =
        sameScope.stream()
            .flatMap(chat -> rosters.getOrDefault(chat.getId(), List.of()).stream())
            .map(GroupChatParticipant::getConsultantId);
    return membersOnlyChatAccess.readingAcrossTraeger(
        sameScope.getFirst(),
        () ->
            inBatches(ids, consultants::findByIdInAndDeleteDateIsNull)
                .collect(Collectors.toMap(Consultant::getId, Function.identity())));
  }
}
