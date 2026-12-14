package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.USER_CONTENT;
import static java.util.Collections.emptyList;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ConsultantAppointmentStatRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.statistics.ConsultantIdentityHasher;
import de.caritas.cob.userservice.api.service.statistics.ConsultantMessageStatService;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.time.Instant;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DeleteConsultantMessageStatsActionTest {

  @InjectMocks private DeleteConsultantMessageStatsAction deleteConsultantMessageStatsAction;

  @Mock private ConsultantMessageStatService consultantMessageStatService;
  @Mock private ConsultantAppointmentStatRepository appointmentCounters;
  @Mock private ConsultantIdentityHasher consultantIdentityHasher;
  @Mock private SessionAppointmentRepository appointments;
  @Mock private org.springframework.transaction.PlatformTransactionManager transactionManager;

  @Test
  void execute_Should_deleteTheMessageCountsOfTheConsultant() {
    Consultant consultant = new Consultant();
    consultant.setId("consultant-id");
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultant, emptyList());

    org.mockito.Mockito.when(consultantIdentityHasher.hash("consultant-id"))
        .thenReturn("pseudonym");

    this.deleteConsultantMessageStatsAction.execute(workflowDTO);

    verify(this.consultantMessageStatService, times(1)).deleteForConsultant("consultant-id");
    // UserService#1880: the appointment counters go with the message counts.
    verify(this.appointmentCounters, times(1)).deleteByConsultantHmac("pseudonym");
    // ... and the appointments counted for them no longer name them.
    verify(this.appointments, times(1)).clearStatisticsCounsellor("consultant-id");
    // ... and the ones that settled while the deletion was pending count for nobody (#1883).
    verify(this.appointments, times(1))
        .markSettledUncountedOfDeletedCounsellor(eq("consultant-id"), any(Instant.class));
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(0));
  }

  /** Review on #1884: the marking runs in the same transaction, after the counsellor is cleared. */
  @Test
  void execute_Should_markInTheSameTransactionAfterClearing_And_reportAFailure() {
    Consultant consultant = new Consultant();
    consultant.setId("consultant-id");
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());
    doThrow(new RuntimeException("lock wait timeout"))
        .when(this.appointments)
        .markSettledUncountedOfDeletedCounsellor(eq("consultant-id"), any(Instant.class));

    this.deleteConsultantMessageStatsAction.execute(workflowDTO);

    var order = org.mockito.Mockito.inOrder(this.transactionManager, this.appointments);
    order.verify(this.transactionManager).getTransaction(any());
    order.verify(this.appointments).clearStatisticsCounsellor("consultant-id");
    order
        .verify(this.appointments)
        .markSettledUncountedOfDeletedCounsellor(eq("consultant-id"), any(Instant.class));
    order.verify(this.transactionManager).rollback(any());
    verify(this.appointmentCounters, org.mockito.Mockito.never()).deleteByConsultantHmac(any());
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
  }

  @Test
  void execute_Should_addWorkflowError_When_deletionFails() {
    Consultant consultant = new Consultant();
    consultant.setId("consultant-id");
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());
    doThrow(new RuntimeException("db down"))
        .when(this.consultantMessageStatService)
        .deleteForConsultant("consultant-id");

    this.deleteConsultantMessageStatsAction.execute(workflowDTO);

    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
    DeletionWorkflowError error = workflowDTO.getDeletionWorkflowErrors().get(0);
    assertThat(error.getDeletionSourceType(), is(CONSULTANT));
    assertThat(error.getDeletionTargetType(), is(USER_CONTENT));
    assertThat(error.getIdentifier(), is("consultant-id"));
    assertThat(error.getTimestamp(), notNullValue());
  }

  /**
   * CodeRabbit on #1884: the three deletions run in one transaction, so a failing last step rolls
   * the cleared appointments back instead of leaving counters that no appointment names.
   */
  @Test
  void execute_Should_rollBackEveryDeletion_When_theLastStepFails() {
    Consultant consultant = new Consultant();
    consultant.setId("consultant-id");
    ConsultantDeletionWorkflowDTO workflowDTO =
        new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());
    var status = org.mockito.Mockito.mock(org.springframework.transaction.TransactionStatus.class);
    org.mockito.Mockito.when(transactionManager.getTransaction(org.mockito.ArgumentMatchers.any()))
        .thenReturn(status);
    org.mockito.Mockito.when(consultantIdentityHasher.hash("consultant-id"))
        .thenReturn("pseudonym");
    doThrow(new RuntimeException("db down"))
        .when(this.appointmentCounters)
        .deleteByConsultantHmac("pseudonym");

    this.deleteConsultantMessageStatsAction.execute(workflowDTO);

    // Appointments before counters, the order in which a cancellation locks them.
    var order = org.mockito.Mockito.inOrder(transactionManager, appointments, appointmentCounters);
    order.verify(transactionManager).getTransaction(org.mockito.ArgumentMatchers.any());
    order.verify(appointments).clearStatisticsCounsellor("consultant-id");
    order.verify(appointmentCounters).deleteByConsultantHmac("pseudonym");
    order.verify(transactionManager).rollback(status);
    verify(transactionManager, org.mockito.Mockito.never()).commit(status);
    assertThat(workflowDTO.getDeletionWorkflowErrors(), hasSize(1));
  }
}
