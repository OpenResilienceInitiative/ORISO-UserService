package de.caritas.cob.userservice.api.service.deletionsettings;

import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * The deletion values of the "Löschen" card (ADR-049 D7). Each has a stable key (the log and the
 * "Gilt seit" link use it), its default (the DSGVO-Defaults column), its allowed range, whom a
 * change affects (D2), and whether a deletion job reads it yet. Only the mail read window after an
 * advice seeker's deletion is applied today. The group-chat read window is looked up by chat type,
 * but no deletion reaches it yet: an advice seeker deletes only their own 1:1 chats, and a
 * self-help group's session belongs to no advice seeker. The others are stored and logged so the
 * card and the log are complete, and are wired to their jobs in follow-ups.
 */
@Getter
@RequiredArgsConstructor
public enum DeletionSettingKey {
  MAIL_READ_WINDOW(
      "deletion.chatType.MAIL.readWindow",
      Duration.ofDays(14),
      Duration.ofMinutes(1),
      Duration.ofDays(30),
      AppliesTo.NEW_ADVICE_SEEKERS,
      true),
  MAIL_RETENTION(
      "deletion.chatType.MAIL.retention",
      Duration.ofDays(365),
      Duration.ofDays(1),
      Duration.ofDays(3650),
      AppliesTo.NEW_ADVICE_SEEKERS,
      false),
  /**
   * The promised upper limit for a finished live chat (decided 2026-12-12). ADR-044 deletes after
   * 47 h (2,820 min, {@code user.anonymous.deleteworkflow.periodMinutes}) with an hourly job, so
   * the chat is gone within these 48 h; whoever wires this value to that job keeps the job interval
   * below it.
   */
  LIVE_CHAT_RETENTION(
      "deletion.chatType.LIVE_CHAT.retention",
      Duration.ofHours(48),
      Duration.ofHours(1),
      Duration.ofDays(30),
      AppliesTo.NEW_ADVICE_SEEKERS,
      false),
  /** Not in effect until a self-help member's deletion reaches it (review on #1941). */
  GROUP_CHAT_READ_WINDOW(
      "deletion.chatType.GROUP_CHAT.readWindow",
      Duration.ofDays(14),
      Duration.ofMinutes(1),
      Duration.ofDays(30),
      AppliesTo.NEW_ADVICE_SEEKERS,
      false),
  GROUP_CHAT_RETENTION(
      "deletion.chatType.GROUP_CHAT.retention",
      Duration.ofDays(30),
      Duration.ofDays(1),
      Duration.ofDays(3650),
      AppliesTo.NEW_ADVICE_SEEKERS,
      false),
  INTERNAL_GROUP_CHAT_RETENTION(
      "deletion.chatType.INTERNAL_GROUP_CHAT.retention",
      Duration.ofDays(90),
      Duration.ofDays(1),
      Duration.ofDays(3650),
      AppliesTo.STAFF_IMMEDIATELY,
      false),
  DELETED_ADVICE_SEEKER_NOTICE(
      "deletion.deletedAdviceSeekerNotice",
      Duration.ofDays(30),
      Duration.ofDays(1),
      Duration.ofDays(365),
      AppliesTo.STAFF_IMMEDIATELY,
      false);

  /** ADR-049 D2: whom a change affects. */
  public enum AppliesTo {
    STAFF_IMMEDIATELY,
    NEW_ADVICE_SEEKERS
  }

  public static final String GROUP = "DELETION";

  private final String key;
  private final Duration defaultValue;
  private final Duration min;
  private final Duration max;
  private final AppliesTo appliesTo;
  private final boolean inEffect;

  public static Optional<DeletionSettingKey> fromKey(String key) {
    return Arrays.stream(values()).filter(k -> k.key.equals(key)).findFirst();
  }
}
