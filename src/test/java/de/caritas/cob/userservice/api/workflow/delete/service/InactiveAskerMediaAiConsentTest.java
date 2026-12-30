package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.*;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;

/**
 * Unlike the hard deletion, the inactivity deletion does not mark the account row first, so a
 * consent can still be written until the row is gone (ORISO-Frontend #2976).
 */
class InactiveAskerMediaAiConsentTest {

  @Test
  void consentsAreRemovedOnceMoreAfterTheAccountRowIsGone() {
    var users = mock(UserRepository.class);
    var user = new User();
    user.setUserId("inactive-1");
    when(users.findById("inactive-1")).thenReturn(Optional.of(user));
    try (var context = new StaticApplicationContext()) {
      List.<Class<? extends ActionCommand<AskerDeletionWorkflowDTO>>>of(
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
              PublishAskerDeletedEventAction.class)
          .forEach(
              action ->
                  context.getBeanFactory().registerSingleton(action.getSimpleName(), mock(action)));

      assertThat(
              new InactiveAskerDeletionService(users, new ActionsRegistry(context))
                  .delete("inactive-1"))
          .isEmpty();

      var order =
          inOrder(
              context.getBean(DeleteDatabaseAskerAction.class),
              context.getBean(DeleteAskerMediaAiConsentsAction.class));
      order.verify(context.getBean(DeleteDatabaseAskerAction.class)).execute(any());
      order.verify(context.getBean(DeleteAskerMediaAiConsentsAction.class)).execute(any());
    }
  }
}
