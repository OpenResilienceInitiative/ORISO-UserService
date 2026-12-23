package de.caritas.cob.userservice.api.facade.assignsession;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.facade.EmailNotificationFacade;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionAssignmentChatGateway;
import de.caritas.cob.userservice.api.service.CaseHandoverService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AssignSessionFacadeTest {

  private static final String ROOM_ID = "!session:matrix.example";

  @InjectMocks AssignSessionFacade assignSessionFacade;
  @Mock SessionAssignmentChatGateway sessionAssignmentChatGateway;

  @Mock
  de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService teamSessionReadOnly;

  @Mock SessionService sessionService;
  @Mock de.caritas.cob.userservice.api.service.SessionOwnerLock ownerWrites;
  @Mock java.util.function.BooleanSupplier promotion;
  @Mock EmailNotificationFacade emailNotificationFacade;
  @Mock AuthenticatedUser authenticatedUser;
  @Mock SessionToConsultantVerifier sessionToConsultantVerifier;
  @Mock UnauthorizedMembersProvider unauthorizedMembersProvider;
  @Mock SessionSupervisorFacade sessionSupervisorFacade;
  @Mock CaseHandoverService caseHandoverService;
  @Mock Session session;
  @Mock User user;
  @Mock Consultant consultantToAssign;
  @Mock Consultant authenticatedConsultant;
  @Mock Consultant consultantToRemove;

  @BeforeEach
  void setUp() {
    when(sessionAssignmentChatGateway.prepareAssignment(session, consultantToAssign))
        .thenReturn(promotion);
    when(ownerWrites.runIfCurrent(session, promotion)).thenReturn(true);
    when(session.getId()).thenReturn(42L);
    when(session.getStatus()).thenReturn(SessionStatus.IN_PROGRESS);
    when(session.getMatrixRoomId()).thenReturn(ROOM_ID);
    when(session.getUser()).thenReturn(user);
    when(user.getUsername()).thenReturn("advice-seeker");
    when(consultantToAssign.getId()).thenReturn("new-consultant");
    when(authenticatedUser.getUserId()).thenReturn("assigning-consultant");
    when(sessionAssignmentChatGateway.findMemberIds(ROOM_ID))
        .thenReturn(List.of("@old:matrix.example", "@new:matrix.example"));
    when(unauthorizedMembersProvider.obtainConsultantsToRemove(
            ROOM_ID,
            session,
            consultantToAssign,
            List.of("@old:matrix.example", "@new:matrix.example"),
            authenticatedConsultant))
        .thenReturn(List.of(consultantToRemove));
  }

  @Test
  void assignSessionPreparesMatrixMembershipBeforePersistingTheAssignment() {
    assignSessionFacade.assignSession(session, consultantToAssign, authenticatedConsultant);

    var order = inOrder(sessionAssignmentChatGateway, sessionService, ownerWrites);
    order.verify(sessionAssignmentChatGateway).prepareAssignment(session, consultantToAssign);
    order
        .verify(sessionService)
        .updateConsultantAndStatusForSession(
            session, consultantToAssign, SessionStatus.IN_PROGRESS);
    order.verify(ownerWrites).runIfCurrent(session, promotion);
  }

  @Test
  void assignSessionRemovesUnauthorizedMatrixConsultants() {
    assignSessionFacade.assignSession(session, consultantToAssign, authenticatedConsultant);

    verify(sessionAssignmentChatGateway).findMemberIds(ROOM_ID);
    verify(sessionAssignmentChatGateway)
        .removeConsultants(session, consultantToAssign, List.of(consultantToRemove));
  }

  @Test
  void assignSessionSendsTheConsultantChangeEmail() {
    assignSessionFacade.assignSession(session, consultantToAssign, authenticatedConsultant);

    verify(emailNotificationFacade)
        .sendAssignEnquiryEmailNotification(
            session, consultantToAssign, "assigning-consultant", "advice-seeker", null);
  }

  @Test
  void assignSession_attachesTheNewConsultantsStandingSupervisor() {
    assignSessionFacade.assignSession(session, consultantToAssign, authenticatedConsultant);

    verify(sessionSupervisorFacade).attachStandingSupervisorIfAssigned(42L, consultantToAssign);
  }

  /**
   * FE#2494 *4: a reassignment keeps the case as it is. Only a case that is already read-only is
   * enforced again for the new owner; a team case accepted before this release is not marked.
   */
  @Test
  void assignSession_keepsTheCaseAsItIsOnAReassignment() {
    assignSessionFacade.assignSession(session, consultantToAssign, authenticatedConsultant);

    verify(teamSessionReadOnly).reenforceAfterCommitIfMarked(42L);
    verify(teamSessionReadOnly, org.mockito.Mockito.never())
        .enforceAfterCommit(org.mockito.ArgumentMatchers.any());
  }

  /** ORISO-Frontend#2934: a case in progress that moves from B to A tells the advice seeker. */
  @Test
  void assignSession_tellsTheAdviceSeekerWhenACaseInProgressChangesCounsellor() {
    Consultant previousOwner = org.mockito.Mockito.mock(Consultant.class);
    when(previousOwner.getId()).thenReturn("previous-consultant");
    when(session.getConsultant()).thenReturn(previousOwner);

    assignSessionFacade.assignSession(session, consultantToAssign, authenticatedConsultant);

    verify(caseHandoverService, org.mockito.Mockito.times(1))
        .notifyClientOfReassignment(session, consultantToAssign);
  }

  /** The first assignment of an enquiry is not an owner change. */
  @Test
  void assignSession_doesNotTellTheAdviceSeekerWhenANewEnquiryIsAssigned() {
    when(session.getStatus()).thenReturn(SessionStatus.NEW);

    assignSessionFacade.assignSession(session, consultantToAssign, authenticatedConsultant);

    verify(caseHandoverService, org.mockito.Mockito.never())
        .notifyClientOfReassignment(any(), any());
  }

  @Test
  void assignSession_doesNotTellTheAdviceSeekerWhenTheOwnerStaysTheSame() {
    when(session.getConsultant()).thenReturn(consultantToAssign);

    assignSessionFacade.assignSession(session, consultantToAssign, authenticatedConsultant);

    verify(caseHandoverService, org.mockito.Mockito.never())
        .notifyClientOfReassignment(any(), any());
  }

  /** FE#2494 *4: accepting an enquiry through this path makes the team colleagues readers. */
  @Test
  void assignSession_makesTheTeamColleaguesReadersWhenItAcceptsAnEnquiry() {
    when(session.getStatus()).thenReturn(SessionStatus.NEW);

    assignSessionFacade.assignSession(session, consultantToAssign, authenticatedConsultant);

    verify(teamSessionReadOnly).enforceAfterCommit(42L);
    verify(teamSessionReadOnly, org.mockito.Mockito.never())
        .reenforceAfterCommitIfMarked(org.mockito.ArgumentMatchers.any());
  }
}
