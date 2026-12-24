package de.caritas.cob.userservice.api.service.deletionsettings;

import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * The deletion values of the "Löschen" card (ADR-049 D7). Each has a stable key (the log and the
 * "Gilt seit" link use it), its default (the DSGVO-Defaults column), its allowed range, whom a
 * change affects (D2), whether a deletion job reads it yet, and whether it can be switched off.
 * Every period starts at "immediately" (decided 2026-12-22), except the end of a forgotten live
 * chat. A read window cannot be off: the advice seeker's deletion would then never be carried out.
 * Applied today are the mail read window after an advice seeker's deletion, both live chat values
 * and the case handover retention. The group-chat read window is looked up by chat type, but no
 * deletion reaches it yet: an advice seeker deletes only their own 1:1 chats, and a self-help
 * group's session belongs to no advice seeker. The others are stored and logged so the card and the
 * log are complete, and are wired to their jobs in follow-ups.
 */
@Getter
@RequiredArgsConstructor
public enum DeletionSettingKey {
  MAIL_READ_WINDOW(
      "deletion.chatType.MAIL.readWindow",
      Duration.ofDays(14),
      Duration.ZERO,
      Duration.ofDays(30),
      AppliesTo.NEW_ADVICE_SEEKERS,
      true,
      false),
  MAIL_RETENTION(
      "deletion.chatType.MAIL.retention",
      Duration.ofDays(365),
      Duration.ZERO,
      Duration.ofDays(3650),
      AppliesTo.NEW_ADVICE_SEEKERS,
      false,
      true),
  /**
   * When a forgotten live chat ends, counted from its last status change, so in practice from its
   * acceptance (ORISO-Admin#1366). Its deletion period starts then. "Immediately" would end every
   * running chat and "off" would keep forgotten chats for good, so neither is offered.
   */
  LIVE_CHAT_END_AFTER(
      "deletion.chatType.LIVE_CHAT.endAfter",
      Duration.ofHours(6),
      Duration.ofHours(1),
      Duration.ofHours(24),
      AppliesTo.NEW_ADVICE_SEEKERS,
      true,
      false),
  /**
   * The promised upper limit for a finished live chat (decided 2026-12-12), also when the guest
   * kept the account. At most 48 h and never off, because the guest's screens promise "deleted
   * after 48 hours" as fixed text; raise it once they show the configured value.
   */
  LIVE_CHAT_RETENTION(
      "deletion.chatType.LIVE_CHAT.retention",
      Duration.ofHours(48),
      Duration.ZERO,
      Duration.ofHours(48),
      AppliesTo.NEW_ADVICE_SEEKERS,
      true,
      false),
  /** Not in effect until a self-help member's deletion reaches it (review on #1941). */
  GROUP_CHAT_READ_WINDOW(
      "deletion.chatType.GROUP_CHAT.readWindow",
      Duration.ofDays(14),
      Duration.ZERO,
      Duration.ofDays(30),
      AppliesTo.NEW_ADVICE_SEEKERS,
      false,
      false),
  GROUP_CHAT_RETENTION(
      "deletion.chatType.GROUP_CHAT.retention",
      Duration.ofDays(30),
      Duration.ZERO,
      Duration.ofDays(3650),
      AppliesTo.NEW_ADVICE_SEEKERS,
      false,
      true),
  INTERNAL_GROUP_CHAT_RETENTION(
      "deletion.chatType.INTERNAL_GROUP_CHAT.retention",
      Duration.ofDays(90),
      Duration.ZERO,
      Duration.ofDays(3650),
      AppliesTo.STAFF_IMMEDIATELY,
      false,
      true),
  DELETED_ADVICE_SEEKER_NOTICE(
      "deletion.deletedAdviceSeekerNotice",
      Duration.ofDays(30),
      Duration.ZERO,
      Duration.ofDays(365),
      AppliesTo.STAFF_IMMEDIATELY,
      false,
      true),
  /**
   * Finished case handover records, counted from their creation (UserService#1115). Twelve months
   * is the DSFA rule decided on 2026-11-21.
   */
  CASE_HANDOVER_RETENTION(
      "deletion.caseHandover.retention",
      Duration.ofDays(365),
      Duration.ZERO,
      Duration.ofDays(3650),
      AppliesTo.STAFF_IMMEDIATELY,
      true,
      true);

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
  private final boolean offAllowed;

  public static Optional<DeletionSettingKey> fromKey(String key) {
    return Arrays.stream(values()).filter(k -> k.key.equals(key)).findFirst();
  }
}
