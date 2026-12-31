package de.caritas.cob.userservice.api.service.livechat;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.CustomLocalDateTime;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.session.LiveChatRetention;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Commits mutually exclusive claims before irreversible identity actions. */
@Service
@RequiredArgsConstructor
public class LiveChatAccountClaimService {
  private static final Set<SessionStatus> RUNNING =
      EnumSet.of(SessionStatus.NEW, SessionStatus.IN_PROGRESS);

  private final @NonNull LiveChatInactivityFence inactivity;
  private final @NonNull UserRepository users;
  private final @NonNull SessionRepository sessions;
  private final @NonNull LiveChatAccountClaimRepository records;
  private final @NonNull ArchivedBeforeCleanupStart archivedBeforeCleanupStart;
  private final @NonNull GuestAccountRetention guestAccounts;

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public LiveChatAccountClaim claimConversion(String userId, String intentId, String password) {
    try {
      UUID.fromString(intentId);
    } catch (RuntimeException invalid) {
      throw new BadRequestException("Invalid conversion intent");
    }
    inactivity.requireActive(userId);
    var user = locked(userId);
    if (user.getDeletionLifecycleState()
            != de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.ACTIVE
        || user.getReactivationOperationId() != null)
      throw new ConflictException("Account lifecycle action prevents conversion");
    if (user.getDeleteDate() != null) throw new ConflictException("Account deletion has started");
    if (user.isTemporaryAccount())
      throw new BadRequestException("Temporary direct-link accounts are not eligible");
    var claim = records.findForUpdate(userId).orElse(null);
    inactivity.requirePureAsker(userId);
    if (claim != null) {
      if (claim.getLifecycle() == LiveChatAccountLifecycle.CLEANUP_STARTED
          || claim.getLifecycle() == LiveChatAccountLifecycle.FINISH_PENDING)
        throw new ConflictException("Guest identity transition has started");
      if (claim.getLifecycle() == LiveChatAccountLifecycle.ANONYMOUS_FINISHED) {
        claim.setFinishedOrigin(true);
        claim.setLifecycle(LiveChatAccountLifecycle.PROMOTION_PENDING);
        claim.setIntentId(intentId);
        claim.setCredentialVerifier(ConversionCredentialVerifier.encode(password));
        return records.save(claim);
      }
      if (!intentId.equals(claim.getIntentId()))
        throw new ConflictException("Another conversion was started");
      if (claim.getLifecycle() == LiveChatAccountLifecycle.PROMOTION_PENDING
          && !ConversionCredentialVerifier.matches(password, claim.getCredentialVerifier()))
        throw new ConflictException("Conversion credentials differ");
      return claim;
    }
    if (sessions.findByUser(user).stream()
        .noneMatch(s -> s.getRegistrationType() == RegistrationType.ANONYMOUS))
      throw new BadRequestException("Account has no anonymous Live Chat");
    claim = new LiveChatAccountClaim(userId, LiveChatAccountLifecycle.PROMOTION_PENDING);
    claim.setIntentId(intentId);
    claim.setCredentialVerifier(ConversionCredentialVerifier.encode(password));
    return records.save(claim);
  }

  /**
   * The claim before the login behind a forgotten live chat is locked. Refused when forgotten live
   * chats are not all the person has: counselling at another centre or Träger, a live chat that is
   * still running, or a group chat would be lost with the login (ORISO-Frontend#3066). Read again
   * under the guest and session locks.
   *
   * @param schedule tells which live chats are forgotten and end now as well
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean claimCleanup(String userId, LiveChatSchedule schedule) {
    return claimCleanup(
            userId,
            user ->
                !isCounselledElsewhere(user, sessions.findByUserForUpdate(user), endsNow(schedule)),
            true)
        .isPresent();
  }

  /**
   * Whether an account has more than forgotten live chats. Its login stays, so only the forgotten
   * chat itself may be ended. An earlier claim does not change that; only a conversion in progress
   * goes first.
   */
  @Transactional(readOnly = true)
  public boolean keepsLoginForOtherCounselling(String userId, LiveChatSchedule schedule) {
    if (records.existsByUserIdAndLifecycle(userId, LiveChatAccountLifecycle.PROMOTION_PENDING))
      return false;
    return users
        .findById(userId)
        .filter(user -> isCounselledElsewhere(user, sessions.findByUser(user), endsNow(schedule)))
        .isPresent();
  }

