package de.caritas.cob.userservice.api.service.session;

import static org.apache.commons.lang3.StringUtils.isBlank;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.session.AgencySilentMembershipService.JoinAttempt;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Grants department room access only while the persisted roster and enquiry permit it. */
@Service
@RequiredArgsConstructor
public class AgencyOpenEnquiryMembership {
  static final List<SessionStatus> OPEN_STATUSES =
      List.of(SessionStatus.NEW, SessionStatus.INITIAL);

  /**
   * FE#2710: a direct case (counsellor link, appointment booking, {@code ?cid=}) is owned from
   * creation, so it is running, not open. Its room still holds the department as silent members.
   */
  static final List<SessionStatus> DIRECT_CASE_STATUSES =
      List.of(SessionStatus.NEW, SessionStatus.INITIAL, SessionStatus.IN_PROGRESS);

  private final ConsultantRepository consultants;
  private final ConsultantAgencyRepository assignments;
  private final SessionRepository sessions;
  private final AgencySilentMembershipService matrixMembership;

  /** An empty result means the queued member is no longer entitled. */
  @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
  public Optional<JoinAttempt> joinIfCurrent(
      String consultantId, Long agencyId, Long sessionId, String roomId, String agencyToken) {
    return joinIfCurrent(consultantId, agencyId, sessionId, roomId, session -> agencyToken);
  }

  /**
   * As {@link #joinIfCurrent(String, Long, Long, String, String)}, with the inviter's token chosen
   * from the locked, entitled session (FE#2710: the current owner of a direct room). A blank token
   * is a failed attempt, retried like any other.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
  public Optional<JoinAttempt> joinIfCurrent(
      String consultantId,
      Long agencyId,
      Long sessionId,
      String roomId,
      Function<Session, String> inviterToken) {
    // This is the same counsellor row locked by roster changes and durable revocation. Keep the
    // locks through one non-waiting Matrix attempt, and release them before any rate-limit sleep.
    var consultant = consultants.findActiveByIdForUpdate(consultantId);
    if (consultant.isEmpty()
        || !assignments.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(
            consultantId, agencyId)) {
      return Optional.empty();
    }

    return sessions
        .findByIdForUpdate(sessionId)
        .filter(session -> session.getDeleteDate() == null)
        .filter(
            session ->
                isOpenToDepartment(session, agencyId)
                    || isDepartmentRoomOfDirectCase(session, agencyId))
        .filter(session -> roomId.equals(session.getMatrixRoomId()))
        .map(
            session -> {
              String token = inviterToken.apply(session);
              return isBlank(token)
                  ? JoinAttempt.FAILED
                  : matrixMembership.tryJoinConsultantIntoRoom(consultant.get(), roomId, token);
            });
  }

  /**
   * Directly addressed enquiries count as open to the department too (FE#2710): their room holds
   * the department as silent members like any other enquiry, so late joiners and departures are
   * reconciled the same way.
   */
  static boolean isOpenToDepartment(Session session, Long agencyId) {
    return Objects.equals(agencyId, session.getAgencyId())
        && OPEN_STATUSES.contains(session.getStatus())
        && session.getConsultant() == null
        && isNotBlank(session.getMatrixRoomId());
  }

  /**
   * FE#2710: the room of a direct case, which is owned from creation and gets the department as
   * silent members when it is created ({@link DirectSessionMatrixRoomService}). Only the
   * counsellors that the creating request could not join yet are admitted through this, by the
   * background backfill; late joiners are not added to owned cases ({@link
   * AgencyLateJoinerMembershipService} only reads unowned enquiries).
   */
  static boolean isDepartmentRoomOfDirectCase(Session session, Long agencyId) {
    return Boolean.TRUE.equals(session.getIsConsultantDirectlySet())
        && Objects.equals(agencyId, session.getAgencyId())
        && DIRECT_CASE_STATUSES.contains(session.getStatus())
        && session.getConsultant() != null
        && isNotBlank(session.getMatrixRoomId());
  }
}
