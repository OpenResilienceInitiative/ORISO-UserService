package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.keycloak.KeycloakService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.CaseHandoverConsentMode;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.DeletionSetting;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.DeletionSettingRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import de.caritas.cob.userservice.api.workflow.delete.service.ConsultantHardDeleteClaimService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteUserAccountService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletedCounsellorMatrixAccountService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionLifecycleService;
import de.caritas.cob.userservice.api.workflow.delete.service.PendingCircleDeletionPurgeService;
import de.caritas.cob.userservice.api.workflow.delete.service.WorkflowErrorMailService;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * ORISO-Frontend#2974 with the real settings, lifecycle, claim and database: the platform admin's
 * window decides when a deleted account and its chats go.
 */
@SpringBootTest
@TestPropertySource(
    properties = {"spring.profiles.active=testing", "user.account.due.deleteworkflow.cron=-"})
@AutoConfigureTestDatabase(replace = Replace.NONE)
class DueAdviceSeekerDeletionSchedulerIT {

  private static final String KEY = "deletion.adviceSeekerAccount.readWindow";
  private static final String ROOM = "!counselling:matrix.test";

  @Autowired private DueAdviceSeekerDeletionScheduler scheduler;
  @Autowired private DeletionLifecycleService lifecycle;
  @Autowired private DeletionSettingRepository settings;
  @Autowired private UserRepository users;
  @Autowired private SessionRepository sessions;
  @Autowired private ConsultantRepository consultants;
  @Autowired private CaseHandoverRequestRepository handovers;
  @Autowired private ChatRepository chats;
  @Autowired private GroupChatParticipantRepository participants;
  @Autowired private DeletedCounsellorMatrixAccountService matrixAccounts;
  @Autowired private PendingCircleDeletionPurgeService circlePurge;
  @Autowired private JdbcTemplate jdbc;

  @Autowired
  private de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository supervisions;

  @Autowired private DeleteUserAccountService deletions;
  @Autowired private ConsultantHardDeleteClaimService claims;

  @MockitoBean private KeycloakService keycloakService;
  @MockitoBean private MatrixSynapseService matrixSynapseService;
  @MockitoBean private WorkflowErrorMailService workflowErrorMailService;

  private User seeker;
  private Long sessionId;
  private User otherSeeker;
  private Long otherSessionId;

  /**
   * The counsellor created the group and handed it over: in the database a colleague owns it, in
   * the room the counsellor may still be the only one at the owner's level.
   */
  @Test
  void aCounsellorDeletedAtOnceKeepsTheirAccount_untilAHandedOverGroupHasAnOwner() {
    var matrixId = "@creator-2974:matrix.test";
    var room = "!handed-over:matrix.test";
    var counsellor = aCounsellor(matrixId);
    var group = aGroupOf(aCounsellor("@successor-2974:matrix.test"), room);
    takesPart(counsellor, group);
    deletedAtOnce(counsellor);
    when(matrixSynapseService.keepRoomOwnedWithout(room, matrixId)).thenReturn(false, true);
    when(matrixSynapseService.deactivateWithoutErasure(matrixId)).thenReturn(true);
    when(matrixSynapseService.deactivateUser(matrixId)).thenReturn(true);

    matrixAccounts.close(counsellor.getId());

    verify(matrixSynapseService, never()).deactivateWithoutErasure(matrixId);
    verify(matrixSynapseService).resetPasswordAndLogOut(matrixId);
    assertThat(isMatrixAccountClosed(counsellor)).isFalse();

    matrixAccounts.close(counsellor.getId());

    var order = inOrder(matrixSynapseService);
    order.verify(matrixSynapseService).keepRoomOwnedWithout(room, matrixId);
    order.verify(matrixSynapseService).resetPasswordAndLogOut(matrixId);
    order.verify(matrixSynapseService).keepRoomOwnedWithout(room, matrixId);
    order.verify(matrixSynapseService).deactivateWithoutErasure(matrixId);
    assertThat(isMatrixAccountClosed(counsellor)).isTrue();
  }

