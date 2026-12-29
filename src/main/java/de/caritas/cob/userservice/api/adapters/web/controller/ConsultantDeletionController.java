package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.admin.facade.ConsultantDeletionFacade;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.CircleDecision;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.Preview;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.service.deletionsettings.StaffCircleRule;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin &gt; Users &gt; delete a counsellor (ORISO-Frontend#2974, ADR-049): the dialog reads which
 * self-help circles the account owns and sends back what happens to each. Only this request deletes
 * at once; {@code DELETE /useradmin/consultants/{consultantId}} keeps its 48 hours, so a client
 * that does not know the dialog never deletes a circle immediately.
 */
@RestController
@RequiredArgsConstructor
public class ConsultantDeletionController {

  /**
   * @param rule the rule of the preview the admin answered; where the counsellor has circles, a
   *     setting changed since is refused with 409, so nobody confirms something they did not see
   * @param circles one entry for each circle of the preview, so an empty list for a counsellor
   *     without circles; an outdated list is refused with 409, a missing one with 400
   */
  public record DeleteConsultantDTO(
      boolean forceDeleteSessions, StaffCircleRule rule, List<CircleDecision> circles) {}

  private final @NonNull ConsultantDeletionFacade consultantDeletionFacade;

  @GetMapping({
    "/useradmin/consultants/{consultantId}/deletion",
    "/service/useradmin/consultants/{consultantId}/deletion"
  })
  public ResponseEntity<Preview> previewDeletion(@PathVariable String consultantId) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(consultantDeletionFacade.preview(consultantId));
  }

  @PostMapping({
    "/useradmin/consultants/{consultantId}/deletion",
    "/service/useradmin/consultants/{consultantId}/deletion"
  })
  public ResponseEntity<Void> deleteConsultant(
      @PathVariable String consultantId,
      @RequestBody(required = false) DeleteConsultantDTO deletion) {
    if (deletion == null) {
      throw new BadRequestException("The decision about the circles is required");
    }
    consultantDeletionFacade.deleteNow(
        consultantId, deletion.forceDeleteSessions(), deletion.rule(), deletion.circles());
    return ResponseEntity.noContent().build();
  }
}
