package de.caritas.cob.userservice.api.service.adminlogs;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

/**
 * The WHERE fragments every session-based admin log shares. Each fragment starts with {@code AND}
 * and is appended only when it filters something, so no NULL is ever expanded into an {@code IN}
 * list. Values always travel as bound parameters.
 */
public final class AdminLogSql {

  private AdminLogSql() {}

  /**
   * Keeps the rows of the session alias {@code session} the caller may read.
   *
   * @param tenantless the rows without tenant the scoped Träger reads, see {@link
   *     AdminLogReach#tenantlessRowsOf}
   */
  public static String scopeFilter(
      AdminLogScope.Rows rows,
      String session,
      AdminLogReach.TenantlessRows tenantless,
      MapSqlParameterSource params) {
    StringBuilder sql = new StringBuilder();
    if (rows.tenantId() != null) {
      params.addValue("scopeTenantId", rows.tenantId());
      sql.append("\n  AND (").append(session).append(".tenant_id = :scopeTenantId");
      if (tenantless == null) {
        // No rows without tenant: never read more than the Träger's own.
      } else if (tenantless.all()) {
        sql.append(" OR ").append(session).append(".tenant_id IS NULL");
      } else if (!tenantless.agencyIds().isEmpty()) {
        params.addValue("scopeTenantlessAgencyIds", tenantless.agencyIds());
        sql.append(" OR (")
            .append(session)
            .append(".tenant_id IS NULL AND ")
            .append(session)
            .append(".agency_id IN (:scopeTenantlessAgencyIds))");
      }
      sql.append(")");
    }
    if (rows.agencyIds() != null) {
      params.addValue("scopeAgencyIds", rows.agencyIds());
      sql.append("\n  AND ").append(session).append(".agency_id IN (:scopeAgencyIds)");
    }
    return sql.toString();
  }

  /** Keeps the rows in the requested period and of the requested types. */
  public static String eventFilter(
      AdminLogFilter filter, String time, String type, MapSqlParameterSource params) {
    StringBuilder sql = new StringBuilder();
    if (filter.from() != null) {
      params.addValue("filterFrom", filter.from());
      sql.append("\n  AND ").append(time).append(" >= :filterFrom");
    }
    if (filter.toExclusive() != null) {
      params.addValue("filterTo", filter.toExclusive());
      sql.append("\n  AND ").append(time).append(" < :filterTo");
    }
    if (!filter.types().isEmpty()) {
      params.addValue("filterTypes", filter.types());
      // Types are normalised to upper case, as stored: no UPPER() so an index can be used.
      sql.append("\n  AND ").append(type).append(" IN (:filterTypes)");
    }
    return sql.toString();
  }
}
