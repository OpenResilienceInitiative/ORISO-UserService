package de.caritas.cob.userservice.api.facade;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.service.archive.CircleCancellationNotices;
import de.caritas.cob.userservice.api.service.archive.PendingCircleDeletionService;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** "Gesprächskreis löschen" (ORISO-Frontend#2730): the owner deletes a circle via the archive. */
@Service
@RequiredArgsConstructor
public class DeleteCircleFacade {

  private final @NonNull PendingCircleDeletionService pendingCircleDeletionService;
  private final @NonNull CircleCancellationNotices cancellationNotices;

  /**
   * Not transactional: the notices are written once the deletion has committed, so nobody reads of
   * a cancellation that was rolled back; one that fails is tried again by the minute run. The mails
   * belong to the deletion and are queued with it.
   */
  public void deleteCircle(Long chatId, Consultant caller) {
    pendingCircleDeletionService
        .schedule(chatId, caller)
        .ifPresent(circle -> publishCancelled(circle, caller.getId()));
  }

  /** One notice per person for the whole circle; whoever deleted it needs none (FE#1211). */
  public void publishCancelled(Chat circle, String deletedById) {
    cancellationNotices.publish(circle, deletedById);
  }
}
