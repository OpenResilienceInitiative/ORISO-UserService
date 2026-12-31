package de.caritas.cob.userservice.api.admin.service.consultant.delete;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.agency.CentreTenants;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.DeletionAuditLog;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.picture.ConsultantPictureStore;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRow;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.DeletionAuditLogRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixLogScrubber;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.chat.CircleTakeoverService;
import de.caritas.cob.userservice.api.service.chat.GroupChatConsultantAccess;
import de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService;
import de.caritas.cob.userservice.api.service.chat.InternalGroupChatRecipientScope;
import de.caritas.cob.userservice.api.service.chat.InternalGroupChatRecipientScopeResolver;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.service.deletionsettings.StaffCircleRule;
import de.caritas.cob.userservice.api.service.notification.CircleTakeoverNotificationService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/** ORISO-Frontend#3066: a group at a centre of Träger 2, owned by a counsellor of Träger 1. */
@ExtendWith(OutputCaptureExtension.class)
class GroupsAtOtherCentresTest {

  private static final Long CHAT = 3L;
  private static final Long CENTRE = 7L;
  private static final String ROOM = "!group:oriso";

  private final ChatRepository chats = mock(ChatRepository.class);
  private final ChatAgencyRepository chatCentres = mock(ChatAgencyRepository.class);
  private final ConsultantAgencyRepository staff = mock(ConsultantAgencyRepository.class);
  private final GroupChatParticipantRepository rosters = mock(GroupChatParticipantRepository.class);
  private final SessionRepository sessions = mock(SessionRepository.class);
  private final UserRepository users = mock(UserRepository.class);
  private final CentreTenants centreTenants = mock(CentreTenants.class);
  private final DeletionSettingsService settings = mock(DeletionSettingsService.class);
  private final CircleTakeoverService takeover = mock(CircleTakeoverService.class);
  private final CircleTakeoverNotificationService notices =
      mock(CircleTakeoverNotificationService.class);
  private final GroupChatMatrixCleanupService cleanup = mock(GroupChatMatrixCleanupService.class);
  private final ConsultantPictureStore rows = mock(ConsultantPictureStore.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

  private final InternalGroupChatRecipientScopeResolver scopes =
      mock(InternalGroupChatRecipientScopeResolver.class);
  private final ConsultantRepository consultants = mock(ConsultantRepository.class);
  private final UserChatRepository adviceSeekers = mock(UserChatRepository.class);
  private final DeletionAuditLogRepository deletionLog = mock(DeletionAuditLogRepository.class);
  private final MatrixLogScrubber logScrubber = mock(MatrixLogScrubber.class);
  private final List<GroupChatParticipant> roster = new ArrayList<>();
  private final List<Consultant> members = new ArrayList<>();

  private final GroupsAtOtherCentres groups =
      new GroupsAtOtherCentres(
          chats,
          chatCentres,
          staff,
          rosters,
          sessions,
          users,
          centreTenants,
          settings,
          takeover,
          notices,
          cleanup,
          rows,
          transactions,
          new GroupChatConsultantAccess(rosters, scopes, new MembersOnlyChatAccess(chats, rosters)),
          consultants,
          new GoneCentreTies(consultants, staff, adviceSeekers, deletionLog),
          logScrubber);

  private final Consultant leaving = consultant("leaving", 1L);
  private final Consultant colleague = consultant("colleague", 2L);
  private final Chat chat = circle();
  private final List<DeletionWorkflowError> errors = new ArrayList<>();

  @BeforeEach
  void setUp() {
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
    lenient().when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    when(settings.circleRuleForStaffDeletion()).thenReturn(StaffCircleRule.TAKEOVER_PROPOSED);
    when(chatCentres.findAgencyIdsByChatIds(List.of(CHAT)))
        .thenReturn(List.of(new ChatAgencyRow(CHAT, CENTRE)));
    when(centreTenants.of(any())).thenReturn(Map.of(CENTRE, 2L));
    when(rows.lockActiveConsultant("colleague")).thenReturn(colleague);
    when(chats.findByIdForUpdate(CHAT)).thenReturn(Optional.of(chat));
    when(takeover.takeOver(CHAT, leaving, "colleague")).thenReturn(chat);
    lenient()
        .when(sessions.save(any()))
        .thenAnswer(
            call -> {
              Session session = call.getArgument(0);
              session.setId(99L);
              return session;
            });
    when(logScrubber.scrub(any()))
        .thenAnswer(call -> ((String) call.getArgument(0)).replace("@anna:oriso", "mx#1"));
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  @ParameterizedTest
  @EnumSource(
      value = StaffCircleRule.class,
      names = {"TAKEOVER_PROPOSED", "TAKEOVER_REQUIRED"})
  void aMemberOfTheCentreTakesItOver_andTheTechnicalSessionMovesAlong(StaffCircleRule rule) {
    when(settings.circleRuleForStaffDeletion()).thenReturn(rule);
    atCentre(colleague);
    member(colleague, ParticipantRole.PARTICIPANT);
    var technical = technicalSession();
    var systemUser = new User();
    systemUser.setUserId("group-chat-system-2");
    when(users.findByUserIdAndDeleteDateIsNull("group-chat-system-2"))
        .thenReturn(Optional.of(systemUser));

    assertThat(handOver()).isEmpty();

    verify(takeover).takeOver(CHAT, leaving, "colleague");
    verify(notices).notifyNewOwner(any(), anyString());
    assertThat(technical.getTenantId()).isEqualTo(2L);
    assertThat(technical.getUser()).isSameAs(systemUser);
    assertThat(technical.getConsultant()).isSameAs(colleague);
    assertThat(errors).isEmpty();
  }

  /**
   * It went when the owner was marked: before this version, or while nobody of another Träger took
   * part yet.
   */
  @Test
  void theNewOwnerGetsATechnicalSession_When_theFormerOneIsGone() {
    centreIsGone();
    member(colleague, ParticipantRole.PARTICIPANT);
    when(rosters.findBySeriesIdForUpdate(CHAT)).thenReturn(roster);
    chat.setConsultingTypeId(4);
    var systemUser = new User();
    systemUser.setUserId("group-chat-system-2");
    when(users.findByUserIdAndDeleteDateIsNull("group-chat-system-2"))
        .thenReturn(Optional.of(systemUser));

    assertThat(handOver()).isEmpty();

    var session = savedSession();
    assertThat(session.getMatrixRoomId()).isEqualTo(ROOM);
    assertThat(session.getConsultant()).isSameAs(colleague);
    assertThat(session.getTenantId()).isEqualTo(2L);
    assertThat(session.getUser()).isSameAs(systemUser);
    assertThat(session.getAgencyId()).isEqualTo(CENTRE);
    assertThat(session.getConsultingTypeId()).isEqualTo(4);
    assertThat(session.getConversationType()).isEqualTo(ConversationType.SELF_HELP);
    assertThat(session.getStatus()).isEqualTo(Session.SessionStatus.IN_PROGRESS);
    assertThat(session.isTeamSession()).isTrue();
    assertThat(roster).extracting(GroupChatParticipant::getChatId).containsExactly(99L);
    assertThat(errors).isEmpty();
  }

  /** The colleagues of its centre find the group there. */
  @Test
  void aNewTechnicalSessionIsAtTheCentreOfTheNewOwnersTraeger() {
    when(chatCentres.findAgencyIdsByChatIds(List.of(CHAT)))
        .thenReturn(List.of(new ChatAgencyRow(CHAT, CENTRE), new ChatAgencyRow(CHAT, 8L)));
    when(centreTenants.of(any())).thenReturn(Map.of(CENTRE, 1L, 8L, 2L));
    member(colleague, ParticipantRole.PARTICIPANT);

    assertThat(handOver()).isEmpty();

    assertThat(savedSession().getAgencyId()).isEqualTo(8L);
  }

  @Test
  void itIsKeptAndReported_When_nobodyOfTheCentreCanTakeItOver() {
    atCentre(consultant("ownTraeger", 1L));

    assertThat(handOver()).containsExactly(chat);

    verify(takeover, never()).takeOver(anyLong(), any(), anyString());
    assertThat(errors).extracting("identifier").containsExactly("3");
    assertThat(reason()).contains("nobody eligible");
  }

  @Test
  void itIsKeptAndReported_When_theTakeoverFails(CapturedOutput output) {
    atCentre(colleague);
    member(colleague, ParticipantRole.PARTICIPANT);
    when(takeover.takeOver(CHAT, leaving, "colleague"))
        .thenThrow(new IllegalStateException("Synapse refused @anna:oriso"));

    assertThat(handOver()).containsExactly(chat);

    assertThat(reason()).contains("handing it over failed");
    // The log says why, without the Matrix account, which names a person.
    assertThat(output).contains("Synapse refused mx#1").doesNotContain("@anna:oriso");
  }

  @Test
  void itIsKeptAndReported_When_theCentresCannotBeLookedUp(CapturedOutput output) {
    when(centreTenants.of(any())).thenThrow(new IllegalStateException("AgencyService down"));

    assertThat(handOver()).containsExactly(chat);

    assertThat(reason()).contains("Unable to look up the centres");
    assertThat(output).contains("AgencyService down");
  }

  /** The Träger's deletion waited for ever for somebody to take such a group over. */
  @ParameterizedTest
  @EnumSource(StaffCircleRule.class)
  void aGroupWhoseCentreIsGoneGoesWithItsOwner_When_nobodyOfAnotherTraegerBelongsToIt(
      StaffCircleRule rule) {
    when(settings.circleRuleForStaffDeletion()).thenReturn(rule);
    goesWithItsUnit();
    centreIsGone();
    member(consultant("own-colleague", 1L), ParticipantRole.PARTICIPANT);
    when(adviceSeekers.findTenantIdsOfAdviceSeekers(CHAT)).thenReturn(Set.of(1L));

    assertThat(handOver()).isEmpty();

    verify(takeover, never()).takeOver(anyLong(), any(), anyString());
    assertThat(errors).isEmpty();
  }

  @Test
  void aGroupWhoseCentreIsGoneGoesToAMemberFromAnotherTraeger() {
    centreIsGone();
    member(consultant("own-colleague", 1L), ParticipantRole.CO_MODERATOR);
    member(colleague, ParticipantRole.PARTICIPANT);

    assertThat(handOver()).isEmpty();

    verify(takeover).takeOver(CHAT, leaving, "colleague");
    assertThat(errors).isEmpty();
  }

  @Test
  void aGroupWhoseCentreIsGoneStays_whileAMemberOfAnotherTraegerCannotTakeItOver(
      CapturedOutput output) {
    centreIsGone();
    onRecordAsCentreOf(1L);
    colleague.setDeleteDate(LocalDateTime.now());
    member(colleague, ParticipantRole.PARTICIPANT);

    assertThat(handOver()).containsExactly(chat);

    assertThat(reason()).contains("its centre is gone");
    assertThat(output).contains("Group chat 3 stays with counsellor leaving");
  }

  /** Two owners who both go must not wait for each other. */
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aMemberWhoseOwnDeletionIsFinalDoesNotHoldAGroupWithoutCentre(boolean deletedAtOnce) {
    centreIsGone();
    colleague.setDeleteDate(LocalDateTime.now());
    colleague.setDeletionImmediate(deletedAtOnce);
    colleague.setDeletionLifecycleState(
        deletedAtOnce
            ? DeletionLifecycleState.PENDING_DELETION
            : DeletionLifecycleState.HARD_DELETE_PARTIAL_FAILURE);
    member(colleague, ParticipantRole.PARTICIPANT);

    assertThat(handOver()).isEmpty();

    assertThat(errors).isEmpty();
  }

  /** Not proven to be the own Träger's, so nothing is destroyed, and the log says what helps. */
  @Test
  void aGroupWhoseCentreIsNotOnRecordStays_whileAdviceSeekersOfAnotherTraegerTakePart(
      CapturedOutput output) {
    centreIsGone();
    when(adviceSeekers.findTenantIdsOfAdviceSeekers(CHAT)).thenReturn(Set.of(1L, 2L));

    assertThat(handOver()).containsExactly(chat);
    assertThat(reason()).contains("not on record");
    assertThat(output)
        .contains("POST /users/deletion-audit-logs")
        .contains("tenantId 1")
        // The centre's deletion would mark other Träger's accounts, so it is not offered.
        .doesNotContain("/useradmin/agencies/");

    // Contradicting entries prove nothing.
    onRecordAsCentreOf(1L, 2L);
    assertThat(handOver()).containsExactly(chat);

    onRecordAsCentreOf(1L);
    assertThat(handOver()).isEmpty();
  }

  /** AgencyService may merely not show the centre: its own counsellors still work there. */
  @Test
  void aGroupStays_When_counsellorsOfAnotherTraegerStillWorkAtTheUnknownCentre() {
    centreIsGone();
    atCentre(colleague);

    assertThat(handOver()).containsExactly(chat);
    assertThat(reason()).contains("not on record");

    onRecordAsCentreOf(1L);
    assertThat(handOver()).isEmpty();
  }

  @Test
  void aGroupAtAnExistingAndAGoneCentreGoesToACounsellorOfTheExistingOne() {
    atAnExistingAndAGoneCentre(2L);
    member(colleague, ParticipantRole.PARTICIPANT);

    assertThat(handOver()).isEmpty();

    verify(takeover).takeOver(CHAT, leaving, "colleague");
    verify(deletionLog, never()).findByTargetTypeAndTargetIdIn(any(), any());
  }

  /** The gone centre settles nothing while another Träger's centre still exists. */
  @Test
  void aGroupAtAnExistingAndAGoneCentreStays_When_nobodyOfTheExistingOneCanTakeItOver() {
    atAnExistingAndAGoneCentre(2L);

    assertThat(handOver()).containsExactly(chat);

    assertThat(reason()).contains("nobody eligible");
    verify(deletionLog, never()).findByTargetTypeAndTargetIdIn(any(), any());
  }

  @Test
  void aGroupAtAnOwnAndAGoneCentreGoes_When_nobodyOfAnotherTraegerBelongsToIt() {
    atAnExistingAndAGoneCentre(1L);

    assertThat(handOver()).isEmpty();

    assertThat(errors).isEmpty();
  }

  @Test
  void aGroupAtAnOwnAndAGoneCentreStays_untilTheGoneOneIsOnRecord(CapturedOutput output) {
    atAnExistingAndAGoneCentre(1L);
    when(adviceSeekers.findTenantIdsOfAdviceSeekers(CHAT)).thenReturn(Set.of(2L));

    assertThat(handOver()).containsExactly(chat);

    assertThat(reason()).contains("not on record");
    assertThat(output).contains("does not return its centres [8]");

    // Only the gone centre needs an entry; the existing one answers for itself.
    when(deletionLog.findByTargetTypeAndTargetIdIn(DeletionAuditTargetType.AGENCY, List.of("8")))
        .thenReturn(List.of(DeletionAuditLog.builder().targetId("8").tenantId(1L).build()));
    assertThat(handOver()).isEmpty();
  }

  @Test
  void theReasonsForKeepingAGroupDiffer() {
    var reasons = new ArrayList<String>();
    handOver();
    reasons.add(reason());
    centreIsGone();
    when(adviceSeekers.findTenantIdsOfAdviceSeekers(CHAT)).thenReturn(Set.of(2L));
    handOver();
    reasons.add(reason());
    when(centreTenants.of(any())).thenThrow(new IllegalStateException("down"));
    handOver();
    reasons.add(reason());

    assertThat(reasons).doesNotHaveDuplicates().hasSize(3);
  }

  /** One counsellor's deletion under "delete with account" takes the groups along. */
  @Test
  void deleteWithAccountKeepsTodaysBehaviour() {
    alwaysDelete();
    leaving.setHandOverGroupsElsewhere(groups.decide("leaving", false).handsOver());
    atCentre(colleague);
    member(colleague, ParticipantRole.PARTICIPANT);

    assertThat(handOver()).isEmpty();

    verify(takeover, never()).takeOver(anyLong(), any(), anyString());
    verify(centreTenants, never()).of(any());
    assertThat(errors).isEmpty();
  }

  /** Marked before the decision was recorded, by an admin who chose in the dialog. */
  @Test
  void aChoiceMadeInTheDeleteDialogIsNotQuestioned() {
    alwaysDelete();
    leaving.setDeletionImmediate(true);

    assertThat(handOver()).isEmpty();

    assertThat(errors).isEmpty();
  }

  /** Nothing says whether the account went on its own: the group is not destroyed. */
  @Test
  void anAccountMarkedBeforeTheDecisionWasRecordedHandsItsGroupsOver() {
    alwaysDelete();
    atCentre(colleague);
    member(colleague, ParticipantRole.PARTICIPANT);

    assertThat(handOver()).isEmpty();

    verify(takeover).takeOver(CHAT, leaving, "colleague");
  }

  /** Deleting a Träger or a centre is no choice to delete the groups of another Träger. */
  @Test
  void anAccountThatGoesWithItsUnitHandsItOver_alsoUnderDeleteWithAccount() {
    alwaysDelete();
    goesWithItsUnit();
    atCentre(colleague);
    member(colleague, ParticipantRole.PARTICIPANT);

    assertThat(handOver()).isEmpty();

    verify(takeover).takeOver(CHAT, leaving, "colleague");
    assertThat(errors).isEmpty();
  }

  @Test
  void anAccountThatGoesWithItsUnitKeepsIt_When_nobodyCanTakeItOver() {
    alwaysDelete();
    goesWithItsUnit();

    assertThat(handOver()).containsExactly(chat);

    assertThat(errors).extracting("identifier").containsExactly("3");
  }

  @Test
  void aGroupOfTheOwnTraegerStillGoes_When_theUnitIsDeletedUnderDeleteWithAccount() {
    alwaysDelete();
    goesWithItsUnit();
    when(centreTenants.of(any())).thenReturn(Map.of(CENTRE, 1L));

    assertThat(handOver()).isEmpty();

    assertThat(errors).isEmpty();
  }

  /** The setting may change between the marking and the hard deletion; the decision does not. */
  @Test
  void theDecisionTakenAtMarkingStands_When_theSettingChangesLater() {
    ownsTheChat();
    alwaysDelete();
    leaving.setHandOverGroupsElsewhere(groups.decide("leaving", false).handsOver());
    when(settings.circleRuleForStaffDeletion()).thenReturn(StaffCircleRule.TAKEOVER_PROPOSED);

    assertThat(handOver()).isEmpty();

    verify(takeover, never()).takeOver(anyLong(), any(), anyString());
    assertThat(errors).isEmpty();
  }

  @Test
  void underDeleteWithAccount_theTechnicalSessionStaysAtMarking_onlyWhenTheUnitGoes() {
    alwaysDelete();
    ownsTheChat();
    var technical = technicalSession();

    assertThat(groups.keepsTechnicalSession(technical, leaving, groups.decide("leaving", true)))
        .isTrue();
    assertThat(groups.keepsTechnicalSession(technical, leaving, groups.decide("leaving", false)))
        .isFalse();
  }

  private void alwaysDelete() {
    when(settings.circleRuleForStaffDeletion()).thenReturn(StaffCircleRule.ALWAYS_DELETE);
  }

  /** Marked together with its centre or Träger. */
  private void goesWithItsUnit() {
    leaving.setHandOverGroupsElsewhere(groups.decide("leaving", true).handsOver());
  }

  private void ownsTheChat() {
    when(chats.findByChatOwnerId("leaving")).thenReturn(List.of(chat));
  }

  private void centreIsGone() {
    when(centreTenants.of(any())).thenReturn(Map.of(CENTRE, CentreTenants.UNKNOWN));
  }

  private void atAnExistingAndAGoneCentre(long tenantOfTheExisting) {
    when(chatCentres.findAgencyIdsByChatIds(List.of(CHAT)))
        .thenReturn(List.of(new ChatAgencyRow(CHAT, CENTRE), new ChatAgencyRow(CHAT, 8L)));
    when(centreTenants.of(any()))
        .thenReturn(Map.of(CENTRE, tenantOfTheExisting, 8L, CentreTenants.UNKNOWN));
  }

  private void onRecordAsCentreOf(Long... tenants) {
    when(deletionLog.findByTargetTypeAndTargetIdIn(DeletionAuditTargetType.AGENCY, List.of("7")))
        .thenReturn(
            java.util.Arrays.stream(tenants)
                .map(tenant -> DeletionAuditLog.builder().targetId("7").tenantId(tenant).build())
                .toList());
  }

  private String reason() {
    return errors.getLast().getReason();
  }

  @Test
  void aGroupOfTheOwnTraegerGoesWithTheAccount() {
    when(centreTenants.of(any())).thenReturn(Map.of(CENTRE, 1L));

    assertThat(handOver()).isEmpty();

    assertThat(errors).isEmpty();
  }

  @Test
  void theTechnicalSessionStaysAtMarking_onlyForAGroupElsewhere() {
    ownsTheChat();
    var technical = technicalSession();

    assertThat(groups.keepsTechnicalSession(technical, leaving, groups.decide("leaving", true)))
        .isTrue();

    when(centreTenants.of(any())).thenReturn(Map.of(CENTRE, 1L));
    assertThat(groups.keepsTechnicalSession(technical, leaving, groups.decide("leaving", true)))
        .isFalse();
  }

  /**
   * The centre is the owner's own when the account is marked, and purged before the account goes: a
   * member from another Träger then gets the group, and needs its technical session.
   */
  @Test
  void theTechnicalSessionOfAnOwnGroupStaysAtMarking_When_aMemberOfAnotherTraegerMayGetItLater() {
    ownsTheChat();
    var technical = technicalSession();
    when(centreTenants.of(any())).thenReturn(Map.of(CENTRE, 1L));
    member(consultant("own-colleague", 1L), ParticipantRole.CO_MODERATOR);
    assertThat(groups.keepsTechnicalSession(technical, leaving, groups.decide("leaving", true)))
        .isFalse();

    member(colleague, ParticipantRole.PARTICIPANT);
    assertThat(groups.keepsTechnicalSession(technical, leaving, groups.decide("leaving", true)))
        .isTrue();

    var systemUser = new User();
    systemUser.setUserId("group-chat-system-2");
    when(users.findByUserIdAndDeleteDateIsNull("group-chat-system-2"))
        .thenReturn(Optional.of(systemUser));
    centreIsGone();
    assertThat(handOver()).isEmpty();
    verify(takeover).takeOver(CHAT, leaving, "colleague");
    assertThat(technical.getConsultant()).isSameAs(colleague);
    assertThat(technical.getTenantId()).isEqualTo(2L);
  }

  /** A Träger admin may delete a centre too, and does not see another Träger's counsellors. */
  @Test
  void membersOfAnotherTraegerCountAtMarking_When_aTraegerAdminDeletesTheCentre() {
    TenantContext.setCurrentTenant(1L);
    ownsTheChat();
    when(centreTenants.of(any())).thenReturn(Map.of(CENTRE, 1L));
    member(colleague, ParticipantRole.PARTICIPANT);
    when(consultants.findAllById(any()))
        .thenAnswer(call -> TenantContext.isTechnicalOrSuperAdminContext() ? members : List.of());

    assertThat(groups.decide("leaving", true).ownGroups()).isEmpty();
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(1L);
  }

  /** The case of a private chat already goes to a remaining participant when it is marked. */
  @Test
  void aPrivateOwnChatIsNotHeldForItsMembersOfAnotherTraeger() {
    ownsTheChat();
    chat.setMembersOnly(true);
    when(centreTenants.of(any())).thenReturn(Map.of(CENTRE, 1L));
    member(colleague, ParticipantRole.PARTICIPANT);

    assertThat(groups.decide("leaving", true).ownGroups()).containsExactly(CHAT);
  }

  /** No centre of another Träger, so no takeover: the session goes with the marking, as before. */
  @Test
  void theTechnicalSessionOfAGroupWithoutCentreGoesAtMarking() {
    ownsTheChat();
    when(chatCentres.findAgencyIdsByChatIds(List.of(CHAT))).thenReturn(List.of());

    assertThat(
            groups.keepsTechnicalSession(
                technicalSession(), leaving, groups.decide("leaving", true)))
        .isFalse();
  }

  @Test
  void inDoubtTheTechnicalSessionStaysAtMarking(CapturedOutput output) {
    ownsTheChat();
    var technical = technicalSession();
    when(centreTenants.of(any())).thenThrow(new IllegalStateException("AgencyService down"));

    assertThat(groups.keepsTechnicalSession(technical, leaving, groups.decide("leaving", true)))
        .isTrue();
    assertThat(output).contains("AgencyService down");

    // Created between the question and the lock: nothing was asked about it.
    when(chats.findByChatOwnerId("leaving")).thenReturn(List.of());
    assertThat(groups.keepsTechnicalSession(technical, leaving, groups.decide("leaving", true)))
        .isTrue();
  }

  /** The answer is asked for before the row is locked, and once for all groups of the account. */
  @Test
  void theCentresOfAllGroupsAreAskedForOnce() {
    var second = circle();
    second.setId(4L);
    when(chats.findByChatOwnerId("leaving")).thenReturn(List.of(chat, second));
    when(chatCentres.findAgencyIdsByChatIds(List.of(CHAT, 4L)))
        .thenReturn(List.of(new ChatAgencyRow(CHAT, CENTRE), new ChatAgencyRow(4L, 8L)));
    when(centreTenants.of(any())).thenReturn(Map.of(CENTRE, 2L, 8L, 1L));

    var decision = groups.decide("leaving", true);

    assertThat(decision.ownGroups()).containsExactly(4L);
    groups.keepsTechnicalSession(technicalSession(), leaving, decision);
    verify(centreTenants, times(1)).of(any());
  }

  @Test
  void aCounsellorOfTheCentreWhomThePlatformRuleRefusesDoesNotGetIt() {
    atCentre(colleague);

    assertThat(handOver()).containsExactly(chat);

    verify(takeover, never()).takeOver(anyLong(), any(), anyString());
    assertThat(errors).hasSize(1);
  }

  /** Admitted when the candidates were chosen, no longer when the chat is locked. */
  @Test
  void aCounsellorWhoLostAccessBeforeTheLockDoesNotGetTheGroup() {
    atCentre(colleague);
    member(colleague, ParticipantRole.PARTICIPANT);
    var removed = new java.util.concurrent.atomic.AtomicBoolean();
    var row = rosters.findBySeriesIdAndConsultantId(CHAT, "colleague");
    when(rosters.findBySeriesIdAndConsultantId(CHAT, "colleague"))
        .thenAnswer(call -> removed.get() ? Optional.empty() : row);
    when(rows.lockActiveConsultant("colleague"))
        .thenAnswer(
            call -> {
              removed.set(true);
              return colleague;
            });

    assertThat(handOver()).containsExactly(chat);

    verify(rows).lockActiveConsultant("colleague");
    verify(takeover, never()).takeOver(anyLong(), any(), anyString());
    assertThat(errors).hasSize(1);
  }

  /** Active when the candidates were chosen, paused by an admin before the row was locked. */
  @Test
  void aCounsellorPausedBeforeTheLockDoesNotGetTheGroup_theNextOneDoes() {
    var second = consultant("second", 2L);
    member(colleague, ParticipantRole.CO_MODERATOR);
    member(second, ParticipantRole.PARTICIPANT);
    var paused = consultant("colleague", 2L);
    paused.setManagedPaused(true);
    when(rows.lockActiveConsultant("colleague")).thenReturn(paused);
    when(rows.lockActiveConsultant("second")).thenReturn(second);
    when(takeover.takeOver(CHAT, leaving, "second")).thenReturn(chat);

    assertThat(handOver()).isEmpty();

    verify(rows).lockActiveConsultant("colleague");
    verify(takeover, never()).takeOver(CHAT, leaving, "colleague");
    verify(takeover).takeOver(CHAT, leaving, "second");
  }

  @Test
  void aPrivateChatGoesOnlyToOneOfItsMembers() {
    chat.setConversationType(ConversationType.INTERNAL_GROUP);
    chat.setMembersOnly(true);
    var member = consultant("member", 2L);
    atCentre(colleague);
    member(member, ParticipantRole.PARTICIPANT);
    when(rows.lockActiveConsultant("member")).thenReturn(member);
    when(takeover.takeOver(CHAT, leaving, "member")).thenReturn(chat);

    assertThat(handOver()).isEmpty();

    verify(takeover).takeOver(CHAT, leaving, "member");
    verify(takeover, never()).takeOver(CHAT, leaving, "colleague");
    // Its case is closed or passed on when the owner is marked, and is not reopened here.
    verify(sessions, never()).save(any());
  }

  /** Leads before other members, members before counsellors the Träger's scope admits. */
  @Test
  void candidatesAreTriedMembersFirst() {
    platformWideTeamChat();
    atCentre(consultant("a-nonmember", 2L));
    member(consultant("b-participant", 2L), ParticipantRole.PARTICIPANT);
    member(consultant("c-lead", 2L), ParticipantRole.CO_MODERATOR);
    for (var id : List.of("a-nonmember", "b-participant", "c-lead")) {
      var candidate = consultant(id, 2L);
      when(rows.lockActiveConsultant(id)).thenReturn(candidate);
      when(takeover.takeOver(CHAT, leaving, id)).thenThrow(new IllegalStateException("refused"));
    }

    assertThat(handOver()).containsExactly(chat);

    var order = inOrder(takeover);
    order.verify(takeover).takeOver(CHAT, leaving, "c-lead");
    order.verify(takeover).takeOver(CHAT, leaving, "b-participant");
    order.verify(takeover).takeOver(CHAT, leaving, "a-nonmember");
  }

  @Test
  void anInfrastructureFailureEndsTheAttempts() {
    member(colleague, ParticipantRole.CO_MODERATOR);
    member(consultant("second", 2L), ParticipantRole.PARTICIPANT);
    atCentre(colleague);
    when(takeover.takeOver(CHAT, leaving, "colleague"))
        .thenThrow(new QueryTimeoutException("database"));

    assertThat(handOver()).containsExactly(chat);

    verify(takeover, never()).takeOver(CHAT, leaving, "second");
    assertThat(errors).hasSize(1);
  }

  @Test
  void aRunThatLostItsLeaseHandsNothingOverAndKeepsTheChat() {
    member(colleague, ParticipantRole.PARTICIPANT);
    atCentre(colleague);

    assertThat(groups.handOverOrKeep(List.of(chat), leaving, () -> false, errors))
        .containsExactly(chat);

    verify(takeover, never()).takeOver(anyLong(), any(), anyString());
    assertThat(errors).isEmpty();
  }

  @Test
  void itIsKept_When_theRosterCannotBeRead() {
    when(rosters.findBySeriesIdInOrderById(List.of(CHAT)))
        .thenThrow(new IllegalStateException("down"));

    assertThat(handOver()).containsExactly(chat);

    assertThat(errors).hasSize(1);
  }

  private Session savedSession() {
    var saved = ArgumentCaptor.forClass(Session.class);
    verify(sessions).save(saved.capture());
    return saved.getValue();
  }

  private void platformWideTeamChat() {
    chat.setConversationType(ConversationType.INTERNAL_GROUP);
    when(scopes.resolve(any())).thenReturn(InternalGroupChatRecipientScope.PLATFORM);
  }

  private void member(Consultant consultant, ParticipantRole role) {
    var row =
        GroupChatParticipant.builder()
            .chatId(1L)
            .seriesId(CHAT)
            .consultantId(consultant.getId())
            .role(role)
            .build();
    roster.add(row);
    lenient().when(rosters.findBySeriesIdInOrderById(List.of(CHAT))).thenReturn(roster);
    lenient()
        .when(rosters.findBySeriesIdAndConsultantId(CHAT, consultant.getId()))
        .thenReturn(Optional.of(row));
    lenient()
        .when(consultants.findByIdAndDeleteDateIsNull(consultant.getId()))
        .thenReturn(
            consultant.getDeleteDate() == null ? Optional.of(consultant) : Optional.empty());
    members.add(consultant);
    lenient().when(consultants.findAllById(any())).thenReturn(members);
  }

  private List<Chat> handOver() {
    return groups.handOverOrKeep(List.of(chat), leaving, () -> true, errors);
  }

  private void atCentre(Consultant consultant) {
    var relation = new ConsultantAgency();
    relation.setConsultant(consultant);
    relation.setAgencyId(CENTRE);
    when(staff.findByAgencyIdInAndDeleteDateIsNull(any())).thenReturn(List.of(relation));
  }

  private Session technicalSession() {
    var user = new User();
    user.setUserId("group-chat-system-1");
    var session = new Session();
    session.setUser(user);
    session.setTenantId(1L);
    session.setMatrixRoomId(ROOM);
    when(sessions.findByMatrixRoomId(ROOM)).thenReturn(Optional.of(session));
    when(chats.findByMatrixRoomId(ROOM)).thenReturn(Optional.of(chat));
    return session;
  }

  private static Consultant consultant(String id, long tenantId) {
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setTenantId(tenantId);
    return consultant;
  }

  private Chat circle() {
    var circle = new Chat();
    circle.setId(CHAT);
    circle.setChatOwner(leaving);
    circle.setConversationType(ConversationType.SELF_HELP);
    circle.setMatrixRoomId(ROOM);
    return circle;
  }
}
