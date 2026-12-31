package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.adapters.web.dto.MediaAiConsentDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.MediaAiConsentUpdateDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.MediaAiPictureConsentDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.MediaAiSenderConsentDTO;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.service.mediaaiconsent.MediaAiConsentService;
import de.caritas.cob.userservice.api.service.mediaaiconsent.MediaAiConsentState;
import de.caritas.cob.userservice.api.service.mediaaiconsent.MediaAiPictureConsentReader;
import de.caritas.cob.userservice.api.service.mediaaiconsent.MediaAiRoomConsentReader;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

/**
 * Serves the media-AI-consent operations of {@code UsersApi} (ORISO-Frontend #2976). Like {@link
 * IdentitySuggestionControllerDelegate}, it is called from {@link UserController} because the
 * generated interface owns the paths. Reads and writes act on the authenticated caller only, except
 * the room's active consents and the answer for one picture, for members of the room.
 */
@Service
@RequiredArgsConstructor
public class MediaAiConsentControllerDelegate {

  private final @NonNull MediaAiConsentService service;
  private final @NonNull MediaAiRoomConsentReader roomConsents;
  private final @NonNull MediaAiPictureConsentReader pictureConsents;
  private final @NonNull AuthenticatedUser authenticatedUser;

  public ResponseEntity<MediaAiConsentDTO> getMediaAiConsent(String roomId) {
    return answer(service.get(authenticatedUser.getUserId(), roomId));
  }

  public ResponseEntity<MediaAiConsentDTO> giveMediaAiConsent(MediaAiConsentUpdateDTO request) {
    var roomId = request == null ? null : request.getRoomId();
    return answer(service.consent(authenticatedUser.getUserId(), roomId));
  }

  public ResponseEntity<MediaAiConsentDTO> revokeMediaAiConsent(String roomId) {
    return answer(service.revoke(authenticatedUser.getUserId(), roomId));
  }

  public ResponseEntity<List<MediaAiSenderConsentDTO>> getMediaAiConsentsOfRoom(String roomId) {
    var senders =
        roomConsents.activeConsents(authenticatedUser.getUserId(), roomId).stream()
            .map(
                consent ->
                    new MediaAiSenderConsentDTO()
                        .matrixUserId(consent.matrixUserId())
                        .consentedAt(utc(consent.consentedAt())))
            .toList();
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(senders);
  }

  public ResponseEntity<MediaAiPictureConsentDTO> getMediaAiConsentOfPicture(
      String roomId, String eventId, String contentUri, String originEventId) {
    var covered =
        pictureConsents.isCovered(
            authenticatedUser.getUserId(), roomId, eventId, contentUri, originEventId);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(new MediaAiPictureConsentDTO().covered(covered));
  }

  private static ResponseEntity<MediaAiConsentDTO> answer(MediaAiConsentState state) {
    var dto = new MediaAiConsentDTO();
    dto.setRoomId(state.roomId());
    dto.setConsented(state.consented());
    dto.consentedAt(utc(state.consentedAt()));
    dto.revokedAt(utc(state.revokedAt()));
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(dto);
  }

  private static OffsetDateTime utc(Instant instant) {
    return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
  }
}