  private static Predicate<Session> endsNow(LiveChatSchedule schedule) {
    return liveChat -> schedule.isDue(liveChat.getUpdateDate());
  }

  /** Whether the login is still needed once the live chats that match {@code endsNow} are over. */
  private boolean isCounselledElsewhere(
      User user, Collection<Session> conversations, Predicate<Session> endsNow) {
    return conversations.stream()
            .anyMatch(
                session ->
                    LiveChatRetention.isRegisteredCounselling(session)
                        || RUNNING.contains(session.getStatus()) && !endsNow.test(session))
        || users.takesPartInGroupChat(user.getUserId());
  }

  /**
   * Whether finishing one live chat by hand leaves the login alone, by the rule for forgotten
   * chats. Temporary accounts have their own lifetime and are not covered.
   */
  private boolean keepsLoginAfterFinishing(User user, Long finishedSessionId) {
    return !user.isTemporaryAccount()
        && isCounselledElsewhere(
            user,
            sessions.findByUser(user),
            session -> Objects.equals(session.getId(), finishedSessionId));
  }

  /**
   * The anonymous clean-up's claim. The candidates were read without locks, and an archived Live
   * Chat can be restored in between (it comes back as ended, its 48 hours start again): under the
   * guest and session locks {@link GuestAccountRetention#accountGoes} must still hold in {@code
   * schedule}, or the guest waits for a later run. {@link #restoreArchivedLiveChat} takes the guest
   * lock first, so a restore and this claim cannot cross.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean claimOverdueCleanup(String userId, LiveChatSchedule schedule) {
    return claimCleanup(
            userId,
            user -> {
              var entries = sessions.findByUserForUpdate(user);
              return guestAccounts.accountGoes(userId, entries, schedule)
                  && entries.stream().noneMatch(archivedBeforeCleanupStart::keeps);
            },
            true)
        .isPresent();
  }

  /**
   * Marks one overdue live chat for deletion whose account stays: the guest kept it
   * (ORISO-Admin#1366), or it has conversations that are not over, registered counselling or a
   * group chat (ORISO-Frontend#3066). The account and its other conversations stay. Checked under
   * the locks {@link #restoreArchivedLiveChat} takes, because the Matrix room goes next and cannot
   * be brought back: a chat restored since the selection is no longer due, a marked one is no
   * longer restored.
   *
   * @return whether the chat is marked now
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean claimOverdueChatOfKeptAccount(Long sessionId, LiveChatSchedule schedule) {
    var userId = sessions.findUserIdBySessionId(sessionId).orElse(null);
    if (userId == null) return false;
    inactivity.lockIfPresent(userId);
    var user = users.findByUserIdForUpdate(userId).orElse(null);
    if (user == null) return false;
    var claim = records.findForUpdate(userId).orElse(null);
    if (claim != null && claim.getLifecycle() == LiveChatAccountLifecycle.PROMOTION_PENDING)
      return false;
    var entries = sessions.findByUserForUpdate(user);
    boolean accountWasKept =
        claim != null && claim.getLifecycle() == LiveChatAccountLifecycle.PROMOTED;
    // Then the whole account goes, in the step before this one.
    if (!accountWasKept && guestAccounts.accountGoes(userId, entries, schedule)) return false;
    if (archivedBeforeCleanupStart.guestsKept(Set.of(userId)).contains(userId)) return false;
    var due =
        entries.stream()
            .filter(session -> session.getId().equals(sessionId))
            .filter(LiveChatRetention::isLiveChat)
            .filter(session -> session.getRegistrationType() == RegistrationType.ANONYMOUS)
            .filter(session -> LiveChatRetention.RETAINED_STATES.contains(session.getStatus()))
            .filter(session -> schedule.isDue(session.getUpdateDate()))
            .findFirst();
    due.ifPresent(
        session -> {
          session.setDeleteDate(CustomLocalDateTime.nowInUtc());
          sessions.save(session);
        });
    return due.isPresent();
  }

  /** Whether the guest finished keeping the account. */
  public boolean accountWasKept(String userId) {
    return records.existsByUserIdAndLifecycle(userId, LiveChatAccountLifecycle.PROMOTED);
  }

