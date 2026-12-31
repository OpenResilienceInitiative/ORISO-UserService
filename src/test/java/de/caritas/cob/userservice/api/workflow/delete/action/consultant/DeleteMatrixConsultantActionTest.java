package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.MATRIX;
import static java.util.Collections.emptyList;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

@ExtendWith(MockitoExtension.class)
public class DeleteMatrixConsultantActionTest {

  private static final String MATRIX_USER_ID = "@consultant:matrix.example";
  private static final String MATRIX_ROOM_ID = "!room:matrix.example";
  private static final String CONSULTANT_ID = "consultant-id";

  @InjectMocks private DeleteMatrixConsultantAction deleteMatrixConsultantAction;

  @Mock private MatrixSynapseService matrixSynapseService;

  @Mock private SessionRepository sessionRepository;

  @Mock private de.caritas.cob.userservice.api.port.out.ConsultantRepository consultantRepository;

  @Mock private de.caritas.cob.userservice.api.port.out.UserRepository userRepository;

  @Mock private de.caritas.cob.userservice.api.port.out.ChatRepository chatRepository;

  @Mock
  private de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository
      participantRepository;

  @Mock
  private de.caritas.cob.userservice.api.service.matrixgroup.ChatMatrixRoomHistory roomHistory;

  @BeforeEach
  public void setup() {
    lenient()
        .when(sessionRepository.findByConsultantId(any(), any(Pageable.class)))
        .thenReturn(new PageImpl<>(emptyList()));
  }

  @Test
  public void execute_Should_deactivateMatrixUser_When_consultantHasMatrixUserId() {
    Consultant consultant = consultantWithMatrixUserId();
    when(matrixSynapseService.deactivateUser(MATRIX_USER_ID)).thenReturn(true);
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultant, emptyList());

    deleteMatrixConsultantAction.execute(workflowDTO);

