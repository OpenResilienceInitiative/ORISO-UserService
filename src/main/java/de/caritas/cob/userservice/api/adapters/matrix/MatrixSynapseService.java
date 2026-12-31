package de.caritas.cob.userservice.api.adapters.matrix;

import static java.util.Objects.nonNull;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateRoomResponseDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateUserRequestDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateUserResponseDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixInviteUserResponseDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixLoginRequestDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixPasswordResetRequestDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixPasswordUpdateRequestDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixAccountNotReactivatedException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixBrowserLoginRateLimitedException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateRoomException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixErasedAccountException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixInviteUserException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixJoinRateLimitedException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixJoinTemporarilyUnavailableException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixRoomRuleException;
import de.caritas.cob.userservice.api.helper.MatrixIds;
import de.caritas.cob.userservice.api.port.out.MatrixRoomMembershipLookup;
import de.caritas.cob.userservice.api.port.out.MatrixUserClient;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.OptionalInt;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.binary.Hex;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriUtils;

/**
 * Service for Matrix Synapse functionalities.
 *
 * <p><b>No log line and no exception message in this class may carry a plain Matrix identifier.</b>
 * Every username, localpart, Matrix user id and display name goes through {@link
 * MatrixIdentifierRedactor#pseudonym} first; free text the class did not compose goes through
 * {@code scrub}.
 *
 * <p>The pseudonym is stable and normalised, so an operator can still follow one failed
 * provisioning end to end. {@code MatrixSynapseServiceIdentifierRedactionTest} reads this file and
 * fails the build if a raw identifier reappears.
 */
@Slf4j
@Service
public class MatrixSynapseService implements MatrixUserClient, MatrixRoomMembershipLookup {

  private static final ObjectReader MATRIX_LOGIN_ERROR_READER =
      new ObjectMapper()
          .reader()
          .with(
              DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
              DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

  private static final long SERVER_OPERATION_TOKEN_TTL_MS = 10 * 60 * 1000L;
  private static final String ENDPOINT_REGISTER_USER = "/_synapse/admin/v1/register";
  private static final String ENDPOINT_ADMIN_LOGIN_AS_USER = "/_synapse/admin/v1/users/%s/login";
  private static final String ENDPOINT_LOGIN = "/_matrix/client/r0/login";
  private static final String ENDPOINT_SYNC = "/_matrix/client/r0/sync";
  private static final String ENDPOINT_UPDATE_USER_ADMIN = "/_synapse/admin/v2/users/{userId}";
  private static final String ENDPOINT_DEACTIVATE_USER = "/_synapse/admin/v1/deactivate/{userId}";
  private static final String ENDPOINT_REDACT_USER_EVENTS =
      "/_synapse/admin/v1/user/{userId}/redact";
  private static final String ENDPOINT_REDACT_STATUS =
      "/_synapse/admin/v1/user/redact_status/{redactId}";
  private static final String ENDPOINT_ADMIN_ROOM_MESSAGES =
      "/_synapse/admin/v1/rooms/{roomId}/messages";
  private static final int REDACT_EVENT_LIMIT = 100_000;
  private static final java.util.List<String> MESSAGE_EVENT_TYPES =
      java.util.List.of("m.room.message", "m.room.encrypted", "m.sticker");
  private static final String MESSAGE_EVENT_FILTER =
      "{\"types\":[\"m.room.message\",\"m.room.encrypted\",\"m.sticker\"]}";
  private static final String ENDPOINT_PURGE_ROOM = "/_synapse/admin/v2/rooms/{roomId}";
  private static final String ENDPOINT_ROOM_DELETE_STATUS =
      "/_synapse/admin/v2/rooms/{roomId}/delete_status";
  private static final String ENDPOINT_ROOM_MEMBERS = "/_synapse/admin/v1/rooms/{roomId}/members";
  private static final String ENDPOINT_ROOM_ALIAS = "/_matrix/client/v3/directory/room/{roomAlias}";
  private static final String ENDPOINT_ROOM_STATE = "/_synapse/admin/v1/rooms/{roomId}/state";
  private static final String ENDPOINT_JOINED_ROOMS = "/_matrix/client/r0/joined_rooms";
  private static final String ENDPOINT_SEND_MESSAGE =
      "/_matrix/client/r0/rooms/{roomId}/send/m.room.message/{txnId}";
  private static final String ENDPOINT_ROOM_EVENT =
      "/_matrix/client/v3/rooms/{roomId}/event/{eventId}";
  private static final String ENDPOINT_ROOM_MESSAGES = "/_matrix/client/r0/rooms/{roomId}/messages";
  private static final String ENDPOINT_SEND_TO_DEVICE =
      "/_matrix/client/v3/sendToDevice/{eventType}/{txnId}";
  private static final String ENDPOINT_RESET_PASSWORD =
      "/_synapse/admin/v1/reset_password/{userId}";
  private static final int ROOM_OWNER_POWER_LEVEL = 100;

  // The closed-vocabulary error code in a Synapse error body; never the body's free text.
  private static final java.util.regex.Pattern MATRIX_ERRCODE =
      java.util.regex.Pattern.compile("\"errcode\"\\s*:\\s*\"([A-Z_]{1,64})\"");

  private final MatrixConfig matrixConfig;
  private final RestTemplate restTemplate;
  private final RestTemplate matrixLongPollRestTemplate;
  private final MatrixRoomClient matrixRoomClient;
  private final MatrixMediaClient matrixMediaClient;
  private final MatrixPresenceClient matrixPresenceClient;

  // Every identifier that reaches a log line or an exception message goes through this first.
  private final MatrixIdentifierRedactor redactor;

  // Time source for cache-expiry checks. Real deployment uses the wall clock; tests inject a
  // controllable supplier so TTL expiry can be exercised deterministically without sleeping.
  private final java.util.function.LongSupplier nowSupplier;

  // Cache for Matrix access tokens (username -> access token + expiry). Bounded by a TTL so entries
  // cannot accumulate forever and, crucially, so a token invalidated on the homeserver (e.g. after
  // a
  // password reset) is not served indefinitely. Mirrors the impersonationTokenCache mechanism
  // below.
  private final java.util.Map<String, CachedAccessToken> accessTokenCache =
      new java.util.concurrent.ConcurrentHashMap<>();

  // Serialize local account updates; credential stability also holds across replicas and restarts.
  private final java.util.Map<String, java.util.concurrent.locks.ReentrantLock> browserLoginLocks =
      new java.util.concurrent.ConcurrentHashMap<>();

  private static final long ACCESS_TOKEN_CACHE_TTL_MS = 50 * 60 * 1000L;

  private static final class CachedAccessToken {
    private final String token;
    private final long expiryMs;

    private CachedAccessToken(String token, long expiryMs) {
      this.token = token;
      this.expiryMs = expiryMs;
    }
  }

  // Cache for Matrix sync tokens (username -> next_batch cursor). Intentionally left without a TTL:
  // a next_batch is an opaque /sync cursor, not an auth credential — it cannot leak access and
  // never
  // becomes dangerous when stale; losing it merely triggers a full re-sync from the current
  // position.
  private final java.util.Map<String, String> syncTokenCache =
      new java.util.concurrent.ConcurrentHashMap<>();

  // Cached admin access token for admin operations
  private String cachedAdminToken = null;
  private long adminTokenExpiry = 0;

  // Short-lived impersonation tokens obtained via Synapse admin API (matrixUserId
  // -> token)
  private final java.util.Map<String, CachedImpersonationToken> impersonationTokenCache =
      new java.util.concurrent.ConcurrentHashMap<>();

  private static final long IMPERSONATION_TOKEN_TTL_MS = 50 * 60 * 1000L;

  // Server-operation tokens from loginAsUserAccessToken (matrixUserId -> token + Synapse expiry).
  // Each Synapse admin login writes a new access_tokens row that is never removed; without reuse
  // an active counsellor caused about 50 logins per minute (Dev, 2026-11-21). A token is reused
  // until SERVER_OPERATION_TOKEN_REUSE_MARGIN_MS before Synapse expires it, so every caller still
  // gets at least that much validity.
  private final java.util.Map<String, CachedImpersonationToken> serverOperationTokenCache =
      new java.util.concurrent.ConcurrentHashMap<>();

  private static final long SERVER_OPERATION_TOKEN_REUSE_MARGIN_MS = 2 * 60 * 1000L;

  // Device id for the technical admin's password login. Without one, Synapse creates a new device
  // on every login (one per 50-minute admin-token refresh: 311 devices for the admin on Dev).
  // The suffix is the pod name, so replicas never invalidate each other's token by logging in on
  // the same device; a rollout leaves one device per old pod for stale-device cleanup.
  static final String ADMIN_DEVICE_ID_PREFIX = "ORISO_USERSERVICE_";

  private static final class CachedImpersonationToken {
    private final String token;
    private final long expiryMs;

    private CachedImpersonationToken(String token, long expiryMs) {
      this.token = token;
      this.expiryMs = expiryMs;
    }
  }

  @Autowired
  public MatrixSynapseService(
      MatrixConfig matrixConfig,
      RestTemplate restTemplate,
      @Qualifier("matrixLongPollRestTemplate") RestTemplate matrixLongPollRestTemplate,
      MatrixRoomClient matrixRoomClient,
      MatrixMediaClient matrixMediaClient,
      MatrixIdentifierRedactor redactor) {
    this(
        matrixConfig,
        restTemplate,
        matrixLongPollRestTemplate,
        matrixRoomClient,
        matrixMediaClient,
        redactor,
        System::currentTimeMillis);
  }

  // Package-private constructor allowing tests to inject a controllable clock for TTL assertions.
  MatrixSynapseService(
      MatrixConfig matrixConfig,
      RestTemplate restTemplate,
      RestTemplate matrixLongPollRestTemplate,
      MatrixRoomClient matrixRoomClient,
      MatrixMediaClient matrixMediaClient,
      MatrixIdentifierRedactor redactor,
      java.util.function.LongSupplier nowSupplier) {
    this.matrixConfig = matrixConfig;
    this.restTemplate = restTemplate;
    this.matrixLongPollRestTemplate = matrixLongPollRestTemplate;
    this.matrixRoomClient = matrixRoomClient;
    this.matrixMediaClient = matrixMediaClient;
    this.redactor = redactor;
    this.nowSupplier = nowSupplier;
    this.matrixPresenceClient =
        new MatrixPresenceClient(matrixConfig, restTemplate, redactor, nowSupplier);
  }

  /**
   * Pure, testable expiry predicate for time-based cache entries.
   *
   * @param expiryMs the wall-clock time (epoch millis) at which the entry expires
   * @param nowMs the current wall-clock time (epoch millis)
   * @return {@code true} when the entry is expired and must be treated as a cache miss
   */
  static boolean isExpired(long expiryMs, long nowMs) {
    return nowMs >= expiryMs;
  }

  /**
   * Creates a new user in Matrix Synapse.
   *
   * @param username the username
   * @param password the password
   * @param displayName the display name
   * @return the user creation response
   * @throws MatrixCreateUserException on failure
   */
  public ResponseEntity<MatrixCreateUserResponseDTO> createUser(
      String username, String password, String displayName) throws MatrixCreateUserException {
    return createUser(username, password, displayName, true);
  }

  private ResponseEntity<MatrixCreateUserResponseDTO> createUser(
      String username, String password, String displayName, boolean reactivateReserved)
      throws MatrixCreateUserException {

    try {
      // First, get a nonce from Matrix
      var nonceUrl = matrixConfig.getApiUrl(ENDPOINT_REGISTER_USER);
      var nonceResponse = restTemplate.getForEntity(nonceUrl, String.class);

      // Parse nonce from response
      String nonce = extractNonceFromResponse(nonceResponse.getBody());
      if (nonce == null) {
        throw new MatrixCreateUserException("Could not obtain nonce from Matrix");
      }

      var headers = getAdminHttpHeaders();
      headers.setContentType(MediaType.APPLICATION_JSON);

      // Generate MAC for authentication
      String mac = generateMac(nonce, username, password, false);

      var userCreateRequest = new MatrixCreateUserRequestDTO();
      userCreateRequest.setUsername(username);
      userCreateRequest.setPassword(password);
      userCreateRequest.setDisplayName(displayName);
      userCreateRequest.setAdmin(false);
      userCreateRequest.setNonce(nonce);
      userCreateRequest.setMac(mac);

      HttpEntity<MatrixCreateUserRequestDTO> request = new HttpEntity<>(userCreateRequest, headers);

      log.info("Creating Matrix user: {} at URL: {}", redactor.pseudonym(username), nonceUrl);

      var response =
          restTemplate.postForEntity(nonceUrl, request, MatrixCreateUserResponseDTO.class);

      if (nonNull(response.getBody()) && nonNull(response.getBody().getUserId())) {
        log.info("Successfully created Matrix user: {}", redactor.pseudonym(username));
      }

      return response;
    } catch (HttpClientErrorException ex) {
      if (isReservedMatrixUserId(ex)) {
        if (!reactivateReserved) {
          throw new MatrixCreateUserException(
              "The homeserver already holds an account for this localpart; it was not reactivated");
        }
        return reactivateDeletedUser(username, password, displayName);
      }
      log.error(
          "Matrix Error: Could not create user ({}) in Matrix. Status: {}, errcode: {}",
          redactor.pseudonym(username),
          ex.getStatusCode(),
          errcodeOf(ex));
      throw new MatrixCreateUserException(
          String.format(
              "Could not create user (%s) in Matrix: %s errcode=%s",
              redactor.pseudonym(username), ex.getStatusCode(), errcodeOf(ex)));
    } catch (Exception ex) {
      log.error(
          "Matrix Error: Could not create user ({}) in Matrix. Reason",
          redactor.pseudonym(username),
          ex);
      throw new MatrixCreateUserException(
          String.format("Could not create user (%s) in Matrix", redactor.pseudonym(username)));
    }
  }

  /**
   * The full Matrix user id for a localpart with a <em>usable</em> account, or {@code null}.
   * Stricter than {@link #userExists}, which answers 200 for a deactivated user too: occupancy
   * checks want that one, adoption wants this.
   */
  @Override
  public String findUserId(String localpart) {
    if (localpart == null || localpart.isBlank()) {
      return null;
    }
    var matrixUserId =
        "@" + localpart.toLowerCase(java.util.Locale.ROOT) + ":" + matrixConfig.getServerName();
    var account = readAdminUser(matrixUserId);
    if (account.isEmpty()) {
      return null;
    }
    if (Boolean.TRUE.equals(account.get().get("deactivated"))) {
      log.warn(
          "The homeserver holds a deactivated account for the requested localpart; it is not"
              + " offered for adoption");
      return null;
    }
    return matrixUserId;
  }

  @Override
  public boolean isHeldByErasedAccount(String localpart) {
    if (localpart == null || localpart.isBlank()) {
      return false;
    }
    // Both forms the name is registered under: as typed (creation, registration) and escaped by
    // the session-room gateway (lazy provisioning).
    var forms = new java.util.LinkedHashSet<String>();
    forms.add(localpart.toLowerCase(java.util.Locale.ROOT));
    forms.add(
        MatrixSessionRoomGateway.encodeLocalpart(localpart).toLowerCase(java.util.Locale.ROOT));
    return forms.stream()
        .map(form -> "@" + form + ":" + matrixConfig.getServerName())
        .anyMatch(
            id ->
                readAdminUser(id)
                    .map(account -> isErased(account) || isLocked(account))
                    .orElse(false));
  }

  /**
   * True only when the homeserver confirms an active account under this id: not deactivated, and
   * not a lookup that failed. Unlike a login-as-user probe, which Synapse answers for a deactivated
   * account too.
   */
  public boolean isUsableAccount(String matrixUserId) {
    if (matrixUserId == null || matrixUserId.isBlank()) {
      return false;
    }
    return readAdminUser(matrixUserId)
        .map(account -> Boolean.FALSE.equals(account.get("deactivated")) && !isLocked(account))
        .orElse(false);
  }

  @Override
  public boolean deactivateWithoutErasure(String matrixUserId) {
    return deactivateUser(matrixUserId, false);
  }

  /**
   * The deletion of a direct-link account locks it, and Synapse keeps the lock through
   * deactivation. So a locked account that is not erased still holds that person's kept messages.
   */
  private static boolean isLocked(java.util.Map<String, Object> adminUser) {
    return Boolean.TRUE.equals(adminUser.get("locked"));
  }

  /** Synapse marks an account erased when it was deactivated with {@code erase: true}. */
  private static boolean isErased(java.util.Map<String, Object> adminUser) {
    return Boolean.TRUE.equals(adminUser.get("erased"));
  }

  /**
   * The Synapse admin view of one user, or empty when the homeserver does not have it or the lookup
   * failed. Never throws: empty means "no usable account", which is safe for both cases.
   */
  private java.util.Optional<java.util.Map<String, Object>> readAdminUser(String matrixUserId) {
    try {
      return java.util.Optional.ofNullable(readAdminUserOrFail(matrixUserId));
    } catch (IllegalStateException ex) {
      log.warn(
          "Could not read the Matrix admin view of a user: {}", redactor.scrub(ex.getMessage()));
      return java.util.Optional.empty();
    }
  }

  /**
   * The Synapse admin view of one user, or {@code null} when the homeserver does not have it.
   *
   * @throws IllegalStateException when the homeserver could not answer; the message names the cause
   *     (status or exception class) and never the request URL, which carries the user id
   */
  private java.util.Map<String, Object> readAdminUserOrFail(String matrixUserId) {
    String adminToken = getAdminAccessToken();
    if (adminToken == null) {
      throw new IllegalStateException("no admin token for a Matrix user lookup");
    }
    var headers = new HttpHeaders();
    headers.setBearerAuth(adminToken);
    try {
      URI url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_UPDATE_USER_ADMIN, java.util.Map.of("userId", matrixUserId));
      var response =
          restTemplate.exchange(
              url,
              org.springframework.http.HttpMethod.GET,
              new HttpEntity<>(headers),
              java.util.Map.class);
      @SuppressWarnings("unchecked")
      java.util.Map<String, Object> body = response.getBody();
      return body;
    } catch (org.springframework.web.client.HttpClientErrorException.NotFound ex) {
      // Only Synapse's own "unknown user" means no account; a 404 from a wrong path or a proxy
      // route is a homeserver that could not answer.
      if (isMatrixRoomNotFound(ex)) {
        return null;
      }
      throw new IllegalStateException("Matrix user lookup answered 404 without M_NOT_FOUND");
    } catch (HttpStatusCodeException ex) {
      if (ex.getStatusCode().value() == 401) {
        // The cached admin token is no longer accepted: log in again on the next call.
        invalidateAdminAccessToken();
      }
      throw new IllegalStateException("Matrix user lookup answered " + ex.getStatusCode().value());
    } catch (Exception ex) {
      throw new IllegalStateException(
          "Matrix user lookup failed: " + ex.getClass().getSimpleName());
    }
  }

