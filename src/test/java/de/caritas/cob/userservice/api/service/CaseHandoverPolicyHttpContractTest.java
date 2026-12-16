package de.caritas.cob.userservice.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.config.apiclient.TenantAdminServiceApiControllerFactory;
import de.caritas.cob.userservice.api.config.auth.TechnicalUserConfig;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.port.out.IdentityAuthentication;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.port.out.IdentityLogin;
import de.caritas.cob.userservice.api.port.out.TenantCaseHandoverPolicyCacheRepository;
import de.caritas.cob.userservice.api.service.httpheader.SecurityHeaderSupplier;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The seam is the wire between UserService and TenantService: the Admin's raw JSON goes in through
 * the real runtime mapper, and the assertion is on the HTTP body that actually leaves this service.
 * Everything on the policy path is real — only the socket, the identity provider and the cache
 * store are stubbed. A Mockito verify on {@code updateEffective} cannot disagree with the code;
 * this can.
 */
class CaseHandoverPolicyHttpContractTest {

  private static final String POLICY_URL =
      "https://tenant.example.org/tenantadmin/7/permission-policies";
  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private final RestTemplate rest = new RestTemplate();
  private final MockRestServiceServer server = MockRestServiceServer.createServer(rest);
  private final IdentityAuthentication identity = mock(IdentityAuthentication.class);
  private final IdentityClientConfig identityConfig = mock(IdentityClientConfig.class);
  private final AuthenticatedUser requestUser = mock(AuthenticatedUser.class);
  private final SecurityHeaderSupplier headers = new SecurityHeaderSupplier(requestUser);
  private final TenantAdminServiceApiControllerFactory factory =
      new TenantAdminServiceApiControllerFactory();
  private final TenantCaseHandoverPolicyCacheRepository cacheRepository =
      mock(TenantCaseHandoverPolicyCacheRepository.class);
  private final ScheduledTaskClaimService claims = mock(ScheduledTaskClaimService.class);
  private final PlatformTransactionManager transactionManager =
      mock(PlatformTransactionManager.class);
  private final Clock clock = Clock.fixed(Instant.parse("2026-09-15T10:00:00Z"), ZoneOffset.UTC);

