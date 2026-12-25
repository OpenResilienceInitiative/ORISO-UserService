package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.adapters.web.dto.AddonAudienceDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AddonClientProfileDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AddonContextDTO;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery.AgencyFilter;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery.Range;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery.Registration;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery.Usage;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceService;
import de.caritas.cob.userservice.api.service.addon.AddonClientProfileService;
import de.caritas.cob.userservice.api.service.addon.AddonContextService;
import java.time.Instant;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Add-on user context (contract oriso-addon/v1), called by the AddonService only. */
@RestController
@RequiredArgsConstructor
public class AddonContextController {

  private final @NonNull AddonContextService addonContextService;
  private final @NonNull AddonClientProfileService addonClientProfileService;
  private final @NonNull AddonAudienceService addonAudienceService;

  @GetMapping("/users/addon-context")
  public ResponseEntity<AddonContextDTO> getAddonContext(
      @RequestParam(required = false) String userId,
      @RequestParam(required = false) Long tenantId) {
    return ResponseEntity.ok(addonContextService.contextOf(userId, tenantId));
  }

  @GetMapping("/users/addon-context/client-profile")
  public ResponseEntity<AddonClientProfileDTO> getAddonClientProfile(
      @RequestParam(required = false) String userId,
      @RequestParam(required = false) Long sessionId,
      @RequestParam(required = false) Long tenantId) {
    return ResponseEntity.ok(addonClientProfileService.profileOf(userId, sessionId, tenantId));
  }

  /** The ids of the users of one tenant that match, for an add-on's own schedule. */
  @GetMapping("/users/addon-context/audience")
  public ResponseEntity<AddonAudienceDTO> getAddonAudience(
      @RequestParam(required = false) Long tenantId,
      @RequestParam(required = false) String role,
      @RequestParam(required = false) List<Long> agencyId,
      @RequestParam(required = false) Instant registeredFrom,
      @RequestParam(required = false) Instant registeredUntil,
      @RequestParam(required = false) Instant lastUsedFrom,
      @RequestParam(required = false) Instant lastUsedUntil,
      @RequestParam(required = false) Instant enquiryFrom,
      @RequestParam(required = false) Instant enquiryUntil,
      @RequestParam(required = false) Boolean accepted,
      @RequestParam(required = false) Boolean enquiry,
      @RequestParam(required = false) Integer ageFrom,
      @RequestParam(required = false) Integer ageTo,
      @RequestParam(required = false) Boolean email,
      @RequestParam(required = false) Integer appointmentsMin,
      @RequestParam(required = false) Integer appointmentsMax,
      @RequestParam(required = false) Integer activeCasesMin,
      @RequestParam(required = false) Integer activeCasesMax,
      @RequestParam(required = false) Integer closedCasesMin,
      @RequestParam(required = false) Integer closedCasesMax,
      @RequestParam(required = false) Boolean groupChat,
      @RequestParam(required = false) String after,
      @RequestParam(required = false) Integer limit,
      // As they come: a List parameter would split a topic name at its commas.
      @RequestParam MultiValueMap<String, String> all) {
    return ResponseEntity.ok(
        addonAudienceService.find(
            new AddonAudienceQuery(
                tenantId,
                role,
                agencyId,
                registeredFrom,
                registeredUntil,
                lastUsedFrom,
                lastUsedUntil,
                enquiryFrom,
                enquiryUntil,
                accepted,
                enquiry,
                new Registration(
                    ageFrom,
                    ageTo,
                    all.get("gender"),
                    all.get("relation"),
                    all.get("topic"),
                    all.get("postcode")),
                email,
                new Usage(
                    new Range(appointmentsMin, appointmentsMax),
                    new Range(activeCasesMin, activeCasesMax),
                    new Range(closedCasesMin, closedCasesMax),
                    groupChat),
                new AgencyFilter(
                    all.get("agencyTopic"), all.get("agencyRelation"), all.get("agencyPostcode")),
                after,
                limit)));
  }
}
