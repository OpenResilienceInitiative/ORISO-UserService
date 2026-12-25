package de.caritas.cob.userservice.api.facade;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.service.archive.PendingCircleDeletionService;
import de.caritas.cob.userservice.api.service.notification.GroupChatLifecycleNotificationService;
import de.caritas.cob.userservice.api.service.notification.GroupChatNotificationRecipientService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DeleteCircleFacadeTest {

  @Mock PendingCircleDeletionService pendingCircleDeletionService;
  @Mock GroupChatNotificationRecipientService notificationRecipientService;
  @Mock GroupChatLifecycleNotificationService lifecycleNotificationService;
  @InjectMocks DeleteCircleFacade facade;

  private final Consultant owner = new Consultant();
  private final Chat circle =
      Chat.builder()
          .id(42L)
          .topic("Circle")
          .initialStartDate(LocalDateTime.of(2026, 12, 1, 10, 0))
          .startDate(LocalDateTime.of(2026, 12, 29, 10, 0))
          .build();

  @BeforeEach
  void setUp() {
    owner.setId("owner");
    circle.setMatrixRoomId("!room");
  }

  @Test
  void deleteCircle_tellsEverybodyButTheOwner() {
    when(pendingCircleDeletionService.schedule(42L, owner)).thenReturn(Optional.of(circle));
    when(notificationRecipientService.resolveRecipientIds(circle))
        .thenReturn(List.of("owner", "member"));

    facade.deleteCircle(42L, owner);

    verify(lifecycleNotificationService)
        .createCancelledNotifications(42L, null, null, "!room", null, false, List.of("member"));
  }

  @Test
  void deleteCircle_again_tellsNobody() {
    when(pendingCircleDeletionService.schedule(42L, owner)).thenReturn(Optional.empty());

    facade.deleteCircle(42L, owner);

    verifyNoInteractions(notificationRecipientService, lifecycleNotificationService);
  }

  @Test
  void deleteCircle_staysDeleted_whenANoticeFails() {
    when(pendingCircleDeletionService.schedule(42L, owner)).thenReturn(Optional.of(circle));
    when(notificationRecipientService.resolveRecipientIds(circle)).thenReturn(List.of("member"));
    doThrow(new IllegalStateException("down"))
        .when(lifecycleNotificationService)
        .createCancelledNotifications(any(), any(), any(), any(), any(), anyBoolean(), any());

    assertThatCode(() -> facade.deleteCircle(42L, owner)).doesNotThrowAnyException();
  }
}
