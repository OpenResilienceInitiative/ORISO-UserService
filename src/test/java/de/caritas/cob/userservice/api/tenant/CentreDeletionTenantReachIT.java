package de.caritas.cob.userservice.api.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.anything;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import de.caritas.cob.userservice.api.adapters.keycloak.KeycloakService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomPurgeOutcome;
import de.caritas.cob.userservice.api.admin.service.asker.GroupChatSystemAccounts;
import de.caritas.cob.userservice.api.model.Admin.AdminType;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatAgency;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserAgency;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.IdentityLogin;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserAgencyRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * ORISO-Frontend#3066: deleting a Beratungsstelle reaches the advice seekers of other Träger who
 * are counselled there, but only while AgencyService confirms whose Beratungsstelle it is. {@code
 * AdminScope} admits one AgencyService does not return; that one may be another Träger's.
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
class CentreDeletionTenantReachIT {

  private static final long HOME = 41L;
  private static final long OTHER = 42L;
  private static final long CENTRE = 777L;
  private static final long ANOTHER_CENTRE = 778L;
  private static final String DELETION = "/useradmin/agencies/" + CENTRE + "/deletion";
  private static final String GROUP_ROOM = "!group-of-another-tenant:synthetic.oriso.test";

  @LocalServerPort private int port;
  @Autowired private TenantFixtures fixtures;
  @Autowired private SessionRepository sessions;
  @Autowired private UserRepository users;
  @Autowired private UserAgencyRepository memberships;
  @Autowired private ChatRepository chats;
  @Autowired private ChatAgencyRepository chatCentres;

  @Autowired
  @Qualifier("restTemplate")
  private RestTemplate transport;

  @MockitoBean private JwtDecoder jwtDecoder;
  @MockitoBean private KeycloakService identity;
  @MockitoBean private MatrixSynapseService matrix;
  private MockRestServiceServer downstream;
  private String centreInAgencyService;
  private final List<Long> createdMemberships = new ArrayList<>();
  private final List<Long> createdGroups = new ArrayList<>();
  private final List<String> createdSystemUsers = new ArrayList<>();

  @BeforeEach
  void seed() {
    when(identity.loginService(anyString(), anyString()))
        .thenReturn(new IdentityLogin("synthetic-service-token", 60, 60, "synthetic-refresh"));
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
  }

  @AfterEach
  void cleanUp() {
    Tenants.acrossAll(() -> createdMemberships.forEach(memberships::deleteById));
    Tenants.acrossAll(
        () ->
            createdGroups.forEach(
                group -> {
                  chatCentres.deleteAll(chatCentres.findByChat_Id(group));
                  chats.deleteById(group);
                }));
    fixtures.removeAll();
    Tenants.acrossAll(() -> createdSystemUsers.forEach(users::deleteById));
    TenantContext.clear();
    downstream.reset();
  }

  @Test
  void anUnknownCentreLeavesTheAdviceSeekersOfAnotherTenantAlone() throws Exception {
    centreIsUnknown();
    var theirs = fixtures.adviceSeeker(OTHER);
    var theirSession = fixtures.session(theirs, CENTRE, null);
    var theirMembership = membership(theirs);
    var theirSessionForHome = fixtures.sessionIn(HOME, theirs, CENTRE, null);
    signInAsTenantAdmin();

    deleteAsPreviewed(0, 0);

    assertThat(stored(theirSession).getDeleteDate()).isNull();
    assertThat(stored(theirSessionForHome).getDeleteDate()).isNull();
    assertThat(stored(theirs).getDeleteDate()).isNull();
    assertThat(isStored(theirMembership)).isTrue();
  }

  @Test
  void anUnknownCentreStillGoesWithTheOwnAdviceSeekers() throws Exception {
    centreIsUnknown();
    var own = fixtures.adviceSeeker(HOME);
    fixtures.session(own, CENTRE, null);
    signInAsTenantAdmin();

    deleteAsPreviewed(1, 0);

    assertThat(stored(own).getDeleteDate()).isNotNull();
  }

  @Test
  void anUnknownCentreKeepsTheOwnAdviceSeekerCounselledThereByAnotherTenant() throws Exception {
    centreIsUnknown();
    var own = fixtures.adviceSeeker(HOME);
    var ownSession = fixtures.session(own, CENTRE, null);
    var theirSession = fixtures.sessionIn(OTHER, own, CENTRE, null);
    var membership = membership(own);
    signInAsTenantAdmin();

    deleteAsPreviewed(0, 1);

    assertThat(stored(theirSession).getDeleteDate()).isNull();
    assertThat(stored(own).getDeleteDate()).isNull();
    assertThat(isStored(membership)).isTrue();
    assertThat(stored(ownSession).getDeleteDate()).isNotNull();
  }

