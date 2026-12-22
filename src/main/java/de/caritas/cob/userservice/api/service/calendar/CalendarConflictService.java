package de.caritas.cob.userservice.api.service.calendar;

import de.caritas.cob.userservice.api.model.CalendarBlocker;
import de.caritas.cob.userservice.api.model.CalendarBlocker.Source;
import de.caritas.cob.userservice.api.model.CalendarBookingSetting;
import de.caritas.cob.userservice.api.model.CalendarConflict;
import de.caritas.cob.userservice.api.model.CalendarConflict.Reason;
import de.caritas.cob.userservice.api.model.CalendarConflict.Status;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.port.out.CalendarBlockerRepository;
import de.caritas.cob.userservice.api.port.out.CalendarBookingSettingRepository;
import de.caritas.cob.userservice.api.port.out.CalendarConflictRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Keeps the conflicts between a counsellor's own blockers and their confirmed 1:1 appointments
 * (ADR-020, ORISO-UserService#1000). A blocker saved over an appointment opens a conflict; moving
 * or removing the blocker closes it. What happens to the appointment (moved, cancelled) is not
 * hooked into every write path: whoever reads the open conflicts checks them against the two rows
 * as they are now, and the sweep closes the ones that no longer hold.
 *
 * <p>Only blockers the counsellor entered open a conflict. Imported busy times are replaced as a
 * whole on every import and have no lasting identity to hang a deadline on.
 */
@Service
@RequiredArgsConstructor
public class CalendarConflictService {

  private final CalendarConflictRepository conflicts;
  private final SessionAppointmentRepository appointments;
  private final CalendarBlockerRepository blockers;
  private final CalendarBookingSettingRepository settings;

  /** An open conflict as it stands now, with the two rows it is about. */
  public record Open(CalendarConflict conflict, SessionAppointment appointment, Instant deadline) {}

  /**
   * After a blocker was created or moved: opens a conflict with every confirmed appointment of the
   * counsellor's own conversations it now overlaps and that has not started, and closes the ones it
   * no longer overlaps. Runs in the blocker's transaction. Saving it again changes nothing.
   */
  @Transactional
  public List<CalendarConflict> blockerSaved(CalendarBlocker blocker, Instant now) {
    if (blocker.getSource() != Source.ORISO) {
      return List.of();
    }
    var overlapped = new HashMap<UUID, SessionAppointment>();
    for (var appointment : appointments.findOwnActive(blocker.getConsultantId())) {
      if (isConfirmedAndUpcoming(appointment, now) && overlaps(blocker, appointment)) {
        overlapped.put(appointment.getId(), appointment);
      }
    }
    var open = new ArrayList<CalendarConflict>();
    for (var existing : conflicts.findByBlockerIdAndStatus(blocker.getId(), Status.OPEN)) {
      if (overlapped.remove(existing.getAppointmentId()) != null) {
        open.add(existing);
      } else {
        existing.close(Status.RESOLVED, Reason.NO_LONGER_OVERLAPPING, now);
      }
    }
    if (overlapped.isEmpty()) {
      return open;
    }
    int within = resolveWithinMinutesOf(blocker.getConsultantId());
    for (var appointment : overlapped.values()) {
      var conflict = new CalendarConflict();
      conflict.setConsultantId(blocker.getConsultantId());
      conflict.setTenantId(blocker.getTenantId());
      conflict.setBlockerId(blocker.getId());
      conflict.setAppointmentId(appointment.getId());
      conflict.setStatus(Status.OPEN);
      conflict.setResolveWithinMinutes(within);
      conflict.setCreateDate(now);
      open.add(conflicts.save(conflict));
    }
    return open;
  }

  /** After a blocker was removed: its open conflicts are resolved. */
  @Transactional
  public void blockerRemoved(UUID blockerId, Instant now) {
    for (var conflict : conflicts.findByBlockerIdAndStatus(blockerId, Status.OPEN)) {
      conflict.close(Status.RESOLVED, Reason.BLOCKER_REMOVED, now);
    }
  }

  /**
   * The counsellor's open conflicts that still hold: the appointment is still confirmed and the
   * blocker still lies over it. Read-only; a conflict that no longer holds is left for the sweep to
   * close and simply not shown.
   */
  @Transactional(readOnly = true)
  public List<Open> openOf(String consultantId) {
    var open = conflicts.findByConsultantIdAndStatus(consultantId, Status.OPEN);
    if (open.isEmpty()) {
      return List.of();
    }
    Map<UUID, SessionAppointment> own = new HashMap<>();
    for (var appointment : appointments.findOwnActive(consultantId)) {
      own.put(appointment.getId(), appointment);
    }
    Map<UUID, CalendarBlocker> ownBlockers = new HashMap<>();
    for (var blocker : blockers.findOfConsultant(consultantId)) {
      ownBlockers.put(blocker.getId(), blocker);
    }
    var holding = new ArrayList<Open>();
    for (var conflict : open) {
      var appointment = own.get(conflict.getAppointmentId());
      var blocker = ownBlockers.get(conflict.getBlockerId());
      if (why(appointment, blocker) == null) {
        holding.add(new Open(conflict, appointment, conflict.deadline(appointment.getStartTime())));
      }
    }
    return holding;
  }

  /** Why a conflict between the two no longer holds; null while it does. */
  static Reason why(SessionAppointment appointment, CalendarBlocker blocker) {
    if (appointment == null || appointment.getStatus() != SessionAppointment.Status.SCHEDULED) {
      return Reason.APPOINTMENT_NOT_SCHEDULED;
    }
    if (blocker == null) {
      return Reason.BLOCKER_REMOVED;
    }
    // A case handed over belongs to another counsellor's calendar: the former counsellor's
    // blocker must not cancel it.
    var session = appointment.getSession();
    var responsible = session == null ? null : session.getConsultant();
    if (responsible == null || !responsible.getId().equals(blocker.getConsultantId())) {
      return Reason.COUNSELLOR_CHANGED;
    }
    return overlaps(blocker, appointment) ? null : Reason.NO_LONGER_OVERLAPPING;
  }

  /** The counsellor's time to resolve a conflict, in minutes; one week when never set. */
  public int resolveWithinMinutesOf(String consultantId) {
    return settings
        .findById(consultantId)
        .map(CalendarBookingSetting::getConflictMinutes)
        .orElse(CalendarConflict.DEFAULT_RESOLVE_WITHIN_MINUTES);
  }

  private static boolean isConfirmedAndUpcoming(SessionAppointment appointment, Instant now) {
    return appointment.getStatus() == SessionAppointment.Status.SCHEDULED
        && appointment.getStartTime().isAfter(now);
  }

  static boolean overlaps(CalendarBlocker blocker, SessionAppointment appointment) {
    return blocker.getStartTime().isBefore(appointment.getEndTime())
        && appointment.getStartTime().isBefore(blocker.getEndTime());
  }
}
