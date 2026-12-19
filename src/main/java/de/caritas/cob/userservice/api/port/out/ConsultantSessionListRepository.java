package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.ConsultantSessionCandidate;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

/**
 * Session is always a query root so that the tenant filter applies. Candidate reads avoid hydrating
 * users and counsellors. Page reads repeat the access predicates in case a session was reassigned
 * or a supervision ended between the two reads.
 */
public interface ConsultantSessionListRepository extends Repository<Session, Long> {

  String CANDIDATES =
      """
      select new de.caritas.cob.userservice.api.model.ConsultantSessionCandidate(
          s.id, s.matrixRoomId, s.conversationType, s.teamSession, s.enquiryMessageDate,
          s.createDate, s.consultant.id, s.status)
      from Session s where
      """;
  String PAGE =
      """
      select s from Session s left join fetch s.user left join fetch s.consultant left join fetch s.sessionData
      where s.id in :ids and
      """;

  String ASSIGNED = "s.consultant.id = :viewer and s.status in :statuses";
  String ACCEPTED = ASSIGNED + " and s.registrationType = ANONYMOUS";
  String SUPERVISED =
      """
      s.status in :statuses and s.id in (
          select ss.session.id from SessionSupervisor ss
          where ss.supervisorConsultant.id = :viewer and ss.isActive = true)
      """;
  String TEAM =
      """
      s.teamSession = true and s.status in :statuses and
        (s.consultant.id = :viewer or (s.consultant.id <> :viewer and s.agencyId in :agencies
          and s.agencyId in (select ca.agencyId from ConsultantAgency ca
            where ca.consultant.id = :viewer and ca.deleteDate is null)))
      """;
  // A participation refers to the case via chat_id, not via series_id. As before, participants
  // can also list their case when it no longer has the team's in-progress status.
  String PARTICIPATING =
      """
      s.id in (select p.chatId from GroupChatParticipant p where p.consultantId = :viewer and
      """
          + GroupChatParticipantRepository.SESSION_MEMBERSHIP
          + ")";

  @Query(CANDIDATES + ASSIGNED)
  List<ConsultantSessionCandidate> assigned(
      @Param("viewer") String viewer, @Param("statuses") Collection<SessionStatus> statuses);

  @Query(CANDIDATES + ACCEPTED)
  List<ConsultantSessionCandidate> acceptedLiveChats(
      @Param("viewer") String viewer, @Param("statuses") Collection<SessionStatus> statuses);

  @Query(CANDIDATES + SUPERVISED)
  List<ConsultantSessionCandidate> supervised(
      @Param("viewer") String viewer, @Param("statuses") Collection<SessionStatus> statuses);

  @Query(CANDIDATES + TEAM)
  List<ConsultantSessionCandidate> team(
      @Param("viewer") String viewer,
      @Param("statuses") Collection<SessionStatus> statuses,
      @Param("agencies") Collection<Long> agencies);

  @Query(CANDIDATES + PARTICIPATING)
  List<ConsultantSessionCandidate> participating(@Param("viewer") String viewer);

  @Query(PAGE + "((" + ASSIGNED + ") or (" + SUPERVISED + "))")
  List<Session> personalPage(
      @Param("viewer") String viewer,
      @Param("statuses") Collection<SessionStatus> statuses,
      @Param("ids") Collection<Long> ids);

  @Query(PAGE + ACCEPTED)
  List<Session> acceptedLiveChatPage(
      @Param("viewer") String viewer,
      @Param("statuses") Collection<SessionStatus> statuses,
      @Param("ids") Collection<Long> ids);

  @Query(PAGE + "((" + TEAM + ") or (" + PARTICIPATING + ") or (" + SUPERVISED + "))")
  List<Session> teamPage(
      @Param("viewer") String viewer,
      @Param("statuses") Collection<SessionStatus> statuses,
      @Param("agencies") Collection<Long> agencies,
      @Param("ids") Collection<Long> ids);
}
