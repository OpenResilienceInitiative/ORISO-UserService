package de.caritas.cob.userservice.api.service.matrixrtc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.agencyserivce.generated.web.model.Settings;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRepository;
import de.caritas.cob.userservice.api.service.agency.EffectiveAgencySettingsLookup;
import de.caritas.cob.userservice.api.service.calendar.CalendarRoomAccess;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Frank, 21 Dec 2026 (#1951 follow-up): a digital group appointment whose advice seekers come from
 * several agencies takes, per call option, the strictest setting of all involved agencies. The call
 * policy asks it on every request, which Element Call makes when someone joins the call, so the
 * live roster at that moment decides.
 */
class MatrixRtcCalendarAgencyCallPolicyTest {

  private static final String ROOM_ID = "!appointment:matrix.example.org";
  private static final String MATRIX_USER_ID = "@owner:matrix.example.org";
  private static final long TENANT_ID = 7L;

  private final SessionRepository sessions = mock(SessionRepository.class);
  private final ChatRepository chats = mock(ChatRepository.class);
  private final TenantService tenants = mock(TenantService.class);
  private final MatrixSynapseService matrix = mock(MatrixSynapseService.class);
  private final CalendarRoomAccess calendarAccess = mock(CalendarRoomAccess.class);
  private final EffectiveAgencySettingsLookup agencies = mock(EffectiveAgencySettingsLookup.class);
  private final Chat room = appointmentRoom();

  private MatrixRtcCallPolicyService service;

  @BeforeEach
  void setUp() {
    var resolver =
        new MatrixRtcPolicyContextResolver(
            sessions,
            chats,
            mock(SessionSupervisorRepository.class),
            mock(TeamDiscussionRepository.class));
    ReflectionTestUtils.setField(resolver, "calendarAccess", calendarAccess);
    service =
        new MatrixRtcCallPolicyService(
            resolver,
            tenants,
            matrix,
            correlationIdHasher(),
            identities(),
            mock(de.caritas.cob.userservice.api.service.matrix.MatrixCallGuestService.class),
            de.caritas.cob.userservice.testutils.CallStartRules.everyCallRunsForACounsellor());
    ReflectionTestUtils.setField(service, "agencyCallGate", new AgencyCallGate(agencies));
    when(matrix.getRoomMembers(ROOM_ID)).thenReturn(Optional.of(List.of(MATRIX_USER_ID)));
    when(sessions.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.empty());
    when(chats.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(room));
    when(tenants.getRestrictedTenantDataFresh(TENANT_ID))
        .thenReturn(
            new RestrictedTenantDTO()
                .id(TENANT_ID)
                .settings(
                    new de.caritas.cob.userservice.tenantservice.generated.web.model.Settings()));
  }

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  @Test
  void resolve_Should_SwitchVideoOffForEveryone_When_OneOfTwoAgenciesHasItOff() {
    seats(100L, 200L);
    agency(100L, new Settings());
    agency(200L, new Settings().featureVideoCallsGroupChatsEnabled(false));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID))
        .isEqualTo(new CallMediaPolicy(true, false));
  }

  @Test
  void resolve_Should_KeepEveryOption_When_AllAgenciesHaveItOn() {
    seats(100L, 200L);
    agency(100L, new Settings());
    agency(200L, new Settings());

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(new CallMediaPolicy(true, true));
  }

  @Test
  void resolve_Should_CloseTheCall_When_AnAgencysSettingsCannotBeRead() {
    seats(100L, 200L);
    agency(100L, new Settings());
    when(agencies.findEffectiveSettings(200L, TENANT_ID)).thenReturn(Optional.empty());

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(CallMediaPolicy.denied());
  }

  @Test
  void resolve_Should_FollowTheOneAgency_When_AllSeatsShareIt() {
    seats(100L);
    agency(100L, new Settings());

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(new CallMediaPolicy(true, true));
    verify(agencies, times(1)).findEffectiveSettings(100L, TENANT_ID);
  }

  @Test
  void resolve_Should_KeepTheTraegerAnswer_When_NoSeatCounts() {
    seats();

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(new CallMediaPolicy(true, true));
    verifyNoInteractions(agencies);
  }

  @Test
  void resolve_Should_ApplyTheRosterOfTheMomentSomeoneJoins() {
    agency(100L, new Settings());
    agency(200L, new Settings().featureVideoCallsEnabled(false));

    seats(100L, 200L);
    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID))
        .isEqualTo(new CallMediaPolicy(true, false));

    // The advice seeker of agency 200 declines: the next join no longer carries its setting.
    seats(100L);
    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(new CallMediaPolicy(true, true));

    // An advice seeker of agency 200 is seated again: the next join is strict again.
    seats(100L, 200L);
    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID))
        .isEqualTo(new CallMediaPolicy(true, false));
  }

  @Test
  void resolve_Should_NotAskTheAgencies_When_TheCallerIsNotOnTheRoster() {
    when(calendarAccess.callRoom(room))
        .thenReturn(new CalendarRoomAccess.CallRoom(Map.of("other", "@other:test"), Set.of(100L)));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(CallMediaPolicy.denied());
    verify(agencies, never()).findEffectiveSettings(100L, TENANT_ID);
  }

  @Test
  void resolve_Should_CloseTheCall_When_TheAgencyGateIsMissing() {
    ReflectionTestUtils.setField(service, "agencyCallGate", null);
    seats(100L);

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(CallMediaPolicy.denied());
  }

  private void seats(Long... agencyIds) {
    when(calendarAccess.callRoom(room))
        .thenReturn(
            new CalendarRoomAccess.CallRoom(
                Map.of("owner", MATRIX_USER_ID), new java.util.TreeSet<>(List.of(agencyIds))));
  }

  private void agency(Long id, Settings settings) {
    when(agencies.findEffectiveSettings(id, TENANT_ID)).thenReturn(Optional.of(settings));
  }

  private static Chat appointmentRoom() {
    var owner = new Consultant();
    owner.setId("owner");
    owner.setTenantId(TENANT_ID);
    var start = java.time.LocalDateTime.of(2026, 12, 21, 10, 0);
    return Chat.builder()
        .id(1L)
        .topic("Meeting")
        .startDate(start)
        .initialStartDate(start)
        .active(true)
        .chatOwner(owner)
        .appointmentRoom(true)
        .consultingTypeId(4)
        .matrixRoomId(ROOM_ID)
        .conversationType(ConversationType.SELF_HELP)
        .build();
  }

  private static org.springframework.jdbc.core.JdbcTemplate identities() {
    var jdbc =
        new org.springframework.jdbc.core.JdbcTemplate(
            new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:rtcagency"
                    + java.util.UUID.randomUUID()
                    + ";DB_CLOSE_DELAY=-1;NON_KEYWORDS=USER",
                "sa",
                ""));
    jdbc.execute("CREATE TABLE user(user_id VARCHAR(36),matrix_user_id VARCHAR(255))");
    jdbc.execute("CREATE TABLE consultant(consultant_id VARCHAR(36),matrix_user_id VARCHAR(255))");
    jdbc.execute("CREATE TABLE account_inactivity(identity_id VARCHAR(36),status VARCHAR(20))");
    jdbc.execute("CREATE TABLE session(id BIGINT,matrix_room_id VARCHAR(255))");
    jdbc.execute(
        "CREATE TABLE group_chat_join_request(id BIGINT AUTO_INCREMENT,session_id BIGINT,"
            + "user_id VARCHAR(36),via VARCHAR(32),status VARCHAR(16))");
    jdbc.update("INSERT INTO consultant VALUES ('owner',?)", MATRIX_USER_ID);
    jdbc.update("INSERT INTO account_inactivity VALUES ('owner','ACTIVE')");
    return jdbc;
  }

  private static MatrixRtcCorrelationIdHasher correlationIdHasher() {
    var hasher = new MatrixRtcCorrelationIdHasher();
    ReflectionTestUtils.setField(hasher, "secret", "test-hmac-secret");
    ReflectionTestUtils.invokeMethod(hasher, "init");
    return hasher;
  }
}
