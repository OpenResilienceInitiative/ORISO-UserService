package de.caritas.cob.userservice.api.service.mediaaiconsent;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.MediaAiConsent;
import de.caritas.cob.userservice.api.port.out.MediaAiConsentRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.regex.Pattern;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A person's consent to the automatic AI check of pictures before they are shown in a chat room
 * (ORISO-Frontend #2976). Every operation is scoped to the caller's own user id; the room is the
 * Matrix room id the frontend already uses for 1:1 sessions, live chats and group chats. What the
 * other members of a room may know is answered by {@link MediaAiRoomConsentReader}.
 *
 * <p>Room membership is not checked here: the row only records the caller's own choice and grants
 * nothing. Row growth per person is bounded instead.
 */
@Service
@RequiredArgsConstructor
public class MediaAiConsentService {

  /** Same as the {@code room_id} column. */
  static final int MAX_ROOM_ID_LENGTH = 255;

  /**
   * {@code !opaque:server} — the server name as host name, IPv4 or bracketed IPv6 literal with an
   * optional port. From room version 12 on the id is {@code !} and the 43 URL-safe base64
   * characters of the create event's hash, without a server name.
   */
  private static final Pattern ROOM_ID =
      Pattern.compile(
          "![A-Za-z0-9._~=+/-]+:(?:[A-Za-z0-9.-]+|\\[[0-9A-Fa-f:.]+\\])(?::[0-9]{1,5})?"
              + "|![A-Za-z0-9_-]{43}");

  private final @NonNull MediaAiConsentRepository repository;
  private final @NonNull MediaAiConsentStore store;
  private final @NonNull Clock clock;

  /**
   * Upper bound of rooms one person may hold a consent row for. Without a membership check nothing
   * else bounds it; renewing or revoking a known room is never blocked.
   */
  @Value("${media-ai-consent.max-rows-per-user:1000}")
  private int maxRowsPerUser = 1000;

  @Transactional(readOnly = true)
  public MediaAiConsentState get(String userId, String roomId) {
    validate(roomId);
    return repository
        .findByUserIdAndRoomId(userId, roomId)
        .map(MediaAiConsentService::toState)
        .orElseGet(() -> empty(roomId));
  }

  public MediaAiConsentState consent(String userId, String roomId) {
    validate(roomId);
    return toState(store.consent(userId, roomId, now(), maxRowsPerUser));
  }

  public MediaAiConsentState revoke(String userId, String roomId) {
    validate(roomId);
    return store
        .revoke(userId, roomId, now())
        .map(MediaAiConsentService::toState)
        .orElseGet(() -> empty(roomId));
  }

  private Instant now() {
    // DATETIME(6) keeps microseconds; truncating keeps the answer equal to the stored value.
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }

  static void validate(String roomId) {
    if (roomId == null
        || roomId.length() > MAX_ROOM_ID_LENGTH
        || !ROOM_ID.matcher(roomId).matches()) {
      throw new BadRequestException("roomId must be a Matrix room id");
    }
  }

  private static MediaAiConsentState empty(String roomId) {
    return new MediaAiConsentState(roomId, null, null);
  }

  private static MediaAiConsentState toState(MediaAiConsent consent) {
    return new MediaAiConsentState(
        consent.getRoomId(), consent.getConsentedAt(), consent.getRevokedAt());
  }
}
