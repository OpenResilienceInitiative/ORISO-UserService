package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * ORISO-Frontend#2712: a counsellor stores and reads who may manage her appointments, through the
 * security filter and the database. Seed data: 473f… and 8861… work for agency 1, 75ab… for 0.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("testing")
@Transactional
class AppointmentDelegationControllerIT {

  private static final String URL = "/users/consultants/appointment-delegation";
  private static final String MARGE = "473f7c4b-f011-4fc2-847c-ceb636a5b399";
  private static final String HERB = "88613f5d-0d40-47e0-b323-e792e7fba3ed";
  private static final String OTHER_AGENCY_COUNSELLOR = "75abe824-fb42-476d-a52a-66660113bdcc";

  @Autowired private MockMvc mvc;

  @Test
  void counsellorReadsNothingStored_ThenStoresAndReadsHerRule_ThenRestoresTheDefault()
      throws Exception {
    mvc.perform(get(URL).with(consultant(MARGE))).andExpect(status().isNoContent());

    mvc.perform(
            withCsrf(put(URL))
                .with(consultant(MARGE))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"rules\":[{\"agencyId\":1,\"mode\":\"SELECTED\","
                        + "\"excludedConsultantIds\":[],\"selectedConsultantIds\":[\""
                        + HERB
                        + "\"]}]}"))
        .andExpect(status().isNoContent());

    mvc.perform(get(URL).with(consultant(MARGE)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.rules.length()").value(1))
        .andExpect(jsonPath("$.rules[0].agencyId").value(1))
        .andExpect(jsonPath("$.rules[0].mode").value("SELECTED"))
        .andExpect(jsonPath("$.rules[0].excludedConsultantIds.length()").value(0))
        .andExpect(jsonPath("$.rules[0].selectedConsultantIds[0]").value(HERB));

    // Own data only: the colleague sees her own (empty) setting, not Marge's.
    mvc.perform(get(URL).with(consultant(HERB))).andExpect(status().isNoContent());

    mvc.perform(
            withCsrf(put(URL))
                .with(consultant(MARGE))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rules\":[]}"))
        .andExpect(status().isNoContent());
    mvc.perform(get(URL).with(consultant(MARGE))).andExpect(status().isNoContent());
  }

  @Test
  void foreignAgencyIsRefused() throws Exception {
    mvc.perform(
            withCsrf(put(URL))
                .with(consultant(MARGE))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"rules\":[{\"agencyId\":0,\"mode\":\"AGENCY\","
                        + "\"excludedConsultantIds\":[],\"selectedConsultantIds\":[]}]}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void colleagueOfAnotherAgencyIsRefused() throws Exception {
    mvc.perform(
            withCsrf(put(URL))
                .with(consultant(MARGE))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"rules\":[{\"agencyId\":1,\"mode\":\"AGENCY\",\"excludedConsultantIds\":[\""
                        + OTHER_AGENCY_COUNSELLOR
                        + "\"],\"selectedConsultantIds\":[]}]}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void unknownModeIsRefused() throws Exception {
    mvc.perform(
            withCsrf(put(URL))
                .with(consultant(MARGE))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rules\":[{\"agencyId\":1,\"mode\":\"EVERYONE\"}]}"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void askerIsForbidden() throws Exception {
    var asker =
        jwt()
            .authorities(new SimpleGrantedAuthority(AuthorityValue.USER_DEFAULT))
            .jwt(token -> token.subject("asker-1"));
    mvc.perform(get(URL).with(asker)).andExpect(status().isForbidden());
    mvc.perform(
            withCsrf(put(URL))
                .with(asker)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rules\":[]}"))
        .andExpect(status().isForbidden());
  }

  @Test
  void anonymousIsRejected_TheRouteIsNoPublicConsultantSlug() throws Exception {
    mvc.perform(get(URL)).andExpect(status().isUnauthorized());
  }

  private static RequestPostProcessor consultant(String id) {
    return jwt()
        .authorities(new SimpleGrantedAuthority(AuthorityValue.CONSULTANT_DEFAULT))
        .jwt(token -> token.subject(id));
  }

  private static MockHttpServletRequestBuilder withCsrf(MockHttpServletRequestBuilder request) {
    return request.cookie(new Cookie("CSRF-TOKEN", "test")).header("X-CSRF-TOKEN", "test");
  }
}
