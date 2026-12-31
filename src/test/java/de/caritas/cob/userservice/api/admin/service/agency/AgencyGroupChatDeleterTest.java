package de.caritas.cob.userservice.api.admin.service.agency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Chat.ChatInterval;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRow;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.ChatService;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.archive.SessionDeleteService;
import de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService;
import de.caritas.cob.userservice.api.service.matrixgroup.ChatMatrixRoomHistory;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

@ExtendWith(MockitoExtension.class)
class AgencyGroupChatDeleterTest {

  private static final Long AGENCY = 7L;
  private static final String CURRENT_ROOM = "!current:oriso";
  private static final String PREPARED_ROOM = "!prepared:oriso";

  @Mock private ChatRepository chatRepository;
  @Mock private ChatAgencyRepository chatAgencyRepository;
  @Mock private AgencyService agencies;
  @Mock private ChatService chatService;
  @Mock private ChatMatrixRoomHistory roomHistory;
  @Mock private GroupChatMatrixCleanupService matrixCleanup;
  @Mock private PlatformTransactionManager transactionManager;
  @Mock private SessionRepository sessionRepository;
  @Mock private SessionDeleteService sessionDeleteService;

  private AgencyGroupChatDeleter deleter;

  @BeforeEach
  void setUp() {
    deleter =
        new AgencyGroupChatDeleter(
            chatRepository,
            chatAgencyRepository,
            new CentreTenants(agencies),
            chatService,
            roomHistory,
            matrixCleanup,
            transactionManager,
            sessionRepository,
            sessionDeleteService);
  }

  /**
   * After a partly failed Träger deletion the centre may be purged: whose it was must not be lost.
   */
  @Test
  void findChatsOfTenant_Should_nameTheCentresNobodyKnows_ofItsOwnersGroups() {
    var orphan = chat(1L, true, false);
    orphan.getChatOwner().setTenantId(5L);
    var elsewhere = chat(2L, true, false);
    elsewhere.getChatOwner().setTenantId(6L);
    when(chatRepository.findCentresWithGroupChats()).thenReturn(List.of(7L, 8L));
    when(agencies.getAgenciesWithoutCaching(any())).thenReturn(List.of());
    when(chatRepository.findByAgencyIds(Set.of(7L, 8L))).thenReturn(List.of(orphan, elsewhere));
    when(chatAgencyRepository.findAgencyIdsByChatIds(List.of(1L)))
        .thenReturn(List.of(new ChatAgencyRow(1L, 7L)));

    var left = deleter.findChatsOfTenant(5L);

    assertThat(left.chats()).isEmpty();
    assertThat(left.unknownCentres()).containsExactly(7L);
  }

  @Test
  void deleteChatsOf_Should_deleteAnInactiveScheduledChat_andPurgeItsRoom() {
    var scheduled = chat(1L, false, false);
    scheduled.setStartDate(LocalDateTime.now().plusDays(3));
    given(scheduled);
    when(roomHistory.preparedNextRoom(scheduled)).thenReturn(Optional.empty());
    when(matrixCleanup.purgeUnjournaledRoom(CURRENT_ROOM)).thenReturn(true);

    var deleted = deleter.deleteChatsOf(AGENCY);

    assertThat(deleted.count()).isEqualTo(1);
    assertThat(deleted.failedChatIds()).isEmpty();
    var order = inOrder(matrixCleanup, chatService, transactionManager);
    order.verify(matrixCleanup).lockOwner(scheduled.getChatOwner());
    order.verify(chatService).deleteChatRecords(scheduled);
    order.verify(matrixCleanup).purgeUnjournaledRoom(CURRENT_ROOM);
    order.verify(transactionManager).commit(any());
  }

