package de.caritas.cob.userservice.api.admin.service.consultant.delete;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.agency.CentreTenants;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConversationType;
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
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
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
import de.caritas.cob.userservice.api.service.tenant.TenantDeletionFinishClient;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/** ORISO-Frontend#3066: a group at a centre of Träger 2, owned by a counsellor of Träger 1. */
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
  private final TenantDeletionFinishClient tenantDeletions = mock(TenantDeletionFinishClient.class);
  private final List<GroupChatParticipant> roster = new ArrayList<>();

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
          tenantDeletions);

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

  @Test
  void itIsKeptAndReported_When_nobodyOfTheCentreCanTakeItOver() {
    atCentre(consultant("ownTraeger", 1L));

    assertThat(handOver()).containsExactly(chat);

    verify(takeover, never()).takeOver(anyLong(), any(), anyString());
    assertThat(errors).extracting("identifier").containsExactly("3");
  }

  @Test
  void itIsKeptAndReported_When_theTakeoverFails() {
    atCentre(colleague);
    member(colleague, ParticipantRole.PARTICIPANT);
    when(takeover.takeOver(CHAT, leaving, "colleague"))
        .thenThrow(new IllegalStateException("Synapse down"));

    assertThat(handOver()).containsExactly(chat);

    assertThat(errors).hasSize(1);
  }

  @Test
  void itIsKeptAndReported_When_theCentreIsNotKnown() {
    when(centreTenants.of(any())).thenReturn(Map.of(CENTRE, CentreTenants.UNKNOWN));

    assertThat(handOver()).containsExactly(chat);

    assertThat(errors).hasSize(1);
  }

  @Test
  void itIsKeptAndReported_When_theCentresCannotBeLookedUp() {
    when(centreTenants.of(any())).thenThrow(new IllegalStateException("down"));

    assertThat(handOver()).containsExactly(chat);

    assertThat(errors).hasSize(1);
  }

  @Test
  void deleteWithAccountKeepsTodaysBehaviour() {
    alwaysDelete();
    when(tenantDeletions.findTenantsMarkedForDeletion()).thenReturn(List.of(9L));
    atCentre(colleague);
    member(colleague, ParticipantRole.PARTICIPANT);

    assertThat(handOver()).isEmpty();

    verify(takeover, never()).takeOver(anyLong(), any(), anyString());
    verify(centreTenants, never()).of(any());
    assertThat(errors).isEmpty();
  }

  /** An admin who deleted the account in the dialog chose to delete the groups. */
  @Test
  void aChoiceMadeInTheDeleteDialogIsNotQuestioned() {
    alwaysDelete();
    leaving.setDeletionImmediate(true);

    assertThat(handOver()).isEmpty();

    verify(tenantDeletions, never()).findTenantsMarkedForDeletion();
    assertThat(errors).isEmpty();
  }

  /** Deleting a whole Träger is no choice to delete the groups of another Träger's centre. */
  @Test
  void aTraegerDeletionHandsItOver_alsoUnderDeleteWithAccount() {
    alwaysDelete();
    when(tenantDeletions.findTenantsMarkedForDeletion()).thenReturn(List.of(1L));
    atCentre(colleague);
    member(colleague, ParticipantRole.PARTICIPANT);

    assertThat(handOver()).isEmpty();

    verify(takeover).takeOver(CHAT, leaving, "colleague");
    assertThat(errors).isEmpty();
  }

  @Test
  void aTraegerDeletionKeepsItUnderDeleteWithAccount_When_nobodyCanTakeItOver() {
    alwaysDelete();
    when(tenantDeletions.findTenantsMarkedForDeletion()).thenReturn(List.of(1L));

    assertThat(handOver()).containsExactly(chat);

    assertThat(errors).extracting("identifier").containsExactly("3");
  }

  /** Unknown whether the Träger goes: nothing of another Träger is deleted, nor given away. */
  @Test
  void itIsKeptAndReported_When_aTraegerDeletionCannotBeRuledOut() {
    alwaysDelete();
    when(tenantDeletions.findTenantsMarkedForDeletion())
        .thenThrow(new IllegalStateException("TenantService down"));
    atCentre(colleague);
    member(colleague, ParticipantRole.PARTICIPANT);

    assertThat(handOver()).containsExactly(chat);

    verify(takeover, never()).takeOver(anyLong(), any(), anyString());
    assertThat(errors).extracting("identifier").containsExactly("3");
  }

  @Test
  void aGroupOfTheOwnTraegerStillGoes_When_theTraegerIsDeletedUnderDeleteWithAccount() {
    alwaysDelete();
    when(tenantDeletions.findTenantsMarkedForDeletion()).thenReturn(List.of(1L));
    when(centreTenants.of(any())).thenReturn(Map.of(CENTRE, 1L));

    assertThat(handOver()).isEmpty();

    assertThat(errors).isEmpty();
  }

  @Test
  void underDeleteWithAccount_theTechnicalSessionStaysAtMarking_onlyWhileTheTraegerGoes() {
    alwaysDelete();
    var technical = technicalSession();

    when(tenantDeletions.findTenantsMarkedForDeletion()).thenReturn(List.of(1L));
    assertThat(groups.keepsTechnicalSession(technical, leaving)).isTrue();

    when(tenantDeletions.findTenantsMarkedForDeletion()).thenReturn(List.of());
    assertThat(groups.keepsTechnicalSession(technical, leaving)).isFalse();
  }

  private void alwaysDelete() {
    when(settings.circleRuleForStaffDeletion()).thenReturn(StaffCircleRule.ALWAYS_DELETE);
  }

  @Test
  void aGroupOfTheOwnTraegerGoesWithTheAccount() {
    when(centreTenants.of(any())).thenReturn(Map.of(CENTRE, 1L));

    assertThat(handOver()).isEmpty();

    assertThat(errors).isEmpty();
  }

  @Test
  void theTechnicalSessionStaysAtMarking_onlyForAGroupElsewhere() {
    var technical = technicalSession();

    assertThat(groups.keepsTechnicalSession(technical, leaving)).isTrue();

    when(centreTenants.of(any())).thenReturn(Map.of(CENTRE, 1L));
    assertThat(groups.keepsTechnicalSession(technical, leaving)).isFalse();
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
        .thenReturn(Optional.of(consultant));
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
