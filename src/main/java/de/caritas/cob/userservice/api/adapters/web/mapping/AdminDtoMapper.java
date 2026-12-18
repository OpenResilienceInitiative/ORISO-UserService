package de.caritas.cob.userservice.api.adapters.web.mapping;

import static org.springframework.hateoas.server.mvc.WebMvcLinkBuilder.methodOn;

import de.caritas.cob.userservice.api.adapters.web.controller.StatisticsReaderController;
import de.caritas.cob.userservice.api.adapters.web.controller.UserAdminController;
import de.caritas.cob.userservice.api.adapters.web.dto.AdminDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AdminLinks;
import de.caritas.cob.userservice.api.adapters.web.dto.AdminResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AdminSearchResultDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyAdminResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.HalLink;
import de.caritas.cob.userservice.api.adapters.web.dto.HalLink.MethodEnum;
import de.caritas.cob.userservice.api.adapters.web.dto.PaginationLinks;
import de.caritas.cob.userservice.api.admin.service.admin.AccountLoginStatusService;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.port.out.SearchFilter;
import de.caritas.cob.userservice.generated.api.adapters.web.controller.UseradminApi;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;

@Service
@RequiredArgsConstructor
@Slf4j
public class AdminDtoMapper implements DtoMapperUtils {

  private final @NonNull TenantService tenantService;
  private final AccountLoginStatusService accountLoginStatusService;

  @Value("${multitenancy.enabled}")
  private boolean multiTenancyEnabled;

  public AdminSearchResultDTO adminSearchResultOf(
      Map<String, Object> resultMap,
      String query,
      Integer page,
      Integer perPage,
      String field,
      String order) {
    return adminSearchResultOf(resultMap, query, page, perPage, field, order, SearchFilter.NONE);
  }

  public AdminSearchResultDTO adminSearchResultOf(
      Map<String, Object> resultMap,
      String query,
      Integer page,
      Integer perPage,
      String field,
      String order,
      SearchFilter filter) {
    return adminSearchResultOf(
        resultMap, query, page, perPage, field, order, filter, Admin.AdminType.AGENCY);
  }

  public AdminSearchResultDTO adminSearchResultOf(
      Map<String, Object> resultMap,
      String query,
      Integer page,
      Integer perPage,
      String field,
      String order,
      SearchFilter filter,
      Admin.AdminType adminType) {
    var admins = new ArrayList<AdminResponseDTO>();

    var adminMaps = (List<Map<String, Object>>) resultMap.get("admins");
    var activeById =
        accountLoginStatusService.activeByIds(
            adminMaps.stream().map(adminMap -> (String) adminMap.get("id")).toList());
    adminMaps.forEach(
        adminMap -> {
          var response = new AdminResponseDTO();
          response.setEmbedded(adminDtoOf(adminMap, activeById.get((String) adminMap.get("id"))));
          response.setLinks(consultantLinksOf(adminMap));
          admins.add(response);
        });

    var result = new AdminSearchResultDTO();
    result.setTotal((Integer) resultMap.get("totalElements"));
    result.setEmbedded(admins);

    var pagination =
        new PaginationLinks()
            .self(pageLinkOf(query, page, perPage, field, order, filter, adminType));
    if (!(boolean) resultMap.get("isFirstPage")) {
      pagination.previous(pageLinkOf(query, page - 1, perPage, field, order, filter, adminType));
    }
    if (!(boolean) resultMap.get("isLastPage")) {
      pagination.next(pageLinkOf(query, page + 1, perPage, field, order, filter, adminType));
    }
    result.setLinks(pagination);

    return result;
  }

  public AdminLinks consultantLinksOf(Map<String, Object> adminMap) {
    var id = (String) adminMap.get("id");
    var type = (Admin.AdminType) adminMap.get("type");

    return new AdminLinks()
        .self(adminLinkOf(id, MethodEnum.GET, type))
        .update(adminLinkOf(id, MethodEnum.PUT, type))
        .delete(adminLinkOf(id, MethodEnum.DELETE, type))
        .agencies(adminAgencyLinkOf(id, MethodEnum.GET))
        .addAgency(adminAgencyLinkOf(id, MethodEnum.POST));
  }

  public HalLink adminAgencyLinkOf(String id, MethodEnum method) {
    var userAdminApi = methodOn(UseradminApi.class);
    HttpEntity<?> httpEntity;
    if (method == MethodEnum.POST) {
      httpEntity = userAdminApi.createAdminAgencyRelation(id, null);
    } else {
      httpEntity = userAdminApi.getAdminAgencies(id);
    }

    return halLinkOf(httpEntity, method);
  }

  private HalLink pageLinkOf(
      String query,
      int page,
      int perPage,
      String field,
      String order,
      SearchFilter filter,
      Admin.AdminType adminType) {
    var controller = methodOn(UserAdminController.class);
    var httpEntity =
        switch (adminType) {
          case TENANT ->
              controller.searchTenantAdmins(query, page, perPage, field, order, filter.tenantId());
          case AGENCY ->
              controller.searchAgencyAdmins(
                  query, page, perPage, field, order, filter.tenantId(), filter.agencyIds());
          case STATISTICS ->
              methodOn(StatisticsReaderController.class).search(query, page, perPage, field, order);
          default ->
              throw new IllegalArgumentException("unsupported admin search type: " + adminType);
        };

    return expandedHalLinkOf(httpEntity, MethodEnum.GET);
  }

  public HalLink adminLinkOf(String id, MethodEnum method) {
    return adminLinkOf(id, method, Admin.AdminType.AGENCY);
  }

