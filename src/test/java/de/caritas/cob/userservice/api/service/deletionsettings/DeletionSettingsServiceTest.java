package de.caritas.cob.userservice.api.service.deletionsettings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.model.ConfigurationChange;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.DeletionSetting;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.ConfigurationChangeRepository;
import de.caritas.cob.userservice.api.port.out.DeletionSettingRepository;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService.Change;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService.InvalidDeletionSettingsException;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService.Preset;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService.StaleDeletionSettingsException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DeletionSettingsServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-11T18:40:00Z");
  private static final LocalDateTime NOW_UTC = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);

  @Mock private DeletionSettingRepository settingRepository;
  @Mock private ConfigurationChangeRepository changeRepository;
  @Mock private AdminRepository adminRepository;
  @Mock private AuthenticatedUser authenticatedUser;

  private DeletionSettingsService service;
  private List<DeletionSetting> stored;

  @BeforeEach
  void setUp() {
    service =
        new DeletionSettingsService(
            settingRepository,
            changeRepository,
            adminRepository,
            authenticatedUser,
            Clock.fixed(NOW, ZoneOffset.UTC));
    stored = new ArrayList<>();
    for (var key : DeletionSettingKey.values()) {
      stored.add(new DeletionSetting(key.getKey(), key.defaultText(), null, null));
    }
    when(settingRepository.findAll()).thenAnswer(i -> stored);
    when(settingRepository.findAllForUpdate(anyCollection()))
        .thenAnswer(
            i -> {
              Collection<String> keys = i.getArgument(0);
              return stored.stream().filter(s -> keys.contains(s.getKey())).toList();
            });
    when(settingRepository.findById(any()))
        .thenAnswer(
            i -> stored.stream().filter(s -> s.getKey().equals(i.getArgument(0))).findFirst());
    when(authenticatedUser.getUserId()).thenReturn("admin-1");
    var admin = new Admin();
    admin.setFirstName("Maria");
    admin.setLastName("Beispiel");
    when(adminRepository.findById("admin-1")).thenReturn(Optional.of(admin));
  }

  @Test
  void current_listsEveryKeyWithDefaultRangeAndD2Label() {
    var current = service.current();

    assertThat(current).hasSize(DeletionSettingKey.values().length);
    var mail = byKey(current, "deletion.chatType.MAIL.readWindow");
    assertThat(mail.value()).isEqualTo("P14D");
    assertThat(mail.defaultValue()).isEqualTo("P14D");
    assertThat(mail.validSince()).isNull();
    assertThat(mail.appliesTo()).isEqualTo("NEW_ADVICE_SEEKERS");
    assertThat(mail.inEffect()).isTrue();
    assertThat(mail.min()).isEqualTo("PT0S");
    assertThat(mail.offAllowed()).isFalse();
    assertThat(byKey(current, "deletion.chatType.MAIL.retention").offAllowed()).isTrue();
    assertThat(mail.max()).isEqualTo("P30D");
    assertThat(byKey(current, "deletion.chatType.INTERNAL_GROUP_CHAT.retention").appliesTo())
        .isEqualTo("STAFF_IMMEDIATELY");
    assertThat(byKey(current, "deletion.chatType.GROUP_CHAT.retention").inEffect()).isFalse();
  }

  /**
   * "In effect" means a deletion reads the value today: the mail read window, both live chat
   * values, the group-chat read window (deleting a self-help circle), the account read window, the
   * circles of a deleted counsellor and the case handover retention do. Everything else is only
   * stored and logged so far.
   */
  @Test
  void current_marksOnlyTheValuesAJobReadsAsInEffect() {
    var inEffect =
        service.current().stream()
            .filter(DeletionSettingsService.SettingView::inEffect)
            .map(DeletionSettingsService.SettingView::key)
            .toList();

    assertThat(inEffect)
        .containsExactly(
            "deletion.chatType.MAIL.readWindow",
            "deletion.chatType.LIVE_CHAT.endAfter",
            "deletion.chatType.LIVE_CHAT.retention",
            "deletion.chatType.GROUP_CHAT.readWindow",
            "deletion.adviceSeekerAccount.readWindow",
            "deletion.staffAccount.circles",
            "deletion.caseHandover.retention");
  }

  @Test
  void current_fallsBackToTheDefaultWhenARowIsMissing() {
    stored.removeIf(s -> s.getKey().equals("deletion.deletedAdviceSeekerNotice"));

    var notice = byKey(service.current(), "deletion.deletedAdviceSeekerNotice");

    assertThat(Duration.parse(notice.value())).isEqualTo(Duration.ofDays(30));
    assertThat(notice.validSince()).isNull();
  }

  @Test
  void update_storesTheValueSetsValidSinceAndLogsOldAndNewWithDisplayName() {
    var result =
        service.update(List.of(new Change("deletion.chatType.MAIL.readWindow", "P7D")), null);

    var mail = byKey(result, "deletion.chatType.MAIL.readWindow");
    assertThat(Duration.parse(mail.value())).isEqualTo(Duration.ofDays(7));
    assertThat(mail.validSince()).isEqualTo(NOW_UTC);
    var logged = ArgumentCaptor.forClass(ConfigurationChange.class);
    verify(changeRepository).save(logged.capture());
    var row = logged.getValue();
    assertThat(row.getSettingKey()).isEqualTo("deletion.chatType.MAIL.readWindow");
    assertThat(row.getSettingGroup()).isEqualTo("DELETION");
    assertThat(Duration.parse(row.getOldValue())).isEqualTo(Duration.ofDays(14));
    assertThat(Duration.parse(row.getNewValue())).isEqualTo(Duration.ofDays(7));
    assertThat(row.getChangedById()).isEqualTo("admin-1");
    assertThat(row.getChangedByDisplayName()).isEqualTo("Maria Beispiel");
    assertThat(row.getChangedByRole()).isEqualTo("PLATFORM_ADMIN");
    assertThat(row.getAppliesTo()).isEqualTo("NEW_ADVICE_SEEKERS");
    assertThat(row.getChangedAt()).isEqualTo(NOW_UTC);
    assertThat(row.getPreset()).isNull();
  }

  @Test
  void update_logsNothingAndKeepsValidSinceWhenTheValueIsTheSame() {
    service.update(List.of(new Change("deletion.chatType.MAIL.readWindow", "P14D")), null);

    verify(changeRepository, never()).save(any());
    assertThat(stored.get(0).getValidSince()).isNull();
  }

  @Test
  void update_writesOneRowPerChangedValueWithThePreset() {
    service.update(
        List.of(
            new Change("deletion.chatType.MAIL.readWindow", "P7D"),
            new Change("deletion.chatType.LIVE_CHAT.retention", "PT24H"),
            new Change("deletion.chatType.MAIL.retention", "P365D")),
        Preset.KDG_DEFAULTS);

    var logged = ArgumentCaptor.forClass(ConfigurationChange.class);
    verify(changeRepository, org.mockito.Mockito.times(2)).save(logged.capture());
    assertThat(logged.getAllValues())
        .extracting(ConfigurationChange::getPreset)
        .containsOnly("KDG_DEFAULTS");
  }

  @Test
  void update_rejectsUnknownKeysDuplicatesBadDurationsAndOutOfRange() {
    assertInvalid(List.of(new Change("deletion.unknown", "P1D")));
    assertInvalid(
        List.of(
            new Change("deletion.chatType.MAIL.readWindow", "P1D"),
            new Change("deletion.chatType.MAIL.readWindow", "P2D")));
    assertInvalid(List.of(new Change("deletion.chatType.MAIL.readWindow", "P12M")));
    assertInvalid(List.of(new Change("deletion.chatType.MAIL.readWindow", "-PT1S")));
    assertInvalid(List.of(new Change("deletion.chatType.MAIL.retention", "off")));
    assertInvalid(List.of(new Change("deletion.chatType.MAIL.readWindow", "P31D")));
    assertInvalid(List.of());
    assertInvalid(null);
    verify(changeRepository, never()).save(any());
  }

  @Test
  void update_logsWithoutANameWhenTheAdminRowIsMissing() {
    when(adminRepository.findById("admin-1")).thenReturn(Optional.empty());

    service.update(List.of(new Change("deletion.chatType.MAIL.readWindow", "P7D")), null);

    var logged = ArgumentCaptor.forClass(ConfigurationChange.class);
    verify(changeRepository).save(logged.capture());
    assertThat(logged.getValue().getChangedByDisplayName()).isNull();
  }

  @Test
  void readWindowForAdviceSeekerDeletion_readsTheStoredMailWindowForCounselling() {
    setStored("deletion.chatType.MAIL.readWindow", "PT1M");

    assertThat(service.readWindowForAdviceSeekerDeletion(ConversationType.AGENCY_COUNSELLING))
        .isEqualTo(Duration.ofMinutes(1));
    assertThat(service.readWindowForAdviceSeekerDeletion(null)).isEqualTo(Duration.ofMinutes(1));
  }

  @Test
  void readWindowForAdviceSeekerDeletion_readsTheGroupChatWindowForSelfHelpGroups() {
    setStored("deletion.chatType.MAIL.readWindow", "P30D");
    setStored("deletion.chatType.GROUP_CHAT.readWindow", "PT1M");

    assertThat(service.readWindowForAdviceSeekerDeletion(ConversationType.SELF_HELP))
        .isEqualTo(Duration.ofMinutes(1));
  }

  @ParameterizedTest
  @ValueSource(strings = {"garbage", "P31D", "OFF", "-P1D", "PT1M0.5S"})
  void readWindowForAdviceSeekerDeletion_fallsBackToTheDefaultOnABrokenOrOutOfRangeRow(
      String broken) {
    setStored("deletion.chatType.MAIL.readWindow", broken);

    assertThat(service.readWindowForAdviceSeekerDeletion(ConversationType.AGENCY_COUNSELLING))
        .isEqualTo(Duration.ofDays(14));
  }

  /** ORISO-Frontend#2974: deleting the whole account has a window of its own, by default 48 h. */
  @Test
  void readWindowForAdviceSeekerAccountDeletion_isAValueOfItsOwn() {
    setStored("deletion.chatType.MAIL.readWindow", "P30D");
    assertThat(service.readWindowForAdviceSeekerAccountDeletion()).isEqualTo(Duration.ofHours(48));

    setStored("deletion.adviceSeekerAccount.readWindow", "P7D");
    assertThat(service.readWindowForAdviceSeekerAccountDeletion()).isEqualTo(Duration.ofDays(7));

    setStored("deletion.adviceSeekerAccount.readWindow", "OFF");
    assertThat(service.readWindowForAdviceSeekerAccountDeletion()).isEqualTo(Duration.ofHours(48));
  }

  @Test
  void update_rejectsFractionsOfASecond() {
    assertInvalid(List.of(new Change("deletion.chatType.MAIL.readWindow", "P14DT0.5S")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"garbage", "P31D", "OFF"})
  void update_repairsABrokenRowWithoutMovingValidSinceWhenTheEffectiveValueStaysTheSame(
      String broken) {
    var since = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
    var row = setStored("deletion.chatType.MAIL.readWindow", broken);
    row.setValidSince(since);

    var mail =
        byKey(
            service.update(List.of(new Change("deletion.chatType.MAIL.readWindow", "P14D")), null),
            "deletion.chatType.MAIL.readWindow");

    assertThat(row.getValue()).isEqualTo("P14D");
    assertThat(mail.validSince()).isEqualTo(since);
    verify(changeRepository, never()).save(any());
  }

  @Test
  void update_storesValidSinceAndChangedAtInWholeSeconds() {
    var fractional = Instant.parse("2026-12-11T18:40:00.734Z");
    service =
        new DeletionSettingsService(
            settingRepository,
            changeRepository,
            adminRepository,
            authenticatedUser,
            Clock.fixed(fractional, ZoneOffset.UTC));

    var mail =
        byKey(
            service.update(List.of(new Change("deletion.chatType.MAIL.readWindow", "P7D")), null),
            "deletion.chatType.MAIL.readWindow");

    assertThat(mail.validSince()).isEqualTo(NOW_UTC);
    var logged = ArgumentCaptor.forClass(ConfigurationChange.class);
    verify(changeRepository).save(logged.capture());
    assertThat(logged.getValue().getChangedAt()).isEqualTo(NOW_UTC);
  }

  @Test
  void update_cutsAnOverlongDisplayNameToTheColumnWidth() {
    var admin = new Admin();
    admin.setFirstName("A".repeat(200));
    admin.setLastName("B".repeat(200));
    when(adminRepository.findById("admin-1")).thenReturn(Optional.of(admin));

    service.update(List.of(new Change("deletion.chatType.MAIL.readWindow", "P7D")), null);

    var logged = ArgumentCaptor.forClass(ConfigurationChange.class);
    verify(changeRepository).save(logged.capture());
    assertThat(logged.getValue().getChangedByDisplayName()).hasSize(255);
  }

  @Test
  void format_writesTheLargestUnitWithoutARest() {
    assertThat(DeletionSettingsService.format(Duration.ofHours(48))).isEqualTo("P2D");
    assertThat(DeletionSettingsService.format(Duration.ofHours(36))).isEqualTo("PT36H");
    assertThat(DeletionSettingsService.format(Duration.ofMinutes(90))).isEqualTo("PT90M");
    assertThat(DeletionSettingsService.format(Duration.ofSeconds(90))).isEqualTo("PT90S");
    assertThat(DeletionSettingsService.format(Duration.ZERO)).isEqualTo("PT0S");
  }

  /**
   * Decided 2026-12-22: every period goes down to seconds and to "immediately". Only the end of a
   * forgotten live chat does not: it would end every running chat.
   */
  @ParameterizedTest
  @EnumSource(
      value = DeletionSettingKey.class,
      names = {"LIVE_CHAT_END_AFTER", "STAFF_ACCOUNT_CIRCLES"},
      mode = EnumSource.Mode.EXCLUDE)
  void update_acceptsHalfAMinuteAndImmediatelyForEveryValue(DeletionSettingKey key) {
    for (var value : List.of("PT30S", "PT0S")) {
      var saved =
          byKey(service.update(List.of(new Change(key.getKey(), value)), null), key.getKey());

      assertThat(saved.value()).isEqualTo(value);
      assertThat(service.periodOf(key)).contains(Duration.parse(value));
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = DeletionSettingKey.class,
      mode = EnumSource.Mode.EXCLUDE,
      names = "STAFF_ACCOUNT_CIRCLES")
  void update_switchesEveryRetentionOff_butNeverAReadWindowOrALiveChatPeriod(
      DeletionSettingKey key) {
    var off = List.of(new Change(key.getKey(), "OFF", key.getDefaultValue().toString()));
    if (key.name().endsWith("READ_WINDOW") || key.name().startsWith("LIVE_CHAT")) {
      assertInvalid(off);
      assertThat(service.periodOf(key)).contains(key.getDefaultValue());
      return;
    }

    assertThat(byKey(service.update(off, null), key.getKey()).value()).isEqualTo("OFF");
    assertThat(service.periodOf(key)).isEmpty();

    // Back on: the log names both sides, and the stale check knows "off".
    service.update(List.of(new Change(key.getKey(), "P1D", "OFF")), null);
    var logged = ArgumentCaptor.forClass(ConfigurationChange.class);
    verify(changeRepository, org.mockito.Mockito.times(2)).save(logged.capture());
    assertThat(logged.getAllValues())
        .extracting(ConfigurationChange::getNewValue)
        .containsExactly("OFF", "P1D");
    assertThat(logged.getValue().getOldValue()).isEqualTo("OFF");
  }

  @Test
  void periodOf_fallsBackToTheDefaultForAMissingOrBrokenRow() {
    var key = DeletionSettingKey.CASE_HANDOVER_RETENTION;
    setStored(key.getKey(), "garbage");
    assertThat(service.periodOf(key)).contains(Duration.ofDays(365));

    stored.removeIf(s -> s.getKey().equals(key.getKey()));
    assertThat(service.periodOf(key)).contains(Duration.ofDays(365));
  }

  @Test
  void update_rejectsAChangeWhoseExpectedValueIsNoLongerStored() {
    setStored("deletion.chatType.MAIL.readWindow", "P10D");

    assertThatThrownBy(
            () ->
                service.update(
                    List.of(new Change("deletion.chatType.MAIL.readWindow", "P7D", "P14D")), null))
        .isInstanceOf(StaleDeletionSettingsException.class);

    assertThat(stored.get(0).getValue()).isEqualTo("P10D");
    verify(settingRepository, never()).save(any());
    verify(changeRepository, never()).save(any());
  }

  @Test
  void update_rejectsTheWholeSaveWhenOnlyALaterChangeIsStale() {
    setStored("deletion.chatType.GROUP_CHAT.readWindow", "P3D");

    assertThatThrownBy(
            () ->
                service.update(
                    List.of(
                        new Change("deletion.chatType.MAIL.readWindow", "P7D", "P14D"),
                        new Change("deletion.chatType.GROUP_CHAT.readWindow", "P5D", "P14D")),
                    null))
        .isInstanceOf(StaleDeletionSettingsException.class);

    verify(settingRepository, never()).save(any());
    verify(changeRepository, never()).save(any());
  }

  @Test
  void update_savesWhenTheExpectedValueMatchesInAnotherNotation() {
    var result =
        service.update(
            List.of(new Change("deletion.chatType.MAIL.readWindow", "P7D", "PT336H")), null);

    assertThat(Duration.parse(byKey(result, "deletion.chatType.MAIL.readWindow").value()))
        .isEqualTo(Duration.ofDays(7));
  }

  @Test
  void update_comparesTheExpectedValueWithTheDefaultWhenNoRowExists() {
    stored.removeIf(s -> s.getKey().equals("deletion.chatType.MAIL.readWindow"));

    service.update(List.of(new Change("deletion.chatType.MAIL.readWindow", "P7D", "P14D")), null);

    verify(changeRepository).save(any());
    assertThatThrownBy(
            () ->
                service.update(
                    List.of(new Change("deletion.chatType.MAIL.retention", "P20D", "P1D")), null))
        .isInstanceOf(StaleDeletionSettingsException.class);
  }

  /**
   * The card shows the default for a broken row, so a save that expects the default is not stale:
   * it goes through and repairs the row.
   */
  @ParameterizedTest
  @ValueSource(strings = {"garbage", "P31D"})
  void update_acceptsTheDefaultAsExpectedValueForABrokenRow_andRepairsIt(String broken) {
    var row = setStored("deletion.chatType.MAIL.readWindow", broken);

    var mail =
        byKey(
            service.update(
                List.of(new Change("deletion.chatType.MAIL.readWindow", "P14D", "P14D")), null),
            "deletion.chatType.MAIL.readWindow");

    assertThat(row.getValue()).isEqualTo("P14D");
    assertThat(mail.value()).isEqualTo("P14D");
    verify(settingRepository).save(row);
    verify(changeRepository, never()).save(any());
  }

  /** A broken row is read once per save, so its error is logged once, not once per step. */
  @Test
  void update_logsABrokenRowOnce() {
    setStored("deletion.chatType.MAIL.readWindow", "garbage");
    var logger =
        (ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(DeletionSettingsService.class);
    var events =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    events.start();
    logger.addAppender(events);
    try {
      service.update(List.of(new Change("deletion.chatType.MAIL.readWindow", "P7D", "P14D")), null);
    } finally {
      logger.detachAppender(events);
    }

    assertThat(events.list)
        .filteredOn(e -> e.getFormattedMessage().startsWith("Stored deletion setting"))
        .hasSize(1);
  }

  /** A preset is one save: one stale value among several stops all of them, and logs nothing. */
  @Test
  void update_withAPresetAndOneStaleExpectedValue_writesNothing() {
    setStored("deletion.chatType.LIVE_CHAT.retention", "PT36H");

    assertThatThrownBy(
            () ->
                service.update(
                    List.of(
                        new Change("deletion.chatType.MAIL.readWindow", "P7D", "P14D"),
                        new Change("deletion.chatType.MAIL.retention", "P180D", "P365D"),
                        new Change("deletion.chatType.LIVE_CHAT.retention", "PT24H", "PT48H")),
                    Preset.KDG_DEFAULTS))
        .isInstanceOf(StaleDeletionSettingsException.class);

    verify(settingRepository, never()).save(any());
    verify(changeRepository, never()).save(any());
    assertThat(stored)
        .filteredOn(s -> s.getKey().equals("deletion.chatType.MAIL.readWindow"))
        .extracting(s -> Duration.parse(s.getValue()))
        .containsExactly(Duration.ofDays(14));
  }

  @Test
  void update_rejectsAnUnreadableExpectedValueAsInvalid() {
    assertInvalid(List.of(new Change("deletion.chatType.MAIL.readWindow", "P7D", "two weeks")));
  }

  /** Guests are told "deleted after 48 hours", so no longer period may be stored. */
  @Test
  void update_keepsTheLiveChatPeriodsWithinTheirLimits() {
    var retention = DeletionSettingKey.LIVE_CHAT_RETENTION;
    var end = DeletionSettingKey.LIVE_CHAT_END_AFTER;
    assertInvalid(List.of(new Change(retention.getKey(), "PT48H1S")));
    assertInvalid(List.of(new Change(end.getKey(), "PT59M59S")));
    assertInvalid(List.of(new Change(end.getKey(), "PT24H1S")));

    service.update(List.of(new Change(end.getKey(), "PT1H")), null);
    assertThat(service.periodOf(end)).contains(Duration.ofHours(1));
    service.update(List.of(new Change(end.getKey(), "PT24H")), null);
    assertThat(service.periodOf(end)).contains(Duration.ofHours(24));
  }

  /** ADR-049 D2: what is already running keeps the value that applied when it started. */
  @Test
  void timelineOf_tellsTheValueThatAppliedWhenAPeriodStarted() {
    var key = DeletionSettingKey.LIVE_CHAT_RETENTION;
    setStored(key.getKey(), "PT12H");
    var first = NOW_UTC.minusDays(3);
    var second = NOW_UTC.minusDays(1);
    when(changeRepository.findBySettingKeyOrderByChangedAtAscIdAsc(key.getKey()))
        .thenReturn(
            List.of(
                ConfigurationChange.builder()
                    .changedAt(first)
                    .oldValue("PT48H")
                    .newValue("PT24H")
                    .build(),
                ConfigurationChange.builder()
                    .changedAt(second)
                    .oldValue("PT24H")
                    .newValue("PT12H")
                    .build()));

    var timeline = service.timelineOf(key);

    assertThat(timeline.at(first.minusSeconds(1))).contains(Duration.ofHours(48));
    assertThat(timeline.at(first.plusSeconds(1))).contains(Duration.ofHours(24));
    assertThat(timeline.at(second.minusSeconds(1))).contains(Duration.ofHours(24));
    assertThat(timeline.at(second.plusSeconds(1))).contains(Duration.ofHours(12));
  }

  @Test
  void timelineOf_aValueThatNeverChanged_appliesToEverything() {
    assertThat(service.timelineOf(DeletionSettingKey.LIVE_CHAT_END_AFTER).at(NOW_UTC.minusYears(1)))
        .contains(Duration.ofHours(6));
  }

  private void assertInvalid(List<Change> changes) {
    assertThatThrownBy(() -> service.update(changes, null))
        .isInstanceOf(InvalidDeletionSettingsException.class);
  }

  private DeletionSetting setStored(String key, String value) {
    var row = stored.stream().filter(s -> s.getKey().equals(key)).findFirst().orElseThrow();
    row.setValue(value);
    return row;
  }

  /** Frank, 2026-12-23 (ORISO-Frontend#2974): what happens to a deleted counsellor's circles. */
  @Test
  void current_offersTheThreeRulesForTheCirclesOfADeletedCounsellor() {
    var circles = byKey(service.current(), "deletion.staffAccount.circles");

    assertThat(circles.value()).isEqualTo("TAKEOVER_PROPOSED");
    assertThat(circles.defaultValue()).isEqualTo("TAKEOVER_PROPOSED");
    assertThat(circles.allowedValues())
        .containsExactly("TAKEOVER_REQUIRED", "TAKEOVER_PROPOSED", "ALWAYS_DELETE");
    assertThat(circles.appliesTo()).isEqualTo("STAFF_IMMEDIATELY");
    assertThat(circles.min()).isNull();
    assertThat(circles.max()).isNull();
    assertThat(circles.offAllowed()).isFalse();
    assertThat(byKey(service.current(), "deletion.chatType.MAIL.readWindow").allowedValues())
        .isNull();
  }

  @ParameterizedTest
  @EnumSource(StaffCircleRule.class)
  void update_storesAndLogsTheCircleRule(StaffCircleRule rule) {
    var other = rule == StaffCircleRule.TAKEOVER_REQUIRED ? "ALWAYS_DELETE" : "TAKEOVER_REQUIRED";
    stored.stream()
        .filter(row -> row.getKey().equals("deletion.staffAccount.circles"))
        .forEach(row -> row.setValue(other));

    service.update(List.of(new Change("deletion.staffAccount.circles", rule.name(), other)), null);

    assertThat(service.circleRuleForStaffDeletion()).isEqualTo(rule);
    var log = ArgumentCaptor.forClass(ConfigurationChange.class);
    verify(changeRepository).save(log.capture());
    assertThat(log.getValue().getOldValue()).isEqualTo(other);
    assertThat(log.getValue().getNewValue()).isEqualTo(rule.name());
  }

  @ParameterizedTest
  @ValueSource(strings = {"OFF", "PT0S", "always_delete", "", "KEEP"})
  void update_rejectsAnUnknownCircleRule(String value) {
    var change = List.of(new Change("deletion.staffAccount.circles", value));

    assertThatThrownBy(() -> service.update(change, null))
        .isInstanceOf(InvalidDeletionSettingsException.class)
        .hasMessageContaining("TAKEOVER_REQUIRED, TAKEOVER_PROPOSED, ALWAYS_DELETE");
    verify(settingRepository, never()).save(any());
  }

  @Test
  void update_rejectsAPeriodSettingWithARuleName_andAStaleCircleRule() {
    var wrong = List.of(new Change("deletion.chatType.MAIL.readWindow", "ALWAYS_DELETE"));
    var stale =
        List.of(new Change("deletion.staffAccount.circles", "ALWAYS_DELETE", "TAKEOVER_REQUIRED"));

    assertThatThrownBy(() -> service.update(wrong, null))
        .isInstanceOf(InvalidDeletionSettingsException.class);
    assertThatThrownBy(() -> service.update(stale, null))
        .isInstanceOf(StaleDeletionSettingsException.class);
  }

  /** A broken row must never end in circles deleted without a choice. */
  @Test
  void circleRuleForStaffDeletion_fallsBackToProposedForAMissingOrBrokenRow() {
    stored.removeIf(row -> row.getKey().equals("deletion.staffAccount.circles"));
    assertThat(service.circleRuleForStaffDeletion()).isEqualTo(StaffCircleRule.TAKEOVER_PROPOSED);

    stored.add(new DeletionSetting("deletion.staffAccount.circles", "PT0S", null, null));
    assertThat(service.circleRuleForStaffDeletion()).isEqualTo(StaffCircleRule.TAKEOVER_PROPOSED);
  }

  private static DeletionSettingsService.SettingView byKey(
      List<DeletionSettingsService.SettingView> views, String key) {
    return views.stream().filter(v -> v.key().equals(key)).findFirst().orElseThrow();
  }
}
