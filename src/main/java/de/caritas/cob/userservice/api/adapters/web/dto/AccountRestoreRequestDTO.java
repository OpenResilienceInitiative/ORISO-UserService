package de.caritas.cob.userservice.api.adapters.web.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.ToString;

/** ORISO-Frontend#3064: what an advice seeker sends to take back their account deletion. */
@Data
public class AccountRestoreRequestDTO {

  @NotBlank
  @Size(max = 255)
  private String username;

  @ToString.Exclude
  @NotBlank
  @Size(max = 255)
  private String password;

  /** Code of the second factor; only for an account that has one. */
  @ToString.Exclude
  @Size(max = 16)
  private String otp;
}
