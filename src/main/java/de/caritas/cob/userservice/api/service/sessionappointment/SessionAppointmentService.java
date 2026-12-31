package de.caritas.cob.userservice.api.service.sessionappointment;

import de.caritas.cob.userservice.api.adapters.web.dto.AppointmentKind;
import de.caritas.cob.userservice.api.adapters.web.dto.AppointmentSlotDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionAppointmentCounterpartDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionAppointmentDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionAppointmentSummaryDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionAppointmentTimeDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SlotBookingMode;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.model.SessionAppointmentSummary;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.DirectInvitationMemberRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentSummaryRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.CaseHandoverService;
import de.caritas.cob.userservice.api.service.appointmentcrypto.EncryptedColumn;
import de.caritas.cob.userservice.api.service.appointmentdelegation.AppointmentDelegationService;
import de.caritas.cob.userservice.api.service.calendar.CounsellorFreeTime;
import de.caritas.cob.userservice.api.service.calendar.FreeSlot.BookingMode;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Lifecycle of the 1:1 appointments of a conversation (ADR-020, ORISO-Frontend#1960). Works from
 * this service's own table alone.
 *
 * <p>The responsible counsellors are the session's counsellor and whoever holds a live co-access
 * grant through a case handover. They create and move; they and the asker read and cancel. Anybody
 * else gets the same 404 as for a session that does not exist. A finished or archived session
 * refuses create and move with 409; cancel stays allowed. No Matrix notice is posted here: the
 * backend holds no Megolm keys and cannot post into an encrypted room.
 *
 * <p>Self-booking (ORISO-Frontend#1050, ADR-020 §4): the asker of a running conversation reads the
 * free slots of its counsellor and books one of them as a video or phone appointment. The slot is
 * checked again while the counsellor's row is locked, so two askers never get the same time. The
 * counsellor learns of it like the asker learns of a counsellor's appointment: from the notice the
 * Frontend posts into the conversation, and from the appointment in their calendar.
 *
 * <p>Sprechstunden and requests (ORISO-Frontend#2287): a slot the counsellor does not accept
 * automatically, or one inside their notice period, is booked as REQUESTED. A request takes the
 * time like a scheduled appointment and counts as the conversation's one appointment; the
 * counsellor of the conversation confirms it (SCHEDULED, the time checked again under the same
 * locks) or declines it (DECLINED, the time is free again). A request is not moved: it is confirmed
 * or declined first.
 */
@Service
@RequiredArgsConstructor
public class SessionAppointmentService {

  static final int SESSION_LIST_LIMIT = 100;
  static final int UPCOMING_LIMIT = 50;
  private static final String NOT_FOUND = "Session appointment not found.";
  private static final long LEGACY_TENANT = 1L;
  private static final Set<SessionStatus> FINISHED =
      Set.of(SessionStatus.DONE, SessionStatus.IN_ARCHIVE);
  static final Duration MAX_SLOT_WINDOW = Duration.ofDays(14);
  private static final Set<AppointmentKind> SELF_BOOKABLE =
      Set.of(AppointmentKind.VIDEO, AppointmentKind.PHONE);

  private final SessionAppointmentRepository appointments;
  private final SessionRepository sessions;
  private final AuthenticatedUser caller;
  private final CaseHandoverService caseHandovers;
  private final CounsellorFreeTime freeTime;
  private final ConsultantRepository consultants;
  private final DirectInvitationMemberRepository invitationMembers;
  private final AppointmentDelegationService delegation;
  private final AppointmentStatisticsRecorder statistics;
  private final SessionAppointmentSummaryRepository summaries;
  private final PlatformTransactionManager transactionManager;
  private final UsernameTranscoder usernameTranscoder = new UsernameTranscoder();

  @Transactional(readOnly = true)
  public List<SessionAppointmentDTO> list(Long sessionId) {
    var session = sessionOfReader(sessionId);
    return appointments
        .findNewestOfSession(session.getId(), PageRequest.of(0, SESSION_LIST_LIMIT))
        .stream()
        .map(this::toDto)
        .toList();
  }

  /**
   * What the conversation keeps of its appointments (ADR-042 §5, UserService#1880): the stored
   * summary of those counted so far, plus those that ended in the last minutes and are not yet
   * counted, so the number never lags behind the list.
   */
  @Transactional(readOnly = true)
  public SessionAppointmentSummaryDTO summary(Long sessionId) {
    var session = sessionOfReader(sessionId);
    var stored = summaries.findById(session.getId());
    var count = stored.map(SessionAppointmentSummary::getAppointmentCount).orElse(0);
    var last =
        stored.map(SessionAppointmentSummary::getLastDate).map(LocalDate::parse).orElse(null);
    var now = Instant.now();
    for (var appointment : appointments.findAllOfSession(session.getId())) {
      if (appointment.getStatus() == Status.SCHEDULED
          && !appointment.isStatRecorded()
          && !appointment.getEndTime().isAfter(now)) {
        count++;
        var day = SessionAppointmentSummaryWriter.dayOf(appointment);
        if (last == null || day.isAfter(last)) {
          last = day;
        }
      }
    }
    return new SessionAppointmentSummaryDTO().appointmentCount(count).lastAppointmentDate(last);
  }

  /**
   * Schedules an appointment, once: a create that names the time of an appointment the conversation
   * already has scheduled returns that appointment. A save whose answer got lost on the way is
   * pressed again, and the second press must not put the same appointment into the calendar twice.
   * A kind sent with the repeat is taken over, as a move would. A new appointment without a kind is
   * refused.
   *
   * <p>The conversation's row is locked first, so two creates of one conversation run one after
   * another. READ_COMMITTED, as for {@link #book}: the conversation is read before the lock, and at
   * REPEATABLE READ the look for the existing appointment would read a snapshot older than the
   * create that held the lock meanwhile.
   */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public SessionAppointmentDTO create(Long sessionId, SessionAppointmentTimeDTO time) {
    var session = sessionOfParticipant(sessionId);
    requireResponsibleCounsellor(session);
    requireNotFinished(session);
    requireValidTime(time);
    sessions.findByIdForUpdate(session.getId());
    var existing =
        appointments.findScheduledOfSessionAt(
            session.getId(), storedInstant(time.getStartTime()), storedInstant(time.getEndTime()));
    if (!existing.isEmpty()) {
      var scheduled = existing.get(0);
      applyKind(scheduled, time);
      return toDto(scheduled);
    }
    // ORISO-UserService#1000 (ADR-032): every 1:1 appointment says how it takes place. Only a
    // new one is refused; the repeat of a stored one above keeps its kind.
    if (time.getKind() == null) {
      throw new BadRequestException("An appointment names how it takes place (kind).");
    }
    var appointment = new SessionAppointment();
    appointment.setSession(session);
    appointment.setStatus(Status.SCHEDULED);
    applyTime(appointment, time);
    applyKind(appointment, time);
    return toDto(appointments.save(appointment));
  }

  /**
   * READ COMMITTED, as every path that retracts a counted appointment: the summary's last date is
   * read again under the summary's lock and must see what the recorder committed meanwhile
   * (CodeRabbit on #1884).
   */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public SessionAppointmentDTO reschedule(
      Long sessionId, UUID appointmentId, SessionAppointmentTimeDTO time) {
    var session = sessionOfParticipant(sessionId);
    requireResponsibleCounsellor(session);
    requireNotFinished(session);
    var appointment = appointmentOf(session, appointmentId);
    if (appointment.getStatus() != Status.SCHEDULED) {
      throw new ConflictException(
          "Only a scheduled appointment is moved; a request is confirmed or declined first.");
    }
    statistics.retract(appointment);
    applyTime(appointment, time);
    applyKind(appointment, time);
    return toDto(appointment);
  }

  /** READ COMMITTED, as {@link #reschedule}. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public SessionAppointmentDTO cancel(Long sessionId, UUID appointmentId) {
    var session = sessionOfCanceller(sessionId);
    var appointment = appointmentOf(session, appointmentId);
    // A repeated cancel changes nothing: retracting again would move the counted cancellation to
    // the conversation's current counsellor.
    if (appointment.getStatus() != Status.DECLINED && appointment.getStatus() != Status.CANCELLED) {
      statistics.retract(appointment);
      appointment.setStatus(Status.CANCELLED);
    }
    return toDto(appointment);
  }

  /** The slots the asker may book with the counsellor of the session, earliest first. */
  @Transactional(readOnly = true)
  public List<AppointmentSlotDTO> freeSlots(
      Long sessionId, OffsetDateTime from, OffsetDateTime to) {
    if (from == null || to == null || !from.isBefore(to)) {
      throw new BadRequestException("The slot window must start before it ends.");
    }
    if (Duration.between(from, to).compareTo(MAX_SLOT_WINDOW) > 0) {
      throw new BadRequestException("The slot window must not exceed 14 days.");
    }
    var session = selfBookableSession(sessionId);
    return freeTime
        .slots(session.getConsultant().getId(), from.toInstant(), to.toInstant())
        .stream()
        .map(
            slot ->
                new AppointmentSlotDTO()
                    .startTime(slot.start().atOffset(ZoneOffset.UTC))
                    .endTime(slot.end().atOffset(ZoneOffset.UTC))
                    .bookingMode(SlotBookingMode.valueOf(slot.mode().name())))
        .toList();
  }

  /**
   * Books one offered slot for the asker. The counsellor's row is locked first, so bookings with
   * one counsellor run one after another; the slot is then checked against the free time and, with
   * a locking read, against the appointments another booking committed meanwhile. READ_COMMITTED:
   * the conversation is read before the lock, and at REPEATABLE READ that read would pin a snapshot
   * older than Sprechstunden or booking settings the counsellor changed under the same row lock
   * meanwhile; every read after the lock must see them. Run again when a lock conflict aborts it
   * ({@link LockConflictRetry}).
   */
  public SessionAppointmentDTO book(Long sessionId, SessionAppointmentTimeDTO time) {
    return LockConflictRetry.inReadCommitted(transactionManager, () -> bookOnce(sessionId, time));
  }

  private SessionAppointmentDTO bookOnce(Long sessionId, SessionAppointmentTimeDTO time) {
    var session = selfBookableSession(sessionId);
    if (time.getKind() == null || !SELF_BOOKABLE.contains(time.getKind())) {
      throw new BadRequestException("A booked appointment takes place by video or phone.");
    }
    var start = time.getStartTime().toInstant();
    var end = time.getEndTime().toInstant();
    if (!end.isAfter(start)) {
      throw new BadRequestException("The end of an appointment must be after its start.");
    }
    var consultantId = session.getConsultant().getId();
    // Inside the minimum lead time only a one-off's slot after its own notice
    // (ORISO-Frontend#2494).
    if (!freeTime.isInsideBookingWindow(consultantId, start, end)) {
      throw new ConflictException(
          "The start lies inside the lead time or beyond the booking horizon.",
          HttpStatusExceptionReason.SLOT_OUTSIDE_BOOKING_WINDOW);
    }
    lockCounsellorAndConversation(consultantId, session);
    // The appointment rows last, in one statement (see the repository); the conversation's own
    // rows are among them by its id.
    var locked =
        appointments.lockTakingOfConsultantAndSession(
            consultantId,
            caseHandovers.sessionIdsWithActiveCoAccess(consultantId),
            session.getId());
    // One upcoming appointment per conversation: an asker cannot flood the counsellor's calendar.
    var now = Instant.now();
    if (locked.stream()
        .anyMatch(
            a ->
                session.getId().equals(a.getSession().getId())
                    && SessionAppointmentRepository.isUpcoming(a, now))) {
      throw new ConflictException(
          "This conversation already has an upcoming appointment.",
          HttpStatusExceptionReason.SELF_BOOKING_LIMIT_REACHED);
    }
    // The locking read comes before the free-time read: the times are checked in memory (ADR-042
    // §4), and a query hands back an entity already in the persistence context with the times it
    // was first read with. Read first under the lock, every later read sees the committed times
    // (Codex review on #1884).
    var taken =
        locked.stream().filter(SessionAppointmentRepository.overlapping(start, end)).toList();
    var offered = freeTime.offeredSlot(consultantId, start, end);
    if (offered.isEmpty() || !taken.isEmpty()) {
      throw new ConflictException("This time is not free any more.");
    }
    var appointment = new SessionAppointment();
    appointment.setSession(session);
    appointment.setStatus(
        offered.get().mode() == BookingMode.INSTANT ? Status.SCHEDULED : Status.REQUESTED);
    appointment.setStartTime(start);
    appointment.setEndTime(end);
    appointment.setKind(SessionAppointment.Kind.valueOf(time.getKind().name()));
    return toDto(appointments.save(appointment));
  }

  /**
   * The counsellor of the conversation confirms an advice seeker's request. The counsellor's row is
   * locked first, as for a booking, and the time is checked again: it must still lie ahead and
   * nothing but the request itself may take it, also not a booking committed meanwhile.
   * READ_COMMITTED, as for {@link #book}: the locked rows are found by a plain read that must see
   * what other transactions committed after the conversation was read. Run again when a lock
   * conflict aborts it ({@link LockConflictRetry}).
   */
  public SessionAppointmentDTO confirm(Long sessionId, UUID appointmentId) {
    return LockConflictRetry.inReadCommitted(
        transactionManager, () -> confirmOnce(sessionId, appointmentId));
  }

  private SessionAppointmentDTO confirmOnce(Long sessionId, UUID appointmentId) {
    var session = sessionOfParticipant(sessionId);
    requireConversationsCounsellor(session);
    if (session.getConsultant() == null) {
      throw new ConflictException(
          "The conversation has no counsellor whose time could be taken.",
          HttpStatusExceptionReason.REQUESTED_TIME_TAKEN);
    }
    var consultantId = session.getConsultant().getId();
    // Counsellor, conversation, then the taking rows with the request among them, as a booking
    // takes them (CodeRabbit on #1884).
    lockCounsellorAndConversation(consultantId, session);
    var locked =
        appointments.lockTakingOfConsultantAndSession(
            consultantId,
            caseHandovers.sessionIdsWithActiveCoAccess(consultantId),
            session.getId());
    var appointment = requestOf(session, appointmentId);
    var start = appointment.getStartTime();
    var end = appointment.getEndTime();
    var others =
        locked.stream()
            .filter(SessionAppointmentRepository.overlapping(start, end))
            .filter(other -> !other.getId().equals(appointment.getId()))
            .toList();
    if (!start.isAfter(Instant.now())
        || !others.isEmpty()
        || !freeTime.isFreeBesides(consultantId, start, end, appointment.getId())) {
      throw new ConflictException(
          "The requested time is not free any more.",
          HttpStatusExceptionReason.REQUESTED_TIME_TAKEN);
    }
    appointment.setStatus(Status.SCHEDULED);
    return toDto(appointment);
  }

  /**
   * The counsellor's row, then the conversation's (review on #1884): two bookings of one
   * conversation run one after another, also when it has no appointment row to lock yet. Counsellor
   * before conversation, as the enquiry revocations take them; a handover and create() take only
   * the conversation's row, and no path locks a conversation before its counsellor. The
   * conversation was read before the locks: one handed over meanwhile is refused, since the
   * counsellor locked is no longer its counsellor.
   */
  private void lockCounsellorAndConversation(String consultantId, Session session) {
    consultants.lockConsultant(consultantId);
    if (!sessions
        .lockAndFindConsultantIdOf(session.getId())
        .filter(consultantId::equals)
        .isPresent()) {
      throw new ConflictException("The conversation was handed over meanwhile.");
    }
  }

  /** The counsellor of the conversation declines an advice seeker's request; the time is free. */
  @Transactional
  public SessionAppointmentDTO decline(Long sessionId, UUID appointmentId) {
    var session = sessionOfParticipant(sessionId);
    requireConversationsCounsellor(session);
    var appointment = requestOf(session, appointmentId);
    appointment.setStatus(Status.DECLINED);
    return toDto(appointment);
  }

  /**
   * A participant's client claims the conversation notice of an automatically declined request
   * (#2287) before posting it, so it is posted once. 409 when there is none (any more).
   */
  @Transactional
  public void claimExpiryNotice(Long sessionId, UUID appointmentId) {
    var session = sessionOfParticipant(sessionId);
    appointmentOf(session, appointmentId);
    if (appointments.claimExpiryNotice(appointmentId) != 1) {
      throw new ConflictException("This appointment has no expiry notice to post.");
    }
  }

  private SessionAppointment requestOf(Session session, UUID appointmentId) {
    var appointment = appointmentOf(session, appointmentId);
    if (appointment.getStatus() != Status.REQUESTED) {
      throw new ConflictException(
          "Only a request waiting for the counsellor is confirmed or declined.",
          HttpStatusExceptionReason.APPOINTMENT_NOT_REQUESTED);
    }
    return appointment;
  }

  @Transactional(readOnly = true)
  public List<SessionAppointmentDTO> upcoming() {
    var page = PageRequest.of(0, UPCOMING_LIMIT);
    var now = Instant.now();
    var rows =
        caller.isConsultant()
            ? appointments.findUpcomingOfConsultant(
                caller.getUserId(),
                caseHandovers.sessionIdsWithActiveCoAccess(caller.getUserId()),
                now,
                page)
            : appointments.findUpcomingOfAsker(caller.getUserId(), now, page);
    return rows.stream().map(this::toDto).toList();
  }

  private Session sessionOfParticipant(Long sessionId) {
    return sessions
        .findById(sessionId)
        .filter(this::isInCallersTenant)
        .filter(found -> isResponsibleCounsellor(found) || isAsker(found))
        .orElseThrow(() -> new NotFoundException(NOT_FOUND));
  }

  /**
   * ORISO-Frontend#2712 (ADR-023): cancelling also opens to a colleague the absent counsellor of
   * the conversation lets manage her appointments in its agency. Only cancelling: she does not
   * become a participant of the conversation for anything else.
   */
  private Session sessionOfCanceller(Long sessionId) {
    return sessions
        .findById(sessionId)
        .filter(this::isInCallersTenant)
        .filter(
            found ->
                isResponsibleCounsellor(found) || isAsker(found) || isAppointmentDelegate(found))
        .orElseThrow(() -> new NotFoundException(NOT_FOUND));
  }

  /**
   * Only while the counsellor of the conversation is absent today (existing absence model,
   * ORISO-Frontend#2303): a colleague never cancels for a counsellor who is at work. Interim rule
   * until the product owner decides between this gate and an explicit opt-in.
   */
  private boolean isAppointmentDelegate(Session session) {
    return caller.isConsultant()
        && session.getConsultant() != null
        && session.getConsultant().isAbsent()
        && delegation.mayManageAppointmentsOf(
            session.getConsultant().getId(), session.getAgencyId(), caller.getUserId());
  }

  /**
   * #1747: reading also opens to a confirmed member of the shared conversation of an appointment
   * invitation, who is not its owner. Changes keep {@link #sessionOfParticipant}.
   */
  private Session sessionOfReader(Long sessionId) {
    return sessions
        .findById(sessionId)
        .filter(this::isInCallersTenant)
        .filter(
            found -> isResponsibleCounsellor(found) || isAsker(found) || isInvitationMember(found))
        .orElseThrow(() -> new NotFoundException(NOT_FOUND));
  }

  private boolean isInvitationMember(Session session) {
    return !caller.isConsultant()
        && caller.getUserId() != null
        && invitationMembers
            .findBySessionIdAndUserId(session.getId(), caller.getUserId())
            .filter(
                de.caritas.cob.userservice.api.service.agencyinvitelink.DirectInvitationMemberships
                    ::isMember)
            .isPresent();
  }

  private boolean isInCallersTenant(Session session) {
    var callerTenant = caller.getTenantId();
    if (callerTenant == null) {
      return true;
    }
    var sessionTenant = session.getTenantId() == null ? LEGACY_TENANT : session.getTenantId();
    // An advice seeker's own conversation may belong to another Träger (ORISO-Frontend#3066).
    return callerTenant.equals(sessionTenant) || (!caller.isConsultant() && isAsker(session));
  }

  private boolean isResponsibleCounsellor(Session session) {
    if (!caller.isConsultant()) {
      return false;
    }
    return (session.getConsultant() != null
            && Objects.equals(session.getConsultant().getId(), caller.getUserId()))
        || caseHandovers.hasActiveCoAccess(session.getId(), caller.getUserId());
  }

  private boolean isAsker(Session session) {
    return !caller.isConsultant()
        && Objects.equals(session.getUser().getUserId(), caller.getUserId());
  }

  /**
   * A request is answered by the counsellor the conversation is assigned to (#2287): a colleague
   * with co-access may schedule, but not decide on what the asker asked of the counsellor.
   */
  private void requireConversationsCounsellor(Session session) {
    if (!caller.isConsultant()
        || session.getConsultant() == null
        || !Objects.equals(session.getConsultant().getId(), caller.getUserId())) {
      throw new ForbiddenException("Only the counsellor of the conversation answers a request.");
    }
  }

  private void requireResponsibleCounsellor(Session session) {
    if (!isResponsibleCounsellor(session)) {
      throw new ForbiddenException("Only a responsible counsellor schedules appointments.");
    }
  }

  /**
   * The session of the calling asker, running and with a counsellor. Strangers get the 404 of a
   * session that does not exist, its counsellors a 403: they schedule, they do not self-book.
   */
  private Session selfBookableSession(Long sessionId) {
    var session = sessionOfParticipant(sessionId);
    if (!isAsker(session)) {
      throw new ForbiddenException("Only the asker of the conversation books a free slot.");
    }
    if (session.getStatus() != SessionStatus.IN_PROGRESS || session.getConsultant() == null) {
      throw new ConflictException("Only a running conversation with a counsellor takes bookings.");
    }
    return session;
  }

  private void requireNotFinished(Session session) {
    if (FINISHED.contains(session.getStatus())) {
      throw new ConflictException("A finished conversation takes no new or moved appointments.");
    }
  }

  private SessionAppointment appointmentOf(Session session, UUID appointmentId) {
    return appointments
        .findOfSessionForUpdate(appointmentId, session.getId())
        .orElseThrow(() -> new NotFoundException(NOT_FOUND));
  }

  private void applyTime(SessionAppointment appointment, SessionAppointmentTimeDTO time) {
    requireValidTime(time);
    appointment.setStartTime(storedInstant(time.getStartTime()));
    appointment.setEndTime(storedInstant(time.getEndTime()));
  }

  /**
   * In the precision the entity stores ({@link EncryptedColumn#atStoredPrecision}): a repeated
   * create looks for the stored appointment with the time as it was stored (CodeRabbit on #1884).
   */
  static Instant storedInstant(OffsetDateTime time) {
    return EncryptedColumn.atStoredPrecision(time.toInstant());
  }

  private void requireValidTime(SessionAppointmentTimeDTO time) {
    var start = storedInstant(time.getStartTime());
    var end = storedInstant(time.getEndTime());
    if (!end.isAfter(start)) {
      throw new BadRequestException("The end of an appointment must be after its start.");
    }
    if (!start.isAfter(Instant.now())) {
      throw new BadRequestException("An appointment must start in the future.");
    }
  }

  /** A request without a kind leaves the stored one alone, so a plain move keeps it. */
  private void applyKind(SessionAppointment appointment, SessionAppointmentTimeDTO time) {
    if (time.getKind() != null) {
      appointment.setKind(SessionAppointment.Kind.valueOf(time.getKind().name()));
    }
  }

  private SessionAppointmentDTO toDto(SessionAppointment appointment) {
    return new SessionAppointmentDTO()
        .id(appointment.getId())
        .sessionId(appointment.getSession().getId())
        .startTime(appointment.getStartTime().atOffset(ZoneOffset.UTC))
        .endTime(appointment.getEndTime().atOffset(ZoneOffset.UTC))
        .status(SessionAppointmentDTO.StatusEnum.fromValue(appointment.getStatus().name()))
        .kind(
            appointment.getKind() == null
                ? null
                : AppointmentKind.valueOf(appointment.getKind().name()))
        .expired(appointment.isAutoDeclined() ? Boolean.TRUE : null)
        .noticePending(appointment.isNoticePending() ? Boolean.TRUE : null)
        .counterpart(counterpartOf(appointment.getSession()));
  }

  private SessionAppointmentCounterpartDTO counterpartOf(Session session) {
    if (caller.isConsultant()) {
      return new SessionAppointmentCounterpartDTO()
          .username(usernameTranscoder.decodeUsername(session.getUser().getUsername()));
    }
    var consultant = session.getConsultant();
    return consultant == null
        ? null
        : new SessionAppointmentCounterpartDTO()
            .username(usernameTranscoder.decodeUsername(consultant.getUsername()))
            .displayName(consultant.getDisplayName());
  }
}
