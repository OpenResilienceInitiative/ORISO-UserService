package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.service.botprotection.AltchaService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The invisible bot check in front of the anonymous live chat (ORISO-Helm#99). */
@RestController
@RequiredArgsConstructor
public class AltchaController {

  private final AltchaService altchaService;

  /** Public. 204 while the check is switched off: the client then enters without a solution. */
  @GetMapping("/users/altcha/challenge")
  public ResponseEntity<AltchaService.Challenge> challenge() {
    return altchaService
        .createChallenge()
        .map(challenge -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(challenge))
        .orElseGet(() -> ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build());
  }
}
