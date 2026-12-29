package de.caritas.cob.userservice.api.workflow.delete.model;

import de.caritas.cob.userservice.api.model.Consultant;
import java.util.List;
import java.util.function.BooleanSupplier;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

@Data
@AllArgsConstructor
public class ConsultantDeletionWorkflowDTO {

  private Consultant consultant;
  private List<DeletionWorkflowError> deletionWorkflowErrors;

  /**
   * Whether this run may go on. A step with many rooms asks before each one, so that a run that
   * lost its lease does not work on beside the run that took over.
   */
  @EqualsAndHashCode.Exclude @ToString.Exclude private BooleanSupplier runStillOwned;

  public ConsultantDeletionWorkflowDTO(
      Consultant consultant, List<DeletionWorkflowError> deletionWorkflowErrors) {
    this(consultant, deletionWorkflowErrors, () -> true);
  }
}
