package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.*;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;

/**
 * Unlike the hard deletion, the inactivity deletion does not mark the account row first, so a
 * consent can still be written until the row is gone (ORISO-Frontend #2976).
 */
class InactiveAskerMediaAiConsentTest {

  private static final List<Class<? extends ActionCommand<AskerDeletionWorkflowDTO>>> ACTIONS =
      List.of(
          DeleteMatrixAskerAction.class,
          DeleteAskerCallIdentitiesAction.class,
          DeleteAskerRoomsAndSessionsAction.class,
          DeleteDatabaseAskerAgencyAction.class,
          DeleteAnonymousRegistryIdAction.class,
          DeleteAskerDraftMessagesAction.class,
          DeleteAskerEventNotificationsAction.class,
          DeleteAskerMediaAiConsentsAction.class,
          DeleteKeycloakAskerAction.class,
          DeleteDatabaseAskerAction.class,
          PublishAskerDeletedEventAction.class);

  private final UserRepository users = mock(UserRepository.class);
  private final StaticApplicationContext context = new StaticApplicationContext();

  @BeforeEach
  void setUp() {
    var user = new User();
    user.setUserId("inactive-1");
    when(users.findById("inactive-1")).thenReturn(Optional.of(user));
    ACTIONS.forEach(
        action -> context.getBeanFactory().registerSingleton(action.getSimpleName(), mock(action)));
  }

  @AfterEach
  void tearDown() {
    context.close();
  }

  @Test
  void consentsAreRemovedBeforeTheIdentityAndOnceMoreAfterTheAccountRowIsGone() {
    assertThat(delete()).isEmpty();

    var consents = context.getBean(DeleteAskerMediaAiConsentsAction.class);
    var identity = context.getBean(DeleteKeycloakAskerAction.class);
    var row = context.getBean(DeleteDatabaseAskerAction.class);
    var order = inOrder(consents, identity, row);
    order.verify(consents).execute(any());
    order.verify(identity).execute(any());
    order.verify(row).execute(any());
    order.verify(consents).execute(any());
    order.verifyNoMoreInteractions();
  }

  @Test
  void identityAndAccountRowStayWhenTheConsentsCannotBeRemoved() {
    var consents = context.getBean(DeleteAskerMediaAiConsentsAction.class);
    doAnswer(
            call -> {
              call.<AskerDeletionWorkflowDTO>getArgument(0)
                  .getDeletionWorkflowErrors()
                  .add(DeletionWorkflowError.builder().identifier("inactive-1").build());
              return null;
            })
        .when(consents)
        .execute(any());

    assertThat(delete()).hasSize(1);

    verify(consents).execute(any());
    verify(context.getBean(DeleteKeycloakAskerAction.class), never()).execute(any());
    verify(context.getBean(DeleteDatabaseAskerAction.class), never()).execute(any());
  }

  @Test
  void theDeletionIsAnnouncedEvenWhenTheSecondConsentCleanupFails() {
    doNothing()
        .doAnswer(
            call -> {
              call.<AskerDeletionWorkflowDTO>getArgument(0)
                  .getDeletionWorkflowErrors()
                  .add(DeletionWorkflowError.builder().identifier("inactive-1").build());
              return null;
            })
        .when(context.getBean(DeleteAskerMediaAiConsentsAction.class))
        .execute(any());

    assertThat(delete()).as("the failure is still reported, so it is retried").hasSize(1);

    verify(context.getBean(PublishAskerDeletedEventAction.class)).execute(any());
  }

  private List<DeletionWorkflowError> delete() {
    return new InactiveAskerDeletionService(users, new ActionsRegistry(context))
        .delete("inactive-1");
  }
}
