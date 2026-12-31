package de.caritas.cob.userservice.api.service;

import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogFilter;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogPaging;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogPlaceNames;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogReach;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogScope;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogSql;
import de.caritas.cob.userservice.api.service.adminlogs.LogPersonNames;
import de.caritas.cob.userservice.api.supervision.SupervisionNotes;
import io.swagger.v3.oas.annotations.media.Schema;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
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
public class SupervisorLogsService {

  private final @NonNull NamedParameterJdbcTemplate namedParameterJdbcTemplate;
  private final @NonNull AdminLogReach adminScope;
  private final @NonNull AdminLogPlaceNames placeNames;

  /** The supervision event types a log may be filtered by (#2494 *6). */
  public static final Set<String> TYPES = Set.of("ADDED", "REMOVED", "REPLACED");

  private final LogPersonNames personNames = new LogPersonNames(new UsernameTranscoder());

  public SupervisorLogsResult listSupervisorLogs(int page, int perPage) {
    return listSupervisorLogs(page, perPage, AdminLogFilter.none());
  }

  public SupervisorLogsResult listSupervisorLogs(int page, int perPage, AdminLogFilter filter) {
    final AdminLogPaging paging = AdminLogPaging.of(page, perPage);
    final int safePerPage = paging.perPage();
    final int safePage = paging.page();
    final long offset = paging.offset();

    // One reach for every filter: the platform reads every Träger, everyone else their own. A
    // requested Träger or Beratungsstelle only narrows it (ORISO-Admin#1368).
    final AdminLogScope scope =
        AdminLogScope.narrow(adminScope.current(), filter.tenantId(), filter.agencyId());
    if (!(scope instanceof AdminLogScope.Rows rows)) {
      // Fail closed: no agency assignment, or a foreign Träger/Beratungsstelle, reads nothing.
      return SupervisorLogsResult.builder()
          .data(List.of())
          .total(0L)
          .page(safePage)
          .perPage(safePerPage)
          .build();
    }

    MapSqlParameterSource params =
        new MapSqlParameterSource().addValue("limit", safePerPage).addValue("offset", offset);
    final String scopeFilter =
        AdminLogSql.scopeFilter(rows, "s", adminScope.tenantlessRowsOf(rows.tenantId()), params);
    final String eventFilter = AdminLogSql.eventFilter(filter, "e.eventDate", "e.action", params);

    // ORISO-Frontend#2494 *6: a swap is ONE event. The new row (it carries
    // replaces_session_supervisor_id) is listed as REPLACED with the previous supervisor; the
    // removal half of the old row is not listed on its own. Removals name who made them
    // (removed_by_consultant_id; NULL for rows recorded before, shown as unknown).
    // The log outlives the people in it (ORISO-Frontend#2974): a supervision whose supervisor or
    // whose adder was deleted stays listed, without that person's ID and name. The case owner who
    // took the adder's place (added_by_replaced) did not add it and is not named.
    final String notReplaced =
        "NOT EXISTS (SELECT 1 FROM session_supervisor nx"
            + " WHERE nx.replaces_session_supervisor_id = ss.id)";

    final String events =
        "(\n"
            + "  SELECT\n"
            + "    ss.id AS relationId,\n"
            + "    ss.session_id AS sessionId,\n"
            + "    s.tenant_id AS tenantId,\n"
            + "    s.agency_id AS agencyId,\n"
            + "    CASE WHEN ss.replaces_session_supervisor_id IS NULL THEN 'ADDED' ELSE 'REPLACED' END AS action,\n"
            + "    ss.added_date AS eventDate,\n"
            + "    ss.supervisor_consultant_id AS supervisorConsultantId,\n"
            + "    sup.username AS supervisorUsername,\n"
            + nameParts("sup", "supervisor")
            + "    prev.consultant_id AS previousSupervisorConsultantId,\n"
            + "    prev.username AS previousSupervisorUsername,\n"
            + nameParts("prev", "previousSupervisor")
            + "    act.consultant_id AS actorConsultantId,\n"
            + "    act.username AS actorUsername,\n"
            + nameParts("act", "actor")
            + "    ss.notes AS notes\n"
            + "  FROM session_supervisor ss\n"
            + "  JOIN session s ON s.id = ss.session_id\n"
            + "  LEFT JOIN consultant sup ON sup.consultant_id = ss.supervisor_consultant_id\n"
            + "  LEFT JOIN consultant act ON act.consultant_id = ss.added_by_consultant_id\n"
            + "    AND ss.added_by_replaced = FALSE\n"
            + "  LEFT JOIN session_supervisor pss ON pss.id = ss.replaces_session_supervisor_id\n"
            + "  LEFT JOIN consultant prev ON prev.consultant_id = pss.supervisor_consultant_id\n"
            + "  WHERE 1 = 1"
            + scopeFilter
            + "\n"
            + "\n"
            + "  UNION ALL\n"
            + "\n"
            + "  SELECT\n"
            + "    ss.id AS relationId,\n"
            + "    ss.session_id AS sessionId,\n"
            + "    s.tenant_id AS tenantId,\n"
            + "    s.agency_id AS agencyId,\n"
            + "    'REMOVED' AS action,\n"
            + "    ss.removed_date AS eventDate,\n"
            + "    ss.supervisor_consultant_id AS supervisorConsultantId,\n"
            + "    sup.username AS supervisorUsername,\n"
            + nameParts("sup", "supervisor")
            + "    NULL AS previousSupervisorConsultantId,\n"
            + "    NULL AS previousSupervisorUsername,\n"
            + "    NULL AS previousSupervisorDisplayName,\n"
            + "    NULL AS previousSupervisorFirstName,\n"
            + "    NULL AS previousSupervisorLastName,\n"
            + "    ss.removed_by_consultant_id AS actorConsultantId,\n"
            + "    rem.username AS actorUsername,\n"
            + nameParts("rem", "actor")
            + "    ss.notes AS notes\n"
            + "  FROM session_supervisor ss\n"
            + "  JOIN session s ON s.id = ss.session_id\n"
            + "  LEFT JOIN consultant sup ON sup.consultant_id = ss.supervisor_consultant_id\n"
            + "  LEFT JOIN consultant rem ON rem.consultant_id = ss.removed_by_consultant_id\n"
            + "  WHERE ss.removed_date IS NOT NULL\n"
            + "    AND "
            + notReplaced
            + scopeFilter
            + "\n) e\n"
            + "WHERE 1 = 1"
            + eventFilter;

    Long total =
        namedParameterJdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM " + events, params, Long.class);

    List<SupervisorLogEntry> data =
        namedParameterJdbcTemplate.query(
            "SELECT e.* FROM "
                + events
                + "\nORDER BY e.eventDate DESC, e.relationId DESC,"
                // Same time and relation: the removal happened after the addition.
                + " CASE e.action WHEN 'REMOVED' THEN 0 ELSE 1 END\n"
                + "LIMIT :limit OFFSET :offset",
            params,
            new SupervisorLogEntryRowMapper(personNames));

    if (!data.isEmpty()) {
      AdminLogPlaceNames.Names names =
          placeNames.resolve(
              data.stream().map(SupervisorLogEntry::getTenantId).collect(Collectors.toSet()),
              data.stream().map(SupervisorLogEntry::getAgencyId).collect(Collectors.toSet()));
      data.forEach(
          entry -> {
            // A row without tenant is shown under the Träger the tenant filter counts it to.
            entry.setTenantId(names.tenantIdOf(entry.getTenantId()));
            entry.setTenantName(names.tenantName(entry.getTenantId()));
            entry.setAgencyName(names.agencyName(entry.getAgencyId()));
          });
    }

    return SupervisorLogsResult.builder()
        .data(data)
        .total(total != null ? total : 0L)
        .page(safePage)
        .perPage(safePerPage)
        .build();
  }

