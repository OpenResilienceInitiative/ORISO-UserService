package de.caritas.cob.userservice.api.service.livechat;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

/**
 * Staging demo, Dec 2026: a live-chat guest inactive longer than the hold window is deleted at
 * once. Read again under the row lock, so a guest accepted or back in the meantime stays.
 */
class LiveChatAccountClaimServiceExpiredQueueTest {

  private final UserRepository users = mock(UserRepository.class);
  private final SessionRepository sessions = mock(SessionRepository.class);
  private final LiveChatInactivityFence inactivity = mock(LiveChatInactivityFence.class);
  private final LiveChatAccountClaimRepository records = mock(LiveChatAccountClaimRepository.class);
  private final LiveChatAccountClaimService claims =
      new LiveChatAccountClaimService(
          inactivity,
          users,
          sessions,
          records,
          mock(ArchivedBeforeCleanupStart.class),
          new GuestAccountRetention(users));
  private final LocalDateTime cutoff = nowInUtc().minusMinutes(15);

  @Test
  void claimsAGuestWhoseOnlyEnquiryWaitedSilentPastTheCutoff() {
    var guest = guestWith(waiting(cutoff.minusMinutes(1)));

    assertThat(claims.claimExpiredQueueCleanup("g", cutoff)).isTrue();
    var claim = ArgumentCaptor.forClass(LiveChatAccountClaim.class);
    var locks = inOrder(inactivity, users, records, sessions);
    locks.verify(inactivity).lockIfPresent("g");
    locks.verify(users).findByUserIdForUpdate("g");
    locks.verify(records).findForUpdate("g");
    locks.verify(sessions).findByUserForUpdate(guest);
    locks.verify(records).save(claim.capture());
    assertThat(claim.getValue().getLifecycle()).isEqualTo(LiveChatAccountLifecycle.CLEANUP_STARTED);
  }

  @Test
  void leavesAGuestWhoCameBackMeanwhile() {
    guestWith(waiting(cutoff.plusSeconds(5)));

    assertThat(claims.claimExpiredQueueCleanup("g", cutoff)).isFalse();
  }

  @Test
  void mixedExpiredAndRefreshedSessionsLeaveNoCleanupClaim() {
    var expired = waiting(cutoff.minusMinutes(1));
    var refreshed = waiting(cutoff.plusSeconds(5));
    var guest = guestWith(expired, waiting(cutoff.minusMinutes(1)));
    when(sessions.findByUserForUpdate(guest)).thenReturn(List.of(expired, refreshed));

    assertThat(claims.claimExpiredQueueCleanup("g", cutoff)).isFalse();

    verify(records, never()).save(any());
  }

  @ParameterizedTest
  @EnumSource(
      value = LiveChatAccountLifecycle.class,
      names = {"PROMOTION_PENDING", "PROMOTED", "FINISH_PENDING", "ANONYMOUS_FINISHED"})
  void leavesGuestWithAnIdentityTransitionEvenWhenItsOnlySessionIsExpired(
      LiveChatAccountLifecycle lifecycle) {
    guestWith(waiting(cutoff.minusMinutes(1)));
    var claim = new LiveChatAccountClaim("g", lifecycle);
    when(records.findForUpdate("g")).thenReturn(Optional.of(claim));

    assertThat(claims.claimExpiredQueueCleanup("g", cutoff)).isFalse();

    assertThat(claim.getLifecycle()).isEqualTo(lifecycle);
    verify(records, never()).save(any());
  }

  @Test
  void leavesAGuestACounsellorTookMeanwhile() {
    var taken = waiting(cutoff.minusMinutes(1));
    taken.setConsultant(new Consultant());
    var guest = guestWith(waiting(cutoff.minusMinutes(1)));
    when(sessions.findByUserForUpdate(guest)).thenReturn(List.of(taken));

    assertThat(claims.claimExpiredQueueCleanup("g", cutoff)).isFalse();

    verify(records, never()).save(any());
  }

  @Test
  void leavesAnyoneWithAnotherConversation() {
    var running = waiting(cutoff.minusMinutes(1));
    running.setStatus(SessionStatus.IN_PROGRESS);
    guestWith(waiting(cutoff.minusMinutes(1)), running);

    assertThat(claims.claimExpiredQueueCleanup("g", cutoff)).isFalse();
  }

  @Test
  void leavesARegisteredAccount() {
    var registered = waiting(cutoff.minusMinutes(1));
    registered.setRegistrationType(RegistrationType.REGISTERED);
    guestWith(registered);

    assertThat(claims.claimExpiredQueueCleanup("g", cutoff)).isFalse();
  }

  private User guestWith(Session... sessions) {
    var guest = new User();
    guest.setSessions(Set.of(sessions));
    when(users.findByUserIdForUpdate("g")).thenReturn(Optional.of(guest));
    when(this.sessions.findByUserForUpdate(guest)).thenReturn(List.of(sessions));
    return guest;
  }

  private static long nextId = 1;

  private static Session waiting(LocalDateTime lastSeen) {
    var session = new Session();
    session.setId(nextId++);
    session.setStatus(SessionStatus.NEW);
    session.setRegistrationType(RegistrationType.ANONYMOUS);
    session.setUpdateDate(lastSeen);
    return session;
  }
}
