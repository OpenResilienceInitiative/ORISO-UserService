package de.caritas.cob.userservice.api.adapters.web.controller;

import static de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue.CONSULTANT_DEFAULT;
import static de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue.NOTIFICATIONS_TECHNICAL;
import static de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue.TECHNICAL_DEFAULT;
import static de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue.USER_ADMIN;
import static de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue.USER_DEFAULT;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.caritas.cob.userservice.api.adapters.web.dto.AddonAudienceDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AddonClientProfileDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AddonContextDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AddonContextDTO.ConsultantRef;
import de.caritas.cob.userservice.api.adapters.web.dto.AddonContextDTO.SessionRef;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceService;
import de.caritas.cob.userservice.api.service.addon.AddonClientProfileService;
import de.caritas.cob.userservice.api.service.addon.AddonContextService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("testing")
class AddonContextControllerAuthorizationIT {

  private static final String ENDPOINT = "/users/addon-context";
  private static final String ASKER_ID = "8d3c3c2e-4a8e-4b8a-9f43-6c0a0c7d1f10";
  private static final String CONSULTANT_ID = "2d18c0de-4a8e-4b8a-9f43-6c0a0c7d1f10";

  @Autowired private MockMvc mvc;

  @MockitoBean private AddonContextService addonContextService;
  @MockitoBean private AddonClientProfileService addonClientProfileService;
  @MockitoBean private AddonAudienceService addonAudienceService;

