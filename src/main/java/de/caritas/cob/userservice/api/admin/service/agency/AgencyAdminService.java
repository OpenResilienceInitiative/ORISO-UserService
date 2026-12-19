package de.caritas.cob.userservice.api.admin.service.agency;

import de.caritas.cob.userservice.agencyadminserivce.generated.ApiClient;
import de.caritas.cob.userservice.agencyadminserivce.generated.web.AdminAgencyControllerApi;
import de.caritas.cob.userservice.agencyadminserivce.generated.web.model.AgencyAdminFullResponseDTO;
import de.caritas.cob.userservice.agencyadminserivce.generated.web.model.AgencyAdminResponseDTO;
import de.caritas.cob.userservice.agencyadminserivce.generated.web.model.Sort;
import de.caritas.cob.userservice.api.config.apiclient.AgencyAdminServiceApiControllerFactory;
import de.caritas.cob.userservice.api.service.httpheader.SecurityHeaderSupplier;
import de.caritas.cob.userservice.api.service.httpheader.TenantHeaderSupplier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;

/** Service to wrap admin api call for agencies. */
@Service
@RequiredArgsConstructor
public class AgencyAdminService {

  private static final int AGENCY_PAGE_SIZE = 100;

  private final @NonNull SecurityHeaderSupplier securityHeaderSupplier;
  private final @NonNull TenantHeaderSupplier tenantHeaderSupplier;

  private final @NonNull AgencyAdminServiceApiControllerFactory
      agencyAdminServiceApiControllerFactory;

  /**
   * Retrieves all agencies provided by agency service. Important hint: Depending on the amount of
   * existing agencies that call might need a few seconds to be performed.
   *
   * @return all existing agencies
   */
  public List<AgencyAdminResponseDTO> retrieveAllAgencies() {
    return new ArrayList<>(readAgencies(null, null).values());
  }

  /**
   * Counts the agencies of a Träger that are not deleted, as the calling admin sees them.
   * AgencyService applies the tenant filter in the query and narrows it to the caller's scope, so
   * one row is enough to read the total.
   *
   * @param tenantId the Träger
   * @return the number of agencies of the Träger that are not soft-deleted
   */
  public long countActiveAgenciesOfTenant(Long tenantId) {
    AdminAgencyControllerApi controllerApi =
        agencyAdminServiceApiControllerFactory.createControllerApi();
    addDefaultHeaders(controllerApi.getApiClient());
    var result = controllerApi.searchAgencies(1, 1, null, null, true, tenantId);
    if (result == null || result.getTotal() == null) {
      throw new IllegalStateException(
          "AgencyService returned no agency total for tenant " + tenantId);
    }
    return result.getTotal();
  }

  /**
   * Ids of the agencies of a Träger that are not deleted yet, read page by page before any is
   * marked, so marking cannot shift the pages (ORISO-Admin#1525).
   *
   * @param tenantId the Träger
   * @return ids of its agencies that are not soft-deleted
   */
  public List<Long> findActiveAgencyIdsOfTenant(Long tenantId) {
    return new ArrayList<>(readAgencies(true, tenantId).keySet());
  }

  // The admin search is one-based. A partial response must not be used for a report or cascade.
  private LinkedHashMap<Long, AgencyAdminResponseDTO> readAgencies(
      Boolean activeOnly, Long tenantId) {
    var api = agencyAdminServiceApiControllerFactory.createControllerApi();
    addDefaultHeaders(api.getApiClient());
    var agencies = new LinkedHashMap<Long, AgencyAdminResponseDTO>();
    // Do not rely on the provider default while the services are rolled out independently.
    var byId = new Sort().field(Sort.FieldEnum.ID).order(Sort.OrderEnum.ASC);
    Integer total = null;
    for (int page = 1; ; page++) {
      var result = api.searchAgencies(page, AGENCY_PAGE_SIZE, null, byId, activeOnly, tenantId);
      if (result == null || result.getEmbedded() == null) {
        throw new IllegalStateException("AgencyService returned no agency page");
      }
      if (total != null && !total.equals(result.getTotal())) {
        throw new IllegalStateException("The agency total changed during the search");
      }
      total = result.getTotal();
      for (AgencyAdminFullResponseDTO row : result.getEmbedded()) {
        var agency = row == null ? null : row.getEmbedded();
        if (agency == null
            || agency.getId() == null
            || agencies.putIfAbsent(agency.getId(), agency) != null) {
          throw new IllegalStateException(
              "AgencyService returned an incomplete or repeated agency");
        }
      }
      if (total != null && agencies.size() == total) {
        return agencies;
      }
      if (result.getEmbedded().size() < AGENCY_PAGE_SIZE) {
        if (total != null) {
          throw new IllegalStateException("Agency pages do not match the reported total");
        }
        return agencies;
      }
      if (total != null && agencies.size() > total) {
        throw new IllegalStateException("Agency pages exceed the reported total");
      }
    }
  }

  /**
   * Marks one agency for deletion in AgencyService, as the calling admin. AgencyService refuses an
   * agency that still has counsellors, so the Träger deletion marks those first.
   *
   * @param agencyId the agency
   */
  public void markAgencyForDeletion(Long agencyId) {
    AdminAgencyControllerApi controllerApi =
        agencyAdminServiceApiControllerFactory.createControllerApi();
    addDefaultHeaders(controllerApi.getApiClient());
    controllerApi.deleteAgency(agencyId);
  }

  public void addDefaultHeaders(ApiClient apiClient) {
    HttpHeaders headers = this.securityHeaderSupplier.getKeycloakAndCsrfHttpHeaders();
    tenantHeaderSupplier.addTenantHeader(headers);
    headers.forEach((key, value) -> apiClient.addDefaultHeader(key, value.iterator().next()));
  }
}
