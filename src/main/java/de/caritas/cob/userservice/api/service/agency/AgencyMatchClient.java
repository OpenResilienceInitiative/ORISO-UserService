package de.caritas.cob.userservice.api.service.agency;

import de.caritas.cob.userservice.api.config.auth.RoutineTaskAuthentication;
import de.caritas.cob.userservice.api.config.auth.TaskPurpose;
import de.caritas.cob.userservice.api.port.out.IdentityAuthentication;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.service.httpheader.SecurityHeaderSupplier;
import de.caritas.cob.userservice.api.service.httpheader.TenantHeaderSupplier;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

/**
 * Asks AgencyService which centres fit a registration (ADR-040 decision 10, {@code POST
 * /internal/agencies/match}). The request carries answers of the advice seeker, so nothing of it is
 * logged.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgencyMatchClient {

  private static final Pattern POSTCODE = Pattern.compile("[0-9]{5}");

  public record MatchRequest(
      Long topicId,
      String postcode,
      Map<String, List<String>> answers,
      Map<String, Integer> questionVersions,
      Collection<Long> topicIds) {}

  private final @NonNull RestTemplate restTemplate;
  private final @NonNull SecurityHeaderSupplier securityHeaderSupplier;
  private final @NonNull TenantHeaderSupplier tenantHeaderSupplier;
  private final @NonNull IdentityAuthentication identityAuthentication;
  private final @NonNull IdentityClientConfig identityClientConfig;

  @Value("${agency.service.api.url}")
  private String agencyServiceApiUrl;

  /**
   * The ids of the fitting centres (also when AgencyService fell back to all candidates); empty
   * when AgencyService could not answer.
   */
  public Optional<Set<Long>> matchingAgencyIds(MatchRequest request, Long tenantId) {
    try {
      var token =
          RoutineTaskAuthentication.accessToken(
              TaskPurpose.AGENCY_MATCHING, identityClientConfig, identityAuthentication);
      var headers = securityHeaderSupplier.getKeycloakAndCsrfHttpHeaders(token);
      tenantHeaderSupplier.addTenantHeader(headers);
      headers.setContentType(MediaType.APPLICATION_JSON);
      var url = agencyServiceApiUrl.replaceAll("/+$", "") + "/internal/agencies/match";
      if (tenantId != null) {
        url += "?tenantId=" + tenantId;
      }
      var response =
          restTemplate.exchange(
              url, HttpMethod.POST, new HttpEntity<>(body(request), headers), Map.class);
      return Optional.ofNullable(response.getBody()).map(AgencyMatchClient::agencyIds);
    } catch (RuntimeException unavailable) {
      log.warn(
          "Centre matching unavailable, registration accepted unchecked: {}",
          unavailable.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  private static Map<String, Object> body(MatchRequest request) {
    var body = new LinkedHashMap<String, Object>();
    body.put("topicId", request.topicId());
    if (request.postcode() != null && POSTCODE.matcher(request.postcode()).matches()) {
      body.put("postcode", request.postcode());
    }
    body.put("answers", request.answers() == null ? Map.of() : request.answers());
    body.put(
        "questionVersions",
        request.questionVersions() == null ? Map.of() : request.questionVersions());
    body.put("topicIds", request.topicIds() == null ? List.of() : request.topicIds());
    return body;
  }

  private static Set<Long> agencyIds(Map<?, ?> response) {
    var ids = new HashSet<Long>();
    if (response.get("agencies") instanceof List<?> agencies) {
      agencies.forEach(
          agency -> {
            if (agency instanceof Map<?, ?> map && map.get("id") instanceof Number id) {
              ids.add(id.longValue());
            }
          });
    }
    return ids;
  }
}
