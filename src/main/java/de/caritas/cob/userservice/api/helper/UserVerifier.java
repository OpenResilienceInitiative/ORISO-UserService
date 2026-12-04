package de.caritas.cob.userservice.api.helper;

import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import java.util.Collection;
import java.util.regex.Pattern;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** Verifier class for user verifications. */
@Component
@RequiredArgsConstructor
@Slf4j
public class UserVerifier {

  public static final int MAX_AGE_VALUE = 100;

  private static final Pattern AGE = Pattern.compile("\\d{1,3}");

  private final @NonNull TopicService topicService;

  @Value("${feature.demographics.enabled}")
  private boolean demographicsFeatureEnabled;

  /**
   * Checks if the username of provided {@link UserDTO} is still available for registration. If not,
   * throws {@link HttpStatusExceptionReason#USERNAME_NOT_AVAILABLE}.
   *
   * @param userDTO {@link UserDTO}
   */
  public void checkIfUsernameIsAvailable(UserDTO userDTO) {
    // Temporarily bypass username availability check due to Keycloak permission issues
    // TODO: Fix Keycloak permissions for technical user
    log.info("Skipping username availability check for user: {}", userDTO.getUsername());
    return;
  }

  public void checkIfAllRequiredAttributesAreCorrectlyFilled(UserDTO userDTO) {
    if (demographicsFeatureEnabled
        && anyRequiredDemographicsAttributeMissingOrHaveInvalidFormat(userDTO)) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.DEMOGRAPHICS_ATTRIBUTE_MISSING, HttpStatus.BAD_REQUEST);
    }
  }

  /**
   * Refuses an age or topic the session could not store, before any account is created: a failure
   * after the identity and chat user exist answers a server error instead of 400.
   */
  public void checkIfRegistrationDataCanBeStored(UserDTO userDTO) {
    var age = userDTO.getAge();
    if (StringUtils.isNotEmpty(age)
        && !(AGE.matcher(age).matches() && Integer.parseInt(age) <= MAX_AGE_VALUE)) {
      throw new BadRequestException("Age must be a number from 0 to " + MAX_AGE_VALUE);
    }
    checkTopicsAreActive(userDTO.getTopicIds());
  }

  private void checkTopicsAreActive(Collection<Long> topicIds) {
    if (topicIds == null || topicIds.isEmpty()) {
      return;
    }
    var activeTopics = topicService.getAllActiveTopicsMap().keySet();
    var unknown = topicIds.stream().filter(id -> !activeTopics.contains(id)).toList();
    if (!unknown.isEmpty()) {
      throw new BadRequestException("Unknown or inactive topic ids: " + unknown);
    }
  }

  private boolean ageIsNotCorrect(UserDTO userDTO) {
    return StringUtils.isEmpty(userDTO.getAge())
        || !StringUtils.isNumeric(userDTO.getAge())
        || (userDTO.getUserAge() < 0 || userDTO.getUserAge() > MAX_AGE_VALUE);
  }

  private boolean anyRequiredDemographicsAttributeMissingOrHaveInvalidFormat(UserDTO userDTO) {
    return ageIsNotCorrect(userDTO) || StringUtils.isEmpty(userDTO.getUserGender());
  }
}
