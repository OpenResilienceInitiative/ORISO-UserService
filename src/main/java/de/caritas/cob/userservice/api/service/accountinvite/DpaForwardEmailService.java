package de.caritas.cob.userservice.api.service.accountinvite;

import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.service.notification.DpaSigningEmailDispatchService;
import de.caritas.cob.userservice.api.service.notification.DpaSigningEmailPreview;
import java.net.URI;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Objects;
import lombok.NonNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class DpaForwardEmailService {

  static final String PREVIEW_RECIPIENT = "preview@example.org";
  static final String SAMPLE_SIGN_TOKEN = "SAMPLE-PREVIEW-TOKEN";
  private static final int PREVIEW_EXPIRY_DAYS = 14;

  private final TenantService tenantService;
  private final DpaSigningEmailDispatchService dpaSigningEmailDispatchService;
  private final URI permittedAppOrigin;

  public DpaForwardEmailService(
      @NonNull TenantService tenantService,
      @NonNull DpaSigningEmailDispatchService dpaSigningEmailDispatchService,
      @Value("${dpa.sign.frontend.base-url}") String appBaseUrl) {
    this.tenantService = tenantService;
    this.dpaSigningEmailDispatchService = dpaSigningEmailDispatchService;
    this.permittedAppOrigin = requireAbsoluteOrigin(appBaseUrl);
  }

  public void sendSigningLink(DpaForwardEmailCommand command) {
    if (command == null
        || command.tenantId() == null
        || isBlank(command.recipientEmail())
        || command.expiresAt() == null) {
      throw new BadRequestException("tenantId, recipientEmail and expiresAt are required");
    }

    String signLink = toAbsoluteSignLink(command.signLink());

    var tenantName = resolveTenantName(command.tenantId());
    if (command.reservedTenant()) {
      dpaSigningEmailDispatchService.sendForReservedTenant(
          command.tenantId(),
          command.recipientEmail().trim(),
          command.recipientName(),
          tenantName,
          signLink,
          command.expiresAt());
      return;
    }
    dpaSigningEmailDispatchService.send(
        command.tenantId(),
        command.recipientEmail().trim(),
        tenantName,
        signLink,
        command.expiresAt());
  }

  /**
   * Renders the signing mail with non-deliverable sample data. No DPA sign link is minted and no
   * mail is sent by this path.
   */
  public DpaSigningEmailPreview previewSigningMail(Long tenantId) {
    if (tenantId == null) {
      throw new BadRequestException("tenantId is required");
    }
    return dpaSigningEmailDispatchService.preview(
        tenantId,
        PREVIEW_RECIPIENT,
        resolveTenantName(tenantId),
        toAbsoluteSignLink("/dpa-sign/" + SAMPLE_SIGN_TOKEN),
        LocalDateTime.now(ZoneOffset.UTC).plusDays(PREVIEW_EXPIRY_DAYS));
  }

  /**
   * The absolute, origin-checked sign link. Callers that hand the link back for MANUAL sharing need
   * the same normalisation the mail path applies: TenantService emits a path-only link whenever its
   * own base URL is unset (as on Pre-Dev), and a copied {@code /dpa-sign/<token>} carries no
   * origin, so it never reaches the DPA frontend. Anything that already has a scheme and host stays
   * untouched and still has to pass the same-origin guard, so this never widens accepted origins.
   */
  public String toAbsoluteSignLink(String value) {
    URI signLink = resolveSignLink(value);
    if (!hasSameOrigin(signLink, permittedAppOrigin)
        || signLink.getPath() == null
        || !signLink.getPath().startsWith("/dpa-sign/")) {
      throw new BadRequestException("signLink must use the configured ORISO App origin");
    }
    return signLink.toString();
  }

  /**
   * The TenantService builds the sign link as {@code app.base.url + "/dpa-sign/" + token} and that
   * base URL is optional there — when it is unset (as on pre-dev) the link arrives PATH-ONLY, e.g.
   * {@code /dpa-sign/<token>}. Browser clients resolve such a link against their own origin, but a
   * mail must carry an absolute URL, so resolve it against the configured ORISO App origin instead
   * of rejecting it. Anything that already carries a scheme/host stays untouched and still has to
   * pass the same-origin guard below, so this never widens the set of accepted origins.
   */
  private URI resolveSignLink(String value) {
    if (isBlank(value)) {
      throw new BadRequestException("signLink is required");
    }
    String trimmed = value.trim();
    if (trimmed.startsWith("/")) {
      try {
        return permittedAppOrigin.resolve(URI.create(trimmed));
      } catch (IllegalArgumentException exception) {
        throw new BadRequestException("signLink is invalid");
      }
    }
    return parseUri(trimmed, "signLink");
  }

  /**
   * The tenant of a pre-account onboarding forward does not exist yet (only its ID is reserved,
   * ORISO-Admin#722): {@code null}, and the mail renderer words the generic fallback, because it
   * needs the name in two grammatical cases ("für Ihre Organisation", "und Ihrer Organisation").
   */
  private String resolveTenantName(Long tenantId) {
    try {
      var tenant = tenantService.getRestrictedTenantData(tenantId);
      return tenant == null || isBlank(tenant.getName()) ? null : tenant.getName();
    } catch (org.springframework.web.client.HttpClientErrorException.NotFound exception) {
      return null;
    }
  }

  private static URI requireAbsoluteOrigin(String configured) {
    try {
      URI origin = URI.create(configured == null ? "" : configured.trim());
      String scheme = origin.getScheme() == null ? "" : origin.getScheme().toLowerCase(Locale.ROOT);
      if (("http".equals(scheme) || "https".equals(scheme)) && !isBlank(origin.getHost())) {
        // Schemes are case-insensitive; mail the canonical lower-case form.
        return URI.create(scheme + origin.toString().substring(scheme.length()));
      }
    } catch (IllegalArgumentException ignored) {
      // reported below with the variable name, which is what an operator needs
    }
    throw new IllegalStateException(
        "dpa.sign.frontend.base-url must be this environment's absolute app origin, got: '"
            + configured
            + "' (DPA_SIGN_FRONTEND_BASE_URL)");
  }

  private static URI parseUri(String value, String field) {
    if (isBlank(value)) {
      throw new BadRequestException(field + " is required");
    }
    try {
      URI uri = URI.create(value.trim());
      if (isBlank(uri.getScheme()) || isBlank(uri.getHost())) {
        throw new IllegalArgumentException("absolute URI required");
      }
      return uri;
    } catch (IllegalArgumentException exception) {
      throw new BadRequestException(field + " is invalid");
    }
  }

  private static boolean hasSameOrigin(URI left, URI right) {
    return left.getScheme().equalsIgnoreCase(right.getScheme())
        && left.getHost().equalsIgnoreCase(right.getHost())
        && effectivePort(left) == effectivePort(right)
        && Objects.equals(left.getUserInfo(), right.getUserInfo());
  }

  private static int effectivePort(URI uri) {
    if (uri.getPort() >= 0) {
      return uri.getPort();
    }
    return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
  }

  /**
   * @param recipientName how the mail addresses the signer; {@code null} greets neutrally
   * @param reservedTenant {@code true} for the pre-account onboarding forward: the tenant ID is
   *     only reserved, so the mail goes through the platform mail server (ORISO-Admin#1724)
   */
  public record DpaForwardEmailCommand(
      Long tenantId,
      String recipientEmail,
      String recipientName,
      String signLink,
      LocalDateTime expiresAt,
      boolean reservedTenant) {

    public DpaForwardEmailCommand(
        Long tenantId, String recipientEmail, String signLink, LocalDateTime expiresAt) {
      this(tenantId, recipientEmail, null, signLink, expiresAt, false);
    }

    public static DpaForwardEmailCommand forReservedTenant(
        Long tenantId,
        String recipientEmail,
        String recipientName,
        String signLink,
        LocalDateTime expiresAt) {
      return new DpaForwardEmailCommand(
          tenantId, recipientEmail, recipientName, signLink, expiresAt, true);
    }
  }
}
