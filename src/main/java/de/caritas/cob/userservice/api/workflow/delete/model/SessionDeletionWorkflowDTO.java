package de.caritas.cob.userservice.api.workflow.delete.model;

import de.caritas.cob.userservice.api.model.Session;
import java.util.List;
import lombok.Data;

@Data
public class SessionDeletionWorkflowDTO {

  private Session session;
  private List<DeletionWorkflowError> deletionWorkflowErrors;

  /**
   * Keep the session row when one of its child cleanup steps failed, so a run that selects the
   * session again can retry (marked sessions of a deleted Beratungsstelle, ORISO-Admin#1524).
   */
  private boolean keepSessionOnChildFailure;

  /**
   * Set by the deletion when the session row was kept, e.g. while a supervision side room is still
   * being purged (#1117), so a caller can tell a kept session from one deleted with minor errors.
   */
  private boolean sessionKept;

  public SessionDeletionWorkflowDTO(
      Session session,
      List<DeletionWorkflowError> deletionWorkflowErrors,
      boolean keepSessionOnChildFailure) {
    this.session = session;
    this.deletionWorkflowErrors = deletionWorkflowErrors;
    this.keepSessionOnChildFailure = keepSessionOnChildFailure;
  }

  public SessionDeletionWorkflowDTO(
      Session session, List<DeletionWorkflowError> deletionWorkflowErrors) {
    this(session, deletionWorkflowErrors, false);
  }
}
