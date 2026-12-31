package de.caritas.cob.userservice.api.admin.service.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.UserServiceMapper;
import de.caritas.cob.userservice.api.adapters.web.dto.AdminResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateAdminDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.PatchAdminDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateTenantAdminDTO;
import de.caritas.cob.userservice.api.admin.service.admin.create.CreateAdminService;
import de.caritas.cob.userservice.api.admin.service.admin.delete.DeleteAdminService;
import de.caritas.cob.userservice.api.admin.service.admin.search.RetrieveAdminService;
import de.caritas.cob.userservice.api.admin.service.admin.update.UpdateAdminService;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.model.AdminAgency;
import de.caritas.cob.userservice.api.port.out.AdminAgencyRepository;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.SearchFilter;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserAgencyRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.httpheader.SecurityHeaderSupplier;
import de.caritas.cob.userservice.api.service.httpheader.TenantHeaderSupplier;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TenantAdminUserServiceTest {

  @InjectMocks private TenantAdminUserService tenantAdminUserService;

  @Mock private SecurityHeaderSupplier securityHeaderSupplier;

  @Mock private TenantHeaderSupplier tenantHeaderSupplier;

  @Mock private RestTemplate restTemplate;

  @Mock private TenantService tenantService;

  @Mock private UpdateAdminService updateAdminService;

  @Mock private RetrieveAdminService retrieveAdminService;

  @Mock private CreateAdminService createAdminService;

  @Mock private DeleteAdminService deleteAdminService;

  @Mock private UserServiceMapper userServiceMapper;

  @Mock private AgencyService agencyService;

  @Mock private AuthenticatedUser authenticatedUser;

  @Mock private de.caritas.cob.userservice.api.port.out.ConsultantRepository consultantRepository;

  @Mock private AdminScope adminScope;
  @Mock private AdminRepository adminRepository;
  @Mock private AdminAgencyRepository adminAgencyRepository;
  @Mock private ConsultantAgencyRepository consultantAgencyRepository;
  @Mock private UserRepository userRepository;
  @Mock private SessionRepository sessionRepository;
  @Mock private UserAgencyRepository userAgencyRepository;

  /** The real scope rules over the mocked caller; admins are looked up like the service does. */
  @BeforeEach
  void useRealAdminScope() {
    var realScope =
        new AdminScope(
            authenticatedUser,
            adminRepository,
            adminAgencyRepository,
            consultantRepository,
            consultantAgencyRepository,
            agencyService,
            userRepository,
            sessionRepository,
            userAgencyRepository,
            org.mockito.Mockito.mock(
                de.caritas.cob.userservice.api.port.out.DeletionAuditLogRepository.class));
    ReflectionTestUtils.setField(realScope, "multitenancyEnabled", true);
    ReflectionTestUtils.setField(tenantAdminUserService, "adminScope", realScope);
    when(adminRepository.findById(Mockito.anyString()))
        .thenAnswer(
            call ->
                Optional.ofNullable(
                    retrieveAdminService.findAdmin(call.getArgument(0), Admin.AdminType.TENANT)));
  }

  @Test
  void createNewTenantAdmin_Should_AllowPlatformTenantId_WhenAuthenticatedUserIsPlatformAdmin() {
    // given
    CreateAdminDTO createAdminDTO = new CreateAdminDTO();
    createAdminDTO.setTenantId(0);
    Admin platformAdmin = tenantAdmin("platform-admin", 0L);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    when(createAdminService.createNewTenantAdmin(createAdminDTO)).thenReturn(platformAdmin);

    // when
    AdminResponseDTO response = tenantAdminUserService.createNewTenantAdmin(createAdminDTO);

    // then
    Mockito.verify(createAdminService).createNewTenantAdmin(createAdminDTO);
    assertThat(response.getEmbedded().getTenantId()).isEqualTo("0");
  }

  @Test
  void
      createNewTenantAdmin_Should_RejectPlatformTenantId_WhenAuthenticatedUserIsNotPlatformAdmin() {
    // given
    CreateAdminDTO createAdminDTO = new CreateAdminDTO();
    createAdminDTO.setTenantId(0);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(false);

    // when, then
    assertThatThrownBy(() -> tenantAdminUserService.createNewTenantAdmin(createAdminDTO))
        .isInstanceOf(ForbiddenException.class);
    Mockito.verifyNoInteractions(createAdminService);
  }

  @Test
  void createNewTenantAdmin_Should_RejectForeignTenantId_WhenCallerIsTenantScoped() {
    // given a tenant admin of tenant 9 trying to create an admin record for tenant 7
    CreateAdminDTO createAdminDTO = new CreateAdminDTO();
    createAdminDTO.setTenantId(7);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(false);
    when(authenticatedUser.getTenantId()).thenReturn(9L);

    // when, then
    assertThatThrownBy(() -> tenantAdminUserService.createNewTenantAdmin(createAdminDTO))
        .isInstanceOf(ForbiddenException.class);
    Mockito.verifyNoInteractions(createAdminService);
  }

  @Test
  void createNewTenantAdmin_Should_AllowOwnTenantId_WhenCallerIsTenantScoped() {
    // given
    CreateAdminDTO createAdminDTO = new CreateAdminDTO();
    createAdminDTO.setTenantId(9);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(false);
    when(authenticatedUser.getTenantId()).thenReturn(9L);
    when(createAdminService.createNewTenantAdmin(createAdminDTO))
        .thenReturn(tenantAdmin("tenant-admin-9", 9L));

    // when
    AdminResponseDTO response = tenantAdminUserService.createNewTenantAdmin(createAdminDTO);

    // then
    Mockito.verify(createAdminService).createNewTenantAdmin(createAdminDTO);
    assertThat(response.getEmbedded().getTenantId()).isEqualTo("9");
  }

  @Test
  void createNewTenantAdmin_Should_AllowForeignTenantId_WhenCallerIsPlatformAdmin() {
    // given
    CreateAdminDTO createAdminDTO = new CreateAdminDTO();
    createAdminDTO.setTenantId(7);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    when(createAdminService.createNewTenantAdmin(createAdminDTO))
        .thenReturn(tenantAdmin("tenant-admin-7", 7L));

    // when
    AdminResponseDTO response = tenantAdminUserService.createNewTenantAdmin(createAdminDTO);

    // then
    Mockito.verify(createAdminService).createNewTenantAdmin(createAdminDTO);
    assertThat(response.getEmbedded().getTenantId()).isEqualTo("7");
  }

  @Test
  void updateTenantAdmin_Should_UpdateTenantAndEnrichResponseWithTenantSubdomain() {
    // given
    EasyRandom random = new EasyRandom();
    UpdateTenantAdminDTO tenantAdminDTO = random.nextObject(UpdateTenantAdminDTO.class);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    when(tenantService.getRestrictedTenantData(1L))
        .thenReturn(new RestrictedTenantDTO().subdomain("subdomain"));
    Admin tenantAdmin = new Admin();
    tenantAdmin.setTenantId(1L);
    when(updateAdminService.updateTenantAdmin(
            Mockito.anyString(), Mockito.any(UpdateTenantAdminDTO.class)))
        .thenReturn(tenantAdmin);
    // when
    AdminResponseDTO adminResponseDTO =
        tenantAdminUserService.updateTenantAdmin("1", tenantAdminDTO);
    // then
    Mockito.verify(updateAdminService).updateTenantAdmin("1", tenantAdminDTO);
    Mockito.verify(tenantService).getRestrictedTenantData(1L);

    assertThat(adminResponseDTO.getEmbedded().getTenantSubdomain()).isEqualTo("subdomain");
  }

  @Test
  void updateTenantAdmin_Should_NotLookUpTechnicalTenant() {
    UpdateTenantAdminDTO tenantAdminDTO = new EasyRandom().nextObject(UpdateTenantAdminDTO.class);
    Admin platformAdmin = tenantAdmin("platform-admin", 0L);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    when(updateAdminService.updateTenantAdmin("platform-admin", tenantAdminDTO))
        .thenReturn(platformAdmin);

    AdminResponseDTO response =
        tenantAdminUserService.updateTenantAdmin("platform-admin", tenantAdminDTO);

    Mockito.verifyNoInteractions(tenantService);
    assertThat(response.getEmbedded().getTenantId()).isEqualTo("0");
    assertThat(response.getEmbedded().getTenantSubdomain()).isNull();
  }

  @Test
  void findTenantAdmins_Should_ReturnAllAdminsForSameTenant() {
    // given
    Long tenantId = 42L;
    Admin firstTenantAdmin = new Admin();
    firstTenantAdmin.setId("tenant-admin-1");
    firstTenantAdmin.setType(Admin.AdminType.TENANT);
    firstTenantAdmin.setTenantId(tenantId);
    Admin secondTenantAdmin = new Admin();
    secondTenantAdmin.setId("tenant-admin-2");
    secondTenantAdmin.setType(Admin.AdminType.TENANT);
    secondTenantAdmin.setTenantId(tenantId);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    when(retrieveAdminService.findTenantAdminsByTenantId(tenantId))
        .thenReturn(Arrays.asList(firstTenantAdmin, secondTenantAdmin));

    // when
    List<AdminResponseDTO> tenantAdmins = tenantAdminUserService.findTenantAdmins(tenantId);

    // then
    assertThat(tenantAdmins).hasSize(2);
    assertThat(tenantAdmins)
        .extracting(admin -> admin.getEmbedded().getId())
        .containsExactly("tenant-admin-1", "tenant-admin-2");
    assertThat(tenantAdmins)
        .extracting(admin -> admin.getEmbedded().getTenantId())
        .containsExactly("42", "42");
  }

  @Test
  void findTenantAdmin_Should_SetHasOtherIdentityTrue_When_ConsultantIdentityExists() {
    // given
    Admin admin = new Admin();
    admin.setId("tenant-admin-1");
    admin.setType(Admin.AdminType.TENANT);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    when(retrieveAdminService.findAdmin("tenant-admin-1", Admin.AdminType.TENANT))
        .thenReturn(admin);
    when(consultantRepository.findActiveIdsByIdIn(java.util.Set.of("tenant-admin-1")))
        .thenReturn(java.util.Set.of("tenant-admin-1"));

    // when
    AdminResponseDTO response = tenantAdminUserService.findTenantAdmin("tenant-admin-1");

    // then
    assertThat(response.getEmbedded().getHasOtherIdentity()).isTrue();
  }

  @Test
  void findTenantAdmin_Should_SetHasOtherIdentityFalse_When_NoConsultantIdentityExists() {
    // given
    Admin admin = new Admin();
    admin.setId("tenant-admin-1");
    admin.setType(Admin.AdminType.TENANT);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    when(retrieveAdminService.findAdmin("tenant-admin-1", Admin.AdminType.TENANT))
        .thenReturn(admin);
    when(consultantRepository.findActiveIdsByIdIn(java.util.Set.of("tenant-admin-1")))
        .thenReturn(java.util.Collections.emptySet());

    // when
    AdminResponseDTO response = tenantAdminUserService.findTenantAdmin("tenant-admin-1");

    // then
    assertThat(response.getEmbedded().getHasOtherIdentity()).isFalse();
  }

  @Test
  void findTenantAdminsByInfix_Should_NotUsePerTenantLookups() {
    // given
    PageRequest pageRequest = PageRequest.of(0, 10);
    Admin.AdminBase firstAdminBase = adminBase("tenant-admin-1", 1L);
    Admin.AdminBase secondAdminBase = adminBase("tenant-admin-2", 1L);
    Admin.AdminBase thirdAdminBase = adminBase("tenant-admin-3", 2L);
    Page<Admin.AdminBase> adminsPage =
        new PageImpl<>(
            Arrays.asList(firstAdminBase, secondAdminBase, thirdAdminBase), pageRequest, 3);
    Admin firstTenantAdmin = tenantAdmin("tenant-admin-1", 1L);
    Admin secondTenantAdmin = tenantAdmin("tenant-admin-2", 1L);
    Admin thirdTenantAdmin = tenantAdmin("tenant-admin-3", 2L);
    List<Admin> fullAdmins = Arrays.asList(firstTenantAdmin, secondTenantAdmin, thirdTenantAdmin);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    when(retrieveAdminService.findAllByInfix("*", Admin.AdminType.TENANT, pageRequest))
        .thenReturn(adminsPage);
    when(retrieveAdminService.findAllById(Mockito.anySet())).thenReturn(fullAdmins);
    when(tenantService.getRestrictedTenantData(Set.of(1L, 2L)))
        .thenReturn(List.of(new RestrictedTenantDTO().id(1L).name("Known tenant")));
    when(userServiceMapper.mapOfAdmin(
            Mockito.any(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.any(),
            Mockito.any()))
        .thenReturn(new HashMap<>());

    // when
    tenantAdminUserService.findTenantAdminsByInfix("*", SearchFilter.NONE, pageRequest);

    // then
    ArgumentCaptor<Map<Long, String>> tenantNameMapCaptor = ArgumentCaptor.forClass(Map.class);
    Mockito.verify(userServiceMapper)
        .mapOfAdmin(
            Mockito.eq(adminsPage),
            Mockito.eq(fullAdmins),
            Mockito.anyList(),
            Mockito.anyList(),
            tenantNameMapCaptor.capture(),
            Mockito.any());
    Assertions.assertEquals("Known tenant", tenantNameMapCaptor.getValue().get(1L));
    Assertions.assertFalse(tenantNameMapCaptor.getValue().containsKey(2L));
    Mockito.verify(tenantService).getRestrictedTenantData(Set.of(1L, 2L));
    Mockito.verify(tenantService, Mockito.never()).getRestrictedTenantData(Mockito.anyLong());
  }

  @Test
  void findTenantAdminsByInfix_Should_NotLookUpTechnicalTenant() {
    PageRequest pageRequest = PageRequest.of(0, 10);
    Admin.AdminBase platformAdminBase = adminBase("platform-admin", 0L);
    Page<Admin.AdminBase> adminsPage = new PageImpl<>(List.of(platformAdminBase), pageRequest, 1);
    Admin platformAdmin = tenantAdmin("platform-admin", 0L);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    when(retrieveAdminService.findAllByInfix("*", Admin.AdminType.TENANT, pageRequest))
        .thenReturn(adminsPage);
    when(retrieveAdminService.findAllById(Mockito.anySet())).thenReturn(List.of(platformAdmin));
    when(userServiceMapper.mapOfAdmin(
            Mockito.any(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.any(),
            Mockito.any()))
        .thenReturn(new HashMap<>());

    tenantAdminUserService.findTenantAdminsByInfix("*", SearchFilter.NONE, pageRequest);

    Mockito.verify(tenantService, Mockito.never()).getRestrictedTenantData(0L);
    ArgumentCaptor<Map<Long, String>> tenantNameMapCaptor = ArgumentCaptor.forClass(Map.class);
    Mockito.verify(userServiceMapper)
        .mapOfAdmin(
            Mockito.eq(adminsPage),
            Mockito.eq(List.of(platformAdmin)),
            Mockito.anyList(),
            Mockito.anyList(),
            tenantNameMapCaptor.capture(),
            Mockito.any());
    assertThat(tenantNameMapCaptor.getValue()).isEmpty();
  }

  /**
   * #968: a single tenant admin querying /useradmin/tenantadmins/search must only see admins of
   * their own tenant. Before the fix the search hit findAllByInfix unscoped and returned admins of
   * every tenant.
   */
  @Test
  void findTenantAdminsByInfix_Should_ScopeToCallerTenant_ForNonPlatformAdmin() {
    PageRequest pageRequest = PageRequest.of(0, 10);
    Admin.AdminBase ownAdminBase = adminBase("own-tenant-admin", 9L);
    Page<Admin.AdminBase> ownAdminsPage = new PageImpl<>(List.of(ownAdminBase), pageRequest, 1);
    Admin ownAdmin = tenantAdmin("own-tenant-admin", 9L);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(false);
    when(authenticatedUser.getTenantId()).thenReturn(9L);
    when(retrieveAdminService.findAllByInfixScopedToTenant(
            "*", Admin.AdminType.TENANT, 9L, pageRequest))
        .thenReturn(ownAdminsPage);
    when(retrieveAdminService.findAllById(Mockito.anySet())).thenReturn(List.of(ownAdmin));
    when(tenantService.getRestrictedTenantData(Set.of(9L)))
        .thenReturn(List.of(new RestrictedTenantDTO().id(9L).name("Own tenant")));
    when(userServiceMapper.mapOfAdmin(
            Mockito.any(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.any(),
            Mockito.any()))
        .thenReturn(new HashMap<>());

    tenantAdminUserService.findTenantAdminsByInfix("*", SearchFilter.NONE, pageRequest);

    Mockito.verify(retrieveAdminService)
        .findAllByInfixScopedToTenant("*", Admin.AdminType.TENANT, 9L, pageRequest);
    Mockito.verify(retrieveAdminService, Mockito.never())
        .findAllByInfix(Mockito.anyString(), Mockito.any(), Mockito.any(PageRequest.class));
  }

  /**
   * Fail-closed: a caller without a resolvable tenant is refused with 403 before any admin lookup,
   * never served by an unscoped query. Keeps a future branching change from re-opening #968.
   */
  @Test
  void findTenantAdminsByInfix_Should_Refuse_WhenCallerTenantIsNull() {
    PageRequest pageRequest = PageRequest.of(0, 10);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(false);
    when(authenticatedUser.getTenantId()).thenReturn(null);

    assertThatThrownBy(
            () ->
                tenantAdminUserService.findTenantAdminsByInfix("*", SearchFilter.NONE, pageRequest))
        .isInstanceOf(ForbiddenException.class);
    Mockito.verifyNoInteractions(retrieveAdminService);
  }

  @Test
  void findTenantAdminsByInfix_Should_FindNothing_ForAgencyAdmin() {
    PageRequest pageRequest = PageRequest.of(0, 10);
    when(authenticatedUser.hasRestrictedAgencyPriviliges()).thenReturn(true);
    when(authenticatedUser.getTenantId()).thenReturn(9L);
    when(authenticatedUser.getUserId()).thenReturn("agency-admin");
    when(userServiceMapper.mapOfAdmin(
            Mockito.any(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.any(),
            Mockito.any()))
        .thenReturn(new HashMap<>());

    tenantAdminUserService.findTenantAdminsByInfix("*", SearchFilter.NONE, pageRequest);

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Page<Admin.AdminBase>> mappedPage = ArgumentCaptor.forClass(Page.class);
    Mockito.verify(userServiceMapper)
        .mapOfAdmin(
            mappedPage.capture(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.any(),
            Mockito.any());
    assertThat(mappedPage.getValue()).isEmpty();
    Mockito.verify(retrieveAdminService, Mockito.never())
        .findAllByInfix(Mockito.anyString(), Mockito.any(), Mockito.any(PageRequest.class));
    Mockito.verify(retrieveAdminService, Mockito.never())
        .findAllByInfixScopedToTenant(
            Mockito.anyString(), Mockito.any(), Mockito.anyLong(), Mockito.any(PageRequest.class));
  }

  @Test
  void findTenantAdminsByInfix_Should_NotScope_ForPlatformAdmin() {
    PageRequest pageRequest = PageRequest.of(0, 10);
    Page<Admin.AdminBase> emptyPage = new PageImpl<>(List.of(), pageRequest, 0);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    when(retrieveAdminService.findAllByInfix("*", Admin.AdminType.TENANT, pageRequest))
        .thenReturn(emptyPage);
    when(userServiceMapper.mapOfAdmin(
            Mockito.any(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.any(),
            Mockito.any()))
        .thenReturn(new HashMap<>());

    tenantAdminUserService.findTenantAdminsByInfix("*", SearchFilter.NONE, pageRequest);

    Mockito.verify(retrieveAdminService).findAllByInfix("*", Admin.AdminType.TENANT, pageRequest);
    Mockito.verify(retrieveAdminService, Mockito.never())
        .findAllByInfixScopedToTenant(
            Mockito.anyString(), Mockito.any(), Mockito.anyLong(), Mockito.any(PageRequest.class));
  }

  @Test
  void findTenantAdminsByInfix_Should_ReturnEmpty_WhenTenantAdminFiltersForeignTenant() {
    PageRequest pageRequest = PageRequest.of(0, 10);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(false);
    when(authenticatedUser.getTenantId()).thenReturn(9L);
    when(userServiceMapper.mapOfAdmin(
            Mockito.any(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.any(),
            Mockito.any()))
        .thenReturn(new HashMap<>());

    tenantAdminUserService.findTenantAdminsByInfix("*", new SearchFilter(10L, null), pageRequest);

    Mockito.verify(retrieveAdminService, Mockito.never())
        .findAllByInfixScopedToTenant(
            Mockito.anyString(), Mockito.any(), Mockito.any(), Mockito.any(PageRequest.class));
    Mockito.verify(retrieveAdminService, Mockito.never())
        .findAllByInfix(Mockito.anyString(), Mockito.any(), Mockito.any(PageRequest.class));
  }

  @Test
  void findTenantAdminsByInfix_Should_ScopeToRequestedTenant_ForPlatformAdmin() {
    PageRequest pageRequest = PageRequest.of(0, 10);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    when(retrieveAdminService.findAllByInfixScopedToTenant(
            "*", Admin.AdminType.TENANT, 4L, pageRequest))
        .thenReturn(new PageImpl<>(List.of(), pageRequest, 0));
    when(userServiceMapper.mapOfAdmin(
            Mockito.any(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.anyList(),
            Mockito.any(),
            Mockito.any()))
        .thenReturn(new HashMap<>());

    tenantAdminUserService.findTenantAdminsByInfix("*", new SearchFilter(4L, null), pageRequest);

    Mockito.verify(retrieveAdminService)
        .findAllByInfixScopedToTenant("*", Admin.AdminType.TENANT, 4L, pageRequest);
  }

  // ---- #968: by-id sibling endpoints must reject foreign-tenant targets ----

  @Test
  void findTenantAdmin_Should_ThrowForbidden_WhenCallerIsInForeignTenant() {
    Admin foreignAdmin = tenantAdmin("foreign-admin", 1L);
    when(retrieveAdminService.findAdmin("foreign-admin", Admin.AdminType.TENANT))
        .thenReturn(foreignAdmin);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(false);
    when(authenticatedUser.getTenantId()).thenReturn(9L);

    assertThatThrownBy(() -> tenantAdminUserService.findTenantAdmin("foreign-admin"))
        .isInstanceOf(ForbiddenException.class);
    Mockito.verifyNoInteractions(consultantRepository);
  }

  @Test
  void updateTenantAdmin_Should_ThrowForbidden_WhenCallerIsInForeignTenant() {
    UpdateTenantAdminDTO dto = new EasyRandom().nextObject(UpdateTenantAdminDTO.class);
    dto.setTenantId(9);
    Admin foreignAdmin = tenantAdmin("foreign-admin", 1L);
    when(retrieveAdminService.findAdmin("foreign-admin", Admin.AdminType.TENANT))
        .thenReturn(foreignAdmin);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(false);
    when(authenticatedUser.getTenantId()).thenReturn(9L);

    assertThatThrownBy(() -> tenantAdminUserService.updateTenantAdmin("foreign-admin", dto))
        .isInstanceOf(ForbiddenException.class);
    Mockito.verifyNoInteractions(updateAdminService);
  }

  @Test
  void updateTenantAdmin_Should_RejectForeignTenantId_WhenCallerIsTenantScoped() {
    // given a tenant admin of tenant 9 trying to move one of its own admins to tenant 7.
    // The stored record belongs to the caller; only the requested tenant can stop this move.
    UpdateTenantAdminDTO dto = new EasyRandom().nextObject(UpdateTenantAdminDTO.class);
    dto.setTenantId(7);
    when(retrieveAdminService.findAdmin("own-admin", Admin.AdminType.TENANT))
        .thenReturn(tenantAdmin("own-admin", 9L));
    when(authenticatedUser.isPlatformAdmin()).thenReturn(false);
    when(authenticatedUser.getTenantId()).thenReturn(9L);

    // when, then
    assertThatThrownBy(() -> tenantAdminUserService.updateTenantAdmin("own-admin", dto))
        .isInstanceOf(ForbiddenException.class)
        .hasMessage(AdminScope.OUT_OF_SCOPE_MESSAGE);
    Mockito.verifyNoInteractions(updateAdminService);
  }

  @Test
  void updateTenantAdmin_Should_AllowOwnTenantId_WhenCallerIsTenantScoped() {
    // given
    UpdateTenantAdminDTO dto = new EasyRandom().nextObject(UpdateTenantAdminDTO.class);
    dto.setTenantId(9);
    Admin ownAdmin = tenantAdmin("own-admin", 9L);
    when(retrieveAdminService.findAdmin("own-admin", Admin.AdminType.TENANT)).thenReturn(ownAdmin);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(false);
    when(authenticatedUser.getTenantId()).thenReturn(9L);
    when(updateAdminService.updateTenantAdmin("own-admin", dto)).thenReturn(ownAdmin);
    when(tenantService.getRestrictedTenantData(9L))
        .thenReturn(new RestrictedTenantDTO().subdomain("tenant-nine"));

    // when
    AdminResponseDTO response = tenantAdminUserService.updateTenantAdmin("own-admin", dto);

    // then
    Mockito.verify(updateAdminService).updateTenantAdmin("own-admin", dto);
    assertThat(response.getEmbedded().getTenantId()).isEqualTo("9");
  }

  @Test
  void updateTenantAdmin_Should_AllowForeignTenantId_WhenCallerIsPlatformAdmin() {
    // given
    UpdateTenantAdminDTO dto = new EasyRandom().nextObject(UpdateTenantAdminDTO.class);
    dto.setTenantId(7);
    Admin movedAdmin = tenantAdmin("moved-admin", 7L);
    when(retrieveAdminService.findAdmin("moved-admin", Admin.AdminType.TENANT))
        .thenReturn(tenantAdmin("moved-admin", 9L));
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    when(updateAdminService.updateTenantAdmin("moved-admin", dto)).thenReturn(movedAdmin);
    when(tenantService.getRestrictedTenantData(7L))
        .thenReturn(new RestrictedTenantDTO().subdomain("tenant-seven"));

    // when
    AdminResponseDTO response = tenantAdminUserService.updateTenantAdmin("moved-admin", dto);

    // then
    Mockito.verify(updateAdminService).updateTenantAdmin("moved-admin", dto);
    assertThat(response.getEmbedded().getTenantId()).isEqualTo("7");
  }

  @Test
  void deleteTenantAdmin_Should_ThrowForbidden_WhenCallerIsInForeignTenant() {
    Admin foreignAdmin = tenantAdmin("foreign-admin", 1L);
    when(retrieveAdminService.findAdmin("foreign-admin", Admin.AdminType.TENANT))
        .thenReturn(foreignAdmin);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(false);
    when(authenticatedUser.getTenantId()).thenReturn(9L);

    assertThatThrownBy(() -> tenantAdminUserService.deleteTenantAdmin("foreign-admin"))
        .isInstanceOf(ForbiddenException.class);
    Mockito.verifyNoInteractions(deleteAdminService);
  }

  @Test
  void deleteTenantAdmin_Should_Delete_WhenCallerIsInSameTenant() {
    Admin ownAdmin = tenantAdmin("own-admin", 9L);
    when(retrieveAdminService.findAdmin("own-admin", Admin.AdminType.TENANT)).thenReturn(ownAdmin);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(false);
    when(authenticatedUser.getTenantId()).thenReturn(9L);

    tenantAdminUserService.deleteTenantAdmin("own-admin");

    Mockito.verify(deleteAdminService).deleteTenantAdmin("own-admin");
  }

  @Test
  void findTenantAdmins_Should_ThrowForbidden_WhenQueryingForeignTenant() {
    when(authenticatedUser.isPlatformAdmin()).thenReturn(false);
    when(authenticatedUser.getTenantId()).thenReturn(9L);

    assertThatThrownBy(() -> tenantAdminUserService.findTenantAdmins(1L))
        .isInstanceOf(ForbiddenException.class);
    Mockito.verify(retrieveAdminService, Mockito.never()).findTenantAdminsByTenantId(Mockito.any());
  }

  @Test
  void findTenantAdmins_Should_Allow_WhenPlatformAdminQueriesAnyTenant() {
    Admin someAdmin = tenantAdmin("some-admin", 1L);
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    when(retrieveAdminService.findTenantAdminsByTenantId(1L)).thenReturn(List.of(someAdmin));

    List<AdminResponseDTO> admins = tenantAdminUserService.findTenantAdmins(1L);

    assertThat(admins).hasSize(1);
  }

  @Test
  void deleteTenantAdmin_Should_ThrowForbidden_When_AgencyAdminSharesAnAgencyWithTheAdmin() {
    givenAgencyAdminSharingAgencyWith("shared-admin");

    assertThatThrownBy(() -> tenantAdminUserService.deleteTenantAdmin("shared-admin"))
        .isInstanceOf(ForbiddenException.class);
    Mockito.verifyNoInteractions(deleteAdminService);
  }

  @Test
  void updateTenantAdmin_Should_ThrowForbidden_When_AgencyAdminSharesAnAgencyWithTheAdmin() {
    givenAgencyAdminSharingAgencyWith("shared-admin");
    UpdateTenantAdminDTO dto = new EasyRandom().nextObject(UpdateTenantAdminDTO.class);
    dto.setTenantId(9);
    // Let the body's tenant pass, so the managed-admin check is the one that refuses.
    var scope =
        Mockito.spy(
            (AdminScope) ReflectionTestUtils.getField(tenantAdminUserService, "adminScope"));
    Mockito.doNothing().when(scope).assertMay(AdminScope.Target.tenant(9L));
    ReflectionTestUtils.setField(tenantAdminUserService, "adminScope", scope);

    assertThatThrownBy(() -> tenantAdminUserService.updateTenantAdmin("shared-admin", dto))
        .isInstanceOf(ForbiddenException.class);
    Mockito.verifyNoInteractions(updateAdminService);
  }

  @Test
  void patchTenantAdmin_Should_PatchOwnProfile_When_CallerAlsoHoldsAgencyAdmin() {
    givenAgencyAdminSharingAgencyWith("agency-admin");
    PatchAdminDTO dto = new PatchAdminDTO();
    when(updateAdminService.patchTenantAdmin("agency-admin", dto))
        .thenReturn(tenantAdmin("agency-admin", 9L));
    when(tenantService.getRestrictedTenantData(9L))
        .thenReturn(new RestrictedTenantDTO().subdomain("tenant-nine"));

    tenantAdminUserService.patchTenantAdmin("agency-admin", dto);

    Mockito.verify(updateAdminService).patchTenantAdmin("agency-admin", dto);
  }

  /** An agency admin that also holds tenant-admin reaches the endpoint, but manages no admins. */
  private void givenAgencyAdminSharingAgencyWith(String adminId) {
    when(authenticatedUser.hasRestrictedAgencyPriviliges()).thenReturn(true);
    when(authenticatedUser.getTenantId()).thenReturn(9L);
    when(authenticatedUser.getUserId()).thenReturn("agency-admin");
    when(retrieveAdminService.findAdmin(adminId, Admin.AdminType.TENANT))
        .thenReturn(tenantAdmin(adminId, 9L));
    when(adminAgencyRepository.findByAdminId(Mockito.anyString()))
        .thenReturn(List.of(AdminAgency.builder().agencyId(7L).build()));
  }

  private Admin tenantAdmin(String id, Long tenantId) {
    Admin admin = new Admin();
    admin.setId(id);
    admin.setType(Admin.AdminType.TENANT);
    admin.setTenantId(tenantId);
    return admin;
  }

  private Admin.AdminBase adminBase(String id, Long tenantId) {
    return new Admin.AdminBase() {
      @Override
      public String getId() {
        return id;
      }

      @Override
      public String getFirstName() {
        return "First";
      }

      @Override
      public String getLastName() {
        return "Last";
      }

      @Override
      public String getEmail() {
        return id + "@example.org";
      }

      @Override
      public Long getTenantId() {
        return tenantId;
      }

      @Override
      public Admin.AdminType getType() {
        return Admin.AdminType.TENANT;
      }

      @Override
      public LocalDateTime getUpdateDate() {
        return LocalDateTime.now();
      }
    };
  }
}
