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
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

/**
 * Runs the real inactivity-log SQL in an in-memory database: Träger scope on the account's Träger,
 * filters, names, and no e-mail address for Träger admins (ORISO-Admin#1368).
 */
class InactiveAccountAuditLogsServiceTest {

  private EmbeddedDatabase database;
  private JdbcTemplate jdbc;
  private AuthenticatedUser caller;
  private final UsernameTranscoder transcoder = new UsernameTranscoder();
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
    caller = mock(AuthenticatedUser.class);
    tenantService = mock(TenantService.class);
    when(tenantService.getRestrictedTenantData(anySet()))
        .thenReturn(List.of(tenant(4L, "Caritas Springfield"), tenant(5L, "Diakonie Shelbyville")));
    service =
        new InactiveAccountAuditLogsService(
            new NamedParameterJdbcTemplate(database), caller, tenantService, transcoder);

    jdbc.execute(
        "CREATE TABLE consultant (consultant_id VARCHAR(36) PRIMARY KEY, username VARCHAR(255),"
            + " first_name VARCHAR(255), last_name VARCHAR(255), display_name VARCHAR(255))");
    jdbc.execute(
        "CREATE TABLE admin (admin_id VARCHAR(36) PRIMARY KEY, tenant_id BIGINT NULL, type"
            + " VARCHAR(16), username"
            + " VARCHAR(255), first_name VARCHAR(255), last_name VARCHAR(255), email VARCHAR(255))");
    jdbc.execute(
        "CREATE TABLE inactive_account_notification_audit_log (id BIGINT PRIMARY KEY,"
            + " account_role VARCHAR(32), account_id VARCHAR(64), account_tenant_id BIGINT NULL,"
            + " last_activity_at DATETIME NULL, threshold_days INT, recipient_admin_id"
            + " VARCHAR(64), recipient_email VARCHAR(255), email_dispatched TINYINT, create_date"
            + " DATETIME, tenant_id BIGINT NULL)");

    jdbc.update("INSERT INTO consultant VALUES ('c-4', 'c.login', 'Carl', 'Carlson', 'Carl C.')");
    admin("a-4", 4L, "lenny@x.invalid", "Lenny", "Leonard");
    admin("r-4", 4L, "marge@x.invalid", "Marge", "Simpson");
    admin("r-5", 5L, "selma@x.invalid", "Selma", "Bouvier");
    // A platform (SUPER) admin: notified about every inactive account of every Träger.
    admin("s-0", 0L, "root@x.invalid", "Pat", "Platform");

    log(1, "CONSULTANT", "c-4", 4L, 4L, "r-4", at(12, 1, 10));
    log(2, "ADMIN", "a-4", 4L, 4L, "r-4", at(12, 2, 10));
    log(3, "ASKER", "u-4", 4L, 4L, "r-4", at(12, 3, 10));
    log(4, "CONSULTANT", "c-5", 5L, 5L, "r-5", at(12, 2, 11));
    // The account's Träger decides, not the row's tenant column.
    log(5, "CONSULTANT", "c-x", 4L, 5L, "r-4", at(12, 2, 12));
    log(6, "ADMIN", "a-0", null, null, "s-0", at(12, 2, 13));
    // The copy of row 1 sent to the platform admin: a Träger admin never sees it.
    log(7, "CONSULTANT", "c-4", 4L, 4L, "s-0", at(12, 1, 10));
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
    when(caller.getTenantId()).thenReturn(4L);
    when(caller.getRoles()).thenReturn(Set.of("restricted-agency-admin", "user-admin"));
    when(caller.hasRestrictedAgencyPriviliges()).thenReturn(true);

