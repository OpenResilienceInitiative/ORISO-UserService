package de.caritas.cob.userservice.api.service.chat;

import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.service.session.AgencySilentMembershipService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Keeps a chat Series' explicit consultant selection and Matrix room membership in sync. */
@Service
@RequiredArgsConstructor
public class GroupChatParticipantReconciliationService {

  private final GroupChatParticipantRepository participantRepository;
  private final ConsultantRepository consultantRepository;
  private final GroupChatMembershipService membershipService;
  private final AgencySilentMembershipService consultantMembership;
  private final GroupCounsellingDpaPolicy groupCounsellingDpaPolicy;
  private final GroupChatMatrixCleanupService matrixCleanup;
  private final MembersOnlyRevocation revocation;
  private final GroupRosterRemovalRecovery removalRecovery;
  private final de.caritas.cob.userservice.api.service.matrix.GroupModeratorPowerService
      moderatorPower;

  /**
   * Takes the locks of an edit before anything is written for it, also when the roster stays as it
   * is: owner row, chat row, then the checks on the committed state (#2019).
   */
  @Transactional
  public void lockForEdit(Chat series) {
    matrixCleanup.lockGroup(series);
  }

  /**
   * Reconciles co-moderators only when the client explicitly supplies {@code consultantIds}. A null
   * value preserves legacy clients' existing participants.
   */
  @Transactional
  public void reconcile(Chat series, List<String> consultantIds) {
    if (consultantIds == null) {
      return;
    }

    matrixCleanup.lockGroup(series);
    var participants = participantRepository.findBySeriesIdForUpdate(series.getId());
    var ownerId = series.getChatOwner().getId();
    var desiredIds = new LinkedHashSet<>(consultantIds);
    desiredIds.remove(ownerId);
    desiredIds.removeIf(id -> id == null || id.isBlank());

    var participantsByConsultantId =
        participants.stream()
            .collect(
                Collectors.toMap(
                    GroupChatParticipant::getConsultantId,
                    Function.identity(),
                    (left, right) -> left));

    // Validate the whole selection before changing any external room membership.
    var selectedConsultants = new LinkedHashMap<String, Consultant>();
    for (var consultantId : desiredIds) {
      var consultant =
          consultantRepository
              .findByIdAndDeleteDateIsNull(consultantId)
              .orElseThrow(
                  () -> new BadRequestException("Consultant " + consultantId + " does not exist"));
      if (!Objects.equals(series.getChatOwner().getTenantId(), consultant.getTenantId())) {
        throw new BadRequestException("Consultant does not belong to the chat owner's tenant");
      }
      selectedConsultants.put(consultantId, consultant);
    }

    // Check every newly selected actor before provisioning, joins or removals.
    // Existing participation cannot exempt another colleague from the admission policy.
    groupCounsellingDpaPolicy.requireAuthorizedEnrolments(
        series,
        selectedConsultants.entrySet().stream()
            .filter(entry -> !participantsByConsultantId.containsKey(entry.getKey()))
            .map(entry -> entry.getValue().getMatrixUserId())
            .toList());

    var sessionId =
        participants.stream()
            .map(GroupChatParticipant::getChatId)
            .findFirst()
            .orElseThrow(
                () ->
                    new ConflictException(
                        "Chat Series has no owner participation and cannot be updated"));

    var cleanupOwner =
        new GroupChatMatrixCleanupService.GroupOwner(
            series.getId(), ownerId, series.getChatOwner().getTenantId());
    var group = GroupRosterRemovalRecovery.GroupScope.of(series);
    if (!selectedConsultants.isEmpty()) {
      var selectedMemberIds = new LinkedHashMap<String, String>();
      selectedConsultants.forEach(
          (id, account) -> selectedMemberIds.put(id, account.getMatrixUserId()));
      removalRecovery.verifyRetainedMembers(group, selectedMemberIds);
    }
    var cleanupTasks = new ArrayList<Long>();
    var verifiedSideExits = new ArrayList<Long>();
    var selectedMatrixUserIds = new ArrayList<String>();
    try {
      // Existing database rows do not prove Matrix membership: retry the join too.
      // Complete joins before removals; journal only confirmed new remote access.
      for (var consultant : selectedConsultants.values()) {
        var consultantId = consultant.getId();
        var matrixUserId = consultant.getMatrixUserId();
        if (matrixUserId == null || matrixUserId.isBlank())
          matrixUserId = consultantMembership.ensureMatrixAccount(consultant);
        if (matrixUserId == null || matrixUserId.isBlank())
          throw new InternalServerErrorException("Consultant has no Matrix identity");
        if (!participantsByConsultantId.containsKey(consultantId)) {
          var remote = membershipService.isMemberInRoom(series, matrixUserId);
          if (remote.isEmpty())
            throw new InternalServerErrorException("New colleague's Matrix membership is unknown");
          if (!remote.get())
            cleanupTasks.add(
                matrixCleanup.recordJoin(
                    cleanupOwner, consultantId, series.getMatrixRoomId(), matrixUserId));
        }
        if (!membershipService.addMemberToRoom(series, matrixUserId)) {
          throw new InternalServerErrorException(
              "Consultant " + consultantId + " could not join the Matrix room");
        }
        selectedMatrixUserIds.add(matrixUserId);
      }

      for (var consultantId : desiredIds) {
        var existing = participantsByConsultantId.get(consultantId);
        if (existing != null) {
          if (existing.getRole() == ParticipantRole.PARTICIPANT) {
            existing.setRole(ParticipantRole.CO_MODERATOR);
            participantRepository.save(existing);
          }
          continue;
        }
        participantRepository.save(
            GroupChatParticipant.builder()
                .chatId(sessionId)
                .seriesId(series.getId())
                .consultantId(consultantId)
                .role(ParticipantRole.CO_MODERATOR)
                .build());
      }
      for (var existing : participants) {
        if (existing.getRole() == ParticipantRole.CO_MODERATOR
            && !desiredIds.contains(existing.getConsultantId())) {
          revokeFromRoster(series, group, existing, verifiedSideExits);
        }
      }
      // Every selected colleague is a co-moderator (or owner) and may blur passages
      // (ORISO-Frontend#2229). Raised only once the selection has committed, so a failed update
      // leaves nobody with a level the database does not record.
      moderatorPower.grantModeratorsAfterCommit(series, selectedMatrixUserIds);
      cleanupTasks.forEach(matrixCleanup::clear);
      verifiedSideExits.forEach(removalRecovery::clearSideExit);
      removalRecovery.acceptRoster(series.getId());
    } catch (RuntimeException failure) {
      cleanupTasks.forEach(matrixCleanup::compensate);
      throw failure;
    }
  }

