package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue;
import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.yaml.snakeyaml.Yaml;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("testing")
class ApiRouteContractIT {
  @Autowired
  @Qualifier("requestMappingHandlerMapping")
  private RequestMappingHandlerMapping mappings;

  @Autowired private MockMvc mvc;

  @Test
  void applicationRoutesMatchThePublishedContracts() throws Exception {
    var registered = applicationRoutes();
    var documented = openApiRoutes();
    var manual =
        Files.readAllLines(Path.of("docs/api-handwritten-routes.md")).stream()
            .filter(line -> line.matches("[A-Z]+ /.*"))
            .toList();
    assertThat(manual).as("Each manual route must be unique").doesNotHaveDuplicates();
    assertThat(manual)
        .as("Remove routes covered by OpenAPI")
        .doesNotContainAnyElementsOf(documented);
    documented.addAll(manual);
    assertThat(registered)
        .as("Application routes covered by OpenAPI or the manual inventory")
        .containsExactlyInAnyOrderElementsOf(documented);
  }

  private Set<String> applicationRoutes() {
    var registered = new TreeSet<String>();
    mappings
        .getHandlerMethods()
        .forEach(
            (mapping, handler) -> {
              if (!handler.getBeanType().getPackageName().startsWith("de.caritas.cob.userservice."))
                return;
              var methods = mapping.getMethodsCondition().getMethods();
              assertThat(methods).as("Explicit HTTP method on %s", handler).isNotEmpty();
              for (var path : mapping.getPatternValues()) {
                for (var method : methods) registered.add(method + " " + path);
              }
            });
    var aliases = registered.stream().filter(route -> route.contains(" /service/")).toList();
    for (var alias : aliases) {
      assertThat(registered)
          .as("Missing canonical mapping for %s", alias)
          .contains(alias.replace(" /service/", " /"));
    }
    registered.removeAll(aliases);
    return registered;
  }

  private Set<String> openApiRoutes() throws Exception {
    var documented = new HashSet<String>();
    var verbs = Set.of("get", "put", "post", "delete", "patch", "options", "head", "trace");
    try (var files = Files.list(Path.of("api"))) {
      for (var file : files.filter(p -> p.toString().endsWith(".yaml")).toList()) {
        Map<String, Object> spec = new Yaml().load(Files.readString(file));
        ((Map<?, ?>) spec.get("paths"))
            .forEach(
                (path, item) -> {
                  for (var key : ((Map<?, ?>) item).keySet()) {
                    if (verbs.contains(key))
                      documented.add(key.toString().toUpperCase(Locale.ROOT) + " " + path);
                  }
                });
      }
    }
    return documented;
  }

  @Test
  void theStatelessApiDoesNotExposeAFrameworkLogoutRedirect() throws Exception {
    mvc.perform(get("/logout")).andExpect(status().isUnauthorized());
    mvc.perform(
            post("/logout")
                .with(jwt())
                .cookie(new Cookie("CSRF-TOKEN", "test"))
                .header("X-CSRF-Token", "test"))
        .andExpect(status().isForbidden());
  }

  @Test
  void excessiveEnquiryPageSizesGetAClientError() throws Exception {
    mvc.perform(
            get("/conversations/consultants/enquiries/registered")
                .param("offset", "0")
                .param("count", "1001")
                .with(
                    jwt()
                        .authorities(new SimpleGrantedAuthority(AuthorityValue.CONSULTANT_DEFAULT))
                        .jwt(token -> token.subject("473f7c4b-f011-4fc2-847c-ceb636a5b399")))
                .cookie(new Cookie("CSRF-TOKEN", "test"))
                .header("X-CSRF-Token", "test"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void theEnquiryBadgeRequiresConsultantAccessAndReturnsBothCounts() throws Exception {
    var path = "/conversations/consultants/enquiries/counts";
    mvc.perform(get(path)).andExpect(status().isUnauthorized());
    mvc.perform(
            get(path)
                .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_USER")))
                .cookie(new Cookie("CSRF-TOKEN", "test"))
                .header("X-CSRF-Token", "test"))
        .andExpect(status().isForbidden());
    mvc.perform(
            get(path)
                .with(
                    jwt()
                        .authorities(new SimpleGrantedAuthority(AuthorityValue.CONSULTANT_DEFAULT))
                        .jwt(token -> token.subject("473f7c4b-f011-4fc2-847c-ceb636a5b399")))
                .cookie(new Cookie("CSRF-TOKEN", "test"))
                .header("X-CSRF-Token", "test"))
        .andExpect(status().isOk())
        .andExpect(
            header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
        .andExpect(jsonPath("$.registered.available").value(true))
        .andExpect(jsonPath("$.registered.count").isNumber())
        .andExpect(jsonPath("$.anonymous.available").value(true))
        .andExpect(jsonPath("$.anonymous.count").isNumber())
        .andExpect(jsonPath("$.uniqueCount").isNumber());
  }
}
