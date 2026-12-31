package de.caritas.cob.userservice.api.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.anything;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import de.caritas.cob.userservice.api.adapters.keycloak.KeycloakService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.manager.consultingtype.ConsultingTypeManager;
import de.caritas.cob.userservice.api.model.Admin.AdminType;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.EventNotification;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.EventNotificationRepository;
import de.caritas.cob.userservice.api.port.out.IdentityLogin;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserAgencyRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.session.DeletionNoticeService;
import de.caritas.cob.userservice.consultingtypeservice.generated.web.model.ExtendedConsultingTypeResponseDTO;
import de.caritas.cob.userservice.consultingtypeservice.generated.web.model.GroupChatDTO;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * ORISO-Frontend#3066: an advice seeker registered at Träger 41 asks a centre of Träger 42 as well.
 * The new conversation belongs to Träger 42, the person sees both, and nobody else sees more.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("testing")
@TestPropertySource(
    properties = {
      "multitenancy.enabled=true",
      "feature.multitenancy.with.single.domain.enabled=true",
      "feature.demographics.enabled=false",
      "logging.level.root=WARN"
    })
@Import({TenantFixtures.class, IndividualCounsellingDpaGateIT.IncomingIdentityFixture.class})
class AdditionalRequestAtAnotherTenantIT {

  private static final long HOME = 41L;
  private static final long OTHER = 42L;
  private static final long HOME_AGENCY = 410L;
  private static final long OTHER_AGENCY = 420L;
  private static final String ROOM = "!synthetic-other:synthetic.oriso.test";

  @LocalServerPort private int port;
  @Autowired private TenantFixtures fixtures;
  @Autowired private SessionRepository sessions;
  @Autowired private UserRepository users;
  @Autowired private ConsultantRepository consultants;
  @Autowired private UserAgencyRepository memberships;
  @Autowired private EventNotificationRepository notifications;
  @Autowired private DeletionNoticeService deletionNotices;
  @Autowired private PlatformTransactionManager transactions;
  @MockitoSpyBean private ConsultingTypeManager consultingTypes;

  @Autowired
  @Qualifier("restTemplate")
  private RestTemplate transport;

  @MockitoBean private JwtDecoder jwtDecoder;
  @MockitoBean private KeycloakService identity;
  @MockitoBean private MatrixSynapseService matrix;
  private MockRestServiceServer downstream;
  private boolean otherTenantActive = true;

  private User asker;
  private Session homeSession;
  private Long createdSessionId;

  @BeforeEach
  void seed() {
    when(identity.loginService(anyString(), anyString()))
        .thenReturn(new IdentityLogin("synthetic-service-token", 60, 60, "synthetic-refresh"));
    when(matrix.loginUser(anyString(), anyString())).thenReturn("synthetic-matrix-token");
    when(matrix.loginAsUserAccessToken(anyString())).thenReturn("synthetic-matrix-token");
    when(matrix.joinRoom(anyString(), anyString())).thenReturn(true);
    downstream = MockRestServiceServer.bindTo(transport).build();
    downstream
        .expect(ExpectedCount.manyTimes(), anything())
        .andRespond(
            request -> {
              var body = externalAnswer(request.getURI().getPath());
              return (body == null
                      ? withStatus(HttpStatus.NOT_FOUND)
                      : withSuccess(body, MediaType.APPLICATION_JSON))
                  .createResponse(request);
            });
    asker = fixtures.adviceSeeker(HOME);
    asker.setMatrixUserId("@synthetic-asker:synthetic.oriso.test");
    Tenants.in(HOME, () -> users.save(asker));
    homeSession = fixtures.session(asker, HOME_AGENCY, null);
  }

  @AfterEach
  void cleanUp() {
    Tenants.acrossAll(
        () -> {
          notifications.deleteByRecipientUserId(asker.getUserId());
          if (createdSessionId != null) sessions.deleteById(createdSessionId);
        });
    fixtures.removeAll();
    TenantContext.clear();
    downstream.reset();
  }

