package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.adapters.web.dto.AppointmentDelegationDTO;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.service.appointmentdelegation.AppointmentDelegationService;
import de.caritas.cob.userservice.generated.api.appointmentdelegation.controller.UsersApi;
import io.swagger.annotations.Api;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/**
 * "Termine verwalten lassen" (ORISO-Frontend#2712, ADR-023): the signed-in counsellor reads and
 * replaces who may cancel or re-propose her appointments. Own data only: the counsellor is always
 * the caller, never a parameter.
 */
@RestController
@RequiredArgsConstructor
@Api(tags = "appointment-delegation-controller")
public class AppointmentDelegationController implements UsersApi {

  private final AppointmentDelegationService service;
  private final AuthenticatedUser authenticatedUser;

  @Override
  public ResponseEntity<AppointmentDelegationDTO> getAppointmentDelegation() {
    return service
        .rulesOf(authenticatedUser.getUserId())
        .map(rules -> ResponseEntity.ok(new AppointmentDelegationDTO().rules(rules)))
        .orElseGet(() -> ResponseEntity.noContent().build());
  }

  @Override
  public ResponseEntity<Void> putAppointmentDelegation(AppointmentDelegationDTO body) {
    service.replace(authenticatedUser.getUserId(), body == null ? null : body.getRules());
    return ResponseEntity.noContent().build();
  }
}
