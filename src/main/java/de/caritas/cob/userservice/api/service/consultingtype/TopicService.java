package de.caritas.cob.userservice.api.service.consultingtype;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import de.caritas.cob.userservice.api.config.CacheManagerConfig;
import de.caritas.cob.userservice.api.config.apiclient.TopicServiceApiControllerFactory;
import de.caritas.cob.userservice.api.service.httpheader.SecurityHeaderSupplier;
import de.caritas.cob.userservice.api.service.httpheader.TenantHeaderSupplier;
import de.caritas.cob.userservice.topicservice.generated.ApiClient;
import de.caritas.cob.userservice.topicservice.generated.web.TopicControllerApi;
import de.caritas.cob.userservice.topicservice.generated.web.model.TopicDTO;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Service
@RequiredArgsConstructor
@Slf4j
public class TopicService {

  private final @NonNull TopicServiceApiControllerFactory topicServiceApiControllerFactory;
  private final @NonNull SecurityHeaderSupplier securityHeaderSupplier;
  private final @NonNull TenantHeaderSupplier tenantHeaderSupplier;

  @Cacheable(cacheNames = CacheManagerConfig.TOPICS_CACHE)
  public List<TopicDTO> getAllTopics() {
    log.info("Calling topic service to get all topics");
    TopicControllerApi controllerApi = topicServiceApiControllerFactory.createControllerApi();
    addDefaultHeaders(controllerApi.getApiClient());
    return controllerApi.getAllTopics();
  }

  public List<TopicDTO> getAllActiveTopics() {
    // Public endpoints needs to be called without Authentication header as not to cause a 401 error
    TopicControllerApi controllerApi = topicServiceApiControllerFactory.createControllerApi();
    addTenantHeaders(controllerApi.getApiClient());
    controllerApi
        .getApiClient()
        .addDefaultHeader(HttpHeaders.COOKIE, "lang=" + publicTopicLanguage());
    log.info("Calling topic service to get all active topics");
    return controllerApi.getAllActiveTopics();
  }

  /** The active topics with their names in {@code language} (de or en). */
  public List<TopicDTO> getActiveTopicsIn(String language) {
    TopicControllerApi controllerApi = topicServiceApiControllerFactory.createControllerApi();
    addTenantHeaders(controllerApi.getApiClient());
    controllerApi.getApiClient().addDefaultHeader(HttpHeaders.COOKIE, "lang=" + language);
    var topics = controllerApi.getAllActiveTopics();
    return topics == null ? List.of() : topics;
  }

  /** Topics for a management tenant already checked by the caller. */
  public List<TopicDTO> getActiveTopicsForTenant(Long tenantId) {
    var controller = topicServiceApiControllerFactory.createScopedControllerApi();
    controller.getApiClient().addDefaultHeader("tenantId", tenantId.toString());
    controller.getApiClient().addDefaultHeader(HttpHeaders.COOKIE, "lang=" + publicTopicLanguage());
    var topics = controller.getAllActiveTopics();
    return topics == null ? List.of() : topics;
  }

  /** Existing links may refer to inactive topics. Do not use the unscoped topic cache. */
  public Map<Long, TopicDTO> getTopicNamesForTenant(Long tenantId) {
    var controller = topicServiceApiControllerFactory.createScopedControllerApi();
    var headers = securityHeaderSupplier.getKeycloakAndCsrfHttpHeaders();
    headers.set("tenantId", tenantId.toString());
    headers.set(HttpHeaders.COOKIE, "lang=" + publicTopicLanguage());
    headers.forEach(
        (key, value) -> controller.getApiClient().addDefaultHeader(key, value.getFirst()));
    var topics = controller.getAllTopics();
    return topics == null ? Map.of() : getAllTopicsMap(topics);
  }

  /**
   * Look up a single topic by id. Resolution is done against the tenant-scoped active-topics map
   * (the topic service already filters by the current tenant header), so a topic that does not
   * belong to the caller's tenant is indistinguishable from one that does not exist — both result
   * in {@code null}. Callers should translate that into a {@code 404} for security reasons.
   *
   * @return the topic, or {@code null} if no topic with that id exists in the caller's tenant
   */
  public TopicDTO getTopicById(Long topicId) {
    if (topicId == null) {
      return null;
    }
    return getAllActiveTopicsMap().get(topicId);
  }

  /** The public topic service selects translated names from its allowlisted lang cookie. */
  private String publicTopicLanguage() {
    var attributes = RequestContextHolder.getRequestAttributes();
    if (!(attributes instanceof ServletRequestAttributes servlet)) {
      return "de";
    }
    var acceptLanguage = servlet.getRequest().getHeader(HttpHeaders.ACCEPT_LANGUAGE);
    if (acceptLanguage == null || acceptLanguage.isBlank()) {
      return "de";
    }
    var headers = new HttpHeaders();
    headers.set(HttpHeaders.ACCEPT_LANGUAGE, acceptLanguage);
    try {
      return headers.getAcceptLanguage().stream()
          .filter(range -> range.getWeight() > 0)
          .map(range -> Locale.forLanguageTag(range.getRange()).getLanguage())
          .filter(language -> "en".equals(language) || "de".equals(language))
          .findFirst()
          .orElse("de");
    } catch (IllegalArgumentException ignored) {
      return "de";
    }
  }

  private void addTenantHeaders(ApiClient apiClient) {
    var headers = new HttpHeaders();
    tenantHeaderSupplier.addTenantHeader(headers);
    headers.forEach((key, value) -> apiClient.addDefaultHeader(key, value.iterator().next()));
  }

  private void addDefaultHeaders(ApiClient apiClient) {
    var headers = this.securityHeaderSupplier.getKeycloakAndCsrfHttpHeaders();
    tenantHeaderSupplier.addTenantHeader(headers);
    headers.forEach((key, value) -> apiClient.addDefaultHeader(key, value.iterator().next()));
  }

  @Cacheable(cacheNames = CacheManagerConfig.TOPICS_CACHE)
  public Map<Long, TopicDTO> getAllTopicsMap() {
    var allTopics = this.getAllTopics();
    return allTopics == null || allTopics.isEmpty()
        ? Maps.newHashMap()
        : getAllTopicsMap(allTopics);
  }

  public Map<Long, TopicDTO> getAllActiveTopicsMap() {
    var allTopics = this.getAllActiveTopics();
    return allTopics.isEmpty() ? Maps.newHashMap() : getAllTopicsMap(allTopics);
  }

  private Map<Long, TopicDTO> getAllTopicsMap(List<TopicDTO> allTopics) {
    return allTopics.stream().collect(Collectors.toMap(TopicDTO::getId, Function.identity()));
  }

  public List<String> findTopicsInternalAttributes(Collection<Long> topicsList) {
    if (topicsList == null) {
      return Lists.newArrayList();
    } else {
      return topicsList.stream()
          .map(this::findTopicInternalIdentifier)
          .collect(Collectors.toList());
    }
  }

  public String findTopicInternalIdentifier(Long topicId) {
    return topicId == null ? "" : findTopicInternalIdentifierInTopicsMap(topicId).orElse("");
  }

  private Optional<String> findTopicInternalIdentifierInTopicsMap(Long topicId) {
    Map<Long, TopicDTO> allTopicsMap = this.getAllActiveTopicsMap();
    if (allTopicsMap.containsKey(topicId)) {
      return Optional.ofNullable(allTopicsMap.get(topicId).getInternalIdentifier());
    } else {
      log.warn("No topic found for a given topicId in all topics map {}", topicId);
      return Optional.empty();
    }
  }
}
