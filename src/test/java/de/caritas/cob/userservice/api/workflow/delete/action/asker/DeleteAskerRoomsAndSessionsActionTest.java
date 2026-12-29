package de.caritas.cob.userservice.api.workflow.delete.action.asker;

import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.ASKER;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.DATABASE;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.TeamDiscussion;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.SessionDataRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionTopicRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRepository;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher.DeletedSession;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import de.caritas.cob.userservice.api.workflow.delete.service.SupervisionRoomPurge;
import de.caritas.cob.userservice.api.workflow.delete.service.TeamDiscussionPurgeService;
import de.caritas.cob.userservice.testutils.LogbackCaptor;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DeleteAskerRoomsAndSessionsActionTest {

  @InjectMocks private DeleteAskerRoomsAndSessionsAction deleteAskerRoomsAndSessionsAction;

  @Mock
  private de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure callIdentityErasure;

  @Mock private SessionRepository sessionRepository;

  @Mock private SessionDataRepository sessionDataRepository;

  @Mock private CaseHandoverRequestRepository caseHandoverRequestRepository;

  @Mock private SupervisionRoomPurge supervisionRoomPurge;

  @Mock private SessionTopicRepository sessionTopicRepository;

  @Mock private TeamDiscussionRepository teamDiscussionRepository;

  @Mock private TeamDiscussionPurgeService teamDiscussionPurgeService;

  @Mock private LifecycleEventPublisher lifecycleEventPublisher;

  @Mock
  private de.caritas.cob.userservice.api.service.session.DeletedAskerSessionService
      deletedAskerSessionService;

  private LogbackCaptor logCaptor;

  @BeforeEach
  void setup() {
    org.mockito.Mockito.lenient()
        .when(supervisionRoomPurge.purgeForSession(any(), any()))
        .thenReturn(true);
    logCaptor = LogbackCaptor.forClass(DeleteRoomsAndSessionAction.class);
  }

  @AfterEach
  void tearDown() {
    logCaptor.detach();
  }

  @Test
  void execute_Should_returnEmptyListAndPerformNoDeletions_When_userHasNoSession() {
    AskerDeletionWorkflowDTO workflowDTO = new AskerDeletionWorkflowDTO(new User(), emptyList());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(0));
    verifyNoMoreInteractions(this.sessionDataRepository);
    assertThat(logCaptor.events()).isEmpty();
  }

  @Test
  void execute_Should_returnEmptyListAndPerformAllDeletions_When_userSessionIsDeletedSuccessful()
      throws Exception {
    Session session = new EasyRandom().nextObject(Session.class);
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    AskerDeletionWorkflowDTO workflowDTO = new AskerDeletionWorkflowDTO(new User(), emptyList());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(0));
    assertThat(logCaptor.events()).isEmpty();
    verify(this.sessionDataRepository, times(1)).findBySessionId(session.getId());
    verify(this.sessionDataRepository, times(1)).deleteAll(any());
    verify(this.caseHandoverRequestRepository, times(1)).deleteAllBySessionId(session.getId());
    verify(this.supervisionRoomPurge, times(1)).purgeForSession(eq(session), any());
    verify(this.sessionTopicRepository, times(1)).deleteAllBySessionId(session.getId());
    verify(this.sessionRepository, times(1)).delete(session);
    InOrder dependencyOrder = inOrder(this.sessionTopicRepository, this.sessionRepository);
    dependencyOrder.verify(this.sessionTopicRepository).deleteAllBySessionId(session.getId());
    dependencyOrder.verify(this.sessionRepository).delete(session);
  }

  @Test
  void execute_Should_recordThePlaceholderAfterTheSessionWasDeleted() {
    Session session = new EasyRandom().nextObject(Session.class);
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));

    this.deleteAskerRoomsAndSessionsAction.execute(
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>()));

    // ORISO-Frontend#1159: captured while the row exists, recorded once it is gone.
    InOrder order = inOrder(this.sessionRepository, deletedAskerSessionService);
    order.verify(this.sessionRepository).delete(session);
    order
        .verify(deletedAskerSessionService)
        .recordDeletionAfterCommit(
            new de.caritas.cob.userservice.api.service.session.DeletedAskerSessionService
                .Placeholder(
                session.getConsultant().getId(),
                session.getId(),
                session.getAgencyId(),
                session.getTenantId()));
  }

  @Test
  void execute_Should_recordNoPlaceholder_When_theSessionCouldNotBeDeleted() {
    Session session = new EasyRandom().nextObject(Session.class);
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    doThrow(new RuntimeException()).when(this.sessionRepository).delete(any());

    this.deleteAskerRoomsAndSessionsAction.execute(
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>()));

    org.mockito.Mockito.verifyNoInteractions(deletedAskerSessionService);
  }

  @Test
  void execute_Should_stillDeleteTheSession_When_recordingThePlaceholderFails() {
    Session session = new EasyRandom().nextObject(Session.class);
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    doThrow(new RuntimeException("placeholder failed"))
        .when(deletedAskerSessionService)
        .recordDeletionAfterCommit(any());
    AskerDeletionWorkflowDTO workflowDTO =
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);

    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(0));
    verify(this.sessionRepository).delete(session);
  }

  @Test
  void execute_Should_returnExpectedWorkflowErrors_When_noUserSessionDeletedStepIsSuccessful()
      throws Exception {
    Session session = new EasyRandom().nextObject(Session.class);
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    doThrow(new RuntimeException()).when(this.sessionDataRepository).deleteAll(any());
    doThrow(new RuntimeException())
        .when(this.caseHandoverRequestRepository)
        .deleteAllBySessionId(any());
    doThrow(new RuntimeException()).when(this.sessionTopicRepository).deleteAllBySessionId(any());
    doThrow(new RuntimeException()).when(this.sessionRepository).delete(any());
    AskerDeletionWorkflowDTO workflowDTO =
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(4));
    assertThat(logCaptor.count(Level.ERROR)).isEqualTo(4);
  }

  @Test
  void execute_Should_returnExpectedAmountOfWorkflowErrors_When_manySessionDeletionsFailed()
      throws Exception {
    List<Session> sessions =
        new EasyRandom().objects(Session.class, 3).collect(Collectors.toList());
    when(this.sessionRepository.findByUser(any())).thenReturn(sessions);
    doThrow(new RuntimeException()).when(this.sessionDataRepository).deleteAll(any());
    doThrow(new RuntimeException())
        .when(this.caseHandoverRequestRepository)
        .deleteAllBySessionId(any());
    doThrow(new RuntimeException()).when(this.sessionTopicRepository).deleteAllBySessionId(any());
    doThrow(new RuntimeException()).when(this.sessionRepository).delete(any());
    AskerDeletionWorkflowDTO workflowDTO =
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(12));
    assertThat(logCaptor.count(Level.ERROR)).isEqualTo(12);
  }

  /**
   * #1117: account deletion keeps a session whose supervision side room is not purged yet; the
   * account row then stays as well and the next deletion run retries.
   */
  @Test
  void execute_Should_keepSession_When_supervisionRoomIsNotPurgedYet() {
    Session session = new EasyRandom().nextObject(Session.class);
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    when(this.supervisionRoomPurge.purgeForSession(eq(session), any())).thenReturn(false);
    AskerDeletionWorkflowDTO workflowDTO =
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);

    verify(this.sessionRepository, never()).delete(any());
    verify(this.lifecycleEventPublisher, never()).sessionDeleted(any());
  }

  @Test
  void execute_Should_returnExpectedWorkflowError_When_sessionDataDeletionFails() {
    Session session = new EasyRandom().nextObject(Session.class);
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    doThrow(new RuntimeException()).when(this.sessionDataRepository).deleteAll(any());
    AskerDeletionWorkflowDTO workflowDTO =
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(1));
    assertThat(logCaptor.contains(Level.ERROR, "UserService delete workflow error")).isTrue();
    assertThat(workflowErrors.get(0).getDeletionSourceType(), is(ASKER));
    assertThat(workflowErrors.get(0).getDeletionTargetType(), is(DATABASE));
    assertThat(workflowErrors.get(0).getIdentifier(), is(session.getId().toString()));
    assertThat(workflowErrors.get(0).getReason(), is("Unable to delete session data from session"));
    assertThat(workflowErrors.get(0).getTimestamp(), notNullValue());
  }

  @Test
  void execute_Should_returnExpectedWorkflowError_When_caseHandoverRequestDeletionFails() {
    Session session = new EasyRandom().nextObject(Session.class);
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    doThrow(new RuntimeException())
        .when(this.caseHandoverRequestRepository)
        .deleteAllBySessionId(any());
    AskerDeletionWorkflowDTO workflowDTO =
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(1));
    assertThat(logCaptor.contains(Level.ERROR, "UserService delete workflow error")).isTrue();
    assertThat(workflowErrors.get(0).getDeletionSourceType(), is(ASKER));
    assertThat(workflowErrors.get(0).getDeletionTargetType(), is(DATABASE));
    assertThat(workflowErrors.get(0).getIdentifier(), is(session.getId().toString()));
    assertThat(
        workflowErrors.get(0).getReason(),
        is("Unable to delete case handover requests for session"));
    assertThat(workflowErrors.get(0).getTimestamp(), notNullValue());
  }

  @Test
  void execute_Should_returnExpectedWorkflowError_When_sessionTopicDeletionFails() {
    Session session = new EasyRandom().nextObject(Session.class);
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    doThrow(new RuntimeException()).when(this.sessionTopicRepository).deleteAllBySessionId(any());
    AskerDeletionWorkflowDTO workflowDTO =
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(1));
    assertThat(logCaptor.contains(Level.ERROR, "UserService delete workflow error")).isTrue();
    assertThat(workflowErrors.get(0).getDeletionSourceType(), is(ASKER));
    assertThat(workflowErrors.get(0).getDeletionTargetType(), is(DATABASE));
    assertThat(workflowErrors.get(0).getIdentifier(), is(session.getId().toString()));
    assertThat(workflowErrors.get(0).getReason(), is("Unable to delete topics for session"));
    assertThat(workflowErrors.get(0).getTimestamp(), notNullValue());
  }

  @Test
  void execute_Should_returnExpectedWorkflowError_When_sessionDeletionFails() {
    Session session = new EasyRandom().nextObject(Session.class);
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    doThrow(new RuntimeException()).when(this.sessionRepository).delete(any());
    AskerDeletionWorkflowDTO workflowDTO =
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(1));
    assertThat(logCaptor.contains(Level.ERROR, "UserService delete workflow error")).isTrue();
    assertThat(workflowErrors.get(0).getDeletionSourceType(), is(ASKER));
    assertThat(workflowErrors.get(0).getDeletionTargetType(), is(DATABASE));
    assertThat(workflowErrors.get(0).getIdentifier(), is(session.getId().toString()));
    assertThat(workflowErrors.get(0).getReason(), is("Unable to delete session"));
    assertThat(workflowErrors.get(0).getTimestamp(), notNullValue());
  }

  /** #1118: the team discussion of the session must go with it, room and rows alike. */
  @Test
  void execute_Should_purgeTeamDiscussionBeforeDeletingSession_When_sessionHasTeamDiscussion() {
    Session session = new EasyRandom().nextObject(Session.class);
    TeamDiscussion discussion =
        TeamDiscussion.builder()
            .id(7L)
            .sessionId(session.getId())
            .matrixRoomId("!discussion:matrix.example.com")
            .build();
    when(this.teamDiscussionRepository.findBySessionId(session.getId()))
        .thenReturn(Optional.of(discussion));
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    AskerDeletionWorkflowDTO workflowDTO =
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);

    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(0));
    InOrder order = inOrder(this.teamDiscussionPurgeService, this.sessionRepository);
    order
        .verify(this.teamDiscussionPurgeService)
        .purge(discussion, workflowDTO.getDeletionWorkflowErrors());
    order.verify(this.sessionRepository).delete(session);
  }

  @Test
  void execute_Should_notTouchPurgeService_When_sessionHasNoTeamDiscussion() {
    Session session = new EasyRandom().nextObject(Session.class);
    when(this.teamDiscussionRepository.findBySessionId(session.getId()))
        .thenReturn(Optional.empty());
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    AskerDeletionWorkflowDTO workflowDTO =
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);

    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(0));
    verify(this.teamDiscussionPurgeService, never()).purge(any(), any());
    verify(this.sessionRepository).delete(session);
  }

  @Test
  void execute_Should_returnExpectedWorkflowError_When_teamDiscussionLookupFails() {
    Session session = new EasyRandom().nextObject(Session.class);
    doThrow(new RuntimeException()).when(this.teamDiscussionRepository).findBySessionId(any());
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    AskerDeletionWorkflowDTO workflowDTO =
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);
    List<DeletionWorkflowError> workflowErrors = workflowDTO.getDeletionWorkflowErrors();

    assertThat(workflowErrors, hasSize(1));
    assertThat(logCaptor.contains(Level.ERROR, "UserService delete workflow error")).isTrue();
    assertThat(workflowErrors.get(0).getDeletionSourceType(), is(ASKER));
    assertThat(workflowErrors.get(0).getDeletionTargetType(), is(DATABASE));
    assertThat(workflowErrors.get(0).getIdentifier(), is(session.getId().toString()));
    assertThat(
        workflowErrors.get(0).getReason(), is("Unable to delete team discussion for session"));
    assertThat(workflowErrors.get(0).getTimestamp(), notNullValue());
    verify(this.sessionRepository).delete(session);
    verify(this.deletedAskerSessionService)
        .recordDeletionAfterCommit(
            de.caritas.cob.userservice.api.service.session.DeletedAskerSessionService.Placeholder
                .of(session)
                .orElseThrow());
  }

  @Test
  void execute_Should_publishSessionDeletedForEveryDeletedSession() {
    var random = new EasyRandom();
    Session first = random.nextObject(Session.class);
    Session second = random.nextObject(Session.class);
    second.setId(first.getId() + 1);
    when(this.sessionRepository.findByUser(any())).thenReturn(List.of(first, second));
    // lenient: a strict stub would reject the call for the first session as a stubbing problem.
    lenient().doThrow(new RuntimeException()).when(this.sessionRepository).delete(second);

    this.deleteAskerRoomsAndSessionsAction.execute(
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>()));

    // ADR-034: the deleted session is announced after its row is gone, the kept one is not.
    InOrder order = inOrder(this.sessionRepository, this.lifecycleEventPublisher);
    order.verify(this.sessionRepository).delete(first);
    order
        .verify(this.lifecycleEventPublisher)
        .sessionDeleted(
            new DeletedSession(
                first.getTenantId(),
                first.getId(),
                first.getUser().getUserId(),
                first.getAgencyId()));
    verify(this.lifecycleEventPublisher, times(1)).sessionDeleted(any());
  }

  @Test
  void execute_Should_deleteTheCallObservationsOfTheSession_BeforeTheSession() {
    Session session = new EasyRandom().nextObject(Session.class);
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    AskerDeletionWorkflowDTO workflowDTO = new AskerDeletionWorkflowDTO(new User(), emptyList());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);

    var order = org.mockito.Mockito.inOrder(callIdentityErasure, sessionRepository);
    order.verify(callIdentityErasure).eraseSessionCalls(List.of(session.getId()));
    order.verify(sessionRepository).delete(session);
  }

  @Test
  void execute_Should_reportAFailedCallObservationDeletion() {
    Session session = new EasyRandom().nextObject(Session.class);
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    org.mockito.Mockito.doThrow(new IllegalStateException("db"))
        .when(callIdentityErasure)
        .eraseSessionCalls(any());
    AskerDeletionWorkflowDTO workflowDTO =
        new AskerDeletionWorkflowDTO(new User(), new java.util.ArrayList<>());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);

    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
    assertThat(
        workflowDTO.getDeletionWorkflowErrors().get(0).getReason(),
        is("Unable to delete call observations for session"));
  }

  @Test
  void execute_Should_keepTheSessionAndTheAccountForARetry_When_theCallObservationDeletionFails() {
    // Observations name the session without a foreign key: once the session row is gone, no
    // later run finds them by it. The session stays, and the account with it (user content).
    Session session = new EasyRandom().nextObject(Session.class);
    when(this.sessionRepository.findByUser(any())).thenReturn(singletonList(session));
    org.mockito.Mockito.doThrow(new IllegalStateException("db"))
        .when(callIdentityErasure)
        .eraseSessionCalls(any());
    AskerDeletionWorkflowDTO workflowDTO =
        new AskerDeletionWorkflowDTO(new User(), new java.util.ArrayList<>());

    this.deleteAskerRoomsAndSessionsAction.execute(workflowDTO);

    verify(this.sessionRepository, never()).delete(any(Session.class));
    verify(this.lifecycleEventPublisher, never()).sessionDeleted(any());
    assertThat(
        workflowDTO.getDeletionWorkflowErrors().get(0).getDeletionTargetType(),
        is(de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.USER_CONTENT));
  }

  @Test
  void execute_Should_stopBeforeTheNextSession_When_anotherRunTookOver() {
    var sessions = new EasyRandom().objects(Session.class, 2).toList();
    when(this.sessionRepository.findByUser(any())).thenReturn(sessions);
    var held = List.of(true, false).iterator();

    this.deleteAskerRoomsAndSessionsAction.execute(
        new AskerDeletionWorkflowDTO(new User(), new ArrayList<>(), held::next));

    verify(this.sessionRepository).delete(sessions.get(0));
    verify(this.sessionRepository, org.mockito.Mockito.never()).delete(sessions.get(1));
  }
}