  /** What becomes of a group they still own is decided later; until then it needs its owner. */
  @Test
  void aCounsellorDeletedAtOnceKeepsTheirAccount_untilTheirOwnGroupIsPrepared() {
    var matrixId = "@owner-2974:matrix.test";
    var room = "!still-owned:matrix.test";
    var counsellor = aCounsellor(matrixId);
    aGroupOf(counsellor, room);
    deletedAtOnce(counsellor);
    when(matrixSynapseService.deactivateWithoutErasure(matrixId)).thenReturn(true);

    matrixAccounts.close(counsellor.getId());

    verify(matrixSynapseService).keepRoomOwnedWithout(room, matrixId);
    verify(matrixSynapseService, never()).deactivateWithoutErasure(matrixId);
    assertThat(isMatrixAccountClosed(counsellor)).isFalse();
  }

  /**
   * The final deletion could not prepare the room and left the account. The minute run must not
   * erase it past that.
   */
  @Test
  void theMinuteRunDoesNotEraseTheAccount_afterTheFinalDeletionCouldNotPrepareARoom() {
    var matrixId = "@retried-2974:matrix.test";
    var room = "!unprepared:matrix.test";
    var counsellor = aCounsellor(matrixId);
    takesPart(counsellor, aGroupOf(aCounsellor("@heir-2974:matrix.test"), room));
    deletedAtOnce(counsellor);
    letTheWindowOfTheCounsellorPass(counsellor.getId());
    when(matrixSynapseService.deactivateWithoutErasure(matrixId)).thenReturn(true);
    when(matrixSynapseService.deactivateUser(matrixId)).thenReturn(true);

    scheduler.deleteDue();
    scheduler.deleteDue();

    verify(matrixSynapseService, never()).deactivateUser(matrixId);
    verify(matrixSynapseService, never()).deactivateWithoutErasure(matrixId);
    verify(matrixSynapseService, atLeast(2)).resetPasswordAndLogOut(matrixId);
    assertThat(isMatrixAccountClosed(counsellor)).isFalse();

    when(matrixSynapseService.keepRoomOwnedWithout(room, matrixId)).thenReturn(true);
    scheduler.deleteDue();

    verify(matrixSynapseService).deactivateUser(matrixId);
    assertThat(isMatrixAccountClosed(counsellor)).isTrue();
  }

  private Chat aGroupOf(Consultant owner, String room) {
    var group = new Chat();
    group.setTopic("group");
    group.setInitialStartDate(LocalDateTime.now());
    group.setStartDate(LocalDateTime.now());
    group.setDuration(60);
    group.setConversationType(ConversationType.SELF_HELP);
    group.setChatOwner(owner);
    group.setMatrixRoomId(room);
    return chats.save(group);
  }

  private void takesPart(Consultant counsellor, Chat group) {
    participants.save(
        GroupChatParticipant.builder()
            .chatId(group.getId())
            .seriesId(group.getId())
            .consultantId(counsellor.getId())
            .role(GroupChatParticipant.ParticipantRole.CO_MODERATOR)
            .build());
  }

  private void deletedAtOnce(Consultant counsellor) {
    lifecycle.beginImmediateConsultantDeletion(counsellor, "admin", null);
    consultants.save(counsellor);
  }

  private boolean isMatrixAccountClosed(Consultant counsellor) {
    return consultants.findById(counsellor.getId()).orElseThrow().isMatrixAccountClosed();
  }

  @BeforeEach
  void anAdviceSeekerWithAChat() {
    when(matrixSynapseService.purgeRoom(ROOM)).thenReturn(true);
    seeker = anAdviceSeeker();
    otherSeeker = anAdviceSeeker();
    otherSessionId = aChatOf(otherSeeker, "!other:matrix.test");
    sessionId = aChatOf(seeker, ROOM);
  }

