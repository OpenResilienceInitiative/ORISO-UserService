package de.caritas.cob.userservice.api.service.sessionlist;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.SessionDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionTopicDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserChatDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.api.service.matrix.MatrixRoomMembershipProvider;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.session.SessionTopicEnrichmentService;
import de.caritas.cob.userservice.topicservice.generated.web.model.TopicDTO;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.client.ResourceAccessException;

@ExtendWith(MockitoExtension.class)
class UserSessionListServiceTest {

  private static final String USER_ID = "user-id";

  @InjectMocks private UserSessionListService userSessionListService;
  @Mock private SessionService sessionService;
  @Mock private ChatListService chatService;
  @Mock private MatrixRoomMembershipProvider matrixRoomMembershipProvider;
  @Mock private SessionTopicEnrichmentService sessionTopicEnrichmentService;
  @Spy private SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

  @BeforeEach
  void setUp() {
    lenient()
        .when(matrixRoomMembershipProvider.joinedRoomsForAccount(USER_ID))
        .thenReturn(Set.of());
  }

  @Test
  void noRoomMeansNoMembershipRequestEvenForAnUnlinkedChat() {
    var chat = chatResponse(1L, null, ConversationType.INTERNAL_GROUP, LocalDateTime.now());
    when(chatService.getChatsForUserId(USER_ID)).thenReturn(List.of(chat));

    assertThat(userSessionListService.retrieveSessionsForAuthenticatedUser(USER_ID))
        .containsExactly(chat);
    assertThat(chat.getChat().isSubscribed()).isFalse();
    verify(matrixRoomMembershipProvider, never()).joinedRoomsForAccount(USER_ID);
  }

  @Test
  void anEmptyChatSelectionNeedsNoMatrixRequest() {
    assertThat(userSessionListService.retrieveChatsForUserAndChatIds(USER_ID, List.of(42L)))
        .isEmpty();
    verify(matrixRoomMembershipProvider, never()).joinedRoomsForAccount(USER_ID);
  }

  @Test
  void twoInvitationsForTheSameCaseAddItOnlyOnce() {
    var shared = sessionResponse("!shared:matrix.example", 1_700_000_100L);
    shared.getSession().setId(2L);
    when(sessionService.getInvitationMemberSessionsForUserId(USER_ID))
        .thenReturn(List.of(shared, shared));

    assertThat(userSessionListService.retrieveSessionsForAuthenticatedUser(USER_ID))
        .containsExactly(shared);
    verify(matrixRoomMembershipProvider, never()).joinedRoomsForAccount(USER_ID);
  }

  @Test
  void mergesDatabaseSessionsAndChatsWithMatrixMembership() {
    var session = sessionResponse("!session:matrix.example", 1_700_000_000L);
    var chatStart = LocalDateTime.of(2026, 7, 26, 10, 15);
    var chat = chatResponse(1L, "!chat:matrix.example", ConversationType.INTERNAL_GROUP, chatStart);
    when(sessionService.getSessionsForUserId(USER_ID)).thenReturn(List.of(session));
    when(chatService.getChatsForUserId(USER_ID)).thenReturn(List.of(chat));
    when(matrixRoomMembershipProvider.joinedRoomsForAccount(USER_ID))
        .thenReturn(Set.of("!chat:matrix.example"));

    var result = userSessionListService.retrieveSessionsForAuthenticatedUser(USER_ID);

    assertThat(result).containsExactly(session, chat);
    assertThat(session.getSession().getMessagesRead()).isTrue();
    assertThat(session.getLatestMessage()).hasTime(1_700_000_000_000L);
    assertThat(chat.getChat().isMessagesRead()).isTrue();
    assertThat(chat.getChat().isSubscribed()).isTrue();
    assertThat(chat.getLatestMessage())
        .isEqualTo(Timestamp.from(chatStart.toInstant(java.time.ZoneOffset.UTC)));
  }

  // #1747: a later person of an appointment invitation sees the shared conversation they joined.
  @Test
  void listsSharedInvitationConversationsNextToOwnSessionsWithoutDuplicates() {
    var own = sessionResponse("!own:matrix.example", 1_700_000_000L);
    own.getSession().setId(1L);
    var shared = sessionResponse("!shared:matrix.example", 1_700_000_100L);
    shared.getSession().setId(2L);
    var duplicateOfOwn = sessionResponse("!own:matrix.example", 1_700_000_000L);
    duplicateOfOwn.getSession().setId(1L);
    when(sessionService.getSessionsForUserId(USER_ID)).thenReturn(List.of(own));
    when(sessionService.getInvitationMemberSessionsForUserId(USER_ID))
        .thenReturn(List.of(shared, duplicateOfOwn));

    var result = userSessionListService.retrieveSessionsForAuthenticatedUser(USER_ID);

    assertThat(result).containsExactly(own, shared);
    assertThat(shared.getSession().getMessagesRead()).isTrue();
  }

  @Test
  void marksChatAsNotSubscribedWhenUserDidNotJoinTheMatrixRoom() {
    var chat =
        chatResponse(
            1L, "!not-joined:matrix.example", ConversationType.INTERNAL_GROUP, LocalDateTime.now());
    when(chatService.getChatsForUserId(USER_ID)).thenReturn(List.of(chat));

    userSessionListService.retrieveSessionsForAuthenticatedUser(USER_ID);

    assertThat(chat.getChat().isSubscribed()).isFalse();
  }

