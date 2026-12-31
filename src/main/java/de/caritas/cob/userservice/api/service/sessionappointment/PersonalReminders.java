package de.caritas.cob.userservice.api.service.sessionappointment;

import de.caritas.cob.userservice.api.adapters.web.dto.PersonalReminderDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.*;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.*;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional
public class PersonalReminders {
  private final EntityManager db;
  private final AuthenticatedUser caller;
  private final ReminderOccurrenceKey occurrenceKey;

  private SessionAppointment authorized(Long sessionId, UUID id, boolean lock) {
    // Reject outsiders before looking up the appointment, including unknown IDs.
    var s = db.find(Session.class, sessionId);
    if (s == null) throw new NotFoundException("Appointment not found");
    var tenant = s.getTenantId() == null ? 1L : s.getTenantId();
    // An advice seeker's own conversation may belong to another Träger (ORISO-Frontend#3066).
    boolean own = !caller.isConsultant() && participant(s, caller.getUserId(), false);
    if (caller.getTenantId() != null && !caller.getTenantId().equals(tenant) && !own)
      throw new NotFoundException("Appointment not found");
    if (!participant(s, caller.getUserId(), caller.isConsultant()))
      throw new ForbiddenException("Only appointment participants can manage reminders");
    var a =
        db.find(
            SessionAppointment.class,
            id,
            lock ? LockModeType.PESSIMISTIC_WRITE : LockModeType.NONE);
    if (a == null || a.getSession() == null || !sessionId.equals(a.getSession().getId()))
      throw new NotFoundException("Appointment not found");
    return a;
  }

  static boolean participant(Session s, String id, boolean consultant) {
    if (id == null) return false;
    if (consultant)
      return s.getConsultant() != null
          && id.equals(s.getConsultant().getId())
          && s.getConsultant().getDeleteDate() == null;
    return s.getUser() != null
        && id.equals(s.getUser().getUserId())
        && s.getUser().getDeleteDate() == null
        && !s.getUser().isTemporaryAccount();
  }

  private Optional<PersonalReminder> find(SessionAppointment a) {
    return db
        .createQuery(
            "from PersonalReminder r where r.appointment=:a and r.personId=:p",
            PersonalReminder.class)
        .setParameter("a", a)
        .setParameter("p", caller.getUserId())
        .getResultList()
        .stream()
        .findFirst();
  }

  static boolean active(SessionAppointment a) {
    return a.getSession().getDeleteDate() == null
        && a.getSession().getStatus() != Session.SessionStatus.DONE
        && a.getSession().getStatus() != Session.SessionStatus.IN_ARCHIVE
        && a.getStatus() == SessionAppointment.Status.SCHEDULED
        && a.getStartTime().isAfter(Instant.now());
  }

  @Transactional(readOnly = true)
  public Optional<PersonalReminderDTO> get(Long sessionId, UUID id) {
    var a = authorized(sessionId, id, false);
    return active(a) ? find(a).map(PersonalReminders::dto) : Optional.empty();
  }

  private static PersonalReminderDTO dto(PersonalReminder r) {
    var channels = new ArrayList<String>();
    if (r.isPush()) channels.add("push");
    if (r.isEmail()) channels.add("email");
    return new PersonalReminderDTO().leadMinutes(r.getLeadMinutes()).channels(channels);
  }

  public PersonalReminderDTO put(Long sessionId, UUID id, PersonalReminderDTO value) {
    var a = authorized(sessionId, id, true);
    if (!active(a))
      throw new ConflictException("Only upcoming scheduled appointments accept reminders");
    var channels = value.getChannels();
    if (channels == null
        || channels.isEmpty()
        || channels.stream().anyMatch(c -> !"email".equals(c) && !"push".equals(c))
        || value.getLeadMinutes() == null
        || value.getLeadMinutes() < 1
        || value.getLeadMinutes() > 10080) throw new BadRequestException("Invalid reminder");
    if (!a.getStartTime().minusSeconds(value.getLeadMinutes() * 60L).isAfter(Instant.now()))
      throw new ConflictException("The reminder time must be in the future");
    var r = find(a).orElseGet(PersonalReminder::new);
    var start = a.getStartTime();
    var key = occurrenceKey.forClaim(id, start);
    if (key.equals(r.getMailClaim())
        || key.equals(r.getPushClaim())
        || start.equals(r.getMailStart())
        || start.equals(r.getPushStart()))
      throw new ConflictException("Reminder already processed for this time");
    r.setAppointment(a);
    r.setPersonId(caller.getUserId());
    r.setLeadMinutes(value.getLeadMinutes());
    r.setEmail(channels.contains("email"));
    r.setPush(channels.contains("push"));
    db.persist(r);
    return dto(r);
  }

  public void remove(Long sessionId, UUID id) {
    find(authorized(sessionId, id, true)).ifPresent(db::remove);
  }
}
