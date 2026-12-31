package de.caritas.cob.userservice.api.service.chat;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.port.out.ChatMatrixRoomRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService.GroupOwner;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.service.matrixgroup.ChatMatrixRoomHistory;
import de.caritas.cob.userservice.api.service.session.AgencySilentMembershipService;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Hands a self-help circle, with all its dates, or an internal team chat from a counsellor whose
 * account is deleted to a colleague (ORISO-Frontend#2974, ADR-049). Unlike {@link
 * GroupChatRoleService#transferPrimaryOwnership} the new owner need not take part yet, and the
 * former owner does not stay.
 *
 * <p>The callers hold the rows of both counsellors and of the circle and have checked that the new
 * owner is eligible. A Matrix room that cannot be taken over answers 502 and rolls everything back;
 * a membership or a power level given on the way is journaled and taken back by the cleanup job.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CircleTakeoverService {

  private static final int ROOM_OWNER_LEVEL = 100;

  private final ChatRepository chatRepository;
  private final ConsultantRepository consultantRepository;
  private final GroupChatParticipantRepository participantRepository;
  private final GroupChatMembershipService membershipService;
  private final GroupChatMatrixCleanupService matrixCleanup;
  private final AgencySilentMembershipService consultantMembership;
  private final GroupCounsellingDpaPolicy groupCounsellingDpaPolicy;
  private final ChatMatrixRoomHistory roomHistory;
  private final MatrixSynapseService matrixSynapseService;
  private final ChatMatrixRoomRepository roomRecords;

  /**
   * @return the circle with its new owner
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Chat takeOver(Long circleId, Consultant leaving, String newOwnerId) {
    // Read again: deleting the counsellor's cases in between empties the persistence context.
    var circle = chatRepository.findByIdForUpdate(circleId).orElseThrow(this::failed);
    var newOwner = consultantRepository.findById(newOwnerId).orElseThrow(this::failed);
    var roster = participantRepository.findBySeriesIdForUpdate(circle.getId());
    var matrixUserId = consultantMembership.ensureMatrixAccount(newOwner);
    if (isBlank(matrixUserId)) {
      throw failed();
    }
    // A chat at another Träger's centre is that Träger's once handed over, and so is its AVV.
    if (!Objects.equals(leaving.getTenantId(), newOwner.getTenantId())) {
      circle.setChatOwner(newOwner);
      // ChatMatrixRoomHistory refuses a circle whose rooms are recorded for another Träger.
      moveRoomHistory(circle, newOwner.getTenantId());
    }
    if (participationOf(roster, newOwner).isEmpty()) {
      groupCounsellingDpaPolicy.requireAuthorizedEnrolments(circle, List.of(matrixUserId));
    }

    var rooms = roomsOf(circle);
    var intents = new ArrayList<Long>();
    for (var room : rooms) {
      intents.add(ownRoom(room, matrixUserId, circle, leaving, newOwner));
    }

    moveRoster(circle, roster, leaving, newOwner);
    circle.setChatOwner(newOwner);
    circle.setUpdateDate(nowInUtc());
    chatRepository.save(circle);
    intents.forEach(matrixCleanup::clear);
    // Two accounts can share a Matrix id: the new owner would leave their own circle.
    if (!circle.isMembersOnly() && !matrixUserId.equals(leaving.getMatrixUserId())) {
      leaveAfterCommit(rooms, leaving.getMatrixUserId());
    }
    return circle;
  }

  private void moveRoomHistory(Chat circle, Long tenantId) {
    for (var room : roomRecords.findBySeries_IdOrderByOccurrenceIndexAsc(circle.getId())) {
      room.moveToTenant(tenantId);
      roomRecords.save(room);
    }
  }

  /** The room of the current date and, when it is already prepared, the one of the next. */
  private List<String> roomsOf(Chat circle) {
    var rooms = new ArrayList<String>();
    if (!isBlank(circle.getMatrixRoomId())) {
      rooms.add(circle.getMatrixRoomId());
      roomHistory
          .preparedNextRoom(circle)
          .filter(room -> !rooms.contains(room))
          .ifPresent(rooms::add);
    }
    return rooms;
  }

  /** Returns the journal entry that takes the membership or the level back after a rollback. */
  private Long ownRoom(
      String room, String matrixUserId, Chat circle, Consultant leaving, Consultant newOwner) {
    var member = membershipService.isMemberInRoom(room, matrixUserId).orElseThrow(this::failed);
    var levelBefore =
        matrixSynapseService.memberPowerLevel(room, matrixUserId).orElseThrow(this::failed);
    var owner = new GroupOwner(circle.getId(), leaving.getId(), leaving.getTenantId());
    var intent =
        member
            ? matrixCleanup.recordRaise(owner, newOwner.getId(), room, matrixUserId, levelBefore)
            : matrixCleanup.recordOwnerJoin(
                owner, newOwner.getId(), room, matrixUserId, levelBefore);
    // The former owner's level, not only a co-moderator's: that account is gone in a minute and
    // nobody else in the room could change levels any more.
    matrixSynapseService.makeRoomAdmin(room, matrixUserId);
    if (!membershipService.ensureOwnerCanInvite(room, matrixUserId)) {
      throw failed();
    }
    // Being able to invite is not enough, and an accepted request is no proof: read it back.
    var level = matrixSynapseService.memberPowerLevel(room, matrixUserId);
    if (level.filter(held -> held >= ROOM_OWNER_LEVEL).isEmpty()) {
      log.warn("The new owner of circle {} did not get the owner's room level", circle.getId());
      throw failed();
    }
    return intent;
  }

  /**
   * A circle without any roster row is open to all colleagues of its centres; a first row would
   * close it to them, so it stays without one.
   *
   * <p>In a members-only chat the former owner's row stays for {@link
   * MembersOnlyRevocation#revokeAllAccessOf}, which the account's deletion runs next: it ends the
   * former owner's supervision and side room, then the row and the membership, and answers 502 when
   * a leave fails.
   */
  private void moveRoster(
      Chat circle, List<GroupChatParticipant> roster, Consultant leaving, Consultant newOwner) {
    if (roster.isEmpty()) {
      return;
    }
    var owner =
        participationOf(roster, newOwner)
            .orElseGet(
                () ->
                    GroupChatParticipant.builder()
                        .chatId(roster.getFirst().getChatId())
                        .seriesId(circle.getId())
                        .consultantId(newOwner.getId())
                        .build());
    owner.setRole(ParticipantRole.OWNER);
    participantRepository.save(owner);
    if (!circle.isMembersOnly()) {
      participationOf(roster, leaving).ifPresent(participantRepository::delete);
    }
  }

  private static Optional<GroupChatParticipant> participationOf(
      List<GroupChatParticipant> roster, Consultant consultant) {
    return roster.stream()
        .filter(participant -> consultant.getId().equals(participant.getConsultantId()))
        .findFirst();
  }

  /**
   * Best effort: the account's own deletion deactivates the Matrix user, which leaves all rooms.
   */
  private void leaveAfterCommit(List<String> rooms, String matrixUserId) {
    if (rooms.isEmpty() || !TransactionSynchronizationManager.isSynchronizationActive()) {
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            rooms.forEach(room -> membershipService.removeMemberFromRoom(room, matrixUserId));
          }
        });
  }

  private CustomValidationHttpStatusException failed() {
    return new CustomValidationHttpStatusException(
        HttpStatusExceptionReason.CIRCLE_TAKEOVER_FAILED, HttpStatus.BAD_GATEWAY);
  }
}