  private String externalAnswer(String path) {
    if (path.endsWith("/agencies/410")) return agency(HOME_AGENCY, HOME);
    if (path.endsWith("/agencies/420")) return agency(OTHER_AGENCY, OTHER);
    if (path.endsWith("/agencies/410,420") || path.endsWith("/agencies/420,410")) {
      return "[" + agencyObject(HOME_AGENCY, HOME) + "," + agencyObject(OTHER_AGENCY, OTHER) + "]";
    }
    if (path.endsWith("/consultingtypes/1/extended")) {
      return "{\"id\":1,\"registration\":{},\"groupChat\":{\"isGroupChat\":false}}";
    }
    if (path.equals("/tenant/public/single") || path.equals("/tenant/public/id/41")) {
      return "{\"id\":41,\"subdomain\":\"synthetic41\",\"active\":true}";
    }
    if (path.equals("/tenant/public/id/42")) {
      return "{\"id\":42,\"subdomain\":\"synthetic42\",\"active\":" + otherTenantActive + "}";
    }
    if (path.matches("/tenantadmin/4[12]/dpa/gate")) {
      return "{\"dpaPublished\":true,\"dpaSigned\":true}";
    }
    return null;
  }

  private static String agency(long id, long tenant) {
    return "[" + agencyObject(id, tenant) + "]";
  }

  private static String agencyObject(long id, long tenant) {
    return "{\"id\":"
        + id
        + ",\"tenantId\":"
        + tenant
        + ",\"consultingType\":1,\"teamAgency\":false,\"topicIds\":[],\"name\":\"Centre "
        + id
        + "\"}";
  }

  @Test
  void theNewConversationBelongsToTheTenantOfTheChosenCentre() throws Exception {
    requestAtOtherTenant();

    var stored = Tenants.acrossAll(() -> sessions.findById(createdSessionId)).orElseThrow();
    assertThat(stored.getTenantId()).isEqualTo(OTHER);
    assertThat(stored.getAgencyId()).isEqualTo(OTHER_AGENCY);
    // The account itself stays where the person registered.
    var account = Tenants.acrossAll(() -> users.findByUserIdAndDeleteDateIsNull(asker.getUserId()));
    assertThat(account.orElseThrow().getTenantId()).isEqualTo(HOME);
  }

  @Test
  void aRequestInTheOwnTenantStaysThere() throws Exception {
    signIn(asker.getUserId(), asker.getUsername(), HOME, "user");
    createdSessionId = created(send("POST", "/users/askers/session/new", request(HOME_AGENCY)));

    var stored = Tenants.acrossAll(() -> sessions.findById(createdSessionId)).orElseThrow();
    assertThat(stored.getTenantId()).isEqualTo(HOME);
  }

  @Test
  void aPausedTenantTakesNoNewRequest() throws Exception {
    otherTenantActive = false;
    signIn(asker.getUserId(), asker.getUsername(), HOME, "user");

    var refused = send("POST", "/users/askers/session/new", request(OTHER_AGENCY));

    assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
    assertThat(Tenants.acrossAll(() -> sessions.findByUserUserId(asker.getUserId()))).hasSize(1);
  }

  @Test
  void theAdviceSeekerListsAndOpensTheOwnConversationsOfBothTenants() throws Exception {
    requestAtOtherTenant();

    assertThat(listedSessionIds("/users/sessions/askers"))
        .containsExactlyInAnyOrder(homeSession.getId(), createdSessionId);
    assertThat(listedSessionIds("/users/sessions/room/" + createdSessionId))
        .containsExactly(createdSessionId);
    assertThat(
            send("GET", "/users/sessions/" + createdSessionId + "/enquiry/permission", "")
                .statusCode())
        .isEqualTo(204);
  }

