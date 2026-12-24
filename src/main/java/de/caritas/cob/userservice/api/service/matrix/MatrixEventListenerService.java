package de.caritas.cob.userservice.api.service.matrix;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.config.observability.LiveChatDiagnosticMetrics;
import de.caritas.cob.userservice.api.config.observability.LiveChatDiagnosticMetrics.Outcome;
import de.caritas.cob.userservice.api.config.observability.LiveChatDiagnosticMetrics.SideEffect;
import de.caritas.cob.userservice.api.config.observability.OutboundHttpMetrics;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.lifecycle.SessionInteractionService;
import de.caritas.cob.userservice.api.service.mobilepushmessage.MobilePushNotificationService;
import de.caritas.cob.userservice.api.service.notification.AdviceSeekerReplyEmailService;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.notification.InternalChatEmailService;
import de.caritas.cob.userservice.api.service.notification.PrivacyEnvelope;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.statistics.CommunicationStatService;
import de.caritas.cob.userservice.api.service.statistics.ConsultantMessageStatService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.tenant.TenantData;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.*;
import java.util.concurrent.*;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Service to listen to Matrix events and trigger notifications. Uses the Matrix /sync endpoint for
 * real-time event detection.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MatrixEventListenerService {

  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull SessionService sessionService;
  private final @NonNull MobilePushNotificationService mobilePushNotificationService;
  private final @NonNull EventNotificationService eventNotificationService;
  private final Optional<RedisMessageMirrorService> redisMessageMirrorService;
  private final @NonNull UserRepository userRepository;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull ConsultantMessageStatService consultantMessageStatService;
  private final @NonNull CommunicationStatService communicationStatService;
  private final @NonNull MatrixCallInviteNotificationService callInviteNotifications;
  private final @NonNull AdviceSeekerReplyEmailService replyEmailService;
  private final @NonNull MatrixEmailSyncCursorStore emailSyncCursorStore;
  private final @NonNull InternalChatEmailService internalChatEmailService;

  private OutboundHttpMetrics outboundHttpMetrics;
  private LiveChatDiagnosticMetrics diagnosticMetrics;
  private ObservationRegistry observationRegistry = ObservationRegistry.NOOP;
  private TenantContextProvider tenantContextProvider;
  private SessionInteractionService sessionInteractions;

  // Maps Matrix room ID to session ID for quick lookup
  private final Map<String, Long> roomToSessionMap = new ConcurrentHashMap<>();

  // Maps Matrix room ID to list of user IDs who should receive notifications
  private final Map<String, Set<String>> roomToUsersMap = new ConcurrentHashMap<>();

  // Executor for async event processing
  private ExecutorService executorService;

  // Admin access token for Matrix /sync
  private String adminAccessToken;

  // Matrix sync token (updated after each sync)
  private String syncToken = null;
  private Long firstEmailSyncStartedAtMillis;

  // Flag to control sync loop
  private volatile boolean running = false;

  @Value("${matrix.event-listener.enabled:true}")
  private boolean eventListenerEnabled = true;

  @Autowired(required = false)
  void setOutboundHttpMetrics(OutboundHttpMetrics outboundHttpMetrics) {
    this.outboundHttpMetrics = outboundHttpMetrics;
  }

  @Autowired(required = false)
  void setObservationRegistry(ObservationRegistry observationRegistry) {
    this.observationRegistry = observationRegistry;
  }

  @Autowired(required = false)
  void setTenantContextProvider(TenantContextProvider tenantContextProvider) {
    this.tenantContextProvider = tenantContextProvider;
  }

  @Autowired(required = false)
  void setSessionInteractions(SessionInteractionService sessionInteractions) {
    this.sessionInteractions = sessionInteractions;
  }

  @Autowired(required = false)
  void setDiagnosticMetrics(LiveChatDiagnosticMetrics diagnosticMetrics) {
    this.diagnosticMetrics = diagnosticMetrics;
  }

  // Backoff bounds (milliseconds) for both the token bootstrap and the sync error path.
  static final long INITIAL_BACKOFF_MS = 5_000L;
  static final long MAX_BACKOFF_MS = 60_000L;

  // Emit a heartbeat every N successful sync iterations so a healthy/stuck loop is observable.
  // performMatrixSync uses a 30s long-poll, so ~10 iterations is roughly every 5 minutes.
  static final int HEARTBEAT_EVERY_N_ITERATIONS = 10;

  // Re-bootstrap the admin token after this many consecutive sync failures (likely an auth issue).
  static final int SYNC_FAILURES_BEFORE_REBOOTSTRAP = 3;

  @PostConstruct
  public void initialize() {
    if (!eventListenerEnabled) {
      log.info("Matrix event listener is disabled");
      return;
    }
    log.info("🔷 Initializing Matrix Event Listener Service...");
    executorService = Executors.newFixedThreadPool(2);

    // Start Matrix sync loop in background
    executorService.submit(this::startMatrixSyncLoop);
  }

  @PreDestroy
  public void shutdown() {
    log.info("🔷 Shutting down Matrix Event Listener Service...");
    running = false;
    if (executorService != null) {
      executorService.shutdownNow();
      try {
        executorService.awaitTermination(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * Register a session's Matrix room for event listening. This should be called when a session is
   * created or accessed.
   *
   * @param sessionId the session ID
   * @param matrixRoomId the Matrix room ID
   * @param userIds list of user IDs who should receive notifications
   */
  public void registerRoom(Long sessionId, String matrixRoomId, Set<String> userIds) {
    if (matrixRoomId != null && !matrixRoomId.isEmpty()) {
      roomToSessionMap.put(matrixRoomId, sessionId);
      roomToUsersMap.put(matrixRoomId, userIds);
      log.info(
          "🔷 Registered Matrix room {} for session {} with {} users",
          matrixRoomId,
          sessionId,
          userIds.size());
    }
  }

  /**
   * Unregister a Matrix room (when session ends).
   *
   * @param matrixRoomId the Matrix room ID
   */
  public void unregisterRoom(String matrixRoomId) {
    roomToSessionMap.remove(matrixRoomId);
    roomToUsersMap.remove(matrixRoomId);
    log.info("🔷 Unregistered Matrix room {}", matrixRoomId);
  }

  /**
   * Main sync loop - continuously polls Matrix /sync for new events. Uses long-polling with timeout
   * to get real-time updates.
   *
   * <p>Deployment is a single replica with no HPA, so no multi-replica leader election is needed
   * here; a transient admin-token failure must not silently disable real-time events, so the loop
   * bootstraps the token with backoff and re-acquires it on repeated sync failures.
   */
  private void startMatrixSyncLoop() {
    running = true;
    log.info("🔷 Starting Matrix sync loop...");

    // Keep trying to obtain the admin token; a transient failure must not permanently kill events.
    if (!bootstrapAdminToken()) {
      // Only returns false on shutdown/interrupt.
      log.info("🔷 Matrix sync loop stopped before obtaining admin token");
      return;
    }

    long errorBackoffMs = INITIAL_BACKOFF_MS;
    long iteration = 0;
    int consecutiveSyncFailures = 0;
    boolean cursorLoaded = false;

    while (running) {
      try {
        if (!cursorLoaded) {
          // A transient database outage retries through the normal sync-loop backoff.
          var start = emailSyncCursorStore.readOrCreateActivation();
          syncToken = start.batchToken();
          firstEmailSyncStartedAtMillis = syncToken == null ? start.activationEpochMillis() : null;
          cursorLoaded = true;
        }
        MatrixSyncCycleResult cycleResult = executeObservedMatrixSyncCycle();

        if (cycleResult == MatrixSyncCycleResult.SUCCESS) {
          // Successful sync: reset the error backoff and failure counter.
          errorBackoffMs = INITIAL_BACKOFF_MS;
          consecutiveSyncFailures = 0;
        } else {
          // performMatrixSync swallows exceptions and returns null; treat as a soft failure so an
          // auth problem eventually forces a token re-bootstrap instead of spinning forever.
          consecutiveSyncFailures++;
          recordRetry("sync");
          if (consecutiveSyncFailures >= SYNC_FAILURES_BEFORE_REBOOTSTRAP) {
            log.warn(
                "⚠️ {} consecutive Matrix sync failures - re-acquiring admin token",
                consecutiveSyncFailures);
            adminAccessToken = null;
            if (!bootstrapAdminToken()) {
              break;
            }
            consecutiveSyncFailures = 0;
          }
        }

        // Heartbeat so a healthy/stuck loop is observable without log-spamming.
        iteration++;
        if (iteration % HEARTBEAT_EVERY_N_ITERATIONS == 0) {
          log.info(
              "💓 Matrix sync loop healthy (iteration {}, {} registered rooms)",
              iteration,
              roomToSessionMap.size());
        }

        // Small delay to prevent CPU spinning if sync returns immediately.
        sleep(100);

      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      } catch (Exception e) {
        log.error("❌ Error in Matrix sync loop", e);
        recordRetry("sync-loop");
        try {
          // Exponential backoff before retrying on error (5s→10s→…→60s cap).
          sleep(errorBackoffMs);
          errorBackoffMs = nextBackoffMillis(errorBackoffMs);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }

    log.info("🔷 Matrix sync loop stopped");
  }

  /**
   * Observes one Matrix long poll and all event processing it triggers as one background operation.
   * The result attribute is deliberately bounded; Matrix tokens, cursors, room identifiers and URL
   * values must never become observation attributes.
   */
  private MatrixSyncCycleResult executeObservedMatrixSyncCycle() {
    var outcome = new java.util.concurrent.atomic.AtomicReference<MatrixSyncCycleResult>();
    inTechnicalTenant(() -> outcome.set(observedMatrixSyncCycle()));
    return outcome.get();
  }

  /**
   * Sync cycles and notifications serve every Träger. The technical tenant is set per unit of work,
   * so a tenant another call leaves on the pooled thread never reaches the next one.
   */
  private void inTechnicalTenant(Runnable work) {
    if (tenantContextProvider == null) {
      work.run();
    } else {
      tenantContextProvider.inTechnicalContext(work).run();
    }
  }

  private MatrixSyncCycleResult observedMatrixSyncCycle() {
    Observation observation =
        Observation.createNotStarted("userservice.matrix.sync", observationRegistry).start();
    String result = "exception";
    var previousTenant = TenantContext.getCurrentTenantData();
    // The dedicated sync worker observes multiple tenants, without an HTTP tenant context.
    // Producers must still validate source-room membership and each recipient's domain tenant.
    TenantContext.setCurrentTenantData(new TenantData(TenantContext.TECHNICAL_TENANT_ID, null));

    try (Observation.Scope ignored = observation.openScope()) {
      Map<String, Object> syncResult = performMatrixSync();
      if (syncResult == null) {
        result = "soft_failure";
        return MatrixSyncCycleResult.SOFT_FAILURE;
      }

      processMatrixSyncEvents(syncResult);
      callInviteNotifications.reconcileMediaRooms();
      // Acknowledge only after every producer has completed successfully.
      Object nextBatch = syncResult.get("next_batch");
      if (nextBatch instanceof String token && !token.isBlank()) {
        emailSyncCursorStore.write(token);
        syncToken = token;
        firstEmailSyncStartedAtMillis = null;
      }
      result = "success";
      return MatrixSyncCycleResult.SUCCESS;
    } catch (RuntimeException | Error exception) {
      observation.error(exception);
      throw exception;
    } finally {
      if (previousTenant == null) TenantContext.clear();
      else TenantContext.setCurrentTenantData(previousTenant);
      observation.lowCardinalityKeyValue("result", result);
      observation.stop();
    }
  }

  private enum MatrixSyncCycleResult {
    SUCCESS,
    SOFT_FAILURE
  }

  /**
   * Acquire the Matrix admin token, retrying with exponential backoff until it succeeds or the loop
   * is shut down. On success {@link #adminAccessToken} is set.
   *
   * @return {@code true} once a token was obtained, {@code false} if the loop stopped (shutdown or
   *     interrupt) before a token could be acquired
   */
  private boolean bootstrapAdminToken() {
    long backoffMs = INITIAL_BACKOFF_MS;
    while (running) {
      try {
        adminAccessToken = matrixSynapseService.getAdminToken();
        if (adminAccessToken != null) {
          log.info("✅ Admin token obtained for Matrix sync");
          return true;
        }
        log.error(
            "❌ Failed to get admin token - retrying in {}ms (sync loop not yet started)",
            backoffMs);
      } catch (Exception e) {
        log.error("❌ Error getting admin token - retrying in {}ms", backoffMs, e);
      }

      recordRetry("admin-token");
      try {
        sleep(backoffMs);
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        return false;
      }
      backoffMs = nextBackoffMillis(backoffMs);
    }
    return false;
  }

  private void recordRetry(String operation) {
    if (outboundHttpMetrics != null) {
      outboundHttpMetrics.recordRetry("matrix", operation);
    }
  }

  /**
   * Compute the next backoff delay: double the current delay, capped at {@link #MAX_BACKOFF_MS}.
   * Pure and side-effect free so it can be unit tested without real sleeps.
   *
   * @param currentMillis the current backoff delay in milliseconds
   * @return the next backoff delay in milliseconds (5s→10s→20s→40s→60s→60s…)
   */
  static long nextBackoffMillis(long currentMillis) {
    long doubled = currentMillis * 2;
    return Math.min(doubled, MAX_BACKOFF_MS);
  }

  /**
   * Sleep seam so the backoff timing can be stubbed out in unit tests (no real waiting).
   *
   * @param millis milliseconds to sleep
   * @throws InterruptedException if the thread is interrupted while sleeping
   */
  void sleep(long millis) throws InterruptedException {
    Thread.sleep(millis);
  }

  /**
   * Perform Matrix /sync API call with long-polling.
   *
   * @return sync result from Matrix
   */
  private Map<String, Object> performMatrixSync() {
    try {
      // Build sync URL with optional since token
      String syncUrl = matrixSynapseService.getMatrixApiUrl() + "/_matrix/client/r0/sync";
      if (syncToken != null) {
        syncUrl += "?since=" + syncToken + "&timeout=30000";
      } else {
        syncUrl += "?timeout=30000";
      }

      // Call Matrix sync endpoint
      Map<String, Object> syncResult =
          matrixSynapseService.makeMatrixRequest(syncUrl, "GET", adminAccessToken, null);

      return syncResult;

    } catch (Exception e) {
      log.error("❌ Matrix sync failed", e);
      return null;
    }
  }

  /**
   * Process events from Matrix sync response.
   *
   * @param syncResult the sync result from Matrix
   */
  @SuppressWarnings("unchecked")
  private void processMatrixSyncEvents(Map<String, Object> syncResult) {
    if (syncResult == null || !syncResult.containsKey("rooms")) {
      return;
    }

    Map<String, Object> rooms = (Map<String, Object>) syncResult.get("rooms");
    if (rooms == null) return;
    if (rooms.get("leave") instanceof Map<?, ?> leftRooms) {
      for (Object room : leftRooms.keySet()) {
        if (room instanceof String roomId) callInviteNotifications.handleMediaRoomLeft(roomId);
      }
    }
    if (!rooms.containsKey("join")) {
      return;
    }

    Map<String, Object> joinedRooms = (Map<String, Object>) rooms.get("join");
    if (joinedRooms == null) {
      return;
    }

    // Log registered rooms (for debugging)
    if (!roomToSessionMap.isEmpty()) {
      log.debug("🔷 Registered rooms: {}", roomToSessionMap.keySet());
    }

    // Resolve source-room invitations before consuming media state. JSON room order is arbitrary;
    // the media room may precede the event that establishes its trusted binding in this batch.
    for (Map.Entry<String, Object> roomEntry : joinedRooms.entrySet()) {
      String roomId = roomEntry.getKey();
      Map<String, Object> roomData = (Map<String, Object>) roomEntry.getValue();

      // Resolve session context even if room wasn't explicitly registered by UI.
      Optional<Long> sessionIdOpt = resolveSessionIdForRoom(roomId);

      if (sessionIdOpt.isPresent()) {
        log.info("🔷 Processing events for registered room: {}", roomId);
      }

      // Process timeline events
      if (roomData.containsKey("timeline")) {
        Map<String, Object> timeline = (Map<String, Object>) roomData.get("timeline");
        if (timeline.containsKey("events")) {
          List<Map<String, Object>> events = (List<Map<String, Object>>) timeline.get("events");

          for (Map<String, Object> event : events) {
            if (sessionIdOpt.isPresent() || "org.oriso.call.invite".equals(event.get("type"))) {
              processMatrixEvent(roomId, event);
            }
          }
        }
      }
    }
    callInviteNotifications.handleMediaRooms(joinedRooms);
  }

  /**
   * Process a single Matrix event and trigger the appropriate notifications.
   *
   * @param roomId the Matrix room ID
   * @param event the Matrix event
   */
  @SuppressWarnings("unchecked")
  private void processMatrixEvent(String roomId, Map<String, Object> event) {
    String eventType = (String) event.get("type");
    String senderId = (String) event.get("sender");

    if (eventType == null) {
      recordMatrixEvent(null, Outcome.SKIPPED);
      return;
    }

    log.debug("🔷 Matrix event: {} in room {} from {}", eventType, roomId, senderId);

    // Handle different event types
    Outcome outcome = Outcome.SUCCESS;
    try {
      switch (eventType) {
        case "m.room.message":
          // E2EE rooms deliver messages as m.room.encrypted — the payload is opaque
          // (no msgtype/body), but sender + event id are cleartext, which is all the
          // metadata-only notification pipeline needs (preview mode NONE).
        case "m.room.encrypted":
          outcome = handleRoomMessage(roomId, event) ? Outcome.SUCCESS : Outcome.SKIPPED;
          break;

        case "org.oriso.call.invite":
          // Only a validated invite counts; a forged or unbound one is never a call.
          boolean handled = callInviteNotifications.handle(roomId, event);
          if (handled) {
            recordCallStatistic(roomId, event);
          }
          outcome = handled ? Outcome.SUCCESS : Outcome.SKIPPED;
          break;

        case "m.call.invite":
          boolean legacyHandled = handleCallInvite(roomId, event);
          // The legacy invite carries no server-side binding, so it only counts when its sender
          // is a known participant of the session room; anything else is never a call.
          if (legacyHandled && isSessionRoomParticipant(roomId, (String) event.get("sender"))) {
            recordCallStatistic(roomId, event);
          }
          outcome = legacyHandled ? Outcome.SUCCESS : Outcome.SKIPPED;
          break;

        case "m.call.answer":
          outcome = handleCallAnswer(roomId, event) ? Outcome.SUCCESS : Outcome.SKIPPED;
          break;

        case "m.call.hangup":
          outcome = handleCallHangup(roomId, event) ? Outcome.SUCCESS : Outcome.SKIPPED;
          break;

        default:
          outcome = Outcome.SKIPPED;
          break;
      }
    } catch (RuntimeException | Error failure) {
      recordMatrixEvent(eventType, Outcome.FAILURE);
      throw failure;
    }
    recordMatrixEvent(eventType, outcome);
  }

  /**
   * Handle an m.room.message event.
   *
   * @param roomId the Matrix room ID
   * @param event the message event
   */
  @SuppressWarnings("unchecked")
  private boolean handleRoomMessage(String roomId, Map<String, Object> event) {
    String senderId = (String) event.get("sender");
    Map<String, Object> content = (Map<String, Object>) event.get("content");

    if (content == null) {
      return false;
    }

    // Matrix keeps relation metadata outside the encrypted payload so homeservers can
    // aggregate edits and reactions. They are not new replies and must not send mail.
    Object relation = content.get("m.relates_to");
    if (relation instanceof Map<?, ?> relationFields) {
      Object relationType = relationFields.get("rel_type");
      if ("m.replace".equals(relationType) || "m.annotation".equals(relationType)) {
        return false;
      }
    }

    String msgtype = (String) content.get("msgtype");
    String senderDomainUserId = resolveDomainUserIdFromMatrixUserId(senderId);
    String threadRootId = extractThreadRootId(content);
    String messageBody = extractMessageBody(content);
    PrivacyEnvelope privacyEnvelope =
        buildPrivacyEnvelope(event, roomId, senderId, msgtype, content);

    safeContentLog("matrix.message.received", privacyEnvelope);

    // Debug mirror: capture actual Matrix timeline messages so Redis Commander can show them.
    // This is feature-flagged/TTL-bound in RedisMessageMirrorService.
    Long sessionId = roomToSessionMap.get(roomId);
    redisMessageMirrorService.ifPresent(
        mirror ->
            mirror.mirrorOutgoingMessage(
                sessionId,
                roomId,
                senderId,
                senderDomainUserId != null && senderDomainUserId.startsWith("consultant"),
                messageBody,
                event.get("event_id") != null ? String.valueOf(event.get("event_id")) : null));

    // Persist the mail claim before the in-app recipient cache can short-circuit this event.
    // A missing push/feed recipient must not cause the Matrix cursor to consume an unclaimed mail.
    if (!"m.notice".equals(msgtype)
        && (messageBody == null || !messageBody.startsWith("[SYSTEM_NOTIFICATION]"))
        && isEligibleForReplyEmail(event)) {
      String eventId = privacyEnvelope == null ? null : privacyEnvelope.getMessageId();
      if (isConsultantMatrixUser(senderId)) {
        replyEmailService.onConsultantReply(roomId, eventId, senderId);
        internalChatEmailService.onMatrixMessage(roomId, eventId, senderId);
      } else if (senderDomainUserId != null) {
        // The durable mail service admits only the primary session room. Protected supervision
        // and team discussions use separate Matrix rooms; ordinary m.thread replies are allowed.
        replyEmailService.onAdviceSeekerMessage(roomId, eventId, senderId);
      }
    }

    // Statistics do not depend on who is notified: a message in a session the advice seeker is
    // still alone in (an unassigned enquiry) counts, and so does one whose feed entry failed.
    if (sessionId != null && senderDomainUserId != null) {
      scheduleMessageStatistics(
          senderId,
          senderDomainUserId,
          sessionId,
          privacyEnvelope == null ? null : privacyEnvelope.getMessageId(),
          interactionTime(event, msgtype, messageBody));
    }

    // Get users who should receive notification (exclude sender)
    Set<String> userIds = withInvitationMembers(roomId, getRecipientCandidatesForRoom(roomId));
    if (userIds.isEmpty()) {
      return false;
    }

    // Notify all room participants except the sender.
    List<String> recipientIds =
        userIds.stream()
            .filter(userId -> senderDomainUserId == null || !userId.equals(senderDomainUserId))
            .collect(java.util.stream.Collectors.toList());

    if (recipientIds.isEmpty()) {
      return false;
    }

    log.info("🔔 Triggering direct-message notification for {} users", recipientIds.size());

    Long mappedSessionId = roomToSessionMap.get(roomId);
    if (mappedSessionId == null) {
      log.warn(
          "No session mapping for Matrix room {}; continuing notification delivery for {} users",
          roomId,
          recipientIds.size());
    }

    // Notify asynchronously so the Matrix sync loop is not blocked.
    executorService.submit(
        () ->
            inTechnicalTenant(
                () -> {
                  try {
                    mobilePushNotificationService.triggerMobilePushNotification(recipientIds);
                    recordSideEffect(SideEffect.MOBILE_PUSH, Outcome.SUCCESS);
                  } catch (Exception e) {
                    recordSideEffect(SideEffect.MOBILE_PUSH, Outcome.FAILURE);
                    log.error("❌ Failed to send mobile push notification", e);
                  }
                  // The persisted feed entry is the source of truth for the notification timeline.
                  // Isolate the failure domains so a push failure cannot swallow the notification
                  // row.
                  try {
                    if (threadRootId != null && !threadRootId.isBlank()) {
                      eventNotificationService.createThreadReplyNotificationFromRoom(
                          roomId, senderDomainUserId, threadRootId, privacyEnvelope);
                    } else {
                      eventNotificationService.createMessageNotificationFromRoom(
                          roomId, senderDomainUserId, privacyEnvelope);
                    }
                    recordSideEffect(SideEffect.NOTIFICATION, Outcome.SUCCESS);
                  } catch (Exception e) {
                    recordSideEffect(SideEffect.NOTIFICATION, Outcome.FAILURE);
                    log.error("❌ Failed to create event notification from room", e);
                  }
                }));

    return true;
  }

  /** Runs {@link #recordMessageStatistics} on the notification worker, off the sync loop. */
  private void scheduleMessageStatistics(
      String senderId,
      String senderDomainUserId,
      Long sessionId,
      String eventId,
      java.time.Instant interactionAt) {
    try {
      Runnable record =
          () ->
              inTechnicalTenant(
                  () ->
                      recordMessageStatistics(
                          senderId, senderDomainUserId, sessionId, eventId, interactionAt));
      if (executorService == null) {
        record.run();
      } else {
        executorService.submit(record);
      }
    } catch (Exception e) {
      log.error("Failed to schedule message statistics", e);
    }
  }

  /**
   * Admin dashboard counts (KDG: no content, no identity in the stored row). Best-effort: a failure
   * is logged and never reaches the notification path. Voice messages are not counted: session
   * rooms are end-to-end encrypted, so the msgtype is opaque to the server.
   */
  private void recordMessageStatistics(
      String senderId,
      String senderDomainUserId,
      Long sessionId,
      String eventId,
      java.time.Instant interactionAt) {
    boolean consultantSender;
    try {
      consultantSender = isConsultantMatrixUser(senderId);
    } catch (Exception e) {
      log.error("Failed to resolve the sender role for message statistics", e);
      return;
    }
    try {
      if (consultantSender) {
        consultantMessageStatService.recordMessageSent(senderDomainUserId, sessionId);
      } else {
        communicationStatService.recordAdviceSeekerMessage(sessionId, eventId);
      }
    } catch (Exception e) {
      log.error(
          consultantSender
              ? "Failed to record consultant message statistic"
              : "Failed to record advice-seeker message statistic",
          e);
    }
    if (consultantSender && interactionAt != null && sessionInteractions != null) {
      sessionInteractions.messageWritten(sessionId, senderDomainUserId, interactionAt);
    }
  }

  /** A counsellor's own message counts as an interaction; notices and system messages do not. */
  private static java.time.Instant interactionTime(
      Map<String, Object> event, String msgtype, String messageBody) {
    if ("m.notice".equals(msgtype)
        || (messageBody != null && messageBody.startsWith("[SYSTEM_NOTIFICATION]"))
        || !(event.get("origin_server_ts") instanceof Number timestamp)) {
      return null;
    }
    return java.time.Instant.ofEpochMilli(timestamp.longValue());
  }

  /**
   * Counts one call per call id for the admin dashboard, only in a room mapped to a session. Runs
   * on the notification worker; best-effort.
   */
  @SuppressWarnings("unchecked")
  private void recordCallStatistic(String roomId, Map<String, Object> event) {
    try {
      Long sessionId = roomToSessionMap.get(roomId);
      if (sessionId == null || !(event.get("content") instanceof Map<?, ?> rawContent)) {
        return;
      }
      var content = (Map<String, Object>) rawContent;
      if (!(content.get("call_id") instanceof String callId) || callId.isBlank()) {
        return;
      }
      boolean video = isVideoCall(content);
      Runnable record =
          () ->
              inTechnicalTenant(
                  () -> {
                    try {
                      communicationStatService.recordCall(sessionId, callId, video);
                    } catch (Exception e) {
                      log.error("Failed to record call statistic", e);
                    }
                  });
      if (executorService == null) {
        record.run();
      } else {
        executorService.submit(record);
      }
    } catch (Exception e) {
      log.error("Failed to schedule call statistic", e);
    }
  }

  /**
   * {@code org.oriso.call.invite} carries {@code is_video}; a legacy {@code m.call.invite} only
   * says so through a video line in its SDP offer.
   */
  static boolean isVideoCall(Map<String, Object> content) {
    if (Boolean.TRUE.equals(content.get("is_video"))) {
      return true;
    }
    return content.get("offer") instanceof Map<?, ?> offer
        && offer.get("sdp") instanceof String sdp
        && sdp.contains("m=video");
  }

  private boolean isEligibleForReplyEmail(Map<String, Object> event) {
    if (firstEmailSyncStartedAtMillis == null) {
      return true;
    }
    // An initial /sync contains recent historical messages. The activation instant is persisted
    // before polling, so restarts cannot turn those old messages into a burst of new mail.
    Object timestamp = event.get("origin_server_ts");
    return timestamp instanceof Number number
        && number.longValue() >= firstEmailSyncStartedAtMillis;
  }

  private void recordMatrixEvent(String eventType, Outcome outcome) {
    if (diagnosticMetrics != null) {
      diagnosticMetrics.recordMatrixEvent(eventType, outcome);
    }
  }

  private void recordSideEffect(SideEffect sideEffect, Outcome outcome) {
    if (diagnosticMetrics != null) {
      diagnosticMetrics.recordSideEffect(sideEffect, outcome);
    }
  }

  private boolean isSessionRoomParticipant(String roomId, String matrixUserId) {
    String domainUserId = resolveDomainUserIdFromMatrixUserId(matrixUserId);
    Set<String> participants = roomToUsersMap.get(roomId);
    return domainUserId != null && participants != null && participants.contains(domainUserId);
  }

  private boolean isConsultantMatrixUser(String matrixUserId) {
    return matrixUserId != null
        && consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(matrixUserId).isPresent();
  }

  private String resolveDomainUserIdFromMatrixUserId(String matrixUserId) {
    if (matrixUserId == null || matrixUserId.isBlank()) {
      return null;
    }
    return userRepository
        .findByMatrixUserIdAndDeleteDateIsNull(matrixUserId)
        .map(user -> user.getUserId())
        .or(
            () ->
                consultantRepository
                    .findByMatrixUserIdAndDeleteDateIsNull(matrixUserId)
                    .map(consultant -> consultant.getId()))
        .orElse(null);
  }

  private Optional<Long> resolveSessionIdForRoom(String roomId) {
    Long cached = roomToSessionMap.get(roomId);
    if (cached != null) {
      return Optional.of(cached);
    }

    Optional<Session> sessionOpt = sessionRepository.findByMatrixRoomId(roomId);
    if (sessionOpt.isEmpty()) {
      return Optional.empty();
    }

    Session session = sessionOpt.get();
    roomToSessionMap.put(roomId, session.getId());
    roomToUsersMap.put(roomId, buildRecipientSet(session));
    return Optional.of(session.getId());
  }

  private Set<String> getRecipientCandidatesForRoom(String roomId) {
    Set<String> cached = roomToUsersMap.get(roomId);
    if (cached != null && !cached.isEmpty()) {
      return cached;
    }

    Optional<Session> sessionOpt = sessionRepository.findByMatrixRoomId(roomId);
    if (sessionOpt.isEmpty()) {
      return Collections.emptySet();
    }

    Session session = sessionOpt.get();
    Set<String> recipients = buildRecipientSet(session);
    roomToSessionMap.put(roomId, session.getId());
    roomToUsersMap.put(roomId, recipients);
    return recipients;
  }

  /**
   * Owner and counsellor are cached per room; invitation members are added fresh each time (#1759),
   * so nobody stays a recipient after being removed.
   */
  private Set<String> withInvitationMembers(String roomId, Set<String> cached) {
    Long sessionId = roomToSessionMap.get(roomId);
    Set<String> recipients = new HashSet<>(cached == null ? Set.of() : cached);
    if (sessionId != null) {
      recipients.addAll(sessionService.invitationMemberUserIds(sessionId));
    }
    return recipients;
  }

  private Set<String> buildRecipientSet(Session session) {
    Set<String> userIds = new HashSet<>();
    if (session.getUser() != null && session.getUser().getUserId() != null) {
      userIds.add(session.getUser().getUserId());
    }
    if (session.getConsultant() != null && session.getConsultant().getId() != null) {
      userIds.add(session.getConsultant().getId());
    }
    return userIds;
  }

  @SuppressWarnings("unchecked")
  private String extractThreadRootId(Map<String, Object> content) {
    if (content == null) {
      return null;
    }
    Object relatesToRaw = content.get("m.relates_to");
    if (!(relatesToRaw instanceof Map)) {
      return null;
    }
    Map<String, Object> relatesTo = (Map<String, Object>) relatesToRaw;
    String relType = String.valueOf(relatesTo.getOrDefault("rel_type", ""));
    if (!"m.thread".equals(relType)) {
      return null;
    }
    Object eventId = relatesTo.get("event_id");
    return eventId != null ? String.valueOf(eventId) : null;
  }

  private void safeContentLog(String marker, PrivacyEnvelope envelope) {
    if (envelope == null) {
      log.debug("🔒 {} room=unknown", marker);
      return;
    }
    log.debug(
        "🔒 {} room={} messageId={} sender={} contentClass={} hasAttachment={} ts={}",
        marker,
        envelope.getRoomId(),
        envelope.getMessageId(),
        envelope.getSenderId(),
        envelope.getContentClass(),
        envelope.isHasAttachment(),
        envelope.getTimestamp());
  }

  @SuppressWarnings("unchecked")
  private PrivacyEnvelope buildPrivacyEnvelope(
      Map<String, Object> event,
      String roomId,
      String senderId,
      String msgtype,
      Map<String, Object> content) {
    String contentClass = classifyContent(msgtype);
    // msgtype is null for m.room.encrypted events (opaque payload); Set.of(...) is
    // null-hostile, so guard before the membership check.
    boolean hasAttachment =
        (msgtype != null && Set.of("m.image", "m.file", "m.audio", "m.video").contains(msgtype))
            || (content != null && (content.containsKey("url") || content.containsKey("file")));

    Long timestamp = null;
    Object timestampRaw = event.get("origin_server_ts");
    if (timestampRaw instanceof Number) {
      timestamp = ((Number) timestampRaw).longValue();
    }

    Object eventIdRaw = event.get("event_id");
    String eventId = eventIdRaw == null ? null : String.valueOf(eventIdRaw);

    return PrivacyEnvelope.builder()
        .messageId(eventId)
        .roomId(roomId)
        .senderId(senderId)
        .timestamp(timestamp)
        .hasAttachment(hasAttachment)
        .contentClass(contentClass)
        .build();
  }

  private String classifyContent(String msgtype) {
    if (msgtype == null || msgtype.isBlank()) {
      return "UNKNOWN";
    }
    switch (msgtype) {
      case "m.text":
        return "TEXT";
      case "m.image":
        return "IMAGE";
      case "m.file":
        return "FILE";
      case "m.audio":
        return "AUDIO";
      case "m.video":
        return "VIDEO";
      case "m.notice":
        return "NOTICE";
      case "m.emote":
        return "EMOTE";
      default:
        return "OTHER";
    }
  }

  @SuppressWarnings("unchecked")
  private String extractMessageBody(Map<String, Object> content) {
    if (content == null) {
      return null;
    }

    Object body = content.get("body");
    if (body != null) {
      return String.valueOf(body);
    }

    Object formattedBody = content.get("formatted_body");
    if (formattedBody != null) {
      return String.valueOf(formattedBody);
    }

    Object relatesToRaw = content.get("m.relates_to");
    if (relatesToRaw instanceof Map) {
      Object eventId = ((Map<String, Object>) relatesToRaw).get("event_id");
      if (eventId != null) {
        return "thread-reply:" + eventId;
      }
    }

    return null;
  }

  /**
   * Handle an m.call.invite event.
   *
   * @param roomId the Matrix room ID
   * @param event the call invite event
   */
  @SuppressWarnings("unchecked")
  private boolean handleCallInvite(String roomId, Map<String, Object> event) {
    String senderId = (String) event.get("sender");
    Map<String, Object> content = (Map<String, Object>) event.get("content");

    if (content == null) {
      return false;
    }

    String callId = (String) content.get("call_id");
    Integer lifetime = (Integer) content.get("lifetime");

    log.info(
        "📞 Incoming Matrix call in room {} from {} (call_id: {}, lifetime: {})",
        roomId,
        senderId,
        callId,
        lifetime);

    // Get users who should receive notification (exclude sender)
    Set<String> userIds = roomToUsersMap.get(roomId);
    if (userIds == null || userIds.isEmpty()) {
      return false;
    }

    List<String> recipientIds =
        userIds.stream()
            .filter(userId -> !userId.equals(senderId))
            .collect(java.util.stream.Collectors.toList());

    if (recipientIds.isEmpty()) {
      return false;
    }

    log.info("🔔 Matrix call invite received for {} users", recipientIds.size());
    return true;
  }

  /**
   * Handle m.call.answer event.
   *
   * @param roomId the Matrix room ID
   * @param event the call answer event
   */
  private boolean handleCallAnswer(String roomId, Map<String, Object> event) {
    String senderId = (String) event.get("sender");
    log.info("📞 Call answered in room {} by {}", roomId, senderId);
    // Additional call-state handling can be added here if needed.
    return true;
  }

  /**
   * Handle m.call.hangup event.
   *
   * @param roomId the Matrix room ID
   * @param event the call hangup event
   */
  private boolean handleCallHangup(String roomId, Map<String, Object> event) {
    String senderId = (String) event.get("sender");
    log.info("📞 Call ended in room {} by {}", roomId, senderId);
    // Additional call-state handling can be added here if needed.
    return true;
  }
}