  @Override
  public String createUserId(String username, String password, String displayName)
      throws MatrixCreateUserException {
    return userIdOf(createUser(username, password, displayName, true));
  }

  @Override
  public String createUserIdWithoutReactivation(
      String username, String password, String displayName) throws MatrixCreateUserException {
    return userIdOf(createUser(username, password, displayName, false));
  }

  private static String userIdOf(ResponseEntity<MatrixCreateUserResponseDTO> response) {
    return response == null || response.getBody() == null ? null : response.getBody().getUserId();
  }

  private boolean isReservedMatrixUserId(HttpClientErrorException exception) {
    return exception.getStatusCode().value() == 400
        && exception.getResponseBodyAsString().contains("\"M_USER_IN_USE\"");
  }

  /**
   * Brings a deactivated account back under the given password and display name. An account
   * deactivated without erase keeps whatever name it was registered under, possibly the real name
   * of an earlier provisioning (ORISO-UserService#1203). So the display name is part of the
   * reactivation request itself: when it cannot be set, the account stays deactivated and is not
   * handed out.
   *
   * <p>Only an account Synapse confirms as not erased is reactivated (Frank's decision of 21 Dec
   * 2026). Synapse clears the erased flag when it reactivates an account, so the earlier person's
   * messages would show under their name again. An erased account answers {@link
   * MatrixErasedAccountException}: the localpart is taken, and the caller handles it as it handles
   * any taken name. An erased status the homeserver does not report fails closed as well.
   */
  private ResponseEntity<MatrixCreateUserResponseDTO> reactivateDeletedUser(
      String username, String password, String displayName) throws MatrixCreateUserException {
    String matrixUserId =
        "@" + username.toLowerCase(java.util.Locale.ROOT) + ":" + matrixConfig.getServerName();
    try {
      String adminToken = getAdminAccessToken();
      if (adminToken == null) {
        throw new MatrixAccountNotReactivatedException(
            "Could not reactivate Matrix user without an admin token");
      }

      URI userUri =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_UPDATE_USER_ADMIN, java.util.Map.of("userId", matrixUserId));
      var headers = getClientHttpHeaders(adminToken);
      headers.setContentType(MediaType.APPLICATION_JSON);
      var adminRequest = new HttpEntity<>(headers);
      var existingUser =
          restTemplate.exchange(
              userUri, org.springframework.http.HttpMethod.GET, adminRequest, java.util.Map.class);
      // Checked before "already active": a deletion that keeps the messages locks the account
      // first and may still have to deactivate it.
      if (existingUser.getBody() != null && isLocked(existingUser.getBody())) {
        log.warn(
            "Matrix user ({}) is locked; it is not reactivated and its localpart stays taken",
            redactor.pseudonym(username));
        throw new MatrixErasedAccountException(
            String.format(
                "Matrix user (%s) is locked and is not reactivated", redactor.pseudonym(username)));
      }
      if (existingUser.getBody() == null
          || !Boolean.TRUE.equals(existingUser.getBody().get("deactivated"))) {
        throw new MatrixCreateUserException(
            String.format("Matrix user (%s) is already active", redactor.pseudonym(username)));
      }
      Object erased = existingUser.getBody().get("erased");
      if (Boolean.TRUE.equals(erased)) {
        log.warn(
            "Matrix user ({}) was erased; it is not reactivated and its localpart stays taken",
            redactor.pseudonym(username));
        throw new MatrixErasedAccountException(
            String.format(
                "Matrix user (%s) was erased and is not reactivated",
                redactor.pseudonym(username)));
      }
      if (!Boolean.FALSE.equals(erased)) {
        // Fail closed: without the flag an erased account cannot be told from a kept one.
        throw new MatrixAccountNotReactivatedException(
            String.format(
                "Matrix user (%s) is not reactivated: the homeserver did not report whether it was"
                    + " erased",
                redactor.pseudonym(username)));
      }

      // One request, so the account never comes back under its old profile: Synapse applies the
      // password and the display name before it changes the deactivation status, and a request
      // it refuses leaves the account deactivated. Synapse also refuses to reactivate a
      // password-login account without a password. Its JSON keys are spelled out on purpose.
      var reactivateRequest = new java.util.HashMap<String, Object>();
      reactivateRequest.put("deactivated", false);
      reactivateRequest.put("password", password);
      reactivateRequest.put("logout_devices", false);
      reactivateRequest.put(
          "displayname",
          displayName == null || displayName.isBlank()
              ? username.toLowerCase(java.util.Locale.ROOT)
              : displayName);
      restTemplate.exchange(
          userUri,
          org.springframework.http.HttpMethod.PUT,
          new HttpEntity<>(reactivateRequest, headers),
          java.util.Map.class);

      var body = new MatrixCreateUserResponseDTO();
      body.setUserId(matrixUserId);
      log.info(
          "Successfully reactivated deleted Matrix user: {}", redactor.pseudonym(matrixUserId));
      return ResponseEntity.ok(body);
    } catch (MatrixCreateUserException exception) {
      throw exception;
    } catch (Exception exception) {
      // The throwable itself is not passed: a RestTemplate failure message repeats the request
      // URL, and this endpoint has the Matrix user id in its path. The scrubbed message keeps the
      // cause; the stack trace below it would have been RestTemplate boilerplate.
      log.error(
          "Matrix Error: Could not reactivate deleted user ({}). Reason: {}",
          redactor.pseudonym(username),
          redactor.scrub(exception.toString()));
      // Whether the lookup or the update failed, the account was not shown to be active and usable:
      // a caller must not bind it through another route.
      throw new MatrixAccountNotReactivatedException(
          String.format(
              "Could not reactivate deleted Matrix user (%s)", redactor.pseudonym(username)));
    }
  }

  /**
   * Creates a new ADMIN user in Matrix Synapse.
   *
   * @param username the username
   * @param password the password
   * @return the response with user ID
   */
  private ResponseEntity<MatrixCreateUserResponseDTO> createAdminUser(
      String username, String password) throws MatrixCreateUserException {

    try {
      // First, get a nonce from Matrix
      var nonceUrl = matrixConfig.getApiUrl(ENDPOINT_REGISTER_USER);
      var nonceResponse = restTemplate.getForEntity(nonceUrl, String.class);

      String nonce = extractNonceFromResponse(nonceResponse.getBody());
      if (nonce == null) {
        throw new MatrixCreateUserException("Could not obtain nonce from Matrix");
      }

      var headers = getAdminHttpHeaders();
      headers.setContentType(MediaType.APPLICATION_JSON);

      // Generate MAC for authentication with admin=true
      String mac = generateMac(nonce, username, password, true);

      var userCreateRequest = new MatrixCreateUserRequestDTO();
      userCreateRequest.setUsername(username);
      userCreateRequest.setPassword(password);
      userCreateRequest.setDisplayName("Caritas System Admin");
      userCreateRequest.setAdmin(true); // THIS IS THE KEY DIFFERENCE
      userCreateRequest.setNonce(nonce);
      userCreateRequest.setMac(mac);

      HttpEntity<MatrixCreateUserRequestDTO> request = new HttpEntity<>(userCreateRequest, headers);

      log.info("Creating Matrix ADMIN user: {} at URL: {}", redactor.pseudonym(username), nonceUrl);

      var response =
          restTemplate.postForEntity(nonceUrl, request, MatrixCreateUserResponseDTO.class);

      if (nonNull(response.getBody()) && nonNull(response.getBody().getUserId())) {
        log.info("Successfully created Matrix ADMIN user: {}", redactor.pseudonym(username));
      }

      return response;
    } catch (Exception ex) {
      log.error(
          "Matrix Error: Could not create ADMIN user ({}): {}",
          redactor.pseudonym(username),
          redactor.scrub(ex.getMessage()));
      throw new MatrixCreateUserException(
          String.format(
              "Could not create ADMIN user (%s) in Matrix", redactor.pseudonym(username)));
    }
  }

  /**
   * Public method to get admin token for operations requiring Matrix authentication.
   *
   * @return admin access token, or null if failed
   */
  public String getAdminToken() {
    return getAdminAccessToken();
  }

  /**
   * Checks whether a Matrix user with the given localpart already exists on this homeserver.
   *
   * <p>Matrix user IDs are global (not per-tenant), so this is the authoritative occupancy check
   * for anonymous usernames: a localpart can be orphaned in Matrix (present here but absent from
   * MariaDB and Keycloak, e.g. left behind by a rolled-back or externally cleaned-up account), and
   * such an orphan still makes {@code createUser} fail with {@code M_USER_IN_USE}.
   *
   * <p>Best effort: an unanswerable check reads as "does not exist". That is only right for a
   * caller that a later {@code M_USER_IN_USE} stops anyway; a caller that uses the answer to decide
   * whether to provision uses {@link #userExistsOrFail(String)} (ORISO-UserService#1203).
   *
   * @param localpart the Matrix localpart (the part before {@code :server}); it is lowercased,
   *     because Synapse stores localparts in lower case
   * @return {@code true} if the user exists, {@code false} if it does not (HTTP 404) or if
   *     existence could not be determined (so callers still make forward progress rather than
   *     looping forever when the admin API is unavailable)
   */
  public boolean userExists(String localpart) {
    return Boolean.TRUE.equals(lookUpExistence(localpart));
  }

  /**
   * As {@link #userExists(String)}, but an existence that cannot be determined is an error, not a
   * {@code false}: the caller provisions on {@code false}, and provisioning on a guess is how a
   * reachable account gets re-registered or renamed (ORISO-UserService#1203). The admin login is
   * the regular one, unlike {@link #userExistsStrict(String)}, which serves anonymous availability.
   *
   * @param localpart the Matrix localpart; lowercased like in {@link #userExists(String)}
   * @return {@code true} for an existing account (deactivated included), {@code false} only for a
   *     confirmed 404
   * @throws ServiceUnavailableException when the homeserver could not answer
   * @throws IllegalArgumentException for a blank localpart, which no lookup can answer
   */
  public boolean userExistsOrFail(String localpart) {
    if (localpart == null || localpart.isBlank()) {
      throw new IllegalArgumentException("Matrix localpart must not be blank");
    }
    var exists = lookUpExistence(localpart);
    if (exists == null) {
      throw new ServiceUnavailableException("Matrix user existence could not be determined");
    }
    return exists;
  }

  /** {@code true}/{@code false} for a definite answer, {@code null} when there is none. */
  private Boolean lookUpExistence(String localpart) {
    if (localpart == null || localpart.isBlank()) {
      return false;
    }
    String matrixUserId =
        "@" + localpart.toLowerCase(java.util.Locale.ROOT) + ":" + matrixConfig.getServerName();
    try {
      String adminToken = getAdminToken();
      if (adminToken == null) {
        log.warn(
            "Could not get admin token for Matrix user existence check of {}",
            redactor.pseudonym(matrixUserId));
        return null;
      }
      URI url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_UPDATE_USER_ADMIN, java.util.Map.of("userId", matrixUserId));
      var headers = new HttpHeaders();
      headers.setBearerAuth(adminToken);
      var response =
          restTemplate.exchange(
              url,
              org.springframework.http.HttpMethod.GET,
              new HttpEntity<>(headers),
              String.class);
      return response.getStatusCode().is2xxSuccessful() ? Boolean.TRUE : null;
    } catch (org.springframework.web.client.HttpClientErrorException.NotFound ex) {
      return false;
    } catch (Exception ex) {
      log.warn(
          "Could not check Matrix user existence for {}: {}",
          redactor.pseudonym(matrixUserId),
          redactor.scrub(ex.getMessage()));
      return null;
    }
  }

  /**
   * Checks user occupancy without interpreting dependency failures as an available username.
   * Returns false only for a confirmed 404 from the user lookup, true for a successful response,
   * and throws when occupancy cannot be determined. Existing best-effort callers retain {@link
   * #userExists(String)} semantics.
   */
  public boolean userExistsStrict(String localpart) {
    if (localpart == null || localpart.isBlank()) {
      throw new IllegalArgumentException("Matrix localpart must not be blank");
    }
    try {
      // Anonymous availability requests must never invoke login or account bootstrap.
      String adminToken = matrixConfig.getAvailabilityAdminAccessToken();
      if (adminToken == null
          || adminToken.isBlank()
          || matrixConfig.getServerName() == null
          || matrixConfig.getServerName().isBlank()) {
        throw new ServiceUnavailableException("Matrix user availability could not be determined");
      }
      String matrixUserId =
          "@" + localpart.toLowerCase(java.util.Locale.ROOT) + ":" + matrixConfig.getServerName();
      URI url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_UPDATE_USER_ADMIN, java.util.Map.of("userId", matrixUserId));
      var headers = new HttpHeaders();
      headers.setBearerAuth(adminToken);
      try {
        var response =
            restTemplate.exchange(
                url,
                org.springframework.http.HttpMethod.GET,
                new HttpEntity<>(headers),
                String.class);
        if (response.getStatusCode().is2xxSuccessful()) {
          return true;
        }
        if (response.getStatusCode().value() == 404) {
          return false;
        }
      } catch (HttpStatusCodeException exception) {
        if (exception.getStatusCode().value() == 404) {
          return false;
        }
      }
    } catch (RuntimeException exception) {
      // Do not log upstream exceptions: URLs and messages may contain credentials.
      throw new ServiceUnavailableException("Matrix user availability could not be determined");
    }
    throw new ServiceUnavailableException("Matrix user availability could not be determined");
  }

  /**
   * Creates a short-lived Matrix access token for a user via the Synapse admin API.
   *
   * @param matrixUserId full Matrix user ID, e.g. {@code @user:server}
   * @param validForMs validity duration in milliseconds
   * @return login response body, including {@code access_token}, or {@code null} when unavailable
   */
  public java.util.Map<String, Object> loginAsUser(String matrixUserId, long validForMs) {
    return loginAsUser(matrixUserId, validForMs, false);
  }

  private java.util.Map<String, Object> loginAsUser(
      String matrixUserId, long validForMs, boolean retryTransientFailure) {
    if (matrixUserId == null || matrixUserId.isBlank()) {
      return null;
    }

    String adminToken = getAdminAccessToken();
    if (adminToken == null) {
      log.warn(
          "Matrix admin token unavailable; cannot create user token for {}",
          redactor.pseudonym(matrixUserId));
      if (retryTransientFailure) {
        throw new CallLookupUnavailableException("call user-token lookup unavailable");
      }
      return null;
    }

    try {
      URI uri = adminLoginAsUserUri(matrixUserId);

      var headers = getClientHttpHeaders(adminToken);
      headers.setContentType(MediaType.APPLICATION_JSON);

      var body = new java.util.HashMap<String, Object>();
      if (validForMs > 0) {
        body.put("valid_until_ms", System.currentTimeMillis() + validForMs);
      }

      HttpEntity<java.util.Map<String, Object>> request = new HttpEntity<>(body, headers);

      var response = restTemplate.postForEntity(uri, request, java.util.Map.class);

      @SuppressWarnings("unchecked")
      java.util.Map<String, Object> responseBody =
          response.getBody() == null
              ? java.util.Map.of()
              : (java.util.Map<String, Object>) response.getBody();
      return responseBody;
    } catch (HttpStatusCodeException ex) {
      log.error(
          "Matrix Error: Could not create login token for user ({}). Status: {}, errcode: {}",
          redactor.pseudonym(matrixUserId),
          ex.getStatusCode(),
          errcodeOf(ex));
      if (retryTransientFailure
          && (ex.getStatusCode().value() == 401 || isRetryableCallLookupStatus(ex))) {
        if (ex.getStatusCode().value() == 401) {
          invalidateAdminAccessToken();
        }
        throw new CallLookupUnavailableException("call user-token lookup unavailable", ex);
      }
      return null;
    } catch (Exception ex) {
      log.error(
          "Matrix Error: Could not create login token for user ({}). Reason: {}",
          redactor.pseudonym(matrixUserId),
          redactor.scrub(ex.getMessage()));
      if (retryTransientFailure
          && ex instanceof org.springframework.web.client.RestClientException) {
        throw new CallLookupUnavailableException("call user-token lookup unavailable", ex);
      }
      return null;
    }
  }

  private static String encodeMatrixUserIdForAdminPath(String matrixUserId) {
    try {
      return UriUtils.encode(
          UriUtils.decode(matrixUserId, StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException ex) {
      return UriUtils.encode(matrixUserId, StandardCharsets.UTF_8);
    }
  }

  private URI adminLoginAsUserUri(String matrixUserId) {
    String encodedMatrixUserId = encodeMatrixUserIdForAdminPath(matrixUserId);
    String url =
        matrixConfig.getApiUrl(String.format(ENDPOINT_ADMIN_LOGIN_AS_USER, encodedMatrixUserId));
    return URI.create(url);
  }

  public String loginAsUserAccessToken(String matrixUserId) {
    return serverOperationToken(matrixUserId, false);
  }

  private String loginAsUserAccessTokenForCall(String matrixUserId) {
    return serverOperationToken(matrixUserId, true);
  }

  private String serverOperationToken(String matrixUserId, boolean retryTransientFailure) {
    if (matrixUserId == null || matrixUserId.isBlank()) {
      return null;
    }
    long now = nowSupplier.getAsLong();
    serverOperationTokenCache
        .entrySet()
        .removeIf(
            e -> isExpired(e.getValue().expiryMs - SERVER_OPERATION_TOKEN_REUSE_MARGIN_MS, now));
    var cached = serverOperationTokenCache.get(matrixUserId);
    if (cached != null) {
      return cached.token;
    }
    var tokenResponse =
        loginAsUser(matrixUserId, SERVER_OPERATION_TOKEN_TTL_MS, retryTransientFailure);
    if (tokenResponse == null || tokenResponse.get("access_token") == null) {
      return null;
    }
    String token = String.valueOf(tokenResponse.get("access_token"));
    serverOperationTokenCache.put(
        matrixUserId, new CachedImpersonationToken(token, now + SERVER_OPERATION_TOKEN_TTL_MS));
    return token;
  }

  /** Drops cached impersonation tokens, e.g. after the homeserver account was deactivated. */
  public void evictUserAccessTokens(String matrixUserId) {
    if (matrixUserId == null) {
      return;
    }
    serverOperationTokenCache.remove(matrixUserId);
    impersonationTokenCache.remove(matrixUserId);
  }

  /**
   * Locks a person out of an account that has to stay: replaces its password with a random one that
   * nobody keeps and ends all its logins and devices. The account stays active and in its rooms, so
   * the server can still act for it through the admin login-as-user. Deleting the devices alone
   * would not do: a browser holds a stable password and {@code /login} is public. A later {@link
   * #loginBrowserDevice} sets the browser password again, so the caller must make sure the person
   * cannot reach that.
   *
   * <p>Never throws. The endpoint cannot create an account.
   *
   * @param matrixUserId full Matrix user ID
   * @return true when the homeserver confirmed the reset
   */
  public boolean resetPasswordAndLogOut(String matrixUserId) {
    // Cached tokens of this account may stop working with the reset.
    evictUserAccessTokens(matrixUserId);
    try {
      String adminToken = getAdminToken();
      if (adminToken == null) {
        log.warn("Could not get admin token for a Matrix password reset");
        return false;
      }
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_RESET_PASSWORD, java.util.Map.of("userId", matrixUserId));
      var headers = new HttpHeaders();
      headers.setContentType(MediaType.APPLICATION_JSON);
      headers.setBearerAuth(adminToken);
      var body = new MatrixPasswordResetRequestDTO();
      body.setNewPassword(java.util.UUID.randomUUID() + "-" + java.util.UUID.randomUUID());
      body.setLogoutDevices(true);
      var response =
          restTemplate.exchange(
              url,
              org.springframework.http.HttpMethod.POST,
              new HttpEntity<>(body, headers),
              String.class);
      return response.getStatusCode().is2xxSuccessful();
    } catch (Exception ex) {
      if (ex instanceof HttpStatusCodeException httpError
          && httpError.getStatusCode().value() == 401) {
        invalidateAdminAccessToken();
      }
      log.warn(
          "Failed to reset the password of Matrix user {}: {}",
          redactor.pseudonym(matrixUserId),
          redactor.scrub(ex.getMessage()));
      return false;
    } finally {
      // Again: a concurrent operation may have cached a token while the reset was running.
      evictUserAccessTokens(matrixUserId);
    }
  }

  /**
   * Creates a device-bound Matrix login for browser E2EE without persisting a Matrix password.
   *
   * <p>Synapse admin impersonation tokens deliberately have no device and therefore cannot upload
   * encryption keys. A stable account credential is derived server-side; ordinary browser logins do
   * not invalidate another device's interactive authentication. Existing devices remain logged in,
   * and the standard client login binds the returned token to {@code deviceId}. The credential is
   * returned only for browser memory, never persisted by the application.
   *
   * @param matrixUserId full local Matrix user ID
   * @param deviceId stable browser device ID
   * @return standard Matrix login response, or {@code null} when the login cannot be created
   * @throws MatrixBrowserLoginRateLimitedException if Synapse throttles the browser device login
   */
  public java.util.Map<String, Object> loginBrowserDevice(String matrixUserId, String deviceId) {
    if (matrixUserId == null || matrixUserId.isBlank() || !MatrixIds.isDeviceId(deviceId)) {
      return null;
    }

    String adminToken = getAdminAccessToken();
    if (adminToken == null) {
      return null;
    }

    var browserLoginLock =
        browserLoginLocks.computeIfAbsent(
            matrixUserId, ignored -> new java.util.concurrent.locks.ReentrantLock());
    browserLoginLock.lock();
    try {
      String browserCredential =
          MatrixBrowserCredential.derive(matrixConfig.getRegistrationSharedSecret(), matrixUserId);

      var loginHeaders = new HttpHeaders();
      loginHeaders.setContentType(MediaType.APPLICATION_JSON);
      var loginBody = new MatrixLoginRequestDTO();
      loginBody.setType("m.login.password");
      loginBody.setUser(matrixUserId);
      loginBody.setPassword(browserCredential);
      loginBody.setDeviceId(deviceId);
      loginBody.setInitialDeviceDisplayName("ORISO Web");
      var loginRequest = new HttpEntity<>(loginBody, loginHeaders);

      // The credential is derived and never changes, so once set it simply works. Writing it is a
      // bcrypt hash on Synapse (0.75-2.9 s on Dev, ORISO-Frontend#2272): set it only when Synapse
      // refuses it, i.e. on a user's first browser login or after the password changed elsewhere.
      java.util.Map<?, ?> loginResponse;
      try {
        loginResponse = postBrowserLogin(loginRequest);
      } catch (HttpClientErrorException ex) {
        if (ex.getStatusCode() != HttpStatus.FORBIDDEN) {
          throw ex;
        }
        setBrowserCredential(adminToken, matrixUserId, browserCredential);
        loginResponse = postBrowserLogin(loginRequest);
      }
      if (loginResponse == null
          || loginResponse.get("access_token") == null
          || loginResponse.get("device_id") == null) {
        return null;
      }

      @SuppressWarnings("unchecked")
      var responseBody = new java.util.HashMap<>((java.util.Map<String, Object>) loginResponse);
      responseBody.put("interactive_auth_password", browserCredential);
      return responseBody;
    } catch (MatrixBrowserLoginRateLimitedException ex) {
      log.warn(
          "Matrix browser device login was rate limited for user {}",
          redactor.pseudonym(matrixUserId));
      throw ex;
    } catch (Exception ex) {
      log.error(
          "Matrix browser device login failed for user {}: {}",
          redactor.pseudonym(matrixUserId),
          ex instanceof HttpStatusCodeException httpError
              ? httpError.getStatusCode() + " errcode=" + browserLoginErrorCode(httpError)
              : ex.getClass().getSimpleName());
      // The token endpoint translates a failed login to 503.
      return null;
    } finally {
      browserLoginLock.unlock();
    }
  }

  private java.util.Map<?, ?> postBrowserLogin(HttpEntity<MatrixLoginRequestDTO> loginRequest) {
    try {
      return restTemplate
          .postForEntity(matrixConfig.getApiUrl(ENDPOINT_LOGIN), loginRequest, java.util.Map.class)
          .getBody();
    } catch (HttpClientErrorException ex) {
      if (ex.getStatusCode() != HttpStatus.TOO_MANY_REQUESTS) {
        throw ex;
      }
      throw new MatrixBrowserLoginRateLimitedException(
          browserLoginRetryAfterSeconds(ex, nowSupplier.getAsLong()));
    }
  }

  private void setBrowserCredential(
      String adminToken, String matrixUserId, String browserCredential) {
    var adminHeaders = getClientHttpHeaders(adminToken);
    adminHeaders.setContentType(MediaType.APPLICATION_JSON);
    var updateBody = new MatrixPasswordUpdateRequestDTO();
    updateBody.setPassword(browserCredential);
    updateBody.setLogoutDevices(false);
    var updateUri =
        MatrixUrlBuilder.buildUrl(
            matrixConfig, ENDPOINT_UPDATE_USER_ADMIN, java.util.Map.of("userId", matrixUserId));
    restTemplate.exchange(
        updateUri,
        org.springframework.http.HttpMethod.PUT,
        new HttpEntity<>(updateBody, adminHeaders),
        java.util.Map.class);
  }

  private static String browserLoginErrorCode(HttpStatusCodeException error) {
    var code = errcodeOf(error);
    // The upstream response is untrusted. Keep the diagnostic to known Matrix error codes.
    return switch (code) {
      case "M_BAD_JSON",
              "M_FORBIDDEN",
              "M_INVALID_PARAM",
              "M_LIMIT_EXCEEDED",
              "M_MISSING_PARAM",
              "M_MISSING_TOKEN",
              "M_NOT_FOUND",
              "M_NOT_JSON",
              "M_UNKNOWN",
              "M_UNKNOWN_TOKEN",
              "M_UNRECOGNIZED",
              "M_USER_DEACTIVATED",
              "M_USER_LOCKED" ->
          code;
      default -> "unknown";
    };
  }

  private static OptionalInt browserLoginRetryAfterSeconds(
      HttpClientErrorException ex, long nowMillis) {
    long headerSeconds = retryAfterHeaderSeconds(ex.getResponseHeaders(), nowMillis);
    long bodySeconds = retryAfterBodySeconds(ex.getResponseBodyAsString());
    // Honor both upstream hints. Omit delays we cannot represent instead of shortening them.
    long delay = Math.max(headerSeconds, bodySeconds);
    return delay > 0 && delay <= Integer.MAX_VALUE
        ? OptionalInt.of((int) delay)
        : OptionalInt.empty();
  }

  static long retryAfterHeaderSeconds(HttpHeaders headers, long nowMillis) {
    String value = headers == null ? null : headers.getFirst(HttpHeaders.RETRY_AFTER);
    if (value == null) {
      return 0;
    }
    if (value.trim().matches("[0-9]+")) {
      try {
        return Long.parseLong(value.trim());
      } catch (NumberFormatException ignored) {
        return Long.MAX_VALUE;
      }
    }
    try {
      long deadline = headers.getFirstDate(HttpHeaders.RETRY_AFTER);
      return deadline > nowMillis ? Math.ceilDiv(deadline - nowMillis, 1000) : 0;
    } catch (IllegalArgumentException ignored) {
      return 0;
    }
  }

  private static long retryAfterBodySeconds(String body) {
    try {
      var millis = MATRIX_LOGIN_ERROR_READER.readTree(body).path("retry_after_ms");
      if (!millis.isIntegralNumber() || millis.bigIntegerValue().signum() <= 0) {
        return 0;
      }
      return millis.canConvertToLong() ? Math.ceilDiv(millis.longValue(), 1000) : Long.MAX_VALUE;
    } catch (JsonProcessingException ignored) {
      // The upstream error body is untrusted and may contain credentials.
      return 0;
    }
  }

  /**
   * Gets or creates an admin access token for administrative operations. Creates a technical admin
   * user if it doesn't exist.
   *
   * @return admin access token, or null if failed
   */
  private String getAdminAccessToken() {
    // Check if cached token is still valid (expires in 1 hour, we refresh after 50
    // minutes)
    long now = nowSupplier.getAsLong();
    if (cachedAdminToken != null && !isExpired(adminTokenExpiry, now)) {
      return cachedAdminToken;
    }

    try {
      String adminUsername = matrixConfig.getAdminUsername();
      String adminPassword = matrixConfig.getAdminPassword();
      if (adminUsername == null
          || adminUsername.isBlank()
          || adminPassword == null
          || adminPassword.isBlank()) {
        log.warn("Matrix admin credentials are not configured; skipping privileged sync login.");
        return null;
      }

      // Try to login first
      String adminDeviceId = adminDeviceId();
      String token = loginUser(adminUsername, adminPassword, adminDeviceId);

      // If login fails, create the ADMIN user (with admin=true)
      if (token == null) {
        log.info("Creating Matrix admin user: {}", redactor.pseudonym(adminUsername));
        try {
          // Create admin user manually with admin=true
          createAdminUser(adminUsername, adminPassword);
          token = loginUser(adminUsername, adminPassword, adminDeviceId);
        } catch (Exception e) {
          log.warn(
              "Could not create admin user, trying login again: {}",
              redactor.scrub(e.getMessage()));
          token = loginUser(adminUsername, adminPassword, adminDeviceId);
        }
      }

      if (token != null) {
        cachedAdminToken = token;
        adminTokenExpiry = now + (50 * 60 * 1000); // 50 minutes
        log.debug("Cached admin token (expires in 50 min)");
      }

      return token;
    } catch (Exception e) {
      log.error("Failed to get admin access token: {}", redactor.scrub(e.getMessage()));
      return null;
    }
  }

  private void invalidateAdminAccessToken() {
    cachedAdminToken = null;
    adminTokenExpiry = 0;
    String adminUsername = matrixConfig.getAdminUsername();
    if (adminUsername != null) {
      accessTokenCache.remove(adminUsername);
    }
  }

  /**
   * The profile display name of a Matrix account, read through the Synapse admin API.
   *
   * @param matrixUserId the full Matrix user id
   * @return the display name, or {@code null} when the homeserver has no such account or the
   *     account has no display name
   * @throws IllegalStateException when the homeserver could not answer; the caller must not treat
   *     that as "no name"
   */
  @Override
  public String readDisplayName(String matrixUserId) {
    var user = readAdminUserOrFail(matrixUserId);
    var displayName = user == null ? null : user.get("displayname");
    return displayName instanceof String name ? name : null;
  }

  /**
   * Updates a Matrix user's display name using Synapse ADMIN v2 API.
   *
   * @param matrixUserId the full Matrix user ID (e.g., @username:domain)
   * @param displayName the new display name
   * @return true if successful, false otherwise
   */
  @Override
  public boolean updateUserDisplayName(String matrixUserId, String displayName) {
    try {
      String adminToken = getAdminAccessToken();
      if (adminToken == null) {
        log.warn("Could not get admin token for Matrix display name update");
        return false;
      }

      // Update display name using Synapse ADMIN v2 API
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_UPDATE_USER_ADMIN, java.util.Map.of("userId", matrixUserId));

      var headers = new HttpHeaders();
      headers.setContentType(MediaType.APPLICATION_JSON);
      headers.setBearerAuth(adminToken);

      var body = new java.util.HashMap<String, Object>();
      body.put("displayname", displayName);

      var request = new HttpEntity<>(body, headers);

      ResponseEntity<String> response =
          restTemplate.exchange(
              url, org.springframework.http.HttpMethod.PUT, request, String.class);

      // The new display name is itself the personal datum, so only the fact of the update is
      // logged, never the value.
      log.info(
          "Successfully updated Matrix display name for user: {}",
          redactor.pseudonym(matrixUserId));
      return response.getStatusCode().is2xxSuccessful();

    } catch (Exception ex) {
      log.warn(
          "Failed to update Matrix display name for user {}: {}",
          redactor.pseudonym(matrixUserId),
          redactor.scrub(ex.getMessage()));
      return false;
    }
  }

  /**
   * Deactivates and erases a Matrix user via the Synapse admin API.
   *
   * @param matrixUserId the full Matrix user ID (e.g., @username:domain)
   * @return true if successful, false otherwise
   */
  @Override
  public boolean deactivateUser(String matrixUserId) {
    return deactivateUser(matrixUserId, true);
  }

  /**
   * Deactivates a Matrix user. {@code erase = false} keeps the user's events and profile for the
   * people still in the room, used when a temporary account's messages are kept (ADR-029 §5).
   */
  public boolean deactivateUser(String matrixUserId, boolean erase) {
    evictUserAccessTokens(matrixUserId);
    try {
      String adminToken = getAdminToken();
      if (adminToken == null) {
        log.warn("Could not get admin token for Matrix user deactivation");
        return false;
      }

      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_DEACTIVATE_USER, java.util.Map.of("userId", matrixUserId));

      var headers = new HttpHeaders();
      headers.setContentType(MediaType.APPLICATION_JSON);
      headers.setBearerAuth(adminToken);

      var body = new java.util.HashMap<String, Object>();
      body.put("erase", erase);

      var request = new HttpEntity<>(body, headers);

      ResponseEntity<String> response =
          restTemplate.exchange(
              url, org.springframework.http.HttpMethod.POST, request, String.class);

      log.info("Successfully deactivated Matrix user: {}", redactor.pseudonym(matrixUserId));
      return response.getStatusCode().is2xxSuccessful();

    } catch (org.springframework.web.client.HttpClientErrorException.NotFound gone) {
      // Nobody can sign in with a user Synapse no longer knows: deactivation has already happened
      // (ORISO-Admin#1523), as for a missing Keycloak user.
      log.warn(
          "Matrix user {} not found, treating it as already deactivated",
          redactor.pseudonym(matrixUserId));
      return true;
    } catch (Exception ex) {
      log.warn(
          "Failed to deactivate Matrix user {}: {}",
          redactor.pseudonym(matrixUserId),
          redactor.scrub(ex.getMessage()));
      return false;
    }
  }

  /**
   * Redacts every event the user sent in the given rooms through the Synapse admin API (Synapse
   * 1.116+), used when a temporary account's messages are deleted with it (ADR-029 §5). Synapse
   * runs it as a background task: the returned id is polled with {@link #redactionStatus}.
   */
  public java.util.Optional<String> submitRedaction(
      String matrixUserId, java.util.List<String> roomIds) {
    try {
      String adminToken = getAdminToken();
      if (adminToken == null) {
        log.warn("Could not get admin token for Matrix event redaction");
        return java.util.Optional.empty();
      }
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_REDACT_USER_EVENTS, java.util.Map.of("userId", matrixUserId));
      var headers = new HttpHeaders();
      headers.setContentType(MediaType.APPLICATION_JSON);
      headers.setBearerAuth(adminToken);
      var body = new java.util.HashMap<String, Object>();
      body.put("rooms", roomIds);
      body.put("reason", "Temporary account deleted");
      // Synapse's default is 1000 events per room; a guest's whole history must go.
      body.put("limit", REDACT_EVENT_LIMIT);
      var response =
          restTemplate
              .exchange(
                  url,
                  org.springframework.http.HttpMethod.POST,
                  new HttpEntity<>(body, headers),
                  java.util.Map.class)
              .getBody();
      return response != null && response.get("redact_id") instanceof String id && !id.isBlank()
          ? java.util.Optional.of(id)
          : java.util.Optional.empty();
    } catch (Exception ex) {
      log.warn(
          "Failed to redact Matrix events of user {}: {}",
          redactor.pseudonym(matrixUserId),
          redactor.scrub(ex.getMessage()));
      return java.util.Optional.empty();
    }
  }

  /** State of an asynchronous Synapse redaction task. */
  public enum RedactionStatus {
    RUNNING,
    COMPLETE,
    FAILED
  }

  /**
   * COMPLETE only once the task finished without failed redactions; FAILED when it failed or is
   * unknown to Synapse (submit again); RUNNING while it runs or cannot be read (ask again later).
   */
  public RedactionStatus redactionStatus(String redactId) {
    try {
      String adminToken = getAdminToken();
      if (adminToken == null) return RedactionStatus.RUNNING;
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_REDACT_STATUS, java.util.Map.of("redactId", redactId));
      var headers = new HttpHeaders();
      headers.setBearerAuth(adminToken);
      var status =
          restTemplate
              .exchange(
                  url,
                  org.springframework.http.HttpMethod.GET,
                  new HttpEntity<>(headers),
                  java.util.Map.class)
              .getBody();
      var state = status == null ? null : status.get("status");
      if ("complete".equals(state)) {
        return status.get("failed_redactions") instanceof java.util.Map<?, ?> failed
                && !failed.isEmpty()
            ? RedactionStatus.FAILED
            : RedactionStatus.COMPLETE;
      }
      return "failed".equals(state) ? RedactionStatus.FAILED : RedactionStatus.RUNNING;
    } catch (org.springframework.web.client.HttpClientErrorException ex) {
      if (ex.getStatusCode().value() == 404) return RedactionStatus.FAILED;
      log.warn("Could not read a Matrix redaction status: {}", ex.getStatusCode().value());
      return RedactionStatus.RUNNING;
    } catch (Exception ex) {
      log.warn("Could not read a Matrix redaction status: {}", ex.getClass().getSimpleName());
      return RedactionStatus.RUNNING;
    }
  }

  /**
   * Epoch millis of the newest message-bearing event in a room (plain, encrypted or sticker), 0
   * when the room has none. Filtered on the server and read with the admin API, so the admin need
   * not be a member.
   *
   * @throws RoomEventUnavailableException when Matrix cannot tell, including events that carry no
   *     message time: unknown is never "inactive"
   */
  public long latestMessageTimestamp(String roomId) {
    try {
      String adminToken = getAdminToken();
      if (adminToken == null) throw new IllegalStateException("no admin token");
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig,
              ENDPOINT_ADMIN_ROOM_MESSAGES,
              java.util.Map.of("roomId", roomId),
              java.util.Map.of("dir", "b", "limit", 10, "filter", MESSAGE_EVENT_FILTER));
      var headers = new HttpHeaders();
      headers.setBearerAuth(adminToken);
      var body =
          restTemplate
              .exchange(
                  url,
                  org.springframework.http.HttpMethod.GET,
                  new HttpEntity<>(headers),
                  java.util.Map.class)
              .getBody();
      if (body == null || !(body.get("chunk") instanceof java.util.List<?> chunk))
        throw new IllegalStateException("no chunk");
      if (chunk.isEmpty()) return 0L;
      return chunk.stream()
          .filter(java.util.Map.class::isInstance)
          .map(java.util.Map.class::cast)
          .filter(event -> MESSAGE_EVENT_TYPES.contains(event.get("type")))
          .map(event -> event.get("origin_server_ts"))
          .filter(Number.class::isInstance)
          .mapToLong(ts -> ((Number) ts).longValue())
          .max()
          .orElseThrow(() -> new IllegalStateException("no message time"));
    } catch (RuntimeException ex) {
      throw new RoomEventUnavailableException(ex);
    }
  }

  /**
   * Reversibly blocks authenticated access, including existing Matrix sessions, without erasing
   * account data or encryption keys. Confirm existence before PUT because Synapse's user endpoint
   * otherwise creates an account. Completion requires a fresh read of the persisted lock state.
   */
  public boolean setAccountSuspended(String matrixUserId, boolean suspended) {
    try {
      String token = getAdminToken();
      if (token == null) return false;
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig,
              "/_synapse/admin/v2/users/{userId}",
              java.util.Map.of("userId", matrixUserId));
      var headers = new HttpHeaders();
      headers.setContentType(MediaType.APPLICATION_JSON);
      headers.setBearerAuth(token);
      var read = new HttpEntity<Void>(headers);
      var existing =
          restTemplate.exchange(
              url, org.springframework.http.HttpMethod.GET, read, java.util.Map.class);
      if (existing.getBody() == null) return false;
      if (!Boolean.valueOf(suspended).equals(existing.getBody().get("locked"))) {
        var response =
            restTemplate.exchange(
                url,
                org.springframework.http.HttpMethod.PUT,
                new HttpEntity<>(java.util.Map.of("locked", suspended), headers),
                java.util.Map.class);
        if (response.getStatusCode().value() != 200) return false;
      }
      var confirmed =
          restTemplate.exchange(
              url, org.springframework.http.HttpMethod.GET, read, java.util.Map.class);
      return confirmed.getBody() != null
          && Boolean.valueOf(suspended).equals(confirmed.getBody().get("locked"));
    } catch (Exception failure) {
      log.warn(
          "Matrix account lock could not be confirmed: type={}",
          failure.getClass().getSimpleName());
      return false;
    }
  }

  /** Reads the reversible access lock without creating or modifying a Matrix identity. */
  public java.util.Optional<Boolean> getAccountLocked(String matrixUserId) {
    try {
      String token = getAdminToken();
      if (token == null) return java.util.Optional.empty();
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig,
              "/_synapse/admin/v2/users/{userId}",
              java.util.Map.of("userId", matrixUserId));
      var headers = new HttpHeaders();
      headers.setBearerAuth(token);
      var response =
          restTemplate.exchange(
              url,
              org.springframework.http.HttpMethod.GET,
              new HttpEntity<Void>(headers),
              java.util.Map.class);
      if (response.getBody() != null && response.getBody().get("locked") instanceof Boolean locked)
        return java.util.Optional.of(locked);
      return java.util.Optional.empty();
    } catch (Exception failure) {
      return java.util.Optional.empty();
    }
  }

  /** Outcome of a Synapse room purge, distinguishing "already gone" from a genuine failure. */
  public enum RoomPurgeOutcome {
    /** Synapse accepted the purge. */
    PURGED,
    /** Synapse does not know the room id any more, so there is nothing left to purge. */
    ALREADY_GONE,
    /** The purge did not happen and the room may still exist. */
    FAILED
  }

  /**
   * Purges a Matrix room and its message history via the Synapse admin API.
   *
   * <p>A room Synapse does not know (404) counts as purged: the goal of every caller is that the
   * room no longer exists, and that is already the case (#1118). Callers that need to tell the two
   * apart use {@link #purgeRoomOrConfirmGone(String)}.
   *
   * @param matrixRoomId the Matrix room ID
   * @return true if the room is gone, false otherwise
   */
  public boolean purgeRoom(String matrixRoomId) {
    return purgeRoomOrConfirmGone(matrixRoomId) != RoomPurgeOutcome.FAILED;
  }

  /**
   * Purges a Matrix room and reports whether the room is gone afterwards, either because Synapse
   * purged it now or because it did not exist any more (#1116, #1118).
   *
   * @param matrixRoomId the Matrix room ID
   * @return {@link RoomPurgeOutcome#PURGED} when Synapse accepted the purge, {@link
   *     RoomPurgeOutcome#ALREADY_GONE} on a 404 from Synapse, {@link RoomPurgeOutcome#FAILED} on
   *     any other problem
   */
  public RoomPurgeOutcome purgeRoomOrConfirmGone(String matrixRoomId) {
    try {
      String adminToken = getAdminToken();
      if (adminToken == null) {
        log.warn("Could not get admin token for Matrix room purge");
        return RoomPurgeOutcome.FAILED;
      }

      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_PURGE_ROOM, java.util.Map.of("roomId", matrixRoomId));

      var headers = new HttpHeaders();
      headers.setContentType(MediaType.APPLICATION_JSON);
      headers.setBearerAuth(adminToken);

      var body = new java.util.HashMap<String, Object>();
      body.put("purge", true);

      var request = new HttpEntity<>(body, headers);

      ResponseEntity<String> response =
          restTemplate.exchange(
              url, org.springframework.http.HttpMethod.DELETE, request, String.class);

      if (!response.getStatusCode().is2xxSuccessful()) {
        log.warn(
            "Failed to purge Matrix room {}: status {}", matrixRoomId, response.getStatusCode());
        return RoomPurgeOutcome.FAILED;
      }
      log.info("Successfully purged Matrix room: {}", matrixRoomId);
      return RoomPurgeOutcome.PURGED;

    } catch (HttpClientErrorException.NotFound ex) {
      log.info("Matrix room {} no longer exists, nothing to purge", matrixRoomId);
      return RoomPurgeOutcome.ALREADY_GONE;
    } catch (Exception ex) {
      log.warn("Failed to purge Matrix room {}: {}", matrixRoomId, redactor.scrub(ex.getMessage()));
      return RoomPurgeOutcome.FAILED;
    }
  }

  /** State of Synapse's asynchronous room deletion, as {@link #roomDeletionStatus} reads it. */
  public enum RoomDeletionStatus {
    /** A delete task for the room finished: the room and its history are gone. */
    COMPLETE,
    /** A delete task is still shutting the room down or purging it. */
    RUNNING,
    /** The last delete task failed; the room may still exist. */
    FAILED,
    /** Synapse holds no delete task for the room (never deleted, or the status was forgotten). */
    NO_TASK,
    /** The status could not be read. */
    UNKNOWN
  }

  /**
   * Reads the state of the room deletions Synapse ran for a room. The v2 room delete ({@link
   * #purgeRoomOrConfirmGone}) only queues the purge; this tells when it is done (#1117). Synapse
   * keeps a finished status for a limited time only, so {@link RoomDeletionStatus#NO_TASK} does not
   * prove the room exists: delete it again, which answers 404 once the room is gone.
   *
   * @param matrixRoomId the Matrix room ID
   * @return {@link RoomDeletionStatus#COMPLETE} once any task for the room finished, else {@link
   *     RoomDeletionStatus#RUNNING} while one runs, else {@link RoomDeletionStatus#FAILED}
   */
  public RoomDeletionStatus roomDeletionStatus(String matrixRoomId) {
    try {
      String adminToken = getAdminToken();
      if (adminToken == null) {
        return RoomDeletionStatus.UNKNOWN;
      }
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_ROOM_DELETE_STATUS, java.util.Map.of("roomId", matrixRoomId));
      var headers = new HttpHeaders();
      headers.setBearerAuth(adminToken);
      var body =
          restTemplate
              .exchange(
                  url,
                  org.springframework.http.HttpMethod.GET,
                  new HttpEntity<>(headers),
                  java.util.Map.class)
              .getBody();
      var states = new java.util.HashSet<Object>();
      if (body != null && body.get("results") instanceof java.util.List<?> results) {
        results.forEach(
            result -> {
              if (result instanceof java.util.Map<?, ?> task) {
                states.add(task.get("status"));
              }
            });
      }
      if (states.contains("complete")) {
        return RoomDeletionStatus.COMPLETE;
      }
      // Synapse's task scheduler reports scheduled/active; older releases shutting_down/purging.
      if (states.contains("scheduled")
          || states.contains("active")
          || states.contains("purging")
          || states.contains("shutting_down")) {
        return RoomDeletionStatus.RUNNING;
      }
      return states.contains("failed") ? RoomDeletionStatus.FAILED : RoomDeletionStatus.NO_TASK;
    } catch (HttpClientErrorException.NotFound ex) {
      return RoomDeletionStatus.NO_TASK;
    } catch (Exception ex) {
      // Not the message: an I/O error names the request URL, which carries the room id, and scrub
      // only replaces user ids.
      log.warn(
          "Could not read the deletion status of Matrix room {}: {}{}",
          redactor.roomPseudonym(matrixRoomId),
          ex.getClass().getSimpleName(),
          ex instanceof org.springframework.web.client.RestClientResponseException response
              ? " " + response.getStatusCode().value()
              : "");
      return RoomDeletionStatus.UNKNOWN;
    }
  }

  /** {@code known} is false when the lookup failed; a known lookup without a room id is a 404. */
  public record RoomAliasLookup(boolean known, String roomId) {}

  /**
   * Resolves a full room alias ({@code #name:server}). Only a 404 from Synapse proves that no room
   * carries the alias; any other failure is reported as unknown.
   */
  public RoomAliasLookup resolveRoomAlias(String roomAlias) {
    try {
      String adminToken = getAdminToken();
      if (adminToken == null) {
        return new RoomAliasLookup(false, null);
      }
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_ROOM_ALIAS, java.util.Map.of("roomAlias", roomAlias));
      var body =
          restTemplate
              .exchange(
                  url,
                  org.springframework.http.HttpMethod.GET,
                  new HttpEntity<>(getClientHttpHeaders(adminToken)),
                  java.util.Map.class)
              .getBody();
      return body != null && body.get("room_id") instanceof String roomId && !roomId.isBlank()
          ? new RoomAliasLookup(true, roomId)
          : new RoomAliasLookup(false, null);
    } catch (HttpClientErrorException.NotFound ex) {
      return new RoomAliasLookup(true, null);
    } catch (Exception ex) {
      log.warn("Could not resolve a Matrix room alias: {}", redactor.scrub(ex.getMessage()));
      return new RoomAliasLookup(false, null);
    }
  }

  /**
   * Whether Synapse itself says that the room does not exist. Any other outcome, including a failed
   * lookup, is not proof that the room is gone.
   *
   * @param matrixRoomId the Matrix room ID
   * @return {@code true} only on a 404 from Synapse
   */
  public boolean isRoomConfirmedGone(String matrixRoomId) {
    try {
      String adminToken = getAdminToken();
      if (adminToken == null) {
        return false;
      }
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_ROOM_MEMBERS, java.util.Map.of("roomId", matrixRoomId));
      restTemplate.exchange(
          url,
          org.springframework.http.HttpMethod.GET,
          new HttpEntity<>(getClientHttpHeaders(adminToken)),
          String.class);
      return false;
    } catch (HttpClientErrorException.NotFound ex) {
      // A 404 from a proxy or a wrong path says nothing about the room.
      return isMatrixRoomNotFound(ex);
    } catch (Exception ex) {
      log.warn(
          "Could not check whether Matrix room {} exists: {}",
          matrixRoomId,
          redactor.scrub(ex.getMessage()));
      return false;
    }
  }

  /**
   * Obtains a short-lived Matrix access token for {@code matrixUserId} via the Synapse admin API,
   * without requiring knowledge of the user's password.
   *
   * @param matrixUserId full Matrix user ID (e.g. {@code @username:domain})
   * @return access token, or null if admin impersonation failed
   */
  public String loginUserViaAdmin(String matrixUserId) {
    if (matrixUserId == null
        || matrixUserId.isBlank()
        || !matrixUserId.startsWith("@")
        || !matrixUserId.contains(":")) {
      return null;
    }

    long now = nowSupplier.getAsLong();
    impersonationTokenCache.entrySet().removeIf(e -> isExpired(e.getValue().expiryMs, now));

    CachedImpersonationToken cached = impersonationTokenCache.get(matrixUserId);
    if (cached != null) {
      return cached.token;
    }

    String adminToken = getAdminAccessToken();
    if (adminToken == null) {
      log.warn(
          "Cannot impersonate Matrix user {} without admin token",
          redactor.pseudonym(matrixUserId));
      return null;
    }

    try {
      URI uri = adminLoginAsUserUri(matrixUserId);

      var headers = new HttpHeaders();
      headers.setContentType(MediaType.APPLICATION_JSON);
      headers.setBearerAuth(adminToken);

      var response =
          restTemplate.postForEntity(
              uri, new HttpEntity<>(java.util.Map.of(), headers), java.util.Map.class);

      if (response.getBody() != null && response.getBody().containsKey("access_token")) {
        String accessToken = (String) response.getBody().get("access_token");
        impersonationTokenCache.put(
            matrixUserId,
            new CachedImpersonationToken(accessToken, now + IMPERSONATION_TOKEN_TTL_MS));
        log.debug(
            "Obtained admin impersonation token for Matrix user {}",
            redactor.pseudonym(matrixUserId));
        return accessToken;
      }

      log.error(
          "Matrix admin impersonation login failed for user {} - no access token",
          redactor.pseudonym(matrixUserId));
      return null;
    } catch (Exception ex) {
      log.error(
          "Matrix admin impersonation login failed for user {}: {}",
          redactor.pseudonym(matrixUserId),
          redactor.scrub(ex.getMessage()));
      return null;
    }
  }

  /**
   * Logs in a Matrix user with username/password and returns access token.
   *
   * @param username the username
   * @param password the password
   * @return the access token
   */
  public String loginUser(String username, String password) {
    return loginUser(username, password, null);
  }

  static String adminDeviceId() {
    String instance = System.getenv("HOSTNAME");
    if (instance == null || instance.isBlank()) {
      instance = "local";
    }
    String deviceId = ADMIN_DEVICE_ID_PREFIX + instance.replaceAll("[^A-Za-z0-9._=-]", "_");
    return deviceId.length() > 255 ? deviceId.substring(0, 255) : deviceId;
  }

  private String loginUser(String username, String password, String deviceId) {
    // Check cache first, evicting expired entries so a token invalidated on the homeserver
    // (e.g. after a password reset) is never served past its TTL and a fresh login is forced.
    long now = nowSupplier.getAsLong();
    accessTokenCache.entrySet().removeIf(e -> isExpired(e.getValue().expiryMs, now));

    CachedAccessToken cached = accessTokenCache.get(username);
    if (cached != null) {
      return cached.token;
    }

    try {
      var headers = new HttpHeaders();
      headers.setContentType(MediaType.APPLICATION_JSON);

      var loginRequest = new MatrixLoginRequestDTO();
      loginRequest.setType("m.login.password");
      loginRequest.setUser(username);
      loginRequest.setPassword(password);
      if (deviceId != null) {
        loginRequest.setDeviceId(deviceId);
      }

      HttpEntity<MatrixLoginRequestDTO> request = new HttpEntity<>(loginRequest, headers);

      var url = matrixConfig.getApiUrl(ENDPOINT_LOGIN);
      log.info("Logging in Matrix user: {} at URL: {}", redactor.pseudonym(username), url);

      var response = restTemplate.postForEntity(url, request, java.util.Map.class);

      if (response.getBody() != null && response.getBody().containsKey("access_token")) {
        String accessToken = (String) response.getBody().get("access_token");
        accessTokenCache.put(
            username, new CachedAccessToken(accessToken, now + ACCESS_TOKEN_CACHE_TTL_MS));
        log.info("Successfully logged in Matrix user: {}", redactor.pseudonym(username));
        return accessToken;
      }

      log.error(
          "Matrix login failed for user: {} - no access token in response",
          redactor.pseudonym(username));
      return null;
    } catch (Exception ex) {
      log.error(
          "Matrix Error: Could not login user ({}) in Matrix. Reason: {}",
          redactor.pseudonym(username),
          redactor.scrub(ex.getMessage()));
      return null;
    }
  }

  /**
   * Creates a new room in Matrix Synapse using the consultant's credentials.
   *
   * @param roomName the room name
   * @param roomAlias the room alias
   * @param consultantUsername the consultant's username
   * @param consultantPassword the consultant's password (from session context)
   * @return the room creation response
   * @throws MatrixCreateRoomException on failure
   */
  public ResponseEntity<MatrixCreateRoomResponseDTO> createRoomAsConsultant(
      String roomName, String roomAlias, String consultantUsername, String consultantPassword)
      throws MatrixCreateRoomException {

    String accessToken = loginUser(consultantUsername, consultantPassword);
    if (accessToken == null) {
      throw new MatrixCreateRoomException("Could not obtain access token for consultant");
    }

    return createRoom(roomName, roomAlias, accessToken);
  }

  public ResponseEntity<MatrixCreateRoomResponseDTO> createRoomAsMatrixUser(
      String roomName, String roomAlias, String matrixUserId) throws MatrixCreateRoomException {

    String accessToken = loginAsUserAccessToken(matrixUserId);
    if (accessToken == null) {
      throw new MatrixCreateRoomException("Could not obtain access token for Matrix user");
    }

    return createRoom(roomName, roomAlias, accessToken);
  }

  /** Same as {@link #createRoomAsMatrixUser}, for a members-only chat: only the admin invites. */
  public ResponseEntity<MatrixCreateRoomResponseDTO> createMembersOnlyRoomAsMatrixUser(
      String roomName, String roomAlias, String matrixUserId) throws MatrixCreateRoomException {

    String accessToken = loginAsUserAccessToken(matrixUserId);
    if (accessToken == null) {
      throw new MatrixCreateRoomException("Could not obtain access token for Matrix user");
    }

    try {
      return matrixRoomClient.createMembersOnlyRoom(
          roomName, roomAlias, accessToken, matrixConfig.isEncryptionEnabled());
    } catch (MatrixRoomRuleException failure) {
      throw removeRoomWithoutRules(failure);
    }
  }

  /**
   * The encrypted members-only room of a private group appointment, created by the admin, who alone
   * invites into it. Without an admin token or with encryption off there is none.
   */
  public ResponseEntity<MatrixCreateRoomResponseDTO> createPrivateAppointmentRoom(String alias)
      throws MatrixCreateRoomException {
    String token = getAdminAccessToken();
    if (token == null || !matrixConfig.isEncryptionEnabled())
      throw new MatrixCreateRoomException("Private calendar room unavailable");
    try {
      return matrixRoomClient.createMembersOnlyRoom("Gruppentermin", alias, token, true);
    } catch (MatrixRoomRuleException failure) {
      throw removeRoomWithoutRules(failure);
    }
  }

  /**
   * Creates a new room in Matrix Synapse.
   *
   * @param roomName the room name
   * @param roomAlias the room alias
   * @param accessToken the access token
   * @return the room creation response
   * @throws MatrixCreateRoomException on failure
   */
  public ResponseEntity<MatrixCreateRoomResponseDTO> createRoom(
      String roomName, String roomAlias, String accessToken) throws MatrixCreateRoomException {

    try {
      return matrixRoomClient.createRoom(
          roomName, roomAlias, accessToken, matrixConfig.isEncryptionEnabled());
    } catch (MatrixRoomRuleException failure) {
      throw removeRoomWithoutRules(failure);
    }
  }

  /**
   * A room that was created but could not get its moderation rules is never handed out. It is
   * purged here, so neither the room nor its alias stays on Synapse without a record. When the
   * purge fails as well, the failure is logged with the room ID for manual cleanup.
   */
  private MatrixRoomRuleException removeRoomWithoutRules(MatrixRoomRuleException failure) {
    if (!purgeRoom(failure.getRoomId())) {
      log.error(
          "Matrix room {} without its moderation rules could not be purged", failure.getRoomId());
    }
    return failure;
  }

  public String createSupportRoom(String localAlias, String originNonce, String creatorAccessToken)
      throws MatrixCreateRoomException {
    return matrixRoomClient.createSupportRoom(localAlias, originNonce, creatorAccessToken);
  }

  public boolean verifySupportRoomOrigin(
      String roomId, String expectedCreator, String originNonce, String creatorAccessToken) {
    return matrixRoomClient.verifySupportRoomOrigin(
        roomId, expectedCreator, originNonce, creatorAccessToken);
  }

  public boolean ensureSupportRoomModeration(String roomId, String creatorAccessToken) {
    return matrixRoomClient.ensureSupportRoomModeration(roomId, creatorAccessToken);
  }

  /**
   * Invites a user to a Matrix room.
   *
   * @param roomId the room ID
   * @param userId the user ID to invite
   * @param accessToken the access token
   * @return the invite response
   * @throws MatrixInviteUserException on failure
   */
  public ResponseEntity<MatrixInviteUserResponseDTO> inviteUserToRoom(
      String roomId, String userId, String accessToken) throws MatrixInviteUserException {

    return matrixRoomClient.inviteUserToRoom(roomId, userId, accessToken);
  }

  /** Single invite attempt; a 429 surfaces with the server's retry delay instead of a sleep. */
  public ResponseEntity<MatrixInviteUserResponseDTO> inviteUserToRoomOnce(
      String roomId, String userId, String accessToken) throws MatrixInviteUserException {

    return matrixRoomClient.inviteUserToRoomOnce(roomId, userId, accessToken);
  }

  /**
   * Accepts a room invitation (joins the room) on behalf of a user.
   *
   * @param roomId the room ID to join
   * @param accessToken the access token of the user who was invited
   * @return true if successful, false otherwise
   */
  public boolean joinRoom(String roomId, String accessToken) {
    return matrixRoomClient.joinRoom(roomId, accessToken);
  }

  public boolean joinRoomOnce(String roomId, String accessToken)
      throws MatrixJoinRateLimitedException, MatrixJoinTemporarilyUnavailableException {
    return matrixRoomClient.joinRoomOnce(roomId, accessToken);
  }

  /**
   * Ensures the technical Matrix admin is a member of the given room. The event-listener /sync loop
   * runs with the admin account and only receives events for rooms the admin has joined — without
   * this membership, message notifications for the room can never fire.
   *
   * <p>Invite-only session rooms reject a direct admin join, so an existing member is impersonated
   * (Synapse admin login-as-user) to invite the admin first.
   *
   * @param roomId the Matrix room ID
   * @param memberMatrixUserId full Matrix ID of a current room member used for the invite fallback
   * @return true when the admin is (now) a member of the room
   */
  public boolean ensureAdminInRoom(String roomId, String memberMatrixUserId) {
    if (roomId == null || roomId.isBlank()) {
      return false;
    }
    String adminToken = getAdminToken();
    if (adminToken == null) {
      return false;
    }

    // Direct join succeeds for public rooms or when the admin is already invited/joined.
    if (joinRoom(roomId, adminToken)) {
      return true;
    }

    // Invite-only room: impersonate a current member to invite the admin, then join.
    if (memberMatrixUserId == null || memberMatrixUserId.isBlank()) {
      return false;
    }
    String memberToken = loginAsUserAccessToken(memberMatrixUserId);
    if (memberToken == null) {
      log.warn(
          "Could not impersonate {} to invite the Matrix admin into {}",
          redactor.pseudonym(memberMatrixUserId),
          roomId);
      return false;
    }

    String adminMatrixId =
        "@" + matrixConfig.getAdminUsername() + ":" + matrixConfig.getServerName();
    try {
      inviteUserToRoom(roomId, adminMatrixId, memberToken);
    } catch (Exception e) {
      log.warn(
          "Inviting Matrix admin {} into {} failed: {}",
          redactor.pseudonym(adminMatrixId),
          roomId,
          redactor.scrub(e.getMessage()));
    }
    return joinRoom(roomId, adminToken);
  }

  /**
   * Reads who created a media room and who sent its call binding, with a joined member's authority.
   * Both senders come from the full state events and cannot be edited by room members.
   */
  public java.util.Optional<CallRoomOrigin> getCallRoomOrigin(
      String roomId, String memberMatrixUserId) {
    var state = readCallRoomState(roomId, memberMatrixUserId, "call origin lookup unavailable");
    if (state.isEmpty()) return java.util.Optional.empty();
    String creator = null;
    String bindingSender = null;
    int creates = 0;
    int bindings = 0;
    for (var event : state.get()) {
      String type = String.valueOf(event.get("type"));
      if ("m.room.create".equals(type) && "".equals(event.get("state_key"))) {
        creates++;
        creator = event.get("sender") instanceof String s ? s : null;
      } else if ("org.oriso.call.binding".equals(type) && "".equals(event.get("state_key"))) {
        bindings++;
        bindingSender = event.get("sender") instanceof String s ? s : null;
      }
    }
    if (creates != 1 || bindings != 1 || creator == null || bindingSender == null) {
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(new CallRoomOrigin(creator, bindingSender));
  }

  /**
   * The full current state of a media room, read with a joined member's authority (#1628). State
   * events are not end-to-end encrypted, so this includes the MatrixRTC call memberships of an
   * encrypted call. Empty when the member is not joined or the room denies the read.
   *
   * @throws CallLookupUnavailableException when Matrix cannot answer right now
   */
  public java.util.Optional<java.util.List<java.util.Map<String, Object>>> getCallRoomState(
      String roomId, String memberMatrixUserId) {
    return readCallRoomState(roomId, memberMatrixUserId, "call room state unavailable");
  }

  private java.util.Optional<java.util.List<java.util.Map<String, Object>>> readCallRoomState(
      String roomId, String memberMatrixUserId, String unavailableMessage) {
    if (roomId == null
        || roomId.isBlank()
        || memberMatrixUserId == null
        || !getCallRoomMembers(roomId)
            .map(members -> members.contains(memberMatrixUserId))
            .orElse(false)) {
      return java.util.Optional.empty();
    }
    String token = loginAsUserAccessTokenForCall(memberMatrixUserId);
    if (token == null) return java.util.Optional.empty();
    try {
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig,
              "/_matrix/client/v3/rooms/{roomId}/state",
              java.util.Map.of("roomId", roomId));
      return java.util.Optional.ofNullable(
          restTemplate
              .exchange(
                  url,
                  org.springframework.http.HttpMethod.GET,
                  new HttpEntity<>(getClientHttpHeaders(token)),
                  new org.springframework.core.ParameterizedTypeReference<
                      java.util.List<java.util.Map<String, Object>>>() {})
              .getBody());
    } catch (HttpStatusCodeException response) {
      if (isDefinitiveMemberDenial(response)) {
        return java.util.Optional.empty();
      }
      if (response.getStatusCode().value() == 401 || isRetryableCallLookupStatus(response)) {
        throw new CallLookupUnavailableException(unavailableMessage, response);
      }
      return java.util.Optional.empty();
    } catch (org.springframework.web.client.RestClientException unavailable) {
      throw new CallLookupUnavailableException(unavailableMessage, unavailable);
    }
  }

  public record CallRoomOrigin(String creatorMatrixId, String bindingSenderMatrixId) {}

  /** Reads the call binding with a currently joined caller's authority, without joining admin. */
  public java.util.Optional<java.util.Map<String, Object>> getCallRoomBinding(
      String roomId, String memberMatrixUserId) {
    if (roomId == null
        || roomId.isBlank()
        || memberMatrixUserId == null
        || !getCallRoomMembers(roomId)
            .map(members -> members.contains(memberMatrixUserId))
            .orElse(false)) {
      return java.util.Optional.empty();
    }
    String token = loginAsUserAccessTokenForCall(memberMatrixUserId);
    if (token == null) return java.util.Optional.empty();
    try {
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig,
              "/_matrix/client/v3/rooms/{roomId}/state/org.oriso.call.binding",
              java.util.Map.of("roomId", roomId));
      var response =
          restTemplate.exchange(
              url,
              org.springframework.http.HttpMethod.GET,
              new HttpEntity<>(getClientHttpHeaders(token)),
              new org.springframework.core.ParameterizedTypeReference<
                  java.util.Map<String, Object>>() {});
      return java.util.Optional.ofNullable(response.getBody());
    } catch (HttpStatusCodeException response) {
      if (isDefinitiveMemberDenial(response)) {
        return java.util.Optional.empty();
      }
      if (response.getStatusCode().value() == 401 || isRetryableCallLookupStatus(response)) {
        throw new CallLookupUnavailableException("call binding lookup unavailable", response);
      }
      // A successful membership check followed by 403/404 (or another permanent 4xx) is a
      // definitive denial/absence, not a reason to poison the listener cursor forever.
      return java.util.Optional.empty();
    } catch (org.springframework.web.client.RestClientException unavailable) {
      throw new CallLookupUnavailableException("call binding lookup unavailable", unavailable);
    }
  }

  /**
   * Joins a local user into a room as the technical Matrix admin, without any room member's or the
   * user's own token ({@code POST /_synapse/admin/v1/join/{roomId}}).
   *
   * <p>Synapse needs the admin to be a room member with permission to invite. Session rooms get the
   * admin as a member when they are provisioned, but not every older room did, so when the first
   * attempt is refused this gets the admin into the room via {@link #ensureAdminInRoom} and tries
   * once more.
   *
   * @param roomId the Matrix room ID
   * @param userId full Matrix ID of the local user to join
   * @param fallbackMembers full Matrix IDs of current room members (never {@code userId}) that may
   *     be used, in order, to invite the admin when it is not in the room yet; may be empty
   * @return true when the user has been joined, false otherwise
   */
  public boolean forceJoinUserToRoom(
      String roomId, String userId, java.util.List<String> fallbackMembers) {
    if (roomId == null || roomId.isBlank() || userId == null || userId.isBlank()) {
      return false;
    }
    String adminToken = getAdminToken();
    if (adminToken == null) {
      return false;
    }
    if (matrixRoomClient.forceJoinUser(roomId, userId, adminToken)) {
      return true;
    }
    // Without any member the admin can only get in if it was already invited or the room is open.
    java.util.List<String> candidates =
        fallbackMembers == null || fallbackMembers.isEmpty()
            ? java.util.Collections.singletonList(null)
            : fallbackMembers;
    for (String member : candidates) {
      if (ensureAdminInRoom(roomId, member)) {
        return matrixRoomClient.forceJoinUser(roomId, userId, adminToken);
      }
    }
    log.warn("Matrix admin is not a member of room {} and could not join it", roomId);
    return false;
  }

  /**
   * Gives a user the highest power level a local member of the room holds, as the technical Matrix
   * admin and without the previous room owner ({@code POST
   * /_synapse/admin/v1/rooms/{roomId}/make_room_admin}).
   *
   * <p>Nothing is handed out in a room closed for deletion: the room is checked before the grant
   * and again after it, and a level granted while a deletion closed the room is taken back.
   *
   * @param roomId the Matrix room ID
   * @param userId full Matrix ID of the user to raise
   * @return true when Synapse accepted the request and the room is not closed for deletion, false
   *     otherwise
   */
  public boolean makeRoomAdmin(String roomId, String userId) {
    if (roomId == null || roomId.isBlank() || userId == null || userId.isBlank()) {
      return false;
    }
    String adminToken = getAdminToken();
    if (adminToken == null) {
      return false;
    }
    // The admin keeps the owner level in a deleted chat's room; this would hand it on.
    var state = readRoomState(roomId);
    if (state.isEmpty()) {
      // Unknown is not open: a failed read must not let power into a room closed for deletion.
      log.warn("No room power is handed out while the room state cannot be read");
      return false;
    }
    var closure = writeClosure();
    if (closure.isClosure(state.get())) {
      log.info("No room power is handed out in a room closed for deletion");
      return false;
    }
    boolean raised = matrixRoomClient.makeRoomAdmin(roomId, userId, adminToken);
    // A deletion that holds none of the caller's locks can close the room between the check above
    // and the grant. The closure sets its marker before it lowers anybody, so a grant it did not
    // see finds the marker here; one made before the marker fails the closure's own final check.
    var after = readRoomState(roomId);
    if (after.isPresent() && !closure.isClosure(after.get())) {
      return raised;
    }
    // Unknown is not open here either: the level goes back to what it was before the grant.
    log.info("Room power handed out while the room was closed for deletion is withdrawn");
    closure.withdrawGrant(roomId, userId, state.get());
    return false;
  }

  /**
   * The user's power level in the room, read as the technical admin and therefore also for somebody
   * who is not a member. Empty when it cannot be read. Never throws.
   */
  public java.util.Optional<Integer> memberPowerLevel(String roomId, String userId) {
    if (roomId == null || roomId.isBlank() || userId == null || userId.isBlank()) {
      return java.util.Optional.empty();
    }
    try {
      return readRoomState(roomId)
          .map(MatrixSynapseService::powerLevelsOf)
          .filter(power -> !power.isEmpty())
          .map(
              power -> {
                var levels =
                    power.get("users") instanceof java.util.Map<?, ?> users
                        ? users
                        : java.util.Map.of();
                return Math.toIntExact(
                    MatrixRoomClient.powerLevel(
                        levels.get(userId),
                        MatrixRoomClient.powerLevel(power.get("users_default"), 0)));
              });
    } catch (RuntimeException unreadable) {
      log.warn("Could not read a power level ({})", unreadable.getClass().getSimpleName());
      return java.util.Optional.empty();
    }
  }

  /**
   * Lowers a joined member to {@code level}, with their own token: Matrix lets nobody else lower a
   * member who holds as much as the room's owner. Idempotent, and never raises anybody. Never
   * throws.
   *
   * @return true when the member holds at most {@code level} or the room is gone
   */
  public boolean lowerOwnPowerLevel(String roomId, String userId, int level) {
    var current = memberPowerLevel(roomId, userId);
    if (current.isEmpty()) {
      return isRoomConfirmedGone(roomId);
    }
    if (current.get() <= level) {
      return true;
    }
    var token = loginAsUserAccessToken(userId);
    return token != null && matrixRoomClient.setUserPowerLevelQuietly(roomId, userId, level, token);
  }

  /**
   * Leaves a Matrix room with the given user's own access token.
   *
   * @param roomId the room ID
   * @param accessToken the access token of the leaving user
   * @return true when the user is not in the room afterwards, false when the leave failed
   */
  public boolean leaveRoom(String roomId, String accessToken) {
    return matrixRoomClient.leaveRoom(roomId, accessToken);
  }

  public MatrixRoomClient.LeaveResponse requestRoomDeparture(String roomId, String accessToken) {
    return matrixRoomClient.requestRoomDeparture(roomId, accessToken);
  }

  /**
   * Makes sure the technical Matrix admin is a member of the room and holds the owner power level
   * there, acting with the token of a member who still holds that level. Called before the room
   * owner leaves for good (a counsellor who moved to another Träger, #1421): afterwards nobody else
   * holds power, so neither a colleague who takes the case over nor {@code make_room_admin} could
   * raise anybody any more.
   *
   * <p>Idempotent and retryable. An admin who is not in the room is invited by the member and
   * joins; an admin who already holds the level is not written again. A member who holds less than
   * the owner level has nothing to hand over (the room has its owner), which counts as done.
   *
   * <p>Never throws and logs no Matrix user ID (KDG).
   *
   * @param roomId the Matrix room ID
   * @param memberMatrixUserId full Matrix ID of the member whose token is passed
   * @param memberToken access token of that member
   * @return true when nothing is left to hand over, false when the room could not be prepared and
   *     the caller must not let the member leave yet
   */
  public boolean ensureAdminHoldsRoomPower(
      String roomId, String memberMatrixUserId, String memberToken) {
    if (roomId == null
        || roomId.isBlank()
        || memberMatrixUserId == null
        || memberMatrixUserId.isBlank()
        || memberToken == null
        || memberToken.isBlank()) {
      return false;
    }
    var memberPower = matrixRoomClient.findUserPowerLevel(roomId, memberMatrixUserId, memberToken);
    if (memberPower.isEmpty()) {
      return false;
    }
    if (memberPower.get() < ROOM_OWNER_POWER_LEVEL) {
      // Checked first, so the admin is never pulled into a room this member does not own (a
      // supervision side room, say) and a refused invite cannot keep them in it.
      return true;
    }
    var adminMatrixId = joinAdmin(roomId, memberToken);
    if (adminMatrixId == null) {
      return false;
    }
    return matrixRoomClient.raiseUserPowerLevel(
            roomId, adminMatrixId, memberMatrixUserId, ROOM_OWNER_POWER_LEVEL, memberToken)
        != MatrixRoomClient.PowerRaise.FAILED;
  }

  /**
   * For a room that stays when an account is deactivated: when that account is the only joined
   * member at the owner's level, the technical admin gets the level first. Who owns the chat in the
   * database does not matter here: after a transfer of primary ownership the room creator still
   * holds 100 and the owner only the moderator level.
   *
   * @return true when the account can go: somebody else holds the level, the account holds nothing
   *     others would lose, or Synapse confirms the room is gone
   */
  public boolean keepRoomOwnedWithout(String roomId, String leavingMatrixUserId) {
    var state = readRoomState(roomId);
    if (state.isEmpty()) {
      return isRoomConfirmedGone(roomId);
    }
    java.util.Set<String> creators;
    java.util.List<String> owners;
    try {
      creators = MatrixRoomClient.unlimitedCreators(state.get());
      owners = joinedRoomOwners(state.get(), powerLevelsOf(state.get()), creators);
    } catch (RuntimeException unreadableState) {
      log.warn(
          "The power levels of room {} could not be read ({})",
          redactor.roomPseudonym(roomId),
          unreadableState.getClass().getSimpleName());
      return false;
    }
    if (!owners.contains(leavingMatrixUserId) || owners.size() > 1) {
      return true;
    }
    var token = loginAsUserAccessToken(leavingMatrixUserId);
    if (token == null) {
      return false;
    }
    if (!creators.contains(leavingMatrixUserId)) {
      return ensureAdminHoldsRoomPower(roomId, leavingMatrixUserId, token);
    }
    // A room version 12 creator is not listed in the power levels and writes them as they are.
    var adminMatrixId = joinAdmin(roomId, token);
    return adminMatrixId != null
        && matrixRoomClient.raiseUserPowerLevelAsCreator(
                roomId, adminMatrixId, ROOM_OWNER_POWER_LEVEL, token)
            != MatrixRoomClient.PowerRaise.FAILED;
  }

  /** The technical admin, joined to the room, or null when they could not be brought in. */
  private String joinAdmin(String roomId, String memberToken) {
    String adminToken = getAdminToken();
    if (adminToken == null) {
      log.warn("Could not get the Matrix admin token to hand room power to the technical admin");
      return null;
    }
    String adminMatrixId =
        "@" + matrixConfig.getAdminUsername() + ":" + matrixConfig.getServerName();
    var members = getRoomMembers(roomId);
    if (members.isEmpty()) {
      return null;
    }
    if (!members.get().contains(adminMatrixId)) {
      // The invite may fail because the admin is invited already; the join decides.
      matrixRoomClient.inviteUserQuietly(roomId, adminMatrixId, memberToken);
      if (!matrixRoomClient.joinRoom(roomId, adminToken)) {
        return null;
      }
    }
    return adminMatrixId;
  }

  /**
   * Gives the room's named moderators the Matrix moderator level and takes it back from former
   * ones, as {@link MatrixRoomClient#syncModeratorPower} describes (ORISO-Frontend#2229).
   *
   * <p>Only a joined member above the moderator level may write it. {@code preferredHolderId} (the
   * group's current owner) is tried first; when they may not, every joined member who holds the
   * owner level (100) is tried: the room creator after a transfer of primary ownership, or the
   * technical admin after the creator left (#1421). The room state is read as the technical admin
   * first, so a room that is already right is not written and nobody is impersonated for it.
   *
   * <p>Never throws and logs no Matrix user ID.
   *
   * @param moderators Matrix user ID to whether the user is a moderator of the room
   * @return true when the room holds the levels afterwards (or nothing was to be done)
   */
  public boolean syncModeratorPower(
      String roomId, java.util.Map<String, Boolean> moderators, String preferredHolderId) {
    if (moderators == null || moderators.isEmpty()) {
      return true;
    }
    if (roomId == null || roomId.isBlank()) {
      return false;
    }
    var holders = new java.util.LinkedHashSet<String>();
    if (preferredHolderId != null && !preferredHolderId.isBlank()) {
      holders.add(preferredHolderId);
    }
    var state = readRoomState(roomId);
    java.util.Set<String> creators = java.util.Set.of();
    if (state.isPresent()) {
      try {
        creators = MatrixRoomClient.unlimitedCreators(state.get());
        var power = powerLevelsOf(state.get());
        if (MatrixRoomClient.moderatorPowerChanges(power, moderators, creators).isEmpty()) {
          return true;
        }
        holders.addAll(joinedRoomOwners(state.get(), power, creators));
      } catch (RuntimeException unreadableState) {
        // Power levels Synapse would not accept: the room cannot be judged, so report failure.
        log.warn(
            "The power levels of room {} could not be read ({})",
            redactor.roomPseudonym(roomId),
            unreadableState.getClass().getSimpleName());
        return false;
      }
    }
    for (var holder : holders) {
      var token = loginAsUserAccessToken(holder);
      if (token == null) {
        continue;
      }
      var result = matrixRoomClient.syncModeratorPower(roomId, moderators, holder, token, creators);
      if (result == MatrixRoomClient.ModeratorPowerSync.UNCHANGED
          || result == MatrixRoomClient.ModeratorPowerSync.WRITTEN) {
        return true;
      }
    }
    log.warn("Nobody could write the Matrix moderator level in room {}", roomId);
    return false;
  }

  /**
   * Closes a deleted chat's room for writing: no person can send or change anything any more,
   * owners and former owners included; reading stays. See {@link MatrixRoomWriteClosure}. Never
   * throws and logs no Matrix user ID.
   *
   * @return true when the room state confirms the closure
   */
  public boolean closeRoomForDeletion(String roomId) {
    return roomId != null && !roomId.isBlank() && writeClosure().close(roomId);
  }

  /**
   * Gives a room closed by {@link #closeRoomForDeletion} its previous power levels again. Never
   * throws.
   *
   * @return true when nothing is left to restore
   */
  public boolean reopenRoomAfterDeletionUndo(String roomId) {
    return roomId != null && !roomId.isBlank() && writeClosure().reopen(roomId);
  }

  private MatrixRoomWriteClosure writeClosure() {
    return new MatrixRoomWriteClosure(
        this,
        matrixRoomClient,
        "@" + matrixConfig.getAdminUsername() + ":" + matrixConfig.getServerName());
  }

  @SuppressWarnings("unchecked")
  static java.util.Map<String, Object> powerLevelsOf(java.util.List<java.util.Map<?, ?>> state) {
    return state.stream()
        .filter(event -> "m.room.power_levels".equals(event.get("type")))
        // Only the event with the empty state key is the room's power levels; any other is not.
        .filter(event -> "".equals(event.get("state_key")))
        .map(event -> event.get("content"))
        .filter(java.util.Map.class::isInstance)
        .map(content -> new java.util.HashMap<>((java.util.Map<String, Object>) content))
        .reduce((first, second) -> second)
        .orElseGet(java.util.HashMap::new);
  }

  /**
   * Joined members who may stand in as holder: creators with unlimited power (room version 12)
   * first, then members who hold the owner level, highest first.
   */
  private static java.util.List<String> joinedRoomOwners(
      java.util.List<java.util.Map<?, ?>> state,
      java.util.Map<String, Object> power,
      java.util.Set<String> creators) {
    var joined = new java.util.HashMap<String, String>();
    state.stream()
        .filter(event -> "m.room.member".equals(event.get("type")))
        .filter(event -> event.get("state_key") instanceof String)
        .filter(event -> event.get("content") instanceof java.util.Map<?, ?>)
        .forEach(
            event ->
                joined.put(
                    (String) event.get("state_key"),
                    String.valueOf(
                        ((java.util.Map<?, ?>) event.get("content")).get("membership"))));
    var unlimited = creators.stream().filter(id -> "join".equals(joined.get(id))).sorted().toList();
    if (!(power.get("users") instanceof java.util.Map<?, ?> users)) {
      return unlimited;
    }
    var owners = new java.util.HashMap<String, Long>();
    users.forEach(
        (user, raw) -> {
          if (user instanceof String id && "join".equals(joined.get(id))) {
            try {
              long level = MatrixRoomClient.powerLevel(raw, 0);
              if (level >= ROOM_OWNER_POWER_LEVEL) {
                owners.put(id, level);
              }
            } catch (RuntimeException unreadableLevel) {
              // Not a level Matrix would accept either: this member cannot stand in.
            }
          }
        });
    var holders = new java.util.ArrayList<>(unlimited);
    owners.entrySet().stream()
        .sorted(java.util.Map.Entry.<String, Long>comparingByValue().reversed())
        .map(java.util.Map.Entry::getKey)
        .forEach(holders::add);
    return holders;
  }

  /**
   * Who holds exactly the Matrix moderator level (50) in the room, read as the technical admin: the
   * entries a full reconciliation of a group's moderators checks against its roles.
   *
   * @return the holders, an empty set when nobody holds the level; {@link
   *     java.util.Optional#empty()} when the room state cannot be read, so a caller can tell
   *     "unknown" from "nobody"
   */
  public java.util.Optional<java.util.Set<String>> moderatorLevelHolders(String roomId) {
    if (roomId == null || roomId.isBlank()) {
      return java.util.Optional.empty();
    }
    try {
      var state = readRoomState(roomId);
      if (state.isEmpty()) {
        return java.util.Optional.empty();
      }
      var holders = new java.util.HashSet<String>();
      if (powerLevelsOf(state.get()).get("users") instanceof java.util.Map<?, ?> users) {
        users.forEach(
            (user, raw) -> {
              if (user instanceof String id
                  && MatrixRoomClient.powerLevel(raw, 0)
                      == MatrixRoomClient.MODERATOR_POWER_LEVEL) {
                holders.add(id);
              }
            });
      }
      return java.util.Optional.of(java.util.Set.copyOf(holders));
    } catch (RuntimeException unreadableState) {
      log.warn(
          "The moderators of room {} could not be read ({})",
          roomId,
          unreadableState.getClass().getSimpleName());
      return java.util.Optional.empty();
    }
  }

  /**
   * Reads the current members of a Matrix room via the Synapse admin API ({@code GET
   * /_synapse/admin/v1/rooms/{roomId}/members}).
   *
   * <p>Uses the admin token, so it works regardless of whether the admin user is a member of the
   * room. Never throws.
   *
   * @param matrixRoomId the Matrix room ID
   * @return the list of full Matrix user IDs currently joined to the room, or {@link
   *     java.util.Optional#empty()} when the room state could not be determined (no admin token,
   *     request failed, unexpected response shape). Callers must treat empty as "unknown", not as
   *     "no members".
   */
  public java.util.Optional<java.util.List<String>> getRoomMembers(String matrixRoomId) {
    return getRoomMembers(matrixRoomId, false);
  }

  /**
   * Call ingestion variant: retries transport/auth availability without retrying definitive 4xx.
   */
  public java.util.Optional<java.util.List<String>> getCallRoomMembers(String matrixRoomId) {
    return getRoomMembers(matrixRoomId, true);
  }

  private java.util.Optional<java.util.List<String>> getRoomMembers(
      String matrixRoomId, boolean retryTransientFailure) {
    String adminToken = getAdminAccessToken();
    if (adminToken == null) {
      log.warn("Could not get admin token for reading members of Matrix room {}", matrixRoomId);
      if (retryTransientFailure) {
        throw new CallLookupUnavailableException("call membership lookup unavailable");
      }
      return java.util.Optional.empty();
    }

    try {
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_ROOM_MEMBERS, java.util.Map.of("roomId", matrixRoomId));

      var headers = getClientHttpHeaders(adminToken);
      var request = new HttpEntity<>(headers);

      ResponseEntity<java.util.Map> response =
          restTemplate.exchange(
              url, org.springframework.http.HttpMethod.GET, request, java.util.Map.class);

      var body = response.getBody();
      if (body == null || !(body.get("members") instanceof java.util.List<?> members)) {
        log.warn("Unexpected response reading members of Matrix room {}", matrixRoomId);
        if (retryTransientFailure) {
          throw new CallLookupUnavailableException("call membership lookup unavailable");
        }
        return java.util.Optional.empty();
      }
      if (retryTransientFailure
          && members.stream().anyMatch(member -> !(member instanceof String id) || id.isBlank())) {
        throw new CallLookupUnavailableException("call membership lookup unavailable");
      }

      return java.util.Optional.of(members.stream().map(String::valueOf).toList());
    } catch (HttpStatusCodeException ex) {
      log.warn(
          "Matrix Error: Could not read members of room {}: {}",
          matrixRoomId,
          redactor.scrub(ex.getMessage()));
      if (retryTransientFailure
          && (ex.getStatusCode().value() == 401 || isRetryableCallLookupStatus(ex))) {
        if (ex.getStatusCode().value() == 401) {
          invalidateAdminAccessToken();
        }
        throw new CallLookupUnavailableException("call membership lookup unavailable", ex);
      }
      return java.util.Optional.empty();
    } catch (CallLookupUnavailableException ex) {
      throw ex;
    } catch (Exception ex) {
      log.warn(
          "Matrix Error: Could not read members of room {}: {}",
          matrixRoomId,
          redactor.scrub(ex.getMessage()));
      if (retryTransientFailure
          && ex instanceof org.springframework.web.client.RestClientException) {
        throw new CallLookupUnavailableException("call membership lookup unavailable", ex);
      }
      return java.util.Optional.empty();
    }
  }

  /**
   * The room's {@code m.room.history_visibility} ("joined", "invited", "shared", "world_readable"),
   * read from the room state via the Synapse admin API. A room without the event uses the Matrix
   * default "shared". Empty when the state cannot be read; callers must treat that as "unknown",
   * never as a policy.
   */
  public java.util.Optional<String> getRoomHistoryVisibility(String matrixRoomId) {
    return readRoomState(matrixRoomId)
        .map(
            events ->
                events.stream()
                    .filter(event -> "m.room.history_visibility".equals(event.get("type")))
                    .map(event -> event.get("content"))
                    .filter(java.util.Map.class::isInstance)
                    .map(content -> ((java.util.Map<?, ?>) content).get("history_visibility"))
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .reduce((first, second) -> second)
                    .orElse("shared"));
  }

  /**
   * Whether the room encrypts its messages with Megolm, read from the room state via the Synapse
   * admin API (ORISO-Frontend#2252). Empty when the state cannot be read; callers must treat that
   * as "unknown".
   */
  public java.util.Optional<Boolean> isRoomEncrypted(String matrixRoomId) {
    return readRoomState(matrixRoomId)
        .map(
            events ->
                events.stream()
                    .filter(event -> "m.room.encryption".equals(event.get("type")))
                    // The room's encryption lives under the empty state key only.
                    .filter(event -> "".equals(event.get("state_key")))
                    .map(event -> event.get("content"))
                    .filter(java.util.Map.class::isInstance)
                    .map(content -> ((java.util.Map<?, ?>) content).get("algorithm"))
                    .anyMatch("m.megolm.v1.aes-sha2"::equals));
  }

  /**
   * Whether a user is out of a room by its state (ORISO-Frontend#2252): the homeserver confirms the
   * room is gone, the user has no membership event, or their latest event says "leave" or "ban".
   * Empty indicates that absence could not be established.
   */
  public java.util.Optional<Boolean> isOutOfRoom(String matrixRoomId, String matrixUserId) {
    return readRoomState(matrixRoomId, true)
        .flatMap(
            events -> {
              var memberEvent =
                  events.stream()
                      .filter(event -> "m.room.member".equals(event.get("type")))
                      .filter(event -> matrixUserId.equals(event.get("state_key")))
                      .reduce((first, second) -> second);
              if (memberEvent.isEmpty()) {
                return java.util.Optional.of(true);
              }
              if (!(memberEvent.get().get("content") instanceof java.util.Map<?, ?> content)
                  || !(content.get("membership") instanceof String membership)) {
                return java.util.Optional.empty();
              }
              return java.util.Optional.of("leave".equals(membership) || "ban".equals(membership));
            });
  }

  java.util.Optional<java.util.List<java.util.Map<?, ?>>> readRoomState(String matrixRoomId) {
    return readRoomState(matrixRoomId, false);
  }

  private java.util.Optional<java.util.List<java.util.Map<?, ?>>> readRoomState(
      String matrixRoomId, boolean confirmedMissingIsEmptyRoom) {
    String adminToken = getAdminAccessToken();
    if (adminToken == null) {
      return java.util.Optional.empty();
    }
    try {
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_ROOM_STATE, java.util.Map.of("roomId", matrixRoomId));
      ResponseEntity<java.util.Map> response =
          restTemplate.exchange(
              url,
              org.springframework.http.HttpMethod.GET,
              new HttpEntity<>(getClientHttpHeaders(adminToken)),
              java.util.Map.class);
      var body = response.getBody();
      if (body == null
          || !(body.get("state") instanceof java.util.List<?> events)
          || events.stream().anyMatch(event -> !(event instanceof java.util.Map<?, ?>))) {
        return java.util.Optional.empty();
      }
      return java.util.Optional.of(
          events.stream().<java.util.Map<?, ?>>map(java.util.Map.class::cast).toList());
    } catch (Exception ex) {
      if (confirmedMissingIsEmptyRoom
          && ex instanceof HttpClientErrorException.NotFound notFound
          && isMatrixRoomNotFound(notFound)) {
        return java.util.Optional.of(java.util.List.of());
      }
      if (ex instanceof HttpStatusCodeException status && status.getStatusCode().value() == 401) {
        // The cached admin token is no longer accepted: log in again on the next call.
        invalidateAdminAccessToken();
      }
      log.warn(
          "Matrix Error: Could not read state of room {}: {}",
          matrixRoomId,
          redactor.scrub(ex.getMessage()));
      return java.util.Optional.empty();
    }
  }

  private boolean isMatrixRoomNotFound(HttpClientErrorException.NotFound failure) {
    try {
      return "M_NOT_FOUND"
          .equals(
              MATRIX_LOGIN_ERROR_READER
                  .readTree(failure.getResponseBodyAsString())
                  .path("errcode")
                  .asText());
    } catch (JsonProcessingException malformed) {
      return false;
    }
  }

  /**
   * Whether a moderator banned the user from the room, read from the room state via the Synapse
   * admin API. Empty when the state cannot be read; callers must treat that as "unknown".
   */
  public java.util.Optional<Boolean> isBannedFromRoom(String matrixRoomId, String matrixUserId) {
    String adminToken = getAdminAccessToken();
    if (adminToken == null) {
      return java.util.Optional.empty();
    }
    try {
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig, ENDPOINT_ROOM_STATE, java.util.Map.of("roomId", matrixRoomId));
      ResponseEntity<java.util.Map> response =
          restTemplate.exchange(
              url,
              org.springframework.http.HttpMethod.GET,
              new HttpEntity<>(getClientHttpHeaders(adminToken)),
              java.util.Map.class);
      var body = response.getBody();
      if (body == null || !(body.get("state") instanceof java.util.List<?> events)) {
        return java.util.Optional.empty();
      }
      return java.util.Optional.of(
          events.stream()
              .filter(java.util.Map.class::isInstance)
              .map(java.util.Map.class::cast)
              .filter(event -> "m.room.member".equals(event.get("type")))
              .filter(event -> matrixUserId.equals(event.get("state_key")))
              .map(event -> event.get("content"))
              .filter(java.util.Map.class::isInstance)
              .map(java.util.Map.class::cast)
              .anyMatch(content -> "ban".equals(content.get("membership"))));
    } catch (Exception ex) {
      log.warn(
          "Matrix Error: Could not read state of room {}: {}",
          matrixRoomId,
          redactor.scrub(ex.getMessage()));
      return java.util.Optional.empty();
    }
  }

  /**
   * A 401 on a request made with the member's own token for a locked or deactivated account is a
   * definitive denial, not an outage to retry.
   */
  private static boolean isDefinitiveMemberDenial(HttpStatusCodeException response) {
    if (response.getStatusCode().value() != 401) return false;
    String code = errcodeOf(response);
    return "M_USER_LOCKED".equals(code) || "M_USER_DEACTIVATED".equals(code);
  }

  private static boolean isRetryableCallLookupStatus(HttpStatusCodeException response) {
    int status = response.getStatusCode().value();
    return response.getStatusCode().is5xxServerError() || status == 408 || status == 429;
  }

  /** Signals that a call lookup may succeed on replay; the listener must not advance its cursor. */
  public static final class CallLookupUnavailableException extends RuntimeException {
    public CallLookupUnavailableException(String message) {
      super(message);
    }

    public CallLookupUnavailableException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * Sends a message to a Matrix room.
   *
   * @param roomId the room ID
   * @param message the message text
   * @param accessToken the access token
   * @return the send response with event_id
   */
  /**
   * Sends a content-free Matrix to-device message to every device of one user, as the technical
   * admin identity.
   *
   * <p>To-device is deliberate: it needs no shared room, writes nothing to any room timeline, and
   * reaches every logged-in device of the recipient. Nothing is persisted in Matrix, so no
   * signalling room has to be provisioned and existing users need no migration.
   *
   * @param eventType the custom event type, e.g. {@code org.oriso.feed.updated}
   * @param matrixUserId the fully qualified recipient, e.g. {@code @alice:matrix.example.com}
   * @param content the event content; pass an empty map for a content-free signal
   * @return {@code true} when Synapse accepted the message; {@code false} on any failure (this
   *     method never throws — callers are best-effort)
   */
  public boolean sendToDeviceMessage(
      String eventType, String matrixUserId, java.util.Map<String, Object> content) {
    if (eventType == null
        || eventType.isBlank()
        || matrixUserId == null
        || matrixUserId.isBlank()) {
      return false;
    }
    try {
      String adminToken = getAdminToken();
      if (adminToken == null) {
        log.debug("No Matrix admin token available; skipping to-device message {}", eventType);
        return false;
      }

      var headers = getClientHttpHeaders(adminToken);
      headers.setContentType(MediaType.APPLICATION_JSON);

      // { "messages": { "@alice:server": { "*": <content> } } } — "*" = all devices.
      var body =
          java.util.Map.<String, Object>of(
              "messages",
              java.util.Map.of(
                  matrixUserId,
                  java.util.Map.of("*", content == null ? java.util.Map.of() : content)));

      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig,
              ENDPOINT_SEND_TO_DEVICE,
              java.util.Map.of(
                  "eventType", eventType, "txnId", java.util.UUID.randomUUID().toString()));

      restTemplate.exchange(
          url,
          org.springframework.http.HttpMethod.PUT,
          new HttpEntity<>(body, headers),
          java.util.Map.class);
      return true;
    } catch (Exception ex) {
      // Best effort by contract: signalling failures must never reach the caller.
      log.warn(
          "Matrix Error: Could not send to-device message {} to {}: {}",
          eventType,
          redactor.pseudonym(matrixUserId),
          redactor.scrub(ex.getMessage()));
      return false;
    }
  }

  public java.util.Map<String, Object> sendMessage(
      String roomId, String message, String accessToken) {
    return sendMessage(roomId, message, accessToken, java.util.UUID.randomUUID().toString());
  }

  /**
   * Stable transport transaction id for durable notices; callers still reconcile ambiguous sends.
   */
  public java.util.Map<String, Object> sendMessage(
      String roomId, String message, String accessToken, String transactionId) {
    try {
      var headers = getClientHttpHeaders(accessToken);
      headers.setContentType(MediaType.APPLICATION_JSON);

      var messageBody = new java.util.HashMap<String, Object>();
      messageBody.put("msgtype", "m.text");
      messageBody.put("body", message);

      HttpEntity<java.util.Map<String, Object>> request = new HttpEntity<>(messageBody, headers);

      String txnId = transactionId;
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig,
              ENDPOINT_SEND_MESSAGE,
              java.util.Map.of("roomId", roomId, "txnId", txnId));

      log.info("Sending message to Matrix room: {}", roomId);

      var response =
          restTemplate.exchange(
              url, org.springframework.http.HttpMethod.PUT, request, java.util.Map.class);

      return response.getBody();
    } catch (Exception ex) {
      log.error(
          "Matrix Error: Could not send message to room ({}). Reason: {}",
          roomId,
          redactor.scrub(ex.getMessage()));
      return java.util.Map.of("error", redactor.scrub(ex.getMessage()));
    }
  }

  /**
   * Reads one raw Matrix event from a room. Encrypted events remain encrypted here; this method is
   * used only to validate event identity and metadata, never to access message plaintext.
   */
  public java.util.Optional<java.util.Map<String, Object>> getRoomEvent(
      String roomId, String eventId, String accessToken) {
    try {
      var headers = getClientHttpHeaders(accessToken);
      HttpEntity<Void> request = new HttpEntity<>(headers);
      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig,
              ENDPOINT_ROOM_EVENT,
              java.util.Map.of("roomId", roomId, "eventId", eventId));
      var response =
          restTemplate.exchange(
              url, org.springframework.http.HttpMethod.GET, request, java.util.Map.class);
      if (response.getBody() == null) {
        return java.util.Optional.empty();
      }
      return java.util.Optional.of(response.getBody());
    } catch (Exception ex) {
      log.warn(
          "Matrix Error: Could not read event {} from room {}: {}",
          eventId,
          roomId,
          redactor.scrub(ex.getMessage()));
      return java.util.Optional.empty();
    }
  }

  /**
   * Like {@link #getRoomEvent} but keeps the outcome: empty only when Synapse answers 404 (the
   * event does not exist); every other failure throws so the caller can retry.
   */
  public java.util.Optional<java.util.Map<String, Object>> findRoomEvent(
      String roomId, String eventId, String accessToken) {
    var url =
        MatrixUrlBuilder.buildUrl(
            matrixConfig,
            ENDPOINT_ROOM_EVENT,
            java.util.Map.of("roomId", roomId, "eventId", eventId));
    try {
      var response =
          restTemplate.exchange(
              url,
              org.springframework.http.HttpMethod.GET,
              new HttpEntity<Void>(getClientHttpHeaders(accessToken)),
              java.util.Map.class);
      if (response.getBody() == null) throw new RoomEventUnavailableException(null);
      @SuppressWarnings("unchecked")
      java.util.Map<String, Object> body = response.getBody();
      return java.util.Optional.of(body);
    } catch (HttpStatusCodeException response) {
      if (response.getStatusCode().value() == 404) return java.util.Optional.empty();
      throw new RoomEventUnavailableException(response);
    } catch (org.springframework.web.client.RestClientException unavailable) {
      throw new RoomEventUnavailableException(unavailable);
    }
  }

  /** Transient event read failure; the provider body is kept out of the message. */
  public static final class RoomEventUnavailableException extends RuntimeException {
    public RoomEventUnavailableException(Throwable cause) {
      super("room event lookup unavailable", cause);
    }
  }

  public java.util.List<java.util.Map<String, Object>> getRoomMessages(
      String roomId, String accessToken) {
    try {
      var headers = getClientHttpHeaders(accessToken);

      HttpEntity<Void> request = new HttpEntity<>(headers);

      var url =
          MatrixUrlBuilder.buildUrl(
              matrixConfig,
              ENDPOINT_ROOM_MESSAGES,
              java.util.Map.of("roomId", roomId),
              java.util.Map.of("dir", "b", "limit", 100));

      log.info("Getting messages from Matrix room: {}", roomId);

      var response =
          matrixLongPollRestTemplate.exchange(
              url, org.springframework.http.HttpMethod.GET, request, java.util.Map.class);

      if (response.getBody() != null && response.getBody().containsKey("chunk")) {
        @SuppressWarnings("unchecked")
        java.util.List<java.util.Map<String, Object>> chunk =
            (java.util.List<java.util.Map<String, Object>>) response.getBody().get("chunk");

        // Return ALL message types (text, image, file, video, audio)
        return chunk.stream()
            .filter(event -> "m.room.message".equals(event.get("type")))
            .collect(java.util.stream.Collectors.toList());
      }

      return new java.util.ArrayList<>();
    } catch (Exception ex) {
      log.error(
          "Matrix Error: Could not get messages from room ({}). Reason: {}",
          roomId,
          redactor.scrub(ex.getMessage()));
      return new java.util.ArrayList<>();
    }
  }

  /**
   * Performs a sync with Matrix to get new messages for a specific room.
   *
   * @param roomId the room ID to filter for
   * @param accessToken the access token
   * @param username the username (for caching sync token)
   * @param timeout timeout in milliseconds for long-polling (0 for immediate return)
   * @return map containing messages and next_batch token
   */
  public java.util.Map<String, Object> syncRoom(
      String roomId, String accessToken, String username, int timeout) {
    try {
      var headers = getClientHttpHeaders(accessToken);

      HttpEntity<Void> request = new HttpEntity<>(headers);

      // Get the last sync token if available
      String since = syncTokenCache.getOrDefault(username, "");

      String filter = "{\"room\":{\"timeline\":{\"limit\":50},\"rooms\":[\"" + roomId + "\"]}}";
      var queryParams = new java.util.LinkedHashMap<String, Object>();
      queryParams.put("timeout", timeout);
      if (!since.isEmpty()) {
        queryParams.put("since", since);
      }
      queryParams.put("filter", filter);

      var url =
          MatrixUrlBuilder.buildUrl(matrixConfig, ENDPOINT_SYNC, java.util.Map.of(), queryParams);

      log.info(
          "Syncing Matrix room: {} for user: {} (timeout: {}ms)",
          roomId,
          redactor.pseudonym(username),
          timeout);

      var response =
          matrixLongPollRestTemplate.exchange(
              url, org.springframework.http.HttpMethod.GET, request, java.util.Map.class);

      if (response.getBody() != null) {
        // Extract next_batch token for future syncs
        String nextBatch = (String) response.getBody().get("next_batch");
        if (nextBatch != null) {
          syncTokenCache.put(username, nextBatch);
        }

        // Extract messages from the room
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> rooms =
            (java.util.Map<String, Object>) response.getBody().get("rooms");

        if (rooms != null) {
          @SuppressWarnings("unchecked")
          java.util.Map<String, Object> join = (java.util.Map<String, Object>) rooms.get("join");

          if (join != null && join.containsKey(roomId)) {
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> roomData =
                (java.util.Map<String, Object>) join.get(roomId);

            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> timeline =
                (java.util.Map<String, Object>) roomData.get("timeline");

            if (timeline != null && timeline.containsKey("events")) {
              @SuppressWarnings("unchecked")
              java.util.List<java.util.Map<String, Object>> events =
                  (java.util.List<java.util.Map<String, Object>>) timeline.get("events");

              // Filter for text messages
              java.util.List<java.util.Map<String, Object>> messages =
                  events.stream()
                      .filter(event -> "m.room.message".equals(event.get("type")))
                      .filter(
                          event -> {
                            @SuppressWarnings("unchecked")
                            java.util.Map<String, Object> content =
                                (java.util.Map<String, Object>) event.get("content");
                            return content != null && "m.text".equals(content.get("msgtype"));
                          })
                      .collect(java.util.stream.Collectors.toList());

              return java.util.Map.of(
                  "messages", messages, "next_batch", nextBatch != null ? nextBatch : "");
            }
          }
        }
      }

      return java.util.Map.of("messages", new java.util.ArrayList<>(), "next_batch", "");
    } catch (Exception ex) {
      log.error(
          "Matrix Error: Could not sync room ({}). Reason: {}",
          roomId,
          redactor.scrub(ex.getMessage()));
      return java.util.Map.of("messages", new java.util.ArrayList<>(), "next_batch", "");
    }
  }

  /**
   * Gets HTTP headers for admin API calls.
   *
   * @return the HTTP headers
   */
  private HttpHeaders getAdminHttpHeaders() {
    var headers = new HttpHeaders();
    headers.set("Authorization", "Bearer " + matrixConfig.getRegistrationSharedSecret());
    return headers;
  }

  /**
   * Gets HTTP headers for client API calls.
   *
   * @param accessToken the access token
   * @return the HTTP headers
   */
  private HttpHeaders getClientHttpHeaders(String accessToken) {
    var headers = new HttpHeaders();
    headers.set("Authorization", "Bearer " + accessToken);
    return headers;
  }

  /**
   * Extracts nonce from Matrix response.
   *
   * @param responseBody the response body
   * @return the nonce or null if not found
   */
  private String extractNonceFromResponse(String responseBody) {
    try {
      if (responseBody != null && responseBody.contains("\"nonce\"")) {
        // Simple JSON parsing to extract nonce
        int nonceStart = responseBody.indexOf("\"nonce\":\"") + 9;
        int nonceEnd = responseBody.indexOf("\"", nonceStart);
        if (nonceStart > 8 && nonceEnd > nonceStart) {
          return responseBody.substring(nonceStart, nonceEnd);
        }
      }
    } catch (Exception e) {
      log.warn("Failed to extract nonce from response: {}", redactor.scrub(e.getMessage()));
    }
    return null;
  }

  /**
   * Generates HMAC-SHA1 MAC for Matrix user registration.
   *
   * @param nonce the nonce from Matrix
   * @param username the username
   * @param password the password
   * @param admin whether the user is an admin
   * @return the generated MAC
   * @throws MatrixCreateUserException if MAC generation fails
   */
  private String generateMac(String nonce, String username, String password, boolean admin)
      throws MatrixCreateUserException {
    try {
      // Construct the message to sign: nonce + "\0" + username + "\0" + password +
      // "\0" + (admin ?
      // "admin" : "notadmin")
      String message =
          nonce + "\0" + username + "\0" + password + "\0" + (admin ? "admin" : "notadmin");

      String sharedSecret = matrixConfig.getRegistrationSharedSecret();

      // Create HMAC-SHA1 instance
      Mac hmacSha1 = Mac.getInstance("HmacSHA1");
      SecretKeySpec secretKey =
          new SecretKeySpec(sharedSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA1");
      hmacSha1.init(secretKey);

      // Calculate MAC
      byte[] macBytes = hmacSha1.doFinal(message.getBytes(StandardCharsets.UTF_8));

      // Convert to hex string
      return Hex.encodeHexString(macBytes);
    } catch (NoSuchAlgorithmException | InvalidKeyException e) {
      log.error("Failed to generate MAC for Matrix user registration", e);
      throw new MatrixCreateUserException(
          "Failed to generate MAC: " + redactor.scrub(e.getMessage()));
    }
  }

  /**
   * Upload a file to Matrix media repository and send as message.
   *
   * @param file the file to upload
   * @param roomId the room to send the message to
   * @param accessToken the Matrix access token
   * @return Map with content_uri and upload success
   */
  public java.util.Map<String, Object> uploadFile(
      org.springframework.web.multipart.MultipartFile file, String roomId, String accessToken) {
    return matrixMediaClient.uploadFile(file, roomId, accessToken);
  }

  /**
   * Download a file from Matrix media repository.
   *
   * @param serverName the Matrix server name
   * @param mediaId the media ID
   * @param accessToken the Matrix access token
   * @return the file bytes
   */
  public byte[] downloadFile(String serverName, String mediaId, String accessToken) {
    return matrixMediaClient.downloadFile(serverName, mediaId, accessToken);
  }

  /**
   * Make a generic Matrix API request. Used by MatrixEventListenerService for /sync calls.
   *
   * @param url the full Matrix API URL
   * @param method the HTTP method (GET, POST, PUT, etc.)
   * @param accessToken the Matrix access token
   * @param body the request body (can be null for GET requests)
   * @return the response body as a Map
   */
  @SuppressWarnings("unchecked")
  public java.util.Map<String, Object> makeMatrixRequest(
      String url, String method, String accessToken, java.util.Map<String, Object> body) {
    try {
      org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
      headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
      headers.setBearerAuth(accessToken);

      HttpEntity<?> request;
      if (body != null) {
        request = new HttpEntity<>(body, headers);
      } else {
        request = new HttpEntity<>(headers);
      }

      org.springframework.http.HttpMethod httpMethod;
      switch (method.toUpperCase()) {
        case "POST":
          httpMethod = org.springframework.http.HttpMethod.POST;
          break;
        case "PUT":
          httpMethod = org.springframework.http.HttpMethod.PUT;
          break;
        case "DELETE":
          httpMethod = org.springframework.http.HttpMethod.DELETE;
          break;
        default:
          httpMethod = org.springframework.http.HttpMethod.GET;
      }

      var response =
          matrixLongPollRestTemplate.exchange(url, httpMethod, request, java.util.Map.class);

      return response.getBody();
    } catch (Exception ex) {
      log.error(
          "Matrix Error: Request to {} failed. Reason: {}",
          sanitizeUrlForLog(url),
          redactor.scrub(ex.getMessage()));
      return null;
    }
  }

  /**
   * Strips the query string and pseudonymises any Matrix user id embedded in the path, so a generic
   * request log cannot reintroduce a name that every explicit call site above takes care to keep
   * out.
   */
  private String sanitizeUrlForLog(String url) {
    if (url == null) {
      return "null";
    }
    int queryStart = url.indexOf('?');
    return redactor.scrub(queryStart >= 0 ? url.substring(0, queryStart) : url);
  }

  /**
   * The Matrix {@code errcode} of a Synapse error body ({@code M_USER_IN_USE}, {@code M_FORBIDDEN},
   * …), or {@code "unknown"}. Only the code, never the body: the body is free text written by the
   * homeserver, and whether it repeats the user id is not ours to decide.
   */
  private static String errcodeOf(HttpStatusCodeException exception) {
    var matcher = MATRIX_ERRCODE.matcher(exception.getResponseBodyAsString());
    return matcher.find() ? matcher.group(1) : "unknown";
  }

  /**
   * Get the Matrix API base URL for constructing endpoints.
   *
   * @return the Matrix API URL
   */
  public String getMatrixApiUrl() {
    return matrixConfig.getApiUrl("");
  }

  /**
   * Get the list of room IDs that a user has joined.
   *
   * @param username the Matrix username (without @)
   * @param password the Matrix password
   * @return list of joined room IDs
   */
  public java.util.List<String> getJoinedRooms(String username, String password) {
    try {
      // Login to get access token
      String accessToken = loginUser(username, password);
      if (accessToken == null) {
        log.warn(
            "Could not login Matrix user {} to get joined rooms", redactor.pseudonym(username));
        return java.util.Collections.emptyList();
      }

      // Call Matrix API to get joined rooms
      var headers = new HttpHeaders();
      headers.set("Authorization", "Bearer " + accessToken);
      headers.setContentType(MediaType.APPLICATION_JSON);

      var url = matrixConfig.getApiUrl(ENDPOINT_JOINED_ROOMS);
      HttpEntity<Void> request = new HttpEntity<>(headers);

      var response =
          restTemplate.exchange(
              URI.create(url),
              org.springframework.http.HttpMethod.GET,
              request,
              java.util.Map.class);

      if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
        @SuppressWarnings("unchecked")
        java.util.List<String> joinedRooms =
            (java.util.List<String>) response.getBody().get("joined_rooms");
        log.info(
            "✅ User {} has {} joined Matrix rooms",
            redactor.pseudonym(username),
            joinedRooms != null ? joinedRooms.size() : 0);
        return joinedRooms != null ? joinedRooms : java.util.Collections.emptyList();
      }

      log.warn(
          "Failed to get joined rooms for user {}: {}",
          redactor.pseudonym(username),
          response.getStatusCode());
      return java.util.Collections.emptyList();

    } catch (Exception e) {
      log.error(
          "Error getting joined rooms for user {}: {}",
          redactor.pseudonym(username),
          redactor.scrub(e.getMessage()));
      return java.util.Collections.emptyList();
    }
  }

  public java.util.List<String> getJoinedRoomsForMatrixUser(String matrixUserId) {
    return findJoinedRoomsForMatrixUser(matrixUserId).orElse(java.util.Collections.emptyList());
  }

  /**
   * Like {@link #getJoinedRoomsForMatrixUser}, but tells "in no room" (an empty list) from "could
   * not ask" (empty result), for callers that must not mistake an outage for an empty membership.
   *
   * @param matrixUserId full local Matrix user ID
   * @return the joined room ids, or empty when the server could not be asked or answered without
   *     the list
   */
  @Override
  public java.util.Optional<java.util.List<String>> findJoinedRoomsForMatrixUser(
      String matrixUserId) {
    String accessToken = loginAsUserAccessToken(matrixUserId);
    if (accessToken == null) {
      log.warn(
          "Could not create Matrix token for {} to get joined rooms",
          redactor.pseudonym(matrixUserId));
      return java.util.Optional.empty();
    }
    return findJoinedRoomsWithToken(accessToken, matrixUserId);
  }

  private java.util.Optional<java.util.List<String>> findJoinedRoomsWithToken(
      String accessToken, String principalForLog) {
    try {
      var headers = new HttpHeaders();
      headers.set("Authorization", "Bearer " + accessToken);
      headers.setContentType(MediaType.APPLICATION_JSON);

      var url = matrixConfig.getApiUrl(ENDPOINT_JOINED_ROOMS);
      HttpEntity<Void> request = new HttpEntity<>(headers);

      var response =
          restTemplate.exchange(
              URI.create(url),
              org.springframework.http.HttpMethod.GET,
              request,
              java.util.Map.class);

      if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
        @SuppressWarnings("unchecked")
        java.util.List<String> joinedRooms =
            (java.util.List<String>) response.getBody().get("joined_rooms");
        if (joinedRooms == null) {
          log.warn(
              "Matrix answered the joined rooms of user {} without a room list",
              redactor.pseudonym(principalForLog));
          return java.util.Optional.empty();
        }
        log.info(
            "✅ User {} has {} joined Matrix rooms",
            redactor.pseudonym(principalForLog),
            joinedRooms.size());
        return java.util.Optional.of(joinedRooms);
      }

      log.warn(
          "Failed to get joined rooms for user {}: {}",
          redactor.pseudonym(principalForLog),
          response.getStatusCode());
      return java.util.Optional.empty();

    } catch (Exception e) {
      log.error(
          "Error getting joined rooms for user {}: {}",
          redactor.pseudonym(principalForLog),
          redactor.scrub(e.getMessage()));
      return java.util.Optional.empty();
    }
  }

  /**
   * Sets the power level (permissions) for a user in a Matrix room. Power level 100 = admin, 50 =
   * moderator, 0 = default user
   *
   * @param roomId The Matrix room ID
   * @param userId The Matrix user ID (e.g., @user:domain.com)
   * @param powerLevel The power level (0-100)
   * @param accessToken Access token of user with permission to set power levels
   * @return true if successful, false otherwise
   */
  public java.util.Optional<Integer> makeUserReadOnly(
      String roomId,
      String userId,
      int readerPower,
      String ownerId,
      String ownerToken,
      String memberToken) {
    return matrixRoomClient.makeUserReadOnly(
        roomId, userId, readerPower, ownerId, ownerToken, memberToken);
  }

  public boolean restoreUserPowerLevel(
      String roomId, String userId, int expectedPower, int originalPower, String ownerToken) {
    return matrixRoomClient.restoreUserPowerLevel(
        roomId, userId, expectedPower, originalPower, ownerToken);
  }

  public java.util.Optional<java.util.Map<String, Object>> getPowerLevels(
      String roomId, String accessToken) {
    return matrixRoomClient.getPowerLevels(roomId, accessToken);
  }

  public boolean setUserPowerLevel(
      String roomId, String userId, int powerLevel, String accessToken) {
    return matrixRoomClient.setUserPowerLevel(roomId, userId, powerLevel, accessToken);
  }

  /** Repair-queue variant: no user, room or provider body in the log. Never throws. */
  public boolean setUserPowerLevelQuietly(
      String roomId, String userId, int powerLevel, String accessToken) {
    return matrixRoomClient.setUserPowerLevelQuietly(roomId, userId, powerLevel, accessToken);
  }

  /** Repair-queue invite that reports a rate limit separately and logs no identifiers. */
  public MatrixRoomClient.QuietInvite inviteObserverQuietly(
      String roomId, String userId, String accessToken) {
    return matrixRoomClient.inviteObserverQuietly(roomId, userId, accessToken);
  }

  /**
   * Raises the room-wide {@code events_default} power level so ordinary members can no longer post
   * (protocol-level read-only, US#473 team-discussion archive).
   */
  public boolean setRoomEventsDefaultPowerLevel(String roomId, int powerLevel, String accessToken) {
    return matrixRoomClient.setRoomEventsDefaultPowerLevel(roomId, powerLevel, accessToken);
  }

  /**
   * Removes a user from a Matrix room (kick/leave).
   *
   * @param roomId The Matrix room ID
   * @param userId The Matrix user ID to remove
   * @param accessToken Access token of user with permission to remove users
   * @return true if successful, false otherwise
   */
  public boolean removeUserFromRoom(String roomId, String userId, String accessToken) {
    return matrixRoomClient.removeUserFromRoom(roomId, userId, accessToken);
  }

  /** Kicks a user from a room; also retracts a pending invite. Never throws. */
  public boolean kickUserFromRoom(String roomId, String userId, String accessToken) {
    return matrixRoomClient.kickUserFromRoom(roomId, userId, accessToken);
  }

  /** The user's m.room.member membership in the room, or empty when unreadable. Never throws. */
  public java.util.Optional<String> getRoomMembership(
      String roomId, String userId, String accessToken) {
    return matrixRoomClient.getRoomMembership(roomId, userId, accessToken);
  }

  /** Drops a user's explicit power-level entry in a room; true when none remains. */
  public boolean clearUserPowerLevel(String roomId, String userId, String accessToken) {
    return matrixRoomClient.clearUserPowerLevel(roomId, userId, accessToken);
  }

  /**
   * Bans a user from a Matrix room using the given room-moderator access token.
   *
   * @param roomId the Matrix room ID
   * @param userId the full Matrix user ID to ban
   * @param accessToken access token of a user with ban permission in the room
   * @return true when the user is banned afterwards, false otherwise
   */
  public boolean banUserFromRoom(String roomId, String userId, String accessToken) {
    return matrixRoomClient.banUserFromRoom(roomId, userId, accessToken);
  }

  /**
   * Bans a user from a Matrix room with a freshly minted admin impersonation token, so callers do
   * not have to hold a moderator token themselves. Never throws.
   *
   * @param roomId the Matrix room ID
   * @param bannedMatrixUserId the full Matrix user ID to ban
   * @param actingModeratorMatrixUserId a Matrix user ID that has ban permission in the room (e.g. a
   *     consultant or the room creator); impersonated via the Synapse admin API
   * @return true when the ban succeeded, false when it could not be performed
   */
  public boolean banUserFromRoomAsModerator(
      String roomId, String bannedMatrixUserId, String actingModeratorMatrixUserId) {
    String moderatorToken = loginUserViaAdmin(actingModeratorMatrixUserId);
    if (moderatorToken == null) {
      log.warn(
          "Could not obtain moderator token for {}; cannot ban {} from room {}",
          redactor.pseudonym(actingModeratorMatrixUserId),
          redactor.pseudonym(bannedMatrixUserId),
          roomId);
      return false;
    }
    return matrixRoomClient.banUserFromRoom(roomId, bannedMatrixUserId, moderatorToken);
  }

  /**
   * Lifts a ban previously placed on a user in a Matrix room using the given room-moderator access
   * token. Never throws.
   *
   * @param roomId the Matrix room ID
   * @param userId the full Matrix user ID to unban
   * @param accessToken access token of a user with unban permission in the room
   * @return true when the unban succeeded, false otherwise
   */
  public boolean unbanUserFromRoom(String roomId, String userId, String accessToken) {
    return matrixRoomClient.unbanUserFromRoom(roomId, userId, accessToken);
  }

  /**
   * Reads a single user's Matrix presence state ("online", "unavailable", "offline").
   *
   * @param matrixUserId the full Matrix user ID (e.g. {@code @user:domain})
   * @return the presence state, or empty when the lookup could not be performed (no admin token,
   *     presence disabled on the homeserver, or the request failed)
   */
  public java.util.Optional<String> getUserPresence(String matrixUserId) {
    String adminToken = getAdminAccessToken();
    if (adminToken == null) {
      return java.util.Optional.empty();
    }
    return matrixPresenceClient.findState(matrixUserId, adminToken);
  }

  /**
   * Returns the subset of the given Matrix user IDs whose presence indicates an active client
   * (online, or idle-but-connected "unavailable").
   *
   * <p>Returns {@link java.util.Optional#empty()} when Matrix presence cannot be determined at all
   * — presence disabled via {@code matrix.presenceEnabled}, no admin token, or every lookup failed
   * — so callers can fall back to another availability signal instead of wrongly assuming everyone
   * is offline. A present (possibly empty) set is an authoritative answer.
   *
   * @param matrixUserIds the candidate Matrix user IDs to check
   * @return online subset, or empty when presence is unavailable
   */
  public java.util.Optional<java.util.Set<String>> findOnlineMatrixUserIds(
      java.util.Collection<String> matrixUserIds) {
    if (!matrixConfig.isPresenceEnabled()) {
      log.debug(
          "Matrix presence disabled (matrix.presenceEnabled=false); availability unavailable");
      return java.util.Optional.empty();
    }
    String adminToken = getAdminAccessToken();
    if (adminToken == null) {
      log.warn("Matrix admin token unavailable; cannot determine consultant presence");
      return java.util.Optional.empty();
    }
    return matrixPresenceClient.findAvailable(matrixUserIds, adminToken);
  }
}
