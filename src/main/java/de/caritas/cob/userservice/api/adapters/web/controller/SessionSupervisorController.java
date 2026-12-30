package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.notification.SupervisorAddedEmailNotificationService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.supervision.SupervisionNotes;
import de.caritas.cob.userservice.api.supervision.SupervisionReason;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantData;
import io.swagger.annotations.Api;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Controller for managing session supervisors. Allows consultants to add/remove supervisors to
 * sessions for observation purposes.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@Api(tags = "session-supervisor-controller")
@RequestMapping("/users/sessions")
public class SessionSupervisorController {

  private final @NonNull SessionSupervisorFacade sessionSupervisorFacade;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull UserAccountService userAccountService;
  private final @NonNull EventNotificationService eventNotificationService;
  private final @NonNull SupervisorAddedEmailNotificationService
      supervisorAddedEmailNotificationService;
  private final @NonNull SessionService sessionService;
  private final @NonNull ConsultantDisplayNameResolver consultantDisplayNameResolver;

  /**
   * Add a supervisor to a session.
   *
   * @param sessionId the session ID
   * @param request the add supervisor request
   * @return the created supervisor
   */
  @PostMapping("/{sessionId}/supervisors")
  public ResponseEntity<SessionSupervisorResponseDTO> addSupervisor(
      @PathVariable @NotNull Long sessionId, @Valid @RequestBody AddSupervisorRequestDTO request) {
    log.info(
        "Add supervisor request: sessionId={}, supervisorConsultantId={}",
        sessionId,
        request.getSupervisorConsultantId());
    Consultant currentConsultant = userAccountService.retrieveValidatedConsultant();
    if (currentConsultant == null) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    SessionSupervisor supervisor =
        sessionSupervisorFacade.addSupervisor(
            sessionId,
            request.getSupervisorConsultantId(),
            currentConsultant,
            request.getReasonCode(),
            request.getNotes());
    // A supervisor is provisioned and active immediately (the per-reason consent park was retired
    // by the grill 2026-07-13 opt-out model); notify straight away.
    if (Boolean.TRUE.equals(supervisor.getIsActive())) {
      fireSupervisorActivatedNotifications(supervisor);
    }

    SessionSupervisorResponseDTO response = mapToDTO(supervisor);
    return ResponseEntity.status(HttpStatus.CREATED).body(response);
  }

  /**
   * The ratsuchende's supervision opt-out toggle (grill 2026-07-13). Only the session's own client
   * may set it. Switching it on removes any active supervisors from the case; switching it off
   * clears the block for future adds (it does not restore removed supervisors).
   *
   * @param sessionId the session ID
   * @param request the desired opt-out state
   * @return no content
   */
  @PostMapping("/{sessionId}/supervision/opt-out")
  public ResponseEntity<Void> setSupervisionOptedOut(
      @PathVariable @NotNull Long sessionId, @Valid @RequestBody SupervisionOptOutDTO request) {
    User client = userAccountService.retrieveValidatedUser();
    if (client == null || !isClientOfSession(client, sessionId)) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
    sessionSupervisorFacade.setSupervisionOptedOut(sessionId, request.isOptedOut());
    return ResponseEntity.noContent().build();
  }

  /** True when the authenticated user is the ratsuchende (asker) that owns the session. */
  private boolean isClientOfSession(User client, Long sessionId) {
    return sessionService
        .getSession(sessionId)
        .map(session -> session.getUser())
        .map(User::getUserId)
        .filter(ownerId -> ownerId.equals(client.getUserId()))
        .isPresent();
  }

