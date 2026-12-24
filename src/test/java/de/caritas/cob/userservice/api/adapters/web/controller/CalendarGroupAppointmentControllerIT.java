package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.facade.InternalSubsetChatFacade;
import de.caritas.cob.userservice.api.facade.InternalSubsetChatFacade.OpenedRoom;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.ChatAgency;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.MatrixCallObservation;
import de.caritas.cob.userservice.api.model.MatrixCallObservationEnd;
import de.caritas.cob.userservice.api.port.out.CalendarAutoAcceptRepository;
import de.caritas.cob.userservice.api.port.out.CalendarColleagueAppointmentRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.calendar.CalendarPolicy;
import de.caritas.cob.userservice.api.service.calendar.CalendarPolicyResolver;
import de.caritas.cob.userservice.api.service.calendar.CalendarVisibilityScope;
import de.caritas.cob.userservice.api.tenant.TenantFixtures;
import de.caritas.cob.userservice.api.tenant.TenantResolverService;
import de.caritas.cob.userservice.api.tenant.Tenants;
import de.caritas.cob.userservice.api.tenant.WithTenant;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Appointments between two counsellors (ORISO-Frontend#2305) through the real security chain,
 * controller, services and database; the internal chat room is staged.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(
    properties = {
      "multitenancy.enabled=true",
      "matrix.encryption-enabled=true",
      "calendar.groups.matrix-identity-tenants=1"
    })
@Import(TenantFixtures.class)
@WithTenant(CalendarGroupAppointmentControllerIT.TENANT)
@WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
@SuppressWarnings("unchecked")
class CalendarGroupAppointmentControllerIT {

  static final long TENANT = 1L;
  private static final long AGENCY = 9831L;
  private static final String CSRF_HEADER = "X-CSRF-Token";
  private static final String CSRF_VALUE = "test";
  private static final Cookie CSRF_COOKIE = new Cookie("CSRF-TOKEN", CSRF_VALUE);
  private static final ObjectMapper JSON = new ObjectMapper();

  @Autowired private de.caritas.cob.userservice.api.port.out.CalendarGroupRepository groups;
  @Autowired private de.caritas.cob.userservice.api.port.out.SessionRepository sessions;
  @Autowired private de.caritas.cob.userservice.api.port.out.UserChatRepository userChats;
  @Autowired private de.caritas.cob.userservice.api.port.out.ChatRepository chats;
  @Autowired private ChatAgencyRepository chatAgencies;

  @Autowired private de.caritas.cob.userservice.api.service.calendar.CalendarRoomAccess roomAccess;

  @Autowired
  private de.caritas.cob.userservice.api.service.matrixrtc.MatrixRtcCallPolicyService policy;

  @Autowired private TenantFixtures fixtures;
  @Autowired private de.caritas.cob.userservice.api.port.out.UserRepository users;

  @Autowired
  private de.caritas.cob.userservice.api.service.calendar.CalendarGroupRooms calendarRooms;

  @Autowired private de.caritas.cob.userservice.api.service.sessionlist.ChatListService chatService;
  @Autowired private MockMvc mockMvc;

  @Autowired
  private de.caritas.cob.userservice.api.port.out.MatrixCallObservationRepository observations;

  @Autowired
  private de.caritas.cob.userservice.api.port.out.MatrixCallObservationEndRepository
      observationEnds;

  @Autowired private CalendarColleagueAppointmentRepository meetings;
  @Autowired private CalendarAutoAcceptRepository autoAccept;

  @MockitoBean de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository calls;
  @MockitoBean de.caritas.cob.userservice.api.service.matrixrtc.CallParticipantEviction eviction;
  @MockitoBean TenantService tenantService;
  @MockitoBean TenantResolverService tenantResolverService;
  @MockitoBean AgencyService agencyService;
  @MockitoBean MatrixSynapseService matrixSynapseService;
  @MockitoBean CalendarPolicyResolver policies;
  @MockitoBean InternalSubsetChatFacade rooms;

  @MockitoBean(answers = Answers.CALLS_REAL_METHODS)
  AuthenticatedUser caller;

  private Consultant counsellor;
  private Consultant colleague;
  private Consultant third;

  @BeforeEach
  void seed() {
    when(tenantService.getRestrictedTenantData(anyLong()))
        .thenReturn(new RestrictedTenantDTO().subdomain("synthetic"));
    when(agencyService.getAgencies(anyList()))
        .thenReturn(List.of(new AgencyDTO().id(AGENCY).name("Synthetic Centre")));
    when(policies.resolve(any()))
        .thenReturn(new CalendarPolicy(CalendarVisibilityScope.AGENCY, true));
    when(rooms.open(any(), any())).thenReturn(new OpenedRoom("!pair:synthetic", 4711L, true));
    when(rooms.reachableColleagues(any(), any()))
        .thenAnswer(
            call ->
                ((java.util.Collection<Consultant>) call.getArgument(1))
                    .stream().map(Consultant::getId).collect(java.util.stream.Collectors.toSet()));
    counsellor = fixtures.consultant(TENANT, AGENCY);
    colleague = fixtures.consultant(TENANT, AGENCY);
    third = fixtures.consultant(TENANT, AGENCY);
  }

  @AfterEach
  void removeSeededRows() {
    Tenants.acrossAll(
        () -> {
          groups.deleteAll();
          meetings.deleteAll();
          autoAccept.deleteAll();
          observations.deleteAll();
          observationEnds.deleteAll();
        });
    fixtures.removeAll();
  }

  @Test
  void invitationIsPrivateAndAnswersAreIndependent() throws Exception {
    var alice = fixtures.adviceSeeker(TENANT);
    var bob = fixtures.adviceSeeker(TENANT);
    var a = fixtures.session(alice, AGENCY, counsellor);
    var b = fixtures.session(bob, AGENCY, counsellor);
    actAs(counsellor);
    var path = "/users/calendar/group-appointments";
    var body =
        Map.of(
            "sessionIds",
            List.of(a.getId(), b.getId()),
            "kind",
            "ONSITE",
            "start",
            in(24).toString(),
            "end",
            in(25).toString());
    var created =
        mockMvc
            .perform(
                csrf(post(path))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(JSON.writeValueAsString(body)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse();
    var createdEntry =
        JSON.readValue(created.getContentAsString(), new TypeReference<Map<String, Object>>() {});
    assertThat((List<?>) createdEntry.get("noticeSessionIds"))
        .extracting(Object::toString)
        .containsExactlyInAnyOrder(a.getId().toString(), b.getId().toString());
    mockMvc
        .perform(
            csrf(post(path))
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(body)))
        .andExpect(status().isConflict());
    actAs(third);
    mockMvc
        .perform(
            csrf(post(path))
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(body)))
        .andExpect(status().isNotFound());
    actAs(counsellor);
    var owner = list(entries()).getFirst();
    assertThat((List<?>) owner.get("sessionIds")).hasSize(2);
    assertThat(owner.get("participantCount")).isEqualTo(3);
    var preview = JSON.valueToTree(owner.get("participants"));
    assertThat(preview.findValuesAsText("id"))
        .containsExactlyInAnyOrder(counsellor.getId(), alice.getUserId(), bob.getUserId());
    assertThat(preview.toString())
        .contains(alice.getUsername(), bob.getUsername())
        .doesNotContain(alice.getEmail(), bob.getEmail());
    var id = owner.get("id");
    actAs(third);
    mockMvc
        .perform(
            csrf(post(path + "/" + id + "/join"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
        .andExpect(status().isNotFound());
    Tenants.actAs(caller, alice.getUserId(), TENANT, UserRole.USER);
    var invitation = list(entries()).getFirst();
    assertThat(invitation.get("participantCount")).isEqualTo(3);
    assertThat(invitation.get("participants")).isNull();
    assertThat(invitation.get("id")).isEqualTo(id);
    assertThat(invitation).doesNotContainKeys("sessionIds", "noticeSessionIds", "invitees");
    assertThat(invitation.toString()).doesNotContain(bob.getUserId(), bob.getUsername());
    mockMvc.perform(csrf(post(path + "/" + id + "/decline"))).andExpect(status().isNoContent());
    assertThat(list(entries())).isEmpty();
    var closed = Tenants.in(TENANT, () -> sessions.findById(a.getId()).orElseThrow());
    closed.setStatus(de.caritas.cob.userservice.api.model.Session.SessionStatus.DONE);
    Tenants.in(TENANT, () -> sessions.save(closed));
    Tenants.actAs(caller, bob.getUserId(), TENANT, UserRole.USER);
    mockMvc.perform(csrf(post(path + "/" + id + "/accept"))).andExpect(status().isOk());
    assertThat(list(entries()).getFirst().get("colleagueStatus")).isEqualTo("CONFIRMED");
  }

  @Test
  void matrixRoomRequiresConfirmedMembershipConsentAndRunningSlot() throws Exception {
    var alice = fixtures.adviceSeeker(TENANT);
    alice.setMatrixUserId("@alice:synthetic.oriso.test");
    users.save(alice);
    var bob = fixtures.adviceSeeker(TENANT);
    var a = fixtures.session(alice, AGENCY, counsellor);
    var b = fixtures.session(bob, AGENCY, counsellor);
    actAs(counsellor);
    var path = "/users/calendar/group-appointments";
    var body =
        Map.of(
            "sessionIds",
            List.of(a.getId(), b.getId()),
            "kind",
            "VIDEO",
            "start",
            in(24).toString(),
            "end",
            in(25).toString());
    mockMvc
        .perform(
            csrf(post(path))
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(body)))
        .andExpect(status().isCreated());
    var id = java.util.UUID.fromString(list(entries()).getFirst().get("id").toString());
    var route = path + "/" + id;
    mockMvc.perform(join(route, true)).andExpect(status().isConflict());
    var row = groups.findById(id).orElseThrow();
    row.setStart(java.time.Instant.now().minusSeconds(60));
    row.setEnd(java.time.Instant.now().plusSeconds(600));
    groups.save(row);
    var created =
        new de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateRoomResponseDTO();
    created.setRoomId("!appointment:synthetic.oriso.test");
    when(matrixSynapseService.createPrivateAppointmentRoom(any()))
        .thenReturn(org.springframework.http.ResponseEntity.ok(created));
    when(matrixSynapseService.getRoomMembers(any())).thenReturn(java.util.Optional.of(List.of()));
    when(matrixSynapseService.loginAsUserAccessToken(any())).thenReturn("synthetic");
    when(matrixSynapseService.joinRoom(any(), any())).thenReturn(true);
    when(matrixSynapseService.purgeRoom(any())).thenReturn(true);
    mockMvc.perform(join(route, false)).andExpect(status().isForbidden());
    try {
      mockMvc.perform(join(route, true)).andExpect(status().isOk());
      var chatId = groups.findById(id).orElseThrow().getChatId();
      Tenants.in(
          TENANT,
          () -> {
            var links = chatAgencies.findByChat_Id(chatId);
            assertThat(links).extracting(ChatAgency::getAgencyId).containsExactly(AGENCY);
            chatAgencies.deleteAll(links);
          });
      // Reopening a room created before the fix restores its agency exactly once.
      mockMvc.perform(join(route, true)).andExpect(status().isOk());
      mockMvc.perform(join(route, true)).andExpect(status().isOk());
      Tenants.in(
          TENANT,
          () ->
              assertThat(chatAgencies.findByChat_Id(chatId))
                  .extracting(ChatAgency::getAgencyId)
                  .containsExactly(AGENCY));
      Tenants.actAs(caller, alice.getUserId(), TENANT, UserRole.USER);
      mockMvc.perform(join(route, true)).andExpect(status().isNotFound());
      mockMvc.perform(csrf(post(route + "/accept"))).andExpect(status().isOk());
      mockMvc.perform(join(route, true)).andExpect(status().isOk());
      Tenants.in(
          TENANT,
          () -> {
            assertThat(chatService.getChatsForUserId(alice.getUserId())).hasSize(1);
            assertThat(chatService.getChatsForUserId(bob.getUserId())).isEmpty();
            assertThat(
                    chatService.getChatSessionsForConsultantByRoomIds(
                        Set.of(created.getRoomId()), counsellor))
                .hasSize(1);
            assertThat(
                    chatService.getChatSessionsForConsultantByRoomIds(
                        Set.of(created.getRoomId()), third))
                .isEmpty();
          });
      var present = new java.util.concurrent.atomic.AtomicBoolean(true);
      when(matrixSynapseService.getRoomMembers(created.getRoomId()))
          .thenAnswer(
              call ->
                  java.util.Optional.of(
                      present.get()
                          ? List.of(alice.getMatrixUserId(), counsellor.getMatrixUserId())
                          : List.of(counsellor.getMatrixUserId())));
      when(matrixSynapseService.leaveRoom(created.getRoomId(), "synthetic"))
          .thenAnswer(
              call -> {
                present.set(false);
                return true;
              });
      var closed = Tenants.in(TENANT, () -> sessions.findById(a.getId()).orElseThrow());
      closed.setStatus(de.caritas.cob.userservice.api.model.Session.SessionStatus.DONE);
      Tenants.in(TENANT, () -> sessions.save(closed));
      var access = policy.resolve(created.getRoomId(), alice.getMatrixUserId());
      assertThat(access.audioAllowed()).isFalse();
      assertThat(access.videoAllowed()).isFalse();
      Tenants.in(
          TENANT,
          () -> {
            assertThat(chatService.getChatsForUserId(alice.getUserId())).isEmpty();
          });
      when(calls.findCalendarMediaRooms(created.getRoomId()))
          .thenReturn(List.of("!media:synthetic.oriso.test"));
      when(eviction.confirmEviction(any(), any())).thenReturn(false, true);
      calendarRooms.closeExpired();
      assertThat(present.get()).isFalse();
      assertThat(userChats.findByUser(alice)).hasSize(1);
      calendarRooms.closeExpired();
      assertThat(present.get()).isFalse();
      assertThat(userChats.findByUser(alice)).isEmpty();
      assertThat(groups.findById(id).orElseThrow().getChatId()).isNotNull();
      org.mockito.Mockito.verify(matrixSynapseService).createPrivateAppointmentRoom(any());
      // A call held in the room, and one of another chat that must stay (#1627).
      recordCall("closing", chatId, counsellor.getMatrixUserId());
      recordCall("other", chatId + 100_000, counsellor.getMatrixUserId());
    } finally {
      row = groups.findById(id).orElseThrow();
      row.setEnd(java.time.Instant.now().minusSeconds(1));
      groups.save(row);
      calendarRooms.closeExpired();
    }
    mockMvc.perform(join(route, true)).andExpect(status().isConflict());
    org.mockito.Mockito.verify(matrixSynapseService).purgeRoom(created.getRoomId());
    assertThat(groups.findById(id).orElseThrow().getChatId()).isNull();
    // #1627: the chat is deleted, so the ids in its call records go at once.
    Tenants.acrossAll(
        () -> {
          assertThat(observations.findAll())
              .extracting(MatrixCallObservation::getCallId)
              .containsExactly("other");
          assertThat(observationEnds.findAll())
              .extracting(MatrixCallObservationEnd::getCallId)
              .containsExactly("other");
        });
  }

  private void recordCall(String callId, long chatId, String matrixId) {
    long now = System.currentTimeMillis();
    Tenants.in(
        TENANT,
        () -> {
          observations.save(
              MatrixCallObservation.builder()
                  .origin(MatrixCallObservation.ORIGIN_CREATOR_REGISTRATION)
                  .sourceRoomId("!appointment:synthetic.oriso.test")
                  .callId(callId)
                  .mediaRoomId("!" + callId + ":synthetic.oriso.test")
                  .creatorMatrixId(matrixId)
                  .tenantId(TENANT)
                  .chatId(chatId)
                  .registeredAt(now)
                  .lastSeenAt(now)
                  .expiresAt(now + 60_000)
                  .endedAt(now)
                  .build());
          observationEnds.save(
              MatrixCallObservationEnd.builder()
                  .sourceRoomId("!appointment:synthetic.oriso.test")
                  .callId(callId)
                  .actorMatrixId(matrixId)
                  .tenantId(TENANT)
                  .chatId(chatId)
                  .endedAt(now)
                  .build());
        });
  }

  /** #1845: a handover during the call cuts only that person; a refused removal is retried. */
  @Test
  void handoverDuringTheCallRemovesOnlyThatSeekerAndRetriesARefusedRemoval() throws Exception {
    var alice = fixtures.adviceSeeker(TENANT);
    alice.setMatrixUserId("@alice:synthetic.oriso.test");
    users.save(alice);
    var bob = fixtures.adviceSeeker(TENANT);
    var a = fixtures.session(alice, AGENCY, counsellor);
    var b = fixtures.session(bob, AGENCY, counsellor);
    actAs(counsellor);
    var path = "/users/calendar/group-appointments";
    var body =
        Map.of(
            "sessionIds",
            List.of(a.getId(), b.getId()),
            "kind",
            "VIDEO",
            "start",
            in(24).toString(),
            "end",
            in(25).toString());
    mockMvc
        .perform(
            csrf(post(path))
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(body)))
        .andExpect(status().isCreated());
    var id = java.util.UUID.fromString(list(entries()).getFirst().get("id").toString());
    var route = path + "/" + id;
    var row = groups.findById(id).orElseThrow();
    row.setStart(java.time.Instant.now().minusSeconds(60));
    row.setEnd(java.time.Instant.now().plusSeconds(600));
    groups.save(row);
    var created =
        new de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateRoomResponseDTO();
    created.setRoomId("!handover:synthetic.oriso.test");
    when(matrixSynapseService.createPrivateAppointmentRoom(any()))
        .thenReturn(org.springframework.http.ResponseEntity.ok(created));
    when(matrixSynapseService.getRoomMembers(any())).thenReturn(java.util.Optional.of(List.of()));
    when(matrixSynapseService.loginAsUserAccessToken(any())).thenReturn("synthetic");
    when(matrixSynapseService.joinRoom(any(), any())).thenReturn(true);
    when(matrixSynapseService.purgeRoom(any())).thenReturn(true);
    try {
      mockMvc.perform(join(route, true)).andExpect(status().isOk());
      Tenants.actAs(caller, alice.getUserId(), TENANT, UserRole.USER);
      mockMvc.perform(csrf(post(route + "/accept"))).andExpect(status().isOk());
      mockMvc.perform(join(route, true)).andExpect(status().isOk());
      var present = new java.util.concurrent.atomic.AtomicBoolean(true);
      var departures = new java.util.concurrent.atomic.AtomicInteger();
      when(matrixSynapseService.getRoomMembers(created.getRoomId()))
          .thenAnswer(
              call ->
                  java.util.Optional.of(
                      present.get()
                          ? List.of(alice.getMatrixUserId(), counsellor.getMatrixUserId())
                          : List.of(counsellor.getMatrixUserId())));
      // Synapse refuses the first departure; the next sweep must try again.
      when(matrixSynapseService.leaveRoom(created.getRoomId(), "synthetic"))
          .thenAnswer(
              call -> {
                if (departures.incrementAndGet() == 1) return false;
                present.set(false);
                return true;
              });
      var handedOver = Tenants.in(TENANT, () -> sessions.findById(a.getId()).orElseThrow());
      handedOver.setConsultant(colleague);
      Tenants.in(TENANT, () -> sessions.save(handedOver));
      // The roster that call admission, room listings and the sweep all read: the counsellor
      // stays for the remaining advice seeker, the handed-over one is out.
      var chatId = groups.findById(id).orElseThrow().getChatId();
      var chat = Tenants.in(TENANT, () -> chats.findById(chatId).orElseThrow());
      assertThat(Tenants.in(TENANT, () -> roomAccess.admitted(chat)))
          .containsKey(counsellor.getId())
          .doesNotContainKey(alice.getUserId());
      Tenants.in(
          TENANT, () -> assertThat(chatService.getChatsForUserId(alice.getUserId())).isEmpty());
      mockMvc.perform(join(route, true)).andExpect(status().isNotFound());
      calendarRooms.closeExpired();
      assertThat(present.get()).isTrue();
      assertThat(userChats.findByUser(alice)).hasSize(1);
      calendarRooms.closeExpired();
      assertThat(present.get()).isFalse();
      assertThat(userChats.findByUser(alice)).isEmpty();
      assertThat(groups.findById(id).orElseThrow().getChatId()).isNotNull();
    } finally {
      row = groups.findById(id).orElseThrow();
      row.setEnd(java.time.Instant.now().minusSeconds(1));
      groups.save(row);
      calendarRooms.closeExpired();
    }
  }

  /**
   * #1845 review: only what the slot search counts as busy blocks a group appointment, not every
   * entry of the own calendar; an unanswered invitation from a colleague is not busy time.
   */
  @Test
  void anUnansweredColleagueInvitationDoesNotBlockTheSlot() throws Exception {
    var a = fixtures.session(fixtures.adviceSeeker(TENANT), AGENCY, counsellor);
    var b = fixtures.session(fixtures.adviceSeeker(TENANT), AGENCY, counsellor);
    actAs(colleague);
    mockMvc
        .perform(
            csrf(post("/users/calendar/colleague-appointments"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    JSON.writeValueAsString(
                        Map.of(
                            "colleagueId", counsellor.getId(),
                            "start", in(24).toString(),
                            "end", in(25).toString(),
                            "kind", "ONSITE"))))
        .andExpect(status().isCreated());
    actAs(counsellor);
    assertThat(list(entries())).as("the invitation is in the own calendar").hasSize(1);

    mockMvc
        .perform(
            csrf(post("/users/calendar/group-appointments"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(groupBody(List.of(a.getId(), b.getId()), 24))))
        .andExpect(status().isCreated());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "true,true",
    "false,true",
    "true,false",
    "false,false"
  })
  void movingTheGroupCannotReinviteAnIneligibleParticipant(boolean transferred, boolean declined)
      throws Exception {
    var alice = fixtures.adviceSeeker(TENANT);
    var bob = fixtures.adviceSeeker(TENANT);
    var a = fixtures.session(alice, AGENCY, counsellor);
    var b = fixtures.session(bob, AGENCY, counsellor);
    var ids = List.of(a.getId(), b.getId());
    var path = "/users/calendar/group-appointments";
    actAs(counsellor);
    mockMvc
        .perform(
            csrf(post(path))
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(groupBody(ids, 24))))
        .andExpect(status().isCreated());
    var route = path + "/" + list(entries()).getFirst().get("id");
    Tenants.actAs(caller, alice.getUserId(), TENANT, UserRole.USER);
    if (declined) mockMvc.perform(csrf(post(route + "/decline"))).andExpect(status().isNoContent());
    Tenants.in(
        TENANT,
        () -> {
          var stale = sessions.findById(a.getId()).orElseThrow();
          if (transferred) stale.setConsultant(colleague);
          else stale.setStatus(de.caritas.cob.userservice.api.model.Session.SessionStatus.DONE);
          return sessions.save(stale);
        });
    assertThat(list(entries()))
        .as("the former participant immediately loses calendar access")
        .isEmpty();
    actAs(counsellor);
    var moved = moveGroup(route, ids, 26);
    Tenants.actAs(caller, alice.getUserId(), TENANT, UserRole.USER);
    assertThat(list(entries())).isEmpty();
    assertThat((List<?>) moved.get("sessionIds"))
        .extracting(Object::toString)
        .containsExactly(b.getId().toString());
    assertThat((List<?>) moved.get("noticeSessionIds"))
        .extracting(Object::toString)
        .containsExactly(b.getId().toString());
    assertThat((List<?>) moved.get("invitees")).hasSize(1);
    Tenants.actAs(caller, bob.getUserId(), TENANT, UserRole.USER);
    mockMvc.perform(csrf(post(route + "/accept"))).andExpect(status().isOk());
    assertThat(list(entries()).getFirst().get("colleagueStatus")).isEqualTo("CONFIRMED");
    actAs(counsellor);
    moveGroup(route, List.of(b.getId()), 28);
    Tenants.actAs(caller, bob.getUserId(), TENANT, UserRole.USER);
    assertThat(list(entries()).getFirst().get("colleagueStatus")).isEqualTo("PENDING");
    mockMvc.perform(csrf(post(route + "/accept"))).andExpect(status().isOk());
    actAs(counsellor);
    var result = list(entries()).getFirst();
    assertThat(result.get("colleagueStatus")).isEqualTo("CONFIRMED");
    assertThat((List<?>) result.get("invitees")).hasSize(1);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"true", "false", "absent"})
  void cancellationReturnsOnlyCurrentRecipientsWhenRequested(String includeRecipients)
      throws Exception {
    var a = fixtures.session(fixtures.adviceSeeker(TENANT), AGENCY, counsellor);
    var b = fixtures.session(fixtures.adviceSeeker(TENANT), AGENCY, counsellor);
    var c = fixtures.session(fixtures.adviceSeeker(TENANT), AGENCY, counsellor);
    var path = "/users/calendar/group-appointments";
    actAs(counsellor);
    mockMvc
        .perform(
            csrf(post(path))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    JSON.writeValueAsString(
                        groupBody(List.of(a.getId(), b.getId(), c.getId()), 24))))
        .andExpect(status().isCreated());
    var route = path + "/" + list(entries()).getFirst().get("id");
    Tenants.in(
        TENANT,
        () -> {
          var stale = sessions.findById(a.getId()).orElseThrow();
          stale.setConsultant(colleague);
          return sessions.save(stale);
        });
    Tenants.actAs(caller, c.getUser().getUserId(), TENANT, UserRole.USER);
    mockMvc.perform(csrf(post(route + "/decline"))).andExpect(status().isNoContent());
    actAs(colleague);
    mockMvc
        .perform(csrf(delete(route)).param("includeNoticeRecipients", "true"))
        .andExpect(status().isNotFound());
    actAs(counsellor);
    var request = csrf(delete(route));
    if (!"absent".equals(includeRecipients))
      request.param("includeNoticeRecipients", includeRecipients);
    var result = mockMvc.perform(request);
    if ("true".equals(includeRecipients)) {
      var response = result.andExpect(status().isOk()).andReturn().getResponse();
      assertThat(JSON.readTree(response.getContentAsString()))
          .isEqualTo(
              JSON.readTree(
                  JSON.writeValueAsString(Map.of("noticeSessionIds", List.of(b.getId())))));
    } else {
      assertThat(
              result
                  .andExpect(status().isNoContent())
                  .andReturn()
                  .getResponse()
                  .getContentAsString())
          .isEmpty();
    }
    assertThat(list(entries())).isEmpty();
  }

  private Map<String, Object> moveGroup(String route, List<Long> ids, int start) throws Exception {
    return JSON.readValue(
        mockMvc
            .perform(
                csrf(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(route))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(JSON.writeValueAsString(groupBody(ids, start))))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString(),
        new TypeReference<>() {});
  }

  private static Map<String, Object> groupBody(List<Long> sessionIds, int startsIn) {
    var start = Instant.now().truncatedTo(ChronoUnit.HOURS).plus(startsIn, ChronoUnit.HOURS);
    return Map.of(
        "sessionIds",
        sessionIds,
        "kind",
        "ONSITE",
        "start",
        start.toString(),
        "end",
        start.plus(1, ChronoUnit.HOURS).toString());
  }

  private MockHttpServletRequestBuilder join(String route, boolean consent) throws Exception {
    return csrf(post(route + "/join"))
        .contentType(MediaType.APPLICATION_JSON)
        .content(JSON.writeValueAsString(Map.of("shareMatrixIdentity", consent)));
  }

  private MockHttpServletRequestBuilder entries() {
    return get("/users/calendar/entries")
        .param("from", in(0).toString())
        .param("to", in(24 * 7).toString());
  }

  private MockHttpServletRequestBuilder colleagueEntries(Consultant of) {
    return get("/users/calendar/colleagues/" + of.getId() + "/entries")
        .param("from", in(0).toString())
        .param("to", in(24 * 7).toString());
  }

  private List<Map<String, Object>> list(MockHttpServletRequestBuilder request) throws Exception {
    return JSON.readValue(
        mockMvc
            .perform(request)
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString(),
        new TypeReference<>() {});
  }

  private MockHttpServletRequestBuilder csrf(MockHttpServletRequestBuilder request) {
    return request.cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE);
  }

  private Instant in(int hours) {
    return Instant.now().truncatedTo(ChronoUnit.HOURS).plus(hours, ChronoUnit.HOURS);
  }

  private void actAs(Consultant consultant) {
    Tenants.actAs(caller, consultant.getId(), consultant.getTenantId(), UserRole.CONSULTANT);
    caller.setGrantedAuthorities(Set.of(AuthorityValue.CONSULTANT_DEFAULT));
  }
}
