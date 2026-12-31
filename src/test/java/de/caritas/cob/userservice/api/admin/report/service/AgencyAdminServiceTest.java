package de.caritas.cob.userservice.api.admin.report.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.agencyadminserivce.generated.ApiClient;
import de.caritas.cob.userservice.agencyadminserivce.generated.web.AdminAgencyControllerApi;
import de.caritas.cob.userservice.agencyadminserivce.generated.web.model.AgencyAdminFullResponseDTO;
import de.caritas.cob.userservice.agencyadminserivce.generated.web.model.AgencyAdminResponseDTO;
import de.caritas.cob.userservice.agencyadminserivce.generated.web.model.AgencyAdminSearchResultDTO;
import de.caritas.cob.userservice.agencyadminserivce.generated.web.model.AgencyDeletionResultDTO;
import de.caritas.cob.userservice.agencyadminserivce.generated.web.model.Sort;
import de.caritas.cob.userservice.api.admin.service.agency.AgencyAdminService;
import de.caritas.cob.userservice.api.admin.service.agency.AgencyDeletionIncompleteException;
import de.caritas.cob.userservice.api.config.apiclient.AgencyAdminServiceApiControllerFactory;
import de.caritas.cob.userservice.api.service.httpheader.SecurityHeaderSupplier;
import de.caritas.cob.userservice.api.service.httpheader.TenantHeaderSupplier;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

@ExtendWith(MockitoExtension.class)
class AgencyAdminServiceTest {

  private final Sort byId = new Sort().field(Sort.FieldEnum.ID).order(Sort.OrderEnum.ASC);

  @InjectMocks private AgencyAdminService agencyAdminService;
  @Mock private SecurityHeaderSupplier securityHeaderSupplier;

  @Mock private TenantHeaderSupplier tenantHeaderSupplier;

  @Mock private RestTemplate restTemplate;

  @Mock private AgencyAdminServiceApiControllerFactory agencyAdminServiceApiControllerFactory;

  @ParameterizedTest
  @ValueSource(ints = {0, 1, 99, 100, 101, 198, 201, 10_005})
  void aCompleteAgencyReportUsesBoundedOneBasedPagesOrderedById(int total) {
    var api = api();
    var rows = rows(1, total);
    when(api.searchAgencies(anyInt(), anyInt(), eq(null), eq(byId), eq(null), eq(null)))
        .thenAnswer(call -> page(rows, call.getArgument(0), call.getArgument(1)));
    var result = agencyAdminService.retrieveAllAgencies();
    assertEquals(rows.stream().map(AgencyAdminFullResponseDTO::getEmbedded).toList(), result);
  }

  @Test
  void aDeletionAndInsertionWithUnchangedTotalCannotHideAnAgencyBetweenPages() {
    var api = api();
    // Id 1 disappears and 202 appears. With disjoint offsets, 101 goes missing and the
    // list still contains exactly 201 different ids.
    var before = rows(1, 201);
    var after = rows(2, 202);
    when(api.searchAgencies(anyInt(), anyInt(), eq(null), eq(byId), eq(null), eq(null)))
        .thenAnswer(
            call -> {
              int number = call.getArgument(0);
              return page(number == 1 ? before : after, number, call.getArgument(1));
            });
    var failure =
        assertThrows(IllegalStateException.class, agencyAdminService::retrieveAllAgencies);
    assertEquals("Agency page boundary changed during the search", failure.getMessage());
  }

  @Test
  void neverReturnAPartialAgencyReportIfALaterPageFails() {
    var api = api();
    when(api.searchAgencies(1, 100, null, byId, null, null)).thenReturn(page(rows(1, 201), 1, 100));
    when(api.searchAgencies(2, 99, null, byId, null, null)).thenReturn(null);
    var failure =
        assertThrows(IllegalStateException.class, agencyAdminService::retrieveAllAgencies);
    assertEquals("AgencyService returned no agency page", failure.getMessage());
  }

  @Test
  void aRepeatedPageCannotLoopOrDuplicateAnAgency() {
    var api = api();
    var rows = rows(1, 200);
    when(api.searchAgencies(1, 100, null, byId, true, 121L)).thenReturn(page(rows, 1, 100));
    when(api.searchAgencies(2, 99, null, byId, true, 121L)).thenReturn(page(rows, 1, 99));
    var failure =
        assertThrows(
            IllegalStateException.class,
            () -> agencyAdminService.findActiveAgencyIdsOfTenant(121L));
    assertEquals("Agency page boundary changed during the search", failure.getMessage());
    verify(api).getApiClient();
    verify(api).searchAgencies(1, 100, null, byId, true, 121L);
    verify(api).searchAgencies(2, 99, null, byId, true, 121L);
    verifyNoMoreInteractions(api);
  }