  /**
   * Nothing would delete it once the chat is gone. It may be another Träger's, which a Träger admin
   * who deletes the centre does not see.
   */
  @Test
  void deleteChatsOf_Should_deleteTheTechnicalSessionWithItsChat() {
    TenantContext.setCurrentTenant(1L);
    var circle = chat(1L, false, false);
    given(circle);
    var technical = sessionOf("group-chat-system-9");
    when(sessionRepository.findByMatrixRoomId(CURRENT_ROOM))
        .thenAnswer(
            call ->
                Optional.of(technical)
                    .filter(session -> TenantContext.isTechnicalOrSuperAdminContext()));
    // The deletion reads the row again: without this it would silently find nothing.
    doAnswer(
            call -> {
              assertThat(TenantContext.isTechnicalOrSuperAdminContext()).isTrue();
              return null;
            })
        .when(sessionDeleteService)
        .deleteTechnicalSession(technical);
    when(matrixCleanup.purgeUnjournaledRoom(CURRENT_ROOM)).thenReturn(true);

    assertThat(deleter.deleteChatsOf(AGENCY).count()).isEqualTo(1);

    var order = inOrder(chatService, sessionDeleteService, matrixCleanup);
    order.verify(chatService).deleteChatRecords(circle);
    order.verify(sessionDeleteService).deleteTechnicalSession(technical);
    order.verify(matrixCleanup).purgeUnjournaledRoom(CURRENT_ROOM);
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(1L);
  }

  @Test
  void deleteChatsOf_Should_keepAndReportTheChat_When_itsTechnicalSessionStays_andRetryNextCall() {
    var circle = chat(1L, false, false);
    given(circle);
    var technical = sessionOf("group-chat-system-9");
    when(sessionRepository.findByMatrixRoomId(CURRENT_ROOM)).thenReturn(Optional.of(technical));
    doThrow(new IllegalStateException("Session not deleted"))
        .doNothing()
        .when(sessionDeleteService)
        .deleteTechnicalSession(technical);

    var first = deleter.deleteChatsOf(AGENCY);

    assertThat(first.count()).isZero();
    assertThat(first.failedChatIds()).containsExactly(1L);
    // The records come back with the rollback, and the room must still be there for them.
    verify(transactionManager).rollback(any());
    verify(transactionManager, never()).commit(any());
    verify(matrixCleanup, never()).purgeUnjournaledRoom(any());

    when(matrixCleanup.purgeUnjournaledRoom(CURRENT_ROOM)).thenReturn(true);
    var second = deleter.deleteChatsOf(AGENCY);

    assertThat(second.count()).isEqualTo(1);
    assertThat(second.failedChatIds()).isEmpty();
    verify(transactionManager).commit(any());
  }

  @Test
  void deleteChatsOf_Should_leaveACounsellingCaseAndTheClosedCaseOfAPrivateChatAlone() {
    var circle = chat(1L, false, false);
    given(circle);
    lenient()
        .when(sessionRepository.findByMatrixRoomId(CURRENT_ROOM))
        .thenReturn(Optional.of(sessionOf("an-advice-seeker")));
    when(matrixCleanup.purgeUnjournaledRoom(CURRENT_ROOM)).thenReturn(true);
    assertThat(deleter.deleteChatsOf(AGENCY).count()).isEqualTo(1);

    circle.setMembersOnly(true);
    lenient()
        .when(sessionRepository.findByMatrixRoomId(CURRENT_ROOM))
        .thenReturn(Optional.of(sessionOf("group-chat-system-1")));
    assertThat(deleter.deleteChatsOf(AGENCY).count()).isEqualTo(1);

    verify(sessionDeleteService, never()).deleteTechnicalSession(any());
  }

  @Test
  void deleteChatsOf_Should_endAnActiveRecurringSeries_withoutCreatingItsNextOccurrence() {
    var series = chat(2L, true, true);
    series.setRepeatCount(12);
    series.setChatInterval(ChatInterval.WEEKLY);
    series.setCurrentOccurrenceIndex(3);
    given(series);
    when(roomHistory.preparedNextRoom(series)).thenReturn(Optional.of(PREPARED_ROOM));
    when(matrixCleanup.purgeUnjournaledRoom(any())).thenReturn(true);

    var deleted = deleter.deleteChatsOf(AGENCY);

    assertThat(deleted.count()).isEqualTo(1);
    verify(chatService).deleteChatRecords(series);
    verify(matrixCleanup).purgeUnjournaledRoom(CURRENT_ROOM);
    verify(matrixCleanup).purgeUnjournaledRoom(PREPARED_ROOM);
    // No room for a next occurrence, no member carried, nothing saved as "next chat".
    verify(matrixCleanup).lockOwner(series.getChatOwner());
    verifyNoMoreInteractions(matrixCleanup);
    verify(chatService, never()).saveChat(any());
  }

