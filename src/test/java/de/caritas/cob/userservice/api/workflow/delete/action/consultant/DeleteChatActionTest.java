package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.DATABASE;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.MATRIX;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatMatrixRoom;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ChatMatrixRoomRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.archive.SessionDeleteService;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

@ExtendWith(MockitoExtension.class)
public class DeleteChatActionTest {

  @InjectMocks private DeleteChatAction deleteChatAction;

  @Mock private ChatRepository chatRepository;

  @Mock private ChatMatrixRoomRepository chatMatrixRoomRepository;

  @Mock
  private de.caritas.cob.userservice.api.service.matrixgroup.GroupMatrixLifecycleCleanup
      participationHistory;

  @Mock private MatrixSynapseService matrixSynapseService;

  @Mock private de.caritas.cob.userservice.api.service.ChatService chatService;

  @Mock private SessionRepository sessionRepository;

  @Mock private SessionDeleteService sessionDeleteService;

  @Mock private PlatformTransactionManager transactionManager;

  @BeforeEach
  public void setup() {
    lenient().when(matrixSynapseService.purgeRoom(anyString())).thenReturn(true);
  }

  @Test
  public void execute_Should_returnEmptyListAndPerformNoDeletion_When_consultantIsNoChatOwner() {
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(new Consultant(), emptyList());

    this.deleteChatAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(0));
    verify(this.chatRepository, times(1)).findByChatOwner(any());
    verifyNoInteractions(this.matrixSynapseService);
  }

  @Test
  public void execute_Should_leaveAKeptChatAlone() {
    var chats = new EasyRandom().objects(Chat.class, 2).collect(Collectors.toList());
    when(this.chatRepository.findByChatOwner(any())).thenReturn(chats);
    var workflowDTO = new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>());
    workflowDTO.getKeptChatIds().add(chats.get(0).getId());

    this.deleteChatAction.execute(workflowDTO);

    verify(participationHistory, never()).deleteSeries(chats.get(0));
    verify(matrixSynapseService, never()).purgeRoom(chats.get(0).getMatrixRoomId());
    verify(chatService, never()).deleteChatRecords(chats.get(0));
    verify(chatService).deleteChatRecords(chats.get(1));
  }

  /**
   * ORISO-Frontend#3066: the technical session stayed at marking, because the group was to be
   * handed over. It turned out to be nobody else's, and nothing else would delete the session.
   */
  @Test
  public void execute_Should_deleteTheTechnicalSessionWithItsGroup() {
    var chat = groupChat("!group:oriso");
    var technical = sessionOf("group-chat-system-1");
    when(sessionRepository.findByMatrixRoomId("!group:oriso")).thenReturn(Optional.of(technical));

    var workflowDTO = new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>());
    this.deleteChatAction.execute(workflowDTO);

    var order = inOrder(transactionManager, chatService, sessionDeleteService);
    order.verify(transactionManager).getTransaction(any());
    order.verify(chatService).deleteChatRecords(chat);
    order.verify(sessionDeleteService).deleteTechnicalSession(technical);
    order.verify(transactionManager).commit(any());
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(0));
  }

  @Test
  public void execute_Should_keepTheGroupForTheNextRun_When_itsTechnicalSessionCannotBeDeleted() {
    groupChat("!group:oriso");
    var technical = sessionOf("group-chat-system-1");
    when(sessionRepository.findByMatrixRoomId("!group:oriso")).thenReturn(Optional.of(technical));
    doThrow(new IllegalStateException("step failed"))
        .when(sessionDeleteService)
        .deleteTechnicalSession(technical);

    var workflowDTO = new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>());
    this.deleteChatAction.execute(workflowDTO);

    verify(transactionManager).rollback(any());
    verify(transactionManager, never()).commit(any());
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
  }

  /** The case of a members-only chat is closed with the chat, and a real case is never touched. */
  @Test
  public void execute_Should_leaveEveryOtherSessionAlone() {
    var chat = groupChat("!group:oriso");
    var asker = sessionOf("asker");
    when(sessionRepository.findByMatrixRoomId("!group:oriso")).thenReturn(Optional.of(asker));

    this.deleteChatAction.execute(
        new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>()));
    chat.setMembersOnly(true);
    asker.getUser().setUserId("group-chat-system-1");
    this.deleteChatAction.execute(
        new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>()));

    verifyNoInteractions(sessionDeleteService);
    verify(chatService, times(2)).deleteChatRecords(chat);
  }

  private Chat groupChat(String room) {
    var chat = new Chat();
    chat.setId(3L);
    chat.setMatrixRoomId(room);
    var owner = new Consultant();
    owner.setId("owner");
    chat.setChatOwner(owner);
    when(this.chatRepository.findByChatOwner(any())).thenReturn(List.of(chat));
    return chat;
  }

  private static Session sessionOf(String userId) {
    var user = new User();
    user.setUserId(userId);
    var session = new Session();
    session.setUser(user);
    return session;
  }

  @Test
  public void execute_Should_returnEmptyListAndPerformDeletion_When_consultantIsChatOwner() {
    List<Chat> chats = new EasyRandom().objects(Chat.class, 5).collect(Collectors.toList());
    when(this.chatRepository.findByChatOwner(any())).thenReturn(chats);
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(new Consultant(), emptyList());

    this.deleteChatAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(0));
    verify(this.matrixSynapseService, times(5)).purgeRoom(anyString());
    verify(this.chatRepository, times(1)).findByChatOwner(any());
    // ORISO-Admin#1523: the same delete as stopping a group chat, participants included.
    chats.forEach(chat -> verify(this.chatService).deleteChatRecords(chat));
    verify(this.chatRepository, org.mockito.Mockito.never()).deleteAll(any());
  }

  @Test
  public void execute_Should_returnExpectedWorkflowErrorsAndLogErrors_When_deletionOfChatsFailes() {
    List<Chat> chats = new EasyRandom().objects(Chat.class, 5).collect(Collectors.toList());
    when(this.chatRepository.findByChatOwner(any())).thenReturn(chats);
    doThrow(new RuntimeException()).when(this.chatService).deleteChatRecords(any());
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>());

    this.deleteChatAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(1));
  }

  @Test
  public void
      execute_Should_returnExpectedWorkflowErrorsAndLogErrors_When_deletionOfSingleChatFailes() {
    Chat chat = new EasyRandom().nextObject(Chat.class);
    when(this.chatRepository.findByChatOwner(any())).thenReturn(singletonList(chat));
    doThrow(new RuntimeException()).when(this.chatService).deleteChatRecords(any());
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>());

    this.deleteChatAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(1));
    assertThat(workflowErrors.get(0).getDeletionSourceType(), is(CONSULTANT));
    assertThat(workflowErrors.get(0).getDeletionTargetType(), is(DATABASE));
    assertThat(workflowErrors.get(0).getIdentifier(), is(chat.getChatOwner().getId()));
    assertThat(workflowErrors.get(0).getReason(), is("Unable to delete chats in database"));
    assertThat(workflowErrors.get(0).getTimestamp(), notNullValue());
  }

  @Test
  public void execute_Should_returnMatrixWorkflowError_When_matrixRoomPurgeFails() {
    Chat chat = new EasyRandom().nextObject(Chat.class);
    when(this.chatRepository.findByChatOwner(any())).thenReturn(singletonList(chat));
    when(this.matrixSynapseService.purgeRoom(chat.getMatrixRoomId())).thenReturn(false);
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>());

    this.deleteChatAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(1));
    assertThat(workflowErrors.get(0).getDeletionSourceType(), is(CONSULTANT));
    assertThat(workflowErrors.get(0).getDeletionTargetType(), is(MATRIX));
    assertThat(workflowErrors.get(0).getIdentifier(), is(chat.getMatrixRoomId()));
    assertThat(workflowErrors.get(0).getReason(), is("Unable to delete Matrix room"));
    assertThat(workflowErrors.get(0).getTimestamp(), notNullValue());
  }

  /** ORISO-Frontend#2974: without its row nobody knows the room any more, and nothing retries. */
  @Test
  void execute_Should_keepOnlyTheChatWhoseRoomCouldNotBePurged() {
    Chat kept = new EasyRandom().nextObject(Chat.class);
    Chat gone = new EasyRandom().nextObject(Chat.class);
    kept.setId(1L);
    gone.setId(2L);
    gone.setMatrixRoomId("!gone");
    kept.setMatrixRoomId("!kept");
    when(this.chatRepository.findByChatOwner(any())).thenReturn(List.of(kept, gone));
    when(this.matrixSynapseService.purgeRoom("!kept")).thenReturn(false, true);

    var firstRun = new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>());
    this.deleteChatAction.execute(firstRun);

    assertThat(firstRun.getDeletionWorkflowErrors(), hasSize(1));
    verify(this.chatService).deleteChatRecords(gone);
    verify(this.chatService, never()).deleteChatRecords(kept);

    var nextRun = new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>());
    this.deleteChatAction.execute(nextRun);

    assertThat(nextRun.getDeletionWorkflowErrors(), hasSize(0));
    verify(this.chatService).deleteChatRecords(kept);
  }

  @Test
  void execute_Should_keepTheChat_When_theRoomOfItsNextDateCannotBePurged() {
    Chat chat = new EasyRandom().nextObject(Chat.class);
    when(this.chatRepository.findByChatOwner(any())).thenReturn(singletonList(chat));
    when(this.chatMatrixRoomRepository.findBySeries_IdInOrderByOccurrenceIndexAsc(
            List.of(chat.getId())))
        .thenReturn(List.of(new ChatMatrixRoom("!next", chat, 1, 7L)));
    when(this.matrixSynapseService.purgeRoom("!next"))
        .thenThrow(new IllegalStateException("Synapse down"));
    var workflowDTO = new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>());

    this.deleteChatAction.execute(workflowDTO);

    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
    assertThat(workflowDTO.getDeletionWorkflowErrors().get(0).getIdentifier(), is("!next"));
    verify(this.matrixSynapseService).purgeRoom(chat.getMatrixRoomId());
    verify(this.chatService, never()).deleteChatRecords(any());
  }

  @Test
  void execute_Should_keepTheChatUntilTheRoomOfItsNextDateIsPurged() {
    Chat chat = new EasyRandom().nextObject(Chat.class);
    when(this.chatRepository.findByChatOwner(any())).thenReturn(singletonList(chat));
    when(this.chatMatrixRoomRepository.findBySeries_IdInOrderByOccurrenceIndexAsc(
            List.of(chat.getId())))
        .thenReturn(List.of(new ChatMatrixRoom("!next", chat, 1, 7L)));
    when(this.matrixSynapseService.purgeRoom(chat.getMatrixRoomId())).thenReturn(true);
    when(this.matrixSynapseService.purgeRoom("!next")).thenReturn(false, true);

    var firstRun = new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>());
    this.deleteChatAction.execute(firstRun);

    assertThat(firstRun.getDeletionWorkflowErrors(), hasSize(1));
    assertThat(firstRun.getDeletionWorkflowErrors().get(0).getIdentifier(), is("!next"));
    verify(this.chatService, never()).deleteChatRecords(any());

    var nextRun = new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>());
    this.deleteChatAction.execute(nextRun);

    assertThat(nextRun.getDeletionWorkflowErrors(), hasSize(0));
    verify(this.chatService).deleteChatRecords(chat);
  }

  /** CodeRabbit on #2025: an account with many rooms must not work on beside the nightly run. */
  /** #2025: the recorded rooms of all chats come from one read, not one per chat. */
  @Test
  void execute_Should_readTheRecordedRoomsOfAllChatsAtOnce() {
    var random = new EasyRandom();
    Chat first = random.nextObject(Chat.class);
    Chat second = random.nextObject(Chat.class);
    when(this.chatRepository.findByChatOwner(any())).thenReturn(List.of(first, second));
    when(this.chatMatrixRoomRepository.findBySeries_IdInOrderByOccurrenceIndexAsc(
            List.of(first.getId(), second.getId())))
        .thenReturn(
            List.of(
                new ChatMatrixRoom("!first-next", first, 1, 7L),
                new ChatMatrixRoom("!second-next", second, 1, 7L)));
    when(this.matrixSynapseService.purgeRoom(any())).thenReturn(true);

    this.deleteChatAction.execute(
        new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>()));

    verify(this.chatMatrixRoomRepository, times(1))
        .findBySeries_IdInOrderByOccurrenceIndexAsc(any());
    verify(this.matrixSynapseService).purgeRoom("!first-next");
    verify(this.matrixSynapseService).purgeRoom("!second-next");
  }

  @Test
  void execute_Should_stopBeforeTheNextChat_When_anotherRunTookOver() {
    var chats = new EasyRandom().objects(Chat.class, 2).collect(Collectors.toList());
    when(this.chatRepository.findByChatOwner(any())).thenReturn(chats);
    var held = List.of(true, false).iterator();

    this.deleteChatAction.execute(
        new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>(), held::next));

    verify(this.matrixSynapseService).purgeRoom(chats.get(0).getMatrixRoomId());
    verify(this.matrixSynapseService, org.mockito.Mockito.never())
        .purgeRoom(chats.get(1).getMatrixRoomId());
    verifyNoInteractions(this.chatService);
  }

  /** The lease runs out while the first of a circle's rooms is being purged. */
  @Test
  void execute_Should_touchNothingMore_When_theLeaseIsLostDuringARoomPurge() {
    Chat chat = new EasyRandom().nextObject(Chat.class);
    when(this.chatRepository.findByChatOwner(any())).thenReturn(singletonList(chat));
    when(this.chatMatrixRoomRepository.findBySeries_IdInOrderByOccurrenceIndexAsc(
            List.of(chat.getId())))
        .thenReturn(List.of(new ChatMatrixRoom("!next", chat, 1, 7L)));
    var held = new java.util.concurrent.atomic.AtomicBoolean(true);
    when(this.matrixSynapseService.purgeRoom(chat.getMatrixRoomId()))
        .thenAnswer(
            call -> {
              held.set(false);
              return true;
            });
    var workflowDTO = new ConsultantDeletionWorkflowDTO(new Consultant(), new ArrayList<>());
    workflowDTO.setRunStillOwned(held::get);

    this.deleteChatAction.execute(workflowDTO);

    verify(this.matrixSynapseService, never()).purgeRoom("!next");
    verify(this.chatService, never()).deleteChatRecords(any());
  }
}