  /** Fire the "supervisor added / assigned" notifications for a now-active supervisor. */
  private void fireSupervisorActivatedNotifications(SessionSupervisor supervisor) {
    String accessToken = authenticatedUser.getAccessToken();
    // ADR-002 §2 / #1201: the added/removed entry below is addressed to the advice seeker, so the
    // colleague's real name is not a legal fallback here. ORISO-Frontend#2934 (Frank, 11 Dec): nor
    // is the login; without a public display name the entry carries no name.
    String supervisorDisplayName =
        consultantDisplayNameResolver.resolveClientDisplayName(
            supervisor.getSupervisorConsultant());

    if (supervisor.getSession() != null
        && supervisor.getSession().getUser() != null
        && supervisor.getSession().getUser().getUserId() != null) {
      eventNotificationService.createSupervisorAddedNotification(
          supervisor.getSession(),
          supervisor.getSession().getUser().getUserId(),
          supervisorDisplayName);
    }

    supervisorAddedEmailNotificationService.notifySupervisorAdded(
        supervisor.getSession() != null ? supervisor.getSession().getUser() : null,
        supervisor.getSupervisorConsultant(),
        supervisor.getSession() != null ? supervisor.getSession().getId() : null,
        TenantContext.getCurrentTenantData(),
        accessToken);

    if (supervisor.getSession() != null
        && supervisor.getSupervisorConsultant() != null
        && supervisor.getSupervisorConsultant().getId() != null) {
      eventNotificationService.createSupervisorAssignedNotification(
          supervisor.getSession(), supervisor.getSupervisorConsultant().getId());
    }
  }

  /**
   * Remove a supervisor from a session.
   *
   * @param sessionId the session ID
   * @param supervisorId the supervisor ID
   * @return no content
   */
  @DeleteMapping("/{sessionId}/supervisors/{supervisorId}")
  public ResponseEntity<Void> removeSupervisor(
      @PathVariable @NotNull Long sessionId, @PathVariable @NotNull Long supervisorId) {
    log.info("Remove supervisor request: sessionId={}, supervisorId={}", sessionId, supervisorId);
    Consultant currentConsultant = userAccountService.retrieveValidatedConsultant();
    if (currentConsultant == null) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    String accessToken = authenticatedUser.getAccessToken();
    Optional<SessionSupervisor> supervisorToRemove =
        sessionSupervisorFacade.getSupervisors(sessionId).stream()
            .filter(item -> item.getId().equals(supervisorId))
            .findFirst();
    sessionSupervisorFacade.removeSupervisor(sessionId, supervisorId, currentConsultant);
    sessionService
        .getSession(sessionId)
        .ifPresent(
            session -> {
              // ADR-002 §2 / #1201: see fireSupervisorActivatedNotifications.
              String supervisorDisplayName =
                  supervisorToRemove
                      .map(SessionSupervisor::getSupervisorConsultant)
                      .map(consultantDisplayNameResolver::resolveClientDisplayName)
                      .orElse(null);
              if (session.getUser() != null && session.getUser().getUserId() != null) {
                eventNotificationService.createSupervisorRemovedNotification(
                    session, session.getUser().getUserId(), supervisorDisplayName);
              }
              supervisorToRemove.ifPresent(
                  item ->
                      supervisorAddedEmailNotificationService.notifySupervisorRemoved(
                          session.getUser(),
                          item.getSupervisorConsultant(),
                          session.getId(),
                          TenantContext.getCurrentTenantData(),
                          accessToken));
            });
    return ResponseEntity.noContent().build();
  }

  /**
   * ORISO-Frontend#2494 *6: replace one supervisor by another in one step ("Supervisor verwalten" →
   * "Wechseln"). The side room is kept, one notice goes into it, and the Admin log records one
   * swap. The advice seeker gets one notification, and only when {@code notifyClient} is not false.
   *
   * @param sessionId the session ID
   * @param supervisorId the active supervisor row being replaced
   * @param request the new supervisor, reason and the notify choice
   * @return the new supervisor
   */
  @PutMapping("/{sessionId}/supervisors/{supervisorId}")
  public ResponseEntity<SessionSupervisorResponseDTO> replaceSupervisor(
      @PathVariable @NotNull Long sessionId,
      @PathVariable @NotNull Long supervisorId,
      @Valid @RequestBody ReplaceSupervisorRequestDTO request) {
    log.info(
        "Replace supervisor request: sessionId={}, supervisorId={}, newSupervisorConsultantId={}",
        sessionId,
        supervisorId,
        request.getSupervisorConsultantId());
    Consultant currentConsultant = userAccountService.retrieveValidatedConsultant();
    if (currentConsultant == null) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
    var replacement =
        sessionSupervisorFacade.replaceSupervisor(
            sessionId,
            supervisorId,
            request.getSupervisorConsultantId(),
            currentConsultant,
            request.getReasonCode(),
            request.getNotes(),
            request.temporary);
    fireSupervisorReplacedNotifications(replacement, request.isNotifyClient());
    return ResponseEntity.ok(mapToDTO(replacement.added()));
  }