  /**
   * Brings an archived Live Chat back as ended (product decision, Dec 2026), unless its clean-up
   * already started: then the guest's data is on its way out and the restore is refused. A chat
   * archived before the clean-up started (#2856) comes back ended as well: no Live Chat reappears
   * as running (Frank, 11 Dec). Its mark goes, and its 48 hours start again with the restore.
   *
   * @param guestUserId the guest's user id, from the caller's read of the session
   * @param callerStillAllowed checks the caller against the locked row, before anything changes: a
   *     handover may have committed since the caller's first check (it throws to refuse)
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void restoreArchivedLiveChat(
      Long sessionId, String guestUserId, Consumer<Session> callerStillAllowed) {
    // The session is first read under its lock: a plain read before would put a copy into this
    // transaction that the locking read hands back unchanged (stale owner, stale version).
    inactivity.lockIfPresent(guestUserId);
    var user =
        users
            .findByUserIdForUpdate(guestUserId)
            .orElseThrow(() -> new NotFoundException("Session with id %s not found.", sessionId));
    // A locking read sees the current claim. A plain read would see the transaction's snapshot
    // and miss a clean-up claim committed just before the guest lock (REPEATABLE READ).
    var claim = records.findForUpdate(guestUserId);
    var locked =
        sessions.findByUserForUpdate(user).stream()
            .filter(entry -> entry.getId().equals(sessionId))
            .findFirst()
            .orElseThrow(() -> new NotFoundException("Session with id %s not found.", sessionId));
    // A handover may have committed since the caller's first check: check again on this row,
    // before anything about the chat is told or changed.
    callerStillAllowed.accept(locked);
    // Review on #1936: an account deletion committed since the caller's first read refuses the
    // restore; the user row is locked above, so a later one waits for it.
    if (user.getDeleteDate() != null) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.ACCOUNT_DELETED, HttpStatus.CONFLICT);
    }
    // CodeRabbit on #1936: a chat deletion committed since the caller's first read refuses the
    // restore with the reason the first check gives (ADR-049 D3); the chat stays in the archive.
    if (locked.isDeletionPending()) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.SESSION_DELETION_PENDING, HttpStatus.CONFLICT);
    }
    if (claim.isPresent() && claim.get().getLifecycle() == LiveChatAccountLifecycle.CLEANUP_STARTED
        || locked.getDeleteDate() != null) {
      throw new ConflictException("The clean-up of this Live Chat has started");
    }
    if (locked.getStatus() != SessionStatus.IN_ARCHIVE) {
      return;
    }
    locked.setStatus(SessionStatus.DONE);
    sessions.save(locked);
    // #2856: restored, it is an ended chat now and goes like one; a later archive is a new one.
    archivedBeforeCleanupStart.forget(sessionId);
  }

  /**
   * The guests among {@code userIds} the clean-up leaves alone for now: they are just keeping their
   * account. Once it is kept, its ended live chats are removed like any other.
   */
  @Transactional(readOnly = true)
  public Set<String> accountsTheCleanUpKeeps(Collection<String> userIds) {
    if (userIds.isEmpty()) {
      return Set.of();
    }
    return StreamSupport.stream(records.findAllById(userIds).spliterator(), false)
        .filter(claim -> claim.getLifecycle() == LiveChatAccountLifecycle.PROMOTION_PENDING)
        .map(LiveChatAccountClaim::getUserId)
        .collect(Collectors.toSet());
  }

  /** The claim on the account of a guest who went silent in the queue; see {@link #expired}. */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean claimExpiredQueueCleanup(String userId, LocalDateTime holdCutoff) {
    return claimCleanup(
            userId,
            user ->
                expired(sessions.findByUserForUpdate(user), holdCutoff)
                    && !guestAccounts.keepsAccount(userId),
            false)
        .isPresent();
  }

