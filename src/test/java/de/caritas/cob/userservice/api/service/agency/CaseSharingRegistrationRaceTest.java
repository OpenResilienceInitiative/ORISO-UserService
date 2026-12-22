package de.caritas.cob.userservice.api.service.agency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.agencyserivce.generated.ApiClient;
import de.caritas.cob.userservice.agencyserivce.generated.web.AgencyControllerApi;
import de.caritas.cob.userservice.agencyserivce.generated.web.model.AgencyCaseSharingPolicy;
import de.caritas.cob.userservice.agencyserivce.generated.web.model.AgencyCaseSharingPolicy.ValueEnum;
import de.caritas.cob.userservice.agencyserivce.generated.web.model.AgencyResponseDTO;
import de.caritas.cob.userservice.agencyserivce.generated.web.model.Settings;
import de.caritas.cob.userservice.api.config.apiclient.AgencyServiceApiControllerFactory;
import de.caritas.cob.userservice.api.model.CaseSharingModel;
import de.caritas.cob.userservice.api.service.httpheader.SecurityHeaderSupplier;
import de.caritas.cob.userservice.api.service.httpheader.TenantHeaderSupplier;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpHeaders;

/**
 * #1797: a centre change that AgencyService commits while a registration runs. The registration
 * reads the centre before the change; every later read answers with the changed centre.
 */
class CaseSharingRegistrationRaceTest {

  private static final Long CENTRE = 5L;
  private static final Long TENANT = 7L;

  private final AgencyControllerApi api = mock(AgencyControllerApi.class);
  private AgencyService agencies;
  private CaseSharingGate gate;

  @BeforeEach
  void setUp() {
    var factory = mock(AgencyServiceApiControllerFactory.class);
    var security = mock(SecurityHeaderSupplier.class);
    var tenant = mock(TenantHeaderSupplier.class);
    when(factory.createControllerApi()).thenReturn(api);
    when(api.getApiClient()).thenReturn(new ApiClient());
    when(security.getOptionalKeycloakAndCsrfHttpHeaders()).thenReturn(new HttpHeaders());
    agencies = new AgencyService(security, tenant, factory, mock(CacheManager.class));
    gate = new CaseSharingGate(new EffectiveAgencySettingsLookup(factory, security, tenant));
  }

  @Test
  void aSwitchToTeamDuringTheRegistrationKeepsTheHandoverModelTheCaseStartedWith() {
    assertThat(
            modelWhenTheCentreChangesMidway(
                centre(false, ValueEnum.CASE_HANDOVER), centre(true, ValueEnum.TEAM_COUNSELLING)))
        .isEqualTo(CaseSharingModel.CASE_HANDOVER);
  }

  @Test
  void aSwitchBackToDefaultDuringTheRegistrationKeepsTheTeamCase() {
    assertThat(
            modelWhenTheCentreChangesMidway(
                centre(true, ValueEnum.TEAM_COUNSELLING), centre(false, ValueEnum.CASE_HANDOVER)))
        .isEqualTo(CaseSharingModel.TEAM_COUNSELLING);
  }

  @Test
  void aSettingChangeDuringTheRegistrationKeepsTheEarlierSettingInBothDirections() {
    assertThat(
            modelWhenTheCentreChangesMidway(
                centre(false, ValueEnum.CASE_HANDOVER), centre(false, ValueEnum.NONE)))
        .isEqualTo(CaseSharingModel.CASE_HANDOVER);
    assertThat(
            modelWhenTheCentreChangesMidway(
                centre(false, ValueEnum.NONE), centre(false, ValueEnum.CASE_HANDOVER)))
        .isEqualTo(CaseSharingModel.NONE);
  }

  @Test
  void aCentreServedWithoutAModelIsStillReadSeparately() {
    when(api.getAgenciesByIds(any()))
        .thenReturn(
            List.of(
                new AgencyResponseDTO()
                    .id(CENTRE)
                    .tenantId(TENANT)
                    .teamAgency(false)
                    .settings(new Settings())));

    var agency = agencies.getAgencyWithoutCaching(CENTRE);

    assertThat(agency.getCaseSharingModel()).isNull();
    assertThat(gate.modelForNewCase(agency, TENANT, false))
        .isEqualTo(CaseSharingModel.CASE_HANDOVER);
    verify(api, times(2)).getAgenciesByIds(any());
  }

  @Test
  void aCentreOfAnotherTenantNeverGivesItsModel() {
    when(api.getAgenciesByIds(any())).thenReturn(List.of(centre(false, ValueEnum.CASE_HANDOVER)));

    var agency = agencies.getAgencyWithoutCaching(CENTRE);

    assertThat(gate.modelForNewCase(agency, 99L, false)).isEqualTo(CaseSharingModel.NONE);
  }

  private CaseSharingModel modelWhenTheCentreChangesMidway(
      AgencyResponseDTO before, AgencyResponseDTO after) {
    when(api.getAgenciesByIds(any())).thenReturn(List.of(before)).thenReturn(List.of(after));
    var agency = agencies.getAgencyWithoutCaching(CENTRE);
    return gate.modelForNewCase(agency, TENANT, agency.getTeamAgency());
  }

  private static AgencyResponseDTO centre(boolean team, ValueEnum model) {
    return new AgencyResponseDTO()
        .id(CENTRE)
        .tenantId(TENANT)
        .teamAgency(team)
        .settings(new Settings().caseSharing(new AgencyCaseSharingPolicy().value(model)));
  }
}