  @Test
  void theAdviceSeekerReadsTheNameOfTheOtherTenantsCounsellor() throws Exception {
    requestAtOtherTenant();
    var counsellor = assignCounsellorOf(OTHER);

    for (var path : List.of("/users/sessions/askers", "/users/sessions/room?roomIds=" + ROOM)) {
      var shown = listedCounsellor(path);

      assertShownByDisplayNameOnly(shown, counsellor);
    }
  }

  @Test
  void withoutADisplayNameTheOtherTenantsCounsellorStaysUnnamed() throws Exception {
    requestAtOtherTenant();
    var counsellor = assignCounsellorOf(OTHER);

    // The login under the look of a display name is a login too.
    for (var none : Arrays.asList(null, " ", counsellor.getUsername().toUpperCase())) {
      counsellor.setDisplayName(none);
      Tenants.acrossAll(() -> consultants.save(counsellor));

      var shown = listedCounsellor("/users/sessions/askers");

      assertThat(shown.path("consultantId").asString()).isEqualTo(counsellor.getId());
      assertThat(shown.path("displayName").isNull()).as("display name '%s'", none).isTrue();
      assertThat(shown.path("username").isNull()).isTrue();
    }
  }

  /** A guest who has not kept the account holds the same role as a registered person. */
  @Test
  void anUnconvertedGuestReadsNoLoginOfTheOtherTenantsCounsellor() throws Exception {
    requestAtOtherTenant();
    makeLiveChat(homeSession.getId());
    var counsellor = assignCounsellorOf(OTHER);

    for (var path : List.of("/users/sessions/askers", "/users/sessions/room?roomIds=" + ROOM)) {
      assertShownByDisplayNameOnly(listedCounsellor(path), counsellor);
    }
  }

  @Test
  void aGuestsOwnLiveChatAtTheOtherTenantCarriesNoLogin() throws Exception {
    requestAtOtherTenant();
    makeLiveChat(createdSessionId);
    var counsellor = assignCounsellorOf(OTHER);

    for (var path : List.of("/users/sessions/askers", "/users/sessions/room?roomIds=" + ROOM)) {
      assertShownByDisplayNameOnly(listedCounsellor(path), counsellor);
    }
  }

  private static void assertShownByDisplayNameOnly(JsonNode shown, Consultant counsellor) {
    assertThat(shown.path("displayName").asString())
        .isEqualTo("Counsellor of " + counsellor.getTenantId());
    assertThat(shown.hasNonNull("username")).as(shown.toString()).isFalse();
    assertThat(shown.toString())
        .doesNotContain(counsellor.getUsername())
        .doesNotContain(counsellor.getLastName())
        .doesNotContain(counsellor.getEmail());
  }

  /** As a live chat is stored: see {@code AnonymousSessionRegistration}. */
  private void makeLiveChat(Long sessionId) {
    Tenants.acrossAll(
        () -> {
          var session = sessions.findById(sessionId).orElseThrow();
          session.setRegistrationType(RegistrationType.ANONYMOUS);
          session.setPostcode("00000");
          sessions.save(session);
        });
  }

  /** The conversation is the seeker's own, but its counsellor works for a Träger of neither. */
  @Test
  void aCounsellorFromOutsideTheConversationsTenantStaysUnnamed() throws Exception {
    requestAtOtherTenant();
    var counsellor = assignCounsellorOf(43L);

    var shown = listedCounsellor("/users/sessions/askers");

    assertThat(shown.path("consultantId").asString()).isEqualTo(counsellor.getId());
    assertThat(shown.path("username").isNull()).isTrue();
    assertThat(shown.path("displayName").isNull()).isTrue();
  }

  private Consultant assignCounsellorOf(long tenant) {
    var counsellor = fixtures.consultant(tenant, OTHER_AGENCY);
    Tenants.acrossAll(
        () -> {
          counsellor.setDisplayName("Counsellor of " + tenant);
          consultants.save(counsellor);
          var session = sessions.findById(createdSessionId).orElseThrow();
          session.setMatrixRoomId(ROOM);
          session.setConsultant(counsellor);
          session.setStatus(SessionStatus.IN_PROGRESS);
          sessions.save(session);
        });
    return counsellor;
  }

