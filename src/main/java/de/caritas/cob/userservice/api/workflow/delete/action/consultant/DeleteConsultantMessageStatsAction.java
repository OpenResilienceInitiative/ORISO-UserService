package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantMessageStat;
import de.caritas.cob.userservice.api.port.out.ConsultantAppointmentStatRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.statistics.ConsultantIdentityHasher;
import de.caritas.cob.userservice.api.service.statistics.ConsultantMessageStatService;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.time.Instant;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes the {@link ConsultantMessageStat} rows of a consultant. They are keyed by a pseudonym of
 * the consultant id and used only for the consultant's own statistics tab, so they have no purpose
 * once the account is gone; before this action they stayed behind indefinitely. The appointment
 * counters (UserService#1880) are keyed by the same pseudonym and go with them, and the
 * appointments counted for the consultant no longer name them. Their appointments that settled
 * while the deletion was pending were never counted; they are marked as counted for the deleted
 * consultant, so they do not move into the next consultant's statistics.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeleteConsultantMessageStatsAction
    implements ActionCommand<ConsultantDeletionWorkflowDTO> {

  private final @NonNull ConsultantMessageStatService consultantMessageStatService;
  private final @NonNull ConsultantAppointmentStatRepository appointmentCounters;
  private final @NonNull ConsultantIdentityHasher consultantIdentityHasher;
  private final @NonNull SessionAppointmentRepository appointments;
  private final @NonNull PlatformTransactionManager transactionManager;

  /**
   * Deletes the message counts of the {@link Consultant} being deleted.
   *
   * @param actionTarget the {@link ConsultantDeletionWorkflowDTO} containing the consultant
   */
  @Override
  public void execute(ConsultantDeletionWorkflowDTO actionTarget) {
    try {
      var consultantId = actionTarget.getConsultant().getId();
      // One transaction (CodeRabbit on #1884): the workflow calls this outside one, and counters
      // deleted while the appointments still name the consultant would stay that way when the
      // last step fails. Appointments before counters, in the order a cancellation locks them
      // (appointment, then its counter), so the two cannot wait on each other. Marking the
      // settled uncounted rows belongs in the same transaction (review on #1884): a failure must
      // not leave the counsellor cleared but those rows unmarked.
      new TransactionTemplate(transactionManager)
          .executeWithoutResult(
              status -> {
                this.consultantMessageStatService.deleteForConsultant(consultantId);
                this.appointments.clearStatisticsCounsellor(consultantId);
                this.appointments.markSettledUncountedOfDeletedCounsellor(
                    consultantId, Instant.now());
                this.appointmentCounters.deleteByConsultantHmac(
                    consultantIdentityHasher.hash(consultantId));
              });
    } catch (Exception e) {
      log.error("UserService delete workflow error: ", e);
      actionTarget
          .getDeletionWorkflowErrors()
          .add(
              DeletionWorkflowError.builder()
                  .deletionSourceType(CONSULTANT)
                  .deletionTargetType(DeletionTargetType.USER_CONTENT)
                  .identifier(actionTarget.getConsultant().getId())
                  .reason("Could not delete message statistics")
                  .timestamp(nowInUtc())
                  .build());
    }
  }
}
