package de.caritas.cob.userservice.api.service.notification;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.CircleKind;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.HandedOver;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CircleTakeoverNotificationServiceTest {

  private static final HandedOver TEAM_CHAT =
      new HandedOver(8L, CircleKind.TEAM_CHAT, "!room", "new");

  @Mock private GroupChatLifecycleNotificationService feed;
  @Mock private SupervisorAddedEmailNotificationService mails;
  @Mock private ConsultantRepository consultants;
  @InjectMocks private CircleTakeoverNotificationService service;

  @Test
  void theNewOwnerIsToldInTheAppAndByMail() {
    var newOwner = new Consultant();
    when(consultants.findByIdAndDeleteDateIsNull("new")).thenReturn(Optional.of(newOwner));

    service.notifyNewOwner(TEAM_CHAT, "former");

    verify(feed).createTakenOverNotification(8L, "!room", true, "former", "new");
    verify(mails).notifyCircleTakenOver(newOwner, true);
  }

  /** The account is deleted by then; an error would tell the admin otherwise. */
  @Test
  void aNoticeThatFailsIsNoFailedDeletion() {
    when(consultants.findByIdAndDeleteDateIsNull("new")).thenReturn(Optional.of(new Consultant()));
    doThrow(new IllegalStateException("down"))
        .when(mails)
        .notifyCircleTakenOver(any(), anyBoolean());

    assertThatCode(() -> service.notifyNewOwner(TEAM_CHAT, "former")).doesNotThrowAnyException();
  }
}
