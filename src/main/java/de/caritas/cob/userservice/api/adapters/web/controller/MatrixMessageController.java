package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixMediaClient;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixUploadException;
import de.caritas.cob.userservice.api.adapters.web.dto.MatrixBrowserTokenResponseDTO;
import de.caritas.cob.userservice.api.exception.matrix.MatrixBrowserLoginRateLimitedException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ChatPermissionVerifier;
import de.caritas.cob.userservice.api.helper.MatrixIds;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.service.ChatService;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.agency.AgencyMatrixCredentialClient;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.conversationfeature.ConversationFeature;
import de.caritas.cob.userservice.api.service.conversationfeature.ConversationFeatureGate;
import de.caritas.cob.userservice.api.service.matrix.RedisMessageMirrorService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.user.UserService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/** Controller for Matrix messaging endpoints. */
@RestController
@RequestMapping({"/matrix", "/service/matrix"})
@RequiredArgsConstructor
@Slf4j
public class MatrixMessageController {

  private static final long MATRIX_BROWSER_TOKEN_TTL_MS = 55 * 60 * 1000L;

  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull SessionService sessionService;
  private final @NonNull ChatService chatService;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull ConsultantService consultantService;
  private final @NonNull UserService userService;
  private final @NonNull AgencyMatrixCredentialClient matrixCredentialClient;
  private final @NonNull ChatPermissionVerifier chatPermissionVerifier;
  private final @NonNull ConversationFeatureGate conversationFeatureGate;
  private final @NonNull MembersOnlyChatAccess membersOnlyChatAccess;
  private final Optional<RedisMessageMirrorService> redisMessageMirrorService;

  /**
   * Create a device-bound Matrix login for the currently authenticated platform user.
   *
   * <p>The browser receives a user-scoped token and a stable account credential for interactive
   * authentication during encryption setup/reset. The credential stays in browser memory. A second
   * device's login keeps the first device's credential valid; no credential is stored in MariaDB.
   */
  @GetMapping("/me/token")
  public ResponseEntity<?> getCurrentUserMatrixToken(
      @RequestParam(name = "deviceId") String deviceId) {
    if (!MatrixIds.isDeviceId(deviceId)) {
      return ResponseEntity.badRequest().body(Map.of("error", "Invalid Matrix device ID"));
    }
    try {
      String matrixUserId = getCurrentMatrixUserId();
      if (matrixUserId == null || matrixUserId.isBlank()) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(Map.of("error", "Matrix user not configured"));
      }

      var tokenResponse = matrixSynapseService.loginBrowserDevice(matrixUserId, deviceId);
      if (tokenResponse == null || tokenResponse.get("access_token") == null) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .body(Map.of("error", "Matrix token unavailable"));
      }

