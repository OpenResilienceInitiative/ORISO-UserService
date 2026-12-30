package de.caritas.cob.userservice.api.facade.userdata;

import static java.util.Objects.nonNull;
import static org.apache.commons.lang3.BooleanUtils.isTrue;
import static org.springframework.util.CollectionUtils.isEmpty;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.EmailToggle;
import de.caritas.cob.userservice.api.adapters.web.dto.EmailType;
import de.caritas.cob.userservice.api.adapters.web.dto.UiPreferencesDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UiPreferencesDTO.CalendarViewEnum;
import de.caritas.cob.userservice.api.adapters.web.dto.UiPreferencesDTO.CircleFormatEnum;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDataResponseDTO;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.manager.consultingtype.ConsultingTypeManager;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.Language;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.consultingtypeservice.generated.web.model.ExtendedConsultingTypeResponseDTO;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/** Provider for consultant information. */
@Component
@Slf4j
@RequiredArgsConstructor
public class ConsultantDataProvider {

  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull AgencyService agencyService;
  private final @NonNull ConsultingTypeManager consultingTypeManager;
  private final @NonNull SessionRepository sessionRepository;

  private final @NonNull EmailNotificationMapper emailNotificationMapper;

  /**
   * Retrieve the user data of a consultant, e.g. agencies, absence-state, username, name, ...
   *
   * @param consultant a {@link Consultant} instance
   * @return the user data
   */
  @Transactional(readOnly = true)
  public UserDataResponseDTO retrieveData(Consultant consultant) {
    if (isEmpty(consultant.getConsultantAgencies())) {
      // A consultant without an assigned agency must not break login: /users/data is the first
      // call the app makes after authentication, so throwing here dropped the consultant on an
      // error page and made the account look "unable to log in". Return the profile with an empty
      // agency list instead — consistent with agencyDTOsOf() already degrading on agency errors.
      log.warn(
          "Consultant {} has no assigned agency; returning user data with an empty agency list.",
          consultant.getId());
    }

    return userDataResponseDtoOf(consultant);
  }

  private List<Long> agencyIdsOf(Set<ConsultantAgency> agencies) {
    return agencies.stream().map(ConsultantAgency::getAgencyId).collect(Collectors.toList());
  }

  private UserDataResponseDTO userDataResponseDtoOf(Consultant consultant) {
    var agencies = agencyDTOsOf(consultant);

    return UserDataResponseDTO.builder()
        .chatRecoveryMode(consultant.getEffectiveChatRecoveryMode())
        .chatRecoveryPolicyRevision(consultant.getEffectiveChatRecoveryPolicyRevision())
        .userId(consultant.getId())
        .userName(consultant.getUsername())
        .firstName(consultant.getFirstName())
        .lastName(consultant.getLastName())
        .email(consultant.getEmail())
        .isAbsent(consultant.isAbsent())
        .isFormalLanguage(consultant.isLanguageFormal())
        .languages(languageStringsOf(consultant.getLanguages()))
        .preferredLanguage(preferredLanguageOf(consultant.getLanguageCode()))
        .encourage2fa(consultant.getEncourage2fa())
        .twoFactorRequired(consultant.getTwoFactorRequired())
        .passwordChangeRequired(consultant.getPasswordChangeRequired())
        .magicLinkLoginEnabled(consultant.getMagicLinkLoginEnabled())
        .publicSlug(consultant.getPublicSlug())
        .pendingPublicSlug(consultant.getPendingPublicSlug())
        .publicSlugStatus(
            consultant.getPublicSlugStatus() != null
                ? consultant.getPublicSlugStatus().name()
                : null)
        .avatarKind(consultant.getAvatarKind() != null ? consultant.getAvatarKind().name() : null)
        .avatarId(consultant.getAvatarId())
        .absenceMessage(consultant.getAbsenceMessage())
        .absenceStart(absenceDay(consultant, consultant.getAbsenceStart()))
        .absenceEnd(absenceDay(consultant, consultant.getAbsenceEnd()))
        .isInTeamAgency(consultant.isTeamConsultant())
        .agencies(agencies)
        .userRoles(authenticatedUser.getRoles())
        .grantedAuthorities(authenticatedUser.getGrantedAuthorities())
        .isWalkThroughEnabled(Boolean.TRUE.equals(consultant.getWalkThroughEnabled()))
        .liveChatViaSidebar(Boolean.TRUE.equals(consultant.getLiveChatViaSidebar()))
        .uiPreferences(uiPreferencesOf(consultant))
        .displayViaSidebar(!Boolean.FALSE.equals(consultant.getDisplayViaSidebar()))
        .languageViaSidebar(!Boolean.FALSE.equals(consultant.getLanguageViaSidebar()))
        .emailToggles(emailTogglesOf(consultant))
        .hasAnonymousConversations(hasAtLeastOneTypeWithAllowedAnonymousConversations(agencies))
        .hasArchive(hasArchive(consultant))
        .dataPrivacyConfirmation(consultant.getDataPrivacyConfirmation())
        .termsAndConditionsConfirmation(consultant.getTermsAndConditionsConfirmation())
        .emailNotifications(emailNotificationMapper.toEmailNotificationsDTO(consultant))
        .build();
  }

