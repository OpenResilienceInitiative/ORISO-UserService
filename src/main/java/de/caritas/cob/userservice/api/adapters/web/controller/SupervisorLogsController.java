package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.service.SupervisorLogsService;
import de.caritas.cob.userservice.api.service.SupervisorLogsService.SupervisorLogEntry;
import de.caritas.cob.userservice.api.service.SupervisorLogsService.SupervisorLogsResult;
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

@RestController
@RequiredArgsConstructor
@Api(tags = "supervisor-logs-controller")
@RequestMapping({"/users/supervisors", "/service/users/supervisors"})
public class SupervisorLogsController {

  private final @NonNull SupervisorLogsService supervisorLogsService;

  /**
   * Supervision (case sharing) events, newest first. Every filter is optional and only narrows what
   * the caller may read anyway (ORISO-Admin#1368); see {@link AdminLogFilter} for the date rules.
   */
  @GetMapping("/logs")
  public ResponseEntity<SupervisorLogsResponseDTO> listSupervisorLogs(
      @RequestParam(name = "page", defaultValue = "1") @Min(1) int page,
      @RequestParam(name = "perPage", defaultValue = "20") @Min(1) @Max(200) int perPage,
      @ApiParam(value = AdminLogParams.FROM) @RequestParam(name = "from", required = false)
          String from,
      @ApiParam(value = AdminLogParams.TO) @RequestParam(name = "to", required = false) String to,
      @ApiParam(value = AdminLogParams.TENANT) @RequestParam(name = "tenantId", required = false)
          Long tenantId,
      @ApiParam(value = AdminLogParams.AGENCY) @RequestParam(name = "agencyId", required = false)
          Long agencyId,
      @ApiParam(value = "Event type: ADDED, REMOVED or REPLACED; repeat or comma-separate")
          @RequestParam(name = "type", required = false)
          List<String> type) {
    SupervisorLogsResult result =
        supervisorLogsService.listSupervisorLogs(
            page,
            perPage,
            AdminLogFilter.of(from, to, tenantId, agencyId, type, SupervisorLogsService.TYPES));
    return ResponseEntity.ok(
        new SupervisorLogsResponseDTO(
            result.getData(), result.getTotal(), result.getPage(), result.getPerPage()));
  }

  public static class SupervisorLogsResponseDTO {
    public final java.util.List<SupervisorLogEntry> data;
    public final long total;
    public final int page;
    public final int perPage;

    public SupervisorLogsResponseDTO(
        java.util.List<SupervisorLogEntry> data, long total, int page, int perPage) {
      this.data = data;
      this.total = total;
      this.page = page;
      this.perPage = perPage;
    }
  }
}
