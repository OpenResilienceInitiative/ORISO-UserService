package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.config.apiclient.AgencyServiceApiControllerFactory;
import de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.model.Admin.AdminType;
import de.caritas.cob.userservice.api.model.AdminAgency;
import de.caritas.cob.userservice.api.port.out.AdminAgencyRepository;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.IdentityAccountRemover;
import de.caritas.cob.userservice.api.port.out.IdentityAccountStatusLookup;
import de.caritas.cob.userservice.api.port.out.IdentityAuthentication;
import de.caritas.cob.userservice.api.port.out.IdentityClient;
import de.caritas.cob.userservice.api.port.out.IdentityDeactivator;
import de.caritas.cob.userservice.api.port.out.IdentityDummyEmailUpdater;
import de.caritas.cob.userservice.api.port.out.IdentityEmailAddressUpdater;
import de.caritas.cob.userservice.api.port.out.IdentityEmailOwnerLookup;
import de.caritas.cob.userservice.api.port.out.IdentityLocaleLookup;
import de.caritas.cob.userservice.api.port.out.IdentityPasswordChangeRequirement;
import de.caritas.cob.userservice.api.port.out.IdentityPasswordUpdater;
import de.caritas.cob.userservice.api.port.out.IdentityProfileLookup;
import de.caritas.cob.userservice.api.port.out.IdentityProfileUpdater;
import de.caritas.cob.userservice.api.port.out.IdentityReactivator;
import de.caritas.cob.userservice.api.port.out.IdentityRoleLookup;
import de.caritas.cob.userservice.api.port.out.IdentityRoleUpdater;
import de.caritas.cob.userservice.api.port.out.IdentitySecondFactor;
import de.caritas.cob.userservice.api.port.out.IdentityTenantUpdater;
import de.caritas.cob.userservice.api.port.out.IdentityUsernameAvailability;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.session.SessionTopicEnrichmentService;
import de.caritas.cob.userservice.api.tenant.TenantFixtures;
import de.caritas.cob.userservice.api.tenant.TenantResolverService;
import de.caritas.cob.userservice.api.tenant.Tenants;
import de.caritas.cob.userservice.api.tenant.WithTenant;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import jakarta.servlet.http.Cookie;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