    assertThatThrownBy(() -> list(AdminLogFilter.none())).isInstanceOf(ForbiddenException.class);
  }

  @Test
  void platform_Should_ReadEverything_AndStillSeeTheRecipientEmail() {
    platformAdmin();

    InactiveAccountAuditLogsResult result = list(AdminLogFilter.none());

    assertThat(result.getTotal()).isEqualTo(7);
    assertThat(result.getData()).allSatisfy(e -> assertThat(e.getRecipientEmail()).isNotNull());
  }

  @Test
  void platform_Should_NarrowToTheRequestedAccountTenant() {
    platformAdmin();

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
  void names_Should_StayEmpty_When_TenantServiceFails() {
    tenantAdminOf(4L);
    when(tenantService.getRestrictedTenantData(anySet())).thenThrow(new IllegalStateException());

    InactiveAccountAuditLogsResult result = list(AdminLogFilter.none());

    assertThat(result.getTotal()).isEqualTo(3);
    assertThat(result.getData()).allSatisfy(e -> assertThat(e.getAccountTenantName()).isNull());
  }

  @Test
  void tenantAdmin_Should_NeverSeeRowsSentToAdminsOutsideOwnTenant() {
    tenantAdminOf(4L);
    // An own-Träger account whose notice went to a TENANT admin of another Träger.
    log(12, "CONSULTANT", "c-4", 4L, 4L, "r-5", at(12, 1, 11));

    InactiveAccountAuditLogsResult result = list(AdminLogFilter.none());

    assertThat(result.getData())
        .extracting(InactiveAccountAuditLogEntry::getId)
        .containsExactlyInAnyOrder(1L, 2L, 3L);

    assertThat(result.getData())
        .allSatisfy(e -> assertThat(e.getRecipientAdminId()).isEqualTo("r-4"));
    assertThat(result.getData())
        .extracting(InactiveAccountAuditLogEntry::getRecipientAdminName)
        .doesNotContain("Pat Platform");
  }

  @Test
  void tenantAdmin_Should_NotSeeRowsSentToAPlatformAdminFiledUnderOwnTenant() {
    tenantAdminOf(4L);
    // A SUPER admin whose tenant column happens to be the caller's Träger is still a platform
    // recipient (InactiveAccountNotificationRecipientResolver picks TENANT admins per Träger).
    jdbc.update(
        "INSERT INTO admin VALUES ('s-4', 4, 'SUPER', 'su', 'Sue', 'Super', 'sue@x.invalid')");
    log(11, "CONSULTANT", "c-4", 4L, 4L, "s-4", at(12, 1, 10));

    InactiveAccountAuditLogsResult result = list(AdminLogFilter.none());

    assertThat(result.getTotal()).isEqualTo(3);
    assertThat(result.getData())
        .extracting(InactiveAccountAuditLogEntry::getId)
        .doesNotContain(11L);
  }

  @Test
  void paging_Should_Refuse_When_TheOffsetWouldOverflow() {
    tenantAdminOf(4L);

    assertThatThrownBy(
            () -> service.listAuditLogs(Integer.MAX_VALUE, 200, null, null, AdminLogFilter.none()))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException.class);
  }

  @Test
  void tenantAdmin_Should_BeScopedByOwnTenant_EvenWhenNotAPlatformAdminOnTenantZero() {
    // Never "platform" from anything but the platform roles on tenant 0 (or a technical user).
    when(caller.getTenantId()).thenReturn(0L);
    when(caller.getRoles()).thenReturn(Set.of("tenant-admin"));
    when(caller.hasTenantLevelAdminRole()).thenReturn(true);

    assertThatThrownBy(() -> list(AdminLogFilter.none())).isInstanceOf(ForbiddenException.class);
  }

  @Test
  void technicalUser_Should_ReadLikeThePlatform() {
    when(caller.getRoles()).thenReturn(Set.of("technical"));

    assertThat(list(AdminLogFilter.none()).getTotal()).isEqualTo(7);
  }

  @Test
  void names_Should_NeverShowALoginOrAnInviteFallback() {
    tenantAdminOf(4L);
    // Nameless invite: first name = e-mail local part, last name = "Admin".
    admin("a-n", 4L, "nora.n@x.invalid", "nora.n", "Admin");
    // A counsellor whose shown name is their (encoded) login.
    jdbc.update(
        "INSERT INTO consultant VALUES ('c-l', ?, 'carl', 'login', ?)",
        transcoder.encodeUsername("carl.login"),
        transcoder.encodeUsername("carl.login"));
    jdbc.update(
        "INSERT INTO consultant VALUES ('c-e', 'ced', 'Ced', 'E', ?)",
        transcoder.encodeUsername("Ced Encoded"));
    log(8, "ADMIN", "a-n", 4L, 4L, "r-4", at(12, 4, 10));
    log(9, "CONSULTANT", "c-l", 4L, 4L, "r-4", at(12, 4, 11));
    log(10, "CONSULTANT", "c-e", 4L, 4L, "r-4", at(12, 4, 12));

    List<InactiveAccountAuditLogEntry> rows =
        list(AdminLogFilter.of("2026-12-04", "2026-12-04", null, null, null, Set.of())).getData();

    assertThat(rows).extracting(InactiveAccountAuditLogEntry::getId).containsExactly(10L, 9L, 8L);
    // An encoded display name is decoded like everywhere else.
    assertThat(rows.get(0).getAccountName()).isEqualTo("Ced Encoded");
    assertThat(rows.get(1).getAccountName()).isNull();
    assertThat(rows.get(2).getAccountName()).isNull();
  }

  @Test
  void paging_Should_ClampAndApplyAfterFilters() {
    platformAdmin();

    var result = service.listAuditLogs(-1, 9999, null, null, AdminLogFilter.none());

    assertThat(result.getPage()).isEqualTo(1);
    assertThat(result.getPerPage()).isEqualTo(200);
    assertThat(service.listAuditLogs(2, 4, null, null, AdminLogFilter.none()).getData())
        .extracting(InactiveAccountAuditLogEntry::getId)
        .containsExactly(2L, 7L, 1L);
  }

  private InactiveAccountAuditLogsResult list(AdminLogFilter filter) {
    return service.listAuditLogs(1, 20, null, null, filter);
  }

  private void tenantAdminOf(Long tenantId) {
    when(caller.getTenantId()).thenReturn(tenantId);
    when(caller.getRoles()).thenReturn(Set.of("user-admin", "agency-admin", "tenant-admin"));
    when(caller.hasTenantLevelAdminRole()).thenReturn(true);
  }

  private void platformAdmin() {
    when(caller.getTenantId()).thenReturn(0L);
    when(caller.getRoles()).thenReturn(Set.of("user-admin", "agency-admin", "tenant-admin"));
    when(caller.hasTenantLevelAdminRole()).thenReturn(true);
    when(caller.isPlatformAdmin()).thenReturn(true);
  }

  private void admin(String id, Long tenantId, String email, String first, String last) {
    jdbc.update(
        "INSERT INTO admin VALUES (?, ?, ?, ?, ?, ?, ?)",
        id,
        tenantId,
        tenantId != null && tenantId == 0L ? "SUPER" : "TENANT",
        transcoder.encodeUsername(email),
        first,
        last,
        email);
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
      String recipient,
      LocalDateTime at) {
    jdbc.update(
        "INSERT INTO inactive_account_notification_audit_log VALUES (?, ?, ?, ?, NULL, 30, ?,"
            + " 'm@x.invalid', 1, ?, ?)",
        id,
        role,
        accountId,
        accountTenantId,
        recipient,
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
