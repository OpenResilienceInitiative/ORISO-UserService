package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.service.SupervisorLogsService;
import de.caritas.cob.userservice.api.service.SupervisorLogsService.SupervisorLogEntry;
import de.caritas.cob.userservice.api.service.SupervisorLogsService.SupervisorLogsResult;
import de.caritas.cob.userservice.api.service.adminlogs.AdminLogFilter;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

@ExtendWith(MockitoExtension.class)
class SupervisorLogsControllerTest {

  @Mock private SupervisorLogsService supervisorLogsService;

  @InjectMocks private SupervisorLogsController controller;

  @Test
  void listSupervisorLogs_happyPath_delegatesPageAndPerPageToService() {
    // Business reason: supervisor audit pages must preserve caller pagination when querying logs.
    when(supervisorLogsService.listSupervisorLogs(3, 25, AdminLogFilter.none()))
        .thenReturn(sampleResult());
    ArgumentCaptor<Integer> pageCaptor = ArgumentCaptor.forClass(Integer.class);
    ArgumentCaptor<Integer> perPageCaptor = ArgumentCaptor.forClass(Integer.class);

    controller.listSupervisorLogs(3, 25, null, null, null, null, null);

    verify(supervisorLogsService)
        .listSupervisorLogs(
            pageCaptor.capture(), perPageCaptor.capture(), eq(AdminLogFilter.none()));
    assertEquals(3, pageCaptor.getValue());
    assertEquals(25, perPageCaptor.getValue());
  }

  @Test
  void listSupervisorLogs_happyPath_mapsResultIntoResponseDto() {
    // Business reason: admin views need totals and paging metadata alongside log entries.
    var entry = SupervisorLogEntry.builder().relationId(5L).sessionId(10L).action("ADDED").build();
    var result =
        SupervisorLogsResult.builder().data(List.of(entry)).total(50L).page(3).perPage(25).build();
    when(supervisorLogsService.listSupervisorLogs(3, 25, AdminLogFilter.none())).thenReturn(result);

    var response = controller.listSupervisorLogs(3, 25, null, null, null, null, null);

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertNotNull(response.getBody());
    assertEquals(1, response.getBody().data.size());
    assertEquals(50L, response.getBody().total);
    assertEquals(3, response.getBody().page);
    assertEquals(25, response.getBody().perPage);
  }

  @Test
  void listSupervisorLogs_paginationParameters_haveMinAndMaxAnnotations() throws Exception {
    // Business reason: page and page size constraints prevent invalid pagination requests.
    Method method =
        SupervisorLogsController.class.getMethod(
            "listSupervisorLogs",
            int.class,
            int.class,
            String.class,
            String.class,
            Long.class,
            Long.class,
            List.class);

    assertTrue(method.getParameters()[0].isAnnotationPresent(Min.class));
    assertTrue(method.getParameters()[1].isAnnotationPresent(Min.class));
    assertTrue(method.getParameters()[1].isAnnotationPresent(Max.class));
    assertEquals(1, method.getParameters()[0].getAnnotation(Min.class).value());
    assertEquals(1, method.getParameters()[1].getAnnotation(Min.class).value());
    assertEquals(200, method.getParameters()[1].getAnnotation(Max.class).value());
  }

  @Test
  void listSupervisorLogs_Should_PassTheFiltersOn() {
    // ORISO-Admin#1368: Von/Bis, Träger, Beratungsstelle and Typ reach the query.
    when(supervisorLogsService.listSupervisorLogs(eq(1), eq(20), any(AdminLogFilter.class)))
        .thenReturn(sampleResult());

    controller.listSupervisorLogs(
        1, 20, "2026-12-01", "2026-12-02T10:00:00Z", 4L, 7L, List.of("removed,replaced"));

    ArgumentCaptor<AdminLogFilter> filter = ArgumentCaptor.forClass(AdminLogFilter.class);
    verify(supervisorLogsService).listSupervisorLogs(eq(1), eq(20), filter.capture());
    assertEquals(4L, filter.getValue().tenantId());
    assertEquals(7L, filter.getValue().agencyId());
    assertEquals(Set.of("REMOVED", "REPLACED"), filter.getValue().types());
  }

  @Test
  void listSupervisorLogs_Should_Refuse_When_TypeIsUnknown() {
    assertThrows(
        BadRequestException.class,
        () -> controller.listSupervisorLogs(1, 20, null, null, null, null, List.of("GRANTED")));
  }

  private SupervisorLogsResult sampleResult() {
    return SupervisorLogsResult.builder().data(List.of()).total(0L).page(1).perPage(20).build();
  }
}
