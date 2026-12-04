package de.caritas.cob.userservice.api.workflow.delete.service;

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

/**
 * Staging demo, Dec 2026: a live-chat guest inactive longer than the hold window is deleted at
 * once. Read again under the row lock, so a guest accepted or back in the meantime stays.
 */
class AnonymousUserDeletionUnitExpiredQueueTest {

  private final UserRepository users = mock(UserRepository.class);
  private final SessionRepository sessions = mock(SessionRepository.class);
  private final DeleteUserAccountService deletion = mock(DeleteUserAccountService.class);
  private final AnonymousUserDeletionUnit unit =
      new AnonymousUserDeletionUnit(users, sessions, deletion);
  private final LocalDateTime cutoff = nowInUtc().minusMinutes(15);

  @Test
  void deletesAGuestWhoseOnlyEnquiryWaitedSilentPastTheCutoff() {
    var guest = guestWith(waiting(cutoff.minusMinutes(1)));
    when(deletion.performUserDeletion(guest)).thenReturn(List.of());

    assertThat(unit.deleteExpiredQueueGuest("g", cutoff)).isEmpty();
    var locks = inOrder(users, sessions, deletion);
    locks.verify(users).findByUserIdForUpdate("g");
    locks.verify(sessions).findByUserForUpdate(guest);
    locks.verify(deletion).performUserDeletion(guest);
  }

  @Test
  void leavesAGuestWhoCameBackMeanwhile() {
    guestWith(waiting(cutoff.plusSeconds(5)));

    unit.deleteExpiredQueueGuest("g", cutoff);

    verify(deletion, never()).performUserDeletion(any());
  }

  @Test
  void leavesAGuestACounsellorTookMeanwhile() {
    var taken = waiting(cutoff.minusMinutes(1));
    taken.setConsultant(new Consultant());
    var guest = guestWith(waiting(cutoff.minusMinutes(1)));
    when(sessions.findByUserForUpdate(guest)).thenReturn(List.of(taken));

    unit.deleteExpiredQueueGuest("g", cutoff);

    verify(deletion, never()).performUserDeletion(any());
  }

  @Test
  void leavesAnyoneWithAnotherConversation() {
    var running = waiting(cutoff.minusMinutes(1));
    running.setStatus(SessionStatus.IN_PROGRESS);
    guestWith(waiting(cutoff.minusMinutes(1)), running);

    unit.deleteExpiredQueueGuest("g", cutoff);

    verify(deletion, never()).performUserDeletion(any());
  }

  @Test
  void leavesARegisteredAccount() {
    var registered = waiting(cutoff.minusMinutes(1));
    registered.setRegistrationType(RegistrationType.REGISTERED);
    guestWith(registered);

    unit.deleteExpiredQueueGuest("g", cutoff);

    verify(deletion, never()).performUserDeletion(any());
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
