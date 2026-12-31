package de.caritas.cob.userservice.api.service;

import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogFilter;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogPaging;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogPlaceNames;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogReach;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogScope;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogSql;
import de.caritas.cob.userservice.api.service.adminlogs.LogPersonNames;
import io.swagger.v3.oas.annotations.media.Schema;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.Builder;
import lombok.Data;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class CaseHandoverLogsService {

  private final @NonNull NamedParameterJdbcTemplate namedParameterJdbcTemplate;
  private final @NonNull AdminLogReach adminScope;
  private final @NonNull AdminLogPlaceNames placeNames;

  /** The request statuses a log may be filtered by. */
  public static final Set<String> TYPES =
      Arrays.stream(CaseHandoverRequest.Status.values())
          .map(Enum::name)
          .collect(Collectors.toUnmodifiableSet());

  /** A login is no name to show (ORISO-Admin#1368); the field goes in a follow-up. */
  static final String DEPRECATED_LOGIN =
      "Deprecated: a login, not a name to show. Use the matching *Name field.";

  private final LogPersonNames personNames = new LogPersonNames(new UsernameTranscoder());

  public CaseHandoverLogsResult listCaseHandoverLogs(int page, int perPage) {
    return listCaseHandoverLogs(page, perPage, AdminLogFilter.none());
  }

  public CaseHandoverLogsResult listCaseHandoverLogs(int page, int perPage, AdminLogFilter filter) {
    final AdminLogPaging paging = AdminLogPaging.of(page, perPage);
    final int safePerPage = paging.perPage();
    final int safePage = paging.page();
    final long offset = paging.offset();
    // One reach for every filter: the platform reads every Träger, everyone else their own. A
    // requested Träger or Beratungsstelle only narrows it (ORISO-Admin#1368).
    AdminLogScope scope =
        AdminLogScope.narrow(adminScope.current(), filter.tenantId(), filter.agencyId());
    if (!(scope instanceof AdminLogScope.Rows rows)) {
      // Fail closed: no agency assignment, or a foreign Träger/Beratungsstelle, reads nothing.
      return CaseHandoverLogsResult.builder()
          .data(List.of())
          .total(0L)
          .page(safePage)
          .perPage(safePerPage)
          .build();
    }

    MapSqlParameterSource params =
        new MapSqlParameterSource().addValue("limit", safePerPage).addValue("offset", offset);
    String where =
        "WHERE 1 = 1"
            + AdminLogSql.scopeFilter(
                rows, "s", adminScope.tenantlessRowsOf(rows.tenantId()), params)
            + AdminLogSql.eventFilter(filter, "chr.created_at", "chr.status", params);

    Long total =
        namedParameterJdbcTemplate.queryForObject(
            "SELECT COUNT(*)\n"
                + "FROM case_handover_request chr\n"
                + "JOIN session s ON s.id = chr.session_id\n"
                + where,
            params,
            Long.class);

    List<CaseHandoverLogEntry> data =
        namedParameterJdbcTemplate.query(
            "SELECT\n"
                + "  chr.id AS requestId,\n"
                + "  chr.session_id AS sessionId,\n"
                + "  s.tenant_id AS tenantId,\n"
                + "  s.agency_id AS agencyId,\n"
                + "  chr.status AS status,\n"
                + "  chr.audit_outcome AS auditOutcome,\n"
                + "  chr.reason_code AS reasonCode,\n"
                + "  chr.reason_label AS reasonLabel,\n"
                + "  chr.explanation AS explanation,\n"
                + "  chr.client_consent_required AS clientConsentRequired,\n"
                + "  chr.policy_authority AS policyAuthority,\n"
                + "  chr.created_at AS createdAt,\n"
                + "  chr.resolved_at AS resolvedAt,\n"
                + "  chr.extended_at AS extendedAt,\n"
                + "  COALESCE(chr.requester_consultant_id, chr.deleted_requester_id) AS requesterConsultantId,\n"
                + "  req.username AS requesterUsername,\n"
                + "  CASE WHEN chr.deleted_requester_id IS NOT NULL THEN CONCAT('Deleted counselor #', LEFT(chr.deleted_requester_id, 8))"
                + " END AS deletedRequesterName,\n"
                + "  req.display_name AS requesterDisplayName,\n"
                + "  req.first_name AS requesterFirstName,\n"
                + "  req.last_name AS requesterLastName,\n"
                + "  COALESCE(chr.previous_consultant_id, chr.deleted_previous_consultant_id) AS previousConsultantId,\n"
                + "  prev.username AS previousUsername,\n"
                + "  CASE WHEN chr.deleted_previous_consultant_id IS NOT NULL THEN CONCAT('Deleted counselor #', LEFT(chr.deleted_previous_consultant_id, 8))"
                + " END AS deletedPreviousName,\n"
                + "  prev.display_name AS previousDisplayName,\n"
                + "  prev.first_name AS previousFirstName,\n"
                + "  prev.last_name AS previousLastName\n"
                + "FROM case_handover_request chr\n"
                + "JOIN session s ON s.id = chr.session_id\n"
                + "LEFT JOIN consultant req ON req.consultant_id = chr.requester_consultant_id\n"
                + "LEFT JOIN consultant prev ON prev.consultant_id = chr.previous_consultant_id\n"
                + where
                + "\nORDER BY chr.created_at DESC, chr.id DESC\n"
                + "LIMIT :limit OFFSET :offset",
            params,
            new CaseHandoverLogEntryRowMapper(personNames));

    if (!data.isEmpty()) {
      AdminLogPlaceNames.Names names =
          placeNames.resolve(
              data.stream().map(CaseHandoverLogEntry::getTenantId).collect(Collectors.toSet()),
              data.stream().map(CaseHandoverLogEntry::getAgencyId).collect(Collectors.toSet()));
      data.forEach(
          entry -> {
            // A row without tenant is shown under the Träger the tenant filter counts it to.
            entry.setTenantId(names.tenantIdOf(entry.getTenantId()));
            entry.setTenantName(names.tenantName(entry.getTenantId()));
            entry.setAgencyName(names.agencyName(entry.getAgencyId()));
          });
    }

    return CaseHandoverLogsResult.builder()
        .data(data)
        .total(total != null ? total : 0L)
        .page(safePage)
        .perPage(safePerPage)
        .build();
  }

  @RequiredArgsConstructor
  private static class CaseHandoverLogEntryRowMapper implements RowMapper<CaseHandoverLogEntry> {
    private final LogPersonNames names;

    /** A deleted counsellor's placeholder, else the name of the one still there. */
    private String shownName(ResultSet rs, String deletedColumn, String person)
        throws SQLException {
      String deleted = rs.getString(deletedColumn);
      if (deleted != null) {
        return deleted;
      }
      return names.counsellorName(
          rs.getString(person + "DisplayName"),
          rs.getString(person + "FirstName"),
          rs.getString(person + "LastName"),
          rs.getString(person + "Username"));
    }

    @Override
    public CaseHandoverLogEntry mapRow(ResultSet rs, int rowNum) throws SQLException {
      return CaseHandoverLogEntry.builder()
          .requestId(rs.getLong("requestId"))
          .sessionId(rs.getLong("sessionId"))
          .tenantId(rs.getObject("tenantId", Long.class))
          .agencyId(rs.getObject("agencyId", Long.class))
          .status(rs.getString("status"))
          .auditOutcome(rs.getString("auditOutcome"))
          .reasonCode(rs.getString("reasonCode"))
          .reasonLabel(
              CaseHandoverReasonCodes.displayLabel(
                  rs.getString("reasonCode"), rs.getString("reasonLabel")))
          .explanation(rs.getString("explanation"))
          .clientConsentRequired(rs.getBoolean("clientConsentRequired"))
          .policyAuthority(rs.getString("policyAuthority"))
          .createdAt(rs.getObject("createdAt", LocalDateTime.class))
          .resolvedAt(rs.getObject("resolvedAt", LocalDateTime.class))
          .extendedAt(rs.getObject("extendedAt", LocalDateTime.class))
          .requesterConsultantId(rs.getString("requesterConsultantId"))
          .requesterUsername(rs.getString("requesterUsername"))
          .requesterName(shownName(rs, "deletedRequesterName", "requester"))
          .previousConsultantId(rs.getString("previousConsultantId"))
          .previousUsername(rs.getString("previousUsername"))
          .previousName(shownName(rs, "deletedPreviousName", "previous"))
          .build();
    }
  }

  @Data
  @Builder
  public static class CaseHandoverLogEntry {
    private Long requestId;
    private Long sessionId;
    // ORISO-Admin#1368: where the request happened; names resolved once per page.
    private Long tenantId;
    private String tenantName;
    private Long agencyId;
    private String agencyName;
    private String status;
    private String auditOutcome;
    private String reasonCode;
    private String reasonLabel;
    private String explanation;
    private boolean clientConsentRequired;
    private String policyAuthority;
    private LocalDateTime createdAt;
    private LocalDateTime resolvedAt;
    private LocalDateTime extendedAt;
    private String requesterConsultantId;

    @Schema(deprecated = true, description = DEPRECATED_LOGIN)
    private String requesterUsername;

    private String requesterName;
    private String previousConsultantId;

    @Schema(deprecated = true, description = DEPRECATED_LOGIN)
    private String previousUsername;

    private String previousName;
  }

  @Data
  @Builder
  public static class CaseHandoverLogsResult {
    private List<CaseHandoverLogEntry> data;
    private long total;
    private int page;
    private int perPage;
  }
}
