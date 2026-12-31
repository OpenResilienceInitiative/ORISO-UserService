package de.caritas.cob.userservice.api.service.chat;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;

import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.facade.ChatConverter;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.service.archive.CircleDeletionGuard;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.service.matrix.GroupModeratorPowerService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class GroupChatRoleService {

  private final GroupChatParticipantRepository participantRepository;
  private final ChatRepository chatRepository;
  private final ConsultantRepository consultantRepository;
  private final GroupChatMembershipService groupChatMembershipService;
  private final MembersOnlyRevocation revocation;
  private final GroupChatMatrixCleanupService matrixCleanup;
  private final EntityManager entityManager;
  private final GroupModeratorPowerService moderatorPower;
  private final TechnicalSessionHome technicalSessionHome;

  @Transactional
  public void changeRole(
      Long seriesId,
      String actingConsultantId,
      String targetConsultantId,
      ParticipantRole newRole) {
    lockCircle(chatRepository.findById(seriesId).orElse(null));
    var participants = participantRepository.findBySeriesIdForUpdate(seriesId);
    var actor =
        requireParticipant(
            participants,
            actingConsultantId,
            () -> new ForbiddenException("Actor is not a member of this Series"));
    if (actor.getRole() != ParticipantRole.OWNER) {
      throw new ForbiddenException("Only an Owner can change Series roles");
    }

    var target =
        requireParticipant(
            participants,
            targetConsultantId,
            () -> new NotFoundException("Series participant not found"));
    if (target.getRole() == ParticipantRole.OWNER && newRole != ParticipantRole.OWNER) {
      long ownerCount = ownerCount(participants);
      if (ownerCount <= 1) {
        throw new ConflictException("The last Series Owner cannot be demoted");
      }
    }

    var demotedOwner =
        target.getRole() == ParticipantRole.OWNER && newRole != ParticipantRole.OWNER;
    var wasModerator = GroupModeratorPowerService.isModerator(target.getRole());
    target.setRole(newRole);
    participantRepository.save(target);
    if (demotedOwner) {
      // The chat must not keep naming someone who is no longer an owner as its primary owner.
      chatRepository
          .findById(seriesId)
          .ifPresent(series -> revocation.passOwnershipOn(series, targetConsultantId));
    }
    syncModeratorPower(
        seriesId,
        targetConsultantId,
        newRole,
        wasModerator && !GroupModeratorPowerService.isModerator(newRole));
  }

  /**
   * Brings the Matrix moderator levels of the group's room in line with its roles, on request of
   * one of its moderators (ORISO-Frontend#2322). Every moderator may lift any blur; in a room made
   * before moderators held the Matrix level, Matrix refuses that until the levels are repaired.
   * Only raises, never lowers: demotions keep their own strict path.
   *
   * <p>Not {@code @Transactional} on purpose: the raise reads the roles under the participant lock
   * in its own transaction, and no row lock is held here while Matrix is called.
   *
   * @throws ForbiddenException when the caller is not an owner or co-moderator of the group
   * @throws NotFoundException when the group does not exist
   * @throws CustomValidationHttpStatusException 502 when Matrix cannot confirm the levels
   */
  public void repairModeratorPower(Long seriesId, String actingConsultantId) {
    var actor =
        requireParticipant(
            participantRepository.findBySeriesId(seriesId),
            actingConsultantId,
            () -> new ForbiddenException("Actor is not a member of this Series"));
    if (!GroupModeratorPowerService.isModerator(actor.getRole())) {
      throw new ForbiddenException("Only an Owner or Co-Moderator can repair moderator levels");
    }
    var series =
        chatRepository
            .findById(seriesId)
            .orElseThrow(() -> new NotFoundException("Chat Series not found"));
    moderatorPower.raiseCurrentModeratorsOrFail(series);
  }

  /**
   * Drops a Matrix moderator level before the person leaves the room. Only a current moderator is
   * strict: a failed drop rolls the membership change back. A participant already has no level, so
   * a missed confirmation does not block their removal.
   */
  private void dropModeratorLevel(Chat series, String matrixUserId, boolean wasModerator) {
    if (wasModerator) {
      moderatorPower.reconcileOrFail(series, matrixUserId, null);
    } else {
      moderatorPower.reconcile(series, matrixUserId, null);
    }
  }

  /**
   * Brings the Matrix moderator level of a member in line with their new role
   * (ORISO-Frontend#2229). A demotion is strict: when Matrix cannot take the level back, the role
   * change rolls back. A promotion is raised after the commit.
   */
  private void syncModeratorPower(
      Long seriesId, String consultantId, ParticipantRole role, boolean demotion) {
    var series = chatRepository.findById(seriesId);
    if (series.isEmpty()) {
      return;
    }
    var matrixUserId =
        TenantContext.supplyAcrossTenants(() -> consultantRepository.findById(consultantId))
            .map(Consultant::getMatrixUserId)
            .orElse(null);
    if (demotion) {
      moderatorPower.reconcileOrFail(series.get(), matrixUserId, role);
    } else if (GroupModeratorPowerService.isModerator(role)) {
      // A promotion is raised only once it has committed.
      moderatorPower.grantModeratorsAfterCommit(
          series.get(), java.util.Collections.singletonList(matrixUserId));
    } else {
      moderatorPower.reconcile(series.get(), matrixUserId, role);
    }
  }

  @Transactional
  public void transferPrimaryOwnership(
      Long seriesId, String actingOwnerId, String targetConsultantId) {
    lockCircle(chatRepository.findById(seriesId).orElse(null));
    var participants = participantRepository.findBySeriesIdForUpdate(seriesId);
    var actor =
        requireParticipant(
            participants,
            actingOwnerId,
            () -> new ForbiddenException("Actor is not a member of this Series"));
    if (actor.getRole() != ParticipantRole.OWNER) {
      throw new ForbiddenException("Only an Owner can transfer primary ownership");
    }
    var target =
        requireParticipant(
            participants,
            targetConsultantId,
            () -> new NotFoundException("Series participant not found"));
    var series =
        chatRepository
            .findById(seriesId)
            .orElseThrow(() -> new NotFoundException("Chat Series not found"));
    var newPrimaryOwner = participantAccount(targetConsultantId);

    actor.setRole(ParticipantRole.CO_MODERATOR);
    target.setRole(ParticipantRole.OWNER);
    series.setChatOwner(newPrimaryOwner);
    series.setUpdateDate(nowInUtc());
    participantRepository.save(actor);
    participantRepository.save(target);
    chatRepository.save(series);
    technicalSessionHome.followOwner(series);
    // The new primary owner is a moderator; the former one stays a co-moderator. Raised only once
    // the transfer has committed.
    moderatorPower.grantModeratorsAfterCommit(
        series, java.util.Collections.singletonList(newPrimaryOwner.getMatrixUserId()));
  }

  @Transactional
  public void removeParticipant(
      Long seriesId, String actingConsultantId, String targetConsultantId) {
    lockCircle(chatRepository.findById(seriesId).orElse(null));
    var participants = participantRepository.findBySeriesIdForUpdate(seriesId);
    var actor =
        requireParticipant(
            participants,
            actingConsultantId,
            () -> new ForbiddenException("Actor is not a member of this Series"));
    if (actor.getRole() != ParticipantRole.OWNER) {
      throw new ForbiddenException("Only an Owner can remove Series participants");
    }

    var target =
        requireParticipant(
            participants,
            targetConsultantId,
            () -> new NotFoundException("Series participant not found"));
    if (target.getRole() == ParticipantRole.OWNER) {
      throw new ConflictException("An Owner must transfer or relinquish ownership before removal");
    }

    var series =
        chatRepository
            .findById(seriesId)
            .orElseThrow(() -> new NotFoundException("Chat Series not found"));
    var targetConsultant = participantAccount(targetConsultantId);
    var wasModerator = GroupModeratorPowerService.isModerator(target.getRole());

    revocation.revokeAccessOf(series, target);
    participantRepository.delete(target);
    // Taken back before the leave: a level left behind would return with a later rejoin.
    // A moderator's level is strict, so removal rolls back when Matrix still holds it.
    dropModeratorLevel(series, targetConsultant.getMatrixUserId(), wasModerator);
    revocation.keepRoomOwnedBeforeLeave(series, targetConsultant);
    groupChatMembershipService.removeParticipantFromRoom(
        series, targetConsultant.getMatrixUserId());
  }

  @Transactional
  public void leaveSeries(Chat series, Consultant consultant) {
    if (series == null
        || series.getId() == null
        || consultant == null
        || consultant.getId() == null) {
      return;
    }

    series = lockCircle(series);
    var participants = participantRepository.findBySeriesIdForUpdate(series.getId());
    var participation =
        participants.stream()
            .filter(participant -> consultant.getId().equals(participant.getConsultantId()))
            .findFirst();
    if (participation.isPresent()) {
      var leavingParticipant = participation.get();
      if (leavingParticipant.getRole() == ParticipantRole.OWNER) {
        long ownerCount = ownerCount(participants);
        if (ownerCount <= 1) {
          throw new ConflictException(
              "The last Series Owner cannot leave before transferring ownership");
        }
      }
      revocation.revokeAccessOf(series, leavingParticipant);
      participantRepository.delete(leavingParticipant);
      var wasModerator = GroupModeratorPowerService.isModerator(leavingParticipant.getRole());
      if (leavingParticipant.getRole() == ParticipantRole.OWNER) {
        // Another owner remains (checked above); the chat must not keep naming the one who left.
        revocation.passOwnershipOn(series, consultant.getId());
      }
      // A moderator's level is strict, so leaving rolls back when Matrix still holds it.
      dropModeratorLevel(series, consultant.getMatrixUserId(), wasModerator);
    }

    revocation.keepRoomOwnedBeforeLeave(series, consultant);
    groupChatMembershipService.removeParticipantFromRoom(series, consultant.getMatrixUserId());
  }

  /**
   * Serializes a roster or ownership change of a self-help circle, recurring or not, with its
   * deletion. The deletion takes the same locks, so only the refreshed row says whether it came
   * first.
   */
  private Chat lockCircle(Chat observed) {
    CircleDeletionGuard.requireNotDeleted(observed);
    if (observed == null
        || ChatConverter.conversationTypeOf(observed) != ConversationType.SELF_HELP)
      return observed;
    var ownerId = observed.getChatOwner().getId();
    var tenantId = observed.getChatOwner().getTenantId();
    var occurrence = observed.getCurrentOccurrenceIndex();
    var room = observed.getMatrixRoomId();
    var repetitive = observed.isRepetitive();
    matrixCleanup.lockOwner(observed.getChatOwner());
    var locked =
        chatRepository
            .findByIdForUpdate(observed.getId())
            .orElseThrow(() -> new ConflictException("Group no longer exists"));
    // The snapshot may already be managed in this transaction. A locking query alone need not
    // overwrite that instance with the latest committed values.
    entityManager.refresh(locked, LockModeType.PESSIMISTIC_WRITE);
    // A deletion may have committed between the check above and the lock.
    CircleDeletionGuard.requireNotDeleted(locked);
    if (!Objects.equals(ownerId, locked.getChatOwner().getId())
        || !Objects.equals(tenantId, locked.getChatOwner().getTenantId())
        || occurrence != locked.getCurrentOccurrenceIndex()
        || !Objects.equals(room, locked.getMatrixRoomId())
        || repetitive != locked.isRepetitive()
        || ChatConverter.conversationTypeOf(locked) != ConversationType.SELF_HELP)
      throw new ConflictException("Group changed before updating participants");
    return locked;
  }

  private GroupChatParticipant requireParticipant(
      List<GroupChatParticipant> participants,
      String consultantId,
      Supplier<? extends RuntimeException> exceptionSupplier) {
    return participants.stream()
        .filter(participant -> consultantId.equals(participant.getConsultantId()))
        .findFirst()
        .orElseThrow(exceptionSupplier);
  }

  /**
   * The account of someone who already is a participant. A colleague admitted from another Träger
   * (recipient scope PLATFORM) is one, and the lookup of the owner's Träger would not find them:
   * revoking or handing over must work for every participant, so it is resolved by participation
   * and across Träger. It never widens who can be picked.
   */
  private Consultant participantAccount(String consultantId) {
    return TenantContext.supplyAcrossTenants(() -> consultantRepository.findById(consultantId))
        .orElseThrow(() -> new NotFoundException("Consultant not found"));
  }

  private long ownerCount(List<GroupChatParticipant> participants) {
    return participants.stream()
        .filter(participant -> participant.getRole() == ParticipantRole.OWNER)
        .count();
  }
}