  public record ReturnAnswer(
      @NotNull @jakarta.validation.constraints.Pattern(regexp = "take_back|later|keep_permanent")
          String decision) {}

  @GetMapping("/supervision/returns")
  public ResponseEntity<java.util.List<SessionSupervisorFacade.PendingReturn>> pendingReturns() {
    var actor = userAccountService.retrieveValidatedConsultant();
    if (actor == null) return ResponseEntity.status(403).build();
    return ResponseEntity.ok(sessionSupervisorFacade.pendingReturns(actor));
  }

  @PutMapping("/{sessionId}/supervisors/{supervisorId}/return")
  public ResponseEntity<Void> answerReturn(
      @PathVariable("sessionId") Long sessionId,
      @PathVariable("supervisorId") Long supervisorId,
      @Valid @RequestBody ReturnAnswer answer) {
    var actor = userAccountService.retrieveValidatedConsultant();
    if (actor == null) return ResponseEntity.status(403).build();
    sessionSupervisorFacade
        .answerReturn(sessionId, supervisorId, actor, answer.decision())
        .ifPresent(
            replacement -> {
              fireSupervisorReplacedNotifications(replacement, false);
              var session = replacement.added().getSession();
              if (session.getConsultant() != null) {
                eventNotificationService.createSupervisorReplacedNotification(
                    session,
                    session.getConsultant().getId(),
                    consultantDisplayNameResolver.resolveInternalDisplayName(
                        replacement.replaced().getSupervisorConsultant()),
                    consultantDisplayNameResolver.resolveInternalDisplayName(actor));
              }
            });
    return ResponseEntity.noContent().build();
  }

  private void fireSupervisorReplacedNotifications(
      SessionSupervisorFacade.SupervisorReplacement replacement, boolean notifyClient) {
    String accessToken = authenticatedUser.getAccessToken();
    SessionSupervisor added = replacement.added();
    SessionSupervisor old = replacement.replaced();
    Session session = added.getSession();
    User client = session != null ? session.getUser() : null;
    TenantData tenant = TenantContext.getCurrentTenantData();

    if (notifyClient && client != null && client.getUserId() != null) {
      // ADR-002 §2 / #1201: addressed to the advice seeker, so public display names only, never
      // the login (ORISO-Frontend#2934).
      eventNotificationService.createSupervisorReplacedNotification(
          session,
          client.getUserId(),
          consultantDisplayNameResolver.resolveClientDisplayName(old.getSupervisorConsultant()),
          consultantDisplayNameResolver.resolveClientDisplayName(added.getSupervisorConsultant()));
    }
    Long sessionId = session != null ? session.getId() : null;
    // The supervisors are always told; the advice seeker gets at most the one "joined" mail.
    supervisorAddedEmailNotificationService.notifySupervisorRemoved(
        client, old.getSupervisorConsultant(), sessionId, tenant, accessToken, false);
    supervisorAddedEmailNotificationService.notifySupervisorAdded(
        client, added.getSupervisorConsultant(), sessionId, tenant, accessToken, notifyClient);
    if (session != null
        && added.getSupervisorConsultant() != null
        && added.getSupervisorConsultant().getId() != null) {
      eventNotificationService.createSupervisorAssignedNotification(
          session, added.getSupervisorConsultant().getId());
    }
  }

  /**
   * Get all active supervisors for a session.
   *
   * @param sessionId the session ID
   * @return list of supervisors
   */
  @GetMapping("/{sessionId}/supervisors")
  public ResponseEntity<List<SessionSupervisorResponseDTO>> getSupervisors(
      @PathVariable @NotNull Long sessionId) {
    log.info("Get supervisors request: sessionId={}", sessionId);
    Consultant currentConsultant = userAccountService.retrieveValidatedConsultant();
    if (currentConsultant == null) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
    List<SessionSupervisor> supervisors =
        sessionSupervisorFacade.getSupervisors(sessionId, currentConsultant);
    List<SessionSupervisorResponseDTO> response =
        supervisors.stream().map(this::mapToDTO).collect(Collectors.toList());
    return ResponseEntity.ok(response);
  }

