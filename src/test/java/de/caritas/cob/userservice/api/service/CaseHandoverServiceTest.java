package de.caritas.cob.userservice.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.matrix.FakeSynapseHomeserver;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixInviteUserException;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.CaseHandoverConsentMode;
import de.caritas.cob.userservice.api.model.CaseHandoverReasonPolicy;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseSharingModel;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantTopic;
import de.caritas.cob.userservice.api.model.HandoverCandidate;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.SessionTopic;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CaseHandoverReasonPolicyRepository;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.CaseHandoverService.CaseHandoverRecipient;
import de.caritas.cob.userservice.api.service.CaseHandoverService.CaseHandoverStatus;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import de.caritas.cob.userservice.api.service.notification.CaseHandoverEmailNotification;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.session.SessionOwnershipService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverConsentValue;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.LoggerFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CaseHandoverServiceTest {

  @Mock private de.caritas.cob.userservice.api.service.agency.CaseSharingGate caseSharingGate;

  @Mock
  private de.caritas.cob.userservice.api.port.out.MatrixRoomMembershipLookup
      matrixRoomMembershipLookup;

  @org.mockito.Spy
  private de.caritas.cob.userservice.api.service.chat.CrossTraegerNames crossTraegerNames =
      de.caritas.cob.userservice.api.service.chat.CrossTraegerNamesFixture.unrestricted();

  @InjectMocks private CaseHandoverService caseHandoverService;

  @Mock
  private de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService
      teamSessionReadOnlyService;

  @Mock
  private de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess membersOnlyChatAccess;

  @Mock private CaseHandoverRequestRepository caseHandoverRequestRepository;
  @Mock private CaseHandoverReasonPolicyRepository caseHandoverReasonPolicyRepository;
  @Mock private CaseHandoverPolicyCacheService caseHandoverPolicyCacheService;
  @Mock private SessionRepository sessionRepository;
  @Mock private SessionOwnershipService sessionOwnershipService;
  @Mock private ConsultantAgencyRepository consultantAgencyRepository;
  @Mock private UserAccountService userAccountService;
  @Mock private EventNotificationService eventNotificationService;
  @Mock private CaseHandoverEmailNotification caseHandoverEmailNotification;
  @Mock private MatrixSynapseService matrixSynapseService;
  @Mock private CaseHandoverMatrixRepairService matrixRepairService;
  @Mock private MatrixSessionSystemMessageService matrixSessionSystemMessageService;
  @Mock private SessionSupervisorFacade sessionSupervisorFacade;
  @Mock private ConsultantService consultantService;
  @Mock private AuthenticatedUser authenticatedUser;
  @Mock private ScheduledTaskClaimService scheduledTaskClaimService;
  @Mock private PlatformTransactionManager transactionManager;
  @Mock private TransactionStatus transactionStatus;
  @Mock private AgencyService agencyService;
  @Mock private AdminScope adminScope;
  @Spy private Clock clock = Clock.fixed(Instant.parse("2026-08-16T10:00:00Z"), ZoneOffset.UTC);

  // The real rule, not a mock: ConsultantDisplayNameResolver is the single place that decides
  // which counsellor name may appear in client-facing handover copy (ADR-002 §2, #1200).
  @Spy
  private ConsultantDisplayNameResolver consultantDisplayNameResolver =
      new ConsultantDisplayNameResolver();

  private Consultant requester;
  private Consultant previous;
  private User asker;
  private Session session;

  @Test
  void canonicalMasterOffHidesEnabledReasonsWithoutChangingTheirPreferences() {
    installAuthoritativePolicies(false);

    assertThat(caseHandoverService.listReasons(7L)).isEmpty();
    verifyNoInteractions(caseHandoverRequestRepository, matrixSynapseService);
  }

  @Test
  void canonicalMasterOffDeniesANewGrantBeforeAnyHandoverEffect() {
    installAuthoritativePolicies(false);
    assignPersistedRequestId(901L);

    assertThrows(
        ForbiddenException.class,
        () -> caseHandoverService.requestAccess(123L, "UNPLANNED_ABSENCE", "cover"));

    verify(caseHandoverRequestRepository, never()).save(any());
    verifyNoInteractions(
        sessionOwnershipService,
        matrixSynapseService,
        caseHandoverEmailNotification,
        eventNotificationService);
    assertThat(session.getConsultant()).isSameAs(previous);
  }

  @Test
  void canonicalMasterOffDeniesPendingClientApprovalBeforeGrantEffects() {
    installAuthoritativePolicies(false);
    var request = pendingTakeoverConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    assertThrows(
        ForbiddenException.class, () -> caseHandoverService.resolveClientConsent(123L, 88L, true));

    verify(caseHandoverRequestRepository, never()).save(any());
    verifyNoInteractions(
        sessionOwnershipService,
        matrixSynapseService,
        caseHandoverEmailNotification,
        eventNotificationService);
  }

  @Test
  void canonicalMasterToggleRestoresMixedReasonPreferencesAndKeepsAdminReadRaw() {
    var client = installAuthoritativePolicies(true);
    var on = authoritativePolicies(7L, true);
    var off = authoritativePolicies(7L, false);
    when(client.getTenantPermissionPolicies(7L)).thenReturn(on, off, on);
    var before = caseHandoverService.listReasons(7L);
    assertThat(before).isNotEmpty().allMatch(CaseHandoverService.CaseHandoverReason::isEnabled);
    assertThat(caseHandoverService.listReasons(7L)).isEmpty();
    TenantContext.setCurrentTenant(7L);
    try {
      var configured = caseHandoverService.listReasonPolicies(7L);
      assertThat(configured)
          .anyMatch(CaseHandoverService.CaseHandoverReason::isEnabled)
          .anyMatch(reason -> !reason.isEnabled());
    } finally {
      TenantContext.clear();
    }
    assertThat(caseHandoverService.listReasons(7L))
        .extracting(CaseHandoverService.CaseHandoverReason::getCode)
        .containsExactlyElementsOf(
            before.stream().map(CaseHandoverService.CaseHandoverReason::getCode).toList());
    verify(client, times(3)).getTenantPermissionPolicies(7L);
  }

  @Test
  void canonicalMasterOnGrantsUsingOneSnapshotIncludingNotificationCopy() {
    var client = installAuthoritativePolicies(true);
    assignPersistedRequestId(901L);

    assertThat(caseHandoverService.requestAccess(123L, "UNPLANNED_ABSENCE", "cover").getStatus())
        .isEqualTo("GRANTED");

    verify(client).getTenantPermissionPolicies(7L);
    verify(sessionOwnershipService).updateOwner(eq(session), eq(requester), any(), any());
    verify(caseHandoverEmailNotification).ownershipGranted(any());
    // ORISO-Frontend#2714: a grant without asking still informs the advice seeker by mail.
    verify(caseHandoverEmailNotification).clientInformed(any());
  }

  @Test
  void canonicalMasterOffDeniesExtensionWithoutAlteringAnExistingGrant() {
    installAuthoritativePolicies(false);
    var grant = activeAdviceGrant(CaseHandoverRequest.Status.GRANTED);
    var expiry = grant.getExpiresAt();

    assertThrows(ForbiddenException.class, () -> caseHandoverService.extendCoAccess(123L));

    assertThat(grant.getExpiresAt()).isEqualTo(expiry);
    assertThat(grant.getExtendedAt()).isNull();
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void canonicalMasterOffDeniesCreatingAnOfferBeforeNotifications() {
    installAuthoritativePolicies(false);
    var recipient = eligibleConsultant("recipient", "Recipient");
    session.setConsultant(requester);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));

    assertThrows(
        ForbiddenException.class,
        () ->
            caseHandoverService.createOffer(
                123L, "recipient", "UNPLANNED_ABSENCE", null, 0L, UUID.randomUUID()));

    verify(caseHandoverRequestRepository, never()).save(any());
    verifyNoInteractions(
        matrixSynapseService, caseHandoverEmailNotification, eventNotificationService);
  }

  @Test
  void canonicalMasterOffDeniesRecipientAcceptanceButStillPermitsDeclining() {
    var client = installAuthoritativePolicies(false);
    var recipient = eligibleConsultant("recipient", "Recipient");
    var request = pushRequest(recipient, UUID.randomUUID());
    session.setConsultant(requester);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    when(authenticatedUser.getUserId()).thenReturn(recipient.getId());
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(501L, 123L))
        .thenReturn(Optional.of(request));

    assertThrows(
        ForbiddenException.class,
        () -> caseHandoverService.resolveRecipientDecision(123L, 501L, true));
    verify(caseHandoverRequestRepository, never()).save(any());
    verifyNoInteractions(
        sessionOwnershipService, matrixSynapseService, caseHandoverEmailNotification);
    assertThat(caseHandoverService.resolveRecipientDecision(123L, 501L, false).getStatus())
        .isEqualTo("RECIPIENT_DECLINED");
    verify(client).getTenantPermissionPolicies(7L);
  }

  @Test
  void canonicalMasterOffDoesNotBlockClientDeclineCleanup() {
    var client = installAuthoritativePolicies(false);
    var request = pendingTakeoverConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    assertThat(caseHandoverService.resolveClientConsent(123L, 88L, false).getStatus())
        .isEqualTo("CLIENT_CONSENT_DECLINED");
    verifyNoInteractions(client, sessionOwnershipService, matrixSynapseService);
  }

  @Test
  void canonicalMasterOffRemainsOffDuringProviderOutage() {
    var client = installAuthoritativePolicies(false);
    assertThat(caseHandoverService.listReasons(7L)).isEmpty();
    when(client.getTenantPermissionPolicies(7L)).thenThrow(new IllegalStateException("offline"));

    assertThat(caseHandoverService.listReasons(7L)).isEmpty();
    assertThrows(
        ForbiddenException.class,
        () -> caseHandoverService.requestAccess(123L, "UNPLANNED_ABSENCE", "cover"));
    verify(caseHandoverRequestRepository, never()).save(any());
    verifyNoInteractions(matrixSynapseService, caseHandoverEmailNotification);
  }

  @Test
  void reasonsWithoutAmbientTenantUseTheAuthenticatedConsultantsStoredTenant() {
    var client = installAuthoritativePolicies(false);
    TenantContext.clear();

    assertThat(caseHandoverService.listReasons()).isEmpty();

    verify(client).getTenantPermissionPolicies(7L);
  }

  @Test
  void noAmbientOrStoredTenantCannotUseGlobalDefaults() {
    var client = installAuthoritativePolicies(true);
    TenantContext.clear();
    requester.setTenantId(null);

    assertThrows(ServiceUnavailableException.class, () -> caseHandoverService.listReasons());
    verifyNoInteractions(client);
  }

  @ParameterizedTest
  @CsvSource({
    "OPT_IN,OPT_OUT,false,ASK_BEFORE_ACCESS,true",
    "OPT_IN,OPT_IN,false,ASK_BEFORE_ACCESS,false",
    "OPT_OUT,NONE,false,INFORM,true",
    "NONE,NONE,false,INFORM,true",
    "OPT_IN,NONE,true,ALWAYS_ASK,false",
    "NONE,NONE,true,ALWAYS_ASK,false"
  })
  void consentRule_strictestAllowedReasonOrPersonalChoiceWins(
      String first, String second, boolean alwaysAsk, String rule, boolean withoutAsking) {
    installConsentRulePolicies(
        ruleReason("COUNSELLOR_ASKED_FOR_ADVICE", first, true, true),
        ruleReason("COUNSELLOR_ON_HOLIDAY", second, true, true));
    session.setAlwaysAskBeforeAdditionalAccess(alwaysAsk);

    var effective = consentRuleForOwner();

    assertThat(effective.rule().name()).isEqualTo(rule);
    assertThat(effective.someAccessWithoutAsking()).isEqualTo(withoutAsking);
  }

  @Test
  void consentRule_ignoresDisabledAndDeniedReasons() {
    installConsentRulePolicies(
        ruleReason("COUNSELLOR_ASKED_FOR_ADVICE", "NONE", true, true),
        ruleReason("COUNSELLOR_ON_HOLIDAY", "OPT_IN", false, true),
        ruleReason("OTHER_EMERGENCY", "OPT_IN", true, false));

    assertThat(consentRuleForOwner().rule().name()).isEqualTo("INFORM");
  }

  @Test
  void consentRule_teamCounsellingIsReportedWhateverTheReasonsSay() {
    session.setCaseSharingModel(CaseSharingModel.TEAM_COUNSELLING);
    session.setAlwaysAskBeforeAdditionalAccess(true);

    assertThat(consentRuleForOwner().rule().name()).isEqualTo("TEAM_COUNSELLING");
    verifyNoInteractions(caseHandoverPolicyCacheService);
  }

  @Test
  void consentRule_switchedOffHandoverPromisesNoAdditionalAccess() {
    installAuthoritativePolicies(false);

    assertThat(consentRuleForOwner().rule().name()).isEqualTo("NO_ADDITIONAL_ACCESS");
  }

  @Test
  void consentRule_centreWithoutCaseHandoverPromisesNoAdditionalAccess() {
    installConsentRulePolicies(ruleReason("COUNSELLOR_ASKED_FOR_ADVICE", "OPT_IN", true, true));
    org.mockito.Mockito.doThrow(
            new de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException(
                de.caritas.cob.userservice.api.exception.httpresponses.customheader
                    .HttpStatusExceptionReason.FEATURE_DISABLED,
                HttpStatus.FORBIDDEN))
        .when(caseSharingGate)
        .requireCaseHandover(any(), any(), any(), any());

    assertThat(consentRuleForOwner().rule().name()).isEqualTo("NO_ADDITIONAL_ACCESS");
  }

  @Test
  void consentRule_refusesAnybodyButTheOwningAdviceSeeker() {
    User other = new User();
    other.setUserId("somebody-else");
    when(userAccountService.retrieveValidatedUser()).thenReturn(other);
    when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);

    assertThrows(ForbiddenException.class, () -> caseHandoverService.getEffectiveConsentRule(123L));
    verifyNoInteractions(caseHandoverPolicyCacheService);
  }

  private CaseHandoverService.EffectiveConsentRule consentRuleForOwner() {
    asker.setTenantId(7L);
    when(userAccountService.retrieveValidatedUser()).thenReturn(asker);
    when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
    TenantContext.setCurrentTenant(7L);
    try {
      return caseHandoverService.getEffectiveConsentRule(123L);
    } finally {
      TenantContext.clear();
    }
  }

  private de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverReasonPolicy
      ruleReason(String code, String consent, boolean enabled, boolean accessAllowed) {
    return tenantPolicy(
        code,
        code,
        de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverConsentValue
            .fromValue(consent),
        accessAllowed,
        enabled,
        null);
  }

  private void installConsentRulePolicies(
      de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverReasonPolicy...
          reasons) {
    var response = authoritativePolicies(7L, true);
    var byCode =
        new java.util.LinkedHashMap<
            String,
            de.caritas.cob.userservice.tenantadminservice.generated.web.model
                .CaseHandoverReasonPolicy>();
    for (var reason : reasons) byCode.put(String.valueOf(reason.getCode()), reason);
    response.getCaseHandoverPolicies().setReasons(byCode);
    var current =
        new CaseHandoverPolicyCacheService.CurrentPolicy(true, response.getCaseHandoverPolicies());
    org.mockito.Mockito.doReturn(current).when(caseHandoverPolicyCacheService).getCurrent(7L);
  }

  private TenantCaseHandoverPolicyReadClient installAuthoritativePolicies(boolean enabled) {
    var client = org.mockito.Mockito.mock(TenantCaseHandoverPolicyReadClient.class);
    var repository =
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.port.out.TenantCaseHandoverPolicyCacheRepository.class);
    var snapshots =
        new java.util.HashMap<
            Long, de.caritas.cob.userservice.api.model.TenantCaseHandoverPolicyCache>();
    when(repository.findById(anyLong()))
        .thenAnswer(call -> Optional.ofNullable(snapshots.get(call.getArgument(0))));
    when(repository.save(any()))
        .thenAnswer(
            call -> {
              de.caritas.cob.userservice.api.model.TenantCaseHandoverPolicyCache saved =
                  call.getArgument(0);
              snapshots.put(saved.getTenantId(), saved);
              return saved;
            });
    when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
    when(scheduledTaskClaimService.tryClaim(anyString(), any())).thenReturn(true);
    when(client.getTenantPermissionPolicies(7L)).thenReturn(authoritativePolicies(7L, enabled));
    var actualCache =
        new CaseHandoverPolicyCacheService(
            repository, client, scheduledTaskClaimService, clock, transactionManager);
    org.springframework.test.util.ReflectionTestUtils.setField(
        caseHandoverService, "caseHandoverPolicyCacheService", actualCache);
    return client;
  }

  private de.caritas.cob.userservice.tenantadminservice.generated.web.model.TenantPermissionPolicies
      authoritativePolicies(Long tenantId, boolean enabled) {
    return new de.caritas.cob.userservice.tenantadminservice.generated.web.model
            .TenantPermissionPolicies()
        .tenantId(tenantId)
        .policies(
            Map.of(
                "caseHandoverEnabled",
                new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                        .BooleanPermissionPolicy(null)
                    .value(enabled)
                    .mode(
                        de.caritas.cob.userservice.tenantadminservice.generated.web.model
                            .PermissionPolicyMode.ENFORCED)))
        .caseHandoverPolicies(defaultTenantPolicies());
  }

  /** The topic every default fixture case and the requester share. */
  private static final Long DEFAULT_TOPIC_ID = 1L;

  @BeforeEach
  void setUp() {
    // MatrixSynapseService also implements the lookup, so @InjectMocks may pick either mock.
    org.springframework.test.util.ReflectionTestUtils.setField(
        caseHandoverService, "matrixRoomMembershipLookup", matrixRoomMembershipLookup);
    // The caller reaches the TenantContext's Träger; none means a single-tenant platform.
    lenient()
        .when(adminScope.current())
        .thenAnswer(
            call ->
                TenantContext.getCurrentTenant() == null
                    ? new AdminScope.Platform()
                    : new AdminScope.Tenant(TenantContext.getCurrentTenant()));
    requester = consultant("requester", "Requesting Counsellor");
    previous = consultant("previous", "Previous Counsellor");

    ConsultantAgency requesterAgency = new ConsultantAgency();
    requesterAgency.setAgencyId(10L);
    requesterAgency.setConsultant(requester);
    requester.setConsultantAgencies(Set.of(requesterAgency));

    asker = new User();
    asker.setUserId("asker");
    asker.setUsername("asker");
    asker.setTenantId(7L);

    session = new Session();
    session.setId(123L);
    session.setAgencyId(10L);
    session.setConsultant(previous);
    session.setUser(asker);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setMatrixRoomId(null);
    session.setTenantId(7L);
    session.setPostcode("12345");
    session.setLanguageCode(LanguageCode.de);
    session.setMainTopicId(DEFAULT_TOPIC_ID);
    session.setCreateDate(LocalDateTime.now());
    session.setUpdateDate(LocalDateTime.now());

    when(userAccountService.retrieveValidatedConsultant()).thenReturn(requester);
    when(consultantService.getConsultant("requester")).thenReturn(Optional.of(requester));
    when(authenticatedUser.getUserId()).thenReturn(requester.getId());
    when(userAccountService.retrieveValidatedUser()).thenReturn(asker);
    when(sessionRepository.findById(123L)).thenReturn(Optional.of(session));
    org.mockito.Mockito.lenient()
        .when(sessionRepository.findByIdForUpdate(org.mockito.ArgumentMatchers.anyLong()))
        .thenAnswer(call -> sessionRepository.findById(call.getArgument(0)));
    when(sessionOwnershipService.updateOwner(
            any(Session.class), any(Consultant.class), any(SessionStatus.class), any()))
        .thenAnswer(
            invocation -> {
              Session target = invocation.getArgument(0);
              Consultant owner = invocation.getArgument(1);
              target.setConsultant(owner);
              target.setOwnershipRevision(target.getOwnershipRevision() + 1);
              return new SessionOwnershipService.OwnershipChange(
                  target.getId(), owner.getId(), target.getOwnershipRevision());
            });
    when(caseHandoverReasonPolicyRepository.findByEnabledTrueOrderByDisplayOrderAscCodeAsc())
        .thenReturn(List.of());
    when(caseHandoverReasonPolicyRepository.findAllByOrderByDisplayOrderAscCodeAsc())
        .thenReturn(List.of());
    when(caseHandoverPolicyCacheService.getEffective(any())).thenReturn(defaultTenantPolicies());
    when(caseHandoverPolicyCacheService.getCurrent(any()))
        .thenAnswer(
            call -> {
              var policies = caseHandoverPolicyCacheService.getEffective(call.getArgument(0));
              if (policies == null)
                throw new ServiceUnavailableException("synthetic missing fixture authority");
              return new CaseHandoverPolicyCacheService.CurrentPolicy(true, policies);
            });
    when(caseHandoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(List.of());
    when(caseHandoverRequestRepository.findBySessionIdAndStatusOrderByCreatedAtDesc(
            123L, CaseHandoverRequest.Status.GRANTED))
        .thenReturn(List.of());
    when(caseHandoverRequestRepository.save(any(CaseHandoverRequest.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    // By default the previous owner is still a room member (their token does the inviting); the
    // #1422 tests below cover the owner having left.
    when(matrixSynapseService.getRoomMembers(anyString()))
        .thenAnswer(
            invocation ->
                Optional.of(
                    previous.getMatrixUserId() == null
                        ? List.<String>of()
                        : List.of(previous.getMatrixUserId())));
    // Revoking co-access gives the requester their member power level back first (#200).
    when(matrixSynapseService.setUserPowerLevel(anyString(), anyString(), eq(0), anyString()))
        .thenReturn(true);
    when(scheduledTaskClaimService.tryClaim(anyString(), any())).thenReturn(true);
    when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
  }

  @ParameterizedTest
  @EnumSource(
      value = CaseHandoverConsentValue.class,
      names = {"NONE", "OPT_OUT"})
  void requestAccess_standingAskParksCoAccessWithoutMatrixGrant(CaseHandoverConsentValue baseline) {
    session.setAlwaysAskBeforeAdditionalAccess(true);
    session.setMatrixRoomId("!case:example.org");
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(tenantPolicies("Support", 180, baseline, Set.of()));
    var status = caseHandoverService.requestAccess(123L, "COUNSELLOR_ASKED_FOR_ADVICE", "support");
    assertEquals("PENDING_CLIENT_CONSENT", status.getStatus());
    assertEquals(CaseHandoverConsentMode.OPT_IN, status.getClientConsent());
    assertFalse(status.isCanViewContent());
    assertEquals(previous, session.getConsultant());
    verify(matrixSynapseService, never()).getRoomMembers(anyString());
  }

  @Test
  void aMembersOnlyCaseCannotCreateAHandoverForAnAgencyColleague() {
    when(membersOnlyChatAccess.concerns(session)).thenReturn(true);
    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> caseHandoverService.requestAccess(123L, "COUNSELLOR_ASKED_FOR_ADVICE", "Advice"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"requestAccess", "resolveClientConsent", "updateConsentPreference"})
  void aMembersOnlyCaseRefusesEveryHandoverMutation(String mutation) {
    when(membersOnlyChatAccess.concerns(session)).thenReturn(true);
    // A pending request exists, so only the members-only guard can produce the refusal.
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(1L, 123L))
        .thenReturn(Optional.of(pendingConsentRequest()));
    when(caseHandoverRequestRepository.findByIdAndSessionId(1L, 123L))
        .thenReturn(Optional.of(pendingConsentRequest()));
    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> mutate(mutation));
    verify(caseHandoverRequestRepository, never()).findByIdAndSessionId(any(), any());
    verify(sessionRepository, never()).updateAdditionalAccessPreference(any(), anyBoolean());
    verify(caseHandoverRequestRepository, never()).save(any());
    verifyNoInteractions(matrixSynapseService);
  }

  private void mutate(String mutation) {
    switch (mutation) {
      case "requestAccess" ->
          caseHandoverService.requestAccess(123L, "COUNSELLOR_ASKED_FOR_ADVICE", "support");
      case "resolveClientConsent" -> caseHandoverService.resolveClientConsent(123L, 1L, true);
      default -> caseHandoverService.updateConsentPreference(123L, false);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"requestAccess", "resolveClientConsent", "updateConsentPreference"})
  void aRejectedEnquiryRefusesEveryHandoverMutation(String mutation) {
    session.setStatus(SessionStatus.REJECTED);
    session.setMatrixRoomId("!case:example.org");
    assertThrows(ConflictException.class, () -> mutate(mutation));
    verify(sessionRepository, never()).updateAdditionalAccessPreference(any(), anyBoolean());
    verify(caseHandoverRequestRepository, never()).save(any());
    verifyNoInteractions(matrixSynapseService);
  }

  @Test
  void requestAccess_standingOffDoesNotWeakenBaselineOptIn() {
    var status = caseHandoverService.requestAccess(123L, "COUNSELLOR_ASKED_FOR_ADVICE", "support");
    assertEquals("PENDING_CLIENT_CONSENT", status.getStatus());
    assertFalse(status.isCanViewContent());
  }

  @Test
  void consentPreference_disablingDoesNotRewriteAnAlreadyPendingRequest() {
    session.setAlwaysAskBeforeAdditionalAccess(true);
    asker.setTenantId(7L);
    TenantContext.setCurrentTenant(7L);
    try {
      var first = caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "cover");
      ArgumentCaptor<CaseHandoverRequest> capture =
          ArgumentCaptor.forClass(CaseHandoverRequest.class);
      verify(caseHandoverRequestRepository).save(capture.capture());
      var frozen = capture.getValue();
      when(caseHandoverRequestRepository
              .findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(123L, "requester"))
          .thenReturn(List.of(frozen));
      caseHandoverService.updateConsentPreference(123L, false);
      assertFalse(caseHandoverService.getConsentPreference(123L).alwaysAskBeforeAdditionalAccess());
      var stillPending = caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "cover");
      assertEquals(first.getStatus(), stillPending.getStatus());
      assertEquals(CaseHandoverConsentMode.OPT_IN, frozen.getClientConsent());
      assertEquals(previous, session.getConsultant());
      verify(caseHandoverRequestRepository).save(any());
      frozen.setId(99L);
      when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(99L, 123L))
          .thenReturn(Optional.of(frozen));
      when(caseHandoverRequestRepository.findByIdAndSessionId(99L, 123L))
          .thenReturn(Optional.of(frozen));
      var approved = caseHandoverService.resolveClientConsent(123L, 99L, true);
      assertEquals("GRANTED", approved.getStatus());
      assertEquals(requester, session.getConsultant());
      assertFalse(caseHandoverService.getConsentPreference(123L).alwaysAskBeforeAdditionalAccess());
    } finally {
      TenantContext.clear();
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "other-owner",
        "wrong-tenant",
        "technical-tenant",
        "missing-tenant",
        "user-tenant"
      })
  void consentPreference_rejectsReadAndSaveOutsideOwnerTenant(String scenario) {
    asker.setTenantId(7L);
    TenantContext.setCurrentTenant(7L);
    switch (scenario) {
      case "other-owner" -> {
        User other = new User();
        other.setUserId("other");
        other.setTenantId(7L);
        when(userAccountService.retrieveValidatedUser()).thenReturn(other);
      }
      case "wrong-tenant" -> TenantContext.setCurrentTenant(8L);
      case "technical-tenant" -> TenantContext.setCurrentTenant(0L);
      case "missing-tenant" -> TenantContext.clear();
      case "user-tenant" -> asker.setTenantId(8L);
      default -> throw new AssertionError(scenario);
    }
    try {
      assertThrows(ForbiddenException.class, () -> caseHandoverService.getConsentPreference(123L));
      assertThrows(
          ForbiddenException.class, () -> caseHandoverService.updateConsentPreference(123L, true));
      assertFalse(session.isAlwaysAskBeforeAdditionalAccess());
      verify(sessionRepository, never()).save(any());
      verify(sessionRepository, never()).updateAdditionalAccessPreference(anyLong(), anyBoolean());
    } finally {
      TenantContext.clear();
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = de.caritas.cob.userservice.api.model.ConversationType.class,
      names = {"LIVE_CHAT", "INTERNAL_GROUP", "SELF_HELP"})
  void consentPreference_rejectsOutOfScopeConversations(
      de.caritas.cob.userservice.api.model.ConversationType type) {
    asker.setTenantId(7L);
    TenantContext.setCurrentTenant(7L);
    session.setConversationType(type);
    try {
      assertThrows(ForbiddenException.class, () -> caseHandoverService.getConsentPreference(123L));
      assertThrows(
          ForbiddenException.class, () -> caseHandoverService.updateConsentPreference(123L, true));
      verify(sessionRepository, never()).save(any());
      verify(sessionRepository, never()).updateAdditionalAccessPreference(anyLong(), anyBoolean());
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void consentPreference_rejectsLegacyLiveChatWithNullModality() {
    asker.setTenantId(7L);
    TenantContext.setCurrentTenant(7L);
    session.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    try {
      assertThrows(ForbiddenException.class, () -> caseHandoverService.getConsentPreference(123L));
      assertThrows(
          ForbiddenException.class, () -> caseHandoverService.updateConsentPreference(123L, true));
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void consentPreference_singleTenantInstallationStillUsesOwnerAndScopeChecks() {
    ReflectionTestUtils.setField(caseHandoverService, "preferenceMultitenancyEnabled", false);
    TenantContext.clear();
    try {
      assertTrue(
          caseHandoverService
              .updateConsentPreference(123L, true)
              .alwaysAskBeforeAdditionalAccess());
      assertTrue(caseHandoverService.getConsentPreference(123L).alwaysAskBeforeAdditionalAccess());
      User other = new User();
      other.setUserId("other");
      when(userAccountService.retrieveValidatedUser()).thenReturn(other);
      assertThrows(
          ForbiddenException.class, () -> caseHandoverService.updateConsentPreference(123L, false));
    } finally {
      ReflectionTestUtils.setField(caseHandoverService, "preferenceMultitenancyEnabled", true);
    }
  }

  @Test
  void consentPreference_ownerSavesAndReadsItWithoutResolvingAnExistingRequest() {
    asker.setTenantId(7L);
    TenantContext.setCurrentTenant(7L);
    when(sessionRepository.findByIdForUpdate(123L)).thenReturn(Optional.of(session));
    try {
      assertFalse(caseHandoverService.getConsentPreference(123L).alwaysAskBeforeAdditionalAccess());
      var saved = caseHandoverService.updateConsentPreference(123L, true);
      assertEquals(123L, saved.sessionId());
      assertTrue(caseHandoverService.getConsentPreference(123L).alwaysAskBeforeAdditionalAccess());
      assertEquals(previous, session.getConsultant());
      assertFalse(Boolean.TRUE.equals(session.getSupervisionOptedOut()));
      verify(sessionRepository).updateAdditionalAccessPreference(123L, true);
      verify(sessionRepository, never()).save(any());
      verify(caseHandoverRequestRepository, never()).save(any());
      verify(matrixSynapseService, never()).getRoomMembers(anyString());
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void requestAccess_standingAskPreventsTakeoverBeforeSpecificApproval() {
    session.setAlwaysAskBeforeAdditionalAccess(true);
    session.setMatrixRoomId("!case:example.org");

    var status = caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "cover");

    assertEquals("PENDING_CLIENT_CONSENT", status.getStatus());
    assertEquals(CaseHandoverConsentMode.OPT_IN, status.getClientConsent());
    assertFalse(status.isCanViewContent());
    assertEquals(previous, session.getConsultant());
    verify(sessionRepository, never()).save(any());
    verify(matrixSynapseService, never()).getRoomMembers(anyString());
  }

  @Test
  void requestAccess_failsClosedWhenNoTenantPolicyCanBeEnforced() {
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenThrow(new ServiceUnavailableException("synthetic outage"));

    assertThrows(
        ServiceUnavailableException.class,
        () -> caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "cover"));

    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void listReasons_keepsResolvedPoliciesIsolatedByTenant() {
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(tenantPolicies("Rat ben\u00f6tigt", 15));
    when(caseHandoverPolicyCacheService.getEffective(8L))
        .thenReturn(tenantPolicies("Advice needed", 345));

    var tenantSeven = caseHandoverService.listReasons(7L);
    var tenantEight = caseHandoverService.listReasons(8L);

    assertEquals("Rat ben\u00f6tigt", tenantSeven.get(0).getLabel());
    assertEquals(15, tenantSeven.get(0).getMaxAccessDurationMinutes());
    assertEquals("Advice needed", tenantEight.get(0).getLabel());
    assertEquals(345, tenantEight.get(0).getMaxAccessDurationMinutes());
  }

  @Test
  void listReasons_mapsTheExplicitTenantOptOutWithoutInventingAnApprovalRole() {
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(
            tenantPolicies(
                "Rat benötigt",
                180,
                de.caritas.cob.userservice.tenantadminservice.generated.web.model
                    .CaseHandoverConsentValue.OPT_OUT,
                Set.of()));

    var reason = caseHandoverService.listReasons(7L).get(0);

    assertEquals(CaseHandoverConsentMode.OPT_OUT, reason.getClientConsent());
    assertFalse(reason.isClientConsentRequired());
  }

  @Test
  void listReasons_preservesLegacyClientConsentPolicyMode() {
    var policies = tenantPolicies("Rat benötigt", 180);
    var advice = policies.getReasons().get("COUNSELLOR_ASKED_FOR_ADVICE");
    advice.setClientConsent(null);
    advice
        .getClientConsentRequired()
        .setMode(
            de.caritas.cob.userservice.tenantadminservice.generated.web.model.PermissionPolicyMode
                .SUGGESTED);
    when(caseHandoverPolicyCacheService.getEffective(7L)).thenReturn(policies);

    var reason = caseHandoverService.listReasons(7L).get(0);

    assertEquals("SUGGESTED", reason.getClientConsentMode());
  }

  @Test
  void listReasonsTreatsAnExplicitlyEmptyTenantPolicyAsNoAllowedReasons() {
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(
            new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                    .CaseHandoverPolicies()
                .reasons(Map.of()));

    assertTrue(caseHandoverService.listReasons(7L).isEmpty());
    verify(caseHandoverReasonPolicyRepository, never())
        .findByEnabledTrueOrderByDisplayOrderAscCodeAsc();
  }

  @Test
  void requestAccessUsesTenantContextForLegacySessionsWithoutTenantId() {
    session.setTenantId(null);
    TenantContext.setCurrentTenant(7L);
    try {
      caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Cover");
    } finally {
      TenantContext.clear();
    }

    verify(caseHandoverPolicyCacheService, atLeastOnce()).getEffective(7L);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(longs = {0, -1})
  void explicitInvalidSessionTenantCannotBorrowTheContextTenant(long invalidTenant) {
    session.setTenantId(invalidTenant);
    TenantContext.setCurrentTenant(7L);
    try {
      assertThrows(
          ServiceUnavailableException.class,
          () -> caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Cover"));
      verify(caseHandoverPolicyCacheService, never()).getCurrent(any());
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void legacySessionCannotBorrowAContextNotMatchingItsStoredAskerTenant() {
    session.setTenantId(null);
    TenantContext.setCurrentTenant(8L);
    try {
      assertThrows(
          ServiceUnavailableException.class,
          () -> caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Cover"));
      verify(caseHandoverPolicyCacheService, never()).getCurrent(any());
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void unguardedPullRejectsAnOwnershipChangeDuringItsPolicyLookupBeforeEffects() {
    org.mockito.Mockito.doAnswer(
            call -> {
              session.setOwnershipRevision(session.getOwnershipRevision() + 1);
              return new CaseHandoverPolicyCacheService.CurrentPolicy(
                  true, defaultTenantPolicies());
            })
        .when(caseHandoverPolicyCacheService)
        .getCurrent(7L);
    assertThrows(
        ConflictException.class,
        () -> caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Cover"));
    verify(caseHandoverRequestRepository, never()).save(any());
    verifyNoInteractions(matrixSynapseService, sessionOwnershipService);
  }

  @Test
  void unrelatedSessionRowVersionChangeDoesNotInvalidateAFreshAuthorizedPull() {
    org.mockito.Mockito.doAnswer(
            call -> {
              session.setRowVersion(session.getRowVersion() + 1);
              return new CaseHandoverPolicyCacheService.CurrentPolicy(
                  true, defaultTenantPolicies());
            })
        .when(caseHandoverPolicyCacheService)
        .getCurrent(7L);
    assignPersistedRequestId(901L);
    caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Cover");
    verify(caseHandoverRequestRepository).save(any());
    verify(caseHandoverPolicyCacheService).getCurrent(7L);
  }

  @Test
  void listReasonsRejectsApprovalRolesWithoutAnImplementedWorkflow() {
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(
            tenantPolicies(
                "Rat benötigt", 180, CaseHandoverConsentValue.OPT_IN, Set.of("SUPERVISOR")));

    assertThrows(ServiceUnavailableException.class, () -> caseHandoverService.listReasons(7L));
  }

  @Test
  void updateReasonPoliciesWritesThroughToTenantServiceOwnedPolicy() {
    when(caseHandoverPolicyCacheService.updateEffective(eq(7L), any()))
        .thenAnswer(invocation -> invocation.getArgument(1));
    TenantContext.setCurrentTenant(7L);
    try {
      var updated =
          caseHandoverService.updateReasonPolicies(
              null,
              List.of(
                  CaseHandoverService.CaseHandoverReason.builder()
                      .code("COUNSELLOR_IS_ILL")
                      .label("Ausfall aktualisiert")
                      .enabled(true)
                      .accessAllowed(true)
                      .clientConsent(CaseHandoverConsentMode.NONE)
                      .build()));

      assertEquals("Ausfall aktualisiert", updated.get(3).getLabel());
      verify(caseHandoverPolicyCacheService).updateEffective(eq(7L), any());
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void updateReasonPolicies_omittedExplanationLevelPreservesStoredRequiredLevel() {
    givenExplanationLevel("COUNSELLOR_IS_ILL", "REQUIRED");
    when(caseHandoverPolicyCacheService.updateEffective(eq(7L), any()))
        .thenAnswer(invocation -> invocation.getArgument(1));
    TenantContext.setCurrentTenant(7L);
    try {
      var labelOnlyUpdate =
          CaseHandoverService.CaseHandoverReason.builder()
              .code("COUNSELLOR_IS_ILL")
              .label("Ausfall aktualisiert")
              .enabled(true)
              .accessAllowed(true)
              .clientConsent(CaseHandoverConsentMode.NONE)
              .build();

      assertNull(labelOnlyUpdate.getExplanationLevel());
      caseHandoverService.updateReasonPolicies(null, List.of(labelOnlyUpdate));

      ArgumentCaptor<
              de.caritas.cob.userservice.tenantadminservice.generated.web.model
                  .CaseHandoverPolicies>
          written =
              ArgumentCaptor.forClass(
                  de.caritas.cob.userservice.tenantadminservice.generated.web.model
                      .CaseHandoverPolicies.class);
      verify(caseHandoverPolicyCacheService).updateEffective(eq(7L), written.capture());
      assertEquals(
          de.caritas.cob.userservice.tenantadminservice.generated.web.model
              .CaseHandoverExplanationLevel.REQUIRED,
          written
              .getValue()
              .getReasons()
              .get("COUNSELLOR_IS_ILL")
              .getExplanationLevel()
              .getValue());
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void updateReasonPolicies_explicitOffDisablesStoredRequiredExplanationLevel() {
    givenExplanationLevel("COUNSELLOR_IS_ILL", "REQUIRED");
    when(caseHandoverPolicyCacheService.updateEffective(eq(7L), any()))
        .thenAnswer(invocation -> invocation.getArgument(1));
    TenantContext.setCurrentTenant(7L);
    try {
      caseHandoverService.updateReasonPolicies(
          null,
          List.of(
              CaseHandoverService.CaseHandoverReason.builder()
                  .code("COUNSELLOR_IS_ILL")
                  .label("Ausfall aktualisiert")
                  .enabled(true)
                  .accessAllowed(true)
                  .clientConsent(CaseHandoverConsentMode.NONE)
                  .explanationLevel("OFF")
                  .build()));

      ArgumentCaptor<
              de.caritas.cob.userservice.tenantadminservice.generated.web.model
                  .CaseHandoverPolicies>
          written =
              ArgumentCaptor.forClass(
                  de.caritas.cob.userservice.tenantadminservice.generated.web.model
                      .CaseHandoverPolicies.class);
      verify(caseHandoverPolicyCacheService).updateEffective(eq(7L), written.capture());
      assertEquals(
          de.caritas.cob.userservice.tenantadminservice.generated.web.model
              .CaseHandoverExplanationLevel.OFF,
          written
              .getValue()
              .getReasons()
              .get("COUNSELLOR_IS_ILL")
              .getExplanationLevel()
              .getValue());
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void updateReasonPolicies_appliesTypedConsentValueAndModeFromAdminPayload() {
    when(caseHandoverPolicyCacheService.updateEffective(eq(7L), any()))
        .thenAnswer(invocation -> invocation.getArgument(1));
    TenantContext.setCurrentTenant(7L);
    try {
      caseHandoverService.updateReasonPolicies(
          null,
          List.of(
              CaseHandoverService.CaseHandoverReason.builder()
                  .code("COUNSELLOR_ASKED_FOR_ADVICE")
                  .label("Rat benötigt")
                  .enabled(true)
                  .accessAllowed(true)
                  .clientConsent(CaseHandoverConsentMode.OPT_OUT)
                  .clientConsentMode("SUGGESTED")
                  .clientConsentRequired(false)
                  .maxAccessDurationMinutes(180)
                  .build()));

      ArgumentCaptor<
              de.caritas.cob.userservice.tenantadminservice.generated.web.model
                  .CaseHandoverPolicies>
          written =
              ArgumentCaptor.forClass(
                  de.caritas.cob.userservice.tenantadminservice.generated.web.model
                      .CaseHandoverPolicies.class);
      verify(caseHandoverPolicyCacheService).updateEffective(eq(7L), written.capture());
      var advice = written.getValue().getReasons().get("COUNSELLOR_ASKED_FOR_ADVICE");
      assertEquals(
          de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverConsentValue
              .OPT_OUT,
          advice.getClientConsent().getValue());
      assertEquals(
          de.caritas.cob.userservice.tenantadminservice.generated.web.model.PermissionPolicyMode
              .SUGGESTED,
          advice.getClientConsent().getMode());
      assertEquals(
          de.caritas.cob.userservice.tenantadminservice.generated.web.model.PermissionPolicyMode
              .SUGGESTED,
          advice.getClientConsentRequired().getMode());
      assertEquals(Boolean.FALSE, advice.getClientConsentRequired().getValue());
    } finally {
      TenantContext.clear();
    }
  }

  /**
   * #1131 acceptance: an admin picks Opt-Out and a non-default duration, saves, reloads. Both
   * values have to survive the write-through and come back on the response the card re-reads.
   */
  @Test
  void updateReasonPolicies_persistsAChangedDurationAndReturnsItOnTheSameResponse() {
    when(caseHandoverPolicyCacheService.updateEffective(eq(7L), any()))
        .thenAnswer(invocation -> invocation.getArgument(1));
    TenantContext.setCurrentTenant(7L);
    try {
      var updated =
          caseHandoverService.updateReasonPolicies(
              null,
              List.of(
                  CaseHandoverService.CaseHandoverReason.builder()
                      .code("COUNSELLOR_ASKED_FOR_ADVICE")
                      .label("Rat benötigt")
                      .enabled(true)
                      .accessAllowed(true)
                      .clientConsent(CaseHandoverConsentMode.OPT_OUT)
                      .clientConsentMode("SUGGESTED")
                      .clientConsentRequired(false)
                      .maxAccessDurationMinutes(90)
                      .build()));

      ArgumentCaptor<
              de.caritas.cob.userservice.tenantadminservice.generated.web.model
                  .CaseHandoverPolicies>
          written =
              ArgumentCaptor.forClass(
                  de.caritas.cob.userservice.tenantadminservice.generated.web.model
                      .CaseHandoverPolicies.class);
      verify(caseHandoverPolicyCacheService).updateEffective(eq(7L), written.capture());
      var advice = written.getValue().getReasons().get("COUNSELLOR_ASKED_FOR_ADVICE");
      assertEquals(90, advice.getMaxAccessDurationMinutes().getValue());

      var response =
          updated.stream()
              .filter(reason -> "ADVICE_REQUESTED".equals(reason.getCode()))
              .findFirst()
              .orElseThrow();
      assertEquals(90, response.getMaxAccessDurationMinutes());
      assertEquals(CaseHandoverConsentMode.OPT_OUT, response.getClientConsent());
      assertEquals("SUGGESTED", response.getClientConsentMode());
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void updateReasonPolicies_rejectsUnknownPolicyMode() {
    TenantContext.setCurrentTenant(7L);
    try {
      assertThrows(
          BadRequestException.class,
          () ->
              caseHandoverService.updateReasonPolicies(
                  null,
                  List.of(
                      CaseHandoverService.CaseHandoverReason.builder()
                          .code("COUNSELLOR_ASKED_FOR_ADVICE")
                          .label("Rat benötigt")
                          .enabled(true)
                          .accessAllowed(true)
                          .clientConsent(CaseHandoverConsentMode.OPT_IN)
                          .clientConsentMode("LOCKED")
                          .build())));
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void listReasons_doesNotHideInvalidTenantPolicyBehindTheLegacyFallback() {
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(tenantPolicies("Rat benötigt", 10));
    when(caseHandoverReasonPolicyRepository.findByEnabledTrueOrderByDisplayOrderAscCodeAsc())
        .thenReturn(
            List.of(reasonPolicy("COUNSELLOR_ASKED_FOR_ADVICE", "Legacy", true, true, true, 10)));

    assertThrows(BadRequestException.class, () -> caseHandoverService.listReasons(7L));
  }

  @Test
  void requestAccess_usesTenantResolvedAdviceDurationAndTemplate() {
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(tenantPolicies("Rat ben\u00f6tigt", 15));

    caseHandoverService.requestAccess(123L, "COUNSELLOR_ASKED_FOR_ADVICE", "Zweitmeinung");

    ArgumentCaptor<CaseHandoverRequest> request =
        ArgumentCaptor.forClass(CaseHandoverRequest.class);
    verify(caseHandoverRequestRepository).save(request.capture());
    assertEquals("Rat ben\u00f6tigt", request.getValue().getReasonLabel());
    assertEquals(15, request.getValue().getMaxAccessDurationMinutes());
    assertEquals(CaseHandoverRequest.Status.PENDING_CLIENT_CONSENT, request.getValue().getStatus());
    assertNull(request.getValue().getExpiresAt());
  }

  @Test
  void requestAccess_optOutGrantsCoAccessImmediatelyAndLeavesTheClientDecisionOpen() {
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(
            tenantPolicies(
                "Rat benötigt",
                180,
                de.caritas.cob.userservice.tenantadminservice.generated.web.model
                    .CaseHandoverConsentValue.OPT_OUT,
                Set.of()));

    var status =
        caseHandoverService.requestAccess(123L, "COUNSELLOR_ASKED_FOR_ADVICE", "Zweitmeinung");

    assertEquals("GRANTED_PENDING_CLIENT_OPTOUT", status.getStatus());
    assertTrue(status.isCanViewContent());
    assertEquals(CaseHandoverConsentMode.OPT_OUT, status.getClientConsent());
    ArgumentCaptor<CaseHandoverRequest> request =
        ArgumentCaptor.forClass(CaseHandoverRequest.class);
    verify(caseHandoverRequestRepository).save(request.capture());
    assertEquals(
        CaseHandoverRequest.Status.GRANTED_PENDING_CLIENT_OPTOUT, request.getValue().getStatus());
    assertEquals(CaseHandoverConsentMode.OPT_OUT, request.getValue().getClientConsent());
    assertEquals(LocalDateTime.of(2026, 8, 16, 13, 0), request.getValue().getExpiresAt());
  }

  @ParameterizedTest
  @CsvSource({
    "de, 'Vorläufiger Zugriff einer Beratungsperson', 'Requesting Counsellor hat vorläufig Zugriff auf deinen Fall. Du kannst diesen Zugriff ablehnen.'",
    "en, 'Temporary counsellor access', 'Requesting Counsellor currently has access to your case. You can decline this access.'"
  })
  void requestAccess_optOutNotificationSaysAccessIsAlreadyActive(
      String language, String expectedTitle, String expectedDescription) {
    session.setLanguageCode(LanguageCode.getByCode(language));
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(
            tenantPolicies(
                "Rat benötigt",
                180,
                de.caritas.cob.userservice.tenantadminservice.generated.web.model
                    .CaseHandoverConsentValue.OPT_OUT,
                Set.of()));
    when(caseHandoverRequestRepository.save(any(CaseHandoverRequest.class)))
        .thenAnswer(
            invocation -> {
              CaseHandoverRequest saved = invocation.getArgument(0);
              saved.setId(88L);
              return saved;
            });

    caseHandoverService.requestAccess(123L, "COUNSELLOR_ASKED_FOR_ADVICE", "Zweitmeinung");

    verify(eventNotificationService)
        .createEvent(
            eq("asker"),
            eq("case.handover.consent.requested"),
            eq(EventNotificationService.CATEGORY_SYSTEM),
            eq(expectedTitle),
            eq(expectedDescription),
            any(),
            anyString(),
            eq(123L),
            eq(7L));
  }

  @Test
  void resolveClientConsent_optOutApprovalKeepsStaffPolicyDetailsOutOfClientResponse() {
    var request =
        CaseHandoverRequest.builder()
            .id(103L)
            .session(session)
            .requesterConsultant(requester)
            .previousConsultant(previous)
            .reasonCode("COUNSELLOR_ASKED_FOR_ADVICE")
            .reasonLabel("Internal reason")
            .explanation("Internal explanation")
            .status(CaseHandoverRequest.Status.GRANTED_PENDING_CLIENT_OPTOUT)
            .accessType(CaseHandoverRequest.AccessType.CO_ACCESS)
            .clientConsent(CaseHandoverConsentMode.OPT_OUT)
            .policyAuthority("tenant-service-resolved")
            .auditOutcome("ACCESS_GRANTED_PENDING_CLIENT_OPTOUT")
            .createdAt(LocalDateTime.of(2026, 8, 16, 10, 0))
            .matrixMembershipAdded(true)
            .tenantId(7L)
            .build();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(103L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(103L, 123L))
        .thenReturn(Optional.of(request));

    var status = caseHandoverService.resolveClientConsent(123L, 103L, true);

    assertEquals("GRANTED", status.getStatus());
    assertNull(status.getReasonCode());
    assertNull(status.getReasonLabel());
    assertNull(status.getPolicyAuthority());
  }

  @Test
  void resolveClientConsent_acceptsLegacyPendingStatusCreatedBeforeConsentModeMigration() {
    var request =
        CaseHandoverRequest.builder()
            .id(104L)
            .session(session)
            .requesterConsultant(requester)
            .previousConsultant(previous)
            .reasonCode("COUNSELLOR_ASKED_FOR_ADVICE")
            .status(CaseHandoverRequest.Status.PENDING)
            .clientConsent(CaseHandoverConsentMode.OPT_IN)
            .createdAt(LocalDateTime.of(2026, 8, 16, 10, 0))
            .tenantId(7L)
            .build();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(104L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(104L, 123L))
        .thenReturn(Optional.of(request));

    var status = caseHandoverService.resolveClientConsent(123L, 104L, false);

    assertEquals("CLIENT_CONSENT_DECLINED", status.getStatus());
    verify(caseHandoverRequestRepository).save(request);
  }

  @Test
  void resolveClientConsent_optOutDeclineImmediatelyRevokesCoAccess() {
    var request =
        CaseHandoverRequest.builder()
            .id(101L)
            .session(session)
            .requesterConsultant(requester)
            .previousConsultant(previous)
            .reasonCode("COUNSELLOR_ASKED_FOR_ADVICE")
            .reasonLabel("Rat benötigt")
            .explanation("Zweitmeinung")
            .status(CaseHandoverRequest.Status.GRANTED_PENDING_CLIENT_OPTOUT)
            .accessType(CaseHandoverRequest.AccessType.CO_ACCESS)
            .clientConsent(CaseHandoverConsentMode.OPT_OUT)
            .clientConsentRequired(false)
            .policyAuthority("tenant-service-resolved")
            .auditOutcome("ACCESS_GRANTED_PENDING_CLIENT_OPTOUT")
            .createdAt(LocalDateTime.of(2026, 8, 16, 10, 0))
            .matrixMembershipAdded(true)
            .tenantId(7L)
            .build();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(101L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(101L, 123L))
        .thenReturn(Optional.of(request));
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.getRoomMembers("!room:matrix"))
        .thenReturn(Optional.of(java.util.List.of("@requester:matrix", "@previous:matrix")));
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(matrixSynapseService.removeUserFromRoom(
            "!room:matrix", "@requester:matrix", "previous-token"))
        .thenReturn(true);

    var status = caseHandoverService.resolveClientConsent(123L, 101L, false);

    assertEquals("CLIENT_CONSENT_DECLINED", status.getStatus());
    assertFalse(status.isCanViewContent());
    assertEquals("CLIENT_CONSENT_DECLINED", status.getAuditOutcome());
    verify(matrixSynapseService)
        .setUserPowerLevel("!room:matrix", "@requester:matrix", 0, "previous-token");
    verify(matrixSynapseService)
        .removeUserFromRoom("!room:matrix", "@requester:matrix", "previous-token");
  }

  @Test
  void resolveClientConsent_optOutDeclineDoesNotReverseACompletedTakeover() {
    session.setConsultant(requester);
    var request =
        CaseHandoverRequest.builder()
            .id(102L)
            .session(session)
            .requesterConsultant(requester)
            .previousConsultant(previous)
            .reasonCode("COUNSELLOR_IS_ILL")
            .reasonLabel("Unplanned absence")
            .explanation("Vertretung")
            .status(CaseHandoverRequest.Status.GRANTED_PENDING_CLIENT_OPTOUT)
            .accessType(CaseHandoverRequest.AccessType.TAKEOVER)
            .clientConsent(CaseHandoverConsentMode.OPT_OUT)
            .clientConsentRequired(false)
            .policyAuthority("tenant-service-resolved")
            .auditOutcome("ACCESS_GRANTED_PENDING_CLIENT_OPTOUT")
            .createdAt(LocalDateTime.of(2026, 8, 16, 10, 0))
            .tenantId(7L)
            .build();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(102L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(102L, 123L))
        .thenReturn(Optional.of(request));

    var status = caseHandoverService.resolveClientConsent(123L, 102L, false);

    assertEquals("GRANTED", status.getStatus());
    assertEquals("CLIENT_OPTOUT_DECLINED_AFTER_TAKEOVER", status.getAuditOutcome());
    assertEquals(requester, session.getConsultant());
  }

  @Test
  void requestAccess_grantsAndActivatesCounsellor_WhenPolicyDoesNotRequireClientConsent() {
    CaseHandoverStatus status =
        caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Colleague is unavailable.");

    assertEquals("GRANTED", status.getStatus());
    assertTrue(status.isCanViewContent());
    assertFalse(status.isClientConsentRequired());
    assertEquals(requester, session.getConsultant());
    verify(sessionOwnershipService)
        .updateOwner(eq(session), eq(requester), eq(SessionStatus.IN_PROGRESS), any());
    verify(eventNotificationService, atLeastOnce())
        .createEvent(any(), any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void requestAccess_identicalOperationReturnsStoredPullResultWithoutRepeatingEffects() {
    UUID operationId = UUID.fromString("68fc1ae0-ed6d-4a28-909d-2592f6891b21");
    CaseHandoverRequest stored = grantedRequest(requester);
    stored.setOperationId(operationId);
    stored.setExpectedOwnershipRevision(0L);
    stored.setExplanation("Urgent cover");
    when(caseHandoverRequestRepository.findByInitiatorConsultantIdAndOperationId(
            "requester", operationId))
        .thenReturn(Optional.of(stored));

    CaseHandoverStatus result =
        requestAccess(123L, "UNPLANNED_ABSENCE", "Urgent cover", 0L, operationId);

    assertEquals("GRANTED", result.getStatus());
    verify(caseHandoverRequestRepository, never()).save(any());
    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
  }

  @Test
  void requestAccess_sameOperationWithChangedPullPayloadConflicts() {
    UUID operationId = UUID.fromString("68fc1ae0-ed6d-4a28-909d-2592f6891b21");
    CaseHandoverRequest stored = grantedRequest(requester);
    stored.setOperationId(operationId);
    stored.setExpectedOwnershipRevision(0L);
    stored.setExplanation("Original explanation");
    when(caseHandoverRequestRepository.findByInitiatorConsultantIdAndOperationId(
            "requester", operationId))
        .thenReturn(Optional.of(stored));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class,
        () -> requestAccess(123L, "UNPLANNED_ABSENCE", "Changed explanation", 0L, operationId));
  }

  @Test
  void requestAccess_replayOfOffReasonAcceptsTheTextThatWasDropped() {
    givenExplanationLevel("COUNSELLOR_IS_ILL", "REQUIRED");
    UUID operationId = UUID.fromString("68fc1ae0-ed6d-4a28-909d-2592f6891b21");
    CaseHandoverRequest stored = grantedRequest(requester);
    stored.setOperationId(operationId);
    stored.setExpectedOwnershipRevision(0L);
    stored.setExplanation("");
    stored.setExplanationLevel("OFF");
    when(caseHandoverRequestRepository.findByInitiatorConsultantIdAndOperationId(
            "requester", operationId))
        .thenReturn(Optional.of(stored));

    CaseHandoverStatus result =
        requestAccess(123L, "UNPLANNED_ABSENCE", "typed anyway", 0L, operationId);

    assertEquals("GRANTED", result.getStatus());
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void requestAccess_replayOfBlankOptionalExplanationWithNewTextConflicts() {
    UUID operationId = UUID.fromString("68fc1ae0-ed6d-4a28-909d-2592f6891b21");
    CaseHandoverRequest stored = grantedRequest(requester);
    stored.setOperationId(operationId);
    stored.setExpectedOwnershipRevision(0L);
    stored.setExplanation("");
    stored.setExplanationLevel("OPTIONAL");
    when(caseHandoverRequestRepository.findByInitiatorConsultantIdAndOperationId(
            "requester", operationId))
        .thenReturn(Optional.of(stored));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class,
        () -> requestAccess(123L, "UNPLANNED_ABSENCE", "Added later", 0L, operationId));
  }

  @Test
  void createOffer_replayWithTextOfOfferStoredWithoutTextConflictsUnlessReasonIsOff() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    UUID operationId = UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d");
    CaseHandoverRequest stored = pushRequest(recipient, operationId);
    stored.setExplanation(null);
    stored.setExplanationLevel("OPTIONAL");
    when(caseHandoverRequestRepository.findByInitiatorConsultantIdAndOperationId(
            "requester", operationId))
        .thenReturn(Optional.of(stored));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class,
        () ->
            caseHandoverService.createOffer(
                123L, "recipient", "UNPLANNED_ABSENCE", "Added later", 0L, operationId));
  }

  @Test
  void requestAccess_rejectsFreshOperationFromStaleOwnershipPeriod() {
    session.setOwnershipRevision(2L);

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class,
        () ->
            requestAccess(
                123L,
                "UNPLANNED_ABSENCE",
                "Urgent cover",
                1L,
                UUID.fromString("f0378720-261a-439b-9bb5-f27510191544")));

    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void requestAccess_legacyPullRemainsAvailableAfterPreviousOwnership() {
    when(caseHandoverRequestRepository.findByPreviousConsultantId("requester"))
        .thenReturn(
            List.of(
                CaseHandoverRequest.builder()
                    .session(session)
                    .status(CaseHandoverRequest.Status.GRANTED)
                    .build()));
    CaseHandoverStatus status =
        caseHandoverService.requestAccess(123L, "UNPLANNED_ABSENCE", "Urgent cover");
    assertEquals("GRANTED", status.getStatus());
    verify(sessionOwnershipService).updateOwner(eq(session), eq(requester), any(), any());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void requestAccess_partialOperationGuardFailsBeforeAnySideEffect(boolean includeRevision) {
    assertThrows(
        BadRequestException.class,
        () ->
            caseHandoverService.requestAccess(
                123L,
                "UNPLANNED_ABSENCE",
                "Urgent cover",
                includeRevision ? 0L : null,
                includeRevision ? null : UUID.randomUUID()));
    verify(caseHandoverRequestRepository, never()).save(any());
    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
  }

  @Test
  void requestAccess_rejectsFreshRequesterFromAnotherPositiveTenantBeforeAnyEffects() {
    requester.setTenantId(8L);

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () ->
            requestAccess(
                123L,
                "UNPLANNED_ABSENCE",
                "Urgent cover",
                0L,
                UUID.fromString("3ada2ad1-86a3-4480-aef2-e5231f25e1d7")));

    verify(caseHandoverRequestRepository, never()).save(any());
    verify(sessionRepository, never()).save(any());
    verifyNoInteractions(
        sessionOwnershipService,
        matrixSynapseService,
        matrixSessionSystemMessageService,
        eventNotificationService,
        caseHandoverEmailNotification);
  }

  @Test
  void requestAccess_rejectsFreshAbsentRequesterBeforeAnyEffects() {
    requester.setAbsent(true);

    assertThrows(
        ForbiddenException.class,
        () ->
            requestAccess(
                123L,
                "UNPLANNED_ABSENCE",
                "Urgent cover",
                0L,
                UUID.fromString("68762962-2cfc-4b13-91b4-bc31e66f9de0")));

    verify(caseHandoverRequestRepository, never()).save(any());
    verify(sessionRepository, never()).save(any());
    verifyNoInteractions(
        sessionOwnershipService,
        matrixSynapseService,
        matrixSessionSystemMessageService,
        eventNotificationService,
        caseHandoverEmailNotification);
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "false,NONE,NONE", "false,OPT_OUT,OPT_OUT", "false,OPT_IN,OPT_IN",
    "true,NONE,OPT_IN", "true,OPT_OUT,OPT_IN", "true,OPT_IN,OPT_IN"
  })
  void createOffer_freezesStandingPreferenceWithoutWeakeningReasonPolicy(
      boolean alwaysAsk, CaseHandoverConsentValue baseline, CaseHandoverConsentMode expected) {
    session.setConsultant(requester);
    session.setAlwaysAskBeforeAdditionalAccess(alwaysAsk);
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    var policies = defaultTenantPolicies();
    policies.getReasons().get("COUNSELLOR_IS_ILL").getClientConsent().setValue(baseline);
    when(caseHandoverPolicyCacheService.getEffective(7L)).thenReturn(policies);

    var result =
        caseHandoverService.createOffer(
            123L, "recipient", "UNPLANNED_ABSENCE", null, 0L, UUID.randomUUID());

    assertEquals(expected, result.getClientConsent());
    assertEquals(expected == CaseHandoverConsentMode.OPT_IN, result.isClientConsentRequired());
    assertEquals("PENDING_RECIPIENT_ACCEPTANCE", result.getStatus());
    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
    verify(caseHandoverEmailNotification, never()).ownershipGranted(any());
  }

  @ParameterizedTest
  // anonymous sessions are live chats, where the case sharing gate refuses any handover (#1687)
  @org.junit.jupiter.params.provider.CsvSource({
    "REGISTERED,AGENCY_COUNSELLING,OPT_IN",
    "REGISTERED,,OPT_IN"
  })
  void createOffer_standingPreferenceUsesExactCurrentConversationScope(
      Session.RegistrationType registration, String modality, CaseHandoverConsentMode expected) {
    session.setConsultant(requester);
    session.setAlwaysAskBeforeAdditionalAccess(true);
    session.setRegistrationType(registration);
    session.setConversationType(
        modality == null
            ? null
            : de.caritas.cob.userservice.api.model.ConversationType.valueOf(modality));
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    var result =
        caseHandoverService.createOffer(
            123L, "recipient", "UNPLANNED_ABSENCE", null, 0L, UUID.randomUUID());
    assertEquals(expected, result.getClientConsent());
  }

  @Test
  void createOffer_asksTheCaseSharingGateWithTheSessionsCentreTenantAndFormat() {
    session.setConsultant(requester);
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));

    caseHandoverService.createOffer(
        123L, "recipient", "UNPLANNED_ABSENCE", null, 0L, UUID.randomUUID());

    verify(caseSharingGate)
        .requireCaseHandover(
            10L,
            7L,
            de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING,
            null);
  }

  @Test
  void createOffer_asksTheCaseSharingGateWithTheModelTheCaseWasCreatedUnder() {
    // FE#2494 *4: the case keeps its model; the gate decides by the stamp, not the centre today.
    session.setConsultant(requester);
    session.setCaseSharingModel(
        de.caritas.cob.userservice.api.model.CaseSharingModel.CASE_HANDOVER);
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));

    caseHandoverService.createOffer(
        123L, "recipient", "UNPLANNED_ABSENCE", null, 0L, UUID.randomUUID());

    verify(caseSharingGate)
        .requireCaseHandover(
            10L,
            7L,
            de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING,
            de.caritas.cob.userservice.api.model.CaseSharingModel.CASE_HANDOVER);
  }

  @Test
  void createOffer_changesNothing_whenTheCaseSharingGateRefuses() {
    session.setConsultant(requester);
    session.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    session.setConversationType(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    org.mockito.Mockito.doThrow(new ForbiddenException("Case Handover exists only in Mailberatung"))
        .when(caseSharingGate)
        .requireCaseHandover(
            10L, 7L, de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT, null);

    assertThrows(
        ForbiddenException.class,
        () ->
            caseHandoverService.createOffer(
                123L, "recipient", "UNPLANNED_ABSENCE", null, 0L, UUID.randomUUID()));

    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
    verify(caseHandoverRequestRepository, never()).save(any());
    verify(caseHandoverEmailNotification, never()).ownershipGranted(any());
  }

  @ParameterizedTest
  @CsvSource({
    "NONE, GRANTED, ACCESS_GRANTED",
    "OPT_IN, PENDING_CLIENT_CONSENT, PENDING_CLIENT_CONSENT",
    "OPT_OUT, GRANTED_PENDING_CLIENT_OPTOUT, ACCESS_GRANTED_PENDING_CLIENT_OPTOUT"
  })
  void resolveRecipientDecision_preservesFrozenConsentAfterPreferenceAndPolicyChange(
      CaseHandoverConsentMode frozen, String status, String audit) {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request = pushRequest(recipient, UUID.randomUUID());
    request.setClientConsent(frozen);
    request.setClientConsentRequired(frozen == CaseHandoverConsentMode.OPT_IN);
    session.setConsultant(requester);
    session.setAlwaysAskBeforeAdditionalAccess(frozen == CaseHandoverConsentMode.NONE);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(501L, 123L))
        .thenReturn(Optional.of(request));
    var policies = defaultTenantPolicies();
    policies
        .getReasons()
        .get("COUNSELLOR_IS_ILL")
        .getClientConsent()
        .setValue(
            frozen == CaseHandoverConsentMode.NONE
                ? CaseHandoverConsentValue.OPT_IN
                : CaseHandoverConsentValue.NONE);
    when(caseHandoverPolicyCacheService.getEffective(7L)).thenReturn(policies);

    var result = caseHandoverService.resolveRecipientDecision(123L, 501L, true);
    assertEquals(frozen, result.getClientConsent());
    assertEquals(status, result.getStatus());
    assertEquals(audit, result.getAuditOutcome());
    assertEquals(LocalDateTime.now(clock), request.getRecipientDecisionAt());
    assertEquals(
        frozen == CaseHandoverConsentMode.OPT_IN ? null : LocalDateTime.now(clock),
        request.getResolvedAt());
    caseHandoverService.resolveRecipientDecision(123L, 501L, true);
    if (frozen == CaseHandoverConsentMode.OPT_IN) {
      verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
      verify(caseHandoverEmailNotification, times(1)).consentRequested(request);
      verify(caseHandoverEmailNotification, never()).ownershipGranted(any());
    } else {
      verify(sessionOwnershipService, times(1))
          .updateOwner(eq(session), eq(recipient), any(), any());
      verify(caseHandoverEmailNotification, times(1)).ownershipGranted(request);
    }
  }

  @Test
  void createOffer_persistsRecipientPendingWithoutGrantClientOrMailEffects() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    UUID operationId = UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d");
    session.setConsultant(requester);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    when(caseHandoverRequestRepository.save(any()))
        .thenAnswer(
            invocation -> {
              CaseHandoverRequest saved = invocation.getArgument(0);
              saved.setId(501L);
              return saved;
            });

    CaseHandoverStatus result =
        caseHandoverService.createOffer(
            123L, "recipient", "UNPLANNED_ABSENCE", null, 0L, operationId);

    assertEquals("PENDING_RECIPIENT_ACCEPTANCE", result.getStatus());
    assertEquals("PUSH", result.getDirection());
    assertEquals("requester", result.getInitiatorConsultantId());
    assertEquals("recipient", result.getRecipientConsultantId());
    assertEquals(operationId, result.getOperationId());
    assertEquals(requester, session.getConsultant());
    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
    verify(caseHandoverEmailNotification, never()).ownershipGranted(any(CaseHandoverRequest.class));
    verify(caseHandoverEmailNotification, never()).consentRequested(any(CaseHandoverRequest.class));
    verify(eventNotificationService)
        .createEventOnce(
            eq("case-handover-offer:501"),
            eq("recipient"),
            eq("case.handover.offer.received"),
            any(),
            any(),
            any(),
            any(),
            eq("/sessions/consultant/sessionView/session/123?caseHandoverRequestId=501"),
            eq(123L),
            eq(7L));
  }

  @Test
  void createOffer_requiredExplanationRefusesBlankBeforeSavingOrNotification() {
    givenExplanationLevel("COUNSELLOR_IS_ILL", "REQUIRED");
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    session.setConsultant(requester);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));

    assertThrows(
        BadRequestException.class,
        () ->
            caseHandoverService.createOffer(
                123L, "recipient", "UNPLANNED_ABSENCE", "   ", 0L, UUID.randomUUID()));

    verify(caseHandoverRequestRepository, never()).save(any(CaseHandoverRequest.class));
    verifyNoInteractions(eventNotificationService);
  }

  @Test
  void createOffer_optionalExplanationStoresTrimmedText() {
    givenExplanationLevel("COUNSELLOR_IS_ILL", "OPTIONAL");
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    session.setConsultant(requester);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    ArgumentCaptor<CaseHandoverRequest> captor = ArgumentCaptor.forClass(CaseHandoverRequest.class);

    caseHandoverService.createOffer(
        123L, "recipient", "UNPLANNED_ABSENCE", "  Planned cover.  ", 0L, UUID.randomUUID());

    verify(caseHandoverRequestRepository).save(captor.capture());
    assertEquals("Planned cover.", captor.getValue().getExplanation());
    assertEquals("OPTIONAL", captor.getValue().getExplanationLevel());
  }

  @Test
  void createOffer_offExplanationStoresNoText() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    session.setConsultant(requester);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    ArgumentCaptor<CaseHandoverRequest> captor = ArgumentCaptor.forClass(CaseHandoverRequest.class);

    caseHandoverService.createOffer(
        123L,
        "recipient",
        "UNPLANNED_ABSENCE",
        "This text must not be stored",
        0L,
        UUID.randomUUID());

    verify(caseHandoverRequestRepository).save(captor.capture());
    assertEquals("", captor.getValue().getExplanation());
    assertEquals("OFF", captor.getValue().getExplanationLevel());
  }

  @Test
  void createOffer_rejectsASecondOfferWhileOneIsStillOpen() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    session.setConsultant(requester);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    when(caseHandoverRequestRepository.findBySessionIdAndStatusOrderByCreatedAtDesc(
            123L, CaseHandoverRequest.Status.PENDING_RECIPIENT_ACCEPTANCE))
        .thenReturn(
            List.of(
                pushRequest(recipient, UUID.fromString("0d2b6a0e-61a4-4c3e-9f5e-1c7b8a9d0e11"))));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class,
        () ->
            caseHandoverService.createOffer(
                123L,
                "recipient",
                "UNPLANNED_ABSENCE",
                null,
                0L,
                UUID.fromString("7f0c2c1e-3b8a-4f6d-9a2e-5d4c3b2a1f00")));

    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void createOffer_rejectsEligibleRecipientFromAnotherTenant() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    recipient.setTenantId(8L);
    session.setConsultant(requester);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));

    assertThrows(
        ForbiddenException.class,
        () ->
            caseHandoverService.createOffer(
                123L,
                "recipient",
                "UNPLANNED_ABSENCE",
                null,
                0L,
                UUID.fromString("40273e18-97ec-4303-a6ec-98ba75091d3d")));

    verify(caseHandoverRequestRepository, never()).save(any());
  }

  /** FE#2851: the case goes back to a previous owner like to any other colleague. */
  @Test
  void createOffer_offersTheCaseBackToAPreviousOwner() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    session.setConsultant(requester);
    givenAnEarlierTakeoverFrom(recipient);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));

    CaseHandoverStatus result =
        caseHandoverService.createOffer(
            123L,
            "recipient",
            "UNPLANNED_ABSENCE",
            null,
            0L,
            UUID.fromString("82703c1d-536d-4f2e-9d49-ad18742a46a3"));

    assertEquals("PENDING_RECIPIENT_ACCEPTANCE", result.getStatus());
    assertEquals("recipient", result.getRecipientConsultantId());
    verify(caseHandoverRequestRepository).save(any(CaseHandoverRequest.class));
  }

  /** The case once moved from {@code previousOwner} to the current owner through a takeover. */
  private void givenAnEarlierTakeoverFrom(Consultant previousOwner) {
    CaseHandoverRequest takeover = grantedRequest(requester);
    takeover.setPreviousConsultant(previousOwner);
    takeover.setAccessType(CaseHandoverRequest.AccessType.TAKEOVER);
    when(caseHandoverRequestRepository.findBySessionId(123L)).thenReturn(List.of(takeover));
    when(caseHandoverRequestRepository.findByPreviousConsultantId(previousOwner.getId()))
        .thenReturn(List.of(takeover));
  }

  @Test
  void requestAccess_guardedPullPreservesAdviceCoAccessWithoutTransferringOwnership() {
    CaseHandoverStatus result =
        requestAccess(
            123L,
            "COUNSELLOR_ASKED_FOR_ADVICE",
            "Need advice, not ownership.",
            0L,
            UUID.fromString("40cd6572-b4b3-4b2f-b869-ac944142f110"));

    assertEquals("PENDING_CLIENT_CONSENT", result.getStatus());
    assertEquals("CO_ACCESS", result.getAccessType());
    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
    verify(caseHandoverEmailNotification).consentRequested(any(CaseHandoverRequest.class));
  }

  @Test
  void createOffer_adviceReasonFailsClosedBeforeRecipientOffer() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    session.setConsultant(requester);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));

    assertThrows(
        ForbiddenException.class,
        () ->
            caseHandoverService.createOffer(
                123L,
                "recipient",
                "COUNSELLOR_ASKED_FOR_ADVICE",
                null,
                0L,
                UUID.fromString("ab77f4f4-e88f-4eed-88ab-7f454b3d8fa6")));

    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void createOffer_identicalReplaySucceedsAfterInitiatorIsNoLongerOwner() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    UUID operationId = UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d");
    CaseHandoverRequest stored = pushRequest(recipient, operationId);
    stored.setStatus(CaseHandoverRequest.Status.GRANTED);
    session.setConsultant(recipient);
    session.setOwnershipRevision(1L);
    when(caseHandoverRequestRepository.findByInitiatorConsultantIdAndOperationId(
            "requester", operationId))
        .thenReturn(Optional.of(stored));

    CaseHandoverStatus result =
        caseHandoverService.createOffer(
            123L, "recipient", "UNPLANNED_ABSENCE", null, 0L, operationId);

    assertEquals("GRANTED", result.getStatus());
    verify(caseHandoverRequestRepository, never()).save(any());
    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
  }

  @Test
  void createOffer_sameOperationWithChangedTargetConflicts() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    UUID operationId = UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d");
    CaseHandoverRequest stored = pushRequest(recipient, operationId);
    when(caseHandoverRequestRepository.findByInitiatorConsultantIdAndOperationId(
            "requester", operationId))
        .thenReturn(Optional.of(stored));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class,
        () ->
            caseHandoverService.createOffer(
                123L, "other", "UNPLANNED_ABSENCE", null, 0L, operationId));
  }

  @Test
  void createOffer_rollbackDoesNotPublishRecipientEvent() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    session.setConsultant(requester);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    assignPersistedRequestId(501L);
    TransactionSynchronizationManager.initSynchronization();
    try {
      caseHandoverService.createOffer(
          123L,
          "recipient",
          "UNPLANNED_ABSENCE",
          null,
          0L,
          UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));

      verify(eventNotificationService, never())
          .createEventOnce(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void createOffer_afterCommitPublishesRecipientEventExactlyOnce() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    session.setConsultant(requester);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    assignPersistedRequestId(501L);
    TransactionSynchronizationManager.initSynchronization();
    try {
      caseHandoverService.createOffer(
          123L,
          "recipient",
          "UNPLANNED_ABSENCE",
          null,
          0L,
          UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
      // recipient's offer card + the offering counsellor's own "offer sent" timeline entry
      var callbacks = TransactionSynchronizationManager.getSynchronizations();
      assertEquals(2, callbacks.size());
      callbacks.forEach(
          callback -> {
            callback.afterCommit();
            callback.afterCompletion(0);
          });
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    verify(eventNotificationService, times(1))
        .createEventOnce(
            eq("case-handover-offer:501"),
            any(),
            eq("case.handover.offer.received"),
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            any());
  }

  @Test
  void resolveRecipientDecision_declineIsTerminalAndHasNoGrantEffects() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    session.setConsultant(requester);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    when(authenticatedUser.getUserId()).thenReturn(recipient.getId());
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(501L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus declined = caseHandoverService.resolveRecipientDecision(123L, 501L, false);
    CaseHandoverStatus oppositeReplay =
        caseHandoverService.resolveRecipientDecision(123L, 501L, true);

    assertEquals("RECIPIENT_DECLINED", declined.getStatus());
    assertEquals("RECIPIENT_DECLINED", oppositeReplay.getStatus());
    assertEquals(requester, session.getConsultant());
    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
    verify(caseHandoverEmailNotification, never()).ownershipGranted(any(CaseHandoverRequest.class));
  }

  // ---- Withdraw a pending offer (OBP 2.1: "Pending handover offer cannot be cancelled") ----

  private void offerWithdrawSetup(CaseHandoverRequest request) {
    session.setConsultant(requester);
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(501L, 123L))
        .thenReturn(Optional.of(request));
  }

  @ParameterizedTest
  @CsvSource({"PUSH, PENDING", "PULL, PENDING_RECIPIENT_ACCEPTANCE"})
  void withdrawOffer_rejectsStatesForTheOppositeDirection(
      CaseHandoverRequest.Direction direction, CaseHandoverRequest.Status status) {
    CaseHandoverRequest request;
    if (direction == CaseHandoverRequest.Direction.PUSH) {
      request = pushRequest(eligibleConsultant("recipient", "Recipient"), UUID.randomUUID());
      request.setStatus(status);
      offerWithdrawSetup(request);
    } else {
      request = pullWithdrawSetup(status);
    }
    assertThrows(
        ConflictException.class, () -> caseHandoverService.withdrawOffer(123L, request.getId()));
    assertEquals(status, request.getStatus());
    verify(caseHandoverRequestRepository, never()).save(any());
    verifyNoInteractions(eventNotificationService);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void withdrawOffer_deliversBothTimelineEntriesOnlyAfterCommit(boolean commit) {
    var manager =
        new DataSourceTransactionManager(new DriverManagerDataSource("jdbc:h2:mem:withdraw"));
    var handovers = transactionalHandovers(manager);
    var offer = pushRequest(eligibleConsultant("recipient", "Recipient"), UUID.randomUUID());
    offerWithdrawSetup(offer);
    List<String> deliveries = new ArrayList<>();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              deliveries.add(invocation.getArgument(0) + " -> " + invocation.getArgument(1));
              return null;
            })
        .when(eventNotificationService)
        .createEventOnce(
            any(),
            any(),
            eq("case.handover.offer.withdrawn"),
            any(),
            any(),
            any(),
            any(),
            any(),
            eq(123L),
            eq(7L));

    new TransactionTemplate(manager)
        .executeWithoutResult(
            tx -> {
              assertEquals("WITHDRAWN", handovers.withdrawOffer(123L, 501L).getStatus());
              assertThat(deliveries).isEmpty();
              if (!commit) tx.setRollbackOnly();
            });

    if (commit) {
      assertThat(deliveries)
          .containsExactly(
              "case-handover-offer-withdrawn:501:recipient -> recipient",
              "case-handover-offer-withdrawn:501:requester -> requester");
    } else {
      assertThat(deliveries).isEmpty();
    }
  }

  @Test
  void withdrawOffer_byTheOfferingCounsellorEndsTheOfferAndTellsBothSides() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    offerWithdrawSetup(request);

    CaseHandoverStatus result = caseHandoverService.withdrawOffer(123L, 501L);

    assertEquals("WITHDRAWN", result.getStatus());
    assertEquals(CaseHandoverRequest.Status.WITHDRAWN, request.getStatus());
    assertEquals("OFFER_WITHDRAWN", request.getAuditOutcome());
    assertNotNull(request.getResolvedAt());
    assertEquals(requester, session.getConsultant());
    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
    verify(caseHandoverEmailNotification, never()).ownershipGranted(any(CaseHandoverRequest.class));
    verify(eventNotificationService)
        .createEventOnce(
            eq("case-handover-offer-withdrawn:501:recipient"),
            eq("recipient"),
            eq("case.handover.offer.withdrawn"),
            any(),
            any(),
            any(),
            any(),
            any(),
            eq(123L),
            eq(7L));
    verify(eventNotificationService)
        .createEventOnce(
            eq("case-handover-offer-withdrawn:501:requester"),
            eq("requester"),
            eq("case.handover.offer.withdrawn"),
            any(),
            any(),
            any(),
            any(),
            any(),
            eq(123L),
            eq(7L));
  }

  @Test
  void withdrawOffer_stillTellsTheOfferingCounsellorWhenTheRecipientNotificationFails() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    offerWithdrawSetup(request);
    doThrow(new IllegalStateException("notification store down"))
        .when(eventNotificationService)
        .createEventOnce(
            eq("case-handover-offer-withdrawn:501:recipient"),
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            any());

    CaseHandoverStatus result = caseHandoverService.withdrawOffer(123L, 501L);

    assertEquals("WITHDRAWN", result.getStatus());
    verify(eventNotificationService)
        .createEventOnce(
            eq("case-handover-offer-withdrawn:501:requester"),
            eq("requester"),
            eq("case.handover.offer.withdrawn"),
            any(),
            any(),
            any(),
            any(),
            any(),
            eq(123L),
            eq(7L));
  }

  @Test
  void withdrawOffer_neverPostsIntoTheRoomTheAdviceSeekerReads() {
    // A colleague-to-colleague offer is staff-only: the advice seeker is never told about it
    // (see isReadableBySessionAsker), so a withdrawal must not surface in the shared room either.
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    offerWithdrawSetup(
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d")));

    caseHandoverService.withdrawOffer(123L, 501L);

    verifyNoInteractions(matrixSessionSystemMessageService);
  }

  @Test
  void withdrawOffer_isIdempotentAndDoesNotNotifyTwice() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    offerWithdrawSetup(
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d")));

    CaseHandoverStatus first = caseHandoverService.withdrawOffer(123L, 501L);
    CaseHandoverStatus replay = caseHandoverService.withdrawOffer(123L, 501L);

    assertEquals("WITHDRAWN", first.getStatus());
    assertEquals("WITHDRAWN", replay.getStatus());
    verify(caseHandoverRequestRepository, times(1)).save(any(CaseHandoverRequest.class));
    verify(eventNotificationService, times(2))
        .createEventOnce(
            any(),
            any(),
            eq("case.handover.offer.withdrawn"),
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            any());
  }

  @Test
  void withdrawOffer_isAlsoPossibleWhileTheAdviceSeekersConsentIsPending() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    request.setStatus(CaseHandoverRequest.Status.PENDING_CLIENT_CONSENT);
    offerWithdrawSetup(request);

    assertEquals("WITHDRAWN", caseHandoverService.withdrawOffer(123L, 501L).getStatus());
  }

  @Test
  void withdrawOffer_theRecipientMayNotWithdrawSomeoneElsesOffer() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    offerWithdrawSetup(request);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(authenticatedUser.getUserId()).thenReturn(recipient.getId());

    assertThrows(ForbiddenException.class, () -> caseHandoverService.withdrawOffer(123L, 501L));

    assertEquals(CaseHandoverRequest.Status.PENDING_RECIPIENT_ACCEPTANCE, request.getStatus());
    verify(caseHandoverRequestRepository, never()).save(any(CaseHandoverRequest.class));
    verifyNoInteractions(eventNotificationService);
  }

  @Test
  void withdrawOffer_anUnrelatedCounsellorMayNotWithdraw() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    Consultant stranger = eligibleConsultant("stranger", "Stranger");
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    offerWithdrawSetup(request);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(stranger);
    when(authenticatedUser.getUserId()).thenReturn(stranger.getId());

    assertThrows(ForbiddenException.class, () -> caseHandoverService.withdrawOffer(123L, 501L));
    verify(caseHandoverRequestRepository, never()).save(any(CaseHandoverRequest.class));
  }

  @Test
  void withdrawOffer_aPullRequestCannotBeWithdrawnByItsInitiatorWhenSomeoneElseIsTheRequester() {
    // The person asking for access is the requester consultant; a mismatched initiator gains
    // nothing from that field on a PULL request.
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    request.setDirection(CaseHandoverRequest.Direction.PULL);
    request.setStatus(CaseHandoverRequest.Status.PENDING_CLIENT_CONSENT);
    offerWithdrawSetup(request);

    assertThrows(ForbiddenException.class, () -> caseHandoverService.withdrawOffer(123L, 501L));
    verify(caseHandoverRequestRepository, never()).save(any(CaseHandoverRequest.class));
  }

  @Test
  void withdrawOffer_afterTheRecipientDecidedIsAConflictAndChangesNothing() {
    for (CaseHandoverRequest.Status settled :
        List.of(
            CaseHandoverRequest.Status.GRANTED,
            CaseHandoverRequest.Status.RECIPIENT_DECLINED,
            CaseHandoverRequest.Status.CLIENT_CONSENT_DECLINED)) {
      Consultant recipient = eligibleConsultant("recipient", "Recipient");
      CaseHandoverRequest request =
          pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
      request.setStatus(settled);
      offerWithdrawSetup(request);

      assertThrows(ConflictException.class, () -> caseHandoverService.withdrawOffer(123L, 501L));
      assertEquals(settled, request.getStatus());
    }
    verify(caseHandoverRequestRepository, never()).save(any(CaseHandoverRequest.class));
  }

  @Test
  void withdrawOffer_unknownRequestIsNotFound() {
    session.setConsultant(requester);
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(999L, 123L))
        .thenReturn(Optional.empty());

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> caseHandoverService.withdrawOffer(123L, 999L));
  }

  // ---- Withdraw a pending access request (PULL): the requester takes their own request back ----

  private CaseHandoverRequest pullWithdrawSetup(CaseHandoverRequest.Status status) {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setStatus(status);
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(88L, 123L))
        .thenReturn(Optional.of(request));
    return request;
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = CaseHandoverRequest.Status.class,
      names = {"PENDING", "PENDING_CLIENT_CONSENT"})
  void withdrawOffer_theRequesterWithdrawsTheirOwnPendingAccessRequest(
      CaseHandoverRequest.Status pending) {
    CaseHandoverRequest request = pullWithdrawSetup(pending);

    CaseHandoverStatus result = caseHandoverService.withdrawOffer(123L, 88L);

    assertEquals("WITHDRAWN", result.getStatus());
    assertEquals(88L, result.getRequestId());
    assertEquals("PULL", result.getDirection());
    assertFalse(result.isCanViewContent());
    assertEquals(CaseHandoverRequest.Status.WITHDRAWN, request.getStatus());
    assertEquals("ACCESS_REQUEST_WITHDRAWN", request.getAuditOutcome());
    assertNotNull(request.getResolvedAt());
    assertEquals(previous, session.getConsultant());
    verify(caseHandoverRequestRepository, times(1)).save(request);
    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
    verify(caseHandoverEmailNotification, never()).ownershipGranted(any(CaseHandoverRequest.class));
    verifyNoInteractions(matrixSynapseService);
    verifyNoInteractions(matrixSessionSystemMessageService);
    // The offer vocabulary stays for offers; an access request is not announced as one.
    verify(eventNotificationService, never())
        .createEventOnce(
            any(),
            any(),
            eq("case.handover.offer.withdrawn"),
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            any());
  }

  @Test
  void withdrawOffer_aWithdrawnAccessRequestIsIdempotent() {
    pullWithdrawSetup(CaseHandoverRequest.Status.PENDING_CLIENT_CONSENT);

    CaseHandoverStatus first = caseHandoverService.withdrawOffer(123L, 88L);
    CaseHandoverStatus replay = caseHandoverService.withdrawOffer(123L, 88L);

    assertEquals("WITHDRAWN", first.getStatus());
    assertEquals("WITHDRAWN", replay.getStatus());
    assertEquals("ACCESS_REQUEST_WITHDRAWN", replay.getAuditOutcome());
    verify(caseHandoverRequestRepository, times(1)).save(any(CaseHandoverRequest.class));
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = CaseHandoverRequest.Status.class,
      names = {
        "GRANTED",
        "GRANTED_PENDING_CLIENT_OPTOUT",
        "CLIENT_CONSENT_DECLINED",
        "DENIED",
        "EXPIRED",
        "RECLAIMED"
      })
  void withdrawOffer_anAccessRequestAlreadyDecidedIsAConflictAndChangesNothing(
      CaseHandoverRequest.Status decided) {
    CaseHandoverRequest request = pullWithdrawSetup(decided);

    assertThrows(ConflictException.class, () -> caseHandoverService.withdrawOffer(123L, 88L));

    assertEquals(decided, request.getStatus());
    verify(caseHandoverRequestRepository, never()).save(any(CaseHandoverRequest.class));
    verifyNoInteractions(eventNotificationService);
  }

  @Test
  void withdrawOffer_theCaseOwnerMayNotWithdrawSomeoneElsesAccessRequest() {
    CaseHandoverRequest request =
        pullWithdrawSetup(CaseHandoverRequest.Status.PENDING_CLIENT_CONSENT);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(previous);
    when(consultantService.getConsultant("previous")).thenReturn(Optional.of(previous));
    when(authenticatedUser.getUserId()).thenReturn(previous.getId());

    assertThrows(ForbiddenException.class, () -> caseHandoverService.withdrawOffer(123L, 88L));

    assertEquals(CaseHandoverRequest.Status.PENDING_CLIENT_CONSENT, request.getStatus());
    verify(caseHandoverRequestRepository, never()).save(any(CaseHandoverRequest.class));
  }

  @Test
  void withdrawOffer_anUnrelatedCounsellorMayNotWithdrawAnAccessRequest() {
    Consultant stranger = eligibleConsultant("stranger", "Stranger");
    CaseHandoverRequest request =
        pullWithdrawSetup(CaseHandoverRequest.Status.PENDING_CLIENT_CONSENT);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(stranger);
    when(authenticatedUser.getUserId()).thenReturn(stranger.getId());

    assertThrows(ForbiddenException.class, () -> caseHandoverService.withdrawOffer(123L, 88L));

    assertEquals(CaseHandoverRequest.Status.PENDING_CLIENT_CONSENT, request.getStatus());
    verify(caseHandoverRequestRepository, never()).save(any(CaseHandoverRequest.class));
  }

  /**
   * The advice seeker was already asked for consent when the access request was created, so their
   * consent card must be able to settle on WITHDRAWN instead of a 404 (same rule as #1705).
   */
  @Test
  void getRequestStatus_adviceSeekerReadsAnAccessRequestWithdrawnWhileTheirConsentWasPending() {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setStatus(CaseHandoverRequest.Status.WITHDRAWN);
    request.setAuditOutcome("ACCESS_REQUEST_WITHDRAWN");
    request.setResolvedAt(LocalDateTime.now());
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus status = caseHandoverService.getRequestStatus(123L, 88L);

    assertEquals("WITHDRAWN", status.getStatus());
    assertNull(status.getInitiatorConsultantId());
    assertNull(status.getRecipientConsultantId());
    assertNull(status.getReasonCode());
    assertNull(status.getReasonLabel());
  }

  @Test
  void resolveClientConsent_onAWithdrawnAccessRequestChangesNothing() {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setStatus(CaseHandoverRequest.Status.WITHDRAWN);
    request.setAuditOutcome("ACCESS_REQUEST_WITHDRAWN");
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus result = caseHandoverService.resolveClientConsent(123L, 88L, true);

    assertEquals("WITHDRAWN", result.getStatus());
    assertEquals(previous, session.getConsultant());
    verify(caseHandoverRequestRepository, never()).save(any(CaseHandoverRequest.class));
    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
  }

  @Test
  void resolveRecipientDecision_onAWithdrawnOfferChangesNothing() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    request.setStatus(CaseHandoverRequest.Status.WITHDRAWN);
    session.setConsultant(requester);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    when(authenticatedUser.getUserId()).thenReturn(recipient.getId());
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(501L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus result = caseHandoverService.resolveRecipientDecision(123L, 501L, true);

    assertEquals("WITHDRAWN", result.getStatus());
    assertEquals(requester, session.getConsultant());
    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
  }

  @Test
  void createOffer_afterAWithdrawalAnotherOfferIsAllowed() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    session.setConsultant(requester);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    CaseHandoverRequest withdrawn =
        pushRequest(recipient, UUID.fromString("0d2b6a0e-61a4-4c3e-9f5e-1c7b8a9d0e11"));
    withdrawn.setStatus(CaseHandoverRequest.Status.WITHDRAWN);
    when(caseHandoverRequestRepository.findBySessionIdAndStatusOrderByCreatedAtDesc(
            123L, CaseHandoverRequest.Status.WITHDRAWN))
        .thenReturn(List.of(withdrawn));
    assignPersistedRequestId(502L);

    CaseHandoverStatus result =
        caseHandoverService.createOffer(
            123L,
            "recipient",
            "UNPLANNED_ABSENCE",
            null,
            0L,
            UUID.fromString("7f0c2c1e-3b8a-4f6d-9a2e-5d4c3b2a1f00"));

    assertEquals("PENDING_RECIPIENT_ACCEPTANCE", result.getStatus());
  }

  @Test
  void createOffer_confirmsTheOfferInTheOfferingCounsellorsTimelineToo() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    session.setConsultant(requester);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    assignPersistedRequestId(501L);

    caseHandoverService.createOffer(
        123L,
        "recipient",
        "UNPLANNED_ABSENCE",
        null,
        0L,
        UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));

    verify(eventNotificationService)
        .createEventOnce(
            eq("case-handover-offer-sent:501"),
            eq("requester"),
            eq("case.handover.offer.sent"),
            any(),
            any(),
            any(),
            any(),
            any(),
            eq(123L),
            eq(7L));
    verifyNoInteractions(matrixSessionSystemMessageService);
  }

  @Test
  void resolveRecipientDecision_declineTellsTheOfferingCounsellor() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    session.setConsultant(requester);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    when(authenticatedUser.getUserId()).thenReturn(recipient.getId());
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(501L, 123L))
        .thenReturn(Optional.of(request));

    caseHandoverService.resolveRecipientDecision(123L, 501L, false);
    caseHandoverService.resolveRecipientDecision(123L, 501L, false);

    verify(eventNotificationService, times(1))
        .createEventOnce(
            eq("case-handover-offer-declined:501"),
            eq("requester"),
            eq("case.handover.offer.declined"),
            any(),
            any(),
            any(),
            any(),
            any(),
            eq(123L),
            eq(7L));
  }

  @Test
  void getStatus_theOwnerSeesTheirOwnOpenOfferSoItCanBeWithdrawnAfterAReload() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    session.setConsultant(requester);
    when(caseHandoverRequestRepository.findBySessionIdAndStatusOrderByCreatedAtDesc(
            123L, CaseHandoverRequest.Status.PENDING_RECIPIENT_ACCEPTANCE))
        .thenReturn(
            List.of(
                pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"))));

    CaseHandoverStatus status = caseHandoverService.getStatus(123L);

    assertEquals("GRANTED", status.getStatus());
    assertNotNull(status.getOpenOffer());
    assertEquals(501L, status.getOpenOffer().getRequestId());
    assertEquals("PENDING_RECIPIENT_ACCEPTANCE", status.getOpenOffer().getStatus());
    assertEquals("recipient", status.getOpenOffer().getRecipientConsultantId());
  }

  @Test
  void getStatus_theOwnerWithoutAnOpenOfferHasNone() {
    session.setConsultant(requester);

    assertNull(caseHandoverService.getStatus(123L).getOpenOffer());
  }

  @Test
  void resolveRecipientDecision_acceptsThenAppliesCurrentNoConsentPolicyOnce() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    session.setConsultant(requester);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    when(authenticatedUser.getUserId()).thenReturn(recipient.getId());
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(501L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus granted = caseHandoverService.resolveRecipientDecision(123L, 501L, true);
    CaseHandoverStatus replay = caseHandoverService.resolveRecipientDecision(123L, 501L, true);

    assertEquals("GRANTED", granted.getStatus());
    assertEquals("GRANTED", replay.getStatus());
    assertEquals(recipient, session.getConsultant());
    verify(sessionOwnershipService, times(1))
        .updateOwner(eq(session), eq(recipient), eq(SessionStatus.IN_PROGRESS), any());
    verify(sessionSupervisorFacade).queueFormerOwnerRemoval(session, requester, recipient);
  }

  /** FE#2851: a previous owner who accepts an offer owns the case again, as after a request. */
  @Test
  void resolveRecipientDecision_previousOwnerAcceptsAnOfferAndOwnsTheCaseAgain() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("3f6d1c84-5f1e-4a0b-9d0e-2a8c7b6e5d41"));
    session.setConsultant(requester);
    givenAnEarlierTakeoverFrom(recipient);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    when(authenticatedUser.getUserId()).thenReturn(recipient.getId());
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(501L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus granted = caseHandoverService.resolveRecipientDecision(123L, 501L, true);

    assertEquals("GRANTED", granted.getStatus());
    assertEquals(recipient, session.getConsultant());
    verify(sessionOwnershipService)
        .updateOwner(eq(session), eq(recipient), eq(SessionStatus.IN_PROGRESS), any());
  }

  @Test
  void recipientAcceptancePreservesOptOutAndUsesTheCurrentMailProducerOnce() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request = pushRequest(recipient, UUID.randomUUID());
    session.setConsultant(requester);
    var policies = defaultTenantPolicies();
    policies
        .getReasons()
        .get("COUNSELLOR_IS_ILL")
        .getClientConsent()
        .setValue(CaseHandoverConsentValue.OPT_OUT);
    when(caseHandoverPolicyCacheService.getEffective(7L)).thenReturn(policies);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(consultantService.getConsultant("recipient")).thenReturn(Optional.of(recipient));
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(501L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));
    CaseHandoverStatus status = caseHandoverService.resolveRecipientDecision(123L, 501L, true);
    assertEquals("GRANTED_PENDING_CLIENT_OPTOUT", status.getStatus());
    assertEquals(recipient, session.getConsultant());
    assertEquals(1L, session.getOwnershipRevision());
    caseHandoverService.resolveRecipientDecision(123L, 501L, true);
    caseHandoverService.resolveClientConsent(123L, 501L, true);
    verify(caseHandoverEmailNotification, times(1)).ownershipGranted(request);
    verify(caseHandoverEmailNotification, times(1)).consentRequested(request);
    verify(sessionOwnershipService, times(1)).updateOwner(eq(session), eq(recipient), any(), any());
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = CaseHandoverRequest.Status.class,
      names = {"PENDING_CLIENT_CONSENT", "GRANTED_PENDING_CLIENT_OPTOUT"})
  void getRequestStatus_adviceSeekerCanReadBothCurrentConsentPromptsWithoutStaffDetails(
      CaseHandoverRequest.Status pending) {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setStatus(pending);
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    CaseHandoverStatus status = caseHandoverService.getRequestStatus(123L, 88L);
    assertEquals(pending.name(), status.getStatus());
    assertNull(status.getReasonCode());
    assertNull(status.getReasonLabel());
    assertNull(status.getPolicyAuthority());
  }

  /**
   * #1705: once a request is closed, a stale consent card in the advice seeker's chat must be able
   * to learn the real final status instead of a 404 it cannot tell from "never existed".
   */
  @ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = CaseHandoverRequest.Status.class,
      names = {"GRANTED", "CLIENT_CONSENT_DECLINED", "EXPIRED"})
  void getRequestStatus_adviceSeekerOfTheSessionReadsTheRealFinalStatusWithoutStaffDetails(
      CaseHandoverRequest.Status closed) {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setStatus(closed);
    request.setResolvedAt(LocalDateTime.now());
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus status = caseHandoverService.getRequestStatus(123L, 88L);

    assertEquals(closed.name(), status.getStatus());
    assertEquals(88L, status.getRequestId());
    assertNotNull(status.getResolvedAt());
    assertNull(status.getInitiatorConsultantId());
    assertNull(status.getRecipientConsultantId());
    assertNull(status.getReasonCode());
    assertNull(status.getReasonLabel());
    assertNull(status.getPolicyAuthority());
  }

  @Test
  void getRequestStatus_adviceSeekerViewCarriesExactlyTheClientSafeFields() {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setStatus(CaseHandoverRequest.Status.GRANTED);
    request.setAuditOutcome("ACCESS_GRANTED");
    request.setAccessType(CaseHandoverRequest.AccessType.CO_ACCESS);
    request.setCreatedAt(LocalDateTime.of(2026, 10, 17, 9, 0));
    request.setResolvedAt(LocalDateTime.of(2026, 10, 17, 9, 5));
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus status = caseHandoverService.getRequestStatus(123L, 88L);

    // Anything not listed here must stay unset: it would show the asker staff-side detail.
    CaseHandoverStatus expected =
        CaseHandoverStatus.builder()
            .requestId(88L)
            .sessionId(123L)
            .status("GRANTED")
            .canViewContent(true)
            .clientConsent(CaseHandoverConsentMode.OPT_IN)
            .clientConsentRequired(true)
            .ownershipRevision(session.getOwnershipRevision())
            .auditOutcome("ACCESS_GRANTED")
            .createdAt(LocalDateTime.of(2026, 10, 17, 9, 0))
            .resolvedAt(LocalDateTime.of(2026, 10, 17, 9, 5))
            .accessType("CO_ACCESS")
            .build();
    assertEquals(expected, status);
  }

  @Test
  void getRequestStatus_adviceSeekerCannotReadARequestOfAnotherTenant() {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setStatus(CaseHandoverRequest.Status.GRANTED);
    request.setTenantId(8L);
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> caseHandoverService.getRequestStatus(123L, 88L));
  }

  /**
   * A request that was denied at once (access not allowed, or someone else already holds access)
   * stores the reason's consent mode, but the asker was never asked and never told. It must not be
   * readable, whatever the stored mode says.
   */
  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"ALREADY_ANSWERED", "ACCESS_DENIED"})
  void getRequestStatus_adviceSeekerNeverSeesARequestDeniedBeforeTheyWereAsked(
      String auditOutcome) {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setStatus(CaseHandoverRequest.Status.DENIED);
    request.setAuditOutcome(auditOutcome);
    request.setClientConsent(CaseHandoverConsentMode.OPT_IN);
    request.setClientConsentRequired(true);
    request.setCreatedAt(LocalDateTime.of(2026, 10, 17, 9, 0));
    request.setResolvedAt(LocalDateTime.of(2026, 10, 17, 9, 0));
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> caseHandoverService.getRequestStatus(123L, 88L));
  }

  @Test
  void getRequestStatus_adviceSeekerReadsAPlainPendingRequestTheyMayStillDecide() {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setStatus(CaseHandoverRequest.Status.PENDING);
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    assertEquals("PENDING", caseHandoverService.getRequestStatus(123L, 88L).getStatus());
  }

  @Test
  void getRequestStatus_anotherAdviceSeekerCannotReadAClosedRequestOfThisSession() {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setStatus(CaseHandoverRequest.Status.GRANTED);
    User otherAsker = new User();
    otherAsker.setUserId("other-asker");
    otherAsker.setUsername("other-asker");
    otherAsker.setTenantId(7L);
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(userAccountService.retrieveValidatedUser()).thenReturn(otherAsker);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> caseHandoverService.getRequestStatus(123L, 88L));
  }

  @Test
  void getRequestStatus_adviceSeekerOfAnotherTenantCannotReadAClosedRequest() {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setStatus(CaseHandoverRequest.Status.GRANTED);
    asker.setTenantId(8L);
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> caseHandoverService.getRequestStatus(123L, 88L));
  }

  @Test
  void getRequestStatus_adviceSeekerReadsAnOfferWithdrawnAfterTheyWereAskedForConsent() {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setDirection(CaseHandoverRequest.Direction.PUSH);
    request.setStatus(CaseHandoverRequest.Status.WITHDRAWN);
    request.setRecipientDecisionAt(LocalDateTime.now());
    request.setResolvedAt(LocalDateTime.now());
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus status = caseHandoverService.getRequestStatus(123L, 88L);

    assertEquals("WITHDRAWN", status.getStatus());
    assertNull(status.getInitiatorConsultantId());
  }

  @Test
  void getRequestStatus_adviceSeekerNeverSeesAnOfferWithdrawnBeforeTheColleagueAnswered() {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setDirection(CaseHandoverRequest.Direction.PUSH);
    request.setStatus(CaseHandoverRequest.Status.WITHDRAWN);
    request.setRecipientDecisionAt(null);
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> caseHandoverService.getRequestStatus(123L, 88L));
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = CaseHandoverRequest.Status.class,
      names = {"PENDING_RECIPIENT_ACCEPTANCE", "RECIPIENT_DECLINED"})
  void getRequestStatus_adviceSeekerNeverSeesColleagueOffersTheyWereNotAskedAbout(
      CaseHandoverRequest.Status offerOnly) {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setStatus(offerOnly);
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> caseHandoverService.getRequestStatus(123L, 88L));
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = CaseHandoverRequest.Status.class,
      names = {"GRANTED", "DENIED"})
  void getRequestStatus_adviceSeekerNeverSeesRequestsThatDidNotInvolveTheirConsent(
      CaseHandoverRequest.Status closed) {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setStatus(closed);
    request.setClientConsentRequired(false);
    request.setClientConsent(CaseHandoverConsentMode.NONE);
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> caseHandoverService.getRequestStatus(123L, 88L));
  }

  @Test
  void getRequestStatus_allowsExactNonTeamRecipientWithoutGrantingContent() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    session.setTeamSession(false);
    session.setConsultant(requester);
    when(authenticatedUser.isConsultant()).thenReturn(true);
    when(authenticatedUser.getUserId()).thenReturn(recipient.getId());
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus result = caseHandoverService.getRequestStatus(123L, 501L);

    assertEquals("PENDING_RECIPIENT_ACCEPTANCE", result.getStatus());
    assertEquals("recipient", result.getRecipientConsultantId());
    assertFalse(result.isCanViewContent());
  }

  @Test
  void getRequestStatus_hidesCrossTenantRequestFromOtherwiseMatchingRecipient() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    request.setTenantId(8L);
    when(authenticatedUser.isConsultant()).thenReturn(true);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> caseHandoverService.getRequestStatus(123L, 501L));
  }

  @Test
  void getRequestStatus_hidesRequestWhenMatchingRecipientNowBelongsToAnotherTenant() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    recipient.setTenantId(8L);
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    when(authenticatedUser.isConsultant()).thenReturn(true);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> caseHandoverService.getRequestStatus(123L, 501L));
  }

  @Test
  void createOffer_replayIsHiddenWhenInitiatorNowBelongsToAnotherTenant() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    UUID operationId = UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d");
    CaseHandoverRequest stored = pushRequest(recipient, operationId);
    requester.setTenantId(8L);
    when(caseHandoverRequestRepository.findByInitiatorConsultantIdAndOperationId(
            "requester", operationId))
        .thenReturn(Optional.of(stored));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () ->
            caseHandoverService.createOffer(
                123L, "recipient", "UNPLANNED_ABSENCE", null, 0L, operationId));
  }

  @Test
  void resolveRecipientDecision_hidesOfferWhenRecipientNowBelongsToAnotherTenant() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    recipient.setTenantId(8L);
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(501L, 123L))
        .thenReturn(Optional.of(request));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> caseHandoverService.resolveRecipientDecision(123L, 501L, false));
  }

  @Test
  void getRequestStatus_afterGrantUsesViewerIdentityForContentGate() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request =
        pushRequest(recipient, UUID.fromString("ca40d769-e617-43a8-8c89-5da47316672d"));
    request.setStatus(CaseHandoverRequest.Status.GRANTED);
    session.setConsultant(recipient);
    session.setOwnershipRevision(1L);
    when(authenticatedUser.isConsultant()).thenReturn(true);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(requester);
    when(authenticatedUser.getUserId()).thenReturn(requester.getId());
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));

    assertFalse(caseHandoverService.getRequestStatus(123L, 501L).isCanViewContent());

    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(authenticatedUser.getUserId()).thenReturn(recipient.getId());
    assertTrue(caseHandoverService.getRequestStatus(123L, 501L).isCanViewContent());
  }

  @Test
  void requestAccess_sendsOneGrantedEmailIntent_WhenOwnershipIsGrantedImmediately()
      throws Exception {
    UUID requesterId = prepareDeliverableHandoverMail();
    assignPersistedRequestId(81L);

    requestAccess(123L, "UNPLANNED_ABSENCE", "Colleague is unavailable.");

    verify(caseHandoverEmailNotification, times(1))
        .ownershipGranted(any(CaseHandoverRequest.class));
    verify(caseHandoverEmailNotification, never()).consentRequested(any(CaseHandoverRequest.class));
  }

  @Test
  void requestAccess_sendsOneConsentEmailIntent_WhenClientConsentIsPending() {
    session.setMatrixRoomId("!handover-room:matrix");
    assignPersistedRequestId(82L);
    givenIllnessRequiresClientConsent();

    requestAccess(123L, "COUNSELLOR_IS_ILL", "Need temporary cover.");

    verify(caseHandoverEmailNotification, times(1))
        .consentRequested(any(CaseHandoverRequest.class));
    verify(caseHandoverEmailNotification, never()).ownershipGranted(any(CaseHandoverRequest.class));
  }

  @Test
  void resolveClientConsent_sendsOneGrantedEmailIntent_WhenClientApproves() throws Exception {
    UUID requesterId = prepareDeliverableHandoverMail();
    CaseHandoverRequest request = pendingTakeoverConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    caseHandoverService.resolveClientConsent(123L, 88L, true);

    verify(caseHandoverEmailNotification, times(1))
        .ownershipGranted(any(CaseHandoverRequest.class));
    verify(caseHandoverEmailNotification, never()).consentRequested(any(CaseHandoverRequest.class));
  }

  @Test
  void resolveClientConsent_notifiesRequesterOnce_WhenClientApprovesAndDecisionIsRepeated() {
    CaseHandoverRequest request = pendingConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    caseHandoverService.resolveClientConsent(123L, 88L, true);
    caseHandoverService.resolveClientConsent(123L, 88L, true);

    verify(eventNotificationService, times(1))
        .createEvent(
            eq("requester"),
            eq("case.handover.granted"),
            eq(EventNotificationService.CATEGORY_SYSTEM),
            anyString(),
            anyString(),
            any(),
            any(),
            eq(123L),
            eq(7L));
  }

  @Test
  void requestAccess_sendsNoEmailIntent_WhenPolicyDeniesTheRequest() {
    session.setMatrixRoomId("!handover-room:matrix");
    var policies = defaultTenantPolicies();
    policies.getReasons().get("COUNSELLOR_IS_ILL").getAccessAllowed().setValue(false);
    when(caseHandoverPolicyCacheService.getEffective(7L)).thenReturn(policies);

    requestAccess(123L, "UNPLANNED_ABSENCE", "Needs cover.");

    verifyNoInteractions(caseHandoverEmailNotification);
  }

  @Test
  void resolveClientConsent_sendsNoEmailIntent_WhenClientDeclines() {
    session.setMatrixRoomId("!handover-room:matrix");
    CaseHandoverRequest request = pendingConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    caseHandoverService.resolveClientConsent(123L, 88L, false);

    verifyNoInteractions(caseHandoverEmailNotification);
  }

  @Test
  void resolveClientConsent_serializesOnSessionBeforeReadingRequest() {
    CaseHandoverRequest request = pendingConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    caseHandoverService.resolveClientConsent(123L, 88L, false);

    var order = inOrder(sessionRepository, caseHandoverRequestRepository);
    order.verify(sessionRepository).findByIdForUpdate(123L);
    order.verify(caseHandoverRequestRepository).findByIdAndSessionId(88L, 123L);
  }

  @Test
  void requestAccess_sendsNoNewEmailIntent_WhenAnOpenRequestAlreadyExists() {
    session.setMatrixRoomId("!handover-room:matrix");
    when(caseHandoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(List.of(pendingConsentRequest()));

    requestAccess(123L, "COUNSELLOR_IS_ILL", "Repeated request.");

    verifyNoInteractions(caseHandoverEmailNotification);
  }

  @Test
  void requestAccess_leavesBlankRoomDeliveryValidationToTheCurrentProducer() {
    session.setMatrixRoomId("  ");
    assignPersistedRequestId(83L);

    CaseHandoverStatus status =
        requestAccess(123L, "UNPLANNED_ABSENCE", "Colleague is unavailable.");

    assertEquals("GRANTED", status.getStatus());
    assertEquals(requester, session.getConsultant());
    verify(caseHandoverEmailNotification).ownershipGranted(any(CaseHandoverRequest.class));
  }

  @Test
  void requestAccess_failsClosedWhenSessionTenantIsMissing() {
    session.setTenantId(null);
    assertThrows(
        ServiceUnavailableException.class,
        () -> requestAccess(123L, "UNPLANNED_ABSENCE", "Colleague is unavailable."));
    verifyNoInteractions(caseHandoverEmailNotification);
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void requestAccess_failsClosedWhenSessionTenantIsTechnical() {
    session.setTenantId(0L);
    assertThrows(
        ServiceUnavailableException.class,
        () -> requestAccess(123L, "UNPLANNED_ABSENCE", "Colleague is unavailable."));
    verifyNoInteractions(caseHandoverEmailNotification);
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void requestAccess_attachesTheNewOwnersStandingSupervisor_WhenGranted() {
    caseHandoverService.requestAccess(123L, "COUNSELLOR_LEFT", "Colleague is unavailable.");

    verify(sessionSupervisorFacade).queueFormerOwnerRemoval(session, previous, requester);
    verify(sessionSupervisorFacade).attachStandingSupervisorIfAssigned(123L, requester);
  }

  @Test
  void requestAccess_doesNotAttachAStandingSupervisor_WhenTheHandoverIsNotGranted() {
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(
            new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                    .CaseHandoverPolicies()
                .reasons(
                    Map.of(
                        "COUNSELLOR_IS_ILL",
                        tenantPolicy(
                            "COUNSELLOR_IS_ILL",
                            "Other emergency",
                            de.caritas.cob.userservice.tenantadminservice.generated.web.model
                                .CaseHandoverConsentValue.NONE,
                            true,
                            false,
                            null))));

    requestAccess(123L, "UNPLANNED_ABSENCE", "Needs cover.");

    verify(sessionSupervisorFacade, never()).attachStandingSupervisorIfAssigned(any(), any());
  }

  /**
   * The attach must not run inside this service's transaction. {@code addSupervisor} is itself
   * transactional, so an exception it raises there (client opted out, supervisor already on the
   * case, no Matrix user id) would mark the shared transaction rollback-only and kill the handover
   * at commit — even though the facade swallows it. Deferring to after-commit is the whole point,
   * so assert the deferral, not just the call.
   *
   * <p>It must also defer to the REQUIRES_NEW entry point, not the plain one: during afterCommit
   * the committed transaction's resources are still bound to the thread, so a write through the
   * plain method joins a transaction that can no longer commit and the SessionSupervisor row is
   * lost after Matrix access has already been granted.
   */
  @Test
  void requestAccess_defersTheSupervisorAttachToANewTransactionAfterTheHandoverHasCommitted() {
    TransactionSynchronizationManager.initSynchronization();
    try {
      caseHandoverService.requestAccess(123L, "COUNSELLOR_LEFT", "Colleague is unavailable.");

      verify(sessionSupervisorFacade, never())
          .attachStandingSupervisorInNewTransaction(any(), any());

      TransactionSynchronizationManager.getSynchronizations()
          .forEach(synchronization -> synchronization.afterCommit());

      verify(sessionSupervisorFacade).attachStandingSupervisorInNewTransaction(123L, requester);
      verify(sessionSupervisorFacade, never()).attachStandingSupervisorIfAssigned(any(), any());
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  /**
   * #1010 task 1a: the handover explanation is free text a counsellor writes and can reference case
   * content. It used to be formatted into {@code event_notification.text}, a table with no
   * retention that outlives the case, which made it the one place counselling content sat in
   * plaintext. The client reads it from the handover request instead.
   */
  @Test
  void requestAccess_neverCopiesTheExplanationIntoAStoredNotification() {
    requestAccess(123L, "COUNSELLOR_IS_ILL", "Client disclosed self-harm.");

    ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
    verify(eventNotificationService, atLeastOnce())
        .createEvent(any(), any(), any(), any(), text.capture(), any(), any(), any(), any());

    assertTrue(
        text.getAllValues().stream()
            .noneMatch(value -> value != null && value.contains("Client disclosed self-harm")),
        "stored notification text must not carry the counsellor's explanation");
    assertTrue(
        text.getAllValues().stream()
            .noneMatch(value -> value != null && value.contains("Explanation")),
        "the explanation label must be gone too, not just this sample's wording");
  }

  @Test
  void requestAccess_usesOnlyGenericLocalizedTextForAskerNotification() {
    when(eventNotificationService.buildCaseHandoverParams(
            eq(session), anyString(), isNull(), isNull(), isNull(), isNull(), anyString()))
        .thenReturn("{\"audience\":\"asker\"}");

    requestAccess(123L, "COUNSELLOR_IS_ILL", "Client disclosed sensitive information.");

    verify(eventNotificationService)
        .createEvent(
            eq("asker"),
            eq("case.handover.granted"),
            eq(EventNotificationService.CATEGORY_SYSTEM),
            anyString(),
            eq(
                "Requesting Counsellor hat deinen Fall übernommen und führt deine Beratung ab jetzt weiter."),
            eq("{\"audience\":\"asker\"}"),
            anyString(),
            eq(123L),
            eq(7L));
  }

  @ParameterizedTest
  @CsvSource({
    "de, 'Zugriffsanfrage einer Beratungsperson', 'Requesting Counsellor bittet um Zugriff auf deinen Fall. Deine Zustimmung ist erforderlich.'",
    "en, 'Counsellor access request', 'Requesting Counsellor requested access to your case. Your consent is required.'",
    "fr, 'Demande d’accès d’un conseiller ou d’une conseillère', 'Requesting Counsellor demande l’accès à votre dossier. Votre consentement est requis.'",
    "ru, 'Запрос консультанта на доступ', 'Requesting Counsellor запросил(а) доступ к вашему делу. Требуется ваше согласие.'",
    "tr, 'Danışman erişim talebi', 'Requesting Counsellor vakanıza erişim istedi. Onayınız gerekiyor.'",
    "uk, 'Запит консультанта на доступ', 'Requesting Counsellor запитує доступ до вашої справи. Потрібна ваша згода.'",
    "ti, 'ናይ ኣማኻሪ ናይ ምእታው ሕቶ', 'Requesting Counsellor ናብ ጉዳይካ ክኣቱ ሓቲቱ። ፍቓድካ የድሊ።'"
  })
  void requestAccess_keepsPendingConsentReasonOutOfLocalizedAskerNotification(
      String language, String expectedTitle, String expectedDescription) {
    givenIllnessRequiresClientConsent();
    session.setLanguageCode(LanguageCode.getByCode(language));
    when(caseHandoverRequestRepository.save(any(CaseHandoverRequest.class)))
        .thenAnswer(
            invocation -> {
              CaseHandoverRequest saved = invocation.getArgument(0);
              saved.setId(88L);
              return saved;
            });
    when(eventNotificationService.buildCaseHandoverParams(
            eq(session), anyString(), isNull(), isNull(), eq(88L), eq("OPT_IN"), eq("TAKEOVER")))
        .thenReturn("{\"audience\":\"asker\"}");

    requestAccess(123L, "COUNSELLOR_IS_ILL", "Client disclosed sensitive information.");

    verify(eventNotificationService)
        .createEvent(
            eq("asker"),
            eq("case.handover.consent.requested"),
            eq(EventNotificationService.CATEGORY_SYSTEM),
            eq(expectedTitle),
            eq(expectedDescription),
            eq("{\"audience\":\"asker\"}"),
            anyString(),
            eq(123L),
            eq(7L));
    verify(eventNotificationService)
        .buildCaseHandoverParams(
            eq(session), anyString(), isNull(), isNull(), eq(88L), eq("OPT_IN"), eq("TAKEOVER"));
  }

  @ParameterizedTest
  @CsvSource({
    "de, 'New counsellor took over your case', 'Requesting Counsellor hat deinen Fall übernommen und führt deine Beratung ab jetzt weiter.'",
    "en, 'New counsellor took over your case', 'Requesting Counsellor has taken over your case and will continue your counselling from now on.'",
    "fr, 'New counsellor took over your case', 'Requesting Counsellor a repris votre dossier et poursuivra désormais votre accompagnement.'",
    "ru, 'New counsellor took over your case', 'Requesting Counsellor принял(а) ваше дело и с этого момента продолжит консультирование.'",
    "tr, 'New counsellor took over your case', 'Requesting Counsellor vakanızı devraldı ve bundan sonra danışmanlığınıza devam edecek.'",
    "uk, 'New counsellor took over your case', 'Requesting Counsellor перейняв(-ла) вашу справу й відтепер продовжуватиме консультування.'",
    "ti, 'New counsellor took over your case', 'Requesting Counsellor ጉዳይካ ተረኪቡ ካብ ሕጂ ንደሓር ምኽሪ ክቕጽል እዩ።'"
  })
  void requestAccess_providesSafeClientDescriptionForEverySupportedLanguage(
      String language, String expectedTitle, String expectedDescription) {
    session.setLanguageCode(LanguageCode.getByCode(language));
    ArgumentCaptor<String> description = ArgumentCaptor.forClass(String.class);
    when(eventNotificationService.buildCaseHandoverParams(
            eq(session), anyString(), isNull(), isNull(), isNull(), isNull(), anyString()))
        .thenReturn("{\"audience\":\"asker\"}");

    requestAccess(123L, "COUNSELLOR_IS_ILL", "Client disclosed sensitive information.");

    verify(matrixSessionSystemMessageService)
        .postCaseHandoverGrantedMessage(
            eq(session),
            anyString(),
            description.capture(),
            org.mockito.ArgumentMatchers.any(
                MatrixSessionSystemMessageService.GrantedAccessMetadata.class));
    assertEquals(expectedDescription, description.getValue());
    verify(eventNotificationService)
        .createEvent(
            eq("asker"),
            eq("case.handover.granted"),
            eq(EventNotificationService.CATEGORY_SYSTEM),
            eq(expectedTitle),
            eq(expectedDescription),
            eq("{\"audience\":\"asker\"}"),
            anyString(),
            eq(123L),
            eq(7L));
    verify(eventNotificationService)
        .buildCaseHandoverParams(
            eq(session), anyString(), isNull(), isNull(), isNull(), isNull(), anyString());
  }

  @Test
  void requestAccess_persistsGrantedRequestConsentModeAndAccessType() {
    when(caseHandoverRequestRepository.save(any(CaseHandoverRequest.class)))
        .thenAnswer(
            invocation -> {
              CaseHandoverRequest saved = invocation.getArgument(0);
              saved.setId(42L);
              return saved;
            });
    caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Internal reason.");
    var metadata =
        ArgumentCaptor.forClass(MatrixSessionSystemMessageService.GrantedAccessMetadata.class);
    verify(matrixSessionSystemMessageService)
        .postCaseHandoverGrantedMessage(eq(session), anyString(), anyString(), metadata.capture());
    assertEquals(42L, metadata.getValue().requestId());
    assertEquals(CaseHandoverConsentMode.NONE, metadata.getValue().clientConsent());
    assertEquals(CaseHandoverRequest.AccessType.TAKEOVER, metadata.getValue().accessType());
  }

  @Test
  void requestAccess_fallsBackToGermanClientCopyWhenLanguageIsMissing() {
    session.setLanguageCode(null);
    when(eventNotificationService.buildCaseHandoverParams(
            eq(session), anyString(), isNull(), isNull(), isNull(), isNull(), anyString()))
        .thenReturn("{\"audience\":\"asker\"}");

    requestAccess(123L, "COUNSELLOR_IS_ILL", "Client disclosed sensitive information.");

    verify(matrixSessionSystemMessageService)
        .postCaseHandoverGrantedMessage(
            eq(session),
            eq("Requesting Counsellor"),
            eq(
                "Requesting Counsellor hat deinen Fall übernommen und führt deine Beratung ab jetzt"
                    + " weiter."),
            org.mockito.ArgumentMatchers.any(
                MatrixSessionSystemMessageService.GrantedAccessMetadata.class));
    verify(eventNotificationService)
        .createEvent(
            eq("asker"),
            eq("case.handover.granted"),
            eq(EventNotificationService.CATEGORY_SYSTEM),
            eq("New counsellor took over your case"),
            eq(
                "Requesting Counsellor hat deinen Fall übernommen und führt deine Beratung ab jetzt weiter."),
            eq("{\"audience\":\"asker\"}"),
            anyString(),
            eq(123L),
            eq(7L));
  }

  @ParameterizedTest
  @ValueSource(strings = {"COUNSELLOR_ON_HOLIDAY", "COUNSELLOR_IS_ILL", "COUNSELLOR_LEFT"})
  void requestAccess_neverDerivesClientDescriptionFromInternalReason(String reasonCode) {
    ArgumentCaptor<String> description = ArgumentCaptor.forClass(String.class);

    requestAccess(123L, reasonCode, "Client disclosed sensitive information.");

    verify(matrixSessionSystemMessageService)
        .postCaseHandoverGrantedMessage(
            eq(session),
            anyString(),
            description.capture(),
            org.mockito.ArgumentMatchers.any(
                MatrixSessionSystemMessageService.GrantedAccessMetadata.class));
    assertEquals(
        "Requesting Counsellor hat deinen Fall übernommen und führt deine Beratung ab jetzt"
            + " weiter.",
        description.getValue());
  }

  /** The reason stays — it is a configured label, not free text — and moves into params. */
  @Test
  void requestAccess_carriesRequesterAndReasonAsParams() {
    requestAccess(123L, "COUNSELLOR_IS_ILL", "Illness cover.");

    verify(eventNotificationService, atLeastOnce())
        .buildCaseHandoverParams(any(), anyString(), eq("UNPLANNED_ABSENCE"), any(), any());
  }

  @Test
  void requestAccess_invitesRequesterToExistingMatrixRoom_WhenGranted() throws Exception {
    assignValidRequesterId();
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix"))
        .thenReturn("requester-token");
    when(matrixSynapseService.joinRoom("!room:matrix", "requester-token")).thenReturn(true);

    caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Colleague is unavailable.");

    verify(matrixSynapseService)
        .inviteUserToRoom("!room:matrix", "@requester:matrix", "previous-token");
    verify(matrixSynapseService).joinRoom("!room:matrix", "requester-token");
    // ADR-002: a takeover re-hides the original counsellor but keeps their membership, so they
    // can reclaim the case. Removing them here would make the history unrecoverable under Megolm.
    verify(matrixSynapseService, never()).leaveRoom(anyString(), anyString());
  }

  @Test
  void requestAccess_failsWhenExistingMatrixMembershipCannotBeVerified() {
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix"))
        .thenReturn("requester-token");
    when(matrixSynapseService.getRoomMembers("!room:matrix")).thenReturn(Optional.empty());

    assertThrows(
        ServiceUnavailableException.class,
        () ->
            caseHandoverService.requestAccess(
                123L, "COUNSELLOR_IS_ILL", "Colleague is unavailable."));

    verify(matrixSynapseService, never()).joinRoom(anyString(), anyString());
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  /**
   * The Matrix join happens inside the granting transaction. When that transaction rolls back after
   * the join, the membership must be compensated - otherwise the requester keeps reading chat
   * content without any persisted grant.
   */
  @Test
  void requestAccess_removesTheJoinedRequesterAgainWhenTheGrantingTransactionRollsBack() {
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix"))
        .thenReturn("requester-token");
    when(matrixSynapseService.getRoomMembers("!room:matrix"))
        .thenReturn(Optional.of(List.of("@previous:matrix")));
    when(matrixSynapseService.joinRoom("!room:matrix", "requester-token")).thenReturn(true);
    when(matrixSynapseService.removeUserFromRoom(
            "!room:matrix", "@requester:matrix", "previous-token"))
        .thenReturn(true);

    TransactionSynchronizationManager.initSynchronization();
    try {
      caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Colleague is unavailable.");
      var registered = List.copyOf(TransactionSynchronizationManager.getSynchronizations());
      assertFalse(registered.isEmpty());
      verify(matrixSynapseService, never())
          .removeUserFromRoom(anyString(), anyString(), anyString());
      verify(caseHandoverRequestRepository)
          .save(
              org.mockito.ArgumentMatchers.argThat(
                  request -> Boolean.TRUE.equals(request.getMatrixMembershipAdded())));

      registered.forEach(
          synchronization ->
              synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    verify(matrixSynapseService)
        .removeUserFromRoom("!room:matrix", "@requester:matrix", "previous-token");
  }

  @Test
  void requestAccess_queuesDurableRepairWhenRollbackRemovalFails() {
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix"))
        .thenReturn("requester-token");
    when(matrixSynapseService.getRoomMembers("!room:matrix"))
        .thenReturn(Optional.of(List.of("@previous:matrix")));
    when(matrixSynapseService.joinRoom("!room:matrix", "requester-token")).thenReturn(true);
    when(matrixSynapseService.removeUserFromRoom(
            "!room:matrix", "@requester:matrix", "previous-token"))
        .thenReturn(false);

    TransactionSynchronizationManager.initSynchronization();
    try {
      caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Unavailable");
      TransactionSynchronizationManager.getSynchronizations()
          .forEach(
              synchronization ->
                  synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    verify(matrixRepairService)
        .enqueueRemoval("!room:matrix", "@requester:matrix", "@previous:matrix", 123L, "requester");
  }

  /** A commit must never trigger the rollback compensation. */
  @Test
  void requestAccess_keepsTheJoinedRequesterWhenTheGrantingTransactionCommits() {
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix"))
        .thenReturn("requester-token");
    when(matrixSynapseService.getRoomMembers("!room:matrix"))
        .thenReturn(Optional.of(List.of("@previous:matrix")));
    when(matrixSynapseService.joinRoom("!room:matrix", "requester-token")).thenReturn(true);

    TransactionSynchronizationManager.initSynchronization();
    try {
      caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Colleague is unavailable.");
      TransactionSynchronizationManager.getSynchronizations()
          .forEach(
              synchronization ->
                  synchronization.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    verify(matrixSynapseService, never()).removeUserFromRoom(anyString(), anyString(), anyString());
  }

  /**
   * ADR-002: department counsellors are already room members. The rollback compensation must never
   * remove a membership the handover did not create.
   */
  @Test
  void requestAccess_registersNoRollbackCompensationForAPreexistingRoomMember() {
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix"))
        .thenReturn("requester-token");
    when(matrixSynapseService.getRoomMembers("!room:matrix"))
        .thenReturn(Optional.of(List.of("@previous:matrix", "@requester:matrix")));
    when(matrixSynapseService.joinRoom("!room:matrix", "requester-token")).thenReturn(true);

    TransactionSynchronizationManager.initSynchronization();
    try {
      caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Colleague is unavailable.");
      TransactionSynchronizationManager.getSynchronizations()
          .forEach(
              synchronization ->
                  synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
      verify(matrixSynapseService, never())
          .removeUserFromRoom(anyString(), anyString(), anyString());
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  // ORISO-Frontend#2714: the advice seeker's card can only say "took over" or "may read for a
  // while" when the server sends the request's frozen access type.
  @Test
  void requestAccess_tellsTheAdviceSeekerThatTheirCaseWasTakenOver() {
    requestAccess(123L, "COUNSELLOR_IS_ILL", "Client disclosed sensitive information.");

    verify(eventNotificationService)
        .buildCaseHandoverParams(
            eq(session), anyString(), isNull(), isNull(), isNull(), isNull(), eq("TAKEOVER"));
  }

  @Test
  void requestAccess_tellsTheAdviceSeekerThatAccessIsTemporaryAndCanBeObjectedTo() {
    givenAdviceIsGrantedWithoutWaitingForTheClient();

    caseHandoverService.requestAccess(123L, "COUNSELLOR_ASKED_FOR_ADVICE", "Zweitmeinung");

    verify(eventNotificationService)
        .buildCaseHandoverParams(
            eq(session), anyString(), isNull(), isNull(), isNull(), isNull(), eq("CO_ACCESS"));
    verify(eventNotificationService)
        .buildCaseHandoverParams(
            eq(session),
            anyString(),
            isNull(),
            isNull(),
            org.mockito.ArgumentMatchers.any(),
            eq("OPT_OUT"),
            eq("CO_ACCESS"));
  }

  @Test
  void requestAccess_rendersTheTenantConfiguredClientTemplateInTheGrantNotification() {
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(
            tenantPolicies(
                "Rat ben\u00f6tigt",
                180,
                de.caritas.cob.userservice.tenantadminservice.generated.web.model
                    .CaseHandoverConsentValue.OPT_OUT,
                Set.of()));
    when(eventNotificationService.buildCaseHandoverParams(
            eq(session), anyString(), isNull(), isNull(), isNull(), isNull(), anyString()))
        .thenReturn("{\"audience\":\"asker\"}");

    caseHandoverService.requestAccess(123L, "COUNSELLOR_ASKED_FOR_ADVICE", "Zweitmeinung");

    verify(eventNotificationService)
        .createEvent(
            eq("asker"),
            eq("case.handover.granted"),
            eq(EventNotificationService.CATEGORY_SYSTEM),
            anyString(),
            eq("Requesting Counsellor kann 3 Stunden zeitlich begrenzt mitlesen."),
            eq("{\"audience\":\"asker\"}"),
            anyString(),
            eq(123L),
            eq(7L));
  }

  /**
   * Reproduced on Pre-Dev 2026-07-30: since #905 the requester is already a member of the enquiry
   * room, and Synapse rejects the invite with 403 "<user> is already in the room". Before this test
   * the rejection was turned into a 500 and the handover failed outright.
   */
  @Test
  void requestAccess_grantsAccess_WhenRequesterIsAlreadyAMemberAndTheInviteIsRejected()
      throws Exception {
    assignValidRequesterId();
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix"))
        .thenReturn("requester-token");
    when(matrixSynapseService.inviteUserToRoom(
            "!room:matrix", "@requester:matrix", "previous-token"))
        .thenThrow(new MatrixInviteUserException("@requester:matrix is already in the room."));
    when(matrixSynapseService.joinRoom("!room:matrix", "requester-token")).thenReturn(true);

    CaseHandoverStatus status =
        caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Colleague is unavailable.");

    assertEquals("GRANTED", status.getStatus());
    assertEquals(requester, session.getConsultant());
    verify(matrixSynapseService).joinRoom("!room:matrix", "requester-token");
    verify(sessionOwnershipService)
        .updateOwner(eq(session), eq(requester), eq(SessionStatus.IN_PROGRESS), any());
  }

  @Test
  void requestAccess_doesNotActivateRequester_WhenRequesterCannotJoinMatrixRoom() throws Exception {
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix"))
        .thenReturn("requester-token");
    when(matrixSynapseService.joinRoom("!room:matrix", "requester-token")).thenReturn(false);

    assertThrows(
        InternalServerErrorException.class,
        () ->
            caseHandoverService.requestAccess(
                123L, "COUNSELLOR_IS_ILL", "Colleague is unavailable."));

    assertEquals(previous, session.getConsultant());
    verify(sessionRepository, never()).save(session);
  }

  @Test
  void requestAccess_postsCaseHandoverSystemMessage_WhenGranted() throws Exception {
    assignValidRequesterId();
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.loginAsUserAccessToken(org.mockito.ArgumentMatchers.anyString()))
        .thenReturn("token");
    when(matrixSynapseService.joinRoom("!room:matrix", "token")).thenReturn(true);

    caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Colleague is unavailable.");

    verify(matrixSessionSystemMessageService)
        .postCaseHandoverGrantedMessage(
            org.mockito.ArgumentMatchers.eq(session),
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.contains("deinen Fall übernommen"),
            org.mockito.ArgumentMatchers.any(
                MatrixSessionSystemMessageService.GrantedAccessMetadata.class));
  }

  @Test
  void requestAccess_keepsContentLocked_WhenPolicyRequiresClientConsent() {
    givenIllnessRequiresClientConsent();
    CaseHandoverStatus status = requestAccess(123L, "COUNSELLOR_IS_ILL", "Need temporary cover.");

    assertEquals("PENDING_CLIENT_CONSENT", status.getStatus());
    assertFalse(status.isCanViewContent());
    assertTrue(status.isClientConsentRequired());
    assertEquals(previous, session.getConsultant());
    verify(sessionRepository, never()).save(session);
  }

  @Test
  void resolveAdviceConsent_grantsThreeHourReadOnlyCoAccessWithoutChangingOwner() {
    CaseHandoverRequest request = pendingConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus status = caseHandoverService.resolveClientConsent(123L, 88L, true);

    assertEquals("CO_ACCESS", status.getAccessType());
    assertEquals(LocalDateTime.of(2026, 8, 16, 13, 0), status.getExpiresAt());
    assertEquals(previous, session.getConsultant());
    verify(sessionRepository, never()).save(session);
  }

  @Test
  void requestTakeover_hasNoExpiryAndChangesOwner() {
    ArgumentCaptor<CaseHandoverRequest> savedRequest =
        ArgumentCaptor.forClass(CaseHandoverRequest.class);

    CaseHandoverStatus status =
        caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Urgent cover.");

    assertEquals("TAKEOVER", status.getAccessType());
    assertNull(status.getExpiresAt());
    assertEquals(requester, session.getConsultant());
    verify(caseHandoverRequestRepository).save(savedRequest.capture());
    assertNull(savedRequest.getValue().getMaxAccessDurationMinutes());
  }

  @Test
  void getStatus_closesCoAccessExactlyAtExpiryEvenBeforeSweepRuns() {
    CaseHandoverRequest request = grantedAdviceRequest();
    request.setExpiresAt(LocalDateTime.of(2026, 8, 16, 10, 0));
    when(caseHandoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(List.of(request));

    CaseHandoverStatus status = caseHandoverService.getStatus(123L);

    assertEquals("EXPIRED", status.getStatus());
    assertFalse(status.isCanViewContent());
  }

  @Test
  void expireCoAccess_persistsAuditStateUsingInjectedClock() {
    CaseHandoverRequest request = grantedAdviceRequest();
    request.setExpiresAt(LocalDateTime.of(2026, 8, 16, 10, 0));
    request.setMatrixMembershipAdded(true);
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.getRoomMembers("!room:matrix"))
        .thenReturn(Optional.of(List.of("@requester:matrix")));
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(matrixSynapseService.removeUserFromRoom(
            "!room:matrix", "@requester:matrix", "previous-token"))
        .thenReturn(true);
    when(caseHandoverRequestRepository.findByStatusAndAccessTypeAndExpiresAtLessThanEqual(
            CaseHandoverRequest.Status.GRANTED,
            CaseHandoverRequest.AccessType.CO_ACCESS,
            LocalDateTime.of(2026, 8, 16, 10, 0)))
        .thenReturn(List.of(request));
    when(caseHandoverRequestRepository.findByIdForUpdate(request.getId()))
        .thenReturn(Optional.of(request));

    assertEquals(1, caseHandoverService.expireCoAccess());

    assertEquals(CaseHandoverRequest.Status.EXPIRED, request.getStatus());
    assertEquals("ACCESS_EXPIRED", request.getAuditOutcome());
    verify(matrixSynapseService)
        .removeUserFromRoom("!room:matrix", "@requester:matrix", "previous-token");
    verify(caseHandoverRequestRepository).save(request);
    var definitions = ArgumentCaptor.forClass(TransactionDefinition.class);
    verify(transactionManager, org.mockito.Mockito.times(2)).getTransaction(definitions.capture());
    assertTrue(
        definitions.getAllValues().stream()
            .allMatch(
                definition ->
                    definition.getPropagationBehavior()
                        == TransactionDefinition.PROPAGATION_REQUIRES_NEW));
  }

  /**
   * FE#2710 (Codex P1 on #1843): A granted B co-access, then C took the case over. In a case that
   * is read-only for colleagues the takeover made A a reader, so A can no longer change power
   * levels or remove anyone. The sweep must use the current owner C, or B keeps reading and the
   * grant never expires.
   */
  @Test
  void expireCoAccess_afterATakeoverUsesTheCurrentOwnerAsMatrixOperator() {
    CaseHandoverRequest request = grantedAdviceRequest();
    request.setExpiresAt(LocalDateTime.of(2026, 8, 16, 10, 0));
    request.setMatrixMembershipAdded(true);
    Consultant taker = consultant("taker", "Taker");
    taker.setMatrixUserId("@taker:matrix");
    session.setConsultant(taker);
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    session.setTeamReadOnlySince(LocalDateTime.of(2026, 8, 1, 9, 0));
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(matrixSynapseService.loginAsUserAccessToken("@taker:matrix")).thenReturn("taker-token");
    // A sits at -1 since the takeover: Synapse refuses every power-level change with A's token.
    when(matrixSynapseService.setUserPowerLevel(
            anyString(), anyString(), anyInt(), eq("previous-token")))
        .thenReturn(false);
    when(matrixSynapseService.getRoomMembers("!room:matrix"))
        .thenReturn(Optional.of(List.of("@requester:matrix", "@taker:matrix")));
    when(matrixSynapseService.removeUserFromRoom(
            "!room:matrix", "@requester:matrix", "taker-token"))
        .thenReturn(true);
    when(caseHandoverRequestRepository.findByStatusAndAccessTypeAndExpiresAtLessThanEqual(
            CaseHandoverRequest.Status.GRANTED,
            CaseHandoverRequest.AccessType.CO_ACCESS,
            LocalDateTime.of(2026, 8, 16, 10, 0)))
        .thenReturn(List.of(request));
    when(caseHandoverRequestRepository.findByIdForUpdate(request.getId()))
        .thenReturn(Optional.of(request));

    assertEquals(1, caseHandoverService.expireCoAccess());

    assertEquals(CaseHandoverRequest.Status.EXPIRED, request.getStatus());
    verify(matrixSynapseService)
        .removeUserFromRoom("!room:matrix", "@requester:matrix", "taker-token");
  }

  @Test
  void hasAnyActiveCoAccessSeesALiveGrantOfAnyColleagueButNotAnExpiredOne() {
    CaseHandoverRequest grant = grantedAdviceRequest();
    grant.setExpiresAt(LocalDateTime.of(2026, 8, 16, 11, 0));
    when(caseHandoverRequestRepository.findBySessionId(123L)).thenReturn(List.of(grant));

    assertTrue(caseHandoverService.hasAnyActiveCoAccess(123L));

    grant.setExpiresAt(LocalDateTime.of(2026, 8, 16, 9, 0));
    assertFalse(caseHandoverService.hasAnyActiveCoAccess(123L));
  }

  @Test
  void expireCoAccessDoesNotRemoveMembershipRequiredByANewerActiveGrant() {
    CaseHandoverRequest expired = grantedAdviceRequest();
    expired.setExpiresAt(LocalDateTime.of(2026, 8, 16, 10, 0));
    expired.setMatrixMembershipAdded(true);
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    CaseHandoverRequest newerGrant = grantedAdviceRequest();
    newerGrant.setId(101L);
    newerGrant.setExpiresAt(LocalDateTime.of(2026, 8, 16, 11, 0));
    newerGrant.setMatrixMembershipAdded(false);
    when(caseHandoverRequestRepository.findByStatusAndAccessTypeAndExpiresAtLessThanEqual(
            CaseHandoverRequest.Status.GRANTED,
            CaseHandoverRequest.AccessType.CO_ACCESS,
            LocalDateTime.of(2026, 8, 16, 10, 0)))
        .thenReturn(List.of(expired));
    when(caseHandoverRequestRepository.findActiveGrantExcluding(
            eq(123L),
            eq("requester"),
            eq(expired.getId()),
            eq(
                List.of(
                    CaseHandoverRequest.Status.GRANTED,
                    CaseHandoverRequest.Status.GRANTED_PENDING_CLIENT_OPTOUT)),
            eq(LocalDateTime.of(2026, 8, 16, 10, 0)),
            any()))
        .thenReturn(List.of(newerGrant));
    when(caseHandoverRequestRepository.findByIdForUpdate(expired.getId()))
        .thenReturn(Optional.of(expired));

    assertEquals(1, caseHandoverService.expireCoAccess());

    assertEquals(CaseHandoverRequest.Status.EXPIRED, expired.getStatus());
    assertTrue(newerGrant.getMatrixMembershipAdded());
    verify(caseHandoverRequestRepository).save(newerGrant);
    var page = ArgumentCaptor.forClass(org.springframework.data.domain.Pageable.class);
    verify(caseHandoverRequestRepository)
        .findActiveGrantExcluding(
            eq(123L),
            eq("requester"),
            eq(expired.getId()),
            eq(
                List.of(
                    CaseHandoverRequest.Status.GRANTED,
                    CaseHandoverRequest.Status.GRANTED_PENDING_CLIENT_OPTOUT)),
            eq(LocalDateTime.of(2026, 8, 16, 10, 0)),
            page.capture());
    assertEquals(1, page.getValue().getPageSize());
    verifyNoMatrixRemoval();
  }

  @Test
  void expireCoAccessKeepsStandingMembershipForLegacyAndPreProvisionedRequests() {
    CaseHandoverRequest request = grantedAdviceRequest();
    request.setMatrixMembershipAdded(null);
    request.setExpiresAt(LocalDateTime.of(2026, 8, 16, 10, 0));
    when(caseHandoverRequestRepository.findByStatusAndAccessTypeAndExpiresAtLessThanEqual(
            CaseHandoverRequest.Status.GRANTED,
            CaseHandoverRequest.AccessType.CO_ACCESS,
            LocalDateTime.of(2026, 8, 16, 10, 0)))
        .thenReturn(List.of(request));
    when(caseHandoverRequestRepository.findByIdForUpdate(request.getId()))
        .thenReturn(Optional.of(request));

    assertEquals(1, caseHandoverService.expireCoAccess());

    assertEquals(CaseHandoverRequest.Status.EXPIRED, request.getStatus());
    verifyNoMatrixRemoval();
  }

  @Test
  void reclaim_returnsTheCaseToTheOriginalCounsellorAndRecordsTheAudit() {
    var takeover = givenGrantedTakeover("COUNSELLOR_IS_ILL");
    session.setOwnershipRevision(7L);

    CaseHandoverStatus status = caseHandoverService.reclaim(123L);

    assertEquals(previous, session.getConsultant());
    assertEquals(8L, session.getOwnershipRevision());
    assertThat(status.getOwnershipRevision()).isEqualTo(8L);
    assertEquals(CaseHandoverRequest.Status.RECLAIMED, takeover.getStatus());
    assertEquals("RECLAIMED", takeover.getAuditOutcome());
    assertEquals(LocalDateTime.of(2026, 8, 16, 10, 0), takeover.getResolvedAt());
    verify(caseHandoverRequestRepository).save(takeover);
    assertTrue(status.isCanViewContent());
    // ADR-002: the cover counsellor keeps their Matrix membership; the curtain re-hides them.
    verify(matrixSynapseService, never()).removeUserFromRoom(any(), any(), any());
    verify(sessionSupervisorFacade).queueFormerOwnerRemoval(session, requester, previous);
    verify(sessionSupervisorFacade).attachStandingSupervisorIfAssigned(123L, previous);
  }

  /**
   * ORISO-Frontend#2934: the advice seeker is told the case is back with the original counsellor.
   * Product owner, 11 Dec: their own hand-back card ("Ihre Beratungsperson {Name} ist wieder für
   * Sie da."), not the takeover card. It goes out only once the reclaim commits.
   */
  @Test
  void reclaim_tellsTheAdviceSeekerAfterCommitWithTheHandBackCardAndEvent() {
    var takeover = givenGrantedTakeover("COUNSELLOR_IS_ILL");
    TransactionSynchronizationManager.initSynchronization();
    try {
      caseHandoverService.reclaim(123L);

      verify(matrixSessionSystemMessageService, never())
          .postCaseHandBackMessage(any(), any(), any(), any());
      TransactionSynchronizationManager.getSynchronizations()
          .forEach(TransactionSynchronization::afterCommit);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    var metadata =
        ArgumentCaptor.forClass(MatrixSessionSystemMessageService.GrantedAccessMetadata.class);
    verify(matrixSessionSystemMessageService, times(1))
        .postCaseHandBackMessage(
            eq(session),
            eq("Previous Counsellor"),
            eq("Ihre Beratungsperson Previous Counsellor ist wieder für Sie da."),
            metadata.capture());
    assertNull(metadata.getValue().requestId());
    verify(matrixSessionSystemMessageService, never())
        .postCaseHandoverGrantedMessage(any(), any(), any(), any());
    verify(eventNotificationService)
        .createEvent(
            eq("asker"),
            eq("case.handover.granted"),
            eq(EventNotificationService.CATEGORY_SYSTEM),
            eq("Your counsellor is back"),
            eq("Ihre Beratungsperson Previous Counsellor ist wieder für Sie da."),
            any(),
            any(),
            eq(123L),
            eq(7L));
    verify(eventNotificationService).buildCaseHandBackParams(session, "Previous Counsellor");
    verify(caseHandoverEmailNotification).clientInformedOfReclaim(takeover);
  }

  /**
   * ORISO-Frontend#2934, product owner 11 Dec: an offer back to someone who owned the case before
   * is a hand-back. The advice seeker reads "Ihre Beratungsperson {Name} ist wieder für Sie da.",
   * not the absence text of the offer's reason, and not a "new counsellor" card.
   */
  @Test
  void acceptedOffer_backToAPreviousOwner_postsTheHandBackCard() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request = givenAcceptableOffer(recipient);
    CaseHandoverRequest earlierTakeover =
        CaseHandoverRequest.builder()
            .id(400L)
            .session(session)
            .previousConsultant(recipient)
            .requesterConsultant(requester)
            .accessType(CaseHandoverRequest.AccessType.TAKEOVER)
            .status(CaseHandoverRequest.Status.GRANTED)
            .build();
    when(caseHandoverRequestRepository.findBySessionId(123L))
        .thenReturn(List.of(earlierTakeover, request));

    caseHandoverService.resolveRecipientDecision(123L, 501L, true);

    verify(matrixSessionSystemMessageService)
        .postCaseHandBackMessage(
            eq(session),
            eq("Recipient"),
            eq("Ihre Beratungsperson Recipient ist wieder für Sie da."),
            any());
    verify(matrixSessionSystemMessageService, never())
        .postCaseHandoverGrantedMessage(any(), any(), any(), any());
  }

  /**
   * A cover counsellor whose takeover was reclaimed owned the case too, although no request names
   * them as previous owner. Offered the case again, the seeker reads that they are back.
   */
  @Test
  void acceptedOffer_backToACoverCounsellorWhoseTakeoverWasReclaimed_postsTheHandBackCard() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request = givenAcceptableOffer(recipient);
    CaseHandoverRequest reclaimedTakeover =
        CaseHandoverRequest.builder()
            .id(400L)
            .session(session)
            .previousConsultant(requester)
            .requesterConsultant(recipient)
            .accessType(CaseHandoverRequest.AccessType.TAKEOVER)
            .status(CaseHandoverRequest.Status.RECLAIMED)
            .build();
    when(caseHandoverRequestRepository.findBySessionId(123L))
        .thenReturn(List.of(reclaimedTakeover, request));

    caseHandoverService.resolveRecipientDecision(123L, 501L, true);

    verify(matrixSessionSystemMessageService)
        .postCaseHandBackMessage(eq(session), eq("Recipient"), anyString(), any());
  }

  /**
   * Review on #1927: {@code access_type} stays nullable. Migration 0094 filled in the rows it
   * found, but a pod from before 0094 still running in a rolling deploy writes rows without one. A
   * granted takeover among them still made its requester the owner, so it still counts for the
   * hand-back.
   */
  @Test
  void acceptedOffer_backToACoverCounsellorFromALegacyRowWithoutAccessType_postsTheHandBackCard() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request = givenAcceptableOffer(recipient);
    CaseHandoverRequest legacyTakeover =
        CaseHandoverRequest.builder()
            .id(399L)
            .session(session)
            .previousConsultant(requester)
            .requesterConsultant(recipient)
            .reasonCode("COUNSELLOR_IS_ILL")
            .status(CaseHandoverRequest.Status.RECLAIMED)
            .build();
    when(caseHandoverRequestRepository.findBySessionId(123L))
        .thenReturn(List.of(legacyTakeover, request));

    caseHandoverService.resolveRecipientDecision(123L, 501L, true);

    verify(matrixSessionSystemMessageService)
        .postCaseHandBackMessage(eq(session), eq("Recipient"), anyString(), any());
  }

  /** A failing history lookup must never fail the grant; it reads as a takeover. */
  @Test
  void acceptedOffer_whenTheOwnerHistoryCannotBeRead_stillGrantsWithTheTakeoverCard() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    givenAcceptableOffer(recipient);
    when(caseHandoverRequestRepository.findBySessionId(123L))
        .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db hiccup"));
    ArgumentCaptor<TransactionDefinition> definitions =
        ArgumentCaptor.forClass(TransactionDefinition.class);

    assertEquals(
        "GRANTED", caseHandoverService.resolveRecipientDecision(123L, 501L, true).getStatus());

    verify(matrixSessionSystemMessageService)
        .postCaseHandoverGrantedMessage(eq(session), eq("Recipient"), anyString(), any());
    // A failed query marks its transaction rollback-only. The lookup therefore runs in a
    // read-only transaction of its own, which is rolled back alone; the grant's survives.
    verify(transactionManager, org.mockito.Mockito.atLeastOnce())
        .getTransaction(definitions.capture());
    assertTrue(
        definitions.getAllValues().stream()
            .anyMatch(
                definition ->
                    definition.isReadOnly()
                        && definition.getPropagationBehavior()
                            == TransactionDefinition.PROPAGATION_REQUIRES_NEW));
    verify(transactionManager).rollback(transactionStatus);
  }

  /** Inside a sentence the neutral phrase is lower case; at its start upper case. */
  @Test
  void neutralAdvisorPhrase_followsTheSentence() {
    String rendered =
        ReflectionTestUtils.invokeMethod(
            caseHandoverService,
            "renderAdvisor",
            "Während dieser Zeit betreut {{newAdvisor}} deinen Fall. {{newAdvisor}} ist da.",
            null,
            session);

    assertEquals(
        "Während dieser Zeit betreut eine andere Beratungsperson deinen Fall. Eine andere"
            + " Beratungsperson ist da.",
        rendered);
  }

  @Test
  void acceptedOffer_toSomeoneWhoNeverOwnedTheCase_keepsTheTakeoverCard() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request = givenAcceptableOffer(recipient);
    when(caseHandoverRequestRepository.findBySessionId(123L)).thenReturn(List.of(request));

    caseHandoverService.resolveRecipientDecision(123L, 501L, true);

    verify(matrixSessionSystemMessageService)
        .postCaseHandoverGrantedMessage(eq(session), eq("Recipient"), anyString(), any());
    verify(matrixSessionSystemMessageService, never())
        .postCaseHandBackMessage(any(), any(), any(), any());
  }

  /**
   * ORISO-Frontend#2934: a counsellor without a public display name was shown to the advice seeker
   * by their login ("jacqueline.bouvier_at_trail.ist", an e-mail in disguise). The seeker reads a
   * neutral "Ihre Beratungsperson" instead, and the card carries no name at all.
   */
  @Test
  void takeover_byACounsellorWithoutDisplayName_neverShowsTheSeekerTheLogin() {
    requester.setDisplayName(null);
    requester.setUsername("jacqueline.bouvier_at_trail.ist");
    ArgumentCaptor<String> cardName = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<String> description = ArgumentCaptor.forClass(String.class);

    requestAccess(123L, "COUNSELLOR_IS_ILL", "Colleague is unavailable.");

    verify(matrixSessionSystemMessageService)
        .postCaseHandoverGrantedMessage(
            eq(session), cardName.capture(), description.capture(), any());
    assertNull(cardName.getValue());
    assertThat(description.getValue())
        .startsWith("Eine andere Beratungsperson hat deinen Fall übernommen")
        .doesNotContain("jacqueline");
    verify(eventNotificationService)
        .createEvent(
            eq("asker"),
            eq("case.handover.granted"),
            any(),
            any(),
            org.mockito.ArgumentMatchers.argThat(text -> !text.contains("jacqueline")),
            any(),
            any(),
            any(),
            any());
    // No name in the params: the client words a nameless counsellor itself.
    verify(eventNotificationService)
        .buildCaseHandoverParams(
            eq(session), isNull(), isNull(), isNull(), isNull(), isNull(), anyString());
  }

  /** The consent prompt names the counsellor too, so the same rule applies before the grant. */
  @Test
  void consentPrompt_forACounsellorWithoutDisplayName_neverShowsTheSeekerTheLogin() {
    Consultant recipient = eligibleConsultant("recipient", null);
    recipient.setUsername("jacqueline.bouvier_at_trail.ist");
    CaseHandoverRequest request = givenAcceptableOffer(recipient);
    request.setClientConsent(CaseHandoverConsentMode.OPT_IN);
    request.setClientConsentRequired(true);

    caseHandoverService.resolveRecipientDecision(123L, 501L, true);

    verify(eventNotificationService)
        .createEvent(
            eq("asker"),
            eq("case.handover.consent.requested"),
            any(),
            any(),
            org.mockito.ArgumentMatchers.argThat(
                text ->
                    text.startsWith("Eine andere Beratungsperson") && !text.contains("jacqueline")),
            any(),
            any(),
            any(),
            any());
  }

  private CaseHandoverRequest givenAcceptableOffer(Consultant recipient) {
    CaseHandoverRequest request = pushRequest(recipient, UUID.randomUUID());
    request.setClientConsent(CaseHandoverConsentMode.NONE);
    session.setConsultant(requester);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(recipient);
    when(consultantService.getConsultant(recipient.getId())).thenReturn(Optional.of(recipient));
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(501L, 123L))
        .thenReturn(Optional.of(request));
    return request;
  }

  @Test
  void reclaim_thatRollsBackPostsNoChatCard() {
    givenGrantedTakeover("COUNSELLOR_IS_ILL");
    TransactionSynchronizationManager.initSynchronization();
    try {
      caseHandoverService.reclaim(123L);
      TransactionSynchronizationManager.getSynchronizations()
          .forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    verify(matrixSessionSystemMessageService, never())
        .postCaseHandoverGrantedMessage(any(), any(), any(), any());
    verify(matrixSessionSystemMessageService, never())
        .postCaseHandBackMessage(any(), any(), any(), any());
  }

  /** ORISO-Frontend#2934: a direct reassign tells the advice seeker like a takeover does. */
  @Test
  void notifyClientOfReassignment_postsTheTakeoverCardAndEventForTheNewOwner() {
    session.setConsultant(requester);

    caseHandoverService.notifyClientOfReassignment(session, requester);

    verify(matrixSessionSystemMessageService, times(1))
        .postCaseHandoverGrantedMessage(
            eq(session), eq("Requesting Counsellor"), anyString(), any());
    verify(eventNotificationService)
        .createEvent(
            eq("asker"),
            eq("case.handover.granted"),
            eq(EventNotificationService.CATEGORY_SYSTEM),
            eq("New counsellor took over your case"),
            anyString(),
            any(),
            any(),
            eq(123L),
            eq(7L));
    verifyNoInteractions(caseHandoverEmailNotification);
  }

  @Test
  void notifyClientOfReassignment_neverFailsTheSavedReassignment() {
    doThrow(new IllegalStateException("event store down"))
        .when(eventNotificationService)
        .createEvent(any(), any(), any(), any(), any(), any(), any(), any(), any());

    var logs = new ListAppender<ILoggingEvent>();
    var logger = (Logger) LoggerFactory.getLogger(CaseHandoverService.class);
    logs.start();
    logger.addAppender(logs);
    try {
      assertDoesNotThrow(() -> caseHandoverService.notifyClientOfReassignment(session, requester));
      assertThat(logs.list)
          .extracting(ILoggingEvent::getFormattedMessage)
          .anyMatch(line -> line.contains("IllegalStateException"))
          .noneMatch(line -> line.contains("123") || line.contains("event store down"));
    } finally {
      logger.detachAppender(logs);
      logs.stop();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"COUNSELLOR_LEFT", "ASSIGNMENT_ENDED"})
  void reclaim_isRefusedForPermanentReasons(String reasonCode) {
    var takeover = givenGrantedTakeover(reasonCode);

    assertThrows(ConflictException.class, () -> caseHandoverService.reclaim(123L));

    assertEquals(requester, session.getConsultant());
    assertEquals(CaseHandoverRequest.Status.GRANTED, takeover.getStatus());
  }

  /**
   * The takeover gave the cover counsellor the owner's level 100 with the original counsellor's
   * token, so both now sit at 100. Matrix refuses lowering another member whose level is not below
   * your own; only the cover counsellor can lower their own entry.
   */
  @Test
  void reclaim_setsTheCoverCounsellorBackToMemberLevel() {
    givenGrantedTakeoverInMatrixRoom();
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix.test"))
        .thenReturn("cover-token");
    when(matrixSynapseService.setUserPowerLevel(
            "!case:matrix.test", "@requester:matrix.test", 0, "cover-token"))
        .thenReturn(true);

    caseHandoverService.reclaim(123L);

    verify(matrixSynapseService)
        .setUserPowerLevel("!case:matrix.test", "@requester:matrix.test", 0, "cover-token");
    verify(matrixSynapseService, never()).removeUserFromRoom(any(), any(), any());
  }

  /**
   * FE#2710 (ADR-019): while the cover counsellor owned the case, the original counsellor was made
   * a reader (-1). Once the cover counsellor stepped down to 0, nobody left in the room could raise
   * the original counsellor again, so the cover counsellor hands the owner level back first.
   */
  @Test
  void reclaim_givesTheOwnerLevelBackBeforeTheCoverCounsellorStepsDown() {
    givenGrantedTakeoverInMatrixRoom();
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix.test"))
        .thenReturn("cover-token");
    when(matrixSynapseService.setUserPowerLevel(any(), any(), anyInt(), any())).thenReturn(true);

    caseHandoverService.reclaim(123L);

    var order = org.mockito.Mockito.inOrder(matrixSynapseService);
    order
        .verify(matrixSynapseService)
        .setUserPowerLevel("!case:matrix.test", "@previous:matrix.test", 100, "cover-token");
    order
        .verify(matrixSynapseService)
        .setUserPowerLevel("!case:matrix.test", "@requester:matrix.test", 0, "cover-token");
  }

  /**
   * FE#2710 (CodeRabbit on #1843): in a case that is read-only for colleagues, reclaim changes no
   * Matrix level inside its transaction. Raising the returning owner there would survive a failed
   * commit, which leaves ownership with the cover. The after-commit re-enforcement restores the
   * committed owner with the cover's token and only then lowers the cover. If the restore fails,
   * the cover keeps the owner level.
   */
  @Test
  void reclaim_inAReadOnlyCaseWithoutTeamberatung_changesNoMatrixLevelBeforeCommit() {
    var takeover = givenGrantedTakeoverInMatrixRoom();
    session.setTeamSession(false);
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    session.setTeamReadOnlySince(LocalDateTime.of(2026, 12, 2, 9, 0));
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix.test"))
        .thenReturn("cover-token");

    caseHandoverService.reclaim(123L);

    assertEquals(previous, session.getConsultant());
    assertEquals(CaseHandoverRequest.Status.RECLAIMED, takeover.getStatus());
    verify(matrixSynapseService, never()).setUserPowerLevel(any(), any(), anyInt(), any());
    verify(teamSessionReadOnlyService).reenforceAfterCommitIfMarked(123L);
  }

  @Test
  void reclaim_inAReadOnlyTeamCase_reappliesReadOnlyInsteadOfDemotingTheCover() {
    var takeover = givenGrantedTakeoverInMatrixRoom();
    takeover.setReasonCode("TEAM_TAKEOVER");
    session.setTeamSession(true);
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    session.setTeamReadOnlySince(LocalDateTime.of(2026, 8, 1, 9, 0));

    caseHandoverService.reclaim(123L);

    assertEquals(previous, session.getConsultant());
    assertEquals(CaseHandoverRequest.Status.RECLAIMED, takeover.getStatus());
    verify(teamSessionReadOnlyService).reenforceAfterCommitIfMarked(123L);
    verify(matrixSynapseService, never()).setUserPowerLevel(any(), any(), anyInt(), any());
  }

  @Test
  void reclaim_inATeamCaseThatIsNotReadOnly_demotesTheCoverAsBefore() {
    givenGrantedTakeoverInMatrixRoom();
    session.setTeamSession(true);
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix.test"))
        .thenReturn("cover-token");
    when(matrixSynapseService.setUserPowerLevel(
            "!case:matrix.test", "@requester:matrix.test", 0, "cover-token"))
        .thenReturn(true);

    caseHandoverService.reclaim(123L);

    verify(matrixSynapseService)
        .setUserPowerLevel("!case:matrix.test", "@requester:matrix.test", 0, "cover-token");
    verify(teamSessionReadOnlyService, never()).reenforceAfterCommitIfMarked(any());
  }

  @Test
  void reclaim_stillCompletesWhenTheCoverCounsellorCannotBeDemoted() {
    var takeover = givenGrantedTakeoverInMatrixRoom();
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix.test"))
        .thenReturn("cover-token");
    when(matrixSynapseService.setUserPowerLevel(any(), any(), anyInt(), any())).thenReturn(false);

    caseHandoverService.reclaim(123L);

    assertEquals(previous, session.getConsultant());
    assertEquals(CaseHandoverRequest.Status.RECLAIMED, takeover.getStatus());
  }

  @Test
  void reclaim_withoutAMatrixRoom_leavesPowerLevelsAlone() {
    givenGrantedTakeover("COUNSELLOR_IS_ILL");
    requester.setMatrixUserId("@requester:matrix.test");

    caseHandoverService.reclaim(123L);

    verify(matrixSynapseService, never()).setUserPowerLevel(any(), any(), anyInt(), any());
  }

  @Test
  void reclaim_isForbiddenForAnyoneButTheCounsellorTheCaseWasTakenFrom() {
    givenGrantedTakeover("COUNSELLOR_IS_ILL");
    when(userAccountService.retrieveValidatedConsultant())
        .thenReturn(consultant("colleague", "Colleague"));

    assertThrows(ForbiddenException.class, () -> caseHandoverService.reclaim(123L));

    assertEquals(requester, session.getConsultant());
  }

  /** Moved out of the case's department after the takeover: the GET already answers 403. */
  @Test
  void reclaim_isForbiddenWhenTheOriginalCounsellorNoLongerBelongsToTheCasesDepartment() {
    givenGrantedTakeover("COUNSELLOR_IS_ILL");
    ConsultantTopic otherDepartment = new ConsultantTopic();
    otherDepartment.setConsultant(previous);
    otherDepartment.setTopicId(5L);
    previous.setConsultantTopics(Set.of(otherDepartment));
    session.setMainTopicId(99L);

    assertThrows(ForbiddenException.class, () -> caseHandoverService.reclaim(123L));

    assertEquals(requester, session.getConsultant());
    verify(sessionRepository, never()).save(session);
  }

  @Test
  void reclaim_isRefusedWhenTheCaseHasMovedOnSinceTheTakeover() {
    givenGrantedTakeover("COUNSELLOR_IS_ILL");
    var third = consultant("third", "Third Counsellor");
    session.setConsultant(third);

    assertThrows(ConflictException.class, () -> caseHandoverService.reclaim(123L));

    assertEquals(third, session.getConsultant());
  }

  @Test
  void reclaim_leavesTheHandoverUnchangedWhenTheOwnershipWriteConflicts() {
    var takeover = givenGrantedTakeoverInMatrixRoom();
    when(sessionOwnershipService.updateOwner(eq(session), eq(previous), any(), any()))
        .thenThrow(new ConflictException("Session ownership changed"));

    assertThrows(ConflictException.class, () -> caseHandoverService.reclaim(123L));

    assertEquals(requester, session.getConsultant());
    assertEquals(CaseHandoverRequest.Status.GRANTED, takeover.getStatus());
    verify(caseHandoverRequestRepository, never()).save(takeover);
    verifyNoInteractions(matrixSynapseService, sessionSupervisorFacade);
  }

  @ParameterizedTest
  @CsvSource({"COUNSELLOR_IS_ILL,true", "COUNSELLOR_LEFT,false", "ASSIGNMENT_ENDED,false"})
  void getStatus_offersReclaimToTheOriginalCounsellorOnlyAfterAnAbsenceTakeover(
      String reasonCode, boolean canReclaim) {
    givenGrantedTakeover(reasonCode);
    ConsultantAgency previousAgency = new ConsultantAgency();
    previousAgency.setAgencyId(10L);
    previousAgency.setConsultant(previous);
    previous.setConsultantAgencies(Set.of(previousAgency));

    CaseHandoverStatus status = caseHandoverService.getStatus(123L);

    assertEquals(canReclaim, status.isCanReclaim());
    assertFalse(status.isCanViewContent());
  }

  private void verifyNoMatrixRemoval() {
    verify(matrixSynapseService, never()).removeUserFromRoom(anyString(), anyString(), anyString());
  }

  @Test
  void expireCoAccess_keepsTheLeaseGrantedWhenMatrixRemovalCannotBeConfirmed() {
    CaseHandoverRequest request = grantedAdviceRequest();
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.getRoomMembers("!room:matrix"))
        .thenReturn(Optional.of(List.of("@requester:matrix")));
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(caseHandoverRequestRepository.findByStatusAndAccessTypeAndExpiresAtLessThanEqual(
            CaseHandoverRequest.Status.GRANTED,
            CaseHandoverRequest.AccessType.CO_ACCESS,
            LocalDateTime.of(2026, 8, 16, 10, 0)))
        .thenReturn(List.of(request));

    assertEquals(0, caseHandoverService.expireCoAccess());

    assertEquals(CaseHandoverRequest.Status.GRANTED, request.getStatus());
    verify(caseHandoverRequestRepository, never()).save(request);
  }

  @Test
  void expireCoAccess_doesNotRemoveWhenMembershipLookupIsUnknown() {
    CaseHandoverRequest request = grantedAdviceRequest();
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    when(matrixSynapseService.getRoomMembers("!room:matrix")).thenReturn(Optional.empty());
    when(caseHandoverRequestRepository.findByStatusAndAccessTypeAndExpiresAtLessThanEqual(
            CaseHandoverRequest.Status.GRANTED,
            CaseHandoverRequest.AccessType.CO_ACCESS,
            LocalDateTime.of(2026, 8, 16, 10, 0)))
        .thenReturn(List.of(request));

    assertEquals(0, caseHandoverService.expireCoAccess());

    assertEquals(CaseHandoverRequest.Status.GRANTED, request.getStatus());
    verify(matrixSynapseService, never()).removeUserFromRoom(anyString(), anyString(), anyString());
  }

  @Test
  void expireCoAccess_keepsProcessingWhenMatrixReconciliationFails() {
    CaseHandoverRequest failingRequest = grantedAdviceRequest();
    failingRequest.setId(100L);
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    when(matrixSynapseService.getRoomMembers("!room:matrix"))
        .thenThrow(new IllegalStateException("Matrix unavailable"));
    Session roomlessSession = new Session();
    roomlessSession.setId(124L);
    roomlessSession.setTenantId(7L);
    CaseHandoverRequest healthyRequest = grantedAdviceRequest();
    healthyRequest.setId(101L);
    healthyRequest.setSession(roomlessSession);
    healthyRequest.setExpiresAt(LocalDateTime.of(2026, 8, 16, 10, 0));
    when(caseHandoverRequestRepository.findByStatusAndAccessTypeAndExpiresAtLessThanEqual(
            CaseHandoverRequest.Status.GRANTED,
            CaseHandoverRequest.AccessType.CO_ACCESS,
            LocalDateTime.of(2026, 8, 16, 10, 0)))
        .thenReturn(List.of(failingRequest, healthyRequest));
    when(caseHandoverRequestRepository.findByIdForUpdate(healthyRequest.getId()))
        .thenReturn(Optional.of(healthyRequest));

    assertEquals(1, caseHandoverService.expireCoAccess());

    assertEquals(CaseHandoverRequest.Status.GRANTED, failingRequest.getStatus());
    assertEquals(CaseHandoverRequest.Status.EXPIRED, healthyRequest.getStatus());
    verify(caseHandoverRequestRepository).save(healthyRequest);
  }

  @Test
  void expirySchedulerEntrypoint_isVoidForSharedSchedulerAdvice() throws Exception {
    var method = CaseHandoverService.class.getMethod("expireCoAccessSchedule");

    assertEquals(void.class, method.getReturnType());
    assertTrue(
        method.isAnnotationPresent(org.springframework.scheduling.annotation.Scheduled.class));
    assertFalse(
        method.isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class));
    assertFalse(
        CaseHandoverService.class
            .getMethod("expireCoAccess")
            .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class));
  }

  @Test
  void expiryScheduler_usesSharedLeaseAndTechnicalTenantContext() {
    when(caseHandoverRequestRepository.findByStatusAndAccessTypeAndExpiresAtLessThanEqual(
            any(), any(), any()))
        .thenAnswer(
            invocation -> {
              assertEquals(TenantContext.TECHNICAL_TENANT_ID, TenantContext.getCurrentTenant());
              return List.of();
            });

    caseHandoverService.expireCoAccessSchedule();

    verify(scheduledTaskClaimService).tryClaim(eq("case-handover-co-access-expiry"), any());
    assertNull(TenantContext.getCurrentTenant());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void requestAccess_deniesAndKeepsContentLocked_WhenPolicyDoesNotAllowReason(boolean alwaysAsk) {
    session.setAlwaysAskBeforeAdditionalAccess(alwaysAsk);
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(
            new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                    .CaseHandoverPolicies()
                .reasons(
                    Map.of(
                        "COUNSELLOR_IS_ILL",
                        tenantPolicy(
                            "COUNSELLOR_IS_ILL",
                            "Unplanned absence",
                            de.caritas.cob.userservice.tenantadminservice.generated.web.model
                                .CaseHandoverConsentValue.NONE,
                            true,
                            false,
                            null))));

    CaseHandoverStatus status =
        caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Needs cover.");

    assertEquals("DENIED", status.getStatus());
    assertFalse(status.isCanViewContent());
    assertEquals("ACCESS_DENIED", status.getAuditOutcome());
    assertEquals(previous, session.getConsultant());
    verify(sessionRepository, never()).save(session);
  }

  @Test
  void requestAccess_deniesAndKeepsContentLocked_WhenCaseAlreadyGrantedToAnotherCounsellor() {
    Consultant other = consultant("other", "Other Counsellor");
    when(caseHandoverRequestRepository.findBySessionIdAndStatusOrderByCreatedAtDesc(
            123L, CaseHandoverRequest.Status.GRANTED))
        .thenReturn(List.of(grantedRequest(other)));

    CaseHandoverStatus status =
        caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Needs cover.");

    assertEquals("DENIED", status.getStatus());
    assertFalse(status.isCanViewContent());
    assertEquals("ALREADY_ANSWERED", status.getAuditOutcome());
    assertEquals(previous, session.getConsultant());
    verify(sessionRepository, never()).save(session);
  }

  @Test
  void getStatus_returnsNotRequestedLockedState_WhenNoRequestExists() {
    CaseHandoverStatus status = caseHandoverService.getStatus(123L);

    assertEquals("NOT_REQUESTED", status.getStatus());
    assertFalse(status.isCanViewContent());
  }

  @Test
  void getStatus_letsADepartmentColleagueReadAnAcceptedTeamCase_withoutARequest() {
    // FE#2494 *4 decision d: Teamberatung is read access for the team, writing stays with the
    // owner.
    givenTeamRoomMember();

    CaseHandoverStatus status = caseHandoverService.getStatus(123L);

    assertEquals("GRANTED", status.getStatus());
    assertTrue(status.isCanViewContent());
    assertEquals("TEAM_READER", status.getAuditOutcome());
    assertNull(status.getAccessType());
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void getStatus_keepsTeamReadingAfterTheCentreLeftTeamberatung() {
    // FE#2494 *4 (Frank, 2026-11-25): the case keeps the model it was created under; the centre's
    // current choice is not even read.
    givenTeamRoomMember();

    CaseHandoverStatus status = caseHandoverService.getStatus(123L);

    assertEquals("TEAM_READER", status.getAuditOutcome());
    assertTrue(status.isCanViewContent());
    verify(caseSharingGate, never()).currentModel(any(), any());
  }

  @Test
  void getStatus_reportsNoTeamReadingToAColleagueOutsideTheCaseRoom() {
    // A read grant is only reported where it can be exercised.
    givenTeamRoomMember();
    when(matrixRoomMembershipLookup.findJoinedRoomsForMatrixUser(any()))
        .thenReturn(Optional.of(List.of("!other:example.org")));

    CaseHandoverStatus status = caseHandoverService.getStatus(123L);

    assertEquals("NOT_REQUESTED", status.getStatus());
    assertFalse(status.isCanViewContent());
  }

  @Test
  void getStatus_keepsTheReclaimOfAnAbsenceTakeoverInATeamCase() {
    givenGrantedTakeover("COUNSELLOR_IS_ILL");
    ConsultantAgency previousAgency = new ConsultantAgency();
    previousAgency.setAgencyId(10L);
    previousAgency.setConsultant(previous);
    previous.setConsultantAgencies(Set.of(previousAgency));
    givenTeamRoomMember();

    CaseHandoverStatus status = caseHandoverService.getStatus(123L);

    // Before the fix the team branch answered first and dropped the reclaim.
    assertTrue(status.isCanReclaim());
    assertTrue(status.isCanViewContent());
  }

  @Test
  void getStatus_refusesATeamCaseOutsideTheRequesterDepartment() {
    session.setTeamSession(true);
    session.setMatrixRoomId(TEAM_ROOM);
    givenRequesterTopics(5L);
    session.setMainTopicId(99L);

    assertThrows(ForbiddenException.class, () -> caseHandoverService.getStatus(123L));
    verify(caseSharingGate, never()).currentModel(any(), any());
  }

  @Test
  void getStatus_refusesATeamCaseThatIsAMembersOnlyChat() {
    session.setTeamSession(true);
    session.setMatrixRoomId(TEAM_ROOM);
    when(membersOnlyChatAccess.concerns(session)).thenReturn(true);

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> caseHandoverService.getStatus(123L));
  }

  // FE#2494 *4 (Frank, 30 Nov): a team reader takes the case over himself, with consent.

  @Test
  void requestAccess_teamTakeoverAsksTheAdviceSeekerAndKeepsTheOwner() {
    givenTeamRoomMember();

    CaseHandoverStatus status = caseHandoverService.requestAccess(123L, "TEAM_TAKEOVER", null);

    assertEquals("PENDING_CLIENT_CONSENT", status.getStatus());
    assertEquals(previous, session.getConsultant());
    ArgumentCaptor<CaseHandoverRequest> saved = ArgumentCaptor.forClass(CaseHandoverRequest.class);
    verify(caseHandoverRequestRepository).save(saved.capture());
    assertEquals("TEAM_TAKEOVER", saved.getValue().getReasonCode());
    assertEquals(CaseHandoverConsentMode.OPT_IN, saved.getValue().getClientConsent());
    assertEquals(
        de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType.TAKEOVER,
        saved.getValue().getAccessType());
    // no case handover policy and no centre read: the team case itself allows it
    verify(caseSharingGate, never()).requireCaseHandover(any(), any(), any(), any());
    verify(caseHandoverPolicyCacheService, never()).getCurrent(any());
    // the asker's card learns it is a takeover, never the reason
    verify(eventNotificationService)
        .buildCaseHandoverTakeoverParams(eq(session), any(), any(), eq("OPT_IN"));
    verify(eventNotificationService)
        .createEvent(
            any(),
            eq("case.handover.consent.requested"),
            any(),
            eq("Neue:r Berater:in möchte Ihren Fall übernehmen"),
            org.mockito.ArgumentMatchers.contains("möchte Ihren Fall übernehmen"),
            any(),
            any(),
            any(),
            any());
  }

  @ParameterizedTest
  @CsvSource({
    "en, 'A new counsellor would like to take over your case', 'Requesting Counsellor would like to take over your case and continue your counselling. Your consent is required.'",
    "fr, 'Un nouveau conseiller ou une nouvelle conseillère souhaite reprendre votre dossier', 'Requesting Counsellor souhaite reprendre votre dossier et poursuivre votre accompagnement. Votre consentement est requis.'",
    "ru, 'Новый консультант хочет принять ваше дело', 'Requesting Counsellor хочет принять ваше дело и продолжить консультирование. Требуется ваше согласие.'",
    "tr, 'Yeni bir danışman vakanızı devralmak istiyor', 'Requesting Counsellor vakanızı devralmak ve danışmanlığınıza devam etmek istiyor. Onayınız gerekiyor.'",
    "uk, 'Новий консультант хоче перейняти вашу справу', 'Requesting Counsellor хоче перейняти вашу справу й продовжити консультування. Потрібна ваша згода.'",
    "ti, 'ሓድሽ ኣማኻሪ ጉዳይካ ክርከብ ይደሊ', 'Requesting Counsellor ጉዳይካ ተረኪቡ ምኽሪ ክቕጽል ይደሊ። ፍቓድካ የድሊ።'"
  })
  void requestAccess_teamTakeoverAsksInTheAdviceSeekersLanguage(
      String language, String expectedTitle, String expectedDescription) {
    // CodeRabbit on #1808: the takeover copy fell back to German for every language but en.
    session.setLanguageCode(LanguageCode.getByCode(language));
    givenTeamRoomMember();

    caseHandoverService.requestAccess(123L, "TEAM_TAKEOVER", null);

    verify(eventNotificationService)
        .createEvent(
            any(),
            eq("case.handover.consent.requested"),
            any(),
            eq(expectedTitle),
            eq(expectedDescription),
            any(),
            any(),
            any(),
            any());
  }

  @Test
  void createOffer_refusesATeamTakeover_whichIsOnlyASelfTakeover() {
    // CodeRabbit on #1808: TEAM_TAKEOVER skips the room-reader check, so an owner must not be
    // able to push it to a colleague who does not read the case.
    givenTeamRoomMember();
    session.setConsultant(requester);
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    org.mockito.Mockito.lenient()
        .when(consultantService.getConsultant("recipient"))
        .thenReturn(Optional.of(recipient));

    assertThrows(
        ForbiddenException.class,
        () ->
            caseHandoverService.createOffer(
                123L, "recipient", "TEAM_TAKEOVER", null, 0L, UUID.randomUUID()));

    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void resolveClientConsent_teamTakeoverMakesTheColleagueTheWritingOwner() {
    givenTeamRoomMember();
    givenMatrixTokensForTheTeamRoom();
    caseHandoverService.requestAccess(123L, "TEAM_TAKEOVER", null);
    ArgumentCaptor<CaseHandoverRequest> saved = ArgumentCaptor.forClass(CaseHandoverRequest.class);
    verify(caseHandoverRequestRepository).save(saved.capture());
    CaseHandoverRequest pending = saved.getValue();
    pending.setId(77L);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(77L, 123L))
        .thenReturn(Optional.of(pending));
    when(caseHandoverRequestRepository.findByIdAndSessionId(77L, 123L))
        .thenReturn(Optional.of(pending));

    var approved = caseHandoverService.resolveClientConsent(123L, 77L, true);

    assertEquals("GRANTED", approved.getStatus());
    assertEquals(requester, session.getConsultant());
    verify(teamSessionReadOnlyService).reenforceAfterCommitIfMarked(123L);
    verify(caseSharingGate, never()).requireCaseHandover(any(), any(), any(), any());
  }

  @Test
  void resolveClientConsent_declinedTeamTakeoverKeepsTheOwner() {
    givenTeamRoomMember();
    caseHandoverService.requestAccess(123L, "TEAM_TAKEOVER", null);
    ArgumentCaptor<CaseHandoverRequest> saved = ArgumentCaptor.forClass(CaseHandoverRequest.class);
    verify(caseHandoverRequestRepository).save(saved.capture());
    CaseHandoverRequest pending = saved.getValue();
    pending.setId(78L);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(78L, 123L))
        .thenReturn(Optional.of(pending));
    when(caseHandoverRequestRepository.findByIdAndSessionId(78L, 123L))
        .thenReturn(Optional.of(pending));

    var declined = caseHandoverService.resolveClientConsent(123L, 78L, false);

    assertEquals("CLIENT_CONSENT_DECLINED", declined.getStatus());
    assertEquals(previous, session.getConsultant());
    verify(teamSessionReadOnlyService, never()).reenforceAfterCommitIfMarked(any());
  }

  @Test
  void requestAccess_teamTakeoverIsRefusedOutsideATeamCase() {
    session.setStatus(Session.SessionStatus.IN_PROGRESS);

    assertThrows(
        ForbiddenException.class,
        () -> caseHandoverService.requestAccess(123L, "TEAM_TAKEOVER", null));
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void requestAccess_teamTakeoverIsRefusedToAColleagueOutsideTheCaseRoom() {
    givenTeamRoomMember();
    when(matrixRoomMembershipLookup.findJoinedRoomsForMatrixUser(any()))
        .thenReturn(Optional.of(List.of("!other:example.org")));

    assertThrows(
        ForbiddenException.class,
        () -> caseHandoverService.requestAccess(123L, "TEAM_TAKEOVER", null));
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void requestAccess_aPolicyReasonInATeamCaseStillAsksTheCaseSharingGate() {
    // Handover to someone else stays closed in Teamberatung (decision c): only TEAM_TAKEOVER skips.
    givenTeamRoomMember();
    givenMatrixTokensForTheTeamRoom();

    caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "cover");

    verify(caseSharingGate).requireCaseHandover(any(), any(), any(), any());
  }

  private static final String TEAM_ROOM = "!team-case:example.org";

  private void givenMatrixTokensForTheTeamRoom() {
    org.mockito.Mockito.lenient()
        .when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    org.mockito.Mockito.lenient()
        .when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix"))
        .thenReturn("requester-token");
    org.mockito.Mockito.lenient()
        .when(matrixSynapseService.joinRoom(TEAM_ROOM, "requester-token"))
        .thenReturn(true);
  }

  private void givenTeamRoomMember() {
    session.setTeamSession(true);
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    session.setMatrixRoomId(TEAM_ROOM);
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    org.mockito.Mockito.lenient()
        .when(matrixRoomMembershipLookup.findJoinedRoomsForMatrixUser(any()))
        .thenReturn(Optional.of(List.of(TEAM_ROOM)));
  }

  @Test
  void getStatus_neverMakesAGroupChatColleagueATeamReader() {
    session.setTeamSession(true);
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    session.setConversationType(
        de.caritas.cob.userservice.api.model.ConversationType.INTERNAL_GROUP);

    CaseHandoverStatus status = caseHandoverService.getStatus(123L);

    assertNotEquals("TEAM_READER", status.getAuditOutcome());
    verify(caseSharingGate, never()).currentModel(any(), any());
  }

  @Test
  void getStatus_keepsATeamEnquiryLocked_untilItIsAccepted() {
    session.setTeamSession(true);
    session.setStatus(Session.SessionStatus.NEW);

    CaseHandoverStatus status = caseHandoverService.getStatus(123L);

    assertEquals("NOT_REQUESTED", status.getStatus());
    assertFalse(status.isCanViewContent());
  }

  @Test
  void getStatus_keepsHistoricalGrantButLocksContent_WhenRequesterNoLongerOwnsSession() {
    Consultant successor = consultant("successor", "Successor Counsellor");
    session.setConsultant(successor);
    LocalDateTime createdAt = LocalDateTime.of(2026, 9, 12, 10, 15);
    LocalDateTime resolvedAt = LocalDateTime.of(2026, 9, 12, 10, 20);
    CaseHandoverRequest historicalGrant = grantedRequest(requester);
    historicalGrant.setCreatedAt(createdAt);
    historicalGrant.setResolvedAt(resolvedAt);
    when(caseHandoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(List.of(historicalGrant));

    CaseHandoverStatus status = caseHandoverService.getStatus(123L);

    assertEquals(99L, status.getRequestId());
    assertEquals("GRANTED", status.getStatus());
    assertFalse(status.isCanViewContent());
    assertEquals("ACCESS_GRANTED", status.getAuditOutcome());
    assertEquals(createdAt, status.getCreatedAt());
    assertEquals(resolvedAt, status.getResolvedAt());
    assertEquals(successor, session.getConsultant());
    verify(caseHandoverRequestRepository, never()).save(any());
    verify(sessionRepository, never()).save(any());
  }

  @Test
  void getStatus_keepsHistoricalGrantLocked_WhenSessionHasNoOwner() {
    session.setConsultant(null);
    CaseHandoverRequest historicalGrant = grantedRequest(requester);
    when(caseHandoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(List.of(historicalGrant));

    CaseHandoverStatus status = caseHandoverService.getStatus(123L);

    assertEquals(99L, status.getRequestId());
    assertEquals("GRANTED", status.getStatus());
    assertFalse(status.isCanViewContent());
    assertNull(session.getConsultant());
    verify(caseHandoverRequestRepository, never()).save(any());
    verify(sessionRepository, never()).save(any());
  }

  @Test
  void getStatus_keepsSyntheticGrantForCurrentOwnerWithoutHistoricalRequest() {
    session.setConsultant(requester);

    CaseHandoverStatus status = caseHandoverService.getStatus(123L);

    assertNull(status.getRequestId());
    assertEquals("GRANTED", status.getStatus());
    assertTrue(status.isCanViewContent());
    assertEquals("ACTIVE_OWNER", status.getAuditOutcome());
    verify(caseHandoverRequestRepository, never())
        .findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(any(), any());
    verify(caseHandoverRequestRepository, never()).save(any());
    verify(sessionRepository, never()).save(any());
  }

  @Test
  void requestAccess_returnsExistingHistoricalGrantLocked_WhenRequesterNoLongerOwnsSession() {
    Consultant successor = consultant("successor", "Successor Counsellor");
    session.setConsultant(successor);
    CaseHandoverRequest historicalGrant = grantedRequest(requester);
    when(caseHandoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(List.of(historicalGrant));

    CaseHandoverStatus status = requestAccess(123L, "UNPLANNED_ABSENCE", "Needs cover again.");

    assertEquals(99L, status.getRequestId());
    assertEquals("GRANTED", status.getStatus());
    assertFalse(status.isCanViewContent());
    assertEquals("ACCESS_GRANTED", status.getAuditOutcome());
    assertEquals(successor, session.getConsultant());
    verify(caseHandoverRequestRepository, never()).save(any());
    verify(sessionRepository, never()).save(any());
  }

  private CaseHandoverService transactionalHandovers(PlatformTransactionManager manager) {
    ReflectionTestUtils.setField(caseHandoverService, "transactionManager", manager);
    var factory = new ProxyFactory(caseHandoverService);
    factory.setProxyTargetClass(true);
    var transactions = new TransactionInterceptor();
    transactions.setTransactionManager(manager);
    transactions.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
    factory.addAdvice(transactions);
    return (CaseHandoverService) factory.getProxy();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void searchCandidates_commitsOneReadSnapshotBeforeMembershipAndAgencyLookups(
      boolean ambientTransaction) {
    var dataSource = new DriverManagerDataSource("jdbc:h2:mem:handover_scope");
    var manager = new DataSourceTransactionManager(dataSource);
    var handovers = transactionalHandovers(manager);
    givenTeamRoomMember();
    givenCandidates(session);
    List<Object> snapshots = new ArrayList<>();
    List<String> stages = new ArrayList<>();
    when(userAccountService.retrieveValidatedConsultant())
        .thenAnswer(
            call -> {
              assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
              assertTrue(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
              assertEquals(
                  TransactionDefinition.ISOLATION_REPEATABLE_READ,
                  TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
              snapshots.add(TransactionSynchronizationManager.getResource(dataSource));
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                      stages.add("commit");
                    }
                  });
              return requester;
            });
    when(membersOnlyChatAccess.membersOnlySessionIds(any()))
        .thenAnswer(
            call -> {
              snapshots.add(TransactionSynchronizationManager.getResource(dataSource));
              return Set.of();
            });
    when(sessionRepository.findListDetailsByIds(List.of(123L)))
        .thenAnswer(
            call -> {
              snapshots.add(TransactionSynchronizationManager.getResource(dataSource));
              return List.of(session);
            });
    when(caseHandoverRequestRepository.findLatestCandidateStatusRequests(
            List.of(123L), "requester"))
        .thenAnswer(
            call -> {
              snapshots.add(TransactionSynchronizationManager.getResource(dataSource));
              return List.of();
            });
    when(matrixRoomMembershipLookup.findJoinedRoomsForMatrixUser("@requester:matrix"))
        .thenAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              assertFalse(TransactionSynchronizationManager.hasResource(dataSource));
              stages.add("membership");
              return Optional.of(List.of(TEAM_ROOM));
            });
    when(agencyService.getAgencies(List.of(10L)))
        .thenAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              assertFalse(TransactionSynchronizationManager.hasResource(dataSource));
              stages.add("agency");
              // No mutable entity from the read transaction may still feed the response.
              asker.setUsername("changed");
              return List.of(new AgencyDTO().id(10L).name("North").postcode("12345"));
            });

    var page =
        ambientTransaction
            ? new TransactionTemplate(manager)
                .execute(
                    tx -> {
                      var outer = TransactionSynchronizationManager.getResource(dataSource);
                      var result = handovers.searchCandidates("", 0, 15, false);
                      assertThat(TransactionSynchronizationManager.getResource(dataSource))
                          .isSameAs(outer);
                      return result;
                    })
            : handovers.searchCandidates("", 0, 15, false);

    assertThat(snapshots).hasSize(4).doesNotContainNull().containsOnly(snapshots.getFirst());
    assertThat(stages).containsExactly("commit", "membership", "agency");
    var candidate = page.getSessions().getFirst();
    assertTrue(candidate.getCaseHandoverStatus().getCanViewContent());
    assertEquals("asker", candidate.getUser().getUsername());
    assertEquals("North", candidate.getAgency().getName());
    assertNull(candidate.getAgency().getPostcode());
  }

  @ParameterizedTest
  @CsvSource({
    "false, 29, GRANTED, true",
    "false, 30, EXPIRED, false",
    "false, 31, EXPIRED, false",
    "true, 31, GRANTED, true"
  })
  void searchCandidates_checksExpiryAfterTheDirectoryReturns(
      boolean team, int elapsedSeconds, String status, boolean readable) {
    if (team) givenTeamRoomMember();
    givenCandidates(session);
    var started = clock.instant();
    var current = new java.util.concurrent.atomic.AtomicReference<>(started);
    org.mockito.Mockito.doAnswer(call -> current.get()).when(clock).instant();
    var request =
        org.mockito.Mockito.mock(CaseHandoverRequestRepository.CandidateStatusRequest.class);
    when(request.getSessionId()).thenReturn(123L);
    when(request.getStatus()).thenReturn(CaseHandoverRequest.Status.GRANTED);
    when(request.getAccessType()).thenReturn(CaseHandoverRequest.AccessType.CO_ACCESS);
    when(request.getExpiresAt())
        .thenReturn(LocalDateTime.ofInstant(started, ZoneOffset.UTC).plusSeconds(30));
    when(caseHandoverRequestRepository.findLatestCandidateStatusRequests(
            List.of(123L), "requester"))
        .thenReturn(List.of(request));
    when(agencyService.getAgencies(List.of(10L)))
        .thenAnswer(
            call -> {
              current.set(started.plusSeconds(elapsedSeconds));
              return List.of(new AgencyDTO().id(10L).name("North"));
            });

    var row = caseHandoverService.searchCandidates("", 0, 15, false).getSessions().getFirst();

    assertEquals("North", row.getAgency().getName());
    assertEquals(status, row.getCaseHandoverStatus().getStatus());
    assertEquals(readable, row.getCaseHandoverStatus().getCanViewContent());
    assertEquals(!team, row.getCaseHandoverStatus().getHasRequest());
  }

  @Test
  void searchCandidates_aFailedMembershipCheckAbortsBeforeAgencyLookup() {
    givenTeamRoomMember();
    givenCandidates(session);
    when(matrixRoomMembershipLookup.findJoinedRoomsForMatrixUser("@requester:matrix"))
        .thenThrow(new IllegalStateException("Matrix unavailable"));

    assertThrows(
        IllegalStateException.class, () -> caseHandoverService.searchCandidates("", 0, 15, false));
    verifyNoInteractions(agencyService);
  }

  @Test
  void searchCandidates_noTeamReadOnAbsentOrUnconfirmedMembership() {
    givenTeamRoomMember();
    Session other = candidateSession(124L, 10L, DEFAULT_TOPIC_ID, true);
    other.setMatrixRoomId("!other:example.org");
    givenCandidates(session, other);
    when(matrixRoomMembershipLookup.findJoinedRoomsForMatrixUser("@requester:matrix"))
        .thenReturn(Optional.empty())
        .thenReturn(Optional.of(List.of(TEAM_ROOM)));

    var unavailable = caseHandoverService.searchCandidates("", 0, 15, false);
    var recovered = caseHandoverService.searchCandidates("", 0, 15, false);

    assertThat(unavailable.getSessions())
        .extracting(row -> row.getCaseHandoverStatus().getCanViewContent())
        .containsExactly(false, false);
    assertThat(recovered.getSessions())
        .extracting(row -> row.getCaseHandoverStatus().getCanViewContent())
        .containsExactly(true, false);
    verify(matrixRoomMembershipLookup, times(2)).findJoinedRoomsForMatrixUser("@requester:matrix");
  }

  @Test
  void searchCandidates_deniedConsultantNeverTriggersANetworkCall() {
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(null);
    assertThrows(
        ForbiddenException.class, () -> caseHandoverService.searchCandidates("", 0, 15, false));
    verifyNoInteractions(matrixRoomMembershipLookup, agencyService);
  }

  @Test
  void searchCandidates_returnsMetadataOnlySameAgencyMatches() {
    givenCandidates(session);

    session.getUser().setAvatarId("fox");
    session
        .getConsultant()
        .setAvatarKind(de.caritas.cob.userservice.api.model.ConsultantAvatarKind.ICON);
    session.getConsultant().setAvatarId("magpie");

    var response = caseHandoverService.searchCandidates("asker", 0, 15, false);

    assertEquals(1, response.getTotal());
    assertEquals(1, response.getCount());
    var candidate = response.getSessions().get(0);
    assertEquals(123L, candidate.getSession().getId());
    assertEquals("asker", candidate.getUser().getUsername());
    assertNull(candidate.getUser().getSessionData());
    assertEquals("fox", candidate.getUser().getAvatarId());
    assertEquals("ICON", candidate.getConsultant().getAvatarKind());
    assertEquals("magpie", candidate.getConsultant().getAvatarId());
    assertEquals("previous", candidate.getConsultant().getId());
  }

  @Test
  void searchCandidates_offersAColleaguesTeamCaseForReading_withoutARequest() {
    // FE#2494 *4: search a colleague, press Enter, open one of their cases and read it.
    givenTeamRoomMember();
    givenCandidates(session);

    var status =
        caseHandoverService
            .searchCandidates("asker", 0, 15, false)
            .getSessions()
            .get(0)
            .getCaseHandoverStatus();

    assertEquals("GRANTED", status.getStatus());
    assertTrue(status.getCanViewContent());
    assertFalse(status.getHasRequest());
  }

  @Test
  void searchCandidates_keepsAnOrdinaryCaseLocked() {
    givenCandidates(session);

    var status =
        caseHandoverService
            .searchCandidates("asker", 0, 15, false)
            .getSessions()
            .get(0)
            .getCaseHandoverStatus();

    assertEquals("NOT_REQUESTED", status.getStatus());
    assertFalse(status.getCanViewContent());
  }

  @Test
  void searchCandidates_itemCarriesAgencyIdAndName() {
    givenCandidates(session);
    when(agencyService.getAgencies(List.of(10L)))
        .thenReturn(
            List.of(new AgencyDTO().id(10L).name("Beratungsstelle Nord").postcode("12345")));

    var candidate =
        caseHandoverService.searchCandidates("asker", 0, 15, false).getSessions().get(0);

    assertEquals(10L, candidate.getAgency().getId());
    assertEquals("Beratungsstelle Nord", candidate.getAgency().getName());
    // metadata only: id + name, nothing else from the agency record
    assertNull(candidate.getAgency().getPostcode());
  }

  @Test
  void searchCandidates_keepsAgencyIdWhenAgencyLookupFails() {
    givenCandidates(session);
    when(agencyService.getAgencies(List.of(10L))).thenThrow(new IllegalStateException("down"));

    var response = caseHandoverService.searchCandidates("asker", 0, 15, false);

    assertEquals(1, response.getTotal());
    assertEquals(10L, response.getSessions().get(0).getAgency().getId());
    assertNull(response.getSessions().get(0).getAgency().getName());
  }

  @Test
  void searchCandidates_matchesInternalDisplayNameOnlyQuery() {
    // The candidate list renders the internal name with fallback (#996), so a query matching
    // ONLY the internal name must not filter the session out before rendering; the public
    // display name stays a valid search term as well.
    previous.setDisplayName("Anna B.");
    previous.setInternalDisplayName("Standort Nord Team 7");
    givenCandidates(session);

    var internalNameResponse = caseHandoverService.searchCandidates("standort nord", 0, 15, false);
    var publicNameResponse = caseHandoverService.searchCandidates("anna b", 0, 15, false);

    assertEquals(1, internalNameResponse.getTotal());
    var consultant = internalNameResponse.getSessions().get(0).getConsultant();
    // #1725: displayName is the public profile name, internalName the colleague-facing one
    assertEquals("Anna B.", consultant.getDisplayName());
    assertEquals("Standort Nord Team 7", consultant.getInternalName());
    assertEquals(1, publicNameResponse.getTotal());
  }

  @Test
  void searchCandidates_internalNameFallsBackToFirstAndLastName() {
    previous.setDisplayName("Anna B.");
    previous.setFirstName("Anna");
    previous.setLastName("Berger");
    givenCandidates(session);

    var consultant =
        caseHandoverService
            .searchCandidates("asker", 0, 15, false)
            .getSessions()
            .get(0)
            .getConsultant();

    assertEquals("Anna B.", consultant.getDisplayName());
    assertEquals("Anna Berger", consultant.getInternalName());
  }

  @Test
  void searchCandidates_internalNameIsNullWithoutInternalOrRealName() {
    previous.setFirstName("");
    previous.setLastName(" ");
    givenCandidates(session);

    var consultant =
        caseHandoverService
            .searchCandidates("asker", 0, 15, false)
            .getSessions()
            .get(0)
            .getConsultant();

    assertNull(consultant.getInternalName());
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"   "})
  void searchCandidates_matchesConsultantFullInternalName(String internalDisplayName) {
    previous.setDisplayName("Anna B.");
    previous.setInternalDisplayName(internalDisplayName);
    previous.setFirstName(" Anna ");
    previous.setLastName(" Berger ");
    givenCandidates(session);

    assertEquals(1, caseHandoverService.searchCandidates("berger", 0, 15, false).getTotal());
    assertEquals(
        1, caseHandoverService.searchCandidates("  aNnA bErGeR  ", 0, 15, false).getTotal());
    assertEquals(0, caseHandoverService.searchCandidates("anna meier", 0, 15, false).getTotal());
  }

  @Test
  void searchCandidates_neitherShowsNorFindsTheRealNameOfACounsellorOfAnotherTraeger() {
    // Frank's decision of 21 Dec 2026: across Träger, real name and username stay empty.
    previous.setUsername("anna.berger");
    previous.setDisplayName("Anna B.");
    previous.setInternalDisplayName("Standort Nord");
    previous.setFirstName("Anna");
    previous.setLastName("Berger");
    org.mockito.Mockito.doReturn(false)
        .when(crossTraegerNames)
        .inCallerScope(org.mockito.ArgumentMatchers.<Long>any());
    givenCandidates(session);

    assertEquals(0, caseHandoverService.searchCandidates("berger", 0, 15, false).getTotal());
    assertEquals(0, caseHandoverService.searchCandidates("anna.berger", 0, 15, false).getTotal());
    var response = caseHandoverService.searchCandidates("standort nord", 0, 15, false);
    assertEquals(1, response.getTotal());
    var row = response.getSessions().getFirst().getConsultant();
    assertNull(row.getFirstName());
    assertNull(row.getLastName());
    assertNull(row.getUsername());
    assertEquals("Anna B.", row.getDisplayName());
    assertEquals("Standort Nord", row.getInternalName());
  }

  @Test
  void searchCandidatesSkipsAskerDecodingForAnAlreadyMatchedCase() {
    previous.setFirstName("Anna");
    previous.setLastName("Berger");
    previous.setInternalDisplayName(null);
    asker.setUsername(new UsernameTranscoder().encodeUsername("synthetic"));
    var statuses = List.of(SessionStatus.IN_PROGRESS, SessionStatus.DONE);
    var row = org.mockito.Mockito.spy(givenCandidateScan(List.of(session), statuses).getFirst());
    when(sessionRepository.findHandoverCandidates(
            any(), eq(requester), eq(statuses), any(), eq(true)))
        .thenReturn(List.of(row));

    for (String query : List.of("anna berger", String.valueOf(session.getId()))) {
      var page = caseHandoverService.searchCandidates(query, 1, 15, false);
      assertEquals(1, page.getTotal());
      assertTrue(page.getSessions().isEmpty());
    }
    verify(row, never()).getAskerUsername();
  }

  @Test
  void searchCandidates_matchesDecodedUsernames() {
    UsernameTranscoder usernameTranscoder = new UsernameTranscoder();
    asker.setUsername(usernameTranscoder.encodeUsername("codexasker1782348153159"));
    previous.setUsername(usernameTranscoder.encodeUsername("codexcounselor20260625023940"));
    previous.setDisplayName(usernameTranscoder.encodeUsername("Codex Counselor"));
    givenCandidates(session);

    var askerResponse = caseHandoverService.searchCandidates("codexasker", 0, 15, false);
    var consultantResponse = caseHandoverService.searchCandidates("codexcounselor", 0, 15, false);

    assertEquals(1, askerResponse.getTotal());
    assertEquals(1, consultantResponse.getTotal());
    var candidate = askerResponse.getSessions().get(0);
    assertEquals("codexasker1782348153159", candidate.getUser().getUsername());
    assertEquals("codexcounselor20260625023940", candidate.getConsultant().getUsername());
    assertEquals("Codex Counselor", candidate.getConsultant().getDisplayName());
  }

  @Test
  void requestAccess_persistsReasonExplanationAndAuditOutcome() {
    givenExplanationLevel("COUNSELLOR_IS_ILL", "OPTIONAL");
    ArgumentCaptor<CaseHandoverRequest> captor = ArgumentCaptor.forClass(CaseHandoverRequest.class);

    requestAccess(123L, "COUNSELLOR_IS_ILL", "Illness cover.");

    verify(caseHandoverRequestRepository).save(captor.capture());
    CaseHandoverRequest saved = captor.getValue();
    assertEquals("UNPLANNED_ABSENCE", saved.getReasonCode());
    assertEquals("Unplanned absence", saved.getReasonLabel());
    assertEquals("Illness cover.", saved.getExplanation());
    assertEquals("OPTIONAL", saved.getExplanationLevel());
    assertEquals("ACCESS_GRANTED", saved.getAuditOutcome());
    assertEquals(previous, saved.getPreviousConsultant());
  }

  @Test
  void requestAccess_explanationLevelOff_storesNoTextAndAcceptsBlank() {
    ArgumentCaptor<CaseHandoverRequest> captor = ArgumentCaptor.forClass(CaseHandoverRequest.class);

    requestAccess(123L, "COUNSELLOR_IS_ILL", "typed anyway");

    verify(caseHandoverRequestRepository).save(captor.capture());
    assertEquals("", captor.getValue().getExplanation());
    assertEquals("OFF", captor.getValue().getExplanationLevel());
  }

  @Test
  void requestAccess_explanationLevelOptional_acceptsBlank() {
    givenExplanationLevel("COUNSELLOR_IS_ILL", "OPTIONAL");
    ArgumentCaptor<CaseHandoverRequest> captor = ArgumentCaptor.forClass(CaseHandoverRequest.class);

    requestAccess(123L, "COUNSELLOR_IS_ILL", "  ");

    verify(caseHandoverRequestRepository).save(captor.capture());
    assertEquals("", captor.getValue().getExplanation());
    assertEquals("OPTIONAL", captor.getValue().getExplanationLevel());
  }

  @Test
  void requestAccess_explanationLevelRequired_refusesBlankBeforeSaving() {
    givenExplanationLevel("COUNSELLOR_IS_ILL", "REQUIRED");

    assertThrows(BadRequestException.class, () -> requestAccess(123L, "COUNSELLOR_IS_ILL", "   "));

    verify(caseHandoverRequestRepository, never()).save(any(CaseHandoverRequest.class));
  }

  @Test
  void requestAccess_explanationLevelRequired_storesTrimmedText() {
    givenExplanationLevel("COUNSELLOR_IS_ILL", "REQUIRED");
    ArgumentCaptor<CaseHandoverRequest> captor = ArgumentCaptor.forClass(CaseHandoverRequest.class);

    requestAccess(123L, "COUNSELLOR_IS_ILL", "  Cover for sick leave. ");

    verify(caseHandoverRequestRepository).save(captor.capture());
    assertEquals("Cover for sick leave.", captor.getValue().getExplanation());
    assertEquals("REQUIRED", captor.getValue().getExplanationLevel());
  }

  @Test
  void validateBatchExplanationUsesConsultantTenantWithoutLookingUpASession() {
    givenExplanationLevel("COUNSELLOR_IS_ILL", "REQUIRED");

    assertThrows(
        BadRequestException.class,
        () -> caseHandoverService.validateBatchExplanation("COUNSELLOR_IS_ILL", "   "));

    verifyNoInteractions(sessionRepository);
    verify(caseHandoverPolicyCacheService).getCurrent(7L);
  }

  @Test
  void listReasons_exposesExplanationLevel_defaultOff() {
    givenExplanationLevel("COUNSELLOR_ON_HOLIDAY", "REQUIRED");

    var reasons = caseHandoverService.listReasonPolicies(7L);

    assertEquals(
        "REQUIRED",
        reasons.stream()
            .filter(reason -> "PLANNED_ABSENCE".equals(reason.getCode()))
            .findFirst()
            .orElseThrow()
            .getExplanationLevel());
    assertEquals(
        "OFF",
        reasons.stream()
            .filter(reason -> "UNPLANNED_ABSENCE".equals(reason.getCode()))
            .findFirst()
            .orElseThrow()
            .getExplanationLevel());
  }

  /** FE#2040: sets one reason's explanation level in the tenant policies every lookup returns. */
  private void givenExplanationLevel(String tenantCode, String level) {
    var policies = defaultTenantPolicies();
    policies
        .getReasons()
        .get(tenantCode)
        .explanationLevel(
            new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                    .ExplanationLevelPermissionPolicy()
                .value(
                    de.caritas.cob.userservice.tenantadminservice.generated.web.model
                        .CaseHandoverExplanationLevel.fromValue(level))
                .mode(
                    de.caritas.cob.userservice.tenantadminservice.generated.web.model
                        .PermissionPolicyMode.SUGGESTED));
    lenient().when(caseHandoverPolicyCacheService.getEffective(any())).thenReturn(policies);
  }

  @Test
  void resolveClientConsent_grantsCoAccessWithoutReplacingOwner_WhenClientApprovesAdvice() {
    CaseHandoverRequest request = pendingConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus status = caseHandoverService.resolveClientConsent(123L, 88L, true);

    assertEquals("GRANTED", status.getStatus());
    assertTrue(status.isCanViewContent());
    assertEquals(previous, session.getConsultant());
    assertEquals(CaseHandoverRequest.Status.GRANTED, request.getStatus());
    assertEquals("ACCESS_GRANTED", request.getAuditOutcome());
    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
    verify(sessionRepository, never()).save(session);
  }

  @Test
  void resolveClientConsent_revalidatesLiveRecipientBeforeFinalGrant() {
    CaseHandoverRequest request = pendingConsentRequest();
    requester.setAbsent(true);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(consultantService.getConsultant("requester")).thenReturn(Optional.of(requester));

    assertThrows(
        ForbiddenException.class, () -> caseHandoverService.resolveClientConsent(123L, 88L, true));

    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void resolveClientConsent_rejectsRecipientWhoseLiveTenantChanged() {
    CaseHandoverRequest request = pendingConsentRequest();
    requester.setTenantId(8L);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(consultantService.getConsultant("requester")).thenReturn(Optional.of(requester));

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class,
        () -> caseHandoverService.resolveClientConsent(123L, 88L, true));

    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void resolveClientConsent_rejectsRecipientWhoseLiveAgencyChanged() {
    CaseHandoverRequest request = pendingConsentRequest();
    requester.getConsultantAgencies().iterator().next().setAgencyId(99L);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(consultantService.getConsultant("requester")).thenReturn(Optional.of(requester));

    assertThrows(
        ForbiddenException.class, () -> caseHandoverService.resolveClientConsent(123L, 88L, true));

    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void resolveClientConsent_rejectsRecipientWhoseLiveTopicChanged() {
    CaseHandoverRequest request = pendingConsentRequest();
    givenRequesterTopics(99L);
    session.setMainTopicId(5L);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(consultantService.getConsultant("requester")).thenReturn(Optional.of(requester));

    assertThrows(
        ForbiddenException.class, () -> caseHandoverService.resolveClientConsent(123L, 88L, true));

    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void resolveClientConsent_legacyPendingAdvicePreservesCurrentCoAccess() {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setReasonCode("COUNSELLOR_ASKED_FOR_ADVICE");
    request.setReasonLabel("Advice");
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus status = caseHandoverService.resolveClientConsent(123L, 88L, true);

    assertEquals("GRANTED", status.getStatus());
    assertEquals("CO_ACCESS", status.getAccessType());
    assertEquals(CaseHandoverRequest.Status.GRANTED, request.getStatus());
    assertEquals(previous, session.getConsultant());
    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
  }

  @Test
  void resolveClientConsent_namesTheOwnerChangeWhenTheOwnershipRevisionMoved() {
    CaseHandoverRequest request = pendingConsentRequest();
    session.setOwnershipRevision(request.getExpectedOwnershipRevision() + 1);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    var conflict =
        assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class,
            () -> caseHandoverService.resolveClientConsent(123L, 88L, true));

    assertEquals(
        java.util.Optional.of(
            de.caritas.cob.userservice.api.exception.httpresponses.customheader
                .HttpStatusExceptionReason.CASE_OWNER_CHANGED),
        conflict.getReason());
  }

  @Test
  void resolveClientConsent_namesTheOwnerChangeWhenThePushingOwnerIsNoLongerOwner() {
    Consultant recipient = eligibleConsultant("recipient", "Recipient");
    CaseHandoverRequest request = pushRequest(recipient, UUID.randomUUID());
    request.setStatus(CaseHandoverRequest.Status.PENDING_CLIENT_CONSENT);
    session.setConsultant(previous);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(501L, 123L))
        .thenReturn(Optional.of(request));

    var conflict =
        assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class,
            () -> caseHandoverService.resolveClientConsent(123L, 501L, true));

    assertEquals(
        java.util.Optional.of(
            de.caritas.cob.userservice.api.exception.httpresponses.customheader
                .HttpStatusExceptionReason.CASE_OWNER_CHANGED),
        conflict.getReason());
  }

  @Test
  void resolveClientConsent_legacyPendingPullWithoutOwnershipPeriodRemainsDecidable() {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setExpectedOwnershipRevision(null);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus status = caseHandoverService.resolveClientConsent(123L, 88L, true);
    assertEquals("GRANTED", status.getStatus());
    assertEquals("CO_ACCESS", status.getAccessType());

    verify(sessionOwnershipService, never()).updateOwner(any(), any(), any(), any());
  }

  @Test
  void resolveClientConsent_keepsExistingGrantViewable_WhenRequesterStillOwnsSession() {
    session.setConsultant(requester);
    CaseHandoverRequest request = grantedRequest(requester);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(99L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(99L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus status = caseHandoverService.resolveClientConsent(123L, 99L, true);

    assertEquals(99L, status.getRequestId());
    assertEquals("GRANTED", status.getStatus());
    assertTrue(status.isCanViewContent());
    assertNull(status.getReasonCode());
    assertNull(status.getReasonLabel());
    assertNull(status.getPolicyAuthority());
    assertEquals(requester, session.getConsultant());
    verify(caseHandoverRequestRepository, never()).save(any());
    verify(sessionRepository, never()).save(any());
  }

  @Test
  void resolveClientConsent_keepsOldGrantButLocksContent_WhenRequesterNoLongerOwnsSession() {
    Consultant successor = consultant("successor", "Successor Counsellor");
    session.setConsultant(successor);
    CaseHandoverRequest request = grantedRequest(requester);
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(99L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(99L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus status = caseHandoverService.resolveClientConsent(123L, 99L, false);

    assertEquals(99L, status.getRequestId());
    assertEquals("GRANTED", status.getStatus());
    assertFalse(status.isCanViewContent());
    assertEquals("ACCESS_GRANTED", status.getAuditOutcome());
    assertNull(status.getReasonCode());
    assertNull(status.getReasonLabel());
    assertNull(status.getPolicyAuthority());
    assertEquals(successor, session.getConsultant());
    verify(caseHandoverRequestRepository, never()).save(any());
    verify(sessionRepository, never()).save(any());
  }

  /**
   * A client-approved handover transfers ownership just as a granted requestAccess does, so the new
   * owner's standing supervisor has to attach on this path too. Without this test a regression on
   * the resolveClientConsent branch passes the whole suite.
   */
  @Test
  void resolveClientConsent_attachesTheNewOwnersStandingSupervisor_WhenClientApproves() {
    CaseHandoverRequest request = pendingTakeoverConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    caseHandoverService.resolveClientConsent(123L, 88L, true);

    verify(sessionSupervisorFacade).queueFormerOwnerRemoval(session, previous, requester);
    verify(sessionSupervisorFacade).attachStandingSupervisorIfAssigned(123L, requester);
  }

  /**
   * The production path is transactional, so it takes the deferred branch, not the
   * no-synchronization fallback the test above exercises. Assert the real one: nothing before the
   * commit, then the REQUIRES_NEW entry point and never the plain method.
   */
  @Test
  void resolveClientConsent_defersTheSupervisorAttachToANewTransaction_WhenClientApproves() {
    CaseHandoverRequest request = pendingTakeoverConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    TransactionSynchronizationManager.initSynchronization();
    try {
      caseHandoverService.resolveClientConsent(123L, 88L, true);

      verify(sessionSupervisorFacade, never())
          .attachStandingSupervisorInNewTransaction(any(), any());

      TransactionSynchronizationManager.getSynchronizations()
          .forEach(synchronization -> synchronization.afterCommit());

      verify(sessionSupervisorFacade).attachStandingSupervisorInNewTransaction(123L, requester);
      verify(sessionSupervisorFacade, never()).attachStandingSupervisorIfAssigned(any(), any());
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  /**
   * The facade swallows its own failures, but the REQUIRES_NEW commit happens after that catch
   * returns, so a rollback-only transaction throws out of the proxy. The handover has already
   * committed by then; letting it escape would 500 a successful takeover.
   */
  @Test
  void requestAccess_swallowsASupervisorAttachFailureRaisedByTheNewTransactionsCommit() {
    doThrow(new UnexpectedRollbackException("transaction rolled back"))
        .when(sessionSupervisorFacade)
        .attachStandingSupervisorInNewTransaction(any(), any());
    TransactionSynchronizationManager.initSynchronization();
    try {
      caseHandoverService.requestAccess(123L, "COUNSELLOR_LEFT", "Colleague is unavailable.");

      TransactionSynchronizationManager.getSynchronizations()
          .forEach(synchronization -> synchronization.afterCommit());
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    verify(sessionSupervisorFacade).attachStandingSupervisorInNewTransaction(123L, requester);
  }

  @Test
  void resolveClientConsent_doesNotAttachAStandingSupervisor_WhenClientDeclines() {
    CaseHandoverRequest request = pendingConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    caseHandoverService.resolveClientConsent(123L, 88L, false);

    verify(sessionSupervisorFacade, never()).attachStandingSupervisorIfAssigned(any(), any());
  }

  @Test
  void resolveClientConsent_keepsTheDurationCapturedWhenTheRequestWasCreated() {
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(tenantPolicies("Rat ben\u00f6tigt", 15));
    CaseHandoverRequest request = pendingConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    caseHandoverService.resolveClientConsent(123L, 88L, true);

    assertEquals(180, request.getMaxAccessDurationMinutes());
    assertEquals(
        LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).plusMinutes(180),
        request.getExpiresAt());
  }

  @Test
  void resolveClientConsent_canApproveACapturedRequestAfterTheReasonWasDisabled() {
    var disabledPolicies = tenantPolicies("Rat benötigt", 15);
    disabledPolicies.getReasons().get("COUNSELLOR_ASKED_FOR_ADVICE").getEnabled().setValue(false);
    when(caseHandoverPolicyCacheService.getEffective(7L)).thenReturn(disabledPolicies);
    CaseHandoverRequest request = pendingConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus status = caseHandoverService.resolveClientConsent(123L, 88L, true);

    assertEquals("GRANTED", status.getStatus());
    assertEquals(180, request.getMaxAccessDurationMinutes());
  }

  @Test
  void formatDuration_usesTheUkrainianGenitivePluralForFiveHours() {
    String duration =
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            caseHandoverService, "formatDuration", 300, "uk");

    assertEquals("5 годин", duration);
  }

  @ParameterizedTest
  @CsvSource({
    "de,3 Stunden",
    "en,3 hours",
    "fr,3 heures",
    "ru,3 часа",
    "tr,3 saat",
    "uk,3 години",
    "ti,3 ሰዓታት"
  })
  void formatDuration_localizesEveryAdminTemplateLanguage(String language, String expected) {
    String duration =
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            caseHandoverService, "formatDuration", 180, language);

    assertEquals(expected, duration);
  }

  @Test
  void resolveClientConsent_describesTemporaryCoAccessAndKeepsExistingOwner() {
    CaseHandoverRequest request = pendingConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    ArgumentCaptor<String> description = ArgumentCaptor.forClass(String.class);

    caseHandoverService.resolveClientConsent(123L, 88L, true);

    verify(matrixSessionSystemMessageService)
        .postCaseHandoverGrantedMessage(
            org.mockito.ArgumentMatchers.eq(session),
            org.mockito.ArgumentMatchers.eq("Requesting Counsellor"),
            description.capture(),
            org.mockito.ArgumentMatchers.any(
                MatrixSessionSystemMessageService.GrantedAccessMetadata.class));
    assertTrue(description.getValue().contains("zeitlich begrenzten Einblick"));
    assertTrue(description.getValue().contains("3 Stunden"));
    assertTrue(description.getValue().contains("bleibt für dich zuständig"));
    assertFalse(description.getValue().contains("Fall übernommen"));
  }

  @Test
  void resolveClientConsent_keepsContentLocked_WhenClientDeclines() {
    CaseHandoverRequest request = pendingConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus status = caseHandoverService.resolveClientConsent(123L, 88L, false);

    assertEquals("CLIENT_CONSENT_DECLINED", status.getStatus());
    assertFalse(status.isCanViewContent());
    assertNull(status.getReasonCode());
    assertNull(status.getReasonLabel());
    assertNull(status.getPolicyAuthority());
    assertEquals(previous, session.getConsultant());
    assertEquals(CaseHandoverRequest.Status.CLIENT_CONSENT_DECLINED, request.getStatus());
    assertEquals("CLIENT_CONSENT_DECLINED", request.getAuditOutcome());
    verify(sessionRepository, never()).save(session);
  }

  @Test
  void resolveClientConsent_deniesAndDoesNotOverwrite_WhenCaseWasAlreadyTakenOver() {
    Consultant other = consultant("other", "Other Counsellor");
    session.setConsultant(other);
    CaseHandoverRequest request = pendingConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));

    CaseHandoverStatus status = caseHandoverService.resolveClientConsent(123L, 88L, true);

    assertEquals("DENIED", status.getStatus());
    assertFalse(status.isCanViewContent());
    assertEquals("ALREADY_ANSWERED", status.getAuditOutcome());
    assertNull(status.getReasonCode());
    assertNull(status.getReasonLabel());
    assertNull(status.getPolicyAuthority());
    assertEquals(other, session.getConsultant());
    assertEquals(CaseHandoverRequest.Status.DENIED, request.getStatus());
    assertEquals("ALREADY_ANSWERED", request.getAuditOutcome());
    verify(sessionRepository, never()).save(session);
  }

  // --- #202: scope handover candidate search to the requester's departments (agency x topic) ---

  private void givenRequesterTopics(Long... topicIds) {
    Set<ConsultantTopic> topics = new HashSet<>();
    for (Long topicId : topicIds) {
      ConsultantTopic topic = new ConsultantTopic();
      topic.setConsultant(requester);
      topic.setTopicId(topicId);
      topics.add(topic);
    }
    requester.setConsultantTopics(topics);
  }

  private Session candidateSession(long id, long agencyId, Long mainTopicId, boolean teamSession) {
    Session candidate = new Session();
    candidate.setId(id);
    candidate.setAgencyId(agencyId);
    candidate.setConsultant(previous);
    candidate.setUser(asker);
    candidate.setStatus(SessionStatus.IN_PROGRESS);
    candidate.setRegistrationType(Session.RegistrationType.REGISTERED);
    candidate.setTenantId(7L);
    candidate.setPostcode("12345");
    candidate.setLanguageCode(LanguageCode.de);
    candidate.setMainTopicId(mainTopicId);
    candidate.setTeamSession(teamSession);
    candidate.setCreateDate(LocalDateTime.now());
    candidate.setUpdateDate(LocalDateTime.now());
    return candidate;
  }

  private void givenCandidates(Session... candidates) {
    givenCandidateScan(List.of(candidates), List.of(SessionStatus.IN_PROGRESS, SessionStatus.DONE));
  }

  private List<HandoverCandidate> givenCandidateScan(
      List<Session> sessions, List<SessionStatus> statuses) {
    List<HandoverCandidate> candidates =
        sessions.stream()
            .map(
                candidate -> {
                  User user = candidate.getUser();
                  Consultant consultant = candidate.getConsultant();
                  return new HandoverCandidate(
                      candidate.getId(),
                      candidate.getAgencyId(),
                      candidate.getMainTopicId(),
                      candidate.getPostcode(),
                      candidate.getMatrixRoomId(),
                      candidate.getConversationType(),
                      candidate.isTeamSession(),
                      user == null ? null : user.getUsername(),
                      consultant == null ? null : consultant.getUsername(),
                      consultant == null ? null : consultant.getDisplayName(),
                      consultant == null ? null : consultant.getInternalDisplayName(),
                      consultant == null ? null : consultant.getFirstName(),
                      consultant == null ? null : consultant.getLastName(),
                      consultant == null ? null : consultant.getTenantId());
                })
            .toList();
    when(sessionRepository.findHandoverCandidates(
            any(), eq(requester), eq(statuses), any(), anyBoolean()))
        .thenReturn(candidates);
    lenient()
        .when(sessionRepository.findListDetailsByIds(anyCollection()))
        .thenAnswer(
            invocation -> {
              Collection<Long> ids = invocation.getArgument(0);
              return sessions.reversed().stream()
                  .filter(candidate -> ids.contains(candidate.getId()))
                  .toList();
            });
    return candidates;
  }

  @Test
  void searchCandidates_includesTeamSessions() {
    // The silent-membership handover model is team-session based, so the old TeamSessionFalse
    // restriction hid exactly the cases the feature exists for (#202).
    givenRequesterTopics(5L);
    givenCandidates(candidateSession(201L, 10L, 5L, true));

    var response = caseHandoverService.searchCandidates("asker", 0, 15, false);

    assertEquals(1, response.getTotal());
    assertEquals(201L, response.getSessions().get(0).getSession().getId());
  }

  @Test
  void searchCandidates_neverListsTheCaseOfAMembersOnlyChat() {
    givenRequesterTopics(5L);
    var membersOnlyCase = candidateSession(202L, 10L, 5L, false);
    givenCandidates(candidateSession(201L, 10L, 5L, true), membersOnlyCase);
    when(membersOnlyChatAccess.membersOnlySessionIds(any())).thenReturn(Set.of(202L));

    var response = caseHandoverService.searchCandidates("asker", 0, 15, false);

    assertEquals(1, response.getTotal());
    assertEquals(201L, response.getSessions().get(0).getSession().getId());
  }

  @Test
  void searchCandidates_returnsSessionsOfTheRequesterDepartment() {
    givenRequesterTopics(5L);
    givenCandidates(candidateSession(202L, 10L, 5L, false));

    var response = caseHandoverService.searchCandidates("asker", 0, 15, false);

    assertEquals(1, response.getTotal());
    assertEquals(202L, response.getSessions().get(0).getSession().getId());
  }

  @Test
  void searchCandidates_excludesSameAgencySessionsOfAnotherDepartment() {
    // Same agency, different topic: a different department, so out of scope even though the
    // repository query returns it.
    givenRequesterTopics(5L);
    givenCandidates(candidateSession(203L, 10L, 99L, false));

    var response = caseHandoverService.searchCandidates("asker", 0, 15, false);

    assertEquals(0, response.getTotal());
    assertTrue(response.getSessions().isEmpty());
  }

  @Test
  void searchCandidates_excludesSessionsWithoutTopicWhenRequesterHasDepartments() {
    givenRequesterTopics(5L);
    givenCandidates(candidateSession(204L, 10L, null, false));

    var response = caseHandoverService.searchCandidates("asker", 0, 15, false);

    assertEquals(0, response.getTotal());
  }

  @Test
  void searchCandidates_unionsAcrossAllRequesterDepartments() {
    givenRequesterTopics(5L, 6L);
    givenCandidates(
        candidateSession(205L, 10L, 5L, false),
        candidateSession(206L, 10L, 6L, true),
        candidateSession(207L, 10L, 99L, false));

    var response = caseHandoverService.searchCandidates("asker", 0, 15, false);

    assertEquals(2, response.getTotal());
    assertEquals(
        List.of(205L, 206L),
        response.getSessions().stream().map(dto -> dto.getSession().getId()).toList());
  }

  @Test
  void searchCandidates_matchesOnAnySessionTopicNotOnlyTheMainTopic() {
    // A session carrying several topics belongs to a department per topic, so it stays reachable
    // from any of them.
    givenRequesterTopics(6L);
    Session multiTopic = candidateSession(208L, 10L, 5L, false);
    givenCandidates(multiTopic);
    when(sessionRepository.findSessionIdsWithAnyAdditionalTopic(List.of(208L), Set.of(6L)))
        .thenReturn(Set.of(208L));

    var response = caseHandoverService.searchCandidates("asker", 0, 15, false);

    assertEquals(1, response.getTotal());
    assertEquals(208L, response.getSessions().get(0).getSession().getId());
  }

  @Test
  void searchCandidatesBatchesSecondaryTopicsByCentreAndKeepsRepositoryOrder() {
    givenTwoRequesterCentres();
    requester.setConsultantTopics(Set.of(requesterTopic(10L, 5L), requesterTopic(20L, 6L)));
    var firstBatch = new ArrayList<Long>();
    var rows = new ArrayList<Session>();
    for (long id = 1; id <= 500; id++) {
      rows.add(candidateSession(id, 10L, 99L, true));
      firstBatch.add(id);
    }
    rows.add(candidateSession(501L, 20L, 99L, true));
    rows.add(candidateSession(502L, 10L, null, false));
    rows.add(candidateSession(503L, 10L, 99L, false));
    rows.add(candidateSession(504L, 20L, 6L, false));
    var candidates =
        givenCandidateScan(rows, List.of(SessionStatus.IN_PROGRESS, SessionStatus.DONE));
    when(membersOnlyChatAccess.membersOnlySessionIds(candidates)).thenReturn(Set.of(503L));
    when(sessionRepository.findSessionIdsWithAnyAdditionalTopic(firstBatch, Set.of(5L)))
        .thenReturn(Set.of(450L, 3L));
    when(sessionRepository.findSessionIdsWithAnyAdditionalTopic(List.of(502L), Set.of(5L)))
        .thenReturn(Set.of(502L));
    when(sessionRepository.findSessionIdsWithAnyAdditionalTopic(List.of(501L), Set.of(6L)))
        .thenReturn(Set.of(501L));

    var response = caseHandoverService.searchCandidates("asker", 1, 3, false);

    assertEquals(5, response.getTotal());
    assertEquals(
        List.of(450L, 501L, 502L),
        response.getSessions().stream().map(dto -> dto.getSession().getId()).toList());
    verify(sessionRepository, times(3)).findSessionIdsWithAnyAdditionalTopic(any(), any());
    verify(caseHandoverRequestRepository)
        .findLatestCandidateStatusRequests(List.of(450L, 501L, 502L), requester.getId());
    verify(caseHandoverRequestRepository, never())
        .findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(any(), any());
  }

  @Test
  void searchCandidates_returnsNothingWhenRequesterHasNoTopics() {
    requester.setConsultantTopics(new HashSet<>());
    var response = caseHandoverService.searchCandidates("asker", 11, 15, false);

    assertEquals(0, response.getTotal());
    assertEquals(11, response.getOffset());
    assertTrue(response.getSessions().isEmpty());
    verifyNoInteractions(
        sessionRepository, membersOnlyChatAccess, agencyService, matrixRoomMembershipLookup);
  }

  @Test
  void searchCandidatesSkipsCentresWithoutAnyAssignedTopic() {
    givenTwoRequesterCentres();
    requester.setConsultantTopics(Set.of(requesterTopic(20L, 6L)));
    givenCandidates(candidateSession(211L, 20L, 6L, false));

    var response = caseHandoverService.searchCandidates("", 0, 15, false);

    assertEquals(1, response.getTotal());
    verify(sessionRepository)
        .findHandoverCandidates(
            List.of(20L),
            requester,
            List.of(SessionStatus.IN_PROGRESS, SessionStatus.DONE),
            Set.of(6L),
            false);
  }

  @Test
  void searchCandidates_excludesOtherAgencyEvenWhenRepositoryReturnsIt() {
    givenRequesterTopics(5L);
    givenCandidates(candidateSession(212L, 99L, 5L, true));

    var response = caseHandoverService.searchCandidates("asker", 0, 15, false);

    assertEquals(0, response.getTotal());
  }

  @Test
  void searchCandidates_unionsDepartmentsAcrossAgencies() {
    ConsultantAgency firstAgency = requester.getConsultantAgencies().iterator().next();
    firstAgency.setId(1L);
    ConsultantAgency secondAgency = new ConsultantAgency();
    secondAgency.setId(2L);
    secondAgency.setAgencyId(20L);
    secondAgency.setConsultant(requester);
    requester.setConsultantAgencies(Set.of(firstAgency, secondAgency));
    givenRequesterTopics(5L, 6L);
    givenCandidates(
        candidateSession(213L, 10L, 5L, false),
        candidateSession(214L, 20L, 6L, true),
        candidateSession(215L, 20L, 99L, false));

    var response = caseHandoverService.searchCandidates("asker", 0, 15, false);

    assertEquals(2, response.getTotal());
    assertEquals(
        List.of(213L, 214L),
        response.getSessions().stream().map(dto -> dto.getSession().getId()).toList());
  }

  @ParameterizedTest
  @CsvSource({"20, 5, false", "1000, 20, false", "20, 5, true"})
  void searchCandidatePagesReuseStaffScope(int candidates, int pageSize, boolean archived) {
    givenTwoRequesterCentres();
    var agencyAssignments = List.copyOf(requester.getConsultantAgencies());
    requester.setConsultantAgencies(Set.of());
    requester.setConsultantTopics(Set.of(requesterTopic(10L, 5L), requesterTopic(20L, 6L)));
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull(requester.getId()))
        .thenReturn(agencyAssignments);

    List<Session> repositoryRows = new ArrayList<>();
    List<Long> expected = new ArrayList<>();
    Set<Long> membersOnly = new HashSet<>();
    for (int row = 0; row < candidates; row++) {
      long id = candidates - row;
      switch (row % 5) {
        case 0 -> {
          repositoryRows.add(candidateSession(id, 10L, 5L, true));
          expected.add(id);
        }
        case 1 -> {
          repositoryRows.add(candidateSession(id, 20L, 6L, false));
          expected.add(id);
        }
        case 2 -> repositoryRows.add(candidateSession(id, 30L, 5L, true));
        case 3 -> repositoryRows.add(candidateSession(id, 20L, 5L, false));
        default -> {
          repositoryRows.add(candidateSession(id, 10L, 5L, false));
          membersOnly.add(id);
        }
      }
    }

    var statuses =
        archived
            ? List.of(SessionStatus.IN_ARCHIVE)
            : List.of(SessionStatus.IN_PROGRESS, SessionStatus.DONE);
    if (archived) {
      repositoryRows.forEach(candidate -> candidate.setStatus(SessionStatus.IN_ARCHIVE));
    }
    var candidateRows = givenCandidateScan(repositoryRows, statuses);
    when(membersOnlyChatAccess.membersOnlySessionIds(candidateRows)).thenReturn(membersOnly);

    String query = archived ? "  AsKeR  " : "asker";
    List<Long> observed = new ArrayList<>();
    int pages = 0;
    for (int offset = 0; offset < expected.size(); offset += pageSize) {
      var response = caseHandoverService.searchCandidates(query, offset, pageSize, archived);
      var expectedPage = expected.subList(offset, Math.min(offset + pageSize, expected.size()));
      assertEquals(offset, response.getOffset());
      assertEquals(expectedPage.size(), response.getCount());
      assertEquals(expected.size(), response.getTotal());
      var ids = response.getSessions().stream().map(dto -> dto.getSession().getId()).toList();
      assertEquals(expectedPage, ids);
      observed.addAll(ids);
      pages++;
    }
    assertEquals(expected, observed);

    var empty = caseHandoverService.searchCandidates(query, expected.size(), pageSize, archived);
    assertEquals(expected.size(), empty.getTotal());
    assertEquals(0, empty.getCount());
    assertTrue(empty.getSessions().isEmpty());
    int requests = pages + 1;
    verify(sessionRepository, times(requests))
        .findHandoverCandidates(
            argThat(ids -> ids.size() == 2 && ids.containsAll(List.of(10L, 20L))),
            eq(requester),
            eq(statuses),
            eq(Set.of(5L, 6L)),
            eq(true));
    verify(membersOnlyChatAccess, times(requests)).membersOnlySessionIds(candidateRows);
    verify(sessionRepository, times(pages))
        .findListDetailsByIds(argThat(ids -> ids.size() <= pageSize && expected.containsAll(ids)));
    verify(agencyService, times(pages)).getAgencies(any());
    verify(consultantAgencyRepository, times(requests))
        .findByConsultantIdAndDeleteDateIsNull(requester.getId());
  }

  @Test
  void searchCandidatesKeepsTotalBeyondTheLastPage() {
    givenRequesterTopics(5L);
    givenCandidates(candidateSession(301L, 10L, 5L, true));

    var response = caseHandoverService.searchCandidates(null, Integer.MAX_VALUE, 200, false);

    assertEquals(Integer.MAX_VALUE, response.getOffset());
    assertEquals(1, response.getTotal());
    assertEquals(0, response.getCount());
    assertTrue(response.getSessions().isEmpty());
    verify(agencyService, never()).getAgencies(any());
    verify(sessionRepository, never()).findListDetailsByIds(any());
    verifyNoInteractions(caseHandoverRequestRepository);
    verify(sessionRepository)
        .findHandoverCandidates(
            List.of(10L),
            requester,
            List.of(SessionStatus.IN_PROGRESS, SessionStatus.DONE),
            Set.of(5L),
            false);
  }

  @Test
  void searchCandidates_usesTheTopicsOfTheSessionsCentreOnly() {
    // #1264: topic 5 is stored for centre 10 only, so centre 20's topic-5 case is another
    // department; a legacy row without a centre (topic 6) still counts for every centre.
    givenTwoRequesterCentres();
    requester.setConsultantTopics(
        Set.of(requesterTopic(10L, 5L), requesterTopic(null, 6L), requesterTopic(20L, 7L)));
    givenCandidates(
        candidateSession(221L, 10L, 5L, false),
        candidateSession(222L, 20L, 5L, false),
        candidateSession(223L, 20L, 6L, false),
        candidateSession(224L, 20L, 7L, false),
        candidateSession(225L, 10L, 7L, false));

    var response = caseHandoverService.searchCandidates("asker", 0, 15, false);

    assertEquals(
        List.of(221L, 223L, 224L),
        response.getSessions().stream().map(dto -> dto.getSession().getId()).toList());
  }

  private void givenTwoRequesterCentres() {
    ConsultantAgency firstAgency = requester.getConsultantAgencies().iterator().next();
    firstAgency.setId(1L);
    ConsultantAgency secondAgency = new ConsultantAgency();
    secondAgency.setId(2L);
    secondAgency.setAgencyId(20L);
    secondAgency.setConsultant(requester);
    requester.setConsultantAgencies(Set.of(firstAgency, secondAgency));
  }

  private ConsultantTopic requesterTopic(Long agencyId, long topicId) {
    ConsultantTopic topic = new ConsultantTopic();
    topic.setConsultant(requester);
    topic.setAgencyId(agencyId);
    topic.setTopicId(topicId);
    return topic;
  }

  @Test
  void requestAccess_forbidsASessionOutsideTheRequesterDepartment() {
    givenRequesterTopics(5L);
    session.setMainTopicId(99L);

    assertThrows(
        ForbiddenException.class, () -> requestAccess(123L, "COUNSELLOR_IS_ILL", "Cover."));
  }

  @Test
  void getStatus_forbidsASessionOutsideTheRequesterDepartment() {
    givenRequesterTopics(5L);
    session.setMainTopicId(99L);

    assertThrows(ForbiddenException.class, () -> caseHandoverService.getStatus(123L));
  }

  private UUID prepareDeliverableHandoverMail() throws Exception {
    UUID requesterId = assignValidRequesterId();
    when(consultantService.getConsultant(requesterId.toString()))
        .thenReturn(Optional.of(requester));
    session.setMatrixRoomId("!handover-room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix"))
        .thenReturn("requester-token");
    when(matrixSynapseService.joinRoom("!handover-room:matrix", "requester-token"))
        .thenReturn(true);
    return requesterId;
  }

  private UUID assignValidRequesterId() {
    UUID requesterId = UUID.randomUUID();
    requester.setId(requesterId.toString());
    when(caseHandoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, requesterId.toString()))
        .thenReturn(List.of());
    return requesterId;
  }

  private void assignPersistedRequestId(Long requestId) {
    when(caseHandoverRequestRepository.save(any(CaseHandoverRequest.class)))
        .thenAnswer(
            invocation -> {
              CaseHandoverRequest saved = invocation.getArgument(0);
              saved.setId(requestId);
              return saved;
            });
  }

  private CaseHandoverStatus requestAccess(Long sessionId, String reasonCode, String explanation) {
    return caseHandoverService.requestAccess(
        sessionId, reasonCode, explanation, session.getOwnershipRevision(), UUID.randomUUID());
  }

  private CaseHandoverStatus requestAccess(
      Long sessionId,
      String reasonCode,
      String explanation,
      Long expectedOwnershipRevision,
      UUID operationId) {
    return caseHandoverService.requestAccess(
        sessionId, reasonCode, explanation, expectedOwnershipRevision, operationId);
  }

  // --- FE#1262: the picker may only offer colleagues the offer itself would accept ---

  private void givenAgencyRoster(Consultant... consultants) {
    when(consultantAgencyRepository.findActiveHandoverRoster(eq(10L), any()))
        .thenReturn(List.of(consultants));
  }

  private static Map<String, String> usernamesByConsultantId(
      List<CaseHandoverRecipient> recipients) {
    return recipients.stream()
        .collect(
            Collectors.toMap(
                CaseHandoverRecipient::getConsultantId, CaseHandoverRecipient::getUsername));
  }

  private void givenOwnerAsksForRecipients() {
    session.setConsultant(requester);
    session.setMainTopicId(5L);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void listEligibleRecipients_releasesTheReadBeforeTheDirectoryLookup(boolean ambient) {
    var dataSource = new DriverManagerDataSource("jdbc:h2:mem:handover_recipients");
    var manager = new DataSourceTransactionManager(dataSource);
    var handovers = transactionalHandovers(manager);
    givenOwnerAsksForRecipients();
    var recipient = eligibleConsultant("colleague", "Test colleague");
    givenAgencyRoster(recipient);
    List<String> stages = new ArrayList<>();
    when(userAccountService.retrieveValidatedConsultant())
        .thenAnswer(
            call -> {
              assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
              assertTrue(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                      stages.add("commit");
                    }
                  });
              return requester;
            });
    when(agencyService.getAgencies(List.of(10L)))
        .thenAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              assertFalse(TransactionSynchronizationManager.hasResource(dataSource));
              stages.add("directory");
              recipient.setDisplayName("edited after commit");
              return List.of(new AgencyDTO().id(10L).name("Test agency"));
            });

    var result =
        ambient
            ? new TransactionTemplate(manager).execute(tx -> handovers.listEligibleRecipients(123L))
            : handovers.listEligibleRecipients(123L);

    assertThat(stages).containsExactly("commit", "directory");
    assertThat(result).hasSize(1);
    assertEquals("Test colleague", result.getFirst().getDisplayName());
    assertEquals("Test agency", result.getFirst().getAgencyName());
  }

  @Test
  void listEligibleRecipients_requestsOnlyColleaguesMatchingTheSessionTopicAndExcludesTheOwner() {
    givenOwnerAsksForRecipients();
    givenAgencyRoster(requester, eligibleConsultant("same-topic", "Jonas Lehmann"));

    List<CaseHandoverRecipient> recipients = caseHandoverService.listEligibleRecipients(123L);

    assertEquals(1, recipients.size());
    verify(consultantAgencyRepository).findActiveHandoverRoster(10L, Set.of(5L));
    assertEquals("same-topic", recipients.get(0).getConsultantId());
    assertEquals("Jonas Lehmann", recipients.get(0).getDisplayName());
  }

  @Test
  void listEligibleRecipients_namesColleaguesWithoutDisplayNameByFullNameThenUsername() {
    givenOwnerAsksForRecipients();
    Consultant fullNameOnly = eligibleConsultant("full-name-only", null);
    fullNameOnly.setFirstName("Patty");
    fullNameOnly.setLastName("Bouvier");
    Consultant usernameOnly = eligibleConsultant("username-only", null);
    usernameOnly.setFirstName("");
    usernameOnly.setLastName("");
    usernameOnly.setUsername("colleague.without.name");
    givenAgencyRoster(requester, fullNameOnly, usernameOnly);

    List<CaseHandoverRecipient> recipients = caseHandoverService.listEligibleRecipients(123L);

    assertEquals("Patty Bouvier", recipients.get(0).getDisplayName());
    assertEquals("colleague.without.name", recipients.get(1).getDisplayName());
  }

  @Test
  void listEligibleRecipients_carriesUsernameAndAgencySoSameNamedColleaguesDiffer() {
    givenOwnerAsksForRecipients();
    Consultant hugo = eligibleConsultant("hugo-1", "Hugo Simpson");
    hugo.setUsername("hugo.simpson");
    Consultant otherHugo = eligibleConsultant("hugo-2", "Hugo Simpson");
    otherHugo.setUsername("hugo.simpson.trail");
    givenAgencyRoster(requester, hugo, otherHugo);
    when(agencyService.getAgencies(List.of(10L)))
        .thenReturn(List.of(new AgencyDTO().id(10L).name("Beratungsstelle Nord")));

    List<CaseHandoverRecipient> recipients = caseHandoverService.listEligibleRecipients(123L);

    assertEquals(
        Map.of("hugo-1", "hugo.simpson", "hugo-2", "hugo.simpson.trail"),
        usernamesByConsultantId(recipients));
    assertEquals("Beratungsstelle Nord", recipients.get(0).getAgencyName());
    assertEquals("Beratungsstelle Nord", recipients.get(1).getAgencyName());
    verify(agencyService, times(1)).getAgencies(List.of(10L));
  }

  @Test
  void listEligibleRecipients_decodesAnEncodedUsernameAndPassesAPlainOneThrough() {
    givenOwnerAsksForRecipients();
    Consultant encoded = eligibleConsultant("encoded", "Hugo Simpson");
    encoded.setUsername(new UsernameTranscoder().encodeUsername("hugo.simpson.trail"));
    Consultant plain = eligibleConsultant("plain", "Hugo Simpson");
    plain.setUsername("hugo.simpson");
    givenAgencyRoster(requester, encoded, plain);

    List<CaseHandoverRecipient> recipients = caseHandoverService.listEligibleRecipients(123L);

    assertEquals(
        Map.of("encoded", "hugo.simpson.trail", "plain", "hugo.simpson"),
        usernamesByConsultantId(recipients));
  }

  @Test
  void listEligibleRecipients_sendsNoUsernameForABlankOne() {
    // Consultant.username is @NonNull, so blank is the only way a username can be missing.
    givenOwnerAsksForRecipients();
    Consultant empty = eligibleConsultant("empty", "Empty Username");
    empty.setUsername("");
    Consultant whitespace = eligibleConsultant("whitespace", "Whitespace Username");
    whitespace.setUsername("   ");
    givenAgencyRoster(requester, empty, whitespace);

    List<CaseHandoverRecipient> recipients = caseHandoverService.listEligibleRecipients(123L);

    assertEquals(2, recipients.size());
    recipients.forEach(recipient -> assertNull(recipient.getUsername()));
  }

  @Test
  void listEligibleRecipients_stillListsColleaguesWhenTheAgencyLookupFails() {
    givenOwnerAsksForRecipients();
    Consultant colleague = eligibleConsultant("same-topic", "Jonas Lehmann");
    colleague.setUsername("jonas.lehmann");
    givenAgencyRoster(requester, colleague);
    when(agencyService.getAgencies(List.of(10L))).thenThrow(new IllegalStateException("down"));

    List<CaseHandoverRecipient> recipients = caseHandoverService.listEligibleRecipients(123L);

    assertEquals(1, recipients.size());
    assertEquals("jonas.lehmann", recipients.get(0).getUsername());
    assertNull(recipients.get(0).getAgencyName());
  }

  @Test
  void listEligibleRecipients_skipsTheAgencyLookupWhenNobodyIsEligible() {
    givenOwnerAsksForRecipients();
    givenAgencyRoster(requester);

    assertTrue(caseHandoverService.listEligibleRecipients(123L).isEmpty());
    verify(agencyService, never()).getAgencies(any());
  }

  @Test
  void listEligibleRecipients_matchesASecondarySessionTopicNotOnlyTheMainOne() {
    givenOwnerAsksForRecipients();
    SessionTopic secondary = new SessionTopic();
    secondary.setTopicId(9L);
    session.setSessionTopics(List.of(secondary));
    givenAgencyRoster(requester, eligibleConsultant("secondary", "Ayse Demir"));

    List<CaseHandoverRecipient> recipients = caseHandoverService.listEligibleRecipients(123L);

    assertEquals(1, recipients.size());
    verify(consultantAgencyRepository).findActiveHandoverRoster(10L, Set.of(5L, 9L));
    assertEquals("secondary", recipients.get(0).getConsultantId());
  }

  @Test
  void listEligibleRecipients_leavesOutAbsentColleaguesAndForeignTenants() {
    givenOwnerAsksForRecipients();
    Consultant absent = eligibleConsultant("absent", "Absent Colleague");
    absent.setAbsent(true);
    Consultant foreign = eligibleConsultant("foreign", "Foreign Tenant");
    foreign.setTenantId(8L);
    givenAgencyRoster(requester, absent, foreign);

    assertTrue(caseHandoverService.listEligibleRecipients(123L).isEmpty());
  }

  @Test
  void listEligibleRecipients_listsAPreviousOwnerSoTheCaseCanBeHandedBack() {
    givenOwnerAsksForRecipients();
    Consultant returning = eligibleConsultant("returning", "Returning Colleague");
    givenAgencyRoster(requester, returning);
    givenAnEarlierTakeoverFrom(returning);

    List<CaseHandoverRecipient> recipients = caseHandoverService.listEligibleRecipients(123L);

    assertEquals(1, recipients.size());
    assertEquals("returning", recipients.get(0).getConsultantId());
  }

  @Test
  void listEligibleRecipients_rejectsEveryoneButTheActiveOwner() {
    session.setConsultant(previous);

    assertThrows(ForbiddenException.class, () -> caseHandoverService.listEligibleRecipients(123L));
  }

  // ADR-002 §2 / #1200: the in-chat handover message is a persisted m.text event in the advice
  // seeker's OWN room. Its name field stays (the client renders it) — its value must never be the
  // counsellor's real name. The old getFullName() fallback fired exactly when the public display
  // name was blank, i.e. for the population pseudonymity protects.

  @ParameterizedTest
  @ValueSource(strings = {"", "   "})
  void requestAccess_neverPutsTheRealNameIntoTheClientVisibleHandoverMessage(String blank) {
    requester.setDisplayName(blank);
    requester.setFirstName("Angela");
    requester.setLastName("Musterfrau");
    requester.setUsername("beraterin1");

    caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Illness cover.");

    ArgumentCaptor<String> advisorName = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<String> description = ArgumentCaptor.forClass(String.class);
    verify(matrixSessionSystemMessageService)
        .postCaseHandoverGrantedMessage(
            eq(session),
            advisorName.capture(),
            description.capture(),
            org.mockito.ArgumentMatchers.any(
                MatrixSessionSystemMessageService.GrantedAccessMetadata.class));

    // FE#2934 (product owner, 11 Dec): no login in the seeker's text either, although the Matrix
    // ID carries it; the card has no name and the text says "Eine andere Beratungsperson".
    assertNull(advisorName.getValue());
    assertThat(description.getValue())
        .startsWith("Eine andere Beratungsperson")
        .doesNotContain("beraterin1")
        .doesNotContain("Angela")
        .doesNotContain("Musterfrau");
  }

  @Test
  void requestAccess_stillUsesThePublicDisplayNameWhenOneIsSet() {
    requester.setDisplayName("Frau M.");
    requester.setFirstName("Angela");
    requester.setLastName("Musterfrau");

    caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Illness cover.");

    verify(matrixSessionSystemMessageService)
        .postCaseHandoverGrantedMessage(
            eq(session),
            eq("Frau M."),
            anyString(),
            org.mockito.ArgumentMatchers.any(
                MatrixSessionSystemMessageService.GrantedAccessMetadata.class));
  }

  private Consultant consultant(String id, String displayName) {
    Consultant consultant = new Consultant();
    consultant.setId(id);
    consultant.setTenantId(7L);
    consultant.setUsername(id);
    consultant.setFirstName(id);
    consultant.setLastName("User");
    consultant.setEmail(id + "@example.org");
    consultant.setDisplayName(displayName);
    // Topics are always on: a department is agency x topic, so fixture counsellors share the
    // default case topic unless a test narrows it.
    ConsultantTopic defaultTopic = new ConsultantTopic();
    defaultTopic.setConsultant(consultant);
    defaultTopic.setTopicId(DEFAULT_TOPIC_ID);
    consultant.setConsultantTopics(new HashSet<>(Set.of(defaultTopic)));
    return consultant;
  }

  private Consultant eligibleConsultant(String id, String displayName) {
    Consultant consultant = consultant(id, displayName);
    ConsultantAgency agency = new ConsultantAgency();
    agency.setAgencyId(10L);
    agency.setConsultant(consultant);
    consultant.setConsultantAgencies(Set.of(agency));
    return consultant;
  }

  private CaseHandoverRequest pushRequest(Consultant recipient, UUID operationId) {
    return CaseHandoverRequest.builder()
        .id(501L)
        .session(session)
        .requesterConsultant(recipient)
        .initiatorConsultant(requester)
        .previousConsultant(requester)
        .direction(CaseHandoverRequest.Direction.PUSH)
        .expectedOwnershipRevision(0L)
        .operationId(operationId)
        .reasonCode("UNPLANNED_ABSENCE")
        .reasonLabel("Other emergency")
        .explanation("")
        .status(CaseHandoverRequest.Status.PENDING_RECIPIENT_ACCEPTANCE)
        .clientConsentRequired(false)
        .policyAuthority("platform-admin-default-case-handover-policy")
        .auditOutcome("PENDING_RECIPIENT_ACCEPTANCE")
        .tenantId(7L)
        .build();
  }

  private CaseHandoverRequest pendingConsentRequest() {
    return CaseHandoverRequest.builder()
        .id(88L)
        .session(session)
        .requesterConsultant(requester)
        .initiatorConsultant(requester)
        .previousConsultant(previous)
        .direction(CaseHandoverRequest.Direction.PULL)
        .expectedOwnershipRevision(0L)
        .operationId(UUID.fromString("c4ce791f-54b5-4180-8c31-b4f13b20ec03"))
        .reasonCode("COUNSELLOR_ASKED_FOR_ADVICE")
        .reasonLabel("Advice needed")
        .explanation("Need a second opinion.")
        .status(CaseHandoverRequest.Status.PENDING_CLIENT_CONSENT)
        .accessType(CaseHandoverRequest.AccessType.CO_ACCESS)
        .maxAccessDurationMinutes(180)
        .clientConsentRequired(true)
        .policyAuthority("platform-admin-default-case-handover-policy")
        .auditOutcome("PENDING_CLIENT_CONSENT")
        .tenantId(7L)
        .build();
  }

  private CaseHandoverRequest pendingTakeoverConsentRequest() {
    CaseHandoverRequest request = pendingConsentRequest();
    request.setReasonCode("COUNSELLOR_IS_ILL");
    request.setReasonLabel("Unplanned absence");
    request.setAccessType(CaseHandoverRequest.AccessType.TAKEOVER);
    request.setMaxAccessDurationMinutes(null);
    return request;
  }

  private CaseHandoverRequest grantedRequest(Consultant consultant) {
    return CaseHandoverRequest.builder()
        .id(99L)
        .session(session)
        .requesterConsultant(consultant)
        .initiatorConsultant(consultant)
        .previousConsultant(previous)
        .direction(CaseHandoverRequest.Direction.PULL)
        .expectedOwnershipRevision(0L)
        .operationId(UUID.fromString("b975d19f-43b8-44eb-b845-3992e57ab06e"))
        .reasonCode("COUNSELLOR_IS_ILL")
        .reasonLabel("Unplanned absence")
        .explanation("Already handled.")
        .status(CaseHandoverRequest.Status.GRANTED)
        .clientConsentRequired(false)
        .policyAuthority("platform-admin-default-case-handover-policy")
        .auditOutcome("ACCESS_GRANTED")
        .tenantId(7L)
        .build();
  }

  // #200: co-access is read-only. Session rooms use events_default 0, so for the lifetime of the
  // grant the requester's power level drops to -1 and Synapse refuses their messages.

  private void givenAdviceIsGrantedWithoutWaitingForTheClient() {
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(
            tenantPolicies(
                "Rat benötigt",
                180,
                de.caritas.cob.userservice.tenantadminservice.generated.web.model
                    .CaseHandoverConsentValue.OPT_OUT,
                Set.of()));
  }

  private void givenARoomTheRequesterCanJoin() {
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(matrixSynapseService.loginAsUserAccessToken("@requester:matrix"))
        .thenReturn("requester-token");
    when(matrixSynapseService.getRoomMembers("!room:matrix"))
        .thenReturn(Optional.of(List.of("@previous:matrix")));
    when(matrixSynapseService.joinRoom("!room:matrix", "requester-token")).thenReturn(true);
  }

  @Test
  void requestAccess_makesAdviceCoAccessReadOnlyInTheMatrixRoom() {
    givenAdviceIsGrantedWithoutWaitingForTheClient();
    givenARoomTheRequesterCanJoin();
    when(matrixSynapseService.makeUserReadOnly(
            "!room:matrix",
            "@requester:matrix",
            -1,
            "@previous:matrix",
            "previous-token",
            "requester-token"))
        .thenReturn(Optional.of(0));

    caseHandoverService.requestAccess(123L, "COUNSELLOR_ASKED_FOR_ADVICE", "Zweitmeinung");

    verify(matrixSynapseService)
        .makeUserReadOnly(
            "!room:matrix",
            "@requester:matrix",
            -1,
            "@previous:matrix",
            "previous-token",
            "requester-token");
  }

  @Test
  void requestAccess_refusesAdviceCoAccessThatCannotBeMadeReadOnly() {
    givenAdviceIsGrantedWithoutWaitingForTheClient();
    givenARoomTheRequesterCanJoin();

    assertThrows(
        InternalServerErrorException.class,
        () ->
            caseHandoverService.requestAccess(123L, "COUNSELLOR_ASKED_FOR_ADVICE", "Zweitmeinung"));

    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void requestAccess_givesTheTakeoverRecipientTheOwnersPowerLevel() {
    givenARoomTheRequesterCanJoin();
    when(matrixSynapseService.setUserPowerLevel(
            "!room:matrix", "@requester:matrix", 100, "previous-token"))
        .thenReturn(true);

    caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Colleague is unavailable.");

    verify(matrixSynapseService)
        .setUserPowerLevel("!room:matrix", "@requester:matrix", 100, "previous-token");
    verify(matrixSynapseService, never())
        .setUserPowerLevel(anyString(), anyString(), eq(-1), anyString());
  }

  /**
   * ORISO-Frontend#2934: the "took over" card is posted as the new owner. A colleague who sits
   * below posting level until the after-commit raise is refused by Matrix (403), so the card must
   * follow the raise, not precede it.
   */
  @Test
  void requestAccess_postsTheTakeoverCardOnlyAfterTheOwnerPowerLevelWasRaised() {
    givenARoomTheRequesterCanJoin();
    when(matrixSynapseService.setUserPowerLevel(
            "!room:matrix", "@requester:matrix", 100, "previous-token"))
        .thenReturn(true);

    TransactionSynchronizationManager.initSynchronization();
    try {
      caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Colleague is unavailable.");

      verify(matrixSessionSystemMessageService, never())
          .postCaseHandoverGrantedMessage(any(), any(), any(), any());
      TransactionSynchronizationManager.getSynchronizations()
          .forEach(TransactionSynchronization::afterCommit);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    var order = inOrder(matrixSynapseService, matrixSessionSystemMessageService);
    order
        .verify(matrixSynapseService)
        .setUserPowerLevel("!room:matrix", "@requester:matrix", 100, "previous-token");
    order
        .verify(matrixSessionSystemMessageService)
        .postCaseHandoverGrantedMessage(eq(session), anyString(), anyString(), any());
  }

  /** An absence cover must never fail over Matrix room rights: at level 0 the owner can post. */
  @Test
  void requestAccess_completesTheTakeoverWhenTheOwnersPowerLevelCannotBeSet() {
    givenARoomTheRequesterCanJoin();

    var status =
        caseHandoverService.requestAccess(123L, "COUNSELLOR_IS_ILL", "Colleague is unavailable.");

    assertEquals("GRANTED", status.getStatus());
    assertEquals(requester, session.getConsultant());
  }

  @Test
  void resolveClientConsent_givesTheApprovedTakeoverRecipientTheOwnersPowerLevel() {
    CaseHandoverRequest request = pendingTakeoverConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    givenARoomTheRequesterCanJoin();
    when(matrixSynapseService.setUserPowerLevel(
            "!room:matrix", "@requester:matrix", 100, "previous-token"))
        .thenReturn(true);

    caseHandoverService.resolveClientConsent(123L, 88L, true);

    verify(matrixSynapseService)
        .setUserPowerLevel("!room:matrix", "@requester:matrix", 100, "previous-token");
  }

  @Test
  void resolveClientConsent_makesApprovedAdviceCoAccessReadOnly() {
    CaseHandoverRequest request = pendingConsentRequest();
    when(caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    when(caseHandoverRequestRepository.findByIdAndSessionId(88L, 123L))
        .thenReturn(Optional.of(request));
    givenARoomTheRequesterCanJoin();
    when(matrixSynapseService.makeUserReadOnly(
            "!room:matrix",
            "@requester:matrix",
            -1,
            "@previous:matrix",
            "previous-token",
            "requester-token"))
        .thenReturn(Optional.of(0));

    caseHandoverService.resolveClientConsent(123L, 88L, true);

    verify(matrixSynapseService)
        .makeUserReadOnly(
            "!room:matrix",
            "@requester:matrix",
            -1,
            "@previous:matrix",
            "previous-token",
            "requester-token");
  }

  private CaseHandoverRequest expiredAdviceGrantOfAStandingMember() {
    CaseHandoverRequest request = grantedAdviceRequest();
    request.setMatrixMembershipAdded(false);
    request.setExpiresAt(LocalDateTime.of(2026, 8, 16, 10, 0));
    session.setMatrixRoomId("!room:matrix");
    requester.setMatrixUserId("@requester:matrix");
    previous.setMatrixUserId("@previous:matrix");
    when(matrixSynapseService.loginAsUserAccessToken("@previous:matrix"))
        .thenReturn("previous-token");
    when(caseHandoverRequestRepository.findByStatusAndAccessTypeAndExpiresAtLessThanEqual(
            CaseHandoverRequest.Status.GRANTED,
            CaseHandoverRequest.AccessType.CO_ACCESS,
            LocalDateTime.of(2026, 8, 16, 10, 0)))
        .thenReturn(List.of(request));
    when(caseHandoverRequestRepository.findByIdForUpdate(request.getId()))
        .thenReturn(Optional.of(request));
    return request;
  }

  @Test
  void expireCoAccess_givesAStandingMemberTheirPowerLevelBack() {
    CaseHandoverRequest request = expiredAdviceGrantOfAStandingMember();
    when(matrixSynapseService.setUserPowerLevel(
            "!room:matrix", "@requester:matrix", 0, "previous-token"))
        .thenReturn(true);

    assertEquals(1, caseHandoverService.expireCoAccess());

    assertEquals(CaseHandoverRequest.Status.EXPIRED, request.getStatus());
    verify(matrixSynapseService)
        .setUserPowerLevel("!room:matrix", "@requester:matrix", 0, "previous-token");
    verifyNoMatrixRemoval();
  }

  /**
   * FE#2710 (ADR-019): in a marked 1:1 case the standing member was a silent reader before the
   * co-access. Ending the co-access must not hand them member level, which would let them write to
   * the advice seeker until the repair job comes by.
   */
  @Test
  void expireCoAccess_keepsAStandingSilentMemberOfAReadOnlyCaseAtReaderLevel() {
    CaseHandoverRequest request = expiredAdviceGrantOfAStandingMember();
    when(teamSessionReadOnlyService.keepsReaderLevel(session, requester)).thenReturn(true);
    when(matrixSynapseService.setUserPowerLevel(
            "!room:matrix", "@requester:matrix", -1, "previous-token"))
        .thenReturn(true);

    assertEquals(1, caseHandoverService.expireCoAccess());

    assertEquals(CaseHandoverRequest.Status.EXPIRED, request.getStatus());
    verify(matrixSynapseService)
        .setUserPowerLevel("!room:matrix", "@requester:matrix", -1, "previous-token");
    verify(matrixSynapseService, never())
        .setUserPowerLevel("!room:matrix", "@requester:matrix", 0, "previous-token");
    verifyNoMatrixRemoval();
  }

  @Test
  void expireCoAccess_keepsTheGrantForTheNextSweepWhenThePowerLevelCannotBeRestored() {
    CaseHandoverRequest request = expiredAdviceGrantOfAStandingMember();
    when(matrixSynapseService.setUserPowerLevel(
            "!room:matrix", "@requester:matrix", 0, "previous-token"))
        .thenReturn(false);

    assertEquals(0, caseHandoverService.expireCoAccess());

    assertEquals(CaseHandoverRequest.Status.GRANTED, request.getStatus());
  }

  // #200: the co-access colleague extends their own read-only access (option A, no new consent).

  @ParameterizedTest
  @ValueSource(strings = {"GRANTED", "GRANTED_PENDING_CLIENT_OPTOUT"})
  void extendCoAccess_addsTheGrantedDurationToTheOldEndAndRecordsTheExtensionSeparately(
      String grantedStatus) {
    CaseHandoverRequest grant =
        activeAdviceGrant(CaseHandoverRequest.Status.valueOf(grantedStatus));

    CaseHandoverStatus status = caseHandoverService.extendCoAccess(123L);

    // the old end (10:30) + the 180 minutes granted, so an early click wastes nothing
    assertEquals(LocalDateTime.of(2026, 8, 16, 13, 30), status.getExpiresAt());
    // the grant's own outcome and time stay; the extension has its own column, so it survives
    // the expiry sweep overwriting the outcome
    assertEquals("ACCESS_GRANTED", grant.getAuditOutcome());
    assertEquals(LocalDateTime.of(2026, 8, 16, 7, 0), grant.getResolvedAt());
    assertEquals(LocalDateTime.of(2026, 8, 16, 10, 0), grant.getExtendedAt());
    // an advice seeker who has not answered an opt-out yet can still decline
    assertEquals(grantedStatus, status.getStatus());
    assertTrue(status.isCanViewContent());
    // one extension per grant
    assertFalse(status.isCanExtend());
    verify(caseHandoverRequestRepository).save(grant);
  }

  @Test
  void extendCoAccess_refusesASecondExtensionOfTheSameGrant() {
    CaseHandoverRequest grant = activeAdviceGrant(CaseHandoverRequest.Status.GRANTED);
    grant.setExtendedAt(LocalDateTime.of(2026, 8, 16, 9, 30));

    assertThrows(ConflictException.class, () -> caseHandoverService.extendCoAccess(123L));

    assertEquals(LocalDateTime.of(2026, 8, 16, 10, 30), grant.getExpiresAt());
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  /**
   * The one-extension rule must not depend on the audit outcome, which a consent answer changes.
   */
  @Test
  void extendCoAccess_staysRefusedAfterTheAdviceSeekerConfirmsTheOptOut() {
    CaseHandoverRequest grant = activeAdviceGrant(CaseHandoverRequest.Status.GRANTED);
    grant.setExtendedAt(LocalDateTime.of(2026, 8, 16, 9, 30));
    grant.setAuditOutcome("CLIENT_OPTOUT_CONFIRMED");

    assertThrows(ConflictException.class, () -> caseHandoverService.extendCoAccess(123L));

    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void extendCoAccess_allowsOneExtensionAgainOnANewGrantAfterExpiry() {
    CaseHandoverRequest expired = grantedAdviceRequest();
    expired.setStatus(CaseHandoverRequest.Status.EXPIRED);
    expired.setAuditOutcome("ACCESS_EXPIRED");
    expired.setExpiresAt(LocalDateTime.of(2026, 8, 16, 9, 0));
    when(caseHandoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(List.of(expired));
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(
            tenantPolicies(
                "Rat benötigt",
                180,
                de.caritas.cob.userservice.tenantadminservice.generated.web.model
                    .CaseHandoverConsentValue.OPT_OUT,
                Set.of()));
    caseHandoverService.requestAccess(123L, "COUNSELLOR_ASKED_FOR_ADVICE", "Noch eine Frage");
    ArgumentCaptor<CaseHandoverRequest> saved = ArgumentCaptor.forClass(CaseHandoverRequest.class);
    verify(caseHandoverRequestRepository).save(saved.capture());
    when(caseHandoverRequestRepository.findBySessionIdAndStatusAndAccessType(
            123L,
            CaseHandoverRequest.Status.GRANTED_PENDING_CLIENT_OPTOUT,
            CaseHandoverRequest.AccessType.CO_ACCESS))
        .thenReturn(List.of(saved.getValue()));

    when(caseHandoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(List.of(saved.getValue()));
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(
            saved.getValue().getId(), 123L))
        .thenReturn(Optional.of(saved.getValue()));

    // granted at 10:00 for 180 minutes, extended at once: never beyond two durations
    assertEquals(
        LocalDateTime.of(2026, 8, 16, 16, 0),
        caseHandoverService.extendCoAccess(123L).getExpiresAt());
    assertThrows(ConflictException.class, () -> caseHandoverService.extendCoAccess(123L));
    assertEquals(LocalDateTime.of(2026, 8, 16, 16, 0), saved.getValue().getExpiresAt());
  }

  @Test
  void extendCoAccess_doesNotAskTheAdviceSeekerAgainNorTouchTheRoomOrTheOwner() {
    activeAdviceGrant(CaseHandoverRequest.Status.GRANTED);
    session.setMatrixRoomId("!room:matrix");

    caseHandoverService.extendCoAccess(123L);

    verifyNoInteractions(
        eventNotificationService, matrixSynapseService, matrixSessionSystemMessageService);
    assertEquals(previous, session.getConsultant());
  }

  @Test
  void extendCoAccess_refusesOnceTheAccessHasExpired() {
    CaseHandoverRequest grant = activeAdviceGrant(CaseHandoverRequest.Status.GRANTED);
    grant.setExpiresAt(LocalDateTime.of(2026, 8, 16, 10, 0));

    assertThrows(ConflictException.class, () -> caseHandoverService.extendCoAccess(123L));

    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void extendCoAccess_refusesACounsellorWhoDoesNotHoldTheCoAccess() {
    CaseHandoverRequest grant = activeAdviceGrant(CaseHandoverRequest.Status.GRANTED);
    grant.setRequesterConsultant(consultant("other", "Other Counsellor"));

    assertThrows(ConflictException.class, () -> caseHandoverService.extendCoAccess(123L));

    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void getStatus_offersExtensionWhileTheCoAccessIsActive() {
    CaseHandoverRequest grant = grantedAdviceRequest();
    grant.setExpiresAt(LocalDateTime.of(2026, 8, 16, 10, 30));
    when(caseHandoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(List.of(grant));

    assertTrue(caseHandoverService.getStatus(123L).isCanExtend());
  }

  @Test
  void getStatus_offersNoExtensionOnceTheCoAccessHasExpired() {
    CaseHandoverRequest grant = grantedAdviceRequest();
    grant.setExpiresAt(LocalDateTime.of(2026, 8, 16, 10, 0));
    when(caseHandoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(List.of(grant));

    assertFalse(caseHandoverService.getStatus(123L).isCanExtend());
  }

  @Test
  void getStatus_offersNoExtensionForATakeover() {
    CaseHandoverRequest takeover = grantedAdviceRequest();
    takeover.setReasonCode("COUNSELLOR_IS_ILL");
    takeover.setAccessType(CaseHandoverRequest.AccessType.TAKEOVER);
    takeover.setMaxAccessDurationMinutes(null);
    when(caseHandoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(List.of(takeover));

    assertFalse(caseHandoverService.getStatus(123L).isCanExtend());
  }

  /** The current requester's advice co-access, ending at 10:30 — half an hour after "now". */
  private CaseHandoverRequest activeAdviceGrant(CaseHandoverRequest.Status status) {
    CaseHandoverRequest grant = grantedAdviceRequest();
    grant.setStatus(status);
    grant.setExpiresAt(LocalDateTime.of(2026, 8, 16, 10, 30));
    when(caseHandoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(List.of(grant));
    when(caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(grant.getId(), 123L))
        .thenReturn(Optional.of(grant));
    when(caseHandoverRequestRepository.findBySessionIdAndStatusAndAccessType(
            123L, status, CaseHandoverRequest.AccessType.CO_ACCESS))
        .thenReturn(List.of(grant));
    return grant;
  }

  /** The requester covered for {@code previous}, who is now the one calling. */
  private CaseHandoverRequest givenGrantedTakeover(String reasonCode) {
    session.setConsultant(requester);
    // The original counsellor still works in the case's agency, so reclaim's eligibility gate
    // passes.
    ConsultantAgency previousAgency = new ConsultantAgency();
    previousAgency.setAgencyId(10L);
    previousAgency.setConsultant(previous);
    previous.setConsultantAgencies(Set.of(previousAgency));
    CaseHandoverRequest takeover = grantedRequest(requester);
    takeover.setReasonCode(reasonCode);
    takeover.setAccessType(CaseHandoverRequest.AccessType.TAKEOVER);
    takeover.setCreatedAt(LocalDateTime.of(2026, 8, 16, 9, 0));
    when(caseHandoverRequestRepository.findBySessionIdAndStatusOrderByCreatedAtDesc(
            123L, CaseHandoverRequest.Status.GRANTED))
        .thenReturn(List.of(takeover));
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(previous);
    return takeover;
  }

  private CaseHandoverRequest givenGrantedTakeoverInMatrixRoom() {
    CaseHandoverRequest takeover = givenGrantedTakeover("COUNSELLOR_IS_ILL");
    session.setMatrixRoomId("!case:matrix.test");
    requester.setMatrixUserId("@requester:matrix.test");
    previous.setMatrixUserId("@previous:matrix.test");
    return takeover;
  }

  private CaseHandoverRequest grantedAdviceRequest() {
    return CaseHandoverRequest.builder()
        .id(100L)
        .session(session)
        .requesterConsultant(requester)
        .previousConsultant(previous)
        .reasonCode("COUNSELLOR_ASKED_FOR_ADVICE")
        .reasonLabel("Advice needed")
        .explanation("Second opinion")
        .status(CaseHandoverRequest.Status.GRANTED)
        .accessType(CaseHandoverRequest.AccessType.CO_ACCESS)
        .maxAccessDurationMinutes(180)
        .clientConsentRequired(true)
        .policyAuthority("platform-admin-default-case-handover-policy")
        .auditOutcome("ACCESS_GRANTED")
        .createdAt(LocalDateTime.of(2026, 8, 16, 7, 0))
        .resolvedAt(LocalDateTime.of(2026, 8, 16, 7, 0))
        .matrixMembershipAdded(true)
        .tenantId(7L)
        .build();
  }

  private de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverPolicies
      defaultTenantPolicies() {
    return new de.caritas.cob.userservice.tenantadminservice.generated.web.model
            .CaseHandoverPolicies()
        .reasons(
            Map.of(
                "COUNSELLOR_ASKED_FOR_ADVICE",
                tenantPolicy(
                    "COUNSELLOR_ASKED_FOR_ADVICE",
                    "Advice needed",
                    de.caritas.cob.userservice.tenantadminservice.generated.web.model
                        .CaseHandoverConsentValue.OPT_IN,
                    true,
                    true,
                    180),
                "COUNSELLOR_ON_HOLIDAY",
                tenantPolicy(
                    "COUNSELLOR_ON_HOLIDAY",
                    "Planned absence",
                    de.caritas.cob.userservice.tenantadminservice.generated.web.model
                        .CaseHandoverConsentValue.NONE,
                    true,
                    true,
                    null),
                "OTHER_EMERGENCY",
                tenantPolicy(
                    "OTHER_EMERGENCY",
                    "Other emergency",
                    de.caritas.cob.userservice.tenantadminservice.generated.web.model
                        .CaseHandoverConsentValue.NONE,
                    false,
                    false,
                    null),
                "COUNSELLOR_IS_ILL",
                tenantPolicy(
                    "COUNSELLOR_IS_ILL",
                    "Unplanned absence",
                    de.caritas.cob.userservice.tenantadminservice.generated.web.model
                        .CaseHandoverConsentValue.NONE,
                    true,
                    true,
                    null),
                "COUNSELLOR_LEFT",
                tenantPolicy(
                    "COUNSELLOR_LEFT",
                    "Counsellor does not work here anymore",
                    de.caritas.cob.userservice.tenantadminservice.generated.web.model
                        .CaseHandoverConsentValue.NONE,
                    true,
                    true,
                    null)));
  }

  private de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverReasonPolicy
      tenantPolicy(
          String code,
          String label,
          de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverConsentValue
              consentValue,
          boolean enabled,
          boolean accessAllowed,
          Integer durationMinutes) {
    var mode =
        de.caritas.cob.userservice.tenantadminservice.generated.web.model.PermissionPolicyMode
            .ENFORCED;
    var enabledPolicy =
        new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                .BooleanPermissionPolicy(null)
            .value(enabled)
            .mode(mode);
    var accessPolicy =
        new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                .BooleanPermissionPolicy(null)
            .value(accessAllowed)
            .mode(mode);
    var policy =
        new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                .CaseHandoverReasonPolicy()
            .code(
                de.caritas.cob.userservice.tenantadminservice.generated.web.model
                    .CaseHandoverReasonPolicy.CodeEnum.fromValue(code))
            .labels(
                new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                        .MultilingualTextPermissionPolicy(null)
                    .value(Map.of("de", label, "en", label))
                    .mode(mode))
            .enabled(enabledPolicy)
            .accessAllowed(accessPolicy)
            .clientConsent(
                new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                        .ConsentPermissionPolicy(null)
                    .value(consentValue)
                    .mode(mode))
            .clientConsentRequired(
                new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                        .BooleanPermissionPolicy(null)
                    .value(
                        consentValue
                            == de.caritas.cob.userservice.tenantadminservice.generated.web.model
                                .CaseHandoverConsentValue.OPT_IN)
                    .mode(mode));
    if (durationMinutes != null) {
      policy.maxAccessDurationMinutes(
          new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                  .IntegerPermissionPolicy(null)
              .value(durationMinutes)
              .mode(mode));
    }
    return policy;
  }

  private de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverPolicies
      tenantPolicies(String germanLabel, int durationMinutes) {
    return tenantPolicies(
        germanLabel,
        durationMinutes,
        de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverConsentValue
            .OPT_IN,
        Set.of("CLIENT"));
  }

  private de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverPolicies
      tenantPolicies(
          String germanLabel,
          int durationMinutes,
          de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverConsentValue
              consentValue,
          Set<String> approvalRoleValues) {
    var mode =
        de.caritas.cob.userservice.tenantadminservice.generated.web.model.PermissionPolicyMode
            .ENFORCED;
    var enabled =
        new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                .BooleanPermissionPolicy(null)
            .value(true)
            .mode(mode);
    var labels =
        new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                .MultilingualTextPermissionPolicy(null)
            .value(java.util.Map.of("de", germanLabel, "en", "Advice needed"))
            .mode(mode);
    var templates =
        new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                .MultilingualTextPermissionPolicy(null)
            .value(
                java.util.Map.of(
                    "de", "{{newAdvisor}} kann {{duration}} zeitlich begrenzt mitlesen."))
            .mode(mode);
    var roles =
        new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                .StringListPermissionPolicy(null)
            .value(approvalRoleValues)
            .mode(mode);
    var consent =
        new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                .ConsentPermissionPolicy(null)
            .value(consentValue)
            .mode(mode);
    var duration =
        new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                .IntegerPermissionPolicy(null)
            .value(durationMinutes)
            .mode(mode);
    var advice =
        new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                .CaseHandoverReasonPolicy()
            .code(
                de.caritas.cob.userservice.tenantadminservice.generated.web.model
                    .CaseHandoverReasonPolicy.CodeEnum.COUNSELLOR_ASKED_FOR_ADVICE)
            .labels(labels)
            .enabled(enabled)
            .accessAllowed(enabled)
            .clientConsent(consent)
            .clientConsentRequired(
                new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                        .BooleanPermissionPolicy(null)
                    .value(
                        consentValue
                            == de.caritas.cob.userservice.tenantadminservice.generated.web.model
                                .CaseHandoverConsentValue.OPT_IN)
                    .mode(mode))
            .approvalRoles(roles)
            .clientNotificationTemplates(templates)
            .maxAccessDurationMinutes(duration);
    return new de.caritas.cob.userservice.tenantadminservice.generated.web.model
            .CaseHandoverPolicies()
        .reasons(java.util.Map.of(advice.getCode().getValue(), advice));
  }

  // #1536: the four neutral reason codes replace the retired, health-revealing ones.
  private static final List<String> NEUTRAL_CODES =
      List.of("ADVICE_REQUESTED", "PLANNED_ABSENCE", "UNPLANNED_ABSENCE", "ASSIGNMENT_ENDED");

  @Test
  void listReasons_servesTheFourNeutralCodesForTenantPoliciesStillKeyedByRetiredCodes() {
    var reasons = caseHandoverService.listReasons(7L);

    assertThat(reasons)
        .extracting(CaseHandoverService.CaseHandoverReason::getCode)
        .containsExactlyElementsOf(NEUTRAL_CODES);
  }

  @Test
  void runtimeReasonsWithoutTenantFailClosedWhileLegacyAdminPreferencesRemainReadable() {
    assertThrows(ServiceUnavailableException.class, () -> caseHandoverService.listReasons(null));

    assertThat(caseHandoverService.listReasonPolicies(null))
        .allSatisfy(
            reason -> {
              assertThat(reason.getLabel()).doesNotContainIgnoringCase("ill");
              assertThat(
                      reason.getClientNotificationTemplates() == null
                          ? List.<String>of()
                          : reason.getClientNotificationTemplates().values())
                  .noneMatch(text -> text.matches("(?is).*(erkrankt|\\bill\\b|hastal|захвор).*"));
            });
  }

  @Test
  void listReasonPolicies_hidesRetiredRowsOfTheLegacyPolicyTable() {
    when(caseHandoverReasonPolicyRepository.findAllByOrderByDisplayOrderAscCodeAsc())
        .thenReturn(
            List.of(
                reasonPolicy("COUNSELLOR_IS_ILL", "Counsellor is ill", false, false, false, 40),
                reasonPolicy("UNPLANNED_ABSENCE", "Unplanned absence", false, true, true, 40)));

    var reasons = caseHandoverService.listReasonPolicies(null);

    assertThat(reasons)
        .extracting(CaseHandoverService.CaseHandoverReason::getCode)
        .containsExactly("UNPLANNED_ABSENCE");
  }

  @Test
  void requestAccess_storesTheNeutralCodeItWasGiven() {
    caseHandoverService.requestAccess(123L, "UNPLANNED_ABSENCE", "Cover.");

    var saved = ArgumentCaptor.forClass(CaseHandoverRequest.class);
    verify(caseHandoverRequestRepository, atLeastOnce()).save(saved.capture());
    assertEquals("UNPLANNED_ABSENCE", saved.getValue().getReasonCode());
    assertEquals(CaseHandoverRequest.AccessType.TAKEOVER, saved.getValue().getAccessType());
  }

  @ParameterizedTest
  @CsvSource({
    "COUNSELLOR_ON_HOLIDAY,PLANNED_ABSENCE",
    "COUNSELLOR_IS_ILL,UNPLANNED_ABSENCE",
    "COUNSELLOR_LEFT,ASSIGNMENT_ENDED"
  })
  void requestAccess_mapsARetiredCodeFromAnOlderClientToItsNeutralCode(
      String retired, String neutral) {
    caseHandoverService.requestAccess(123L, retired, "Cover.");

    var saved = ArgumentCaptor.forClass(CaseHandoverRequest.class);
    verify(caseHandoverRequestRepository, atLeastOnce()).save(saved.capture());
    assertEquals(neutral, saved.getValue().getReasonCode());
  }

  @Test
  void requestAccess_adviceRequestedStillGrantsTimeLimitedCoAccess() {
    when(caseHandoverPolicyCacheService.getEffective(7L))
        .thenReturn(tenantPolicies("Rat benötigt", 45, CaseHandoverConsentValue.NONE, Set.of()));

    caseHandoverService.requestAccess(123L, "ADVICE_REQUESTED", "Zweitmeinung");

    var saved = ArgumentCaptor.forClass(CaseHandoverRequest.class);
    verify(caseHandoverRequestRepository, atLeastOnce()).save(saved.capture());
    assertEquals("ADVICE_REQUESTED", saved.getValue().getReasonCode());
    assertEquals(CaseHandoverRequest.AccessType.CO_ACCESS, saved.getValue().getAccessType());
    assertEquals(45, saved.getValue().getMaxAccessDurationMinutes());
  }

  @Test
  void updateReasonPolicies_writesANeutralCodeToTheTenantPolicyKeyedByItsRetiredCode() {
    when(caseHandoverPolicyCacheService.updateEffective(eq(7L), any()))
        .thenAnswer(invocation -> invocation.getArgument(1));
    TenantContext.setCurrentTenant(7L);
    try {
      caseHandoverService.updateReasonPolicies(
          null,
          List.of(
              CaseHandoverService.CaseHandoverReason.builder()
                  .code("UNPLANNED_ABSENCE")
                  .label("Ausfall")
                  .enabled(true)
                  .accessAllowed(true)
                  .clientConsent(CaseHandoverConsentMode.NONE)
                  .build()));

      var written =
          ArgumentCaptor.forClass(
              de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverPolicies
                  .class);
      verify(caseHandoverPolicyCacheService).updateEffective(eq(7L), written.capture());
      assertEquals(
          "Ausfall",
          written
              .getValue()
              .getReasons()
              .get("COUNSELLOR_IS_ILL")
              .getLabels()
              .getValue()
              .get("de"));
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void getStatus_keepsAHistoricalRecordReadableWithoutItsHealthRevealingLabel() {
    var historical =
        CaseHandoverRequest.builder()
            .id(5L)
            .session(session)
            .requesterConsultant(requester)
            .previousConsultant(previous)
            .reasonCode("COUNSELLOR_IS_ILL")
            .reasonLabel("Counsellor is ill")
            .explanation("Cover")
            .status(CaseHandoverRequest.Status.GRANTED)
            .clientConsentRequired(false)
            .createdAt(LocalDateTime.of(2026, 8, 1, 10, 0))
            .build();
    when(caseHandoverRequestRepository.findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            123L, "requester"))
        .thenReturn(List.of(historical));

    CaseHandoverStatus status = caseHandoverService.getStatus(123L);

    assertEquals("COUNSELLOR_IS_ILL", status.getReasonCode());
    assertEquals("Unplanned absence", status.getReasonLabel());
    assertEquals("TAKEOVER", status.getAccessType());
  }

  private CaseHandoverReasonPolicy reasonPolicy(
      String code,
      String label,
      boolean clientConsentRequired,
      boolean accessAllowed,
      boolean enabled,
      int displayOrder) {
    return CaseHandoverReasonPolicy.builder()
        .code(code)
        .label(label)
        .clientConsentRequired(clientConsentRequired)
        .accessAllowed(accessAllowed)
        .enabled(enabled)
        .displayOrder(displayOrder)
        .policyAuthority("platform-admin-default-case-handover-policy")
        .build();
  }

  private void givenIllnessRequiresClientConsent() {
    var policies = defaultTenantPolicies();
    policies
        .getReasons()
        .get("COUNSELLOR_IS_ILL")
        .getClientConsent()
        .setValue(CaseHandoverConsentValue.OPT_IN);
    when(caseHandoverPolicyCacheService.getEffective(7L)).thenReturn(policies);
  }

  // #1422: takeover when the previous owner has left the Matrix room
  //
  // These tests put a Synapse that remembers membership behind the real Matrix gateway, so a join
  // only succeeds when Synapse would let it (invite-only rooms) - never "always true".

  private static final String HOMESERVER = FakeSynapseHomeserver.SERVER_NAME;
  private static final String PREVIOUS_MXID = FakeSynapseHomeserver.mxid("previous");
  private static final String REQUESTER_MXID = FakeSynapseHomeserver.mxid("requester");
  private static final String ASKER_MXID = FakeSynapseHomeserver.mxid("asker");
  private static final String SILENT_COLLEAGUE_MXID = FakeSynapseHomeserver.mxid("silent");
  private static final String ADMIN_MXID = FakeSynapseHomeserver.adminMxid();

  private FakeSynapseHomeserver homeserver;
  private String caseRoom;

  /**
   * A session room the way ADR-002 leaves it after acceptance: owner at 100, seeker, tech admin.
   */
  private void givenCaseRoomWithOwnerSeekerAndTechnicalAdmin() {
    homeserver = new FakeSynapseHomeserver();
    caseRoom = homeserver.createRoom(PREVIOUS_MXID);
    homeserver.member(caseRoom, ASKER_MXID, 0).member(caseRoom, ADMIN_MXID, 0);
    homeserver.account(REQUESTER_MXID);
    session.setMatrixRoomId(caseRoom);
    asker.setMatrixUserId(ASKER_MXID);
    previous.setMatrixUserId(PREVIOUS_MXID);
    requester.setMatrixUserId(REQUESTER_MXID);
    assignValidRequesterId();
    ReflectionTestUtils.setField(caseHandoverService, "matrixSynapseService", homeserver.gateway());
  }

  /** What the repair queue's LEAVE task does after a Traeger change (#1421). */
  private void previousOwnerHasLeft() {
    homeserver.memberLeaves(caseRoom, PREVIOUS_MXID);
  }

  private final List<ConsultantAgency> centreStaff = new java.util.ArrayList<>();

  /** A consultant of the session's centre, which is who may let the technical admin in. */
  private void givenStaffMemberOfTheCentre(String matrixUserId) {
    Consultant staff = consultant("staff-" + centreStaff.size(), "Staff");
    staff.setMatrixUserId(matrixUserId);
    ConsultantAgency agency = new ConsultantAgency();
    agency.setAgencyId(10L);
    agency.setConsultant(staff);
    centreStaff.add(agency);
    when(consultantAgencyRepository.findByAgencyIdAndDeleteDateIsNullOrderByConsultantFirstNameAsc(
            10L))
        .thenReturn(List.copyOf(centreStaff));
  }

  private void runSynchronizations(java.util.function.Consumer<TransactionSynchronization> step) {
    List.copyOf(TransactionSynchronizationManager.getSynchronizations()).forEach(step);
  }

  private CaseHandoverStatus takeOverBecauseAssignmentEnded() {
    return caseHandoverService.requestAccess(123L, "ASSIGNMENT_ENDED", "Counsellor moved on.");
  }

  @Test
  void takeover_joinsAColleagueWhoIsNotInTheRoom_whenThePreviousOwnerHasLeft() {
    // The colleague joined the centre after the case was accepted, so the department's silent
    // members (ADR-002) never included them.
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, SILENT_COLLEAGUE_MXID, 0);
    previousOwnerHasLeft();

    takeOverBecauseAssignmentEnded();

    assertTrue(homeserver.isMember(caseRoom, REQUESTER_MXID));
    assertTrue(homeserver.canPost(caseRoom, REQUESTER_MXID));
    assertFalse(homeserver.isMember(caseRoom, PREVIOUS_MXID));
    assertEquals(requester, session.getConsultant());
    verify(caseHandoverRequestRepository)
        .save(
            org.mockito.ArgumentMatchers.argThat(
                saved -> Boolean.TRUE.equals(saved.getMatrixMembershipAdded())));
  }

  @Test
  void takeover_joinsAColleagueIntoADirectlyAssignedSessionRoom_whenThePreviousOwnerHasLeft() {
    // Directly assigned sessions never get department members: only owner, seeker and tech admin.
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    previousOwnerHasLeft();

    takeOverBecauseAssignmentEnded();

    assertTrue(homeserver.canPost(caseRoom, REQUESTER_MXID));
    assertEquals(Set.of(ASKER_MXID, ADMIN_MXID, REQUESTER_MXID), homeserver.members(caseRoom));
  }

  @Test
  void takeover_reachesTheAdminThroughAStaffMember_whenAnOlderRoomNeverGotTheTechnicalAdmin() {
    // Pre-ADR-002 case: no department membership, no technical admin (never provisioned), and the
    // owner has left. The only way in is a staff member who is still there.
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.memberLeaves(caseRoom, ADMIN_MXID);
    homeserver.member(caseRoom, SILENT_COLLEAGUE_MXID, 0);
    givenStaffMemberOfTheCentre(SILENT_COLLEAGUE_MXID);
    previousOwnerHasLeft();

    takeOverBecauseAssignmentEnded();

    assertTrue(homeserver.canPost(caseRoom, REQUESTER_MXID));
    assertTrue(homeserver.impersonatedAccounts().contains(SILENT_COLLEAGUE_MXID));
  }

  @Test
  void takeover_failsClearlyAndChangesNothing_whenNoStaffMemberCanLetTheAdminIn() {
    // Only the advice seeker is left: the seeker's account must not be impersonated to let the
    // admin in, so the takeover is refused instead of ending in a half state.
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.memberLeaves(caseRoom, ADMIN_MXID);
    previousOwnerHasLeft();

    assertThrows(InternalServerErrorException.class, this::takeOverBecauseAssignmentEnded);

    assertFalse(homeserver.isMember(caseRoom, REQUESTER_MXID));
    verify(sessionOwnershipService, never())
        .updateOwner(any(Session.class), any(Consultant.class), any(SessionStatus.class), any());
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void takeover_givesTheNewOwnerPowerLevel100_whenAJoinedMemberStillHoldsPower() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, ADMIN_MXID, 100);
    previousOwnerHasLeft();

    takeOverBecauseAssignmentEnded();

    assertEquals(100, homeserver.powerOf(caseRoom, REQUESTER_MXID));
  }

  @Test
  void takeover_stillSucceedsAtPowerLevel0_whenNobodyLeftInTheRoomCanRaiseIt() {
    // Synapse's make_room_admin acts through a joined local member with power; the owner left and
    // nobody else holds any. The case must still reach the colleague - Synapse's limit, not a
    // reason to leave the advice seeker with nobody (documented in the PR).
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    previousOwnerHasLeft();

    takeOverBecauseAssignmentEnded();

    assertTrue(homeserver.canPost(caseRoom, REQUESTER_MXID));
    assertEquals(0, homeserver.powerOf(caseRoom, REQUESTER_MXID));
  }

  @Test
  void takeover_keepsThePreviousFlowUnchanged_whenThePreviousOwnerIsStillInTheRoom() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();

    takeOverBecauseAssignmentEnded();

    assertTrue(homeserver.isMember(caseRoom, REQUESTER_MXID));
    assertTrue(homeserver.isMember(caseRoom, PREVIOUS_MXID));
    assertEquals(100, homeserver.powerOf(caseRoom, REQUESTER_MXID));
    assertEquals(0, homeserver.adminJoinRequests() + homeserver.makeRoomAdminRequests());
  }

  @Test
  void takeover_refusesAMuteStandingMember_whenNobodyLeftCanRestoreTheirRightToWrite() {
    // An expired read-only co-access left the colleague at -1 and the owner left before the sweep
    // could restore level 0: they are a member, so no join happens, and nobody can raise them.
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, REQUESTER_MXID, -1);
    previousOwnerHasLeft();

    var refusal =
        assertThrows(
            CustomValidationHttpStatusException.class, this::takeOverBecauseAssignmentEnded);

    assertEquals(HttpStatus.CONFLICT, refusal.getHttpStatus());
    assertEquals(
        "CASE_HANDOVER_REQUESTER_CANNOT_WRITE",
        refusal.getCustomHttpHeaders().getFirst("X-Reason"));
    verify(sessionOwnershipService, never())
        .updateOwner(any(Session.class), any(Consultant.class), any(SessionStatus.class), any());
    verify(caseHandoverRequestRepository, never()).save(any());
    assertFalse(homeserver.canPost(caseRoom, REQUESTER_MXID));
  }

  @Test
  void takeover_refusesAColleagueWhoLeftAtReadOnlyPower_andRemovesTheForceJoinAgain() {
    // Synapse keeps a power-level entry after a leave, so the force-join hands the -1 back.
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, REQUESTER_MXID, -1);
    homeserver.memberLeaves(caseRoom, REQUESTER_MXID);
    previousOwnerHasLeft();

    TransactionSynchronizationManager.initSynchronization();
    try {
      var refusal =
          assertThrows(
              CustomValidationHttpStatusException.class, this::takeOverBecauseAssignmentEnded);
      runSynchronizations(
          synchronization ->
              synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

      assertEquals(HttpStatus.CONFLICT, refusal.getHttpStatus());
      assertEquals(
          "CASE_HANDOVER_REQUESTER_CANNOT_WRITE",
          refusal.getCustomHttpHeaders().getFirst("X-Reason"));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    assertFalse(homeserver.isMember(caseRoom, REQUESTER_MXID));
    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void takeover_queuesADurableRaise_whenTheRaiseThatRestoresWritingFailsAfterCommit() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, ADMIN_MXID, 100);
    homeserver.member(caseRoom, REQUESTER_MXID, -1);
    previousOwnerHasLeft();
    var gateway = org.mockito.Mockito.spy(homeserver.gateway());
    org.mockito.Mockito.doReturn(false).when(gateway).makeRoomAdmin(anyString(), anyString());
    ReflectionTestUtils.setField(caseHandoverService, "matrixSynapseService", gateway);
    // A real row, so the last assertion can fail: nothing is completed without one.
    when(matrixRepairService.stagePowerRaise(any(), any(), any(), any()))
        .thenReturn(new CaseHandoverMatrixRepairService.StagedRepair(5L, 1L));

    TransactionSynchronizationManager.initSynchronization();
    try {
      takeOverBecauseAssignmentEnded();
      // Staged inside the takeover transaction, i.e. before the commit callbacks run.
      verify(matrixRepairService)
          .stagePowerRaise(caseRoom, REQUESTER_MXID, 123L, requester.getId());
      verify(matrixRepairService, never()).completeStagedRepair(any());
      runSynchronizations(TransactionSynchronization::afterCommit);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    // The raise failed: the staged row stays for the retry sweep.
    verify(matrixRepairService, never()).completeStagedRepair(any());
  }

  @Test
  void takeover_removesTheStagedRaiseRepair_afterTheCommitRaiseSucceeds() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, ADMIN_MXID, 100);
    homeserver.member(caseRoom, REQUESTER_MXID, -1);
    previousOwnerHasLeft();
    var staged = new CaseHandoverMatrixRepairService.StagedRepair(5L, 1L);
    when(matrixRepairService.stagePowerRaise(any(), any(), any(), any())).thenReturn(staged);

    TransactionSynchronizationManager.initSynchronization();
    try {
      takeOverBecauseAssignmentEnded();
      verify(matrixRepairService).stagePowerRaise(any(), any(), any(), any());
      verify(matrixRepairService, never()).completeStagedRepair(any());
      runSynchronizations(TransactionSynchronization::afterCommit);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    verify(matrixRepairService).completeStagedRepair(staged);
  }

  @Test
  void takeover_fails_whenTheDurableRaiseRepairCannotBePersistedBeforeCommit() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, ADMIN_MXID, 100);
    homeserver.member(caseRoom, REQUESTER_MXID, -1);
    previousOwnerHasLeft();
    when(matrixRepairService.stagePowerRaise(any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("db down"));

    TransactionSynchronizationManager.initSynchronization();
    try {
      // Never a silent success: the exception rolls the takeover transaction back.
      assertThrows(IllegalStateException.class, this::takeOverBecauseAssignmentEnded);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void takeover_withTheOwnerPresent_queuesADurableRaise_whenAMuteColleaguesRaiseFailsAfterCommit() {
    // A failed co-access restore left the colleague at -1 and the owner left before the raise.
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, REQUESTER_MXID, -1);
    var gateway = org.mockito.Mockito.spy(homeserver.gateway());
    org.mockito.Mockito.doReturn(false)
        .when(gateway)
        .setUserPowerLevel(anyString(), anyString(), eq(100), anyString());
    ReflectionTestUtils.setField(caseHandoverService, "matrixSynapseService", gateway);

    TransactionSynchronizationManager.initSynchronization();
    try {
      takeOverBecauseAssignmentEnded();
      runSynchronizations(TransactionSynchronization::afterCommit);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    verify(matrixRepairService).stagePowerRaise(caseRoom, REQUESTER_MXID, 123L, requester.getId());
  }

  @Test
  void takeover_withTheOwnerPresent_queuesNoRepair_whenTheColleagueCanPostAnyway() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, REQUESTER_MXID, 0);
    var gateway = org.mockito.Mockito.spy(homeserver.gateway());
    org.mockito.Mockito.doReturn(false)
        .when(gateway)
        .setUserPowerLevel(anyString(), anyString(), eq(100), anyString());
    ReflectionTestUtils.setField(caseHandoverService, "matrixSynapseService", gateway);

    TransactionSynchronizationManager.initSynchronization();
    try {
      takeOverBecauseAssignmentEnded();
      runSynchronizations(TransactionSynchronization::afterCommit);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    verify(matrixRepairService, never()).stagePowerRaise(any(), any(), any(), any());
  }

  @Test
  void takeover_forceJoins_whenTheOwnerLeavesBetweenTheMemberSnapshotAndTheInvite() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    var snapshotWithOwner =
        List.of(PREVIOUS_MXID, ASKER_MXID, ADMIN_MXID); // what getRoomMembers saw first
    previousOwnerHasLeft(); // ...and the owner is gone by the time the invite is sent
    var gateway = org.mockito.Mockito.spy(homeserver.gateway());
    org.mockito.Mockito.doReturn(Optional.of(snapshotWithOwner))
        .doCallRealMethod()
        .when(gateway)
        .getRoomMembers(anyString());
    ReflectionTestUtils.setField(caseHandoverService, "matrixSynapseService", gateway);

    takeOverBecauseAssignmentEnded();

    assertTrue(homeserver.isMember(caseRoom, REQUESTER_MXID));
    assertTrue(homeserver.canPost(caseRoom, REQUESTER_MXID));
    assertEquals(requester, session.getConsultant());
  }

  @Test
  void takeover_queuesNoRepair_whenTheColleagueCanPostAnywayAndNobodyCanRaiseThem() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    previousOwnerHasLeft();

    TransactionSynchronizationManager.initSynchronization();
    try {
      takeOverBecauseAssignmentEnded();
      runSynchronizations(TransactionSynchronization::afterCommit);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    verify(matrixRepairService, never()).stagePowerRaise(any(), any(), any(), any());
  }

  @Test
  void takeover_isUnavailable_whenTheRoomPowerLevelsCannotBeRead() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, REQUESTER_MXID, 0);
    previousOwnerHasLeft();
    var gateway = org.mockito.Mockito.spy(homeserver.gateway());
    when(gateway.getPowerLevels(anyString(), anyString())).thenReturn(Optional.empty());
    ReflectionTestUtils.setField(caseHandoverService, "matrixSynapseService", gateway);

    assertThrows(ServiceUnavailableException.class, this::takeOverBecauseAssignmentEnded);

    verify(caseHandoverRequestRepository, never()).save(any());
  }

  @Test
  void takeover_restoresAMuteStandingMember_whenAJoinedMemberStillHoldsPower() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, ADMIN_MXID, 100);
    homeserver.member(caseRoom, REQUESTER_MXID, -1);
    previousOwnerHasLeft();

    TransactionSynchronizationManager.initSynchronization();
    try {
      takeOverBecauseAssignmentEnded();
      runSynchronizations(TransactionSynchronization::afterCommit);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    assertEquals(requester, session.getConsultant());
    assertTrue(homeserver.canPost(caseRoom, REQUESTER_MXID));
  }

  @Test
  void takeover_skipsTheRaise_whenAnotherTakeoverCommittedBeforeTheCallbackRan() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, ADMIN_MXID, 100);
    previousOwnerHasLeft();

    TransactionSynchronizationManager.initSynchronization();
    try {
      takeOverBecauseAssignmentEnded();
      // A back-to-back takeover committed first: the case belongs to someone else now.
      session.setConsultant(previous);
      runSynchronizations(TransactionSynchronization::afterCommit);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    assertEquals(0, homeserver.powerOf(caseRoom, REQUESTER_MXID));
  }

  @Test
  void takeover_withTheOwnerPresent_skipsTheRaise_whenAnotherTakeoverCommittedFirst() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();

    TransactionSynchronizationManager.initSynchronization();
    try {
      takeOverBecauseAssignmentEnded();
      session.setConsultant(previous);
      runSynchronizations(TransactionSynchronization::afterCommit);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    assertEquals(0, homeserver.powerOf(caseRoom, REQUESTER_MXID));
  }

  @Test
  void takeover_withTheOwnerPresent_raisesThePowerLevelOnlyAfterTheTransactionCommits() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();

    TransactionSynchronizationManager.initSynchronization();
    try {
      takeOverBecauseAssignmentEnded();
      assertEquals(0, homeserver.powerOf(caseRoom, REQUESTER_MXID));

      runSynchronizations(TransactionSynchronization::afterCommit);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    assertEquals(100, homeserver.powerOf(caseRoom, REQUESTER_MXID));
  }

  @Test
  void takeover_withTheOwnerPresent_leavesNoRoomAdminBehind_onRollback() {
    // The colleague is a silent department member (ADR-002), so the join compensation does not
    // remove them: whatever power they were given before the rollback would stay.
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, REQUESTER_MXID, 0);

    TransactionSynchronizationManager.initSynchronization();
    try {
      takeOverBecauseAssignmentEnded();
      runSynchronizations(
          synchronization ->
              synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    assertEquals(0, homeserver.powerOf(caseRoom, REQUESTER_MXID));
    assertTrue(homeserver.isMember(caseRoom, PREVIOUS_MXID));
  }

  @Test
  void takeover_removesTheJoinedColleagueAgainOnRollback_withoutTheLeftOwner() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    previousOwnerHasLeft();

    TransactionSynchronizationManager.initSynchronization();
    try {
      takeOverBecauseAssignmentEnded();
      assertTrue(homeserver.isMember(caseRoom, REQUESTER_MXID));
      TransactionSynchronizationManager.getSynchronizations()
          .forEach(
              synchronization ->
                  synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    assertFalse(homeserver.isMember(caseRoom, REQUESTER_MXID));
    verify(matrixRepairService, never()).enqueueRemoval(any(), any(), any(), any(), any());
  }

  @Test
  void takeover_removesTheInvitedColleagueOnRollback_whenTheAdminJoinDiesAfterTheInvite() {
    // Synapse's admin join is two steps: invite as the admin, join as the colleague. A failure
    // between them leaves a pending invite for a case the colleague does not own.
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.adminJoinFailsAfterInvite();
    previousOwnerHasLeft();

    TransactionSynchronizationManager.initSynchronization();
    try {
      assertThrows(InternalServerErrorException.class, this::takeOverBecauseAssignmentEnded);
      assertTrue(homeserver.isInvited(caseRoom, REQUESTER_MXID));
      runSynchronizations(
          synchronization ->
              synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    assertFalse(homeserver.isInvited(caseRoom, REQUESTER_MXID));
    assertFalse(homeserver.isMember(caseRoom, REQUESTER_MXID));
  }

  @Test
  void takeover_queuesARepairForTheColleague_whenTheRollbackRemovalFails() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    previousOwnerHasLeft();

    TransactionSynchronizationManager.initSynchronization();
    try {
      takeOverBecauseAssignmentEnded();
      homeserver.leavesAreRefused();
      runSynchronizations(
          synchronization ->
              synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    // The colleague is both the member and the operator: the repair logs in as them to self-leave.
    verify(matrixRepairService)
        .enqueueRemoval(caseRoom, REQUESTER_MXID, REQUESTER_MXID, 123L, requester.getId());
  }

  @Test
  void takeover_raisesThePowerLevelOnlyAfterTheTransactionCommits() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, ADMIN_MXID, 100);
    previousOwnerHasLeft();

    TransactionSynchronizationManager.initSynchronization();
    try {
      takeOverBecauseAssignmentEnded();
      assertEquals(0, homeserver.powerOf(caseRoom, REQUESTER_MXID));
      assertEquals(0, homeserver.makeRoomAdminRequests());

      runSynchronizations(TransactionSynchronization::afterCommit);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    assertEquals(100, homeserver.powerOf(caseRoom, REQUESTER_MXID));
  }

  @Test
  void takeover_neverRaisesThePowerLevel_whenTheTransactionRollsBack() {
    // Synapse keeps a user's power-level entry after they leave, so a raise that was not rolled
    // back would hand owner rights to anyone who rejoins.
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    homeserver.member(caseRoom, ADMIN_MXID, 100);
    homeserver.member(caseRoom, REQUESTER_MXID, 0); // silent department member
    previousOwnerHasLeft();

    TransactionSynchronizationManager.initSynchronization();
    try {
      takeOverBecauseAssignmentEnded();
      runSynchronizations(
          synchronization ->
              synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }

    assertEquals(0, homeserver.powerOf(caseRoom, REQUESTER_MXID));
    assertEquals(0, homeserver.makeRoomAdminRequests());
  }

  @Test
  void takeover_forceJoinsTheColleague_whenTheSessionHasNoOwnerAtAll() {
    // Decision (#1422 review): authorization (tenant, department, not absent) has already passed
    // when the room is touched, so an ownerless session is taken over like a left owner.
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    session.setConsultant(null);
    homeserver.memberLeaves(caseRoom, PREVIOUS_MXID);

    takeOverBecauseAssignmentEnded();

    assertTrue(homeserver.canPost(caseRoom, REQUESTER_MXID));
    assertEquals(requester, session.getConsultant());
  }

  @Test
  void takeover_forceJoinsTheColleague_whenThePreviousOwnerHasNoMatrixAccount() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    previous.setMatrixUserId(" ");
    homeserver.memberLeaves(caseRoom, PREVIOUS_MXID);

    takeOverBecauseAssignmentEnded();

    assertTrue(homeserver.canPost(caseRoom, REQUESTER_MXID));
  }

  @Test
  void takeover_letsTheAdminInThroughAConsultantOfTheCentre_neverThroughOtherMembers() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    String bot = FakeSynapseHomeserver.mxid("some-bot");
    homeserver.memberLeaves(caseRoom, ADMIN_MXID);
    homeserver.member(caseRoom, bot, 0).member(caseRoom, SILENT_COLLEAGUE_MXID, 0);
    givenStaffMemberOfTheCentre(SILENT_COLLEAGUE_MXID);
    previousOwnerHasLeft();

    takeOverBecauseAssignmentEnded();

    assertTrue(homeserver.canPost(caseRoom, REQUESTER_MXID));
    assertFalse(homeserver.impersonatedAccounts().contains(bot));
    assertFalse(homeserver.impersonatedAccounts().contains(ASKER_MXID));
  }

  @Test
  void takeover_refusesAndImpersonatesNobody_whenTheAskersMatrixIdIsUnknown() {
    givenCaseRoomWithOwnerSeekerAndTechnicalAdmin();
    asker.setMatrixUserId(null);
    homeserver.memberLeaves(caseRoom, ADMIN_MXID);
    homeserver.member(caseRoom, SILENT_COLLEAGUE_MXID, 0);
    givenStaffMemberOfTheCentre(SILENT_COLLEAGUE_MXID);
    previousOwnerHasLeft();

    assertThrows(InternalServerErrorException.class, this::takeOverBecauseAssignmentEnded);

    assertFalse(homeserver.impersonatedAccounts().contains(SILENT_COLLEAGUE_MXID));
    assertFalse(homeserver.impersonatedAccounts().contains(ASKER_MXID));
    assertFalse(homeserver.isMember(caseRoom, REQUESTER_MXID));
  }
}
