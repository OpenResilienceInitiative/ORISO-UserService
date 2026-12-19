package de.caritas.cob.userservice.api.adapters.matrix.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * Synapse admin request used only to reactivate a previously deleted ORISO identity.
 *
 * <p>Deliberately carries no display name: Synapse v1.158.0 sets a display name before it
 * reactivates, and erasure deleted the profile row, so the name is published in a separate call
 * after reactivation (US#1779).
 */
@Getter
@AllArgsConstructor
public class MatrixReactivateUserRequestDTO {
  private boolean deactivated;
}
