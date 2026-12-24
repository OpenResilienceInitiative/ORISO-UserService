package de.caritas.cob.userservice.api.workflow.delete.action;

import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import lombok.experimental.UtilityClass;

/** Whether a deleted person's Matrix account may be closed. */
@UtilityClass
public class MatrixAccountUse {

  /**
   * The Matrix id is not unique, and the other person may be a counsellor or an advice seeker of
   * any Träger. Closing the account would lock out somebody who is not deleted (#1489, #1973).
   */
  public static boolean isUsedByAnotherPerson(
      ConsultantRepository consultants, UserRepository users, String matrixUserId, String ownId) {
    if (matrixUserId == null || matrixUserId.isBlank()) {
      return false;
    }
    return TenantContext.supplyAcrossTenants(
        () ->
            consultants.findAllByMatrixUserIdAndDeleteDateIsNull(matrixUserId).stream()
                    .anyMatch(other -> !other.getId().equals(ownId))
                || users.existsByMatrixUserIdAndDeleteDateIsNullAndUserIdNot(matrixUserId, ownId));
  }
}
