package de.caritas.cob.userservice.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import de.caritas.cob.userservice.api.adapters.web.controller.InactiveAccountAuditLogsController.InactiveAccountAuditLogsResponseDTO;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.service.InactiveAccountAuditLogsService.InactiveAccountAuditLogEntry;
import de.caritas.cob.userservice.api.service.InactiveAccountAuditLogsService.InactiveAccountAuditLogsResult;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogFilter;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.web.server.ResponseStatusException;

/**
 * Runs the real inactivity-log SQL in an in-memory database: Träger scope on the account's Träger,
 * filters, names, and no e-mail address for Träger admins (ORISO-Admin#1368).
 */
class InactiveAccountAuditLogsServiceTest {

  private EmbeddedDatabase database;
  private JdbcTemplate jdbc;
  private AdminScope adminScope;
  private TenantService tenantService;
  private InactiveAccountAuditLogsService service;

  @BeforeEach
  void seed() {
    database =
        new EmbeddedDatabaseBuilder()
            .setType(EmbeddedDatabaseType.H2)
            .setName("inactive-audit-" + System.nanoTime() + ";MODE=MariaDB;DATABASE_TO_LOWER=TRUE")
            .build();
    jdbc = new JdbcTemplate(database);
    adminScope = mock(AdminScope.class);
    tenantService = mock(TenantService.class);
    when(tenantService.getRestrictedTenantData(anySet()))
        .thenReturn(List.of(tenant(4L, "Caritas Springfield"), tenant(5L, "Diakonie Shelbyville")));
    service =
        new InactiveAccountAuditLogsService(
            new NamedParameterJdbcTemplate(database), adminScope, tenantService);

    jdbc.execute(
        "CREATE TABLE consultant (consultant_id VARCHAR(36) PRIMARY KEY, username VARCHAR(255),"
            + " first_name VARCHAR(255), last_name VARCHAR(255), display_name VARCHAR(255))");
    jdbc.execute(
        "CREATE TABLE admin (admin_id VARCHAR(36) PRIMARY KEY, username VARCHAR(255), first_name"
            + " VARCHAR(255), last_name VARCHAR(255), email VARCHAR(255))");
    jdbc.execute(
        "CREATE TABLE inactive_account_notification_audit_log (id BIGINT PRIMARY KEY,"
            + " account_role VARCHAR(32), account_id VARCHAR(64), account_tenant_id BIGINT NULL,"
            + " last_activity_at DATETIME NULL, threshold_days INT, recipient_admin_id"
            + " VARCHAR(64), recipient_email VARCHAR(255), email_dispatched TINYINT, create_date"
            + " DATETIME, tenant_id BIGINT NULL)");

    jdbc.update("INSERT INTO consultant VALUES ('c-4', 'c.login', 'Carl', 'Carlson', 'Carl C.')");
    jdbc.update("INSERT INTO admin VALUES ('a-4', 'a.login', 'Lenny', 'Leonard', 'l@x.invalid')");
    jdbc.update("INSERT INTO admin VALUES ('r-4', 'r.login', 'Marge', 'Simpson', 'm@x.invalid')");

    log(1, "CONSULTANT", "c-4", 4L, 4L, at(12, 1, 10));
    log(2, "ADMIN", "a-4", 4L, 4L, at(12, 2, 10));
    log(3, "ASKER", "u-4", 4L, 4L, at(12, 3, 10));
    log(4, "CONSULTANT", "c-5", 5L, 5L, at(12, 2, 11));
    // The account's Träger decides, not the row's tenant column.
    log(5, "CONSULTANT", "c-x", 4L, 5L, at(12, 2, 12));
    log(6, "ADMIN", "a-0", null, null, at(12, 2, 13));
  }

  @AfterEach
  void close() {
    database.shutdown();
  }

  @Test
  void tenantAdmin_Should_ReadOnlyAccountsOfOwnTenant() {
    tenantAdminOf(4L);

    InactiveAccountAuditLogsResult result = list(AdminLogFilter.none());

    assertThat(result.getTotal()).isEqualTo(3);
    assertThat(result.getData())
        .extracting(InactiveAccountAuditLogEntry::getId)
        .containsExactly(3L, 2L, 1L);
  }

  @Test
  void tenantOneAdmin_Should_NotReadRowsWithoutAccountTenant() {
    tenantAdminOf(1L);

    assertThat(list(AdminLogFilter.none()).getTotal()).isZero();
  }

  @Test
  void tenantAdmin_Should_ReadNothing_When_ForeignTenantRequested() {
    tenantAdminOf(4L);

    InactiveAccountAuditLogsResult result = list(filter(null, null, 5L, null));

    assertThat(result.getTotal()).isZero();
    assertThat(result.getData()).isEmpty();
    verifyNoInteractions(tenantService);
  }

  @Test
  void tenantAdmin_Should_ReadOwnTenant_When_OwnTenantRequested() {
    tenantAdminOf(4L);

    assertThat(list(filter(null, null, 4L, null)).getTotal()).isEqualTo(3);
  }

  @Test
  void tenantAdmin_Should_NeverSeeAnEmailAddress() throws Exception {
    tenantAdminOf(4L);

    InactiveAccountAuditLogsResult result = list(AdminLogFilter.none());

    assertThat(result.getData()).allSatisfy(e -> assertThat(e.getRecipientEmail()).isNull());
    String json =
        new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .writeValueAsString(
                new InactiveAccountAuditLogsResponseDTO(
                    result.getData(), result.getTotal(), result.getPage(), result.getPerPage()));
    assertThat(json).doesNotContain("recipientEmail").doesNotContain("@x.invalid");
  }

