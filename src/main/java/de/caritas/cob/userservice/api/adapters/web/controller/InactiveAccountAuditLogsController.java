package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.service.InactiveAccountAuditLogsService;
import de.caritas.cob.userservice.api.service.InactiveAccountAuditLogsService.InactiveAccountAuditLogEntry;
import de.caritas.cob.userservice.api.service.InactiveAccountAuditLogsService.InactiveAccountAuditLogsResult;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogFilter;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogParams;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiParam;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Read-only API for Security-06 inactivity audit log entries. */
@RestController
@RequiredArgsConstructor
@Api(tags = "inactive-account-audit-logs-controller")
@RequestMapping({"/users/inactive-accounts", "/service/users/inactive-accounts"})
public class InactiveAccountAuditLogsController {

  private final @NonNull InactiveAccountAuditLogsService inactiveAccountAuditLogsService;

  /**
   * Inactivity notifications, newest first. The platform reads every Träger, a Träger admin the
   * accounts of their own Träger (ORISO-Admin#1368). Every filter is optional and only narrows; see
   * {@link AdminLogFilter} for the date rules.
   */
  @GetMapping("/audit-logs")
  public ResponseEntity<InactiveAccountAuditLogsResponseDTO> listAuditLogs(
      @RequestParam(name = "page", defaultValue = "1") @Min(1) int page,
      @RequestParam(name = "perPage", defaultValue = "20") @Min(1) @Max(200) int perPage,
      @RequestParam(name = "accountRole", required = false) String accountRole,
      @RequestParam(name = "accountId", required = false) String accountId,
      @ApiParam(value = AdminLogParams.FROM) @RequestParam(name = "from", required = false)
          String from,
      @ApiParam(value = AdminLogParams.TO) @RequestParam(name = "to", required = false) String to,
      @ApiParam(value = "Träger id of the inactive account; only narrows the caller's reach")
          @RequestParam(name = "tenantId", required = false)
          Long tenantId,
      @ApiParam(value = "Account role: ASKER, CONSULTANT or ADMIN; repeat or comma-separate")
          @RequestParam(name = "type", required = false)
          List<String> type) {
    InactiveAccountAuditLogsResult result =
        inactiveAccountAuditLogsService.listAuditLogs(
            page,
            perPage,
            accountRole,
            accountId,
            AdminLogFilter.of(
                from, to, tenantId, null, type, InactiveAccountAuditLogsService.TYPES));
    return ResponseEntity.ok(
        new InactiveAccountAuditLogsResponseDTO(
            result.getData(), result.getTotal(), result.getPage(), result.getPerPage()));
  }

  public static class InactiveAccountAuditLogsResponseDTO {
    public final List<InactiveAccountAuditLogEntry> data;
    public final long total;
    public final int page;
    public final int perPage;

    public InactiveAccountAuditLogsResponseDTO(
        List<InactiveAccountAuditLogEntry> data, long total, int page, int perPage) {
      this.data = data;
      this.total = total;
      this.page = page;
      this.perPage = perPage;
    }
  }
}
