package de.caritas.cob.userservice.api.service.agencyinvitelink;

import static de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason.CALL_SHARE_LINK_NO_CALL;

import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.model.AgencyInviteLink;
import de.caritas.cob.userservice.api.model.ChatAgency;
import de.caritas.cob.userservice.api.model.GroupChatJoinRequest;
import de.caritas.cob.userservice.api.model.GuestAccountMode;
import de.caritas.cob.userservice.api.model.MatrixCallBinding;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.AgencyInviteLinkRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.DirectInvitationMemberRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.matrix.GroupCallCreatorAgency;
import de.caritas.cob.userservice.api.service.matrix.MatrixCallGuestService;
import de.caritas.cob.userservice.api.service.matrix.MatrixCallGuestService.Admission;
import de.caritas.cob.userservice.api.service.matrix.MatrixCallGuestService.Outcome;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Share link of one running audio or video call (#1487). A counsellor in the call creates it; it
 * carries "Anklopfen" ({@code knock}) and "Temporäres Konto" ({@code temporaryAccount}), both on by
 * default and changeable while the call runs. A guest who opens it either knocks on the knock queue
 * of #1479 or is seated in the call room straight away through the guest path of #1477. The link
 * works only while its call runs: every use checks the call, and a sweep closes links whose call
 * ended without anybody noticing.
 */
@Service
@RequiredArgsConstructor
public class CallShareLinkService {

  static final String CALL = InviteLinkKind.CALL.name();
  private static final int TOKEN_BYTES = 24;
  private static final SecureRandom RANDOM = new SecureRandom();

  private final @NonNull AgencyInviteLinkRepository links;
  private final @NonNull MatrixCallBindingRepository bindings;
  private final @NonNull MatrixCallGuestService callGuests;
  private final @NonNull SessionRepository sessions;
  private final @NonNull ChatAgencyRepository chatAgencies;
  private final @NonNull DirectCallKnockService knocks;
  private final @NonNull DirectInvitePolicy directInvitePolicy;
  private final @NonNull GuestAccountModePolicy guestAccountModes;
  private final @NonNull TenantService tenantService;
  private final @NonNull UserRepository users;
  private final @NonNull GroupCallCreatorAgency creatorAgency;
  private final @NonNull DirectInvitationMemberRepository invitationMembers;

  /** Backstop when the end of a call is never observed: no link outlives this. */
  @Value("${call-share-links.max-lifetime-minutes:480}")
  private long maxLifetimeMinutes = 480;

  /** Creates the share link of the call, or returns the one it already has (settings unchanged). */
  @Transactional
  public ShareLink create(
      Long tenant,
      String consultantId,
      String sourceRoomId,
      String callId,
      Boolean knock,
      Boolean temporaryAccount) {
    return create(tenant, consultantId, sourceRoomId, callId, knock, temporaryAccount, null);
  }

  /**
   * #1662: {@code guestAccountMode} wins over the old {@code temporaryAccount} switch (on by
   * default: TEMPORARY). A chosen mode must be allowed (403); the old switch is clamped as before.
   */
  @Transactional
  public ShareLink create(
      Long tenant,
      String consultantId,
      String sourceRoomId,
      String callId,
      Boolean knock,
      Boolean temporaryAccount,
      GuestAccountMode guestAccountMode) {
    var binding = requireCounsellorCall(tenant, consultantId, sourceRoomId, callId);
    var existing = links.findByCallBindingId(binding.getId());
    var medium = mediumOf(binding);
    var session =
        binding.getSessionId() == null
            ? Optional.<Session>empty()
            : sessions.findById(binding.getSessionId());
    // The entry room needs the Beratungsstelle for its consent and legal texts: the session's, or
    // for a group call the call creator's (#1662, Frank 17 Nov). Policies read it from the call,
    // not from the link.
    Long agencyId = agencyOf(binding);
    requireDirectInvites(binding, agencyId);
    if (existing.isPresent()) {
      requireUsable(existing.get(), binding);
      requireSameAgency(existing.get(), agencyId);
      return view(existing.get(), false);
    }
    Integer consultingTypeId =
        binding.getSessionId() != null
            ? session.map(Session::getConsultingTypeId).orElse(null)
            : creatorAgency.consultingTypeOf(agencyId).orElse(null);
    var allowed = allowedModes(tenant, agencyId, consultingTypeId, medium);
    var mode =
        chosenMode(
            guestAccountMode,
            temporaryAccount == null || temporaryAccount
                ? GuestAccountMode.TEMPORARY
                : GuestAccountMode.PERMANENT,
            allowed);
    var now = LocalDateTime.now();
    var link =
        AgencyInviteLink.builder()
            .token(generateToken())
            .tenantId(tenant)
            .agencyId(agencyId)
            .consultingTypeId(consultingTypeId)
            .topicId(session.map(Session::getMainTopicId).orElse(null))
            .linkKind(CALL)
            .chatType(medium.name())
            .anonymity(InviteLinkAnonymity.FULL.name())
            .consultantId(consultantId)
            .createdByUserId(consultantId)
            .knock(knock == null || knock)
            .callBindingId(binding.getId())
            .createDate(now)
            .expiresAt(now.plusMinutes(maxLifetimeMinutes))
            .status(InviteLinkStatus.ACTIVE.name())
            .build();
    link.applyGuestAccountMode(mode);
    return view(links.save(link), true);
  }

  /** The share link of a running call, for a counsellor in that call. */
  @Transactional
  public ShareLink current(Long tenant, String consultantId, String sourceRoomId, String callId) {
    MatrixCallBinding binding;
    try {
      binding = requireCounsellorCall(tenant, consultantId, sourceRoomId, callId);
    } catch (NotFoundException noCall) {
      // #1662: no call to share (e.g. a group call a plain member started), not just no link yet;
      // the app stops asking after a bounded number of tries.
      throw new CustomValidationHttpStatusException(CALL_SHARE_LINK_NO_CALL, HttpStatus.NOT_FOUND);
    }
    var link =
        links
            .findByCallBindingId(binding.getId())
            .orElseThrow(() -> new NotFoundException("No share link for this call"));
    requireUsable(link, binding);
    var agencyId = agencyOf(binding);
    requireSameAgency(link, agencyId);
    requireDirectInvites(binding, agencyId);
    return view(link, false);
  }

  /**
   * Changes the settings of a running call's link; the change applies to the same link at once.
   * Only a counsellor in that call may change it, whoever created it. Switching "Anklopfen" off
   * lets everybody who is waiting in.
   */
  @Transactional
  public ShareLink update(
      Long tenant, String consultantId, Long linkId, Boolean knock, Boolean temporaryAccount) {
    return update(tenant, consultantId, linkId, knock, temporaryAccount, null);
  }

  /** #1662: as {@link #create}, {@code guestAccountMode} wins over the old switch. */
  @Transactional
  public ShareLink update(
      Long tenant,
      String consultantId,
      Long linkId,
      Boolean knock,
      Boolean temporaryAccount,
      GuestAccountMode guestAccountMode) {
    lockCallOf(linkId);
    var link =
        links
            .findByIdForUpdate(linkId)
            .filter(value -> CALL.equals(value.getLinkKind()))
            .filter(value -> tenant != null && tenant.equals(value.getTenantId()))
            .orElseThrow(() -> new NotFoundException("Share link %s not found", linkId));
    var stored = bindingOf(link);
    requireUsable(link, stored);
    // Not in the call: indistinguishable from a link that does not exist (no IDOR).
    var binding =
        requireCounsellorCall(tenant, consultantId, stored.getSourceRoomId(), stored.getCallId());
    var agencyId = agencyOf(binding);
    requireSameAgency(link, agencyId);
    requireDirectInvites(binding, agencyId);
    if (guestAccountMode != null || temporaryAccount != null) {
      link.applyGuestAccountMode(
          chosenMode(
              guestAccountMode,
              Boolean.TRUE.equals(temporaryAccount)
                  ? GuestAccountMode.TEMPORARY
                  : GuestAccountMode.PERMANENT,
              allowedModes(link)));
    }
    if (knock != null && knock != link.isKnock()) {
      link.setKnock(knock);
      if (knock) {
        // Guests already in the call stay; whoever joins anew knocks again.
        knocks.cancelAdmissionsOnCallLink(link.getId());
      } else {
        knocks.admitWaitingOnCallLink(link.getId(), consultantId);
      }
    }
    link.setUpdateDate(LocalDateTime.now());
    return view(links.save(link), false);
  }

  /**
   * A guest opens the link. With "Anklopfen" on, the guest knocks and waits for the counsellor; an
   * earlier admission on this link holds (let in once). Otherwise, or once admitted, the guest is
   * seated in the call room only, on the authority of the counsellor who admitted them (any
   * counsellor in the call may), else of the link owner, else of any counsellor still in it.
   */
  @Transactional
  public Join join(String token, User guest) {
    var found =
        links
            .findByToken(token)
            .filter(value -> CALL.equals(value.getLinkKind()))
            .orElseThrow(() -> new NotFoundException("Share link not found"));
    // The remote policy read happens before the row lock, so the lock is not held while it waits.
    // The same checks run again on the locked row below; they are cheap.
    var unlocked = bindingOf(found);
    requireUsable(found, unlocked);
    requireGuestMayUse(found, unlocked, guest);
    // Serialise visits on the link, so parallel visits of one guest insert one knock. The call's
    // binding is locked first (FE#2209 round 3 lock order: binding before link).
    lockCallOf(found.getId());
    var link = links.findByIdForUpdate(found.getId()).orElseThrow(CallShareLinkEndedException::new);
    var binding = bindingOf(link);
    requireUsable(link, binding);
    var medium = mediumOf(binding);
    requireSameAgency(link, agencyOf(binding));
    // A temporary account opens its own link, or any link of a call in its own conversation
    // (Dev, 4 Dec 2026); a deleted one opens none.
    var temporary = guest.getTemporaryAccountSnapshot();
    if (temporary != null
        && (temporary.getDeletionStartedAt() != null
            || temporary.getDeletedAt() != null
            || (!Objects.equals(temporary.getInviteLinkId(), link.getId())
                && !isInConversationOf(binding, guest)))) {
      throw new ForbiddenException("A temporary account only opens its own active call link");
    }
    // Removed by a counsellor: neither knocking nor joining brings the guest back into this call.
    if (callGuests.wasRemoved(binding, guest.getMatrixUserId())) {
      throw new ForbiddenException("Removed from this call");
    }
    var admitted = knocks.callLinkAdmission(link.getId(), guest).orElse(null);
    if (link.isKnock() && admitted == null) {
      var knock = knocks.knockOnCallLink(link.getId(), guest, medium.name());
      return Join.waiting(medium, knock);
    }
    var seat = seatOnAuthority(link, binding, admitted, guest);
    return switch (seat.outcome()) {
      case ADMITTED ->
          Join.seated(
              medium,
              admitted,
              binding.getSourceRoomId(),
              binding.getCallId(),
              seat.callRoomId(),
              seat.guestMatrixUserId());
      case ALREADY_PARTICIPANT -> throw new AlreadyInConversationException(binding.getSessionId());
      case MATRIX_UNAVAILABLE ->
          throw new ResponseStatusException(
              HttpStatus.BAD_GATEWAY, "call_state_lookup_unavailable");
      case NOT_FOUND -> throw new NotFoundException("Share link not found");
    };
  }

  /**
   * A counsellor in the call removes a guest (#1487): the seat is revoked, every open or granted
   * knock of that guest on the link is declined, and the guest cannot come back for this call.
   */
  @Transactional
  public void removeGuest(Long tenant, String consultantId, Long linkId, String guestMatrixUserId) {
    lockCallOf(linkId);
    var link =
        links
            .findByIdForUpdate(linkId)
            .filter(value -> CALL.equals(value.getLinkKind()))
            .filter(value -> tenant != null && tenant.equals(value.getTenantId()))
            .orElseThrow(() -> new NotFoundException("Share link %s not found", linkId));
    var stored = bindingOf(link);
    requireUsable(link, stored);
    var call =
        callGuests.counsellorCall(
            tenant, consultantId, stored.getSourceRoomId(), stored.getCallId());
    if (call.outcome() == Outcome.MATRIX_UNAVAILABLE) {
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "call_state_lookup_unavailable");
    }
    if (call.outcome() != Outcome.ADMITTED) {
      throw new NotFoundException("Share link %s not found", linkId);
    }
    boolean seated =
        callGuests.revokeSeat(call.binding(), guestMatrixUserId, call.counsellorMatrixId());
    var guest =
        guestMatrixUserId == null
            ? Optional.<User>empty()
            : users.findByMatrixUserIdAndDeleteDateIsNull(guestMatrixUserId);
    guest.ifPresent(
        value -> knocks.declineGuestOnCallLink(link.getId(), value.getUserId(), consultantId));
    if (!seated && guest.isEmpty()) {
      throw new NotFoundException("Guest not found in this call");
    }
  }

  /**
   * Sweep step for one link: closes it when its call is over or it outlived the backstop, and
   * cancels every knock still waiting on it. Returns whether the link was closed.
   */
  @Transactional
  public boolean expireIfOver(Long linkId) {
    var link = links.findByIdForUpdate(linkId).orElse(null);
    if (link == null
        || !CALL.equals(link.getLinkKind())
        || !InviteLinkStatus.ACTIVE.name().equals(link.getStatus())) {
      return false;
    }
    var binding =
        link.getCallBindingId() == null
            ? Optional.<MatrixCallBinding>empty()
            : bindings.findById(link.getCallBindingId());
    if (binding.isPresent()
        && isLive(binding.get(), System.currentTimeMillis())
        && !outlived(link)) {
      return false;
    }
    link.setStatus(InviteLinkStatus.EXPIRED.name());
    link.setUpdateDate(LocalDateTime.now());
    links.save(link);
    knocks.cancelWaitingOnCallLink(link.getId());
    return true;
  }

  /** One page of active share links after {@code afterId}, oldest first. */
  @Transactional(readOnly = true)
  public List<Long> activeLinkIds(long afterId, int pageSize) {
    return links
        .findByLinkKindAndStatusAndIdGreaterThanOrderByIdAsc(
            CALL, InviteLinkStatus.ACTIVE.name(), afterId, PageRequest.of(0, pageSize))
        .stream()
        .map(AgencyInviteLink::getId)
        .toList();
  }

  /**
   * A call runs while its end is not recorded and somebody's call membership is still valid. The
   * second half closes the link even when the hang-up event itself was missed.
   */
  static boolean isLive(MatrixCallBinding binding, long now) {
    return binding.isLive(now);
  }

  /**
   * Whether the person is in the call's conversation by the database: the session's own advice
   * seeker or a confirmed member through a direct invitation. Read here, not from Matrix (where the
   * seat path later finds ALREADY_PARTICIPANT), because the decision must come before a knock or a
   * seat, and the session row is already locked: no remote call while the locks are held. A group
   * call has no such record, so a temporary account stays out of it as before.
   */
  private boolean isInConversationOf(MatrixCallBinding binding, User guest) {
    var sessionId = binding.getSessionId();
    var userId = guest.getUserId();
    if (sessionId == null || userId == null) {
      return false;
    }
    return sessions
            .findById(sessionId)
            .map(Session::getUser)
            .map(User::getUserId)
            .filter(userId::equals)
            .isPresent()
        || invitationMembers
            .findBySessionIdAndUserId(sessionId, userId)
            .filter(DirectInvitationMemberships::isMember)
            .isPresent();
  }

  /**
   * Fail closed: another Träger's person, an inactive Träger or a withdrawn permission stop here.
   */
  private void requireGuestMayUse(AgencyInviteLink link, MatrixCallBinding binding, User guest) {
    if (!Objects.equals(guest.getTenantId(), link.getTenantId())) {
      throw new ForbiddenException("Share link belongs to another tenant");
    }
    tenantService.requireOperationalTenant(link.getTenantId());
    requireDirectInviteAllowed(binding);
  }

  /** A withdrawn "Direkteinladung erlauben" ends the link for guests (410), the link is kept. */
  private void requireDirectInviteAllowed(MatrixCallBinding binding) {
    try {
      requireDirectInvites(binding, agencyOf(binding));
    } catch (ForbiddenException denied) {
      throw new DirectLinkInactiveException();
    }
  }

  /** For the public link context: 410 while the permission for this call's medium is withdrawn. */
  @Transactional(readOnly = true)
  public void requireDirectInviteAllowed(AgencyInviteLink link) {
    requireDirectInviteAllowed(bindingOf(link));
  }

  /**
   * #1662: the mode the link works with now. Without the registration context (Beratungsstelle and
   * consulting type) or while temporary accounts are not allowed, only permanent accounts; a mode
   * the Träger no longer allows falls back to the closest one it does.
   */
  @Transactional(readOnly = true)
  public GuestAccountMode effectiveGuestAccountMode(AgencyInviteLink link) {
    var mode = link.effectiveGuestAccountMode();
    return GuestAccountModePolicy.fallbackWithin(allowedModes(link), mode);
  }

  /** The modes a counsellor may choose for this link now. */
  @Transactional(readOnly = true)
  public Set<GuestAccountMode> allowedModes(AgencyInviteLink link) {
    if (link.getAgencyId() == null
        || link.getConsultingTypeId() == null
        || link.getCallBindingId() == null) {
      return EnumSet.of(GuestAccountMode.PERMANENT);
    }
    return bindings
        .findById(link.getCallBindingId())
        .filter(binding -> Objects.equals(link.getTenantId(), binding.getTenantId()))
        .filter(binding -> Objects.equals(link.getAgencyId(), agencyOf(binding)))
        .map(
            binding ->
                allowedModes(
                    link.getTenantId(),
                    link.getAgencyId(),
                    link.getConsultingTypeId(),
                    mediumOf(binding)))
        .orElse(EnumSet.of(GuestAccountMode.PERMANENT));
  }

  /**
   * Without a Beratungsstelle and consulting type a new person cannot register (a group call whose
   * creator stands for no single Beratungsstelle of the group), so only existing, permanent
   * accounts.
   */
  private Set<GuestAccountMode> allowedModes(
      Long tenant, Long agencyId, Integer consultingTypeId, InviteLinkChatType medium) {
    if (agencyId == null || consultingTypeId == null) {
      return EnumSet.of(GuestAccountMode.PERMANENT);
    }
    return guestAccountModes.allowedModes(tenant, agencyId, medium);
  }

  private static GuestAccountMode chosenMode(
      GuestAccountMode chosen, GuestAccountMode fromSwitch, Set<GuestAccountMode> allowed) {
    if (chosen != null) {
      if (!allowed.contains(chosen)) {
        throw new ForbiddenException("This guest account mode is not allowed here");
      }
      return chosen;
    }
    return GuestAccountModePolicy.fallbackWithin(allowed, fromSwitch);
  }

  /** Whether temporary accounts may be offered; the effective value is the setting AND this. */
  @Transactional(readOnly = true)
  public boolean temporaryAccountAllowed(AgencyInviteLink link) {
    return allowedModes(link).stream().anyMatch(GuestAccountMode::offersTemporaryAccounts);
  }

  /** The session's Beratungsstelle, or for a group call the call creator's (#1662). */
  private Long agencyOf(MatrixCallBinding binding) {
    return binding.getSessionId() == null
        ? creatorAgency.of(binding).orElse(null)
        : sessions.findById(binding.getSessionId()).map(Session::getAgencyId).orElse(null);
  }

  /** Checks the link before showing public context or registering a guest. */
  @Transactional(readOnly = true)
  public void requireUsable(AgencyInviteLink link) {
    var binding = bindingOf(link);
    requireUsable(link, binding);
    requireSameAgency(link, agencyOf(binding));
  }

  private static void requireSameAgency(AgencyInviteLink link, Long agencyId) {
    if (!Objects.equals(link.getAgencyId(), agencyId)) {
      throw new CallShareLinkEndedException();
    }
  }

  private void requireDirectInvites(MatrixCallBinding binding, Long agencyId) {
    if (binding.getSessionId() != null && agencyId == null) {
      throw new CallShareLinkEndedException();
    }
    var tenant = binding.getTenantId();
    var medium = mediumOf(binding);
    // A group call: every Beratungsstelle of the group must allow it, the creator's included.
    if (binding.getChatId() != null) {
      var groupAgencies =
          chatAgencies.findByChat_Id(binding.getChatId()).stream()
              .map(ChatAgency::getAgencyId)
              .distinct()
              .toList();
      if (!groupAgencies.isEmpty()) {
        for (var groupAgency : groupAgencies) {
          if (groupAgency == null || !directInvitePolicy.allows(tenant, groupAgency, medium)) {
            throw new ForbiddenException("Direct invitations are not allowed here");
          }
        }
        return;
      }
    }
    if (!directInvitePolicy.allows(tenant, agencyId, medium)) {
      throw new ForbiddenException("Direct invitations are not allowed here");
    }
  }

  private void requireUsable(AgencyInviteLink link, MatrixCallBinding binding) {
    if (!Objects.equals(link.getTenantId(), binding.getTenantId())
        || !InviteLinkStatus.ACTIVE.name().equals(link.getStatus())
        || outlived(link)
        || !hasSeparateMediaRoom(binding)
        || !isLive(binding, System.currentTimeMillis())
        // FE#2209 review: a 1:1 session call placed by anybody but its assigned, active
        // counsellor rings, but never takes guests, knocks or links.
        || !callGuests.grantsGuestAuthority(binding)) {
      throw new CallShareLinkEndedException();
    }
  }

  /**
   * FE#2209 round 3: one lock order on session-call paths (binding, session, observation, link,
   * knocks). The link's call binding, then its session, are locked before the link, so a takeover
   * or an end, which hold the binding while they retire the link, never wait on a link this
   * transaction holds.
   */
  private void lockCallOf(Long linkId) {
    links
        .findCallBindingIdById(linkId)
        .flatMap(bindings::lockById)
        .map(MatrixCallBinding::getSessionId)
        // CodeRabbit 4563094668: the authority check after the locks reads the session's assigned
        // counsellor. The session is locked and re-read here (binding, session, link), so a
        // reassignment that committed after the first, unlocked check is seen, and one that comes
        // later waits for this join.
        //
        // Round 6 (F3), a known trade-off: join then seats the guest under these locks, and the
        // seat goes through Matrix (the call room's members, the admitter's login, the invite). So
        // a guest's join holds this session's row lock, not only the binding's, for those HTTP
        // calls; bind, end and registration of calls in the same session wait meanwhile. Moving
        // the lookup out of the lock is not clean: the invite must follow the seat reservation
        // under the binding lock (no invited guest the cleanup cannot find, no seat in an ended
        // call), and the authority decision must read the locked session. The binding lock was
        // already held across these calls before round 5.
        .ifPresent(sessions::lockFresh);
  }

  private boolean outlived(AgencyInviteLink link) {
    return link.getExpiresAt() != null && !link.getExpiresAt().isAfter(LocalDateTime.now());
  }

  private MatrixCallBinding bindingOf(AgencyInviteLink link) {
    if (link.getCallBindingId() == null) {
      throw new CallShareLinkEndedException();
    }
    return bindings.findById(link.getCallBindingId()).orElseThrow(CallShareLinkEndedException::new);
  }

  /**
   * The admitting counsellor, then the link owner, then any other counsellor still in the call
   * vouches: either may have left it while the call runs on. Each must be active and in the call
   * (FE#2209 review), so seating stops once no such counsellor is left.
   */
  private Admission seatOnAuthority(
      AgencyInviteLink link, MatrixCallBinding binding, GroupChatJoinRequest admitted, User guest) {
    var tried = new LinkedHashSet<String>();
    if (admitted != null && admitted.getDecidedBy() != null) {
      tried.add(admitted.getDecidedBy());
    }
    tried.add(link.getConsultantId());
    var seat = new Admission(Outcome.NOT_FOUND, null, null, null);
    for (var counsellor : tried) {
      seat = admitAs(link, binding, counsellor, guest);
      if (seat.outcome() != Outcome.NOT_FOUND) {
        return seat;
      }
    }
    for (var counsellor : callGuests.counsellorsInCall(link.getTenantId(), binding)) {
      if (tried.contains(counsellor)) {
        continue;
      }
      seat = admitAs(link, binding, counsellor, guest);
      if (seat.outcome() != Outcome.NOT_FOUND) {
        return seat;
      }
    }
    return seat;
  }

  private Admission admitAs(
      AgencyInviteLink link, MatrixCallBinding binding, String counsellor, User guest) {
    return callGuests.admitAs(
        link.getTenantId(),
        counsellor,
        binding.getSourceRoomId(),
        binding.getCallId(),
        guest.getUserId());
  }

  private MatrixCallBinding requireCounsellorCall(
      Long tenant, String consultantId, String sourceRoomId, String callId) {
    var call = callGuests.counsellorCall(tenant, consultantId, sourceRoomId, callId);
    if (call.outcome() == Outcome.MATRIX_UNAVAILABLE) {
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "call_state_lookup_unavailable");
    }
    if (call.outcome() != Outcome.ADMITTED) {
      throw new NotFoundException("Call not found");
    }
    if (!hasSeparateMediaRoom(call.binding())
        || !isLive(call.binding(), System.currentTimeMillis())) {
      throw new CallShareLinkEndedException();
    }
    return call.binding();
  }

  private static boolean hasSeparateMediaRoom(MatrixCallBinding binding) {
    var source = binding.getSourceRoomId();
    var media = binding.getMediaRoomId();
    return source != null
        && !source.isBlank()
        && media != null
        && !media.isBlank()
        && !source.equals(media);
  }

  private ShareLink view(AgencyInviteLink link, boolean created) {
    var allowed = allowedModes(link);
    var mode = link.effectiveGuestAccountMode();
    var effective = GuestAccountModePolicy.fallbackWithin(allowed, mode);
    return new ShareLink(
        link,
        effective.offersTemporaryAccounts(),
        allowed.stream().anyMatch(GuestAccountMode::offersTemporaryAccounts),
        created,
        effective,
        allowed);
  }

  private static InviteLinkChatType mediumOf(MatrixCallBinding binding) {
    return binding.isVideo() ? InviteLinkChatType.VIDEO : InviteLinkChatType.AUDIO;
  }

  private static String generateToken() {
    byte[] buf = new byte[TOKEN_BYTES];
    RANDOM.nextBytes(buf);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
  }

  /**
   * @param temporaryAccount effective: the counsellor's setting, and allowed by platform and Träger
   * @param guestAccountMode effective mode (#1662), PERMANENT while the chosen one is not allowed
   * @param allowedGuestAccountModes the modes the counsellor may choose now
   */
  public record ShareLink(
      AgencyInviteLink link,
      boolean temporaryAccount,
      boolean temporaryAccountAllowed,
      boolean created,
      GuestAccountMode guestAccountMode,
      Set<GuestAccountMode> allowedGuestAccountModes) {}

  /** What a guest's visit led to; call data only once the guest holds a seat. */
  public record Join(
      InviteLinkChatType medium,
      InviteLinkAdmission admission,
      boolean callAdmitted,
      Long knockId,
      GroupChatJoinRequest.Status knockStatus,
      String sourceRoomId,
      String callId,
      String callRoomId,
      String guestMatrixUserId) {

    static Join waiting(InviteLinkChatType medium, GroupChatJoinRequest knock) {
      return new Join(
          medium,
          InviteLinkAdmission.KNOCK,
          false,
          knock.getId(),
          knock.getStatus(),
          null,
          null,
          null,
          null);
    }

    static Join seated(
        InviteLinkChatType medium,
        GroupChatJoinRequest admission,
        String sourceRoomId,
        String callId,
        String callRoomId,
        String guestMatrixUserId) {
      return new Join(
          medium,
          admission == null ? InviteLinkAdmission.DIRECT : InviteLinkAdmission.KNOCK,
          true,
          admission == null ? null : admission.getId(),
          admission == null ? null : admission.getStatus(),
          sourceRoomId,
          callId,
          callRoomId,
          guestMatrixUserId);
    }
  }

  /**
   * The guest is a member of the call's conversation and joins it the normal way. Carries that
   * conversation's session (null for a group call), so the page can open it and join the call there
   * (Dev, 4 Dec 2026: an admitted member was otherwise left outside the call).
   */
  public static class AlreadyInConversationException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final Long sessionId;

    public AlreadyInConversationException(Long sessionId) {
      super("already_conversation_member");
      this.sessionId = sessionId;
    }

    public Long getSessionId() {
      return sessionId;
    }
  }
}
