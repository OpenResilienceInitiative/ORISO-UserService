package de.caritas.cob.userservice.api.adapters.web.controller;

import static de.caritas.cob.userservice.api.adapters.web.controller.UserAdminControllerIT.AGENCY_CHANGE_TYPE_PATH;
import static de.caritas.cob.userservice.api.adapters.web.controller.UserAdminControllerIT.AGENCY_CONSULTANT_PATH;
import static de.caritas.cob.userservice.api.adapters.web.controller.UserAdminControllerIT.CONSULTANT_AGENCIES_PATH;
import static de.caritas.cob.userservice.api.adapters.web.controller.UserAdminControllerIT.CONSULTANT_AGENCY_PATH;
import static de.caritas.cob.userservice.api.adapters.web.controller.UserAdminControllerIT.CONSULTANT_PATH;
import static de.caritas.cob.userservice.api.adapters.web.controller.UserAdminControllerIT.DELETE_ASKER_PATH;
import static de.caritas.cob.userservice.api.adapters.web.controller.UserAdminControllerIT.DELETE_CONSULTANT_AGENCY_PATH;
import static de.caritas.cob.userservice.api.adapters.web.controller.UserAdminControllerIT.DELETE_CONSULTANT_PATH;
import static de.caritas.cob.userservice.api.adapters.web.controller.UserAdminControllerIT.FILTERED_CONSULTANTS_PATH;
import static de.caritas.cob.userservice.api.adapters.web.controller.UserAdminControllerIT.PAGE_PARAM;
import static de.caritas.cob.userservice.api.adapters.web.controller.UserAdminControllerIT.PER_PAGE_PARAM;
import static de.caritas.cob.userservice.api.adapters.web.controller.UserAdminControllerIT.REPORT_PATH;
import static de.caritas.cob.userservice.api.adapters.web.controller.UserAdminControllerIT.SESSION_PATH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.adapters.web.dto.AskerFilter;
import de.caritas.cob.userservice.api.adapters.web.dto.AskerReactivationRequestDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AskerSearchResultDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAdminResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateConsultantAgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.TenantDeletionBlockersDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateAdminConsultantDTO;
import de.caritas.cob.userservice.api.admin.facade.AskerUserAdminFacade;
import de.caritas.cob.userservice.api.admin.facade.ConsultantAdminFacade;
import de.caritas.cob.userservice.api.admin.facade.ConsultantDeletionFacade;
import de.caritas.cob.userservice.api.admin.report.service.ViolationReportGenerator;
import de.caritas.cob.userservice.api.admin.service.session.SessionAdminService;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantDeletionBlockerService;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.service.accountinvite.ExistingAccountSetupIssuer;
import de.caritas.cob.userservice.api.service.session.SessionTopicEnrichmentService;
import de.caritas.cob.userservice.api.tenant.TenantResolverService;
import de.caritas.cob.userservice.api.tenant.WithTenant;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.UUID;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@TestPropertySource(properties = "spring.profiles.active=testing")
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureTestDatabase(replace = Replace.NONE)
@WithTenant(1L)
class UserAdminControllerAuthorizationIT {

  private static final String CSRF_HEADER = "X-CSRF-Token";
  private static final String CSRF_VALUE = "test";
  private static final Cookie CSRF_COOKIE = new Cookie("CSRF-TOKEN", CSRF_VALUE);
  private static final String REACTIVATE_ASKER_PATH =
      "/service/useradmin/askers/deletion/reactivate";
  private static final String REACTIVATE_ASKER_ALIAS_PATH = "/useradmin/askers/deletion/reactivate";
  private static final String ASKERS_PATH = "/useradmin/askers";

  private static final ObjectMapper objectMapper = new ObjectMapper();

  private static final EasyRandom easyRandom = new EasyRandom();

  /** Every request is sent by a caller of Träger 1. */
  @MockitoBean private TenantResolverService tenantResolverService;

  @MockitoBean private TenantService tenantService;

  @Autowired private MockMvc mvc;

  @MockitoBean private SessionAdminService sessionAdminService;

  @MockitoBean private ViolationReportGenerator violationReportGenerator;