  /** The counsellor shown for the conversation at the other tenant. */
  private JsonNode listedCounsellor(String path) throws Exception {
    var answer = send("GET", path, "");
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
    return JsonMapper.shared()
        .readTree(answer.body())
        .path("sessions")
        .valueStream()
        .filter(row -> row.path("session").path("id").asLong() == createdSessionId)
        .findFirst()
        .orElseThrow()
        .path("consultant");
  }

  @Test
  void anotherAdviceSeekerSeesNeither() throws Exception {
    requestAtOtherTenant();
    for (long tenant : List.of(HOME, OTHER)) {
      var stranger = fixtures.adviceSeeker(tenant);
      signIn(stranger.getUserId(), stranger.getUsername(), tenant, "user");

      assertThat(listedSessionIds("/users/sessions/askers")).isEmpty();
      assertThat(listedSessionIds("/users/sessions/room/" + createdSessionId)).isEmpty();
      assertThat(
              send("GET", "/users/sessions/" + createdSessionId + "/enquiry/permission", "")
                  .statusCode())
          .isEqualTo(400);
    }
  }

  @Test
  void eachTenantsCounsellorsReachOnlyTheirOwnConversation() throws Exception {
    requestAtOtherTenant();
    makeOpenEnquiry(createdSessionId);
    makeOpenEnquiry(homeSession.getId());

    var counsellor = fixtures.consultant(OTHER, OTHER_AGENCY);
    signInAs(counsellor);
    assertThat(openEnquiries()).containsExactly(createdSessionId);
    Tenants.acrossAll(
        () -> {
          var accepted = sessions.findById(createdSessionId).orElseThrow();
          accepted.setConsultant(counsellor);
          accepted.setStatus(SessionStatus.IN_PROGRESS);
          sessions.save(accepted);
        });
    assertThat(send("GET", "/users/consultants/sessions/" + createdSessionId, "").statusCode())
        .isEqualTo(200);
    assertThat(send("GET", "/users/consultants/sessions/" + homeSession.getId(), "").statusCode())
        .isEqualTo(404);

    signInAs(fixtures.consultant(HOME, HOME_AGENCY));
    assertThat(openEnquiries()).containsExactly(homeSession.getId());
    assertThat(send("GET", "/users/consultants/sessions/" + createdSessionId, "").statusCode())
        .isEqualTo(404);
  }

  /** The widening is for the person's own rows and must not follow the person's id elsewhere. */
  @Test
  void adminsOfEachTenantReadOnlyTheirOwnTenantsConversation() throws Exception {
    requestAtOtherTenant();
    for (long tenant : List.of(HOME, OTHER)) {
      var admin = fixtures.admin(tenant, AdminType.TENANT);
      signIn(admin.getId(), admin.getUsername(), tenant, "single-tenant-admin", "user-admin");

      var answer =
          send("GET", "/useradmin/sessions?page=1&perPage=50&asker=" + asker.getUserId(), "");

      var visible = tenant == HOME ? homeSession.getId() : createdSessionId;
      assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
      var ids =
          JsonMapper.shared()
              .readTree(answer.body())
              .path("_embedded")
              .valueStream()
              .map(row -> row.path("id").asLong())
              .toList();
      assertThat(ids).as(answer.body()).containsExactly(visible);
    }
  }

