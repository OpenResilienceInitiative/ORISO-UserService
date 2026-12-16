package de.caritas.cob.userservice.api.service;

import de.caritas.cob.userservice.api.config.apiclient.TenantAdminServiceApiControllerFactory;
import de.caritas.cob.userservice.api.config.auth.RoutineTaskAuthentication;
import de.caritas.cob.userservice.api.config.auth.TaskPurpose;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.port.out.IdentityAuthentication;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.service.httpheader.SecurityHeaderSupplier;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.TenantPermissionPolicies;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientResponseException;

/**
 * TenantService permission-policy access. The last-known-good cache refresh (scheduled or on a
 * cache miss) reads as the technical service identity; everything an admin triggers — the
 * read-modify-write of the Case Handover policy — runs with that admin's own token.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TenantCaseHandoverPolicyReadClient {
  private final TenantAdminServiceApiControllerFactory tenantServiceFactory;
  private final IdentityAuthentication identityAuthentication;
  private final IdentityClientConfig identityClientConfig;
  private final SecurityHeaderSupplier securityHeaderSupplier;

  /** Cache-refresh read as the technical service identity; never used for admin writes. */
  public TenantPermissionPolicies getTenantPermissionPolicies(Long tenantId) {
    requireValidTenant(tenantId);
    return withTechnicalSession(
        api -> api.getTenantPermissionPolicies(tenantId), "tenant policy read");
  }

  /**
   * Admin-triggered read that precedes a policy write. Runs with the calling admin's own token so
   * TenantService applies that admin's tenant rights, never the service identity's.
   */
  public TenantPermissionPolicies getTenantPermissionPoliciesAsCaller(Long tenantId) {
    requireValidTenant(tenantId);
    return withCallerSession(
        api -> api.getTenantPermissionPolicies(tenantId), "tenant policy read");
  }

  /**
   * Admin-triggered policy write. Forwards the calling admin's own token; TenantService decides
   * whether that admin may change this tenant's settings. There is deliberately no fallback to the
   * technical user (ORISO-Helm#367).
   */
  public TenantPermissionPolicies updateTenantPermissionPoliciesAsCaller(
      Long tenantId, TenantPermissionPolicies policies) {
    requireValidTenant(tenantId);
    return withCallerSession(
        api -> api.updateTenantPermissionPolicies(tenantId, policies), "tenant policy update");
  }

  /**
   * The resolved policies of one tenant as the raw JSON TenantService answered, read as the
   * technical service identity. For consumers of settings that this service's generated client does
   * not model (yet): they read the field they need and tolerate its absence, so this service can be
   * released before the TenantService that introduces the setting.
   */
  public java.util.Map<String, Object> getTenantPermissionPoliciesRaw(Long tenantId) {
    requireValidTenant(tenantId);
    return withTechnicalSession(api -> readRawPolicies(api, tenantId), "tenant policy read");
  }

  private static java.util.Map<String, Object> readRawPolicies(
      de.caritas.cob.userservice.tenantadminservice.generated.web.TenantControllerApi api,
      Long tenantId) {
    var client = api.getApiClient();
    return client
        .invokeAPI(
            "/tenantadmin/{id}/permission-policies",
            org.springframework.http.HttpMethod.GET,
            java.util.Map.of("id", tenantId),
            new org.springframework.util.LinkedMultiValueMap<>(),
            null,
            new org.springframework.http.HttpHeaders(),
            new org.springframework.util.LinkedMultiValueMap<>(),
            new org.springframework.util.LinkedMultiValueMap<>(),
            client.selectHeaderAccept(new String[] {"application/json"}),
            client.selectHeaderContentType(new String[] {}),
            new String[] {"Bearer"},
            new org.springframework.core.ParameterizedTypeReference<
                java.util.Map<String, Object>>() {})
        .getBody();
  }

  private static void requireValidTenant(Long tenantId) {
    if (tenantId == null || tenantId <= 0)
      throw new IllegalArgumentException("Invalid policy tenant");
  }

  private TenantPermissionPolicies withCallerSession(
      java.util.function.Function<
              de.caritas.cob.userservice.tenantadminservice.generated.web.TenantControllerApi,
              TenantPermissionPolicies>
          operation,
      String operationName) {
    var headers = securityHeaderSupplier.getCallerKeycloakAndCsrfHttpHeaders();
    var api = tenantServiceFactory.createControllerApi();
    headers.forEach(
        (name, values) ->
            values.forEach(value -> api.getApiClient().addDefaultHeader(name, value)));
    try {
      return operation.apply(api);
    } catch (RestClientResponseException exception) {
      int status = exception.getStatusCode().value();
      if (status == 400) {
        throw new BadRequestException("TenantService rejected the handover policy request");
      }
      if (status == 401 || status == 403) {
        // The callee refused this admin; surface it as the admin's own missing right.
        throw new ForbiddenException(operationName + " was not permitted for the caller");
      }
      throw new IllegalStateException(operationName + " failed: " + failureSummary(exception));
    } catch (RuntimeException exception) {
      // Downstream response bodies may not enter logs or API errors.
      throw new IllegalStateException(operationName + " failed: " + failureSummary(exception));
    }
  }

  private <T> T withTechnicalSession(
      java.util.function.Function<
              de.caritas.cob.userservice.tenantadminservice.generated.web.TenantControllerApi, T>
          operation,
      String operationName) {
    try {
      String token =
          RoutineTaskAuthentication.accessToken(
              TaskPurpose.RUNTIME_POLICY, identityClientConfig, identityAuthentication);
      var api = tenantServiceFactory.createControllerApi();
      securityHeaderSupplier
          .getKeycloakAndCsrfHttpHeaders(token)
          .forEach(
              (name, values) ->
                  values.forEach(value -> api.getApiClient().addDefaultHeader(name, value)));
      try {
        return operation.apply(api);
      } catch (RuntimeException responseFailure) {
        if (isInvalidPolicyResponse(responseFailure)) throw new InvalidPolicyResponseException();
        throw responseFailure;
      }
    } catch (InvalidPolicyResponseException invalid) {
      throw invalid;
    } catch (RuntimeException exception) {
      // Neither downstream response bodies nor identity credentials may enter fallback logs.
      throw new IllegalStateException(operationName + " failed: " + failureSummary(exception));
    }
  }

  /**
   * A successful HTTP response could not be decoded as policy authority. Contains no body/cause.
   */
  public static final class InvalidPolicyResponseException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private InvalidPolicyResponseException() {
      super("Tenant policy response is invalid");
    }
  }

  private boolean isInvalidPolicyResponse(RuntimeException failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof org.springframework.http.converter.HttpMessageConversionException
          || cause instanceof org.springframework.web.client.UnknownContentTypeException)
        return true;
    }
    return false;
  }

  public static String failureSummary(RuntimeException exception) {
    return exception.getClass().getSimpleName()
        + (exception instanceof RestClientResponseException response
            ? " HTTP " + response.getStatusCode().value()
            : "");
  }
}
