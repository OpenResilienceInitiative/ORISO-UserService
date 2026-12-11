package de.caritas.cob.userservice.api.adapters.matrix.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * Synapse admin request used only to reactivate a previously deleted ORISO identity.
 *
 * <p>The new holder's display name goes into the same request (US#1779): Synapse applies it with
 * the reactivation, so the account never becomes active without it, and there is no separate call
 * that could fail after the account is live again.
 */
@Getter
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class MatrixReactivateUserRequestDTO {
  private boolean deactivated;

  @JsonProperty("displayname")
  private String displayname;
}
