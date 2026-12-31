package de.caritas.cob.userservice.api.service.mediaaiconsent;

import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.port.out.MatrixPictureLookup;
import de.caritas.cob.userservice.api.port.out.MatrixPictureLookup.SentMessage;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Whether one picture in a room may go to the AI check (ORISO-Frontend #2976, product decisions of
 * 30 and 31 Dec 2026): the person who sent it there must have consented, and for a forwarded copy
 * the person who sent the original as well, each in the room and at the time of their own message.
 *
 * <p>Sender, room, time and uploader come from the homeserver, never from the asking client. A
 * forwarded copy points at the same uploaded file as the original, so a picture that somebody else
 * uploaded is a forward, whether the copy says so or not. The original message is the one thing the
 * copy has to name, because the homeserver cannot read which file an encrypted message carries; it
 * only counts if the uploader sent it. Whatever cannot be established is not covered.
 */
@Service
@RequiredArgsConstructor
public class MediaAiPictureConsentReader {

  private final @NonNull MediaAiRoomConsentReader roomConsents;
  private final @NonNull MatrixPictureLookup pictures;

  /**
   * @param eventId the message in the room that shows the picture
   * @param contentUri the picture's {@code mxc://} address
   * @param originEventId the original message a forwarded copy names; blank when it names none
   */
  public boolean isCovered(
      String callerId, String roomId, String eventId, String contentUri, String originEventId) {
    MediaAiConsentService.validate(roomId);
    return TenantContext.supplyAcrossTenants(
        () -> {
          roomConsents.requireMember(callerId, roomId);
          var message = pictures.findMessage(eventId).orElse(null);
          if (message == null || !roomId.equals(message.roomId()) || !isCovered(message)) {
            return false;
          }
          var uploader = pictures.findUploader(contentUri).orElse(null);
          if (isBlank(uploader)) {
            return false;
          }
          if (isBlank(originEventId)) {
            return uploader.equals(message.sender());
          }
          return pictures
              .findMessage(originEventId)
              .filter(origin -> uploader.equals(origin.sender()))
              .filter(origin -> !origin.sentAt().isAfter(message.sentAt()))
              .filter(this::isCovered)
              .isPresent();
        });
  }

  private boolean isCovered(SentMessage message) {
    return roomConsents.activeConsentsOf(message.roomId()).stream()
        .anyMatch(
            consent ->
                consent.matrixUserId().equals(message.sender())
                    && !consent.consentedAt().isAfter(message.sentAt()));
  }
}
