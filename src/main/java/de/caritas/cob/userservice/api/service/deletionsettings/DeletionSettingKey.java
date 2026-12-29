package de.caritas.cob.userservice.api.service.deletionsettings;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import lombok.Getter;

/**
 * The deletion values of the "Löschen" card (ADR-049 D7). Each has a stable key (the log and the
 * "Gilt seit" link use it), its default (the DSGVO-Defaults column), its allowed range, whom a
 * change affects (D2), whether a deletion job reads it yet, and whether it can be switched off.
 * Every period starts at "immediately" (decided 2026-12-22), except the end of a forgotten live
 * chat. A read window cannot be off: the advice seeker's deletion would then never be carried out.
 * Applied today are the mail read window after an advice seeker's deletion, both live chat values
 * (ORISO-Admin#1366), the group-chat read window after a self-help circle's owner deletes it
 * (ORISO-Frontend#2730), the read window after an advice seeker's whole account is deleted, what
 * happens to a deleted counsellor's circles (both ORISO-Frontend#2974) and the case handover
 * retention. The others are stored and logged so the card and the log are complete, and are wired
 * to their jobs in follow-ups.
 */
@Getter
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
  /** In effect: deleting a self-help circle waits this long (ORISO-Frontend#2730). */
  GROUP_CHAT_READ_WINDOW(
      "deletion.chatType.GROUP_CHAT.readWindow",
      Duration.ofDays(14),
      Duration.ZERO,
      Duration.ofDays(30),
      AppliesTo.NEW_ADVICE_SEEKERS,
      true,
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
  /**
   * In effect: how long the counsellor can still read the chats of an advice seeker whose whole
   * account was deleted, by themselves or by an admin (decided 2026-12-23, ORISO-Frontend#2974).
   * Until then it was fixed at 48 hours. The end is fixed on the account when its deletion starts.
   * Counsellor accounts do not use it.
   */
  ADVICE_SEEKER_ACCOUNT_READ_WINDOW(
      "deletion.adviceSeekerAccount.readWindow",
      Duration.ofHours(48),
      Duration.ZERO,
      Duration.ofDays(30),
      AppliesTo.NEW_ADVICE_SEEKERS,
      true,
      false),
  /**
   * In effect: what happens to the self-help circles and internal team chats of a counsellor whose
   * account is deleted (decided 2026-12-23, ORISO-Frontend#2974). The one value of the card that is
   * a choice and not a period; see {@link StaffCircleRule}.
   */
  STAFF_ACCOUNT_CIRCLES(
      "deletion.staffAccount.circles",
      StaffCircleRule.TAKEOVER_PROPOSED.name(),
      Arrays.stream(StaffCircleRule.values()).map(Enum::name).toList(),
      AppliesTo.STAFF_IMMEDIATELY),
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

  /** The values of a choice; {@code null} for a period. */
  private final List<String> allowedValues;

  private final String defaultChoice;
  private final AppliesTo appliesTo;
  private final boolean inEffect;
  private final boolean offAllowed;

  /** A period between two limits. */
  DeletionSettingKey(
      String key,
      Duration defaultValue,
      Duration min,
      Duration max,
      AppliesTo appliesTo,
      boolean inEffect,
      boolean offAllowed) {
    this.key = key;
    this.defaultValue = defaultValue;
    this.min = min;
    this.max = max;
    this.allowedValues = null;
    this.defaultChoice = null;
    this.appliesTo = appliesTo;
    this.inEffect = inEffect;
    this.offAllowed = offAllowed;
  }

  /** A choice between named rules, in effect from the start. */
  DeletionSettingKey(
      String key, String defaultChoice, List<String> allowedValues, AppliesTo appliesTo) {
    this.key = key;
    this.defaultValue = null;
    this.min = null;
    this.max = null;
    this.allowedValues = allowedValues;
    this.defaultChoice = defaultChoice;
    this.appliesTo = appliesTo;
    this.inEffect = true;
    this.offAllowed = false;
  }

  public boolean isChoice() {
    return allowedValues != null;
  }

  /** The default as it is stored and shown. */
  public String defaultText() {
    return isChoice() ? defaultChoice : new DeletionPeriod(defaultValue).format();
  }

  /**
   * The value in its one stored notation; empty when this setting does not allow it. The same rule
   * for what is saved and for what is read back.
   */
  public Optional<String> normalize(String text) {
    if (isChoice()) {
      return Optional.ofNullable(text).filter(allowedValues::contains);
    }
    return DeletionPeriod.parse(text).filter(this::isAllowed).map(DeletionPeriod::format);
  }

  private boolean isAllowed(DeletionPeriod period) {
    if (period.isOff()) {
      return offAllowed;
    }
    return period.duration().compareTo(min) >= 0 && period.duration().compareTo(max) <= 0;
  }

  /** What an admin may enter, for the error message. */
  String describeAllowed() {
    if (isChoice()) {
      return "one of " + String.join(", ", allowedValues);
    }
    return String.format(
        "whole seconds between %s and %s%s",
        new DeletionPeriod(min).format(),
        new DeletionPeriod(max).format(),
        offAllowed ? ", or OFF" : "");
  }

  public static Optional<DeletionSettingKey> fromKey(String key) {
    return Arrays.stream(values()).filter(k -> k.key.equals(key)).findFirst();
  }
}
