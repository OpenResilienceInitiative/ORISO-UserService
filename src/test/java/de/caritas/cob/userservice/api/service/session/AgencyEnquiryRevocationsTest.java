package de.caritas.cob.userservice.api.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.AgencyEnquiryRevocationTask;
import de.caritas.cob.userservice.api.model.AgencyEnquiryRoomDecision;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.AgencyEnquiryRevocationTaskRepository;
import de.caritas.cob.userservice.api.port.out.AgencyEnquiryRevocationTaskRepository.PendingRoomBinding;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository.PublicationRevocationCandidate;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionRoomGateway;
import de.caritas.cob.userservice.api.service.agency.AgencyMatrixCredentialClient;
import de.caritas.cob.userservice.api.service.agency.dto.AgencyMatrixCredentialsDTO;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

@ExtendWith(MockitoExtension.class)
class AgencyEnquiryRevocationsTest {

  private static final String CONSULTANT_ID = "c-1";
  private static final String MEMBER_ID = "@consultant:example.org";
  private static final String ROOM = "!enquiry:example.org";
  private static final String OPERATOR_ID = "@agency:example.org";
  private static final String OPERATOR_TOKEN = "agency-token";
  private static final long AGENCY_ID = 10L;
  private static final long TASK_ID = 17L;
  private static final long SESSION_ID = 20L;
  private static final long RELATION_ID = 30L;
  private static final Instant NOW = Instant.parse("2026-11-18T12:00:00Z");
  private static final long SEEN_GENERATION = 3L;

  @Mock private AgencyEnquiryRevocationTaskRepository tasks;
  @Mock private ConsultantAgencyRepository assignments;
  @Mock private ConsultantRepository consultants;
  @Mock private SessionRepository sessions;
  @Mock private AgencyEnquiryRoomRetirements retiredRooms;
  @Mock private AgencyEnquiryRoomDecisions roomDecisions;
  @Mock private SessionOwnershipService ownership;
  @Mock private AgencyMatrixCredentialClient agencyCredentials;
  @Mock private SessionRoomGateway rooms;
  @Mock private PlatformTransactionManager transactionManager;
  @Mock private Clock clock;
  @Captor private ArgumentCaptor<Iterable<AgencyEnquiryRevocationTask>> staged;
  private AgencyEnquiryRevocations revocations;

  @BeforeEach
  void setUp() {
    revocations =
        new AgencyEnquiryRevocations(
            tasks,
            assignments,
            consultants,
            sessions,
            retiredRooms,
            roomDecisions,
            ownership,
            agencyCredentials,
            rooms,
            transactionManager,
            clock);
    when(clock.getZone()).thenReturn(ZoneOffset.UTC);
    when(clock.instant()).thenReturn(NOW);
  }

  /**
   * FE#2710: the direct-room fan-out has no publication transaction. A counsellor removed from the
   * agency while the fan-out joined them gets a revocation task once their roster row is locked, so
   * the race cannot leave them in the room.
   */
  @Test
  void stagesTheDirectRoomContactsRemovedDuringTheFanOutUnderTheirRosterLocks() {
    var session = new Session();
    session.setId(SESSION_ID);
    session.setAgencyId(AGENCY_ID);
    session.setMatrixRoomId(ROOM);
    var removed =
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository
                .PublicationRevocationCandidate.class);
    when(removed.getConsultantId()).thenReturn(CONSULTANT_ID);
    when(removed.getRelationId()).thenReturn(RELATION_ID);
    when(assignments.findPublicationRevocationCandidates(
            AGENCY_ID, java.util.Set.of(CONSULTANT_ID, "c-0"), SESSION_ID, ROOM))
        .thenReturn(List.of(removed));

    revocations.stageAfterDirectRoomFanOut(
        session,
        List.of(
            new AgencySilentMembershipService.InitialRoomContact(CONSULTANT_ID, MEMBER_ID),
            new AgencySilentMembershipService.InitialRoomContact("c-0", "@other:example.org")));