  /** The columns {@link LogPersonNames} needs to name a person. */
  private static String nameParts(String alias, String person) {
    return String.format(
        "    %1$s.display_name AS %2$sDisplayName,\n"
            + "    %1$s.first_name AS %2$sFirstName,\n"
            + "    %1$s.last_name AS %2$sLastName,\n",
        alias, person);
  }

  @RequiredArgsConstructor
  private static class SupervisorLogEntryRowMapper implements RowMapper<SupervisorLogEntry> {
    private final LogPersonNames names;

    private String nameOf(ResultSet rs, String person) throws SQLException {
      return names.counsellorName(
          rs.getString(person + "DisplayName"),
          rs.getString(person + "FirstName"),
          rs.getString(person + "LastName"),
          rs.getString(person + "Username"));
    }

    @Override
    public SupervisorLogEntry mapRow(ResultSet rs, int rowNum) throws SQLException {
      // ADR-008 item 4 (DRAFT): the stored note may be structured JSON (reason + justification +
      // consent) or legacy free text. Decode it so the log surfaces the human justification (and
      // reason/consent) rather than raw JSON. decode() is defensive: legacy free text decodes to a
      // justification with null reason and NOT_REQUIRED consent, so old rows keep working.
      SupervisionNotes.Payload note = SupervisionNotes.decode(rs.getString("notes"));
      return SupervisorLogEntry.builder()
          .relationId(rs.getLong("relationId"))
          .sessionId(rs.getLong("sessionId"))
          .tenantId(rs.getObject("tenantId", Long.class))
          .agencyId(rs.getObject("agencyId", Long.class))
          .action(rs.getString("action"))
          .eventDate(rs.getObject("eventDate", LocalDateTime.class))
          .supervisorConsultantId(rs.getString("supervisorConsultantId"))
          .supervisorUsername(rs.getString("supervisorUsername"))
          .supervisorName(nameOf(rs, "supervisor"))
          .previousSupervisorConsultantId(rs.getString("previousSupervisorConsultantId"))
          .previousSupervisorUsername(rs.getString("previousSupervisorUsername"))
          .previousSupervisorName(nameOf(rs, "previousSupervisor"))
          .actorConsultantId(rs.getString("actorConsultantId"))
          .actorUsername(rs.getString("actorUsername"))
          .actorName(nameOf(rs, "actor"))
          .notes(note.justification)
          .reasonCode(note.reasonCode)
          .consent(note.consent)
          .build();
    }
  }

