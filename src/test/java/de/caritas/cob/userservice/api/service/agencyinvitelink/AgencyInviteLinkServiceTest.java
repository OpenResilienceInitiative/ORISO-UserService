package de.caritas.cob.userservice.api.service.agencyinvitelink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateAnonymousEnquiryDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateAnonymousEnquiryResponseDTO;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.conversation.facade.CreateAnonymousEnquiryFacade;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.AgencyInviteLink;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.AgencyInviteLinkRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.service.ConsultingTypeService;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.agencyinvitelink.AgencyInviteLinkService.CreateInviteLinkCommand;
import de.caritas.cob.userservice.api.service.agencyinvitelink.AgencyInviteLinkService.RedeemContext;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import de.caritas.cob.userservice.testutils.LogbackCaptor;
import de.caritas.cob.userservice.topicservice.generated.web.model.TopicDTO;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AgencyInviteLinkServiceTest {

  @Mock private AgencyInviteLinkRepository repository;
  @Mock private AuthenticatedUser authenticatedUser;
  @Mock private TopicService topicService;
  @Mock private ConsultantRepository consultantRepository;
  @Mock private ConsultingTypeService consultingTypeService;
  @Mock private AgencyService agencyService;
  @Mock private CreateAnonymousEnquiryFacade createAnonymousEnquiryFacade;

  @Mock private de.caritas.cob.userservice.api.admin.service.tenant.TenantService tenantService;

  @Mock
  private de.caritas.cob.userservice.api.service.temporaryaccount.TemporaryAccountSettingsService
      temporaryAccountSettings;

  @Mock private DirectInvitePolicy directInvitePolicy;

  @Mock private de.caritas.cob.userservice.api.service.botprotection.AltchaService altchaService;

  @Mock
  private org.springframework.beans.factory.ObjectProvider<DirectInvitationService>
      directInvitations;

  @InjectMocks private AgencyInviteLinkService service;

  @Mock private AdminScope adminScope;

  @BeforeEach
  void setTenantContext() {
    TenantContext.setCurrentTenant(1L);
    Mockito.lenient().when(adminScope.current()).thenReturn(new AdminScope.Tenant(1L));
    Mockito.lenient().when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
  }

  @AfterEach
  void clearTenantContext() {
    TenantContext.clear();
    RequestContextHolder.resetRequestAttributes();
  }

  // --- create ---

  @Test
  void create_Should_ThrowBadRequest_When_CommandIsNull() {
    assertThatThrownBy(() -> service.create(null))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("required");
  }

  @Test
  void create_Should_SaveLink_When_ValidMinimalCommand() {
    CreateInviteLinkCommand cmd = new CreateInviteLinkCommand();
    when(authenticatedUser.getUserId()).thenReturn("user-1");
    when(authenticatedUser.getUsername()).thenReturn("testuser");
    AgencyInviteLink saved =
        AgencyInviteLink.builder()
            .token("token")
            .tenantId(1L)
            .status(InviteLinkStatus.ACTIVE.name())
            .build();
    when(repository.save(any())).thenReturn(saved);

    AgencyInviteLink result = service.create(cmd);

    assertThat(result).isNotNull();
    verify(repository).save(any(AgencyInviteLink.class));
  }

  private void selectManagementTenant(long tenantId) {
    when(adminScope.current()).thenReturn(new AdminScope.Platform());
    var request = new MockHttpServletRequest();
    request.addHeader("X-Tenant-Id", String.valueOf(tenantId));
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
  }

  @Test
  void createLiveChatLink_checksTopicInSelectedTenantNotInHostTenant() {
    selectManagementTenant(2L);
    when(tenantService.getRestrictedTenantDataFresh(2L))
        .thenReturn(new RestrictedTenantDTO().id(2L));
    var cmd = new CreateInviteLinkCommand();
    cmd.setLinkKind("EXTERNAL_INBOUND");
    cmd.setChatType("LIVE_CHAT");
    cmd.setTopicId(99L);
    when(topicService.getActiveTopicsForTenant(2L))
        .thenReturn(List.of(new TopicDTO().id(99L).name("Moabit")));
    when(repository.save(any())).thenAnswer(call -> call.getArgument(0));

    var link = service.create(cmd);

    assertThat(link.getTenantId()).isEqualTo(2L);
    assertThat(link.getTopicId()).isEqualTo(99L);
    verify(topicService, Mockito.never()).getTopicById(any());
  }

  @Test
  void createLiveChatLink_rejectsTopicAbsentFromTheSelectedTenant() {
    selectManagementTenant(2L);
    when(tenantService.getRestrictedTenantDataFresh(2L))
        .thenReturn(new RestrictedTenantDTO().id(2L));
    var cmd = new CreateInviteLinkCommand();
    cmd.setLinkKind("EXTERNAL_INBOUND");
    cmd.setChatType("LIVE_CHAT");
    cmd.setTopicId(99L);
    when(topicService.getActiveTopicsForTenant(2L)).thenReturn(List.of());

    assertThatThrownBy(() -> service.create(cmd)).isInstanceOf(NotFoundException.class);
    verify(repository, Mockito.never()).save(any());
  }

  @Test
  void liveChatManagement_rejectsUnknownPlatformTenantBeforeReadingTopicsOrLinks() {
    selectManagementTenant(999L);
    when(tenantService.getRestrictedTenantDataFresh(999L))
        .thenThrow(new HttpClientErrorException(HttpStatus.NOT_FOUND));
    var cmd = new CreateInviteLinkCommand();
    cmd.setTopicId(99L);

    assertThatThrownBy(service::getLiveChatLinkTopics).isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> service.create(cmd)).isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> service.list("EXTERNAL_INBOUND", null, null, null, 0, 20))
        .isInstanceOf(NotFoundException.class);

    verifyNoInteractions(topicService, repository);
  }

  @Test
  void liveChatManagement_distinguishesProviderFailuresWithoutLoggingTheirPayloads() {
    selectManagementTenant(2L);
    when(tenantService.getRestrictedTenantDataFresh(2L))
        .thenThrow(new ResourceAccessException("synthetic-provider-transport-details"))
        .thenThrow(
            HttpServerErrorException.create(
                HttpStatus.BAD_GATEWAY,
                "Bad Gateway",
                HttpHeaders.EMPTY,
                "synthetic-provider-response-body".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8));

    try (var logs = LogbackCaptor.forClass(AgencyInviteLinkService.class)) {
      assertThatThrownBy(service::getLiveChatLinkTopics)
          .isInstanceOf(ServiceUnavailableException.class)
          .hasNoCause();
      assertThatThrownBy(service::getLiveChatLinkTopics)
          .isInstanceOf(ServiceUnavailableException.class)
          .hasNoCause();

      assertThat(logs.messages(Level.WARN))
          .hasSize(2)
          .anySatisfy(message -> assertThat(message).contains("ResourceAccessException"))
          .anySatisfy(message -> assertThat(message).contains("502"))
          .allSatisfy(message -> assertThat(message).doesNotContain("synthetic-provider"));
      assertThat(logs.events()).allSatisfy(event -> assertThat(event.getThrowableProxy()).isNull());
    }
    verifyNoInteractions(topicService, repository);
  }

  @Test
  void topicPicker_rejectsTenantAdminWithoutReadingTopics() {
    when(authenticatedUser.isPlatformAdmin()).thenReturn(false);

    assertThatThrownBy(() -> service.getLiveChatLinkTopics())
        .isInstanceOf(ForbiddenException.class);
    verify(topicService, Mockito.never()).getActiveTopicsForTenant(any());
  }

  @Test
  void topicPicker_readsTopicsOfThePlatformSelectedTenant() {
    selectManagementTenant(2L);
    when(tenantService.getRestrictedTenantDataFresh(2L))
        .thenReturn(new RestrictedTenantDTO().id(2L));
    var topic = new TopicDTO().id(99L).name("Schuldenberatung");
    when(topicService.getActiveTopicsForTenant(2L)).thenReturn(List.of(topic));

    assertThat(service.getLiveChatLinkTopics()).containsExactly(topic);
    verify(topicService).getActiveTopicsForTenant(2L);
  }

  @Test
  void topicPicker_rejectsPlatformAdminWithoutTenantSelection() {
    when(adminScope.current()).thenReturn(new AdminScope.Platform());
    RequestContextHolder.setRequestAttributes(
        new ServletRequestAttributes(new MockHttpServletRequest()));

    assertThatThrownBy(service::getLiveChatLinkTopics).isInstanceOf(ForbiddenException.class);
    verifyNoInteractions(tenantService, topicService);
  }

  @Test
  void create_Should_ThrowBadRequest_When_LinkKindIsCounsellorButNoConsultantId() {
    CreateInviteLinkCommand cmd = new CreateInviteLinkCommand();
    cmd.setLinkKind(InviteLinkKind.COUNSELLOR.name());

    assertThatThrownBy(() -> service.create(cmd))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("consultantId");
  }

  @Test
  void create_Should_ThrowBadRequest_When_InvalidLinkKind() {
    CreateInviteLinkCommand cmd = new CreateInviteLinkCommand();
    cmd.setLinkKind("INVALID_KIND");

    assertThatThrownBy(() -> service.create(cmd))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("linkKind");
  }

  @Test
  void create_Should_ThrowBadRequest_When_NotesTooLong() {
    CreateInviteLinkCommand cmd = new CreateInviteLinkCommand();
    cmd.setNotes("x".repeat(501));

    assertThatThrownBy(() -> service.create(cmd))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("notes");
  }

  @Test
  void create_Should_ThrowBadRequest_When_ExpiresInDaysIsZero() {
    CreateInviteLinkCommand cmd = new CreateInviteLinkCommand();
    cmd.setExpiresInDays(0L);

    assertThatThrownBy(() -> service.create(cmd))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("expiresInDays");
  }

  @Test
  void create_Should_ThrowBadRequest_When_ExpiresInDaysAbove365() {
    CreateInviteLinkCommand cmd = new CreateInviteLinkCommand();
    cmd.setExpiresInDays(366L);

    assertThatThrownBy(() -> service.create(cmd))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("expiresInDays");
  }

  @Test
  void create_Should_ThrowForbidden_When_AgencyIsOutsideCallerTenant() {
    CreateInviteLinkCommand cmd = new CreateInviteLinkCommand();
    cmd.setAgencyId(10L);
    AgencyDTO agency = new AgencyDTO();
    agency.setId(10L);
    agency.setTenantId(99L); // different tenant
    agency.setConsultingType(1);
    when(agencyService.getAgencyWithoutCaching(10L)).thenReturn(agency);

    assertThatThrownBy(() -> service.create(cmd))
        .isInstanceOf(ForbiddenException.class)
        .hasMessageContaining("tenant");
  }

  @Test
  void create_Should_ThrowNotFound_When_AgencyDoesNotExist() {
    CreateInviteLinkCommand cmd = new CreateInviteLinkCommand();
    cmd.setAgencyId(10L);
    when(agencyService.getAgencyWithoutCaching(10L)).thenReturn(null);

    assertThatThrownBy(() -> service.create(cmd)).isInstanceOf(NotFoundException.class);
  }

  @Test
  void create_Should_ThrowForbidden_When_TheCallerHasNoTenant() {
    TenantContext.clear();
    Mockito.lenient().when(authenticatedUser.isPlatformAdmin()).thenReturn(false);
    Mockito.when(authenticatedUser.getTenantId()).thenReturn(null);
    Mockito.when(authenticatedUser.getRoles()).thenReturn(java.util.Set.of("tenant-admin"));
    var realScope =
        new AdminScope(
            authenticatedUser,
            Mockito.mock(de.caritas.cob.userservice.api.port.out.AdminRepository.class),
            Mockito.mock(de.caritas.cob.userservice.api.port.out.AdminAgencyRepository.class),
            consultantRepository,
            Mockito.mock(de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository.class),
            agencyService,
            Mockito.mock(de.caritas.cob.userservice.api.port.out.UserRepository.class),
            Mockito.mock(de.caritas.cob.userservice.api.port.out.SessionRepository.class),
            Mockito.mock(de.caritas.cob.userservice.api.port.out.UserAgencyRepository.class),
            Mockito.mock(de.caritas.cob.userservice.api.port.out.DeletionAuditLogRepository.class));
    org.springframework.test.util.ReflectionTestUtils.setField(
        realScope, "multitenancyEnabled", true);
    org.springframework.test.util.ReflectionTestUtils.setField(service, "adminScope", realScope);
    CreateInviteLinkCommand cmd = new CreateInviteLinkCommand();

    assertThatThrownBy(() -> service.create(cmd)).isInstanceOf(ForbiddenException.class);
    Mockito.verify(repository, Mockito.never()).save(Mockito.any());
  }

  /** A real, enforcing AdminScope for an agency admin of Träger 1 who administers agency 10. */
  private void actAsAgencyAdminOfAgencyTen() {
    Mockito.lenient().when(authenticatedUser.isPlatformAdmin()).thenReturn(false);
    Mockito.when(authenticatedUser.getUserId()).thenReturn("agency-admin");
    Mockito.when(authenticatedUser.getTenantId()).thenReturn(1L);
    Mockito.when(authenticatedUser.hasRestrictedAgencyPriviliges()).thenReturn(true);
    var adminAgencies =
        Mockito.mock(de.caritas.cob.userservice.api.port.out.AdminAgencyRepository.class);
    Mockito.when(adminAgencies.findByAdminId("agency-admin"))
        .thenReturn(
            java.util.List.of(
                de.caritas.cob.userservice.api.model.AdminAgency.builder().agencyId(10L).build()));
    var realScope =
        new AdminScope(
            authenticatedUser,
            Mockito.mock(de.caritas.cob.userservice.api.port.out.AdminRepository.class),
            adminAgencies,
            consultantRepository,
            Mockito.mock(de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository.class),
            agencyService,
            Mockito.mock(de.caritas.cob.userservice.api.port.out.UserRepository.class),
            Mockito.mock(de.caritas.cob.userservice.api.port.out.SessionRepository.class),
            Mockito.mock(de.caritas.cob.userservice.api.port.out.UserAgencyRepository.class),
            Mockito.mock(de.caritas.cob.userservice.api.port.out.DeletionAuditLogRepository.class));
    org.springframework.test.util.ReflectionTestUtils.setField(
        realScope, "multitenancyEnabled", true);
    org.springframework.test.util.ReflectionTestUtils.setField(service, "adminScope", realScope);
  }

  @Test
  void create_Should_ThrowForbidden_When_AgencyAdminNamesAnotherAgencyOfItsTraeger() {
    actAsAgencyAdminOfAgencyTen();
    Mockito.when(agencyService.getAgencyWithoutCaching(11L))
        .thenReturn(
            new de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO().id(11L).tenantId(1L));
    CreateInviteLinkCommand cmd = new CreateInviteLinkCommand();
    cmd.setLinkKind("TENANT");
    cmd.setAgencyId(11L);

    assertThatThrownBy(() -> service.create(cmd)).isInstanceOf(ForbiddenException.class);
    Mockito.verify(repository, Mockito.never()).save(Mockito.any());
  }

  @Test
  void create_Should_ThrowForbidden_When_AgencyAdminCreatesALinkForTheWholeTraeger() {
    actAsAgencyAdminOfAgencyTen();
    CreateInviteLinkCommand cmd = new CreateInviteLinkCommand();
    cmd.setLinkKind("TENANT");

    assertThatThrownBy(() -> service.create(cmd)).isInstanceOf(ForbiddenException.class);
    Mockito.verify(repository, Mockito.never()).save(Mockito.any());
  }

  @Test
  void list_Should_QueryOnlyTheOwnAgencies_When_AgencyAdmin() {
    actAsAgencyAdminOfAgencyTen();
    Mockito.when(
            repository.findAllByTenantIdAndAgencyIdsAndFilters(
                Mockito.eq(1L),
                Mockito.eq(java.util.Set.of(10L)),
                Mockito.any(),
                Mockito.any(),
                Mockito.any(),
                Mockito.any(),
                Mockito.any()))
        .thenReturn(org.springframework.data.domain.Page.empty());

    service.list(null, null, null, "ACTIVE", 0, 20);

    Mockito.verify(repository)
        .findAllByTenantIdAndAgencyIdsAndFilters(
            Mockito.eq(1L),
            Mockito.eq(java.util.Set.of(10L)),
            Mockito.any(),
            Mockito.any(),
            Mockito.any(),
            Mockito.any(),
            Mockito.any());
    Mockito.verify(repository, Mockito.never())
        .findAllByTenantIdAndFilters(
            Mockito.any(),
            Mockito.any(),
            Mockito.any(),
            Mockito.any(),
            Mockito.any(),
            Mockito.any());
  }

  @Test
  void create_Should_ThrowForbidden_When_ConsultantIsOutsideTenant() {
    CreateInviteLinkCommand cmd = new CreateInviteLinkCommand();
    cmd.setLinkKind(InviteLinkKind.COUNSELLOR.name());
    cmd.setConsultantId("consultant-99");
    Consultant consultant = new Consultant();
    consultant.setTenantId(99L); // wrong tenant
    when(consultantRepository.findByIdAndDeleteDateIsNull("consultant-99"))
        .thenReturn(Optional.of(consultant));

    assertThatThrownBy(() -> service.create(cmd))
        .isInstanceOf(ForbiddenException.class)
        .hasMessageContaining("tenant");
  }

  // --- redeem ---

  /**
   * The public context and redeem routes run without a tenant; the owner lookup is tenant-filtered,
   * so it must run under the link's tenant or a valid direct link reads as inactive.
   */
  @Test
  void directLinkOwnerIsLookedUpUnderTheLinkTenant() {
    TenantContext.clear();
    var link =
        AgencyInviteLink.builder()
            .token("direct")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(83L)
            .linkKind(InviteLinkKind.COUNSELLOR.name())
            .chatType(InviteLinkChatType.CHAT.name())
            .consultantId("owner")
            .agencyId(5L)
            .consultingTypeId(1)
            .build();
    var owner = new Consultant();
    owner.setId("owner");
    var membership = new de.caritas.cob.userservice.api.model.ConsultantAgency();
    membership.setAgencyId(5L);
    owner.setConsultantAgencies(java.util.Set.of(membership));
    when(directInvitePolicy.allows(83L, 5L, InviteLinkChatType.CHAT)).thenReturn(true);
    when(repository.findByToken("direct")).thenReturn(Optional.of(link));
    when(repository.findByTokenAndStatus("direct", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));
    when(consultantRepository.findByIdAndDeleteDateIsNull("owner"))
        .thenAnswer(
            call ->
                Long.valueOf(83L).equals(TenantContext.getCurrentTenant())
                    ? Optional.of(owner)
                    : Optional.empty());

    assertThat(service.getContext("direct").agencyId()).isEqualTo(5L);
    assertThat(service.redeem("direct").getAgencyId()).isEqualTo(5L);
    assertThat(TenantContext.getCurrentTenant()).isNull();
  }

  /** ORISO-Frontend#2252: an invitation's expiry is UTC; a server east of UTC must not end it. */
  @Test
  void directInvitationWithAppointment_Should_OpenUntilItsUtcExpiry_OnAServerAheadOfUtc() {
    var link =
        AgencyInviteLink.builder()
            .token("direct")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(83L)
            .linkKind(InviteLinkKind.COUNSELLOR.name())
            .chatType(InviteLinkChatType.CHAT.name())
            .consultantId("owner")
            .agencyId(5L)
            .consultingTypeId(1)
            .appointmentId(java.util.UUID.randomUUID())
            .expiresAt(LocalDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(30))
            .build();
    var owner = new Consultant();
    owner.setId("owner");
    var membership = new de.caritas.cob.userservice.api.model.ConsultantAgency();
    membership.setAgencyId(5L);
    owner.setConsultantAgencies(java.util.Set.of(membership));
    when(directInvitePolicy.allows(83L, 5L, InviteLinkChatType.CHAT)).thenReturn(true);
    when(repository.findByToken("direct")).thenReturn(Optional.of(link));
    when(consultantRepository.findByIdAndDeleteDateIsNull("owner")).thenReturn(Optional.of(owner));
    var previous = java.util.TimeZone.getDefault();
    try {
      java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Pacific/Kiritimati"));

      assertThat(service.getContext("direct").agencyId()).isEqualTo(5L);
    } finally {
      java.util.TimeZone.setDefault(previous);
    }
  }

  /** Redemption decides an appointment invitation's expiry in UTC too, like the context. */
  @Test
  void redeem_Should_DecideAnAppointmentInvitationsExpiryInUtc() {
    var link = appointmentInvitation(LocalDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(30));
    var previous = java.util.TimeZone.getDefault();
    try {
      java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Pacific/Kiritimati"));

      assertThat(service.redeem("direct").getAgencyId()).isEqualTo(5L);
    } finally {
      java.util.TimeZone.setDefault(previous);
    }
    assertThat(link.getStatus()).isEqualTo(InviteLinkStatus.ACTIVE.name());
  }

  /** Overdue: 410 expired, and the status is left to the sweep, which removes the guests. */
  @Test
  void redeem_Should_AnswerExpired_AndLeaveTheStatusToTheSweep_ForAnOverdueInvitation() {
    var link = appointmentInvitation(LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1));

    assertThatThrownBy(() -> service.redeem("direct"))
        .isInstanceOf(DirectLinkExpiredException.class);
    assertThat(link.getStatus()).isEqualTo(InviteLinkStatus.ACTIVE.name());
    verify(repository, org.mockito.Mockito.never()).save(link);
  }

  /** CodeRabbit on PR #1648: once the sweep set EXPIRED, the invitation still answers 410. */
  @Test
  void redeem_Should_AnswerExpired_ForAnInvitationTheSweepClosed() {
    var link = appointmentInvitation(LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1));
    link.setStatus(InviteLinkStatus.EXPIRED.name());
    when(repository.findByTokenAndStatus("direct", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.redeem("direct"))
        .isInstanceOf(DirectLinkExpiredException.class);
  }

  /** CodeRabbit on PR #1648: a token "Neuen Link senden" replaced answers 410, not 404. */
  @Test
  void redeem_Should_AnswerExpired_ForAReplacedToken() {
    when(repository.findByTokenAndStatus("old", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.empty());
    when(repository.findByToken("old")).thenReturn(Optional.empty());
    when(repository.findFirstByPreviousToken("old"))
        .thenReturn(Optional.of(AgencyInviteLink.builder().id(9L).build()));

    assertThatThrownBy(() -> service.redeem("old")).isInstanceOf(DirectLinkExpiredException.class);
  }

  @Test
  void redeem_Should_StillAnswerNotFound_ForAnUnknownToken() {
    when(repository.findByTokenAndStatus("nope", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.empty());
    when(repository.findByToken("nope")).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.redeem("nope")).isInstanceOf(NotFoundException.class);
  }

  private AgencyInviteLink appointmentInvitation(LocalDateTime expiresAt) {
    var link =
        AgencyInviteLink.builder()
            .token("direct")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(83L)
            .linkKind(InviteLinkKind.COUNSELLOR.name())
            .chatType(InviteLinkChatType.CHAT.name())
            .consultantId("owner")
            .agencyId(5L)
            .consultingTypeId(1)
            .appointmentId(java.util.UUID.randomUUID())
            .expiresAt(expiresAt)
            .build();
    var owner = new Consultant();
    owner.setId("owner");
    var membership = new de.caritas.cob.userservice.api.model.ConsultantAgency();
    membership.setAgencyId(5L);
    owner.setConsultantAgencies(java.util.Set.of(membership));
    when(directInvitePolicy.allows(83L, 5L, InviteLinkChatType.CHAT)).thenReturn(true);
    when(repository.findByToken("direct")).thenReturn(Optional.of(link));
    when(repository.findByTokenAndStatus("direct", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));
    when(consultantRepository.findByIdAndDeleteDateIsNull("owner")).thenReturn(Optional.of(owner));
    return link;
  }

  /** "Direkteinladung erlauben" withdrawn: the link stays stored, but the page says it is off. */
  @Test
  void directLinkWithWithdrawnPermission_Should_ReadAsNoLongerActive() {
    var link =
        AgencyInviteLink.builder()
            .token("direct")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(83L)
            .linkKind(InviteLinkKind.COUNSELLOR.name())
            .chatType(InviteLinkChatType.VIDEO.name())
            .consultantId("owner")
            .agencyId(5L)
            .build();
    when(repository.findByToken("direct")).thenReturn(Optional.of(link));
    when(directInvitePolicy.allows(83L, 5L, InviteLinkChatType.VIDEO)).thenReturn(false);

    assertThatThrownBy(() -> service.getContext("direct"))
        .isInstanceOf(DirectLinkInactiveException.class);
    verify(repository, org.mockito.Mockito.never()).save(any());
  }

  /** #2035: neither the date nor a calendar entry is offered for a cancelled appointment. */
  @Test
  void cancelledAppointment_Should_RefuseTheContextAndTheRedeem() {
    var link =
        AgencyInviteLink.builder()
            .token("direct")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(1L)
            .linkKind(InviteLinkKind.COUNSELLOR.name())
            .chatType(InviteLinkChatType.VIDEO.name())
            .agencyId(5L)
            .appointmentId(java.util.UUID.randomUUID())
            .expiresAt(LocalDateTime.now().plusDays(1))
            .build();
    var invitations = Mockito.mock(DirectInvitationService.class);
    when(directInvitations.getIfAvailable()).thenReturn(invitations);
    Mockito.doThrow(new DirectLinkAppointmentCancelledException())
        .when(invitations)
        .requireAppointmentNotCancelled(link);
    when(repository.findByToken("direct")).thenReturn(Optional.of(link));
    when(repository.findByTokenAndStatus("direct", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));
    Mockito.lenient()
        .when(directInvitePolicy.allows(1L, 5L, InviteLinkChatType.VIDEO))
        .thenReturn(true);

    assertThatThrownBy(() -> service.getContext("direct"))
        .isInstanceOf(DirectLinkAppointmentCancelledException.class);
    assertThatThrownBy(() -> service.redeem("direct"))
        .isInstanceOf(DirectLinkAppointmentCancelledException.class);
  }

  @Test
  void redeem_Should_ThrowNotFound_When_TokenDoesNotExist() {
    when(repository.findByTokenAndStatus("bad-token", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.empty());
    when(repository.findByToken("bad-token")).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.redeem("bad-token")).isInstanceOf(NotFoundException.class);
  }

  @Test
  void redeem_Should_ThrowBadRequest_When_LinkIsAlreadyUsed() {
    AgencyInviteLink usedLink =
        AgencyInviteLink.builder()
            .token("token")
            .status(InviteLinkStatus.USED.name())
            .tenantId(1L)
            .build();
    when(repository.findByTokenAndStatus("token", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.empty());
    when(repository.findByToken("token")).thenReturn(Optional.of(usedLink));

    assertThatThrownBy(() -> service.redeem("token"))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("already used");
  }

  @Test
  void redeem_Should_ThrowBadRequest_When_LinkIsExpiredByDate() {
    AgencyInviteLink expiredLink =
        AgencyInviteLink.builder()
            .token("token")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(1L)
            .expiresAt(LocalDateTime.now().minusHours(1))
            .build();
    when(repository.findByTokenAndStatus("token", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(expiredLink));
    when(repository.save(any())).thenReturn(expiredLink);

    assertThatThrownBy(() -> service.redeem("token"))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("expired");
  }

  /** The page falls back to redeem when the context fails: it must refuse a withdrawn link too. */
  @Test
  void redeem_Should_ReadAsNoLongerActive_When_TheDirectPermissionWasWithdrawn() {
    AgencyInviteLink link =
        AgencyInviteLink.builder()
            .token("direct")
            .status(InviteLinkStatus.ACTIVE.name())
            .linkKind(InviteLinkKind.COUNSELLOR.name())
            .chatType(InviteLinkChatType.AUDIO.name())
            .tenantId(1L)
            .agencyId(5L)
            .build();
    when(repository.findByToken("direct")).thenReturn(Optional.of(link));
    when(repository.findByTokenAndStatus("direct", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));
    when(directInvitePolicy.allows(1L, 5L, InviteLinkChatType.AUDIO)).thenReturn(false);

    assertThatThrownBy(() -> service.redeem("direct"))
        .isInstanceOf(DirectLinkInactiveException.class);
    // Refused before the row is locked.
    verify(repository, org.mockito.Mockito.never()).findByTokenAndStatus(any(), any());
  }

  /** The remote policy reads must not run while the PESSIMISTIC_WRITE lock is held. */
  @Test
  void redeem_Should_AskThePolicyBeforeItLocksTheLink() {
    AgencyInviteLink link =
        AgencyInviteLink.builder()
            .token("direct")
            .status(InviteLinkStatus.ACTIVE.name())
            .linkKind(InviteLinkKind.COUNSELLOR.name())
            .chatType(InviteLinkChatType.CHAT.name())
            .tenantId(1L)
            .agencyId(5L)
            .consultingTypeId(2)
            .build();
    when(repository.findByToken("direct")).thenReturn(Optional.of(link));
    when(repository.findByTokenAndStatus("direct", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));
    when(directInvitePolicy.allows(1L, 5L, InviteLinkChatType.CHAT)).thenReturn(true);
    var owner = new Consultant();
    owner.setId("owner");
    link.setConsultantId("owner");
    var membership = new de.caritas.cob.userservice.api.model.ConsultantAgency();
    membership.setAgencyId(5L);
    owner.setConsultantAgencies(java.util.Set.of(membership));
    when(consultantRepository.findByIdAndDeleteDateIsNull("owner")).thenReturn(Optional.of(owner));

    service.redeem("direct");

    var order = org.mockito.Mockito.inOrder(directInvitePolicy, repository);
    order.verify(directInvitePolicy).allows(1L, 5L, InviteLinkChatType.CHAT);
    order.verify(repository).findByTokenAndStatus("direct", InviteLinkStatus.ACTIVE.name());
  }

  @Test
  void redeem_Should_ReturnContext_When_ValidToken() {
    AgencyInviteLink link =
        AgencyInviteLink.builder()
            .token("token")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(1L)
            .agencyId(5L)
            .consultingTypeId(2)
            .build();
    when(repository.findByTokenAndStatus("token", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));

    RedeemContext ctx = service.redeem("token");

    assertThat(ctx).isNotNull();
    assertThat(ctx.getTenantId()).isEqualTo(1L);
    assertThat(ctx.getAgencyId()).isEqualTo(5L);
    assertThat(ctx.getConsultingTypeId()).isEqualTo(2);
  }

  @Test
  void disabledLiveChatLink_Should_ReportThatTheLinkIsPaused() {
    AgencyInviteLink link =
        AgencyInviteLink.builder()
            .token("admin")
            .status(InviteLinkStatus.DISABLED.name())
            .chatType(InviteLinkChatType.LIVE_CHAT.name())
            .build();
    when(repository.findByToken("admin")).thenReturn(Optional.of(link));
    when(repository.findByTokenAndStatus("admin", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.getContext("admin"))
        .isInstanceOf(InviteLinkPausedException.class);
    assertThatThrownBy(() -> service.redeem("admin")).isInstanceOf(InviteLinkPausedException.class);
  }

  @Test
  void redeem_Should_CreateAnonymousTopicSession_When_LinkIsLiveChat() {
    // A Live Chat link binds only to a topic. Redeem must create a real anonymous session for
    // the link's topic — no agency/tenant binding at entry — and return it in the context.
    AgencyInviteLink link =
        AgencyInviteLink.builder()
            .token("live")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(83L)
            .topicId(11L)
            .consultingTypeId(1)
            .chatType(InviteLinkChatType.LIVE_CHAT.name())
            .anonymity(InviteLinkAnonymity.FULL.name())
            .build();
    when(repository.findByTokenAndStatus("live", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));
    var createdSession =
        new CreateAnonymousEnquiryResponseDTO().sessionId(9001L).userName("enc.katze");
    when(createAnonymousEnquiryFacade.createAnonymousEnquiry(
            any(), eq(true), eq("katze_sam_4821"), isNull()))
        .thenReturn(createdSession);

    RedeemContext ctx = service.redeemWithContext("live", "katze_sam_4821", null, null);

    var dtoCaptor = org.mockito.ArgumentCaptor.forClass(CreateAnonymousEnquiryDTO.class);
    verify(createAnonymousEnquiryFacade)
        .createAnonymousEnquiry(dtoCaptor.capture(), eq(true), eq("katze_sam_4821"), isNull());
    assertThat(dtoCaptor.getValue().getMainTopicId()).isEqualTo(11L);
    assertThat(dtoCaptor.getValue().getConsultingType()).isEqualTo(1);
    assertThat(ctx.getSession()).isSameAs(createdSession);
    assertThat(ctx.getSession().getSessionId()).isEqualTo(9001L);
    assertThat(ctx.getTopicId()).isEqualTo(11L);
    // No agency resolution at entry for a live-chat link.
    assertThat(ctx.getAgencyId()).isNull();
    assertThat(link.getStatus()).isEqualTo(InviteLinkStatus.ACTIVE.name());
    assertThat(link.getUsedAt()).isNull();
    assertThat(link.getUsedBySessionId()).isNull();
    verify(repository, org.mockito.Mockito.never()).save(link);
    verify(agencyService, org.mockito.Mockito.never()).getAgenciesByConsultingType(anyInt());
  }

  /** ORISO-Helm#99: no account, session or room for a visitor who did not solve the challenge. */
  @Test
  void redeem_Should_CreateNothing_When_TheBotCheckRefusesALiveChatVisitor() {
    var link =
        AgencyInviteLink.builder()
            .token("live")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(83L)
            .topicId(11L)
            .consultingTypeId(1)
            .chatType(InviteLinkChatType.LIVE_CHAT.name())
            .build();
    when(repository.findByTokenAndStatus("live", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));
    var refused = new BadRequestException("refused");
    Mockito.doThrow(refused).when(altchaService).requireSolved("forged");

    assertThatThrownBy(() -> service.redeemWithContext("live", "katze_sam_4821", null, "forged"))
        .isSameAs(refused);

    verifyNoInteractions(createAnonymousEnquiryFacade);
  }

  /** The bot check may wait for Redis; the row lock would make every other visitor wait too. */
  @Test
  void redeem_Should_RunTheBotCheckOnceAndBeforeTheRowLock_When_LinkIsLiveChat() {
    var link =
        AgencyInviteLink.builder()
            .token("live")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(83L)
            .topicId(11L)
            .consultingTypeId(1)
            .chatType(InviteLinkChatType.LIVE_CHAT.name())
            .build();
    when(repository.findByToken("live")).thenReturn(Optional.of(link));
    when(repository.findByTokenAndStatus("live", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));

    service.redeemWithContext("live", "katze_sam_4821", null, "solved");

    var order = Mockito.inOrder(altchaService, repository);
    order.verify(altchaService).requireSolved("solved");
    order.verify(repository).findByTokenAndStatus("live", InviteLinkStatus.ACTIVE.name());
    Mockito.verifyNoMoreInteractions(altchaService);
  }

  /** The link was switched on between the unlocked read and the lock: still no way around it. */
  @Test
  void redeem_Should_StillRunTheBotCheck_When_TheLinkBecameActiveMeanwhile() {
    var before =
        AgencyInviteLink.builder()
            .token("live")
            .status("PAUSED")
            .chatType(InviteLinkChatType.LIVE_CHAT.name())
            .build();
    var link =
        AgencyInviteLink.builder()
            .token("live")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(83L)
            .topicId(11L)
            .consultingTypeId(1)
            .chatType(InviteLinkChatType.LIVE_CHAT.name())
            .build();
    when(repository.findByToken("live")).thenReturn(Optional.of(before));
    when(repository.findByTokenAndStatus("live", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));
    var refused = new BadRequestException("refused");
    Mockito.doThrow(refused).when(altchaService).requireSolved(null);

    assertThatThrownBy(() -> service.redeemWithContext("live", "katze_sam_4821", null, null))
        .isSameAs(refused);

    verifyNoInteractions(createAnonymousEnquiryFacade);
  }

  @Test
  void redeem_Should_CreateTheGuestUnderTheHandleTheyRolled_When_LinkIsLiveChat() {
    // The guest's rolled animal handle is the login, not only a display name (FE#2346).
    AgencyInviteLink link =
        AgencyInviteLink.builder()
            .token("live")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(83L)
            .topicId(11L)
            .consultingTypeId(1)
            .chatType(InviteLinkChatType.LIVE_CHAT.name())
            .anonymity(InviteLinkAnonymity.FULL.name())
            .build();
    when(repository.findByTokenAndStatus("live", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));
    var createdSession = new CreateAnonymousEnquiryResponseDTO().sessionId(9002L);
    when(createAnonymousEnquiryFacade.createAnonymousEnquiry(
            any(), eq(true), eq("katze_sam_4821"), isNull()))
        .thenReturn(createdSession);

    RedeemContext ctx = service.redeemWithContext("live", "katze_sam_4821", null, null);

    assertThat(ctx.getSession()).isSameAs(createdSession);
  }

  @Test
  void redeem_Should_GiveTheGuestThePasswordTheyRolled_When_LinkIsLiveChat() {
    // FE#2988: one identity, name and password, so the guest can sign in again after sign-out.
    AgencyInviteLink link =
        AgencyInviteLink.builder()
            .token("live")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(83L)
            .topicId(11L)
            .consultingTypeId(1)
            .chatType(InviteLinkChatType.LIVE_CHAT.name())
            .anonymity(InviteLinkAnonymity.FULL.name())
            .build();
    when(repository.findByTokenAndStatus("live", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));
    var createdSession = new CreateAnonymousEnquiryResponseDTO().sessionId(9003L);
    when(createAnonymousEnquiryFacade.createAnonymousEnquiry(
            any(), eq(true), eq("katze_sam_4821"), eq("Mond-Eule-7-Wald")))
        .thenReturn(createdSession);

    RedeemContext ctx =
        service.redeemWithContext("live", "katze_sam_4821", "Mond-Eule-7-Wald", null);

    assertThat(ctx.getSession()).isSameAs(createdSession);
  }

  @Test
  void redeem_Should_ReturnRegistrationRouting_When_LinkIsNotLiveChat() {
    AgencyInviteLink link =
        AgencyInviteLink.builder()
            .token("reg")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(1L)
            .topicId(3L)
            .agencyId(5L)
            .consultingTypeId(2)
            .chatType("REGISTERED")
            .build();
    when(repository.findByTokenAndStatus("reg", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));

    RedeemContext ctx = service.redeem("reg");

    assertThat(ctx.getSession()).isNull();
    assertThat(ctx.getAgencyId()).isEqualTo(5L);
    verify(createAnonymousEnquiryFacade, org.mockito.Mockito.never())
        .createAnonymousEnquiry(any(), org.mockito.ArgumentMatchers.anyBoolean(), any(), any());
    // Nothing is created here, so there is nothing to protect from bots (ORISO-Helm#99).
    verifyNoInteractions(altchaService);
  }

  // --- list ---

  /** Security review of #1488: admins never list call share links, so never see their token. */
  @Test
  void list_Should_RefuseCallShareLinks_WithoutTouchingTheRepository() {
    assertThatThrownBy(() -> service.list("CALL", null, null, null, 0, 20))
        .isInstanceOf(BadRequestException.class);
    Mockito.verifyNoInteractions(repository);
  }

  @Test
  void create_Should_RefuseCallShareLinks_FromTheAdminRoute() {
    var cmd = new AgencyInviteLinkService.CreateInviteLinkCommand();
    cmd.setLinkKind("CALL");
    // Default chat type (LIVE_CHAT) passes validateEnums, so only the CALL guard can refuse.
    assertThatThrownBy(() -> service.create(cmd))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("created from the call");
    Mockito.verify(repository, Mockito.never()).save(Mockito.any());
  }

  @Test
  void list_Should_ThrowBadRequest_When_InvalidLinkKind() {
    assertThatThrownBy(() -> service.list("INVALID", null, null, null, 0, 20))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("linkKind");
  }

  @Test
  void list_Should_ThrowBadRequest_When_InvalidChatType() {
    assertThatThrownBy(() -> service.list(null, null, "INVALID", null, 0, 20))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("chatType");
  }

  @Test
  void list_Should_ThrowBadRequest_When_InvalidStatus() {
    assertThatThrownBy(() -> service.list(null, null, null, "INVALID", 0, 20))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("status");
  }

  // Extended coverage — 2026-07-02

  @Test
  void list_Should_ReturnPage_When_ValidFiltersAndTenantSet() {
    when(repository.findAllByTenantIdAndFilters(any(), any(), any(), any(), any(), any()))
        .thenReturn(org.springframework.data.domain.Page.empty());

    var result = service.list(null, null, null, "ACTIVE", 0, 20);

    assertThat(result).isNotNull();
  }

  @Test
  void list_Should_ClampSize_When_SizeIsLessThan1() {
    when(repository.findAllByTenantIdAndFilters(any(), any(), any(), any(), any(), any()))
        .thenReturn(org.springframework.data.domain.Page.empty());

    var result = service.list(null, null, null, "ACTIVE", 0, 0);

    assertThat(result).isNotNull();
  }

  @Test
  void list_Should_AutoExpireLinks_When_NoStatusFilter_And_LinkIsExpired() {
    AgencyInviteLink expiredLink =
        AgencyInviteLink.builder()
            .token("t")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(1L)
            .expiresAt(LocalDateTime.now().minusHours(1))
            .build();
    var page = new org.springframework.data.domain.PageImpl<>(java.util.List.of(expiredLink));
    when(repository.findAllByTenantIdAndFilters(any(), any(), any(), any(), any(), any()))
        .thenReturn(page);
    when(repository.save(any())).thenReturn(expiredLink);

    service.list(null, null, null, null, 0, 20);

    verify(repository).save(expiredLink);
    assertThat(expiredLink.getStatus()).isEqualTo(InviteLinkStatus.EXPIRED.name());
  }

  @Test
  void redeemWithContext_Should_Delegate_To_Redeem() {
    AgencyInviteLink link =
        AgencyInviteLink.builder()
            .token("tok")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(1L)
            .agencyId(7L)
            .consultingTypeId(3)
            .build();
    when(repository.findByTokenAndStatus("tok", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));

    var ctx = service.redeemWithContext("tok", null, null, null);

    assertThat(ctx).isNotNull();
    assertThat(ctx.getAgencyId()).isEqualTo(7L);
  }

  @Test
  void redeem_Should_ReturnContext_When_NoAgencyId_FallsBackToConsultingType() {
    AgencyInviteLink link =
        AgencyInviteLink.builder()
            .token("tok2")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(1L)
            .consultingTypeId(5)
            .build();
    AgencyDTO fallbackAgency = new AgencyDTO();
    fallbackAgency.setId(42L);
    fallbackAgency.setTenantId(1L);
    when(repository.findByTokenAndStatus("tok2", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));
    when(agencyService.getAgenciesByConsultingType(5))
        .thenReturn(java.util.List.of(fallbackAgency));

    var ctx = service.redeem("tok2");

    assertThat(ctx.getAgencyId()).isEqualTo(42L);
  }

  @Test
  void redeem_Should_SelectAgencyFromInviteTenantAndTopic() {
    AgencyInviteLink link =
        AgencyInviteLink.builder()
            .token("tenant-topic-link")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(83L)
            .consultingTypeId(1)
            .topicId(11L)
            .build();
    AgencyDTO crossTenantAgency = new AgencyDTO().id(237L).tenantId(1L).topicIds(List.of(11L));
    AgencyDTO wrongTopicAgency = new AgencyDTO().id(279L).tenantId(83L).topicIds(List.of(12L));
    AgencyDTO matchingAgency = new AgencyDTO().id(280L).tenantId(83L).topicIds(List.of(11L));
    when(repository.findByTokenAndStatus("tenant-topic-link", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));
    when(agencyService.getAgenciesByConsultingType(1))
        .thenReturn(List.of(crossTenantAgency, wrongTopicAgency, matchingAgency));

    var ctx = service.redeem("tenant-topic-link");

    assertThat(ctx.getAgencyId()).isEqualTo(280L);
  }

  @Test
  void redeem_Should_ThrowBadRequest_When_NoAgencyMatchesInviteTenantAndTopic() {
    AgencyInviteLink link =
        AgencyInviteLink.builder()
            .token("no-match-link")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(83L)
            .consultingTypeId(1)
            .topicId(11L)
            .build();
    AgencyDTO crossTenantAgency = new AgencyDTO().id(237L).tenantId(1L).topicIds(List.of(11L));
    when(repository.findByTokenAndStatus("no-match-link", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));
    when(agencyService.getAgenciesByConsultingType(1)).thenReturn(List.of(crossTenantAgency));

    assertThatThrownBy(() -> service.redeem("no-match-link"))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("No agency in the invite link tenant");
  }

  @Test
  void redeem_Should_ThrowBadRequest_When_LinkIsNotActive() {
    AgencyInviteLink inactiveLink =
        AgencyInviteLink.builder()
            .token("tok3")
            .status(InviteLinkStatus.EXPIRED.name())
            .tenantId(1L)
            .build();
    when(repository.findByTokenAndStatus("tok3", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.empty());
    when(repository.findByToken("tok3")).thenReturn(Optional.of(inactiveLink));

    assertThatThrownBy(() -> service.redeem("tok3"))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("not active");
  }

  @Test
  void pickConsultingTypeId_Should_ThrowInternalError_When_NoConsultingTypesConfigured() {
    AgencyInviteLink link =
        AgencyInviteLink.builder()
            .token("tok4")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(1L)
            .agencyId(10L)
            .build();
    AgencyDTO agency = new AgencyDTO();
    agency.setId(10L);
    when(repository.findByTokenAndStatus("tok4", InviteLinkStatus.ACTIVE.name()))
        .thenReturn(Optional.of(link));
    when(consultingTypeService.getAllConsultingTypeIds(1L)).thenReturn(java.util.List.of());

    assertThatThrownBy(() -> service.redeem("tok4"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException
                .class);
  }

  // --- deactivate ---

  private AgencyInviteLink storedLink(String status, String kind, Long tenantId, Long agencyId) {
    return AgencyInviteLink.builder()
        .id(7L)
        .token("tok-d")
        .tenantId(tenantId)
        .agencyId(agencyId)
        .linkKind(kind)
        .chatType(InviteLinkChatType.LIVE_CHAT.name())
        .status(status)
        .build();
  }

  /**
   * CodeRabbit on PR #1648: the link is read under its lock, the one a first visitor holds while
   * creating the conversation, so the switch-off sees that conversation and ends its access.
   */
  @Test
  void deactivate_Should_ReadTheLinkUnderItsLock() {
    var link = storedLink("ACTIVE", InviteLinkKind.COUNSELLOR.name(), 1L, null);
    when(repository.findByIdForUpdate(7L)).thenReturn(Optional.of(link));
    when(repository.save(any(AgencyInviteLink.class))).thenAnswer(i -> i.getArgument(0));

    service.deactivate(7L);

    verify(repository, Mockito.never()).findById(7L);
  }

  /** ORISO-Frontend#2252: an admin switching an invitation off ends access like its counsellor. */
  @Test
  void deactivate_Should_EndTheAccessOfAnInvitationWithAppointment() {
    var link = storedLink("ACTIVE", InviteLinkKind.COUNSELLOR.name(), 1L, null);
    link.setChatType(InviteLinkChatType.VIDEO.name());
    link.setAppointmentId(java.util.UUID.randomUUID());
    when(repository.findByIdForUpdate(7L)).thenReturn(Optional.of(link));
    when(repository.save(any(AgencyInviteLink.class))).thenAnswer(i -> i.getArgument(0));
    var invitationEnd = mock(DirectInvitationExpiryService.class);
    withInvitationEnd(invitationEnd);

    var result = service.deactivate(7L);

    assertThat(result.getStatus()).isEqualTo(InviteLinkStatus.DISABLED.name());
    verify(invitationEnd).revoke(link);
  }

  /** The list never closes an invitation itself: the sweep must still see it and remove guests. */
  @Test
  void list_Should_LeaveAnOverdueInvitationWithAppointmentToTheSweep() {
    AgencyInviteLink invitation =
        AgencyInviteLink.builder()
            .token("t")
            .status(InviteLinkStatus.ACTIVE.name())
            .tenantId(1L)
            .appointmentId(java.util.UUID.randomUUID())
            .expiresAt(LocalDateTime.now(java.time.ZoneOffset.UTC).minusHours(1))
            .build();
    var page = new org.springframework.data.domain.PageImpl<>(java.util.List.of(invitation));
    when(repository.findAllByTenantIdAndFilters(any(), any(), any(), any(), any(), any()))
        .thenReturn(page);

    service.list(null, null, null, null, 0, 20);

    assertThat(invitation.getStatus()).isEqualTo(InviteLinkStatus.ACTIVE.name());
    verify(repository, org.mockito.Mockito.never()).save(invitation);
  }

  @SuppressWarnings("unchecked")
  private void withInvitationEnd(DirectInvitationExpiryService invitationEnd) {
    var provider =
        (org.springframework.beans.factory.ObjectProvider<DirectInvitationExpiryService>)
            mock(org.springframework.beans.factory.ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(invitationEnd);
    org.springframework.test.util.ReflectionTestUtils.setField(service, "invitationEnd", provider);
  }

  @Test
  void deactivate_Should_SwitchAnActiveLinkOff() {
    var link = storedLink("ACTIVE", "EXTERNAL_INBOUND", 1L, null);
    when(repository.findByIdForUpdate(7L)).thenReturn(Optional.of(link));
    when(repository.save(any(AgencyInviteLink.class))).thenAnswer(i -> i.getArgument(0));

    var result = service.deactivate(7L);

    assertThat(result.getStatus()).isEqualTo(InviteLinkStatus.DISABLED.name());
    verify(repository).save(link);
  }

  @Test
  void deactivate_Should_BeIdempotent_When_LinkIsAlreadyDisabled() {
    var link = storedLink("DISABLED", "EXTERNAL_INBOUND", 1L, null);
    when(repository.findByIdForUpdate(7L)).thenReturn(Optional.of(link));

    var result = service.deactivate(7L);

    assertThat(result.getStatus()).isEqualTo("DISABLED");
    Mockito.verify(repository, Mockito.never()).save(any());
  }

  @Test
  void deactivate_Should_ThrowConflict_When_LinkWasAlreadyUsedOrExpired() {
    for (String status : List.of("USED", "EXPIRED")) {
      when(repository.findByIdForUpdate(7L))
          .thenReturn(Optional.of(storedLink(status, "EXTERNAL_INBOUND", 1L, null)));

      assertThatThrownBy(() -> service.deactivate(7L))
          .isInstanceOf(
              de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class);
    }
    Mockito.verify(repository, Mockito.never()).save(any());
  }

  @Test
  void deactivate_Should_ThrowNotFound_When_LinkDoesNotExist() {
    when(repository.findByIdForUpdate(7L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.deactivate(7L)).isInstanceOf(NotFoundException.class);
  }

  @Test
  void deactivate_Should_ThrowNotFound_When_LinkBelongsToAnotherTenant() {
    when(repository.findByIdForUpdate(7L))
        .thenReturn(Optional.of(storedLink("ACTIVE", "EXTERNAL_INBOUND", 2L, null)));

    assertThatThrownBy(() -> service.deactivate(7L)).isInstanceOf(NotFoundException.class);
    Mockito.verify(repository, Mockito.never()).save(any());
  }

  @Test
  void deactivate_Should_ThrowNotFound_When_LinkIsACallShareLink() {
    when(repository.findByIdForUpdate(7L))
        .thenReturn(Optional.of(storedLink("ACTIVE", "CALL", 1L, null)));

    assertThatThrownBy(() -> service.deactivate(7L)).isInstanceOf(NotFoundException.class);
    Mockito.verify(repository, Mockito.never()).save(any());
  }

  @Test
  void deactivate_Should_ThrowForbidden_When_AgencyAdminTargetsAnotherAgenciesLink() {
    actAsAgencyAdminOfAgencyTen();
    when(repository.findByIdForUpdate(7L))
        .thenReturn(Optional.of(storedLink("ACTIVE", "EXTERNAL_INBOUND", 1L, 11L)));

    assertThatThrownBy(() -> service.deactivate(7L)).isInstanceOf(ForbiddenException.class);
    Mockito.verify(repository, Mockito.never()).save(any());
  }

  @Test
  void deactivate_Should_ThrowForbidden_When_AgencyAdminTargetsAWholeTraegerLink() {
    actAsAgencyAdminOfAgencyTen();
    when(repository.findByIdForUpdate(7L))
        .thenReturn(Optional.of(storedLink("ACTIVE", "EXTERNAL_INBOUND", 1L, null)));

    assertThatThrownBy(() -> service.deactivate(7L)).isInstanceOf(ForbiddenException.class);
  }

  // --- reactivate / delete ---

  private AgencyInviteLink expiringLink(String status, LocalDateTime expiresAt) {
    var link = storedLink(status, "EXTERNAL_INBOUND", 1L, null);
    link.setExpiresAt(expiresAt);
    return link;
  }

  @Test
  void externalLinkWritesRejectMissingPlatformTenantBeforeLookup() {
    when(adminScope.current()).thenReturn(new AdminScope.Platform());

    assertThatThrownBy(() -> service.reactivate(7L)).isInstanceOf(ForbiddenException.class);
    assertThatThrownBy(() -> service.delete(7L)).isInstanceOf(ForbiddenException.class);
    verify(repository, Mockito.never()).findById(7L);
  }

  @Test
  void reactivate_Should_SwitchDisabledLinkOnAndSetUpdateDate() {
    var link = expiringLink("DISABLED", LocalDateTime.now().plusDays(1));
    when(repository.findById(7L)).thenReturn(Optional.of(link));
    when(repository.save(any(AgencyInviteLink.class))).thenAnswer(i -> i.getArgument(0));

    var result = service.reactivate(7L);

    assertThat(result.getStatus()).isEqualTo("ACTIVE");
    assertThat(result.getUpdateDate()).isNotNull();
    verify(repository).save(link);
  }

  @Test
  void reactivate_Should_BeIdempotent_When_LinkIsAlreadyActive() {
    when(repository.findById(7L)).thenReturn(Optional.of(expiringLink("ACTIVE", null)));

    var result = service.reactivate(7L);

    assertThat(result.getStatus()).isEqualTo("ACTIVE");
    Mockito.verify(repository, Mockito.never()).save(any());
  }

  @Test
  void reactivate_Should_ThrowConflict_When_ExpiryHasPassed() {
    for (String status : List.of("DISABLED", "ACTIVE", "EXPIRED")) {
      when(repository.findById(7L))
          .thenReturn(Optional.of(expiringLink(status, LocalDateTime.now().minusMinutes(1))));

      assertThatThrownBy(() -> service.reactivate(7L))
          .isInstanceOf(
              de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class);
    }
    Mockito.verify(repository, Mockito.never()).save(any());
  }

  @Test
  void reactivate_Should_ThrowConflict_When_LinkWasUsedOrExpired() {
    for (String status : List.of("USED", "EXPIRED")) {
      when(repository.findById(7L)).thenReturn(Optional.of(expiringLink(status, null)));

      assertThatThrownBy(() -> service.reactivate(7L))
          .isInstanceOf(
              de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class);
    }
    Mockito.verify(repository, Mockito.never()).save(any());
  }

  @Test
  void reactivate_Should_ThrowNotFound_When_OtherTenantOrOtherKindOrMissing() {
    when(repository.findById(7L))
        .thenReturn(Optional.of(storedLink("DISABLED", "EXTERNAL_INBOUND", 2L, null)));
    assertThatThrownBy(() -> service.reactivate(7L)).isInstanceOf(NotFoundException.class);

    for (String kind : List.of("TENANT", "COUNSELLOR", "CALL")) {
      when(repository.findById(7L)).thenReturn(Optional.of(storedLink("DISABLED", kind, 1L, null)));
      assertThatThrownBy(() -> service.reactivate(7L)).isInstanceOf(NotFoundException.class);
    }

    when(repository.findById(7L)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.reactivate(7L)).isInstanceOf(NotFoundException.class);
    Mockito.verify(repository, Mockito.never()).save(any());
  }

  @Test
  void reactivate_Should_ThrowForbidden_When_AgencyAdminTargetsAnotherAgenciesLink() {
    actAsAgencyAdminOfAgencyTen();
    when(repository.findById(7L))
        .thenReturn(Optional.of(storedLink("DISABLED", "EXTERNAL_INBOUND", 1L, 11L)));

    assertThatThrownBy(() -> service.reactivate(7L)).isInstanceOf(ForbiddenException.class);
    Mockito.verify(repository, Mockito.never()).save(any());
  }

  @Test
  void delete_Should_RemoveExternalLinkOfAnyStatus() {
    for (String status : List.of("ACTIVE", "DISABLED", "USED", "EXPIRED")) {
      var link = storedLink(status, "EXTERNAL_INBOUND", 1L, null);
      when(repository.findById(7L)).thenReturn(Optional.of(link));

      service.delete(7L);

      verify(repository).delete(link);
    }
  }

  @Test
  void delete_Should_ThrowNotFound_When_OtherTenantOrOtherKindOrMissing() {
    when(repository.findById(7L))
        .thenReturn(Optional.of(storedLink("ACTIVE", "EXTERNAL_INBOUND", 2L, null)));
    assertThatThrownBy(() -> service.delete(7L)).isInstanceOf(NotFoundException.class);

    for (String kind : List.of("TENANT", "COUNSELLOR", "CALL")) {
      when(repository.findById(7L)).thenReturn(Optional.of(storedLink("ACTIVE", kind, 1L, null)));
      assertThatThrownBy(() -> service.delete(7L)).isInstanceOf(NotFoundException.class);
    }

    when(repository.findById(7L)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.delete(7L)).isInstanceOf(NotFoundException.class);
    Mockito.verify(repository, Mockito.never()).delete(any(AgencyInviteLink.class));
  }

  @Test
  void delete_Should_ThrowForbidden_When_AgencyAdminTargetsAWholeTraegerLink() {
    actAsAgencyAdminOfAgencyTen();
    when(repository.findById(7L))
        .thenReturn(Optional.of(storedLink("ACTIVE", "EXTERNAL_INBOUND", 1L, null)));

    assertThatThrownBy(() -> service.delete(7L)).isInstanceOf(ForbiddenException.class);
    Mockito.verify(repository, Mockito.never()).delete(any(AgencyInviteLink.class));
  }
}
