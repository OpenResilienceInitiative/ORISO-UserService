package de.caritas.cob.userservice.api.service.email.sender;

import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.HtmlUtils;

/**
 * The platform owner's organisation: the "Betreiber" block the super admin maintains under Admin →
 * Globale Einstellungen → Dokument-Stammdaten (ORISO-Admin#735), which TenantService serves without
 * authentication at {@code /tenant/public/dpia}.
 *
 * <p>Every failure degrades to "nothing entered": a mail must not fail because its footer could not
 * be read. Only an answer is cached, so a freshly saved address shows in the next mail after at
 * most {@link #CACHE_TTL}.
 */
@Slf4j
@Component
public class PlatformOperatorOrganisationClient {

  static final String PATH = "/tenant/public/dpia";
  static final Duration CACHE_TTL = Duration.ofMinutes(5);

  private final RestTemplate restTemplate;
  private final String url;
  private final AtomicReference<Cached> cache = new AtomicReference<>();
  private final AtomicReference<Cached> legalCache = new AtomicReference<>();

  public PlatformOperatorOrganisationClient(
      @NonNull RestTemplate restTemplate,
      @Value("${tenant.service.api.url}") String tenantServiceApiUrl) {
    this.restTemplate = restTemplate;
    this.url = tenantServiceApiUrl + PATH;
  }

  public Optional<SenderOrganisation> fetch() {
    Cached cached = cache.get();
    if (cached != null && System.nanoTime() - cached.expiresAtNanos() < 0) {
      return cached.organisation();
    }
    Optional<SenderOrganisation> organisation;
    try {
      organisation = read();
    } catch (RuntimeException exception) {
      log.warn(
          "Could not read the platform operator's master data — mail footers omit it", exception);
      return Optional.empty();
    }
    cache.set(new Cached(organisation, System.nanoTime() + CACHE_TTL.toNanos()));
    return organisation;
  }

  /**
   * The platform owner as the legal entity an invitation's privacy notice names as controller
   * (ORISO-UserService#1029): the entered legal name only — a short name is not a legal entity — so
   * the name is {@code null} when none was entered.
   *
   * @throws IllegalStateException when the master data cannot be read: the invitation must not go
   *     out without its controller, so it fails like any other preparation error
   */
  public SenderOrganisation legalEntity() {
    Cached cached = legalCache.get();
    if (cached != null && System.nanoTime() - cached.expiresAtNanos() < 0) {
      return cached.organisation().orElse(SenderOrganisation.NONE);
    }
    Object operator;
    try {
      @SuppressWarnings("unchecked")
      Map<String, Object> response = restTemplate.getForObject(url, Map.class);
      operator = response == null ? null : response.get("operator");
    } catch (RuntimeException exception) {
      throw new IllegalStateException(
          "The platform operator's master data could not be read", exception);
    }
    if (!(operator instanceof Map<?, ?> fields)) {
      throw new IllegalStateException("The platform operator's master data was not in the answer");
    }
    SenderOrganisation organisation =
        new SenderOrganisation(
            text(fields, "legalName"),
            text(fields, "address"),
            SenderOrganisation.contactLine(
                text(fields, "contactEmail"), text(fields, "contactPhone")));
    legalCache.set(new Cached(Optional.of(organisation), System.nanoTime() + CACHE_TTL.toNanos()));
    return organisation;
  }

  private Optional<SenderOrganisation> read() {
    @SuppressWarnings("unchecked")
    Map<String, Object> response = restTemplate.getForObject(url, Map.class);
    Object operator = response == null ? null : response.get("operator");
    if (!(operator instanceof Map<?, ?> fields)) {
      return Optional.empty();
    }
    // TenantService stores the operator block HTML-encoded ("&amp;", "info&#64;…", "&#43;49").
    String legalName = EmailBrandingResolver.mailSafeName(text(fields, "legalName"));
    SenderOrganisation organisation =
        new SenderOrganisation(
            legalName.isEmpty()
                ? EmailBrandingResolver.mailSafeName(text(fields, "shortName"))
                : legalName,
            decoded(fields, "address"),
            SenderOrganisation.contactLine(
                decoded(fields, "contactEmail"), decoded(fields, "contactPhone")));
    return organisation.isEmpty() ? Optional.empty() : Optional.of(organisation);
  }

  private static String decoded(Map<?, ?> fields, String key) {
    String value = text(fields, key);
    return value == null ? null : HtmlUtils.htmlUnescape(value);
  }

  private static String text(Map<?, ?> fields, String key) {
    Object value = fields.get(key);
    return value == null ? null : value.toString();
  }

  private record Cached(Optional<SenderOrganisation> organisation, long expiresAtNanos) {}
}