  /**
   * The rooms of ended supervisions of a case, to be read only (ORISO-Frontend#2974). Never for the
   * advice seeker.
   */
  @GetMapping("/{sessionId}/supervisors/history")
  public ResponseEntity<List<SessionSupervisorFacade.EndedSupervisionRoom>> getSupervisionHistory(
      @PathVariable("sessionId") @NotNull Long sessionId) {
    Consultant currentConsultant = userAccountService.retrieveValidatedConsultant();
    if (currentConsultant == null) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
    return ResponseEntity.ok(
        sessionSupervisorFacade.getEndedSupervisionRooms(sessionId, currentConsultant));
  }

  /**
   * List the ADR-008 supervision reasons a client may choose from, mirroring how case-handover
   * serves its reasons. Static enum data — no session context needed.
   *
   * @return the reason list as {@link SupervisionReasonDTO}s
   */
  @GetMapping("/supervision/reasons")
  public ResponseEntity<List<SupervisionReasonDTO>> getSupervisionReasons() {
    List<SupervisionReasonDTO> reasons =
        Arrays.stream(SupervisionReason.values())
            .map(
                reason ->
                    new SupervisionReasonDTO(
                        reason.name(), reason.getLabelKey(), reason.isClientConsentRequired()))
            .collect(Collectors.toList());
    return ResponseEntity.ok(reasons);
  }

  private SessionSupervisorResponseDTO mapToDTO(SessionSupervisor supervisor) {
    SessionSupervisorResponseDTO dto = new SessionSupervisorResponseDTO();
    dto.setId(supervisor.getId());
    dto.setSessionId(supervisor.getSession().getId());
    dto.setSupervisorConsultantId(supervisor.getSupervisorConsultant().getId());
    dto.setSupervisorUsername(supervisor.getSupervisorConsultant().getUsername());
    String supervisorMatrixUserId = supervisor.getSupervisorConsultant().getMatrixUserId();
    dto.setSupervisorMatrixUserId(
        supervisorMatrixUserId == null || supervisorMatrixUserId.isBlank()
            ? null
            : supervisorMatrixUserId);
    dto.setAddedByConsultantId(
        supervisor.getAddedByConsultant() == null
            ? null
            : supervisor.getAddedByConsultant().getId());
    dto.setAddedDate(supervisor.getAddedDate());
    dto.setMatrixRoomId(supervisor.getMatrixRoomId());
    // Expose the decoded, human-readable justification as `notes` — never the raw stored value,
    // which is JSON for rows written since ADR-008. Legacy free-text notes decode to themselves
    // (null reason, NOT_REQUIRED consent), so existing clients see unchanged output.
    SupervisionNotes.Payload payload = SupervisionNotes.decode(supervisor.getNotes());
    dto.setNotes(payload.justification);
    dto.setReasonCode(payload.reasonCode);
    dto.setJustification(payload.justification);
    dto.setConsent(payload.consent);
    return dto;
  }

  /** Request DTO for replacing a supervisor (#2494 *6). */
  public static class ReplaceSupervisorRequestDTO extends AddSupervisorRequestDTO {
    public boolean temporary;

    /** Whether the advice seeker is told; absent means yes. */
    private Boolean notifyClient;

    public boolean isNotifyClient() {
      return !Boolean.FALSE.equals(notifyClient);
    }

    public void setNotifyClient(Boolean notifyClient) {
      this.notifyClient = notifyClient;
    }
  }

  public static class AddSupervisorRequestDTO {
    @NotNull private String supervisorConsultantId;

    /**
     * ADR-008 item 4 (DRAFT): optional supervision reason code (e.g. {@code SAFEGUARDING_U25}).
     * Intentionally OPTIONAL — the current supervisor modal does not send one yet, so requiring it
     * would 400 add-supervisor in the running app. Validated by the facade only when present. The
     * productionised version makes this required once the paired FE reason-picker ships.
     */
    private String reasonCode;

    /**
     * The justification for adding the supervisor (free text). This is the human-readable reason;
     * it is required by the facade only on the explicit path (when a {@link #reasonCode} is sent).
     */
    private String notes;

    public String getSupervisorConsultantId() {
      return supervisorConsultantId;
    }