  /**
   * Someone who also counsels or administers keeps the strict boundary, own conversation or not.
   */
  @ParameterizedTest
  @ValueSource(strings = {"consultant", "restricted-agency-admin", "single-tenant-admin"})
  void anAccountWithAnyStaffRoleGetsNoWiderView(String staffRole) throws Exception {
    requestAtOtherTenant();
    var counsellor = fixtures.consultant(OTHER, OTHER_AGENCY);
    Tenants.acrossAll(
        () -> {
          var session = sessions.findById(createdSessionId).orElseThrow();
          session.setMatrixRoomId(ROOM);
          session.setConsultant(counsellor);
          session.setStatus(SessionStatus.IN_PROGRESS);
          sessions.save(session);
        });
    signIn(asker.getUserId(), asker.getUsername(), HOME, "user", staffRole);

    assertThat(
            send("GET", "/users/sessions/" + createdSessionId + "/enquiry/permission", "")
                .statusCode())
        .isEqualTo(400);
    assertThat(
            send("GET", "/users/sessions/" + createdSessionId + "/appointments", "").statusCode())
        .isEqualTo(404);
    // The guards of calls and message events look the conversation up by its room.
    assertThat(roomSeenBy("user")).isPresent();
    assertThat(roomSeenBy("user", staffRole)).isEmpty();
    assertThatAnnouncingReachesNobody("$staff");
  }

  /**
   * Product decision of 31 December 2026: such an account could neither find nor write in the new
   * conversation, so the request is refused before anything is stored. A platform admin acts in the
   * technical tenant (0), where the filter is off.
   */
  @ParameterizedTest
  @CsvSource({
    "consultant,41",
    "restricted-agency-admin,41",
    "single-tenant-admin,41",
    "agency-admin tenant-admin,0"
  })
  void anAccountWithAnyStaffRoleSendsRequestsOnlyInItsOwnTenant(String staffRoles, long actingIn)
      throws Exception {
    var roles = ("user " + staffRoles).split(" ");
    for (var isGroupChat : List.of(false, true)) {
      useGroupChatConsultingType(isGroupChat);
      for (var endpoint : List.of("session", "consultingType")) {
        var path = "/users/askers/" + endpoint + "/new";
        var person = fixtures.adviceSeeker(HOME);
        signIn(person.getUserId(), person.getUsername(), actingIn, roles);
        try {
          var refused = send("POST", path, request(OTHER_AGENCY));
          assertThat(refused.statusCode()).as(path + refused.body()).isEqualTo(403);
          assertThatNothingIsStoredFor(person);

          // The same call at the own centre passes, so the refusal above is about the tenant.
          created(send("POST", path, request(HOME_AGENCY)));
          assertThat(Tenants.acrossAll(() -> memberships.findByUser(person)))
              .hasSize(isGroupChat ? 1 : 0);
        } finally {
          removeRequestsOf(person);
        }
      }
    }
  }

  /** Where the account belongs is unknown, so the centre cannot be shown to be its own. */
  @Test
  void aPlatformAdminsAccountWithoutATenantSendsNoRequestToAnotherTenant() throws Exception {
    var person = fixtures.adviceSeeker(HOME);
    person.setTenantId(null);
    Tenants.acrossAll(() -> users.save(person));
    assertThat(Tenants.acrossAll(() -> users.findById(person.getUserId())).orElseThrow())
        .extracting(User::getTenantId)
        .isNull();
    signIn(person.getUserId(), person.getUsername(), 0L, "user", "agency-admin", "tenant-admin");
    try {
      var refused = send("POST", "/users/askers/session/new", request(OTHER_AGENCY));

      assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
      assertThatNothingIsStoredFor(person);
    } finally {
      removeRequestsOf(person);
    }
  }

  /** A group chat type stores the membership before the conversation; a refusal leaves neither. */
  @Test
  void aRefusedGroupChatRequestLeavesNoMembership() throws Exception {
    useGroupChatConsultingType(true);
    otherTenantActive = false;
    var person = fixtures.adviceSeeker(HOME);
    signIn(person.getUserId(), person.getUsername(), HOME, "user");
    try {
      var refused = send("POST", "/users/askers/session/new", request(OTHER_AGENCY));

      assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
      assertThatNothingIsStoredFor(person);
    } finally {
      removeRequestsOf(person);
    }
  }

