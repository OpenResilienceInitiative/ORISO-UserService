package de.caritas.cob.userservice.api.service.notification;

import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.CircleKind;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.HandedOver;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Tells the new owner of a circle or team chat, in the app and by mail, that it is theirs since its
 * former owner's account was deleted (ORISO-Frontend#2974). Only the new owner is told; everybody
 * else sees the new lead in the chat.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CircleTakeoverNotificationService {

  private final @NonNull GroupChatLifecycleNotificationService lifecycleNotifications;
  private final @NonNull SupervisorAddedEmailNotificationService staffMails;
  private final @NonNull ConsultantRepository consultantRepository;

  /** Call once the takeover has committed. Never throws: the account is deleted either way. */
  public void notifyNewOwner(HandedOver circle, String formerOwnerId) {
    var teamChat = circle.kind() == CircleKind.TEAM_CHAT;
    try {
      lifecycleNotifications.createTakenOverNotification(
          circle.id(), circle.roomId(), teamChat, formerOwnerId, circle.newOwnerId());
      consultantRepository
          .findByIdAndDeleteDateIsNull(circle.newOwnerId())
          .ifPresent(newOwner -> staffMails.notifyCircleTakenOver(newOwner, teamChat));
    } catch (RuntimeException failure) {
      log.warn(
          "The new owner of group chat {} could not be told ({})",
          circle.id(),
          failure.getClass().getSimpleName());
    }
  }
}