    public void setSupervisorConsultantId(String supervisorConsultantId) {
      this.supervisorConsultantId = supervisorConsultantId;
    }

    public String getReasonCode() {
      return reasonCode;
    }

    public void setReasonCode(String reasonCode) {
      this.reasonCode = reasonCode;
    }

    public String getNotes() {
      return notes;
    }

    public void setNotes(String notes) {
      this.notes = notes;
    }
  }

  /** Request DTO for the client's supervision opt-out toggle (grill 2026-07-13). */
  public static class SupervisionOptOutDTO {
    /** True to opt out of supervision for this session, false to allow it again. */
    @NotNull private Boolean optedOut;

    public boolean isOptedOut() {
      return Boolean.TRUE.equals(optedOut);
    }

    public void setOptedOut(Boolean optedOut) {
      this.optedOut = optedOut;
    }
  }

  /** Response DTO for an ADR-008 supervision reason option. */
  public static class SupervisionReasonDTO {
    private String code;
    private String labelKey;
    private boolean clientConsentRequired;

    public SupervisionReasonDTO() {}

    public SupervisionReasonDTO(String code, String labelKey, boolean clientConsentRequired) {
      this.code = code;
      this.labelKey = labelKey;
      this.clientConsentRequired = clientConsentRequired;
    }

    public String getCode() {
      return code;
    }

    public void setCode(String code) {
      this.code = code;
    }

    public String getLabelKey() {
      return labelKey;
    }

    public void setLabelKey(String labelKey) {
      this.labelKey = labelKey;
    }

    public boolean isClientConsentRequired() {
      return clientConsentRequired;
    }

    public void setClientConsentRequired(boolean clientConsentRequired) {
      this.clientConsentRequired = clientConsentRequired;
    }
  }

  /** Response DTO for supervisor information. */
  public static class SessionSupervisorResponseDTO {
    private Long id;
    private Long sessionId;
    private String supervisorConsultantId;
    private String supervisorUsername;
    private String supervisorMatrixUserId;
    private String addedByConsultantId;
    private java.time.LocalDateTime addedDate;
    private String matrixRoomId;
    private String notes;
    // ADR-008 item 4 (DRAFT): decoded structured fields from the stored note.
    private String reasonCode;
    private String justification;
    private String consent;

    public Long getId() {
      return id;
    }

    public void setId(Long id) {
      this.id = id;
    }

    public Long getSessionId() {
      return sessionId;
    }

    public void setSessionId(Long sessionId) {
      this.sessionId = sessionId;
    }

    public String getSupervisorConsultantId() {
      return supervisorConsultantId;
    }

    public void setSupervisorConsultantId(String supervisorConsultantId) {
      this.supervisorConsultantId = supervisorConsultantId;
    }

    public String getSupervisorUsername() {
      return supervisorUsername;
    }

    public void setSupervisorUsername(String supervisorUsername) {
      this.supervisorUsername = supervisorUsername;
    }

    public String getSupervisorMatrixUserId() {
      return supervisorMatrixUserId;
    }

    public void setSupervisorMatrixUserId(String supervisorMatrixUserId) {
      this.supervisorMatrixUserId = supervisorMatrixUserId;
    }

    public String getAddedByConsultantId() {
      return addedByConsultantId;
    }

    public void setAddedByConsultantId(String addedByConsultantId) {
      this.addedByConsultantId = addedByConsultantId;
    }

    public java.time.LocalDateTime getAddedDate() {
      return addedDate;
    }

    public void setAddedDate(java.time.LocalDateTime addedDate) {
      this.addedDate = addedDate;
    }

    public String getMatrixRoomId() {
      return matrixRoomId;
    }

    public void setMatrixRoomId(String matrixRoomId) {
      this.matrixRoomId = matrixRoomId;
    }

    public String getNotes() {
      return notes;
    }

    public void setNotes(String notes) {
      this.notes = notes;
    }

    public String getReasonCode() {
      return reasonCode;
    }

    public void setReasonCode(String reasonCode) {
      this.reasonCode = reasonCode;
    }

    public String getJustification() {
      return justification;
    }

    public void setJustification(String justification) {
      this.justification = justification;
    }

    public String getConsent() {
      return consent;
    }

    public void setConsent(String consent) {
      this.consent = consent;
    }
  }
}
