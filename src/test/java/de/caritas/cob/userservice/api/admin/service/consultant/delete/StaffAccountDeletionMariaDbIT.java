package de.caritas.cob.userservice.api.admin.service.consultant.delete;

import static de.caritas.cob.userservice.api.model.Session.RegistrationType.REGISTERED;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.IN_PROGRESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.actions.chat.MatrixChatShutdownService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixIdentifierRedactor;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.agency.CentreTenants;
import de.caritas.cob.userservice.api.admin.service.asker.GroupChatSystemAccounts;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.CircleAction;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.CircleDecision;
import de.caritas.cob.userservice.api.config.JpaAuditingConfiguration;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.CaseHandoverConsentMode;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Direction;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Status;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatAgency;
import de.caritas.cob.userservice.api.model.ChatMatrixRoom;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.DeletionAuditLog;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.model.TeamDiscussionRoomCleanupTask;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserChat;
import de.caritas.cob.userservice.api.picture.ConsultantPictureStore;
import de.caritas.cob.userservice.api.port.out.CaseHandoverMatrixRepairTaskRepository;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatMatrixRoomRepository;
import de.caritas.cob.userservice.api.port.out.ChatOccurrenceExceptionRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantMobileTokenRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.DeletionAuditLogRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatMatrixCleanupTaskRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixLogScrubber;
import de.caritas.cob.userservice.api.port.out.SessionDataRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.SessionTopicRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRoomCleanupTaskRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.CaseHandoverLogsService;
import de.caritas.cob.userservice.api.service.CaseHandoverRetentionService;
import de.caritas.cob.userservice.api.service.ChatService;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogFilter;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogPlaceNames;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogReach;
import de.caritas.cob.userservice.api.service.archive.PendingCircleDeletionService;
import de.caritas.cob.userservice.api.service.archive.SessionDeleteService;
import de.caritas.cob.userservice.api.service.chat.CircleTakeoverService;
import de.caritas.cob.userservice.api.service.chat.GroupChatConsultantAccess;
import de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService;
import de.caritas.cob.userservice.api.service.chat.GroupChatRoleService;
import de.caritas.cob.userservice.api.service.chat.GroupCounsellingDpaPolicy;
import de.caritas.cob.userservice.api.service.chat.InternalGroupChatRecipientScopeResolver;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyRevocation;
import de.caritas.cob.userservice.api.service.chat.TechnicalSessionHome;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingKey;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.service.deletionsettings.StaffCircleRule;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher;
import de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.service.matrix.GroupModeratorPowerService;
import de.caritas.cob.userservice.api.service.matrix.OrisoRoomRegistry;
import de.caritas.cob.userservice.api.service.matrixgroup.ChatMatrixRoomHistory;
import de.caritas.cob.userservice.api.service.matrixgroup.GroupMatrixLifecycleCleanup;
import de.caritas.cob.userservice.api.service.notification.CircleTakeoverNotificationService;
import de.caritas.cob.userservice.api.service.session.AgencySilentMembershipService;
import de.caritas.cob.userservice.api.service.session.SessionOwnershipService;
import de.caritas.cob.userservice.api.service.teamdiscussion.TeamDiscussionRoomCleanupService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteMatrixAskerAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteSingleRoomAndSessionAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteChatAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteDatabaseConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DetachCaseHandoverRequestsFromConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import de.caritas.cob.userservice.api.workflow.delete.model.SessionDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.service.ConsultantCircleDeletionGate;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionAuditService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionLifecycleService;
import de.caritas.cob.userservice.api.workflow.delete.service.IdentityTombstoneService;
import de.caritas.cob.userservice.api.workflow.delete.service.SupervisionRoomPurge;
import de.caritas.cob.userservice.api.workflow.delete.service.TeamDiscussionPurgeService;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * MariaDB proof for ORISO-Frontend#2974: the locks that keep a circle from going without a decision
 * hold between two replicas, and the case handover log outlives the counsellor's row until its own
 * period is over.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(JpaAuditingConfiguration.class)
class StaffAccountDeletionMariaDbIT {

