package de.caritas.cob.userservice.api.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.TeamSessionRoomAccess;
import de.caritas.cob.userservice.api.service.SessionOwnerLock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class TeamSessionReadOnlyServiceTest {

  private static final String ROOM = "!case:matrix.example";
  private static final String OWNER = "@owner:matrix.example";
  private static final String ASKER = "@asker:matrix.example";
  private static final String COLLEAGUE = "@colleague:matrix.example";
  private static final String FORMER_OWNER = "@former:matrix.example";
  private static final String SUPERVISOR = "@supervisor:matrix.example";
  private static final String TECHNICAL = "@agency:matrix.example";

  @Mock TeamSessionRoomAccess matrix;
  @Mock ConsultantRepository consultants;
  @Mock SessionSupervisorRepository supervisors;
  @Mock SessionRepository sessions;
  TeamSessionReadOnlyService service;

  @BeforeEach
  void setUp() {
    service =
        new TeamSessionReadOnlyService(
            matrix, consultants, supervisors, sessions, new SessionOwnerLock(sessions));
  }

  @Test
  void enforceAfterCommitEnforcesTheAcceptedCase() {
    var accepted = session();
    accepted.setTeamReadOnlySince(java.time.LocalDateTime.now());
    when(sessions.findById(42L)).thenReturn(Optional.of(accepted));
    when(matrix.getRoomMembers(anyString())).thenReturn(Optional.empty());

    service.enforceAfterCommit(42L);

    verify(matrix).getRoomMembers(ROOM);
  }

  /** FE#2494 *4: the stamp decides, whatever the team flag says. */
  @Test
  void aStampedTeamCaseIsEnforcedEvenWithoutTheTeamFlag() {
    var stamped = session();
    stamped.setTeamSession(false);
    stamped.setCaseSharingModel(
        de.caritas.cob.userservice.api.model.CaseSharingModel.TEAM_COUNSELLING);
    when(matrix.getRoomMembers(anyString())).thenReturn(Optional.empty());

    assertThat(service.enforce(stamped)).isFalse();
    verify(matrix).getRoomMembers(ROOM);
  }

  /**
   * FE#2710 (ADR-019): every request room holds the department as silent members, so every owned
   * 1:1 case makes them readers, whatever its case sharing model.
   */
  @Test
  void aCaseStampedOtherThanTeamIsEnforcedToo() {
    when(matrix.getRoomMembers(anyString())).thenReturn(Optional.empty());
    for (var model :
        java.util.List.of(
            de.caritas.cob.userservice.api.model.CaseSharingModel.NONE,
            de.caritas.cob.userservice.api.model.CaseSharingModel.CASE_HANDOVER)) {
      var stamped = session();
      stamped.setCaseSharingModel(model);
      assertThat(service.enforce(stamped)).isFalse();
    }
    verify(matrix, org.mockito.Mockito.times(2)).getRoomMembers(ROOM);
  }

  @Test
  void aReassignmentNeitherMarksNorLowersACaseAcceptedBeforeReadOnlyExisted() {
    var legacy = session();
    when(sessions.findById(42L)).thenReturn(Optional.of(legacy));

    service.reenforceAfterCommitIfMarked(42L);

    verifyNoInteractions(matrix);
  }

  @Test
  void aReassignmentEnforcesAMarkedCaseAgain() {
    var marked = session();
    marked.setTeamReadOnlySince(java.time.LocalDateTime.now());
    when(sessions.findById(42L)).thenReturn(Optional.of(marked));
    when(matrix.getRoomMembers(anyString())).thenReturn(Optional.empty());

    service.reenforceAfterCommitIfMarked(42L);

    verify(matrix).getRoomMembers(ROOM);
  }

  @Test
  void aGroupChatIsNeverLoweredEvenWithTheTeamFlag() {
    var session = session();
    session.setConversationType(ConversationType.INTERNAL_GROUP);

    assertThat(service.enforce(session)).isTrue();
    session.setConversationType(ConversationType.SELF_HELP);
    assertThat(service.enforce(session)).isTrue();
    verifyNoInteractions(matrix);
  }

  @Test
  void aReassignmentDuringTheRunNeverLowersTheNewOwner() {
    var session = session();
    when(sessions.findOwnerMatrixUserIdById(42L)).thenReturn(Optional.of(COLLEAGUE));
    when(matrix.getRoomMembers(ROOM)).thenReturn(Optional.of(List.of(OWNER, COLLEAGUE)));
    when(consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(List.of(COLLEAGUE)))
        .thenReturn(List.of(consultant(COLLEAGUE)));
    when(matrix.loginAsUserAccessToken(OWNER)).thenReturn("owner-token");
    when(matrix.getPowerLevels(ROOM, "owner-token"))
        .thenReturn(Optional.of(Map.of("users", Map.of(OWNER, 100))));

    assertThat(service.enforce(session)).isFalse();
    verify(matrix, never()).makeUserReadOnly(any(), any(), eq(-1), any(), any(), any());
  }

  @Test
  void aSingleCounsellorCaseLowersItsSilentColleagues() {
    var session = current(session());
    session.setTeamSession(false);
    when(matrix.getRoomMembers(ROOM)).thenReturn(Optional.of(List.of(OWNER, ASKER, COLLEAGUE)));
    when(consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(List.of(COLLEAGUE)))
        .thenReturn(List.of(consultant(COLLEAGUE)));
    when(matrix.loginAsUserAccessToken(OWNER)).thenReturn("owner-token");
    when(matrix.getPowerLevels(ROOM, "owner-token"))
        .thenReturn(Optional.of(Map.of("users_default", 0, "users", Map.of(OWNER, 100))));
    when(matrix.makeUserReadOnly(ROOM, COLLEAGUE, -1, OWNER, "owner-token", null))
        .thenReturn(Optional.of(0));

    assertThat(service.enforce(session)).isTrue();
    verify(matrix).makeUserReadOnly(ROOM, COLLEAGUE, -1, OWNER, "owner-token", null);
  }

  @Test
  void aLiveChatIsLeftAsItIs() {
    var session = session();
    session.setConversationType(ConversationType.LIVE_CHAT);

    assertThat(service.enforce(session)).isTrue();
    verifyNoInteractions(matrix);
  }

  @Test
  void lowersEveryColleagueButNeverTheOwnerTheAskerASupervisorOrATechnicalAccount() {
    var session = current(session());
    when(matrix.getRoomMembers(ROOM))
        .thenReturn(
            Optional.of(List.of(OWNER, ASKER, COLLEAGUE, FORMER_OWNER, SUPERVISOR, TECHNICAL)));
    var supervision = new SessionSupervisor();
    supervision.setSupervisorConsultant(consultant(SUPERVISOR));
    when(supervisors.findBySessionIdAndIsActiveTrue(42L)).thenReturn(List.of(supervision));
    when(consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(
            List.of(COLLEAGUE, FORMER_OWNER, TECHNICAL)))
        .thenReturn(List.of(consultant(COLLEAGUE), consultant(FORMER_OWNER)));
    when(matrix.loginAsUserAccessToken(OWNER)).thenReturn("owner-token");
    when(matrix.loginAsUserAccessToken(FORMER_OWNER)).thenReturn("former-token");
    when(matrix.getPowerLevels(ROOM, "owner-token"))
        .thenReturn(
            Optional.of(
                Map.of("users_default", 0, "users", Map.of(OWNER, 100, FORMER_OWNER, 100))));
    when(matrix.makeUserReadOnly(
            eq(ROOM), anyString(), eq(-1), eq(OWNER), eq("owner-token"), any()))
        .thenReturn(Optional.of(0));

    assertThat(service.enforce(session)).isTrue();
    // A colleague below the owner is lowered with the owner's token alone.
    verify(matrix).makeUserReadOnly(ROOM, COLLEAGUE, -1, OWNER, "owner-token", null);
    // An equal former owner may only lower itself, so its own token is supplied.
    verify(matrix).makeUserReadOnly(ROOM, FORMER_OWNER, -1, OWNER, "owner-token", "former-token");
    verify(matrix, never()).makeUserReadOnly(eq(ROOM), eq(OWNER), eq(-1), any(), any(), any());
    verify(matrix, never()).makeUserReadOnly(eq(ROOM), eq(ASKER), eq(-1), any(), any(), any());
    verify(matrix, never()).makeUserReadOnly(eq(ROOM), eq(SUPERVISOR), eq(-1), any(), any(), any());
    verify(matrix, never()).makeUserReadOnly(eq(ROOM), eq(TECHNICAL), eq(-1), any(), any(), any());
  }

  @Test
  void aRepeatedRunLowersAnEqualPowerFormerOwner() {
    var session = current(session());
    when(matrix.getRoomMembers(ROOM)).thenReturn(Optional.of(List.of(OWNER, FORMER_OWNER)));
    when(consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(List.of(FORMER_OWNER)))
        .thenReturn(List.of(consultant(FORMER_OWNER)));
    when(matrix.loginAsUserAccessToken(OWNER)).thenReturn("owner-token");
    when(matrix.loginAsUserAccessToken(FORMER_OWNER)).thenReturn("former-token");
    when(matrix.getPowerLevels(ROOM, "owner-token"))
        .thenReturn(Optional.of(Map.of("users", Map.of(OWNER, 100, FORMER_OWNER, 100))));
    when(matrix.makeUserReadOnly(ROOM, FORMER_OWNER, -1, OWNER, "owner-token", "former-token"))
        .thenReturn(Optional.of(-1));

    service.enforceSafely(42L);

    verify(matrix).makeUserReadOnly(ROOM, FORMER_OWNER, -1, OWNER, "owner-token", "former-token");
    verify(matrix, never())
        .setUserPowerLevel(any(), any(), org.mockito.ArgumentMatchers.anyInt(), any());
  }

  @Test
  void anOwnerLoweredByARacingRunIsRestoredBeforeTheFormerOwnerIsLowered() {
    // A sweep saw the old owner and lowered the incoming one before the reassignment committed.
    var session = current(session());
    when(matrix.getRoomMembers(ROOM)).thenReturn(Optional.of(List.of(OWNER, FORMER_OWNER)));
    when(consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(List.of(FORMER_OWNER)))
        .thenReturn(List.of(consultant(FORMER_OWNER)));
    when(matrix.loginAsUserAccessToken(OWNER)).thenReturn("owner-token");
    when(matrix.loginAsUserAccessToken(FORMER_OWNER)).thenReturn("former-token");
    when(matrix.getPowerLevels(ROOM, "owner-token"))
        .thenReturn(Optional.of(Map.of("users", Map.of(OWNER, -1, FORMER_OWNER, 100))));
    when(matrix.setUserPowerLevel(ROOM, OWNER, 100, "former-token")).thenReturn(true);
    when(matrix.makeUserReadOnly(ROOM, FORMER_OWNER, -1, OWNER, "owner-token", "former-token"))
        .thenReturn(Optional.of(-1));

    assertThat(service.enforce(session)).isTrue();

    var order = org.mockito.Mockito.inOrder(matrix);
    order.verify(matrix).setUserPowerLevel(ROOM, OWNER, 100, "former-token");
    order
        .verify(matrix)
        .makeUserReadOnly(ROOM, FORMER_OWNER, -1, OWNER, "owner-token", "former-token");
  }

  @Test
  void aReassignmentAtTheRestoreLockPreventsTheRaise() {
    var session = current(session());
    var changed = session();
    changed.setOwnershipRevision(2);
    when(sessions.findByIdForUpdate(42L)).thenReturn(Optional.of(changed));
    when(matrix.getRoomMembers(ROOM)).thenReturn(Optional.of(List.of(OWNER, FORMER_OWNER)));
    when(consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(List.of(FORMER_OWNER)))
        .thenReturn(List.of(consultant(FORMER_OWNER)));
    when(matrix.loginAsUserAccessToken(OWNER)).thenReturn("owner-token");
    when(matrix.loginAsUserAccessToken(FORMER_OWNER)).thenReturn("former-token");
    when(matrix.getPowerLevels(ROOM, "owner-token"))
        .thenReturn(Optional.of(Map.of("users", Map.of(OWNER, -1, FORMER_OWNER, 100))));
    assertThat(service.enforce(session)).isFalse();

    verify(matrix, never())
        .setUserPowerLevel(any(), any(), org.mockito.ArgumentMatchers.anyInt(), any());
    verify(matrix, never()).makeUserReadOnly(any(), any(), eq(-1), any(), any(), any());
  }

  @Test
  void aDemotedOwnerIsNotRestoredOnceTheCaseBelongsToSomebodyElse() {
    var session = session();
    when(sessions.findOwnerMatrixUserIdById(42L)).thenReturn(Optional.of(FORMER_OWNER));
    when(matrix.getRoomMembers(ROOM)).thenReturn(Optional.of(List.of(OWNER, FORMER_OWNER)));
    when(consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(List.of(FORMER_OWNER)))
        .thenReturn(List.of(consultant(FORMER_OWNER)));
    when(matrix.loginAsUserAccessToken(OWNER)).thenReturn("owner-token");
    when(matrix.getPowerLevels(ROOM, "owner-token"))
        .thenReturn(Optional.of(Map.of("users", Map.of(OWNER, -1, FORMER_OWNER, 100))));

    assertThat(service.enforce(session)).isFalse();
    verify(matrix, never())
        .setUserPowerLevel(any(), any(), org.mockito.ArgumentMatchers.anyInt(), any());
    verify(matrix, never()).makeUserReadOnly(any(), any(), eq(-1), any(), any(), any());
  }

  @Test
  void aTeamCaseStaysReadOnlyWhateverTheCentreChoseSince() {
    // FE#2494 *4 (Frank, 2026-11-25): the case keeps the model it was created under; the centre's
    // current setting is not part of the decision, and a case without a centre is no exception.
    var session = current(session());
    session.setAgencyId(null);
    givenOwnerAndColleagueAtPower(100, 0);
    when(matrix.makeUserReadOnly(ROOM, COLLEAGUE, -1, OWNER, "owner-token", null))
        .thenReturn(Optional.of(-1));

    assertThat(service.enforce(session)).isTrue();
    verify(matrix).makeUserReadOnly(ROOM, COLLEAGUE, -1, OWNER, "owner-token", null);
  }

  private void givenOwnerAndColleagueAtPower(int owner, int colleague) {
    when(matrix.getRoomMembers(ROOM)).thenReturn(Optional.of(List.of(OWNER, COLLEAGUE)));
    when(consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(List.of(COLLEAGUE)))
        .thenReturn(List.of(consultant(COLLEAGUE)));
    when(matrix.loginAsUserAccessToken(OWNER)).thenReturn("owner-token");
    when(matrix.getPowerLevels(ROOM, "owner-token"))
        .thenReturn(Optional.of(Map.of("users", Map.of(OWNER, owner, COLLEAGUE, colleague))));
  }

  @Test
  void aColleagueWhoIsAlreadyAReaderIsNotWrittenAgain() {
    var session = session();
    when(matrix.getRoomMembers(ROOM)).thenReturn(Optional.of(List.of(OWNER, ASKER, COLLEAGUE)));
    when(consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(List.of(COLLEAGUE)))
        .thenReturn(List.of(consultant(COLLEAGUE)));
    when(matrix.loginAsUserAccessToken(OWNER)).thenReturn("owner-token");
    when(matrix.getPowerLevels(ROOM, "owner-token"))
        .thenReturn(Optional.of(Map.of("users", Map.of(OWNER, 100, COLLEAGUE, -1))));

    assertThat(service.enforce(session)).isTrue();
    verify(matrix, never()).makeUserReadOnly(any(), any(), eq(-1), any(), any(), any());
  }

  @Test
  void unreadableMembersOrARefusedWriteReportsIncomplete() {
    var session = current(session());
    when(matrix.getRoomMembers(ROOM)).thenReturn(Optional.empty());
    assertThat(service.enforce(session)).isFalse();

    when(matrix.getRoomMembers(ROOM)).thenReturn(Optional.of(List.of(OWNER, COLLEAGUE)));
    when(consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(List.of(COLLEAGUE)))
        .thenReturn(List.of(consultant(COLLEAGUE)));
    when(matrix.loginAsUserAccessToken(OWNER)).thenReturn("owner-token");
    when(matrix.getPowerLevels(ROOM, "owner-token")).thenReturn(Optional.of(Map.of()));
    when(matrix.makeUserReadOnly(ROOM, COLLEAGUE, -1, OWNER, "owner-token", null))
        .thenReturn(Optional.empty());
    assertThat(service.enforce(session)).isFalse();
  }

  @Test
  void enforceSafelyNeverThrows() {
    when(sessions.findById(42L)).thenThrow(new IllegalStateException("database down"));

    service.enforceSafely(42L);
    verify(matrix, never()).getRoomMembers(isNull());
  }

  /**
   * FE#2710: a co-access that ends must hand a silent member of a marked case back the reader
   * level, not member level. The owner, an active supervisor and unmarked or non-1:1 cases are
   * never held at reader level.
   */
  @Test
  void keepsReaderLevelOnlyForAColleagueOfAMarkedOneToOneCase() {
    var marked = session();
    marked.setTeamSession(false);
    marked.setTeamReadOnlySince(java.time.LocalDateTime.now());
    var supervision = new SessionSupervisor();
    supervision.setSupervisorConsultant(consultant(SUPERVISOR));
    lenient()
        .when(supervisors.findBySessionIdAndIsActiveTrue(42L))
        .thenReturn(List.of(supervision));

    assertThat(service.keepsReaderLevel(marked, consultant(COLLEAGUE))).isTrue();
    assertThat(service.keepsReaderLevel(marked, consultant(OWNER))).isFalse();
    assertThat(service.keepsReaderLevel(marked, consultant(SUPERVISOR))).isFalse();
    assertThat(service.keepsReaderLevel(marked, null)).isFalse();

    var unmarked = session();
    assertThat(service.keepsReaderLevel(unmarked, consultant(COLLEAGUE))).isFalse();

    var liveChat = session();
    liveChat.setTeamReadOnlySince(java.time.LocalDateTime.now());
    liveChat.setConversationType(ConversationType.LIVE_CHAT);
    assertThat(service.keepsReaderLevel(liveChat, consultant(COLLEAGUE))).isFalse();
  }

  private Session current(Session session) {
    lenient().when(sessions.findByIdForUpdate(42L)).thenReturn(Optional.of(session));
    lenient().when(sessions.findById(42L)).thenReturn(Optional.of(session));
    lenient()
        .when(sessions.findOwnerMatrixUserIdById(42L))
        .thenReturn(Optional.ofNullable(session.getConsultant()).map(c -> c.getMatrixUserId()));
    return session;
  }

  private static Session session() {
    var asker = new User();
    asker.setMatrixUserId(ASKER);
    var session = new Session();
    session.setId(42L);
    session.setTeamSession(true);
    session.setMatrixRoomId(ROOM);
    session.setUser(asker);
    session.setConsultant(consultant(OWNER));
    session.setAgencyId(7L);
    session.setTenantId(1L);
    session.setConversationType(ConversationType.AGENCY_COUNSELLING);
    return session;
  }

  private static Consultant consultant(String matrixId) {
    var consultant = new Consultant();
    consultant.setId(matrixId.substring(1, matrixId.indexOf(':')));
    consultant.setMatrixUserId(matrixId);
    return consultant;
  }

  @Test
  void reclaimRestoresTheOwnerUsingTheOnlyPrivilegedSupervisorWithoutLoweringThem() {
    var marked = current(session());
    marked.setTeamReadOnlySince(java.time.LocalDateTime.now());
    var supervision = new SessionSupervisor();
    supervision.setSupervisorConsultant(consultant(SUPERVISOR));
    when(supervisors.findBySessionIdAndIsActiveTrue(42L)).thenReturn(List.of(supervision));
    when(matrix.getRoomMembers(ROOM)).thenReturn(Optional.of(List.of(OWNER, ASKER, SUPERVISOR)));
    when(matrix.loginAsUserAccessToken(OWNER)).thenReturn("owner-token");
    when(matrix.loginAsUserAccessToken(SUPERVISOR)).thenReturn("supervisor-token");
    when(matrix.getPowerLevels(ROOM, "owner-token"))
        .thenReturn(Optional.of(Map.of("users", Map.of(OWNER, -1, SUPERVISOR, 100))));
    when(matrix.setUserPowerLevel(ROOM, OWNER, 100, "supervisor-token")).thenReturn(true);

    service.reenforceAfterCommitIfMarked(42L);

    verify(matrix).setUserPowerLevel(ROOM, OWNER, 100, "supervisor-token");
    verify(matrix, never()).makeUserReadOnly(any(), any(), eq(-1), any(), any(), any());
  }

  @Test
  void aSecondOwnerChangeBeforeSelfDemotionStopsTheStaleRun() {
    var stale = current(session());
    var latest = session();
    latest.setConsultant(consultant(FORMER_OWNER));
    when(sessions.findByIdForUpdate(42L)).thenReturn(Optional.of(latest));
    when(matrix.getRoomMembers(ROOM)).thenReturn(Optional.of(List.of(OWNER, FORMER_OWNER)));
    when(consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(List.of(FORMER_OWNER)))
        .thenReturn(List.of(consultant(FORMER_OWNER)));
    when(matrix.loginAsUserAccessToken(OWNER)).thenReturn("owner-token");
    when(matrix.loginAsUserAccessToken(FORMER_OWNER)).thenReturn("former-token");
    when(matrix.getPowerLevels(ROOM, "owner-token"))
        .thenReturn(Optional.of(Map.of("users", Map.of(OWNER, 100, FORMER_OWNER, 100))));

    assertThat(service.enforce(stale)).isFalse();

    verify(matrix, never()).makeUserReadOnly(any(), any(), eq(-1), any(), any(), any());
  }

  @Test
  void aRoomWithTwoReadersMustNotBeReportedAsRepairedWithoutRestoringTheOwner() {
    var marked = current(session());
    marked.setTeamReadOnlySince(java.time.LocalDateTime.now());
    when(matrix.getRoomMembers(ROOM)).thenReturn(Optional.of(List.of(OWNER, FORMER_OWNER)));
    when(consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(List.of(FORMER_OWNER)))
        .thenReturn(List.of(consultant(FORMER_OWNER)));
    when(matrix.loginAsUserAccessToken(OWNER)).thenReturn("owner-token");
    when(matrix.getPowerLevels(ROOM, "owner-token"))
        .thenReturn(Optional.of(Map.of("users", Map.of(OWNER, -1, FORMER_OWNER, -1))));

    assertThat(service.enforce(marked)).isFalse();
  }

  @Test
  void adminRecoveryIsVerifiedBeforeReportingSuccess() {
    var marked = current(session());
    marked.setTeamReadOnlySince(java.time.LocalDateTime.now());
    givenOwnerAndColleagueAtPower(-1, -1);
    when(matrix.getPowerLevels(ROOM, "owner-token"))
        .thenReturn(
            Optional.of(Map.of("users", Map.of(OWNER, -1, COLLEAGUE, -1))),
            Optional.of(Map.of("users", Map.of(OWNER, 100, COLLEAGUE, -1))));
    when(matrix.makeRoomAdmin(ROOM, OWNER)).thenReturn(true);

    assertThat(service.enforce(marked)).isTrue();
    verify(matrix).makeRoomAdmin(ROOM, OWNER);
  }

  @Test
  void aSupervisorCanRestorePostingAtACustomRoomThreshold() {
    var marked = current(session());
    marked.setTeamReadOnlySince(java.time.LocalDateTime.now());
    var supervision = new SessionSupervisor();
    supervision.setSupervisorConsultant(consultant(SUPERVISOR));
    when(supervisors.findBySessionIdAndIsActiveTrue(42L)).thenReturn(List.of(supervision));
    when(matrix.getRoomMembers(ROOM)).thenReturn(Optional.of(List.of(OWNER, SUPERVISOR)));
    when(matrix.loginAsUserAccessToken(OWNER)).thenReturn("owner-token");
    when(matrix.loginAsUserAccessToken(SUPERVISOR)).thenReturn("supervisor-token");
    when(matrix.getPowerLevels(ROOM, "owner-token"))
        .thenReturn(
            Optional.of(
                Map.of(
                    "users",
                    Map.of(OWNER, 0, SUPERVISOR, 25),
                    "events_default",
                    10,
                    "events",
                    Map.of("m.room.power_levels", 25))));
    when(matrix.setUserPowerLevel(ROOM, OWNER, 25, "supervisor-token")).thenReturn(true);

    assertThat(service.enforce(marked)).isTrue();
    verify(matrix).setUserPowerLevel(ROOM, OWNER, 25, "supervisor-token");
    verify(matrix, never()).makeRoomAdmin(any(), any());
  }
}