  @Test
  void deleteChatsOf_Should_keepAndReportTheChat_When_aRoomCannotBePurged_andDeleteItNextCall() {
    var series = chat(3L, true, true);
    given(series);
    when(roomHistory.preparedNextRoom(series)).thenReturn(Optional.of(PREPARED_ROOM));
    when(matrixCleanup.purgeUnjournaledRoom(CURRENT_ROOM)).thenReturn(true);
    when(matrixCleanup.purgeUnjournaledRoom(PREPARED_ROOM)).thenReturn(false, true);

    var first = deleter.deleteChatsOf(AGENCY);

    assertThat(first.count()).isZero();
    assertThat(first.failedChatIds()).containsExactly(3L);
    // The record deletion is rolled back, so the chat is still there to be found again.
    verify(transactionManager).rollback(any());
    verify(transactionManager, never()).commit(any());

    var second = deleter.deleteChatsOf(AGENCY);

    assertThat(second.count()).isEqualTo(1);
    assertThat(second.failedChatIds()).isEmpty();
    verify(transactionManager).commit(any());
  }

  @Test
  void deleteChatsOf_Should_reportTheChatAsFailed_When_thePurgeThrows() {
    var chat = chat(4L, true, false);
    given(chat);
    when(roomHistory.preparedNextRoom(chat)).thenReturn(Optional.empty());
    when(matrixCleanup.purgeUnjournaledRoom(CURRENT_ROOM))
        .thenThrow(new IllegalStateException("Synapse down"));

    var deleted = deleter.deleteChatsOf(AGENCY);

    assertThat(deleted.failedChatIds()).containsExactly(4L);
    verify(transactionManager).rollback(any());
  }

  @Test
  void deleteChatsOf_Should_skipAChat_When_itWasDeletedSinceItWasListed() {
    var chat = chat(5L, false, false);
    when(chatRepository.findByAgencyIds(Set.of(AGENCY))).thenReturn(List.of(chat));
    when(chatRepository.findByIdForUpdate(5L)).thenReturn(Optional.empty());
    when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

    var deleted = deleter.deleteChatsOf(AGENCY);

    assertThat(deleted.count()).isZero();
    assertThat(deleted.failedChatIds()).isEmpty();
    verify(chatService, never()).deleteChatRecords(any());
    verify(matrixCleanup).lockOwner(chat.getChatOwner());
    verifyNoMoreInteractions(matrixCleanup);
  }

  /** The other centre is another Träger's, or the caller does not get to know whose. */
  @ParameterizedTest
  @NullSource
  @ValueSource(longs = 9L)
  void deleteChatsOf_Should_leaveAndReportAChat_When_itAlsoHasACentreOfAnotherTenant(Long other) {
    var shared = chat(6L, true, true);
    given(shared);
    at(shared, AGENCY, 8L);
    var answer = new ArrayList<>(List.of(centre(AGENCY, 1L)));
    if (other != null) {
      answer.add(centre(8L, other));
    }
    when(agencies.getAgenciesWithoutCaching(any())).thenReturn(answer);
    TenantContext.setCurrentTenant(1L);

    var deleted = deleter.deleteChatsOf(AGENCY);

    assertThat(deleted.count()).isZero();
    assertThat(deleted.failedChatIds()).containsExactly(6L);
    verify(chatService, never()).deleteChatRecords(any());
    verify(matrixCleanup, never()).purgeUnjournaledRoom(any());
    verify(chatAgencyRepository, never()).removeCentre(any(), any());
  }

