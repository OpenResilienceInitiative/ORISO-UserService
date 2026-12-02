package de.caritas.cob.userservice.api.adapters.web.dto;

import static de.caritas.cob.userservice.api.helper.UserHelper.AGENCY_ID_MAX;
import static de.caritas.cob.userservice.api.helper.UserHelper.AGENCY_ID_MIN;
import static de.caritas.cob.userservice.api.helper.UserHelper.AGE_REGEXP;
import static de.caritas.cob.userservice.api.helper.UserHelper.CONSULTING_TYPE_REGEXP;
import static de.caritas.cob.userservice.api.helper.UserHelper.REFERER_REGEXP;
import static de.caritas.cob.userservice.api.helper.UserHelper.REGISTRATION_REF_REGEXP;
import static de.caritas.cob.userservice.api.helper.UserHelper.STATE_REGEXP;
import static de.caritas.cob.userservice.api.helper.UserHelper.TERMS_ACCEPTED_REGEXP;
import static de.caritas.cob.userservice.api.helper.UserHelper.VALID_POSTCODE_REGEX;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.google.common.collect.Lists;
import de.caritas.cob.userservice.api.adapters.web.dto.serialization.EncodeUsernameJsonDeserializer;
import de.caritas.cob.userservice.api.adapters.web.dto.serialization.UrlDecodePasswordJsonDeserializer;
import de.caritas.cob.userservice.api.adapters.web.dto.validation.ValidAge;
import de.caritas.cob.userservice.api.adapters.web.dto.validation.ValidState;
import de.caritas.cob.userservice.api.helper.PasswordPolicy;
import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.apache.commons.lang3.StringUtils;
import tools.jackson.databind.annotation.JsonDeserialize;

/** User model */
@AllArgsConstructor
@NoArgsConstructor
@Getter
@Setter
@ApiModel(value = "User")
@ValidAge
@ValidState
@Builder
public class UserDTO implements UserRegistrationDTO {

  @NotBlank(message = "{user.username.notBlank}")
  @NotNull(message = "{user.username.notBlank}")
  @ApiModelProperty(required = true, example = "max94")
  @JsonDeserialize(using = EncodeUsernameJsonDeserializer.class)
  @JsonProperty("username")
  private String username;

  /**
   * Required unless the check-in of the registration journey keeps the postcode for neither the
   * counsellor nor the statistics (ADR-040 decision 9), see RegistrationCheckIn.
   */
  @Pattern(regexp = VALID_POSTCODE_REGEX, message = "{user.custom.postcode.invalid}")
  @ApiModelProperty(required = true, example = "\"79098\"", position = 1)
  @JsonProperty("postcode")
  private String postcode;

  @NotNull(message = "{user.custom.agency.notNull}")
  @Min(value = AGENCY_ID_MIN, message = "{user.custom.agency.invalid}")
  @Max(value = AGENCY_ID_MAX, message = "{user.custom.agency.invalid}")
  @ApiModelProperty(required = true, example = "\"15\"", position = 2)
  @JsonProperty("agencyId")
  private Long agencyId;

  @NotBlank(message = "{user.password.notBlank}")
  @Size(min = PasswordPolicy.MIN_LENGTH, message = "{user.password.tooShort}")
  @ApiModelProperty(required = true, example = "pass@w0rd", position = 3)
  @JsonDeserialize(using = UrlDecodePasswordJsonDeserializer.class)
  @JsonProperty("password")
  private String password;

  /** Optional first ordinary-session alias, separate from the immutable login username. */
  @JsonInclude(value = Include.NON_NULL)
  @JsonProperty("displayName")
  private String displayName;

  @JsonInclude(value = Include.NON_NULL)
  @Email(message = "{user.email.invalid}")
  @ApiModelProperty(example = "max@mustermann.de", position = 4)
  @JsonProperty("email")
  private String email;

  @JsonInclude(value = Include.NON_NULL)
  @Pattern(regexp = AGE_REGEXP, message = "{user.custom.age.invalid}")
  @ApiModelProperty(example = "1", position = 7)
  @JsonProperty("age")
  private String age;

  @JsonInclude(value = Include.NON_NULL)
  @Pattern(regexp = STATE_REGEXP, message = "{user.custom.state.invalid}")
  @JsonProperty("state")
  @ApiModelProperty(example = "\"16\"", position = 9)
  private String state;

  @Pattern(regexp = TERMS_ACCEPTED_REGEXP, message = "{user.custom.termsAccepted.invalid}")
  @ApiModelProperty(required = true, example = "\"true\"", position = 10)
  @JsonProperty("termsAccepted")
  private String termsAccepted;

  @Pattern(regexp = CONSULTING_TYPE_REGEXP, message = "{user.consultingType.invalid}")
  @ApiModelProperty(required = true, example = "\"0\"", position = 11)
  @JsonProperty("consultingType")
  private String consultingType;

  @JsonProperty("consultantId")
  private String consultantId;

  private boolean newUserAccount;

  /**
   * "Join without an account" from a group invite link (FE#1499): nobody can log in again once the
   * browser is closed, so the account is deleted after {@code
   * user.temporary.deleteWorkflow.maxAge}.
   */
  @ApiModelProperty(required = false, example = "true")
  @JsonProperty("temporary")
  private boolean temporary;

