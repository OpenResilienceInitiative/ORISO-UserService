package de.caritas.cob.userservice.api.admin.facade;

import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope.Target;
import de.caritas.cob.userservice.api.admin.service.consultant.ConsultantAdminService;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.CircleDecision;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.Preview;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.facade.DeleteCircleFacade;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.service.deletionsettings.StaffCircleRule;
import de.caritas.cob.userservice.api.service.notification.CircleTakeoverNotificationService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletedCounsellorMatrixAccountService;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** An admin deletes a counsellor's account with the delete dialog (ORISO-Frontend#2974). */
@Service
@RequiredArgsConstructor
public class ConsultantDeletionFacade {

  private final @NonNull AdminScope adminScope;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull StaffCircleService staffCircleService;
  private final @NonNull ConsultantAdminService consultantAdminService;
  private final @NonNull DeleteCircleFacade deleteCircleFacade;
  private final @NonNull CircleTakeoverNotificationService takeoverNotifications;
  private final @NonNull DeletedCounsellorMatrixAccountService matrixAccounts;

  /** What the dialog has to say and ask before the account is deleted. */
  public Preview preview(String consultantId) {
    adminScope.assertMay(Target.counsellor(consultantId));
    if (consultantRepository.findByIdAndDeleteDateIsNull(consultantId).isEmpty()) {
      throw new NotFoundException("Consultant with id %s does not exist", consultantId);
    }
    return staffCircleService.preview(consultantId);
  }

  /**
   * Not transactional: the notices are written once the deletion has committed, so nobody reads of
   * a cancelled circle that is still there, or of a takeover that was rolled back.
   */
  public void deleteNow(
      String consultantId,
      boolean forceDeleteSessions,
      StaffCircleRule shownRule,
      List<CircleDecision> circleDecisions) {
    adminScope.assertMay(Target.counsellor(consultantId));
    var outcome =
        consultantAdminService.deleteConsultantNow(
            consultantId, forceDeleteSessions, shownRule, circleDecisions);
    // First, and only now: Matrix is not rolled back with the database.
    matrixAccounts.close(consultantId);
    outcome
        .deletedCircles()
        .forEach(circle -> deleteCircleFacade.publishCancelled(circle, consultantId));
    outcome
        .handedOver()
        .forEach(circle -> takeoverNotifications.notifyNewOwner(circle, consultantId));
  }

  /** The former request, which says nothing about the circles and leaves 48 hours to cancel. */
  public void deleteWithTimeToCancel(String consultantId, boolean forceDeleteSessions) {
    adminScope.assertMay(Target.counsellor(consultantId));
    consultantAdminService.markConsultantForDeletionWithoutDecision(
        consultantId, forceDeleteSessions);
  }
}
