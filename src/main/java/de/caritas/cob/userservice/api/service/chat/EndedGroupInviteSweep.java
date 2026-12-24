package de.caritas.cob.userservice.api.service.chat;

import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Deletes the traces of ended groups once their retention period is over (#1484). */
@Component
@RequiredArgsConstructor
@Slf4j
public class EndedGroupInviteSweep {

  private final @NonNull GroupSeriesEndService seriesEnd;

  @Scheduled(
      fixedDelayString = "${group.chat.ended-invite.sweep-delay-ms:3600000}",
      initialDelayString = "${group.chat.ended-invite.sweep-delay-ms:3600000}")
  public void sweep() {
    int deleted = seriesEnd.deleteExpired();
    if (deleted > 0) {
      log.info("Deleted {} expired ended-group link trace(s)", deleted);
    }
  }
}
