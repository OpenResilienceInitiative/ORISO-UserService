package de.caritas.cob.userservice.api.service.agency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.config.auth.TaskPurpose;
import de.caritas.cob.userservice.api.port.out.IdentityAuthentication;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.service.agency.AgencyMatchClient.MatchRequest;
import de.caritas.cob.userservice.api.service.httpheader.SecurityHeaderSupplier;
import de.caritas.cob.userservice.api.service.httpheader.TenantHeaderSupplier;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

@ExtendWith(MockitoExtension.class)
@org.mockito.junit.jupiter.MockitoSettings(strictness = org.mockito.quality.Strictness.LENIENT)
class AgencyMatchClientTest {

  private static final String URL =
      "http://agencyservice/service/internal/agencies/match?tenantId=5";

  @Mock private RestTemplate restTemplate;
  @Mock private SecurityHeaderSupplier securityHeaderSupplier;
  @Mock private TenantHeaderSupplier tenantHeaderSupplier;
  @Mock private IdentityAuthentication identityAuthentication;
  @Mock private IdentityClientConfig identityClientConfig;
  @InjectMocks private AgencyMatchClient client;

  private final MatchRequest request =
      new MatchRequest(
          3L, "", Map.of("reason", List.of("relative")), Map.of("reason", 2), List.of(3L));

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(client, "agencyServiceApiUrl", "http://agencyservice/service");
    when(identityClientConfig.isFiveActorMode()).thenReturn(true);
    when(identityClientConfig.taskAccessToken(TaskPurpose.AGENCY_MATCHING)).thenReturn("token");
    when(securityHeaderSupplier.getKeycloakAndCsrfHttpHeaders("token"))
        .thenReturn(new HttpHeaders());
  }

  @Test
  void answersTheIdsOfTheFittingCentres() {
    when(restTemplate.exchange(eq(URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
        .thenReturn(
            ResponseEntity.ok(
                Map.of("agencies", List.of(Map.of("id", 12), Map.of("id", 14)), "fallback", true)));

    assertThat(client.matchingAgencyIds(request, 5L)).contains(java.util.Set.of(12L, 14L));

    var entity = ArgumentCaptor.forClass(HttpEntity.class);
    verify(restTemplate).exchange(eq(URL), eq(HttpMethod.POST), entity.capture(), eq(Map.class));
    assertThat((Map<String, Object>) entity.getValue().getBody())
        .containsEntry("topicId", 3L)
        .doesNotContainKey("postcode")
        .containsEntry("answers", Map.of("reason", List.of("relative")))
        .containsEntry("questionVersions", Map.of("reason", 2));
  }

  @Test
  void anUnreachableAgencyServiceAnswersNothing() {
    when(restTemplate.exchange(eq(URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new ResourceAccessException("connection refused"));
    assertThat(client.matchingAgencyIds(request, 5L)).isEmpty();
  }

  @Test
  void withoutATechnicalTokenTheCentreIsNotChecked() {
    when(identityClientConfig.taskAccessToken(TaskPurpose.AGENCY_MATCHING))
        .thenThrow(new IllegalStateException("no actor"));
    assertThat(client.matchingAgencyIds(request, 5L)).isEmpty();
  }

  @Test
  void anErrorOfAgencyServiceAnswersNothing() {
    when(restTemplate.exchange(eq(URL), eq(HttpMethod.POST), any(HttpEntity.class), eq(Map.class)))
        .thenThrow(new HttpServerErrorException(HttpStatus.BAD_GATEWAY));
    assertThat(client.matchingAgencyIds(request, 5L)).isEmpty();
  }
}