  /**
   * Links to the endpoints of the admin's own kind (#1481): the agency-admin endpoints only serve
   * agency admins, so a Träger admin's or statistics reader's delete link must not point there.
   */
  public HalLink adminLinkOf(String id, MethodEnum method, Admin.AdminType type) {
    var userAdminApi = methodOn(UseradminApi.class);
    HttpEntity<?> httpEntity;
    if (type == Admin.AdminType.TENANT) {
      httpEntity =
          switch (method) {
            case PUT -> userAdminApi.updateTenantAdmin(id, null);
            case DELETE -> userAdminApi.deleteTenantAdmin(id);
            default -> userAdminApi.getTenantAdmin(id);
          };
    } else if (type == Admin.AdminType.STATISTICS) {
      var statisticsReaders = methodOn(StatisticsReaderController.class);
      httpEntity =
          switch (method) {
            case PUT -> statisticsReaders.update(id, null);
            case DELETE -> statisticsReaders.delete(id);
            default -> statisticsReaders.find(id);
          };
    } else {
      httpEntity =
          switch (method) {
            case PUT -> userAdminApi.updateAgencyAdmin(id, null);
            case DELETE -> userAdminApi.deleteAgencyAdmin(id);
            default -> userAdminApi.getAgencyAdmin(id);
          };
    }

    return halLinkOf(httpEntity, method);
  }

  private AdminDTO adminDtoOf(Map<String, Object> adminUserMap, Boolean active) {
    var adminDTO = new AdminDTO();
    adminDTO.setId((String) adminUserMap.get("id"));
    adminDTO.setActive(active);
    adminDTO.setEmail((String) adminUserMap.get("email"));
    adminDTO.setFirstname((String) adminUserMap.get("firstName"));
    adminDTO.setLastname((String) adminUserMap.get("lastName"));
    adminDTO.setUsername((String) adminUserMap.get("username"));
    adminDTO.setCreateDate((String) adminUserMap.get("createdAt"));
    adminDTO.setUpdateDate((String) adminUserMap.get("updatedAt"));
    // publicName was dead scaffolding hardcoded to null (#996). Admin accounts have no
    // separate display name, so their public name is the full name.
    adminDTO.setPublicName(
        fullNameOf(
            (String) adminUserMap.get("firstName"),
            (String) adminUserMap.get("lastName"),
            (String) adminUserMap.get("username")));
    adminDTO.setRoleInOrg(roleInOrgOf((Admin.AdminType) adminUserMap.get("type")));
    adminDTO.setVacated(false);
    adminDTO.setAdminRights(true);
    adminDTO.setHasOtherIdentity(Boolean.TRUE.equals(adminUserMap.get("hasOtherIdentity")));

    enrichResponseWithTenantInformation(adminUserMap, adminDTO);

    var agencies = new ArrayList<AgencyAdminResponseDTO>();
    var agencyMaps = (ArrayList<Map<String, Object>>) adminUserMap.get("agencies");
    agencyMaps.forEach(
        agencyMap -> {
          var agency = new AgencyAdminResponseDTO();
          agency.setId((Long) agencyMap.get("id"));
          agency.setName((String) agencyMap.get("name"));
          agency.setPostcode((String) agencyMap.get("postcode"));
          agency.setCity((String) agencyMap.get("city"));
          agency.setDescription((String) agencyMap.get("description"));
          agency.setTeamAgency((Boolean) agencyMap.get("isTeamAgency"));
          agency.setOffline((Boolean) agencyMap.get("isOffline"));
          agency.setConsultingType((Integer) agencyMap.get("consultingType"));
          agencies.add(agency);
        });
    adminDTO.setAgencies(agencies);

    return adminDTO;
  }

  private String fullNameOf(String firstName, String lastName, String usernameFallback) {
    var fullName =
        ((firstName == null ? "" : firstName.trim())
                + " "
                + (lastName == null ? "" : lastName.trim()))
            .trim();
    return fullName.isBlank() ? usernameFallback : fullName;
  }

  private void enrichResponseWithTenantInformation(
      Map<String, Object> adminUserMap, AdminDTO adminDTO) {
    Long tenantId = (Long) adminUserMap.get("tenantId");
    adminDTO.setTenantId(String.valueOf(tenantId));
    if (tenantId != null && !tenantId.equals(0L) && multiTenancyEnabled) {
      enrichWithTenantSubdomainAndName(adminDTO, tenantId);
    }
  }

  private void enrichWithTenantSubdomainAndName(AdminDTO adminDTO, Long tenantId) {
    try {
      RestrictedTenantDTO restrictedTenantData = tenantService.getRestrictedTenantData(tenantId);
      adminDTO.setTenantSubdomain(restrictedTenantData.getSubdomain());
      adminDTO.setTenantName(restrictedTenantData.getName());
    } catch (HttpClientErrorException exception) {
      if (HttpStatus.NOT_FOUND.equals(exception.getStatusCode())) {
        log.warn("Tenant data not found while mapping admin response for tenantId {}", tenantId);
        return;
      }
      throw exception;
    }
  }

  private String roleInOrgOf(Admin.AdminType adminType) {
    if (adminType == null) {
      return null;
    }
    switch (adminType) {
      case SUPER:
        return "Platform Admin";
      case TENANT:
        return "Tenant Admin";
      case AGENCY:
        return "Agency Admin";
      case SUPPORT:
        return "Support Admin";
      default:
        return null;
    }
  }
}
