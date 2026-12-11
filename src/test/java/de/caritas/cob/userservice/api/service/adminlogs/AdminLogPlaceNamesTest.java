package de.caritas.cob.userservice.api.service.adminlogs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anySet;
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
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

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
  void resolve_Should_CallNothing_When_NoIds() {
    var names = placeNames.resolve(List.of(), List.of());

    assertThat(names.tenantName(4L)).isNull();
    verifyNoInteractions(agencyService, tenantService);
  }

  @Test
  void resolve_Should_LeaveNameEmpty_When_AgencyIsUnknown() {
    when(agencyService.getAgenciesWithoutCaching(anyList())).thenReturn(List.of());

    var names = placeNames.resolve(List.of(), List.of(7L));

    assertThat(names.agencyName(7L)).isNull();
  }

  @Test
  void resolve_Should_AnswerBadGateway_When_AServiceFails() {
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenThrow(new IllegalStateException("agency service down"));

    assertThatThrownBy(() -> placeNames.resolve(List.of(), List.of(7L)))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.BAD_GATEWAY);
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