  /** The shared test configuration answers consulting types itself, always without group chat. */
  private void useGroupChatConsultingType(boolean isGroupChat) {
    doAnswer(
            call -> {
              var type = (ExtendedConsultingTypeResponseDTO) call.callRealMethod();
              return type.groupChat(new GroupChatDTO().isGroupChat(isGroupChat));
            })
        .when(consultingTypes)
        .getConsultingTypeSettings(anyString());
  }

  private void assertThatNothingIsStoredFor(User person) {
    Tenants.acrossAll(
        () -> {
          assertThat(sessions.findByUserUserId(person.getUserId())).isEmpty();
          assertThat(memberships.findByUser(person)).isEmpty();
        });
  }

  private void removeRequestsOf(User person) {
    Tenants.acrossAll(
        () -> {
          memberships.deleteAll(memberships.findByUser(person));
          sessions
              .findByUserUserId(person.getUserId())
              .forEach(session -> sessions.deleteById(session.getId()));
        });
  }

  /** The account goes with all its chats, so the counsellors of both Träger are told. */
  @Test
  void anAccountDeletionIsAnnouncedToTheCounsellorsOfBothTenants() throws Exception {
    requestAtOtherTenant();
    var homeCounsellor = fixtures.consultant(HOME, HOME_AGENCY);
    var otherCounsellor = fixtures.consultant(OTHER, OTHER_AGENCY);
    Tenants.acrossAll(
        () -> {
          assign(homeSession.getId(), homeCounsellor);
          assign(createdSessionId, otherCounsellor);
        });
    asker.setDeletionReadOnlyUntil(LocalDateTime.now().plusDays(2));

    try {
      // After the commit of the admin's transaction, as in AskerUserAdminFacade.
      Tenants.in(
          HOME,
          () ->
              new TransactionTemplate(transactions)
                  .executeWithoutResult(
                      status -> {
                        sessions.findById(homeSession.getId()).orElseThrow();
                        deletionNotices.accountDeletionScheduled(asker);
                      }));

      assertThat(deletionNoticeTenants(homeCounsellor)).containsExactly(HOME);
      assertThat(deletionNoticeTenants(otherCounsellor)).containsExactly(OTHER);

      Tenants.in(HOME, () -> deletionNotices.accountDeletionCancelled(asker));

      assertThat(deletionNoticeTenants(homeCounsellor)).isEmpty();
      assertThat(deletionNoticeTenants(otherCounsellor)).isEmpty();
    } finally {
      Tenants.acrossAll(
          () -> {
            assign(homeSession.getId(), null);
            assign(createdSessionId, null);
            notifications.deleteByRecipientUserId(homeCounsellor.getId());
            notifications.deleteByRecipientUserId(otherCounsellor.getId());
          });
    }
  }

  /** The lookup as the person's own request runs it: in their Träger and with their token. */
  private Optional<Session> roomSeenBy(String... roles) {
    var token = token(asker.getUserId(), asker.getUsername(), HOME, roles);
    SecurityContextHolder.getContext()
        .setAuthentication(new JwtAuthenticationToken(token, List.of()));
    try {
      return Tenants.in(HOME, () -> sessions.findByMatrixRoomId(ROOM));
    } finally {
      SecurityContextHolder.clearContext();
    }
  }

  private void assign(Long sessionId, Consultant counsellor) {
    var session = sessions.findById(sessionId).orElseThrow();
    session.setConsultant(counsellor);
    session.setStatus(SessionStatus.IN_PROGRESS);
    sessions.save(session);
  }

  private List<Long> deletionNoticeTenants(Consultant recipient) {
    return storedNotifications().stream()
        .filter(notice -> recipient.getId().equals(notice.getRecipientUserId()))
        .map(EventNotification::getTenantId)
        .toList();
  }

