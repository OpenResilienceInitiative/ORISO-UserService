package de.caritas.cob.userservice.api.adapters.matrix.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;

/**
 * DTO for the Synapse admin password reset request. Like {@link MatrixPasswordUpdateRequestDTO} it
 * deliberately has no {@code toString}, so request logging cannot expose the password.
 */
@Getter
@Setter
public class MatrixPasswordResetRequestDTO {

  @JsonProperty("new_password")
  private String newPassword;

  @JsonProperty("logout_devices")
  private boolean logoutDevices;
}