  @Test
  void anUnknownCentreKeepsTheOwnAdviceSeekerCounselledElsewhereByAnotherTenant() throws Exception {
    centreIsUnknown();
    var own = fixtures.adviceSeeker(HOME);
    var ownSession = fixtures.session(own, CENTRE, null);
    var theirSession = fixtures.sessionIn(OTHER, own, ANOTHER_CENTRE, null);
    signInAsTenantAdmin();

    deleteAsPreviewed(0, 1);

    assertThat(stored(theirSession).getDeleteDate()).isNull();
    assertThat(stored(own).getDeleteDate()).isNull();
    assertThat(stored(ownSession).getDeleteDate()).isNotNull();
  }

  @Test
  void aCentreOfAnotherTenantIsRefused() throws Exception {
    centreBelongsTo(OTHER);
    var theirSession = fixtures.session(fixtures.adviceSeeker(OTHER), CENTRE, null);
    signInAsTenantAdmin();

    assertThat(send("GET").statusCode()).isEqualTo(403);
    assertThat(send("POST").statusCode()).isEqualTo(403);
    assertThat(stored(theirSession).getDeleteDate()).isNull();
  }

  @Test
  void theOwnCentreGoesWithTheConversationsOfAdviceSeekersOfAnotherTenant() throws Exception {
    centreBelongsTo(HOME);
    signInAsTenantAdmin();

    assertThatTheirAccountStaysAndTheConversationHereGoes();
  }

  @Test
  void aPlatformAdminReachesTheSameAsTheTenantOfTheCentre() throws Exception {
    centreBelongsTo(HOME);
    signInAsPlatformAdmin();

    assertThatTheirAccountStaysAndTheConversationHereGoes();
  }

  @Test
  void aPlatformAdminDeletesNobodyWhileTheCentreIsUnknown() throws Exception {
    centreIsUnknown();
    var theirs = fixtures.adviceSeeker(OTHER);
    var theirSession = fixtures.session(theirs, CENTRE, null);
    signInAsPlatformAdmin();

    var result = body(send("POST"));

    assertThat(result.get("complete").asBoolean()).isFalse();
    assertThat(result.get("failures").get(0).get("reason").asString())
        .isEqualTo("NotFoundException");
    assertThat(stored(theirSession).getDeleteDate()).isNull();
    assertThat(stored(theirs).getDeleteDate()).isNull();
  }

  /** Nothing would delete the session later: its group and its room are gone. */
  @Test
  void aGroupOfTheOwnCentreGoesWithItsTechnicalSessionOfAnotherTenant() throws Exception {
    centreBelongsTo(HOME);
    when(matrix.purgeRoomOrConfirmGone(GROUP_ROOM)).thenReturn(RoomPurgeOutcome.PURGED);
    var theirCounsellor = fixtures.consultant(OTHER);
    var group = groupAtTheCentre(theirCounsellor);
    var technical = technicalSession(theirCounsellor);
    signInAsTenantAdmin();

    var result = body(send("POST"));

    assertThat(result.get("complete").asBoolean()).as(result.toString()).isTrue();
    assertThat(Tenants.<Boolean>acrossAll(() -> chats.existsById(group))).isFalse();
    assertThat(Tenants.<Boolean>acrossAll(() -> sessions.existsById(technical))).isFalse();
  }

  private void assertThatTheirAccountStaysAndTheConversationHereGoes() throws Exception {
    var theirs = fixtures.adviceSeeker(OTHER);
    var sessionHere = fixtures.sessionIn(HOME, theirs, CENTRE, null);
    var membershipHere = membership(theirs);

    deleteAsPreviewed(0, 1);

    assertThat(stored(sessionHere).getDeleteDate()).isNotNull();
    assertThat(isStored(membershipHere)).isFalse();
    assertThat(stored(theirs).getDeleteDate()).isNull();
  }

  /** The admin confirms what the preview says, so the cascade must do exactly that. */
  private void deleteAsPreviewed(long adviceSeekers, long keptSessions) throws Exception {
    var preview = body(send("GET"));
    var result = body(send("POST"));

    assertThat(adviceSeekerCounts(result))
        .as("cascade: " + result)
        .containsExactly(adviceSeekers, keptSessions);
    assertThat(adviceSeekerCounts(preview))
        .as("preview: " + preview)
        .isEqualTo(adviceSeekerCounts(result));
    assertThat(result.get("complete").asBoolean()).as(result.toString()).isTrue();
  }

