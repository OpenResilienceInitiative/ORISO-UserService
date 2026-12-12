package de.caritas.cob.userservice.api.service.calendar;

import de.caritas.cob.userservice.api.adapters.web.dto.CalendarConsultationOnceCreateDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CalendarConsultationOnceDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.CalendarBlocker.Source;
import de.caritas.cob.userservice.api.model.CalendarConsultationOnce;
import de.caritas.cob.userservice.api.model.CalendarConsultationOnceBlocker;
import de.caritas.cob.userservice.api.port.out.CalendarBlockerRepository;
import de.caritas.cob.userservice.api.port.out.CalendarConsultationOnceRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.service.appointmentcrypto.BlockerFingerprint;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A counsellor's one-off Sprechstunden (ORISO-Frontend#2494, product owner 23 Nov 2026): single
 * dated windows they release for booking once, at short notice, each slot bookable until its own
 * notice in minutes before its start. Such a window may lie over the counsellor's own blockers
 * (Sperrzeit) only when they confirmed it ({@code overBlocker}); otherwise the request is refused
 * with {@link HttpStatusExceptionReason#CONSULTATION_ONCE_OVER_BLOCKER}, so the frontend can warn
 * first; each other refusal names its reason in the X-Reason header too. Only the counsellor
 * themself reads, creates and removes them; anybody else gets the 404 of a one-off that does not
 * exist. Writes of one counsellor run one at a time under their row lock, the lock a booking holds
 * too.
 */
@Service
@RequiredArgsConstructor
public class CalendarConsultationOnceService {

  static final Duration MAX_LENGTH = Duration.ofHours(12);
  static final int MAX_UPCOMING = 50;
  static final Set<Integer> NOTICE_MINUTES = Set.of(0, 30, 60, 120, 720, 1440);
  private static final String NOT_FOUND = "One-off Sprechstunde not found.";

  private final AuthenticatedUser caller;
  private final CalendarConsultationOnceRepository onces;
  private final CalendarBlockerRepository blockers;
  private final ConsultantRepository consultants;
  private final Clock clock;

  /** Set only with appointment encryption on (ADR-042 §4); null keeps plaintext blocker times. */
  private BlockerFingerprint blockerFingerprint;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setBlockerFingerprint(BlockerFingerprint blockerFingerprint) {
    this.blockerFingerprint = blockerFingerprint;
  }

  /** The caller's one-offs whose end lies ahead, by start. */
  @Transactional(readOnly = true)
  public List<CalendarConsultationOnceDTO> upcoming() {
    requireConsultant();
    return onces
        .findByConsultantIdAndEndAtAfterOrderByStartAtAsc(caller.getUserId(), Instant.now(clock))
        .stream()
        .map(CalendarConsultationOnceService::toDto)
        .toList();
  }

  /**
   * Stores one one-off of the caller, its start and end cut to the whole minute; nothing is stored
   * when anything is invalid. Released over the caller's own blockers ({@code overBlocker}), it
   * keeps those blockers as they are now: only they give way to it, not one entered or moved later.
   *
   * @throws BadRequestException start or end missing
   * @throws CustomValidationHttpStatusException 400 with an X-Reason: {@code
   *     CONSULTATION_ONCE_END_NOT_AFTER_START}, {@code CONSULTATION_ONCE_END_IN_PAST}, {@code
   *     CONSULTATION_ONCE_TOO_LONG} (over 12 hours), {@code CONSULTATION_ONCE_NOTICE_NOT_OFFERED},
   *     {@code CONSULTATION_ONCE_OVERLAP} (another one-off of the caller) or {@code
   *     CONSULTATION_ONCE_LIMIT_REACHED} (50 upcoming one-offs already); 409 with {@code
   *     CONSULTATION_ONCE_OVER_BLOCKER} when it overlaps one of the caller's own blockers and
   *     overBlocker is not true
   */
  @Transactional
  public CalendarConsultationOnceDTO create(CalendarConsultationOnceCreateDTO request) {
    requireConsultant();
    if (request == null || request.getStart() == null || request.getEnd() == null) {
      throw new BadRequestException("A one-off Sprechstunde names its start and end.");
    }
    var start = request.getStart().toInstant().truncatedTo(ChronoUnit.MINUTES);
    var end = request.getEnd().toInstant().truncatedTo(ChronoUnit.MINUTES);
    var now = Instant.now(clock);
    if (!end.isAfter(start)) {
      throw refused(
          HttpStatusExceptionReason.CONSULTATION_ONCE_END_NOT_AFTER_START,
          "The end of a one-off Sprechstunde must be after its start.");
    }
    if (!end.isAfter(now)) {
      throw refused(
          HttpStatusExceptionReason.CONSULTATION_ONCE_END_IN_PAST,
          "A one-off Sprechstunde ends in the future.");
    }
    if (Duration.between(start, end).compareTo(MAX_LENGTH) > 0) {
      throw refused(
          HttpStatusExceptionReason.CONSULTATION_ONCE_TOO_LONG,
          "A one-off Sprechstunde lasts at most 12 hours.");
    }
    var notice = request.getNoticeMinutes();
    if (notice == null || !NOTICE_MINUTES.contains(notice)) {
      throw refused(
          HttpStatusExceptionReason.CONSULTATION_ONCE_NOTICE_NOT_OFFERED,
          "A one-off Sprechstunde is bookable until 0, 30, 60, 120, 720 or 1440 minutes before.");
    }
    var overBlocker = Boolean.TRUE.equals(request.getOverBlocker());
    var consultantId = caller.getUserId();
    if (consultants.lockConsultant(consultantId).isEmpty()) {
      throw new ForbiddenException("Only a counsellor keeps Sprechstunden.");
    }
    if (!onces.findOverlapping(consultantId, start, end).isEmpty()) {
      throw refused(
          HttpStatusExceptionReason.CONSULTATION_ONCE_OVERLAP,
          "One-off Sprechstunden of one counsellor do not overlap.");
    }
    if (onces.findByConsultantIdAndEndAtAfterOrderByStartAtAsc(consultantId, now).size()
        >= MAX_UPCOMING) {
      throw refused(
          HttpStatusExceptionReason.CONSULTATION_ONCE_LIMIT_REACHED,
          "At most " + MAX_UPCOMING + " upcoming one-off Sprechstunden.");
    }
    var ownBlockers =
        blockers.findOverlapping(consultantId, start, end).stream()
            .filter(blocker -> blocker.getSource() == Source.ORISO)
            .toList();
    if (!overBlocker && !ownBlockers.isEmpty()) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.CONSULTATION_ONCE_OVER_BLOCKER,
          HttpStatus.CONFLICT,
          "The one-off Sprechstunde lies over a blocker of the counsellor.");
    }
    var once = new CalendarConsultationOnce();
    once.setConsultantId(consultantId);
    once.setStartAt(start);
    once.setEndAt(end);
    once.setNoticeMinutes(notice);
    once.setOverBlocker(overBlocker);
    if (overBlocker) {
      ownBlockers.stream()
          .map(blocker -> CalendarConsultationOnceBlocker.of(blocker, blockerFingerprint))
          .forEach(once.getReleasedOver()::add);
    }
    return toDto(onces.save(once));
  }

  private static CustomValidationHttpStatusException refused(
      HttpStatusExceptionReason reason, String message) {
    return new CustomValidationHttpStatusException(reason, HttpStatus.BAD_REQUEST, message);
  }

  /** Removes one one-off of the caller; appointments booked in it stay. */
  @Transactional
  public void delete(UUID onceId) {
    requireConsultant();
    var consultantId = caller.getUserId();
    var once =
        onces
            .findByIdAndConsultantId(onceId, consultantId)
            .orElseThrow(() -> new NotFoundException(NOT_FOUND));
    consultants.lockConsultant(consultantId);
    onces.delete(once);
  }

  private static CalendarConsultationOnceDTO toDto(CalendarConsultationOnce once) {
    return new CalendarConsultationOnceDTO()
        .id(once.getId())
        .start(once.getStartAt().atOffset(ZoneOffset.UTC))
        .end(once.getEndAt().atOffset(ZoneOffset.UTC))
        .noticeMinutes(once.getNoticeMinutes())
        .overBlocker(once.isOverBlocker());
  }

  private void requireConsultant() {
    if (!caller.isConsultant()) {
      throw new ForbiddenException("Only a counsellor keeps Sprechstunden.");
    }
  }
}
