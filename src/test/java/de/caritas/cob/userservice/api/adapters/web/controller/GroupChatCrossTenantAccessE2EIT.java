package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatAgency;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantAgencyStatus;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserAgency;
import de.caritas.cob.userservice.api.model.UserChat;
import de.caritas.cob.userservice.api.port.in.Messaging;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.tenant.TenantFixtures;
import de.caritas.cob.userservice.api.tenant.TenantResolverService;
import de.caritas.cob.userservice.api.tenant.Tenants;
import de.caritas.cob.userservice.api.tenant.WithTenant;
import jakarta.persistence.EntityManager;
import jakarta.servlet.http.Cookie;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

/**
 * Group chats across Träger (#1237): a counsellor of another Träger must not read or act on a group
 * they are not part of, while members, moderators and same-Beratungsstelle colleagues keep today's
 * access.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("testing")
@Transactional
@Import(TenantFixtures.class)
@WithTenant(GroupChatCrossTenantAccessE2EIT.OWN_TENANT)
class GroupChatCrossTenantAccessE2EIT {

  private static final String CSRF_HEADER = "X-CSRF-Token";
  private static final String CSRF_VALUE = "test";
  private static final Cookie CSRF_COOKIE = new Cookie("CSRF-TOKEN", CSRF_VALUE);

  static final long OWN_TENANT = 1L;
  private static final long FOREIGN_TENANT = 2L;
  private static final long GROUP_AGENCY = 910_001L;
  private static final long OTHER_AGENCY_SAME_TENANT = 910_002L;
  private static final long FOREIGN_AGENCY = 910_003L;

  @Autowired private MockMvc mockMvc;
  @Autowired private EntityManager entityManager;
  @Autowired private TenantFixtures fixtures;
  @Autowired private ConsultantAgencyRepository consultantAgencyRepository;
  @Autowired private ChatRepository chatRepository;
  @Autowired private ChatAgencyRepository chatAgencyRepository;
  @Autowired private GroupChatParticipantRepository participantRepository;
  @Autowired private UserRepository userRepository;

  @MockitoBean private AuthenticatedUser authenticatedUser;
  @MockitoBean private TenantResolverService tenantResolver;
  @MockitoBean private TenantService tenantService;
  @Autowired private AgencyService agencyService;
  @MockitoBean private MatrixSynapseService matrixSynapseService;
  @MockitoSpyBean private GroupChatMembershipService membershipService;
  @MockitoSpyBean private Messaging messaging;

  @Autowired
  private de.caritas.cob.userservice.api.config.apiclient.TenantServiceApiControllerFactory
      ownerFactory;

  @Autowired
  private de.caritas.cob.userservice.api.config.apiclient.AgencyServiceApiControllerFactory
      agencyFactory;

  @Autowired
  @org.springframework.beans.factory.annotation.Qualifier("restTemplate")
  private org.springframework.web.client.RestTemplate externalTransport;

  private de.caritas.cob.userservice.api.testHelper.DpaOwnerHttpFixtures permittedOwner;
  private org.springframework.web.client.RestTemplate previousAgencyTransport;
  private org.springframework.http.client.ClientHttpRequestFactory previousIdentityRequestFactory;
  private org.springframework.test.web.client.MockRestServiceServer agencyHttp;
  private org.springframework.test.web.client.MockRestServiceServer identityHttp;

  private Consultant owner;
  private Consultant foreignCounsellor;
  private Chat group;

  @BeforeEach
  void givenAGroupOfOneTragerAndACounsellorOfAnother() {
    permittedExternalOwnerAndAgencies();
    owner = inTenantAndAgency(OWN_TENANT, GROUP_AGENCY);
    foreignCounsellor = inTenantAndAgency(FOREIGN_TENANT, FOREIGN_AGENCY);

    group =
        chatRepository.save(
            Chat.builder()
                .topic("Self-help group")
                .consultingTypeId(1)
                .initialStartDate(LocalDateTime.now().plusDays(1))
                .startDate(LocalDateTime.now().plusDays(1))
                .duration(60)
                .conversationType(ConversationType.SELF_HELP)
                .matrixRoomId("!group:matrix.test")
                .chatOwner(owner)
                .build());
    chatAgencyRepository.save(new ChatAgency(group, GROUP_AGENCY));
    participantRepository.save(
        GroupChatParticipant.builder()
            .chatId(group.getId())
            .seriesId(group.getId())
            .consultantId(owner.getId())
            .role(ParticipantRole.OWNER)
            .build());

    entityManager.flush();
    entityManager.clear();
  }

  /** Existing permission journeys keep real AVV policy and explicitly permitted owner HTTP. */
  private void permittedExternalOwnerAndAgencies() {
    permittedOwner =
        de.caritas.cob.userservice.api.testHelper.DpaOwnerHttpFixtures.permit(
            ownerFactory, OWN_TENANT);
    previousAgencyTransport =
        (org.springframework.web.client.RestTemplate)
            org.springframework.test.util.ReflectionTestUtils.getField(
                agencyFactory, "restTemplate");
    var transport = new org.springframework.web.client.RestTemplate();
    agencyHttp =
        org.springframework.test.web.client.MockRestServiceServer.bindTo(transport).build();
    org.springframework.test.util.ReflectionTestUtils.setField(
        agencyFactory, "restTemplate", transport);
    agencyHttp
        .expect(
            org.springframework.test.web.client.ExpectedCount.between(0, Integer.MAX_VALUE),
            request ->
                org.junit.jupiter.api.Assertions.assertEquals(
                    org.springframework.http.HttpMethod.GET, request.getMethod()))
        .andRespond(
            request -> {
              String path = request.getURI().getPath();
              String id = path.substring(path.lastIndexOf('/') + 1);
              return org.springframework.test.web.client.response.MockRestResponseCreators
                  .withSuccess(
                      "[{\"id\":"
                          + id
                          + ",\"tenantId\":"
                          + OWN_TENANT
                          + ",\"name\":\"Agency\",\"consultingType\":1}]",
                      org.springframework.http.MediaType.APPLICATION_JSON)
                  .createResponse(request);
            });
    previousIdentityRequestFactory = externalTransport.getRequestFactory();
    identityHttp =
        org.springframework.test.web.client.MockRestServiceServer.bindTo(externalTransport).build();
    identityHttp
        .expect(
            org.springframework.test.web.client.ExpectedCount.between(0, Integer.MAX_VALUE),
            org.springframework.test.web.client.match.MockRestRequestMatchers.anything())
        .andRespond(
            request -> {
              String path = request.getURI().getPath();
              if (path.endsWith("/token"))
                return org.springframework.test.web.client.response.MockRestResponseCreators
                    .withSuccess(
                        "{\"access_token\":\"synthetic-service-token\",\"expires_in\":60,\"refresh_expires_in\":60,\"refresh_token\":\"synthetic-refresh\"}",
                        org.springframework.http.MediaType.APPLICATION_JSON)
                    .createResponse(request);
              if (path.endsWith("/logout"))
                return org.springframework.test.web.client.response.MockRestResponseCreators
                    .withNoContent()
                    .createResponse(request);
              if (path.matches("/tenantadmin/\\d+/permission-policies"))
                // A TenantService that does not know the internal-group-chat recipient scope.
                return org.springframework.test.web.client.response.MockRestResponseCreators
                    .withSuccess(
                        "{\"policies\":{}}", org.springframework.http.MediaType.APPLICATION_JSON)
                    .createResponse(request);
              throw new AssertionError("Unexpected identity HTTP path: " + path);
            });
  }

  @org.junit.jupiter.api.AfterEach
  void restoreExternalHttpFixtures() {
    if (permittedOwner != null) permittedOwner.close();
    org.springframework.test.util.ReflectionTestUtils.setField(
        agencyFactory, "restTemplate", previousAgencyTransport);
    if (previousIdentityRequestFactory != null)
      externalTransport.setRequestFactory(previousIdentityRequestFactory);
    if (agencyHttp != null) agencyHttp.reset();
    if (identityHttp != null) identityHttp.reset();
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void counsellorOfAnotherTragerCannotOpenTheGroupRoom() throws Exception {
    actingAs(foreignCounsellor);

    mockMvc
        .perform(consultantGet("/users/chat/room/" + group.getId()))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void counsellorOfAnotherTragerGetsNothingFromTheSessionRoomLookup() throws Exception {
    actingAs(foreignCounsellor);

    mockMvc
        .perform(consultantGet("/users/sessions/room/" + group.getId()))
        .andExpect(status().isNoContent());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void counsellorOfAnotherTragerGetsNothingWhenAskingByMatrixRoom() throws Exception {
    actingAs(foreignCounsellor);

    mockMvc
        .perform(
            consultantGet("/users/sessions/room").queryParam("roomIds[]", group.getMatrixRoomId()))
        .andExpect(status().isNoContent());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void counsellorOfAnotherTragerCannotReadTheSeriesSchedule() throws Exception {
    actingAs(foreignCounsellor);

    mockMvc
        .perform(
            consultantGet("/users/chat-series/" + group.getId() + "/occurrences")
                .queryParam("from", "2026-01-01T00:00:00Z")
                .queryParam("to", "2027-01-01T00:00:00Z")
                .queryParam("limit", "5"))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void theOwnerCanReadTheSeriesSchedule() throws Exception {
    actingAs(owner);

    mockMvc.perform(occurrenceGet()).andExpect(status().isOk());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.USER_DEFAULT)
  void assignedAdviceSeekerCanReadTheScheduleBeforeJoiningFromAnotherTrager() throws Exception {
    var participant = anAdviceSeekerWithMatrixId(FOREIGN_TENANT, "@scheduled:matrix.test");
    assignToGroup(participant);
    actingAs(participant);

    mockMvc
        .perform(occurrenceGet())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].seriesId", is(group.getId().intValue())))
        .andExpect(jsonPath("$[0].duration", is(60)));
    mockMvc
        .perform(consultantPost("/users/chat-series/" + group.getId() + "/occurrences/skip"))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.USER_DEFAULT)
  void sameAgencyDoesNotGrantAnAdviceSeekerTheSchedule() throws Exception {
    var outsider = anAdviceSeekerWithMatrixId(OWN_TENANT, "@outsider:matrix.test");
    entityManager.persist(new UserAgency(outsider, GROUP_AGENCY));
    entityManager.flush();
    entityManager.clear();
    actingAs(outsider);

    mockMvc.perform(occurrenceGet()).andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.USER_DEFAULT)
  void evenAnAssignedAdviceSeekerCannotReadAMembersOnlySchedule() throws Exception {
    var participant = anAdviceSeekerWithMatrixId(OWN_TENANT, "@invalid-membership:matrix.test");
    var storedGroup = chatRepository.findById(group.getId()).orElseThrow();
    storedGroup.setConversationType(ConversationType.INTERNAL_GROUP);
    storedGroup.setMembersOnly(true);
    chatRepository.save(storedGroup);
    assignToGroup(participant);
    actingAs(participant);

    mockMvc.perform(occurrenceGet()).andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.ANONYMOUS_DEFAULT)
  void anAnonymousAdviceSeekerCannotReadTheSchedule() throws Exception {
    mockMvc.perform(occurrenceGet()).andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void counsellorOfAnotherTragerCannotReadTheChatInfo() throws Exception {
    actingAs(foreignCounsellor);

    mockMvc
        .perform(consultantGet("/users/chat/" + group.getId()))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT, AuthorityValue.START_CHAT})
  void counsellorOfAnotherTragerCannotStartTheGroup() throws Exception {
    actingAs(foreignCounsellor);

    mockMvc
        .perform(consultantPut("/users/chat/" + group.getId() + "/start"))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT, AuthorityValue.START_CHAT})
  void theOwnerCanStartTheGroup() throws Exception {
    actingAs(owner);

    mockMvc
        .perform(consultantPut("/users/chat/" + group.getId() + "/start"))
        .andExpect(status().isOk());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void counsellorOfAnotherTragerCannotJoinAStartedGroup() throws Exception {
    givenTheGroupIsStarted();
    actingAs(foreignCounsellor);

    mockMvc
        .perform(consultantPut("/users/chat/" + group.getId() + "/join"))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void theOwnerCanJoinAStartedGroup() throws Exception {
    givenTheGroupIsStarted();
    actingAs(owner);
    doReturn(group.getMatrixRoomId()).when(membershipService).resolveMatrixRoomId(any(Chat.class));
    when(matrixSynapseService.getRoomMembers(group.getMatrixRoomId()))
        .thenReturn(Optional.of(List.of()));
    doReturn(true)
        .when(membershipService)
        .addMemberToRoom(any(Chat.class), eq(owner.getMatrixUserId()));

    // The join locks the circle in a transaction of its own, so it has to be committed.
    TestTransaction.flagForCommit();
    TestTransaction.end();
    try {
      mockMvc
          .perform(consultantPut("/users/chat/" + group.getId() + "/join"))
          .andExpect(status().isOk());
    } finally {
      removeTheCommittedGroup();
    }
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void counsellorOfAnotherTragerCannotListTheMembersOfAStartedGroup() throws Exception {
    givenTheGroupIsStarted();
    actingAs(foreignCounsellor);

    mockMvc
        .perform(consultantGet("/users/chat/" + group.getId() + "/members"))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void theOwnerCanListMembersOfAStartedGroup() throws Exception {
    givenTheGroupIsStarted();
    actingAs(owner);
    doReturn(group.getMatrixRoomId()).when(membershipService).resolveMatrixRoomId(any(Chat.class));
    doReturn(List.of()).when(membershipService).resolveHumanMembers(group.getMatrixRoomId());

    mockMvc
        .perform(consultantGet("/users/chat/" + group.getId() + "/members"))
        .andExpect(status().isOk());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT, AuthorityValue.UPDATE_CHAT})
  void counsellorOfAnotherTragerCannotBanAnAdviceSeekerFromTheGroup() throws Exception {
    var adviceSeeker = anAdviceSeekerWithMatrixId(OWN_TENANT, "@seeker:matrix.test");
    actingAs(foreignCounsellor);

    mockMvc
        .perform(
            consultantPost(
                "/users/" + adviceSeeker.getMatrixUserId() + "/chat/" + group.getId() + "/ban"))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT, AuthorityValue.UPDATE_CHAT})
  void theOwnerCanBanAnAdviceSeekerFromTheGroup() throws Exception {
    var adviceSeeker = anAdviceSeekerWithMatrixId(OWN_TENANT, "@seeker:matrix.test");
    actingAs(owner);
    doReturn(true).when(messaging).banUserFromChat(adviceSeeker.getUserId(), group.getId());

    mockMvc
        .perform(
            consultantPost(
                "/users/" + adviceSeeker.getMatrixUserId() + "/chat/" + group.getId() + "/ban"))
        .andExpect(status().isNoContent());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void aCounsellorOfAnotherTragerLinkedToTheGroupsAgencyIdIsStillRefused() throws Exception {
    // Agency ids are not scoped per Träger in this service; the Träger check must hold on its own.
    var strayLink = inTenantAndAgency(FOREIGN_TENANT, GROUP_AGENCY);
    actingAs(strayLink);

    mockMvc
        .perform(consultantGet("/users/chat/room/" + group.getId()))
        .andExpect(status().isForbidden());
    mockMvc
        .perform(consultantGet("/users/chat/" + group.getId()))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void theOwnerOpensTheGroupRoom() throws Exception {
    actingAs(owner);

    mockMvc
        .perform(consultantGet("/users/chat/room/" + group.getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("sessions[0].chat.id", is(group.getId().intValue())));
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void aColleagueOfTheSameBeratungsstelleKeepsTodaysAccess() throws Exception {
    var colleague = inTenantAndAgency(OWN_TENANT, GROUP_AGENCY);
    actingAs(colleague);

    mockMvc.perform(consultantGet("/users/chat/room/" + group.getId())).andExpect(status().isOk());
    mockMvc.perform(consultantGet("/users/chat/" + group.getId())).andExpect(status().isOk());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void aCoModeratorFromAnotherBeratungsstelleSeesTheGroup() throws Exception {
    var coModerator = inTenantAndAgency(OWN_TENANT, OTHER_AGENCY_SAME_TENANT);
    givenParticipant(coModerator, ParticipantRole.CO_MODERATOR);
    actingAs(coModerator);

    mockMvc.perform(consultantGet("/users/chat/room/" + group.getId())).andExpect(status().isOk());
    mockMvc.perform(consultantGet("/users/chat/" + group.getId())).andExpect(status().isOk());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void aCounsellorOfAnotherTragerWhoWasAdmittedAsMemberSeesTheGroup() throws Exception {
    givenParticipant(foreignCounsellor, ParticipantRole.PARTICIPANT);
    actingAs(foreignCounsellor);

    mockMvc.perform(consultantGet("/users/chat/room/" + group.getId())).andExpect(status().isOk());
    mockMvc.perform(consultantGet("/users/chat/" + group.getId())).andExpect(status().isOk());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void anAdmittedMemberOfAnotherTragerIsNoModerator() throws Exception {
    givenTheGroupIsStarted();
    givenParticipant(foreignCounsellor, ParticipantRole.PARTICIPANT);
    actingAs(foreignCounsellor);

    mockMvc
        .perform(consultantPut("/users/chat/" + group.getId() + "/verify"))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void aCoModeratorFromAnotherBeratungsstelleIsAModerator() throws Exception {
    givenTheGroupIsStarted();
    var coModerator = inTenantAndAgency(OWN_TENANT, OTHER_AGENCY_SAME_TENANT);
    givenParticipant(coModerator, ParticipantRole.CO_MODERATOR);
    actingAs(coModerator);

    mockMvc
        .perform(consultantPut("/users/chat/" + group.getId() + "/verify"))
        .andExpect(status().isOk());
  }

  private Consultant inTenantAndAgency(long tenantId, long agencyId) {
    return Tenants.in(
        tenantId,
        () -> {
          var consultant = fixtures.consultant(tenantId);
          consultantAgencyRepository.save(
              ConsultantAgency.builder()
                  .consultant(consultant)
                  .agencyId(agencyId)
                  .tenantId(tenantId)
                  .status(ConsultantAgencyStatus.CREATED)
                  .build());
          // Load the saved agency assignment on the next read, just as a new request would.
          entityManager.flush();
          entityManager.clear();
          return consultant;
        });
  }

  private void actingAs(Consultant consultant) {
    Tenants.actIn(consultant.getTenantId());
    when(authenticatedUser.getTenantId()).thenReturn(consultant.getTenantId());
    when(authenticatedUser.getUserId()).thenReturn(consultant.getId());
    when(authenticatedUser.getUsername()).thenReturn(consultant.getUsername());
    when(authenticatedUser.isConsultant()).thenReturn(true);
    when(authenticatedUser.isAdviceSeeker()).thenReturn(false);
    when(authenticatedUser.getRoles()).thenReturn(Set.of(UserRole.CONSULTANT.getValue()));
    when(authenticatedUser.getGrantedAuthorities())
        .thenReturn(Set.of(AuthorityValue.CONSULTANT_DEFAULT));
  }

  private void actingAs(User user) {
    Tenants.actIn(user.getTenantId());
    when(authenticatedUser.getTenantId()).thenReturn(user.getTenantId());
    when(authenticatedUser.getUserId()).thenReturn(user.getUserId());
    when(authenticatedUser.isAdviceSeeker()).thenReturn(true);
    when(authenticatedUser.getRoles()).thenReturn(Set.of(UserRole.USER.getValue()));
  }

  private void assignToGroup(User user) {
    entityManager.persist(UserChat.builder().user(user).chat(group).build());
    entityManager.flush();
    entityManager.clear();
  }

  private MockHttpServletRequestBuilder occurrenceGet() {
    var start = group.getStartDate().atOffset(ZoneOffset.UTC);
    return consultantGet("/users/chat-series/" + group.getId() + "/occurrences")
        .queryParam("from", start.minusDays(1).toString())
        .queryParam("to", start.plusDays(1).toString())
        .queryParam("limit", "5");
  }

  private void givenParticipant(Consultant consultant, ParticipantRole role) {
    participantRepository.save(
        GroupChatParticipant.builder()
            .chatId(group.getId())
            .seriesId(group.getId())
            .consultantId(consultant.getId())
            .role(role)
            .build());
    entityManager.flush();
    entityManager.clear();
  }

  private void removeTheCommittedGroup() {
    TestTransaction.start();
    TestTransaction.flagForCommit();
    participantRepository.deleteAll(participantRepository.findBySeriesId(group.getId()));
    entityManager
        .createQuery("delete from ChatAgency a where a.chat.id = :id")
        .setParameter("id", group.getId())
        .executeUpdate();
    entityManager
        .createQuery("delete from Chat c where c.id = :id")
        .setParameter("id", group.getId())
        .executeUpdate();
    fixtures.removeAll();
    TestTransaction.end();
  }

  private void givenTheGroupIsStarted() {
    var started = chatRepository.findById(group.getId()).orElseThrow();
    started.setActive(true);
    chatRepository.save(started);
    entityManager.flush();
    entityManager.clear();
  }

  private User anAdviceSeekerWithMatrixId(long tenantId, String matrixUserId) {
    return Tenants.in(
        tenantId,
        () -> {
          var adviceSeeker = fixtures.adviceSeeker(tenantId);
          adviceSeeker.setMatrixUserId(matrixUserId);
          var saved = userRepository.save(adviceSeeker);
          entityManager.flush();
          entityManager.clear();
          return saved;
        });
  }

  private MockHttpServletRequestBuilder consultantPut(String path) {
    return put(path).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE);
  }

  private MockHttpServletRequestBuilder consultantPost(String path) {
    return post(path).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE);
  }

  private MockHttpServletRequestBuilder consultantGet(String path) {
    return get(path)
        .cookie(CSRF_COOKIE)
        .header(CSRF_HEADER, CSRF_VALUE)
        .accept(MediaType.APPLICATION_JSON);
  }
}
