package de.caritas.cob.userservice.api.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogFilter;
import de.caritas.cob.userservice.api.workflow.inactiveaccountnotification.model.InactiveAccountRole;
import io.swagger.v3.oas.annotations.media.Schema;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.Data;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Read model service for Security-06 inactivity audit logs.
 *
 * <p>The platform reads every Träger; a Träger admin reads the accounts of their own Träger
 * (ORISO-Admin#1368). What decides is the inactive account's Träger ({@code account_tenant_id}),
 * not who was notified. Beratungsstellen-Admins read nothing.
 */
@Service
@RequiredArgsConstructor
public class InactiveAccountAuditLogsService {

  /** The account roles a log may be filtered by. */
  public static final Set<String> TYPES =
      Arrays.stream(InactiveAccountRole.values())
          .map(Enum::name)
          .collect(Collectors.toUnmodifiableSet());

  private final @NonNull NamedParameterJdbcTemplate namedParameterJdbcTemplate;
  private final @NonNull AdminScope adminScope;
  private final @NonNull TenantService tenantService;

  /**
   * @throws ForbiddenException for a Beratungsstellen-Admin, and for a caller without a Träger
   */
  public InactiveAccountAuditLogsResult listAuditLogs(
      int page, int perPage, String accountRole, String accountId, AdminLogFilter filter) {
    final int safePerPage = Math.min(Math.max(perPage, 1), 200);
    final int safePage = Math.max(page, 1);
    final int offset = (safePage - 1) * safePerPage;

    final AdminScope.Reach reach = adminScope.current();
    if (reach instanceof AdminScope.Agencies) {
      // Defence in depth: SecurityConfig already keeps Beratungsstellen-Admins out.
      throw new ForbiddenException("The inactivity log is not open to agency admins");
    }
    final boolean platform = reach instanceof AdminScope.Platform;
    // A requested Träger only narrows: a Träger admin asking for another Träger reads nothing.
    final Long tenantId = platform ? filter.tenantId() : reach.tenantId();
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
                // A shown name only: never a login, and none for advice seekers.
                + "CASE UPPER(l.account_role)"
                + " WHEN 'CONSULTANT' THEN COALESCE(NULLIF(c.display_name, ''),"
                + " CONCAT(c.first_name, ' ', c.last_name))"
                + " WHEN 'ADMIN' THEN CONCAT(a.first_name, ' ', a.last_name)"
                + " ELSE NULL END AS accountName, "
                + "CONCAT(r.first_name, ' ', r.last_name) AS recipientAdminName "
                + "FROM inactive_account_notification_audit_log l"
                + " LEFT JOIN consultant c ON UPPER(l.account_role) = 'CONSULTANT'"
                + " AND c.consultant_id = l.account_id"
                + " LEFT JOIN admin a ON UPPER(l.account_role) = 'ADMIN' AND a.admin_id = l.account_id"
                + " LEFT JOIN admin r ON r.admin_id = l.recipient_admin_id"
                + where
                + " ORDER BY l.create_date DESC, l.id DESC"
                + " LIMIT :limit OFFSET :offset",
            params,
            new InactiveAccountAuditLogEntryRowMapper());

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

  /** One TenantService call per page; 502 if it fails. */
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
      throw new ResponseStatusException(
          HttpStatus.BAD_GATEWAY, "Log tenant names unavailable", unavailable);
    }
    data.forEach(entry -> entry.setAccountTenantName(names.get(entry.getAccountTenantId())));
  }

  private String normalize(String value) {
    if (value == null || value.trim().isEmpty()) {
      return null;
    }
    return value.trim().toUpperCase();
  }

  private static class InactiveAccountAuditLogEntryRowMapper
      implements RowMapper<InactiveAccountAuditLogEntry> {
    @Override
    public InactiveAccountAuditLogEntry mapRow(ResultSet rs, int rowNum) throws SQLException {
      return InactiveAccountAuditLogEntry.builder()
          .id(rs.getLong("id"))
          .accountRole(rs.getString("accountRole"))
          .accountId(rs.getString("accountId"))
          .accountName(rs.getString("accountName"))
          .accountTenantId(rs.getObject("accountTenantId", Long.class))
          .lastActivityAt(rs.getObject("lastActivityAt", LocalDateTime.class))
          .thresholdDays(rs.getInt("thresholdDays"))
          .recipientAdminId(rs.getString("recipientAdminId"))
          .recipientAdminName(rs.getString("recipientAdminName"))
          .recipientEmail(rs.getString("recipientEmail"))
          .emailDispatched(rs.getBoolean("emailDispatched"))
          .createDate(rs.getObject("createDate", LocalDateTime.class))
          .build();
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
