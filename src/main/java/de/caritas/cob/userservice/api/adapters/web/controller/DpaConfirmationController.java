package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.service.notification.DpaConfirmationDesk;
import de.caritas.cob.userservice.api.service.notification.DpaConfirmationDesk.Confirmation;
import java.util.List;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** State of the contract confirmation mails and the release of held ones; platform admin only. */
@RestController
@RequiredArgsConstructor
public class DpaConfirmationController {

  private final @NonNull DpaConfirmationDesk desk;

  /** Body of the send call; without an address the recorded one is used. */
  public record SendRequest(String recipientEmail) {}

  @GetMapping({"/useradmin/dpa-confirmations", "/service/useradmin/dpa-confirmations"})
  public ResponseEntity<List<Confirmation>> list(@RequestParam("tenant_ids") Set<Long> tenantIds) {
    return ResponseEntity.ok(desk.latestOf(tenantIds));
  }

  @PostMapping({
    "/useradmin/dpa-confirmations/{id}/send",
    "/service/useradmin/dpa-confirmations/{id}/send"
  })
  public ResponseEntity<Confirmation> send(
      @PathVariable long id, @RequestBody(required = false) SendRequest request) {
    return ResponseEntity.ok(desk.send(id, request == null ? null : request.recipientEmail()));
  }
}
