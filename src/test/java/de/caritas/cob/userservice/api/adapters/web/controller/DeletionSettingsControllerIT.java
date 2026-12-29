package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.port.out.ConfigurationChangeRepository;
import de.caritas.cob.userservice.api.port.out.DeletionSettingRepository;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * ADR-049: Admin &gt; Global settings &gt; Löschen and Admin &gt; Logs &gt; Konfiguration through
 * the real security chain, controller, service and database. Every admin role reads, only the
 * platform admin changes, every change is logged once, and the read window the seeker deletion uses
 * follows the stored value.
 */
@TestPropertySource(
    properties = {
      "spring.profiles.active=testing",
      "spring.datasource.url=jdbc:h2:mem:deletion-settings;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
      "spring.datasource.username=sa",
      "spring.datasource.password=sa",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.sql.init.mode=never",
      "spring.jpa.hibernate.ddl-auto=create-drop",
      "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
      "keycloak.auth-server-url=https://auth.testing",
      "keycloak.realm=testing",
      "keycloak.config.admin-username=admin",
      "keycloak.config.admin-password=secret",
      "identity.openid-connect-url=https://auth.testing/realms/testing/protocol/openid-connect",
      "consulting.type.service.api.url=https://consulting-type.testing/service",
      "tenant.service.api.url=https://tenant.testing/service",
      "matrix.apiUrl=https://matrix.testing",
      "matrix.registrationSharedSecret=secret"
    })
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureTestDatabase(replace = Replace.NONE)
@ActiveProfiles("testing")
class DeletionSettingsControllerIT {

  private static final String SETTINGS = "/service/useradmin/deletion-settings";
  private static final String LOG = "/service/useradmin/configuration-changes";
  private static final String WINDOWS = "/service/users/deletion-windows";
  private static final String MAIL_WINDOW = "deletion.chatType.MAIL.readWindow";

  @MockitoBean
  private de.caritas.cob.userservice.api.workflow.accountinactivity.AccountInactivityService
      lifecycle;

  @MockitoBean private AuthenticatedUser authenticatedUser;

  @Autowired private MockMvc mvc;
  @Autowired private DeletionSettingRepository settingRepository;
  @Autowired private ConfigurationChangeRepository changeRepository;
  @Autowired private DeletionSettingsService service;