  @Test
  void deleteChatsOf_Should_takeOnlyTheCentreOffAChat_When_itStaysAtAnotherOfTheSameTenant() {
    var shared = chat(6L, true, true);
    given(shared);
    at(shared, AGENCY, 8L);
    when(agencies.getAgenciesWithoutCaching(any()))
        .thenReturn(List.of(centre(AGENCY, 1L), centre(8L, 1L)));
    TenantContext.setCurrentTenant(1L);

    var deleted = deleter.deleteChatsOf(AGENCY);

    assertThat(deleted).isEqualTo(new AgencyGroupChatDeleter.Deleted(0, List.of()));
    assertThat(deleter.countChatsOf(AGENCY)).isZero();
    verify(chatAgencyRepository).removeCentre(6L, AGENCY);
    verify(chatService, never()).deleteChatRecords(any());
  }

  /** Whoever owns them: the counsellor may have moved to another Träger since. */
  @Test
  void findChatsOfTenant_Should_goByTheCentres_notByTheOwner() {
    var movedAway = chat(7L, false, false);
    movedAway.getChatOwner().setTenantId(9L);
    when(chatRepository.findCentresWithGroupChats()).thenReturn(List.of(AGENCY, 8L));
    when(agencies.getAgenciesWithoutCaching(any()))
        .thenReturn(List.of(centre(AGENCY, 1L), centre(8L, 9L)));
    when(chatRepository.findByAgencyIds(Set.of(AGENCY))).thenReturn(List.of(movedAway));

    var found = deleter.findChatsOfTenant(1L);

    assertThat(found.chats()).containsExactly(movedAway);
    assertThat(found.centres()).containsExactly(AGENCY);
    assertThat(deleter.findChatsOfTenant(3L).chats()).isEmpty();
  }

  @Test
  void deleteChat_Should_destroyTheChatOnly_When_allItsCentresGo() {
    var shared = chat(8L, false, false);
    given(shared);
    at(shared, AGENCY, 8L);
    when(matrixCleanup.purgeUnjournaledRoom(CURRENT_ROOM)).thenReturn(true);

    assertThatThrownBy(() -> deleter.deleteChat(shared, Set.of(AGENCY)))
        .isInstanceOf(AgencyGroupChatDeleter.AlsoAtAnotherTenantException.class);
    verify(chatService, never()).deleteChatRecords(any());

    assertThat(deleter.deleteChat(shared, Set.of(AGENCY, 8L))).isTrue();
    verify(chatService).deleteChatRecords(shared);
  }

  @Test
  void countChatsOf_Should_countInactiveChatsToo() {
    when(chatRepository.findByAgencyIds(Set.of(AGENCY)))
        .thenReturn(List.of(chat(1L, false, false), chat(2L, true, true)));

    assertThat(deleter.countChatsOf(AGENCY)).isEqualTo(2L);
  }

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  private static Session sessionOf(String userId) {
    var user = new User();
    user.setUserId(userId);
    var session = new Session();
    session.setUser(user);
    return session;
  }

  private static AgencyDTO centre(Long id, Long tenantId) {
    return new AgencyDTO().id(id).tenantId(tenantId);
  }

  private void at(Chat chat, Long... centres) {
    when(chatAgencyRepository.findAgencyIdsByChatIds(List.of(chat.getId())))
        .thenReturn(
            Stream.of(centres).map(centre -> new ChatAgencyRow(chat.getId(), centre)).toList());
  }

  private void given(Chat chat) {
    lenient().when(chatRepository.findByAgencyIds(Set.of(AGENCY))).thenReturn(List.of(chat));
    when(chatRepository.findByIdForUpdate(chat.getId())).thenReturn(Optional.of(chat));
    when(transactionManager.getTransaction(any())).thenAnswer(i -> new SimpleTransactionStatus());
  }

  private static Chat chat(Long id, boolean active, boolean repetitive) {
    var owner = new Consultant();
    owner.setId("owner-" + id);
    owner.setTenantId(1L);
    var chat = new Chat();
    chat.setId(id);
    chat.setChatOwner(owner);
    chat.setMatrixRoomId(CURRENT_ROOM);
    chat.setActive(active);
    chat.setRepetitive(repetitive);
    chat.setStartDate(LocalDateTime.now());
    chat.setDuration(60);
    return chat;
  }
}
