package de.caritas.cob.userservice.api.service.session;

import static de.caritas.cob.userservice.api.service.matrix.RoomPowerLevels.eventsDefaultOf;
import static de.caritas.cob.userservice.api.service.matrix.RoomPowerLevels.powerOfMember;
import static de.caritas.cob.userservice.api.service.matrix.RoomPowerLevels.requiredToChangePower;
import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.TeamSessionRoomAccess;
import de.caritas.cob.userservice.api.service.SessionOwnerLock;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Teamberatung is read-only for colleagues (FE#2494 *4, decision d): in a team session only the
 * assigned counsellor writes. Every other counsellor in the case room is lowered to the reader
 * power level, the same level a case-handover co-access viewer gets. The advice seeker, the owner
 * and active supervisors keep their level. A takeover (absence cover) makes its counsellor the
 * owner, so it keeps writing; a co-access grant is a reader by design.
 *
 * <p>FE#2710 (ADR-002, ADR-019): the same holds for every 1:1 counselling case ({@link
 * Session#isOneToOneCase()}), not only Teamberatung. Every request room carries the centre's
 * counsellors as silent members so that their devices keep the Megolm keys; once one counsellor
 * owns the case, the others are hidden in the UI (unless it is Teamberatung) <em>and</em> read-only
 * here, because the {@code private_chat} preset lets level 0 post. A handover only swaps the
 * levels: the new owner is restored above the former one, which then lowers itself. Group chats and
 * live chats are never touched. There is no sweep converting cases accepted before the marker
 * existed (Frank, 2026-11-25). Runs after accepting an enquiry, after creating a direct case, after
 * a reassignment and after every owner change of a marked case ({@code SessionOwnershipService}),
 * and the repair job heals failures.
 *
 * <p>Restores a muted owner before lowering colleagues. A supervisor can authorize restoration but
 * is never lowered. Restoration and peer self-demotion lock the current ownership revision. Matrix
 * is the only hard boundary for sending: there is no REST send endpoint.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TeamSessionReadOnlyService {

  public static final int READER_POWER_LEVEL = -1;

  private final @NonNull TeamSessionRoomAccess matrix;
  private final @NonNull ConsultantRepository consultants;
  private final @NonNull SessionSupervisorRepository supervisors;
  private final @NonNull SessionRepository sessions;
  private final @NonNull SessionOwnerLock ownerWrites;

  /**
   * Enforces the reader level once the accepting transaction has committed. The case was marked
   * read-only in that transaction ({@code SessionOwnershipService}, initial acceptance), so {@code
   * TeamSessionReadOnlyRepairScheduler} repairs a failure.
   */
  public void enforceAfterCommit(Long sessionId) {
    if (sessionId == null) {
      return;
    }
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      enforceSafely(sessionId);
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            enforceSafely(sessionId);
          }
        });
  }

  /**
   * FE#2494 *4: a reassignment keeps the case as it is. Only a case that is already read-only for
   * colleagues is enforced again for its new owner; a case accepted before read-only existed is not
   * marked and its colleagues keep writing.
   */
  public void reenforceAfterCommitIfMarked(Long sessionId) {
    if (sessionId == null) {
      return;
    }
    Runnable reenforce =
        () -> {
          try {
            sessions
                .findById(sessionId)
                .filter(session -> session.getTeamReadOnlySince() != null)
                .ifPresent(this::enforce);
          } catch (RuntimeException failure) {
            log.warn(
                "Team read-only access for session {} remains pending ({})",
                sessionId,
                failure.getClass().getSimpleName());
          }
        };
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      reenforce.run();
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            reenforce.run();
          }
        });
  }

  /** Never throws; a failure stays for the repair job. */
  public void enforceSafely(Long sessionId) {
    try {
      sessions.findById(sessionId).ifPresent(this::enforce);
    } catch (RuntimeException failure) {
      log.warn(
          "Team read-only access for session {} remains pending ({})",
          sessionId,
          failure.getClass().getSimpleName());
    }
  }

  /**
   * Whether {@code member} belongs at the reader level in this case's room: a counsellor other than
   * the owner and the active supervisors of a 1:1 case that is marked read-only. FE#2710: a
   * co-access that ends hands such a silent member this level back instead of member level, which
   * would let them write to the advice seeker until the repair job comes by.
   */
  public boolean keepsReaderLevel(Session session, Consultant member) {
    if (session == null
        || member == null
        || isBlank(member.getMatrixUserId())
        || !session.isOneToOneCase()
        || session.getTeamReadOnlySince() == null
        || session.getConsultant() == null) {
      return false;
    }
    if (member.getMatrixUserId().equals(session.getConsultant().getMatrixUserId())) {
      return false;
    }
    return supervisors.findBySessionIdAndIsActiveTrue(session.getId()).stream()
        .map(SessionSupervisor::getSupervisorConsultant)
        .filter(Objects::nonNull)
        .map(Consultant::getMatrixUserId)
        .noneMatch(member.getMatrixUserId()::equals);
  }

  /**
   * @return true when every colleague in the room is read-only or there is nothing to do; false
   *     when Matrix could not be read or a colleague could not be lowered
   */
  public boolean enforce(Session session) {
    if (session == null || !session.isOneToOneCase()) {
      return true;
    }
    Consultant owner = session.getConsultant();
    String roomId = session.getMatrixRoomId();
    if (owner == null || isBlank(owner.getMatrixUserId()) || isBlank(roomId)) {
      return true;
    }
    var members = matrix.getRoomMembers(roomId);
    if (members.isEmpty()) {
      return false;
    }
    var supervisorIds = new HashSet<String>();
    supervisors.findBySessionIdAndIsActiveTrue(session.getId()).stream()
        .map(SessionSupervisor::getSupervisorConsultant)
        .filter(Objects::nonNull)
        .map(Consultant::getMatrixUserId)
        .filter(id -> !isBlank(id) && members.get().contains(id))
        .forEach(supervisorIds::add);
    Set<String> colleagueIds = colleagueMatrixIds(session, owner, members.get(), supervisorIds);
    if (colleagueIds.isEmpty()
        && supervisorIds.isEmpty()
        && session.getTeamReadOnlySince() == null) {
      return true;
    }
    String ownerToken = matrix.loginAsUserAccessToken(owner.getMatrixUserId());
    if (isBlank(ownerToken)) {
      return false;
    }
    var powerLevels = matrix.getPowerLevels(roomId, ownerToken);
    if (powerLevels.isEmpty()) {
      return false;
    }
    int ownerPower = powerOfMember(powerLevels.get(), owner.getMatrixUserId());
    // A run that raced a reassignment may have lowered the incoming owner before its commit. The
    // owner must never sit below a colleague: restore it first, with that colleague's token.
    var restoreCandidates = new LinkedHashSet<>(colleagueIds);
    // Supervisors retain their own level. Only use their token to restore a reader.
    if (ownerPower < eventsDefaultOf(powerLevels.get())) {
      restoreCandidates.addAll(supervisorIds);
    }
    String highest = highestColleague(powerLevels.get(), restoreCandidates);
    int highestPower =
        highest == null ? Integer.MIN_VALUE : powerOfMember(powerLevels.get(), highest);
    if (ownerPower < eventsDefaultOf(powerLevels.get())
        && highestPower
            < Math.max(
                requiredToChangePower(powerLevels.get()), eventsDefaultOf(powerLevels.get()))) {
      // Only a joined owner of a marked case may be recovered via the admin API.
      if (session.getTeamReadOnlySince() == null
          || !members.get().contains(owner.getMatrixUserId())
          || !ownerWrites.runIfCurrent(
              session, () -> matrix.makeRoomAdmin(roomId, owner.getMatrixUserId()))) {
        return false;
      }
      var refreshed = matrix.getPowerLevels(roomId, ownerToken);
      if (refreshed.isEmpty()) {
        return false;
      }
      ownerPower = powerOfMember(refreshed.get(), owner.getMatrixUserId());
      if (ownerPower < eventsDefaultOf(refreshed.get())) {
        return false;
      }
      powerLevels = refreshed;
    } else if (highestPower > ownerPower) {
      if (!ownerStillIs(session.getId(), owner.getMatrixUserId(), highest)) {
        return false;
      }
      String colleagueToken = matrix.loginAsUserAccessToken(highest);
      if (isBlank(colleagueToken)
          || !ownerWrites.runIfCurrent(
              session,
              () ->
                  matrix.setUserPowerLevel(
                      roomId, owner.getMatrixUserId(), highestPower, colleagueToken))) {
        log.warn("Team read-only access for session {}: owner not restored", session.getId());
        return false;
      }
      ownerPower = highestPower;
    }
    boolean complete = true;
    for (String colleagueId : colleagueIds) {
      int colleaguePower = powerOfMember(powerLevels.get(), colleagueId);
      if (colleaguePower <= READER_POWER_LEVEL) {
        continue;
      }
      // A reassignment may have happened since the room was read: never lower the current owner.
      if (!ownerStillIs(session.getId(), owner.getMatrixUserId(), colleagueId)) {
        log.warn(
            "Team read-only access for session {} stopped: the owner changed", session.getId());
        return false;
      }
      // Matrix forbids lowering an equal peer (a former owner after a reassignment), but lets that
      // peer lower itself; makeUserReadOnly uses the member token only for that case.
      String memberToken =
          colleaguePower >= ownerPower ? matrix.loginAsUserAccessToken(colleagueId) : null;
      java.util.function.BooleanSupplier lower =
          () ->
              matrix
                  .makeUserReadOnly(
                      roomId,
                      colleagueId,
                      READER_POWER_LEVEL,
                      owner.getMatrixUserId(),
                      ownerToken,
                      memberToken)
                  .isPresent();
      boolean lowered =
          memberToken == null ? lower.getAsBoolean() : ownerWrites.runIfCurrent(session, lower);
      if (!lowered) {
        complete = false;
      }
    }
    if (!complete) {
      log.warn("Team read-only access for session {} is incomplete", session.getId());
    }
    return complete;
  }

  private Set<String> colleagueMatrixIds(
      Session session,
      Consultant owner,
      java.util.List<String> members,
      Set<String> supervisorIds) {
    Set<String> exempt = new HashSet<>();
    exempt.add(owner.getMatrixUserId());
    if (session.getUser() != null && !isBlank(session.getUser().getMatrixUserId())) {
      exempt.add(session.getUser().getMatrixUserId());
    }
    exempt.addAll(supervisorIds);
    var candidates = members.stream().filter(id -> !exempt.contains(id)).toList();
    if (candidates.isEmpty()) {
      return Set.of();
    }
    // Only counsellors: technical accounts in the room keep their level.
    Set<String> colleagues = new LinkedHashSet<>();
    consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(candidates).stream()
        .map(Consultant::getMatrixUserId)
        .filter(id -> !isBlank(id) && !exempt.contains(id))
        .forEach(colleagues::add);
    return colleagues;
  }

  private static String highestColleague(Map<String, Object> powerLevels, Set<String> ids) {
    String highest = null;
    for (String id : ids) {
      if (highest == null || powerOfMember(powerLevels, id) > powerOfMember(powerLevels, highest)) {
        highest = id;
      }
    }
    return highest;
  }

  private boolean ownerStillIs(Long sessionId, String ownerMatrixId, String colleagueId) {
    // Read the committed row, not a Session this persistence context may already hold: the
    // backfill re-enforces after its own commit with that context still bound.
    var current = sessions.findOwnerMatrixUserIdById(sessionId).orElse(null);
    if (isBlank(current)) {
      return false;
    }
    return current.equals(ownerMatrixId) && !current.equals(colleagueId);
  }
}
