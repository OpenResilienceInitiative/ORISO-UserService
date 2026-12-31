package de.caritas.cob.userservice.api.service.mediaaiconsent;

import static org.apache.commons.lang3.StringUtils.isNotBlank;

import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.model.MediaAiConsent;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixRoomMembershipLookup;
import de.caritas.cob.userservice.api.port.out.MediaAiConsentRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Tells the members of a room whose pictures may go to the AI check (ORISO-Frontend #2976).
 *
 * <p>The recipient's client decides which way a picture is fetched, so it has to know whether the
 * sender had consented when the picture was sent and has not revoked since. A renewed consent has a
 * new {@code consentedAt}; pictures sent before the revocation stay uncovered. Only current members
 * of the room are answered, and a membership that cannot be read is an error, never "no consents".
 */
@Service
@RequiredArgsConstructor
public class MediaAiRoomConsentReader {

  private final @NonNull MediaAiConsentRepository consents;
  private final @NonNull UserRepository users;
  private final @NonNull ConsultantRepository consultants;
  private final @NonNull MatrixRoomMembershipLookup memberships;

  public List<MediaAiSenderConsent> activeConsents(String callerId, String roomId) {
    MediaAiConsentService.validate(roomId);
    // A room may hold people of several Träger; the membership is the guard here.
    return TenantContext.supplyAcrossTenants(
        () -> {
          requireMember(callerId, roomId);
          return activeConsentsOf(roomId);
        });
  }

  /** For callers that have checked who is asking; runs in the caller's tenant scope. */
  List<MediaAiSenderConsent> activeConsentsOf(String roomId) {
    var active =
        consents.findAllByRoomIdAndRevokedAtIsNull(roomId).stream()
            // The column may compare without regard to case, Matrix does not.
            .filter(consent -> roomId.equals(consent.getRoomId()))
            .toList();
    var matrixIds = matrixIdsOf(active.stream().map(MediaAiConsent::getUserId).toList());
    return active.stream()
        .filter(consent -> matrixIds.containsKey(consent.getUserId()))
        .map(
            consent ->
                new MediaAiSenderConsent(
                    matrixIds.get(consent.getUserId()), consent.getConsentedAt()))
        .toList();
  }

  void requireMember(String callerId, String roomId) {
    for (var matrixId : matrixIdsOf(List.of(callerId)).values()) {
      var rooms =
          memberships
              .findJoinedRoomsForMatrixUser(matrixId)
              .orElseThrow(
                  () -> new ServiceUnavailableException("The room membership could not be read"));
      if (rooms.contains(roomId)) {
        return;
      }
    }
    throw new ForbiddenException("Only members of the room may read its media AI consents");
  }

  private Map<String, String> matrixIdsOf(List<String> accountIds) {
    var matrixIds = new HashMap<String, String>();
    if (accountIds.isEmpty()) {
      return matrixIds;
    }
    Stream.concat(
            stream(users.findAllById(accountIds))
                .filter(user -> user.getDeleteDate() == null)
                .map(user -> new Account(user.getUserId(), user.getMatrixUserId())),
            stream(consultants.findAllById(accountIds))
                .filter(consultant -> consultant.getDeleteDate() == null)
                .map(consultant -> new Account(consultant.getId(), consultant.getMatrixUserId())))
        .filter(account -> isNotBlank(account.matrixUserId()))
        .forEach(account -> matrixIds.put(account.id(), account.matrixUserId()));
    return matrixIds;
  }

  private static <T> Stream<T> stream(Iterable<T> rows) {
    return StreamSupport.stream(rows.spliterator(), false).filter(Objects::nonNull);
  }

  private record Account(String id, String matrixUserId) {}
}
