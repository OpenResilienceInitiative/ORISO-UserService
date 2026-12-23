package de.caritas.cob.userservice.api.service;

import static de.caritas.cob.userservice.api.model.Session.RegistrationType.REGISTERED;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.IN_PROGRESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.matrix.FakeSynapseHomeserver;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CaseHandoverReasonPolicyRepository;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.EventNotificationRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import de.caritas.cob.userservice.api.service.notification.CaseHandoverEmailNotification;
import de.caritas.cob.userservice.api.service.notification.EventNotificationDeduplicationWriter;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.session.SessionOwnershipService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.service.IdentityTombstoneService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.BooleanPermissionPolicy;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverConsentValue;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverPolicies;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverReasonPolicy;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.ConsentPermissionPolicy;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * MariaDB proof for #1422: a colleague takes a case over with "Assignment ended" after the previous
 * owner has left the Matrix room. The persistence is real (Liquibase schema, JPA, row locks);
 * Matrix is a homeserver double that remembers membership and power levels and refuses what Synapse
 * would refuse, so a join only works when the production gateway really got the colleague in.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
@Import({
  SessionOwnershipService.class,
  de.caritas.cob.userservice.api.service.SessionOwnerLock.class,
  de.caritas.cob.userservice.api.service.matrix.InquiryAcceptanceNoticeStore.class,
  ConsultantDisplayNameResolver.class,
  EventNotificationService.class,
  EventNotificationDeduplicationWriter.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CaseHandoverTakeoverMatrixMariaDbIT {
  @org.springframework.test.context.bean.override.mockito.MockitoBean
  private de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService
      teamSessionReadOnly;

  @MockitoBean
  private de.caritas.cob.userservice.api.service.session.AgencyEnquiryRoomDecisions roomDecisions;

  private static final long TENANT_ID = 7L;
  private static final long AGENCY_ID = 1422L;
  private static final String USER_ID = "takeover-1422-asker";
  private static final String PREVIOUS_ID = "takeover-1422-previous";
  private static final String COLLEAGUE_ID = "takeover-1422-colleague";
  // Topics are always on: the case and both counsellors share one department (agency x topic).
  private static final Long TOPIC_ID = 1L;

  private static final String ASKER_MXID = FakeSynapseHomeserver.mxid("asker1422");
  private static final String PREVIOUS_MXID = FakeSynapseHomeserver.mxid("previous1422");
  private static final String COLLEAGUE_MXID = FakeSynapseHomeserver.mxid("colleague1422");
  private static final String ADMIN_MXID = FakeSynapseHomeserver.adminMxid();

  @Autowired private SessionOwnershipService ownershipService;
  @Autowired private SessionRepository sessionRepository;

  @Autowired private de.caritas.cob.userservice.api.service.SessionOwnerLock ownerWrites;

  @Autowired private javax.sql.DataSource dataSource;

  @Test
  void ownerWriteHoldsTheSessionRowUntilTheRoomOperationCompletes() throws java.sql.SQLException {
    var id = givenAcceptedCase(false);
    var snapshot = readSession(id);
    try (var connection = dataSource.getConnection();
        var competing =
            connection.prepareStatement("SELECT id FROM session WHERE id = ? FOR UPDATE NOWAIT")) {
      connection.setAutoCommit(false);
      competing.setLong(1, id);
      try {
        assertThat(
                ownerWrites.runIfCurrent(
                    snapshot,
                    () -> {
                      org.assertj.core.api.Assertions.assertThatThrownBy(competing::executeQuery)
                          .isInstanceOf(java.sql.SQLException.class)
                          .extracting(error -> ((java.sql.SQLException) error).getErrorCode())
                          .isEqualTo(1205);
                      return true;
                    }))
            .isTrue();
        try (var rows = competing.executeQuery()) {
          assertThat(rows.next()).isTrue();
        }
      } finally {
        connection.rollback();
      }
    }
  }

  @Autowired private ConsultantRepository consultantRepository;
  @Autowired private UserRepository userRepository;
  @Autowired private CaseHandoverRequestRepository caseHandoverRequestRepository;
  @Autowired private EventNotificationRepository eventNotificationRepository;
  @Autowired private CaseHandoverReasonPolicyRepository caseHandoverReasonPolicyRepository;
  @Autowired private ConsultantAgencyRepository consultantAgencyRepository;

  @Autowired
  private de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository
      consultantTopicRepository;

  @Autowired private PlatformTransactionManager transactionManager;

  @Autowired
  private de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository
      sessionSupervisorRepository;

  @Autowired private EventNotificationService eventNotificationService;
  @MockitoBean private IdentityTombstoneService identityTombstoneService;

  @MockitoBean
  private de.caritas.cob.userservice.api.service.matrix.MatrixFeedUpdateSignalService
      matrixFeedUpdateSignalService;

  private final List<Long> sessionIds = new ArrayList<>();
  private TransactionTemplate transactions;
  private FakeSynapseHomeserver homeserver;
  private CaseHandoverMatrixRepairService repairService;
  private CaseHandoverService handovers;
  private CaseHandoverEmailNotification handoverEmails;
  private MatrixSessionSystemMessageService systemMessages;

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
  void createCaseWorld() {
    TenantContext.setCurrentTenant(TENANT_ID);
    transactions = new TransactionTemplate(transactionManager);
    homeserver = new FakeSynapseHomeserver();
    repairService = mock(CaseHandoverMatrixRepairService.class);
    handoverEmails = mock(CaseHandoverEmailNotification.class);
    systemMessages = mock(MatrixSessionSystemMessageService.class);
    transactions.executeWithoutResult(
        ignored -> {
          LocalDateTime now = LocalDateTime.now();
          userRepository.save(
              User.builder()
                  .userId(USER_ID)
                  .username(USER_ID)
                  .email(USER_ID + "@example.invalid")
                  .matrixUserId(ASKER_MXID)
                  .languageFormal(false)
                  .encourage2fa(true)
                  .magicLinkLoginEnabled(false)
                  .languageCode(LanguageCode.de)
                  .tenantId(TENANT_ID)
                  .notificationsEnabled(false)
                  .createDate(now)
                  .updateDate(now)
                  .build());
          Consultant previous =
              consultantRepository.save(consultant(PREVIOUS_ID, PREVIOUS_MXID, now));
          Consultant colleague =
              consultantRepository.save(consultant(COLLEAGUE_ID, COLLEAGUE_MXID, now));
          for (Consultant counsellor : List.of(previous, colleague)) {
            consultantAgencyRepository.save(
                ConsultantAgency.builder()
                    .consultant(counsellor)
                    .agencyId(AGENCY_ID)
                    .tenantId(TENANT_ID)
                    .createDate(now)
                    .updateDate(now)
                    .build());
            consultantTopicRepository.save(
                de.caritas.cob.userservice.api.model.ConsultantTopic.builder()
                    .consultant(counsellor)
                    .topicId(TOPIC_ID)
                    .agencyId(AGENCY_ID)
                    .createDate(now)
                    .updateDate(now)
                    .build());
          }
        });
    homeserver.account(COLLEAGUE_MXID);
    handovers = handoverService(COLLEAGUE_ID, CaseHandoverReasonPolicy.CodeEnum.COUNSELLOR_LEFT);
  }

  @AfterEach
  void removeCaseWorld() {
    TenantContext.clear();
    transactions.executeWithoutResult(
        ignored -> {
          for (Long sessionId : sessionIds) {
            caseHandoverRequestRepository.deleteAllBySessionId(sessionId);
            sessionRepository.deleteById(sessionId);
          }
          eventNotificationRepository.deleteByRecipientUserId(USER_ID);
          for (String consultantId : List.of(PREVIOUS_ID, COLLEAGUE_ID)) {
            eventNotificationRepository.deleteByRecipientUserId(consultantId);
            consultantAgencyRepository.deleteAll(
                consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull(consultantId));
            consultantTopicRepository.deleteByConsultantIdAndAgencyId(consultantId, AGENCY_ID);
          }
          consultantRepository.deleteAllById(List.of(PREVIOUS_ID, COLLEAGUE_ID));
          userRepository.deleteById(USER_ID);
        });
  }

  @Test
  void colleagueTakesOverAfterThePreviousOwnerLeft_andIsMemberAndCanPost() {
    Long sessionId = givenAcceptedCase(false);
    String room = roomOf(sessionId);
    homeserver.member(room, FakeSynapseHomeserver.mxid("silent"), 0);
    homeserver.memberLeaves(room, PREVIOUS_MXID);

    var status =
        transactions.execute(
            ignored -> handovers.requestAccess(sessionId, "ASSIGNMENT_ENDED", "Moved on."));

    assertThat(status.getStatus()).isEqualTo("GRANTED");
    assertThat(readSession(sessionId).getConsultant().getId()).isEqualTo(COLLEAGUE_ID);
    assertThat(homeserver.isMember(room, COLLEAGUE_MXID)).isTrue();
    assertThat(homeserver.canPost(room, COLLEAGUE_MXID)).isTrue();
    assertThat(homeserver.isMember(room, PREVIOUS_MXID)).isFalse();
    assertThat(storedRequest(sessionId).getMatrixMembershipAdded()).isTrue();
  }

  @Test
  void colleagueTakesOverADirectlyAssignedSessionWhoseOwnerLeft() {
    Long sessionId = givenAcceptedCase(true);
    String room = roomOf(sessionId);
    homeserver.memberLeaves(room, PREVIOUS_MXID);

    transactions.execute(
        ignored -> handovers.requestAccess(sessionId, "ASSIGNMENT_ENDED", "Moved on."));

    assertThat(readSession(sessionId).getConsultant().getId()).isEqualTo(COLLEAGUE_ID);
    assertThat(homeserver.members(room))
        .containsExactlyInAnyOrder(ASKER_MXID, ADMIN_MXID, COLLEAGUE_MXID);
    assertThat(homeserver.canPost(room, COLLEAGUE_MXID)).isTrue();
  }

  @Test
  void colleagueTakesOverSeveralCasesOfTheLeftOwnerInARow() {
    Long first = givenAcceptedCase(false);
    Long second = givenAcceptedCase(true);
    homeserver.memberLeaves(roomOf(first), PREVIOUS_MXID);
    homeserver.memberLeaves(roomOf(second), PREVIOUS_MXID);

    for (Long sessionId : List.of(first, second)) {
      transactions.execute(
          ignored -> handovers.requestAccess(sessionId, "ASSIGNMENT_ENDED", "Moved on."));
    }

    for (Long sessionId : List.of(first, second)) {
      assertThat(readSession(sessionId).getConsultant().getId()).isEqualTo(COLLEAGUE_ID);
      assertThat(homeserver.canPost(roomOf(sessionId), COLLEAGUE_MXID)).isTrue();
    }
  }

  @Test
  void colleagueGetsOwnerPowerWhenAJoinedMemberStillHoldsPower() {
    Long sessionId = givenAcceptedCase(false);
    String room = roomOf(sessionId);
    homeserver.member(room, ADMIN_MXID, 100);
    homeserver.memberLeaves(room, PREVIOUS_MXID);

    transactions.execute(
        ignored -> handovers.requestAccess(sessionId, "ASSIGNMENT_ENDED", "Moved on."));

    assertThat(homeserver.powerOf(room, COLLEAGUE_MXID)).isEqualTo(100);
  }

  @Test
  void previousOwnerStillInTheRoomKeepsTheUnchangedFlow() {
    Long sessionId = givenAcceptedCase(false);
    String room = roomOf(sessionId);

    transactions.execute(
        ignored -> handovers.requestAccess(sessionId, "ASSIGNMENT_ENDED", "Moved on."));

    assertThat(homeserver.isMember(room, COLLEAGUE_MXID)).isTrue();
    assertThat(homeserver.isMember(room, PREVIOUS_MXID)).isTrue();
    assertThat(homeserver.powerOf(room, COLLEAGUE_MXID)).isEqualTo(100);
    assertThat(homeserver.adminJoinRequests()).isZero();
  }

  @Test
  void reclaimAfterTemporaryCoverAdvancesTheStoredOwnershipRevision() {
    Long sessionId = givenAcceptedCase(false);
    String room = roomOf(sessionId);
    var temporaryCover = CaseHandoverReasonPolicy.CodeEnum.COUNSELLOR_IS_ILL;
    var coverHandovers = handoverService(COLLEAGUE_ID, temporaryCover);
    var previousHandovers = handoverService(PREVIOUS_ID, temporaryCover);

    var takeover =
        transactions.execute(
            ignored ->
                coverHandovers.requestAccess(sessionId, "UNPLANNED_ABSENCE", "Temporary cover."));
    assertThat(takeover.getStatus()).isEqualTo("GRANTED");
    Session covered = readSession(sessionId);
    assertThat(covered.getConsultant().getId()).isEqualTo(COLLEAGUE_ID);
    assertThat(covered.getOwnershipRevision()).isEqualTo(1L);
    assertThat(homeserver.isMember(room, COLLEAGUE_MXID)).isTrue();
    assertThat(homeserver.powerOf(room, COLLEAGUE_MXID)).isEqualTo(100);

    var response = transactions.execute(ignored -> previousHandovers.reclaim(sessionId));

    Session reclaimed = readSession(sessionId);
    assertThat(reclaimed.getConsultant().getId()).isEqualTo(PREVIOUS_ID);
    assertThat(reclaimed.getOwnershipRevision()).isEqualTo(covered.getOwnershipRevision() + 1);
    assertThat(response.getOwnershipRevision()).isEqualTo(reclaimed.getOwnershipRevision());
    assertThat(response.isCanViewContent()).isTrue();
    assertThat(storedRequest(sessionId).getStatus())
        .isEqualTo(CaseHandoverRequest.Status.RECLAIMED);
    assertThat(homeserver.isMember(room, PREVIOUS_MXID)).isTrue();
    assertThat(homeserver.isMember(room, COLLEAGUE_MXID)).isTrue();
    assertThat(homeserver.powerOf(room, COLLEAGUE_MXID)).isZero();
  }

  /**
   * ORISO-Frontend#2934: a committed reclaim tells the advice seeker once: the takeover card,
   * posted after commit, and the in-app event, stored with the reclaim.
   */
  @Test
  void committedReclaimTellsTheAdviceSeekerOnce() {
    Long sessionId = givenAcceptedCase(false);
    var temporaryCover = CaseHandoverReasonPolicy.CodeEnum.COUNSELLOR_IS_ILL;
    var coverHandovers = handoverService(COLLEAGUE_ID, temporaryCover);
    var previousHandovers = handoverService(PREVIOUS_ID, temporaryCover);
    transactions.execute(
        ignored ->
            coverHandovers.requestAccess(sessionId, "UNPLANNED_ABSENCE", "Temporary cover."));
    clearInvocations(systemMessages);
    int eventsBefore = ownerChangeEventsForTheAdviceSeeker();

    transactions.execute(ignored -> previousHandovers.reclaim(sessionId));

    // FE#2934, product owner 11 Dec: a reclaim is a hand-back, not a new counsellor.
    verify(systemMessages, times(1))
        .postCaseHandBackMessage(
            org.mockito.ArgumentMatchers.argThat(session -> sessionId.equals(session.getId())),
            any(),
            any(),
            any());
    verify(systemMessages, never()).postCaseHandoverGrantedMessage(any(), any(), any(), any());
    assertThat(ownerChangeEventsForTheAdviceSeeker()).isEqualTo(eventsBefore + 1);
  }

  /** ORISO-Frontend#2934: a reclaim that rolls back leaves no card and no event behind. */
  @Test
  void rolledBackReclaimTellsTheAdviceSeekerNothing() {
    Long sessionId = givenAcceptedCase(false);
    var temporaryCover = CaseHandoverReasonPolicy.CodeEnum.COUNSELLOR_IS_ILL;
    var coverHandovers = handoverService(COLLEAGUE_ID, temporaryCover);
    var previousHandovers = handoverService(PREVIOUS_ID, temporaryCover);
    transactions.execute(
        ignored ->
            coverHandovers.requestAccess(sessionId, "UNPLANNED_ABSENCE", "Temporary cover."));
    clearInvocations(systemMessages);
    int eventsBefore = ownerChangeEventsForTheAdviceSeeker();

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                transactions.executeWithoutResult(
                    ignored -> {
                      previousHandovers.reclaim(sessionId);
                      throw new IllegalStateException("reclaim fails before commit");
                    }))
        .hasMessage("reclaim fails before commit");

    assertThat(readSession(sessionId).getConsultant().getId()).isEqualTo(COLLEAGUE_ID);
    verify(systemMessages, never()).postCaseHandoverGrantedMessage(any(), any(), any(), any());
    verify(systemMessages, never()).postCaseHandBackMessage(any(), any(), any(), any());
    assertThat(ownerChangeEventsForTheAdviceSeeker()).isEqualTo(eventsBefore);
  }

  private int ownerChangeEventsForTheAdviceSeeker() {
    return transactions.execute(
        ignored ->
            (int)
                eventNotificationRepository
                    .findByRecipientUserIdOrderByCreateDateDescIdDesc(
                        USER_ID, org.springframework.data.domain.Pageable.unpaged())
                    .stream()
                    .filter(event -> "case.handover.granted".equals(event.getEventType()))
                    .count());
  }

  /**
   * FE#2710 (CodeRabbit on #1843): a reclaim of a marked 1:1 case changes no Matrix level inside
   * its transaction. When the commit fails, ownership stays with the cover, and so does the owner
   * level: the original counsellor is not raised.
   */
  @Test
  void rolledBackReclaimOfAReadOnlyCaseRaisesNobody() {
    var readOnly = realReadOnly();
    Long sessionId = givenCoveredReadOnlyCase(readOnly);
    String room = roomOf(sessionId);
    var previousHandovers =
        handoverService(PREVIOUS_ID, CaseHandoverReasonPolicy.CodeEnum.COUNSELLOR_IS_ILL, readOnly);

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                transactions.executeWithoutResult(
                    ignored -> {
                      previousHandovers.reclaim(sessionId);
                      throw new IllegalStateException("reclaim fails before commit");
                    }))
        .hasMessage("reclaim fails before commit");

    assertThat(readSession(sessionId).getConsultant().getId()).isEqualTo(COLLEAGUE_ID);
    assertThat(homeserver.powerOf(room, PREVIOUS_MXID)).isEqualTo(-1);
    assertThat(homeserver.powerOf(room, COLLEAGUE_MXID)).isEqualTo(100);
    assertThat(homeserver.canPost(room, COLLEAGUE_MXID)).isTrue();
  }

  /**
   * The committed reclaim of a marked 1:1 case: after commit the cover hands the owner level back
   * to the committed owner and only then becomes a reader.
   */
  @Test
  void committedReclaimOfAReadOnlyCaseSwapsTheLevelsAfterCommit() {
    var readOnly = realReadOnly();
    Long sessionId = givenCoveredReadOnlyCase(readOnly);
    String room = roomOf(sessionId);
    var previousHandovers =
        handoverService(PREVIOUS_ID, CaseHandoverReasonPolicy.CodeEnum.COUNSELLOR_IS_ILL, readOnly);

    transactions.execute(ignored -> previousHandovers.reclaim(sessionId));

    assertThat(readSession(sessionId).getConsultant().getId()).isEqualTo(PREVIOUS_ID);
    assertThat(homeserver.powerOf(room, PREVIOUS_MXID)).isEqualTo(100);
    assertThat(homeserver.canPost(room, PREVIOUS_MXID)).isTrue();
    assertThat(homeserver.powerOf(room, COLLEAGUE_MXID)).isEqualTo(-1);
    assertThat(homeserver.canPost(room, COLLEAGUE_MXID)).isFalse();
  }

  @Test
  void rolledBackTakeoverWithThePreviousOwnerPresentLeavesNoRoomAdminBehind() {
    Long sessionId = givenAcceptedCase(false);
    String room = roomOf(sessionId);
    homeserver.member(room, COLLEAGUE_MXID, 0); // silent department member, never removed again

    // The request commits in its own transaction. Fail after ownership is written but before
    // that transaction commits, rather than rolling back an unrelated outer transaction.
    doThrow(new IllegalStateException("takeover fails before commit"))
        .when(handoverEmails)
        .ownershipGranted(any(CaseHandoverRequest.class));
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> handovers.requestAccess(sessionId, "ASSIGNMENT_ENDED", "Moved on."))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("takeover fails before commit");

    assertThat(readSession(sessionId).getConsultant().getId()).isEqualTo(PREVIOUS_ID);
    assertThat(homeserver.powerOf(room, COLLEAGUE_MXID)).isZero();
    assertThat(homeserver.isMember(room, PREVIOUS_MXID)).isTrue();
  }

  @Test
  void failedJoinLeavesTheCaseWithItsOwnerAndTheRoomUntouched() {
    Long sessionId = givenAcceptedCase(false);
    String room = roomOf(sessionId);
    homeserver.memberLeaves(room, ADMIN_MXID);
    homeserver.memberLeaves(room, PREVIOUS_MXID);

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                transactions.execute(
                    ignored -> handovers.requestAccess(sessionId, "ASSIGNMENT_ENDED", "Moved on.")))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException
                .class);

    assertThat(readSession(sessionId).getConsultant().getId()).isEqualTo(PREVIOUS_ID);
    assertThat(homeserver.isMember(room, COLLEAGUE_MXID)).isFalse();
    assertThat(
            caseHandoverRequestRepository
                .findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
                    sessionId, COLLEAGUE_ID))
        .isEmpty();
    verify(repairService, never()).enqueueRemoval(any(), any(), any(), any(), any());
  }

  // ── world building ────────────────────────────────────────────────────────

  /**
   * An accepted case owned by the previous counsellor, with the Matrix room as ORISO provisions it:
   * owner at power 100, the advice seeker and the technical admin. A normal enquiry-origin case
   * additionally has the department's colleagues as silent members; a directly assigned one never
   * does.
   */
  private Long givenAcceptedCase(boolean directlyAssigned) {
    String room = homeserver.createRoom(PREVIOUS_MXID);
    homeserver.member(room, ASKER_MXID, 0).member(room, ADMIN_MXID, 0);
    Long sessionId =
        transactions.execute(
            ignored -> {
              LocalDateTime now = LocalDateTime.now();
              return sessionRepository
                  .save(
                      Session.builder()
                          .user(userRepository.findById(USER_ID).orElseThrow())
                          .consultant(consultantRepository.findById(PREVIOUS_ID).orElseThrow())
                          .tenantId(TENANT_ID)
                          .agencyId(AGENCY_ID)
                          .mainTopicId(TOPIC_ID)
                          .consultingTypeId(0)
                          .registrationType(REGISTERED)
                          .conversationType(ConversationType.AGENCY_COUNSELLING)
                          .postcode("00000")
                          .languageCode(LanguageCode.de)
                          .status(IN_PROGRESS)
                          .teamSession(false)
                          .isConsultantDirectlySet(directlyAssigned)
                          .matrixRoomId(room)
                          .createDate(now)
                          .updateDate(now)
                          .ownershipRevision(0L)
                          .rowVersion(0L)
                          .build())
                  .getId();
            });
    sessionIds.add(sessionId);
    return sessionId;
  }

  private String roomOf(Long sessionId) {
    return readSession(sessionId).getMatrixRoomId();
  }

  private Session readSession(Long sessionId) {
    return transactions.execute(
        ignored -> {
          Session session = sessionRepository.findById(sessionId).orElseThrow();
          session.getConsultant().getId();
          return session;
        });
  }

  private CaseHandoverRequest storedRequest(Long sessionId) {
    return transactions.execute(
        ignored ->
            caseHandoverRequestRepository
                .findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
                    sessionId, COLLEAGUE_ID)
                .get(0));
  }

  private CaseHandoverService handoverService(
      String consultantId, CaseHandoverReasonPolicy.CodeEnum reason) {
    return handoverService(
        consultantId,
        reason,
        mock(de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService.class));
  }

  private CaseHandoverService handoverService(
      String consultantId,
      CaseHandoverReasonPolicy.CodeEnum reason,
      de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService readOnly) {
    var accounts = mock(UserAccountService.class);
    when(accounts.retrieveValidatedConsultant())
        .thenAnswer(
            ignored ->
                transactions.execute(
                    tx -> {
                      Consultant consultant =
                          consultantRepository.findById(consultantId).orElseThrow();
                      // The department check reads the topics, possibly after this transaction.
                      org.hibernate.Hibernate.initialize(consultant.getConsultantTopics());
                      return consultant;
                    }));
    var caller = mock(AuthenticatedUser.class);
    when(caller.getUserId()).thenReturn(consultantId);
    when(caller.isConsultant()).thenReturn(true);

    var cache = mock(CaseHandoverPolicyCacheService.class);
    var policy =
        new CaseHandoverReasonPolicy()
            .code(reason)
            .enabled(new BooleanPermissionPolicy(null).value(true))
            .accessAllowed(new BooleanPermissionPolicy(null).value(true))
            .clientConsent(new ConsentPermissionPolicy(null).value(CaseHandoverConsentValue.NONE));
    var policies = new CaseHandoverPolicies().reasons(Map.of(reason.name(), policy));
    when(cache.getEffective(TENANT_ID)).thenReturn(policies);
    when(cache.getCurrent(TENANT_ID))
        .thenReturn(new CaseHandoverPolicyCacheService.CurrentPolicy(true, policies));

    return new CaseHandoverService(
        caseHandoverRequestRepository,
        mock(SessionSupervisorFacade.class),
        caseHandoverReasonPolicyRepository,
        cache,
        sessionRepository,
        ownershipService,
        consultantAgencyRepository,
        accounts,
        eventNotificationService,
        handoverEmails,
        homeserver.gateway(),
        repairService,
        systemMessages,
        mock(ConsultantService.class),
        caller,
        new ConsultantDisplayNameResolver(),
        mock(ScheduledTaskClaimService.class),
        Clock.systemUTC(),
        transactionManager,
        mock(AgencyService.class),
        mock(AdminScope.class),
        mock(MembersOnlyChatAccess.class),
        de.caritas.cob.userservice.api.service.chat.CrossTraegerNamesFixture.unrestricted(),
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.service.agency.CaseSharingGate.class),
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.port.out.MatrixRoomMembershipLookup.class),
        readOnly);
  }

  /** The production read-only service, talking to the fake homeserver; only Matrix is faked. */
  private de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService realReadOnly() {
    return new de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService(
        new de.caritas.cob.userservice.api.adapters.matrix.MatrixTeamSessionRoomAccess(
            homeserver.gateway()),
        consultantRepository,
        sessionSupervisorRepository,
        sessionRepository,
        ownerWrites);
  }

  /**
   * A marked 1:1 case (read-only for colleagues, not Teamberatung) that the colleague covers: the
   * temporary takeover committed and the after-commit enforcement made the original counsellor a
   * reader, so the cover holds 100 and the original -1.
   */
  private Long givenCoveredReadOnlyCase(
      de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService readOnly) {
    Long sessionId = givenAcceptedCase(false);
    transactions.executeWithoutResult(
        ignored -> {
          Session session = sessionRepository.findById(sessionId).orElseThrow();
          session.setTeamReadOnlySince(LocalDateTime.now());
          sessionRepository.save(session);
        });
    var temporaryCover = CaseHandoverReasonPolicy.CodeEnum.COUNSELLOR_IS_ILL;
    transactions.execute(
        ignored ->
            handoverService(COLLEAGUE_ID, temporaryCover, readOnly)
                .requestAccess(sessionId, "UNPLANNED_ABSENCE", "Temporary cover."));
    readOnly.enforceSafely(sessionId);
    String room = roomOf(sessionId);
    assertThat(readSession(sessionId).getConsultant().getId()).isEqualTo(COLLEAGUE_ID);
    assertThat(homeserver.powerOf(room, COLLEAGUE_MXID)).isEqualTo(100);
    assertThat(homeserver.powerOf(room, PREVIOUS_MXID)).isEqualTo(-1);
    return sessionId;
  }

  private static Consultant consultant(String id, String matrixUserId, LocalDateTime now) {
    return Consultant.builder()
        .id(id)
        .matrixUserId(matrixUserId)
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
        .tenantId(TENANT_ID)
        .status(ConsultantStatus.IN_PROGRESS)
        .createDate(now)
        .updateDate(now)
        .build();
  }
}
