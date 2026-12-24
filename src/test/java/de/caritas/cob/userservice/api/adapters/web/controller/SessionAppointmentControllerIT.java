package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.CaseHandoverConsentMode;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.email.OrisoEmailDispatcher;
import de.caritas.cob.userservice.api.service.email.PlatformSmtpSettingsProvider;
import de.caritas.cob.userservice.api.tenant.TenantFixtures;
import de.caritas.cob.userservice.api.tenant.TenantResolverService;
import de.caritas.cob.userservice.api.tenant.Tenants;
import de.caritas.cob.userservice.api.tenant.WithTenant;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Answers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** Real security chain, controller, service and database; only the caller is staged. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(
    properties = {
      "multitenancy.enabled=true",
      "appointment.encryption.enabled=true",
      "email.branding.name=Synthetic ORISO",
      "email.allow-unreviewed-locales=true"
    })
@Import(TenantFixtures.class)
@WithTenant(SessionAppointmentControllerIT.TENANT)
@WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT, AuthorityValue.USER_DEFAULT})
class SessionAppointmentControllerIT {

  @org.springframework.test.context.DynamicPropertySource
  static void appointmentKey(org.springframework.test.context.DynamicPropertyRegistry properties) {
    var bytes = new byte[32];
    new java.security.SecureRandom().nextBytes(bytes);
    var key = java.util.Base64.getEncoder().encodeToString(bytes);
    properties.add("appointment.encryption.master-key", () -> key);
  }

  static final long TENANT = 1L;
  private static final long OTHER_TENANT = 2L;
  private static final long AGENCY = 9811L;
  private static final String CSRF_HEADER = "X-CSRF-Token";
  private static final String CSRF_VALUE = "test";
  private static final Cookie CSRF_COOKIE = new Cookie("CSRF-TOKEN", CSRF_VALUE);
  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired private TenantFixtures fixtures;
  @Autowired private MockMvc mockMvc;
  @Autowired private CaseHandoverRequestRepository handovers;
  @Autowired private SessionRepository sessions;
  @Autowired private ConsultantRepository consultants;

  @MockitoBean TenantService tenantService;
  @MockitoBean TenantResolverService tenantResolverService;
  @MockitoBean AgencyService agencyService;
  @MockitoBean MatrixSynapseService matrixSynapseService;

  @MockitoBean(answers = Answers.CALLS_REAL_METHODS)
  AuthenticatedUser caller;

  private Consultant counsellor;
  private Consultant otherCounsellor;
  private Consultant counsellorOfOtherTenant;
  private User asker;
  private User otherAsker;
  private Session session;
  private final List<CaseHandoverRequest> seededHandovers = new ArrayList<>();

  @BeforeEach
  void seed() {
    when(tenantService.getRestrictedTenantData(anyLong()))
        .thenReturn(new RestrictedTenantDTO().subdomain("synthetic"));
    counsellor = fixtures.consultant(TENANT, AGENCY);
    otherCounsellor = fixtures.consultant(TENANT, AGENCY);
    counsellorOfOtherTenant = fixtures.consultant(OTHER_TENANT);
    asker = fixtures.adviceSeeker(TENANT);
    otherAsker = fixtures.adviceSeeker(TENANT);
    session = fixtures.session(asker, AGENCY, counsellor);
  }

  @AfterEach
  void removeSeededRowsAndWithThemTheAppointmentsOfTheirSessions() {
    Tenants.in(TENANT, () -> handovers.deleteAll(seededHandovers));
    fixtures.removeAll();
  }

  @Test
  void create_Should_ReturnTheAppointment_When_CallerIsTheAssignedCounsellor() throws Exception {
    actAsCounsellor(counsellor);

    mockMvc
        .perform(create(session.getId(), in(1), in(2)))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.id").isNotEmpty())
        .andExpect(jsonPath("$.sessionId").value(session.getId()))
        .andExpect(jsonPath("$.startTime").isNotEmpty())
        .andExpect(jsonPath("$.endTime").isNotEmpty())
        .andExpect(jsonPath("$.status").value("SCHEDULED"))
        .andExpect(jsonPath("$.counterpart.username").isNotEmpty());
  }

  /** Dev, 4 Dec 2026: a save pressed again after a lost answer stood twice in the list. */
  @Test
  void create_Should_ReturnTheSameAppointment_When_TheSameTimeIsSavedAgain() throws Exception {
    actAsCounsellor(counsellor);
    // Read the clock once: in() moves on with every second, and a second that ends between two
    // saves would make the repeat a different time.
    var start = in(1);
    var end = in(2);
    var first = createdAppointment(start, end);

    var repeat = createdAppointment(start, end);
    var other = createdAppointment(in(3), in(4));

    assertThat(repeat).isEqualTo(first);
    assertThat(other).isNotEqualTo(first);
    assertThat(body(get("/users/appointments/upcoming")))
        .extracting(row -> row.get("id"))
        .containsExactly(first, other);

    mockMvc.perform(cancel(session.getId(), first)).andExpect(status().isOk());
    var afterCancel = createdAppointment(start, end);
    assertThat(afterCancel).isNotEqualTo(first);
    assertThat(body(get("/users/appointments/upcoming")))
        .extracting(row -> row.get("id"))
        .containsExactly(afterCancel, other);
  }

