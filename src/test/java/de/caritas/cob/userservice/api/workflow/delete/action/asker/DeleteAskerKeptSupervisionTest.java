package de.caritas.cob.userservice.api.workflow.delete.action.asker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixIdentifierRedactor;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomDeletionStatus;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomPurgeOutcome;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.SessionDataRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.SessionTopicRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.api.port.out.UserMobileTokenRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher;
import de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure;
import de.caritas.cob.userservice.api.service.matrix.OrisoRoomRegistry;
import de.caritas.cob.userservice.api.service.session.DeletedAskerSessionService;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import de.caritas.cob.userservice.api.workflow.delete.service.IdentityTombstoneService;
import de.caritas.cob.userservice.api.workflow.delete.service.SupervisionRoomPurge;
import de.caritas.cob.userservice.api.workflow.delete.service.TeamDiscussionPurgeService;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * #1117: the session step and the account step of an account deletion, run in their order with the
 * real {@link SupervisionRoomPurge}. A supervision that is not deleted keeps the session, and the
 * account must stay whole with it: no membership or push token removed, no "account deleted"
 * record.
 */
class DeleteAskerKeptSupervisionTest {

  private static final long SESSION_ID = 42L;
  private static final String CLIENT_ROOM = "!client:oriso.test";
  private static final String SIDE_ROOM = "!side:oriso.test";

  private final SessionRepository sessions = mock(SessionRepository.class);
  private final SessionSupervisorRepository supervisors = mock(SessionSupervisorRepository.class);
  private final MatrixSynapseService matrix = mock(MatrixSynapseService.class);
  private final SessionSupervisorFacade supervisorFacade = mock(SessionSupervisorFacade.class);
  private final UserRepository users = mock(UserRepository.class);
  private final UserChatRepository memberships = mock(UserChatRepository.class);
  private final UserMobileTokenRepository pushTokens = mock(UserMobileTokenRepository.class);
  private final IdentityTombstoneService tombstones = mock(IdentityTombstoneService.class);

  private final DeleteAskerRoomsAndSessionsAction sessionStep =
      new DeleteAskerRoomsAndSessionsAction(
          sessions,
          mock(SessionDataRepository.class),
          mock(CaseHandoverRequestRepository.class),
          new SupervisionRoomPurge(
              supervisors,
              matrix,
              mock(OrisoRoomRegistry.class),
              supervisorFacade,
              mock(PlatformTransactionManager.class),
              sessions,
              mock(MatrixIdentifierRedactor.class)),
          mock(SessionTopicRepository.class),
          mock(TeamDiscussionRepository.class),
          mock(TeamDiscussionPurgeService.class),
          mock(CallIdentityErasure.class),
          mock(DeletedAskerSessionService.class),
          mock(LifecycleEventPublisher.class));

  private final DeleteDatabaseAskerAction accountStep =
      new DeleteDatabaseAskerAction(users, memberships, pushTokens, tombstones);

  private final User user = new User();
  private final Session session = new Session();
  private final SessionSupervisor supervision = new SessionSupervisor();

  @BeforeEach
  void supervisedSession() {
    user.setUserId("asker");
    session.setId(SESSION_ID);
    session.setUser(user);
    session.setMatrixRoomId(CLIENT_ROOM);
    supervision.setId(1L);
    supervision.setSession(session);
    supervision.setMatrixRoomId(SIDE_ROOM);
    when(sessions.findByUser(user)).thenReturn(List.of(session));
    when(supervisors.findBySessionId(SESSION_ID)).thenReturn(List.of(supervision));
    when(supervisors.lockIdsBySessionId(SESSION_ID)).thenReturn(List.of(1L));
    when(matrix.roomDeletionStatus(SIDE_ROOM)).thenReturn(RoomDeletionStatus.COMPLETE);
  }

  @Test
  void theAccount_Should_stayWhole_When_theSideRoomCannotBePurged() {
    when(matrix.roomDeletionStatus(SIDE_ROOM)).thenReturn(RoomDeletionStatus.NO_TASK);
    when(matrix.purgeRoomOrConfirmGone(SIDE_ROOM)).thenReturn(RoomPurgeOutcome.FAILED);

    assertSessionAndAccountKept(deleteAccount());
  }

  @Test
  void theAccount_Should_stayWhole_When_aSupervisorCannotBeTakenOutOfTheChat() {
    supervision.setIsActive(true);
    when(supervisorFacade.releaseObservedRoomBeforeDeletion(1L)).thenReturn(false);

    assertSessionAndAccountKept(deleteAccount());
  }

  @Test
  void theAccount_Should_stayWhole_When_aSupervisionWasAddedMeanwhile() {
    when(supervisors.lockIdsBySessionId(SESSION_ID)).thenReturn(List.of(1L, 2L));

    assertSessionAndAccountKept(deleteAccount());
  }

  @Test
  void theAccount_Should_stayWhole_When_theSupervisionCannotBeRead() {
    when(supervisors.findBySessionId(SESSION_ID)).thenThrow(new IllegalStateException("db"));

    assertSessionAndAccountKept(deleteAccount());
  }

  @Test
  void theAccount_Should_go_When_theSupervisionIsGone() {
    assertThat(deleteAccount()).isEmpty();

    verify(sessions).delete(session);
    verify(tombstones).recordDeletedUser(user);
    verify(users).delete(user);
  }

  private List<DeletionWorkflowError> deleteAccount() {
    var workflow = new AskerDeletionWorkflowDTO(user, new ArrayList<>());
    sessionStep.execute(workflow);
    accountStep.execute(workflow);
    return workflow.getDeletionWorkflowErrors();
  }

  private void assertSessionAndAccountKept(List<DeletionWorkflowError> errors) {
    assertThat(errors)
        .singleElement()
        .extracting(DeletionWorkflowError::getDeletionTargetType)
        .isEqualTo(DeletionTargetType.USER_CONTENT);
    verify(supervisors, never()).deleteAllBySessionId(any());
    verify(sessions, never()).delete(any());
    verifyNoInteractions(memberships, pushTokens, tombstones, users);
  }
}