  /**
   * A circle deleted earlier keeps the counsellor's row until its promised date. Until then the
   * person is out of every room, and the circle goes without their Matrix account.
   */
  @Test
  void aCounsellorDeletedAtOnceIsOutOfMatrix_whileACircleInTheArchiveKeepsTheRow() {
    var matrixId = "@leaving-2974:matrix.test";
    var circleRoom = "!archived-circle:matrix.test";
    var counsellor = aCounsellor(matrixId);
    var circle = anArchivedCircleOf(counsellor, circleRoom);
    lifecycle.beginImmediateConsultantDeletion(counsellor, "admin", circle.getDeletionDueAt());
    consultants.save(counsellor);
    var id = counsellor.getId();
    when(matrixSynapseService.deactivateWithoutErasure(matrixId)).thenReturn(false, true);

    scheduler.deleteDue();
    assertThat(consultants.findById(id).orElseThrow().isMatrixAccountClosed()).isFalse();
    scheduler.deleteDue();
    scheduler.deleteDue();

    assertThat(consultants.findById(id).orElseThrow().isMatrixAccountClosed()).isTrue();
    assertThat(chats.findById(circle.getId())).isPresent();
    verify(matrixSynapseService, times(2)).deactivateWithoutErasure(matrixId);
    verify(matrixSynapseService, never()).deactivateUser(matrixId);

    dueNow(id, circle.getId());
    when(matrixSynapseService.purgeRoomOrConfirmGone(circleRoom))
        .thenReturn(MatrixSynapseService.RoomPurgeOutcome.PURGED);
    when(matrixSynapseService.deactivateUser(matrixId)).thenReturn(true);
    assertThat(circlePurge.purge(circle.getId())).isTrue();
    assertThat(chats.findById(circle.getId())).isEmpty();

    scheduler.deleteDue();

    assertThat(consultants.findById(id)).isEmpty();
    verify(matrixSynapseService).deactivateUser(matrixId);
  }

  /**
   * The Matrix id is not unique: whoever else uses the account keeps it as long as they are here.
   */
  @Test
  void aMatrixAccountThatAnotherCounsellorUsesStaysOpenUntilTheyAreGoneToo() {
    var matrixId = "@shared-2974:matrix.test";
    var leaving = aCounsellor(matrixId);
    var staying = aCounsellor(matrixId);
    var circle = anArchivedCircleOf(leaving, "!shared-circle:matrix.test");
    lifecycle.beginImmediateConsultantDeletion(leaving, "admin", circle.getDeletionDueAt());
    consultants.save(leaving);
    when(matrixSynapseService.deactivateWithoutErasure(matrixId)).thenReturn(true);

    scheduler.deleteDue();
    verify(matrixSynapseService, never()).deactivateWithoutErasure(matrixId);

    consultants.deleteById(staying.getId());
    scheduler.deleteDue();
    verify(matrixSynapseService).deactivateWithoutErasure(matrixId);
  }

  /** Matrix is away for the minute run: the row stays until the account is really closed. */
  @Test
  void aCounsellorDeletedWhileMatrixIsAwayIsClosedOnceItIsBack_andOnlyThenGone() {
    var matrixId = "@outage-2974:matrix.test";
    var counsellor = aCounsellor(matrixId);
    lifecycle.beginImmediateConsultantDeletion(counsellor, "admin", null);
    consultants.save(counsellor);
    var id = counsellor.getId();
    letTheWindowOfTheCounsellorPass(id);

    scheduler.deleteDue();

    var kept = consultants.findById(id).orElseThrow();
    assertThat(kept.isMatrixAccountClosed()).isFalse();
    assertThat(kept.getMatrixUserId()).isEqualTo(matrixId);
    assertThat(kept.getDeletionLifecycleState())
        .isEqualTo(DeletionLifecycleState.HARD_DELETE_PARTIAL_FAILURE);

    var localName = matrixId.substring(1, matrixId.indexOf(':'));
    assertThat(consultants.isMatrixNameHeldByDeletedConsultant(localName.toUpperCase())).isTrue();
    assertThat(consultants.isMatrixNameHeldByDeletedConsultant("somebody-else")).isFalse();
    when(matrixSynapseService.deactivateUser(matrixId)).thenReturn(true);
    clearInvocations(matrixSynapseService);
    scheduler.deleteDue();

    // Erased, not only closed: the login is gone and the name could be registered again.
    verify(matrixSynapseService).deactivateUser(matrixId);
    verify(matrixSynapseService, never()).deactivateWithoutErasure(matrixId);
    assertThat(consultants.findById(id).orElseThrow().isMatrixAccountClosed()).isTrue();

    // What the nightly run does with this one account.
    claims.claim(id).ifPresent(deletions::performConsultantDeletion);

    assertThat(consultants.findById(id)).isEmpty();
  }