  /** ADR-042 §5: an appointment that ended counts at once, before the recorder ran. */
  @Test
  void summary_Should_CountEndedAppointmentsForParticipantsOnly() throws Exception {
    actAsCounsellor(counsellor);
    mockMvc
        .perform(get("/users/sessions/" + session.getId() + "/appointments/summary"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.appointmentCount").value(0))
        .andExpect(jsonPath("$.lastAppointmentDate").doesNotExist());

    actAsCounsellor(otherCounsellor);
    mockMvc
        .perform(get("/users/sessions/" + session.getId() + "/appointments/summary"))
        .andExpect(status().isNotFound());
  }

  /** ORISO-UserService#1000 (ADR-032): every 1:1 appointment says how it takes place. */
  @Test
  void create_Should_Refuse_When_NoKindIsNamed() throws Exception {
    actAsCounsellor(counsellor);

    mockMvc
        .perform(
            csrf(post("/users/sessions/" + session.getId() + "/appointments"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(times(in(1), in(2))))
        .andExpect(status().isBadRequest());
    assertThat(body(get("/users/appointments/upcoming"))).isEmpty();
  }

  /** A save pressed again repeats the stored appointment; it keeps its kind without naming one. */
  @Test
  void create_Should_KeepTheStoredKind_When_TheRepeatNamesNone() throws Exception {
    actAsCounsellor(counsellor);
    var start = in(1);
    var end = in(2);
    var first = createdAppointment(start, end);

    mockMvc
        .perform(
            csrf(post("/users/sessions/" + session.getId() + "/appointments"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(times(start, end)))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.id").value(first))
        .andExpect(jsonPath("$.kind").value("VIDEO"));
  }

  @Test
  void create_Should_Refuse_When_EndIsNotAfterStart() throws Exception {
    actAsCounsellor(counsellor);

    mockMvc.perform(create(session.getId(), in(2), in(2))).andExpect(status().isBadRequest());
    mockMvc.perform(create(session.getId(), in(2), in(1))).andExpect(status().isBadRequest());
  }

  @Test
  void create_Should_Refuse_When_StartIsNotInTheFuture() throws Exception {
    actAsCounsellor(counsellor);

    mockMvc.perform(create(session.getId(), in(-1), in(1))).andExpect(status().isBadRequest());
  }

  @Test
  void asker_Should_ReadAndCancelButNeverCreateOrMove() throws Exception {
    actAsCounsellor(counsellor);
    var id = createdAppointment();

    actAsAsker(asker);
    mockMvc.perform(create(session.getId(), in(1), in(2))).andExpect(status().isForbidden());
    mockMvc
        .perform(reschedule(session.getId(), id, in(3), in(4)))
        .andExpect(status().isForbidden());
    mockMvc
        .perform(list(session.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(id))
        .andExpect(jsonPath("$[0].startTime").isNotEmpty());
    mockMvc
        .perform(cancel(session.getId(), id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"));
  }

  @Test
  void strangers_Should_GetTheSameNotFoundAsForAnUnknownSession() throws Exception {
    actAsCounsellor(counsellor);
    var id = createdAppointment();
    var unknownSession = session.getId() + 100_000L;

    actAsCounsellor(otherCounsellor);
    assertEveryRouteAnswersNotFound(session.getId(), id);
    assertEveryRouteAnswersNotFound(unknownSession, id);

    actAsAsker(otherAsker);
    assertEveryRouteAnswersNotFoundForAsker(session.getId(), id);

    actAs(counsellorOfOtherTenant.getId(), OTHER_TENANT, UserRole.CONSULTANT);
    assertEveryRouteAnswersNotFound(session.getId(), id);
  }

  @Test
  void assignedCounsellor_Should_GetNotFound_When_ActingFromAnotherTenant() throws Exception {
    actAs(counsellor.getId(), OTHER_TENANT, UserRole.CONSULTANT);

    assertEveryRouteAnswersNotFound(session.getId(), UUID.randomUUID().toString());
  }

  @Test
  void appointmentOfAnotherSession_Should_NotBeReachableThroughMySession() throws Exception {
    actAsCounsellor(counsellor);
    var mine = fixtures.session(fixtures.adviceSeeker(TENANT), AGENCY, counsellor);
    var id = createdAppointment();

    mockMvc.perform(cancel(mine.getId(), id)).andExpect(status().isNotFound());
    mockMvc.perform(reschedule(mine.getId(), id, in(3), in(4))).andExpect(status().isNotFound());
  }

  @Test
  void reschedule_Should_MoveTheAppointment_And_ValidateTheNewTime() throws Exception {
    actAsCounsellor(counsellor);
    var id = createdAppointment();
    var start = in(5);

    mockMvc
        .perform(reschedule(session.getId(), id, start, in(6)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(id));
    var read = body(list(session.getId())).get(0);
    assertThat(Instant.parse((String) read.get("startTime"))).isEqualTo(start);

    mockMvc
        .perform(reschedule(session.getId(), id, in(-1), in(6)))
        .andExpect(status().isBadRequest());
  }

  @Test
  void cancelledAppointment_Should_RefuseToMove_And_CancelAgainShouldChangeNothing()
      throws Exception {
    actAsCounsellor(counsellor);
    var id = createdAppointment();

    mockMvc.perform(cancel(session.getId(), id)).andExpect(status().isOk());
    mockMvc
        .perform(cancel(session.getId(), id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"));
    mockMvc.perform(reschedule(session.getId(), id, in(3), in(4))).andExpect(status().isConflict());
  }

  @Test
  void upcoming_Should_ListOnlyMyScheduledAppointments_EarliestFirst() throws Exception {
    counsellor.setDisplayName("Synthetic Display");
    Tenants.in(TENANT, () -> consultants.save(counsellor));
    actAsCounsellor(counsellor);
    var later = createdAppointment(in(5), in(6));
    var sooner = createdAppointment(in(1), in(2));
    var cancelled = createdAppointment(in(3), in(4));
    mockMvc.perform(cancel(session.getId(), cancelled)).andExpect(status().isOk());

    var mine = body(get("/users/appointments/upcoming"));
    assertThat(mine).extracting(row -> row.get("id")).containsExactly(sooner, later);
    assertThat(mine.get(0).get("sessionId")).isEqualTo(session.getId().intValue());
    assertThat(mine.get(0).get("status")).isEqualTo("SCHEDULED");

    actAsAsker(asker);
    var askerRows = body(get("/users/appointments/upcoming"));
    assertThat(askerRows).extracting(row -> row.get("id")).containsExactly(sooner, later);
    assertThat(((Map<?, ?>) askerRows.get(0).get("counterpart")).get("displayName"))
        .isEqualTo("Synthetic Display");

    actAsCounsellor(otherCounsellor);
    assertThat(body(get("/users/appointments/upcoming"))).isEmpty();
    actAsAsker(otherAsker);
    assertThat(body(get("/users/appointments/upcoming"))).isEmpty();
  }

  @Test
  void upcoming_Should_BeBoundedToFifty() throws Exception {
    actAsCounsellor(counsellor);
    for (int hour = 1; hour <= 51; hour++) {
      createdAppointment(in(hour), in(hour + 1));
    }

    assertThat(body(get("/users/appointments/upcoming"))).hasSize(50);
  }

  @Test
  void coAccessCounsellor_Should_HaveTheSameRightsAsTheSessionsCounsellor() throws Exception {
    grant(otherCounsellor, CaseHandoverRequest.Status.GRANTED, AccessType.CO_ACCESS, tomorrow());
    actAsCounsellor(otherCounsellor);

    var id = createdAppointment();
    mockMvc.perform(reschedule(session.getId(), id, in(3), in(4))).andExpect(status().isOk());
    mockMvc
        .perform(list(session.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(id));
    assertThat(body(get("/users/appointments/upcoming")))
        .extracting(row -> row.get("id"))
        .containsExactly(id);
    mockMvc
        .perform(cancel(session.getId(), id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"));
  }

  @Test
  void coAccess_Should_AlsoCount_When_TheClientMayStillOptOut() throws Exception {
    grant(
        otherCounsellor,
        CaseHandoverRequest.Status.GRANTED_PENDING_CLIENT_OPTOUT,
        AccessType.CO_ACCESS,
        tomorrow());
    actAsCounsellor(otherCounsellor);

    mockMvc.perform(list(session.getId())).andExpect(status().isOk());
  }

  @Test
  void handoverWithoutLiveCoAccess_Should_LeaveTheColleagueAStranger() throws Exception {
    actAsCounsellor(counsellor);
    var id = createdAppointment();
    grant(otherCounsellor, CaseHandoverRequest.Status.GRANTED, AccessType.CO_ACCESS, yesterday());
    grant(
        otherCounsellor,
        CaseHandoverRequest.Status.PENDING_CLIENT_CONSENT,
        AccessType.CO_ACCESS,
        tomorrow());
    grant(otherCounsellor, CaseHandoverRequest.Status.EXPIRED, AccessType.CO_ACCESS, tomorrow());
    // A takeover whose holder is not the session's counsellor any more.
    grant(otherCounsellor, CaseHandoverRequest.Status.GRANTED, AccessType.TAKEOVER, null);

    actAsCounsellor(otherCounsellor);
    assertEveryRouteAnswersNotFound(session.getId(), id);
    assertThat(body(get("/users/appointments/upcoming"))).isEmpty();
  }

  @Test
  void coAccessOnAnotherSession_Should_NotOpenThisOne() throws Exception {
    actAsCounsellor(counsellor);
    var id = createdAppointment();
    var thisSession = session;
    session = fixtures.session(otherAsker, AGENCY, counsellor);
    grant(otherCounsellor, CaseHandoverRequest.Status.GRANTED, AccessType.CO_ACCESS, tomorrow());

    actAsCounsellor(otherCounsellor);
    assertEveryRouteAnswersNotFound(thisSession.getId(), id);
    assertThat(body(get("/users/appointments/upcoming"))).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = SessionStatus.class,
      names = {"DONE", "IN_ARCHIVE"})
  void finishedSession_Should_RefuseCreateAndMove_But_AllowReadAndCancel(SessionStatus finished)
      throws Exception {
    actAsCounsellor(counsellor);
    var id = createdAppointment();
    finish(finished);

    mockMvc.perform(create(session.getId(), in(1), in(2))).andExpect(status().isConflict());
    mockMvc.perform(reschedule(session.getId(), id, in(3), in(4))).andExpect(status().isConflict());
    mockMvc.perform(list(session.getId())).andExpect(status().isOk());
    mockMvc
        .perform(cancel(session.getId(), id))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"));
  }

  @Test
  void finishedSession_Should_NotChangeTheAnswerForThoseWithoutTheRight() throws Exception {
    actAsCounsellor(counsellor);
    var id = createdAppointment();
    finish(SessionStatus.DONE);

    actAsAsker(asker);
    mockMvc.perform(create(session.getId(), in(1), in(2))).andExpect(status().isForbidden());
    actAsCounsellor(otherCounsellor);
    assertEveryRouteAnswersNotFound(session.getId(), id);
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.USER_ADMIN)
  void callerWithoutAnAppointmentAuthority_Should_BeForbidden() throws Exception {
    mockMvc.perform(create(session.getId(), in(1), in(2))).andExpect(status().isForbidden());
    mockMvc.perform(get("/users/appointments/upcoming")).andExpect(status().isForbidden());
    mockMvc.perform(get("/service/users/appointments/upcoming")).andExpect(status().isForbidden());
  }

  @Test
  @WithAnonymousUser
  void unauthenticatedCaller_Should_BeUnauthorized() throws Exception {
    mockMvc.perform(create(session.getId(), in(1), in(2))).andExpect(status().isUnauthorized());
    mockMvc.perform(get("/users/appointments/upcoming")).andExpect(status().isUnauthorized());
  }

  private void assertEveryRouteAnswersNotFound(long sessionId, String id) throws Exception {
    assertEveryRouteAnswersNotFoundForAsker(sessionId, id);
    mockMvc.perform(create(sessionId, in(1), in(2))).andExpect(status().isNotFound());
    mockMvc.perform(reschedule(sessionId, id, in(3), in(4))).andExpect(status().isNotFound());
  }

  private void assertEveryRouteAnswersNotFoundForAsker(long sessionId, String id) throws Exception {
    mockMvc.perform(list(sessionId)).andExpect(status().isNotFound());
    mockMvc.perform(cancel(sessionId, id)).andExpect(status().isNotFound());
  }

  private String createdAppointment() throws Exception {
    return createdAppointment(in(1), in(2));
  }

  private String createdAppointment(Instant start, Instant end) throws Exception {
    var response =
        mockMvc
            .perform(create(session.getId(), start, end))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return (String) JSON.readValue(response, Map.class).get("id");
  }

  @SuppressWarnings("unchecked")
  private List<Map<String, Object>> body(MockHttpServletRequestBuilder request) throws Exception {
    var response =
        mockMvc
            .perform(request)
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return JSON.readValue(response, List.class);
  }

  private MockHttpServletRequestBuilder list(long sessionId) {
    return get("/users/sessions/" + sessionId + "/appointments");
  }

  private MockHttpServletRequestBuilder create(long sessionId, Instant start, Instant end)
      throws Exception {
    return csrf(post("/users/sessions/" + sessionId + "/appointments"))
        .contentType(MediaType.APPLICATION_JSON)
        .content(
            JSON.writeValueAsString(
                Map.of("startTime", start.toString(), "endTime", end.toString(), "kind", "VIDEO")));
  }

  private MockHttpServletRequestBuilder reschedule(
      long sessionId, String id, Instant start, Instant end) throws Exception {
    return csrf(put("/users/sessions/" + sessionId + "/appointments/" + id))
        .contentType(MediaType.APPLICATION_JSON)
        .content(times(start, end));
  }

  private MockHttpServletRequestBuilder cancel(long sessionId, String id) {
    return csrf(post("/users/sessions/" + sessionId + "/appointments/" + id + "/cancel"));
  }

  private MockHttpServletRequestBuilder csrf(MockHttpServletRequestBuilder request) {
    return request.cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE);
  }

  private String times(Instant start, Instant end) throws Exception {
    return JSON.writeValueAsString(
        Map.of("startTime", start.toString(), "endTime", end.toString()));
  }

  private void finish(SessionStatus finished) {
    session.setStatus(finished);
    session = Tenants.in(TENANT, () -> sessions.save(session));
  }

  private LocalDateTime tomorrow() {
    return LocalDateTime.now().plusDays(1);
  }

  private LocalDateTime yesterday() {
    return LocalDateTime.now().minusDays(1);
  }

  private void grant(
      Consultant requester,
      CaseHandoverRequest.Status status,
      AccessType accessType,
      LocalDateTime expiresAt) {
    var request =
        CaseHandoverRequest.builder()
            .session(session)
            .requesterConsultant(requester)
            .reasonCode("ADVICE_NEEDED")
            .reasonLabel("Advice needed")
            .explanation("synthetic")
            .status(status)
            .clientConsentRequired(false)
            .clientConsent(CaseHandoverConsentMode.NONE)
            .policyAuthority("synthetic")
            .auditOutcome("synthetic")
            .createdAt(LocalDateTime.now())
            .accessType(accessType)
            .expiresAt(expiresAt)
            .tenantId(TENANT)
            .build();
    seededHandovers.add(Tenants.in(TENANT, () -> handovers.save(request)));
  }

  private Instant in(int hours) {
    return Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(hours, ChronoUnit.HOURS);
  }

  private void actAsCounsellor(Consultant consultant) {
    actAs(consultant.getId(), TENANT, UserRole.CONSULTANT);
  }

  private void actAsAsker(User user) {
    Tenants.actAs(caller, user.getUserId(), TENANT, UserRole.USER);
    caller.setGrantedAuthorities(Set.of(AuthorityValue.USER_DEFAULT));
  }

  private void actAs(String userId, long tenant, UserRole role) {
    Tenants.actAs(caller, userId, tenant, role);
    caller.setGrantedAuthorities(Set.of(AuthorityValue.CONSULTANT_DEFAULT));
  }

  @Test
  void reminderBelongsOnlyToTheParticipantWhoSavedIt() throws Exception {
    actAsCounsellor(counsellor);
    String url =
        "/users/sessions/"
            + session.getId()
            + "/appointments/"
            + createdAppointment()
            + "/reminder";
    mockMvc
        .perform(
            csrf(put(url))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"leadMinutes\":15,\"channels\":[\"push\"]}"))
        .andExpect(status().isOk());
    mockMvc
        .perform(get(url))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.leadMinutes").value(15));
    actAsAsker(asker);
    mockMvc.perform(get(url)).andExpect(status().isNoContent());
    actAsAsker(otherAsker);
    mockMvc.perform(get(url)).andExpect(status().isForbidden());
  }

  @Autowired private de.caritas.cob.userservice.api.port.out.UserRepository users;

  @Autowired
  private de.caritas.cob.userservice.api.service.sessionappointment.ReminderDispatch dispatch;

  @MockitoBean
  private de.caritas.cob.userservice.api.service.mobilepushmessage.FirebasePushMessageService
      firebase;

  @Autowired private org.springframework.jdbc.core.JdbcTemplate reminderDatabase;
  @Autowired private jakarta.persistence.EntityManager reminderEntities;

  @Test
  void feedUsesAnOpaqueOccurrenceKeyAcrossRecipientsRetriesAndRecreatedReminders()
      throws Exception {
    actAsCounsellor(counsellor);
    var first = in(1);
    var moved = in(3);
    String id = createdAppointment(first, in(2));
    String url = "/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder";
    savePushReminder(url);
    actAsAsker(asker);
    savePushReminder(url);
    dispatch.publish(first.minusSeconds(900));
    dispatch.publish(first.minusSeconds(899));

    var firstKeys = feedKeys(asker.getUserId());
    assertThat(firstKeys).singleElement().asString().matches("personal-reminder:[0-9a-f]{64}");
    assertThat(feedKeys(counsellor.getId())).containsExactlyElementsOf(firstKeys);
    mockMvc
        .perform(
            csrf(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(url)))
        .andExpect(status().isNoContent());
    savePushReminder(url);
    dispatch.publish(first.minusSeconds(890));
    assertThat(feedKeys(asker.getUserId())).containsExactlyElementsOf(firstKeys);

    actAsCounsellor(counsellor);
    mockMvc.perform(reschedule(session.getId(), id, moved, in(4))).andExpect(status().isOk());
    dispatch.publish(moved.minusSeconds(900));
    var allKeys = feedKeys(asker.getUserId());
    assertThat(allKeys)
        .hasSize(2)
        .doesNotHaveDuplicates()
        .containsAll(firstKeys)
        .allMatch(key -> key.matches("personal-reminder:[0-9a-f]{64}"));
    assertThat(feedKeys(counsellor.getId())).containsExactlyInAnyOrderElementsOf(allKeys);
  }

  @Test
  void scanningAFutureReminderDoesNotLoadParticipantAccounts() throws Exception {
    actAsCounsellor(counsellor);
    var id = createdAppointment(in(1), in(2));
    savePushReminder("/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder");
    var stats =
        reminderEntities
            .getEntityManagerFactory()
            .unwrap(org.hibernate.SessionFactory.class)
            .getStatistics();
    var wasEnabled = stats.isStatisticsEnabled();
    stats.setStatisticsEnabled(true);
    try {
      long usersBefore = stats.getEntityStatistics(User.class.getName()).getLoadCount();
      long consultantsBefore = stats.getEntityStatistics(Consultant.class.getName()).getLoadCount();
      dispatch.tick();
      assertThat(stats.getEntityStatistics(User.class.getName()).getLoadCount())
          .isEqualTo(usersBefore);
      assertThat(stats.getEntityStatistics(Consultant.class.getName()).getLoadCount())
          .isEqualTo(consultantsBefore);
    } finally {
      stats.setStatisticsEnabled(wasEnabled);
    }
  }

  @Test
  void scheduledScanDeliversDueSealedAppointmentOnlyOnce() throws Exception {
    actAsCounsellor(counsellor);
    var id = createdAppointment(in(1), in(2));
    savePushReminder("/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder");
    assertThat(
            reminderDatabase.queryForObject(
                "select count(*) from session_appointment where id=? and start_time is null and start_time_enc is not null",
                Integer.class,
                id))
        .isOne();
    reminderDatabase.update(
        "update personal_reminder set lead_minutes=61 where appointment_id=?", id);
    dispatch.tick();
    dispatch.tick();
    assertThat(feedKeys(counsellor.getId())).hasSize(1);
  }

  @Test
  void scanScrubsLegacyClaimsBeforeDueAndPreservesDatabaseMicrosecondIdentity() throws Exception {
    actAsCounsellor(counsellor);
    var start = in(1).plusNanos(127000);
    var id = createdAppointment(start, in(2));
    var url = "/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder";
    savePushReminder(url);
    actAsAsker(asker);
    savePushReminder(url);
    // The counsellor received this occurrence. The asker's claim predates a one-microsecond move.
    for (var person : List.of(counsellor.getId(), asker.getUserId())) {
      var claimed = person.equals(counsellor.getId()) ? start : start.minusNanos(1000);
      // The previous release wrote these DATETIME(6) columns using Hibernate's Instant mapping.
      new org.springframework.transaction.support.TransactionTemplate(reminderTransactions)
          .executeWithoutResult(
              status ->
                  reminderEntities
                      .createQuery(
                          "update PersonalReminder r set r.pushStart=:claimed,r.mailStart=:claimed where r.appointment.id=:id and r.personId=:person")
                      .setParameter("claimed", claimed)
                      .setParameter("id", UUID.fromString(id))
                      .setParameter("person", person)
                      .executeUpdate());
    }
    dispatch.tick();
    assertThat(
            reminderDatabase.queryForObject(
                "select count(*) from personal_reminder where appointment_id=? and (push_start is not null or mail_start is not null)",
                Integer.class,
                id))
        .isZero();
    assertThat(feedKeys(asker.getUserId())).isEmpty();
    dispatch.publish(start.minusSeconds(900));
    dispatch.publish(start.minusSeconds(899));
    assertThat(feedKeys(counsellor.getId())).isEmpty();
    assertThat(feedKeys(asker.getUserId())).hasSize(1);
    assertThat(
            reminderDatabase.queryForObject(
                "select count(*) from personal_reminder where appointment_id=? and push_start is null and mail_start is null and push_claim is not null and mail_claim is not null",
                Integer.class,
                id))
        .isEqualTo(2);
  }

  @Test
  void unreadableCiphertextLeavesHealthyRemindersInItsPageAndTheNextTenantDeliverable()
      throws Exception {
    actAsCounsellor(counsellor);
    var broken = createdAppointment(in(1), in(2));
    savePushReminder(
        "/users/sessions/" + session.getId() + "/appointments/" + broken + "/reminder");
    var healthy = createdAppointment(in(3), in(4));
    savePushReminder(
        "/users/sessions/" + session.getId() + "/appointments/" + healthy + "/reminder");
    // Cross the 500-row routing page with inactive channels, without scheduling extra deliveries.
    var filler =
        java.util.stream.IntStream.range(0, 498)
            .mapToObj(i -> new Object[] {healthy, "synthetic-filler-" + i})
            .toList();
    reminderDatabase.batchUpdate(
        "insert into personal_reminder(appointment_id,person_id,lead_minutes,push,email) values(?,?,15,false,false)",
        filler);
    var localSession = session;
    session =
        fixtures.session(fixtures.adviceSeeker(OTHER_TENANT), AGENCY, counsellorOfOtherTenant);
    actAs(counsellorOfOtherTenant.getId(), OTHER_TENANT, UserRole.CONSULTANT);
    var foreign = createdAppointment(in(1), in(2));
    savePushReminder(
        "/users/sessions/" + session.getId() + "/appointments/" + foreign + "/reminder");
    reminderDatabase.update(
        "update personal_reminder set lead_minutes=181 where push=true and appointment_id in (?,?,?)",
        broken,
        healthy,
        foreign);
    reminderDatabase.update(
        "update session_appointment set start_time_enc=? where id=?", new byte[] {1, 2, 3}, broken);
    try {
      dispatch.tick();
      assertThat(feedKeys(counsellorOfOtherTenant.getId())).hasSize(1);
      session = localSession;
      assertThat(feedKeys(counsellor.getId())).hasSize(1);
      assertThat(
              reminderDatabase.queryForObject(
                  "select count(*) from event_notification where recipient_user_id=? and tenant_id=? and event_type='appointment.reminder'",
                  Integer.class,
                  counsellor.getId(),
                  OTHER_TENANT))
          .isZero();
    } finally {
      reminderDatabase.update("delete from session_appointment where id=?", broken);
    }
  }

  @Test
  void legacyScrubFailureDoesNotHoldUpTheOtherParticipant() throws Exception {
    actAsCounsellor(counsellor);
    var start = in(1);
    var id = createdAppointment(start, in(2));
    var url = "/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder";
    savePushReminder(url);
    actAsAsker(asker);
    savePushReminder(url);
    var blocked =
        reminderDatabase.queryForObject(
            "select id from personal_reminder where appointment_id=? and person_id=?",
            Long.class,
            id,
            counsellor.getId());
    reminderDatabase.update(
        "update personal_reminder set push_start=? where id=?",
        java.sql.Timestamp.from(start.minusSeconds(30)),
        blocked);
    reminderDatabase.execute(
        "alter table personal_reminder add constraint reject_test_claim check (id <> "
            + blocked
            + " or push_claim is null)");
    try {
      dispatch.publish(start.minusSeconds(900));
      assertThat(feedKeys(asker.getUserId())).hasSize(1);
      assertThat(feedKeys(counsellor.getId())).isEmpty();
    } finally {
      reminderDatabase.execute("alter table personal_reminder drop constraint reject_test_claim");
    }
    dispatch.publish(start.minusSeconds(899));
    assertThat(feedKeys(asker.getUserId())).hasSize(1);
    assertThat(feedKeys(counsellor.getId())).hasSize(1);
  }

  @Test
  void archivingKeepsAFutureReminderSoItIsDeliveredAfterDearchive() throws Exception {
    actAsCounsellor(counsellor);
    var start = in(1);
    var id = createdAppointment(start, in(2));
    savePushReminder("/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder");
    finish(SessionStatus.IN_ARCHIVE);
    dispatch.publish(start.minusSeconds(1800));
    finish(SessionStatus.IN_PROGRESS);
    dispatch.publish(start.minusSeconds(900));
    assertThat(feedKeys(counsellor.getId())).hasSize(1);
  }

  @Test
  void rollingBackAPushClaimAlsoRollsBackItsFeedEntry() throws Exception {
    actAsCounsellor(counsellor);
    var start = in(1);
    var id = createdAppointment(start, in(2));
    savePushReminder("/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder");
    new org.springframework.transaction.support.TransactionTemplate(reminderTransactions)
        .executeWithoutResult(
            status -> {
              dispatch.publish(start.minusSeconds(900));
              assertThat(feedKeys(counsellor.getId())).hasSize(1);
              status.setRollbackOnly();
            });
    assertThat(feedKeys(counsellor.getId())).isEmpty();
    dispatch.publish(start.minusSeconds(899));
    assertThat(feedKeys(counsellor.getId())).hasSize(1);
  }

  private void savePushReminder(String url) throws Exception {
    mockMvc
        .perform(
            csrf(put(url))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"leadMinutes\":15,\"channels\":[\"push\"]}"))
        .andExpect(status().isOk());
  }

  private List<String> feedKeys(String person) {
    return reminderDatabase.queryForList(
        "select deduplication_key from event_notification where recipient_user_id = ? and source_session_id = ? and event_type = 'appointment.reminder'",
        String.class,
        person,
        session.getId());
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void firebaseStartupDefersOnlyAnEnabledDevicePush(boolean enabled) throws Exception {
    // Exercise the real transport before and after its ApplicationReadyEvent listener installs the
    // client.
    org.springframework.test.util.ReflectionTestUtils.setField(firebase, "isEnabled", enabled);
    org.mockito.Mockito.doCallRealMethod().when(firebase).isAwaitingInitialization();
    org.mockito.Mockito.doCallRealMethod()
        .when(firebase)
        .pushAppointmentReminder(
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    var client = org.mockito.Mockito.mock(com.google.firebase.messaging.FirebaseMessaging.class);
    try {
      asker.setMobileToken("synthetic-device");
      asker.setEmail("synthetic@example.test");
      asker.setNotificationsEnabled(true);
      asker.setNotificationsSettings("{\"appointmentNotificationEnabled\":true}");
      users.save(asker);
      when(tenantService.getRestrictedTenantDataFresh(TENANT))
          .thenReturn(new RestrictedTenantDTO().id(TENANT).subdomain("synthetic"));
      when(mail.readMailContext(TENANT))
          .thenReturn(
              new de.caritas.cob.userservice.api.service.notification.TenantSystemEmailClient
                  .MailContext(true, "OWN", null, true, true));
      actAsCounsellor(counsellor);
      var start = in(1);
      String id = createdAppointment(start, in(2));
      actAsAsker(asker);
      mockMvc
          .perform(
              csrf(put("/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder"))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"leadMinutes\":15,\"channels\":[\"push\",\"email\"]}"))
          .andExpect(status().isOk());

      var due = start.minusSeconds(900);
      dispatch.publish(due);
      assertThat(feedKeys(asker.getUserId())).hasSize(1);
      org.mockito.Mockito.verify(mail)
          .deliver(
              org.mockito.ArgumentMatchers.eq(TENANT),
              org.mockito.ArgumentMatchers.anyString(),
              org.mockito.ArgumentMatchers.eq("synthetic@example.test"),
              org.mockito.ArgumentMatchers.any(),
              org.mockito.ArgumentMatchers.any(UUID.class));
      assertThat(
              reminderDatabase.queryForObject(
                  "select count(*) from personal_reminder where person_id = ? and push_claim is not null",
                  Integer.class,
                  asker.getUserId()))
          .isEqualTo(enabled ? 0 : 1);

      org.springframework.test.util.ReflectionTestUtils.setField(
          firebase, "firebaseMessaging", client);
      dispatch.publish(due.plusSeconds(60));
      dispatch.publish(due.plusSeconds(120));
      org.mockito.Mockito.verify(client, org.mockito.Mockito.times(enabled ? 1 : 0))
          .send(org.mockito.ArgumentMatchers.any(com.google.firebase.messaging.Message.class));
      assertThat(feedKeys(asker.getUserId())).hasSize(1);
      org.mockito.Mockito.verify(mail)
          .deliver(
              org.mockito.ArgumentMatchers.eq(TENANT),
              org.mockito.ArgumentMatchers.anyString(),
              org.mockito.ArgumentMatchers.eq("synthetic@example.test"),
              org.mockito.ArgumentMatchers.any(),
              org.mockito.ArgumentMatchers.any(UUID.class));
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(firebase, "isEnabled", false);
      org.springframework.test.util.ReflectionTestUtils.setField(
          firebase, "firebaseMessaging", null);
    }
  }

  @Test
  void pushFollowsMovedAppointmentAndIsHandedOffOnlyOnce() throws Exception {
    asker.setMobileToken("synthetic-device");
    users.save(asker);
    actAsCounsellor(counsellor);
    var original = in(1);
    var moved = in(3);
    String id = createdAppointment(original, in(2));
    String url = "/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder";
    actAsAsker(asker);
    mockMvc
        .perform(
            csrf(put(url))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"leadMinutes\":15,\"channels\":[\"push\"]}"))
        .andExpect(status().isOk());
    actAsCounsellor(counsellor);
    mockMvc.perform(reschedule(session.getId(), id, moved, in(4))).andExpect(status().isOk());
    dispatch.publish(original.minusSeconds(900));
    org.mockito.Mockito.verify(firebase, org.mockito.Mockito.never())
        .pushAppointmentReminder(
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    var barrier = new java.util.concurrent.CyclicBarrier(2);
    java.util.concurrent.Callable<Void> scan =
        () -> {
          barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
          dispatch.publish(moved.minusSeconds(899));
          return null;
        };
    try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var first = workers.submit(scan);
      var second = workers.submit(scan);
      first.get(30, java.util.concurrent.TimeUnit.SECONDS);
      second.get(30, java.util.concurrent.TimeUnit.SECONDS);
    }
    dispatch.publish(moved.minusSeconds(870));
    org.mockito.Mockito.verify(firebase)
        .pushAppointmentReminder(
            org.mockito.ArgumentMatchers.eq("synthetic-device"),
            org.mockito.ArgumentMatchers.anyString());
  }

  @MockitoBean
  private de.caritas.cob.userservice.api.service.notification.TenantSystemEmailClient mail;

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {"enabled", "transient", "transientBeforeHandoff", "disabledBeforeHandoff"})
  void personalMailIsTheLocalizedReminderWithoutAppointmentDataAndConversationLink(String policy)
      throws Exception {
    asker.setLanguageCode(com.neovisionaries.i18n.LanguageCode.en);
    asker.setEmail("synthetic@example.test");
    asker.setNotificationsEnabled(true);
    asker.setNotificationsSettings("{\"appointmentNotificationEnabled\":true}");
    users.save(asker);
    when(tenantService.getRestrictedTenantDataFresh(TENANT))
        .thenReturn(new RestrictedTenantDTO().id(TENANT).subdomain("synthetic"));
    var context = when(mail.readMailContext(TENANT));
    if ("transient".equals(policy))
      context = context.thenThrow(new IllegalStateException("temporarily unavailable"));
    var sequence =
        context.thenReturn(
            new de.caritas.cob.userservice.api.service.notification.TenantSystemEmailClient
                .MailContext(true, "OWN", null, true, true));
    if ("transientBeforeHandoff".equals(policy))
      sequence
          .thenThrow(new IllegalStateException("unavailable before handoff"))
          .thenReturn(
              new de.caritas.cob.userservice.api.service.notification.TenantSystemEmailClient
                  .MailContext(true, "OWN", null, true, true));
    boolean disabled = "disabledBeforeHandoff".equals(policy);
    if (disabled)
      sequence.thenReturn(
          new de.caritas.cob.userservice.api.service.notification.TenantSystemEmailClient
              .MailContext(false, "OWN", null, true, true));
    var start = in(2);
    actAsCounsellor(counsellor);
    String id = createdAppointment(start, in(3));
    actAsAsker(asker);
    String url = "/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder";
    mockMvc
        .perform(
            csrf(put(url))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"leadMinutes\":60,\"channels\":[\"email\"]}"))
        .andExpect(status().isOk());
    dispatch.publish(start.minusSeconds(3600));
    // A transient preflight failure may outlast several dispatcher ticks.
    dispatch.publish(start.minusSeconds(3420));
    var content =
        org.mockito.ArgumentCaptor.forClass(
            de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.RenderedEmail.class);
    org.mockito.Mockito.verify(mail, org.mockito.Mockito.times(disabled ? 0 : 1))
        .deliver(
            org.mockito.ArgumentMatchers.eq(TENANT),
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.eq("synthetic@example.test"),
            content.capture(),
            org.mockito.ArgumentMatchers.any(UUID.class));
    if (!disabled) {
      var message = content.getValue();
      assertThat(message.subject()).isEqualTo("Appointment reminder");
      var link = "/sessions/user/view/session/" + session.getId();
      assertThat(message.text()).contains(link).doesNotContain("{{");
      assertThat(message.html()).contains(link).doesNotContain("{{");
      // #1874: the appointment's date and time stay out of the mail.
      assertThat(message.subject() + message.text())
          .doesNotContain(start.toString().substring(0, 10));
    }
  }

  @Test
  void removedOrCancelledRemindersNeverReachTheDevice() throws Exception {
    asker.setMobileToken("synthetic-device");
    users.save(asker);
    var start = in(1);
    actAsCounsellor(counsellor);
    var id = createdAppointment(start, in(2));
    var url = "/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder";
    actAsAsker(asker);
    String payload = "{\"leadMinutes\":15,\"channels\":[\"push\"]}";
    mockMvc
        .perform(csrf(put(url)).contentType(MediaType.APPLICATION_JSON).content(payload))
        .andExpect(status().isOk());
    mockMvc
        .perform(
            csrf(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(url)))
        .andExpect(status().isNoContent());
    dispatch.publish(start.minusSeconds(900));
    mockMvc.perform(get(url)).andExpect(status().isNoContent());
    mockMvc
        .perform(csrf(put(url)).contentType(MediaType.APPLICATION_JSON).content(payload))
        .andExpect(status().isOk());
    mockMvc.perform(cancel(session.getId(), id)).andExpect(status().isOk());
    mockMvc.perform(get(url)).andExpect(status().isNoContent());
    dispatch.publish(start.minusSeconds(900));
    org.mockito.Mockito.verify(firebase, org.mockito.Mockito.never())
        .pushAppointmentReminder(
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
  }

  @Autowired
  private de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository appointments;

  @Test
  void unopenedInvitationHasNoReminderResource() throws Exception {
    actAsCounsellor(counsellor);
    var invitation = new de.caritas.cob.userservice.api.model.SessionAppointment();
    invitation.setStatus(de.caritas.cob.userservice.api.model.SessionAppointment.Status.SCHEDULED);
    invitation.setStartTime(in(1));
    invitation.setEndTime(in(2));
    var id = appointments.save(invitation).getId();
    try {
      var url = "/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder";
      mockMvc.perform(get(url)).andExpect(status().isNotFound());
      mockMvc
          .perform(
              csrf(put(url))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"leadMinutes\":15,\"channels\":[\"push\"]}"))
          .andExpect(status().isNotFound());
      mockMvc
          .perform(
              csrf(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(url)))
          .andExpect(status().isNotFound());
    } finally {
      appointments.deleteById(id);
    }
  }

  @Autowired
  private de.caritas.cob.userservice.api.port.out.ConsultantMobileTokenRepository devices;

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(longs = {0, 180, 899, 900, 901})
  void counsellorReceivesDuePushOnlyOnTheirOwnDeviceWhileAppointmentIsUpcoming(long secondsAfterDue)
      throws Exception {
    asker.setMobileToken("synthetic-asker-device");
    users.save(asker);
    var token = new de.caritas.cob.userservice.api.model.ConsultantMobileToken();
    token.setConsultant(counsellor);
    token.setMobileAppToken("synthetic-counsellor-device");
    devices.save(token);
    try {
      actAsCounsellor(counsellor);
      var start = in(1);
      var id = createdAppointment(start, in(2));
      String url = "/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder";
      mockMvc
          .perform(
              csrf(put(url))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"leadMinutes\":15,\"channels\":[\"push\"]}"))
          .andExpect(status().isOk());
      org.mockito.Mockito.clearInvocations(firebase);
      var firstScan = start.minusSeconds(900).plusSeconds(secondsAfterDue);
      dispatch.publish(firstScan);
      dispatch.publish(firstScan.plusSeconds(1));
      if (firstScan.isBefore(start)) {
        org.mockito.Mockito.verify(firebase)
            .pushAppointmentReminder(
                org.mockito.ArgumentMatchers.eq("synthetic-counsellor-device"),
                org.mockito.ArgumentMatchers.anyString());
      }
      org.mockito.Mockito.verify(
              firebase, org.mockito.Mockito.times(firstScan.isBefore(start) ? 1 : 0))
          .pushAppointmentReminder(
              org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
    } finally {
      devices.deleteById(token.getId());
    }
  }

  @Autowired
  private org.springframework.transaction.PlatformTransactionManager reminderTransactions;

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {
        "cancel",
        "move",
        "remove",
        "replaceRecipient",
        "changeAddress",
        "changeAddressDuringPreflight",
        "changeLanguage",
        "optOut"
      })
  void mailRechecksCommittedChangesAfterRemotePreparation(String change) throws Exception {
    asker.setEmail("first@example.test");
    asker.setNotificationsEnabled(true);
    asker.setNotificationsSettings("{\"appointmentNotificationEnabled\":true}");
    users.save(asker);
    actAsCounsellor(counsellor);
    var start = in(2);
    var id = createdAppointment(start, in(3));
    actAsAsker(asker);
    mockMvc
        .perform(
            csrf(put("/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"leadMinutes\":60,\"channels\":[\"email\"]}"))
        .andExpect(status().isOk());
    when(tenantService.getRestrictedTenantDataFresh(TENANT))
        .thenReturn(new RestrictedTenantDTO().id(TENANT).subdomain("synthetic"));
    var route =
        new de.caritas.cob.userservice.api.service.notification.TenantSystemEmailClient.MailContext(
            true, "OWN", null, true, true);
    var routes = when(mail.readMailContext(TENANT));
    if (!"changeAddressDuringPreflight".equals(change)) routes = routes.thenReturn(route);
    routes
        .thenAnswer(
            call -> {
              var writer =
                  new org.springframework.transaction.support.TransactionTemplate(
                      reminderTransactions);
              writer.setPropagationBehavior(
                  org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
              writer.executeWithoutResult(
                  status -> {
                    int changed =
                        switch (change) {
                          case "cancel" ->
                              reminderDatabase.update(
                                  "update session_appointment set status='CANCELLED' where id=?",
                                  id);
                          case "move" -> {
                            var appointment =
                                reminderEntities.find(
                                    de.caritas.cob.userservice.api.model.SessionAppointment.class,
                                    UUID.fromString(id));
                            appointment.setStartTime(in(4));
                            appointment.setEndTime(in(5));
                            yield 1;
                          }
                          case "remove" ->
                              reminderDatabase.update(
                                  "delete from personal_reminder where appointment_id=? and person_id=?",
                                  id,
                                  asker.getUserId());
                          case "replaceRecipient" ->
                              reminderDatabase.update(
                                  "update session set user_id=? where id=?",
                                  otherAsker.getUserId(),
                                  session.getId());
                          case "changeLanguage" ->
                              reminderDatabase.update(
                                  "update user set language_code=? where user_id=?",
                                  "fr",
                                  asker.getUserId());
                          case "changeAddress", "changeAddressDuringPreflight" ->
                              reminderDatabase.update(
                                  "update user set email=? where user_id=?",
                                  "new@example.test",
                                  asker.getUserId());
                          case "optOut" ->
                              reminderDatabase.update(
                                  "update user set notifications_enabled=false where user_id=?",
                                  asker.getUserId());
                          default -> throw new AssertionError(change);
                        };
                    assertThat(changed).isOne();
                  });
              return route;
            })
        .thenReturn(route);
    dispatch.publish(start.minusSeconds(3600));
    org.mockito.Mockito.verify(mail, org.mockito.Mockito.times(2)).readMailContext(TENANT);
    org.mockito.Mockito.verify(mail, org.mockito.Mockito.never())
        .deliver(
            org.mockito.ArgumentMatchers.anyLong(),
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any());
    if (change.startsWith("changeAddress") || "changeLanguage".equals(change)) {
      // The retry reaches the provider. A timeout after that handoff has an unknown outcome.
      org.mockito.Mockito.doThrow(new IllegalStateException("unknown provider outcome"))
          .when(mail)
          .deliver(
              org.mockito.ArgumentMatchers.anyLong(),
              org.mockito.ArgumentMatchers.anyString(),
              org.mockito.ArgumentMatchers.anyString(),
              org.mockito.ArgumentMatchers.any(),
              org.mockito.ArgumentMatchers.any());
      dispatch.publish(start.minusSeconds(3540));
      var content =
          org.mockito.ArgumentCaptor.forClass(
              de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.RenderedEmail.class);
      var address = org.mockito.ArgumentCaptor.forClass(String.class);
      org.mockito.Mockito.verify(mail)
          .deliver(
              org.mockito.ArgumentMatchers.eq(TENANT),
              org.mockito.ArgumentMatchers.anyString(),
              address.capture(),
              content.capture(),
              org.mockito.ArgumentMatchers.any());
      assertThat(address.getValue())
          .isEqualTo(
              change.startsWith("changeAddress") ? "new@example.test" : "first@example.test");
      if ("changeLanguage".equals(change))
        assertThat(content.getValue().subject()).isEqualTo("Rappel de votre rendez-vous");
      org.mockito.Mockito.clearInvocations(mail);
      dispatch.publish(start.minusSeconds(3480));
      org.mockito.Mockito.verifyNoInteractions(mail);
    }
  }

  @MockitoBean private PlatformSmtpSettingsProvider platformSmtp;
  @MockitoBean private OrisoEmailDispatcher smtp;

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void platformReminderRetriesSettingsFailureButDoesNotRepeatAnSmtpAttempt(boolean smtpConfirmed)
      throws Exception {
    var address = "reminder@example.test";
    asker.setEmail(address);
    asker.setNotificationsEnabled(true);
    asker.setNotificationsSettings("{\"appointmentNotificationEnabled\":true}");
    users.save(asker);
    actAsCounsellor(counsellor);
    var start = in(2);
    var id = createdAppointment(start, in(3));
    actAsAsker(asker);
    mockMvc
        .perform(
            csrf(put("/users/sessions/" + session.getId() + "/appointments/" + id + "/reminder"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"leadMinutes\":60,\"channels\":[\"email\"]}"))
        .andExpect(status().isOk());
    when(tenantService.getRestrictedTenantDataFresh(TENANT))
        .thenReturn(new RestrictedTenantDTO().id(TENANT).subdomain("synthetic"));
    when(mail.readMailContext(TENANT))
        .thenReturn(
            new de.caritas.cob.userservice.api.service.notification.TenantSystemEmailClient
                .MailContext(true, "PLATFORM", null, false, false));
    var settings = org.mockito.Mockito.mock(PlatformSmtpSettingsProvider.Settings.class);
    when(platformSmtp.requireConfigured())
        .thenThrow(new IllegalStateException("settings unavailable"))
        .thenReturn(settings);
    when(smtp.send(
            org.mockito.ArgumentMatchers.same(settings),
            org.mockito.ArgumentMatchers.eq(address),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(UUID.class)))
        .thenReturn(smtpConfirmed);

    var due = start.minusSeconds(3600);
    dispatch.publish(due);
    org.mockito.Mockito.verifyNoInteractions(smtp);
    dispatch.publish(due.plusSeconds(60));
    org.mockito.Mockito.verify(smtp)
        .send(
            org.mockito.ArgumentMatchers.same(settings),
            org.mockito.ArgumentMatchers.eq(address),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(UUID.class));
    org.mockito.Mockito.clearInvocations(smtp, platformSmtp);
    dispatch.publish(due.plusSeconds(120));
    org.mockito.Mockito.verifyNoInteractions(smtp, platformSmtp);
  }

  @Test
  void aReminderWithNoReadableStartDoesNotBlockLaterDeliveries() throws Exception {
    actAsCounsellor(counsellor);
    var start = in(1);
    var appointment = createdAppointment(start, in(2));
    var url = "/users/sessions/" + session.getId() + "/appointments/" + appointment + "/reminder";
    savePushReminder(url);
    actAsAsker(asker);
    savePushReminder(url);
    var broken = UUID.randomUUID().toString();
    var required =
        "NO"
            .equals(
                reminderDatabase.queryForObject(
                    "select is_nullable from information_schema.columns where table_name='SESSION_APPOINTMENT' and column_name='START_TIME'",
                    String.class));
    if (required)
      reminderDatabase.execute(
          "alter table session_appointment alter column start_time drop not null");
    try {
      reminderDatabase.update(
          "insert into session_appointment(id,session_id,status,end_time,auto_declined,notice_pending,stat_recorded) values (?,?,'SCHEDULED',?,false,false,false)",
          broken,
          session.getId(),
          java.sql.Timestamp.from(in(2)));
      reminderDatabase.update(
          "update personal_reminder set appointment_id=? where appointment_id=? and person_id=?",
          broken,
          appointment,
          counsellor.getId());
      dispatch.publish(start.minusSeconds(900));
      assertThat(feedKeys(asker.getUserId())).hasSize(1);
      assertThat(feedKeys(counsellor.getId())).isEmpty();
    } finally {
      reminderDatabase.update("delete from session_appointment where id=?", broken);
      if (required)
        reminderDatabase.execute(
            "alter table session_appointment alter column start_time set not null");
    }
  }
}
