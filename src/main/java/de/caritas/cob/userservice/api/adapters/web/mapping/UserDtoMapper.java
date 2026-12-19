package de.caritas.cob.userservice.api.adapters.web.mapping;

import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;
import static org.springframework.util.CollectionUtils.isEmpty;

import de.caritas.cob.userservice.api.adapters.web.dto.EmailToggle;
import de.caritas.cob.userservice.api.adapters.web.dto.EmailType;
import de.caritas.cob.userservice.api.adapters.web.dto.OtpType;
import de.caritas.cob.userservice.api.adapters.web.dto.PatchUserDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.TwoFactorAuthDTO;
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
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

@Service
public class UserDtoMapper {

  private static final String DISPLAY_NAME = "displayName";

  private final IdentityPolicy identityPolicy;

  public UserDtoMapper(IdentityPolicy identityPolicy) {
    this.identityPolicy = identityPolicy;
  }

  public UserDataResponseDTO userDataOf(
      UserDataResponseDTO userData,
      IdentityOtpCredential otpCredential,
      boolean isE2eEncEnabled,
      boolean isDisplayNameAllowed) {
    var twoFactorAuthDTO = new TwoFactorAuthDTO();

    if (nonNull(otpCredential)) {
      twoFactorAuthDTO.setIsEnabled(true);
      if (Boolean.TRUE.equals(otpCredential.setup())) {
        twoFactorAuthDTO.isActive(true);
        if (nonNull(otpCredential.type())) {
          var type = otpCredential.type() == IdentityOtpType.APP ? OtpType.APP : OtpType.EMAIL;
          twoFactorAuthDTO.setType(type);
        }
      }

      twoFactorAuthDTO.setQrCode(otpCredential.secretQrCode());
      twoFactorAuthDTO.setSecret(otpCredential.secret());
    }

    twoFactorAuthDTO.setIsToEncourage(userData.getEncourage2fa());
    // Null (asker, or a row predating the column) is "not required", not "blocked". Gated on the
    // OTP role policy: announcing a requirement that enrolment answers with 409 is a permanent
    // lockout. The stored requirement is untouched, so enabling the policy later takes effect.
    twoFactorAuthDTO.setIsRequired(
        Boolean.TRUE.equals(userData.getTwoFactorRequired())
            && identityPolicy.isTwoFactorAuthenticationAllowed(userData.getUserRoles()));
    userData.setTwoFactorAuth(twoFactorAuthDTO);
    userData.setE2eEncryptionEnabled(isE2eEncEnabled);
    userData.setIsDisplayNameEditable(
        isDisplayNameAllowed && userData.getUserRoles().contains(UserRole.CONSULTANT.getValue()));

    return userData;
  }

  public String displayNameOf(Map<String, Object> consultantMap) {
    if (consultantMap.containsKey(DISPLAY_NAME)) {
      return (String) consultantMap.get(DISPLAY_NAME);
    }

    return null;
  }

  public Optional<String> preferredLanguageOf(PatchUserDTO patchUserDTO) {
    if (nonNull(patchUserDTO.getPreferredLanguage())) {
      var preferredLanguage = patchUserDTO.getPreferredLanguage().toString();

      return Optional.of(preferredLanguage);
    }

    return Optional.empty();
  }

  public Optional<Boolean> availableOf(PatchUserDTO patchUserDTO) {
    return Optional.ofNullable(patchUserDTO.getAvailable());
  }

