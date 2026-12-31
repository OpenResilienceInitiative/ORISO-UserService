package de.caritas.cob.userservice.api.workflow.delete.service;

import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Keeps a counsellor's account while its hard deletion would take a self-help circle or an internal
 * team chat with it too early (ORISO-Frontend#2974). The account deletion purges every chat the
 * account still owns.
 *
 * <p>A circle nobody decided about never goes before the ordinary 48 hours, whichever way it came
 * to the account. A circle that was deleted together with the account is left to its own minute
 * run, which sends the cancellation mails first. After an hour the account's own run deletes it
 * too; while a chat room cannot be purged, both keep the circle and the account row and try again.
 */
@Component
@RequiredArgsConstructor
public class ConsultantCircleDeletionGate {

  static final Duration OWN_RUN_GRACE = Duration.ofHours(1);

  private final @NonNull ChatRepository chatRepository;
  private final @NonNull DeletionLifecycleService deletionLifecycleService;

  public boolean holdsBack(Consultant consultant) {
    var now = LocalDateTime.now(ZoneOffset.UTC);
    return chatRepository.findByChatOwnerId(consultant.getId()).stream()
        .filter(chat -> StaffCircleService.isCircle(chat) || StaffCircleService.isTeamChat(chat))
        .anyMatch(
            circle ->
                circle.isDeletionPending()
                    ? waitsForItsOwnRun(circle, consultant, now)
                    : now.isBefore(deletionLifecycleService.endOfOrdinaryWindow(consultant)));
  }

  private static boolean waitsForItsOwnRun(Chat circle, Consultant consultant, LocalDateTime now) {
    var due = circle.getDeletionDueAt();
    var accountDue = consultant.getDeletionReadOnlyUntil();
    return accountDue != null && !due.isAfter(accountDue) && due.plus(OWN_RUN_GRACE).isAfter(now);
  }
}
