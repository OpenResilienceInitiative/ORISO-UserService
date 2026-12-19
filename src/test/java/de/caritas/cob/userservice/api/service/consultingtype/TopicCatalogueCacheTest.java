package de.caritas.cob.userservice.api.service.consultingtype;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import de.caritas.cob.userservice.api.config.CacheManagerConfig;
import de.caritas.cob.userservice.api.config.apiclient.TopicServiceApiControllerFactory;
import de.caritas.cob.userservice.api.service.httpheader.HttpHeadersResolver;
import de.caritas.cob.userservice.api.service.httpheader.SecurityHeaderSupplier;
import de.caritas.cob.userservice.api.service.httpheader.TenantHeaderSupplier;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Exercise Spring's real cache proxy and the generated client without live credentials. */
class TopicCatalogueCacheTest {
  @EnableCaching
  static class Caching {}

  private final AnnotationConfigApplicationContext context =
      new AnnotationConfigApplicationContext();
  private final RestTemplate http = new RestTemplate();
  private final MockRestServiceServer server = MockRestServiceServer.bindTo(http).build();
  private TopicService topics;
  private final TopicServiceApiControllerFactory factory = new TopicServiceApiControllerFactory();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(factory, "restTemplate", http);
    ReflectionTestUtils.setField(factory, "topicServiceApiUrl", "https://topics.invalid");
    var security = mock(SecurityHeaderSupplier.class);
    when(security.getKeycloakAndCsrfHttpHeaders())
        .thenAnswer(
            ignore -> {
              var headers = new HttpHeaders();
              headers.set(HttpHeaders.COOKIE, "csrf=synthetic");
              return headers;
            });
    var tenant = new TenantHeaderSupplier(mock(HttpHeadersResolver.class));
    ReflectionTestUtils.setField(tenant, "multitenancy", true);
    ReflectionTestUtils.setField(factory, "multitenancy", true);
    context.register(Caching.class);
    context.registerBean(
        ConcurrentMapCacheManager.class,
        () -> new ConcurrentMapCacheManager(CacheManagerConfig.TOPICS_CACHE));
    context.registerBean(TopicService.class, () -> new TopicService(factory, security, tenant));
    context.refresh();
    topics = context.getBean(TopicService.class);
    TenantContext.setCurrentTenant(1L);
  }

  @AfterEach
  void close() {
    TenantContext.clear();
    RequestContextHolder.resetRequestAttributes();
    context.close();
  }

  @Test
  void aConfiguredScopedHostKeepsAnInternalDnsSuffixFromOverridingTheTenantHeader() {
    ReflectionTestUtils.setField(
        factory, "scopedTopicServiceApiUrl", "http://consultingtypeservice:8080");
    server
        .expect(requestTo("http://consultingtypeservice:8080/topic"))
        .andExpect(header("tenantId", "1"))
        .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
    assertThat(topics.getAllTopicsMap()).isEmpty();
    server.verify();
  }

  @Test
  void aWarmCatalogueIsReusedOnlyWithinItsTenantAndSupportedLanguage() {
    expectCatalogue("1", "de", "Eins");
    expectCatalogue("2", "de", "Zwei");
    expectCatalogue("1", "en", "One");
    assertThat(topics.getAllTopicsMap().get(7L).getName()).isEqualTo("Eins");
    TenantContext.runIn(
        2L, () -> assertThat(topics.getAllTopicsMap().get(7L).getName()).isEqualTo("Zwei"));
    var request = new MockHttpServletRequest();
    request.addHeader(HttpHeaders.ACCEPT_LANGUAGE, "en-GB");
    request.addHeader(HttpHeaders.COOKIE, "private=do-not-forward");
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    assertThat(topics.getAllTopicsMap().get(7L).getName()).isEqualTo("One");
    RequestContextHolder.resetRequestAttributes();
    assertThat(topics.getAllTopicsMap().get(7L).getName()).isEqualTo("Eins");
    server.verify();
  }

  @Test
  void anExplicitUiLanguageTakesPrecedenceWithoutForwardingIncomingCookies() {
    var request = new MockHttpServletRequest();
    request.addHeader(HttpHeaders.ACCEPT_LANGUAGE, "de");
    request.setCookies(new Cookie("lang", "en"), new Cookie("private", "do-not-forward"));
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    expectCatalogue("1", "en", "One");
    assertThat(topics.getAllTopicsMap().get(7L).getName()).isEqualTo("One");
    server.verify();
  }

  @Test
  void theRawListCannotBeMistakenForTheLookupMap() {
    server
        .expect(requestTo("https://topics.invalid/topic"))
        .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
    server
        .expect(requestTo("https://topics.invalid/topic"))
        .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
    assertThat(topics.getAllTopics()).isEmpty();
    assertThat(topics.getAllTopicsMap()).isEmpty();
    server.verify();
  }

  @Test
  void serverFailureIsNotCached() {
    server.expect(requestTo("https://topics.invalid/topic")).andRespond(withServerError());
    server
        .expect(requestTo("https://topics.invalid/topic"))
        .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
    assertThatThrownBy(topics::getAllTopicsMap).isInstanceOf(HttpServerErrorException.class);
    assertThat(topics.getAllTopicsMap()).isEmpty();
    server.verify();
  }

  private void expectCatalogue(String tenant, String language, String name) {
    server
        .expect(requestTo("https://topics.invalid/topic"))
        .andExpect(header("tenantId", tenant))
        .andExpect(header(HttpHeaders.COOKIE, "csrf=synthetic"))
        .andExpect(header(HttpHeaders.ACCEPT_LANGUAGE, language))
        .andRespond(
            withSuccess("[{\"id\":7,\"name\":\"" + name + "\"}]", MediaType.APPLICATION_JSON));
  }
}
