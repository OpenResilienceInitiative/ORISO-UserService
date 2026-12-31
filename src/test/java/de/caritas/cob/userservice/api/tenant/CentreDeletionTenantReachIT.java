package de.caritas.cob.userservice.api.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.anything;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import de.caritas.cob.userservice.api.adapters.keycloak.KeycloakService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.AccountInvite;
import de.caritas.cob.userservice.api.model.Admin.AdminType;
import de.caritas.cob.userservice.api.model.AgencyInviteLink;
import de.caritas.cob.userservice.api.model.DeletionAuditLog;
import de.caritas.cob.userservice.api.model.DirectInvitationMember;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserAgency;
import de.caritas.cob.userservice.api.port.out.AccountInviteRepository;
import de.caritas.cob.userservice.api.port.out.AgencyInviteLinkRepository;
import de.caritas.cob.userservice.api.port.out.DeletionAuditLogRepository;
import de.caritas.cob.userservice.api.port.out.DirectInvitationMemberRepository;
import de.caritas.cob.userservice.api.port.out.IdentityLogin;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserAgencyRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteTargetRole;
import de.caritas.cob.userservice.api.service.accountinvite.allocation.IdAllocationMode;
import de.caritas.cob.userservice.api.service.agencyinvitelink.DirectInvitationExpiryService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * AdminScope} admits one AgencyService does not return only if the deletion log records it for the
 * caller's Träger.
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
  private static final String ROOM = "!reach-room:synthetic.oriso.test";
  private static final String GUEST_MATRIX_ID = "@reach-guest:synthetic.oriso.test";
  private static final String DELETION = "/useradmin/agencies/" + CENTRE + "/deletion";

  @LocalServerPort private int port;
  @Autowired private TenantFixtures fixtures;
  @Autowired private SessionRepository sessions;
  @Autowired private UserRepository users;
  @Autowired private UserAgencyRepository memberships;
  @Autowired private AgencyInviteLinkRepository links;
  @Autowired private AccountInviteRepository invites;
  @Autowired private DeletionAuditLogRepository deletionLog;
  @Autowired private DirectInvitationMemberRepository members;
  @Autowired private SessionAppointmentRepository appointments;
  @Autowired private DirectInvitationExpiryService invitationEnd;

  @Autowired
  @Qualifier("restTemplate")
  private RestTemplate transport;

  @MockitoBean private JwtDecoder jwtDecoder;
  @MockitoBean private KeycloakService identity;
  @MockitoBean private MatrixSynapseService matrix;
  private MockRestServiceServer downstream;
  private String centreInAgencyService;
  private final List<Long> createdMemberships = new ArrayList<>();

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
    members.deleteAll();
    Tenants.acrossAll(() -> appointments.deleteAll());
    links.deleteAll();
    fixtures.removeAll();
    invites.deleteAll();
    deletionLog.deleteAll();
    TenantContext.clear();
    downstream.reset();
  }

  @Test
  void anUnknownCentreLeavesTheAdviceSeekersOfAnotherTenantAlone() throws Exception {
    centreIsPurged(HOME);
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
    centreIsPurged(HOME);
    var own = fixtures.adviceSeeker(HOME);
    fixtures.session(own, CENTRE, null);
    signInAsTenantAdmin();

    deleteAsPreviewed(1, 0);

    assertThat(stored(own).getDeleteDate()).isNotNull();
  }

  @Test
  void anUnknownCentreKeepsTheOwnAdviceSeekerCounselledThereByAnotherTenant() throws Exception {
    centreIsPurged(HOME);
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
    centreIsPurged(HOME);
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
  void aCentreNotReturnedAndNotRecordedIsRefused() throws Exception {
    centreIsUnknown();
    var theirs = contentsOfTheCentre(OTHER);
    signInAsTenantAdmin();

    assertThat(send("GET").statusCode()).isEqualTo(403);
    assertThat(send("POST").statusCode()).isEqualTo(403);
    assertUntouched(theirs);
  }

  @Test
  void aCentreRecordedForAnotherTenantIsRefused() throws Exception {
    centreIsPurged(OTHER);
    var theirs = contentsOfTheCentre(OTHER);
    signInAsTenantAdmin();

    assertThat(send("GET").statusCode()).isEqualTo(403);
    assertThat(send("POST").statusCode()).isEqualTo(403);
    assertUntouched(theirs);
  }

  @Test
  void aPurgedOwnCentreTakesOnlyTheOwnInvitationsAndLinks() throws Exception {
    centreIsPurged(HOME);
    var own = contentsOfTheCentre(HOME);
    var theirs = contentsOfTheCentre(OTHER);
    signInAsTenantAdmin();

    var result = body(send("POST"));

    assertThat(result.get("complete").asBoolean()).as(result.toString()).isTrue();
    assertThat(result.get("invites").asLong()).isEqualTo(2);
    assertThat(links.findById(own.link()).orElseThrow().getStatus()).isEqualTo("DISABLED");
    assertThat(invites.findById(own.invite()).orElseThrow().getStatus())
        .isEqualTo(AccountInviteStatus.REVOKED);
    assertUntouched(theirs);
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
  void aReportedDeletionTakesTheInvitedGuestOutOfTheRoom() throws Exception {
    centreBelongsTo(HOME);
    var member = invitedGuest();
    matrixRemovesPeople(true);
    signInAsTenantAdmin();

    reportDeletion();

    verify(matrix).kickUserFromRoom(ROOM, GUEST_MATRIX_ID, "counsellor-token");
    assertThat(members.findById(member).orElseThrow().getRemovedAt()).isNotNull();
  }

  @Test
  void aReportedDeletionKeepsTheRemovalDueWhileMatrixDoesNotConfirmIt() throws Exception {
    centreBelongsTo(HOME);
    var member = invitedGuest();
    matrixRemovesPeople(false);
    signInAsTenantAdmin();

    reportDeletion();

    var stored = members.findById(member).orElseThrow();
    assertThat(stored.getRemovedAt()).isNull();
    assertThat(stored.getRevokeDueAt()).isNotNull();
  }

  @Test
  void aRemovalRetriedWithoutATenantStillAsksMatrix() {
    var member = invitedGuest();
    var due = members.findById(member).orElseThrow();
    due.setRevokeDueAt(LocalDateTime.now().minusDays(1));
    members.save(due);
    matrixRemovesPeople(true);
    TenantContext.clear();

    assertThat(invitationEnd.retryRemoval(member)).isTrue();

    verify(matrix).kickUserFromRoom(ROOM, GUEST_MATRIX_ID, "counsellor-token");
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

  /** A guest in the conversation of a direct invitation with an appointment of the centre. */
  private Long invitedGuest() {
    var counsellor = fixtures.consultant(HOME, CENTRE);
    var session = fixtures.session(fixtures.adviceSeeker(HOME), CENTRE, counsellor);
    var guest = fixtures.adviceSeeker(HOME);
    Tenants.acrossAll(
        () -> {
          var room = sessions.findById(session.getId()).orElseThrow();
          room.setMatrixRoomId(ROOM);
          sessions.save(room);
          var person = users.findById(guest.getUserId()).orElseThrow();
          person.setMatrixUserId(GUEST_MATRIX_ID);
          users.save(person);
        });
    var appointment =
        Tenants.in(
            HOME,
            () -> {
              var planned = new SessionAppointment();
              planned.setSession(sessions.findById(session.getId()).orElseThrow());
              planned.setStatus(SessionAppointment.Status.SCHEDULED);
              planned.setStartTime(Instant.now().plus(1, ChronoUnit.DAYS));
              planned.setEndTime(Instant.now().plus(2, ChronoUnit.DAYS));
              return appointments.save(planned);
            });
    var link =
        links.save(
            AgencyInviteLink.builder()
                .token("reach-" + UUID.randomUUID())
                .tenantId(HOME)
                .agencyId(CENTRE)
                .linkKind("COUNSELLOR")
                .chatType("VIDEO")
                .anonymity("NONE")
                .consultantId(counsellor.getId())
                .createdByUserId(counsellor.getId())
                .createDate(LocalDateTime.now())
                .status("ACTIVE")
                .appointmentId(appointment.getId())
                .joinsExistingSession(true)
                .validityAfterEndMinutes(0)
                .expiresAt(LocalDateTime.now().plusDays(3))
                .build());
    return members
        .save(
            DirectInvitationMember.builder()
                .sessionId(session.getId())
                .userId(guest.getUserId())
                .inviteLinkId(link.getId())
                .guest(true)
                .joinedAt(LocalDateTime.now())
                .build())
        .getId();
  }

  private void matrixRemovesPeople(boolean confirmed) {
    when(matrix.loginAsUserAccessToken(anyString())).thenReturn("counsellor-token");
    when(matrix.kickUserFromRoom(anyString(), anyString(), anyString())).thenReturn(confirmed);
  }

  /** What AgencyService sends right after it marked the centre, with the admin's own token. */
  private void reportDeletion() throws Exception {
    var answer =
        send(
            "POST",
            "/users/deletion-audit-logs",
            "{\"targetType\":\"AGENCY\",\"targetId\":\""
                + CENTRE
                + "\",\"tenantId\":"
                + HOME
                + ",\"outcome\":\"SCHEDULED\"}");
    assertThat(answer.statusCode()).as(answer.body()).isEqualTo(204);
  }

  /** AgencyService no longer returns it; the deletion log still says whose it was. */
  private void centreIsPurged(long tenant) {
    centreIsUnknown();
    deletionLog.save(
        DeletionAuditLog.builder()
            .actorRole("SYSTEM")
            .targetType(DeletionAuditTargetType.AGENCY)
            .targetId(String.valueOf(CENTRE))
            .tenantId(tenant)
            .outcome(DeletionAuditOutcome.EXECUTED)
            .createDate(LocalDateTime.now())
            .build());
  }

  private record CentreContents(Long link, Long invite) {}

  private CentreContents contentsOfTheCentre(long tenant) {
    var link =
        links.save(
            AgencyInviteLink.builder()
                .token("reach-" + UUID.randomUUID())
                .tenantId(tenant)
                .agencyId(CENTRE)
                .linkKind("AGENCY")
                .chatType("LIVE")
                .anonymity("NONE")
                .createdByUserId("admin")
                .createDate(LocalDateTime.now())
                .status("ACTIVE")
                .build());
    var invite =
        invites.save(
            AccountInvite.builder()
                .tokenHash(UUID.randomUUID().toString().replace("-", ""))
                .recipientEmail("invitee@synthetic.oriso.test")
                .targetRole(AccountInviteTargetRole.AGENCY_ADMIN)
                .tenantId(tenant)
                .agencyId(CENTRE)
                .status(AccountInviteStatus.EMAIL_SENT)
                .createdByUserId("admin")
                .createDate(LocalDateTime.now())
                .updateDate(LocalDateTime.now())
                .expiresAt(LocalDateTime.now().plusDays(1))
                .tenantIdAllocationMode(IdAllocationMode.MANUAL)
                .build());
    return new CentreContents(link.getId(), invite.getId());
  }

  private void assertUntouched(CentreContents contents) {
    assertThat(links.findById(contents.link()).orElseThrow().getStatus()).isEqualTo("ACTIVE");
    assertThat(invites.findById(contents.invite()).orElseThrow().getStatus())
        .isEqualTo(AccountInviteStatus.EMAIL_SENT);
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
    return send(method, DELETION, null);
  }

  private HttpResponse<String> send(String method, String path, String body) throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .header("Authorization", "Bearer synthetic-token")
            .header("Cookie", "CSRF-TOKEN=test")
            .header("X-CSRF-Token", "test")
            .header("Content-Type", "application/json")
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body))
            .build();
    return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
  }
}