  /** Settings, counsellors and mails of a conversation are those of its Träger. */
  @Test
  void theAdviceSeekerUsesTheOtherConversationAsAnyOtherOne() throws Exception {
    requestAtOtherTenant();
    var preference = "/users/sessions/" + createdSessionId + "/case-handover/consent-preference";

    var changed = send("PUT", preference, "{\"alwaysAskBeforeAdditionalAccess\":true}");

    assertThat(changed.statusCode()).as(changed.body()).isEqualTo(200);
    assertThat(send("GET", preference, "").body()).contains("true");
    assertThat(
            send("GET", "/users/sessions/" + createdSessionId + "/appointments", "").statusCode())
        .isEqualTo(200);

    var stranger = fixtures.adviceSeeker(HOME);
    signIn(stranger.getUserId(), stranger.getUsername(), HOME, "user");
    assertThat(send("GET", preference, "").statusCode()).isEqualTo(404);
    assertThat(
            send("GET", "/users/sessions/" + createdSessionId + "/appointments", "").statusCode())
        .isEqualTo(404);
  }

  @Test
  void theAdviceSeekerReadsTheNotificationsOfTheOtherTenantsConversation() throws Exception {
    requestAtOtherTenant();
    var notice =
        Tenants.in(
            OTHER,
            () ->
                notifications.save(
                    EventNotification.builder()
                        .recipientUserId(asker.getUserId())
                        .eventType("message.new")
                        .category("message")
                        .title("Synthetic")
                        .sourceSessionId(createdSessionId)
                        .tenantId(OTHER)
                        .createDate(LocalDateTime.now())
                        .build()));

    var feed = send("GET", "/users/event-notifications?page=0&perPage=50", "");

    assertThat(feed.statusCode()).as(feed.body()).isEqualTo(200);
    assertThat(feed.body()).contains("\"id\":" + notice.getId());
  }

  @Test
  void onlyTheOwnerAnnouncesAMessageInTheOtherTenantsConversation() throws Exception {
    requestAtOtherTenant();
    var counsellor = fixtures.consultant(OTHER, OTHER_AGENCY);
    Tenants.acrossAll(
        () -> {
          var session = sessions.findById(createdSessionId).orElseThrow();
          session.setMatrixRoomId(ROOM);
          session.setConsultant(counsellor);
          session.setStatus(SessionStatus.IN_PROGRESS);
          sessions.save(session);
        });

    var announced = announce("$owner");

    assertThat(announced.statusCode()).isEqualTo(204);
    assertThat(announced.notified())
        .singleElement()
        .satisfies(
            notice -> {
              assertThat(notice.getRecipientUserId()).isEqualTo(counsellor.getId());
              assertThat(notice.getSourceSessionId()).isEqualTo(createdSessionId);
              assertThat(notice.getTenantId()).isEqualTo(OTHER);
            });

    signInAs(fixtures.consultant(HOME, HOME_AGENCY));
    assertThatAnnouncingReachesNobody("$first-tenant");
    var stranger = fixtures.adviceSeeker(HOME);
    signIn(stranger.getUserId(), stranger.getUsername(), HOME, "user");
    assertThatAnnouncingReachesNobody("$stranger");
  }

  @Test
  void theCounsellorOfTheOtherTenantRestoresTheArchivedConversation() throws Exception {
    requestAtOtherTenant();
    var counsellor = fixtures.consultant(OTHER, OTHER_AGENCY);
    Tenants.acrossAll(
        () -> {
          var session = sessions.findById(createdSessionId).orElseThrow();
          session.setMatrixRoomId(ROOM);
          session.setConsultant(counsellor);
          session.setStatus(SessionStatus.IN_ARCHIVE);
          sessions.save(session);
        });
    signInAs(fixtures.consultant(HOME, HOME_AGENCY));
    assertThat(send("PUT", "/users/sessions/" + createdSessionId + "/dearchive", "").statusCode())
        .isEqualTo(404);

    signInAs(counsellor);
    var restored = send("PUT", "/users/sessions/" + createdSessionId + "/dearchive", "");

    assertThat(restored.statusCode()).as(restored.headers() + restored.body()).isEqualTo(200);
    var stored = Tenants.acrossAll(() -> sessions.findById(createdSessionId)).orElseThrow();
    assertThat(stored.getStatus()).isEqualTo(SessionStatus.IN_PROGRESS);
  }

