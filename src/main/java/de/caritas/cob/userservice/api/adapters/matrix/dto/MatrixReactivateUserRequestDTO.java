package de.caritas.cob.userservice.api.adapters.matrix.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * Synapse admin request used only to reactivate a previously deleted ORISO identity.
 *
 * <p>{@code displayname} stays {@code null} for an erased account: Synapse sets a display name
 * before it reactivates, and erasure deleted the profile row, so the name is published in a
 * separate call after reactivation (US#1779). With {@code null} the field is not sent.
 */
@Getter
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class MatrixReactivateUserRequestDTO {
  private boolean deactivated;

  @JsonProperty("displayname")
  private String displayname;
}
