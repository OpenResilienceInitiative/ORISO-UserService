package de.caritas.cob.userservice.api.service.sessionappointment;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.notification.SeekerChatDeletionCancellationMailSender;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionAuditService;
import java.time.Clock;
import java.time.Instant;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * ORISO-Frontend#2974, Frank's decision of 19 Dec 2026 ("Sofort absagen + Mail"): when an advice
 * seeker deletes a chat, its appointments still to come are cancelled at once, in the transaction
 * that archives the chat. Each one gets an entry in the deletion log, and the counsellor of the
 * chat gets one cancellation mail after the commit. The mail names neither the advice seeker nor
 * the date (ORISO-UserService#1874).
 *
 * <p>Only appointments that have not ended are touched, and a request only before its start (as
 * {@link SessionAppointmentRepository#isUpcoming}): what took place stays as it was, and so do the
 * statistics of it. Both a scheduled appointment and a waiting request become CANCELLED, as when
 * the advice seeker cancels one themselves. An undo of the deletion does not bring them back.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SeekerChatDeletionAppointmentCancellation {

  private final @NonNull SessionAppointmentRepository appointments;
  private final @NonNull AppointmentStatisticsRecorder statistics;
  private final @NonNull DeletionAuditService deletionAudit;
  private final @NonNull ApplicationEventPublisher events;
  private final @NonNull Clock clock;

  /**
   * @return how many appointments were cancelled
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public int cancelOpenOf(Session session) {
    var now = Instant.now(clock);
    int cancelled = 0;
    for (SessionAppointment appointment : appointments.lockOpenOfSession(session.getId())) {
      if (!SessionAppointmentRepository.isUpcoming(appointment, now)) {
        continue;
      }
      // Not ended, so not counted yet; a no-op then, kept for the rule that every change of an
      // outcome leaves the counters first (UserService#1880).
      statistics.retract(appointment);
      appointment.setStatus(Status.CANCELLED);
      deletionAudit.recordAsCurrentActor(
          DeletionAuditTargetType.SESSION_APPOINTMENT,
          appointment.getId().toString(),
          session.getTenantId(),
          DeletionAuditOutcome.CANCELLED);
      cancelled++;
    }
    if (cancelled > 0 && session.getConsultant() != null) {
      events.publishEvent(
          new SeekerChatDeletionCancellationMailSender.Mail(session.getConsultant().getId()));
    }
    if (cancelled > 0) {
      log.info(
          "The advice seeker's deletion of session {} cancelled {} appointment(s)",
          session.getId(),
          cancelled);
    }
    return cancelled;
  }
}
