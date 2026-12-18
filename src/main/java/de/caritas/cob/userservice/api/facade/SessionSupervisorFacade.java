package de.caritas.cob.userservice.api.facade;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixInviteRateLimitedException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixInviteUserException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.IdentityClient;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.service.CaseHandoverMatrixRepairService;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.consultant.ConsultantChatIdentityService;
import de.caritas.cob.userservice.api.service.conversationfeature.ConversationFeature;
import de.caritas.cob.userservice.api.service.conversationfeature.ConversationFeatureGate;
import de.caritas.cob.userservice.api.service.matrix.SupervisionActiveNotice;
import de.caritas.cob.userservice.api.service.session.AnonymousSessionRegistration;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.supervision.SupervisionConsent;
import de.caritas.cob.userservice.api.supervision.SupervisionNotes;
import de.caritas.cob.userservice.api.supervision.SupervisionReason;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Facade for managing session supervisors. Handles adding/removing supervisors and Matrix room
 * operations.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SessionSupervisorFacade {

  private final @NonNull SessionSupervisorRepository sessionSupervisorRepository;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull PlatformTransactionManager transactions;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull ConsultantAgencyRepository consultantAgencyRepository;
  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull UserAccountService userAccountService;
  private final @NonNull IdentityClient identityClient;
  private final @NonNull MembersOnlyChatAccess membersOnlyChatAccess;
  private final @NonNull CaseHandoverMatrixRepairService matrixRepairService;
  private final @NonNull ConversationFeatureGate conversationFeatureGate;

  /**
   * ORISO-Frontend#1315 (ADR-008 addendum 2026-09-05): standing supervision is not offered as an
   * opt-out in the app, so the advice seeker is told in her room instead — once per session,
   * best-effort. (The legacy opt-out endpoint below stays until the supervision epic removes it.)
   */
  private final @NonNull SupervisionActiveNotice supervisionActiveNotice;

  /**
   * ADR-008 item 4: the current request's authenticated user, used to check the Berater-Admin
   * (agency-admin) role. Frank confirmed (2026-07-04) that attaching/detaching a supervisor is
   * exactly the counsellor-admin's role, configured in the Admin board. Injected the same way
   * {@code AssignSessionFacade} does (a request-scoped proxy resolved per request), so it boots
   * fine.
   */
  private final @NonNull AuthenticatedUser authenticatedUser;

  /**
   * ADR-008 item 4: when true, only the assigned consultant and agency admins may add/remove
   * supervisors (a plain same-agency consultant is denied). This is the server side of the
   * agency-admin ("Berater-Admin") Admin-board policy Frank described. Defaults false → assigned OR
   * same agency (current behaviour), so runtime is unchanged until an agency admin turns it on.
   * Field-injected (not a constructor arg) so existing @RequiredArgsConstructor callers and unit
   * tests are unaffected; tests set it via ReflectionTestUtils.
   */
  @Value("${supervision.restrict-add-to-assigned-consultant:false}")
  private boolean restrictAddToAssignedConsultant;

  private static final int SUPERVISOR_POWER_LEVEL = 10; // Read-only observer level

  /**
   * The recorded justification for an auto-attached standing supervisor. addSupervisor requires a
   * non-blank justification whenever a reason is supplied; for the standing assignment the reason
   * IS the justification — the agency admin's configuration, not a per-case decision.
   */
  private static final String STANDING_SUPERVISION_JUSTIFICATION =
      "Standing supervision assignment (agency-admin configured)";

  /**
   * Add a supervisor to a session. The supervisor must be from the same agency as the session.
   *
   * <p>{@code reasonCode} + {@code notes} (the justification) are recorded together in the existing
   * {@code notes} column via {@link SupervisionNotes}. {@code reasonCode} is OPTIONAL and fully
   * backward-compatible: when a caller supplies one it is validated; when it is absent/blank the
   * legacy path applies (reason null, justification stored as-is) so the running frontend — which
   * does not yet send a reason — keeps working. Per-reason consent state was retired by the grill
   * 2026-07-13 opt-out model, so every add is recorded NOT_REQUIRED and supervision proceeds unless
   * the client has opted out (see {@link #setSupervisionOptedOut}).
   *
   * @param sessionId the session ID
   * @param supervisorConsultantId the consultant ID to add as supervisor
   * @param addedByConsultant the consultant adding the supervisor
   * @param reasonCode optional ADR-008 supervision reason code (validated when present)
   * @param notes the justification for supervision (required only when a reasonCode is supplied)
   * @return the created SessionSupervisor
   */
  @Transactional
  public SessionSupervisor addSupervisor(
      Long sessionId,
      String supervisorConsultantId,
      Consultant addedByConsultant,
      String reasonCode,
      String notes) {
    // Serialize first adds even when there is no supervisor row to lock yet.
    sessionRepository.lockById(sessionId);
    AddPlan plan =
        prepareAdd(sessionId, supervisorConsultantId, addedByConsultant, reasonCode, notes, false);
    if (sessionSupervisorRepository.countBySessionIdAndIsActiveTrue(sessionId) > 0) {
      conversationFeatureGate.require(ConversationFeature.MULTIPLE_SUPERVISORS, plan.session());
    }
    return provisionAndSave(plan, addedByConsultant, addedByConsultant, null, null);
  }

  /** What an add needs once every check has passed. */
  private record AddPlan(
      Session session,
      Consultant supervisorConsultant,
      String encodedNotes,
      String matrixRoomId,
      String supervisorMatrixUserId) {}

  /**
   * Every check of an add, and nothing that changes state: a swap runs it for the new supervisor
   * before the old one is touched, so a refused candidate leaves the case as it was.
   */
  private AddPlan prepareAdd(
      Long sessionId,
      String supervisorConsultantId,
      Consultant addedByConsultant,
      String reasonCode,
      String notes,
      boolean authorizedReturn) {
    // Resolve the reason. reasonCode is optional; the app's current supervisor modal does not send
    // one yet, so a missing reason must NOT 400 (legacy path). A reason that is PRESENT but unknown
    // is a client error.
    boolean reasonSupplied = reasonCode != null && !reasonCode.isBlank();
    SupervisionReason reason = null;
    if (reasonSupplied) {
      reason =
          SupervisionReason.fromCode(reasonCode)
              .orElseThrow(() -> new BadRequestException("A valid supervision reason is required"));
      // On the explicit (with-reason) path the justification must be present.
      if (notes == null || notes.isBlank()) {
        throw new BadRequestException("A supervision justification is required");
      }
    }
    // Consent model (grill 2026-07-13): per-reason consent state was retired in favour of the
    // client opt-out. Every add records NOT_REQUIRED; the reason + justification are still stored.
    String encodedNotes = SupervisionNotes.encode(reason, notes, SupervisionConsent.NOT_REQUIRED);

    // Get session
    Session session =
        sessionRepository
            .findById(sessionId)
            .orElseThrow(() -> new NotFoundException("Session not found: " + sessionId));

    // A members-only chat is managed by its participants alone: neither the assigned consultant,
    // nor a colleague of the centre, nor an agency admin who is not in it. Asked first, so that a
    // counsellor outside the chat is told the same thing whatever else is true of the session.
    membersOnlyChatAccess.requireAccess(session, addedByConsultant);

    if (isAnonymousForSupervision(session)) {
      throw new BadRequestException("Anonymous sessions do not support supervision");
    }

    // Client opt-out gate (grill 2026-07-13): the ratsuchende can switch supervision off for their
    // case; while it is off no supervisor may be attached and no Matrix access is provisioned.
    if (Boolean.TRUE.equals(session.getSupervisionOptedOut())) {
      throw new BadRequestException("The client has opted out of supervision for this session");
    }

    // Verify addedByConsultant has permission (must be assigned consultant or from
    // same agency)
    log.info(
        "Checking permission for consultant {} to add supervisor to session {} (agencyId: {})",
        addedByConsultant.getId(),
        sessionId,
        session.getAgencyId());
    if (!authorizedReturn && !hasPermissionToManageSupervisors(session, addedByConsultant)) {
      log.warn(
          "Permission denied: Consultant {} does not have permission to add supervisors to session {}",
          addedByConsultant.getId(),
          sessionId);
      throw new ForbiddenException(
          "Consultant does not have permission to add supervisors to this session");
    }
    log.info(
        "Permission granted for consultant {} to add supervisor to session {}",
        addedByConsultant.getId(),
        sessionId);

    // An admin who switched supervision off for the Träger or Beratungsstelle (#1564): the app
    // hides the button, this is the server refusing it. After the permission check, so a person
    // without access learns nothing about the settings.
    conversationFeatureGate.require(ConversationFeature.SUPERVISION, session);

    // Get supervisor consultant
    Consultant supervisorConsultant =
        consultantRepository
            .findById(supervisorConsultantId)
            .orElseThrow(
                () ->
                    new NotFoundException(
                        "Supervisor consultant not found: " + supervisorConsultantId));

    // Verify supervisor has supervisor permission (checked via database field)
    if (!supervisorConsultant.isSupervisor()) {
      log.warn(
          "Consultant {} does not have supervisor permission (is_supervisor = false)",
          supervisorConsultantId);
      throw new BadRequestException(
          "Consultant does not have permission to be a supervisor. Only consultants with supervisor permission can be added as supervisors.");
    }

    // Verify supervisor is from same agency
    if (!areFromSameAgency(session, supervisorConsultant)) {
      throw new BadRequestException("Supervisor must be from the same agency as the session");
    }

    // Check if already supervising
    Optional<SessionSupervisor> existing =
        sessionSupervisorRepository.findBySessionIdAndSupervisorConsultantIdAndIsActiveTrue(
            sessionId, supervisorConsultantId);
    if (existing.isPresent()) {
      throw new BadRequestException("Consultant is already supervising this session");
    }

    // Get Matrix room ID
    String matrixRoomId = session.getMatrixRoomId();
    if (matrixRoomId == null || matrixRoomId.isEmpty()) {
      throw new BadRequestException("Session does not have a Matrix room");
    }

    // A members-only room holds exactly the selected colleagues. Supervision would add a reader
    // who was not selected, so only one of its participants may be attached.
    membersOnlyChatAccess.requireAccess(session, supervisorConsultant);

    // Get supervisor's Matrix user ID
    String supervisorMatrixUserId = supervisorConsultant.getMatrixUserId();
    if (!ConsultantChatIdentityService.hasChatIdentity(supervisorConsultant)) {
      throw new BadRequestException(
          ConsultantChatIdentityService.missingChatIdentityMessage(
              "Supervisor consultant", supervisorConsultant.getId()));
    }

    if (!ConsultantChatIdentityService.hasChatIdentity(addedByConsultant)) {
      throw new InternalServerErrorException(
          ConsultantChatIdentityService.missingChatIdentityMessage(
              "Consultant adding the supervisor", addedByConsultant.getId()));
    }
    return new AddPlan(
        session, supervisorConsultant, encodedNotes, matrixRoomId, supervisorMatrixUserId);
  }

  /**
   * Provisions Matrix access for a checked add and stores the active row.
   *
   * @param preferredSideRoomId the side room to keep (a swap keeps the case's one); null reuses an
   *     active supervisor's side room or creates one
   * @param replacesId the row this one replaces in a swap; null for a plain add
   */
  private SessionSupervisor provisionAndSave(
      AddPlan plan,
      Consultant addedByConsultant,
      Consultant operator,
      String preferredSideRoomId,
      Long replacesId) {
    Session session = plan.session();
    Long sessionId = session.getId();
    Consultant supervisorConsultant = plan.supervisorConsultant();
    String encodedNotes = plan.encodedNotes();
    String matrixRoomId = plan.matrixRoomId();
    String supervisorMatrixUserId = plan.supervisorMatrixUserId();

    SessionSupervisor.SessionSupervisorBuilder builder =
        SessionSupervisor.builder()
            .session(session)
            .supervisorConsultant(supervisorConsultant)
            .addedByConsultant(addedByConsultant)
            .addedDate(LocalDateTime.now())
            .replacesSessionSupervisorId(replacesId)
            .notes(encodedNotes);

    // Consent model (grill 2026-07-13, supersedes the ADR-008 item-4 per-reason PENDING gate):
    // supervision proceeds by default for every reason; the ratsuchende's opt-out is the only
    // gate (checked above). So there is no PENDING park — every add provisions Matrix access
    // immediately.
    // A removal queued earlier must not kick the supervisor who is authorised again from now on.
    matrixRepairService.cancelPendingRemovals(sessionId, supervisorMatrixUserId);
    ProvisionedRooms rooms =
        provisionSupervisorRooms(
            session,
            operator,
            supervisorConsultant,
            supervisorMatrixUserId,
            matrixRoomId,
            preferredSideRoomId);
    SessionSupervisor saved =
        sessionSupervisorRepository.save(
            builder.isActive(true).matrixRoomId(rooms.sideRoomId()).build());
    if (rooms.clientRoomInviteDeferred()) {
      // ORISO-Frontend#2386: Synapse rate-limited the client-room invite. Queue it with the active
      // supervision row (same transaction when there is one), so the repair worker can neither see
      // the task before the row nor lose it if a later step fails.
      matrixRepairService.enqueueSupervisorObservation(
          matrixRoomId, supervisorMatrixUserId, sessionId, operator.getMatrixUserId());
    }
    log.info(
        "Added supervisor {} to session {} by consultant {}",
        supervisorConsultant.getUsername(),
        sessionId,
        addedByConsultant.getUsername());
    return saved;
  }

  /**
   * Give the supervisor Matrix access: (re)use the ADR-008 side room, invite them into the client
   * room as a read-only observer, set their power level, and join them. Extracted so it can run
   * either immediately (no-consent path) or deferred, after the client approves consent.
   *
   * @return the supervision side room id the supervisor was placed in
   */
  /** The side room the supervisor was placed in, and whether the client-room invite is deferred. */
  private record ProvisionedRooms(String sideRoomId, boolean clientRoomInviteDeferred) {}

  private ProvisionedRooms provisionSupervisorRooms(
      Session session,
      Consultant addedByConsultant,
      Consultant supervisorConsultant,
      String supervisorMatrixUserId,
      String matrixRoomId,
      String preferredSideRoomId) {
    String consultantToken =
        matrixSynapseService.loginAsUserAccessToken(addedByConsultant.getMatrixUserId());
    if (consultantToken == null) {
      throw new InternalServerErrorException("Failed to create consultant Matrix token");
    }

    // ADR-008: provision (or reuse) a SEPARATE supervision side room that the client is NEVER
    // invited to. Supervisor↔counsellor feedback and coordinator↔peer asides live here, so they
    // are never delivered to the client's Matrix device. Do this BEFORE touching the client room
    // so a failure leaves no half state. The supervisor still joins the client room read-only
    // (below) for observation — only their feedback moves out.
    String sideRoomId =
        ensureSupervisionSideRoom(
            session,
            addedByConsultant,
            supervisorConsultant,
            supervisorMatrixUserId,
            consultantToken,
            preferredSideRoomId);

    // Invite supervisor to the CLIENT room as a read-only observer.
    boolean invited =
        inviteSupervisorToClientRoom(
            matrixRoomId, supervisorMatrixUserId, consultantToken, supervisorConsultant, session);
    if (!invited) {
      // ORISO-Frontend#2386: Synapse rate-limited the invite (typically for minutes after the
      // agency holding room invited every counsellor). The side room already works; the caller
      // queues the client-room invite once the supervision row is committed.
      return new ProvisionedRooms(sideRoomId, true);
    }

    // Set supervisor power level to 10 (read-only observer)
    boolean powerLevelSet =
        matrixSynapseService.setUserPowerLevel(
            matrixRoomId, supervisorMatrixUserId, SUPERVISOR_POWER_LEVEL, consultantToken);
    if (!powerLevelSet) {
      log.warn(
          "Failed to set power level for supervisor {} in room {}, but continuing",
          supervisorConsultant.getUsername(),
          matrixRoomId);
    } else {
      log.info(
          "Set supervisor {} power level to {} in room {}",
          supervisorConsultant.getUsername(),
          SUPERVISOR_POWER_LEVEL,
          matrixRoomId);
    }

    String supervisorToken = matrixSynapseService.loginAsUserAccessToken(supervisorMatrixUserId);
    if (supervisorToken != null) {
      boolean joined = matrixSynapseService.joinRoom(matrixRoomId, supervisorToken);
      if (joined) {
        log.info(
            "Supervisor {} successfully joined Matrix room {}",
            supervisorConsultant.getUsername(),
            matrixRoomId);
      }
    }
    return new ProvisionedRooms(sideRoomId, false);
  }

  /** The outcome of a swap: the new active row and the row it replaced. */
  public record SupervisorReplacement(SessionSupervisor added, SessionSupervisor replaced) {}

  /**
   * ORISO-Frontend#2494 *6: replace one supervisor of a session by another in one step.
   *
   * <p>The new supervisor is checked first (the same checks as an add), so a refused candidate
   * leaves the case unchanged. Then the old supervisor leaves both rooms, the new one joins the
   * SAME side room (the counsellor keeps the conversation), the new row records which row it
   * replaced and the old row who removed it, and one system notice is posted into the side room.
   * The old supervisor has left by then and the client is never in that room, so only the
   * counsellor and the new supervisor read it. The client room gets nothing.
   *
   * @param sessionId the session
   * @param supervisorId the active supervisor row to replace
   * @param newSupervisorConsultantId the consultant who supervises from now on
   * @param actor the counsellor making the change
   * @param reasonCode optional ADR-008 reason code
   * @param notes the justification
   * @return the new and the replaced row
   */
  @Transactional
  public SupervisorReplacement replaceSupervisor(
      Long sessionId,
      Long supervisorId,
      String newSupervisorConsultantId,
      Consultant actor,
      String reasonCode,
      String notes) {
    return replaceSupervisor(
        sessionId, supervisorId, newSupervisorConsultantId, actor, reasonCode, notes, false);
  }

  @Transactional
  public SupervisorReplacement replaceSupervisor(
      Long sessionId,
      Long supervisorId,
      String newSupervisorConsultantId,
      Consultant actor,
      String reasonCode,
      String notes,
      boolean temporary) {
    sessionRepository.lockById(sessionId);
    return swap(
        sessionId,
        supervisorId,
        newSupervisorConsultantId,
        actor,
        reasonCode,
        notes,
        temporary,
        false);
  }

  public record PendingReturn(Long id, Long sessionId, String standInName) {}

  @Transactional(readOnly = true)
  public List<PendingReturn> pendingReturns(Consultant actor) {
    var rows = sessionSupervisorRepository.pendingReturns(actor.getId());
    if (rows.isEmpty()) return List.of();
    return rows.stream()
        .filter(returnEligibility(actor))
        .map(
            row ->
                new PendingReturn(
                    row.getId(),
                    row.getSession().getId(),
                    // Display name only, never the login (ORISO-Frontend#2951 / #2934).
                    displayNames.resolveColleagueDisplayName(row.getSupervisorConsultant())))
        .toList();
  }

  // Resolve current privileges once per list, and again under the case lock on every answer.
  private java.util.function.Predicate<SessionSupervisor> returnEligibility(Consultant actor) {
    var current =
        consultantRepository
            .findById(actor.getId())
            .filter(person -> person.isSupervisor() && person.getDeleteDate() == null);
    if (current.isEmpty()) return row -> false;
    var agencyIds =
        consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull(actor.getId()).stream()
            .map(ConsultantAgency::getAgencyId)
            .collect(java.util.stream.Collectors.toSet());
    // Legacy rows with no tenant belong to tenant one (Session's tenant filter).
    Long tenant = java.util.Objects.requireNonNullElse(current.get().getTenantId(), 1L);
    return row -> {
      Session session = row.getSession();
      return row.isTemporary()
          && Boolean.TRUE.equals(row.getIsActive())
          && session.getDeleteDate() == null
          && (session.getStatus() == Session.SessionStatus.IN_PROGRESS
              || session.getStatus() == Session.SessionStatus.NEW
              || session.getStatus() == Session.SessionStatus.INITIAL)
          && tenant.equals(java.util.Objects.requireNonNullElse(session.getTenantId(), 1L))
          && session.getAgencyId() != null
          && agencyIds.contains(session.getAgencyId())
          && !membersOnlyChatAccess.excludes(session, actor);
    };
  }

  @Transactional
  public Optional<SupervisorReplacement> answerReturn(
      Long sessionId, Long id, Consultant actor, String decision) {
    sessionRepository.lockById(sessionId);
    var cover =
        sessionSupervisorRepository
            .findByIdForUpdate(id)
            .filter(
                row ->
                    sessionId.equals(row.getSession().getId())
                        && row.isTemporary()
                        && Boolean.TRUE.equals(row.getIsActive())
                        && row.getReplacesSessionSupervisorId() != null)
            .orElseThrow(() -> new NotFoundException("No pending return"));
    var original =
        sessionSupervisorRepository
            .findById(cover.getReplacesSessionSupervisorId())
            .filter(
                row ->
                    sessionId.equals(row.getSession().getId())
                        && Boolean.FALSE.equals(row.getIsActive())
                        && !row.isTemporary()
                        && actor.getId().equals(row.getSupervisorConsultant().getId()))
            .orElseThrow(() -> new NotFoundException("No pending return"));
    if (!returnEligibility(actor).test(cover)) {
      throw new NotFoundException("No pending return");
    }
    if ("later".equals(decision)) return Optional.empty();
    if ("keep_permanent".equals(decision)) {
      cover.setTemporary(false);
      return Optional.empty();
    }
    if (!"take_back".equals(decision)) throw new BadRequestException("Invalid return decision");
    var previous = SupervisionNotes.decode(original.getNotes());
    return Optional.of(
        swap(
            sessionId,
            id,
            actor.getId(),
            actor,
            previous.reasonCode,
            previous.justification,
            false,
            true));
  }

  private SupervisorReplacement swap(
      Long sessionId,
      Long supervisorId,
      String newSupervisorConsultantId,
      Consultant actor,
      String reasonCode,
      String notes,
      boolean temporary,
      boolean authorizedReturn) {
    // Permission, feature gate and every add check first (#2494 *6): a caller who may not manage
    // this session's supervisors learns nothing about its supervisor rows, and a refused
    // candidate leaves everything unchanged.
    AddPlan plan =
        prepareAdd(
            sessionId, newSupervisorConsultantId, actor, reasonCode, notes, authorizedReturn);
    Session session = plan.session();

    SessionSupervisor old =
        sessionSupervisorRepository
            .findByIdForUpdate(supervisorId)
            .filter(row -> row.getSession() != null && sessionId.equals(row.getSession().getId()))
            .orElseThrow(() -> new NotFoundException("Supervisor not found: " + supervisorId));
    if (!Boolean.TRUE.equals(old.getIsActive())) {
      throw new BadRequestException("Supervisor is already removed");
    }
    if (old.isTemporary() && !authorizedReturn) {
      throw new BadRequestException(
          "The original supervisor must resolve the pending return before another swap");
    }
    if (old.getSupervisorConsultant() != null
        && newSupervisorConsultantId != null
        && newSupervisorConsultantId.equals(old.getSupervisorConsultant().getId())) {
      throw new BadRequestException("The new supervisor is the current supervisor");
    }

    String clientRoomId = session.getMatrixRoomId();
    String sideRoomId = old.getMatrixRoomId();
    if (sideRoomId != null && sideRoomId.equals(clientRoomId)) {
      // Pre-ADR-008 rows stored the client room here; that is never a side room to keep.
      sideRoomId = null;
    }

    // The successor first (#2494 *6): if provisioning fails, the transaction rolls back and the
    // old supervisor still has both rooms; Matrix kicks could not be undone.
    // On return the actor was removed from both rooms and cannot invite herself.
    // Use the assigned counsellor for room operations while recording the actual decision-maker.
    Consultant operator = authorizedReturn ? session.getConsultant() : actor;
    if (!ConsultantChatIdentityService.hasChatIdentity(operator)
        || operator.getDeleteDate() != null) {
      throw new BadRequestException(
          "An assigned counsellor with a chat identity is required to restore room access");
    }
    SessionSupervisor added = provisionAndSave(plan, actor, operator, sideRoomId, old.getId());
    added.setTemporary(temporary);

    String oldMatrixUserId =
        old.getSupervisorConsultant() != null
            ? old.getSupervisorConsultant().getMatrixUserId()
            : null;
    if (oldMatrixUserId != null && !oldMatrixUserId.isEmpty()) {
      List<String> operators = kickOperatorsOf(session, actor);
      removeFromRoomOrQueue(sideRoomId, oldMatrixUserId, operators, old, "supervision side");
      removeFromRoomOrQueue(observedRoomOf(session), oldMatrixUserId, operators, old, "client");
    }
    old.setIsActive(false);
    old.setRemovedDate(LocalDateTime.now());
    old.setRemovedByConsultantId(actor.getId());
    sessionSupervisorRepository.save(old);

    postReplacedNotice(added, old, actor, notes);
    log.info(
        "Replaced supervisor {} by {} on session {} by consultant {}",
        old.getSupervisorConsultant() != null ? old.getSupervisorConsultant().getUsername() : null,
        plan.supervisorConsultant().getUsername(),
        sessionId,
        actor.getUsername());
    return new SupervisorReplacement(added, old);
  }

  /** Type of the side-room notice; the web client words it (supervisorReplacedNotice.ts). */
  public static final String SUPERVISOR_REPLACED_TYPE = "SUPERVISOR_REPLACED";

  private static final com.fasterxml.jackson.databind.ObjectMapper NOTICE_JSON =
      new com.fasterxml.jackson.databind.ObjectMapper();

  /** Colleague-facing names (#996): internal display name, public one, then the username. */
  private final ConsultantDisplayNameResolver displayNames = new ConsultantDisplayNameResolver();

  /**
   * One system notice in the side room, posted as the counsellor. Best effort: the swap stands
   * whether or not Matrix accepts the event, and a failure is logged.
   */
  private void postReplacedNotice(
      SessionSupervisor added, SessionSupervisor old, Consultant actor, String notes) {
    String roomId = added.getMatrixRoomId();
    if (roomId == null || roomId.isEmpty()) {
      return;
    }
    try {
      String body =
          buildReplacedNoticeBody(
              displayNames.resolveInternalDisplayName(old.getSupervisorConsultant()),
              displayNames.resolveInternalDisplayName(added.getSupervisorConsultant()),
              notes);
      String token = matrixSynapseService.loginAsUserAccessToken(actor.getMatrixUserId());
      if (body == null || token == null) {
        log.warn("Supervisor-replaced notice skipped for session {}", added.getSession().getId());
        return;
      }
      var response = matrixSynapseService.sendMessage(roomId, body, token);
      if (response != null && response.containsKey("error")) {
        log.warn(
            "Supervisor-replaced notice for session {} failed: {}",
            added.getSession().getId(),
            response.get("error"));
      }
    } catch (RuntimeException e) {
      log.warn("Supervisor-replaced notice for session {} failed", added.getSession().getId(), e);
    }
  }

  /**
   * The notice carries the names and the reason; title and description are a German fallback for
   * previews and older clients, the app words the notice in the reader's language.
   */
  static String buildReplacedNoticeBody(String previousName, String newName, String reason) {
    if (previousName == null || newName == null) {
      return null;
    }
    var payload = new java.util.LinkedHashMap<String, String>();
    payload.put("type", SUPERVISOR_REPLACED_TYPE);
    payload.put("previousName", previousName);
    payload.put("newName", newName);
    if (reason != null && !reason.isBlank()) {
      payload.put("reason", reason.trim());
    }
    payload.put("title", "Supervision gewechselt");
    payload.put(
        "description",
        newName + " supervidiert diesen Chat jetzt anstelle von " + previousName + ".");
    try {
      return "[SYSTEM_NOTIFICATION]" + NOTICE_JSON.writeValueAsString(payload);
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      return null;
    }
  }

  /**
   * Remove a supervisor from a session.
   *
   * @param sessionId the session ID
   * @param supervisorId the supervisor ID to remove
   * @param removedByConsultant the consultant removing the supervisor
   */
  @Transactional
  public void removeSupervisor(Long sessionId, Long supervisorId, Consultant removedByConsultant) {
    // Get session
    Session session =
        sessionRepository
            .findById(sessionId)
            .orElseThrow(() -> new NotFoundException("Session not found: " + sessionId));

    membersOnlyChatAccess.requireAccess(session, removedByConsultant);

    // Verify removedByConsultant has permission
    if (!hasPermissionToManageSupervisors(session, removedByConsultant)) {
      throw new ForbiddenException(
          "Consultant does not have permission to remove supervisors from this session");
    }

    // Get supervisor
    SessionSupervisor supervisor =
        sessionSupervisorRepository
            .findById(supervisorId)
            .orElseThrow(() -> new NotFoundException("Supervisor not found: " + supervisorId));

    if (!supervisor.getSession().getId().equals(sessionId)) {
      throw new BadRequestException("Supervisor does not belong to this session");
    }

    if (!supervisor.getIsActive()) {
      throw new BadRequestException("Supervisor is already removed");
    }

    // Remove the supervisor from BOTH rooms: the supervision side room (stored in
    // supervisor.matrixRoomId, ADR-008) and the client room they observed
    // (session.matrixRoomId). In a members-only chat the main room is the chat itself and the
    // supervisor is a selected participant: only the side room is left there.
    String sideRoomId = supervisor.getMatrixRoomId();
    String clientRoomId = observedRoomOf(session);
    String supervisorMatrixUserId = supervisor.getSupervisorConsultant().getMatrixUserId();
    if (supervisorMatrixUserId != null && !supervisorMatrixUserId.isEmpty()) {
      // Whoever asks, the kick must come from an account that has the power for it. In a private
      // room an ordinary participant has none; the chat's creator has.
      List<String> operators = kickOperatorsOf(session, removedByConsultant);
      removeFromRoomOrQueue(
          sideRoomId, supervisorMatrixUserId, operators, supervisor, "supervision side");
      removeFromRoomOrQueue(clientRoomId, supervisorMatrixUserId, operators, supervisor, "client");
    }

    // Deactivate supervisor
    supervisor.setIsActive(false);
    supervisor.setRemovedDate(LocalDateTime.now());
    supervisor.setRemovedByConsultantId(removedByConsultant.getId());
    sessionSupervisorRepository.save(supervisor);

    log.info(
        "Removed supervisor {} from session {} by consultant {}",
        supervisor.getSupervisorConsultant().getUsername(),
        sessionId,
        removedByConsultant.getUsername());
  }

  /**
   * #1117: takes a still-active supervisor out of the client room they observed, just before the
   * supervision row is deleted together with the session ({@code SupervisionRoomPurge}). The client
   * room can outlive the session; without this the supervisor would stay in it with no row that
   * shows them or lets anyone remove them. The side room is purged with the session, so it is not
   * left here.
   *
   * @param sessionSupervisorId the supervision row about to be deleted
   * @return see {@link #releaseBeforeRowDeletion}
   */
  @Transactional
  public boolean releaseObservedRoomBeforeDeletion(Long sessionSupervisorId) {
    return releaseBeforeRowDeletion(sessionSupervisorId, false);
  }

  /**
   * #1117: takes a still-active supervisor out of the client room, and with {@code includeSideRoom}
   * also out of their side room, just before their row is deleted while that room stays (counsellor
   * deletion: a supervision the deleted counsellor added). A kick that does not happen now is
   * queued durably, as on every other removal; a room whose state already shows the supervisor gone
   * counts as left.
   *
   * @param sessionSupervisorId the supervision row about to be deleted
   * @param includeSideRoom whether the supervisor's side room stays and must be left as well
   * @return true when the supervision has ended, or the supervisor is out of each room or a durable
   *     removal is queued; false otherwise, so the caller must keep the row
   */
  @Transactional
  public boolean releaseBeforeRowDeletion(Long sessionSupervisorId, boolean includeSideRoom) {
    SessionSupervisor supervisor =
        sessionSupervisorRepository.findById(sessionSupervisorId).orElse(null);
    if (supervisor == null || !Boolean.TRUE.equals(supervisor.getIsActive())) {
      return true;
    }
    Consultant supervisorConsultant = supervisor.getSupervisorConsultant();
    String supervisorMatrixUserId =
        supervisorConsultant == null ? null : supervisorConsultant.getMatrixUserId();
    if (supervisorMatrixUserId == null || supervisorMatrixUserId.isEmpty()) {
      return true;
    }
    Session session = supervisor.getSession();
    List<String> operators = kickOperatorsOf(session, null);
    // A supervisor who now owns the case keeps their own conversation.
    boolean ownsTheCase =
        session.getConsultant() != null
            && supervisorConsultant.getId() != null
            && supervisorConsultant.getId().equals(session.getConsultant().getId());
    boolean released =
        ownsTheCase
            || leaveOrConfirmGone(
                observedRoomOf(session), supervisorMatrixUserId, operators, supervisor, "client");
    if (includeSideRoom) {
      released &=
          leaveOrConfirmGone(
              supervisor.getMatrixRoomId(),
              supervisorMatrixUserId,
              operators,
              supervisor,
              "supervision side");
    }
    if (released) {
      // Ended at once, with the kick or the queued removal: the removal worker skips a supervisor
      // whose row is still active, and a row kept after all must not claim a working supervision.
      supervisor.setIsActive(false);
      supervisor.setRemovedDate(LocalDateTime.now());
      sessionSupervisorRepository.save(supervisor);
    }
    return released;
  }

  private boolean leaveOrConfirmGone(
      String room,
      String supervisorMatrixUserId,
      List<String> operators,
      SessionSupervisor supervisor,
      String roomLabel) {
    return removeFromRoomOrQueue(room, supervisorMatrixUserId, operators, supervisor, roomLabel)
        // Nobody could act (no operator, the supervisor cannot log in), but the room state may
        // show them gone already, e.g. a deactivated account: then nothing is left to release.
        || matrixSynapseService.isOutOfRoom(room, supervisorMatrixUserId).orElse(false);
  }

  /**
   * Get all active supervisors for a session.
   *
   * @param sessionId the session ID
   * @return list of active supervisors
   */
  public List<SessionSupervisor> getSupervisors(Long sessionId) {
    return sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(sessionId);
  }

  /**
   * Returns active supervisors only when the requester participates as the assigned counsellor or
   * an active supervisor. The tenant-filtered session lookup fails closed for cross-tenant ids.
   */
  public List<SessionSupervisor> getSupervisors(Long sessionId, Consultant requestingConsultant) {
    Session session =
        sessionRepository
            .findById(sessionId)
            .orElseThrow(() -> new NotFoundException("Session not found: " + sessionId));
    boolean activeSupervisor =
        sessionSupervisorRepository
            .findBySessionIdAndSupervisorConsultantIdAndIsActiveTrue(
                sessionId, requestingConsultant.getId())
            .isPresent();
    membersOnlyChatAccess.requireAccess(session, requestingConsultant);
    if (!session.isAdvisedBy(requestingConsultant) && !activeSupervisor) {
      throw new ForbiddenException("Consultant does not have access to this supervision session");
    }
    if (isAnonymousForSupervision(session)) {
      return List.of();
    }
    // Reconcile on open: the owner asks for the supervisors whenever the case opens, so a case
    // handed over before the owner was synced into its side room repairs itself here.
    if (session.isAdvisedBy(requestingConsultant)) {
      ensureOwnerInSupervisionSideRooms(sessionId);
    }
    return getSupervisors(sessionId);
  }

  /**
   * Makes the session's current counsellor a member of every active supervision side room of the
   * session (ADR-008). A supervision survives a change of owner, but the side room was only ever
   * joined by whoever owned the case when it was created, so a new owner could neither read the
   * feedback nor call the supervisor (supervision call buttons stayed disabled, Dev 1 Dec 2026).
   *
   * <p>Idempotent: a room the owner is already in is skipped after one membership read. The join
   * runs through the Matrix admin ({@link MatrixSynapseService#forceJoinUserToRoom}), which gets
   * itself into the room through a current member, so it does not depend on the new owner's own
   * permissions. <strong>Never throws</strong>: it runs on owner changes and on a read path, and a
   * Matrix problem must not fail either; it is logged and retried on the next open.
   */
  public void ensureOwnerInSupervisionSideRooms(Long sessionId) {
    try {
      Session session = sessionRepository.findById(sessionId).orElse(null);
      if (session == null || session.getConsultant() == null) {
        return;
      }
      String ownerMatrixUserId = session.getConsultant().getMatrixUserId();
      if (ownerMatrixUserId == null || ownerMatrixUserId.isBlank()) {
        return;
      }
      String clientRoomId = session.getMatrixRoomId();
      Map<String, List<String>> knownMembersByRoom = new LinkedHashMap<>();
      for (SessionSupervisor row :
          sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(sessionId)) {
        String roomId = row.getMatrixRoomId();
        if (roomId == null || roomId.isBlank() || roomId.equals(clientRoomId)) {
          continue;
        }
        List<String> known = knownMembersByRoom.computeIfAbsent(roomId, id -> new ArrayList<>());
        addMatrixId(known, row.getSupervisorConsultant(), ownerMatrixUserId);
        addMatrixId(known, row.getAddedByConsultant(), ownerMatrixUserId);
      }
      knownMembersByRoom.forEach(
          (roomId, known) -> joinOwnerIfMissing(sessionId, roomId, ownerMatrixUserId, known));
    } catch (RuntimeException e) {
      log.warn(
          "Could not sync the owner of session {} into its supervision side rooms: {}",
          sessionId,
          e.getMessage());
    }
  }

  private void joinOwnerIfMissing(
      Long sessionId, String roomId, String ownerMatrixUserId, List<String> knownMembers) {
    try {
      Optional<List<String>> members = matrixSynapseService.getRoomMembers(roomId);
      if (members.isPresent() && members.get().contains(ownerMatrixUserId)) {
        return;
      }
      List<String> fallback =
          members
              .map(list -> list.stream().filter(id -> !ownerMatrixUserId.equals(id)).toList())
              .orElse(knownMembers);
      boolean joined =
          matrixSynapseService.forceJoinUserToRoom(roomId, ownerMatrixUserId, fallback);
      if (joined) {
        log.info(
            "Joined the owner {} of session {} into supervision side room {}",
            ownerMatrixUserId,
            sessionId,
            roomId);
      } else {
        log.warn(
            "Could not join the owner {} of session {} into supervision side room {}",
            ownerMatrixUserId,
            sessionId,
            roomId);
      }
    } catch (RuntimeException e) {
      log.warn(
          "Could not join the owner {} of session {} into supervision side room {}: {}",
          ownerMatrixUserId,
          sessionId,
          roomId,
          e.getMessage());
    }
  }

  private static void addMatrixId(List<String> ids, Consultant consultant, String except) {
    if (consultant == null) {
      return;
    }
    String id = consultant.getMatrixUserId();
    if (id != null && !id.isBlank() && !id.equals(except) && !ids.contains(id)) {
      ids.add(id);
    }
  }

  /**
   * "Supervision (auto-assigned)" (grill 2026-07-13): attach the accepting counsellor's STANDING
   * supervisor to a case they just took, with no manual per-session step. Does nothing when the
   * counsellor has no standing supervisor ({@link Consultant#getAssignedSupervisorId()}
   * null/blank).
   *
   * <p><strong>Best-effort by contract — this never throws.</strong> Standing supervision is
   * read-only oversight layered on a case; it is never a precondition for handling that case. The
   * accept path rolls the whole assignment back on any exception, so a supervision problem (the
   * standing supervisor has left, lacks Matrix credentials, is in another agency, or the client has
   * opted out) must degrade to "this case is unsupervised" — never to "the counsellor cannot accept
   * the case". Failures are logged for the agency admin to notice and repoint the assignment.
   *
   * @param sessionId the just-accepted session
   * @param acceptingConsultant the counsellor who accepted it (carries the standing assignment)
   */
  public void attachStandingSupervisorIfAssigned(Long sessionId, Consultant acceptingConsultant) {
    // The assignment may still hold the session lock. Run only after it commits.
    if (TransactionSynchronizationManager.isActualTransactionActive()
        && TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              attachStandingSupervisorInNewTransaction(sessionId, acceptingConsultant);
            }
          });
      return;
    }
    attachStandingSupervisorInNewTransaction(sessionId, acceptingConsultant);
  }

  /** Also used by handovers that already dispatch after commit. Catch commit failures here too. */
  public void attachStandingSupervisorInNewTransaction(
      Long sessionId, Consultant acceptingConsultant) {
    var transaction = new TransactionTemplate(transactions);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    try {
      transaction.executeWithoutResult(
          status -> {
            // A later handover may already have committed. Verify the current owner under the
            // session lock before granting any room access on behalf of this callback.
            var owner =
                sessionRepository
                    .findByIdForUpdate(sessionId)
                    .map(Session::getConsultant)
                    .filter(
                        current ->
                            current.getDeleteDate() == null
                                && current.getId().equals(acceptingConsultant.getId()))
                    .orElse(null);
            if (owner == null) return;
            // The new owner must join existing side rooms even without a standing assignment.
            ensureOwnerInSupervisionSideRooms(sessionId);
            String supervisorId = owner.getAssignedSupervisorId();
            if (supervisorId == null || supervisorId.isBlank()) return;
            if (sessionSupervisorRepository
                .findBySessionIdAndSupervisorConsultantIdAndIsActiveTrue(sessionId, supervisorId)
                .isEmpty()) {
              addSupervisor(
                  sessionId,
                  supervisorId,
                  owner,
                  SupervisionReason.CLINICAL_OVERSIGHT.name(),
                  STANDING_SUPERVISION_JUSTIFICATION);
            }
            // FE#1315: also when she already reads along (a re-assignment within the same team, or
            // a case supervised before this notice existed). The notice waits for this
            // transaction's commit, so a rolled-back attach tells nobody, and its claim does not
            // queue behind the session lock held here.
            announceSupervision(sessionId);
          });
    } catch (RuntimeException e) {
      log.warn(
          "Could not attach standing supervisor to session {} for counsellor {}: {}",
          sessionId,
          acceptingConsultant.getId(),
          e.getMessage());
    }
  }

  /**
   * FE#1315: tell the advice seeker that a supervisor reads along. Only the session id crosses, so
   * the notice cannot name the supervisor. The notice is best-effort and keeps itself to one per
   * session; the guard here only makes sure nothing it does can reach the accept path.
   */
  private void announceSupervision(Long sessionId) {
    try {
      supervisionActiveNotice.announce(sessionId);
    } catch (RuntimeException e) {
      log.warn(
          "Supervision notice for session {} failed; the case stays supervised: {}",
          sessionId,
          e.getMessage());
    }
  }

  /**
   * The ratsuchende's supervision opt-out toggle (grill 2026-07-13, supersedes the per-reason
   * consent gate). Persists the flag on the session. Switching it ON immediately deactivates every
   * active supervisor and removes them from both the supervision side room and the client room, so
   * a client who opts out is no longer observed. Switching it OFF only clears the block for future
   * adds — it never resurrects a deactivated supervisor (an explicit re-add is required).
   *
   * <p>Client ownership is enforced by the controller (only the session's own asker may call this),
   * mirroring the removed consent endpoint's guard.
   *
   * @param sessionId the session ID
   * @param optedOut true to opt out of supervision, false to allow it again
   */
  @Transactional
  public void setSupervisionOptedOut(Long sessionId, boolean optedOut) {
    Session session =
        sessionRepository
            .findById(sessionId)
            .orElseThrow(() -> new NotFoundException("Session not found: " + sessionId));

    session.setSupervisionOptedOut(optedOut);
    sessionRepository.save(session);

    if (optedOut) {
      deactivateAllActiveSupervisors(session);
    }
    log.info("Session {} supervision opt-out set to {}", sessionId, optedOut);
  }

  /**
   * Deactivate every currently-active supervisor of a session and remove them from both the
   * supervision side room and the client room. The assigned consultant (the room operator) performs
   * the Matrix removals; if the session has no assigned consultant with Matrix credentials the rows
   * are still deactivated (a later reconcile can clean the rooms).
   */
  private void deactivateAllActiveSupervisors(Session session) {
    List<SessionSupervisor> active =
        sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(session.getId());
    if (active.isEmpty()) {
      return;
    }
    List<String> operators = kickOperatorsOf(session, null);
    String clientRoomId = observedRoomOf(session);

    for (SessionSupervisor supervisor : active) {
      String supervisorMatrixUserId =
          supervisor.getSupervisorConsultant() != null
              ? supervisor.getSupervisorConsultant().getMatrixUserId()
              : null;
      if (supervisorMatrixUserId != null) {
        removeFromRoomOrQueue(
            supervisor.getMatrixRoomId(),
            supervisorMatrixUserId,
            operators,
            supervisor,
            "supervision side");
        removeFromRoomOrQueue(
            clientRoomId, supervisorMatrixUserId, operators, supervisor, "client");
      }
      supervisor.setIsActive(false);
      supervisor.setRemovedDate(LocalDateTime.now());
      sessionSupervisorRepository.save(supervisor);
    }
  }

  /**
   * ADR-008: ensure a supervision side room exists for the session and the supervisor is a member
   * of it. One side room is shared by all supervisors of a session. The client is NEVER invited, so
   * asides sent here are never delivered to the client's Matrix device. The room is created with
   * the {@code private_chat} preset (join_rule = invite), so the client cannot join even if the id
   * leaks.
   *
   * @return the side room id (existing, reused, or newly created)
   */
  private String ensureSupervisionSideRoom(
      Session session,
      Consultant addedByConsultant,
      Consultant supervisorConsultant,
      String supervisorMatrixUserId,
      String consultantToken,
      String preferredSideRoomId) {

    String clientRoomId = session.getMatrixRoomId();

    // ORISO-Frontend#2494 *6: a swap keeps the case's side room, so the counsellor keeps the
    // conversation and the new supervisor continues it (Frank, 2026-11-24). Before, the old row was
    // deactivated first and the lookup below found no active row, so every swap created a new room.
    if (preferredSideRoomId != null
        && !preferredSideRoomId.isEmpty()
        && !preferredSideRoomId.equals(clientRoomId)) {
      inviteAndJoin(preferredSideRoomId, supervisorMatrixUserId, consultantToken);
      log.info(
          "Supervisor {} continues supervision side room {} for session {}",
          supervisorConsultant.getUsername(),
          preferredSideRoomId,
          session.getId());
      return preferredSideRoomId;
    }

    // Reuse an existing side room if another active supervisor already has one for
    // this session.
    // Old-style rows stored the CLIENT room id in matrixRoomId — never reuse that
    // as a side room.
    String sideRoomId =
        sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(session.getId()).stream()
            .map(SessionSupervisor::getMatrixRoomId)
            .filter(id -> id != null && !id.isEmpty() && !id.equals(clientRoomId))
            .findFirst()
            .orElse(null);

    if (sideRoomId == null) {
      // Create the side room as the acting consultant (they become an owner/member).
      String alias = "supervision_" + session.getId() + "_" + System.nanoTime();
      try {
        var response =
            matrixSynapseService.createRoom(
                "Supervision – Session " + session.getId(), alias, consultantToken);
        sideRoomId =
            response != null && response.getBody() != null ? response.getBody().getRoomId() : null;
      } catch (Exception e) {
        throw new InternalServerErrorException(
            "Failed to create supervision side room: " + e.getMessage());
      }
      if (sideRoomId == null || sideRoomId.isEmpty()) {
        throw new InternalServerErrorException(
            "Supervision side room creation returned no room id");
      }
      log.info("Created supervision side room {} for session {}", sideRoomId, session.getId());

      // Ensure the assigned consultant (who handles the case) is also in the side
      // room, in case a
      // different same-agency consultant created it.
      Consultant assigned = session.getConsultant();
      if (assigned != null
          && assigned.getMatrixUserId() != null
          && !assigned.getId().equals(addedByConsultant.getId())) {
        inviteAndJoin(sideRoomId, assigned.getMatrixUserId(), consultantToken);
      }
    }

    // Invite + join the supervisor into the side room (full member — this is their
    // feedback
    // back-channel, not a read-only observation room).
    inviteAndJoin(sideRoomId, supervisorMatrixUserId, consultantToken);
    log.info(
        "Supervisor {} added to supervision side room {} for session {}",
        supervisorConsultant.getUsername(),
        sideRoomId,
        session.getId());
    return sideRoomId;
  }

  /** Invite a Matrix user to a room and accept the invite on their behalf. */
  private void inviteAndJoin(String roomId, String matrixUserId, String inviterToken) {
    try {
      matrixSynapseService.inviteUserToRoom(roomId, matrixUserId, inviterToken);
    } catch (MatrixInviteUserException e) {
      if (e.getMessage() != null && e.getMessage().contains("already in the room")) {
        log.info("User {} already in room {}, skipping invite", matrixUserId, roomId);
      } else {
        throw new InternalServerErrorException(
            "Failed to invite user to supervision side room: " + e.getMessage());
      }
    } catch (Exception e) {
      throw new InternalServerErrorException(
          "Failed to invite user to supervision side room: " + e.getMessage());
    }
    String userToken = matrixSynapseService.loginAsUserAccessToken(matrixUserId);
    if (userToken == null) {
      throw new InternalServerErrorException("Failed to create user Matrix token");
    }
    matrixSynapseService.joinRoom(roomId, userToken);
  }

  /**
   * @return {@code false} when Synapse rate-limited the invite, so the caller defers it; any other
   *     failure throws
   */
  private boolean inviteSupervisorToClientRoom(
      String matrixRoomId,
      String supervisorMatrixUserId,
      String consultantToken,
      Consultant supervisorConsultant,
      Session session) {
    try {
      matrixSynapseService.inviteUserToRoom(matrixRoomId, supervisorMatrixUserId, consultantToken);
      log.info(
          "Invited supervisor {} to Matrix room {} for session {}",
          supervisorConsultant.getUsername(),
          matrixRoomId,
          session.getId());
      return true;
    } catch (MatrixInviteRateLimitedException e) {
      log.warn(
          "Invite of supervisor {} into Matrix room {} for session {} is rate limited (retry after"
              + " {} ms); deferring it to the repair queue",
          supervisorConsultant.getUsername(),
          matrixRoomId,
          session.getId(),
          e.getRetryAfterMs());
      return false;
    } catch (MatrixInviteUserException e) {
      if (e.getMessage() != null && e.getMessage().contains("already in the room")) {
        log.info(
            "Supervisor {} already in Matrix room {} for session {}, continuing",
            supervisorConsultant.getUsername(),
            matrixRoomId,
            session.getId());
        return true;
      }
      log.error(
          "Failed to invite supervisor {} to Matrix room {}: {}",
          supervisorConsultant.getUsername(),
          matrixRoomId,
          e.getMessage());
      throw new InternalServerErrorException(
          "Failed to invite supervisor to Matrix room: " + e.getMessage());
    } catch (Exception e) {
      log.error(
          "Failed to invite supervisor {} to Matrix room {}: {}",
          supervisorConsultant.getUsername(),
          matrixRoomId,
          e.getMessage());
      throw new InternalServerErrorException(
          "Failed to invite supervisor to Matrix room: " + e.getMessage());
    }
  }

  /**
   * Whether the session is an anonymous one that supervision does not cover. The technical session
   * of a members-only chat carries the dummy postcode 00000 that marks anonymous registrations, but
   * it is an internal chat between colleagues, so it is never anonymous here.
   */
  private boolean isAnonymousForSupervision(Session session) {
    return AnonymousSessionRegistration.matches(session)
        && !membersOnlyChatAccess.concerns(session);
  }

  /**
   * The room a supervisor observed and is taken out of when the supervision ends: the client room.
   * A members-only chat has none, its main room belongs to the participants, so nothing here.
   */
  private String observedRoomOf(Session session) {
    return membersOnlyChatAccess.concerns(session) ? null : session.getMatrixRoomId();
  }

  /**
   * The Matrix accounts a kick is attempted as, best first, without duplicates. The chat's creator
   * (the assigned consultant of its technical session) comes first: they hold the power in a
   * private room, which an ordinary participant who removes the supervisor does not. The caller is
   * the fallback, and the first operator of an ordinary session, as before.
   */
  private List<String> kickOperatorsOf(Session session, Consultant removedBy) {
    String creator =
        session.getConsultant() != null ? session.getConsultant().getMatrixUserId() : null;
    String caller = removedBy != null ? removedBy.getMatrixUserId() : null;
    var operators = new java.util.LinkedHashSet<String>();
    if (membersOnlyChatAccess.concerns(session)) {
      addIfKnown(operators, creator);
      addIfKnown(operators, caller);
    } else {
      addIfKnown(operators, caller);
      addIfKnown(operators, creator);
    }
    return List.copyOf(operators);
  }

  private static void addIfKnown(java.util.Set<String> operators, String matrixUserId) {
    if (matrixUserId != null && !matrixUserId.isEmpty()) {
      operators.add(matrixUserId);
    }
  }

  /**
   * Takes a former supervisor out of a room. The supervision ends and the counsellor carries on
   * whatever Matrix answers, but a kick that did not happen is never silent. Order: kick as each
   * operator in turn, then the supervisor leaves with their own token (always allowed, whatever
   * power levels the room has), and only if all of that fails the removal is queued durably, in the
   * caller's transaction, as the first operator, until it succeeds.
   *
   * @return false only when the supervisor is still in the room and no removal could be queued
   */
  private boolean removeFromRoomOrQueue(
      String roomId,
      String supervisorMatrixUserId,
      List<String> operatorMatrixUserIds,
      SessionSupervisor supervisor,
      String roomLabel) {
    if (roomId == null || roomId.isEmpty()) {
      return true;
    }
    String supervisorName = supervisor.getSupervisorConsultant().getUsername();
    boolean removed = false;
    for (String operatorMatrixUserId : operatorMatrixUserIds) {
      String operatorToken = matrixSynapseService.loginAsUserAccessToken(operatorMatrixUserId);
      if (operatorToken != null
          && matrixSynapseService.removeUserFromRoom(
              roomId, supervisorMatrixUserId, operatorToken)) {
        removed = true;
        break;
      }
    }
    if (!removed) {
      String supervisorToken = matrixSynapseService.loginAsUserAccessToken(supervisorMatrixUserId);
      removed = supervisorToken != null && matrixSynapseService.leaveRoom(roomId, supervisorToken);
    }
    if (removed) {
      log.info("Removed supervisor {} from {} room {}", supervisorName, roomLabel, roomId);
      return true;
    }
    if (operatorMatrixUserIds.isEmpty()) {
      log.error(
          "Could not remove supervisor {} from {} room {} and no operator is known to retry as",
          supervisorName,
          roomLabel,
          roomId);
      return false;
    }
    log.error(
        "Failed to remove supervisor {} from {} room {}; durable removal queued",
        supervisorName,
        roomLabel,
        roomId);
    matrixRepairService.enqueueRemovalInCurrentTransaction(
        roomId,
        supervisorMatrixUserId,
        operatorMatrixUserIds.get(0),
        supervisor.getSession().getId());
    return true;
  }

  /**
   * Check if consultant has permission to manage supervisors for a session.
   *
   * @param session the session
   * @param consultant the consultant
   * @return true if has permission
   */
  private boolean hasPermissionToManageSupervisors(Session session, Consultant consultant) {
    boolean isAssignedConsultant =
        session.getConsultant() != null
            && session.getConsultant().getId().equals(consultant.getId());
    if (isAssignedConsultant) {
      log.info(
          "Consultant {} is the assigned consultant for session {}",
          consultant.getId(),
          session.getId());
      return true;
    }

    boolean sameAgency = areFromSameAgency(session, consultant);

    // ADR-008 item 4 (Frank, 2026-07-04): a Berater-Admin (agency admin) may manage supervisors for
    // sessions of their OWN agency — this is exactly their role. It holds even when the
    // assigned-only
    // tightening below is on, so agency admins are never locked out of their own agency's sessions.
    boolean isAgencyAdmin =
        authenticatedUser != null
            && (authenticatedUser.isRestrictedAgencyAdmin()
                || authenticatedUser.isAgencySuperAdmin());
    if (isAgencyAdmin && sameAgency) {
      log.info(
          "Consultant {} is an agency admin for session {} agency {} — allowing supervisor management",
          consultant.getId(),
          session.getId(),
          session.getAgencyId());
      return true;
    }

    // ADR-008 item 4 tightening — the agency-admin Admin-board policy: when enabled, only the
    // assigned consultant and agency admins (above) may manage supervisors; a plain same-agency
    // consultant is denied. Defaults OFF, so at runtime nothing changes until it is turned on.
    if (restrictAddToAssignedConsultant) {
      log.info(
          "Consultant {} is neither the assigned consultant nor an agency admin for session {} and "
              + "the assigned-only restriction is enabled (ADR-008) — denying",
          consultant.getId(),
          session.getId());
      return false;
    }

    // Current default behaviour (flag off): assigned consultant OR any same-agency consultant.
    log.info(
        "Consultant {} same agency check for session {} (agencyId: {}): {}",
        consultant.getId(),
        session.getId(),
        session.getAgencyId(),
        sameAgency);
    return sameAgency;
  }

  /**
   * Check if session and consultant are from the same agency.
   *
   * @param session the session
   * @param consultant the consultant
   * @return true if same agency
   */
  private boolean areFromSameAgency(Session session, Consultant consultant) {
    if (session.getAgencyId() == null) {
      return false;
    }
    // The accepting consultant passed in by a standing assignment may be detached.
    // Touching its uninitialised lazy
    // collection throws (ORISO-Frontend#2386 on Dev, 22 Nov 2026). Use the collection only when it
    // is really loaded; otherwise ask the repository.
    Set<ConsultantAgency> consultantAgencies = consultant.getConsultantAgencies();
    if (consultantAgencies == null
        || !org.hibernate.Hibernate.isInitialized(consultantAgencies)
        || consultantAgencies.isEmpty()) {
      log.warn(
          "Consultant {} has no loaded ConsultantAgencies. Checking via repository.",
          consultant.getId());
      List<ConsultantAgency> agencies =
          consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull(consultant.getId());
      return agencies.stream().anyMatch(ca -> ca.getAgencyId().equals(session.getAgencyId()));
    }
    return consultantAgencies.stream()
        .anyMatch(ca -> ca.getAgencyId().equals(session.getAgencyId()));
  }

  /**
   * Get consultant from AuthenticatedUser.
   *
   * @param authenticatedUser the authenticated user
   * @return the consultant
   */
  private Consultant getConsultantFromAuthenticatedUser(
      de.caritas.cob.userservice.api.helper.AuthenticatedUser authenticatedUser) {
    return userAccountService.retrieveValidatedConsultant();
  }
}
