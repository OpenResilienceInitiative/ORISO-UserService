package de.caritas.cob.userservice.api.adapters.web.dto;

import de.caritas.cob.userservice.api.helper.PasswordPolicy;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;
import lombok.ToString;

@Data
public class PasswordResetConfirmDTO {

  @ToString.Exclude @NotBlank private String token;

  @ToString.Exclude
  @NotBlank
  @Size(min = PasswordPolicy.MIN_LENGTH)
  private String newPassword;
}