  @Test
  void agencyAdmin_Should_BeRefused() {
    when(adminScope.current()).thenReturn(new AdminScope.Agencies(4L, Set.of(7L)));

    assertThatThrownBy(() -> list(AdminLogFilter.none())).isInstanceOf(ForbiddenException.class);
  }

  @Test
  void platform_Should_ReadEverything_AndStillSeeTheRecipientEmail() {
    when(adminScope.current()).thenReturn(new AdminScope.Platform());

    InactiveAccountAuditLogsResult result = list(AdminLogFilter.none());

    assertThat(result.getTotal()).isEqualTo(6);
    assertThat(result.getData()).allSatisfy(e -> assertThat(e.getRecipientEmail()).isNotNull());
  }

  @Test
  void platform_Should_NarrowToTheRequestedAccountTenant() {
    when(adminScope.current()).thenReturn(new AdminScope.Platform());

    InactiveAccountAuditLogsResult result = list(filter(null, null, 5L, null));

    assertThat(result.getData())
        .extracting(InactiveAccountAuditLogEntry::getId)
        .containsExactly(5L, 4L);
  }

  @Test
  void dateFilter_Should_KeepWholeBerlinDays() {
    tenantAdminOf(4L);

    InactiveAccountAuditLogsResult result = list(filter("2026-12-02", "2026-12-02", null, null));

    assertThat(result.getData())
        .extracting(InactiveAccountAuditLogEntry::getId)
        .containsExactly(2L);
  }

  @Test
  void typeFilter_Should_KeepTheRequestedAccountRoles() {
    tenantAdminOf(4L);

    InactiveAccountAuditLogsResult result =
        list(filter(null, null, null, List.of("consultant,admin")));

    assertThat(result.getTotal()).isEqualTo(2);
    assertThat(result.getData())
        .extracting(InactiveAccountAuditLogEntry::getAccountRole)
        .containsExactly("ADMIN", "CONSULTANT");
  }

  @Test
  void legacyRoleAndAccountFilters_Should_StillWork() {
    tenantAdminOf(4L);

    var result = service.listAuditLogs(1, 20, "consultant", "c-", AdminLogFilter.none());

    assertThat(result.getData())
        .extracting(InactiveAccountAuditLogEntry::getId)
        .containsExactly(1L);
  }

  @Test
  void rows_Should_NameTheAccountAndTheRecipient_NeverByLogin() {
    tenantAdminOf(4L);

    List<InactiveAccountAuditLogEntry> rows = list(AdminLogFilter.none()).getData();

    InactiveAccountAuditLogEntry asker = rows.get(0);
    InactiveAccountAuditLogEntry admin = rows.get(1);
    InactiveAccountAuditLogEntry consultant = rows.get(2);
    assertThat(consultant.getAccountName()).isEqualTo("Carl C.");
    assertThat(admin.getAccountName()).isEqualTo("Lenny Leonard");
    // Advice seekers have no shown name; their login is never one.
    assertThat(asker.getAccountName()).isNull();
    assertThat(rows)
        .allSatisfy(e -> assertThat(e.getRecipientAdminName()).isEqualTo("Marge Simpson"));
    assertThat(rows)
        .allSatisfy(e -> assertThat(e.getAccountTenantName()).isEqualTo("Caritas Springfield"));
    verify(tenantService).getRestrictedTenantData(Set.of(4L));
  }

  @Test
  void names_Should_AnswerBadGateway_When_TenantServiceFails() {
    tenantAdminOf(4L);
    when(tenantService.getRestrictedTenantData(anySet())).thenThrow(new IllegalStateException());

    assertThatThrownBy(() -> list(AdminLogFilter.none()))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.BAD_GATEWAY);
  }

  @Test
  void paging_Should_ClampAndApplyAfterFilters() {
    when(adminScope.current()).thenReturn(new AdminScope.Platform());

    var result = service.listAuditLogs(-1, 9999, null, null, AdminLogFilter.none());

    assertThat(result.getPage()).isEqualTo(1);
    assertThat(result.getPerPage()).isEqualTo(200);
    assertThat(service.listAuditLogs(2, 4, null, null, AdminLogFilter.none()).getData())
        .extracting(InactiveAccountAuditLogEntry::getId)
        .containsExactly(2L, 1L);
  }

  private InactiveAccountAuditLogsResult list(AdminLogFilter filter) {
    return service.listAuditLogs(1, 20, null, null, filter);
  }

  private void tenantAdminOf(Long tenantId) {
    when(adminScope.current()).thenReturn(new AdminScope.Tenant(tenantId));
  }

  private static AdminLogFilter filter(String from, String to, Long tenantId, List<String> types) {
    return AdminLogFilter.of(
        from, to, tenantId, null, types, InactiveAccountAuditLogsService.TYPES);
  }

  private void log(
      long id,
      String role,
      String accountId,
      Long tenantId,
      Long accountTenantId,
      LocalDateTime at) {
    jdbc.update(
        "INSERT INTO inactive_account_notification_audit_log VALUES (?, ?, ?, ?, NULL, 30, 'r-4',"
            + " 'm@x.invalid', 1, ?, ?)",
        id,
        role,
        accountId,
        accountTenantId,
        at,
        tenantId);
  }

  private static RestrictedTenantDTO tenant(Long id, String name) {
    RestrictedTenantDTO tenant = new RestrictedTenantDTO();
    tenant.setId(id);
    tenant.setName(name);
    return tenant;
  }

  private static LocalDateTime at(int month, int day, int hour) {
    return LocalDateTime.of(2026, month, day, hour, 0);
  }
}
