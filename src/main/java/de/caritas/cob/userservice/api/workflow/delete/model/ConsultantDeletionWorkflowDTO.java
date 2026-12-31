package de.caritas.cob.userservice.api.workflow.delete.model;

import de.caritas.cob.userservice.api.model.Consultant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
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

  /**
   * Group chats that stay with the account because nobody could take them over, and their rooms.
   */
  @EqualsAndHashCode.Exclude private final Set<Long> keptChatIds = new HashSet<>();

  @EqualsAndHashCode.Exclude private final Set<String> keptRoomIds = new HashSet<>();

  public ConsultantDeletionWorkflowDTO(
      Consultant consultant, List<DeletionWorkflowError> deletionWorkflowErrors) {
    this(consultant, deletionWorkflowErrors, () -> true);
  }
}