  /** A login is no name to show (ORISO-Admin#1368); the field goes in a follow-up. */
  static final String DEPRECATED_LOGIN =
      "Deprecated: a login, not a name to show. Use the matching *Name field.";

  @Data
  @Builder
  public static class SupervisorLogEntry {
    private Long relationId;
    private Long sessionId;
    // ORISO-Admin#1368: where the event happened; names resolved once per page.
    private Long tenantId;
    private String tenantName;
    private Long agencyId;
    private String agencyName;
    private String action; // ADDED | REMOVED | REPLACED (#2494 *6)
    private LocalDateTime eventDate;
    private String supervisorConsultantId;

    @Schema(deprecated = true, description = DEPRECATED_LOGIN)
    private String supervisorUsername;

    private String supervisorName;
    // REPLACED only: the supervisor who was replaced.
    private String previousSupervisorConsultantId;

    @Schema(deprecated = true, description = DEPRECATED_LOGIN)
    private String previousSupervisorUsername;

    private String previousSupervisorName;
    private String actorConsultantId;

    @Schema(deprecated = true, description = DEPRECATED_LOGIN)
    private String actorUsername;

    private String actorName;
    // ADR-008: the human justification (decoded from the stored note; raw JSON is never exposed).
    private String notes;
    // ADR-008 item 4 (DRAFT): decoded structured fields (null/NOT_REQUIRED for legacy rows).
    private String reasonCode;
    private String consent;
  }

  @Data
  @Builder
  public static class SupervisorLogsResult {
    private List<SupervisorLogEntry> data;
    private long total;
    private int page;
    private int perPage;
  }
}
