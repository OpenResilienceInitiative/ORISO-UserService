package de.caritas.cob.userservice.api.service.adminlogs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AdminLogPlaceNamesTest {

  @Mock private AgencyService agencyService;
  @Mock private TenantService tenantService;

  @InjectMocks private AdminLogPlaceNames placeNames;

  @Test
  void resolve_Should_AskEachServiceOnceForAllIds() {
    when(agencyService.getAgenciesWithoutCaching(anyList()))
        .thenReturn(List.of(agency(7L, "Beratung Nord"), agency(9L, "Beratung Süd")));
    when(tenantService.getRestrictedTenantData(anySet()))
        .thenReturn(List.of(tenant(4L, "Caritas Springfield")));

    var names = placeNames.resolve(Arrays.asList(4L, 4L, null), Arrays.asList(7L, 9L, 7L, null));

    assertThat(names.tenantName(4L)).isEqualTo("Caritas Springfield");
    assertThat(names.agencyName(7L)).isEqualTo("Beratung Nord");
    assertThat(names.agencyName(9L)).isEqualTo("Beratung Süd");
    assertThat(names.agencyName(null)).isNull();
    verify(agencyService, times(1)).getAgenciesWithoutCaching(anyList());
    verify(tenantService, times(1)).getRestrictedTenantData(Set.of(4L));
  }

  @Test
  void resolve_Should_AskInBatchesOfAHundred_When_ManyAgencies() {
    when(agencyService.getAgenciesWithoutCaching(anyList())).thenReturn(List.of());
    List<Long> ids = new ArrayList<>(LongStream.rangeClosed(1, 150).boxed().toList());

    placeNames.resolve(List.of(), ids);

    verify(agencyService, times(2)).getAgenciesWithoutCaching(anyList());
  }

  @Test
  void resolve_Should_LookUpNothing_When_NoIds() {
    org.mockito.Mockito.lenient().when(tenantService.isMultitenancyEnabled()).thenReturn(true);
    var names = placeNames.resolve(List.of(), List.of());

    assertThat(names.tenantName(4L)).isNull();
    verifyNoInteractions(agencyService);
    verify(tenantService, never()).getRestrictedTenantData(anySet());
  }

  @Test
  void resolve_Should_LeaveNameEmpty_When_AgencyIsUnknown() {
    when(agencyService.getAgenciesWithoutCaching(anyList())).thenReturn(List.of());

    var names = placeNames.resolve(List.of(), List.of(7L));

    assertThat(names.agencyName(7L)).isNull();
  }

  @Test
  void resolve_Should_LeaveNamesEmpty_When_AgencyServiceFails() {
    // Rows are the audit data, names are cosmetic: a failing lookup never hides the log.
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenThrow(new IllegalStateException("agency service down"));
    when(tenantService.getRestrictedTenantData(anySet()))
        .thenReturn(List.of(tenant(4L, "Caritas Springfield")));

    var names = placeNames.resolve(List.of(4L), List.of(7L));

    assertThat(names.agencyName(7L)).isNull();
    assertThat(names.tenantName(4L)).isEqualTo("Caritas Springfield");
  }

  @Test
  void resolve_Should_KeepTheBatchesThatWorked_When_OneAgencyBatchFails() {
    List<Long> ids = new ArrayList<>(LongStream.rangeClosed(1, 150).boxed().toList());
    when(agencyService.getAgenciesWithoutCaching(anyList()))
        .thenThrow(new IllegalStateException("first batch fails"))
        .thenReturn(List.of(agency(120L, "Beratung 120")));

    var names = placeNames.resolve(List.of(), ids);

    assertThat(names.agencyName(120L)).isEqualTo("Beratung 120");
    assertThat(names.agencyName(1L)).isNull();
  }

  @Test
  void resolve_Should_IgnoreAnswersWithoutId() {
    when(agencyService.getAgenciesWithoutCaching(anyList()))
        .thenReturn(List.of(agency(null, "No id"), agency(7L, "Beratung Nord")));
    when(tenantService.getRestrictedTenantData(anySet()))
        .thenReturn(List.of(tenant(null, "No id"), tenant(4L, "Caritas Springfield")));

    var names = placeNames.resolve(List.of(4L), List.of(7L));

    assertThat(names.agencyName(7L)).isEqualTo("Beratung Nord");
    assertThat(names.tenantName(4L)).isEqualTo("Caritas Springfield");
  }

  @Test
  void resolve_Should_LeaveNamesEmpty_When_TenantServiceFails() {
    when(agencyService.getAgenciesWithoutCaching(anyList()))
        .thenReturn(List.of(agency(7L, "Beratung Nord")));
    when(tenantService.getRestrictedTenantData(anySet()))
        .thenThrow(new IllegalStateException("tenant service down"));

    var names = placeNames.resolve(List.of(4L), List.of(7L));

    assertThat(names.tenantName(4L)).isNull();
    assertThat(names.agencyName(7L)).isEqualTo("Beratung Nord");
  }

  @Test
  void resolve_Should_AttributeRowsWithoutTenantToTenantOne_When_Multitenant() {
    when(tenantService.isMultitenancyEnabled()).thenReturn(true);
    when(tenantService.getRestrictedTenantData(anySet()))
        .thenReturn(List.of(tenant(1L, "Caritas Eins")));

    var names = placeNames.resolve(Arrays.asList(null, 1L), List.of());

    assertThat(names.tenantIdOf(null)).isEqualTo(1L);
    assertThat(names.tenantIdOf(4L)).isEqualTo(4L);
    assertThat(names.tenantName(names.tenantIdOf(null))).isEqualTo("Caritas Eins");
    verify(tenantService).getRestrictedTenantData(Set.of(1L));
  }

  @Test
  void resolve_Should_LeaveRowsWithoutTenantAlone_When_SingleTenant() {
    when(tenantService.isMultitenancyEnabled()).thenReturn(false);

    var names = placeNames.resolve(Arrays.asList((Long) null), List.of());

    assertThat(names.tenantIdOf(null)).isNull();
    verify(tenantService, never()).getRestrictedTenantData(anySet());
  }

  private static AgencyDTO agency(Long id, String name) {
    AgencyDTO agency = new AgencyDTO();
    agency.setId(id);
    agency.setName(name);
    return agency;
  }

  private static RestrictedTenantDTO tenant(Long id, String name) {
    RestrictedTenantDTO tenant = new RestrictedTenantDTO();
    tenant.setId(id);
    tenant.setName(name);
    return tenant;
  }
}
