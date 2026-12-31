package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Status;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.service.CaseHandoverRetentionService;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Keeps the case handover log when a counsellor's account is deleted (ORISO-Frontend#2974): it is
 * deleted by its own retention period only ({@link CaseHandoverRetentionService}, ADR-049 D7). The
 * record loses the reference to the account and keeps the bare id, without a name. What still
 * waited for the counsellor, or gave them access, ends.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DetachCaseHandoverRequestsFromConsultantAction
    implements ActionCommand<ConsultantDeletionWorkflowDTO> {

  private static final Set<Status> PENDING =
      Set.of(Status.PENDING, Status.PENDING_RECIPIENT_ACCEPTANCE, Status.PENDING_CLIENT_CONSENT);

  private final @NonNull CaseHandoverRequestRepository requests;
  private final @NonNull PlatformTransactionManager transactionManager;

  @Override
  public void execute(ConsultantDeletionWorkflowDTO actionTarget) {
    var consultantId = actionTarget.getConsultant().getId();
    try {
      new TransactionTemplate(transactionManager)
          .executeWithoutResult(
              status -> {
                var records =
                    Stream.of(
                            requests.findByRequesterConsultantId(consultantId),
                            requests.findByPreviousConsultantId(consultantId),
                            requests.findByInitiatorConsultantId(consultantId))
                        .flatMap(java.util.List::stream)
                        .collect(Collectors.toSet());
                records.forEach(request -> detach(request, consultantId));
                requests.saveAll(records);
              });
    } catch (RuntimeException e) {
      log.error("UserService delete workflow error: ", e);
      actionTarget
          .getDeletionWorkflowErrors()
          .add(
              DeletionWorkflowError.builder()
                  .deletionSourceType(CONSULTANT)
                  // The records are content the account row must wait for, like drafts.
                  .deletionTargetType(DeletionTargetType.USER_CONTENT)
                  .identifier(consultantId)
                  .reason("Could not detach case handover requests from consultant")
                  .timestamp(nowInUtc())
                  .build());
    }
  }

  private static void detach(CaseHandoverRequest request, String consultantId) {
    var wasRequester = is(request.getRequesterConsultant(), consultantId);
    if (PENDING.contains(request.getStatus())) {
      end(request, Status.WITHDRAWN);
    } else if (wasRequester && grantsAccessForNow(request)) {
      end(request, Status.EXPIRED);
    }
    if (wasRequester) {
      request.setRequesterConsultant(null);
      request.setDeletedRequesterId(consultantId);
    }
    if (is(request.getPreviousConsultant(), consultantId)) {
      request.setPreviousConsultant(null);
      request.setDeletedPreviousConsultantId(consultantId);
    }
    if (is(request.getInitiatorConsultant(), consultantId)) {
      request.setInitiatorConsultant(null);
    }
  }

  private static boolean grantsAccessForNow(CaseHandoverRequest request) {
    return request.getStatus() == Status.GRANTED_PENDING_CLIENT_OPTOUT
        || (request.getStatus() == Status.GRANTED
            && CaseHandoverRetentionService.effectiveAccessType(request)
                == CaseHandoverRequest.AccessType.CO_ACCESS);
  }

  private static void end(CaseHandoverRequest request, Status status) {
    request.setStatus(status);
    request.setResolvedAt(nowInUtc());
  }

  private static boolean is(
      de.caritas.cob.userservice.api.model.Consultant consultant, String consultantId) {
    return consultant != null && consultantId.equals(consultant.getId());
  }
}