  @Test
  void aTopicCatalogueOutageStillReturnsThePersonalListWithItsTopicIds() {
    var session = sessionResponse("!session:matrix.example", 1_700_000_000L);
    session.getSession().setTopic(new SessionTopicDTO().id(7L));
    when(sessionService.getSessionsForUserId(USER_ID)).thenReturn(List.of(session));
    doThrow(new ResourceAccessException("timeout"))
        .when(sessionTopicEnrichmentService)
        .enrichSessionsWithTopicData(List.of(session.getSession()));

    var result = userSessionListService.retrieveSessionsForAuthenticatedUser(USER_ID);

    assertThat(result).containsExactly(session);
    assertThat(session.getSession().getTopic().getId()).isEqualTo(7L);
    assertThat(meterRegistry.get("userservice.session.list.topic.failures").counter().count())
        .isEqualTo(1);
  }

  @Test
  void enrichesOnlySessionEntriesWithTopicsWithoutAnyFeatureProperty() {
    var topics = mock(TopicService.class);
    when(topics.getAllTopicsMap()).thenReturn(Map.of(7L, new TopicDTO().id(7L).name("Housing")));
    var service =
        new UserSessionListService(
            sessionService,
            chatService,
            matrixRoomMembershipProvider,
            new SessionTopicEnrichmentService(topics),
            meterRegistry);
    var first = sessionResponse("!first:matrix.example", 1_700_000_000L);
    var second = sessionResponse("!second:matrix.example", 1_700_000_001L);
    first.getSession().setTopic(new SessionTopicDTO().id(7L));
    second.getSession().setTopic(new SessionTopicDTO().id(7L));
    var chat =
        chatResponse(
            1L, "!chat:matrix.example", ConversationType.INTERNAL_GROUP, LocalDateTime.now());
    when(sessionService.getSessionsForUserId(USER_ID)).thenReturn(List.of(first, second));
    when(chatService.getChatsForUserId(USER_ID)).thenReturn(List.of(chat));

    assertThat(service.retrieveSessionsForAuthenticatedUser(USER_ID))
        .containsExactly(first, second, chat);

    assertThat(first.getSession().getTopic().getName()).isEqualTo("Housing");
    assertThat(second.getSession().getTopic().getName()).isEqualTo("Housing");
    assertThat(first.getSession().getTopic()).isNotSameAs(second.getSession().getTopic());
    verify(topics).getAllTopicsMap();
  }

  @Test
  void knownChatRoomDoesNotTriggerASecondSessionLookup() {
    var chat =
        chatResponse(
            1L, "!chat:matrix.example", ConversationType.INTERNAL_GROUP, LocalDateTime.now());
    when(chatService.getChatsForUserByRoomIds(USER_ID, Set.of("!chat:matrix.example")))
        .thenReturn(List.of(chat));

    var result =
        userSessionListService.retrieveSessionsForAuthenticatedUserAndRoomIds(
            USER_ID, List.of("!chat:matrix.example"), Set.of("user"));

    assertThat(result).containsExactly(chat);
    verify(sessionService, never())
        .getSessionsByUserAndRoomIds(
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anySet(),
            org.mockito.ArgumentMatchers.anySet());
  }

  @Test
  void unassignedInternalChatIsNotExposedByRoomOrChatId() {
    when(chatService.getChatsForUserByRoomIds(USER_ID, Set.of("!internal:matrix.example")))
        .thenReturn(List.of());
    when(chatService.getChatsForUserByIds(USER_ID, Set.of(1087L))).thenReturn(List.of());
    assertThat(
            userSessionListService.retrieveSessionsForAuthenticatedUserAndRoomIds(
                USER_ID, List.of("!internal:matrix.example"), Set.of("user")))
        .isEmpty();
    assertThat(userSessionListService.retrieveChatsForUserAndChatIds(USER_ID, List.of(1087L)))
        .isEmpty();
  }

  @Test
  void selfHelpChatIsNotResolvedForAClientWhoHasNotJoinedIt() {
    // #1237: joining goes through the invite link (with its token) first; reading by id does not.
    when(chatService.getChatsForUserByIds(USER_ID, Set.of(1088L))).thenReturn(List.of());
    assertThat(userSessionListService.retrieveChatsForUserAndChatIds(USER_ID, List.of(1088L)))
        .isEmpty();
  }

  private UserSessionResponseDTO sessionResponse(String roomId, long messageDate) {
    return new UserSessionResponseDTO()
        .session(
            new SessionDTO().matrixRoomId(roomId).messageDate(messageDate).messagesRead(false));
  }

  private UserSessionResponseDTO chatResponse(
      long id, String roomId, ConversationType conversationType, LocalDateTime start) {
    var chat = new UserChatDTO();
    chat.setId(id);
    chat.setMatrixRoomId(roomId);
    chat.setConversationType(conversationType);
    chat.setStartDateWithTime(start);
    chat.setMessagesRead(false);
    return new UserSessionResponseDTO().chat(chat);
  }

  @Test
  void owningASessionDoesNotGrantAccessToAnUnlinkedChatInTheSameRoom() {
    var room = "!linked:example.test";
    var session = sessionResponse(room, 1_700_000_100L);
    when(sessionService.getSessionsByUserAndSessionIds(USER_ID, Set.of(1L), Set.of()))
        .thenReturn(List.of(session));

    assertThat(
            userSessionListService.retrieveSessionsForAuthenticatedUserAndSessionIds(
                USER_ID, List.of(1L), Set.of()))
        .containsExactly(session);
    verify(chatService).getChatsForUserByRoomIds(USER_ID, Set.of(room));
    verify(matrixRoomMembershipProvider, never()).joinedRoomsForAccount(USER_ID);
  }
}
