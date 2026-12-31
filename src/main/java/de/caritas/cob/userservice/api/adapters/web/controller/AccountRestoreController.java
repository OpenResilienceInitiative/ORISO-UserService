package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.adapters.web.dto.AccountRestoreRequestDTO;
import de.caritas.cob.userservice.api.service.user.restore.AccountRestoreService;
import jakarta.validation.Valid;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * ORISO-Frontend#3064: the public step with which an advice seeker takes back the deletion of their
 * own account. Public because a deleted account cannot log in; user name and password are the
 * credential, and AccountRestoreService checks them.
 */
@RestController
@RequiredArgsConstructor
public class AccountRestoreController {

  static final String REASON_HEADER = "X-Reason";
  static final String SECOND_FACTOR_REQUIRED = "SECOND_FACTOR_REQUIRED";

  private final @NonNull AccountRestoreService accountRestoreService;

  /**
   * @return 204 restored; 409 with {@code X-Reason: SECOND_FACTOR_REQUIRED} when a code of the
   *     second factor is needed; 429 after too many tries; 400 for every other refusal
   */
  @PostMapping({"/users/account/deletion/restore", "/service/users/account/deletion/restore"})
  public ResponseEntity<Void> restoreAccount(@Valid @RequestBody AccountRestoreRequestDTO request) {
    var outcome =
        accountRestoreService.restore(
            request.getUsername(), request.getPassword(), request.getOtp());
    return switch (outcome) {
      case RESTORED -> ResponseEntity.noContent().build();
      case SECOND_FACTOR_REQUIRED ->
          ResponseEntity.status(HttpStatus.CONFLICT)
              .header(REASON_HEADER, SECOND_FACTOR_REQUIRED)
              .build();
      case TOO_MANY_ATTEMPTS -> ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
      case REJECTED -> ResponseEntity.badRequest().build();
    };
  }
}