  @Test
  void technicalServiceTokenReadsTheContext() throws Exception {
    when(addonContextService.contextOf(ASKER_ID, 1L))
        .thenReturn(
            new AddonContextDTO(
                ASKER_ID,
                "asker",
                List.of(0L),
                List.of(new SessionRef(16L, 0L, CONSULTANT_ID, "IN_PROGRESS")),
                List.of(new ConsultantRef(CONSULTANT_ID, "florian-test-berater", "Florian Test"))));

    mvc.perform(request().with(token(TECHNICAL_DEFAULT, "technical")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.userId").value(ASKER_ID))
        .andExpect(jsonPath("$.type").value("asker"))
        .andExpect(jsonPath("$.agencyIds[0]").value(0))
        .andExpect(jsonPath("$.sessions[0].id").value(16))
        .andExpect(jsonPath("$.sessions[0].agencyId").value(0))
        .andExpect(jsonPath("$.sessions[0].consultantId").value(CONSULTANT_ID))
        .andExpect(jsonPath("$.sessions[0].status").value("IN_PROGRESS"))
        .andExpect(jsonPath("$.consultants[0].id").value(CONSULTANT_ID))
        .andExpect(jsonPath("$.consultants[0].username").value("florian-test-berater"))
        .andExpect(jsonPath("$.consultants[0].displayName").value("Florian Test"));

    verify(addonContextService).contextOf(ASKER_ID, 1L);
  }

  @Test
  void unknownUserOrOtherTenantIsNotFound() throws Exception {
    when(addonContextService.contextOf(any(), anyLong()))
        .thenThrow(new NotFoundException("User not found"));

    mvc.perform(request().with(token(TECHNICAL_DEFAULT, "technical")))
        .andExpect(status().isNotFound());
  }

  @Test
  void requestWithoutTokenIsUnauthorized() throws Exception {
    mvc.perform(request()).andExpect(status().isUnauthorized());

    verifyNoInteractions(addonContextService);
  }

  @Test
  void tokensWithoutTheTechnicalRoleAreForbidden() throws Exception {
    for (var token :
        List.of(
            token(USER_DEFAULT, "user"),
            token(CONSULTANT_DEFAULT, "consultant"),
            token(USER_ADMIN, "user-admin"),
            token(NOTIFICATIONS_TECHNICAL, "notifications-technical"))) {
      mvc.perform(request().with(token)).andExpect(status().isForbidden());
    }

    verifyNoInteractions(addonContextService);
  }

  @Test
  void technicalServiceTokenReadsTheClientProfile() throws Exception {
    when(addonClientProfileService.profileOf(ASKER_ID, 16L, 1L))
        .thenReturn(
            new AddonClientProfileDTO(
                16L,
                "ratsuchend-42",
                "Sam",
                1,
                new AddonClientProfileDTO.Topic(7L, "Alkohol"),
                null,
                "3",
                "10"));

    mvc.perform(clientProfileRequest().with(token(TECHNICAL_DEFAULT, "technical")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessionId").value(16))
        .andExpect(jsonPath("$.username").value("ratsuchend-42"))
        .andExpect(jsonPath("$.displayName").value("Sam"))
        .andExpect(jsonPath("$.consultingType").value(1))
        .andExpect(jsonPath("$.topic.id").value(7))
        .andExpect(jsonPath("$.topic.name").value("Alkohol"))
        .andExpect(jsonPath("$.age").value("3"))
        .andExpect(jsonPath("$.state").value("10"));
  }

  @Test
  void clientProfileOfAnotherClientsSessionIsNotFound() throws Exception {
    when(addonClientProfileService.profileOf(any(), anyLong(), anyLong()))
        .thenThrow(new NotFoundException("Session not found"));

    mvc.perform(clientProfileRequest().with(token(TECHNICAL_DEFAULT, "technical")))
        .andExpect(status().isNotFound());
  }

  @Test
  void clientProfileNeedsTheTechnicalRole() throws Exception {
    mvc.perform(clientProfileRequest()).andExpect(status().isUnauthorized());
    for (var token :
        List.of(
            token(USER_DEFAULT, "user"),
            token(CONSULTANT_DEFAULT, "consultant"),
            token(USER_ADMIN, "user-admin"),
            token(NOTIFICATIONS_TECHNICAL, "notifications-technical"))) {
      mvc.perform(clientProfileRequest().with(token)).andExpect(status().isForbidden());
    }

    verifyNoInteractions(addonClientProfileService);
  }

  @Test
  void technicalServiceTokenQueriesAnAudience() throws Exception {
    var from = Instant.parse("2026-11-17T00:00:00Z");
    var usedUntil = Instant.parse("2026-12-01T00:00:00Z");
    when(addonAudienceService.find(
            new AddonAudienceQuery(
                1L,
                "asker",
                List.of(3L, 4L),
                null,
                null,
                null,
                usedUntil,
                from,
                null,
                true,
                null,
                new AddonAudienceQuery.Registration(
                    18,
                    27,
                    List.of("FEMALE"),
                    null,
                    List.of("Alkohol, Cannabis & Co"),
                    List.of("8")),
                true,
                new AddonAudienceQuery.Usage(
                    new AddonAudienceQuery.Range(1, null),
                    new AddonAudienceQuery.Range(null, null),
                    new AddonAudienceQuery.Range(null, null),
                    false),
                new AddonAudienceQuery.AgencyFilter(List.of("Glücksspiel"), null, null),
                null,
                2)))
        .thenReturn(new AddonAudienceDTO(3, List.of(ASKER_ID, CONSULTANT_ID), CONSULTANT_ID));

    mvc.perform(
            audienceRequest()
                .param("agencyId", "3", "4")
                .param("lastUsedUntil", usedUntil.toString())
                .param("enquiryFrom", from.toString())
                .param("accepted", "true")
                .param("ageFrom", "18")
                .param("ageTo", "27")
                .param("gender", "FEMALE")
                .param("topic", "Alkohol, Cannabis & Co")
                .param("postcode", "8")
                .param("email", "true")
                .param("appointmentsMin", "1")
                .param("groupChat", "false")
                .param("agencyTopic", "Glücksspiel")
                .param("limit", "2")
                .with(token(TECHNICAL_DEFAULT, "technical")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(3))
        .andExpect(jsonPath("$.userIds[0]").value(ASKER_ID))
        .andExpect(jsonPath("$.next").value(CONSULTANT_ID));
  }

  @Test
  void tokensWithoutTheTechnicalRoleQueryNoAudience() throws Exception {
    mvc.perform(audienceRequest()).andExpect(status().isUnauthorized());
    for (var token :
        List.of(
            token(USER_DEFAULT, "user"),
            token(CONSULTANT_DEFAULT, "consultant"),
            token(USER_ADMIN, "user-admin"),
            token(NOTIFICATIONS_TECHNICAL, "notifications-technical"))) {
      mvc.perform(audienceRequest().with(token)).andExpect(status().isForbidden());
    }

    verifyNoInteractions(addonAudienceService);
  }

  private static MockHttpServletRequestBuilder audienceRequest() {
    return get(ENDPOINT + "/audience").param("tenantId", "1").param("role", "asker");
  }

  private static MockHttpServletRequestBuilder clientProfileRequest() {
    return get(ENDPOINT + "/client-profile")
        .param("userId", ASKER_ID)
        .param("sessionId", "16")
        .param("tenantId", "1");
  }

  private static MockHttpServletRequestBuilder request() {
    return get(ENDPOINT).param("userId", ASKER_ID).param("tenantId", "1");
  }

  private static JwtRequestPostProcessor token(String authority, String realmRole) {
    return jwt()
        .authorities(new SimpleGrantedAuthority(authority))
        .jwt(
            token ->
                token
                    .claim("realm_access", Map.of("roles", List.of(realmRole)))
                    .claim("tenantId", 1));
  }
}
