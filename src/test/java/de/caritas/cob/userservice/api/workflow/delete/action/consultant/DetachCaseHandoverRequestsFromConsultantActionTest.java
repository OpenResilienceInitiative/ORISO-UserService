package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Status;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.workflow.delete.action.UserContentCleanup;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

/** ORISO-Frontend#2974: the handover log outlives the counsellor until its own retention ends. */
@ExtendWith(MockitoExtension.class)
class DetachCaseHandoverRequestsFromConsultantActionTest {

  private static final String LEAVING = "leaving-counsellor";

  @Mock private CaseHandoverRequestRepository requests;
  @Mock private PlatformTransactionManager transactionManager;
  @InjectMocks private DetachCaseHandoverRequestsFromConsultantAction action;

  @Test
  void aFinishedRecordStays_withTheBareIdInsteadOfTheAccount() {
    var record = record(Status.DENIED, AccessType.TAKEOVER, LEAVING, "colleague", LEAVING);
    when(requests.findByRequesterConsultantId(LEAVING)).thenReturn(List.of(record));

    var workflow = run();

    assertThat(workflow.getDeletionWorkflowErrors()).isEmpty();
    assertThat(record.getStatus()).isEqualTo(Status.DENIED);
    assertThat(record.getResolvedAt()).isNull();
    assertThat(record.getRequesterConsultant()).isNull();
    assertThat(record.getInitiatorConsultant()).isNull();
    assertThat(record.getDeletedRequesterId()).isEqualTo(LEAVING);
    assertThat(record.getPreviousConsultant().getId()).isEqualTo("colleague");
    assertThat(record.getDeletedPreviousConsultantId()).isNull();
    verify(requests, never()).deleteAll(any());
    verify(requests, never()).delete(any());
  }

  @ParameterizedTest
  @EnumSource(
      value = Status.class,
      names = {"PENDING", "PENDING_RECIPIENT_ACCEPTANCE", "PENDING_CLIENT_CONSENT"})
  void whatStillWaitsIsWithdrawn(Status pending) {
    var record = record(pending, AccessType.TAKEOVER, "colleague", LEAVING, "colleague");
    when(requests.findByPreviousConsultantId(LEAVING)).thenReturn(List.of(record));

    run();

    assertThat(record.getStatus()).isEqualTo(Status.WITHDRAWN);
    assertThat(record.getResolvedAt()).isNotNull();
    assertThat(record.getDeletedPreviousConsultantId()).isEqualTo(LEAVING);
    assertThat(record.getRequesterConsultant().getId()).isEqualTo("colleague");
  }

  @ParameterizedTest
  @EnumSource(
      value = Status.class,
      names = {"PENDING", "PENDING_RECIPIENT_ACCEPTANCE", "PENDING_CLIENT_CONSENT"})
  void whatTheyAskedForIsWithdrawn(Status pending) {
    var record = record(pending, AccessType.TAKEOVER, LEAVING, "colleague", "colleague");
    when(requests.findByRequesterConsultantId(LEAVING)).thenReturn(List.of(record));

    run();

    assertThat(record.getStatus()).isEqualTo(Status.WITHDRAWN);
    assertThat(record.getResolvedAt()).isNotNull();
    assertThat(record.getRequesterConsultant()).isNull();
    assertThat(record.getDeletedRequesterId()).isEqualTo(LEAVING);
    assertThat(record.getPreviousConsultant().getId()).isEqualTo("colleague");
  }

  @ParameterizedTest
  @EnumSource(
      value = Status.class,
      names = {"PENDING", "PENDING_RECIPIENT_ACCEPTANCE", "PENDING_CLIENT_CONSENT"})
  void whatTheyStartedForOthersIsWithdrawn(Status pending) {
    var record = record(pending, AccessType.TAKEOVER, "colleague", "colleague", LEAVING);
    when(requests.findByInitiatorConsultantId(LEAVING)).thenReturn(List.of(record));

    run();

    assertThat(record.getStatus()).isEqualTo(Status.WITHDRAWN);
    assertThat(record.getResolvedAt()).isNotNull();
    assertThat(record.getInitiatorConsultant()).isNull();
    assertThat(record.getRequesterConsultant().getId()).isEqualTo("colleague");
  }

  @ParameterizedTest
  @CsvSource({
    "GRANTED, CO_ACCESS, EXPIRED",
    "GRANTED_PENDING_CLIENT_OPTOUT, TAKEOVER, EXPIRED",
    "GRANTED, TAKEOVER, GRANTED"
  })
  void accessThatWouldEndLaterEndsWithTheAccount(Status before, AccessType type, Status after) {
    var record = record(before, type, LEAVING, "colleague", LEAVING);
    when(requests.findByRequesterConsultantId(LEAVING)).thenReturn(List.of(record));

    run();

    assertThat(record.getStatus()).isEqualTo(after);
  }

  /** The expiry job still has to end the colleague's access and take them out of the room. */
  @Test
  void theAccessOfAColleagueGoesOn_whenThePreviousCounsellorIsDeleted() {
    var record = record(Status.GRANTED, AccessType.CO_ACCESS, "colleague", LEAVING, LEAVING);
    when(requests.findByPreviousConsultantId(LEAVING)).thenReturn(List.of(record));

    run();

    assertThat(record.getStatus()).isEqualTo(Status.GRANTED);
    assertThat(record.getPreviousConsultant()).isNull();
  }

  @Test
  void theAccountStays_whenTheRecordsCannotBeDetached() {
    doThrow(new IllegalStateException("database gone")).when(requests).saveAll(any());

    var workflow = run();

    assertThat(UserContentCleanup.failed(workflow.getDeletionWorkflowErrors())).isTrue();
  }

  private ConsultantDeletionWorkflowDTO run() {
    var workflow = new ConsultantDeletionWorkflowDTO(consultant(LEAVING), new ArrayList<>());
    action.execute(workflow);
    return workflow;
  }

  private static CaseHandoverRequest record(
      Status status, AccessType type, String requester, String previous, String initiator) {
    var record = new CaseHandoverRequest();
    record.setId(1L);
    record.setStatus(status);
    record.setAccessType(type);
    record.setRequesterConsultant(consultant(requester));
    record.setPreviousConsultant(consultant(previous));
    record.setInitiatorConsultant(consultant(initiator));
    return record;
  }

  private static Consultant consultant(String id) {
    var consultant = new Consultant();
    consultant.setId(id);
    return consultant;
  }
}