  private record Announcement(int statusCode, List<EventNotification> notified) {}

  /** What the caller's message in the other tenant's room answers, and whom it notifies. */
  private Announcement announce(String eventId) throws Exception {
    var before = storedNotifications().stream().map(EventNotification::getId).toList();
    var answer =
        send(
            "POST",
            "/users/event-notifications/message-events",
            "{\"roomId\":\"" + ROOM + "\",\"matrixEventId\":\"" + eventId + "\"}");
    return new Announcement(
        answer.statusCode(),
        storedNotifications().stream().filter(row -> !before.contains(row.getId())).toList());
  }

  /**
   * The room is unknown to a caller who may not see its conversation, and an unknown room is
   * answered like any other, so the answer does not tell that the conversation exists.
   */
  private void assertThatAnnouncingReachesNobody(String eventId) throws Exception {
    var ignored = announce(eventId);

    assertThat(ignored.statusCode()).isEqualTo(204);
    assertThat(ignored.notified()).isEmpty();
  }

  private List<EventNotification> storedNotifications() {
    return Tenants.acrossAll(
        () -> StreamSupport.stream(notifications.findAll().spliterator(), false).toList());
  }

  private void requestAtOtherTenant() throws Exception {
    signIn(asker.getUserId(), asker.getUsername(), HOME, "user");
    createdSessionId = created(send("POST", "/users/askers/session/new", request(OTHER_AGENCY)));
  }

  private static String request(long agencyId) {
    return "{\"postcode\":\"12345\",\"agencyId\":" + agencyId + ",\"consultingType\":\"1\"}";
  }

  private static Long created(HttpResponse<String> answer) {
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(201);
    return JsonMapper.shared().readTree(answer.body()).path("sessionId").asLong();
  }

  /** The person has written: the enquiry waits in the centre's queue. */
  private void makeOpenEnquiry(Long sessionId) {
    Tenants.acrossAll(
        () -> {
          var session = sessions.findById(sessionId).orElseThrow();
          session.setStatus(SessionStatus.NEW);
          session.setEnquiryMessageDate(LocalDateTime.now());
          if (sessionId.equals(createdSessionId)) session.setMatrixRoomId(ROOM);
          sessions.save(session);
        });
  }

  private List<Long> openEnquiries() throws Exception {
    return listedSessionIds("/users/sessions/consultants?status=1&offset=0&count=100&filter=all");
  }

  private List<Long> listedSessionIds(String path) throws Exception {
    var answer = send("GET", path, "");
    if (answer.statusCode() == 204) return List.of();
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
    return JsonMapper.shared()
        .readTree(answer.body())
        .path("sessions")
        .valueStream()
        .map(row -> row.path("session").path("id").asLong())
        .toList();
  }

  private void signInAs(Consultant consultant) {
    signIn(consultant.getId(), consultant.getUsername(), consultant.getTenantId(), "consultant");
  }

  private void signIn(String id, String username, long tenant, String... roles) {
    when(jwtDecoder.decode("synthetic-token")).thenReturn(token(id, username, tenant, roles));
  }

  private static Jwt token(String id, String username, long tenant, String... roles) {
    return Jwt.withTokenValue("synthetic-token")
        .header("alg", "none")
        .subject(id)
        .claim("username", username)
        .claim("tenantId", tenant)
        .claim("realm_access", Map.of("roles", List.of(roles)))
        .build();
  }

  private HttpResponse<String> send(String method, String path, String body) throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Authorization", "Bearer synthetic-token")
            .header("Cookie", "CSRF-TOKEN=test")
            .header("X-CSRF-Token", "test")
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString(body))
            .build();
    return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
  }
}
