package de.caritas.cob.userservice.api.service.journey;

import static de.caritas.cob.userservice.api.model.JourneyRecord.AGENCY;
import static de.caritas.cob.userservice.api.model.JourneyRecord.PLATFORM;
import static de.caritas.cob.userservice.api.model.JourneyRecord.PLATFORM_SCOPE_ID;
import static de.caritas.cob.userservice.api.model.JourneyRecord.TENANT;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.model.JourneyRecord;
import de.caritas.cob.userservice.api.port.out.JourneyRecordRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Reads the journey an advice seeker runs, without a login (ORISO-Frontend#2333): for a topic of
 * the registration, or for a link address. The answer is the effective journey (platform, then the
 * Träger's layer, then the centre's) without what only editors see. Nothing stored means no
 * journey: the Frontend keeps today's registration form.
 */
@Service
@RequiredArgsConstructor
public class PublicJourneyService {

  static final String REGISTRATION_TYPE = "AGENCY_COUNSELLING";

  private final @NonNull JourneyRecordRepository repository;
  private final @NonNull AgencyService agencyService;

  @Value("${feature.multitenancy.with.single.domain.enabled:false}")
  private boolean multitenancyWithSingleDomain;

  /**
   * The platform journeys, parsed once and shared by all anonymous readers until one of them
   * changes: each read compares ids, versions and change times (no bodies), so a save is seen on
   * the next registration, on every instance of the service.
   */
  private volatile Parsed parsed;

  private record Parsed(String fingerprint, List<Platform> journeys, Map<String, Object> entry) {}

  private record Platform(JourneyRecord row, Map<String, Object> body) {}

  /**
   * The journey and, for a link, the link the person came by (its topics, its preselection); for a
   * registration also how it asks its topic.
   */
  public record PublicJourney(
      String journeyId,
      Map<String, Object> journey,
      Map<String, Object> link,
      Map<String, Object> entry) {}

  /**
   * The journey whose registration runs for this topic, as the given centre's Träger sees it.
   * Without a topic none: every check-in asks the topic first.
   */
  public Optional<PublicJourney> forRegistration(Long topicId, Long agencyId) {
    if (topicId == null) {
      return Optional.empty();
    }
    var owners = owners(agencyId);
    var entry = registrationEntry();
    return platformJourneys().stream()
        .filter(platform -> REGISTRATION_TYPE.equals(platform.row().getConversationType()))
        .filter(platform -> JourneyView.registersTopic(platform.body(), topicId))
        .findFirst()
        .map(platform -> view(platform, owners, null, entry));
  }

  /** The stored registration entry, else the default one. */
  public Map<String, Object> registrationEntry() {
    var entry = parsed().entry();
    return entry != null ? entry : RegistrationEntry.defaultEntry();
  }

  /** The journey behind a link address ({@code /l/<slug>}). */
  public Optional<PublicJourney> forLink(String slug, Long agencyId) {
    if (slug == null || !JourneyRules.isSlug(slug)) {
      return Optional.empty();
    }
    var owners = owners(agencyId);
    for (var entry : platformJourneys()) {
      var link = JourneyView.linkWithSlug(entry.body(), slug);
      if (link.isPresent()) {
        return Optional.of(view(entry, owners, link.get(), null));
      }
    }
    return Optional.empty();
  }

  private List<Platform> platformJourneys() {
    return parsed().journeys();
  }

  private Parsed parsed() {
    var fingerprint =
        repository.versionsOf(PLATFORM, PLATFORM_SCOPE_ID).stream()
            .map(Arrays::toString)
            .collect(Collectors.joining("|"));
    var current = parsed;
    if (current == null || !current.fingerprint().equals(fingerprint)) {
      var rows = repository.findByScopeAndScopeIdOrderByJourneyId(PLATFORM, PLATFORM_SCOPE_ID);
      current =
          new Parsed(
              fingerprint,
              rows.stream()
                  .filter(row -> !RegistrationEntry.isEntry(row))
                  .map(row -> new Platform(row, JourneyService.bodyOf(row)))
                  .toList(),
              rows.stream()
                  .filter(RegistrationEntry::isEntry)
                  .findFirst()
                  .map(JourneyService::bodyOf)
                  .orElse(null));
      parsed = current;
    }
    return current;
  }

  /** Whose layers apply: the centre's Träger, else the Träger of the domain; then the centre. */
  private Owners owners(Long agencyId) {
    if (agencyId == null) {
      var tenantId = TenantContext.getCurrentTenant();
      return new Owners(tenantId != null && tenantId > 0 ? tenantId : null, null);
    }
    AgencyDTO agency;
    try {
      // The cached lookup keeps a centre for hours after it is deleted or taken offline.
      agency = agencyService.getAgencyWithoutCaching(agencyId);
    } catch (RuntimeException unavailable) {
      // An unknown id or an AgencyService outage: either way no centre to build on.
      throw new NoSuchElementException("agency " + agencyId + " not readable");
    }
    // A deleted centre comes back as nothing; an offline one takes no registrations.
    if (agency == null || Boolean.TRUE.equals(agency.getOffline())) {
      throw new NoSuchElementException("no agency " + agencyId + " taking registrations");
    }
    // A centre of another Träger than the one whose domain asks is not this registration's. On a
    // single domain every Träger shares the address, so the domain names no Träger.
    var tenantId = TenantContext.getCurrentTenant();
    if (!multitenancyWithSingleDomain
        && tenantId != null
        && tenantId > 0
        && !tenantId.equals(agency.getTenantId())) {
      throw new NoSuchElementException("agency " + agencyId + " not in tenant");
    }
    return new Owners(agency.getTenantId(), agencyId);
  }

  private PublicJourney view(
      Platform entry, Owners owners, Map<String, Object> link, Map<String, Object> topicEntry) {
    var journeyId = entry.row().getJourneyId();
    var layers = new ArrayList<Map<String, Object>>();
    layer(TENANT, owners.tenantId(), journeyId).ifPresent(layers::add);
    layer(AGENCY, owners.agencyId(), journeyId).ifPresent(layers::add);
    var journey = JourneyView.forAdviceSeekers(JourneyView.effective(entry.body(), layers));
    return new PublicJourney(
        journeyId, journey, link == null ? null : publicLink(link), topicEntry);
  }

  private Optional<Map<String, Object>> layer(String scope, Long ownerId, String journeyId) {
    if (ownerId == null) {
      return Optional.empty();
    }
    return repository
        .findById(new JourneyRecord.Key(scope, ownerId, journeyId))
        .map(JourneyService::bodyOf);
  }

  /** The link as the person needs it: where it leads; not the editors' name for it. */
  private static Map<String, Object> publicLink(Map<String, Object> link) {
    var topics = link.get("topicIds") instanceof List<?> ids ? ids : List.of();
    var view = new LinkedHashMap<String, Object>();
    view.put("slug", link.get("slug"));
    view.put("topicIds", topics);
    if (link.get("agencyName") instanceof String agency) {
      view.put("agencyName", agency);
    }
    if (link.get("agencyId") instanceof Number agencyId) {
      view.put("agencyId", agencyId.longValue());
    }
    return view;
  }

  private record Owners(Long tenantId, Long agencyId) {}
}