  private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 23, 12, 0);
  private static final long AGENCY = 2974L;
  private static final long TENANT = 7L;
  private static final long OTHER_TENANT = 8L;
  private static final String ASKER = "staff-2974-asker";
  private static final String A = "staff-2974-a";
  private static final String B = "staff-2974-b";
  private static final String C = "staff-2974-c";
  private static final String SIDE_ROOM = "!side-2974:test";

  @Autowired private ConsultantRepository consultants;
  @Autowired private ConsultantAgencyRepository consultantAgencies;
  @Autowired private ChatRepository chats;
  @Autowired private ChatAgencyRepository chatAgencies;
  @Autowired private ChatMatrixRoomRepository chatRooms;
  @Autowired private ChatOccurrenceExceptionRepository occurrenceExceptions;
  @Autowired private GroupChatParticipantRepository participants;
  @Autowired private SessionRepository sessions;
  @Autowired private SessionSupervisorRepository supervisors;
  @Autowired private CaseHandoverRequestRepository handovers;
  @Autowired private CaseHandoverMatrixRepairTaskRepository repairTasks;
  @Autowired private UserRepository users;
  @Autowired private UserChatRepository userChats;
  @Autowired private DeletionAuditLogRepository deletionLog;
  @Autowired private TeamDiscussionRoomCleanupTaskRepository roomTasks;
  @Autowired private GroupChatMatrixCleanupTaskRepository levelTasks;
  @Autowired private EntityManager entityManager;
  @Autowired private NamedParameterJdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;

  private final DeletionSettingsService deletionSettings = mock(DeletionSettingsService.class);
  private final AdminScope adminScope = mock(AdminScope.class);
  private final AuthenticatedUser admin = mock(AuthenticatedUser.class);
  private final List<Long> sessionIds = new ArrayList<>();
  private TransactionTemplate transactions;
  private StaffCircleService circles;

  @DynamicPropertySource
  private static void databaseProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", () -> System.getenv("LIQUIBASE_IT_DB_URL"));
    registry.add(
        "spring.datasource.username",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_USERNAME", "root"));
    registry.add(
        "spring.datasource.password",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_PASSWORD", "root"));
    registry.add("spring.liquibase.enabled", () -> "true");
    registry.add(
        "spring.liquibase.change-log", () -> "classpath:db/changelog/userservice-master.xml");
    registry.add("spring.liquibase.contexts", () -> "dev,seed");
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
  }

  @BeforeEach
  void seed() {
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
    transactions = new TransactionTemplate(transactionManager);
    removeEverything();
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
    when(deletionSettings.circleRuleForStaffDeletion())
        .thenReturn(StaffCircleRule.TAKEOVER_PROPOSED);
    when(adminScope.current()).thenReturn(new AdminScope.Platform());
    circles =
        new StaffCircleService(
            new ConsultantPictureStore(consultants, null, null, entityManager, null),
            chats,
            chatAgencies,
            occurrenceExceptions,
            consultantAgencies,
            participants,
            sessions,
            deletionSettings,
            mock(CircleTakeoverService.class),
            mock(PendingCircleDeletionService.class),
            adminScope,
            admin,
            entityManager,
            Clock.fixed(NOW.toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
    transactions.executeWithoutResult(
        ignored -> {
          for (String id : List.of(A, B, C)) {
            var saved = consultants.save(consultant(id));
            consultantAgencies.save(
                ConsultantAgency.builder()
                    .consultant(saved)
                    .agencyId(AGENCY)
                    .tenantId(TENANT)
                    .createDate(NOW)
                    .updateDate(NOW)
                    .build());
          }
        });
  }

  @AfterEach
  void removeEverything() {
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
    transactions.executeWithoutResult(
        ignored -> {
          for (Long sessionId : sessionIds) {
            handovers.deleteAllBySessionId(sessionId);
            supervisors.deleteAllBySessionId(sessionId);
            sessions.deleteById(sessionId);
          }
          for (String id : List.of(A, B, C)) {
            chats
                .findByChatOwnerId(id)
                .forEach(
                    chat -> {
                      chatAgencies.deleteAll(chatAgencies.findByChat_Id(chat.getId()));
                      participants.deleteBySeriesId(chat.getId());
                      chats.deleteById(chat.getId());
                    });
            consultantAgencies.deleteAll(consultantAgencies.findByConsultantId(id));
          }
          roomTasks.deleteAll(sideRoomTasks());
          entityManager.flush();
          consultants.deleteAllById(List.of(A, B, C));
          users.findById(ASKER).ifPresent(users::delete);
        });
    sessionIds.clear();
    TenantContext.clear();
  }

  /** Each names the other's counsellor. Without the common lock order this is a deadlock. */
  @Test
  void ofTwoDeletionsThatNameEachOther_oneWins_andTheOtherLosesNothing() throws Exception {
    Long ofA = circle(A);
    Long ofB = circle(B);
    var start = new CountDownLatch(1);
    var executor = Executors.newFixedThreadPool(2);
    List<String> outcomes;
    try {
      var first = executor.submit(afterStart(start, () -> handOverAndDelete(A, ofA, B)));
      var second = executor.submit(afterStart(start, () -> handOverAndDelete(B, ofB, A)));
      start.countDown();
      outcomes = List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
    } finally {
      executor.shutdownNow();
    }

    assertThat(outcomes).containsExactlyInAnyOrder("deleted", "CIRCLE_NEW_OWNER_NOT_ELIGIBLE");
    var survivor = outcomes.getFirst().equals("deleted") ? B : A;
    assertThat(consultants.findById(survivor).orElseThrow().getDeleteDate()).isNull();
    assertThat(ownerOf(ofA)).isEqualTo(survivor);
    assertThat(ownerOf(ofB)).isEqualTo(survivor);
  }

  /** The waiting deletion must see the circle that came in between, not its own old snapshot. */
  @Test
  void aCircleCreatedWhileTheDeletionWaited_isNotDeletedWithoutADecision() throws Exception {
    assertThat(
            answerWhileACircleIsCreated(
                () -> circles.prepare(A, StaffCircleRule.TAKEOVER_PROPOSED, List.of())))
        .isEqualTo("CIRCLE_DECISION_REQUIRED");
  }

  /** The former request has no list to compare, but must not get around a required takeover. */
  @Test
  void aCircleCreatedWhileTheFormerRequestWaited_stillRequiresATakeover() throws Exception {
    when(deletionSettings.circleRuleForStaffDeletion())
        .thenReturn(StaffCircleRule.TAKEOVER_REQUIRED);

    assertThat(answerWhileACircleIsCreated(() -> circles.lockForDeletionWithoutDecision(A)))
        .isEqualTo("CIRCLE_TAKEOVER_REQUIRED");
  }

  /** The deletion's own succession of private chats must not undo what the admin decided. */
  @Test
  void aPrivateTeamChatGoesToTheChosenParticipant_notToTheOneNextInLine() {
    Long chatId = circle(A);
    transactions.executeWithoutResult(
        ignored -> {
          var chat = chats.findById(chatId).orElseThrow();
          chat.setConversationType(ConversationType.INTERNAL_GROUP);
          chat.setMembersOnly(true);
          chat.setMatrixRoomId(SIDE_ROOM);
          chats.save(chat);
          takesPart(chatId, B, ParticipantRole.OWNER);
          takesPart(chatId, A, ParticipantRole.OWNER);
          takesPart(chatId, C, ParticipantRole.PARTICIPANT);
        });
    var membership = mock(GroupChatMembershipService.class);
    when(membership.isMemberInRoom(anyString(), any())).thenReturn(Optional.of(true));
    when(membership.ensureOwnerCanInvite(any(), any())).thenReturn(true);
    var matrix = mock(MatrixSynapseService.class);
    when(matrix.memberPowerLevel(any(), any())).thenReturn(Optional.of(100));
    var accounts = mock(AgencySilentMembershipService.class);
    when(accounts.ensureMatrixAccount(any())).thenReturn("@c:test");
    var takeover =
        new CircleTakeoverService(
            chats,
            consultants,
            participants,
            membership,
            mock(GroupChatMatrixCleanupService.class),
            accounts,
            mock(GroupCounsellingDpaPolicy.class),
            mock(ChatMatrixRoomHistory.class),
            matrix,
            chatRooms);
    var revocation =
        new MembersOnlyRevocation(
            sessions,
            consultants,
            participants,
            supervisors,
            membership,
            chats,
            chatRooms,
            mock(MatrixChatShutdownService.class),
            mock(GroupModeratorPowerService.class),
            mock(CallIdentityErasure.class),
            mock(TeamDiscussionRoomCleanupService.class),
            new TechnicalSessionHome(sessions, users, participants, chatRooms));

    transactions.executeWithoutResult(
        ignored -> {
          var offered = circles.preview(A).circles();
          assertThat(offered)
              .singleElement()
              .satisfies(
                  chat ->
                      assertThat(chat.newOwners())
                          .extracting(StaffCircleService.NewOwner::id)
                          .containsExactlyInAnyOrder(B, C));
          var leaving = consultants.findById(A).orElseThrow();
          takeover.takeOver(chatId, leaving, C);
          revocation.revokeAllAccessOf(leaving);
        });

    assertThat(ownerOf(chatId)).isEqualTo(C);
    assertThat(participants.findBySeriesId(chatId))
        .extracting(GroupChatParticipant::getConsultantId, GroupChatParticipant::getRole)
        .containsExactlyInAnyOrder(
            tuple(B, ParticipantRole.OWNER), tuple(C, ParticipantRole.OWNER));
    verify(membership).removeParticipantFromRoom(any(Chat.class), any());
  }

  /**
   * ORISO-Frontend#3066: a circle at a centre of another Träger goes to a counsellor there, its
   * technical session moves along, and the leaving counsellor's row can then be deleted. So it is
   * with a circle at a centre of the owner's own Träger that is purged after the marking, also when
   * the colleague joins only after the marking has deleted the technical session.
   */
  @ParameterizedTest
  @CsvSource({
    "TAKEOVER_PROPOSED, 8, 8, false",
    "ALWAYS_DELETE, 8, 8, false",
    "ALWAYS_DELETE, 7, -1, false",
    "ALWAYS_DELETE, 7, -1, true"
  })
  void aCircleAtAnotherTraegersCentreIsHandedOver_andTheAccountCanGo(
      StaffCircleRule rule, Long centreOfAtMarking, Long centreOfAtDeletion, boolean joinsLate) {
    when(deletionSettings.circleRuleForStaffDeletion()).thenReturn(rule);
    long otherCentre = 2975L;
    long otherTenant = 8L;
    String room = "!group-2974:test";
    String nextRoom = "!group-2974-next:test";
    Long circleId = circle(A);
    transactions.executeWithoutResult(
        ignored -> {
          var colleague = consultants.findById(C).orElseThrow();
          colleague.setTenantId(otherTenant);
          consultantAgencies.deleteAll(consultantAgencies.findByConsultantId(C));
          consultantAgencies.save(
              ConsultantAgency.builder()
                  .consultant(consultants.save(colleague))
                  .agencyId(otherCentre)
                  .tenantId(otherTenant)
                  .createDate(NOW)
                  .updateDate(NOW)
                  .build());
          var circle = chats.findById(circleId).orElseThrow();
          circle.setMatrixRoomId(room);
          chats.save(circle);
          chatAgencies.deleteAll(chatAgencies.findByChat_Id(circleId));
          chatAgencies.save(new ChatAgency(circle, otherCentre));
          // Only a member may get it; its current and its prepared next room are on record.
          if (!joinsLate) {
            takesPart(circleId, C, ParticipantRole.PARTICIPANT);
          }
          chatRooms.save(new ChatMatrixRoom(room, circle, 0, TENANT));
          chatRooms.save(new ChatMatrixRoom(nextRoom, circle, 1, TENANT));
        });
    var history = new ChatMatrixRoomHistory(chats, chatRooms);
    Long technicalId = session(A, room);
    String systemUser = "group-chat-system-" + TENANT;
    jdbc.update(
        "UPDATE session SET user_id = :system WHERE id = :id",
        Map.of("system", systemUserRow(systemUser, TENANT), "id", technicalId));
    var centreTenants = mock(CentreTenants.class);
    when(centreTenants.of(any()))
        .thenReturn(
            Map.of(otherCentre, centreOfAtMarking), Map.of(otherCentre, centreOfAtDeletion));
    var membership = mock(GroupChatMembershipService.class);
    when(membership.isMemberInRoom(anyString(), any())).thenReturn(Optional.of(false));
    when(membership.ensureOwnerCanInvite(any(), any())).thenReturn(true);
    var matrix = mock(MatrixSynapseService.class);
    when(matrix.memberPowerLevel(any(), any())).thenReturn(Optional.of(100));
    var accounts = mock(AgencySilentMembershipService.class);
    when(accounts.ensureMatrixAccount(any())).thenReturn("@c:test");
    var takeover =
        new CircleTakeoverService(
            chats,
            consultants,
            participants,
            membership,
            mock(GroupChatMatrixCleanupService.class),
            accounts,
            mock(GroupCounsellingDpaPolicy.class),
            history,
            matrix,
            chatRooms);
    var groups = groupsAtOtherCentres(centreTenants, takeover);
    var errors = new ArrayList<DeletionWorkflowError>();
    // As in the nightly run: the account is marked already, here by an admin of its Träger, who
    // does not see the counsellors of another.
    TenantContext.setCurrentTenant(TENANT);
    var decision = groups.decide(A, true);
    assertThat(
            transactions.<Boolean>execute(
                ignored ->
                    groups.keepsTechnicalSession(
                        sessions.findById(technicalId).orElseThrow(),
                        consultants.findById(A).orElseThrow(),
                        decision)))
        .isEqualTo(!joinsLate);
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
    if (joinsLate) {
      sessions.deleteById(technicalId);
      takesPart(circleId, C, ParticipantRole.PARTICIPANT);
    }
    transactions.executeWithoutResult(
        ignored -> {
          due(A, NOW.minusMinutes(1), null);
          consultants.findById(A).orElseThrow().setHandOverGroupsElsewhere(decision.handsOver());
        });

    var kept =
        groups.handOverOrKeep(
            chats.findByChatOwnerId(A), consultants.findById(A).orElseThrow(), () -> true, errors);

    try {
      assertThat(errors).isEmpty();
      assertThat(kept).isEmpty();
      assertThat(ownerOf(circleId)).isEqualTo(C);
      List<String> readable =
          transactions.execute(ignored -> history.context(nextRoom).orElseThrow().roomIds());
      assertThat(readable).contains(room, nextRoom);
      assertThat(deleteAccountRow(A)).isEmpty();
      assertThat(consultants.findById(A)).isEmpty();
      assertThat(
              jdbc.queryForMap(
                  "SELECT consultant_id, tenant_id, user_id FROM session"
                      + " WHERE matrix_room_id = :room",
                  Map.of("room", room)))
          .containsEntry("consultant_id", C)
          .containsEntry("tenant_id", otherTenant)
          .containsEntry("user_id", "group-chat-system-" + otherTenant);
      // The members' rows name the session by its id.
      assertThat(
              jdbc.queryForObject(
                  "SELECT COUNT(*) FROM group_chat_participant p JOIN session s ON s.id = p.chat_id"
                      + " WHERE p.series_id = :circle AND s.matrix_room_id = :room",
                  Map.of("circle", circleId, "room", room),
                  Long.class))
          .isEqualTo(joinsLate ? 1L : 0L);
    } finally {
      jdbc.update("DELETE FROM session WHERE matrix_room_id = :room", Map.of("room", room));
      jdbc.update(
          "DELETE FROM user WHERE user_id IN (:ids)",
          Map.of("ids", List.of(systemUser, "group-chat-system-" + otherTenant)));
      sessionIds.remove(technicalId);
    }
  }

  /**
   * ORISO-Frontend#3066: a circle left over from a purged centre must not hold the deletion of its
   * owner's Träger for ever, nor go while somebody of another Träger may still belong to it.
   */
  @Test
  void aCircleOfAPurgedCentreGoes_onceNothingOfAnotherTraegerIsLeftOrTheCentreIsOnRecord() {
    Long circleId = circle(A);
    var centreTenants = mock(CentreTenants.class);
    when(centreTenants.of(any())).thenReturn(Map.of(AGENCY, CentreTenants.UNKNOWN));
    var groups = groupsAtOtherCentres(centreTenants, mock(CircleTakeoverService.class));
    var decision = groups.decide(A, true);
    transactions.executeWithoutResult(
        ignored -> {
          due(A, NOW.minusMinutes(1), null);
          consultants.findById(A).orElseThrow().setHandOverGroupsElsewhere(decision.handsOver());
          takesPart(circleId, B, ParticipantRole.PARTICIPANT);
        });
    assertThat(keptOf(groups)).isEmpty();

    session(B, "!other-2974:test");
    jdbc.update(
        "UPDATE user SET tenant_id = :tenant WHERE user_id = :id",
        Map.of("tenant", OTHER_TENANT, "id", ASKER));
    transactions.executeWithoutResult(
        ignored ->
            userChats.save(
                UserChat.builder()
                    .chat(chats.findById(circleId).orElseThrow())
                    .user(users.findById(ASKER).orElseThrow())
                    .build()));
    try {
      assertThat(keptOf(groups)).containsExactly(circleId);

      deletionLog.save(
          DeletionAuditLog.builder()
              .actorRole("SYSTEM")
              .targetType(DeletionAuditTargetType.AGENCY)
              .targetId(String.valueOf(AGENCY))
              .tenantId(TENANT)
              .outcome(DeletionAuditOutcome.SCHEDULED)
              .createDate(NOW)
              .build());
      assertThat(keptOf(groups)).isEmpty();
    } finally {
      jdbc.update("DELETE FROM user_chat WHERE chat_id = :id", Map.of("id", circleId));
      jdbc.update(
          "DELETE FROM deletion_audit_log WHERE target_id = :id",
          Map.of("id", String.valueOf(AGENCY)));
    }
  }

  /** Asked in the transaction of the marking, which sees what committed before it got the row. */
  @Test
  void theQuestionBeforeTheLockDoesNotFixWhatTheMarkingSees() {
    circle(A);
    var centreTenants = mock(CentreTenants.class);
    var another = new TransactionTemplate(transactionManager);
    another.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    when(centreTenants.of(any()))
        .thenAnswer(
            call -> {
              another.executeWithoutResult(ignored -> circle(A));
              return Map.of(AGENCY, TENANT);
            });
    var groups = groupsAtOtherCentres(centreTenants, mock(CircleTakeoverService.class));

    var seen =
        transactions.execute(
            ignored -> {
              assertThat(groups.decide(A, true).ownGroups()).hasSize(1);
              consultants.findPictureOwnerForUpdate(A).orElseThrow();
              return chats.findByChatOwnerId(A).size();
            });

    assertThat(seen).isEqualTo(2);
  }

  private List<Long> keptOf(GroupsAtOtherCentres groups) {
    return groups
        .handOverOrKeep(
            chats.findByChatOwnerId(A),
            consultants.findById(A).orElseThrow(),
            () -> true,
            new ArrayList<>())
        .stream()
        .map(Chat::getId)
        .toList();
  }

  private GroupsAtOtherCentres groupsAtOtherCentres(
      CentreTenants centreTenants, CircleTakeoverService takeover) {
    return new GroupsAtOtherCentres(
        chats,
        chatAgencies,
        consultantAgencies,
        participants,
        sessions,
        users,
        centreTenants,
        deletionSettings,
        takeover,
        mock(CircleTakeoverNotificationService.class),
        mock(GroupChatMatrixCleanupService.class),
        new ConsultantPictureStore(consultants, null, null, entityManager, null),
        transactionManager,
        new GroupChatConsultantAccess(
            participants,
            mock(InternalGroupChatRecipientScopeResolver.class),
            new MembersOnlyChatAccess(chats, participants)),
        consultants,
        new GoneCentreTies(consultants, consultantAgencies, userChats, deletionLog),
        mock(MatrixLogScrubber.class));
  }

  /** The team chat passes to the other Träger by a transfer of primary ownership. */
  @Test
  void aTransferToAnotherTraegerMovesTheTechnicalSession() {
    onTeamChatOfOwnerAndColleagueElsewhere(
        (chatId, technicalId) -> {
          var roles =
              new GroupChatRoleService(
                  participants,
                  chats,
                  consultants,
                  mock(GroupChatMembershipService.class),
                  mock(MembersOnlyRevocation.class),
                  mock(GroupChatMatrixCleanupService.class),
                  entityManager,
                  mock(GroupModeratorPowerService.class),
                  new TechnicalSessionHome(sessions, users, participants, chatRooms));

          transactions.executeWithoutResult(
              ignored -> roles.transferPrimaryOwnership(chatId, A, C));

          assertMovedToTheOtherTraeger(technicalId);
        });
  }

  /** The owner leaves and the team chat passes to the only one left, of the other Träger. */
  @Test
  void passingATeamChatOnToAnotherTraegerMovesTheTechnicalSession() {
    onTeamChatOfOwnerAndColleagueElsewhere(
        (chatId, technicalId) -> {
          var revocation =
              new MembersOnlyRevocation(
                  sessions,
                  consultants,
                  participants,
                  supervisors,
                  mock(GroupChatMembershipService.class),
                  chats,
                  chatRooms,
                  mock(MatrixChatShutdownService.class),
                  mock(GroupModeratorPowerService.class),
                  mock(CallIdentityErasure.class),
                  mock(TeamDiscussionRoomCleanupService.class),
                  new TechnicalSessionHome(sessions, users, participants, chatRooms));

          transactions.executeWithoutResult(
              ignored -> revocation.revokeAllAccessOf(consultants.findById(A).orElseThrow()));

          assertThat(ownerOf(chatId)).isEqualTo(C);
          assertMovedToTheOtherTraeger(technicalId);
        });
  }

  /** A row left behind before this fix: the chat changed Träger, its technical session did not. */
  @Test
  void deletingTheOldTechnicalUserKeepsTheRoomOfAChatSomeoneElseOwns() {
    onTeamChatOfOwnerAndColleagueElsewhere(
        (chatId, technicalId) -> {
          transactions.executeWithoutResult(
              ignored -> {
                var chat = chats.findById(chatId).orElseThrow();
                chat.setChatOwner(consultants.findById(C).orElseThrow());
                chats.save(chat);
              });
          var matrix = mock(MatrixSynapseService.class);
          var action =
              new DeleteMatrixAskerAction(
                  matrix,
                  sessions,
                  users,
                  consultants,
                  chats,
                  chatRooms,
                  new TechnicalSessionHome(sessions, users, participants, chatRooms));
          var technicalUser =
              users.findByUserIdAndDeleteDateIsNull("group-chat-system-" + TENANT).orElseThrow();

          action.execute(new AskerDeletionWorkflowDTO(technicalUser, new ArrayList<>()));

          verify(matrix, never()).purgeRoom(anyString());
          assertMovedToTheOtherTraeger(technicalId);
        });
  }

  /** A participation's chatId can name another chat's technical session (appointment rooms). */
  @Test
  void anotherChatsTechnicalSessionWithTheParticipationsNumberDoesNotMove() {
    onTeamChatOfOwnerAndColleagueElsewhere(
        (chatId, technicalId) -> {
          jdbc.update(
              "UPDATE session SET matrix_room_id = :room WHERE id = :id",
              Map.of("room", "!other-chat-2974:test", "id", technicalId));
          var home = new TechnicalSessionHome(sessions, users, participants, chatRooms);

          transactions.executeWithoutResult(
              ignored -> {
                var chat = chats.findById(chatId).orElseThrow();
                chat.setChatOwner(consultants.findById(C).orElseThrow());
                home.followOwner(chat);
              });

          assertThat(
                  jdbc.queryForMap(
                      "SELECT tenant_id, user_id FROM session WHERE id = :id",
                      Map.of("id", technicalId)))
              .containsEntry("tenant_id", TENANT)
              .containsEntry("user_id", "group-chat-system-" + TENANT);
        });
  }

  private void onTeamChatOfOwnerAndColleagueElsewhere(BiConsumer<Long, Long> test) {
    String room = "!team-2974:test";
    Long chatId = circle(A);
    Long technicalId = session(A, room);
    String systemUser = systemUserRow("group-chat-system-" + TENANT, TENANT);
    jdbc.update(
        "UPDATE session SET user_id = :system WHERE id = :id",
        Map.of("system", systemUser, "id", technicalId));
    transactions.executeWithoutResult(
        ignored -> {
          var colleague = consultants.findById(C).orElseThrow();
          colleague.setTenantId(OTHER_TENANT);
          consultants.save(colleague);
          var chat = chats.findById(chatId).orElseThrow();
          chat.setConversationType(ConversationType.INTERNAL_GROUP);
          chat.setMembersOnly(true);
          chat.setMatrixRoomId(room);
          chats.save(chat);
          for (var member : List.of(A, C)) {
            participants.save(
                GroupChatParticipant.builder()
                    .chatId(technicalId)
                    .seriesId(chatId)
                    .consultantId(member)
                    .role(A.equals(member) ? ParticipantRole.OWNER : ParticipantRole.PARTICIPANT)
                    .build());
          }
        });
    try {
      test.accept(chatId, technicalId);
    } finally {
      jdbc.update("DELETE FROM session WHERE id = :id", Map.of("id", technicalId));
      jdbc.update(
          "DELETE FROM user WHERE user_id IN (:ids)",
          Map.of("ids", List.of(systemUser, "group-chat-system-" + OTHER_TENANT)));
      sessionIds.remove(technicalId);
    }
  }

  private void assertMovedToTheOtherTraeger(Long technicalId) {
    assertThat(
            jdbc.queryForMap(
                "SELECT consultant_id, tenant_id, user_id FROM session WHERE id = :id",
                Map.of("id", technicalId)))
        .containsEntry("consultant_id", C)
        .containsEntry("tenant_id", OTHER_TENANT)
        .containsEntry("user_id", "group-chat-system-" + OTHER_TENANT);
  }

  private String systemUserRow(String userId, long tenant) {
    return transactions.execute(
        ignored -> GroupChatSystemAccounts.resolveOrCreate(users, tenant).getUserId());
  }

  private void takesPart(Long chatId, String consultantId, ParticipantRole role) {
    participants.save(
        GroupChatParticipant.builder()
            .chatId(-2974L)
            .seriesId(chatId)
            .consultantId(consultantId)
            .role(role)
            .build());
  }

  private String answerWhileACircleIsCreated(Runnable deletionStep) throws Exception {
    var ownerIsLocked = new CountDownLatch(1);
    var mayCommit = new CountDownLatch(1);
    var executor = Executors.newFixedThreadPool(2);
    try {
      var creation =
          executor.submit(
              inTechnicalTenant(
                  () -> {
                    transactions.executeWithoutResult(
                        ignored -> {
                          consultants.findPictureOwnerForUpdate(A).orElseThrow();
                          circle(A);
                          ownerIsLocked.countDown();
                          await(mayCommit);
                        });
                    return "created";
                  }));
      assertThat(ownerIsLocked.await(10, TimeUnit.SECONDS)).isTrue();
      var deletion =
          executor.submit(
              inTechnicalTenant(
                  () ->
                      reasonOf(
                          () ->
                              transactions.executeWithoutResult(
                                  ignored -> {
                                    assertThat(chats.findByChatOwnerId(A)).isEmpty();
                                    deletionStep.run();
                                  }))));
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> deletion.get(500, TimeUnit.MILLISECONDS))
          .isInstanceOf(TimeoutException.class);
      mayCommit.countDown();
      creation.get(30, TimeUnit.SECONDS);

      return deletion.get(30, TimeUnit.SECONDS);
    } finally {
      mayCommit.countDown();
      executor.shutdownNow();
    }
  }

  /** The gate of the hard deletion, on real rows: a circle nobody decided about holds it back. */
  @Test
  void anUndecidedCircleHoldsTheAccountForTheOrdinaryWindow() {
    circle(A);
    var lifecycle = new DeletionLifecycleService(deletionSettings);
    org.springframework.test.util.ReflectionTestUtils.setField(
        lifecycle, "globalReadOnlyHours", 48L);
    var gate = new ConsultantCircleDeletionGate(chats, lifecycle);
    var leaving = consultants.findById(A).orElseThrow();
    var now = LocalDateTime.now(ZoneOffset.UTC);

    leaving.setDeleteDate(now.minusHours(47));
    assertThat(gate.holdsBack(leaving)).isTrue();
    leaving.setDeleteDate(now.minusHours(49));
    assertThat(gate.holdsBack(leaving)).isFalse();
  }

  @Test
  void theMinuteRunFindsOnlyAccountsThatAreDueAndNotPaused() {
    transactions.executeWithoutResult(
        ignored -> {
          due(A, NOW.minusMinutes(1), null);
          due(B, NOW.plusHours(1), null);
          due(C, NOW.minusMinutes(1), NOW.plusDays(1));
        });

    assertThat(
            consultants.findIdsWithElapsedReadWindow(
                DeletionLifecycleState.READ_ONLY_SAFEGUARD, NOW))
        .contains(A)
        .doesNotContain(B, C);
  }

  /** The rows come back with a rollback, the messages of a purged room would not. */
  @Test
  void aSupervisionRoomIsPurgedOnlyOnceTheDeletionHasCommitted_andAgainUntilItIsGone() {
    var matrix = mock(MatrixSynapseService.class);
    var rooms =
        new TeamDiscussionRoomCleanupService(
            roomTasks,
            mock(TeamDiscussionRepository.class),
            matrix,
            transactionManager,
            Clock.fixed(NOW.toInstant(ZoneOffset.UTC), ZoneOffset.UTC));

    transactions.executeWithoutResult(
        status -> {
          rooms.purgeAfterCommit(2974L, SIDE_ROOM);
          status.setRollbackOnly();
        });
    verifyNoInteractions(matrix);
    assertThat(sideRoomTasks()).isEmpty();

    when(matrix.purgeRoomOrConfirmGone(SIDE_ROOM))
        .thenReturn(MatrixSynapseService.RoomPurgeOutcome.FAILED)
        .thenReturn(MatrixSynapseService.RoomPurgeOutcome.PURGED);
    transactions.executeWithoutResult(ignored -> rooms.purgeAfterCommit(2974L, SIDE_ROOM));
    assertThat(sideRoomTasks()).hasSize(1);

    rooms.retryPendingCleanup();
    assertThat(sideRoomTasks()).isEmpty();
    verify(matrix, times(2)).purgeRoomOrConfirmGone(SIDE_ROOM);

    transactions.executeWithoutResult(ignored -> rooms.purgeAfterCommit(2974L, SIDE_ROOM));
    assertThat(sideRoomTasks()).isEmpty();
  }

  /** The level before is on record although everything else of the takeover rolled back. */
  @Test
  void theLevelBeforeATakeoverSurvivesItsRollback_andIsGivenBack() {
    Long circleId = circle(A);
    var matrix = mock(MatrixSynapseService.class);
    var journal =
        proxied(
            new GroupChatMatrixCleanupService(
                levelTasks,
                consultants,
                chats,
                mock(ChatMatrixRoomRepository.class),
                participants,
                matrix,
                mock(GroupChatMembershipService.class),
                Clock.fixed(NOW.toInstant(ZoneOffset.UTC), ZoneOffset.UTC),
                entityManager));
    var owner = new GroupChatMatrixCleanupService.GroupOwner(circleId, A, TENANT);
    var intent = new AtomicReference<Long>();
    transactions.executeWithoutResult(
        status -> {
          consultants.findPictureOwnerForUpdate(A).orElseThrow();
          chats.findByIdForUpdate(circleId).orElseThrow();
          intent.set(journal.recordRaise(owner, B, SIDE_ROOM, "@b:test", 0));
          journal.clear(intent.get());
          status.setRollbackOnly();
        });
    assertThat(levelTasks.findById(intent.get()).orElseThrow().getPowerLevel()).isZero();

    when(matrix.lowerOwnPowerLevel(SIDE_ROOM, "@b:test", 0)).thenReturn(false, true);
    journal.retry(intent.get());
    assertThat(levelTasks.findById(intent.get()).orElseThrow().getAttemptCount()).isEqualTo(1);
    journal.retry(intent.get());
    assertThat(levelTasks.findById(intent.get())).isEmpty();
  }

  /** Decided 2026-12-24: the room belongs to the case. It goes with the case, and only then. */
  @Test
  void theSideRoomOutlivesItsSupervisorsAccount_andGoesWithTheCase() {
    Long caseId = session(B, "!client-2974:test");
    transactions.executeWithoutResult(
        ignored -> {
          supervision(caseId, A, B, "!own-2974:test");
          supervision(caseId, A, B, "!shared-2974:test");
          supervision(caseId, C, B, "!shared-2974:test");
          var ended = supervision(caseId, A, B, "!ended-2974:test");
          ended.setIsActive(false);
          ended.setRemovedDate(NOW);
        });

    assertThat(deleteAccountRow(A)).isEmpty();

    assertThat(consultants.findById(A)).isEmpty();
    var rows = supervisors.findBySessionId(caseId);
    assertThat(rows)
        .extracting(
            SessionSupervisor::getMatrixRoomId,
            SessionSupervisor::getIsActive,
            row -> idOf(row.getSupervisorConsultant()),
            row -> idOf(row.getAddedByConsultant()))
        .containsExactlyInAnyOrder(
            tuple("!own-2974:test", false, null, B),
            tuple("!shared-2974:test", false, null, B),
            tuple("!shared-2974:test", true, C, B),
            tuple("!ended-2974:test", false, null, B));
    assertThat(rows)
        .filteredOn(row -> !row.getIsActive())
        .allSatisfy(row -> assertThat(row.getRemovedDate()).isNotNull());
    assertThat(rows)
        .filteredOn(row -> "!ended-2974:test".equals(row.getMatrixRoomId()))
        .extracting(SessionSupervisor::getRemovedDate)
        .containsExactly(NOW);
    // Several rows name one room: the lookup by room still answers.
    assertThat(supervisors.findFirstByMatrixRoomIdAndIsActiveTrueOrderByIdDesc("!shared-2974:test"))
        .isPresent();
    assertThat(supervisors.findFirstByMatrixRoomIdAndIsActiveTrueOrderByIdDesc("!own-2974:test"))
        .isEmpty();

    assertThat(purgedWithTheCase(caseId))
        .containsExactlyInAnyOrder("!own-2974:test", "!shared-2974:test", "!ended-2974:test");
  }

  /** Two runs at the same time: neither may take the last record of the shared room with it. */
  @Test
  void bothSupervisorsOfARoomDeletedAtOnce_leaveItsRecordToTheCase() throws Exception {
    Long caseId = session(B, "!client-2974:test");
    transactions.executeWithoutResult(
        ignored -> {
          supervision(caseId, A, B, "!shared-2974:test");
          supervision(caseId, C, B, "!shared-2974:test");
        });
    var start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var runs =
          List.of(A, C).stream()
              .map(id -> pool.submit(afterStart(start, () -> deleteAccountRow(id).toString())))
              .toList();
      start.countDown();
      for (var run : runs) {
        run.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    // A run that lost a deadlock keeps its account row; the next one finishes it.
    for (String id : List.of(A, C)) {
      if (consultants.findById(id).isPresent()) {
        assertThat(deleteAccountRow(id)).isEmpty();
      }
    }

    assertThat(consultants.findAllById(List.of(A, C))).isEmpty();
    assertThat(supervisors.findBySessionId(caseId))
        .extracting(SessionSupervisor::getMatrixRoomId, SessionSupervisor::getIsActive)
        .containsExactly(tuple("!shared-2974:test", false), tuple("!shared-2974:test", false));
    assertThat(purgedWithTheCase(caseId)).containsExactly("!shared-2974:test");
  }

  /** A added C and handed the case to B: C and B still talk in that room (ADR-049 D10). */
  @Test
  void aSupervisionTheLeavingPersonOnlyAdded_staysWithTheCaseAndItsNewOwner() {
    Long handedOver = session(B, "!client-2974:test");
    transactions.executeWithoutResult(
        ignored -> {
          supervision(handedOver, C, A, "!in-use-2974:test");
          var ended = supervision(handedOver, C, A, "!ended-2974:test");
          ended.setIsActive(false);
          ended.setRemovedDate(NOW);
        });

    assertThat(deleteAccountRow(A)).isEmpty();
    assertThat(consultants.findById(A)).isEmpty();
    assertThat(supervisors.findBySessionId(handedOver))
        .extracting(
            SessionSupervisor::getMatrixRoomId,
            SessionSupervisor::getIsActive,
            row -> idOf(row.getSupervisorConsultant()),
            row -> idOf(row.getAddedByConsultant()))
        .containsExactlyInAnyOrder(
            tuple("!in-use-2974:test", true, C, B), tuple("!ended-2974:test", false, C, B));
    // The supervisor log must not say that B had added them.
    assertThat(supervisors.findBySessionId(handedOver))
        .allMatch(SessionSupervisor::isAddedByReplaced);
  }

  /** Nobody owns the case any more, so nobody is named as the one who added the supervision. */
  @Test
  void aSupervisionInACaseWithoutAnOwner_staysUntilTheCaseGoes() {
    Long caseId = session(A, "!client-2974:test");
    transactions.executeWithoutResult(ignored -> supervision(caseId, C, A, "!own-2974:test"));

    assertThat(deleteAccountRow(A)).isEmpty();

    assertThat(consultants.findById(A)).isEmpty();
    assertThat(supervisors.findBySessionId(caseId))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getMatrixRoomId()).isEqualTo("!own-2974:test");
              assertThat(row.getIsActive()).isTrue();
              assertThat(idOf(row.getSupervisorConsultant())).isEqualTo(C);
              assertThat(row.getAddedByConsultant()).isNull();
            });
    assertThat(purgedWithTheCase(caseId)).containsExactly("!own-2974:test");
  }

  /** The rooms a leaving account may still be joined to: the side rooms and the observed chats. */
  @Test
  void theSupervisionsOfAnAccountNameTheRoomsItHasToLeave() {
    Long caseId = session(B, "!client-2974:test");
    transactions.executeWithoutResult(
        ignored -> {
          supervision(caseId, A, B, "!supervised-2974:test");
          supervision(caseId, C, A, "!added-2974:test");
          supervision(caseId, C, B, "!foreign-2974:test");
        });

    assertThat(supervisors.findAllReferencing(A))
        .extracting(SessionSupervisor::getMatrixRoomId, row -> row.getSession().getMatrixRoomId())
        .containsExactlyInAnyOrder(
            tuple("!supervised-2974:test", "!client-2974:test"),
            tuple("!added-2974:test", "!client-2974:test"));
  }

  /** Runs the real deletion of a case and returns the rooms it purged. */
  private List<String> purgedWithTheCase(Long caseId) {
    var purged = new ArrayList<String>();
    var matrix = mock(MatrixSynapseService.class);
    when(matrix.purgeRoomOrConfirmGone(anyString()))
        .thenAnswer(
            call -> {
              purged.add(call.getArgument(0));
              return MatrixSynapseService.RoomPurgeOutcome.PURGED;
            });
    when(matrix.roomDeletionStatus(anyString()))
        .thenAnswer(
            call ->
                purged.contains(call.<String>getArgument(0))
                    ? MatrixSynapseService.RoomDeletionStatus.COMPLETE
                    : MatrixSynapseService.RoomDeletionStatus.NO_TASK);
    var supervisorFacade = mock(SessionSupervisorFacade.class);
    when(supervisorFacade.releaseObservedRoomBeforeDeletion(any())).thenReturn(true);
    var supervisionRooms =
        new SupervisionRoomPurge(
            supervisors,
            matrix,
            mock(OrisoRoomRegistry.class),
            supervisorFacade,
            transactionManager,
            sessions,
            mock(MatrixIdentifierRedactor.class));
    var workflow =
        new SessionDeletionWorkflowDTO(
            sessions.findById(caseId).orElseThrow(), new ArrayList<>(), true);
    transactions.executeWithoutResult(
        ignored ->
            new DeleteSingleRoomAndSessionAction(
                    sessions,
                    mock(SessionDataRepository.class),
                    handovers,
                    supervisionRooms,
                    mock(SessionTopicRepository.class),
                    mock(TeamDiscussionRepository.class),
                    mock(TeamDiscussionPurgeService.class),
                    mock(CallIdentityErasure.class),
                    mock(LifecycleEventPublisher.class))
                .execute(workflow));
    assertThat(workflow.getDeletionWorkflowErrors()).isEmpty();
    assertThat(supervisors.findBySessionId(caseId)).isEmpty();
    assertThat(sessions.findById(caseId)).isEmpty();
    return purged;
  }

  private static String idOf(Consultant consultant) {
    return consultant == null ? null : consultant.getId();
  }

  /**
   * The circle's row is the only record of its room, and it keeps the account row for the retry.
   */
  @Test
  void aCircleWhoseRoomCannotBePurged_staysWithTheAccountUntilItCan() {
    Long circleId = circle(A);
    transactions.executeWithoutResult(
        ignored -> {
          var circle = chats.findById(circleId).orElseThrow();
          circle.setMatrixRoomId(SIDE_ROOM);
          chats.save(circle);
        });
    var matrix = mock(MatrixSynapseService.class);
    var records = mock(ChatService.class);
    doAnswer(
            call -> {
              transactions.executeWithoutResult(
                  ignored -> {
                    chatAgencies.deleteAll(chatAgencies.findByChat_Id(circleId));
                    chats.deleteById(circleId);
                  });
              return null;
            })
        .when(records)
        .deleteChatRecords(any());
    var deleteChats =
        new DeleteChatAction(
            chats,
            chatRooms,
            matrix,
            records,
            mock(GroupMatrixLifecycleCleanup.class),
            sessions,
            mock(SessionDeleteService.class),
            transactionManager);
    when(matrix.purgeRoom(SIDE_ROOM)).thenReturn(false, true);

    var firstRun = workflowOf(A);
    deleteChats.execute(firstRun);
    assertThat(firstRun.getDeletionWorkflowErrors()).hasSize(1);
    assertThat(deleteAccountRow(A)).isNotEmpty();
    assertThat(consultants.findById(A)).isPresent();
    assertThat(chats.findById(circleId)).isPresent();

    var nextRun = workflowOf(A);
    deleteChats.execute(nextRun);
    assertThat(nextRun.getDeletionWorkflowErrors()).isEmpty();
    assertThat(deleteAccountRow(A)).isEmpty();
    assertThat(consultants.findById(A)).isEmpty();
    assertThat(chats.findById(circleId)).isEmpty();
  }

  private ConsultantDeletionWorkflowDTO workflowOf(String id) {
    return new ConsultantDeletionWorkflowDTO(
        consultants.findById(id).orElseThrow(), new ArrayList<>());
  }

  /** Clears the owner like the real one, which needs a Matrix client for what else it does. */
  private SessionOwnershipService ownership() {
    var ownership = mock(SessionOwnershipService.class);
    doAnswer(
            call ->
                entityManager
                    .createQuery(
                        "update Session s set s.consultant = null where s.consultant.id = :id")
                    .setParameter("id", call.<Consultant>getArgument(0).getId())
                    .executeUpdate())
        .when(ownership)
        .clearOwnerFromSessions(any(), any());
    return ownership;
  }

  /** The last step of the account deletion; its agencies went in an earlier one. */
  private List<DeletionWorkflowError> deleteAccountRow(String id) {
    transactions.executeWithoutResult(
        ignored -> consultantAgencies.deleteAll(consultantAgencies.findByConsultantId(id)));
    var workflow = workflowOf(id);
    new DeleteDatabaseConsultantAction(
            transactionManager,
            consultants,
            ownership(),
            supervisors,
            mock(ConsultantMobileTokenRepository.class),
            mock(IdentityTombstoneService.class),
            mock(DeletionAuditService.class))
        .execute(workflow);
    return workflow.getDeletionWorkflowErrors();
  }

  /** The account row can go, the log stays readable, and only its own period deletes it. */
  @Test
  void theHandoverLogOutlivesTheAccount_untilItsOwnPeriodIsOver() {
    Long sessionId = session(B, "!client-2974:test");
    Long takenOver = handover(sessionId, A, C, AccessType.TAKEOVER, Status.GRANTED);
    Long access = handover(sessionId, A, null, AccessType.CO_ACCESS, Status.GRANTED);
    Long pending = handover(sessionId, A, null, null, Status.PENDING);
    Long previous = handover(sessionId, B, A, AccessType.TAKEOVER, Status.GRANTED);
    Long unrelated = handover(sessionId, B, C, AccessType.TAKEOVER, Status.PENDING);

    var workflow =
        new ConsultantDeletionWorkflowDTO(consultants.findById(A).orElseThrow(), new ArrayList<>());
    new DetachCaseHandoverRequestsFromConsultantAction(handovers, transactionManager)
        .execute(workflow);
    assertThat(workflow.getDeletionWorkflowErrors()).isEmpty();
    transactions.executeWithoutResult(
        ignored -> {
          consultantAgencies.deleteAll(consultantAgencies.findByConsultantId(A));
          entityManager.flush();
          consultants.deleteById(A);
        });

    assertThat(consultants.findById(A)).isEmpty();
    assertThat(statusOf(takenOver)).isEqualTo(Status.GRANTED);
    assertThat(statusOf(access)).isEqualTo(Status.EXPIRED);
    assertThat(statusOf(pending)).isEqualTo(Status.WITHDRAWN);
    var untouched = handovers.findById(unrelated).orElseThrow();
    assertThat(untouched.getStatus()).isEqualTo(Status.PENDING);
    assertThat(untouched.getRequesterConsultant().getId()).isEqualTo(B);
    assertThat(untouched.getInitiatorConsultant().getId()).isEqualTo(B);
    assertThat(untouched.getPreviousConsultant().getId()).isEqualTo(C);
    var log = log();
    assertThat(log.getTotal()).isEqualTo(5);
    assertThat(log.getData())
        .filteredOn(entry -> entry.getRequestId().equals(takenOver))
        .singleElement()
        .satisfies(
            entry -> {
              assertThat(entry.getRequesterConsultantId()).isEqualTo(A);
              assertThat(entry.getRequesterName())
                  .isEqualTo("Deleted counselor #" + A.substring(0, 8));
            });
    assertThat(log.getData())
        .filteredOn(entry -> entry.getRequestId().equals(previous))
        .singleElement()
        .satisfies(entry -> assertThat(entry.getPreviousConsultantId()).isEqualTo(A));

    retentionAt(NOW.plusDays(300)).purgeExpired();
    assertThat(handovers.findAllById(List.of(takenOver, access, pending, previous))).hasSize(4);
    retentionAt(NOW.plusDays(400)).purgeExpired();
    assertThat(handovers.findAllById(List.of(takenOver, access, pending, previous))).isEmpty();
  }

  private List<TeamDiscussionRoomCleanupTask> sideRoomTasks() {
    return roomTasks.findAll().stream()
        .filter(task -> SIDE_ROOM.equals(task.getMatrixRoomId()))
        .toList();
  }

  private GroupChatMatrixCleanupService proxied(GroupChatMatrixCleanupService target) {
    var proxy = new ProxyFactory(target);
    proxy.addAdvice(
        new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
    return (GroupChatMatrixCleanupService) proxy.getProxy();
  }

  private CaseHandoverLogsService.CaseHandoverLogsResult log() {
    var reach = mock(AdminLogReach.class);
    when(reach.current()).thenReturn(new AdminScope.Tenant(TENANT));
    when(reach.tenantlessRowsOf(any())).thenReturn(AdminLogReach.TenantlessRows.NONE);
    var names = mock(AdminLogPlaceNames.class);
    when(names.resolve(any(), any()))
        .thenReturn(new AdminLogPlaceNames.Names(Map.of(), Map.of(), 1L));
    return new CaseHandoverLogsService(jdbc, reach, names)
        .listCaseHandoverLogs(
            1,
            20,
            AdminLogFilter.of(null, null, null, AGENCY, null, CaseHandoverLogsService.TYPES));
  }

  private CaseHandoverRetentionService retentionAt(LocalDateTime now) {
    when(deletionSettings.periodOf(DeletionSettingKey.CASE_HANDOVER_RETENTION))
        .thenReturn(Optional.of(Duration.ofDays(365)));
    return new CaseHandoverRetentionService(
        handovers,
        repairTasks,
        deletionSettings,
        Clock.fixed(now.toInstant(ZoneOffset.UTC), ZoneOffset.UTC),
        transactionManager);
  }

  private String handOverAndDelete(String leaving, Long circleId, String newOwner) {
    return reasonOf(
        () ->
            transactions.executeWithoutResult(
                ignored -> {
                  var plan =
                      circles.prepare(
                          leaving,
                          StaffCircleRule.TAKEOVER_PROPOSED,
                          List.of(new CircleDecision(circleId, CircleAction.TAKE_OVER, newOwner)));
                  var circle = chats.findById(circleId).orElseThrow();
                  circle.setChatOwner(consultants.findById(newOwner).orElseThrow());
                  chats.save(circle);
                  plan.leaving().setDeleteDate(NOW);
                  consultants.save(plan.leaving());
                }));
  }

  private static String reasonOf(Runnable deletion) {
    try {
      deletion.run();
      return "deleted";
    } catch (CustomValidationHttpStatusException refused) {
      return refused.getCustomHttpHeaders().getFirst("X-Reason");
    }
  }

  private static Callable<String> afterStart(CountDownLatch start, Callable<String> work) {
    return inTechnicalTenant(
        () -> {
          await(start);
          return work.call();
        });
  }

  private static Callable<String> inTechnicalTenant(Callable<String> work) {
    return () -> {
      TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
      try {
        return work.call();
      } finally {
        TenantContext.clear();
      }
    };
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(20, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Timed out waiting for the other transaction");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  private void due(String id, LocalDateTime until, LocalDateTime pausedUntil) {
    var account = consultants.findById(id).orElseThrow();
    account.setDeleteDate(NOW.minusDays(1));
    account.setDeletionLifecycleState(DeletionLifecycleState.READ_ONLY_SAFEGUARD);
    account.setDeletionReadOnlyUntil(until);
    account.setDeletionPausedUntil(pausedUntil);
    consultants.save(account);
  }

  private String ownerOf(Long circleId) {
    return transactions.execute(
        ignored -> chats.findById(circleId).orElseThrow().getChatOwner().getId());
  }

  private Status statusOf(Long requestId) {
    return handovers.findById(requestId).orElseThrow().getStatus();
  }

  private Long circle(String ownerId) {
    return transactions.execute(
        ignored -> {
          var circle =
              chats.save(
                  Chat.builder()
                      .topic("Circle of " + ownerId)
                      .consultingTypeId(1)
                      .initialStartDate(NOW.plusDays(1))
                      .startDate(NOW.plusDays(1))
                      .duration(60)
                      .conversationType(ConversationType.SELF_HELP)
                      .chatOwner(consultants.findById(ownerId).orElseThrow())
                      .createDate(NOW)
                      .updateDate(NOW)
                      .build());
          chatAgencies.save(new ChatAgency(circle, AGENCY));
          return circle.getId();
        });
  }

  private Long session(String ownerId, String roomId) {
    Long id =
        transactions.execute(
            ignored -> {
              var asker =
                  users.save(
                      User.builder()
                          .userId(ASKER)
                          .username(ASKER)
                          .email(ASKER + "@example.invalid")
                          .languageFormal(false)
                          .encourage2fa(true)
                          .magicLinkLoginEnabled(false)
                          .languageCode(LanguageCode.de)
                          .tenantId(TENANT)
                          .notificationsEnabled(false)
                          .createDate(NOW)
                          .updateDate(NOW)
                          .build());
              return sessions
                  .save(
                      Session.builder()
                          .user(asker)
                          .consultant(consultants.findById(ownerId).orElseThrow())
                          .tenantId(TENANT)
                          .agencyId(AGENCY)
                          .consultingTypeId(0)
                          .registrationType(REGISTERED)
                          .conversationType(ConversationType.AGENCY_COUNSELLING)
                          .postcode("00000")
                          .languageCode(LanguageCode.de)
                          .status(IN_PROGRESS)
                          .matrixRoomId(roomId)
                          .teamSession(false)
                          .isConsultantDirectlySet(false)
                          .createDate(NOW)
                          .updateDate(NOW)
                          .ownershipRevision(0L)
                          .rowVersion(0L)
                          .build())
                  .getId();
            });
    sessionIds.add(id);
    return id;
  }

  private SessionSupervisor supervision(
      Long sessionId, String supervisor, String addedBy, String roomId) {
    return supervisors.save(
        SessionSupervisor.builder()
            .session(sessions.findById(sessionId).orElseThrow())
            .supervisorConsultant(consultants.findById(supervisor).orElseThrow())
            .addedByConsultant(consultants.findById(addedBy).orElseThrow())
            .addedDate(NOW)
            .isActive(true)
            .matrixRoomId(roomId)
            .build());
  }

  private Long handover(
      Long sessionId, String requester, String previous, AccessType accessType, Status status) {
    return transactions.execute(
        ignored ->
            handovers
                .save(
                    CaseHandoverRequest.builder()
                        .session(sessions.findById(sessionId).orElseThrow())
                        .requesterConsultant(consultants.findById(requester).orElseThrow())
                        .initiatorConsultant(consultants.findById(requester).orElseThrow())
                        .previousConsultant(
                            previous == null ? null : consultants.findById(previous).orElseThrow())
                        .direction(Direction.PULL)
                        .reasonCode("ASSIGNMENT_ENDED")
                        .reasonLabel("ASSIGNMENT_ENDED")
                        .explanation("")
                        .status(status)
                        .accessType(accessType)
                        .clientConsentRequired(false)
                        .clientConsent(CaseHandoverConsentMode.NONE)
                        .policyAuthority("TENANT")
                        .auditOutcome(status.name())
                        .createdAt(NOW)
                        .tenantId(TENANT)
                        .build())
                .getId());
  }

  private static Consultant consultant(String id) {
    return Consultant.builder()
        .id(id)
        .matrixUserId("@" + id + ":matrix.test")
        .username(id)
        .firstName(id)
        .lastName("Proof")
        .email(id + "@example.invalid")
        .encourage2fa(true)
        .magicLinkLoginEnabled(false)
        .notifyEnquiriesRepeating(true)
        .notifyNewChatMessageFromAdviceSeeker(true)
        .walkThroughEnabled(true)
        .languageCode(LanguageCode.de)
        .tenantId(7L)
        .status(ConsultantStatus.IN_PROGRESS)
        .createDate(NOW)
        .updateDate(NOW)
        .build();
  }
}