  /**
   * For a guest who went silent in the queue but keeps the account for a group chat
   * (ORISO-Frontend#3066): marks only the waiting chats for deletion, under the same locks.
   *
   * @return the ids of the chats marked now or before
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public List<Long> claimExpiredQueueChatsOfKeptAccount(String userId, LocalDateTime holdCutoff) {
    inactivity.lockIfPresent(userId);
    var user = users.findByUserIdForUpdate(userId).orElse(null);
    if (user == null || records.findForUpdate(userId).isPresent()) return List.of();
    var entries = sessions.findByUserForUpdate(user);
    if (!expired(entries, holdCutoff) || !guestAccounts.keepsAccount(userId)) return List.of();
    entries.stream()
        .filter(session -> session.getDeleteDate() == null)
        .forEach(
            session -> {
              session.setDeleteDate(CustomLocalDateTime.nowInUtc());
              sessions.save(session);
            });
    return entries.stream().map(Session::getId).toList();
  }

  /** Whether every conversation is a queue entry nobody took and nobody came back to. */
  private static boolean expired(Collection<Session> entries, LocalDateTime holdCutoff) {
    return !entries.isEmpty()
        && entries.stream()
            .allMatch(
                session ->
                    session.getStatus() == SessionStatus.NEW
                        && session.getRegistrationType() == RegistrationType.ANONYMOUS
                        && session.getConsultant() == null
                        && session.getUpdateDate() != null
                        && session.getUpdateDate().isBefore(holdCutoff));
  }

  public boolean hasCleanupStarted(String userId) {
    return records.existsByUserIdAndLifecycle(userId, LiveChatAccountLifecycle.CLEANUP_STARTED);
  }

  /**
   * Checks eligibility under the guest and session locks, then commits the claim before external
   * identity deletion starts. Waiting and accepting must respect the claim even when the later
   * deletion transaction rolls back.
   */
  private Optional<User> claimCleanup(
      String userId, Predicate<User> stillEligible, boolean allowFinishedClaim) {
    inactivity.lockIfPresent(userId);
    var user = users.findByUserIdForUpdate(userId).orElse(null);
    if (user == null) return Optional.empty();
    var claim = records.findForUpdate(userId).orElse(null);
    if (claim != null
        && claim.getLifecycle() != LiveChatAccountLifecycle.CLEANUP_STARTED
        && !(allowFinishedClaim
            && (claim.getLifecycle() == LiveChatAccountLifecycle.ANONYMOUS_FINISHED
                || claim.getLifecycle() == LiveChatAccountLifecycle.FINISH_PENDING))) {
      return Optional.empty();
    }
    if (!stillEligible.test(user)) return Optional.empty();

    if (claim == null) {
      records.save(new LiveChatAccountClaim(userId, LiveChatAccountLifecycle.CLEANUP_STARTED));
    } else if (claim.getLifecycle() != LiveChatAccountLifecycle.CLEANUP_STARTED) {
      claim.setLifecycle(LiveChatAccountLifecycle.CLEANUP_STARTED);
      records.save(claim);
    }
    return Optional.of(user);
  }

  public enum FinishMode {
    CONVERTIBLE_FINISH,
    LEGACY_DISABLE,
    KEEP_IDENTITY
  }

