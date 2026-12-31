package de.caritas.cob.userservice.api.admin.service.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.admin.service.agency.CentreTenants;
import de.caritas.cob.userservice.api.config.JpaAuditingConfiguration;
import de.caritas.cob.userservice.api.facade.AssignChatFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserAgency;
import de.caritas.cob.userservice.api.model.UserChat;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.IdentityTenantUpdater;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserAgencyRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.ChatService;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.chat.GroupCounsellingDpaPolicy;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.notification.GroupAppointmentSeriesEventProducer;
import de.caritas.cob.userservice.api.service.user.UserService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Which account survives the deletion of its Träger, with committed transactions (#3066). */
@DataJpaTest
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
  JpaAuditingConfiguration.class,
  AdviceSeekerTenantMove.class,
  CentreTenants.class,
  AssignChatFacade.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AdviceSeekerTenantMoveIT {

  private static final long DELETED = 990_201L;
  private static final long OTHER = 990_202L;
  private static final long NEWEST = 990_203L;
  private static final LocalDateTime LONG_AGO = LocalDateTime.of(2026, 1, 1, 10, 0);

  @Autowired private AdviceSeekerTenantMove move;
  @Autowired private UserRepository users;
  @Autowired private SessionRepository sessions;
  @Autowired private UserAgencyRepository memberships;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private AssignChatFacade joining;
  @Autowired private ChatRepository chats;
  @Autowired private UserChatRepository participations;

  @MockitoBean private AgencyService agencies;
  @MockitoBean private IdentityTenantUpdater identity;
  @MockitoBean private ChatService chatService;
  @MockitoBean private UserService userService;
  @MockitoBean private GroupCounsellingDpaPolicy dpaPolicy;
  @MockitoBean private GroupAppointmentSeriesEventProducer appointmentEvents;
  @MockitoBean private MembersOnlyChatAccess membersOnlyChatAccess;
  @TestBean private Clock clock;

  static Clock clock() {
    return Clock.systemUTC();
  }

  private final List<String> createdUsers = new ArrayList<>();
  private final List<Long> createdSessions = new ArrayList<>();
  private final List<Long> createdGroups = new ArrayList<>();
  private final Map<Long, Long> centres = new HashMap<>();
  private String groupOwner;
  private Long tenantOfGroupOwner;

  @AfterEach
  void cleanUp() {
    createdGroups.forEach(id -> jdbc.update("DELETE FROM user_chat WHERE chat_id = ?", id));
    createdGroups.forEach(id -> jdbc.update("DELETE FROM chat_agency WHERE chat_id = ?", id));
    createdGroups.forEach(id -> jdbc.update("DELETE FROM chat WHERE id = ?", id));
    if (groupOwner != null) {
      jdbc.update(
          "UPDATE consultant SET tenant_id = ? WHERE consultant_id = ?",
          tenantOfGroupOwner,
          groupOwner);
    }
    sessions.deleteAllById(createdSessions);
    memberships.deleteAll(memberships.findByUserUserIdIn(createdUsers));
    users.deleteAllById(createdUsers);
  }

  @Test
  void onlyTheConversationsOfTheDeletedTraegerGo_andTheAccountMovesToTheNewestOther() {
    var anna = adviceSeeker();
    var here = session(anna, DELETED, LONG_AGO.plusDays(9));
    var older = session(anna, OTHER, LONG_AGO);
    var newest = session(anna, NEWEST, LONG_AGO.plusDays(5));
    var ben = adviceSeeker();
    var bens = session(ben, DELETED, LONG_AGO);

    assertThat(move.moveAwayFrom(anna, DELETED)).isTrue();

    assertThat(tenantOf(anna)).isEqualTo(NEWEST);
    assertThat(users.findById(anna).orElseThrow().getDeleteDate()).isNull();
    assertThat(isMarked(here)).isTrue();
    // The new Träger gets the account, not the old conversation.
    assertThat(sessions.findById(here).orElseThrow().getTenantId()).isEqualTo(DELETED);
    assertThat(isMarked(older)).isFalse();
    assertThat(isMarked(newest)).isFalse();
    assertThat(sessions.findById(older).orElseThrow().getTenantId()).isEqualTo(OTHER);
    assertThat(sessions.findById(newest).orElseThrow().getTenantId()).isEqualTo(NEWEST);
    verify(identity).updateTenant(anna, NEWEST);
    // Somebody else at the same Träger is not touched.
    assertThat(isMarked(bens)).isFalse();
    assertThat(tenantOf(ben)).isEqualTo(DELETED);
  }

  @Test
  void anAccountNobodyElseCounselsIsLeftToTheDeletion() {
    var anna = adviceSeeker();
    var here = session(anna, DELETED, LONG_AGO);
    var gone = session(anna, OTHER, LONG_AGO);
    jdbc.update("UPDATE session SET delete_date = ? WHERE id = ?", LONG_AGO, gone);

    assertThat(move.moveAwayFrom(anna, DELETED)).isFalse();

    assertThat(tenantOf(anna)).isEqualTo(DELETED);
    assertThat(isMarked(here)).isFalse();
    verify(identity, never()).updateTenant(anyString(), anyLong());
  }

  @Test
  void belongingToACentreOfAnotherTraegerIsEnough() {
    var anna = adviceSeeker();
    belongTo(anna, 990_721L);
    when(agencies.getAgenciesWithoutCaching(List.of(990_721L)))
        .thenReturn(List.of(new AgencyDTO().id(990_721L).tenantId(OTHER)));

    assertThat(move.moveAwayFrom(anna, DELETED)).isTrue();

    assertThat(tenantOf(anna)).isEqualTo(OTHER);
  }

  /** The centre was deleted while the Träger of the centres was being looked up. */
  @Test
  void aMembershipThatEndedMeanwhileIsNoReasonToMoveThere() {
    var anna = adviceSeeker();
    var membership = belongTo(anna, 990_721L);
    when(agencies.getAgenciesWithoutCaching(List.of(990_721L)))
        .thenAnswer(
            call -> {
              memberships.deleteById(membership);
              return List.of(new AgencyDTO().id(990_721L).tenantId(OTHER));
            });

    assertThat(move.moveAwayFrom(anna, DELETED)).isFalse();

    assertThat(tenantOf(anna)).isEqualTo(DELETED);
    verify(identity, never()).updateTenant(anyString(), anyLong());
  }

  /** Its Träger is not known yet, so the account must not be left to the deletion. */
  @Test
  void aMembershipThatBeganMeanwhileIsLeftToTheNextRun() {
    var anna = adviceSeeker();
    belongTo(anna, 990_721L);
    when(agencies.getAgenciesWithoutCaching(List.of(990_721L)))
        .thenAnswer(
            call -> {
              belongTo(anna, 990_722L);
              return List.of(new AgencyDTO().id(990_721L).tenantId(DELETED));
            });

    assertThatThrownBy(() -> move.moveAwayFrom(anna, DELETED))
        .isInstanceOf(IllegalStateException.class);

    assertThat(tenantOf(anna)).isEqualTo(DELETED);
  }

  /** The other run finished between the rollback and the repair: its result stands. */
  @Test
  void theIdentityProviderFollowsAnotherRunThatMovedTheAccountMeanwhile() {
    var anna = adviceSeeker();
    session(anna, OTHER, LONG_AGO);
    doAnswer(
            call -> {
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                      CompletableFuture.runAsync(
                              () ->
                                  jdbc.update(
                                      "UPDATE user SET tenant_id = ? WHERE user_id = ?",
                                      NEWEST,
                                      anna))
                          .join();
                    }
                  });
              throw new IllegalStateException("timeout");
            })
        .doNothing()
        .when(identity)
        .updateTenant(any(), any());

    assertThatThrownBy(() -> move.moveAwayFrom(anna, DELETED))
        .isInstanceOf(IllegalStateException.class);

    var order = inOrder(identity);
    order.verify(identity).updateTenant(anna, OTHER);
    order.verify(identity).updateTenant(anna, NEWEST);
    order.verifyNoMoreInteractions();
  }

  /** AgencyService answers 404, so nothing is known about the centre: not "nothing elsewhere". */
  @Test
  void aCentreAgencyServiceDoesNotReturnIsAFailure_notNothingElsewhere() {
    var anna = adviceSeeker();
    var here = session(anna, DELETED, LONG_AGO);
    belongTo(anna, 990_721L);
    when(agencies.getAgenciesWithoutCaching(List.of(990_721L))).thenReturn(List.of());

    assertThatThrownBy(() -> move.moveAwayFrom(anna, DELETED))
        .isInstanceOf(IllegalStateException.class);

    assertThat(tenantOf(anna)).isEqualTo(DELETED);
    assertThat(users.findById(anna).orElseThrow().getDeleteDate()).isNull();
    assertThat(isMarked(here)).isFalse();
    verify(identity, never()).updateTenant(anyString(), anyLong());
  }

  @Test
  void aConversationWithoutATraegerCountsForTraegerOne() {
    var anna = adviceSeeker();
    var legacy = session(anna, OTHER, LONG_AGO);
    jdbc.update("UPDATE session SET tenant_id = NULL WHERE id = ?", legacy);

    assertThat(move.moveAwayFrom(anna, DELETED)).isTrue();

    assertThat(tenantOf(anna)).isEqualTo(1L);
  }

  @Test
  void anAccountAnotherRunAlreadyMovedStays() {
    var anna = adviceSeeker();
    jdbc.update("UPDATE user SET tenant_id = ? WHERE user_id = ?", OTHER, anna);

    assertThat(move.moveAwayFrom(anna, DELETED)).isTrue();

    assertThat(tenantOf(anna)).isEqualTo(OTHER);
    verify(identity, never()).updateTenant(anyString(), anyLong());
  }

  @Test
  void nothingChangesWhenTheIdentityProviderRefuses() {
    var anna = adviceSeeker();
    var here = session(anna, DELETED, LONG_AGO);
    session(anna, OTHER, LONG_AGO);
    doThrow(new IllegalStateException("down")).when(identity).updateTenant(any(), any());

    assertThatThrownBy(() -> move.moveAwayFrom(anna, DELETED))
        .isInstanceOf(IllegalStateException.class);

    assertThat(tenantOf(anna)).isEqualTo(DELETED);
    assertThat(isMarked(here)).isFalse();
    var order = inOrder(identity);
    order.verify(identity).updateTenant(anna, OTHER);
    order.verify(identity).updateTenant(anna, DELETED);
  }

  /** The identity provider has taken the new Träger over, then the database does not commit. */
  @Test
  void theIdentityProviderGoesBackWhenTheDatabaseDoesNotCommit() {
    var anna = adviceSeeker();
    var here = session(anna, DELETED, LONG_AGO);
    session(anna, OTHER, LONG_AGO);
    var tenantsAtTheIdentityProvider = new ArrayList<Long>();
    doAnswer(
            call -> {
              tenantsAtTheIdentityProvider.add(call.getArgument(1));
              if (tenantsAtTheIdentityProvider.size() == 1) {
                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                      @Override
                      public void beforeCommit(boolean readOnly) {
                        throw new IllegalStateException("commit failed");
                      }
                    });
              }
              return null;
            })
        .when(identity)
        .updateTenant(any(), any());

    assertThatThrownBy(() -> move.moveAwayFrom(anna, DELETED))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("commit failed");

    assertThat(tenantOf(anna)).isEqualTo(DELETED);
    assertThat(isMarked(here)).isFalse();
    assertThat(tenantsAtTheIdentityProvider).containsExactly(OTHER, DELETED);
  }

  /**
   * Decided on ORISO-Frontend#3066: a self-help group at another Träger counts like counselling.
   */
  @Test
  void aSelfHelpGroupJoinedByInviteLinkAtAnotherTraegerKeepsTheAccount() {
    var anna = adviceSeeker();
    var here = session(anna, DELETED, LONG_AGO);
    var group = groupAt(OTHER, DELETED);
    joinByInviteLink(anna, group);
    assertThat(memberships.findByUserUserIdIn(List.of(anna))).isEmpty();

    assertThat(move.moveAwayFrom(anna, DELETED)).isTrue();

    assertThat(tenantOf(anna)).isEqualTo(OTHER);
    assertThat(users.findById(anna).orElseThrow().getDeleteDate()).isNull();
    assertThat(isMarked(here)).isTrue();
    verify(identity).updateTenant(anna, OTHER);
    // The group reads who takes part from here, not from a centre.
    assertThat(chats.findJoinedByUserId(anna)).extracting(Chat::getId).containsExactly(group);
  }

  @Test
  void counsellingElsewhereDecidesBeforeAGroup() {
    var anna = adviceSeeker();
    session(anna, NEWEST, LONG_AGO);
    joinByInviteLink(anna, groupAt(OTHER, OTHER));

    assertThat(move.moveAwayFrom(anna, DELETED)).isTrue();

    assertThat(tenantOf(anna)).isEqualTo(NEWEST);
  }

  @Test
  void aGroupOfTheDeletedTraegerDoesNotKeepTheAccount() {
    var anna = adviceSeeker();
    joinByInviteLink(anna, groupAt(DELETED, OTHER));

    assertThat(move.moveAwayFrom(anna, DELETED)).isFalse();

    assertThat(tenantOf(anna)).isEqualTo(DELETED);
  }

  @Test
  void aGroupThatIsBeingDeletedDoesNotKeepTheAccount() {
    var anna = adviceSeeker();
    var group = groupAt(OTHER, DELETED);
    joinByInviteLink(anna, group);
    jdbc.update("UPDATE chat SET deletion_due_at = ? WHERE id = ?", LONG_AGO, group);

    assertThat(move.moveAwayFrom(anna, DELETED)).isFalse();
  }

  /** A circle without a centre has nothing else that says whose it is. */
  @Test
  void aGroupWithoutACentreBelongsToTheTraegerOfItsOwner() {
    var anna = adviceSeeker();
    joinByInviteLink(anna, groupOwnedAt(OTHER));

    assertThat(move.moveAwayFrom(anna, DELETED)).isTrue();

    assertThat(tenantOf(anna)).isEqualTo(OTHER);
  }

  @Test
  void aGroupThatAlsoHasACentreElsewhereKeepsTheAccount() {
    var anna = adviceSeeker();
    var group = groupAt(DELETED, DELETED);
    putAt(group, OTHER);
    joinByInviteLink(anna, group);

    assertThat(move.moveAwayFrom(anna, DELETED)).isTrue();

    assertThat(tenantOf(anna)).isEqualTo(OTHER);
  }

  private void joinByInviteLink(String userId, Long groupId) {
    when(chatService.getChat(groupId)).thenAnswer(call -> chats.findById(groupId));
    when(chatService.saveUserChatRelation(any()))
        .thenAnswer(call -> participations.save(call.<UserChat>getArgument(0)));
    when(userService.getUserViaAuthenticatedUser(any())).thenAnswer(call -> users.findById(userId));
    joining.assignChat(groupId, "invite-token", new AuthenticatedUser());
  }

  /** Owned by a counsellor of a Träger that need not be the one of its centre. */
  private Long groupAt(long centreTenant, long ownerTenant) {
    var group = groupOwnedAt(ownerTenant);
    putAt(group, centreTenant);
    return group;
  }

  private void putAt(Long group, long centreTenant) {
    var centre = 990_800L + centreTenant % 10;
    jdbc.update(
        "INSERT INTO chat_agency (id, chat_id, agency_id) VALUES (?, ?, ?)", centre, group, centre);
    centres.put(centre, centreTenant);
    doAnswer(
            call ->
                call.<List<Long>>getArgument(0).stream()
                    .filter(centres::containsKey)
                    .map(id -> new AgencyDTO().id(id).tenantId(centres.get(id)))
                    .toList())
        .when(agencies)
        .getAgenciesWithoutCaching(any());
  }

  private Long groupOwnedAt(long tenantId) {
    groupOwner = jdbc.queryForObject("SELECT MIN(consultant_id) FROM consultant", String.class);
    tenantOfGroupOwner =
        jdbc.queryForObject(
            "SELECT tenant_id FROM consultant WHERE consultant_id = ?", Long.class, groupOwner);
    jdbc.update(
        "UPDATE consultant SET tenant_id = ? WHERE consultant_id = ?", tenantId, groupOwner);
    var id = 990_201L;
    createdGroups.add(id);
    jdbc.update(
        "INSERT INTO chat (id, topic, initial_start_date, start_date, duration, is_repetitive,"
            + " repeat_count, current_occurrence_index, timezone, modality, is_active,"
            + " members_only, appointment_room, guest_account_mode, conversation_type,"
            + " invite_token, consultant_id_owner)"
            + " VALUES (?, 'Group', ?, ?, 60, false, 1, 0, 'UTC', 'TEXT', false, false, false,"
            + " 'GUEST_CHOOSES', 'SELF_HELP', ?, ?)",
        id,
        LONG_AGO,
        LONG_AGO,
        "invite-token",
        groupOwner);
    return id;
  }

  /** ORISO-UserService#2046 review: the centre's own cascade missed these conversations. */
  @Test
  void conversationsOfPeopleRegisteredElsewhereAreFoundByTheirOwnTraegerAndMarked() {
    var anna = adviceSeeker();
    register(anna, OTHER);
    var left = session(anna, DELETED, LONG_AGO);
    var stays = session(anna, OTHER, LONG_AGO);
    var registeredHere = adviceSeeker();
    session(registeredHere, DELETED, LONG_AGO);
    var leaving = adviceSeeker();
    register(leaving, OTHER);
    session(leaving, DELETED, LONG_AGO);
    jdbc.update("UPDATE user SET delete_date = ? WHERE user_id = ?", LONG_AGO, leaving);

    assertThat(move.findRegisteredElsewhereWithSessionsAt(DELETED)).containsExactly(anna);
    move.markSessionsAt(anna, DELETED);

    assertThat(isMarked(left)).isTrue();
    assertThat(isMarked(stays)).isFalse();
    assertThat(tenantOf(anna)).isEqualTo(OTHER);
    assertThat(users.findById(anna).orElseThrow().getDeleteDate()).isNull();
    assertThat(move.findRegisteredElsewhereWithSessionsAt(DELETED)).isEmpty();
    verify(identity, never()).updateTenant(anyString(), anyLong());
  }

  private void register(String userId, long tenantId) {
    jdbc.update("UPDATE user SET tenant_id = ? WHERE user_id = ?", tenantId, userId);
  }

  private Long belongTo(String userId, long agencyId) {
    var membership = new UserAgency();
    membership.setUser(users.findById(userId).orElseThrow());
    membership.setAgencyId(agencyId);
    return memberships.save(membership).getId();
  }

  private Long tenantOf(String userId) {
    return users.findById(userId).orElseThrow().getTenantId();
  }

  private boolean isMarked(Long sessionId) {
    return sessions.findById(sessionId).orElseThrow().getDeleteDate() != null;
  }

  private String adviceSeeker() {
    var id = UUID.randomUUID().toString();
    var user = new User();
    user.setUserId(id);
    user.setUsername("enc." + id);
    user.setEmail(id + "@example.org");
    user.setTenantId(DELETED);
    user.setEncourage2fa(false);
    user.setMagicLinkLoginEnabled(false);
    user.setLanguageCode(LanguageCode.de);
    users.save(user);
    createdUsers.add(id);
    return id;
  }

  private Long session(String userId, long tenantId, LocalDateTime created) {
    var session = new Session();
    session.setUser(users.findById(userId).orElseThrow());
    session.setPostcode("12345");
    session.setAgencyId(990_700L + tenantId % 10);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setTenantId(tenantId);
    session.setLanguageCode(LanguageCode.de);
    session.setIsConsultantDirectlySet(false);
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setCreateDate(created);
    session.setUpdateDate(created);
    var id = sessions.save(session).getId();
    // Auditing writes the current time on the first save.
    jdbc.update("UPDATE session SET create_date = ? WHERE id = ?", created, id);
    createdSessions.add(id);
    return id;
  }
}
