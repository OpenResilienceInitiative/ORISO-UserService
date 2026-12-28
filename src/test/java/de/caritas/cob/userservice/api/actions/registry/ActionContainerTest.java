package de.caritas.cob.userservice.api.actions.registry;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.actions.session.DeactivateSessionActionCommand;
import de.caritas.cob.userservice.api.actions.session.PostMatrixUserLeftMessageActionCommand;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.service.session.SessionService;
import java.util.NoSuchElementException;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ActionContainerTest {

  @Test
  void addActionToExecute_Should_throwNoSuchElementException_When_actionClassDoesNotExist() {
    Set<ActionCommand<Session>> sessionActionCommand =
        Set.of(new DeactivateSessionActionCommand(mock(SessionService.class)));
    ActionContainer<Session> actionContainer = new ActionContainer<>(sessionActionCommand);

    assertThrows(
        NoSuchElementException.class,
        () -> actionContainer.addActionToExecute(PostMatrixUserLeftMessageActionCommand.class));
  }

  @Test
  void addActionToExecute_Should_doNothing_When_noActionToExecuteIsInitialized() {
    Set<ActionCommand<Session>> sessionActionCommand =
        Set.of(new DeactivateSessionActionCommand(mock(SessionService.class)));
    Session session = mock(Session.class);

    new ActionContainer<>(sessionActionCommand).executeActions(session);

    verifyNoInteractions(session);
  }

  @Test
  void addActionToExecute_Should_executeAction_When_actionToExecuteIsInitialized() {
    ActionCommand<Session> sessionActionCommand = mock(DeactivateSessionActionCommand.class);
    Session session = mock(Session.class);

    new ActionContainer<>(Set.of(sessionActionCommand))
        .addActionToExecute(DeactivateSessionActionCommand.class)
        .executeActions(session);

    verify(sessionActionCommand, times(1)).execute(session);
  }

  @Test
  void executeActions_Should_leaveOutTheRest_When_theCallerMayNotGoOn() {
    var calls = new java.util.ArrayList<String>();
    class First implements de.caritas.cob.userservice.api.actions.ActionCommand<String> {
      @Override
      public void execute(String target) {
        calls.add("first");
      }
    }
    class Second implements de.caritas.cob.userservice.api.actions.ActionCommand<String> {
      @Override
      public void execute(String target) {
        calls.add("second");
      }
    }
    var container =
        new ActionContainer<String>(java.util.Set.of(new First(), new Second()))
            .addActionToExecute(First.class)
            .addActionToExecute(Second.class);
    var held = java.util.List.of(true, false).iterator();

    org.assertj.core.api.Assertions.assertThat(container.executeActions("x", held::next)).isFalse();

    org.assertj.core.api.Assertions.assertThat(calls).containsExactly("first");
  }

  @Test
  void executeActions_Should_executeNothing_When_theCallerMayNotEvenStart() {
    ActionCommand<Session> command = mock(DeactivateSessionActionCommand.class);
    Session session = mock(Session.class);
    var container =
        new ActionContainer<>(Set.of(command))
            .addActionToExecute(DeactivateSessionActionCommand.class);

    org.assertj.core.api.Assertions.assertThat(container.executeActions(session, () -> false))
        .isFalse();

    verifyNoInteractions(command);
  }

  @Test
  void executeActions_Should_runEveryActionInOrderAndSaySo_When_theCallerMayAlwaysGoOn() {
    var calls = new java.util.ArrayList<String>();
    class First implements de.caritas.cob.userservice.api.actions.ActionCommand<String> {
      @Override
      public void execute(String target) {
        calls.add("first");
      }
    }
    class Second implements de.caritas.cob.userservice.api.actions.ActionCommand<String> {
      @Override
      public void execute(String target) {
        calls.add("second");
      }
    }
    var container =
        new ActionContainer<String>(java.util.Set.of(new First(), new Second()))
            .addActionToExecute(First.class)
            .addActionToExecute(Second.class);

    org.assertj.core.api.Assertions.assertThat(container.executeActions("x", () -> true)).isTrue();

    org.assertj.core.api.Assertions.assertThat(calls).containsExactly("first", "second");
  }
}