  private void revokeFromRoster(
      Chat series,
      GroupRosterRemovalRecovery.GroupScope group,
      GroupChatParticipant participant,
      List<Long> verifiedSideExits) {
    var supervision =
        revocation.revokeForRoster(
            series,
            participant,
            side -> leaveSupervision(group, participant, side, verifiedSideExits));
    // Resolve existing participants including those from another tenant or since soft-deleted.
    var account =
        TenantContext.supplyAcrossTenants(
                () -> consultantRepository.findById(participant.getConsultantId()))
            .orElse(null);
    var memberId = account == null ? null : account.getMatrixUserId();
    // Deselecting a co-moderator is a demotion. It does not finish while Matrix still
    // holds their moderator level.
    moderatorPower.reconcileOrFail(series, memberId, null);
    if (!isBlank(memberId)) {
      revocation.keepRoomOwnedBeforeLeave(series, account);
      var roomId = membershipService.resolveMatrixRoomId(series);
      if (isBlank(roomId)) {
        throw removalUnconfirmed();
      }
      var localSupervision =
          supervision != null && isBlank(supervision.getMatrixRoomId())
              ? supervision.getId()
              : null;
      var reservation =
          removalRecovery.record(
              group,
              GroupRosterRemovalRecovery.ParticipantScope.of(participant),
              roomId,
              memberId,
              null,
              localSupervision);
      leaveOrFail(reservation, roomId, memberId);
    }
    participantRepository.delete(participant);
  }

  private void leaveSupervision(
      GroupRosterRemovalRecovery.GroupScope group,
      GroupChatParticipant participant,
      SessionSupervisor supervision,
      List<Long> verifiedSideExits) {
    var supervisor = supervision.getSupervisorConsultant();
    var roomId = supervision.getMatrixRoomId();
    if (isBlank(roomId) || supervisor == null || isBlank(supervisor.getMatrixUserId())) {
      return;
    }
    var memberId = supervisor.getMatrixUserId();
    var reservation =
        removalRecovery.record(
            group,
            GroupRosterRemovalRecovery.ParticipantScope.of(participant),
            roomId,
            memberId,
            supervision.getId(),
            null);
    leaveOrFail(reservation, roomId, memberId);
    verifiedSideExits.add(reservation.id());
  }

  private void leaveOrFail(
      GroupRosterRemovalRecovery.Reservation reservation, String roomId, String memberId) {
    if (!reservation.sendLeave()) {
      return;
    }
    var departure = membershipService.removeRosterMemberAndConfirm(roomId, memberId);
    if (departure == GroupChatMembershipService.Departure.CONFIRMED) {
      removalRecovery.markDispatchSettled(reservation.id());
      return;
    }
    if (departure == GroupChatMembershipService.Departure.ACKNOWLEDGED) {
      removalRecovery.markDispatchSettled(reservation.id());
    } else if (departure == GroupChatMembershipService.Departure.NOT_SENT
        || departure == GroupChatMembershipService.Departure.REJECTED) {
      removalRecovery.discardUnsent(reservation.id());
    }
    throw removalUnconfirmed();
  }

  private InternalServerErrorException removalUnconfirmed() {
    return new InternalServerErrorException(
        "Matrix removal is unconfirmed; participant tracking retained");
  }
}
