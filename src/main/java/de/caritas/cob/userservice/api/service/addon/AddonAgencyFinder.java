package de.caritas.cob.userservice.api.service.addon;

import de.caritas.cob.userservice.agencyadminserivce.generated.web.model.AgencyAdminResponseDTO.CounsellingRelationsEnum;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.config.apiclient.AgencyAdminServiceApiControllerFactory;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery.AgencyFilter;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery.Registration;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.api.service.httpheader.SecurityHeaderSupplier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

/**
 * Topics and agencies by what AgencyService and TopicService know of them, for the audience of an
 * add-on. A failed lookup fails the query: leaving the criterion out would answer too wide.
 */
@Component
@RequiredArgsConstructor
class AddonAgencyFinder {

  /** Ids travel in the path of the request. */
  private static final int AGENCIES_PER_REQUEST = 50;

  private final @NonNull TopicService topicService;
  private final @NonNull AgencyService agencyService;
  private final @NonNull SecurityHeaderSupplier securityHeaderSupplier;
  private final @NonNull AgencyAdminServiceApiControllerFactory agencyAdminApiFactory;

  /** Ids of the tenant's topics with one of these names; empty for unknown names. */
  Set<Long> topicIds(Long tenantId, List<String> names) {
    var wanted = lowerCase(names);
    return topicService.getTopicNamesForTenant(tenantId).entrySet().stream()
        .filter(topic -> topic.getValue() != null && topic.getValue().getName() != null)
        .filter(topic -> wanted.contains(lowerCase(topic.getValue().getName())))
        .map(Map.Entry::getKey)
        .collect(Collectors.toSet());
  }

  /** Those of the candidates that belong to the tenant and fit the filter. */
  List<Long> matching(Long tenantId, List<Long> candidates, AgencyFilter filter) {
    var topicIds =
        Registration.isEmpty(filter.topics()) ? null : topicIds(tenantId, filter.topics());
    var agencies = new ArrayList<AgencyDTO>();
    for (int from = 0; from < candidates.size(); from += AGENCIES_PER_REQUEST) {
      var part = candidates.subList(from, Math.min(from + AGENCIES_PER_REQUEST, candidates.size()));
      agencies.addAll(agencyService.getPublicAgenciesForTenant(tenantId, part));
    }
    return agencies.stream()
        .filter(agency -> topicIds == null || offersOneOf(agency, topicIds))
        .filter(agency -> isIn(agency.getPostcode(), filter.postcodes()))
        .map(AgencyDTO::getId)
        .filter(id -> Registration.isEmpty(filter.relations()) || counsels(id, filter.relations()))
        .toList();
  }

  private static boolean offersOneOf(AgencyDTO agency, Collection<Long> topicIds) {
    return agency.getTopicIds() != null
        && agency.getTopicIds().stream().anyMatch(topicIds::contains);
  }

  private static boolean isIn(String postcode, List<String> prefixes) {
    return Registration.isEmpty(prefixes)
        || (postcode != null && prefixes.stream().anyMatch(postcode::startsWith));
  }

  /** Only the admin view of a single agency carries this, readable with the technical user. */
  private boolean counsels(Long agencyId, List<String> relations) {
    var api = agencyAdminApiFactory.createControllerApi();
    securityHeaderSupplier
        .getKeycloakAndCsrfHttpHeaders()
        .forEach((key, value) -> api.getApiClient().addDefaultHeader(key, value.getFirst()));
    try {
      var answer = api.getAgency(agencyId);
      var agency = answer == null ? null : answer.getEmbedded();
      return agency != null
          && agency.getCounsellingRelations() != null
          && agency.getCounsellingRelations().stream()
              .map(CounsellingRelationsEnum::getValue)
              .anyMatch(relation -> relations.stream().anyMatch(relation::equalsIgnoreCase));
    } catch (HttpClientErrorException.NotFound deletedMeanwhile) {
      return false;
    }
  }

  static String lowerCase(String value) {
    return value.strip().toLowerCase(Locale.ROOT);
  }

  static List<String> lowerCase(List<String> values) {
    return values.stream().map(AddonAgencyFinder::lowerCase).toList();
  }
}
