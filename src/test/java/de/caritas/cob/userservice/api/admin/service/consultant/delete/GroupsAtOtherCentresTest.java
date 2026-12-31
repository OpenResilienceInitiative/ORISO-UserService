package de.caritas.cob.userservice.api.admin.service.consultant.delete;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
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
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.picture.ConsultantPictureStore;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRow;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.chat.CircleTakeoverService;
import de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.service.deletionsettings.StaffCircleRule;
import de.caritas.cob.userservice.api.service.notification.CircleTakeoverNotificationService;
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
          transactions);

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
  void aCounsellorOfTheCentreTakesItOver_andTheTechnicalSessionMovesAlong(StaffCircleRule rule) {
    when(settings.circleRuleForStaffDeletion()).thenReturn(rule);
    atCentre(colleague);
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
    when(settings.circleRuleForStaffDeletion()).thenReturn(StaffCircleRule.ALWAYS_DELETE);

    assertThat(handOver()).isEmpty();

    assertThat(errors).isEmpty();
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