  /** Closed in time, but Matrix is away when the final deletion wants to erase the account. */
  @Test
  void anAccountClosedEarlierIsErasedInTheMinuteRunWhenTheFinalDeletionCouldNot() {
    var matrixId = "@closed-early-2974:matrix.test";
    var counsellor = aCounsellor(matrixId);
    lifecycle.beginImmediateConsultantDeletion(counsellor, "admin", null);
    counsellor.setMatrixAccountClosed(true);
    consultants.save(counsellor);
    var id = counsellor.getId();
    letTheWindowOfTheCounsellorPass(id);

    scheduler.deleteDue();
    assertThat(consultants.findById(id).orElseThrow().isMatrixAccountClosed()).isFalse();

    when(matrixSynapseService.deactivateUser(matrixId)).thenReturn(true);
    clearInvocations(matrixSynapseService);
    scheduler.deleteDue();

    verify(matrixSynapseService).deactivateUser(matrixId);
    assertThat(consultants.findById(id).orElseThrow().isMatrixAccountClosed()).isTrue();
  }

  /** The supervision's rooms cannot be left either while Matrix is away. */
  @Test
  void anAccountOfASupervisorClosedEarlierIsErasedInTheMinuteRunAsWell() {
    var matrixId = "@supervisor-2974:matrix.test";
    var counsellor = aCounsellor(matrixId);
    lifecycle.beginImmediateConsultantDeletion(counsellor, "admin", null);
    counsellor.setMatrixAccountClosed(true);
    consultants.save(counsellor);
    var id = counsellor.getId();
    var supervision =
        supervisions.save(
            de.caritas.cob.userservice.api.model.SessionSupervisor.builder()
                .session(sessions.findById(sessionId).orElseThrow())
                .supervisorConsultant(counsellor)
                .addedByConsultant(counsellor)
                .addedDate(LocalDateTime.now())
                .isActive(true)
                .matrixRoomId("!side-2974:matrix.test")
                .build());
    letTheWindowOfTheCounsellorPass(id);

    try {
      scheduler.deleteDue();
      assertThat(consultants.findById(id).orElseThrow().isMatrixAccountClosed()).isFalse();

      when(matrixSynapseService.deactivateUser(matrixId)).thenReturn(true);
      clearInvocations(matrixSynapseService);
      scheduler.deleteDue();

      verify(matrixSynapseService).deactivateUser(matrixId);
      assertThat(consultants.findById(id).orElseThrow().isMatrixAccountClosed()).isTrue();
    } finally {
      supervisions.deleteById(supervision.getId());
    }
  }

  /** The other counsellor's own deletion can still be cancelled: they may come back. */
  @Test
  void aMatrixAccountOfACounsellorWhoCanStillComeBackStaysOpen() {
    var matrixId = "@cancellable-2974:matrix.test";
    var leaving = aCounsellor(matrixId);
    var undecided = aCounsellor(matrixId);
    lifecycle.beginConsultantDeletion(undecided, "admin");
    consultants.save(undecided);
    lifecycle.beginImmediateConsultantDeletion(leaving, "admin", null);
    consultants.save(leaving);

    scheduler.deleteDue();

    assertThat(consultants.isMatrixAccountUsedByAnother(matrixId, leaving.getId())).isTrue();
    // Somebody deleted at once cannot come back.
    assertThat(consultants.isMatrixAccountUsedByAnother(matrixId, undecided.getId())).isFalse();
    assertThat(users.isMatrixAccountUsedByAnother(matrixId, leaving.getId())).isFalse();
    verify(matrixSynapseService, never()).deactivateWithoutErasure(matrixId);
    verify(matrixSynapseService, never()).deactivateUser(matrixId);
  }

