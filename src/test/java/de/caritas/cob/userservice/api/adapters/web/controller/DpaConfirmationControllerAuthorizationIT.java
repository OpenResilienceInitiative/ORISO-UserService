package de.caritas.cob.userservice.api.adapters.web.controller;

import static de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue.SINGLE_TENANT_ADMIN;
import static de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue.TECHNICAL_DEFAULT;
import static de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue.TENANT_ADMIN;
import static de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue.USER_ADMIN;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.caritas.cob.userservice.api.service.notification.DpaConfirmationDesk;
import de.caritas.cob.userservice.api.service.notification.DpaConfirmationDesk.Confirmation;
import de.caritas.cob.userservice.api.service.notification.DpaConfirmationDesk.State;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("testing")
class DpaConfirmationControllerAuthorizationIT {

  private static final Confirmation HELD =
      new Confirmation(5L, 7L, State.HELD_ADDRESS_CHANGED, "old@example.org", null);

  @Autowired private MockMvc mvc;

  @MockitoBean private DpaConfirmationDesk desk;

  @Test
  void platformAdminReadsAndSends() throws Exception {
    when(desk.latestOf(Set.of(7L, 9L))).thenReturn(List.of(HELD));
    when(desk.send(5L, "new@example.org")).thenReturn(HELD);

    mvc.perform(list("/useradmin").with(admin(0)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].id").value(5))
        .andExpect(jsonPath("$[0].tenantId").value(7))
        .andExpect(jsonPath("$[0].state").value("HELD_ADDRESS_CHANGED"));
    mvc.perform(send("/useradmin").with(admin(0))).andExpect(status().isOk());

    verify(desk).send(5L, "new@example.org");
  }

  @ParameterizedTest
  @ValueSource(strings = {"/useradmin", "/service/useradmin"})
  void nobodyElseMayReadOrSend(String prefix) throws Exception {
    for (var token :
        List.of(
            admin(1),
            with(SINGLE_TENANT_ADMIN),
            with(USER_ADMIN),
            with(TECHNICAL_DEFAULT))) {
      mvc.perform(list(prefix).with(token)).andExpect(status().isForbidden());
      mvc.perform(send(prefix).with(token)).andExpect(status().isForbidden());
    }
    verifyNoInteractions(desk);
  }

  private static MockHttpServletRequestBuilder list(String prefix) {
    return csrf(get(prefix + "/dpa-confirmations").param("tenant_ids", "7,9"));
  }

  private static MockHttpServletRequestBuilder send(String prefix) {
    return csrf(
        post(prefix + "/dpa-confirmations/5/send")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"recipientEmail\":\"new@example.org\"}"));
  }

  private static MockHttpServletRequestBuilder csrf(MockHttpServletRequestBuilder request) {
    return request.cookie(new Cookie("CSRF-TOKEN", "test")).header("X-CSRF-Token", "test");
  }

  private static JwtRequestPostProcessor with(String authority) {
    return jwt().authorities(new SimpleGrantedAuthority(authority));
  }

  private static JwtRequestPostProcessor admin(int tenantId) {
    return with(TENANT_ADMIN)
        .jwt(
            token ->
                token
                    .claim("realm_access", Map.of("roles", List.of("agency-admin", "tenant-admin")))
                    .claim("tenantId", tenantId));
  }
}