      var response =
          new MatrixBrowserTokenResponseDTO(
              (String) tokenResponse.get("access_token"),
              (String) tokenResponse.getOrDefault("user_id", matrixUserId),
              (String) tokenResponse.getOrDefault("device_id", ""),
              (String) tokenResponse.getOrDefault("interactive_auth_password", ""),
              MATRIX_BROWSER_TOKEN_TTL_MS);

      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(response);
    } catch (MatrixBrowserLoginRateLimitedException ex) {
      var response =
          ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).cacheControl(CacheControl.noStore());
      ex.getRetryAfterSeconds()
          .ifPresent(
              seconds -> response.header(HttpHeaders.RETRY_AFTER, Integer.toString(seconds)));
      return response.body(Map.of("error", "Matrix token unavailable"));
    } catch (Exception ex) {
      log.error("Could not create Matrix token for current user", ex);
      return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
          .body(Map.of("error", "Matrix token unavailable"));
    }
  }

  private String getCurrentMatrixUserId() {
    String keycloakUserId = authenticatedUser.getUserId();
    if (authenticatedUser.isConsultant()) {
      return consultantService
          .getConsultant(keycloakUserId)
          .map(de.caritas.cob.userservice.api.model.Consultant::getMatrixUserId)
          .orElse(null);
    }

    return userService
        .getUser(keycloakUserId)
        .map(de.caritas.cob.userservice.api.model.User::getMatrixUserId)
        .orElse(null);
  }

  private String createCurrentMatrixAccessToken() {
    String matrixUserId = getCurrentMatrixUserId();
    if (matrixUserId == null || matrixUserId.isBlank()) {
      return null;
    }

    return matrixSynapseService.loginAsUserAccessToken(matrixUserId);
  }

  /**
   * Send a message to a Matrix room.
   *
   * @param sessionId the session ID
   * @param messageRequest the message content
   * @return the message send response
   */
  @PostMapping("/sessions/{sessionId}/messages")
  public ResponseEntity<?> sendMessage(
      @PathVariable Long sessionId, @RequestBody Map<String, Object> messageRequest) {

    var session = sessionService.assertUserHasAccess(sessionId, authenticatedUser);
    if (session.getStatus() == Session.SessionStatus.REJECTED) {
      return ResponseEntity.status(HttpStatus.CONFLICT)
          .body(Map.of("error", "Rejected conversation is read-only"));
    }
    if (isDeleted(session)) {
      return deletedIsReadOnly();
    }

    try {
      if (session.getMatrixRoomId() == null) {
        log.error("Session {} not found or has no Matrix room", sessionId);
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(Map.of("error", "Session not found or has no Matrix room"));
      }

      String keycloakUsername = authenticatedUser.getUsername();

      // Check Keycloak roles - SIMPLE and RELIABLE!
      boolean isConsultant =
          authenticatedUser.getRoles() != null
              && authenticatedUser.getRoles().contains("consultant");

      String accessToken = createCurrentMatrixAccessToken();
      if (accessToken == null) {
        log.error("Matrix token minting failed for user id {}", authenticatedUser.getUserId());
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
            .body(Map.of("error", "Matrix token unavailable"));
      }

      String message = (String) messageRequest.get("message");
      String roomId = session.getMatrixRoomId();

      var response = matrixSynapseService.sendMessage(roomId, message, accessToken);
      Object eventId = response != null ? response.get("event_id") : null;

      redisMessageMirrorService.ifPresent(
          mirror ->
              mirror.mirrorOutgoingMessage(
                  sessionId,
                  roomId,
                  keycloakUsername,
                  isConsultant,
                  message,
                  eventId == null ? null : String.valueOf(eventId)));

      log.info("Message sent for session {}", sessionId);
      return ResponseEntity.ok(Map.of("success", true));

    } catch (Exception e) {
      log.error("Error sending message", e);
      return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
          .body(Map.of("error", "Internal server error"));
    }
  }

  /** ADR-049: a deleted chat waits for its deletion date and is only read meanwhile. */
  /**
   * A deleted circle marks only its chat. Its technical session carries no date of its own, but is
   * read-only for the same time.
   */
  private boolean isDeleted(Session session) {
    return session.isDeletionPending() || membersOnlyChatAccess.isCaseOfDeletedCircle(session);
  }

  private static ResponseEntity<?> deletedIsReadOnly() {
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .body(Map.of("error", "Deleted conversation is read-only"));
  }

  /**
   * Get messages from a Matrix room.
   *
   * @param sessionId the session ID
   * @return the messages
   */
  @GetMapping("/sessions/{sessionId}/messages")
  public ResponseEntity<?> getMessages(@PathVariable Long sessionId) {

    var roomAccess = resolveAuthorizedMatrixRoom(sessionId);
    if (roomAccess.isEmpty()) {
      log.error("Session/Chat {} not found or has no Matrix room", sessionId);
      return ResponseEntity.ok(Map.of("messages", new Object[0]));
    }

    try {
      var authorizedRoom = roomAccess.get();

      String keycloakUsername = authenticatedUser.getUsername();

      // Check Keycloak roles
      boolean isConsultant =
          authenticatedUser.getRoles() != null
              && authenticatedUser.getRoles().contains("consultant");

      String accessToken;

      if (isConsultant) {
        // For group chats or accepted sessions, use consultant's own Matrix credentials
        // For enquiries (NEW status, no consultant assigned), use agency's Matrix credentials
        if (authorizedRoom.isSession() && authorizedRoom.getSession().getConsultant() == null) {
          // This is an enquiry - use agency's Matrix service account
          Long agencyId = authorizedRoom.getSession().getAgencyId();
          if (agencyId == null) {
            log.warn("Session {} has no agency ID", sessionId);
            return ResponseEntity.ok(Map.of("messages", new Object[0]));
          }

          var agencyCredentials = matrixCredentialClient.fetchMatrixCredentials(agencyId);
          if (agencyCredentials.isEmpty()) {
            log.warn("No Matrix credentials for agency {}", agencyId);
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of("error", "Agency Matrix identity unavailable"));
          }

          String agencyMatrixId = agencyCredentials.get().getMatrixUserId();
          if (!MatrixIds.isUserId(agencyMatrixId)) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of("error", "Agency Matrix identity unavailable"));
          }
          accessToken = matrixSynapseService.loginAsUserAccessToken(agencyMatrixId);
          if (accessToken == null || accessToken.isBlank()) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of("error", "Matrix authentication unavailable"));
          }
        } else {
          accessToken = createCurrentMatrixAccessToken();
        }
      } else {
        // USER - only for 1-on-1 sessions
        if (!authorizedRoom.isSession()) {
          log.error("User trying to access group chat {} - not allowed", sessionId);
          return ResponseEntity.ok(Map.of("messages", new Object[0]));
        }

        accessToken = createCurrentMatrixAccessToken();
      }

      if (accessToken == null) {
        return ResponseEntity.ok(Map.of("messages", new Object[0]));
      }

      var messages =
          matrixSynapseService.getRoomMessages(authorizedRoom.getMatrixRoomId(), accessToken);

      log.info(
          "Retrieved {} messages from room {}", messages.size(), authorizedRoom.getMatrixRoomId());

      return ResponseEntity.ok(Map.of("success", true, "messages", messages));

    } catch (Exception e) {
      log.error("Error getting messages", e);
      return ResponseEntity.ok(Map.of("messages", new Object[0]));
    }
  }

  /**
   * Sync with Matrix to get new messages (long-polling for real-time updates).
   *
   * @param sessionId the session ID
   * @return the new messages
   */
  @GetMapping("/sessions/{sessionId}/sync")
  public ResponseEntity<?> syncMessages(@PathVariable Long sessionId) {

    var session = sessionService.assertUserHasAccess(sessionId, authenticatedUser);

    try {
      if (session.getMatrixRoomId() == null) {
        return ResponseEntity.ok(Map.of("messages", new Object[0]));
      }

      String username = authenticatedUser.getUsername();
      String accessToken = createCurrentMatrixAccessToken();
      if (accessToken == null) {
        return ResponseEntity.ok(Map.of("messages", new Object[0]));
      }

      String roomId = session.getMatrixRoomId();

      // Use 30-second timeout for long-polling
      var syncResult = matrixSynapseService.syncRoom(roomId, accessToken, username, 30000);

      return ResponseEntity.ok(syncResult);

    } catch (Exception e) {
      return ResponseEntity.ok(Map.of("messages", new Object[0]));
    }
  }

  /**
   * Upload a file to Matrix media repository.
   *
   * @param sessionId the session ID
   * @param file the file to upload
   * @return the Matrix content URI
   */
  @PostMapping("/sessions/{sessionId}/upload")
  public ResponseEntity<?> uploadFile(
      @PathVariable Long sessionId, @RequestParam("file") MultipartFile file) {

    var roomAccess = resolveAuthorizedMatrixRoom(sessionId);
    // Outside the try below: its catch-all would turn the refusal into a 500.
    roomAccess.ifPresent(room -> requireMediaUploadAllowed(room, file));

    try {
      if (roomAccess.isEmpty()) {
        log.error("Session/Chat {} not found or has no Matrix room", sessionId);
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
            .body(Map.of("error", "Session not found or has no Matrix room"));
      }
      var authorizedRoom = roomAccess.get();
      if (authorizedRoom.isDeletionPending()
          || (authorizedRoom.isSession() && isDeleted(authorizedRoom.getSession()))) {
        return deletedIsReadOnly();
      }
      if (authorizedRoom.isSession()
          && authorizedRoom.getSession().getStatus() == Session.SessionStatus.REJECTED) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(Map.of("error", "Rejected conversation is read-only"));
      }

      String accessToken = createCurrentMatrixAccessToken();
      if (accessToken == null) {
        log.error("Matrix token minting failed for user id {}", authenticatedUser.getUserId());
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
            .body(Map.of("error", "Matrix token unavailable"));
      }

      String roomId = authorizedRoom.getMatrixRoomId();

      // Upload file to Matrix and automatically send as message
      java.util.Map<String, Object> result =
          matrixSynapseService.uploadFile(file, roomId, accessToken);

      log.info("✅ File uploaded and message sent successfully");

      return ResponseEntity.ok(result);

    } catch (MatrixUploadException e) {
      return ResponseEntity.status(e.getStatus()).body(Map.of("error", e.getMessage()));
    } catch (Exception e) {
      log.error("Matrix media upload failed ({})", e.getClass().getSimpleName());
      return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
          .body(Map.of("error", "MEDIA_UPLOAD_FAILED"));
    }
  }

  /**
   * An admin who switched attachments off for the Träger or Beratungsstelle (#1564). A file that is
   * posted as audio is a voice message and must pass the voice switch as well.
   */
  private void requireMediaUploadAllowed(MatrixRoomAccess room, MultipartFile file) {
    var features =
        MatrixMediaClient.isAudio(file.getContentType())
            ? List.of(ConversationFeature.MEDIA_UPLOAD, ConversationFeature.VOICE_MESSAGES)
            : List.of(ConversationFeature.MEDIA_UPLOAD);
    if (room.isSession()) {
      conversationFeatureGate.require(features, room.getSession());
    } else {
      conversationFeatureGate.require(features, room.getChat());
    }
  }

  private Optional<MatrixRoomAccess> resolveAuthorizedMatrixRoom(Long sessionId) {
    var session = sessionService.getSession(sessionId);
    if (session.isPresent() && session.get().getMatrixRoomId() != null) {
      return Optional.of(
          MatrixRoomAccess.forSession(
              sessionService.assertUserHasAccess(sessionId, authenticatedUser)));
    }

    var chat = chatService.getChat(sessionId);
    if (chat.isPresent() && chat.get().getMatrixRoomId() != null) {
      chatPermissionVerifier.verifyPermissionForChat(chat.get());
      return Optional.of(MatrixRoomAccess.forChat(chat.get()));
    }

    return Optional.empty();
  }

  private static final class MatrixRoomAccess {

    private final String matrixRoomId;
    private final Session session;
    private final Chat chat;

    private MatrixRoomAccess(String matrixRoomId, Session session, Chat chat) {
      this.matrixRoomId = matrixRoomId;
      this.session = session;
      this.chat = chat;
    }

    static MatrixRoomAccess forSession(Session session) {
      return new MatrixRoomAccess(session.getMatrixRoomId(), session, null);
    }

    static MatrixRoomAccess forChat(Chat chat) {
      return new MatrixRoomAccess(chat.getMatrixRoomId(), null, chat);
    }

    Chat getChat() {
      return chat;
    }

    String getMatrixRoomId() {
      return matrixRoomId;
    }

    Session getSession() {
      return session;
    }

    boolean isSession() {
      return session != null;
    }

    boolean isDeletionPending() {
      return isSession() ? session.isDeletionPending() : chat.isDeletionPending();
    }
  }

  /**
   * Download a file from Matrix media repository. Uses admin access token since Matrix media should
   * be accessible to authenticated users.
   *
   * @param serverName the Matrix server name
   * @param mediaId the media ID
   * @return the file bytes
   */
  @GetMapping("/media/download/{serverName}/{mediaId}")
  public ResponseEntity<?> downloadFile(
      @PathVariable String serverName, @PathVariable String mediaId) {

    try {
      log.info(
          "📥 Download request for media: {}/{} by user id: {}",
          serverName,
          mediaId,
          authenticatedUser.getUserId());

      // Use admin token for downloads (Matrix media is accessible to all authenticated users)
      String adminToken = matrixSynapseService.getAdminToken();
      if (adminToken == null) {
        log.error("❌ Failed to get admin token for download");
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
      }

      byte[] fileBytes = matrixSynapseService.downloadFile(serverName, mediaId, adminToken);

      log.info("✅ File downloaded: {} bytes", fileBytes.length);

      return ResponseEntity.ok()
          .header("Content-Disposition", "attachment")
          .header("Content-Type", "application/octet-stream")
          .body(fileBytes);

    } catch (Exception e) {
      log.error("❌ Error downloading file", e);
      return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
    }
  }
}