  private Set<EmailToggle> emailTogglesOf(Consultant consultant) {
    var enquiryToggle = new EmailToggle();
    enquiryToggle.setName(EmailType.DAILY_ENQUIRY);
    enquiryToggle.setState(consultant.getNotifyEnquiriesRepeating());

    var newChatToggle = new EmailToggle();
    newChatToggle.setName(EmailType.NEW_CHAT_MESSAGE_FROM_ADVICE_SEEKER);
    newChatToggle.setState(consultant.getNotifyNewChatMessageFromAdviceSeeker());

    return Set.of(enquiryToggle, newChatToggle);
  }

  private List<AgencyDTO> agencyDTOsOf(Consultant consultant) {
    try {
      // Not from the cache: "centre blocked" would stay for hours after its texts are published.
      return agencyService.getAgenciesWithoutCaching(
          agencyIdsOf(consultant.getConsultantAgencies()));
    } catch (RestClientResponseException e) {
      // Do not block login when agency-service cannot provide metadata for this token/agency.
      // Return a minimal consultant profile instead of surfacing agency errors as login failures.
      log.warn("Could not load agencies for consultant (status={})", e.getStatusCode().value());
      return List.of();
    } catch (RestClientException e) {
      log.warn(
          "Could not load agencies for consultant; returning user data without agencies (failure={})",
          e.getClass().getSimpleName());
      return List.of();
    }
  }

  private Set<String> languageStringsOf(Set<Language> languages) {
    return languages.stream()
        .map(Language::getLanguageCode)
        .map(LanguageCode::name)
        .collect(Collectors.toSet());
  }

  private de.caritas.cob.userservice.api.adapters.web.dto.LanguageCode preferredLanguageOf(
      LanguageCode languageCode) {
    return de.caritas.cob.userservice.api.adapters.web.dto.LanguageCode.fromValue(
        languageCode.toString());
  }

  private boolean hasAtLeastOneTypeWithAllowedAnonymousConversations(List<AgencyDTO> agencyDTOS) {
    try {
      return agencyDTOS.stream()
          .map(AgencyDTO::getConsultingType)
          .map(this.consultingTypeManager::getConsultingTypeSettings)
          .anyMatch(this::hasAnonymousConversationAllowed);
    } catch (Exception e) {
      log.warn(
          "Could not resolve consulting type settings for consultant user data; "
              + "returning user data without anonymous conversation capability (failure={})",
          e.getClass().getSimpleName());
      return false;
    }
  }

  private boolean hasAnonymousConversationAllowed(
      ExtendedConsultingTypeResponseDTO consultingTypeResponseDTO) {
    return nonNull(consultingTypeResponseDTO)
        && isTrue(consultingTypeResponseDTO.getIsAnonymousConversationAllowed());
  }

  private boolean hasArchive(Consultant consultant) {
    return hasAtLeastOneRegisteredSessionInProgressOrArchive(consultant)
        || consultant.isTeamConsultant();
  }

  private boolean hasAtLeastOneRegisteredSessionInProgressOrArchive(Consultant consultant) {
    Long count =
        sessionRepository.countByConsultantAndStatusInAndRegistrationType(
            consultant,
            List.of(SessionStatus.IN_PROGRESS, SessionStatus.IN_ARCHIVE),
            RegistrationType.REGISTERED);
    return nonNull(count) && count > 0L;
  }

  /** A day of the absence range, only while that absence still matters (ORISO-Frontend#2303). */
  private static java.time.LocalDate absenceDay(Consultant consultant, java.time.LocalDate day) {
    return consultant.isAbsenceOverOn(java.time.LocalDate.now(Consultant.ABSENCE_ZONE))
        ? null
        : day;
  }

  /**
   * Always an object for a consultant, so the frontend can read it without a null check. A stored
   * value that is no longer a known option is dropped instead of failing the whole response.
   */
  static UiPreferencesDTO uiPreferencesOf(Consultant consultant) {
    var dto = new UiPreferencesDTO();
    var stored = consultant.getUiPreferences();
    if (stored == null) {
      return dto;
    }
    dto.setCalendarView(knownOption(stored.get("calendarView"), CalendarViewEnum::fromValue));
    dto.setCircleFormat(knownOption(stored.get("circleFormat"), CircleFormatEnum::fromValue));
    var listFilter = stored.get("listFilter");
    dto.setListFilter(listFilter == null || listFilter.isEmpty() ? null : listFilter);
    return dto;
  }

  private static <E> E knownOption(String value, Function<String, E> fromValue) {
    if (value == null || value.isEmpty()) {
      return null;
    }
    try {
      return fromValue.apply(value);
    } catch (IllegalArgumentException unknownOption) {
      return null;
    }
  }
}