    var order = inOrder(consultants, assignments, tasks);
    order.verify(consultants).lockConsultant("c-0");
    order.verify(consultants).lockConsultant(CONSULTANT_ID);
    order.verify(assignments).findPublicationRevocationCandidates(any(), any(), any(), any());
    order.verify(tasks).saveAll(staged.capture());
    assertThat(staged.getValue())
        .singleElement()
        .satisfies(
            task -> {
              assertThat(task.getMemberId()).isEqualTo(MEMBER_ID);
              assertThat(task.getRoomId()).isEqualTo(ROOM);
              assertThat(task.getSessionId()).isEqualTo(SESSION_ID);
            });
    verifyNoInteractions(rooms);
  }

  @Test
  void stagesOneTaskPerOpenAgencyWideRoomWithoutCallingMatrix() {
    var consultant = new Consultant();
    consultant.setId(CONSULTANT_ID);
    consultant.setMatrixUserId(MEMBER_ID);
    var relation =
        ConsultantAgency.builder()
            .id(RELATION_ID)
            .consultant(consultant)
            .agencyId(AGENCY_ID)
            .build();
    var first = roomBinding(SESSION_ID, ROOM);
    var other = roomBinding(22L, "!other:example.org");
    var recorded = roomBinding(23L, "!original:example.org");
    var replacement = roomBinding(23L, "!replacement:example.org");
    var pending = org.mockito.Mockito.mock(PendingRoomBinding.class);
    when(pending.getSessionId()).thenReturn(23L);
    when(pending.getRoomId()).thenReturn("!original:example.org");
    when(tasks.pendingRoomBindings(RELATION_ID)).thenReturn(List.of(pending));
    when(sessions.lockOpenEnquiryBindings(AGENCY_ID, AgencyOpenEnquiryMembership.OPEN_STATUSES))
        .thenReturn(List.of(first, other, recorded, replacement));

    revocations.stage(relation);

    verify(tasks).saveAll(staged.capture());
    assertThat(staged.getValue())
        .extracting(AgencyEnquiryRevocationTask::getRoomId)
        .containsExactly(ROOM, other.getRoomId(), replacement.getRoomId());
    assertThat(staged.getValue())
        .extracting(AgencyEnquiryRevocationTask::getMemberId)
        .containsOnly(MEMBER_ID);
    verifyNoInteractions(rooms, agencyCredentials);
  }

  @Test
  @org.junit.jupiter.api.DisplayName(
      "FE#2710: a leaver is also staged out of the direct case rooms of colleagues")
  void stagesTheDirectCaseRoomsTheLeaverSitsInSilently() {
    var consultant = new Consultant();
    consultant.setId(CONSULTANT_ID);
    consultant.setMatrixUserId(MEMBER_ID);
    var relation =
        ConsultantAgency.builder()
            .id(RELATION_ID)
            .consultant(consultant)
            .agencyId(AGENCY_ID)
            .build();
    var open = roomBinding(SESSION_ID, ROOM);
    var direct = roomBinding(31L, "!direct:example.org");
    var duplicate = roomBinding(SESSION_ID, ROOM);
    when(sessions.lockOpenEnquiryBindings(AGENCY_ID, AgencyOpenEnquiryMembership.OPEN_STATUSES))
        .thenReturn(List.of(open));
    when(sessions.findDirectCaseRoomBindings(
            AGENCY_ID, CONSULTANT_ID, AgencyOpenEnquiryMembership.DIRECT_CASE_STATUSES))
        .thenReturn(List.of(direct, duplicate));

    revocations.stage(relation);

    verify(tasks).saveAll(staged.capture());
    assertThat(staged.getValue())
        .extracting(AgencyEnquiryRevocationTask::getRoomId)
        .containsExactly(ROOM, "!direct:example.org");
    assertThat(staged.getValue())
        .extracting(AgencyEnquiryRevocationTask::getRoomDecisionId)
        .containsOnlyNulls();
    verifyNoInteractions(rooms, agencyCredentials);
  }

  @Test
  @org.junit.jupiter.api.DisplayName(
      "FE#2710: a leaver leaves an owned direct room with their own token")
  void aStagedDirectCaseRoomIsLeftByTheDepartedMember() {
    var task = queuedTask();
    ready(task);
    var direct = enquiry(SESSION_ID, SessionStatus.IN_PROGRESS);
    direct.setIsConsultantDirectlySet(true);
    var owner = new Consultant();
    owner.setId("direct-owner");
    direct.setConsultant(owner);
    when(sessions.findByIdForUpdate(SESSION_ID)).thenReturn(Optional.of(direct));
    when(rooms.loginAsUser(MEMBER_ID)).thenReturn("member-token");
    when(rooms.isConfirmedOutOfRoom(ROOM, MEMBER_ID)).thenReturn(false, true);

    revocations.retryDue();

    verify(rooms, never()).removeUserFromRoom(any(), any(), any());
    verify(rooms).leaveRoom(ROOM, "member-token");
    verify(tasks).delete(task);
  }

  @Test
  void stagesASeparateWaitingDecisionForAnotherRoomOfTheSameEnquiry() {
    var consultant = new Consultant();
    consultant.setId(CONSULTANT_ID);
    consultant.setMatrixUserId(MEMBER_ID);
    var relation =
        ConsultantAgency.builder()
            .id(RELATION_ID)
            .tenantId(11L)
            .consultant(consultant)
            .agencyId(AGENCY_ID)
            .build();
    String decisionRoom = "!prepared:example.org";
    var decision = org.mockito.Mockito.mock(AgencyEnquiryRoomDecision.class);
    when(decision.getId()).thenReturn(70L);
    when(decision.getSessionId()).thenReturn(SESSION_ID);
    when(decision.getRoomId()).thenReturn(decisionRoom);
    when(decision.getOutcome()).thenReturn(AgencyEnquiryRoomDecision.Outcome.PENDING);
    when(roomDecisions.nextEvent()).thenReturn(90L);
    when(roomDecisions.affectedBy(relation, 90L)).thenReturn(List.of(decision));
    var currentBinding = roomBinding(SESSION_ID, ROOM);
    when(sessions.lockOpenEnquiryBindings(AGENCY_ID, AgencyOpenEnquiryMembership.OPEN_STATUSES))
        .thenReturn(List.of(currentBinding));

    revocations.stage(relation);

    var boundary = inOrder(roomDecisions, sessions);
    boundary.verify(roomDecisions).nextEvent();
    boundary
        .verify(sessions)
        .lockOpenEnquiryBindings(AGENCY_ID, AgencyOpenEnquiryMembership.OPEN_STATUSES);
    verify(tasks).saveAll(staged.capture());
    assertThat(staged.getValue())
        .satisfiesExactly(
            task -> {
              assertThat(task.getRoomId()).isEqualTo(ROOM);
              assertThat(task.getRoomDecisionId()).isNull();
            },
            task -> {
              assertThat(task.getRoomId()).isEqualTo(decisionRoom);
              assertThat(task.getRoomDecisionId()).isEqualTo(70L);
              assertThat(task.getRetryAt())
                  .isEqualTo(AgencyEnquiryRevocationTask.WAITING_FOR_ROOM_DECISION);
            });
  }

  private SessionRepository.OpenEnquiryRoomBinding roomBinding(Long sessionId, String roomId) {
    var binding = org.mockito.Mockito.mock(SessionRepository.OpenEnquiryRoomBinding.class);
    when(binding.getSessionId()).thenReturn(sessionId);
    when(binding.getRoomId()).thenReturn(roomId);
    return binding;
  }

  @Test
  void unconfirmedRemovalStaysDueAndTheNextSweepCanCompleteIt() {
    var task = queuedTask();
    ready(task);
    when(sessions.findByIdForUpdate(SESSION_ID))
        .thenReturn(Optional.of(enquiry(SESSION_ID, SessionStatus.NEW)));
    when(rooms.removeUserFromRoom(ROOM, MEMBER_ID, OPERATOR_TOKEN)).thenReturn(false, true);

    revocations.retryDue();

    assertThat(task.getRetryAt()).isEqualTo(now().plus(AgencyEnquiryRevocations.RETRY_DELAY));
    verify(tasks, never()).delete(task);

    var later = NOW.plus(AgencyEnquiryRevocations.RETRY_DELAY);
    when(clock.instant()).thenReturn(later);
    when(tasks.dueIds(now(), PageRequest.of(0, AgencyEnquiryRevocations.BATCH_SIZE)))
        .thenReturn(List.of(TASK_ID));

    revocations.retryDue();

    var order = inOrder(consultants, sessions, rooms, tasks);
    order.verify(consultants).lockConsultant(CONSULTANT_ID);
    order.verify(sessions).findByIdForUpdate(SESSION_ID);
    order.verify(rooms).removeUserFromRoom(ROOM, MEMBER_ID, OPERATOR_TOKEN);
    order.verify(tasks).delete(task);
  }

  @Test
  void anAlreadyReassignedCounsellorIsNotKickedByAnOldTask() {
    var task = queuedTask();
    ready(task);
    when(assignments.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(CONSULTANT_ID, AGENCY_ID))
        .thenReturn(true);

    revocations.retryDue();

    verify(tasks).delete(task);
    verify(rooms, never()).removeUserFromRoom(any(), any(), any());
  }

  @Test
  void acceptedEnquiryKeepsRevocationWhenAgencyOperatorHasLeft() {
    var task = queuedTask();
    ready(task);
    var accepted = enquiry(SESSION_ID, SessionStatus.IN_PROGRESS);
    var owner = new Consultant();
    owner.setId("new-owner");
    accepted.setConsultant(owner);
    when(sessions.findByIdForUpdate(SESSION_ID)).thenReturn(Optional.of(accepted));
    when(rooms.loginAsUser(MEMBER_ID)).thenReturn("member-token");
    when(rooms.isConfirmedOutOfRoom(ROOM, MEMBER_ID)).thenReturn(false, true);

    revocations.retryDue();

    verify(rooms, never()).removeUserFromRoom(any(), any(), any());
    verify(rooms).leaveRoom(ROOM, "member-token");
    verify(tasks).delete(task);
  }

  @Test
  void oldTaskNeverRemovesTheNewOwnerOfTheSameCase() {
    var task = queuedTask();
    ready(task);
    var accepted = enquiry(SESSION_ID, SessionStatus.IN_PROGRESS);
    var owner = new Consultant();
    owner.setId(CONSULTANT_ID);
    accepted.setConsultant(owner);
    when(sessions.findByIdForUpdate(SESSION_ID)).thenReturn(Optional.of(accepted));

    revocations.retryDue();

    verify(rooms, never()).removeUserFromRoom(any(), any(), any());
    verify(rooms, never()).leaveRoom(any(), any());
    verify(tasks).delete(task);
  }

  /**
   * #1850 review: two departed records share one Matrix account and both got a task. The second
   * record is re-granted before the first task runs. That task must not remove the shared account,
   * and it decides under the locks of every record holding it, so a re-grant cannot slip past.
   */
  @Test
  void aTaskNeverRemovesASharedMatrixAccountAnotherRecordRegainedInTheAgency() {
    var task = queuedTask();
    ready(task);
    // The second departed record's task, staged by the same sweep for the same shared account.
    var regranted =
        AgencyEnquiryRevocationTask.builder()
            .consultantId("c-2")
            .agencyId(AGENCY_ID)
            .sessionId(SESSION_ID)
            .roomId(ROOM)
            .memberId(MEMBER_ID)
            .retryAt(now())
            .build();
    ReflectionTestUtils.setField(regranted, "id", TASK_ID + 1);
    when(tasks.dueIds(now(), PageRequest.of(0, AgencyEnquiryRevocations.BATCH_SIZE)))
        .thenReturn(List.of(TASK_ID + 1, TASK_ID));
    when(tasks.findById(TASK_ID + 1)).thenReturn(Optional.of(regranted));
    when(tasks.findByIdForUpdate(TASK_ID + 1)).thenReturn(Optional.of(regranted));
    when(consultants.findByMatrixUserId(MEMBER_ID))
        .thenReturn(List.of(consultant("c-2", MEMBER_ID), consultant(CONSULTANT_ID, MEMBER_ID)));
    // "c-2" was re-granted after staging; "c-1" stays departed.
    when(assignments.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull("c-2", AGENCY_ID))
        .thenReturn(true);
    org.mockito.Mockito.lenient()
        .when(
            assignments.existsByConsultantMatrixUserIdAndAgencyIdAndDeleteDateIsNull(
                MEMBER_ID, AGENCY_ID))
        .thenReturn(true);
    org.mockito.Mockito.lenient()
        .when(sessions.findByIdForUpdate(SESSION_ID))
        .thenReturn(Optional.of(enquiry(SESSION_ID, SessionStatus.NEW)));
    org.mockito.Mockito.lenient()
        .when(rooms.removeUserFromRoom(ROOM, MEMBER_ID, OPERATOR_TOKEN))
        .thenReturn(true);

    revocations.retryDue();

    verify(rooms, never()).removeUserFromRoom(any(), any(), any());
    verify(rooms, never()).leaveRoom(any(), any());
    verify(tasks).delete(regranted);
    var order = inOrder(consultants, assignments, tasks);
    order.verify(consultants).lockConsultant(CONSULTANT_ID);
    order.verify(consultants).lockConsultant("c-2");
    order
        .verify(assignments)
        .existsByConsultantMatrixUserIdAndAgencyIdAndDeleteDateIsNull(MEMBER_ID, AGENCY_ID);
    order.verify(tasks).delete(task);
  }

  /**
   * #1850 review: the owner check compares Matrix accounts, not only consultant ids. A departed
   * record sharing the current owner's Matrix account never removes the owner from the case room.
   */
  @Test
  void aTaskNeverRemovesTheCurrentOwnersMatrixAccountThroughAnotherRecord() {
    var task = queuedTask();
    ready(task);
    var accepted = enquiry(SESSION_ID, SessionStatus.IN_PROGRESS);
    accepted.setConsultant(consultant("c-owner", MEMBER_ID));
    when(sessions.findByIdForUpdate(SESSION_ID)).thenReturn(Optional.of(accepted));
    org.mockito.Mockito.lenient().when(rooms.loginAsUser(MEMBER_ID)).thenReturn("member-token");

    revocations.retryDue();

    verify(rooms, never()).removeUserFromRoom(any(), any(), any());
    verify(rooms, never()).leaveRoom(any(), any());
    verify(tasks).delete(task);
  }

  @Test
  void certificateOrOperatorServiceFailureStillMovesTheRetryPastOtherTasks() {
    var task = queuedTask();
    ready(task);
    when(sessions.findByIdForUpdate(SESSION_ID))
        .thenReturn(Optional.of(enquiry(SESSION_ID, SessionStatus.NEW)));
    when(rooms.loginAsUser(OPERATOR_ID)).thenThrow(new IllegalStateException());

    revocations.retryDue();

    assertThat(task.getRetryAt()).isEqualTo(now().plus(AgencyEnquiryRevocations.RETRY_DELAY));
    verify(tasks, never()).delete(task);
    verify(rooms, never()).removeUserFromRoom(any(), any(), any());
  }

  @Test
  void exceptionDuringRemovalMovesTheRetryPastOtherTasks() {
    var task = queuedTask();
    ready(task);
    when(sessions.findByIdForUpdate(SESSION_ID))
        .thenReturn(Optional.of(enquiry(SESSION_ID, SessionStatus.NEW)));
    when(rooms.removeUserFromRoom(ROOM, MEMBER_ID, OPERATOR_TOKEN))
        .thenThrow(new IllegalStateException());

    revocations.retryDue();

    assertThat(task.getRetryAt()).isEqualTo(now().plus(AgencyEnquiryRevocations.RETRY_DELAY));
    verify(tasks, never()).delete(task);
  }

  @Test
  void aRetiredEnquiryRoomStillLosesTheDepartedMember() {
    var task = queuedTask();
    ready(task);
    var accepted = enquiry(SESSION_ID, SessionStatus.IN_PROGRESS);
    accepted.setMatrixRoomId("!replacement:example.org");
    when(sessions.findByIdForUpdate(SESSION_ID)).thenReturn(Optional.of(accepted));
    when(retiredRooms.provesRetirement(task, accepted)).thenReturn(true);
    when(rooms.loginAsUser(MEMBER_ID)).thenReturn("member-token");
    when(rooms.isConfirmedOutOfRoom(ROOM, MEMBER_ID)).thenReturn(false, true);

    revocations.retryDue();

    verify(rooms).leaveRoom(ROOM, "member-token");
    verify(rooms, never()).leaveRoom(eq(accepted.getMatrixRoomId()), any());
    verify(rooms, never()).removeUserFromRoom(any(), any(), any());
    verify(tasks).delete(task);
  }

  @Test
  void aRetiredRoomWithUnconfirmedAbsenceStaysPending() {
    var task = queuedTask();
    ready(task);
    var accepted = enquiry(SESSION_ID, SessionStatus.IN_PROGRESS);
    accepted.setMatrixRoomId("!replacement:example.org");
    when(sessions.findByIdForUpdate(SESSION_ID)).thenReturn(Optional.of(accepted));
    when(retiredRooms.provesRetirement(task, accepted)).thenReturn(true);
    when(rooms.loginAsUser(MEMBER_ID)).thenReturn("member-token");

    revocations.retryDue();

    verify(rooms).leaveRoom(ROOM, "member-token");
    verify(tasks, never()).delete(task);
    assertThat(task.getRetryAt()).isEqualTo(now().plus(AgencyEnquiryRevocations.RETRY_DELAY));
  }

  @Test
  void oldTaskDoesNotRemoveTheCurrentOwnerAfterAReplacement() {
    var task = queuedTask();
    ready(task);
    var accepted = enquiry(SESSION_ID, SessionStatus.IN_PROGRESS);
    accepted.setMatrixRoomId("!replacement:example.org");
    var owner = new Consultant();
    owner.setId(CONSULTANT_ID);
    accepted.setConsultant(owner);
    when(sessions.findByIdForUpdate(SESSION_ID)).thenReturn(Optional.of(accepted));

    revocations.retryDue();

    verifyNoInteractions(retiredRooms);
    verify(rooms, never()).leaveRoom(any(), any());
    verify(tasks).delete(task);
  }

  @Test
  void anEnquiryMovedToAnotherRoomDoesNotUseAnOldTask() {
    var task = queuedTask();
    ready(task);
    var moved = enquiry(SESSION_ID, SessionStatus.NEW);
    moved.setMatrixRoomId("!replacement:example.org");
    when(sessions.findByIdForUpdate(SESSION_ID)).thenReturn(Optional.of(moved));

    revocations.retryDue();

    verify(tasks, never()).delete(task);
    verify(rooms).isConfirmedOutOfRoom(ROOM, MEMBER_ID);
    assertThat(task.getRetryAt()).isEqualTo(now().plus(AgencyEnquiryRevocations.RETRY_DELAY));
    verify(rooms, never()).removeUserFromRoom(any(), any(), any());
  }

  @Test
  void confirmedAbsenceCompletesAnUnacknowledgedKick() {
    var task = queuedTask();
    ready(task);
    when(sessions.findByIdForUpdate(SESSION_ID))
        .thenReturn(Optional.of(enquiry(SESSION_ID, SessionStatus.INITIAL)));
    when(rooms.isConfirmedOutOfRoom(ROOM, MEMBER_ID)).thenReturn(true);

    revocations.retryDue();

    verify(tasks).delete(task);
  }

  /** #1850: the check is saved with the room id, so it outlives a failing in-request check. */
  @Test
  void aDirectRoomFanOutIsDueForItsRosterCheckAfterTheRetryDelay() {
    var session = directRoom();

    revocations.markDirectRoomFanOutUnreconciled(session);

    assertThat(session.getDepartmentFanOutReconcileDueAt())
        .isEqualTo(now().plus(AgencyEnquiryRevocations.RETRY_DELAY));
    // #1850 review: the request's own fan-out is pending with the room id, and the write moves
    // the generation of the check.
    assertThat(session.getDepartmentFanOutRequestPendingUntil())
        .isEqualTo(now().plus(AgencyEnquiryRevocations.REQUEST_FAN_OUT_BOUND));
    assertThat(session.getDepartmentFanOutGeneration()).isEqualTo(SEEN_GENERATION + 1);
    // Far longer than the in-request fan-out: it starts no join after its budget, and each join is
    // a handful of Matrix calls that time out.
    assertThat(AgencyEnquiryRevocations.REQUEST_FAN_OUT_BOUND)
        .isGreaterThanOrEqualTo(
            AgencyPreAssignmentRoomService.DEPARTMENT_IN_REQUEST_BUDGET.multipliedBy(30));
  }

  /**
   * #1850 review (CodeRabbit): the sweep can read the room before the request has finished its
   * fan-out, so a counsellor the request joins later is not in that roster. While the request's
   * fan-out may still run, the sweep stages the departures it sees but leaves the check due.
   */
  @Test
  void theSweepStagesButNeverCompletesTheCheckWhileTheRequestFanOutMayStillRun() {
    var session = directRoom();
    session.setDepartmentFanOutRequestPendingUntil(now().plusMinutes(5));
    dueDirectRoom(session, Set.of(MEMBER_ID));
    when(consultants.findByMatrixUserIdIn(any()))
        .thenReturn(List.of(consultant(CONSULTANT_ID, MEMBER_ID)));
    departed(CONSULTANT_ID);

    revocations.retryDue();

    var order = inOrder(tasks, sessions);
    order.verify(tasks).saveAll(any());
    order
        .verify(sessions)
        .deferDirectRoomFanOutReconcile(
            SESSION_ID, now().plus(AgencyEnquiryRevocations.RETRY_DELAY));
    verify(sessions, never()).completeSweptDirectRoomFanOutCheck(any(), any(), any(), anyLong());
  }

  /** Once the request's fan-out is certainly over before the roster read, the sweep completes. */
  @Test
  void theSweepCompletesTheCheckWhenItReadTheRosterAfterTheRequestFanOut() {
    var session = directRoom();
    session.setDepartmentFanOutRequestPendingUntil(now());
    dueDirectRoom(session, Set.of("@stays:x"));
    when(consultants.findByMatrixUserIdIn(any()))
        .thenReturn(List.of(consultant("c-0", "@stays:x")));

    revocations.retryDue();

    verify(sessions)
        .completeSweptDirectRoomFanOutCheck(SESSION_ID, ROOM, AGENCY_ID, SEEN_GENERATION);
    verify(sessions, never()).deferDirectRoomFanOutReconcile(any(), any());
  }

  /**
   * #1850 review (CodeRabbit): the in-request check failed and so did the write that restores the
   * check. The room stays checkable without that write: the check saved with the room id is still
   * due, and the sweep does not complete it until the request's fan-out is certainly over, so a
   * counsellor joined late is in the roster it finally checks.
   */
  @Test
  void aFailedRestoreStillLeavesTheRoomCheckable() {
    var session = directRoom();
    session.setDepartmentFanOutReconcileDueAt(null);
    revocations.markDirectRoomFanOutUnreconciled(session);
    var marked = LocalDateTime.now(clock);
    when(transactionManager.getTransaction(any()))
        .thenThrow(new IllegalStateException("database unavailable"))
        .thenAnswer(ignored -> new SimpleTransactionStatus());
    revocations.restoreDirectRoomFanOutCheck(session);
    verify(sessions, never()).restoreDirectRoomFanOutReconcile(any(), any(), any());
    var seen = session.getDepartmentFanOutGeneration();

    // The sweep a minute later: the request may still be joining counsellors.
    when(clock.instant()).thenReturn(NOW.plus(AgencyEnquiryRevocations.RETRY_DELAY));
    when(sessions.findDirectRoomFanOutsDue(any(), any())).thenReturn(List.of(SESSION_ID));
    when(sessions.findById(SESSION_ID)).thenReturn(Optional.of(session));
    when(rooms.findActiveMembers(ROOM)).thenReturn(Optional.of(Set.of("@stays:x")));
    when(consultants.findByMatrixUserIdIn(any()))
        .thenReturn(List.of(consultant("c-0", "@stays:x")));
    revocations.retryDue();

    verify(sessions)
        .deferDirectRoomFanOutReconcile(
            SESSION_ID,
            marked
                .plus(AgencyEnquiryRevocations.RETRY_DELAY)
                .plus(AgencyEnquiryRevocations.RETRY_DELAY));
    verify(sessions, never()).completeSweptDirectRoomFanOutCheck(any(), any(), any(), anyLong());

    // Once the fan-out is certainly over, the next sweep's roster holds every join of the request.
    when(clock.instant()).thenReturn(NOW.plus(AgencyEnquiryRevocations.REQUEST_FAN_OUT_BOUND));
    revocations.retryDue();

    verify(sessions).completeSweptDirectRoomFanOutCheck(SESSION_ID, ROOM, AGENCY_ID, seen);
  }

  /**
   * #1850: a request that contacted no one ends its pending fan-out in a transaction of its own.
   */
  @Test
  void aRequestThatContactedNoOneEndsItsPendingFanOut() {
    var session = directRoom();
    session.setDepartmentFanOutRequestPendingUntil(now().plusMinutes(15));
    when(transactionManager.getTransaction(any()))
        .thenAnswer(ignored -> new SimpleTransactionStatus());

    revocations.endDirectRoomFanOutRequest(session);

    var order = inOrder(transactionManager, sessions);
    order.verify(transactionManager).getTransaction(any());
    order.verify(sessions).endDirectRoomFanOutRequest(SESSION_ID, ROOM);
    order.verify(transactionManager).commit(any());
    assertThat(session.getDepartmentFanOutRequestPendingUntil()).isNull();
  }

  /** Best effort: the pending window then simply runs out. */
  @Test
  void aFailingEndOfThePendingFanOutIsOnlyLogged() {
    var session = directRoom();
    session.setDepartmentFanOutRequestPendingUntil(now().plusMinutes(15));
    when(transactionManager.getTransaction(any()))
        .thenThrow(new IllegalStateException("database unavailable"));

    revocations.endDirectRoomFanOutRequest(session);

    verify(sessions, never()).endDirectRoomFanOutRequest(any(), any());
    assertThat(session.getDepartmentFanOutRequestPendingUntil()).isNotNull();
  }

  /**
   * #1850 review C: the sweep may have checked the room before the request finished its fan-out and
   * cleared the marker. A failed in-request check makes it due again in a transaction of its own,
   * so the sweep repeats it from the room's members.
   */
  @Test
  void aFailedInRequestCheckIsDueAgainEvenAfterTheSweepClearedIt() {
    var session = directRoom();
    when(transactionManager.getTransaction(any()))
        .thenAnswer(ignored -> new SimpleTransactionStatus());

    revocations.restoreDirectRoomFanOutCheck(session);

    var order = inOrder(transactionManager, sessions);
    order.verify(transactionManager).getTransaction(any());
    order
        .verify(sessions)
        .restoreDirectRoomFanOutReconcile(
            SESSION_ID, ROOM, now().plus(AgencyEnquiryRevocations.RETRY_DELAY));
    order.verify(transactionManager).commit(any());
    assertThat(session.getDepartmentFanOutReconcileDueAt())
        .isEqualTo(now().plus(AgencyEnquiryRevocations.RETRY_DELAY));
  }

  /** Best effort: a failing restore never reaches the request that provisions the room. */
  @Test
  void aFailingRestoreOfTheFanOutCheckIsOnlyLogged() {
    when(transactionManager.getTransaction(any()))
        .thenThrow(new IllegalStateException("database unavailable"));

    revocations.restoreDirectRoomFanOutCheck(directRoom());

    verify(sessions, never()).restoreDirectRoomFanOutReconcile(any(), any(), any());
  }

  @Test
  void aSuccessfulInRequestCheckMarksTheDirectRoomFanOutReconciled() {
    var session = directRoom();
    session.setDepartmentFanOutReconcileDueAt(now());

    revocations.stageAfterDirectRoomFanOut(
        session, List.of(new AgencySilentMembershipService.InitialRoomContact("c-0", "@c0:x")));

    var order = inOrder(consultants, assignments, sessions);
    order.verify(consultants).lockConsultant("c-0");
    order.verify(assignments).findPublicationRevocationCandidates(any(), any(), any(), any());
    order.verify(sessions).markDirectRoomFanOutReconciled(SESSION_ID, ROOM, AGENCY_ID);
  }

  /**
   * #1850: the in-request check failed, so no revocation task exists and the fan-out contacts are
   * gone. The sweep reads who is in the room now and stages every member who left the agency; the
   * same sweep then takes the departed counsellor out.
   */
  @Test
  void theSweepRemovesADepartedCounsellorAnUncheckedDirectRoomFanOutLeftInTheRoom() {
    var session = directRoom();
    var owner = new Consultant();
    owner.setId("direct-owner");
    session.setConsultant(owner);
    when(sessions.findDirectRoomFanOutsDue(
            now(), PageRequest.of(0, AgencyEnquiryRevocations.BATCH_SIZE)))
        .thenReturn(List.of(SESSION_ID));
    when(sessions.findById(SESSION_ID)).thenReturn(Optional.of(session));
    when(rooms.findActiveMembers(ROOM))
        .thenReturn(Optional.of(java.util.Set.of(MEMBER_ID, "@stays:x", "@asker:x")));
    when(consultants.findByMatrixUserIdIn(any()))
        .thenReturn(List.of(consultant(CONSULTANT_ID, MEMBER_ID), consultant("c-0", "@stays:x")));
    var removed =
        org.mockito.Mockito.mock(ConsultantAgencyRepository.PublicationRevocationCandidate.class);
    when(removed.getConsultantId()).thenReturn(CONSULTANT_ID);
    when(removed.getRelationId()).thenReturn(RELATION_ID);
    when(assignments.findPublicationRevocationCandidates(
            AGENCY_ID, java.util.Set.of(CONSULTANT_ID, "c-0"), SESSION_ID, ROOM))
        .thenReturn(List.of(removed));
    var stagedTask = new java.util.concurrent.atomic.AtomicReference<AgencyEnquiryRevocationTask>();
    when(tasks.saveAll(any()))
        .thenAnswer(
            invocation -> {
              Iterable<AgencyEnquiryRevocationTask> saved = invocation.getArgument(0);
              var task = saved.iterator().next();
              ReflectionTestUtils.setField(task, "id", TASK_ID);
              stagedTask.set(task);
              return saved;
            });
    when(tasks.dueIds(now(), PageRequest.of(0, AgencyEnquiryRevocations.BATCH_SIZE)))
        .thenAnswer(ignored -> stagedTask.get() == null ? List.of() : List.of(TASK_ID));
    when(tasks.findById(TASK_ID)).thenAnswer(ignored -> Optional.ofNullable(stagedTask.get()));
    when(tasks.findByIdForUpdate(TASK_ID))
        .thenAnswer(ignored -> Optional.ofNullable(stagedTask.get()));
    when(transactionManager.getTransaction(any()))
        .thenAnswer(ignored -> new SimpleTransactionStatus());
    when(sessions.findByIdForUpdate(SESSION_ID)).thenReturn(Optional.of(session));
    when(rooms.loginAsUser(MEMBER_ID)).thenReturn("member-token");
    when(rooms.isConfirmedOutOfRoom(ROOM, MEMBER_ID)).thenReturn(false, true);

    revocations.retryDue();

    var order = inOrder(rooms, consultants, assignments, tasks, sessions);
    order.verify(rooms).findActiveMembers(ROOM);
    order.verify(consultants).lockConsultant("c-0");
    order.verify(consultants).lockConsultant(CONSULTANT_ID);
    order.verify(assignments).findPublicationRevocationCandidates(any(), any(), any(), any());
    order.verify(tasks).saveAll(any());
    order
        .verify(sessions)
        .completeSweptDirectRoomFanOutCheck(SESSION_ID, ROOM, AGENCY_ID, SEEN_GENERATION);
    order.verify(rooms).leaveRoom(ROOM, "member-token");
    assertThat(stagedTask.get().getMemberId()).isEqualTo(MEMBER_ID);
    assertThat(stagedTask.get().getConsultantAgencyId()).isEqualTo(RELATION_ID);
    verify(tasks).delete(stagedTask.get());
  }

  @Test
  void aDirectRoomWhoseMembersCannotBeReadStaysUncheckedAndIsDueAgainLater() {
    when(sessions.findDirectRoomFanOutsDue(
            now(), PageRequest.of(0, AgencyEnquiryRevocations.BATCH_SIZE)))
        .thenReturn(List.of(SESSION_ID));
    var session = directRoom();
    when(sessions.findById(SESSION_ID)).thenReturn(Optional.of(session));
    when(rooms.findActiveMembers(ROOM)).thenReturn(Optional.empty());
    when(transactionManager.getTransaction(any()))
        .thenAnswer(ignored -> new SimpleTransactionStatus());

    revocations.retryDue();

    verify(sessions)
        .deferDirectRoomFanOutReconcile(
            SESSION_ID, now().plus(AgencyEnquiryRevocations.RETRY_DELAY));
    verify(sessions, never()).completeSweptDirectRoomFanOutCheck(any(), any(), any(), anyLong());
    verify(tasks, never()).saveAll(any());
  }

  @Test
  void aDirectRoomWithoutDepartedMembersIsMarkedReconciledWithoutATask() {
    when(sessions.findDirectRoomFanOutsDue(
            now(), PageRequest.of(0, AgencyEnquiryRevocations.BATCH_SIZE)))
        .thenReturn(List.of(SESSION_ID));
    var session = directRoom();
    when(sessions.findById(SESSION_ID)).thenReturn(Optional.of(session));
    when(rooms.findActiveMembers(ROOM)).thenReturn(Optional.of(java.util.Set.of("@stays:x")));
    when(consultants.findByMatrixUserIdIn(any()))
        .thenReturn(List.of(consultant("c-0", "@stays:x")));
    when(transactionManager.getTransaction(any()))
        .thenAnswer(ignored -> new SimpleTransactionStatus());

    revocations.retryDue();

    verify(sessions)
        .completeSweptDirectRoomFanOutCheck(SESSION_ID, ROOM, AGENCY_ID, SEEN_GENERATION);
    verify(tasks, never()).saveAll(any());
  }

  /**
   * #1850 review A: the members are read outside the transaction, so the case may change hands
   * meanwhile. The sweep reads the owner under the session row lock: a former owner who has left
   * the agency loses the room, even though the session read first still named them.
   */
  @Test
  void theSweepReadsTheOwnerUnderTheSessionLockAndRemovesADepartedFormerOwner() {
    var session = directRoom();
    session.setConsultant(consultant(CONSULTANT_ID, MEMBER_ID));
    dueDirectRoom(session, Set.of(MEMBER_ID));
    when(consultants.findByMatrixUserIdIn(any()))
        .thenReturn(List.of(consultant(CONSULTANT_ID, MEMBER_ID)));
    when(sessions.lockAndFindConsultantIdOf(SESSION_ID)).thenReturn(Optional.of("new-owner"));
    when(consultants.findById("new-owner"))
        .thenReturn(Optional.of(consultant("new-owner", "@new-owner:example.org")));
    departed(CONSULTANT_ID);

    revocations.retryDue();

    verify(tasks).saveAll(staged.capture());
    assertThat(staged.getValue())
        .singleElement()
        .satisfies(task -> assertThat(task.getMemberId()).isEqualTo(MEMBER_ID));
    var order = inOrder(consultants, sessions);
    order.verify(consultants).lockConsultant(CONSULTANT_ID);
    order.verify(sessions).lockAndFindConsultantIdOf(SESSION_ID);
    order
        .verify(sessions)
        .completeSweptDirectRoomFanOutCheck(SESSION_ID, ROOM, AGENCY_ID, SEEN_GENERATION);
  }

  /**
   * #1850 review A, the other way round: the case was handed to the departed record's Matrix
   * account after the session was read. The owner read under the lock keeps that account.
   */
  @Test
  void theSweepKeepsTheAccountOfAnOwnerOnlyTheLockedReadSees() {
    var session = directRoom();
    dueDirectRoom(session, Set.of(MEMBER_ID));
    when(consultants.findByMatrixUserIdIn(any()))
        .thenReturn(List.of(consultant(CONSULTANT_ID, MEMBER_ID)));
    when(sessions.lockAndFindConsultantIdOf(SESSION_ID)).thenReturn(Optional.of("new-owner"));
    when(consultants.findById("new-owner"))
        .thenReturn(Optional.of(consultant("new-owner", MEMBER_ID)));
    departed(CONSULTANT_ID);

    revocations.retryDue();

    verify(tasks, never()).saveAll(any());
    verify(sessions)
        .completeSweptDirectRoomFanOutCheck(SESSION_ID, ROOM, AGENCY_ID, SEEN_GENERATION);
  }

  /**
   * #1850 review B: a record that shares the Matrix account but never belonged to the agency is no
   * reason to keep it. Only a confirmed active relation to the agency protects a shared account.
   */
  @Test
  void theSweepRemovesASharedAccountWhoseOtherRecordNeverBelongedToTheAgency() {
    var session = directRoom();
    dueDirectRoom(session, Set.of(MEMBER_ID));
    when(consultants.findByMatrixUserIdIn(any()))
        .thenReturn(
            List.of(consultant(CONSULTANT_ID, MEMBER_ID), consultant("c-elsewhere", MEMBER_ID)));
    departed(CONSULTANT_ID);

    revocations.retryDue();

    verify(tasks).saveAll(staged.capture());
    assertThat(staged.getValue())
        .singleElement()
        .satisfies(
            task -> {
              assertThat(task.getMemberId()).isEqualTo(MEMBER_ID);
              assertThat(task.getConsultantId()).isEqualTo(CONSULTANT_ID);
            });
    verify(sessions)
        .completeSweptDirectRoomFanOutCheck(SESSION_ID, ROOM, AGENCY_ID, SEEN_GENERATION);
  }

  /**
   * consultant.matrix_user_id is not unique (FE#2209 round 10): a departed record that shares its
   * Matrix id with a record still in the agency must not remove that shared account from the room.
   */
  @Test
  void theSweepKeepsAMatrixAccountAnotherRecordStillHoldsInTheAgency() {
    var session = directRoom();
    dueDirectRoom(session, Set.of(MEMBER_ID));
    when(consultants.findByMatrixUserIdIn(any()))
        .thenReturn(
            List.of(consultant(CONSULTANT_ID, MEMBER_ID), consultant("c-stays", MEMBER_ID)));
    when(assignments.existsByConsultantMatrixUserIdAndAgencyIdAndDeleteDateIsNull(
            MEMBER_ID, AGENCY_ID))
        .thenReturn(true);
    departed(CONSULTANT_ID);

    revocations.retryDue();

    verify(tasks, never()).saveAll(any());
    verify(sessions)
        .completeSweptDirectRoomFanOutCheck(SESSION_ID, ROOM, AGENCY_ID, SEEN_GENERATION);
  }

  /** The case owner's Matrix account is never removed, whichever record it is reached through. */
  @Test
  void theSweepNeverRemovesTheOwnersMatrixAccountThroughAnotherRecord() {
    var session = directRoom();
    session.setConsultant(consultant("direct-owner", MEMBER_ID));
    dueDirectRoom(session, Set.of(MEMBER_ID));
    when(consultants.findByMatrixUserIdIn(any()))
        .thenReturn(List.of(consultant(CONSULTANT_ID, MEMBER_ID)));
    when(sessions.lockAndFindConsultantIdOf(SESSION_ID)).thenReturn(Optional.of("direct-owner"));
    when(consultants.findById("direct-owner"))
        .thenReturn(Optional.of(consultant("direct-owner", MEMBER_ID)));
    departed(CONSULTANT_ID);

    revocations.retryDue();

    verify(tasks, never()).saveAll(any());
    verify(sessions)
        .completeSweptDirectRoomFanOutCheck(SESSION_ID, ROOM, AGENCY_ID, SEEN_GENERATION);
  }

  /** Rooms checked in the request, and rooms without a fan-out, are never selected. */
  /**
   * #1850 review: a due room without an agency has no department to check. The sweep completes it
   * without reading Matrix, so it is not retried every minute.
   */
  @Test
  void theSweepCompletesTheCheckOfADueRoomWithoutAnAgency() {
    var session = directRoom();
    session.setAgencyId(null);
    when(sessions.findDirectRoomFanOutsDue(
            now(), PageRequest.of(0, AgencyEnquiryRevocations.BATCH_SIZE)))
        .thenReturn(List.of(SESSION_ID));
    when(sessions.findById(SESSION_ID)).thenReturn(Optional.of(session));
    when(transactionManager.getTransaction(any()))
        .thenAnswer(ignored -> new SimpleTransactionStatus());

    revocations.retryDue();

    verify(rooms, never()).findActiveMembers(any());
    verify(sessions).completeSweptDirectRoomFanOutCheck(SESSION_ID, ROOM, null, SEEN_GENERATION);
  }

  @Test
  void aSweepWithoutUncheckedDirectRoomsReadsNoRoom() {
    revocations.retryDue();

    verify(sessions)
        .findDirectRoomFanOutsDue(now(), PageRequest.of(0, AgencyEnquiryRevocations.BATCH_SIZE));
    verify(rooms, never()).findActiveMembers(any());
    verify(sessions, never()).completeSweptDirectRoomFanOutCheck(any(), any(), any(), anyLong());
  }

  /** A failing selection of due rooms never stops the revocation tasks of the same sweep. */
  @Test
  void aFailingFanOutSelectionStillRunsTheRevocationTasks() {
    var task = queuedTask();
    ready(task);
    when(sessions.findDirectRoomFanOutsDue(any(), any()))
        .thenThrow(new IllegalStateException("lock wait timeout"));
    when(sessions.findByIdForUpdate(SESSION_ID))
        .thenReturn(Optional.of(enquiry(SESSION_ID, SessionStatus.NEW)));
    when(rooms.removeUserFromRoom(ROOM, MEMBER_ID, OPERATOR_TOKEN)).thenReturn(true);

    revocations.retryDue();

    verify(tasks).delete(task);
  }

  private void dueDirectRoom(Session session, Set<String> members) {
    when(sessions.findDirectRoomFanOutsDue(
            now(), PageRequest.of(0, AgencyEnquiryRevocations.BATCH_SIZE)))
        .thenReturn(List.of(SESSION_ID));
    when(sessions.findById(SESSION_ID)).thenReturn(Optional.of(session));
    when(rooms.findActiveMembers(ROOM)).thenReturn(Optional.of(members));
    when(transactionManager.getTransaction(any()))
        .thenAnswer(ignored -> new SimpleTransactionStatus());
  }

  private void departed(String consultantId) {
    var departed = mock(PublicationRevocationCandidate.class);
    when(departed.getConsultantId()).thenReturn(consultantId);
    when(departed.getRelationId()).thenReturn(RELATION_ID);
    when(assignments.findPublicationRevocationCandidates(any(), any(), any(), any()))
        .thenReturn(List.of(departed));
  }

  private Session directRoom() {
    var session = enquiry(SESSION_ID, SessionStatus.IN_PROGRESS);
    session.setIsConsultantDirectlySet(true);
    session.setDepartmentFanOutReconcileDueAt(seenDueAt());
    session.setDepartmentFanOutGeneration(SEEN_GENERATION);
    return session;
  }

  /** The marker of a due room as the sweep reads it, before it reads the room's members. */
  private LocalDateTime seenDueAt() {
    return now().minusSeconds(30);
  }

  private static Consultant consultant(String id, String matrixUserId) {
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setMatrixUserId(matrixUserId);
    return consultant;
  }

  private void ready(AgencyEnquiryRevocationTask task) {
    when(tasks.dueIds(now(), PageRequest.of(0, AgencyEnquiryRevocations.BATCH_SIZE)))
        .thenReturn(List.of(TASK_ID));
    when(tasks.findById(TASK_ID)).thenReturn(Optional.of(task));
    when(tasks.findByIdForUpdate(TASK_ID)).thenReturn(Optional.of(task));
    var credentials = new AgencyMatrixCredentialsDTO();
    credentials.setMatrixUserId(OPERATOR_ID);
    when(agencyCredentials.fetchMatrixCredentials(AGENCY_ID)).thenReturn(Optional.of(credentials));
    when(rooms.loginAsUser(OPERATOR_ID)).thenReturn(OPERATOR_TOKEN);
    when(transactionManager.getTransaction(any()))
        .thenAnswer(ignored -> new SimpleTransactionStatus());
  }

  private LocalDateTime now() {
    return LocalDateTime.now(clock);
  }

  private AgencyEnquiryRevocationTask queuedTask() {
    var task =
        AgencyEnquiryRevocationTask.builder()
            .consultantId(CONSULTANT_ID)
            .agencyId(AGENCY_ID)
            .sessionId(SESSION_ID)
            .roomId(ROOM)
            .memberId(MEMBER_ID)
            .retryAt(now())
            .build();
    ReflectionTestUtils.setField(task, "id", TASK_ID);
    return task;
  }

  private Session enquiry(Long id, SessionStatus status) {
    var session = new Session();
    session.setId(id);
    session.setAgencyId(AGENCY_ID);
    session.setStatus(status);
    session.setMatrixRoomId(ROOM);
    return session;
  }
}
