package de.caritas.cob.userservice.api.adapters.web.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import de.caritas.cob.userservice.api.adapters.web.dto.serialization.DecodeUsernameJsonSerializer;
import io.swagger.annotations.ApiModel;
import io.swagger.annotations.ApiModelProperty;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import tools.jackson.databind.annotation.JsonSerialize;

@AllArgsConstructor
@NoArgsConstructor
@Getter
@Setter
@Builder
@ApiModel(value = "UserData")
public class UserDataResponseDTO {

  @ApiModelProperty(example = "ajsd89-sdf9-sadk-as8j-asdf8jo")
  private String userId;

  @ApiModelProperty(readOnly = true)
  private String chatRecoveryMode;

  @ApiModelProperty(readOnly = true)
  private Long chatRecoveryPolicyRevision;

  @ApiModelProperty(example = "max.muster", position = 1)
  @JsonSerialize(using = DecodeUsernameJsonSerializer.class)
  private String userName;

  @ApiModelProperty(example = "Max", position = 2)
  private String firstName;

  @ApiModelProperty(example = "Mustermann", position = 3)
  private String lastName;

  @ApiModelProperty(example = "maxmuster@mann.com", position = 4)
  private String email;

  @ApiModelProperty(example = "true", position = 5)
  private boolean isAbsent;

  @ApiModelProperty(example = "true", position = 6)
  private boolean isFormalLanguage;

  @ApiModelProperty(position = 7)
  private Set<String> languages;

  @ApiModelProperty(example = "Bin mal weg...", position = 8)
  private String absenceMessage;

  /** First day of a planned absence (ORISO-Frontend#2303); only while it is not over. */
  @ApiModelProperty(example = "2026-12-21")
  private LocalDate absenceStart;

  /** Last day of the absence, inclusive; missing = until switched off. */
  @ApiModelProperty(example = "2027-01-03")
  private LocalDate absenceEnd;

  @ApiModelProperty(example = "true", position = 9)
  private boolean isInTeamAgency;

  @ApiModelProperty(position = 10)
  private List<AgencyDTO> agencies;

  @ApiModelProperty(position = 11)
  private Set<String> userRoles;

  @ApiModelProperty(position = 12)
  private Set<String> grantedAuthorities;

  private LinkedHashMap<String, Object> consultingTypes;
  private boolean hasAnonymousConversations;
  private boolean hasArchive;
  private TwoFactorAuthDTO twoFactorAuth;
  private String displayName;
  private Boolean isDisplayNameEditable;

  @com.fasterxml.jackson.annotation.JsonInclude(
      com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
  @ApiModelProperty(readOnly = true)
  @com.fasterxml.jackson.annotation.JsonProperty(
      access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
  private Boolean isAskerEmailCollectionAllowed;

  /**
   * Advice seekers only (#1575): true while the account is a temporary guest account that ORISO
   * deletes later (ADR-029). Absent for consultants and admins.
   */
  @com.fasterxml.jackson.annotation.JsonInclude(
      com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
  @ApiModelProperty(readOnly = true)
  @com.fasterxml.jackson.annotation.JsonProperty(
      access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
  private Boolean temporaryAccount;

  /** #1662: whether "Konto behalten" will succeed for this temporary account. */
  @ApiModelProperty(readOnly = true)
  @com.fasterxml.jackson.annotation.JsonProperty(
      access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
  private Boolean temporaryAccountKeepAllowed;

  private String publicSlug;

  private String pendingPublicSlug;

  private String publicSlugStatus;

  /** Counsellor avatar choice (#1046): ICON, INITIALS or PICTURE; null when nothing was chosen. */
  private String avatarKind;

  /**
   * Consultants: id of the chosen counsellor motif, only set together with avatarKind = ICON.
   * Advice seekers (#1240): id of the chosen animal; null when the default applies.
   */
  private String avatarId;

  @JsonIgnore private Boolean encourage2fa;

  /** Backs twoFactorAuth.isRequired; not a field of its own on the wire. */
  @JsonIgnore private Boolean twoFactorRequired;

  /**
   * The account still carries the password its administrator chose. Travels as its own field: it is
   * a fact about the password, not about a factor.
   */
  private Boolean passwordChangeRequired;

  private Boolean magicLinkLoginEnabled;

  private Boolean e2eEncryptionEnabled;

  private Boolean isWalkThroughEnabled;

  /** Consultants only: live-chat availability is controlled from the navigation rail. */
  private Boolean liveChatViaSidebar;

  /**
   * Consultants only: the counsellor's favourite defaults (ORISO-Frontend#2558). Absent for advice
   * seekers.
   */
  @com.fasterxml.jackson.annotation.JsonInclude(
      com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
  private UiPreferencesDTO uiPreferences;

  /** Consultants and askers: the display (Anzeige) item is pinned in the navigation rail. */
  private Boolean displayViaSidebar;

  /** Consultants and askers: the language (Sprache) item is pinned in the navigation rail. */
  private Boolean languageViaSidebar;

  private Set<EmailToggle> emailToggles;

  private LanguageCode preferredLanguage;

  private LocalDateTime termsAndConditionsConfirmation;

  private LocalDateTime dataPrivacyConfirmation;

  private Boolean available;

  private EmailNotificationsDTO emailNotifications;

  private Set<SessionDTO> sessions;
}
