package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.web.dto.EmailNotificationsDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.NotificationsSettingsDTO;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.model.Admin.AdminBase;
import de.caritas.cob.userservice.api.model.Admin.AdminType;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Consultant.ConsultantBase;
import de.caritas.cob.userservice.api.model.ConsultantAvatarKind;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class UserServiceMapperTest {

  @InjectMocks private UserServiceMapper userServiceMapper;

  @Mock private UsernameTranscoder usernameTranscoder;

  @Test
  void legacyAskerDisplayNamePatchLeavesImmutableLoginAndSessionsUntouched() {
    var asker = new de.caritas.cob.userservice.api.model.User();
    asker.setUsername("existing_login_1234");
    var result =
        userServiceMapper.adviceSeekerOf(
            asker, java.util.Map.of("displayName", "legacy ignored alias"));
    org.assertj.core.api.Assertions.assertThat(result).isSameAs(asker);
    org.assertj.core.api.Assertions.assertThat(result.getUsername())
        .isEqualTo("existing_login_1234");
  }

  @Test
  void saveWalkThroughEnabled() {
    Map<String, Object> requestData = new HashMap<>();
    requestData.put("walkThroughEnabled", true);
    requestData.put("id", "1");
    Consultant consultant = new Consultant();

    userServiceMapper.consultantOf(consultant, requestData);

    assertThat(consultant.getWalkThroughEnabled()).isTrue();
  }

  @Test
  void consultantWalkThroughDefaultsToFalse() {
    assertThat(new Consultant().getWalkThroughEnabled()).isFalse();
    var built =
        Consultant.builder()
            .id("1")
            .username("u")
            .firstName("f")
            .lastName("l")
            .email("e@example.org")
            .build();
    assertThat(built.getWalkThroughEnabled()).isFalse();
  }

  @Test
  void switchWalkThroughOffAgain() {
    Map<String, Object> requestData = new HashMap<>();
    requestData.put("walkThroughEnabled", false);
    requestData.put("id", "1");
    Consultant consultant = new Consultant();
    consultant.setWalkThroughEnabled(true);

    userServiceMapper.consultantOf(consultant, requestData);

    assertThat(consultant.getWalkThroughEnabled()).isFalse();
  }

  @Test
  void saveLiveChatViaSidebar() {
    Map<String, Object> requestData = new HashMap<>();
    requestData.put("liveChatViaSidebar", true);
    requestData.put("id", "1");
    Consultant consultant = new Consultant();

    userServiceMapper.consultantOf(consultant, requestData);

    assertThat(consultant.getLiveChatViaSidebar()).isTrue();
  }

  @Test
  void saveUiPreferencesMergesIntoTheStoredOnes() {
    // ORISO-Frontend#2558: a value sets, "" clears, an omitted preference stays.
    var consultant = new Consultant();
    consultant.setUiPreferences(Map.of("calendarView", "week", "listFilter", "unread"));
    Map<String, Object> requestData = new HashMap<>();
    requestData.put("id", "1");
    requestData.put("uiPreferences", Map.of("circleFormat", "VIDEO", "listFilter", ""));

    userServiceMapper.consultantOf(consultant, requestData);

    assertThat(consultant.getUiPreferences())
        .containsExactlyInAnyOrderEntriesOf(
            Map.of("calendarView", "week", "circleFormat", "VIDEO"));
  }

  @Test
  void saveTheFirstUiPreference() {
    var consultant = new Consultant();
    Map<String, Object> requestData = new HashMap<>();
    requestData.put("id", "1");
    requestData.put("uiPreferences", Map.of("calendarView", "month"));

    userServiceMapper.consultantOf(consultant, requestData);

    assertThat(consultant.getUiPreferences())
        .containsExactlyInAnyOrderEntriesOf(Map.of("calendarView", "month"));
  }

  @Test
  void anEmptyUiPreferencesObjectKeepsTheStoredOnes() {
    var consultant = new Consultant();
    consultant.setUiPreferences(Map.of("calendarView", "week", "listFilter", "unread"));
    Map<String, Object> requestData = new HashMap<>();
    requestData.put("id", "1");
    requestData.put("uiPreferences", Map.of());

    userServiceMapper.consultantOf(consultant, requestData);

    assertThat(consultant.getUiPreferences())
        .containsExactlyInAnyOrderEntriesOf(Map.of("calendarView", "week", "listFilter", "unread"));
  }

  @Test
  void clearingTheLastUiPreferenceStoresNull() {
    var consultant = new Consultant();
    consultant.setUiPreferences(Map.of("calendarView", "week"));
    Map<String, Object> requestData = new HashMap<>();
    requestData.put("id", "1");
    requestData.put("uiPreferences", Map.of("calendarView", ""));

    userServiceMapper.consultantOf(consultant, requestData);

    assertThat(consultant.getUiPreferences()).isNull();
  }

  @Test
  void uiPreferencesStayUntouchedWhenNotPatched() {
    var consultant = new Consultant();
    consultant.setUiPreferences(Map.of("calendarView", "week"));
    Map<String, Object> requestData = new HashMap<>();
    requestData.put("id", "1");
    requestData.put("liveChatViaSidebar", true);

    userServiceMapper.consultantOf(consultant, requestData);

    assertThat(consultant.getUiPreferences())
        .containsExactlyEntriesOf(Map.of("calendarView", "week"));
  }

  @Test
  void saveConsultantAvatarMotif() {
    var consultant = new Consultant();

    userServiceMapper.consultantOf(
        consultant, new HashMap<>(Map.of("id", "1", "avatarKind", "ICON", "avatarId", "magpie")));

    assertThat(consultant.getAvatarKind()).isEqualTo(ConsultantAvatarKind.ICON);
    assertThat(consultant.getAvatarId()).isEqualTo("magpie");
  }

  @Test
  void consultantAvatarIdSentAloneMeansAMotif() {
    var consultant = new Consultant();

    userServiceMapper.consultantOf(consultant, new HashMap<>(Map.of("id", "1", "avatarId", "fox")));

    assertThat(consultant.getAvatarKind()).isEqualTo(ConsultantAvatarKind.ICON);
    assertThat(consultant.getAvatarId()).isEqualTo("fox");
  }

  @Test
  void consultantInitialsDropTheMotif() {
    var consultant = new Consultant();
    consultant.setAvatarKind(ConsultantAvatarKind.ICON);
    consultant.setAvatarId("magpie");

    userServiceMapper.consultantOf(
        consultant, new HashMap<>(Map.of("id", "1", "avatarKind", "INITIALS", "avatarId", "")));

    assertThat(consultant.getAvatarKind()).isEqualTo(ConsultantAvatarKind.INITIALS);
    assertThat(consultant.getAvatarId()).isNull();
  }

  @Test
  void clearingWithoutKindRemovesExplicitMotifsAndInitials() {
    for (var kind :
        new ConsultantAvatarKind[] {ConsultantAvatarKind.ICON, ConsultantAvatarKind.INITIALS}) {
      var consultant = new Consultant();
      consultant.setAvatarKind(kind);
      consultant.setAvatarId(kind == ConsultantAvatarKind.ICON ? "magpie" : null);
      userServiceMapper.consultantOf(consultant, new HashMap<>(Map.of("id", "1", "avatarId", "")));
      assertThat(consultant.getAvatarKind()).isNull();
      assertThat(consultant.getAvatarId()).isNull();
    }
  }

  @Test
  void consultantPatchWithoutAvatarKeepsTheStoredChoice() {
    var consultant = new Consultant();
    consultant.setAvatarKind(ConsultantAvatarKind.ICON);
    consultant.setAvatarId("magpie");

    userServiceMapper.consultantOf(
        consultant, new HashMap<>(Map.of("id", "1", "walkThroughEnabled", true)));

    assertThat(consultant.getAvatarKind()).isEqualTo(ConsultantAvatarKind.ICON);
    assertThat(consultant.getAvatarId()).isEqualTo("magpie");
  }

  @Test
  void saveAndClearAdviceSeekerAvatar() {
    var adviceSeeker = new User();

    userServiceMapper.adviceSeekerOf(adviceSeeker, new HashMap<>(Map.of("avatarId", "magpie")));
    assertThat(adviceSeeker.getAvatarId()).isEqualTo("magpie");

    userServiceMapper.adviceSeekerOf(adviceSeeker, new HashMap<>(Map.of("avatarId", "")));
    assertThat(adviceSeeker.getAvatarId()).isNull();
  }

  @Test
  void consultantLiveChatViaSidebarDefaultsToFalse() {
    assertThat(new Consultant().getLiveChatViaSidebar()).isFalse();
  }

  @Test
  void displayViaSidebarDefaultsToTrueForConsultantAndAdviceSeeker() {
    assertThat(new Consultant().getDisplayViaSidebar()).isTrue();
    assertThat(new User().getDisplayViaSidebar()).isTrue();
    assertThat(new User("u-1", null, "name", "a@b.c", false).getDisplayViaSidebar()).isTrue();
  }

  @Test
  void saveDisplayViaSidebarForConsultant() {
    var consultant = new Consultant();

    userServiceMapper.consultantOf(
        consultant, new HashMap<>(Map.of("id", "1", "displayViaSidebar", false)));

    assertThat(consultant.getDisplayViaSidebar()).isFalse();
  }

  @Test
  void saveDisplayViaSidebarForAdviceSeeker() {
    var adviceSeeker = new User();

    userServiceMapper.adviceSeekerOf(
        adviceSeeker, new HashMap<>(Map.of("id", "1", "displayViaSidebar", false)));

    assertThat(adviceSeeker.getDisplayViaSidebar()).isFalse();
  }

  @Test
  void languageViaSidebarDefaultsToTrueForConsultantAndAdviceSeeker() {
    assertThat(new Consultant().getLanguageViaSidebar()).isTrue();
    assertThat(new User().getLanguageViaSidebar()).isTrue();
    assertThat(new User("u-1", null, "name", "a@b.c", false).getLanguageViaSidebar()).isTrue();
  }

  @Test
  void saveLanguageViaSidebarForConsultant() {
    var consultant = new Consultant();

    userServiceMapper.consultantOf(
        consultant, new HashMap<>(Map.of("id", "1", "languageViaSidebar", false)));

    assertThat(consultant.getLanguageViaSidebar()).isFalse();
    assertThat(consultant.getDisplayViaSidebar()).isTrue();
  }

  @Test
  void saveLanguageViaSidebarForAdviceSeeker() {
    var adviceSeeker = new User();

    userServiceMapper.adviceSeekerOf(
        adviceSeeker, new HashMap<>(Map.of("id", "1", "languageViaSidebar", false)));

    assertThat(adviceSeeker.getLanguageViaSidebar()).isFalse();
    assertThat(adviceSeeker.getDisplayViaSidebar()).isTrue();
  }

  @Test
  void sidebarPatchesKeepTheOtherStoredFalsePreferenceForConsultant() {
    var consultant = new Consultant();
    consultant.setDisplayViaSidebar(false);
    consultant.setLanguageViaSidebar(false);

    userServiceMapper.consultantOf(
        consultant, new HashMap<>(Map.of("id", "1", "languageViaSidebar", true)));
    assertThat(consultant.getLanguageViaSidebar()).isTrue();
    assertThat(consultant.getDisplayViaSidebar()).isFalse();

    consultant.setLanguageViaSidebar(false);
    userServiceMapper.consultantOf(
        consultant, new HashMap<>(Map.of("id", "1", "displayViaSidebar", true)));
    assertThat(consultant.getDisplayViaSidebar()).isTrue();
    assertThat(consultant.getLanguageViaSidebar()).isFalse();
  }

  @Test
  void sidebarPatchesKeepTheOtherStoredFalsePreferenceForAdviceSeeker() {
    var adviceSeeker = new User();
    adviceSeeker.setDisplayViaSidebar(false);
    adviceSeeker.setLanguageViaSidebar(false);

    userServiceMapper.adviceSeekerOf(
        adviceSeeker, new HashMap<>(Map.of("id", "1", "languageViaSidebar", true)));
    assertThat(adviceSeeker.getLanguageViaSidebar()).isTrue();
    assertThat(adviceSeeker.getDisplayViaSidebar()).isFalse();

    adviceSeeker.setLanguageViaSidebar(false);
    userServiceMapper.adviceSeekerOf(
        adviceSeeker, new HashMap<>(Map.of("id", "1", "displayViaSidebar", true)));
    assertThat(adviceSeeker.getDisplayViaSidebar()).isTrue();
    assertThat(adviceSeeker.getLanguageViaSidebar()).isFalse();
  }

  @Test
  void saveNotificationsEnabled() {
    Map<String, Object> requestData = new HashMap<>();
    NotificationsSettingsDTO allActiveSettings =
        new NotificationsSettingsDTO()
            .appointmentNotificationEnabled(true)
            .reassignmentNotificationEnabled(true)
            .newChatMessageNotificationEnabled(true)
            .appointmentNotificationEnabled(true);
    EmailNotificationsDTO emailNotificationsDTO =
        new EmailNotificationsDTO().emailNotificationsEnabled(true).settings(allActiveSettings);
    requestData.put("emailNotifications", emailNotificationsDTO);
    requestData.put("id", "1");
    Consultant consultant = new Consultant();

    userServiceMapper.consultantOf(consultant, requestData);

    assertThat(consultant.isNotificationsEnabled()).isTrue();
    assertThat(consultant.getNotificationsSettings())
        .isEqualTo(
            "{\"initialEnquiryNotificationEnabled\":false,\"newChatMessageNotificationEnabled\":true,\"reassignmentNotificationEnabled\":true,\"appointmentNotificationEnabled\":true,\"assignmentNotificationEnabled\":true,\"internalChatNotificationEnabled\":null,\"feedbackNotificationEnabled\":true,\"serviceNoticeNotificationEnabled\":true}");
  }

  // ── mapOf(User) ───────────────────────────────────────────────────────────

  @Test
  void mapOf_User_Should_MapAllFields() {
    User user = new User();
    user.setUserId("u-1");
    user.setUsername("testuser");
    user.setEmail("user@example.com");
    user.setEncourage2fa(true);
    user.setMagicLinkLoginEnabled(false);
    user.setMatrixUserId("@u-1:matrix.example");
    user.setLanguageCode(LanguageCode.de);

    Map<String, Object> result = userServiceMapper.mapOf(user);

    assertThat(result.get("id")).isEqualTo("u-1");
    assertThat(result.get("username")).isEqualTo("testuser");
    assertThat(result.get("email")).isEqualTo("user@example.com");
    assertThat(result.get("encourage2fa")).isEqualTo(true);
    assertThat(result.get("matrixUserId")).isEqualTo("@u-1:matrix.example");
    assertThat(result.get("preferredLanguage")).isEqualTo("de");
  }

  // ── mapOf(Consultant, additionalMap) ──────────────────────────────────────

  @Test
  void mapOf_Consultant_Should_MapAllFields() {
    when(usernameTranscoder.decodeUsername("Encoded Name")).thenReturn("Decoded Name");

    Consultant consultant = new Consultant();
    consultant.setId("c-1");
    consultant.setFirstName("John");
    consultant.setLastName("Doe");
    consultant.setEmail("john@example.com");
    consultant.setEncourage2fa(false);
    consultant.setMagicLinkLoginEnabled(true);
    consultant.setNotifyEnquiriesRepeating(true);
    consultant.setNotifyNewChatMessageFromAdviceSeeker(false);
    consultant.setWalkThroughEnabled(true);
    consultant.setMatrixUserId("rc-c-1");
    consultant.setLanguageCode(LanguageCode.en);
    consultant.setDisplayName("Default Name");

    Map<String, Object> additionalMap = Map.of("displayName", "Encoded Name");
    Map<String, Object> result = userServiceMapper.mapOf(consultant, additionalMap);

    assertThat(result.get("id")).isEqualTo("c-1");
    assertThat(result.get("firstName")).isEqualTo("John");
    assertThat(result.get("email")).isEqualTo("john@example.com");
    assertThat(result.get("displayName")).isEqualTo("Decoded Name");
    assertThat(result.get("preferredLanguage")).isEqualTo("en");
  }

  @Test
  void mapOf_Consultant_Should_UseConsultantDisplayName_When_NotInAdditionalMap() {
    when(usernameTranscoder.decodeUsername("Native Name")).thenReturn("Native Name");

    Consultant consultant = new Consultant();
    consultant.setId("c-2");
    consultant.setFirstName("Jane");
    consultant.setLastName("Smith");
    consultant.setEmail("jane@example.com");
    consultant.setLanguageCode(LanguageCode.de);
    consultant.setDisplayName("Native Name");

    Map<String, Object> result = userServiceMapper.mapOf(consultant, Map.of());

    assertThat(result.get("displayName")).isEqualTo("Native Name");
  }

  // ── mapOf(Optional<Session>) ──────────────────────────────────────────────

  @Test
  void mapOf_OptionalSession_Should_ReturnEmpty_When_SessionNotPresent() {
    assertThat(userServiceMapper.mapOf(Optional.<Session>empty())).isEmpty();
  }

  @Test
  void mapOf_OptionalSession_Should_MapFields_When_SessionPresent() {
    User user = new User();
    user.setUserId("u-1");

    Session session = new Session();
    session.setUser(user);
    session.setMatrixRoomId("!room-1:matrix.example");
    session.setStatus(SessionStatus.NEW);
    session.setConsultingTypeId(1);
    session.setAgencyId(10L);
    session.setMainTopicId(5L);
    session.setRegistrationType(RegistrationType.REGISTERED);

    Map<String, Object> result = userServiceMapper.mapOf(Optional.of(session)).orElseThrow();

    assertThat(result.get("chatId")).isEqualTo("!room-1:matrix.example");
    assertThat(result.get("adviceSeekerId")).isEqualTo("u-1");
    assertThat(result.get("agencyId")).isEqualTo(10L);
    assertThat(result.get("mainTopicId")).isEqualTo(5L);
  }

  @Test
  void mapOf_OptionalSession_Should_NotIncludeNullGroupId() {
    User user = new User();
    user.setUserId("u-2");

    Session session = new Session();
    session.setUser(user);
    session.setMatrixRoomId(null);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setConsultingTypeId(2);
    session.setRegistrationType(RegistrationType.ANONYMOUS);

    Map<String, Object> result = userServiceMapper.mapOf(Optional.of(session)).orElseThrow();

    assertThat(result.containsKey("chatId")).isFalse();
  }

  // ── encodedDisplayNameOf / displayNameOf ──────────────────────────────────

  @Test
  void encodedDisplayNameOf_Should_ReturnEncoded_When_DisplayNamePresent() {
    when(usernameTranscoder.encodeUsername("John Doe")).thenReturn("John+Doe");

    Map<String, Object> patchMap = new HashMap<>();
    patchMap.put("displayName", "John Doe");

    assertThat(userServiceMapper.encodedDisplayNameOf(patchMap)).contains("John+Doe");
  }

  @Test
  void encodedDisplayNameOf_Should_ReturnEmpty_When_NoDisplayName() {
    assertThat(userServiceMapper.encodedDisplayNameOf(Map.of())).isEmpty();
  }

  @Test
  void displayNameOf_Should_ReturnName_When_Present() {
    Map<String, Object> patchMap = new HashMap<>();
    patchMap.put("displayName", "Jane Doe");

    assertThat(userServiceMapper.displayNameOf(patchMap)).contains("Jane Doe");
  }

  @Test
  void displayNameOf_Should_ReturnEmpty_When_NotPresent() {
    assertThat(userServiceMapper.displayNameOf(Map.of())).isEmpty();
  }

  // ── consultantOf patch fields ─────────────────────────────────────────────

  @Test
  void consultantOf_Should_UpdateOnlyFieldsPresentInPatchMap() {
    Consultant consultant = new Consultant();
    consultant.setEmail("old@example.com");
    consultant.setFirstName("Old");

    Map<String, Object> patchMap = new HashMap<>();
    patchMap.put("email", "new@example.com");

    Consultant result = userServiceMapper.consultantOf(consultant, patchMap);

    assertThat(result.getEmail()).isEqualTo("new@example.com");
    assertThat(result.getFirstName()).isEqualTo("Old");
  }

  @Test
  void consultantOf_Should_SetTermsConfirmation_When_TrueInPatchMap() {
    Consultant consultant = new Consultant();

    Map<String, Object> patchMap = new HashMap<>();
    patchMap.put("termsAndConditionsConfirmation", Boolean.TRUE);

    Consultant result = userServiceMapper.consultantOf(consultant, patchMap);

    assertThat(result.getTermsAndConditionsConfirmation()).isNotNull();
  }

  @Test
  void consultantOf_Should_UpdatePreferredLanguage_When_InPatchMap() {
    Consultant consultant = new Consultant();

    Map<String, Object> patchMap = new HashMap<>();
    patchMap.put("preferredLanguage", "de");

    Consultant result = userServiceMapper.consultantOf(consultant, patchMap);

    assertThat(result.getLanguageCode()).isEqualTo(LanguageCode.de);
  }

  // ── adviceSeekerOf patch ──────────────────────────────────────────────────

  @Test
  void adviceSeekerOf_Should_UpdateFieldsFromPatchMap() {
    User user = new User();
    user.setEmail("old@example.com");

    Map<String, Object> patchMap = new HashMap<>();
    patchMap.put("email", "new@example.com");
    patchMap.put("encourage2fa", false);
    patchMap.put("preferredLanguage", "en");

    User result = userServiceMapper.adviceSeekerOf(user, patchMap);

    assertThat(result.getEmail()).isEqualTo("new@example.com");
    assertThat(result.getEncourage2fa()).isFalse();
    assertThat(result.getLanguageCode()).isEqualTo(LanguageCode.en);
  }

  @Test
  void adviceSeekerOf_Should_SetDataPrivacyConfirmation_When_TrueInPatchMap() {
    User user = new User();

    Map<String, Object> patchMap = new HashMap<>();
    patchMap.put("dataPrivacyConfirmation", Boolean.TRUE);

    User result = userServiceMapper.adviceSeekerOf(user, patchMap);

    assertThat(result.getDataPrivacyConfirmation()).isNotNull();
  }

  // ── roomIdOf / userIdOf ───────────────────────────────────────────────────

  @Test
  void roomIdOf_Should_ReturnRoomId() {
    assertThat(userServiceMapper.roomIdOf(Map.of("roomId", "!room:matrix.org")))
        .isEqualTo("!room:matrix.org");
  }

  @Test
  void userIdOf_Should_ReturnUserId() {
    assertThat(userServiceMapper.userIdOf(Map.of("userId", "@user:matrix.org")))
        .isEqualTo("@user:matrix.org");
  }

  // ── mapOf(Page<ConsultantBase>, ...) ─────────────────────────────────────

  @Test
  @SuppressWarnings("unchecked")
  void mapOf_ConsultantPage_Should_ReturnPaginationMetadata() {
    var page = new PageImpl<>(Collections.<ConsultantBase>emptyList(), Pageable.ofSize(10), 0);

    Map<String, Object> result =
        userServiceMapper.mapOf(page, List.of(), List.of(), List.of(), Map.of(), null);

    assertThat(result.get("totalElements")).isEqualTo(0);
    assertThat(result.get("isFirstPage")).isEqualTo(true);
    assertThat(result.get("isLastPage")).isEqualTo(true);
    assertThat(result.get("consultants")).isEqualTo(List.of());
  }

  @Test
  @SuppressWarnings("unchecked")
  void mapOf_ConsultantPage_Should_MapConsultant_When_FullConsultantExists() {
    ConsultantBase consultantBase = mock(ConsultantBase.class);
    when(consultantBase.getId()).thenReturn("c-1");
    when(consultantBase.getEmail()).thenReturn("c@example.com");
    when(consultantBase.getFirstName()).thenReturn("John");
    when(consultantBase.getLastName()).thenReturn("Doe");

    Consultant fullConsultant = new Consultant();
    fullConsultant.setId("c-1");
    fullConsultant.setStatus(ConsultantStatus.CREATED);
    fullConsultant.setUsername("johndoe");
    fullConsultant.setTenantId(1L);

    var page = new PageImpl<>(List.of(consultantBase), Pageable.ofSize(10), 1);

    Map<Long, String> tenantMap = new HashMap<>();
    tenantMap.put(1L, "Tenant A");
    Map<String, Object> result =
        userServiceMapper.mapOf(
            page, List.of(fullConsultant), List.of(), List.of(), tenantMap, null);

    var consultants = (List<Map<String, Object>>) result.get("consultants");
    assertThat(consultants).hasSize(1);
    assertThat(consultants.get(0).get("id")).isEqualTo("c-1");
    assertThat(consultants.get(0).get("status")).isEqualTo("CREATED");
    assertThat(consultants.get(0).get("username")).isEqualTo("johndoe");
  }

  @Test
  @SuppressWarnings("unchecked")
  void mapOf_ConsultantPage_Should_UseErrorStatus_When_FullConsultantNotFound() {
    ConsultantBase consultantBase = mock(ConsultantBase.class);
    when(consultantBase.getId()).thenReturn("c-unknown");
    when(consultantBase.getEmail()).thenReturn("x@example.com");
    when(consultantBase.getFirstName()).thenReturn("X");
    when(consultantBase.getLastName()).thenReturn("Y");

    var page = new PageImpl<>(List.of(consultantBase), Pageable.ofSize(10), 1);

    Map<String, Object> result =
        userServiceMapper.mapOf(
            page, List.of(), List.of(), List.of(), Collections.emptyMap(), null);

    var consultants = (List<Map<String, Object>>) result.get("consultants");
    assertThat(consultants).hasSize(1);
    assertThat(consultants.get(0).get("status")).isEqualTo("ERROR");
    assertThat(consultants.get(0).get("username")).isNull();
  }

  // ── mapOf(ConsultantBase, Consultant, agencies, tenantMap, hasOtherIdentity) ─

  @Test
  void mapOf_ConsultantBase_Should_MapAllFields_When_FullConsultantProvided() {
    ConsultantBase base = mock(ConsultantBase.class);
    when(base.getId()).thenReturn("c-2");
    when(base.getEmail()).thenReturn("c2@example.com");
    when(base.getFirstName()).thenReturn("Alice");
    when(base.getLastName()).thenReturn("Smith");

    Consultant full = new Consultant();
    full.setId("c-2");
    full.setStatus(ConsultantStatus.CREATED);
    full.setUsername("alicesmith");
    full.setTenantId(10L);

    Map<String, Object> result =
        userServiceMapper.mapOf(
            base, full, List.of(), Map.of(10L, "My Tenant"), true, List.of("TENANT_ADMIN"));

    assertThat(result.get("id")).isEqualTo("c-2");
    assertThat(result.get("email")).isEqualTo("c2@example.com");
    assertThat(result.get("status")).isEqualTo("CREATED");
    assertThat(result.get("tenantName")).isEqualTo("My Tenant");
    assertThat(result.get("hasOtherIdentity")).isEqualTo(true);
  }

  @Test
  void mapOf_ConsultantBase_Should_UseErrorStatus_When_FullConsultantNull() {
    ConsultantBase base = mock(ConsultantBase.class);
    when(base.getId()).thenReturn("c-3");
    when(base.getEmail()).thenReturn("c3@example.com");
    when(base.getFirstName()).thenReturn("Bob");
    when(base.getLastName()).thenReturn("Jones");

    Map<String, Object> result =
        userServiceMapper.mapOf(base, null, List.of(), Collections.emptyMap(), false, List.of());

    assertThat(result.get("status")).isEqualTo("ERROR");
    assertThat(result.get("username")).isNull();
    assertThat(result.get("hasOtherIdentity")).isEqualTo(false);
  }

  // ── mapOfAdmin(Page<AdminBase>, ...) ─────────────────────────────────────

  @Test
  @SuppressWarnings("unchecked")
  void mapOfAdmin_AdminPage_Should_ReturnPaginationMetadata() {
    var page = new PageImpl<>(Collections.<AdminBase>emptyList(), Pageable.ofSize(10), 0);

    Map<String, Object> result =
        userServiceMapper.mapOfAdmin(page, List.of(), List.of(), List.of(), Map.of(), null);

    assertThat(result.get("totalElements")).isEqualTo(0);
    assertThat(result.get("isFirstPage")).isEqualTo(true);
    assertThat(result.get("isLastPage")).isEqualTo(true);
    assertThat(result.get("admins")).isEqualTo(List.of());
  }

  @Test
  @SuppressWarnings("unchecked")
  void mapOfAdmin_AdminPage_Should_MapAdmin_When_FullAdminExists() {
    AdminBase adminBase = mock(AdminBase.class);
    when(adminBase.getId()).thenReturn("a-1");
    when(adminBase.getEmail()).thenReturn("admin@example.com");
    when(adminBase.getFirstName()).thenReturn("Admin");
    when(adminBase.getLastName()).thenReturn("User");

    Admin fullAdmin =
        Admin.builder()
            .id("a-1")
            .username("adminuser")
            .firstName("Admin")
            .lastName("User")
            .email("admin@example.com")
            .type(AdminType.AGENCY)
            .build();

    var page = new PageImpl<>(List.of(adminBase), Pageable.ofSize(10), 1);

    Map<String, Object> result =
        userServiceMapper.mapOfAdmin(
            page, List.of(fullAdmin), List.of(), List.of(), Collections.emptyMap(), null);

    var admins = (List<Map<String, Object>>) result.get("admins");
    assertThat(admins).hasSize(1);
    assertThat(admins.get(0).get("id")).isEqualTo("a-1");
    assertThat(admins.get(0).get("username")).isEqualTo("adminuser");
    assertThat(admins.get(0).get("type")).isEqualTo(AdminType.AGENCY);
  }

  // ── mapOfAdmin(AdminBase, Admin, agencies, tenantMap, hasOtherIdentity) ───

  @Test
  void mapOfAdmin_AdminBase_Should_MapAllFields() {
    AdminBase base = mock(AdminBase.class);
    when(base.getId()).thenReturn("a-2");
    when(base.getEmail()).thenReturn("admin2@example.com");
    when(base.getFirstName()).thenReturn("Super");
    when(base.getLastName()).thenReturn("Admin");

    Admin fullAdmin =
        Admin.builder()
            .id("a-2")
            .username("superadmin")
            .firstName("Super")
            .lastName("Admin")
            .email("admin2@example.com")
            .type(AdminType.TENANT)
            .tenantId(5L)
            .build();

    Map<Long, String> tenantMap = new HashMap<>();
    tenantMap.put(5L, "Tenant Five");
    Map<String, Object> result =
        userServiceMapper.mapOfAdmin(base, fullAdmin, List.of(), tenantMap, false);

    assertThat(result.get("id")).isEqualTo("a-2");
    assertThat(result.get("username")).isEqualTo("superadmin");
    assertThat(result.get("type")).isEqualTo(AdminType.TENANT);
    assertThat(result.get("tenantName")).isEqualTo("Tenant Five");
    assertThat(result.get("hasOtherIdentity")).isEqualTo(false);
  }

  @Test
  void mapOfAdmin_AdminBase_Should_ReturnEmptyTenantName_When_TenantNotInMap() {
    AdminBase base = mock(AdminBase.class);
    when(base.getId()).thenReturn("a-3");
    when(base.getEmail()).thenReturn("admin3@example.com");
    when(base.getFirstName()).thenReturn("Tenant");
    when(base.getLastName()).thenReturn("Admin");

    Admin fullAdmin =
        Admin.builder()
            .id("a-3")
            .username("tenantadmin")
            .firstName("Tenant")
            .lastName("Admin")
            .email("admin3@example.com")
            .type(AdminType.AGENCY)
            .tenantId(99L)
            .build();

    Map<String, Object> result =
        userServiceMapper.mapOfAdmin(base, fullAdmin, List.of(), Map.of(), true);

    assertThat(result.get("tenantName")).isEqualTo("");
    assertThat(result.get("hasOtherIdentity")).isEqualTo(true);
  }

  // ── mapOf(Page<ConsultantBase>...) with idsWithOtherIdentity ─────────────

  @Test
  @SuppressWarnings("unchecked")
  void mapOf_ConsultantPage_Should_SetHasOtherIdentity_When_IdInSet() {
    ConsultantBase consultantBase = mock(ConsultantBase.class);
    when(consultantBase.getId()).thenReturn("c-special");
    when(consultantBase.getEmail()).thenReturn("s@example.com");
    when(consultantBase.getFirstName()).thenReturn("Special");
    when(consultantBase.getLastName()).thenReturn("User");

    var page = new PageImpl<>(List.of(consultantBase), Pageable.ofSize(10), 1);

    Map<String, Object> result =
        userServiceMapper.mapOf(
            page,
            List.of(),
            List.of(),
            List.of(),
            Collections.emptyMap(),
            Map.of("c-special", List.of("TENANT_ADMIN")));

    var consultants = (List<Map<String, Object>>) result.get("consultants");
    assertThat(consultants.get(0).get("hasOtherIdentity")).isEqualTo(true);
  }
}
