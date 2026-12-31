package de.caritas.cob.userservice.api.facade.assignsession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.FakeSynapseHomeserver;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSessionAssignmentGateway;
import de.caritas.cob.userservice.api.facade.EmailNotificationFacade;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.CaseHandoverService;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * FE#2710 (ADR-002, ADR-019; Codex on #1843): reassigning a 1:1 case whose room holds the
 * department as silent members. Runs the real assign path, the real {@link
 * UnauthorizedMembersProvider} and the real {@link MatrixSessionAssignmentGateway} against the fake
 * homeserver; only the repositories are mocked.
 */
class AssignSessionSilentMembersTest {

  private static final Long AGENCY_ID = 7L;
  private static final String ASKER = FakeSynapseHomeserver.mxid("asker");

  private final FakeSynapseHomeserver homeserver = new FakeSynapseHomeserver();
  private final ConsultantService consultantService = mock(ConsultantService.class);
  private final AuthenticatedUser caller = mock(AuthenticatedUser.class);
  private final SessionService sessions = mock(SessionService.class);
  private AssignSessionFacade facade;

  private final Consultant previousOwner = consultant("a");
  private final Consultant newOwner = consultant("b");
  private final Consultant colleague = consultant("c");
  private final Consultant otherCentre = consultant("x");
  private Session session;
  private String room;

  @BeforeEach
  void setUp() {
    var repository = mock(de.caritas.cob.userservice.api.port.out.SessionRepository.class);
    when(repository.findByIdForUpdate(42L)).thenAnswer(call -> Optional.of(session));
    facade =
        new AssignSessionFacade(
            sessions,
            new MatrixSessionAssignmentGateway(homeserver.gateway()),
            caller,
            mock(EmailNotificationFacade.class),
            mock(SessionToConsultantVerifier.class),
            new UnauthorizedMembersProvider(consultantService),
            mock(SessionSupervisorFacade.class),
            mock(TeamSessionReadOnlyService.class),
            mock(CaseHandoverService.class),
            new de.caritas.cob.userservice.api.service.SessionOwnerLock(repository));
    when(caller.getUserId()).thenReturn("admin");

    // A direct room as the fan-out leaves it: owner at 100, colleagues of the centre as readers.
    room = homeserver.createRoom(previousOwner.getMatrixUserId());
    homeserver
        .member(room, ASKER, 0)
        .member(room, newOwner.getMatrixUserId(), -1)
        .member(room, colleague.getMatrixUserId(), -1)
        .member(room, otherCentre.getMatrixUserId(), -1);

    var asker = new User();
    asker.setUsername("asker");
    asker.setMatrixUserId(ASKER);
    session = new Session();
    session.setId(42L);
    session.setAgencyId(AGENCY_ID);
    session.setUser(asker);
    session.setConsultant(previousOwner);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setConversationType(ConversationType.AGENCY_COUNSELLING);
    session.setIsConsultantDirectlySet(true);
    session.setTeamSession(false);
    session.setMatrixRoomId(room);
    when(sessions.updateConsultantAndStatusForSession(session, newOwner, SessionStatus.IN_PROGRESS))
        .thenAnswer(
            call -> {
              session.setConsultant(newOwner);
              session.setOwnershipRevision(1);
              return new de.caritas.cob.userservice.api.service.session.SessionOwnershipService
                  .OwnershipChange(42L, newOwner.getId(), 1);
            });
    when(consultantService.findConsultantsByAgencyId(AGENCY_ID))
        .thenReturn(List.of(previousOwner, newOwner, colleague));
    Stream.of(previousOwner, newOwner, colleague, otherCentre)
        .forEach(
            c ->
                lenient()
                    .when(consultantService.getConsultantByMatrixUserId(c.getMatrixUserId()))
                    .thenReturn(Optional.of(c)));
  }

  /**
   * The new owner is already a joined silent member: Synapse refuses the invite, which must not
   * fail the reassignment. The department stays in the room; only the counsellor who is not in the
   * centre is removed.
   */
  @Test
  void reassigningAReadOnlyCaseToASilentMemberKeepsTheDepartment() {
    session.setTeamReadOnlySince(LocalDateTime.of(2026, 12, 2, 9, 0));

    facade.assignSession(session, newOwner, null);

    assertThat(homeserver.powerOf(room, newOwner.getMatrixUserId())).isEqualTo(100);
    assertThat(homeserver.canPost(room, newOwner.getMatrixUserId())).isTrue();
    assertThat(homeserver.isMember(room, previousOwner.getMatrixUserId())).isTrue();
    assertThat(homeserver.isMember(room, colleague.getMatrixUserId())).isTrue();
    assertThat(homeserver.isMember(room, otherCentre.getMatrixUserId())).isFalse();
    assertThat(homeserver.isMember(room, ASKER)).isTrue();
  }

  /**
   * A case without the read-only marker removes the colleagues as before. The owner hands their own
   * case over, so they are kept.
   */
  @Test
  void reassigningAnUnmarkedCaseRemovesColleaguesAsBefore() {
    facade.assignSession(session, newOwner, previousOwner);

    assertThat(homeserver.powerOf(room, newOwner.getMatrixUserId())).isEqualTo(100);
    assertThat(homeserver.isMember(room, previousOwner.getMatrixUserId())).isTrue();
    assertThat(homeserver.isMember(room, colleague.getMatrixUserId())).isFalse();
    assertThat(homeserver.isMember(room, otherCentre.getMatrixUserId())).isFalse();
  }

  @Test
  void failedAssignmentKeepsTheSilentMemberAtReaderLevel() {
    var failure = new IllegalStateException("write failed");
    org.mockito.Mockito.doThrow(failure)
        .when(sessions)
        .updateConsultantAndStatusForSession(session, newOwner, SessionStatus.IN_PROGRESS);

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> facade.assignSession(session, newOwner, null))
        .isSameAs(failure);

    assertThat(homeserver.powerOf(room, newOwner.getMatrixUserId())).isEqualTo(-1);
    assertThat(homeserver.canPost(room, newOwner.getMatrixUserId())).isFalse();
    assertThat(homeserver.canPost(room, previousOwner.getMatrixUserId())).isTrue();
  }

  @Test
  void refusedPromotionCompensatesOnlyTheCommittedRevision() {
    homeserver.memberLeaves(room, previousOwner.getMatrixUserId());
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> facade.assignSession(session, newOwner, null))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException
                .class);

    org.mockito.Mockito.verify(sessions)
        .compensateConsultantAssignment(
            42L,
            new de.caritas.cob.userservice.api.service.session.SessionOwnershipService
                .OwnershipChange(42L, newOwner.getId(), 1),
            previousOwner,
            SessionStatus.IN_PROGRESS,
            false);
    assertThat(homeserver.canPost(room, newOwner.getMatrixUserId())).isFalse();
  }

  private static Consultant consultant(String localpart) {
    var consultant = new Consultant();
    consultant.setId(localpart);
    consultant.setMatrixUserId(FakeSynapseHomeserver.mxid(localpart));
    return consultant;
  }
}