  @BeforeEach
  void activeCaller() {
    when(lifecycle.admit(
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
        .thenReturn(true);
    when(authenticatedUser.getUserId()).thenReturn("platform-admin");
  }

  @AfterEach
  void cleanUp() {
    changeRepository.deleteAll();
    settingRepository.deleteAll();
  }

  /** The realm roles and the authorities the real converter derives from them. */
  private static RequestPostProcessor roles(long tenantId, String... roles) {
    var authorities =
        java.util.Arrays.stream(roles)
            .flatMap(
                role ->
                    java.util.Arrays.stream(
                            de.caritas.cob.userservice.api.config.auth.UserRole.values())
                        .filter(r -> r.getValue().equals(role))
                        .flatMap(
                            r ->
                                de
                                    .caritas
                                    .cob
                                    .userservice
                                    .api
                                    .config
                                    .auth
                                    .Authority
                                    .getAuthoritiesByUserRole(r)
                                    .stream()))
            .map(org.springframework.security.core.authority.SimpleGrantedAuthority::new)
            .toArray(org.springframework.security.core.GrantedAuthority[]::new);
    return jwt()
        .authorities(authorities)
        .jwt(
            token ->
                token
                    .claim("realm_access", Map.of("roles", List.of(roles)))
                    .claim("tenantId", tenantId));
  }

  private static RequestPostProcessor platformAdmin() {
    return roles(0, "agency-admin", "tenant-admin");
  }

  private static MockHttpServletRequestBuilder putJson(String body) {
    return put(SETTINGS)
        .contentType(MediaType.APPLICATION_JSON)
        .content(body)
        .cookie(new Cookie("CSRF-TOKEN", "test"))
        .header("X-CSRF-Token", "test");
  }

  private static String change(String key, String value, String preset) {
    return """
        {"changes":[{"key":"%s","value":"%s"}],"preset":%s}
        """
        .formatted(key, value, preset == null ? "null" : "\"" + preset + "\"");
  }

  @Test
  void everyAdminRoleReads_onlyThePlatformAdminChanges() throws Exception {
    mvc.perform(get(SETTINGS)).andExpect(status().isUnauthorized());
    mvc.perform(get(SETTINGS).with(roles(7, "agency-admin", "tenant-admin")))
        .andExpect(status().isOk());
    mvc.perform(get(SETTINGS).with(roles(7, "restricted-agency-admin"))).andExpect(status().isOk());
    mvc.perform(get(LOG).with(roles(7, "restricted-agency-admin"))).andExpect(status().isOk());
    mvc.perform(get(SETTINGS).with(roles(7, "restricted-consultant-admin")))
        .andExpect(status().isOk());
    mvc.perform(get(LOG).with(roles(7, "restricted-consultant-admin"))).andExpect(status().isOk());
    mvc.perform(get(SETTINGS).with(roles(0, "global-support-admin"))).andExpect(status().isOk());
    mvc.perform(get(LOG).with(roles(0, "global-support-admin"))).andExpect(status().isOk());
    mvc.perform(get(SETTINGS).with(roles(7, "consultant"))).andExpect(status().isForbidden());
    mvc.perform(get(LOG).with(roles(7, "user"))).andExpect(status().isForbidden());

    mvc.perform(
            putJson(change(MAIL_WINDOW, "P7D", null))
                .with(roles(7, "agency-admin", "tenant-admin")))
        .andExpect(status().isForbidden());
    mvc.perform(putJson(change(MAIL_WINDOW, "P7D", null)).with(roles(7, "restricted-agency-admin")))
        .andExpect(status().isForbidden());
    mvc.perform(putJson(change(MAIL_WINDOW, "P7D", null)).with(roles(0, "global-support-admin")))
        .andExpect(status().isForbidden());
    org.assertj.core.api.Assertions.assertThat(changeRepository.count()).isZero();
  }

  @Test
  void aSaveChangesTheValue_setsValidSince_andWritesOneLogRow() throws Exception {
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);

    mvc.perform(get(SETTINGS).with(platformAdmin()))
        .andExpect(status().isOk())
        .andExpect(
            header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
        .andExpect(jsonPath("$.settings[0].key").value(MAIL_WINDOW))
        .andExpect(jsonPath("$.settings[0].value").value("P14D"))
        .andExpect(jsonPath("$.settings[0].validSince").doesNotExist())
        .andExpect(jsonPath("$.settings[0].appliesTo").value("NEW_ADVICE_SEEKERS"))
        .andExpect(jsonPath("$.settings[0].inEffect").value(true));

    mvc.perform(putJson(change(MAIL_WINDOW, "PT1M", "KDG_DEFAULTS")).with(platformAdmin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.settings[0].value").value("PT1M"))
        .andExpect(jsonPath("$.settings[0].validSince").exists());

    // The advice seeker's dialog names the same window the deletion then uses (D1).
    mvc.perform(get(WINDOWS).with(roles(7, "user")))
        .andExpect(status().isOk())
        .andExpect(
            header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
        .andExpect(jsonPath("$.sessionReadWindow").value("PT1M"))
        .andExpect(jsonPath("$.groupChatReadWindow").value("P14D"))
        .andExpect(jsonPath("$.accountReadWindow").value("P2D"));

    org.assertj.core.api.Assertions.assertThat(service.readWindowForAdviceSeekerDeletion(null))
        .isEqualTo(Duration.ofMinutes(1));

    mvc.perform(get(LOG).param("settingKey", MAIL_WINDOW).with(roles(7, "restricted-agency-admin")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(1))
        .andExpect(jsonPath("$.page").value(1))
        .andExpect(jsonPath("$.data[0].settingKey").value(MAIL_WINDOW))
        .andExpect(jsonPath("$.data[0].oldValue").value("P14D"))
        .andExpect(jsonPath("$.data[0].newValue").value("PT1M"))
        .andExpect(jsonPath("$.data[0].changedBy.role").value("PLATFORM_ADMIN"))
        .andExpect(jsonPath("$.data[0].appliesTo").value("NEW_ADVICE_SEEKERS"))
        .andExpect(jsonPath("$.data[0].preset").value("KDG_DEFAULTS"))
        .andExpect(jsonPath("$.data[0].changedById").doesNotExist());

    // Decided 2026-12-12: the global settings have no Träger, so a Träger admin and an agency
    // admin of any tenant see the whole history, read-only, as the platform admin does.
    mvc.perform(get(LOG).with(roles(9, "agency-admin", "tenant-admin")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(1))
        .andExpect(jsonPath("$.data[0].newValue").value("PT1M"));
    mvc.perform(get(LOG).with(roles(9, "restricted-agency-admin")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(1));

    mvc.perform(
            get(LOG).param("settingKey", "deletion.chatType.MAIL.retention").with(platformAdmin()))
        .andExpect(jsonPath("$.total").value(0));
    mvc.perform(get(LOG).param("from", "2999-01-01T00:00:00Z").with(platformAdmin()))
        .andExpect(jsonPath("$.total").value(0));
  }

  /** UserService#1115 and the decision of 22 Dec 2026: seconds, immediately and off. */
  @Test
  void thePlatformAdminSetsTheHandoverRetentionToSecondsImmediatelyOrOff() throws Exception {
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    var handover = "$.settings[?(@.key=='deletion.caseHandover.retention')]";
    mvc.perform(get(SETTINGS).with(platformAdmin()))
        .andExpect(jsonPath(handover + ".value").value("P365D"))
        .andExpect(jsonPath(handover + ".min").value("PT0S"))
        .andExpect(jsonPath(handover + ".offAllowed").value(true))
        .andExpect(jsonPath("$.settings[0].offAllowed").value(false));

    for (var value : List.of("PT30S", "PT0S", "OFF")) {
      mvc.perform(
              putJson(change("deletion.caseHandover.retention", value, null)).with(platformAdmin()))
          .andExpect(status().isOk())
          .andExpect(jsonPath(handover + ".value").value(value));
    }
    mvc.perform(putJson(change(MAIL_WINDOW, "OFF", null)).with(platformAdmin()))
        .andExpect(status().isBadRequest());
    mvc.perform(get(LOG).with(platformAdmin())).andExpect(jsonPath("$.total").value(3));
  }

  /** ORISO-Frontend#2974: what happens to the circles of a deleted counsellor. */
  @Test
  void thePlatformAdminChoosesTheRuleForTheCirclesOfADeletedCounsellor() throws Exception {
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    var key = "deletion.staffAccount.circles";
    var circles = "$.settings[?(@.key=='" + key + "')]";
    mvc.perform(get(SETTINGS).with(platformAdmin()))
        .andExpect(jsonPath(circles + ".value").value("TAKEOVER_PROPOSED"))
        .andExpect(jsonPath(circles + ".allowedValues[0]").value("TAKEOVER_REQUIRED"))
        .andExpect(jsonPath("$.settings[0].allowedValues").doesNotExist());

    mvc.perform(putJson(change(key, "TAKEOVER_REQUIRED", null)).with(platformAdmin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath(circles + ".value").value("TAKEOVER_REQUIRED"));
    mvc.perform(putJson(change(key, "OFF", null)).with(platformAdmin()))
        .andExpect(status().isBadRequest());
  }

  /** ORISO-Frontend#2974: the delete-account dialog names the window the deletion then uses. */
  @Test
  void thePlatformAdminSetsTheWindowAfterAnAccountDeletion() throws Exception {
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    var key = "deletion.adviceSeekerAccount.readWindow";
    var account = "$.settings[?(@.key=='" + key + "')]";
    mvc.perform(get(SETTINGS).with(platformAdmin()))
        .andExpect(jsonPath(account + ".value").value("P2D"))
        .andExpect(jsonPath(account + ".max").value("P30D"))
        .andExpect(jsonPath(account + ".appliesTo").value("NEW_ADVICE_SEEKERS"))
        .andExpect(jsonPath(account + ".inEffect").value(true))
        .andExpect(jsonPath(account + ".offAllowed").value(false));

    mvc.perform(putJson(change(key, "PT72H", null)).with(platformAdmin()))
        .andExpect(status().isOk());

    mvc.perform(get(WINDOWS).with(roles(7, "user")))
        .andExpect(jsonPath("$.accountReadWindow").value("P3D"))
        .andExpect(jsonPath("$.sessionReadWindow").value("P14D"));
    org.assertj.core.api.Assertions.assertThat(service.readWindowForAdviceSeekerAccountDeletion())
        .isEqualTo(Duration.ofDays(3));
    for (var refused : List.of("OFF", "P31D")) {
      mvc.perform(putJson(change(key, refused, null)).with(platformAdmin()))
          .andExpect(status().isBadRequest());
    }
  }

  @Test
  void aSaveBasedOnAnOlderValueIsRejectedWithConflict_andChangesNothing() throws Exception {
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);
    mvc.perform(putJson(change(MAIL_WINDOW, "P10D", null)).with(platformAdmin()))
        .andExpect(status().isOk());

    // A second admin still holds the old 14 days and saves 7 days.
    mvc.perform(
            putJson(
                    """
                    {"changes":[{"key":"%s","value":"P7D","expectedValue":"P14D"}],"preset":null}
                    """
                        .formatted(MAIL_WINDOW))
                .with(platformAdmin()))
        .andExpect(status().isConflict());

    mvc.perform(get(SETTINGS).with(platformAdmin()))
        .andExpect(jsonPath("$.settings[0].value").value("P10D"));
    org.assertj.core.api.Assertions.assertThat(changeRepository.count()).isEqualTo(1);

    mvc.perform(
            putJson(
                    """
                    {"changes":[{"key":"%s","value":"P7D","expectedValue":"P10D"}],"preset":null}
                    """
                        .formatted(MAIL_WINDOW))
                .with(platformAdmin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.settings[0].value").value("P7D"));
  }

  @Test
  void advisingPeopleReadTheEffectiveWindows_nobodyElse() throws Exception {
    mvc.perform(get(WINDOWS)).andExpect(status().isUnauthorized());
    mvc.perform(get(WINDOWS).with(roles(7, "user")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessionReadWindow").value("P14D"));
    mvc.perform(get(WINDOWS).with(roles(7, "consultant"))).andExpect(status().isOk());
    mvc.perform(get(WINDOWS).with(roles(7, "anonymous"))).andExpect(status().isForbidden());
  }

  @Test
  void invalidValuesAreRejected_andLeaveNoLogRow() throws Exception {
    when(authenticatedUser.isPlatformAdmin()).thenReturn(true);

    mvc.perform(putJson(change(MAIL_WINDOW, "P31D", null)).with(platformAdmin()))
        .andExpect(status().isBadRequest());
    mvc.perform(putJson(change("deletion.unknown", "P1D", null)).with(platformAdmin()))
        .andExpect(status().isBadRequest());
    mvc.perform(putJson(change(MAIL_WINDOW, "P1D", "SOMETHING")).with(platformAdmin()))
        .andExpect(status().isBadRequest());
    mvc.perform(putJson("{}").with(platformAdmin())).andExpect(status().isBadRequest());
    mvc.perform(get(LOG).param("perPage", "500").with(platformAdmin()))
        .andExpect(status().isBadRequest());
    mvc.perform(get(LOG).param("page", "2147483647").with(platformAdmin()))
        .andExpect(status().isBadRequest());
    org.assertj.core.api.Assertions.assertThat(changeRepository.count()).isZero();
  }
}
