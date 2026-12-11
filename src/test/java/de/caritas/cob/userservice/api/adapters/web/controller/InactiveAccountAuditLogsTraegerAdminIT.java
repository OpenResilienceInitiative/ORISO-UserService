package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.model.InactiveAccountNotificationAuditLog;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.InactiveAccountNotificationAuditLogRepository;
import de.caritas.cob.userservice.api.workflow.inactiveaccountnotification.model.InactiveAccountRole;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * The real path for a Träger admin, nothing mocked: token → SecurityConfig → service → SQL, on a
 * deployment with multitenancy switched off (ORISO-Admin#1368).
 */
@TestPropertySource(
    properties = {
      "spring.profiles.active=testing",
      "spring.datasource.url=jdbc:h2:mem:inactive-audit-traeger;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=MariaDB;NON_KEYWORDS=USER,VALUE,DAY",
      "spring.datasource.username=sa",
      "spring.datasource.password=sa",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.sql.init.mode=always",
      "spring.sql.init.data-locations=classpath:database/AccountInactivityDatabase.sql",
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
class InactiveAccountAuditLogsTraegerAdminIT {

  private static final String ENDPOINT = "/service/users/inactive-accounts/audit-logs";

  @Autowired private MockMvc mvc;
  @Autowired private AdminRepository admins;
  @Autowired private InactiveAccountNotificationAuditLogRepository logs;
  @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;

  @Value("${multitenancy.enabled}")
  private boolean multitenancyEnabled;

  private final UsernameTranscoder transcoder = new UsernameTranscoder();

  @BeforeEach
  void seed() {
    org.assertj.core.api.Assertions.assertThat(multitenancyEnabled).isFalse();
    // The callers are active accounts, or AccountInactivityAccessFilter turns them away first.
    for (String caller : List.of("caller-4", "caller-0")) {
      jdbc.update(
          "INSERT INTO account_inactivity (identity_id, tenant_id, assigned_months, revision,"
              + " last_activity, due_at, status) VALUES (?, NULL, 12, 1, ?, ?, 'ACTIVE')",
          caller,
          LocalDateTime.now(),
          LocalDateTime.now().plusYears(1));
    }
    admin("it-r-4", 4L, "marge@x.invalid", "Marge", "Simpson", Admin.AdminType.TENANT);
    admin("it-s-0", 0L, "root@x.invalid", "Pat", "Platform", Admin.AdminType.SUPER);
    admin("it-a-n", 4L, "nora.n@x.invalid", "nora.n", "Admin", Admin.AdminType.TENANT);
    log("fp-1", InactiveAccountRole.ADMIN, "it-a-n", 4L, "it-r-4", 1);
    log("fp-2", InactiveAccountRole.ADMIN, "it-a-n", 4L, "it-s-0", 1);
    log("fp-3", InactiveAccountRole.CONSULTANT, "c-5", 5L, "it-r-4", 2);
  }

  @AfterEach
  void clean() {
    logs.deleteAll();
    jdbc.update("DELETE FROM account_inactivity WHERE identity_id IN ('caller-4', 'caller-0')");
    admins.deleteAllById(List.of("it-r-4", "it-s-0", "it-a-n"));
  }

  @Test
  void traegerAdmin_Should_SeeOnlyOwnTenantRowsSentToOwnAdmins_WithoutLoginsOrEmails()
      throws Exception {
    mvc.perform(get(ENDPOINT).with(traegerAdminOf(4)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(1))
        .andExpect(jsonPath("$.data[0].accountId").value("it-a-n"))
        .andExpect(jsonPath("$.data[0].recipientAdminId").value("it-r-4"))
        .andExpect(jsonPath("$.data[0].recipientAdminName").value("Marge Simpson"))
        // Nameless invite: "nora.n Admin" is a login, not a name.
        .andExpect(jsonPath("$.data[0].accountName").value(nullValue()))
        .andExpect(content().string(not(org.hamcrest.Matchers.containsString("recipientEmail"))))
        .andExpect(content().string(not(org.hamcrest.Matchers.containsString("@x.invalid"))))
        .andExpect(content().string(not(org.hamcrest.Matchers.containsString("Platform"))));
  }

  @Test
  void traegerAdmin_Should_ReadNothing_When_AskingForAnotherTenant() throws Exception {
    mvc.perform(get(ENDPOINT).param("tenantId", "5").with(traegerAdminOf(4)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(0));
  }

  @Test
  void hugePage_Should_AnswerBadRequest_NotServerError() throws Exception {
    mvc.perform(
            get(ENDPOINT)
                .param("page", "2147483647")
                .param("perPage", "200")
                .with(traegerAdminOf(4)))
        .andExpect(status().isBadRequest());
  }

  @Test
  void traegerAdmin_Should_NotSeeRowsSentToAPlatformAdminFiledUnderOwnTenant() throws Exception {
    admin("it-s-4", 4L, "sue@x.invalid", "Sue", "Super", Admin.AdminType.SUPER);
    log("fp-4", InactiveAccountRole.ADMIN, "it-a-n", 4L, "it-s-4", 3);
    try {
      mvc.perform(get(ENDPOINT).with(traegerAdminOf(4)))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.total").value(1))
          .andExpect(content().string(not(org.hamcrest.Matchers.containsString("it-s-4"))));
    } finally {
      admins.deleteById("it-s-4");
    }
  }

  @Test
  void platformAdmin_Should_SeeEveryRow() throws Exception {
    mvc.perform(get(ENDPOINT).with(traegerAdminOf(0)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(3))
        .andExpect(
            jsonPath("$.data[*].recipientAdminId")
                .value(containsInAnyOrder("it-r-4", "it-s-0", "it-r-4")));
  }

  private static RequestPostProcessor traegerAdminOf(int tenantId) {
    return jwt()
        .jwt(
            token ->
                token
                    .subject("caller-" + tenantId)
                    .claim(
                        "realm_access",
                        Map.of("roles", List.of("user-admin", "agency-admin", "tenant-admin")))
                    .claim("tenantId", tenantId));
  }

  private void admin(
      String id, Long tenantId, String email, String first, String last, Admin.AdminType type) {
    admins.save(
        Admin.builder()
            .id(id)
            .tenantId(tenantId)
            .username(transcoder.encodeUsername(email))
            .firstName(first)
            .lastName(last)
            .email(email)
            .type(type)
            .createDate(LocalDateTime.now())
            .updateDate(LocalDateTime.now())
            .build());
  }

  private void log(
      String fingerprint,
      InactiveAccountRole role,
      String accountId,
      Long accountTenantId,
      String recipient,
      int day) {
    logs.save(
        InactiveAccountNotificationAuditLog.builder()
            .notificationFingerprint(fingerprint)
            .accountRole(role)
            .accountId(accountId)
            .accountTenantId(accountTenantId)
            .tenantId(accountTenantId)
            .thresholdDays(30)
            .recipientAdminId(recipient)
            .recipientEmail(recipient + "@x.invalid")
            .emailDispatched(true)
            .createDate(LocalDateTime.of(2026, 12, day, 10, 0))
            .build());
  }
}