    verify(matrixSynapseService, times(1)).deactivateUser(MATRIX_USER_ID);
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(0));
  }

  @Test
  public void execute_Should_purgeMatrixRoomsBeforeDeactivatingUser_When_sessionsExist() {
    Consultant consultant = consultantWithMatrixUserId();
    Session session = new Session();
    session.setMatrixRoomId(MATRIX_ROOM_ID);
    when(sessionRepository.findByConsultantId(eq(CONSULTANT_ID), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(session)));
    when(matrixSynapseService.purgeRoom(MATRIX_ROOM_ID)).thenReturn(true);
    when(matrixSynapseService.deactivateUser(MATRIX_USER_ID)).thenReturn(true);
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultant, emptyList());

    deleteMatrixConsultantAction.execute(workflowDTO);

    var inOrder = org.mockito.Mockito.inOrder(matrixSynapseService);
    inOrder.verify(matrixSynapseService).purgeRoom(MATRIX_ROOM_ID);
    inOrder.verify(matrixSynapseService).deactivateUser(MATRIX_USER_ID);
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(0));
  }

  /** ORISO-Frontend#3066: a group chat nobody could take over keeps its room. */
  @Test
  public void execute_Should_notPurgeTheRoomOfAKeptGroupChat() {
    Session session = new Session();
    session.setMatrixRoomId(MATRIX_ROOM_ID);
    when(sessionRepository.findByConsultantId(eq(CONSULTANT_ID), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(session)));
    givenKeptRoomWithPowerHandedOver(true);
    when(matrixSynapseService.deactivateUser(MATRIX_USER_ID)).thenReturn(true);

    deleteMatrixConsultantAction.execute(keptRoomWorkflow());

    verify(matrixSynapseService, never()).purgeRoom(MATRIX_ROOM_ID);
  }

  /** The next date's room is already prepared: it is as much the group's as the current one. */
  @Test
  public void execute_Should_alsoSecureThePreparedNextRoomOfAKeptGroupChat() {
    var chat = groupChat(CONSULTANT_ID, MATRIX_ROOM_ID);
    when(chatRepository.findAllById(java.util.Set.of(7L))).thenReturn(List.of(chat));
    when(roomHistory.recordedNextRooms(chat)).thenReturn(List.of("!next:matrix.example"));
    when(matrixSynapseService.keepRoomOwnedWithout(anyString(), eq(MATRIX_USER_ID)))
        .thenReturn(true);
    when(matrixSynapseService.deactivateUser(MATRIX_USER_ID)).thenReturn(true);
    var workflowDTO = keptRoomWorkflow();
    workflowDTO.getKeptChatIds().add(7L);

    deleteMatrixConsultantAction.execute(workflowDTO);

    verify(matrixSynapseService).keepRoomOwnedWithout(MATRIX_ROOM_ID, MATRIX_USER_ID);
    verify(matrixSynapseService).keepRoomOwnedWithout("!next:matrix.example", MATRIX_USER_ID);
  }

  /** Deactivated now, the account would leave the next date's room without an owner for good. */
  @Test
  public void execute_Should_keepTheAccountAndEveryRoom_When_thePreparedNextRoomCannotBeRead() {
    Session session = new Session();
    session.setMatrixRoomId("!enquiry:matrix.example");
    when(sessionRepository.findByConsultantId(eq(CONSULTANT_ID), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(session)));
    var chat = groupChat(CONSULTANT_ID, MATRIX_ROOM_ID);
    when(chatRepository.findAllById(java.util.Set.of(7L))).thenReturn(List.of(chat));
    when(roomHistory.recordedNextRooms(chat)).thenThrow(new IllegalStateException("database"));
    var workflowDTO = keptRoomWorkflow();
    workflowDTO.getKeptChatIds().add(7L);

    deleteMatrixConsultantAction.execute(workflowDTO);

    verifyNoInteractions(matrixSynapseService);
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
  }

  /**
   * After a transfer of primary ownership the creator still holds the session next to the chat.
   * Deleting the creator must not purge the room of a group somebody else owns.
   */
  @Test
  public void execute_Should_keepAndSecureTheRoomOfAGroupSomebodyElseOwnsByNow() {
    Session session = new Session();
    session.setMatrixRoomId(MATRIX_ROOM_ID);
    when(sessionRepository.findByConsultantId(eq(CONSULTANT_ID), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(session)));
    when(chatRepository.findByMatrixRoomIdIn(java.util.Set.of(MATRIX_ROOM_ID)))
        .thenReturn(List.of(groupChat("new-owner", MATRIX_ROOM_ID)));
    givenKeptRoomWithPowerHandedOver(true);
    when(matrixSynapseService.deactivateUser(MATRIX_USER_ID)).thenReturn(true);

    deleteMatrixConsultantAction.execute(
        new ConsultantDeletionWorkflowDTO(consultantWithMatrixUserId(), new ArrayList<>()));

    verify(matrixSynapseService, never()).purgeRoom(anyString());
    verify(matrixSynapseService).keepRoomOwnedWithout(MATRIX_ROOM_ID, MATRIX_USER_ID);
  }

  private de.caritas.cob.userservice.api.model.Chat groupChat(String ownerId, String roomId) {
    var owner = new Consultant();
    owner.setId(ownerId);
    var chat = new de.caritas.cob.userservice.api.model.Chat();
    chat.setChatOwner(owner);
    chat.setMatrixRoomId(roomId);
    return chat;
  }

  /** The kept room must not lose its only holder of the owner's level with the account. */
  @Test
  public void execute_Should_giveTheAdminTheRoomPowerOfAKeptRoomBeforeDeactivating() {
    givenKeptRoomWithPowerHandedOver(true);
    when(matrixSynapseService.deactivateUser(MATRIX_USER_ID)).thenReturn(true);
    ConsultantDeletionWorkflowDTO workflowDTO = keptRoomWorkflow();

    deleteMatrixConsultantAction.execute(workflowDTO);

    var order = inOrder(matrixSynapseService);
    order.verify(matrixSynapseService).keepRoomOwnedWithout(MATRIX_ROOM_ID, MATRIX_USER_ID);
    order.verify(matrixSynapseService).deactivateUser(MATRIX_USER_ID);
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(0));
  }

  @Test
  public void execute_Should_keepTheAccount_When_theRoomPowerCannotBeHandedOver() {
    givenKeptRoomWithPowerHandedOver(false);
    ConsultantDeletionWorkflowDTO workflowDTO = keptRoomWorkflow();

    deleteMatrixConsultantAction.execute(workflowDTO);

    verify(matrixSynapseService, never()).deactivateUser(any());
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
    assertThat(workflowDTO.getDeletionWorkflowErrors().get(0).getIdentifier(), is(MATRIX_USER_ID));
  }

  private ConsultantDeletionWorkflowDTO keptRoomWorkflow() {
    var workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultantWithMatrixUserId(), new ArrayList<>());
    workflowDTO.getKeptRoomIds().add(MATRIX_ROOM_ID);
    return workflowDTO;
  }

  private void givenKeptRoomWithPowerHandedOver(boolean handedOver) {
    when(matrixSynapseService.keepRoomOwnedWithout(MATRIX_ROOM_ID, MATRIX_USER_ID))
        .thenReturn(handedOver);
  }

  @Test
  public void execute_Should_appendDeletionWorkflowError_When_purgeRoomReturnsFalse() {
    Consultant consultant = consultantWithMatrixUserId();
    Session session = new Session();
    session.setMatrixRoomId(MATRIX_ROOM_ID);
    when(sessionRepository.findByConsultantId(eq(CONSULTANT_ID), any(Pageable.class)))
        .thenReturn(new PageImpl<>(List.of(session)));
    when(matrixSynapseService.purgeRoom(MATRIX_ROOM_ID)).thenReturn(false);
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());

    deleteMatrixConsultantAction.execute(workflowDTO);

    verify(matrixSynapseService, times(0)).deactivateUser(anyString());
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
  }

  @Test
  public void execute_Should_notCallMatrixSynapse_When_consultantHasNoMatrixUserId() {
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(new Consultant(), emptyList());

    deleteMatrixConsultantAction.execute(workflowDTO);

    verifyNoInteractions(matrixSynapseService);
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(0));
  }

  @Test
  public void execute_Should_appendDeletionWorkflowError_When_deactivateUserReturnsFalse() {
    Consultant consultant = consultantWithMatrixUserId();
    when(matrixSynapseService.deactivateUser(MATRIX_USER_ID)).thenReturn(false);
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());

    deleteMatrixConsultantAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(1));
    assertThat(workflowErrors.get(0).getDeletionSourceType(), is(CONSULTANT));
    assertThat(workflowErrors.get(0).getDeletionTargetType(), is(MATRIX));
    assertThat(workflowErrors.get(0).getIdentifier(), is(MATRIX_USER_ID));
    assertThat(workflowErrors.get(0).getReason(), is("Unable to delete Matrix user account"));
    assertThat(workflowErrors.get(0).getTimestamp(), notNullValue());
  }

  @Test
  public void execute_Should_notThrow_When_deactivateUserReturnsFalse() {
    Consultant consultant = consultantWithMatrixUserId();
    when(matrixSynapseService.deactivateUser(anyString())).thenReturn(false);
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());

    assertDoesNotThrow(() -> deleteMatrixConsultantAction.execute(workflowDTO));
  }

  @Test
  public void execute_Should_lockTheDeletedCounsellorOut_When_aKeptRoomCannotBePrepared() {
    givenKeptRoomWithPowerHandedOver(false);

    deleteMatrixConsultantAction.execute(deletedKeptRoomWorkflow(deletedConsultant()));

    var order = inOrder(matrixSynapseService);
    order.verify(matrixSynapseService).keepRoomOwnedWithout(MATRIX_ROOM_ID, MATRIX_USER_ID);
    order.verify(matrixSynapseService).resetPasswordAndLogOut(MATRIX_USER_ID);
    verify(matrixSynapseService, never()).deactivateUser(any());
  }

  @Test
  public void execute_Should_lockTheDeletedCounsellorOut_When_theRoomsCannotBeLookedUp() {
    when(chatRepository.findAllById(any())).thenThrow(new IllegalStateException("database"));
    var workflowDTO = deletedKeptRoomWorkflow(deletedConsultant());

    deleteMatrixConsultantAction.execute(workflowDTO);

    verify(matrixSynapseService).resetPasswordAndLogOut(MATRIX_USER_ID);
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
  }

  @Test
  public void execute_Should_notLockAnAccountThatSomebodyElseUses() {
    when(chatRepository.findAllById(any())).thenThrow(new IllegalStateException("database"));
    when(userRepository.isMatrixAccountUsedByAnother(MATRIX_USER_ID, CONSULTANT_ID))
        .thenReturn(true);

    deleteMatrixConsultantAction.execute(deletedKeptRoomWorkflow(deletedConsultant()));

    verify(matrixSynapseService, never()).resetPasswordAndLogOut(any());
  }

  @Test
  public void execute_Should_notLockTheAccountOfAReleasedUsername() {
    when(chatRepository.findAllById(any())).thenThrow(new IllegalStateException("database"));
    var consultant = deletedConsultant();
    consultant.setUsername("deleted:" + CONSULTANT_ID);

    deleteMatrixConsultantAction.execute(deletedKeptRoomWorkflow(consultant));

    verify(matrixSynapseService, never()).resetPasswordAndLogOut(any());
  }

  /** The action also rolls back half-created accounts: nobody deleted those. */
  @Test
  public void execute_Should_notLockAnAccountThatNobodyDeleted() {
    givenKeptRoomWithPowerHandedOver(false);

    deleteMatrixConsultantAction.execute(keptRoomWorkflow());

    verify(matrixSynapseService, never()).resetPasswordAndLogOut(any());
  }

  @Test
  public void keepRoomsOwnedBeforeClosing_Should_reportThePreparationFailure_When_lockingFails() {
    var chat = groupChat(CONSULTANT_ID, MATRIX_ROOM_ID);
    when(chatRepository.findByChatOwnerId(CONSULTANT_ID)).thenReturn(List.of(chat));
    when(chatRepository.findAllById(any())).thenReturn(List.of(chat));
    when(matrixSynapseService.resetPasswordAndLogOut(MATRIX_USER_ID))
        .thenThrow(new IllegalStateException("homeserver"));
    var consultant = deletedConsultant();

    var failure =
        assertThrows(
            IllegalStateException.class,
            () -> deleteMatrixConsultantAction.keepRoomsOwnedBeforeClosing(consultant));

    assertThat(failure.getMessage(), is("Unable to delete Matrix user account"));
    verify(matrixSynapseService).resetPasswordAndLogOut(MATRIX_USER_ID);
  }

  private Consultant deletedConsultant() {
    var consultant = consultantWithMatrixUserId();
    consultant.setDeleteDate(java.time.LocalDateTime.now());
    return consultant;
  }

  private ConsultantDeletionWorkflowDTO deletedKeptRoomWorkflow(Consultant consultant) {
    var workflowDTO = new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());
    workflowDTO.getKeptRoomIds().add(MATRIX_ROOM_ID);
    return workflowDTO;
  }

  private Consultant consultantWithMatrixUserId() {
    Consultant consultant = new Consultant();
    consultant.setId(CONSULTANT_ID);
    consultant.setMatrixUserId(MATRIX_USER_ID);
    return consultant;
  }

  /**
   * #1489: the old row survived a failed run, its username was released and a new counsellor took
   * the name, which reactivated this Matrix account for them. A retry must leave it alone.
   */
  @Test
  public void execute_Should_notDeactivateMatrixUser_When_anActiveConsultantNowHoldsIt() {
    Consultant consultant = consultantWithMatrixUserId();
    when(consultantRepository.isMatrixAccountUsedByAnother(MATRIX_USER_ID, CONSULTANT_ID))
        .thenReturn(true);
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultant, emptyList());

    deleteMatrixConsultantAction.execute(workflowDTO);

    verify(matrixSynapseService, org.mockito.Mockito.never()).deactivateUser(any());
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(0));
  }

  /** ORISO-Frontend#2974: an advice seeker who is not deleted uses the same Matrix account. */
  @Test
  public void execute_Should_notDeactivateMatrixUser_When_anAdviceSeekerUsesItToo() {
    when(userRepository.isMatrixAccountUsedByAnother(MATRIX_USER_ID, CONSULTANT_ID))
        .thenReturn(true);
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultantWithMatrixUserId(), emptyList());

    deleteMatrixConsultantAction.execute(workflowDTO);

    verify(matrixSynapseService, org.mockito.Mockito.never()).deactivateUser(any());
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(0));
  }

  /**
   * #1489: the name was released in an earlier run, after this account was deactivated. The new
   * holder may be in a cancellable deletion of their own (delete date set), so the lookup for an
   * active holder would not protect them; the released name does.
   */
  @Test
  public void execute_Should_notDeactivateMatrixUser_When_theUsernameWasAlreadyReleased() {
    Consultant consultant = consultantWithMatrixUserId();
    consultant.setUsername("deleted:" + CONSULTANT_ID);
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultant, emptyList());

    deleteMatrixConsultantAction.execute(workflowDTO);

    verify(matrixSynapseService, org.mockito.Mockito.never()).deactivateUser(any());
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(0));
  }

  /** A run that outlived its claim holds a stale copy; another run released the name meanwhile. */
  @Test
  public void execute_Should_notDeactivateMatrixUser_When_anotherRunReleasedTheUsernameMeanwhile() {
    Consultant stale = consultantWithMatrixUserId();
    Consultant current = consultantWithMatrixUserId();
    current.setUsername("deleted:" + CONSULTANT_ID);
    when(consultantRepository.findById(CONSULTANT_ID)).thenReturn(java.util.Optional.of(current));
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(stale, emptyList());

    deleteMatrixConsultantAction.execute(workflowDTO);

    verify(matrixSynapseService, org.mockito.Mockito.never()).deactivateUser(any());
  }
}
