package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.adapters.web.dto.AppointmentSlotDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.PersonalReminderDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SelfBookingMedium;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionAppointmentDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionAppointmentSummaryDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionAppointmentTimeDTO;
import de.caritas.cob.userservice.api.service.sessionappointment.PersonalReminders;
import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentService;
import de.caritas.cob.userservice.generated.api.sessionappointment.controller.UsersApi;
import io.swagger.annotations.Api;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

/** 1:1 appointments of a conversation (ORISO-Frontend#1960). */
@RestController
@RequiredArgsConstructor
@Api(tags = "session-appointment-controller")
public class SessionAppointmentController implements UsersApi {

  private final SessionAppointmentService service;

  @Override
  public ResponseEntity<List<SessionAppointmentDTO>> getSessionAppointments(Long sessionId) {
    return ResponseEntity.ok(service.list(sessionId));
  }

  @Override
  public ResponseEntity<SessionAppointmentSummaryDTO> getSessionAppointmentSummary(Long sessionId) {
    return ResponseEntity.ok(service.summary(sessionId));
  }

  @Override
  public ResponseEntity<SessionAppointmentDTO> createSessionAppointment(
      Long sessionId, SessionAppointmentTimeDTO time) {
    return new ResponseEntity<>(service.create(sessionId, time), HttpStatus.CREATED);
  }

  @Override
  public ResponseEntity<SessionAppointmentDTO> rescheduleSessionAppointment(
      Long sessionId, UUID appointmentId, SessionAppointmentTimeDTO time) {
    return ResponseEntity.ok(service.reschedule(sessionId, appointmentId, time));
  }

  @Override
  public ResponseEntity<SessionAppointmentDTO> cancelSessionAppointment(
      Long sessionId, UUID appointmentId) {
    return ResponseEntity.ok(service.cancel(sessionId, appointmentId));
  }

  @Override
  public ResponseEntity<SessionAppointmentDTO> confirmSessionAppointment(
      Long sessionId, UUID appointmentId) {
    return ResponseEntity.ok(service.confirm(sessionId, appointmentId));
  }

  @Override
  public ResponseEntity<Void> claimSessionAppointmentExpiryNotice(
      Long sessionId, UUID appointmentId) {
    service.claimExpiryNotice(sessionId, appointmentId);
    return ResponseEntity.noContent().build();
  }

  @Override
  public ResponseEntity<SessionAppointmentDTO> declineSessionAppointment(
      Long sessionId, UUID appointmentId) {
    return ResponseEntity.ok(service.decline(sessionId, appointmentId));
  }

  /** Video and phone offer the same free time; the medium is chosen again when booking. */
  @Override
  public ResponseEntity<List<AppointmentSlotDTO>> getSessionAppointmentSlots(
      Long sessionId, OffsetDateTime from, OffsetDateTime to, SelfBookingMedium medium) {
    return ResponseEntity.ok(service.freeSlots(sessionId, from, to));
  }

  @Override
  public ResponseEntity<SessionAppointmentDTO> bookSessionAppointmentSlot(
      Long sessionId, SessionAppointmentTimeDTO time) {
    return new ResponseEntity<>(service.book(sessionId, time), HttpStatus.CREATED);
  }

  @Override
  public ResponseEntity<List<SessionAppointmentDTO>> getMyUpcomingSessionAppointments() {
    return ResponseEntity.ok(service.upcoming());
  }

  private final PersonalReminders reminders;

  @Override
  public ResponseEntity<PersonalReminderDTO> getPersonalReminder(Long sessionId, UUID id) {
    return reminders
        .get(sessionId, id)
        .map(ResponseEntity::ok)
        .orElseGet(() -> ResponseEntity.noContent().build());
  }

  @Override
  public ResponseEntity<PersonalReminderDTO> putPersonalReminder(
      Long sessionId, UUID id, PersonalReminderDTO value) {
    return ResponseEntity.ok(reminders.put(sessionId, id, value));
  }

  @Override
  public ResponseEntity<Void> deletePersonalReminder(Long sessionId, UUID id) {
    reminders.remove(sessionId, id);
    return ResponseEntity.noContent().build();
  }
}
