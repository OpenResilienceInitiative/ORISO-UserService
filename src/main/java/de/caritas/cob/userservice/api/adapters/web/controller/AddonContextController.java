package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.adapters.web.dto.AddonClientProfileDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AddonContextDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AddonRegistrationDTO;
import de.caritas.cob.userservice.api.service.addon.AddonClientProfileService;
import de.caritas.cob.userservice.api.service.addon.AddonContextService;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Add-on user context (contract oriso-addon/v1), called by the AddonService only. */
@RestController
@RequiredArgsConstructor
public class AddonContextController {

  private final @NonNull AddonContextService addonContextService;
  private final @NonNull AddonClientProfileService addonClientProfileService;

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

  /** The registration data of the client's own sessions, for the client's own add-on token. */
  @GetMapping("/users/addon-context/registration")
  public ResponseEntity<AddonRegistrationDTO> getAddonRegistration(
      @RequestParam(required = false) String userId,
      @RequestParam(required = false) Long tenantId) {
    return ResponseEntity.ok(addonClientProfileService.registrationOf(userId, tenantId));
  }
}
