package de.caritas.cob.userservice.api.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogFilter;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogPaging;
import de.caritas.cob.userservice.api.service.adminlogs.LogPersonNames;
import de.caritas.cob.userservice.api.workflow.inactiveaccountnotification.model.InactiveAccountRole;
import io.swagger.v3.oas.annotations.media.Schema;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.Data;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Read model service for Security-06 inactivity audit logs.
 *
 * <p>The platform reads every Träger; a Träger admin reads the accounts of their own Träger
 * (ORISO-Admin#1368). What decides is the inactive account's Träger ({@code account_tenant_id}),
 * not who was notified, and only the notifications sent to admins of that Träger.
 * Beratungsstellen-Admins read nothing. Who is "platform" is decided from the token like the
 * SecurityConfig gate, never from {@code AdminScope} alone.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InactiveAccountAuditLogsService {

  private static final String TECHNICAL_DEFAULT =
      de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue.TECHNICAL_DEFAULT;

  /** The account roles a log may be filtered by. */
  public static final Set<String> TYPES =
      Arrays.stream(InactiveAccountRole.values())
          .map(Enum::name)
          .collect(Collectors.toUnmodifiableSet());

  private final @NonNull NamedParameterJdbcTemplate namedParameterJdbcTemplate;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull TenantService tenantService;
  private final @NonNull UsernameTranscoder usernameTranscoder;

  /**
   * @throws ForbiddenException for a Beratungsstellen-Admin, and for a caller without a Träger
   */
  public InactiveAccountAuditLogsResult listAuditLogs(
      int page, int perPage, String accountRole, String accountId, AdminLogFilter filter) {
    final AdminLogPaging paging = AdminLogPaging.of(page, perPage);
    final int safePerPage = paging.perPage();
    final int safePage = paging.page();
    final long offset = paging.offset();

    // Decided like the SecurityConfig gate, from the token alone: AdminScope reads every
    // non-agency admin as "platform" when multitenancy is switched off.
    final Long ownTenantId = callerTenant();
    final boolean platform = ownTenantId == null;
    // A requested Träger only narrows: a Träger admin asking for another Träger reads nothing.
    final Long tenantId = platform ? filter.tenantId() : ownTenantId;
    if (!platform && filter.tenantId() != null && !filter.tenantId().equals(tenantId)) {
      return InactiveAccountAuditLogsResult.builder()
          .data(List.of())
          .total(0L)
          .page(safePage)
          .perPage(safePerPage)
          .build();
    }

    MapSqlParameterSource params =
        new MapSqlParameterSource().addValue("limit", safePerPage).addValue("offset", offset);
    StringBuilder where = new StringBuilder(" WHERE 1 = 1");
    if (tenantId != null) {
      // Exact match: an account without a Träger is a platform account, never a Träger's.
      params.addValue("tenantId", tenantId);
      where.append(" AND l.account_tenant_id = :tenantId");
    }
    if (!platform) {
      // Every platform (SUPER) admin is notified about every account, so each flagged account has
      // one row per platform admin too. A Träger admin reads only the rows sent to the Träger
      // admins
      // of their own Träger (as InactiveAccountNotificationRecipientResolver picks them): never a
      // platform admin's name or id, and no duplicate per platform admin.
      where.append(
          " AND EXISTS (SELECT 1 FROM admin own WHERE own.admin_id = l.recipient_admin_id"
              + " AND own.tenant_id = :tenantId AND own.type = 'TENANT')");
    }
    String normalizedRole = normalize(accountRole);
    if (normalizedRole != null) {
      params.addValue("role", normalizedRole);
      where.append(" AND UPPER(l.account_role) = :role");
    }
    String normalizedAccountId = normalize(accountId);
    if (normalizedAccountId != null) {
      params.addValue("accountId", normalizedAccountId);
      where.append(" AND UPPER(l.account_id) LIKE CONCAT('%', :accountId, '%')");
    }
    if (filter.from() != null) {
      params.addValue("from", filter.from());
      where.append(" AND l.create_date >= :from");
    }
    if (filter.toExclusive() != null) {
      params.addValue("to", filter.toExclusive());
      where.append(" AND l.create_date < :to");
    }
    if (!filter.types().isEmpty()) {
      params.addValue("types", filter.types());
      where.append(" AND UPPER(l.account_role) IN (:types)");
    }

    Long total =
        namedParameterJdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM inactive_account_notification_audit_log l" + where,
            params,
            Long.class);

    List<InactiveAccountAuditLogEntry> data =
        namedParameterJdbcTemplate.query(
            "SELECT "
                + "l.id AS id, "
                + "l.account_role AS accountRole, "
                + "l.account_id AS accountId, "
                + "l.account_tenant_id AS accountTenantId, "
                + "l.last_activity_at AS lastActivityAt, "
                + "l.threshold_days AS thresholdDays, "
                + "l.recipient_admin_id AS recipientAdminId, "
                + "l.recipient_email AS recipientEmail, "
                + "l.email_dispatched AS emailDispatched, "
                + "l.create_date AS createDate, "
                // Raw name parts: the shown name is decided in Java (never a login).
                + "c.display_name AS consultantDisplayName, c.first_name AS consultantFirstName, "
                + "c.last_name AS consultantLastName, c.username AS consultantUsername, "
                + "a.first_name AS adminFirstName, a.last_name AS adminLastName, "
                + "a.username AS adminUsername, a.email AS adminEmail, "
                + "r.first_name AS recipientFirstName, r.last_name AS recipientLastName, "
                + "r.username AS recipientUsername, r.email AS recipientAdminEmail "
                + "FROM inactive_account_notification_audit_log l"
                + " LEFT JOIN consultant c ON UPPER(l.account_role) = 'CONSULTANT'"
                + " AND c.consultant_id = l.account_id"
                + " LEFT JOIN admin a ON UPPER(l.account_role) = 'ADMIN' AND a.admin_id = l.account_id"
                + " LEFT JOIN admin r ON r.admin_id = l.recipient_admin_id"
                + where
                + " ORDER BY l.create_date DESC, l.id DESC"
                + " LIMIT :limit OFFSET :offset",
            params,
            new InactiveAccountAuditLogEntryRowMapper(new LogPersonNames(usernameTranscoder)));

    if (!platform) {
      // ORISO-Admin#1368: a Träger admin never reads an e-mail address.
      data.forEach(entry -> entry.setRecipientEmail(null));
    }
    addTenantNames(data);

    return InactiveAccountAuditLogsResult.builder()
        .data(data)
        .total(total != null ? total : 0L)
        .page(safePage)
        .perPage(safePerPage)
        .build();
  }

  /**
   * @return {@code null} for the platform (platform-admin roles on tenant 0, or a technical user),
   *     else the caller's own Träger
   * @throws ForbiddenException for anyone else, e.g. Beratungsstellen-Admins
   */
  private Long callerTenant() {
    Set<String> roles =
        authenticatedUser.getRoles() == null ? Set.of() : authenticatedUser.getRoles();
    if (authenticatedUser.isPlatformAdmin()
        || roles.contains(UserRole.TECHNICAL.getValue())
        || (authenticatedUser.getGrantedAuthorities() != null
            && authenticatedUser.getGrantedAuthorities().contains(TECHNICAL_DEFAULT))) {
      return null;
    }
    Long tenantId = authenticatedUser.getTenantId();
    if (authenticatedUser.hasRestrictedAgencyPriviliges()
        || !authenticatedUser.hasTenantLevelAdminRole()
        || tenantId == null
        || tenantId <= 0) {
      throw new ForbiddenException("The inactivity log is open to platform and Träger admins only");
    }
    return tenantId;
  }

  /** One TenantService call per page; names are cosmetic, so a failure leaves them empty. */
  private void addTenantNames(List<InactiveAccountAuditLogEntry> data) {
    Set<Long> tenantIds =
        data.stream()
            .map(InactiveAccountAuditLogEntry::getAccountTenantId)
            .filter(Objects::nonNull)
            .collect(Collectors.toUnmodifiableSet());
    if (tenantIds.isEmpty()) {
      return;
    }
    Map<Long, String> names = new HashMap<>();
    try {
      var tenants = tenantService.getRestrictedTenantData(tenantIds);
      if (tenants != null) {
        tenants.stream()
            .filter(tenant -> tenant != null && tenant.getName() != null)
            .filter(tenant -> tenantIds.contains(tenant.getId()))
            .forEach(tenant -> names.put(tenant.getId(), tenant.getName()));
      }
    } catch (RuntimeException unavailable) {
      log.warn(
          "Inactivity log: Träger names unavailable ({}); rows are shown without them",
          unavailable.getClass().getSimpleName());
      return;
    }
    data.forEach(entry -> entry.setAccountTenantName(names.get(entry.getAccountTenantId())));
  }

  private String normalize(String value) {
    if (value == null || value.trim().isEmpty()) {
      return null;
    }
    return value.trim().toUpperCase(Locale.ROOT);
  }

  @RequiredArgsConstructor
  private static class InactiveAccountAuditLogEntryRowMapper
      implements RowMapper<InactiveAccountAuditLogEntry> {
    private final LogPersonNames names;

    @Override
    public InactiveAccountAuditLogEntry mapRow(ResultSet rs, int rowNum) throws SQLException {
      return InactiveAccountAuditLogEntry.builder()
          .id(rs.getLong("id"))
          .accountRole(rs.getString("accountRole"))
          .accountId(rs.getString("accountId"))
          .accountName(accountName(rs))
          .accountTenantId(rs.getObject("accountTenantId", Long.class))
          .lastActivityAt(rs.getObject("lastActivityAt", LocalDateTime.class))
          .thresholdDays(rs.getInt("thresholdDays"))
          .recipientAdminId(rs.getString("recipientAdminId"))
          .recipientAdminName(
              names.adminName(
                  rs.getString("recipientFirstName"),
                  rs.getString("recipientLastName"),
                  rs.getString("recipientUsername"),
                  rs.getString("recipientAdminEmail")))
          .recipientEmail(rs.getString("recipientEmail"))
          .emailDispatched(rs.getBoolean("emailDispatched"))
          .createDate(rs.getObject("createDate", LocalDateTime.class))
          .build();
    }

    /** A shown name only: never a login, and none for advice seekers. */
    private String accountName(ResultSet rs) throws SQLException {
      String role = rs.getString("accountRole");
      if ("CONSULTANT".equalsIgnoreCase(role)) {
        return names.consultantName(
            rs.getString("consultantDisplayName"),
            rs.getString("consultantFirstName"),
            rs.getString("consultantLastName"),
            rs.getString("consultantUsername"));
      }
      if ("ADMIN".equalsIgnoreCase(role)) {
        return names.adminName(
            rs.getString("adminFirstName"),
            rs.getString("adminLastName"),
            rs.getString("adminUsername"),
            rs.getString("adminEmail"));
      }
      return null;
    }
  }

  @Data
  @Builder
  public static class InactiveAccountAuditLogEntry {
    private Long id;
    private String accountRole;
    private String accountId;
    // ORISO-Admin#1368: the inactive account's shown name; null for advice seekers.
    private String accountName;
    private Long accountTenantId;
    private String accountTenantName;
    private LocalDateTime lastActivityAt;
    private Integer thresholdDays;
    private String recipientAdminId;
    private String recipientAdminName;

    @Schema(
        deprecated = true,
        description =
            "Deprecated: platform admins only, absent for Träger admins. Use recipientAdminName.")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String recipientEmail;

    private Boolean emailDispatched;
    private LocalDateTime createDate;
  }

  @Data
  @Builder
  public static class InactiveAccountAuditLogsResult {
    private List<InactiveAccountAuditLogEntry> data;
    private long total;
    private int page;
    private int perPage;
  }
}
