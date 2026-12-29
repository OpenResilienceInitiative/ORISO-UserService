package de.caritas.cob.userservice.api.service.archive;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.service.notification.GroupChatLifecycleNotificationService;
import de.caritas.cob.userservice.api.service.notification.GroupChatNotificationRecipientService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** Review of ORISO-UserService#2025: a notice that could not be written is not lost. */
@ExtendWith(MockitoExtension.class)
class CircleCancellationNoticesTest {

  @Mock ChatRepository chats;
  @Mock GroupChatNotificationRecipientService recipients;
  @Mock GroupChatLifecycleNotificationService notifications;

  private final Chat circle =
      Chat.builder()
          .id(42L)
          .topic("Circle")
          .initialStartDate(LocalDateTime.of(2026, 12, 1, 10, 0))
          .startDate(LocalDateTime.of(2026, 12, 29, 10, 0))
          .cancellationNoticeOwedBy("owner")
          .cancellationNoticeOwedSince(LocalDateTime.of(2026, 12, 29, 9, 0))
          .build();
  private CircleCancellationNotices notices;

  @BeforeEach
  void setUp() {
    circle.setMatrixRoomId("!room");
    notices = new CircleCancellationNotices(chats, recipients, notifications, Clock.systemUTC());
  }

  @Test
  void publish_tellsEverybodyButTheOneWhoDeletedIt() {
    when(recipients.resolveRecipientIds(circle)).thenReturn(List.of("owner", "member"));
    when(notifications.createCancelledNotifications(
            42L, null, null, "!room", null, false, List.of("member")))
        .thenReturn(true);

    notices.publish(circle, "owner");

    verify(chats).settleCancellationNotice(42L);
  }

  @Test
  void publish_staysOwed_whenTheRecipientsCannotBeRead() {
    when(recipients.resolveRecipientIds(circle)).thenThrow(new IllegalStateException("down"));

    assertThatCode(() -> notices.publish(circle, "owner")).doesNotThrowAnyException();

    verify(chats, never()).settleCancellationNotice(anyLong());
  }

  @Test
  void publish_staysOwed_whenOneRecipientHasNoNoticeYet() {
    when(recipients.resolveRecipientIds(circle)).thenReturn(List.of("member"));
    when(notifications.createCancelledNotifications(
            any(), any(), any(), any(), any(), anyBoolean(), any()))
        .thenReturn(false);

    notices.publish(circle, "owner");

    verify(chats, never()).settleCancellationNotice(anyLong());
  }

  @Test
  void publishOwed_writesWhatIsMissing_exceptForTheOneWhoDeletedIt() {
    when(chats.findById(42L)).thenReturn(Optional.of(circle));
    when(recipients.resolveRecipientIds(circle)).thenReturn(List.of("owner", "member"));
    when(notifications.createCancelledNotifications(
            42L, null, null, "!room", null, false, List.of("member")))
        .thenReturn(true);

    notices.publishOwed(42L);

    verify(chats).settleCancellationNotice(42L);
  }

  @Test
  void publishOwed_doesNothing_whenTheyWereWrittenMeanwhile() {
    circle.setCancellationNoticeOwedSince(null);
    when(chats.findById(42L)).thenReturn(Optional.of(circle));

    notices.publishOwed(42L);

    verifyNoInteractions(recipients, notifications);
  }
}
