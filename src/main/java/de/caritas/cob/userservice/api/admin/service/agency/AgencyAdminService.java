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
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;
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
    return readAgencies(null, null);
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
    return readAgencies(true, tenantId).stream().map(AgencyAdminResponseDTO::getId).toList();
  }

  // One-based offset pages give no snapshot. Re-read the previous last id to detect
  // a shifted boundary even when the total remains unchanged.
  private List<AgencyAdminResponseDTO> readAgencies(Boolean activeOnly, Long tenantId) {
    var api = agencyAdminServiceApiControllerFactory.createControllerApi();
    addDefaultHeaders(api.getApiClient());
    var agencies = new ArrayList<AgencyAdminResponseDTO>();
    var byId = new Sort().field(Sort.FieldEnum.ID).order(Sort.OrderEnum.ASC);
    Integer total = null;
    while (true) {
      int size = pageSize(agencies.size());
      int page = agencies.size() / size + 1;
      int overlap = agencies.size() % size;
      var result = api.searchAgencies(page, size, null, byId, activeOnly, tenantId);
      if (result == null || result.getEmbedded() == null) {
        throw new IllegalStateException("AgencyService returned no agency page");
      }
      if (!agencies.isEmpty() && !Objects.equals(total, result.getTotal())) {
        throw new IllegalStateException("The agency total changed during the search");
      }
      total = result.getTotal();
      var rows = result.getEmbedded();
      appendPage(agencies, rows, overlap, size);
      if (rows.size() < size || (total != null && agencies.size() >= total)) {
        if (total != null && agencies.size() != total) {
          throw new IllegalStateException("Agency pages do not match the reported total");
        }
        return agencies;
      }
    }
  }

  // With n rows already read, the page at floor(n / size) starts n % size rows before the
  // boundary. Choose the bounded size with the most new rows and at least one shared id.
  private static int pageSize(int count) {
    if (count == 0) {
      return AGENCY_PAGE_SIZE;
    }
    return IntStream.rangeClosed(2, AGENCY_PAGE_SIZE)
        .filter(size -> count % size != 0)
        .boxed()
        .max(Comparator.comparingInt(size -> size - count % size))
        .orElseThrow();
  }

  private static void appendPage(
      List<AgencyAdminResponseDTO> agencies,
      List<AgencyAdminFullResponseDTO> rows,
      int overlap,
      int size) {
    if (rows.size() > size || rows.size() < overlap) {
      throw new IllegalStateException("AgencyService returned an invalid page size");
    }
    int start = agencies.size() - overlap;
    for (int i = 0; i < rows.size(); i++) {
      var row = rows.get(i);
      var agency = row == null ? null : row.getEmbedded();
      if (agency == null || agency.getId() == null) {
        throw new IllegalStateException("AgencyService returned an incomplete agency");
      }
      if (i < overlap) {
        if (!agency.getId().equals(agencies.get(start + i).getId())) {
          throw new IllegalStateException("Agency page boundary changed during the search");
        }
      } else {
        if (!agencies.isEmpty() && agency.getId() <= agencies.getLast().getId()) {
          throw new IllegalStateException("AgencyService returned unordered or repeated agencies");
        }
        agencies.add(agency);
      }
    }
  }

  /**
   * Marks one agency for deletion in AgencyService, as the calling admin. AgencyService then has
   * what belongs to the agency marked here (ORISO-Admin#1524) and says whether all of it was.
   *
   * @param agencyId the agency
   * @throws AgencyDeletionIncompleteException when the agency is marked but something that belongs
   *     to it is not
   */
  public void markAgencyForDeletion(Long agencyId) {
    AdminAgencyControllerApi controllerApi =
        agencyAdminServiceApiControllerFactory.createControllerApi();
    addDefaultHeaders(controllerApi.getApiClient());
    var result = controllerApi.deleteAgency(agencyId);
    if (result == null || !Boolean.TRUE.equals(result.getComplete())) {
      throw new AgencyDeletionIncompleteException(agencyId);
    }
  }

  public void addDefaultHeaders(ApiClient apiClient) {
    HttpHeaders headers = this.securityHeaderSupplier.getKeycloakAndCsrfHttpHeaders();
    tenantHeaderSupplier.addTenantHeader(headers);
    headers.forEach((key, value) -> apiClient.addDefaultHeader(key, value.iterator().next()));
  }
}