  @MockitoBean private ConsultantAdminFacade consultantAdminFacade;

  @MockitoBean private ConsultantDeletionFacade consultantDeletionFacade;

  @MockitoBean private ExistingAccountSetupIssuer accountSetupIssuer;

  @MockitoBean private AskerUserAdminFacade askerUserAdminFacade;

  @MockitoBean private SessionTopicEnrichmentService sessionTopicEnrichmentService;

  @MockitoBean private TenantDeletionBlockerService tenantDeletionBlockerService;

  private static final String TENANT_DELETION_BLOCKERS_PATH =
      "/useradmin/tenants/121/deletion-blockers";

  @Test
  void getTenantDeletionBlockers_Should_ReturnUnauthorized_When_noKeycloakAuthorizationIsPresent()
      throws Exception {
    mvc.perform(
            get(TENANT_DELETION_BLOCKERS_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(tenantDeletionBlockerService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT, AuthorityValue.CONSULTANT_CREATE})
  void getTenantDeletionBlockers_Should_ReturnForbidden_When_callerIsNoAdmin() throws Exception {
    mvc.perform(
            get(TENANT_DELETION_BLOCKERS_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(tenantDeletionBlockerService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.SINGLE_TENANT_ADMIN})
  void getTenantDeletionBlockers_Should_ReturnTheBlockers_When_callerIsATraegerAdmin()
      throws Exception {
    when(tenantDeletionBlockerService.findBlockers(121L))
        .thenReturn(
            new TenantDeletionBlockersDTO()
                .deletable(false)
                .agencies(2L)
                .consultants(0L)
                .adviceSeekers(0L)
                .agencyAdmins(0L)
                .tenantAdmins(1L)
                .openInvites(0L));

    mvc.perform(
            get(TENANT_DELETION_BLOCKERS_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.deletable").value(false))
        .andExpect(jsonPath("$.agencies").value(2))
        .andExpect(jsonPath("$.tenantAdmins").value(1));
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.TENANT_ADMIN})
  void getTenantDeletionBlockers_Should_ReturnOk_When_callerHasTenantAdminAuthority()
      throws Exception {
    when(tenantDeletionBlockerService.findBlockers(121L))
        .thenReturn(new TenantDeletionBlockersDTO().deletable(true));

    mvc.perform(
            get(TENANT_DELETION_BLOCKERS_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isOk());

    verify(tenantDeletionBlockerService).findBlockers(121L);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void getTenantDeletionBlockers_Should_ReturnOk_When_callerHasUserAdminAuthority()
      throws Exception {
    when(tenantDeletionBlockerService.findBlockers(121L))
        .thenReturn(new TenantDeletionBlockersDTO().deletable(true));

    mvc.perform(
            get(TENANT_DELETION_BLOCKERS_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isOk());

    verify(tenantDeletionBlockerService).findBlockers(121L);
  }

  /** {@code AdminScope} refuses a Träger outside the caller's reach with ForbiddenException. */
  @Test
  @WithMockUser(authorities = {AuthorityValue.SINGLE_TENANT_ADMIN})
  void getTenantDeletionBlockers_Should_ReturnForbidden_When_theTraegerIsOutsideTheCallersReach()
      throws Exception {
    when(tenantDeletionBlockerService.findBlockers(121L))
        .thenThrow(new ForbiddenException("out of scope"));

    mvc.perform(
            get(TENANT_DELETION_BLOCKERS_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());
  }

  @Test
  void reactivateAsker_Should_ReturnUnauthorized_When_noKeycloakAuthorizationIsPresent()
      throws Exception {
    mvc.perform(
            post(REACTIVATE_ASKER_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(reactivationRequest())))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(askerUserAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.TENANT_ADMIN})
  void reactivateAsker_Should_ReturnForbidden_When_authorityIsNotPrivileged() throws Exception {
    mvc.perform(
            post(REACTIVATE_ASKER_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(reactivationRequest())))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(askerUserAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void reactivateAsker_Should_ReturnNoContent_When_userAdminAuthority() throws Exception {
    mvc.perform(
            post(REACTIVATE_ASKER_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(reactivationRequest())))
        .andExpect(status().isNoContent());

    verify(askerUserAdminFacade).reactivateAsker(any());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void reactivateAskerAlias_Should_BindValidRequestAndReturnNoContent() throws Exception {
    mvc.perform(
            post(REACTIVATE_ASKER_ALIAS_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(reactivationRequest())))
        .andExpect(status().isNoContent());

    verify(askerUserAdminFacade).reactivateAsker(any());
  }

  /**
   * The alias is a second URI onto the same handler, so it needs its own authorization coverage:
   * the security matchers are URI-based and can drift apart from the canonical path.
   */
  @Test
  void reactivateAskerAlias_Should_ReturnUnauthorized_When_noKeycloakAuthorizationIsPresent()
      throws Exception {
    mvc.perform(
            post(REACTIVATE_ASKER_ALIAS_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(reactivationRequest())))
        .andExpect(status().isUnauthorized());

    verifyNoInteractions(askerUserAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.TENANT_ADMIN})
  void reactivateAskerAlias_Should_ReturnForbidden_When_authorityIsNotPrivileged()
      throws Exception {
    mvc.perform(
            post(REACTIVATE_ASKER_ALIAS_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(reactivationRequest())))
        .andExpect(status().isForbidden());

    verifyNoInteractions(askerUserAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void reactivateAskerAlias_Should_RejectInvalidRequestBeforeFacadeCall() throws Exception {
    mvc.perform(
            post(REACTIVATE_ASKER_ALIAS_PATH).contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(askerUserAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void reactivateAsker_Should_ReturnForbidden_When_userAdminCrossesTenantScope() throws Exception {
    doThrow(new AccessDeniedException("cross-tenant request"))
        .when(askerUserAdminFacade)
        .reactivateAsker(any());

    mvc.perform(
            post(REACTIVATE_ASKER_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(reactivationRequest())))
        .andExpect(status().isForbidden());

    verify(askerUserAdminFacade).reactivateAsker(any());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.TECHNICAL_DEFAULT})
  void reactivateAsker_Should_ReturnNoContent_When_technicalAuthority() throws Exception {
    mvc.perform(
            post(REACTIVATE_ASKER_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsBytes(reactivationRequest())))
        .andExpect(status().isNoContent());

    verify(askerUserAdminFacade).reactivateAsker(any());
  }

  private static AskerReactivationRequestDTO reactivationRequest() {
    var request = new AskerReactivationRequestDTO();
    request.setUsername("marge.simpson@dreambau.de");
    request.setEmail("marge.simpson@dreambau.de");
    request.setTenantId(40L);
    request.setPassword("NewPassw0rd!12345!");
    return request;
  }

  @Test
  void getSessions_Should_ReturnUnauthorizedAndCallNoMethods_When_noKeycloakAuthorizationIsPresent()
      throws Exception {

    mvc.perform(get(SESSION_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(sessionAdminService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT
      })
  void getSessions_Should_ReturnForbiddenAndCallNoMethods_When_noUserAdminAuthority()
      throws Exception {

    mvc.perform(get(SESSION_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(sessionAdminService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void getSessions_Should_ReturnOkAndCallSessionAdminService_When_userAdminAuthority()
      throws Exception {

    mvc.perform(
            get(SESSION_PATH)
                .param(PAGE_PARAM, "0")
                .param(PER_PAGE_PARAM, "1")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isOk());

    verify(sessionAdminService, times(1)).findSessions(any(), anyInt(), any());
  }

  @Test
  void
      generateViolationReport_Should_ReturnUnauthorizedAndCallNoMethods_When_noKeycloakAuthorizationIsPresent()
          throws Exception {

    mvc.perform(get(REPORT_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(violationReportGenerator);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT
      })
  void generateViolationReport_Should_ReturnForbiddenAndCallNoMethods_When_noUserAdminAuthority()
      throws Exception {

    mvc.perform(get(REPORT_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(violationReportGenerator);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void
      generateViolationReport_Should_ReturnOkAndCallViolationReportGenerator_When_userAdminAuthority()
          throws Exception {

    mvc.perform(get(REPORT_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isOk());

    verify(violationReportGenerator, times(1)).generateReport();
  }

  @Test
  void
      getConsultants_Should_ReturnUnauthorizedAndCallNoMethods_When_noKeycloakAuthorizationIsPresent()
          throws Exception {

    mvc.perform(get(FILTERED_CONSULTANTS_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT
      })
  void getConsultants_Should_ReturnForbiddenAndCallNoMethods_When_noUserAdminAuthority()
      throws Exception {

    mvc.perform(get(FILTERED_CONSULTANTS_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void getConsultants_Should_ReturnOkAndCallConsultantAdminFilterService_When_userAdminAuthority()
      throws Exception {

    mvc.perform(
            get(FILTERED_CONSULTANTS_PATH)
                .param(PAGE_PARAM, "0")
                .param(PER_PAGE_PARAM, "1")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isOk());

    verify(consultantAdminFacade, times(1)).findFilteredConsultants(any(), anyInt(), any(), any());
  }

  @Test
  void getAskers_Should_ReturnUnauthorizedAndCallNoMethods_When_noKeycloakAuthorizationIsPresent()
      throws Exception {

    mvc.perform(get(ASKERS_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(askerUserAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT, AuthorityValue.CONSULTANT_CREATE})
  void getAskers_Should_ReturnForbiddenAndCallNoMethods_When_noUserAdminAuthority()
      throws Exception {

    mvc.perform(
            get(ASKERS_PATH)
                .param(PAGE_PARAM, "1")
                .param(PER_PAGE_PARAM, "20")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(askerUserAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void getAskers_Should_ReturnOkAndPassFilter_When_userAdminAuthority() throws Exception {
    when(askerUserAdminFacade.findAskers(any(), any(), any()))
        .thenReturn(new AskerSearchResultDTO().total(0L));

    mvc.perform(
            get(ASKERS_PATH)
                .param(PAGE_PARAM, "2")
                .param(PER_PAGE_PARAM, "20")
                .param("username", "anna")
                .param("agencyId", "5,6")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isOk());

    var filter = ArgumentCaptor.forClass(AskerFilter.class);
    verify(askerUserAdminFacade).findAskers(eq(2), eq(20), filter.capture());
    assertThat(filter.getValue().getUsername()).isEqualTo("anna");
    assertThat(filter.getValue().getAgencyId()).containsExactly(5L, 6L);
  }

  @Test
  void
      getConsultant_Should_ReturnUnauthorizedAndCallNoMethods_When_noKeycloakAuthorizationIsPresent()
          throws Exception {

    mvc.perform(get(CONSULTANT_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT
      })
  void getConsultant_Should_ReturnForbiddenAndCallNoMethods_When_noUserAdminAuthority()
      throws Exception {

    mvc.perform(get(CONSULTANT_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void getConsultant_Should_ReturnOkAndCallConsultantAdminFilterService_When_userAdminAuthority()
      throws Exception {

    mvc.perform(
            get(CONSULTANT_PATH + "/consultantId")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isOk());

    verify(consultantAdminFacade, times(1)).findConsultant(any());
  }

  @Test
  void
      getConsultantAgencies_Should_ReturnUnauthorizedAndCallNoMethods_When_noKeycloakAuthorizationIsPresent()
          throws Exception {
    String consultantAgencyPath =
        String.format(CONSULTANT_AGENCIES_PATH, "1da238c6-cd46-4162-80f1-bff74eafeAAA");

    mvc.perform(get(consultantAgencyPath).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT
      })
  void getConsultantAgencies_Should_ReturnForbiddenAndCallNoMethods_When_noUserAdminAuthority()
      throws Exception {
    String consultantAgencyPath =
        String.format(CONSULTANT_AGENCIES_PATH, "1da238c6-cd46-4162-80f1-bff74eafeAAA");

    mvc.perform(get(consultantAgencyPath).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void getConsultantAgencies_Should_ReturnOkAndCallConsultantAdminFacade_When_userAdminAuthority()
      throws Exception {
    String consultantId = "1da238c6-cd46-4162-80f1-bff74eafeAAA";

    String consultantAgencyPath = String.format(CONSULTANT_AGENCIES_PATH, consultantId);

    mvc.perform(get(consultantAgencyPath).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isOk());

    verify(consultantAdminFacade, times(1)).findConsultantAgencies(consultantId);
  }

  @Test
  void
      createConsultant_Should_ReturnUnauthorizedAndCallNoMethods_When_noKeycloakAuthorizationIsPresent()
          throws Exception {
    mvc.perform(post(CONSULTANT_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT
      })
  void createConsultant_Should_ReturnForbiddenAndCallNoMethods_When_noUserAdminAuthority()
      throws Exception {
    mvc.perform(post(CONSULTANT_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN, AuthorityValue.CONSULTANT_CREATE})
  void createConsultant_Should_ReturnOkAndCallConsultantAdminFilterService_When_userAdminAuthority()
      throws Exception {
    CreateConsultantDTO createConsultantDTO = easyRandom.nextObject(CreateConsultantDTO.class);
    // This test is about authorization, not payload validation. EasyRandom runs on jeasy's
    // fixed default seed, so adding fields to any DTO shifts the deterministic string stream —
    // which can hand `password` a value shorter than its @Size(min = 8) and turn this into a
    // seed-dependent 400. Pin the only min-length-constrained field to a valid value.
    createConsultantDTO.setPassword("SecurePass123!ok16");
    when(consultantAdminFacade.createNewConsultant(any()))
        .thenReturn(
            new ConsultantAdminResponseDTO().embedded(new ConsultantDTO().id("consultant-1")));

    mvc.perform(
            post(CONSULTANT_PATH)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(createConsultantDTO)))
        .andExpect(status().isOk());

    verify(consultantAdminFacade, times(1)).createNewConsultant(any());
  }

  @Test
  void
      updateConsultant_Should_ReturnUnauthorizedAndCallNoMethods_When_noKeycloakAuthorizationIsPresent()
          throws Exception {
    mvc.perform(put(CONSULTANT_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT
      })
  void updateConsultant_Should_ReturnForbiddenAndCallNoMethods_When_noUserAdminAuthority()
      throws Exception {
    mvc.perform(put(CONSULTANT_PATH).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void updateConsultant_Should_ReturnOkAndCallConsultantAdminFilterService_When_userAdminAuthority()
      throws Exception {
    UpdateAdminConsultantDTO updateConsultantDTO =
        easyRandom.nextObject(UpdateAdminConsultantDTO.class);

    mvc.perform(
            put(CONSULTANT_PATH + "/consultantId")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(updateConsultantDTO)))
        .andExpect(status().isOk());

    verify(consultantAdminFacade, times(1)).updateConsultant(anyString(), any());
  }

  @Test
  void
      createConsultantAgency_Should_ReturnUnauthorizedAndCallNoMethods_When_noKeycloakAuthorizationIsPresent()
          throws Exception {
    mvc.perform(
            post(String.format(CONSULTANT_AGENCY_PATH, "consultantId"))
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT
      })
  void createConsultantAgency_Should_ReturnForbiddenAndCallNoMethods_When_noUserAdminAuthority()
      throws Exception {
    mvc.perform(
            post(String.format(CONSULTANT_AGENCY_PATH, "consultantId"))
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void
      createConsultantAgency_Should_ReturnCreatedAndCallConsultantAdminFilterService_When_userAdminAuthority()
          throws Exception {
    CreateConsultantAgencyDTO createConsultantAgencyDTO =
        easyRandom.nextObject(CreateConsultantAgencyDTO.class);

    mvc.perform(
            post(String.format(CONSULTANT_AGENCY_PATH, "consultantId"))
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(createConsultantAgencyDTO)))
        .andExpect(status().isCreated());

    verify(consultantAdminFacade, times(1)).createNewConsultantAgency(anyString(), any());
  }

  @Test
  void setConsultantAgenciesShouldReturnUnauthorizedAndCallNoMethodsWhenNoKeycloakAuthPresent()
      throws Exception {
    mvc.perform(
            put("/useradmin/consultants/{consultantId}/agencies", UUID.randomUUID().toString())
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ANONYMOUS_DEFAULT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS
      })
  void setConsultantAgenciesShouldReturnForbiddenAndCallNoMethodsIfNotUserAdmin() throws Exception {
    mvc.perform(
            put("/useradmin/consultants/{consultantId}/agencies", UUID.randomUUID().toString())
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN, AuthorityValue.CONSULTANT_UPDATE})
  void setConsultantAgenciesShouldReturnOkAndCallConsultantAdminFacade() throws Exception {
    var agencies = List.of(easyRandom.nextObject(CreateConsultantAgencyDTO.class));

    mvc.perform(
            put("/useradmin/consultants/{consultantId}/agencies", UUID.randomUUID().toString())
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(agencies)))
        .andExpect(status().isOk());
    verify(consultantAdminFacade).setConsultantAgencies(anyString(), any());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.RESTRICTED_AGENCY_ADMIN})
  void stampCaseSharing_Should_ReachTheFacade_When_restrictedAgencyAdmin() throws Exception {
    mvc.perform(
            post("/useradmin/agencies/1/casesharingstamp")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isOk());

    verify(consultantAdminFacade).stampCaseSharingBeforeSettingChange(1L);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void stampCaseSharing_Should_ReturnForbiddenAndCallNoMethods_When_noAdminAuthority()
      throws Exception {
    mvc.perform(
            post("/useradmin/agencies/1/casesharingstamp")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  void
      changeAgencyType_Should_ReturnUnauthorizedAndCallNoMethods_When_noKeycloakAuthorizationIsPresent()
          throws Exception {
    mvc.perform(
            post(AGENCY_CHANGE_TYPE_PATH)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT
      })
  void changeAgencyType_Should_ReturnForbiddenAndCallNoMethods_When_noUserAdminAuthority()
      throws Exception {
    mvc.perform(
            post(AGENCY_CHANGE_TYPE_PATH)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void changeAgencyType_Should_ReturnCreatedAndCallConsultantAdmin_When_userAdminAuthority()
      throws Exception {
    mvc.perform(
            post(AGENCY_CHANGE_TYPE_PATH)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(this.consultantAdminFacade, times(1)).changeAgencyType(any(), any());
  }

  @Test
  void
      deleteConsultantAgency_Should_ReturnUnauthorizedAndCallNoMethods_When_noKeycloakAuthorizationIsPresent()
          throws Exception {
    mvc.perform(
            delete(String.format(DELETE_CONSULTANT_AGENCY_PATH, "1", 1L))
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT
      })
  void deleteConsultantAgency_Should_ReturnForbiddenAndCallNoMethods_When_noUserAdminAuthority()
      throws Exception {
    mvc.perform(
            delete(String.format(DELETE_CONSULTANT_AGENCY_PATH, "1", 1L))
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void deleteConsultantAgency_Should_ReturnCreatedAndCallConsultantAdmin_When_userAdminAuthority()
      throws Exception {
    mvc.perform(
            delete(String.format(DELETE_CONSULTANT_AGENCY_PATH, "1", 1L))
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(this.consultantAdminFacade, times(1)).markConsultantAgencyForDeletion(any(), any());
  }

  @Test
  void
      deleteConsultant_Should_ReturnUnauthorizedAndCallNoMethods_When_noKeycloakAuthorizationIsPresent()
          throws Exception {
    mvc.perform(
            delete(DELETE_CONSULTANT_PATH)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT
      })
  void deleteConsultant_Should_ReturnForbiddenAndCallNoMethods_When_noUserAdminAuthority()
      throws Exception {
    mvc.perform(
            delete(DELETE_CONSULTANT_PATH)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void
      deleteConsultant_Should_MarkConsultantForDeletionAndCallConsultantAdmin_When_userAdminAuthority()
          throws Exception {
    mvc.perform(
            delete(DELETE_CONSULTANT_PATH)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(consultantDeletionFacade, times(1)).deleteWithTimeToCancel(any(), anyBoolean());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.RESTRICTED_AGENCY_ADMIN})
  void deleteConsultant_Should_ReturnForbidden_When_userDoesNotHaveUserAdminAuthority()
      throws Exception {
    // Non-UUID consultant ids stay governed by the /useradmin/** catch-all (USER_ADMIN only).
    mvc.perform(
            delete(DELETE_CONSULTANT_PATH)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoInteractions(consultantDeletionFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.RESTRICTED_AGENCY_ADMIN})
  void
      deleteConsultant_Should_ReturnOkAndCallConsultantAdmin_When_restrictedAgencyAdminAuthorityOnUuidPath()
          throws Exception {
    // DEL-GUARD-01: real consultant ids are UUIDs; restricted agency admins must be able to
    // reach the endpoint (agency scoping is enforced in ConsultantDeletionFacade).
    mvc.perform(
            delete(CONSULTANT_PATH + "/" + UUID.randomUUID())
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(consultantDeletionFacade, times(1)).deleteWithTimeToCancel(any(), anyBoolean());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void deleteConsultant_Should_NotBeDeniedBySecurity_When_userAdminUsesServicePrefixedPath()
      throws Exception {
    // DEL-GUARD-02: the service-prefixed path is both authorized and mapped inside the app.
    mvc.perform(
            delete("/service" + CONSULTANT_PATH + "/" + UUID.randomUUID())
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(consultantDeletionFacade, times(1)).deleteWithTimeToCancel(any(), anyBoolean());
  }

  /** ORISO-Frontend#2974: the delete dialog is open to the same admins as the former request. */
  @Test
  @WithMockUser(authorities = {AuthorityValue.RESTRICTED_AGENCY_ADMIN})
  void theDeleteDialog_Should_beOpenToAnAgencyAdmin() throws Exception {
    var path = CONSULTANT_PATH + "/" + UUID.randomUUID() + "/deletion";

    mvc.perform(get(path)).andExpect(status().isOk());
    mvc.perform(
            post(path)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rule\":\"TAKEOVER_PROPOSED\",\"circles\":[]}"))
        .andExpect(status().is2xxSuccessful());

    verify(consultantDeletionFacade).preview(any());
    verify(consultantDeletionFacade).deleteNow(any(), anyBoolean(), any(), any());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void theDeleteDialog_Should_beClosedToACounsellor() throws Exception {
    var path = CONSULTANT_PATH + "/" + UUID.randomUUID() + "/deletion";

    mvc.perform(get(path)).andExpect(status().isForbidden());
    mvc.perform(
            post(path)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"))
        .andExpect(status().isForbidden());

    verifyNoInteractions(consultantDeletionFacade);
  }

  @Test
  void deleteAsker_Should_ReturnUnauthorizedAndCallNoMethods_When_noKeycloakAuthorizationIsPresent()
      throws Exception {
    mvc.perform(delete(DELETE_ASKER_PATH).contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(askerUserAdminFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT
      })
  void deleteAsker_Should_ReturnForbiddenAndCallNoMethods_When_noUserAdminAuthority()
      throws Exception {
    mvc.perform(delete(DELETE_ASKER_PATH).contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(askerUserAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void deleteAsker_Should_ReturnOkAndCallUserAdminFacade_When_userAdminAuthority()
      throws Exception {
    mvc.perform(delete(DELETE_ASKER_PATH).contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(this.askerUserAdminFacade, times(1)).markAskerForDeletion(any());
  }

  @Test
  void
      getAgencyConsultants_Should_ReturnUnauthorizedAndCallNoMethods_When_noKeycloakAuthorizationIsPresent()
          throws Exception {
    mvc.perform(
            get(String.format(AGENCY_CONSULTANT_PATH, "1")).contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT
      })
  void getAgencyConsultants_Should_ReturnForbiddenAndCallNoMethods_When_noUserAdminAuthority()
      throws Exception {
    mvc.perform(
            get(String.format(AGENCY_CONSULTANT_PATH, "1")).contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantAdminFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_ADMIN})
  void getAgencyConsultants_Should_ReturnOkAndCallUserAdminFacade_When_userAdminAuthority()
      throws Exception {
    mvc.perform(
            get(String.format(AGENCY_CONSULTANT_PATH, "1")).contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(this.consultantAdminFacade, times(1)).findConsultantsForAgency(any());
  }
}