/**
 * Cross-Träger isolation of the {@code /useradmin/**} endpoints that take an admin or user ID from
 * the path, through the real security chain and database with multitenancy enabled.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {"multitenancy.enabled=true"})
@Transactional
@Import(TenantFixtures.class)
@WithTenant(UserAdminIdScopeIT.OWN_TENANT)
class UserAdminIdScopeIT {

  private static final String CSRF_HEADER = "X-CSRF-Token";
  private static final String CSRF_VALUE = "test";
  private static final Cookie CSRF_COOKIE = new Cookie("CSRF-TOKEN", CSRF_VALUE);

  static final long OWN_TENANT = 1L;
  private static final long FOREIGN_TENANT = 2L;
  private static final long OWN_AGENCY = 9101L;
  private static final long OTHER_AGENCY_OF_OWN_TENANT = 9102L;
  private static final long FOREIGN_TENANT_AGENCY = 9201L;

  @Autowired private TenantFixtures fixtures;
  @Autowired private MockMvc mockMvc;
  @Autowired private AdminRepository adminRepository;
  @Autowired private AdminAgencyRepository adminAgencyRepository;

  @MockitoBean AgencyServiceApiControllerFactory agencyServiceApiControllerFactory;

  @MockitoBean
  de.caritas.cob.userservice.api.admin.service.agency.AgencyAdminService adminAgencyMetadata;

  @MockitoBean(
      extraInterfaces = {
        IdentityAccountRemover.class,
        IdentityAccountStatusLookup.class,
        IdentityAuthentication.class,
        IdentityDeactivator.class,
        IdentityReactivator.class,
        IdentityDummyEmailUpdater.class,
        IdentityEmailAddressUpdater.class,
        IdentityEmailOwnerLookup.class,
        IdentityLocaleLookup.class,
        IdentityPasswordChangeRequirement.class,
        IdentityPasswordUpdater.class,
        IdentityProfileLookup.class,
        IdentityProfileUpdater.class,
        IdentityRoleLookup.class,
        IdentityRoleUpdater.class,
        IdentitySecondFactor.class,
        IdentityTenantUpdater.class,
        IdentityUsernameAvailability.class
      })
  IdentityClient identityClient;

  @MockitoBean TenantService tenantService;
  @MockitoBean TenantResolverService tenantResolverService;
  @MockitoBean SessionTopicEnrichmentService sessionTopicEnrichmentService;
  @MockitoBean MatrixSynapseService matrixSynapseService;
  @MockitoBean AgencyService agencyService;

  @MockitoBean(answers = Answers.CALLS_REAL_METHODS)
  AuthenticatedUser caller;

  private Admin ownTenantAdmin;
  private Admin foreignTenantAgencyAdmin;
  private Admin callingAgencyAdmin;
  private Admin ownAgencyAdmin;
  private Admin otherAgencyAdmin;

  private final Map<Long, AgencyDTO> agencies = new HashMap<>();

  @BeforeEach
  @SuppressWarnings("unchecked")
  void seedAdminsOfTwoTenants() {
    when(tenantService.getRestrictedTenantData(anyLong()))
        .thenReturn(new RestrictedTenantDTO().subdomain("synthetic"));
    when(tenantService.getRestrictedTenantDataFresh(anyLong()))
        .thenReturn(new RestrictedTenantDTO().active(true).subdomain("synthetic"));
    when(((IdentityRoleLookup) identityClient).findAllByUserId(anyString()))
        .thenReturn(List.of("tenant-admin", "user-admin"));
    givenAgency(OWN_AGENCY, OWN_TENANT);
    givenAgency(OTHER_AGENCY_OF_OWN_TENANT, OWN_TENANT);
    givenAgency(FOREIGN_TENANT_AGENCY, FOREIGN_TENANT);
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenAnswer(
            call ->
                ((List<Long>) call.getArgument(0))
                    .stream().map(agencies::get).filter(Objects::nonNull).toList());

    ownTenantAdmin = fixtures.admin(OWN_TENANT, AdminType.TENANT);
    foreignTenantAgencyAdmin =
        fixtures.admin(FOREIGN_TENANT, AdminType.AGENCY, FOREIGN_TENANT_AGENCY);
    callingAgencyAdmin = fixtures.admin(OWN_TENANT, AdminType.AGENCY, OWN_AGENCY);
    ownAgencyAdmin = fixtures.admin(OWN_TENANT, AdminType.AGENCY, OWN_AGENCY);
    otherAgencyAdmin = fixtures.admin(OWN_TENANT, AdminType.AGENCY, OTHER_AGENCY_OF_OWN_TENANT);
  }

  // --- PUT /useradmin/tenantadmins/{adminId} -------------------------------------------------

  @Test
  @WithMockUser(authorities = {AuthorityValue.TENANT_ADMIN})
  void updateTenantAdmin_Should_Refuse_When_TenantAdminMovesAdminIntoAnotherTenant()
      throws Exception {
    actAsTenantAdmin();

    mockMvc
        .perform(
            withCsrf(put("/useradmin/tenantadmins/" + ownTenantAdmin.getId()))
                .contentType(MediaType.APPLICATION_JSON)
                .content(tenantAdminUpdate(ownTenantAdmin, FOREIGN_TENANT)))
        .andExpect(status().isForbidden());

    assertThat(tenantOf(ownTenantAdmin)).isEqualTo(OWN_TENANT);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.TENANT_ADMIN})
  void updateTenantAdmin_Should_Succeed_When_TenantAdminKeepsOwnTenant() throws Exception {
    actAsTenantAdmin();

    mockMvc
        .perform(
            withCsrf(put("/useradmin/tenantadmins/" + ownTenantAdmin.getId()))
                .contentType(MediaType.APPLICATION_JSON)
                .content(tenantAdminUpdate(ownTenantAdmin, OWN_TENANT)))
        .andExpect(status().isOk());
  }

  // --- PUT/DELETE /useradmin/agencyadmins/{adminId} (#1407) ----------------------------------

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void updateAgencyAdmin_Should_Refuse_When_AgencyAdminChangesColleagueOfSameAgency()
      throws Exception {
    actAsAgencyAdmin();
    var emailBefore = emailOf(ownAgencyAdmin);

    updateAgencyAdmin(ownAgencyAdmin, "changed@synthetic.oriso.test")
        .andExpect(status().isForbidden());

    assertThat(emailOf(ownAgencyAdmin)).isEqualTo(emailBefore);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void updateAgencyAdmin_Should_Refuse_When_AgencyAdminChangesOwnAdminRecord() throws Exception {
    actAsAgencyAdmin();
    var emailBefore = emailOf(callingAgencyAdmin);

    updateAgencyAdmin(callingAgencyAdmin, "changed@synthetic.oriso.test")
        .andExpect(status().isForbidden());

    assertThat(emailOf(callingAgencyAdmin)).isEqualTo(emailBefore);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void deleteAgencyAdmin_Should_Refuse_When_AgencyAdminDeletesColleagueOfSameAgency()
      throws Exception {
    actAsAgencyAdmin();

    mockMvc
        .perform(withCsrf(delete("/useradmin/agencyadmins/" + ownAgencyAdmin.getId())))
        .andExpect(status().isForbidden());

    assertThat(Tenants.acrossAll(() -> adminRepository.findById(ownAgencyAdmin.getId())))
        .isPresent();
  }

  /**
   * #1481: the agency-admin delete removes the login behind the id. A counsellor's id is no agency
   * admin's: 404, and the counsellor keeps the login.
   */
  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void deleteAgencyAdmin_Should_ReturnNotFoundAndKeepTheLogin_When_IdIsACounsellor()
      throws Exception {
    actAsTenantAdmin();
    var counsellor = fixtures.consultant(OWN_TENANT, OWN_AGENCY);

    mockMvc
        .perform(withCsrf(delete("/useradmin/agencyadmins/" + counsellor.getId())))
        .andExpect(status().isNotFound());

    verify((IdentityAccountRemover) identityClient, never()).deleteUser(counsellor.getId());
  }

  /** #1481: the Träger-admin delete does not remove an agency admin. */
  @Test
  @WithMockUser(authorities = {AuthorityValue.TENANT_ADMIN, AuthorityValue.USER_ADMIN})
  void deleteTenantAdmin_Should_ReturnNotFoundAndKeepTheAdmin_When_IdIsAnAgencyAdmin()
      throws Exception {
    actAsTenantAdmin();

    mockMvc
        .perform(withCsrf(delete("/useradmin/tenantadmins/" + ownAgencyAdmin.getId())))
        .andExpect(status().isNotFound());

    verify((IdentityAccountRemover) identityClient, never()).deleteUser(ownAgencyAdmin.getId());
    assertThat(Tenants.acrossAll(() -> adminRepository.findById(ownAgencyAdmin.getId())))
        .isPresent();
  }

  /** The own Träger's agency admin is still deleted, login included. */
  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void deleteAgencyAdmin_Should_Delete_When_TenantAdminDeletesAgencyAdminOfOwnTenant()
      throws Exception {
    actAsTenantAdmin();

    mockMvc
        .perform(withCsrf(delete("/useradmin/agencyadmins/" + ownAgencyAdmin.getId())))
        .andExpect(status().isOk());

    verify((IdentityAccountRemover) identityClient).deleteUser(ownAgencyAdmin.getId());
    assertThat(Tenants.acrossAll(() -> adminRepository.findById(ownAgencyAdmin.getId()))).isEmpty();
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void updateAgencyAdmin_Should_Succeed_When_TenantAdminChangesAgencyAdminOfOwnTenant()
      throws Exception {
    actAsTenantAdmin();

    updateAgencyAdmin(ownAgencyAdmin, "changed@synthetic.oriso.test").andExpect(status().isOk());

    assertThat(emailOf(ownAgencyAdmin)).isEqualTo("changed@synthetic.oriso.test");
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void updateAgencyAdmin_Should_Succeed_When_PlatformAdminChangesAgencyAdmin() throws Exception {
    actAsPlatformAdmin();

    updateAgencyAdmin(ownAgencyAdmin, "changed@synthetic.oriso.test").andExpect(status().isOk());

    assertThat(emailOf(ownAgencyAdmin)).isEqualTo("changed@synthetic.oriso.test");
  }

  // --- PUT /useradmin/accounts/{id}/status, POST .../setup-link (admin accounts) -------------

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void pauseAccount_Should_Refuse_When_AgencyAdminPausesColleagueOfSameAgency() throws Exception {
    actAsAgencyAdmin();
    when(caller.getGrantedAuthorities()).thenReturn(Set.of(AuthorityValue.USER_ADMIN));

    pauseAccount(ownAgencyAdmin).andExpect(status().isForbidden());

    assertThat(isPaused(ownAgencyAdmin)).isFalse();
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void pauseAccount_Should_Refuse_When_AgencyAdminPausesOwnAdminAccount() throws Exception {
    actAsAgencyAdmin();
    when(caller.getGrantedAuthorities()).thenReturn(Set.of(AuthorityValue.USER_ADMIN));

    pauseAccount(callingAgencyAdmin).andExpect(status().isForbidden());

    assertThat(isPaused(callingAgencyAdmin)).isFalse();
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void readAccountStatus_Should_Succeed_When_AgencyAdminReadsColleagueOfSameAgency()
      throws Exception {
    actAsAgencyAdmin();
    when(caller.getGrantedAuthorities()).thenReturn(Set.of(AuthorityValue.USER_ADMIN));

    mockMvc
        .perform(withCsrf(get("/useradmin/accounts/" + ownAgencyAdmin.getId() + "/status")))
        .andExpect(status().isOk());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN, AuthorityValue.TENANT_ADMIN})
  void pauseAccount_Should_Succeed_When_TenantAdminPausesAgencyAdminOfOwnTenant() throws Exception {
    actAsTenantAdmin();
    when(caller.getGrantedAuthorities())
        .thenReturn(Set.of(AuthorityValue.USER_ADMIN, AuthorityValue.TENANT_ADMIN));

    pauseAccount(ownAgencyAdmin).andExpect(status().isOk());

    assertThat(isPaused(ownAgencyAdmin)).isTrue();
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void reissueSetupLink_Should_Refuse_When_AgencyAdminTargetsColleagueOfSameAgency()
      throws Exception {
    actAsAgencyAdmin();

    mockMvc
        .perform(
            withCsrf(post("/useradmin/accounts/" + ownAgencyAdmin.getId() + "/setup-link"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"targetRole\":\"AGENCY_ADMIN\"}"))
        .andExpect(status().isForbidden());
  }

  // --- POST/PUT/DELETE /useradmin/agencyadmins/{adminId}/agencies ------------------------------

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void addAgency_Should_Refuse_When_AgencyAdminAddsThemselvesToAnotherAgency() throws Exception {
    actAsAgencyAdmin();

    addAgency(callingAgencyAdmin, OTHER_AGENCY_OF_OWN_TENANT).andExpect(status().isForbidden());

    assertThat(agenciesOf(callingAgencyAdmin)).containsOnly(OWN_AGENCY);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void setAgencies_Should_Refuse_When_AgencyAdminSetsAnotherAgency() throws Exception {
    actAsAgencyAdmin();

    mockMvc
        .perform(
            withCsrf(put("/useradmin/agencyadmins/" + callingAgencyAdmin.getId() + "/agencies"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "[{\"agencyId\":"
                        + OWN_AGENCY
                        + "},{\"agencyId\":"
                        + OTHER_AGENCY_OF_OWN_TENANT
                        + "}]"))
        .andExpect(status().isForbidden());

    assertThat(agenciesOf(callingAgencyAdmin)).containsOnly(OWN_AGENCY);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void removeAgency_Should_Refuse_When_AgencyAdminRemovesAdminOfAnotherAgency() throws Exception {
    actAsAgencyAdmin();

    removeAgency(otherAgencyAdmin, OTHER_AGENCY_OF_OWN_TENANT).andExpect(status().isForbidden());

    assertThat(agenciesOf(otherAgencyAdmin)).containsOnly(OTHER_AGENCY_OF_OWN_TENANT);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void addAgency_Should_Refuse_When_AgencyAdminAddsOwnAgencyToAdminOfOwnAgency() throws Exception {
    actAsAgencyAdmin();
    adminAgencyRepository.deleteByAdminIdAndAgencyId(ownAgencyAdmin.getId(), OWN_AGENCY);
    adminAgencyRepository.save(
        AdminAgency.builder().admin(ownAgencyAdmin).agencyId(OTHER_AGENCY_OF_OWN_TENANT).build());
    adminAgencyRepository.save(
        AdminAgency.builder()
            .admin(callingAgencyAdmin)
            .agencyId(OTHER_AGENCY_OF_OWN_TENANT)
            .build());

    // #1407: admin accounts are managed from above, also inside a shared agency.
    addAgency(ownAgencyAdmin, OWN_AGENCY).andExpect(status().isForbidden());

    assertThat(agenciesOf(ownAgencyAdmin)).containsOnly(OTHER_AGENCY_OF_OWN_TENANT);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void setAgencies_Should_Refuse_When_AgencyAdminEmptiesAdminOfAnotherAgency() throws Exception {
    actAsAgencyAdmin();

    setAgencies(otherAgencyAdmin).andExpect(status().isForbidden());

    assertThat(agenciesOf(otherAgencyAdmin)).containsOnly(OTHER_AGENCY_OF_OWN_TENANT);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void setAgencies_Should_Refuse_When_AgencyAdminDropsForeignAgencyOfSharedAdmin()
      throws Exception {
    actAsAgencyAdmin();
    adminAgencyRepository.save(
        AdminAgency.builder().admin(ownAgencyAdmin).agencyId(OTHER_AGENCY_OF_OWN_TENANT).build());

    setAgencies(ownAgencyAdmin, OWN_AGENCY).andExpect(status().isForbidden());

    assertThat(agenciesOf(ownAgencyAdmin)).containsOnly(OWN_AGENCY, OTHER_AGENCY_OF_OWN_TENANT);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void addAgency_Should_Refuse_When_TenantAdminAddsAnAgencyOfAnotherTenant() throws Exception {
    actAsTenantAdmin();

    addAgency(ownAgencyAdmin, FOREIGN_TENANT_AGENCY).andExpect(status().isForbidden());

    assertThat(agenciesOf(ownAgencyAdmin)).containsOnly(OWN_AGENCY);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void removeAgency_Should_Refuse_When_TenantAdminRemovesAgencyOfAnotherTenantsAdmin()
      throws Exception {
    actAsTenantAdmin();

    removeAgency(foreignTenantAgencyAdmin, FOREIGN_TENANT_AGENCY).andExpect(status().isForbidden());

    assertThat(agenciesOf(foreignTenantAgencyAdmin)).containsOnly(FOREIGN_TENANT_AGENCY);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void addAgency_Should_Succeed_When_TenantAdminAddsOwnAgencyToOwnTenantAdmin() throws Exception {
    actAsTenantAdmin();

    addAgency(ownAgencyAdmin, OTHER_AGENCY_OF_OWN_TENANT).andExpect(status().isCreated());

    assertThat(agenciesOf(ownAgencyAdmin)).contains(OWN_AGENCY, OTHER_AGENCY_OF_OWN_TENANT);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void removeAgency_Should_Succeed_When_PlatformAdminActsInAnyTenant() throws Exception {
    actAsPlatformAdmin();

    removeAgency(foreignTenantAgencyAdmin, FOREIGN_TENANT_AGENCY).andExpect(status().isOk());

    assertThat(agenciesOf(foreignTenantAgencyAdmin)).isEmpty();
  }

  // --- GET /useradmin/agencyadmins/{adminId}/agencies ---------------------------------------

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void getAdminAgencies_Should_Refuse_When_TenantAdminReadsAdminOfAnotherTenant() throws Exception {
    actAsTenantAdmin();

    mockMvc
        .perform(get("/useradmin/agencyadmins/" + foreignTenantAgencyAdmin.getId() + "/agencies"))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void getAdminAgencies_Should_Succeed_When_AgencyAdminReadsAdminOfOwnAgency() throws Exception {
    actAsAgencyAdmin();

    mockMvc
        .perform(get("/useradmin/agencyadmins/" + ownAgencyAdmin.getId() + "/agencies"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$", contains((int) OWN_AGENCY)));
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void getAdminAgencies_Should_Refuse_When_AgencyAdminReadsAdminOfAnotherAgency() throws Exception {
    actAsAgencyAdmin();

    mockMvc
        .perform(get("/useradmin/agencyadmins/" + otherAgencyAdmin.getId() + "/agencies"))
        .andExpect(status().isForbidden());
  }

  // --- GET /useradmin/users/{userId}/identities --------------------------------------------

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void getUserIdentities_Should_Refuse_When_TenantAdminReadsUserOfAnotherTenant() throws Exception {
    actAsTenantAdmin();

    mockMvc
        .perform(get("/useradmin/users/" + foreignTenantAgencyAdmin.getId() + "/identities"))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void getUserIdentities_Should_Succeed_When_TenantAdminReadsOwnTenantAdmin() throws Exception {
    actAsTenantAdmin();

    mockMvc
        .perform(get("/useradmin/users/" + ownAgencyAdmin.getId() + "/identities"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.hasAdminIdentity").value(true))
        .andExpect(jsonPath("$.hasConsultantIdentity").value(false));
  }

  // --- helpers ---------------------------------------------------------------------------------

  private ResultActions addAgency(Admin target, long agencyId) throws Exception {
    return mockMvc.perform(
        withCsrf(post("/useradmin/agencyadmins/" + target.getId() + "/agencies"))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"agencyId\":" + agencyId + "}"));
  }

  private ResultActions setAgencies(Admin target, long... agencyIds) throws Exception {
    return mockMvc.perform(
        withCsrf(put("/useradmin/agencyadmins/" + target.getId() + "/agencies"))
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                Arrays.stream(agencyIds)
                    .mapToObj(id -> "{\"agencyId\":" + id + "}")
                    .collect(Collectors.joining(",", "[", "]"))));
  }

  private ResultActions removeAgency(Admin target, long agencyId) throws Exception {
    return mockMvc.perform(
        withCsrf(delete("/useradmin/agencyadmins/" + target.getId() + "/agencies/" + agencyId)));
  }

  // --- #1263 B3: the Träger/Beratungsstelle search filter only narrows the caller's reach ------

  @Test
  @WithMockUser(authorities = {AuthorityValue.TENANT_ADMIN})
  void searchTenantAdmins_Should_FindNothing_When_TenantAdminFiltersForeignTenant()
      throws Exception {
    actAsTenantAdmin();

    assertThat(searchIds("/useradmin/tenantadmins/search", "&tenantId=" + FOREIGN_TENANT))
        .isEmpty();
    assertThat(searchIds("/useradmin/tenantadmins/search", "&tenantId=" + OWN_TENANT))
        .contains(ownTenantAdmin.getId());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void searchAgencyAdmins_Should_NotWiden_When_AgencyAdminFiltersForeignAgencyOrTenant()
      throws Exception {
    actAsAgencyAdmin();

    assertThat(searchIds("/useradmin/agencyadmins/search", "&tenantId=" + FOREIGN_TENANT))
        .isEmpty();
    assertThat(
            searchIds("/useradmin/agencyadmins/search", "&agencyId=" + OTHER_AGENCY_OF_OWN_TENANT))
        .isEmpty();
    assertThat(searchIds("/useradmin/agencyadmins/search", "&agencyId=" + FOREIGN_TENANT_AGENCY))
        .isEmpty();
    assertThat(
            searchIds(
                "/useradmin/agencyadmins/search",
                "&tenantId=" + OWN_TENANT + "&agencyId=" + OWN_AGENCY))
        .containsExactlyInAnyOrder(callingAgencyAdmin.getId(), ownAgencyAdmin.getId());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void searchAgencyAdmins_Should_KeepOwnTenant_When_TenantAdminFiltersForeignAgency()
      throws Exception {
    actAsTenantAdmin();

    assertThat(searchIds("/useradmin/agencyadmins/search", "&agencyId=" + FOREIGN_TENANT_AGENCY))
        .isEmpty();
    assertThat(
            searchIds("/useradmin/agencyadmins/search", "&agencyId=" + OTHER_AGENCY_OF_OWN_TENANT))
        .containsExactly(otherAgencyAdmin.getId());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.TENANT_ADMIN})
  void searchTenantAdmins_Should_KeepFilteredTenantList_When_FollowingHalPagination()
      throws Exception {
    actAsTenantAdmin();
    var second = fixtures.admin(OWN_TENANT, AdminType.TENANT);
    var foreign = fixtures.admin(FOREIGN_TENANT, AdminType.TENANT);
    markHalProbe(ownTenantAdmin, second, foreign);

    assertHalSearchKeepsList(
        "/useradmin/tenantadmins/search",
        "&tenantId=" + OWN_TENANT,
        Set.of(ownTenantAdmin.getId(), second.getId()));
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.TENANT_ADMIN})
  void searchPlatformAdmins_Should_KeepTenantZeroList_When_FollowingHalPagination()
      throws Exception {
    actAsPlatformAdmin();
    var first = fixtures.admin(0L, AdminType.TENANT);
    var second = fixtures.admin(0L, AdminType.TENANT);
    markHalProbe(first, second, ownTenantAdmin);

    assertHalSearchKeepsList(
        "/useradmin/tenantadmins/search", "&tenantId=0", Set.of(first.getId(), second.getId()));
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void searchAgencyAdmins_Should_KeepAssignedCentreScope_When_FollowingHalPagination()
      throws Exception {
    actAsAgencyAdmin();
    adminAgencyRepository.save(
        AdminAgency.builder()
            .admin(callingAgencyAdmin)
            .agencyId(OTHER_AGENCY_OF_OWN_TENANT)
            .build());
    markHalProbe(callingAgencyAdmin, ownAgencyAdmin, otherAgencyAdmin, foreignTenantAgencyAdmin);

    assertHalSearchKeepsList(
        "/useradmin/agencyadmins/search",
        "&tenantId=" + OWN_TENANT + "&agencyId=" + OWN_AGENCY,
        Set.of(callingAgencyAdmin.getId(), ownAgencyAdmin.getId()));
  }

  private void markHalProbe(Admin... admins) {
    Tenants.acrossAll(
        () -> {
          for (var admin : admins) {
            var stored = adminRepository.findById(admin.getId()).orElseThrow();
            stored.setFirstName("halrouteprobe");
            adminRepository.saveAndFlush(stored);
          }
          return null;
        });
  }

  /** Follow actual self/next/previous links, with one row per page and foreign probe rows. */
  private void assertHalSearchKeepsList(String path, String filter, Set<String> expectedIds)
      throws Exception {
    var ids = new ArrayList<String>();
    String next = path + "?query=halrouteprobe&page=1&perPage=1&field=FIRSTNAME&order=ASC" + filter;
    List<String> previousIds = null;
    var pagesSeen = 0;
    while (next != null) {
      assertThat(++pagesSeen).as("pagination terminates").isLessThanOrEqualTo(expectedIds.size());
      var body = halPage(next, path, expectedIds.size());
      var pageIds =
          com.jayway.jsonpath.JsonPath.<List<String>>read(body, "$._embedded[*]._embedded.id");
      ids.addAll(pageIds);

      var self = com.jayway.jsonpath.JsonPath.<String>read(body, "$._links.self.href");
      assertThat(
              com.jayway.jsonpath.JsonPath.<List<String>>read(
                  halPage(self, path, expectedIds.size()), "$._embedded[*]._embedded.id"))
          .as("self keeps the page's rows and filter")
          .containsExactlyElementsOf(pageIds);
      if (previousIds != null) {
        var previous = com.jayway.jsonpath.JsonPath.<String>read(body, "$._links.previous.href");
        assertThat(
                com.jayway.jsonpath.JsonPath.<List<String>>read(
                    halPage(previous, path, expectedIds.size()), "$._embedded[*]._embedded.id"))
            .as("previous keeps the prior page's rows and filter")
            .containsExactlyElementsOf(previousIds);
      }
      previousIds = pageIds;
      Map<String, Map<String, String>> links = com.jayway.jsonpath.JsonPath.read(body, "$._links");
      next = links.get("next") == null ? null : links.get("next").get("href");
    }
    assertThat(pagesSeen).isEqualTo(expectedIds.size());
    assertThat(ids).containsExactlyInAnyOrderElementsOf(expectedIds);
  }

  private String halPage(String url, String expectedPath, int expectedTotal) throws Exception {
    assertThat(URI.create(url).getPath())
        .as("HAL keeps the requested admin list")
        .isEqualTo(expectedPath);
    var body =
        mockMvc
            .perform(withCsrf(get(url)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(com.jayway.jsonpath.JsonPath.<Integer>read(body, "$.total"))
        .as("filtered total stays constant")
        .isEqualTo(expectedTotal);
    return body;
  }

  private List<String> searchIds(String path, String filter) throws Exception {
    var body =
        mockMvc
            .perform(
                withCsrf(
                    get(path + "?query=*&page=1&perPage=100&field=FIRSTNAME&order=ASC" + filter)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return com.jayway.jsonpath.JsonPath.read(body, "$._embedded[*]._embedded.id");
  }

  private static MockHttpServletRequestBuilder withCsrf(MockHttpServletRequestBuilder request) {
    return request.cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE);
  }

  private static String tenantAdminUpdate(Admin admin, long tenantId) {
    return "{\"firstname\":\"Synthetic\",\"lastname\":\"Admin\",\"email\":\""
        + admin.getEmail()
        + "\",\"tenantId\":"
        + tenantId
        + "}";
  }

  /** Reads in the technical context, so the tenant filter hides nothing. */
  private Long tenantOf(Admin admin) {
    return Tenants.acrossAll(
        () -> adminRepository.findById(admin.getId()).orElseThrow().getTenantId());
  }

  private ResultActions updateAgencyAdmin(Admin target, String email) throws Exception {
    return mockMvc.perform(
        withCsrf(put("/useradmin/agencyadmins/" + target.getId()))
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                "{\"firstname\":\"Synthetic\",\"lastname\":\"Admin\",\"email\":\""
                    + email
                    + "\"}"));
  }

  private ResultActions pauseAccount(Admin target) throws Exception {
    return mockMvc.perform(
        withCsrf(put("/useradmin/accounts/" + target.getId() + "/status"))
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"active\":false}"));
  }

  private boolean isPaused(Admin admin) {
    return Tenants.acrossAll(
        () -> adminRepository.findById(admin.getId()).orElseThrow().isManagedPaused());
  }

  private String emailOf(Admin admin) {
    return Tenants.acrossAll(
        () -> adminRepository.findById(admin.getId()).orElseThrow().getEmail());
  }

  private Set<Long> agenciesOf(Admin admin) {
    return Tenants.acrossAll(
        () ->
            adminAgencyRepository.findByAdminId(admin.getId()).stream()
                .map(AdminAgency::getAgencyId)
                .collect(Collectors.toSet()));
  }

  private void actAsTenantAdmin() {
    Tenants.actAs(
        caller,
        "tenant-admin-1",
        OWN_TENANT,
        UserRole.TENANT_ADMIN,
        UserRole.AGENCY_ADMIN,
        UserRole.USER_ADMIN);
  }

  private void actAsAgencyAdmin() {
    Tenants.actAs(
        caller,
        callingAgencyAdmin.getId(),
        OWN_TENANT,
        UserRole.RESTRICTED_AGENCY_ADMIN,
        UserRole.USER_ADMIN);
  }

  private void actAsPlatformAdmin() {
    Tenants.actAs(
        caller,
        "platform-admin",
        0L,
        UserRole.TENANT_ADMIN,
        UserRole.AGENCY_ADMIN,
        UserRole.USER_ADMIN);
  }

  private void givenAgency(long agencyId, long tenantId) {
    var agency = new AgencyDTO().id(agencyId).tenantId(tenantId).consultingType(1);
    when(agencyService.getAgency(agencyId)).thenReturn(agency);
    when(agencyService.getAgencyWithoutCaching(agencyId)).thenReturn(agency);
    agencies.put(agencyId, agency);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN, AuthorityValue.TENANT_ADMIN})
  void tenantPauseShowsTheSameInactiveStateInSearchFilteredListAndAccountDetail() throws Exception {
    actAsTenantAdmin();
    when(adminAgencyMetadata.retrieveAllAgencies()).thenReturn(List.of());
    when(caller.getGrantedAuthorities())
        .thenReturn(Set.of(AuthorityValue.USER_ADMIN, AuthorityValue.TENANT_ADMIN));
    when(tenantService.getRestrictedTenantDataFresh(OWN_TENANT))
        .thenReturn(new RestrictedTenantDTO().id(OWN_TENANT).active(false).subdomain("synthetic"));
    when(((IdentityAccountStatusLookup) identityClient).findEnabledById(anyString()))
        .thenReturn(java.util.Optional.of(true));
    mockMvc
        .perform(withCsrf(get("/service/useradmin/accounts/" + ownAgencyAdmin.getId() + "/status")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.active").value(false))
        .andExpect(jsonPath("$.paused").value(false))
        .andExpect(jsonPath("$.loginEnabled").value(true));
    String ownRow =
        "$._embedded[?(@._embedded.id == '" + ownAgencyAdmin.getId() + "')]._embedded.active";
    mockMvc
        .perform(
            withCsrf(
                get(
                    "/useradmin/agencyadmins/search?query=*&page=1&perPage=100&field=FIRSTNAME&order=ASC")))
        .andExpect(status().isOk())
        .andExpect(jsonPath(ownRow).value(org.hamcrest.Matchers.contains(false)));
    mockMvc
        .perform(withCsrf(get("/useradmin/agencyadmins?page=1&perPage=100")))
        .andExpect(status().isOk())
        .andExpect(jsonPath(ownRow).value(org.hamcrest.Matchers.contains(false)));
  }
}