  @Test
  void rejectDuplicateAndOutOfOrderIdsWithinOnePage() {
    var api = api();
    var rows = rows(1, 2);
    for (var invalid : List.of(List.of(rows.getFirst(), rows.getFirst()), rows.reversed())) {
      when(api.searchAgencies(1, 100, null, byId, null, null)).thenReturn(page(invalid, 1, 100));
      var failure =
          assertThrows(IllegalStateException.class, agencyAdminService::retrieveAllAgencies);
      assertEquals("AgencyService returned unordered or repeated agencies", failure.getMessage());
    }
  }

  private static List<AgencyAdminFullResponseDTO> rows(long first, long last) {
    return LongStream.rangeClosed(first, last)
        .mapToObj(
            id -> new AgencyAdminFullResponseDTO().embedded(new AgencyAdminResponseDTO().id(id)))
        .toList();
  }

  private static AgencyAdminSearchResultDTO page(
      List<AgencyAdminFullResponseDTO> rows, int page, int size) {
    org.assertj.core.api.Assertions.assertThat(page).isPositive();
    org.assertj.core.api.Assertions.assertThat(size).isBetween(1, 100);
    return new AgencyAdminSearchResultDTO()
        .total(rows.size())
        .embedded(rows.subList((page - 1) * size, Math.min(page * size, rows.size())));
  }

  private AdminAgencyControllerApi api() {
    when(securityHeaderSupplier.getKeycloakAndCsrfHttpHeaders()).thenReturn(new HttpHeaders());
    var api = mock(AdminAgencyControllerApi.class);
    when(api.getApiClient()).thenReturn(new ApiClient());
    when(agencyAdminServiceApiControllerFactory.createControllerApi()).thenReturn(api);
    return api;
  }

  /** ORISO-UserService#2046 review: the answer was discarded and the agency counted as done. */
  @Test
  void markAgencyForDeletion_Should_fail_When_AgencyServiceDoesNotReportTheAgencyAsComplete() {
    var api = api();
    when(api.deleteAgency(7L))
        .thenReturn(new AgencyDeletionResultDTO().complete(false))
        .thenReturn(null);

    for (int answer = 0; answer < 2; answer++) {
      assertThrows(
          AgencyDeletionIncompleteException.class,
          () -> agencyAdminService.markAgencyForDeletion(7L));
    }
  }

  @Test
  void markAgencyForDeletion_Should_pass_When_AgencyServiceReportsTheAgencyAsComplete() {
    var api = api();
    when(api.deleteAgency(7L)).thenReturn(new AgencyDeletionResultDTO().complete(true));

    agencyAdminService.markAgencyForDeletion(7L);

    verify(api).deleteAgency(7L);
  }

  @Test
  void agencyAdminControllerShouldHaveCorrectHeaders() {
    var headers = new HttpHeaders();
    headers.add("header1", "header1");
    when(securityHeaderSupplier.getKeycloakAndCsrfHttpHeaders()).thenReturn(headers);
    AdminAgencyControllerApi api = new AdminAgencyControllerApi();
    api.setApiClient(new ApiClient());
    when(agencyAdminServiceApiControllerFactory.createControllerApi()).thenReturn(api);

    AdminAgencyControllerApi controllerApi =
        this.agencyAdminServiceApiControllerFactory.createControllerApi();
    ApiClient apiClient = controllerApi.getApiClient();
    agencyAdminService.addDefaultHeaders(apiClient);

    HttpHeaders defaultHeaders =
        (HttpHeaders) ReflectionTestUtils.getField(apiClient, "defaultHeaders");
    assertEquals("header1", defaultHeaders.get("header1").get(0));
  }

  @Test
  void countActiveAgenciesOfTenant_Should_askForTheTenantsUndeletedAgenciesAndReturnTheTotal() {
    when(securityHeaderSupplier.getKeycloakAndCsrfHttpHeaders()).thenReturn(new HttpHeaders());
    var api = mock(AdminAgencyControllerApi.class);
    when(api.getApiClient()).thenReturn(new ApiClient());
    when(agencyAdminServiceApiControllerFactory.createControllerApi()).thenReturn(api);
    when(api.searchAgencies(1, 1, null, null, true, 121L))
        .thenReturn(new AgencyAdminSearchResultDTO().total(3));

    assertEquals(3L, agencyAdminService.countActiveAgenciesOfTenant(121L));
  }

  @Test
  void countActiveAgenciesOfTenant_Should_fail_When_AgencyServiceSendsNoTotal() {
    when(securityHeaderSupplier.getKeycloakAndCsrfHttpHeaders()).thenReturn(new HttpHeaders());
    var api = mock(AdminAgencyControllerApi.class);
    when(api.getApiClient()).thenReturn(new ApiClient());
    when(agencyAdminServiceApiControllerFactory.createControllerApi()).thenReturn(api);
    when(api.searchAgencies(1, 1, null, null, true, 121L))
        .thenReturn(new AgencyAdminSearchResultDTO());

    assertThrows(
        IllegalStateException.class, () -> agencyAdminService.countActiveAgenciesOfTenant(121L));
  }
}
