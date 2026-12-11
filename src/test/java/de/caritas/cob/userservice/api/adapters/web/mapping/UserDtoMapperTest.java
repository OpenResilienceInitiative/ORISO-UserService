package de.caritas.cob.userservice.api.adapters.web.mapping;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.EmailToggle;
import de.caritas.cob.userservice.api.adapters.web.dto.EmailType;
import de.caritas.cob.userservice.api.adapters.web.dto.LanguageCode;
import de.caritas.cob.userservice.api.adapters.web.dto.OtpType;
import de.caritas.cob.userservice.api.adapters.web.dto.PatchUserDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UiPreferencesDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDataResponseDTO;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.identity.IdentityOtpCredential;
import de.caritas.cob.userservice.api.identity.IdentityOtpType;
import de.caritas.cob.userservice.api.port.in.IdentityPolicy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class UserDtoMapperTest {

  @Mock private AuthenticatedUser authenticatedUser;

  @Mock private IdentityPolicy identityPolicy;

  private UserDtoMapper mapper;

  @BeforeEach
  void setUp() {
    mapper = new UserDtoMapper(identityPolicy);
  }

  @Test
  void userDataOf_Should_returnEnrichedUserData_When_otpInfoIsNull() {
    var userData = new UserDataResponseDTO();
    userData.setEncourage2fa(true);
    userData.setUserRoles(Set.of(UserRole.CONSULTANT.getValue()));

    var result = mapper.userDataOf(userData, null, true, true);

    assertThat(result.getTwoFactorAuth().getIsEnabled()).isFalse();
    assertThat(result.getTwoFactorAuth().getIsToEncourage()).isTrue();
    assertThat(result.getE2eEncryptionEnabled()).isTrue();
    assertThat(result.getIsDisplayNameEditable()).isTrue();
  }

  @Test
  void userDataOf_Should_exposeTheSecondFactorRequirement() {
    var userData = new UserDataResponseDTO();
    userData.setUserRoles(Set.of(UserRole.CONSULTANT.getValue()));
    userData.setTwoFactorRequired(true);
    when(identityPolicy.isTwoFactorAuthenticationAllowed(Set.of(UserRole.CONSULTANT.getValue())))
        .thenReturn(true);

    var result = mapper.userDataOf(userData, null, true, true);

    assertThat(result.getTwoFactorAuth().getIsRequired()).isTrue();
  }

  @Test
  void userDataOf_Should_notAnnounceARequirementTheRolePolicyForbidsEnrolmentFor() {
    // identity.otp-allowed-for-consultants defaults to false. Announcing the requirement anyway
    // locks the counsellor out for good: the Frontend shows a gate that cannot be dismissed while
    // every enrolment endpoint answers 409 (assertTwoFactorAuthAllowed). Same deadlock that
    // UserAccountControllerDelegate already documents and guards for platform admins.
    var userData = new UserDataResponseDTO();
    userData.setUserRoles(Set.of(UserRole.CONSULTANT.getValue()));
    userData.setTwoFactorRequired(true);
    when(identityPolicy.isTwoFactorAuthenticationAllowed(Set.of(UserRole.CONSULTANT.getValue())))
        .thenReturn(false);

    var result = mapper.userDataOf(userData, null, true, true);

    assertThat(result.getTwoFactorAuth().getIsRequired()).isFalse();
  }

  @Test
  void userDataOf_Should_treatAnUnknownRequirementAsNotRequired() {
    // Askers and consultant rows predating the column carry null. Turning that into
    // "blocked" would gate people the rule was never about.
    var userData = new UserDataResponseDTO();
    userData.setUserRoles(Set.of(UserRole.USER.getValue()));

    var result = mapper.userDataOf(userData, null, true, true);

    assertThat(result.getTwoFactorAuth().getIsRequired()).isFalse();
  }

  @Test
  void userDataOf_Should_leaveThePasswordChangeRequirementUntouched() {
    // It travels on UserDataResponseDTO itself, not under twoFactorAuth: it is a
    // fact about the password, not about a factor.
    var userData = new UserDataResponseDTO();
    userData.setUserRoles(Set.of(UserRole.CONSULTANT.getValue()));
    userData.setPasswordChangeRequired(true);

    var result = mapper.userDataOf(userData, null, true, true);

    assertThat(result.getPasswordChangeRequired()).isTrue();
  }

  @Test
  void mapOf_Should_ReturnEmpty_When_GeneratedPatchDtoContainsOnlyDefaultEmptyCollections() {
    assertThat(mapper.mapOf(new PatchUserDTO(), authenticatedUser)).isEmpty();
  }

  @Test
  void mapOf_Should_carryTheAvatarChoice() {
    when(authenticatedUser.getUserId()).thenReturn("user-1");
    var patch = new PatchUserDTO().avatarKind(PatchUserDTO.AvatarKindEnum.ICON).avatarId("magpie");

    var map = mapper.mapOf(patch, authenticatedUser);

    assertThat(map)
        .hasValueSatisfying(
            values ->
                assertThat(values)
                    .containsEntry("avatarKind", "ICON")
                    .containsEntry("avatarId", "magpie"));
  }

  @Test
  void mapOf_Should_acceptAClearedAvatarAsTheOnlyChange() {
    when(authenticatedUser.getUserId()).thenReturn("user-1");

    var map = mapper.mapOf(new PatchUserDTO().avatarId(""), authenticatedUser);

    assertThat(map).hasValueSatisfying(values -> assertThat(values).containsEntry("avatarId", ""));
  }

  @Test
  void userDataOf_Should_markIsActive_When_otpIsSetupWithAppType() {
    var userData = new UserDataResponseDTO();
    userData.setUserRoles(Set.of(UserRole.USER.getValue()));
    var otp = new IdentityOtpCredential(true, "secret", "qr", IdentityOtpType.APP);

    var result = mapper.userDataOf(userData, otp, false, false);

    assertThat(result.getTwoFactorAuth().getIsEnabled()).isTrue();
    assertThat(result.getTwoFactorAuth().getIsActive()).isTrue();
    assertThat(result.getTwoFactorAuth().getType()).isEqualTo(OtpType.APP);
    assertThat(result.getTwoFactorAuth().getQrCode()).isEqualTo("qr");
    assertThat(result.getTwoFactorAuth().getSecret()).isEqualTo("secret");
    assertThat(result.getE2eEncryptionEnabled()).isFalse();
    assertThat(result.getIsDisplayNameEditable()).isFalse();
  }

  @Test
  void userDataOf_Should_setEmailType_When_otpTypeIsNotApp() {
    var userData = new UserDataResponseDTO();
    userData.setUserRoles(Set.of(UserRole.CONSULTANT.getValue()));
    var otp = new IdentityOtpCredential(true, null, null, IdentityOtpType.EMAIL);

    var result = mapper.userDataOf(userData, otp, true, true);

    assertThat(result.getTwoFactorAuth().getType()).isEqualTo(OtpType.EMAIL);
  }

  @Test
  void userDataOf_Should_notMarkActive_When_otpSetupIsFalse() {
    var userData = new UserDataResponseDTO();
    userData.setUserRoles(Set.of(UserRole.USER.getValue()));
    var otp = new IdentityOtpCredential(false, null, null, null);

    var result = mapper.userDataOf(userData, otp, false, true);

    assertThat(result.getTwoFactorAuth().getIsEnabled()).isTrue();
    assertThat(result.getTwoFactorAuth().getIsActive()).isFalse();
    assertThat(result.getIsDisplayNameEditable()).isFalse();
  }

  @Test
  void userDataOf_Should_notSetOtpType_When_setupIsTrueButTypeIsNull() {
    var userData = new UserDataResponseDTO();
    userData.setUserRoles(Set.of(UserRole.CONSULTANT.getValue()));
    var otp = new IdentityOtpCredential(true, null, null, null);

    var result = mapper.userDataOf(userData, otp, false, false);

    assertThat(result.getTwoFactorAuth().getIsActive()).isTrue();
    assertThat(result.getTwoFactorAuth().getType()).isNull();
  }

  @Test
  void displayNameOf_Should_returnValue_When_keyPresent() {
    Map<String, Object> map = Map.of("displayName", "Alice");
    assertThat(mapper.displayNameOf(map)).isEqualTo("Alice");
  }

  @Test
  void displayNameOf_Should_returnNull_When_keyAbsent() {
    assertThat(mapper.displayNameOf(Map.of())).isNull();
  }

  @Test
  void preferredLanguageOf_Should_returnLanguage_When_present() {
    var dto = new PatchUserDTO();
    dto.setPreferredLanguage(LanguageCode.DE);

    assertThat(mapper.preferredLanguageOf(dto)).hasValue("de");
  }

  @Test
  void preferredLanguageOf_Should_returnEmpty_When_null() {
    assertThat(mapper.preferredLanguageOf(new PatchUserDTO())).isEmpty();
  }

  @Test
  void availableOf_Should_wrapValue() {
    var dto = new PatchUserDTO();
    dto.setAvailable(true);
    assertThat(mapper.availableOf(dto)).hasValue(true);
  }

  @Test
  void availableOf_Should_returnEmpty_When_null() {
    assertThat(mapper.availableOf(new PatchUserDTO())).isEmpty();
  }

  @Test
  void mapOf_Should_returnEmpty_When_allFieldsNull() {
    var dto = new PatchUserDTO();
    dto.setEmailToggles(null);

    var result = mapper.mapOf(dto, authenticatedUser);

    assertThat(result).isEmpty();
  }

  @Test
  void mapOf_Should_acceptThePatchWhen_onlyTheTourSwitchIsSent() {
    // #1526: the Profile -> Help switch sends this field alone.
    when(authenticatedUser.getUserId()).thenReturn("u-1");
    var dto = new PatchUserDTO();
    dto.setWalkThroughEnabled(true);

    var result = mapper.mapOf(dto, authenticatedUser);

    assertThat(result).isPresent();
    assertThat(result.get()).containsEntry("walkThroughEnabled", true);
  }

  @Test
  void mapOf_Should_passOnlyTheSentUiPreferences_includingAnEmptyStringToClear() {
    // ORISO-Frontend#2558: an omitted preference stays unchanged, "" clears it.
    when(authenticatedUser.getUserId()).thenReturn("u-1");
    var uiPreferences = new UiPreferencesDTO();
    uiPreferences.setCalendarView(UiPreferencesDTO.CalendarViewEnum.WORK_WEEK);
    uiPreferences.setCircleFormat(UiPreferencesDTO.CircleFormatEnum.EMPTY);
    var dto = new PatchUserDTO();
    dto.setUiPreferences(uiPreferences);

    var result = mapper.mapOf(dto, authenticatedUser);

    assertThat(result).isPresent();
    assertThat(result.get())
        .containsEntry("uiPreferences", Map.of("calendarView", "workWeek", "circleFormat", ""));
  }

  @Test
  void mapOf_Should_populateAllProvidedFields() {
    when(authenticatedUser.getUserId()).thenReturn("u-1");
    var dto = new PatchUserDTO();
    dto.setEncourage2fa(true);
    dto.setDisplayName("Alice");
    dto.setMagicLinkLoginEnabled(true);
    dto.setWalkThroughEnabled(false);
    dto.setPreferredLanguage(LanguageCode.EN);
    dto.setTermsAndConditionsConfirmation(true);
    dto.setDataPrivacyConfirmation(true);
    dto.setAvailable(false);
    dto.setLiveChatViaSidebar(true);
    dto.setDisplayViaSidebar(false);
    dto.setLanguageViaSidebar(false);
    var toggleDaily = new EmailToggle();
    toggleDaily.setName(EmailType.DAILY_ENQUIRY);
    toggleDaily.setState(true);
    var toggleNewChat = new EmailToggle();
    toggleNewChat.setName(EmailType.NEW_CHAT_MESSAGE_FROM_ADVICE_SEEKER);
    toggleNewChat.setState(false);
    dto.setEmailToggles(Set.of(toggleDaily, toggleNewChat));

    var result = mapper.mapOf(dto, authenticatedUser);

    assertThat(result).isPresent();
    Map<String, Object> map = result.get();
    assertThat(map)
        .containsEntry("id", "u-1")
        .containsEntry("encourage2fa", true)
        .containsEntry("displayName", "Alice")
        .containsEntry("magicLinkLoginEnabled", true)
        .containsEntry("walkThroughEnabled", false)
        .containsEntry("preferredLanguage", "en")
        .containsEntry("termsAndConditionsConfirmation", true)
        .containsEntry("dataPrivacyConfirmation", true)
        .containsEntry("available", false)
        .containsEntry("liveChatViaSidebar", true)
        .containsEntry("displayViaSidebar", false)
        .containsEntry("languageViaSidebar", false)
        .containsEntry("notifyEnquiriesRepeating", true)
        .containsEntry("notifyNewChatMessageFromAdviceSeeker", false);
  }

  @Test
  void mapOf_emailAndUser_Should_returnMap() {
    when(authenticatedUser.getUserId()).thenReturn("u-9");

    var result = mapper.mapOf("me@example.org", authenticatedUser);

    assertThat(result).containsEntry("id", "u-9").containsEntry("email", "me@example.org");
  }

  @Test
  void bannedChatUserIdsOf_Should_returnMutedUsers() {
    Map<String, Object> chatMeta = new HashMap<>();
    chatMeta.put("mutedUsers", List.of("a", "b"));

    assertThat(mapper.bannedChatUserIdsOf(chatMeta)).containsExactly("a", "b");
  }

  @Test
  void bannedChatUserIdsOf_Should_returnNull_When_keyMissing() {
    assertThat(mapper.bannedChatUserIdsOf(Map.of())).isNull();
  }
}