  private static List<Long> adviceSeekerCounts(JsonNode answer) {
    return List.of(
        answer.get("adviceSeekers").asLong(), answer.get("keptAdviceSeekerSessions").asLong());
  }

  private void centreIsUnknown() {
    centreInAgencyService = "[]";
  }

  private void centreBelongsTo(long tenant) {
    centreInAgencyService =
        "[{\"id\":"
            + CENTRE
            + ",\"tenantId\":"
            + tenant
            + ",\"consultingType\":1,\"teamAgency\":false,\"topicIds\":[],\"name\":\"Centre\"}]";
  }

  private String externalAnswer(String path) {
    if (path.endsWith("/agencies/" + CENTRE)) return centreInAgencyService;
    if (path.equals("/tenant/public/single") || path.matches("/tenant/public/id/(0|41)")) {
      return "{\"id\":41,\"subdomain\":\"synthetic41\",\"active\":true}";
    }
    return null;
  }

  private UserAgency membership(User adviceSeeker) {
    return Tenants.in(
        adviceSeeker.getTenantId(),
        () -> {
          var saved = memberships.save(new UserAgency(adviceSeeker, CENTRE));
          createdMemberships.add(saved.getId());
          return saved;
        });
  }

  private Long groupAtTheCentre(Consultant owner) {
    return Tenants.in(
        owner.getTenantId(),
        () -> {
          var now = LocalDateTime.now();
          var group =
              chats.save(
                  Chat.builder()
                      .topic("Synthetic circle")
                      .consultingTypeId(1)
                      .initialStartDate(now.plusDays(1))
                      .startDate(now.plusDays(1))
                      .duration(60)
                      .conversationType(ConversationType.SELF_HELP)
                      .chatOwner(owner)
                      .matrixRoomId(GROUP_ROOM)
                      .createDate(now)
                      .updateDate(now)
                      .build());
          createdGroups.add(group.getId());
          chatCentres.save(new ChatAgency(group, CENTRE));
          return group.getId();
        });
  }

  private Long technicalSession(Consultant owner) {
    var tenant = owner.getTenantId();
    var systemUser =
        Tenants.in(tenant, () -> GroupChatSystemAccounts.resolveOrCreate(users, tenant));
    if (systemUser.getUserId().endsWith("-" + tenant)) {
      createdSystemUsers.add(systemUser.getUserId());
    }
    var session = fixtures.sessionIn(tenant, systemUser, CENTRE, owner);
    session.setMatrixRoomId(GROUP_ROOM);
    return Tenants.in(tenant, () -> sessions.save(session)).getId();
  }

  private Session stored(Session session) {
    return Tenants.acrossAll(() -> sessions.findById(session.getId())).orElseThrow();
  }

  private User stored(User user) {
    return Tenants.acrossAll(() -> users.findById(user.getUserId())).orElseThrow();
  }

  private boolean isStored(UserAgency membership) {
    return Tenants.acrossAll(() -> memberships.existsById(membership.getId()));
  }

  private void signInAsTenantAdmin() {
    signIn(HOME, "single-tenant-admin", "user-admin");
  }

  private void signInAsPlatformAdmin() {
    signIn(TenantContext.TECHNICAL_TENANT_ID, "tenant-admin", "agency-admin", "user-admin");
  }

  private void signIn(long tenant, String... roles) {
    var admin = fixtures.admin(tenant, AdminType.TENANT);
    when(jwtDecoder.decode("synthetic-token"))
        .thenReturn(
            Jwt.withTokenValue("synthetic-token")
                .header("alg", "none")
                .subject(admin.getId())
                .claim("username", admin.getUsername())
                .claim("tenantId", tenant)
                .claim("realm_access", Map.of("roles", List.of(roles)))
                .build());
  }

  private static JsonNode body(HttpResponse<String> answer) {
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
    return JsonMapper.builder().build().readTree(answer.body());
  }

  private HttpResponse<String> send(String method) throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + DELETION))
            .header("Authorization", "Bearer synthetic-token")
            .header("Cookie", "CSRF-TOKEN=test")
            .header("X-CSRF-Token", "test")
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.noBody())
            .build();
    return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
  }
}