  private final AdminScope adminScope = mock(AdminScope.class);
  private CaseHandoverService caseHandoverService;
  private CaseHandoverPolicyCacheService cacheService;

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {"invalid json", "unknown mode", "incompatible content type"})
  void malformedSuccessfulProviderResponseCannotAuthorizeFromAnOlderAllowedSnapshot(String kind) {
    var cache =
        de.caritas.cob.userservice.api.model.TenantCaseHandoverPolicyCache.builder()
            .tenantId(7L)
            .policies(
                """
            {"tenantId":7,"policies":{"caseHandoverEnabled":{"value":true,"mode":"ENFORCED"}},"caseHandoverPolicies":{"reasons":{}}}
            """)
            .build();
    when(cacheRepository.findById(7L)).thenReturn(Optional.of(cache));
    String body =
        kind.equals("invalid json")
            ? "invalid json - synthetic-sensitive-body"
            : """
        {"tenantId":7,"policies":{"caseHandoverEnabled":{"value":true,"mode":"UNKNOWN"}},"caseHandoverPolicies":{"reasons":{}}}
        """;
    if (kind.equals("incompatible content type")) body = cache.getPolicies();
    server
        .expect(requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.GET))
        .andRespond(
            withSuccess(
                body,
                kind.equals("incompatible content type")
                    ? MediaType.TEXT_PLAIN
                    : MediaType.APPLICATION_JSON));

    assertThatThrownBy(() -> cacheService.getCurrent(7L))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException
                .class)
        .hasNoCause()
        .hasMessageNotContaining("synthetic-sensitive")
        .hasMessageNotContaining("UNKNOWN");
    server.verify();
  }

  @Test
  void providerTransportFailureStillUsesTheValidatedFullSnapshot() {
    givenAllowedSnapshot();
    server
        .expect(requestTo(POLICY_URL))
        .andRespond(
            org.springframework.test.web.client.response.MockRestResponseCreators.withStatus(
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE)
                .body("synthetic-sensitive-provider-body"));

    assertThat(cacheService.getCurrent(7L).enabled()).isTrue();
    server.verify();
  }

  @Test
  void tokenDecodeOutageDoesNotMasqueradeAsMalformedPolicyAuthority() {
    givenAllowedSnapshot();
    when(identity.loginService("synthetic-service", "synthetic-password"))
        .thenThrow(
            new org.springframework.http.converter.HttpMessageConversionException(
                "synthetic-token-body"));

    assertThat(cacheService.getCurrent(7L).enabled()).isTrue();
    server.verify();
  }

  private void givenAllowedSnapshot() {
    when(cacheRepository.findById(7L))
        .thenReturn(
            Optional.of(
                de.caritas.cob.userservice.api.model.TenantCaseHandoverPolicyCache.builder()
                    .tenantId(7L)
                    .policies(
                        """
                {"tenantId":7,"policies":{"caseHandoverEnabled":{"value":true,"mode":"ENFORCED"}},"caseHandoverPolicies":{"reasons":{}}}
                """)
                    .build()));
  }

  @BeforeEach
  void setUp() {
    var technical = new TechnicalUserConfig();
    technical.setClientId("synthetic-service");
    technical.setClientSecret("synthetic-password");
    when(identityConfig.getTechnicalUser()).thenReturn(technical);
    lenient().when(requestUser.getAccessToken()).thenReturn("synthetic-admin-token");
    when(identity.loginService("synthetic-service", "synthetic-password"))
        .thenReturn(new IdentityLogin("synthetic-token", 60, 120, "synthetic-refresh"));
    ReflectionTestUtils.setField(headers, "csrfHeaderProperty", "X-CSRF-TOKEN");
    ReflectionTestUtils.setField(headers, "csrfCookieProperty", "CSRF-TOKEN");
    ReflectionTestUtils.setField(factory, "tenantServiceApiUrl", "https://tenant.example.org");
    ReflectionTestUtils.setField(factory, "restTemplate", rest);

    lenient().when(claims.tryClaim(anyString(), any())).thenReturn(true);
    lenient()
        .when(transactionManager.getTransaction(any()))
        .thenReturn(mock(TransactionStatus.class));
    lenient().when(cacheRepository.findById(any())).thenReturn(Optional.empty());
    // Wiring stub only: tenant 0 is the platform admin, any other tenant a Träger admin that
    // reaches only Träger 7. The real AdminScope rules are proven in
    // CaseHandoverReasonPolicyAuthorizationIT.
    lenient()
        .when(adminScope.current())
        .thenAnswer(
            call ->
                Long.valueOf(0L).equals(TenantContext.getCurrentTenant())
                    ? new AdminScope.Platform()
                    : new AdminScope.Tenant(TenantContext.getCurrentTenant()));
    lenient()
        .doAnswer(
            call -> {
              // Träger admins here only ever reach their own Träger 7.
              if (!(adminScope.current() instanceof AdminScope.Platform)
                  && !TenantContext.getCurrentTenant().equals(7L)) {
                throw new ForbiddenException("out of scope");
              }
              return null;
            })
        .when(adminScope)
        .assertMay(any());

    var policyClient =
        new TenantCaseHandoverPolicyReadClient(factory, identity, identityConfig, headers);
    cacheService =
        new CaseHandoverPolicyCacheService(
            cacheRepository, policyClient, claims, clock, transactionManager);

    caseHandoverService =
        new CaseHandoverService(
            mock(de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository.class),
            mock(de.caritas.cob.userservice.api.facade.SessionSupervisorFacade.class),
            mock(de.caritas.cob.userservice.api.port.out.CaseHandoverReasonPolicyRepository.class),
            cacheService,
            mock(de.caritas.cob.userservice.api.port.out.SessionRepository.class),
            mock(de.caritas.cob.userservice.api.service.session.SessionOwnershipService.class),
            mock(de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository.class),
            mock(de.caritas.cob.userservice.api.service.user.UserAccountService.class),
            mock(
                de.caritas.cob.userservice.api.service.notification.EventNotificationService.class),
            mock(
                de.caritas.cob.userservice.api.service.notification.CaseHandoverEmailNotification
                    .class),
            mock(de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.class),
            mock(de.caritas.cob.userservice.api.service.CaseHandoverMatrixRepairService.class),
            mock(
                de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService
                    .class),
            mock(de.caritas.cob.userservice.api.service.ConsultantService.class),
            mock(de.caritas.cob.userservice.api.helper.AuthenticatedUser.class),
            new de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver(),
            claims,
            clock,
            transactionManager,
            mock(de.caritas.cob.userservice.api.service.agency.AgencyService.class),
            adminScope,
            mock(de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess.class),
            org.mockito.Mockito.mock(
                de.caritas.cob.userservice.api.service.agency.CaseSharingGate.class),
            org.mockito.Mockito.mock(
                de.caritas.cob.userservice.api.port.out.MatrixRoomMembershipLookup.class),
            org.mockito.Mockito.mock(
                de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService.class));

    TenantContext.setCurrentTenant(7L);
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  /**
   * #1131, the "duration always reads 180" half. A tenant seeded before the duration policy existed
   * has no {@code maxAccessDurationMinutes} object on the stored reason — TenantService's own
   * resolver returns null for it when the parent carries none. The admin's new duration must still
   * reach the wire; today it is dropped without a word.
   */
  @Test
  void aChangedDurationReachesTenantServiceEvenWhenTheStoredReasonCarriesNoDurationYet() {
    String storedWithoutDuration =
        """
        {"tenantId":7,"policies":{"caseHandoverEnabled":{"value":true,"mode":"ENFORCED"}},"caseHandoverPolicies":{"reasons":{
          "COUNSELLOR_ASKED_FOR_ADVICE":{
            "code":"COUNSELLOR_ASKED_FOR_ADVICE",
            "labels":{"value":{"de":"Rat benötigt"},"mode":"SUGGESTED"},
            "enabled":{"value":true,"mode":"SUGGESTED"},
            "accessAllowed":{"value":true,"mode":"SUGGESTED"},
            "clientConsent":{"value":"OPT_IN","mode":"SUGGESTED"},
            "clientConsentRequired":{"value":true,"mode":"SUGGESTED"},
            "approvalRoles":{"value":["CLIENT"],"mode":"SUGGESTED"},
            "clientNotificationTemplates":{"value":{"de":"x"},"mode":"SUGGESTED"}
          }}}}
        """;

    // The entire read-modify-write uses the admin's token and one fresh resolution.
    server
        .expect(ExpectedCount.once(), requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.GET))
        .andExpect(header("Authorization", "Bearer synthetic-admin-token"))
        .andRespond(withSuccess(storedWithoutDuration, MediaType.APPLICATION_JSON));

    var sentBody = new java.util.concurrent.atomic.AtomicReference<String>();
    server
        .expect(requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.PUT))
        .andExpect(header("Authorization", "Bearer synthetic-admin-token"))
        .andExpect(
            request ->
                sentBody.set(
                    ((org.springframework.mock.http.client.MockClientHttpRequest) request)
                        .getBodyAsString()))
        .andRespond(withSuccess(storedWithoutDuration, MediaType.APPLICATION_JSON));

    caseHandoverService.updateReasonPolicies(
        null,
        List.of(
            MAPPER.readValue(
                """
                {"code":"COUNSELLOR_ASKED_FOR_ADVICE","label":"Rat benötigt",
                 "clientConsent":{"value":"OPT_IN","mode":"SUGGESTED"},
                 "clientConsentMode":"SUGGESTED","clientConsentRequired":true,
                 "accessAllowed":true,"enabled":true,"displayOrder":10,
                 "maxAccessDurationMinutes":90}
                """,
                CaseHandoverService.CaseHandoverReason.class)));

    server.verify();
    JsonNode advice =
        MAPPER
            .readTree(sentBody.get())
            .path("caseHandoverPolicies")
            .path("reasons")
            .path("COUNSELLOR_ASKED_FOR_ADVICE");
    assertThat(advice.path("maxAccessDurationMinutes").path("value").asInt())
        .as("the duration the admin chose has to be on the wire, not silently dropped")
        .isEqualTo(90);
  }

  private static final String STORED_POLICY =
      """
      {"tenantId":7,"policies":{"caseHandoverEnabled":{"value":true,"mode":"ENFORCED"}},"caseHandoverPolicies":{"reasons":{
        "COUNSELLOR_ASKED_FOR_ADVICE":{
          "code":"COUNSELLOR_ASKED_FOR_ADVICE",
          "labels":{"value":{"de":"Rat benötigt"},"mode":"SUGGESTED"},
          "enabled":{"value":true,"mode":"SUGGESTED"},
          "accessAllowed":{"value":true,"mode":"SUGGESTED"},
          "clientConsent":{"value":"OPT_IN","mode":"SUGGESTED"},
          "clientConsentRequired":{"value":true,"mode":"SUGGESTED"},
          "approvalRoles":{"value":["CLIENT"],"mode":"SUGGESTED"},
          "clientNotificationTemplates":{"value":{"de":"x"},"mode":"SUGGESTED"}
        }}}}
      """;

  private static CaseHandoverService.CaseHandoverReason optOutAdvice() {
    return MAPPER.readValue(
        """
        {"code":"COUNSELLOR_ASKED_FOR_ADVICE","label":"Rat benötigt",
         "clientConsent":{"value":"OPT_OUT","mode":"SUGGESTED"},
         "clientConsentMode":"SUGGESTED","clientConsentRequired":false,
         "accessAllowed":true,"enabled":true,"displayOrder":10}
        """,
        CaseHandoverService.CaseHandoverReason.class);
  }

  @Test
  void neutralPreviewDoesNotOverwriteAnInheritedTemplateWhenOnlyDurationChanges() {
    var inherited =
        STORED_POLICY
            .replace(
                "\"de\":\"x\"",
                "\"de\":\"Du hast einem zeitlich begrenzten Einblick zugestimmt. {{newAdvisor}} kann diese Sitzung für {{duration}} mitlesen. Deine bisherige Berater:in bleibt für dich zuständig.\"")
            .replace("\"mode\":\"SUGGESTED\"", "\"mode\":\"SUGGESTED\",\"inherited\":true");
    givenAllowedSnapshot();
    server
        .expect(requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.GET))
        .andRespond(withSuccess(inherited, MediaType.APPLICATION_JSON));
    var sentBody = new java.util.concurrent.atomic.AtomicReference<String>();
    server
        .expect(requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.PUT))
        .andExpect(
            request ->
                sentBody.set(
                    ((org.springframework.mock.http.client.MockClientHttpRequest) request)
                        .getBodyAsString()))
        .andRespond(withSuccess(inherited, MediaType.APPLICATION_JSON));
    var edit =
        MAPPER.readValue(
            """
        {"code":"ADVICE_REQUESTED","label":"Rat benötigt","enabled":true,"accessAllowed":true,
         "clientConsent":{"value":"OPT_IN","mode":"SUGGESTED"},"clientConsentRequired":true,
         "approvalRoles":["CLIENT"],"clientNotificationTemplates":{"de":"{{newAdvisor}} kann diese Sitzung für {{duration}} mitlesen. Deine bisherige Berater:in bleibt für dich zuständig."},
         "maxAccessDurationMinutes":75}
        """,
            CaseHandoverService.CaseHandoverReason.class);
    caseHandoverService.updateReasonPolicies(7L, List.of(edit));
    server.verify();
    var advice =
        MAPPER
            .readTree(sentBody.get())
            .path("caseHandoverPolicies")
            .path("reasons")
            .path("COUNSELLOR_ASKED_FOR_ADVICE");
    assertThat(advice.path("clientNotificationTemplates").path("inherited").asBoolean(false))
        .isTrue();
    assertThat(advice.path("maxAccessDurationMinutes").path("value").asInt()).isEqualTo(75);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", ",\"approvalRoles\":[]"})
  void typedSilenceIsKeptWhenAnOlderPolicyOmitsRoles(String roles) {
    var withoutRoles =
        STORED_POLICY.replace(
            "\"approvalRoles\":{\"value\":[\"CLIENT\"],\"mode\":\"SUGGESTED\"},", "");
    givenAllowedSnapshot();
    server
        .expect(requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.GET))
        .andRespond(withSuccess(withoutRoles, MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.PUT))
        .andExpect(
            request -> {
              var body =
                  MAPPER.readTree(
                      ((org.springframework.mock.http.client.MockClientHttpRequest) request)
                          .getBodyAsString());
              var advice =
                  body.path("caseHandoverPolicies")
                      .path("reasons")
                      .path("COUNSELLOR_ASKED_FOR_ADVICE");
              assertThat(advice.path("clientConsent").path("value").asString()).isEqualTo("NONE");
              assertThat(advice.path("clientConsent").path("silent").asBoolean(false)).isTrue();
              assertThat(advice.path("clientConsentRequired").path("value").asBoolean(true))
                  .isFalse();
              var sentRoles = advice.path("approvalRoles");
              assertThat(sentRoles.path("mode").asString()).isEqualTo("SUGGESTED");
              assertThat(sentRoles.path("inherited").asBoolean(true)).isFalse();
              assertThat(sentRoles.path("value").isArray()).isTrue();
              assertThat(sentRoles.path("value").size()).isZero();
            })
        .andRespond(withSuccess(STORED_POLICY, MediaType.APPLICATION_JSON));
    var edit =
        MAPPER.readValue(
            """
        {"code":"ADVICE_REQUESTED","enabled":true,"accessAllowed":true,
         "clientConsent":{"value":"NONE","mode":"SUGGESTED","silent":true}%s}
        """
                .formatted(roles),
            CaseHandoverService.CaseHandoverReason.class);
    caseHandoverService.updateReasonPolicies(7L, List.of(edit));
    server.verify();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "\"value\":\"OPT_IN\",\"silent\":true",
        "\"value\":\"OPT_OUT\",\"silent\":true",
        "\"value\":\"SILENT\",\"silent\":false",
        "\"value\":\"NONE\",\"silent\":\"true\""
      })
  void rejectsConflictingOrMalformedSilentFlagsBeforeSaving(String consent) {
    assertThatThrownBy(
            () ->
                MAPPER.readValue(
                    """
        {"clientConsent":{"mode":"SUGGESTED",%s}}
        """
                        .formatted(consent),
                    CaseHandoverService.CaseHandoverReason.class))
        .hasRootCauseInstanceOf(BadRequestException.class);
    server.verify();
  }

  @Test
  void legacyAdminEditsOnlyOverrideChangedFieldsWithoutPinningUnrelatedPolicies() {
    var inherited =
        STORED_POLICY.replace(
            "\"mode\":\"SUGGESTED\"", "\"mode\":\"SUGGESTED\",\"inherited\":true");
    givenAllowedSnapshot();
    server
        .expect(requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.GET))
        .andExpect(header("Authorization", "Bearer synthetic-admin-token"))
        .andRespond(withSuccess(inherited, MediaType.APPLICATION_JSON));
    var sentBody = new java.util.concurrent.atomic.AtomicReference<String>();
    server
        .expect(requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.PUT))
        .andExpect(header("Authorization", "Bearer synthetic-admin-token"))
        .andExpect(
            request ->
                sentBody.set(
                    ((org.springframework.mock.http.client.MockClientHttpRequest) request)
                        .getBodyAsString()))
        .andRespond(withSuccess(inherited, MediaType.APPLICATION_JSON));

    var edited =
        MAPPER.readValue(
            """
        {"code":"ADVICE_REQUESTED","label":"Zweitmeinung","enabled":true,"accessAllowed":true,
         "clientConsent":{"value":"SILENT","mode":"SUGGESTED"},"clientConsentRequired":false,
         "approvalRoles":[],"clientNotificationTemplates":{"de":"Einblick für {{duration}}."},
         "explanationLevel":"OPTIONAL","maxAccessDurationMinutes":45}
        """,
            CaseHandoverService.CaseHandoverReason.class);
    caseHandoverService.updateReasonPolicies(7L, List.of(edited));

    server.verify();
    JsonNode body = MAPPER.readTree(sentBody.get());
    assertThat(body.path("policies").isObject()).isTrue();
    assertThat(body.path("policies").size()).isZero();
    var advice =
        body.path("caseHandoverPolicies").path("reasons").path("COUNSELLOR_ASKED_FOR_ADVICE");
    for (String field :
        List.of(
            "labels",
            "clientConsent",
            "clientConsentRequired",
            "approvalRoles",
            "clientNotificationTemplates",
            "explanationLevel",
            "maxAccessDurationMinutes")) {
      assertThat(advice.path(field).path("inherited").asBoolean(true)).as(field).isFalse();
    }
    assertThat(advice.path("enabled").path("inherited").asBoolean(false)).isTrue();
    assertThat(advice.path("accessAllowed").path("inherited").asBoolean(false)).isTrue();
    assertThat(advice.path("clientConsent").path("value").asString()).isEqualTo("NONE");
    assertThat(advice.path("clientConsent").path("silent").asBoolean(false)).isTrue();
    assertThat(advice.path("clientConsentRequired").path("value").asBoolean(true)).isFalse();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void onlyARealChangeToLockedEmptyRolesIsRejected(boolean change) {
    var locked =
        STORED_POLICY.replace(
            "\"value\":[\"CLIENT\"],\"mode\":\"SUGGESTED\"",
            "\"value\":null,\"mode\":\"ENFORCED\",\"inherited\":true");
    givenAllowedSnapshot();
    server
        .expect(requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.GET))
        .andRespond(withSuccess(locked, MediaType.APPLICATION_JSON));
    var edit =
        MAPPER.readValue(
            """
        {"code":"ADVICE_REQUESTED","enabled":true,"accessAllowed":true,
         "clientConsent":"OPT_IN","clientConsentRequired":true,
         "approvalRoles":%s,"maxAccessDurationMinutes":75}
        """
                .formatted(change ? "[\"CLIENT\"]" : "[]"),
            CaseHandoverService.CaseHandoverReason.class);
    if (change) {
      assertThatThrownBy(() -> caseHandoverService.updateReasonPolicies(7L, List.of(edit)))
          .isInstanceOf(ForbiddenException.class);
    } else {
      server
          .expect(requestTo(POLICY_URL))
          .andExpect(method(HttpMethod.PUT))
          .andExpect(
              request -> {
                var body =
                    MAPPER.readTree(
                        ((org.springframework.mock.http.client.MockClientHttpRequest) request)
                            .getBodyAsString());
                var advice =
                    body.path("caseHandoverPolicies")
                        .path("reasons")
                        .path("COUNSELLOR_ASKED_FOR_ADVICE");
                assertThat(advice.path("maxAccessDurationMinutes").path("value").asInt())
                    .isEqualTo(75);
                var roles = advice.path("approvalRoles");
                assertThat(roles.path("inherited").asBoolean(false)).isTrue();
                assertThat(roles.path("mode").asString()).isEqualTo("ENFORCED");
                assertThat(roles.path("value").isArray()).isTrue();
                assertThat(roles.path("value").size()).isZero();
              })
          .andRespond(withSuccess(STORED_POLICY, MediaType.APPLICATION_JSON));
      caseHandoverService.updateReasonPolicies(7L, List.of(edit));
    }
    server.verify();
  }

  @Test
  void legacyWriteCannotTurnLockedConsentIntoASilentGrant() {
    var locked =
        STORED_POLICY.replace("\"mode\":\"SUGGESTED\"", "\"mode\":\"ENFORCED\",\"inherited\":true");
    server
        .expect(requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.GET))
        .andRespond(withSuccess(locked, MediaType.APPLICATION_JSON));
    var edited =
        MAPPER.readValue(
            """
        {"code":"ADVICE_REQUESTED","label":"Rat benötigt","enabled":true,"accessAllowed":true,
         "clientConsent":{"value":"SILENT","mode":"SUGGESTED"},"approvalRoles":[]}
        """,
            CaseHandoverService.CaseHandoverReason.class);

    assertThatThrownBy(() -> caseHandoverService.updateReasonPolicies(7L, List.of(edited)))
        .isInstanceOf(ForbiddenException.class);
    server.verify();
  }

  /** FE#1725 story 30: the platform admin edits a Träger's rules from its centre page. */
  @Test
  void aPlatformAdminWritesTheNamedTraegerWithItsOwnToken() {
    TenantContext.setCurrentTenant(0L);
    server
        .expect(ExpectedCount.once(), requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.GET))
        .andExpect(header("Authorization", "Bearer synthetic-admin-token"))
        .andRespond(withSuccess(STORED_POLICY, MediaType.APPLICATION_JSON));
    var sentBody = new java.util.concurrent.atomic.AtomicReference<String>();
    server
        .expect(requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.PUT))
        .andExpect(header("Authorization", "Bearer synthetic-admin-token"))
        .andExpect(
            request ->
                sentBody.set(
                    ((org.springframework.mock.http.client.MockClientHttpRequest) request)
                        .getBodyAsString()))
        .andRespond(withSuccess(STORED_POLICY, MediaType.APPLICATION_JSON));

    caseHandoverService.updateReasonPolicies(7L, List.of(optOutAdvice()));

    server.verify();
    assertThat(
            MAPPER
                .readTree(sentBody.get())
                .path("caseHandoverPolicies")
                .path("reasons")
                .path("COUNSELLOR_ASKED_FOR_ADVICE")
                .path("clientConsent")
                .path("value")
                .asString())
        .isEqualTo("OPT_OUT");
  }

  @Test
  void aPlatformAdminWithoutANamedTraegerIsToldToNameOneAndNothingIsWritten() {
    TenantContext.setCurrentTenant(0L);

    var reasons = List.of(optOutAdvice());
    assertThatThrownBy(() -> caseHandoverService.updateReasonPolicies(null, reasons))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("tenantId is required");
    assertThatThrownBy(() -> caseHandoverService.listReasonPolicies(null))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("tenantId is required");
    server.verify();
  }

  @Test
  void aTraegerAdminNamingAnotherTraegerIsRefusedBeforeTenantServiceIsCalled() {
    TenantContext.setCurrentTenant(8L);

    var reasons = List.of(optOutAdvice());
    assertThatThrownBy(() -> caseHandoverService.updateReasonPolicies(7L, reasons))
        .isInstanceOf(ForbiddenException.class);
    assertThatThrownBy(() -> caseHandoverService.listReasonPolicies(7L))
        .isInstanceOf(ForbiddenException.class);
    server.verify();
  }

  @Test
  void aTraegerAdminNamingTheirOwnTraegerWritesIt() {
    // TenantContext is 7, as for the existing token-tenant path.
    server
        .expect(ExpectedCount.once(), requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.GET))
        .andRespond(withSuccess(STORED_POLICY, MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.PUT))
        .andExpect(header("Authorization", "Bearer synthetic-admin-token"))
        .andRespond(withSuccess(STORED_POLICY, MediaType.APPLICATION_JSON));

    caseHandoverService.updateReasonPolicies(7L, List.of(optOutAdvice()));

    server.verify();
  }

  @Test
  void aPlatformAdminReadsTheNamedTraegersRules() {
    TenantContext.setCurrentTenant(0L);
    server
        .expect(ExpectedCount.once(), requestTo(POLICY_URL))
        .andExpect(method(HttpMethod.GET))
        .andRespond(withSuccess(STORED_POLICY, MediaType.APPLICATION_JSON));

    var reasons = caseHandoverService.listReasonPolicies(7L);

    server.verify();
    assertThat(reasons)
        .extracting(CaseHandoverService.CaseHandoverReason::getLabel)
        .containsExactly("Rat benötigt");
  }
}