  /** The final deletion must not erase the account of an advice seeker who is still here. */
  @Test
  void aMatrixAccountThatAnAdviceSeekerUsesIsNotErasedWithTheCounsellor() {
    var matrixId = "@shared-seeker-2974:matrix.test";
    seeker.setMatrixUserId(matrixId);
    users.save(seeker);
    var counsellor = aCounsellor(matrixId);
    lifecycle.beginImmediateConsultantDeletion(counsellor, "admin", null);
    consultants.save(counsellor);
    letTheWindowOfTheCounsellorPass(counsellor.getId());

    scheduler.deleteDue();

    assertThat(consultants.findById(counsellor.getId())).isEmpty();
    verify(matrixSynapseService, never()).deactivateWithoutErasure(matrixId);
    verify(matrixSynapseService, never()).deactivateUser(matrixId);
  }

  private void letTheWindowOfTheCounsellorPass(String id) {
    var counsellor = consultants.findById(id).orElseThrow();
    counsellor.setDeletionReadOnlyUntil(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));
    consultants.save(counsellor);
  }

  private Consultant aCounsellor(String matrixId) {
    var id = UUID.randomUUID().toString();
    return consultants.save(
        Consultant.builder()
            .id(id)
            .matrixUserId(matrixId)
            .username(id)
            .firstName("Leaving")
            .lastName("Counsellor")
            .email(id + "@example.invalid")
            .encourage2fa(true)
            .magicLinkLoginEnabled(false)
            .notifyEnquiriesRepeating(true)
            .notifyNewChatMessageFromAdviceSeeker(true)
            .walkThroughEnabled(true)
            .languageCode(LanguageCode.de)
            .tenantId(1L)
            .status(ConsultantStatus.IN_DELETION)
            .createDate(LocalDateTime.now())
            .updateDate(LocalDateTime.now())
            .build());
  }

  private Chat anArchivedCircleOf(Consultant owner, String room) {
    var now = LocalDateTime.now(ZoneOffset.UTC);
    var circle =
        chats.save(
            Chat.builder()
                .topic("Archived circle")
                .consultingTypeId(1)
                .initialStartDate(now)
                .startDate(now)
                .duration(60)
                .conversationType(ConversationType.SELF_HELP)
                .chatOwner(owner)
                .matrixRoomId(room)
                .createDate(now)
                .updateDate(now)
                .build());
    dueAt(circle.getId(), now.plusDays(30));
    return chats.findById(circle.getId()).orElseThrow();
  }

  /** The entity never writes this column. */
  private void dueAt(Long circleId, LocalDateTime date) {
    jdbc.update("UPDATE chat SET deletion_due_at = ? WHERE id = ?", date, circleId);
  }

  private void dueNow(String consultantId, Long circleId) {
    var past = LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1);
    var counsellor = consultants.findById(consultantId).orElseThrow();
    counsellor.setDeletionReadOnlyUntil(past);
    consultants.save(counsellor);
    dueAt(circleId, past);
  }

  private User anAdviceSeeker() {
    var user = new User(UUID.randomUUID().toString(), null, "enc.seeker", "seeker@test.de", true);
    user.setTenantId(1L);
    user.setLanguageCode(LanguageCode.de);
    return users.save(user);
  }

  private Long aChatOf(User user, String room) {
    return sessions
        .save(
            Session.builder()
                .user(user)
                .consultingTypeId(1)
                .registrationType(RegistrationType.REGISTERED)
                .postcode("12345")
                .agencyId(1L)
                .languageCode(LanguageCode.de)
                .isConsultantDirectlySet(false)
                .status(SessionStatus.IN_PROGRESS)
                .matrixRoomId(room)
                .build())
        .getId();
  }

  @AfterEach
  void cleanUp() {
    handovers.findAll().stream()
        .filter(
            handover -> List.of(sessionId, otherSessionId).contains(handover.getSession().getId()))
        .forEach(handovers::delete);
    sessions.deleteAllById(List.of(sessionId, otherSessionId));
    users.deleteAllById(List.of(seeker.getUserId(), otherSeeker.getUserId()));
    settings.deleteById(KEY);
  }

  @Test
  void theAccountAndItsChatStayUntilTheWindowIsOver_andGoWithTheNextRun() {
    store("PT1M");
    delete();

    scheduler.deleteDue();
    assertThat(users.findById(seeker.getUserId())).isPresent();
    assertThat(sessions.findById(sessionId)).isPresent();
    verify(matrixSynapseService, never()).purgeRoom(ROOM);

    letTheWindowPass();
    scheduler.deleteDue();

    assertThat(users.findById(seeker.getUserId())).isEmpty();
    assertThat(sessions.findById(sessionId)).isEmpty();
    verify(matrixSynapseService).purgeRoom(ROOM);
  }

  @Test
  void immediatelyMeansTheNextRun() {
    store("PT0S");
    delete();

    scheduler.deleteDue();

    assertThat(users.findById(seeker.getUserId())).isEmpty();
    assertThat(sessions.findById(sessionId)).isEmpty();
  }

  @Test
  void aShorterSettingDoesNotPullARunningDeletionForward() {
    store("P7D");
    delete();
    store("PT0S");

    scheduler.deleteDue();

    assertThat(users.findById(seeker.getUserId())).isPresent();
    assertThat(sessions.findById(sessionId)).isPresent();
  }

  /**
   * The handover row points at the chat and the database refuses to delete a chat with one, so the
   * row has to go first; otherwise the account would stay for good.
   */
  @Test
  void anAccountWhoseChatWasHandedOverGoesToo() {
    var ownHandover = recordAHandover(sessionId);
    var someoneElsesHandover = recordAHandover(otherSessionId);
    store("PT0S");
    delete();

    scheduler.deleteDue();

    assertThat(handovers.findById(ownHandover)).isEmpty();
    assertThat(handovers.findById(someoneElsesHandover)).isPresent();
    assertThat(sessions.findById(otherSessionId)).isPresent();
    assertThat(sessions.findById(sessionId)).isEmpty();
    assertThat(users.findById(seeker.getUserId())).isEmpty();
    verify(workflowErrorMailService, never()).buildAndSendErrorMail(anyList());
  }

  private Long recordAHandover(Long chatId) {
    var colleague = consultants.findAll().iterator().next();
    return handovers
        .save(
            CaseHandoverRequest.builder()
                .session(sessions.findById(chatId).orElseThrow())
                .requesterConsultant(colleague)
                .reasonCode("ILLNESS")
                .reasonLabel("ILLNESS")
                .explanation("")
                .status(CaseHandoverRequest.Status.GRANTED)
                .accessType(CaseHandoverRequest.AccessType.CO_ACCESS)
                .clientConsentRequired(false)
                .clientConsent(CaseHandoverConsentMode.NONE)
                .policyAuthority("TENANT")
                .auditOutcome("GRANTED")
                .createdAt(LocalDateTime.now(ZoneOffset.UTC))
                .tenantId(1L)
                .build())
        .getId();
  }

  private void store(String window) {
    settings.save(new DeletionSetting(KEY, window, null, null));
  }

  private void delete() {
    var user = users.findById(seeker.getUserId()).orElseThrow();
    lifecycle.beginUserDeletion(user, user.getUserId());
    users.save(user);
  }

  private void letTheWindowPass() {
    var user = users.findById(seeker.getUserId()).orElseThrow();
    user.setDeletionReadOnlyUntil(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));
    users.save(user);
  }
}