  /**
   * Claims the reason before disable; legacy lifecycle gaps cannot become reactivation proof. The
   * login stays, and nothing is claimed, while the person is counselled elsewhere
   * (ORISO-Frontend#3066): the rule of {@link #claimCleanup(String, LiveChatSchedule)}.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public FinishMode claimNormalFinish(String userId, Long finishedSessionId) {
    var inactivityStates = inactivity.lockIfPresent(userId);
    var user = locked(userId);
    var claim = records.findForUpdate(userId).orElse(null);
    if (claim != null
        && (claim.getLifecycle() == LiveChatAccountLifecycle.PROMOTION_PENDING
            || claim.getLifecycle() == LiveChatAccountLifecycle.PROMOTED
            || claim.getLifecycle() == LiveChatAccountLifecycle.ANONYMOUS_FINISHED))
      return FinishMode.KEEP_IDENTITY;
    boolean eligible =
        inactivityStates.size() == 1
            && "ACTIVE".equals(inactivityStates.getFirst())
            && user.getDeleteDate() == null
            && !user.isTemporaryAccount()
            && user.getDeletionLifecycleState()
                == de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState
                    .ACTIVE
            && user.getReactivationOperationId() == null;
    if (claim != null && claim.getLifecycle() == LiveChatAccountLifecycle.FINISH_PENDING) {
      if (!eligible) throw new ConflictException("Account lifecycle action prevents finishing");
      return FinishMode.CONVERTIBLE_FINISH;
    }
    if (claim != null && claim.getLifecycle() == LiveChatAccountLifecycle.CLEANUP_STARTED)
      return FinishMode.LEGACY_DISABLE;
    if (claim != null) throw new ConflictException("Account lifecycle action prevents finishing");
    if (sessions.findByUser(user).stream()
        .noneMatch(s -> s.getRegistrationType() == RegistrationType.ANONYMOUS))
      throw new ConflictException("Account has no anonymous Live Chat");
    if (keepsLoginAfterFinishing(user, finishedSessionId)) return FinishMode.KEEP_IDENTITY;
    records.save(
        new LiveChatAccountClaim(
            userId,
            eligible
                ? LiveChatAccountLifecycle.FINISH_PENDING
                : LiveChatAccountLifecycle.CLEANUP_STARTED));
    return eligible ? FinishMode.CONVERTIBLE_FINISH : FinishMode.LEGACY_DISABLE;
  }

  /**
   * Explicit self/admin deletion remains permitted after promotion but wins before external
   * disable.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void claimIntentionalDeletion(String userId) {
    inactivity.lockIfPresent(userId);
    var user = locked(userId);
    var claim = records.findForUpdate(userId).orElse(null);
    if (claim != null
        && (claim.getLifecycle() == LiveChatAccountLifecycle.PROMOTION_PENDING
            || claim.getLifecycle() == LiveChatAccountLifecycle.FINISH_PENDING))
      throw new ConflictException("Live Chat identity transition is in progress");
    if (claim != null) {
      claim.setLifecycle(LiveChatAccountLifecycle.CLEANUP_STARTED);
      records.save(claim);
    } else if (sessions.findByUser(user).stream()
        .anyMatch(s -> s.getRegistrationType() == RegistrationType.ANONYMOUS)) {
      records.save(new LiveChatAccountClaim(userId, LiveChatAccountLifecycle.CLEANUP_STARTED));
    }
  }

  /**
   * Serialize direct identity deactivation with promotion, including after the last Live Chat.
   * Refused while the person takes part in a group chat: the login stays for it
   * (ORISO-Frontend#3066).
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean claimIdentityDeactivation(String userId) {
    return claimIdentityDeactivation(userId, user -> guestAccounts.keepsForGroupChat(userId));
  }

  /**
   * The same for a live chat of a registered or temporary account that is finished by hand. Refused
   * while the person is counselled elsewhere, as in {@link #claimNormalFinish}.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean claimIdentityDeactivationAfterFinish(String userId, Long finishedSessionId) {
    return claimIdentityDeactivation(
        userId, user -> keepsLoginAfterFinishing(user, finishedSessionId));
  }

  private boolean claimIdentityDeactivation(String userId, Predicate<User> keepsLogin) {
    inactivity.lockIfPresent(userId);
    var user = users.findByUserIdForUpdate(userId).orElse(null);
    if (user == null) return false;
    var claim = records.findForUpdate(userId).orElse(null);
    if (claim != null) return claim.getLifecycle() == LiveChatAccountLifecycle.CLEANUP_STARTED;
    if (keepsLogin.test(user)) return false;
    if (sessions.findByUser(user).stream()
        .anyMatch(s -> s.getRegistrationType() == RegistrationType.ANONYMOUS)) {
      records.save(new LiveChatAccountClaim(userId, LiveChatAccountLifecycle.CLEANUP_STARTED));
    }
    return true;
  }

  public record Status(String userId, String state, String intentId, boolean finishedOrigin) {}

  @Transactional(readOnly = true)
  public Status status(String userId) {
    var claim = records.findById(userId);
    if (claim.isPresent()) {
      return new Status(
          userId,
          claim.get().getLifecycle().name(),
          claim.get().getIntentId(),
          claim.get().isFinishedOrigin());
    }
    var user = users.findById(userId).orElseThrow(() -> new NotFoundException("Account not found"));
    boolean eligible =
        !user.isTemporaryAccount()
            && user.getDeleteDate() == null
            && sessions.findByUser(user).stream()
                .anyMatch(s -> s.getRegistrationType() == RegistrationType.ANONYMOUS);
    if (eligible) return new Status(userId, "ELIGIBLE", null, false);
    return new Status(
        userId,
        !user.isTemporaryAccount() && user.getDeleteDate() == null
            ? "ALREADY_REGISTERED"
            : "NOT_ELIGIBLE",
        null,
        false);
  }

  private User locked(String userId) {
    return users
        .findByUserIdForUpdate(userId)
        .orElseThrow(() -> new NotFoundException("Account not found"));
  }
}
