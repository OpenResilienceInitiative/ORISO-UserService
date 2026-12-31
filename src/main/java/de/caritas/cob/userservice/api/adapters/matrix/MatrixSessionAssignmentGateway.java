package de.caritas.cob.userservice.api.adapters.matrix;

import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.helper.MatrixIds;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.SessionAssignmentChatGateway;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Matrix adapter for session-assignment room membership changes. */
@Component
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class MatrixSessionAssignmentGateway implements SessionAssignmentChatGateway {

  private final MatrixSynapseService matrixSynapseService;

  @Override
  public java.util.function.BooleanSupplier prepareAssignment(
      Session session, Consultant consultant) {
    String roomId = session.getMatrixRoomId();
    String newConsultantId = consultant.getMatrixUserId();
    Consultant currentConsultant = session.getConsultant();
    if (currentConsultant == null) {
      throw new InternalServerErrorException(
          String.format(
              "Cannot hand over unassigned session %s; enquiries must use the initial Matrix assignment flow",
              session.getId()));
    }
    String currentConsultantId = currentConsultant.getMatrixUserId();

    if (!MatrixIds.isRoomId(roomId)
        || !MatrixIds.isUserId(newConsultantId)
        || !MatrixIds.isUserId(currentConsultantId)) {
      throw new InternalServerErrorException(
          String.format(
              "Cannot hand over session %s without a Matrix room and Matrix consultant identities",
              session.getId()));
    }

    String currentConsultantToken =
        matrixSynapseService.loginAsUserAccessToken(currentConsultantId);
    if (isBlank(currentConsultantToken)) {
      throw new InternalServerErrorException(
          String.format("Could not authorize Matrix handover for session %s", session.getId()));
    }

    // FE#2710 (ADR-002 §1): the department's counsellors are silent members of the room, so
    // Synapse answers this invite with 403 "already in the room" for most targets. That is the
    // normal case, not a failure: the join below is the actual assertion and fails the handover
    // when the consultant really cannot enter. Mirrors CaseHandoverService and
    // AgencySilentMembershipService.joinSilently.
    try {
      matrixSynapseService.inviteUserToRoom(roomId, newConsultantId, currentConsultantToken);
    } catch (Exception exception) {
      log.debug(
          "Invite of consultant {} to Matrix room {} did not succeed, the join decides: {}",
          consultant.getId(),
          roomId,
          exception.getClass().getSimpleName());
    }

    String newConsultantToken = matrixSynapseService.loginAsUserAccessToken(newConsultantId);
    boolean joined =
        !isBlank(newConsultantToken) && matrixSynapseService.joinRoom(roomId, newConsultantToken);
    if (!joined) {
      throw new InternalServerErrorException(
          String.format(
              "Could not complete Matrix handover of session %s to consultant %s",
              session.getId(), consultant.getId()));
    }
    return () -> {
      // Marked cases can already be restored by the ownership after-commit hook.
      if (session.getTeamReadOnlySince() != null
          && matrixSynapseService
              .getPowerLevels(roomId, newConsultantToken)
              .map(
                  levels ->
                      levels.get("users") instanceof java.util.Map<?, ?> users
                          && users.get(newConsultantId) instanceof Number power
                          && power.intValue() == 100)
              .orElse(false)) {
        return true;
      }
      return matrixSynapseService.setUserPowerLevel(
          roomId, newConsultantId, 100, currentConsultantToken);
    };
  }

  @Override
  public List<String> findMemberIds(String roomId) {
    if (!MatrixIds.isRoomId(roomId)) {
      throw new InternalServerErrorException("Cannot read members without a Matrix room ID");
    }
    return matrixSynapseService
        .getRoomMembers(roomId)
        .orElseThrow(
            () ->
                new InternalServerErrorException(
                    String.format("Could not read members of Matrix room %s", roomId)));
  }

  @Override
  public void removeConsultants(
      Session session, Consultant actingConsultant, List<Consultant> consultants) {
    if (consultants.isEmpty()) {
      return;
    }
    String roomId = session.getMatrixRoomId();
    String moderatorToken =
        matrixSynapseService.loginAsUserAccessToken(actingConsultant.getMatrixUserId());
    if (!MatrixIds.isRoomId(roomId) || isBlank(moderatorToken)) {
      throw new InternalServerErrorException(
          String.format("Could not authorize Matrix room cleanup for session %s", session.getId()));
    }

    for (Consultant consultant : consultants) {
      String matrixUserId = consultant.getMatrixUserId();
      if (MatrixIds.isUserId(matrixUserId)
          && !matrixSynapseService.removeUserFromRoom(roomId, matrixUserId, moderatorToken)) {
        throw new InternalServerErrorException(
            String.format(
                "Could not remove consultant %s from Matrix room %s", consultant.getId(), roomId));
      }
    }
  }
}