  @ApiModelProperty(required = false, example = "\"1\"", position = 12)
  @JsonProperty("tenantId")
  private Long tenantId;

  @ApiModelProperty(required = false, example = "\"2\"", position = 13)
  @JsonProperty("mainTopicId")
  private Long mainTopicId;

  @ApiModelProperty(required = false, example = "\"MALE\"", position = 14)
  @JsonProperty("gender")
  @JsonAlias("userGender")
  private String userGender;

  @ApiModelProperty(required = false, example = "\"[1,5]\"")
  @JsonProperty("topicIds")
  private Collection<Long> topicIds = Lists.newArrayList();

  @ApiModelProperty(required = false, example = "\"RELATIVE_COUNSELLING\"")
  @JsonProperty("counsellingRelation")
  private String counsellingRelation;

  private LanguageCode preferredLanguage;

  @ApiModelProperty(required = false, example = "\"referer\"")
  @Pattern(regexp = REFERER_REGEXP, message = "{user.custom.referer.invalid}")
  @JsonProperty("referer")
  private String referer;

  /**
   * Self-help group the person joins through its invite link. Set, the registration assigns the
   * group instead of opening a counselling enquiry at the agency.
   */
  @ApiModelProperty(required = false, example = "19")
  @JsonProperty("groupChatId")
  private Long groupChatId;

  /** The secret part of that group's invite link; required with {@link #groupChatId}. */
  @ApiModelProperty(required = false)
  @JsonProperty("groupChatInviteToken")
  private String groupChatInviteToken;

  /**
   * Token of the counsellor direct link that creates this temporary account (ADR-029 §3, #1476).
   * Requires {@code temporary}; the account copies the platform lifetimes and opens no enquiry.
   */
  @ApiModelProperty(required = false, example = "\"a1b2c3\"")
  @JsonProperty("directLinkToken")
  private String directLinkToken;

  /**
   * Opaque reference of a registration add-on (ADR-034). Not stored; announced once in {@code
   * user.registered} so the add-on can link what it stored before the account existed.
   */
  @ApiModelProperty(required = false, example = "\"r3f_a1-B2\"")
  @Pattern(regexp = REGISTRATION_REF_REGEXP, message = "{user.registrationRef.invalid}")
  @JsonProperty("registrationRef")
  private String registrationRef;

  /** The registration journey whose check-in the person ran (ADR-040). */
  @ApiModelProperty(hidden = true)
  @JsonProperty("processJourneyId")
  private String processJourneyId;

  /** The check-in answers per step: {@code {stepId: {questions: {questionId: answer}}}}. */
  @ApiModelProperty(hidden = true)
  @JsonProperty("processAnswers")
  private Map<String, Object> processAnswers;

  /** The age is in years, kept as the session's age and not as a consulting type's age code. */
  @ApiModelProperty(hidden = true)
  @JsonProperty("ageInYears")
  private Boolean ageInYears;

  /** How the person came: a link address or a preselected centre; none for the registration. */
  @ApiModelProperty(hidden = true)
  @JsonProperty("entry")
  private RegistrationEntryDTO entry;

  /**
   * Every choice of the shown check-in steps, whatever its use, only for the centre check: never
   * stored, logged or copied.
   */
  @ApiModelProperty(hidden = true)
  @JsonProperty("matchAnswers")
  private Map<String, List<String>> matchAnswers;

  public Integer getUserAge() {
    return StringUtils.isNumeric(age) ? Integer.valueOf(age) : null;
  }

  public UserDTO(String email) {
    this.email = email;
  }

  public UserDTO(
      String username,
      String postcode,
      Long agencyId,
      String password,
      String email,
      String termsAccepted,
      String consultingTypeId) {
    this.username = username;
    this.postcode = postcode;
    this.agencyId = agencyId;
    this.password = password;
    this.email = email;
    this.termsAccepted = termsAccepted;
    this.consultingType = consultingTypeId;
  }

  public UserDTO(String age, String state, String consultingType) {
    this.age = age;
    this.state = state;
    this.consultingType = consultingType;
  }

  @JsonIgnore
  public boolean isConsultantSet() {
    return isNotBlank(consultantId);
  }

  @Override
  public String toString() {
    return "UserDTO{"
        + "username='"
        + username
        + '\''
        + ", postcode='"
        + postcode
        + '\''
        + ", agencyId="
        + agencyId
        + ", age='"
        + age
        + '\''
        + ", state='"
        + state
        + '\''
        + ", termsAccepted='"
        + termsAccepted
        + '\''
        + ", consultingType='"
        + consultingType
        + '\''
        + ", tenantId='"
        + tenantId
        + '\''
        + ", mainTopicId='"
        + mainTopicId
        + '\''
        + ", gender='"
        + userGender
        + '\''
        + ", topicIds='"
        + topicIds
        + '\''
        + ", counsellingRelation='"
        + counsellingRelation
        + '\''
        + ", groupChatId="
        + groupChatId
        + '}';
  }
}
