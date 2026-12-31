package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.caritas.cob.userservice.api.adapters.web.controller.interceptor.ApiResponseEntityExceptionHandler;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionListResponseDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.service.CaseHandoverLogsService;
import de.caritas.cob.userservice.api.service.CaseHandoverLogsService.CaseHandoverLogEntry;
import de.caritas.cob.userservice.api.service.CaseHandoverLogsService.CaseHandoverLogsResult;
import de.caritas.cob.userservice.api.service.CaseHandoverService;
import de.caritas.cob.userservice.api.service.CaseHandoverService.CaseHandoverReason;
import de.caritas.cob.userservice.api.service.CaseHandoverService.CaseHandoverRecipient;
import de.caritas.cob.userservice.api.service.CaseHandoverService.CaseHandoverStatus;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogFilter;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

@ExtendWith(MockitoExtension.class)
class CaseHandoverControllerTest {

  @Mock private CaseHandoverService caseHandoverService;
  @Mock private CaseHandoverLogsService caseHandoverLogsService;

  @InjectMocks private CaseHandoverController controller;

  private MockMvc mockMvc;

  @BeforeEach
  void setUpMockMvc() {
    mockMvc =
        MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new ApiResponseEntityExceptionHandler())
            .build();
  }

  @Test
  void extendCoAccess_returnsTheExtendedStatus() throws Exception {
    when(caseHandoverService.extendCoAccess(13L))
        .thenReturn(CaseHandoverStatus.builder().sessionId(13L).canExtend(true).build());

    for (String prefix : List.of("", "/service")) {
      mockMvc
          .perform(post(prefix + "/users/sessions/13/case-handover/extend"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.canExtend").value(true))
          .andExpect(jsonPath("$.canReclaim").value(false));
    }
  }

  @Test
  void extendCoAccess_withoutAnActiveCoAccess_isAConflict() throws Exception {
    when(caseHandoverService.extendCoAccess(13L)).thenThrow(new ConflictException("none"));

    mockMvc
        .perform(post("/users/sessions/13/case-handover/extend"))
        .andExpect(status().isConflict());
  }

  @Test
  void withdrawOffer_bothPrefixesReturnTheWithdrawnStatus() throws Exception {
    when(caseHandoverService.withdrawOffer(13L, 501L))
        .thenReturn(
            CaseHandoverStatus.builder()
                .sessionId(13L)
                .requestId(501L)
                .status("WITHDRAWN")
                .direction("PUSH")
                .build());

    for (String prefix : List.of("", "/service")) {
      mockMvc
          .perform(post(prefix + "/users/sessions/13/case-handover/501/withdraw"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.status").value("WITHDRAWN"))
          .andExpect(jsonPath("$.requestId").value(501));
    }
  }

  @Test
  void withdrawOffer_byAnyoneButTheOfferingCounsellor_isForbidden() throws Exception {
    when(caseHandoverService.withdrawOffer(13L, 501L))
        .thenThrow(new ForbiddenException("Only the offering counsellor may withdraw this offer"));

    mockMvc
        .perform(post("/users/sessions/13/case-handover/501/withdraw"))
        .andExpect(status().isForbidden());
  }

  @Test
  void withdrawOffer_afterTheOfferWasDecided_isAConflict() throws Exception {
    when(caseHandoverService.withdrawOffer(13L, 501L))
        .thenThrow(new ConflictException("This offer was already decided"));

    mockMvc
        .perform(post("/users/sessions/13/case-handover/501/withdraw"))
        .andExpect(status().isConflict());
  }

  @Test
  void withdrawOffer_unknownRequest_isNotFound() throws Exception {
    when(caseHandoverService.withdrawOffer(13L, 999L))
        .thenThrow(
            new de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException("x"));

    mockMvc
        .perform(post("/users/sessions/13/case-handover/999/withdraw"))
        .andExpect(status().isNotFound());
  }

  @Test
  void listEligibleRecipients_returnsTheConsultantsTheOfferWouldAccept() throws Exception {
    when(caseHandoverService.listEligibleRecipients(123L))
        .thenReturn(
            List.of(
                CaseHandoverRecipient.builder()
                    .consultantId("c-1")
                    .displayName("Jonas Lehmann")
                    .username("jonas.lehmann")
                    .agencyName("Beratungsstelle Nord")
                    .build()));

    mockMvc
        .perform(get("/users/sessions/123/case-handover/recipients"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].consultantId").value("c-1"))
        .andExpect(jsonPath("$[0].displayName").value("Jonas Lehmann"))
        .andExpect(jsonPath("$[0].username").value("jonas.lehmann"))
        .andExpect(jsonPath("$[0].agencyName").value("Beratungsstelle Nord"));

    verify(caseHandoverService).listEligibleRecipients(123L);
  }

  @Test
  void consentRule_bothPrefixesAnswerTheEffectiveRule() throws Exception {
    when(caseHandoverService.getEffectiveConsentRule(123L))
        .thenReturn(
            new CaseHandoverService.EffectiveConsentRule(
                123L, CaseHandoverService.ConsentRule.ASK_BEFORE_ACCESS, true));
    for (String prefix : List.of("", "/service")) {
      mockMvc
          .perform(
              org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
                  prefix + "/users/sessions/123/case-handover/consent-rule"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.sessionId").value(123))
          .andExpect(jsonPath("$.rule").value("ASK_BEFORE_ACCESS"))
          .andExpect(jsonPath("$.someAccessWithoutAsking").value(true));
    }
  }

  @Test
  void consentPreference_bothPrefixesReadAndSaveValidatedChoice() throws Exception {
    when(caseHandoverService.getConsentPreference(123L))
        .thenReturn(new CaseHandoverService.ConsentPreference(123L, false));
    when(caseHandoverService.updateConsentPreference(123L, true))
        .thenReturn(new CaseHandoverService.ConsentPreference(123L, true));
    for (String prefix : List.of("", "/service")) {
      String url = prefix + "/users/sessions/123/case-handover/consent-preference";
      mockMvc
          .perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url))
          .andExpect(status().isOk())
          .andExpect(
              org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                      "$.sessionId")
                  .value(123))
          .andExpect(
              org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                      "$.alwaysAskBeforeAdditionalAccess")
                  .value(false));
      mockMvc
          .perform(
              org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(url)
                  .contentType("application/json")
                  .content("{\"alwaysAskBeforeAdditionalAccess\":true}"))
          .andExpect(status().isOk())
          .andExpect(
              org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                      "$.alwaysAskBeforeAdditionalAccess")
                  .value(true));
      mockMvc
          .perform(
              org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(url)
                  .contentType("application/json")
                  .content("{}"))
          .andExpect(status().isBadRequest());
    }
  }

  @Test
  void listReasons_happyPath_returnsReasonList() {
    // Business reason: clients must load allowed handover reasons from a stable endpoint.
    var reasons = List.of(CaseHandoverReason.builder().code("R1").label("Reason").build());
    when(caseHandoverService.listReasons()).thenReturn(reasons);

    var response = controller.listReasons();

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertEquals(reasons, response.getBody());
  }

  @Test
  void listReasonPolicies_happyPath_returnsPolicies() {
    // Business reason: policy administration view depends on returning configured reason policies.
    var policies = List.of(CaseHandoverReason.builder().code("P1").label("Policy").build());
    when(caseHandoverService.listReasonPolicies(null)).thenReturn(policies);

    var response = controller.listReasonPolicies(null);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertEquals(policies, response.getBody());
  }

  @Test
  void updateReasonPolicies_happyPath_returnsUpdatedPolicies() {
    var input = List.of(CaseHandoverReason.builder().code("P2").label("Policy 2").build());
    var output =
        List.of(CaseHandoverReason.builder().code("P2").label("Policy 2").enabled(true).build());
    when(caseHandoverService.updateReasonPolicies(null, input)).thenReturn(output);

    var response = controller.updateReasonPolicies(null, input);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertEquals(output, response.getBody());
    verify(caseHandoverService).updateReasonPolicies(null, input);
  }

  @Test
  void reasonPolicies_passTheNamedTraegerToTheService() throws Exception {
    // FE#1725: the Admin names the Träger of the centre being edited.
    var policies = List.of(CaseHandoverReason.builder().code("P1").label("Policy").build());
    when(caseHandoverService.listReasonPolicies(7L)).thenReturn(policies);
    when(caseHandoverService.updateReasonPolicies(org.mockito.ArgumentMatchers.eq(7L), any()))
        .thenReturn(policies);

    mockMvc
        .perform(get("/service/users/case-handover/reason-policies").param("tenantId", "7"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].code").value("P1"));
    mockMvc
        .perform(
            put("/service/users/case-handover/reason-policies")
                .param("tenantId", "7")
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"code\":\"P1\",\"label\":\"Policy\",\"enabled\":true}]"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].code").value("P1"));
  }

  @Test
  void reasonPolicies_withoutTenantIdKeepTheTokenTenantPath() throws Exception {
    when(caseHandoverService.listReasonPolicies(null)).thenReturn(List.of());

    mockMvc.perform(get("/users/case-handover/reason-policies")).andExpect(status().isOk());
    verify(caseHandoverService).listReasonPolicies(null);
  }

  @Test
  void getStatus_happyPath_returnsStatusDto() {
    // Business reason: consultant clients need real-time handover status for a case.
    var status = CaseHandoverStatus.builder().sessionId(10L).status("GRANTED").build();
    when(caseHandoverService.getStatus(10L)).thenReturn(status);

    var response = controller.getStatus(10L);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertEquals(status, response.getBody());
  }

  @Test
  void searchCandidates_happyPath_returnsCandidatePage() {
    // Business reason: handover search must return candidate sessions with caller pagination.
    var candidates = new ConsultantSessionListResponseDTO();
    when(caseHandoverService.searchCandidates("abc", 3, 15, true)).thenReturn(candidates);

    var response = controller.searchCandidates("abc", 3, 15, true);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertEquals(candidates, response.getBody());
  }

  @Test
  void searchCandidates_bothPrefixesUseThePublishedDefaultsAndBounds() throws Exception {
    var empty =
        new ConsultantSessionListResponseDTO().sessions(List.of()).offset(0).count(0).total(0);
    when(caseHandoverService.searchCandidates("", 0, 15, false)).thenReturn(empty);
    when(caseHandoverService.searchCandidates("name", 3, 200, true))
        .thenReturn(
            new ConsultantSessionListResponseDTO().sessions(List.of()).offset(3).count(0).total(0));
    for (String prefix : List.of("", "/service")) {
      String path = prefix + "/users/case-handover/candidates";
      mockMvc
          .perform(get(path))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.offset").value(0));
      mockMvc
          .perform(
              get(path)
                  .param("query", "name")
                  .param("offset", "3")
                  .param("count", "200")
                  .param("archived", "true"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.offset").value(3));
    }
  }

  @Test
  void searchCandidates_rejectsOutOfRangePagesBeforeSearching() throws Exception {
    for (String prefix : List.of("", "/service")) {
      String path = prefix + "/users/case-handover/candidates";
      for (String value : List.of("0", "201")) {
        mockMvc.perform(get(path).param("count", value)).andExpect(status().isBadRequest());
      }
      mockMvc.perform(get(path).param("offset", "-1")).andExpect(status().isBadRequest());
    }
    verifyNoInteractions(caseHandoverService);
  }

  @Test
  void requestAccess_happyPath_returnsCreatedAndDelegates() {
    // Business reason: creating a handover request must persist and return the new status snapshot.
    var request = new CaseHandoverController.CaseHandoverRequestDTO();
    request.setReasonCode("COUNSELLOR_ON_HOLIDAY");
    request.setExplanation("handover please");
    request.setExpectedOwnershipRevision(3L);
    request.setOperationId(UUID.fromString("3f43450b-aab8-4f95-a379-a2f64d31f691"));
    var status = CaseHandoverStatus.builder().sessionId(11L).status("PENDING").build();
    when(caseHandoverService.requestAccess(
            11L,
            "COUNSELLOR_ON_HOLIDAY",
            "handover please",
            3L,
            UUID.fromString("3f43450b-aab8-4f95-a379-a2f64d31f691")))
        .thenReturn(status);

    var response = controller.requestAccess(11L, request);

    assertEquals(HttpStatus.CREATED, response.getStatusCode());
    assertEquals(status, response.getBody());
  }

  @Test
  void requestAccess_reasonCodeField_hasNotBlankAnnotation() throws Exception {
    // Business reason: reasons are mandatory for auditing why case handover was requested.
    Field field =
        CaseHandoverController.CaseHandoverRequestDTO.class.getDeclaredField("reasonCode");

    assertTrue(field.isAnnotationPresent(NotBlank.class));
  }

  @Test
  void requestAccess_explanationField_isLeftToTheReasonsExplanationLevel() throws Exception {
    // FE#2040: whether a text is required is decided per reason (OFF/OPTIONAL/REQUIRED) in the
    // service, so the request body itself must accept a blank explanation.
    for (Class<?> dto :
        new Class<?>[] {
          CaseHandoverController.CaseHandoverRequestDTO.class,
          CaseHandoverController.CaseHandoverBatchRequestDTO.class
        }) {
      Field field = dto.getDeclaredField("explanation");
      assertTrue(!field.isAnnotationPresent(NotBlank.class), dto.getSimpleName());
    }
  }

  @Test
  void createOffer_requiresPeriodAndOperationAndReturnsRecipientPending() throws Exception {
    var operationId = UUID.fromString("3f43450b-aab8-4f95-a379-a2f64d31f691");
    when(caseHandoverService.createOffer(
            11L, "recipient", "COUNSELLOR_ON_HOLIDAY", null, 3L, operationId))
        .thenReturn(CaseHandoverStatus.builder().status("PENDING_RECIPIENT_ACCEPTANCE").build());

    mockMvc
        .perform(
            post("/users/sessions/11/case-handover/offers")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {
                      "targetConsultantId": "recipient",
                      "reasonCode": "COUNSELLOR_ON_HOLIDAY",
                      "expectedOwnershipRevision": 3,
                      "operationId": "3f43450b-aab8-4f95-a379-a2f64d31f691"
                    }
                    """))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("PENDING_RECIPIENT_ACCEPTANCE"));
  }

  @Test
  void requestAccess_legacyPayloadWithoutEitherGuardStillDelegates() throws Exception {
    when(caseHandoverService.requestAccess(11L, "PLANNED_ABSENCE", "handover please", null, null))
        .thenReturn(CaseHandoverStatus.builder().status("GRANTED").build());
    mockMvc
        .perform(
            post("/users/sessions/11/case-handover")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"reasonCode\":\"PLANNED_ABSENCE\",\"explanation\":\"handover please\"}"))
        .andExpect(status().isCreated());
  }

  @Test
  void requestAccess_rejectsMissingOwnershipRevisionInsteadOfDefaultingToZero() throws Exception {
    mockMvc
        .perform(
            post("/users/sessions/11/case-handover")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {
                      "reasonCode": "COUNSELLOR_ON_HOLIDAY",
                      "explanation": "handover please",
                      "operationId": "3f43450b-aab8-4f95-a379-a2f64d31f691"
                    }
                    """))
        .andExpect(status().isBadRequest());
  }

  @Test
  void batch_cascadeRejectsElementWithoutOperationPreconditions() throws Exception {
    mockMvc
        .perform(
            post("/users/case-handover/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {
                      "reasonCode": "COUNSELLOR_ON_HOLIDAY",
                      "explanation": "handover please",
                      "operations": [{"sessionId": 11}]
                    }
                    """))
        .andExpect(status().isBadRequest());
  }

  @Test
  void batch_rejectsNullOperationWithoutCallingService() throws Exception {
    mockMvc
        .perform(
            post("/users/case-handover/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {
                      "reasonCode": "OTHER_EMERGENCY",
                      "explanation": "Urgent cover",
                      "operations": [null]
                    }
                    """))
        .andExpect(status().isBadRequest());

    verifyNoInteractions(caseHandoverService);
  }

  @Test
  void decideClientConsent_approvedTrue_delegatesWithTrue() {
    // Business reason: consent approval must explicitly grant handover via true flag.
    var decision = new CaseHandoverController.ClientConsentDecisionDTO();
    decision.setApproved(true);
    var status = CaseHandoverStatus.builder().status("GRANTED").build();
    when(caseHandoverService.resolveClientConsent(12L, 20L, true)).thenReturn(status);

    var response = controller.decideClientConsent(12L, 20L, decision);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertEquals(status, response.getBody());
    verify(caseHandoverService).resolveClientConsent(12L, 20L, true);
  }

  @Test
  void decideClientConsent_approvedFalse_delegatesWithFalse() {
    // Business reason: consent decline must be propagated as false without ambiguity.
    var decision = new CaseHandoverController.ClientConsentDecisionDTO();
    decision.setApproved(false);
    var status = CaseHandoverStatus.builder().status("DECLINED").build();
    when(caseHandoverService.resolveClientConsent(12L, 21L, false)).thenReturn(status);

    var response = controller.decideClientConsent(12L, 21L, decision);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertEquals(status, response.getBody());
    verify(caseHandoverService).resolveClientConsent(12L, 21L, false);
  }

  @Test
  void reclaim_happyPath_returnsTheActiveOwnerStatus() throws Exception {
    var status =
        CaseHandoverStatus.builder().sessionId(13L).status("GRANTED").canViewContent(true).build();
    when(caseHandoverService.reclaim(13L)).thenReturn(status);

    var response = controller.reclaim(13L);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertEquals(status, response.getBody());
    for (String prefix : List.of("", "/service")) {
      mockMvc
          .perform(post(prefix + "/users/sessions/13/case-handover/reclaim"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.status").value("GRANTED"))
          .andExpect(jsonPath("$.canExtend").value(false))
          .andExpect(jsonPath("$.canReclaim").value(false));
    }
  }

  @Test
  void reclaim_byAnyoneButTheOriginalCounsellor_isForbidden() throws Exception {
    when(caseHandoverService.reclaim(13L)).thenThrow(new ForbiddenException("not yours"));

    mockMvc
        .perform(post("/users/sessions/13/case-handover/reclaim"))
        .andExpect(status().isForbidden());
  }

  @Test
  void reclaim_afterAPermanentHandover_isAConflict() throws Exception {
    when(caseHandoverService.reclaim(13L)).thenThrow(new ConflictException("permanent"));

    mockMvc
        .perform(post("/users/sessions/13/case-handover/reclaim"))
        .andExpect(status().isConflict());
  }

  @Test
  void decideClientConsent_approvedField_hasNotNullAnnotation() throws Exception {
    // Business reason: explicit client decision is required before finalizing handover requests.
    Field field =
        CaseHandoverController.ClientConsentDecisionDTO.class.getDeclaredField("approved");

    assertTrue(field.isAnnotationPresent(NotNull.class));
  }

  @Test
  void requestBatchAccess_emptyOperationsField_hasNotEmptyAnnotation() throws Exception {
    // Business reason: batch handover calls must reject empty targets to avoid no-op writes.
    Field field =
        CaseHandoverController.CaseHandoverBatchRequestDTO.class.getDeclaredField("operations");

    assertTrue(field.isAnnotationPresent(NotEmpty.class));
  }

  @Test
  void requestBatchAccess_requiredExplanationFailureReturnsBadRequestBeforeProcessing()
      throws Exception {
    UUID operationId = UUID.fromString("3f43450b-aab8-4f95-a379-a2f64d31f691");
    doThrow(new BadRequestException("Explanation is required"))
        .when(caseHandoverService)
        .validateBatchExplanation("COUNSELLOR_IS_ILL", "   ");

    mockMvc
        .perform(
            post("/users/case-handover/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {
                      "reasonCode": "COUNSELLOR_IS_ILL",
                      "explanation": "   ",
                      "operations": [{
                        "sessionId": 100,
                        "expectedOwnershipRevision": 2,
                        "operationId": "%s"
                      }]
                    }
                    """
                        .formatted(operationId)))
        .andExpect(status().isBadRequest());

    verify(caseHandoverService, never()).requestAccess(any(), any(), any(), any(), any());
  }

  @Test
  void requestBatchAccess_policyChangeDuringBatchIsReportedPerOperation() throws Exception {
    UUID firstId = UUID.fromString("3f43450b-aab8-4f95-a379-a2f64d31f691");
    UUID secondId = UUID.fromString("89829f34-1fd2-44d0-899e-84bb93f85530");
    var status = CaseHandoverStatus.builder().status("PENDING").build();
    when(caseHandoverService.requestAccess(100L, "COUNSELLOR_IS_ILL", "   ", 2L, firstId))
        .thenReturn(status);
    when(caseHandoverService.requestAccess(101L, "COUNSELLOR_IS_ILL", "   ", 3L, secondId))
        .thenThrow(new BadRequestException("Explanation is required"));

    mockMvc
        .perform(
            post("/users/case-handover/batch")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {
                      "reasonCode": "COUNSELLOR_IS_ILL",
                      "explanation": "   ",
                      "operations": [
                        {
                          "sessionId": 100,
                          "expectedOwnershipRevision": 2,
                          "operationId": "%s"
                        },
                        {
                          "sessionId": 101,
                          "expectedOwnershipRevision": 3,
                          "operationId": "%s"
                        }
                      ]
                    }
                    """
                        .formatted(firstId, secondId)))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$[0].success").value(true))
        .andExpect(jsonPath("$[1].success").value(false))
        .andExpect(jsonPath("$[1].error").value("Explanation is required"));
  }

  @Test
  void requestBatchAccess_missingFirstSessionDoesNotBlockLaterOperation() {
    var request = new CaseHandoverController.CaseHandoverBatchRequestDTO();
    request.setReasonCode("COUNSELLOR_ON_HOLIDAY");
    request.setExplanation("batch");
    var missing = batchOperation(300L, 2L, "3f43450b-aab8-4f95-a379-a2f64d31f691");
    var valid = batchOperation(301L, 3L, "89829f34-1fd2-44d0-899e-84bb93f85530");
    request.setOperations(List.of(missing, valid));
    when(caseHandoverService.requestAccess(
            300L, "COUNSELLOR_ON_HOLIDAY", "batch", 2L, missing.getOperationId()))
        .thenThrow(new RuntimeException("Session not found: 300"));
    when(caseHandoverService.requestAccess(
            301L, "COUNSELLOR_ON_HOLIDAY", "batch", 3L, valid.getOperationId()))
        .thenReturn(CaseHandoverStatus.builder().status("PENDING").build());

    var response = controller.requestBatchAccess(request);

    assertEquals(HttpStatus.CREATED, response.getStatusCode());
    assertNotNull(response.getBody());
    assertFalse(response.getBody().get(0).success);
    assertTrue(response.getBody().get(1).success);
    verify(caseHandoverService).validateBatchExplanation("COUNSELLOR_ON_HOLIDAY", "batch");
  }

  @Test
  void requestBatchAccess_operationsPreserveTheirIndependentIdentities() {
    var request = new CaseHandoverController.CaseHandoverBatchRequestDTO();
    request.setReasonCode("COUNSELLOR_ON_HOLIDAY");
    request.setExplanation("batch");
    var first = batchOperation(100L, 2L, "3f43450b-aab8-4f95-a379-a2f64d31f691");
    var second = batchOperation(200L, 5L, "89829f34-1fd2-44d0-899e-84bb93f85530");
    request.setOperations(List.of(first, second));
    var status = CaseHandoverStatus.builder().status("PENDING").build();
    when(caseHandoverService.requestAccess(
            100L, "COUNSELLOR_ON_HOLIDAY", "batch", 2L, first.getOperationId()))
        .thenReturn(status);
    when(caseHandoverService.requestAccess(
            200L, "COUNSELLOR_ON_HOLIDAY", "batch", 5L, second.getOperationId()))
        .thenReturn(status);

    var response = controller.requestBatchAccess(request);

    assertEquals(HttpStatus.CREATED, response.getStatusCode());
    assertNotNull(response.getBody());
    assertEquals(2, response.getBody().size());
    verify(caseHandoverService, times(1))
        .requestAccess(100L, "COUNSELLOR_ON_HOLIDAY", "batch", 2L, first.getOperationId());
    verify(caseHandoverService, times(1))
        .requestAccess(200L, "COUNSELLOR_ON_HOLIDAY", "batch", 5L, second.getOperationId());
  }

  @Test
  void requestBatchAccess_mixedSuccessFailure_populatesErrorForFailedEntry() {
    // Business reason: batch responses must expose per-session errors so UI can retry selectively.
    var request = new CaseHandoverController.CaseHandoverBatchRequestDTO();
    request.setReasonCode("COUNSELLOR_ON_HOLIDAY");
    request.setExplanation("batch");
    var first = batchOperation(300L, 2L, "3f43450b-aab8-4f95-a379-a2f64d31f691");
    var second = batchOperation(301L, 3L, "89829f34-1fd2-44d0-899e-84bb93f85530");
    request.setOperations(List.of(first, second));
    var status = CaseHandoverStatus.builder().status("PENDING").build();
    when(caseHandoverService.requestAccess(
            300L, "COUNSELLOR_ON_HOLIDAY", "batch", 2L, first.getOperationId()))
        .thenReturn(status);
    when(caseHandoverService.requestAccess(
            301L, "COUNSELLOR_ON_HOLIDAY", "batch", 3L, second.getOperationId()))
        .thenThrow(new RuntimeException("no agency access"));

    var response = controller.requestBatchAccess(request);

    assertEquals(HttpStatus.CREATED, response.getStatusCode());
    assertNotNull(response.getBody());
    assertEquals(2, response.getBody().size());
    assertTrue(response.getBody().get(0).success);
    assertFalse(response.getBody().get(1).success);
    assertEquals("no agency access", response.getBody().get(1).error);
    assertEquals(second.getOperationId(), response.getBody().get(1).operationId);
  }

  private CaseHandoverController.CaseHandoverBatchOperationDTO batchOperation(
      Long sessionId, Long ownershipRevision, String operationId) {
    var operation = new CaseHandoverController.CaseHandoverBatchOperationDTO();
    operation.setSessionId(sessionId);
    operation.setExpectedOwnershipRevision(ownershipRevision);
    operation.setOperationId(UUID.fromString(operationId));
    return operation;
  }

  @Test
  void listLogs_happyPath_paginationDelegatesAndReturnsResponseDto() {
    // Business reason: audit log pages need stable totals and paging metadata for operations teams.
    var result =
        CaseHandoverLogsResult.builder()
            .data(List.of(CaseHandoverLogEntry.builder().requestId(7L).sessionId(8L).build()))
            .total(42L)
            .page(2)
            .perPage(10)
            .build();
    when(caseHandoverLogsService.listCaseHandoverLogs(2, 10, AdminLogFilter.none()))
        .thenReturn(result);

    var response = controller.listLogs(2, 10, null, null, null, null, null);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertNotNull(response.getBody());
    assertEquals(42L, response.getBody().total);
    assertEquals(2, response.getBody().page);
    assertEquals(10, response.getBody().perPage);
    verify(caseHandoverLogsService).listCaseHandoverLogs(2, 10, AdminLogFilter.none());
  }

  @Test
  void listLogs_Should_PassTheFiltersOn() {
    // ORISO-Admin#1368: Von/Bis, Träger, Beratungsstelle and Typ reach the query.
    when(caseHandoverLogsService.listCaseHandoverLogs(eq(1), eq(20), any(AdminLogFilter.class)))
        .thenReturn(CaseHandoverLogsResult.builder().data(List.of()).page(1).perPage(20).build());

    controller.listLogs(1, 20, "2026-12-01", "2026-12-02", 4L, 7L, List.of("granted"));

    var filter = ArgumentCaptor.forClass(AdminLogFilter.class);
    verify(caseHandoverLogsService).listCaseHandoverLogs(eq(1), eq(20), filter.capture());
    assertEquals(4L, filter.getValue().tenantId());
    assertEquals(7L, filter.getValue().agencyId());
    assertEquals(java.util.Set.of("GRANTED"), filter.getValue().types());
    assertNotNull(filter.getValue().from());
    assertNotNull(filter.getValue().toExclusive());
  }

  @Test
  void listLogs_Should_Refuse_When_TypeIsUnknown() {
    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException.class,
        () -> controller.listLogs(1, 20, null, null, null, null, List.of("ADDED")));
  }

  @Test
  void listLogs_parameters_haveMinAnnotations() throws Exception {
    // Business reason: page and page size constraints prevent invalid pagination requests.
    Method method =
        CaseHandoverController.class.getMethod(
            "listLogs",
            int.class,
            int.class,
            String.class,
            String.class,
            Long.class,
            Long.class,
            List.class);

    assertTrue(method.getParameters()[0].isAnnotationPresent(Min.class));
    assertTrue(method.getParameters()[1].isAnnotationPresent(Min.class));
  }
}