  public Optional<Map<String, Object>> mapOf(PatchUserDTO patchUserDTO, AuthenticatedUser user) {
    if (isNull(patchUserDTO.getEncourage2fa())
        && isNull(patchUserDTO.getDisplayName())
        && isNull(patchUserDTO.getMagicLinkLoginEnabled())
        && isNull(patchUserDTO.getWalkThroughEnabled())
        && isEmpty(patchUserDTO.getEmailToggles())
        && isNull(patchUserDTO.getPreferredLanguage())
        && isNull(patchUserDTO.getDataPrivacyConfirmation())
        && isNull(patchUserDTO.getTermsAndConditionsConfirmation())
        && isNull(patchUserDTO.getAvailable())
        && isNull(patchUserDTO.getLiveChatViaSidebar())
        && isNull(patchUserDTO.getUiPreferences())
        && isNull(patchUserDTO.getDisplayViaSidebar())
        && isNull(patchUserDTO.getLanguageViaSidebar())
        && isNull(patchUserDTO.getEmailNotifications())
        && isNull(patchUserDTO.getAvatarKind())
        && isNull(patchUserDTO.getAvatarId())) {
      return Optional.empty();
    }

    var map = new HashMap<String, Object>();
    map.put("id", user.getUserId());
    if (nonNull(patchUserDTO.getEncourage2fa())) {
      map.put("encourage2fa", patchUserDTO.getEncourage2fa());
    }
    if (nonNull(patchUserDTO.getDisplayName())) {
      map.put(DISPLAY_NAME, patchUserDTO.getDisplayName());
    }
    if (nonNull(patchUserDTO.getMagicLinkLoginEnabled())) {
      map.put("magicLinkLoginEnabled", patchUserDTO.getMagicLinkLoginEnabled());
    }
    if (nonNull(patchUserDTO.getWalkThroughEnabled())) {
      map.put("walkThroughEnabled", patchUserDTO.getWalkThroughEnabled());
    }
    if (nonNull(patchUserDTO.getPreferredLanguage())) {
      map.put("preferredLanguage", patchUserDTO.getPreferredLanguage().toString());
    }
    var emailToggles = patchUserDTO.getEmailToggles();
    if (!isEmpty(emailToggles)) {
      var emailToggleMap =
          emailToggles.stream()
              .collect(Collectors.toMap(this::mapEmailType, EmailToggle::getState));
      map.putAll(emailToggleMap);
    }
    if (nonNull(patchUserDTO.getTermsAndConditionsConfirmation())) {
      map.put("termsAndConditionsConfirmation", patchUserDTO.getTermsAndConditionsConfirmation());
    }
    if (nonNull(patchUserDTO.getDataPrivacyConfirmation())) {
      map.put("dataPrivacyConfirmation", patchUserDTO.getDataPrivacyConfirmation());
    }
    if (nonNull(patchUserDTO.getAvailable())) {
      map.put("available", patchUserDTO.getAvailable());
    }
    if (nonNull(patchUserDTO.getLiveChatViaSidebar())) {
      map.put("liveChatViaSidebar", patchUserDTO.getLiveChatViaSidebar());
    }
    if (nonNull(patchUserDTO.getUiPreferences())) {
      map.put("uiPreferences", uiPreferencesPatchOf(patchUserDTO.getUiPreferences()));
    }
    if (nonNull(patchUserDTO.getDisplayViaSidebar())) {
      map.put("displayViaSidebar", patchUserDTO.getDisplayViaSidebar());
    }
    if (nonNull(patchUserDTO.getLanguageViaSidebar())) {
      map.put("languageViaSidebar", patchUserDTO.getLanguageViaSidebar());
    }
    if (nonNull(patchUserDTO.getEmailNotifications())) {
      map.put("emailNotifications", patchUserDTO.getEmailNotifications());
    }
    if (nonNull(patchUserDTO.getAvatarKind())) {
      map.put("avatarKind", patchUserDTO.getAvatarKind().getValue());
    }
    if (nonNull(patchUserDTO.getAvatarId())) {
      map.put("avatarId", patchUserDTO.getAvatarId());
    }
    return Optional.of(map);
  }

  /**
   * Only the preferences the caller sent, by name. An empty string is kept: it means "clear this
   * preference" and is resolved when the patch is merged into the stored preferences.
   */
  private Map<String, String> uiPreferencesPatchOf(UiPreferencesDTO uiPreferences) {
    var patch = new HashMap<String, String>();
    if (nonNull(uiPreferences.getCalendarView())) {
      patch.put("calendarView", uiPreferences.getCalendarView().getValue());
    }
    if (nonNull(uiPreferences.getCircleFormat())) {
      patch.put("circleFormat", uiPreferences.getCircleFormat().getValue());
    }
    if (nonNull(uiPreferences.getListFilter())) {
      patch.put("listFilter", uiPreferences.getListFilter());
    }
    return patch;
  }

  public Map<String, Object> mapOf(String email, AuthenticatedUser user) {
    return Map.of("id", user.getUserId(), "email", email);
  }

  private String mapEmailType(EmailToggle emailToggle) {
    var name = emailToggle.getName();
    if (name.equals(EmailType.DAILY_ENQUIRY)) {
      return "notifyEnquiriesRepeating";
    }
    if (name.equals(EmailType.NEW_CHAT_MESSAGE_FROM_ADVICE_SEEKER)) {
      return "notifyNewChatMessageFromAdviceSeeker";
    }

    return null;
  }

  @SuppressWarnings("unchecked")
  public List<String> bannedChatUserIdsOf(Map<String, Object> chatMetaInfoMap) {
    return (List<String>) chatMetaInfoMap.get("mutedUsers");
  }
}
