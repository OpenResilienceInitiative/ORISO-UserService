package de.caritas.cob.userservice.api;

import static de.caritas.cob.userservice.api.helper.EmailNotificationUtils.deserializeNotificationSettingsDTOOrDefaultIfNull;
import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;

import com.google.api.client.util.ArrayMap;
import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.EmailNotificationsDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.NotificationsSettingsDTO;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.helper.json.JsonSerializationUtils;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.model.Admin.AdminBase;
import de.caritas.cob.userservice.api.model.AdminAgency.AdminAgencyBase;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Consultant.ConsultantBase;
import de.caritas.cob.userservice.api.model.ConsultantAgency.ConsultantAgencyBase;
import de.caritas.cob.userservice.api.model.ConsultantAvatarKind;
import de.caritas.cob.userservice.api.model.ConsultantAvatars;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.NotificationsAware;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@SuppressWarnings("java:S1192") // String literals should not be duplicated
public class UserServiceMapper {

  private final UsernameTranscoder usernameTranscoder;

  public Map<String, Object> mapOf(User user) {
    var map = new HashMap<String, Object>();
    map.put("id", user.getUserId());
    map.put("username", user.getUsername());
    map.put("email", user.getEmail());
    map.put("encourage2fa", user.getEncourage2fa());
    map.put("magicLinkLoginEnabled", user.getMagicLinkLoginEnabled());
    map.put("matrixUserId", user.getMatrixUserId());
    map.put("preferredLanguage", user.getLanguageCode().toString());
    map.put("displayViaSidebar", user.getDisplayViaSidebar());
    map.put("languageViaSidebar", user.getLanguageViaSidebar());

    return map;
  }

  public Map<String, Object> mapOf(Consultant consultant, Map<String, Object> additionalMap) {
    var map = new HashMap<String, Object>();
    map.put("id", consultant.getId());
    map.put("firstName", consultant.getFirstName());
    map.put("lastName", consultant.getLastName());
    map.put("email", consultant.getEmail());
    map.put("encourage2fa", consultant.getEncourage2fa());
    map.put("magicLinkLoginEnabled", consultant.getMagicLinkLoginEnabled());
    map.put("notifyEnquiriesRepeating", consultant.getNotifyEnquiriesRepeating());
    map.put(
        "notifyNewChatMessageFromAdviceSeeker",
        consultant.getNotifyNewChatMessageFromAdviceSeeker());
    map.put("walkThroughEnabled", consultant.getWalkThroughEnabled());
    map.put("liveChatViaSidebar", consultant.getLiveChatViaSidebar());
    map.put("uiPreferences", consultant.getUiPreferences());
    map.put("displayViaSidebar", consultant.getDisplayViaSidebar());
    map.put("languageViaSidebar", consultant.getLanguageViaSidebar());
    map.put("matrixUserId", consultant.getMatrixUserId());
    map.put("preferredLanguage", consultant.getLanguageCode().toString());
    map.put("publicSlug", consultant.getPublicSlug());
    map.put("pendingPublicSlug", consultant.getPendingPublicSlug());
    map.put(
        "publicSlugStatus",
        consultant.getPublicSlugStatus() != null ? consultant.getPublicSlugStatus().name() : null);

    var displayName =
        additionalMap.containsKey("displayName")
            ? (String) additionalMap.get("displayName")
            : consultant.getDisplayName();
    if (displayName != null) {
      map.put("displayName", usernameTranscoder.decodeUsername(displayName));
    }

    return map;
  }

  public Map<String, Object> mapOf(
      Page<ConsultantBase> consultantPage,
      List<Consultant> fullConsultants,
      List<AgencyDTO> agencyDTOS,
      List<ConsultantAgencyBase> consultantAgencies,
      Map<Long, String> tenantIdsToNameMap,
      Map<String, List<String>> otherIdentityTypesById) {

    var agencyLookupMap =
        agencyDTOS.stream().collect(Collectors.toMap(AgencyDTO::getId, Function.identity()));

    var fullConsultantLookupMap =
        fullConsultants.stream().collect(Collectors.toMap(Consultant::getId, Function.identity()));

    var consultantAgencyLookupMap =
        consultantAgencies.stream()
            .collect(Collectors.groupingBy(ConsultantAgencyBase::getConsultantId));

    var consultants = new ArrayList<Map<String, Object>>();
    consultantPage.forEach(
        consultantBase -> {
          var fullConsultant = fullConsultantLookupMap.get(consultantBase.getId());
          var agencies =
              nonNull(fullConsultant)
                  ? mapOf(fullConsultant, agencyLookupMap, consultantAgencyLookupMap)
                  : new ArrayList<Map<String, Object>>();
          var otherIdentityTypes =
              nonNull(otherIdentityTypesById)
                  ? otherIdentityTypesById.getOrDefault(
                      consultantBase.getId(), Collections.<String>emptyList())
                  : Collections.<String>emptyList();
          var hasOtherIdentity = !otherIdentityTypes.isEmpty();
          var consultantMap =
              mapOf(
                  consultantBase,
                  fullConsultant,
                  agencies,
                  tenantIdsToNameMap,
                  hasOtherIdentity,
                  otherIdentityTypes);
          consultants.add(consultantMap);
        });

    return Map.of(
        "totalElements",
        (int) consultantPage.getTotalElements(),
        "isFirstPage",
        consultantPage.isFirst(),
        "isLastPage",
        consultantPage.isLast(),
        "consultants",
        consultants);
  }

  public Map<String, Object> mapOfAdmin(
      Page<AdminBase> adminsPage,
      List<Admin> fullAdmins,
      List<AgencyDTO> agencyDTOs,
      List<AdminAgencyBase> agenciesOfAdmin,
      Map<Long, String> tenantIdsToNameMap,
      Set<String> idsWithOtherIdentity) {
    var agencyLookupMap =
        agencyDTOs.stream().collect(Collectors.toMap(AgencyDTO::getId, Function.identity()));

    var fullAdminLookupMap =
        fullAdmins.stream().collect(Collectors.toMap(Admin::getId, Function.identity()));

    var adminAgencyLookupMap =
        agenciesOfAdmin.stream().collect(Collectors.groupingBy(AdminAgencyBase::getAdminId));

    var admins = new ArrayList<Map<String, Object>>();
    adminsPage.forEach(
        adminBase -> {
          var fullAdmin = fullAdminLookupMap.get(adminBase.getId());
          var agencies = mapOfAgencies(fullAdmin, agencyLookupMap, adminAgencyLookupMap);
          var hasOtherIdentity =
              nonNull(idsWithOtherIdentity) && idsWithOtherIdentity.contains(adminBase.getId());
          var adminMap =
              mapOfAdmin(adminBase, fullAdmin, agencies, tenantIdsToNameMap, hasOtherIdentity);
          admins.add(adminMap);
        });

    return Map.of(
        "totalElements",
        (int) adminsPage.getTotalElements(),
        "isFirstPage",
        adminsPage.isFirst(),
        "isLastPage",
        adminsPage.isLast(),
        "admins",
        admins);
  }

  private List<Map<String, Object>> mapOf(
      Consultant consultant,
      Map<Long, AgencyDTO> agencyLookupMap,
      Map<String, List<ConsultantAgencyBase>> caLookupMap) {
    var agencies = new ArrayList<Map<String, Object>>();
    var agencyIdsAdded = new HashSet<Long>();

    if (caLookupMap.containsKey(consultant.getId())) {
      caLookupMap
          .get(consultant.getId())
          .forEach(
              coAgency -> {
                var agencyId = coAgency.getAgencyId();
                if (agencyLookupMap.containsKey(agencyId)
                    && isDeletionConsistent(consultant, coAgency)
                    && isAgencyUnique(agencyIdsAdded, agencyId)) {
                  var agencyDTO = agencyLookupMap.get(agencyId);
                  agencies.add(mapOf(agencyDTO));
                  agencyIdsAdded.add(agencyId);
                }
              });
    }

    return agencies;
  }

  private List<Map<String, Object>> mapOfAgencies(
      Admin admin,
      Map<Long, AgencyDTO> agencyLookupMap,
      Map<String, List<AdminAgencyBase>> aaLookupMap) {
    var agencies = new ArrayList<Map<String, Object>>();
    var agencyIdsAdded = new HashSet<Long>();

    if (aaLookupMap.containsKey(admin.getId())) {
      aaLookupMap
          .get(admin.getId())
          .forEach(
              adminAgency -> {
                var agencyId = adminAgency.getAgencyId();
                if (agencyLookupMap.containsKey(agencyId)
                    && isAgencyUnique(agencyIdsAdded, agencyId)) {
                  var agencyDTO = agencyLookupMap.get(agencyId);
                  agencies.add(mapOf(agencyDTO));
                  agencyIdsAdded.add(agencyId);
                }
              });
    }

    return agencies;
  }

  private Map<String, Object> mapOf(AgencyDTO agencyDTO) {
    Map<String, Object> agencyMap = new HashMap<>();
    agencyMap.put("id", agencyDTO.getId());
    agencyMap.put("name", agencyDTO.getName());
    agencyMap.put("postcode", agencyDTO.getPostcode());
    agencyMap.put("city", agencyDTO.getCity());
    agencyMap.put("description", agencyDTO.getDescription());
    agencyMap.put("isTeamAgency", agencyDTO.getTeamAgency());
    agencyMap.put("isOffline", agencyDTO.getOffline());
    agencyMap.put("consultingType", agencyDTO.getConsultingType());

    return agencyMap;
  }

  public Map<String, Object> mapOf(
      ConsultantBase consultantBase,
      Consultant fullConsultant,
      List<Map<String, Object>> agencies,
      Map<Long, String> tenantIdsToNameMap,
      boolean hasOtherIdentity,
      List<String> otherIdentityTypes) {
    var status =
        isNull(fullConsultant) || isNull(fullConsultant.getStatus())
            ? ConsultantStatus.ERROR.toString()
            : fullConsultant.getStatus().toString();

    Map<String, Object> map = new HashMap<>();
    map.put("id", consultantBase.getId());
    map.put("email", consultantBase.getEmail());
    map.put("firstName", consultantBase.getFirstName());
    map.put("lastName", consultantBase.getLastName());
    map.put("status", status);
    map.put("username", nonNull(fullConsultant) ? fullConsultant.getUsername() : null);
    map.put("absenceMessage", nonNull(fullConsultant) ? fullConsultant.getAbsenceMessage() : null);
    map.put("isAbsent", nonNull(fullConsultant) && fullConsultant.isAbsent());
    map.put("isLanguageFormal", nonNull(fullConsultant) && fullConsultant.isLanguageFormal());
    map.put("isTeamConsultant", nonNull(fullConsultant) && fullConsultant.isTeamConsultant());
    map.put("isSupervisor", nonNull(fullConsultant) && fullConsultant.isSupervisor());
    map.put("displayName", nonNull(fullConsultant) ? fullConsultant.getDisplayName() : null);
    map.put(
        "internalDisplayName",
        nonNull(fullConsultant) ? fullConsultant.getInternalDisplayName() : null);
    map.put("publicSlug", nonNull(fullConsultant) ? fullConsultant.getPublicSlug() : null);
    map.put(
        "pendingPublicSlug",
        nonNull(fullConsultant) ? fullConsultant.getPendingPublicSlug() : null);
    map.put(
        "publicSlugStatus",
        nonNull(fullConsultant) && nonNull(fullConsultant.getPublicSlugStatus())
            ? fullConsultant.getPublicSlugStatus().name()
            : null);
    map.put(
        "createdAt",
        nonNull(fullConsultant) && nonNull(fullConsultant.getCreateDate())
            ? fullConsultant.getCreateDate().toString()
            : null);
    map.put(
        "updatedAt",
        nonNull(fullConsultant) && nonNull(fullConsultant.getUpdateDate())
            ? fullConsultant.getUpdateDate().toString()
            : null);
    map.put(
        "deletedAt",
        nonNull(fullConsultant) && nonNull(fullConsultant.getDeleteDate())
            ? fullConsultant.getDeleteDate().toString()
            : null);
    map.put("deletionImmediate", nonNull(fullConsultant) && fullConsultant.isDeletionImmediate());
    map.put("agencies", agencies);
    Long tenantId = nonNull(fullConsultant) ? fullConsultant.getTenantId() : null;
    map.put("tenantId", tenantId);
    map.put(
        "tenantName",
        tenantIdsToNameMap.containsKey(tenantId)
            ? tenantIdsToNameMap.get(tenantId)
            : StringUtils.EMPTY);
    map.put("hasOtherIdentity", hasOtherIdentity);
    map.put(
        "otherIdentityTypes",
        nonNull(otherIdentityTypes) ? otherIdentityTypes : Collections.emptyList());
    return map;
  }

  public Map<String, Object> mapOfAdmin(
      AdminBase adminBase,
      Admin fullAdmin,
      List<Map<String, Object>> agencies,
      Map<Long, String> tenantIdsToNameMap,
      boolean hasOtherIdentity) {

    Map<String, Object> map = new HashMap<>();
    map.put("id", adminBase.getId());
    map.put("email", adminBase.getEmail());
    map.put("firstName", adminBase.getFirstName());
    map.put("lastName", adminBase.getLastName());
    map.put("username", fullAdmin.getUsername());
    map.put("type", fullAdmin.getType());
    map.put("tenantId", fullAdmin.getTenantId());
    map.put("tenantName", getTenantName(fullAdmin, tenantIdsToNameMap));
    map.put(
        "createdAt",
        nonNull(fullAdmin.getCreateDate()) ? fullAdmin.getCreateDate().toString() : null);
    map.put(
        "updatedAt",
        nonNull(fullAdmin.getUpdateDate()) ? fullAdmin.getUpdateDate().toString() : null);
    map.put("agencies", agencies);
    map.put("hasOtherIdentity", hasOtherIdentity);

    return map;
  }

  private String getTenantName(Admin fullAdmin, Map<Long, String> tenantIdsToNameMap) {
    return tenantIdsToNameMap.containsKey(fullAdmin.getTenantId())
        ? tenantIdsToNameMap.get(fullAdmin.getTenantId())
        : StringUtils.EMPTY;
  }

  public Optional<Map<String, Object>> mapOf(Optional<Session> optionalSession) {
    if (optionalSession.isEmpty()) {
      return Optional.empty();
    }

    var session = optionalSession.get();
    var map = new ArrayMap<String, Object>();
    if (nonNull(session.getMatrixRoomId())) {
      map.put("chatId", session.getMatrixRoomId());
    }
    map.put("adviceSeekerId", session.getUser().getUserId());
    map.put("status", session.getStatus().toString());
    map.put("consultingTypeId", session.getConsultingTypeId());
    if (nonNull(session.getAgencyId())) {
      map.put("agencyId", session.getAgencyId());
    }
    if (nonNull(session.getMainTopicId())) {
      map.put("mainTopicId", session.getMainTopicId());
    }
    if (nonNull(session.getCreateDate())) {
      map.put("createDate", session.getCreateDate());
    }
    map.put("registrationType", session.getRegistrationType());

    return Optional.of(map);
  }

  private boolean isAgencyUnique(HashSet<Long> agencyIdsAdded, Long agencyId) {
    return !agencyIdsAdded.contains(agencyId);
  }

  private boolean isDeletionConsistent(
      Consultant consultant, ConsultantAgencyBase consultantAgency) {
    return !(isNull(consultant.getDeleteDate()) && nonNull(consultantAgency.getDeleteDate()));
  }

  public String roomIdOf(Map<String, String> chatMap) {
    return chatMap.get("roomId");
  }

  public String userIdOf(Map<String, String> chatMap) {
    return chatMap.get("userId");
  }

  public Consultant consultantOf(Consultant consultant, Map<String, Object> patchMap) {
    if (patchMap.containsKey("email")) {
      consultant.setEmail((String) patchMap.get("email"));
    }
    if (patchMap.containsKey("firstName")) {
      consultant.setFirstName((String) patchMap.get("firstName"));
    }
    if (patchMap.containsKey("lastName")) {
      consultant.setLastName((String) patchMap.get("lastName"));
    }
    if (patchMap.containsKey("encourage2fa")) {
      consultant.setEncourage2fa((Boolean) patchMap.get("encourage2fa"));
    }
    if (patchMap.containsKey("magicLinkLoginEnabled")) {
      consultant.setMagicLinkLoginEnabled((Boolean) patchMap.get("magicLinkLoginEnabled"));
    }
    if (patchMap.containsKey("preferredLanguage")) {
      var preferredLanguage = (String) patchMap.get("preferredLanguage");
      consultant.setLanguageCode(LanguageCode.valueOf(preferredLanguage));
    }
    if (patchMap.containsKey("walkThroughEnabled")) {
      consultant.setWalkThroughEnabled((Boolean) patchMap.get("walkThroughEnabled"));
    }
    if (patchMap.containsKey("liveChatViaSidebar")) {
      consultant.setLiveChatViaSidebar((Boolean) patchMap.get("liveChatViaSidebar"));
    }
    if (patchMap.containsKey("uiPreferences")) {
      @SuppressWarnings("unchecked")
      var patch = (Map<String, String>) patchMap.get("uiPreferences");
      consultant.setUiPreferences(mergeUiPreferences(consultant.getUiPreferences(), patch));
    }
    if (patchMap.containsKey("displayViaSidebar")) {
      consultant.setDisplayViaSidebar((Boolean) patchMap.get("displayViaSidebar"));
    }
    if (patchMap.containsKey("languageViaSidebar")) {
      consultant.setLanguageViaSidebar((Boolean) patchMap.get("languageViaSidebar"));
    }
    if (patchMap.containsKey("avatarKind") || patchMap.containsKey("avatarId")) {
      patchConsultantAvatar(consultant, patchMap);
    }
    if (patchMap.containsKey("notifyEnquiriesRepeating")) {
      consultant.setNotifyEnquiriesRepeating((Boolean) patchMap.get("notifyEnquiriesRepeating"));
    }
    if (patchMap.containsKey("notifyNewChatMessageFromAdviceSeeker")) {
      var notify = (Boolean) patchMap.get("notifyNewChatMessageFromAdviceSeeker");
      consultant.setNotifyNewChatMessageFromAdviceSeeker(notify);
    }
    if (patchMap.containsKey("displayName")) {
      consultant.setDisplayName((String) patchMap.get("displayName"));
    }
    if (patchMap.containsKey("termsAndConditionsConfirmation")
        && (patchMap.get("termsAndConditionsConfirmation") instanceof Boolean)) {
      consultant.setTermsAndConditionsConfirmation(LocalDateTime.now());
    }
    if (patchMap.containsKey("dataPrivacyConfirmation")
        && (patchMap.get("dataPrivacyConfirmation") instanceof Boolean)) {
      consultant.setDataPrivacyConfirmation(LocalDateTime.now());
    }

    if (patchMap.containsKey("emailNotifications")) {
      patchEmailNotificationSettings(consultant, patchMap);
    }

    return consultant;
  }

  public Optional<String> encodedDisplayNameOf(Map<String, Object> patchMap) {
    if (patchMap.containsKey("displayName")) {
      var displayName = (String) patchMap.get("displayName");
      var encodedDisplayName = usernameTranscoder.encodeUsername(displayName);

      return Optional.of(encodedDisplayName);
    }

    return Optional.empty();
  }

  public Optional<String> displayNameOf(Map<String, Object> patchMap) {
    if (patchMap.containsKey("displayName")) {
      var displayName = (String) patchMap.get("displayName");
      return Optional.of(displayName);
    }

    return Optional.empty();
  }

  public User adviceSeekerOf(User adviceSeeker, Map<String, Object> patchMap) {
    if (patchMap.containsKey("email")) {
      adviceSeeker.setEmail((String) patchMap.get("email"));
    }
    if (patchMap.containsKey("encourage2fa")) {
      adviceSeeker.setEncourage2fa((Boolean) patchMap.get("encourage2fa"));
    }
    if (patchMap.containsKey("magicLinkLoginEnabled")) {
      adviceSeeker.setMagicLinkLoginEnabled((Boolean) patchMap.get("magicLinkLoginEnabled"));
    }
    if (patchMap.containsKey("displayViaSidebar")) {
      adviceSeeker.setDisplayViaSidebar((Boolean) patchMap.get("displayViaSidebar"));
    }
    if (patchMap.containsKey("languageViaSidebar")) {
      adviceSeeker.setLanguageViaSidebar((Boolean) patchMap.get("languageViaSidebar"));
    }
    if (patchMap.containsKey("preferredLanguage")) {
      var preferredLanguage = (String) patchMap.get("preferredLanguage");
      adviceSeeker.setLanguageCode(LanguageCode.valueOf(preferredLanguage));
    }
    if (patchMap.containsKey("termsAndConditionsConfirmation")
        && (patchMap.get("termsAndConditionsConfirmation") instanceof Boolean)) {
      adviceSeeker.setTermsAndConditionsConfirmation(LocalDateTime.now());
    }
    if (patchMap.containsKey("dataPrivacyConfirmation")
        && (patchMap.get("dataPrivacyConfirmation") instanceof Boolean)) {
      adviceSeeker.setDataPrivacyConfirmation(LocalDateTime.now());
    }
    if (patchMap.containsKey("emailNotifications")) {
      patchEmailNotificationSettings(adviceSeeker, patchMap);
    }
    if (patchMap.containsKey("avatarId")) {
      var avatarId = (String) patchMap.get("avatarId");
      adviceSeeker.setAvatarId(avatarId == null || avatarId.isBlank() ? null : avatarId.trim());
    }

    return adviceSeeker;
  }

  /**
   * The counsellor's own pick in the app (#1240). What the request omits keeps its stored value, as
   * in the admin form (#1046), except that a motif id sent alone means ICON. The pair goes through
   * {@link ConsultantAvatars#apply}, so explicit INITIALS keeps initials, while an empty id without
   * a kind restores the default.
   */
  private void patchConsultantAvatar(Consultant consultant, Map<String, Object> patchMap) {
    var avatarId =
        patchMap.containsKey("avatarId")
            ? (String) patchMap.get("avatarId")
            : consultant.getAvatarId();
    ConsultantAvatarKind avatarKind;
    if (patchMap.containsKey("avatarKind")) {
      avatarKind = ConsultantAvatarKind.fromNameOrNull((String) patchMap.get("avatarKind"));
    } else if (avatarId != null && !avatarId.isBlank()) {
      avatarKind = ConsultantAvatarKind.ICON;
    } else if (patchMap.containsKey("avatarId")) {
      avatarKind = null;
    } else {
      avatarKind = consultant.getAvatarKind();
    }
    ConsultantAvatars.apply(consultant, avatarKind, avatarId);
  }

  private void patchEmailNotificationSettings(
      NotificationsAware adviceSeeker, Map<String, Object> patchMap) {
    EmailNotificationsDTO emailNotifications =
        (EmailNotificationsDTO) patchMap.get("emailNotifications");
    patchEmailNotificationSettings(adviceSeeker, emailNotifications);
  }

  private void patchEmailNotificationSettings(
      NotificationsAware user, EmailNotificationsDTO emailNotifications) {
    boolean notificationsEnabled = nullAsFalse(emailNotifications.getEmailNotificationsEnabled());
    user.setNotificationsEnabled(notificationsEnabled);
    NotificationsSettingsDTO patchedSettings =
        patchNotificationsSettingsDTO(user, emailNotifications);
    user.setNotificationsSettings(JsonSerializationUtils.serializeToJsonString(patchedSettings));
  }

  /**
   * One switch of the notification matrix, as a getter/setter pair.
   *
   * <p>A list rather than a chain of ifs on purpose. The failure mode of the chain is a forgotten
   * block, and a forgotten block does not fail — it silently drops one switch on every save, which
   * is the hardest kind of bug to notice in a settings screen. `NotificationsSettingsMergeTest`
   * walks the DTO by reflection so a field added to the API spec and not added here fails the
   * build.
   */
  record NotificationSetting(
      Function<NotificationsSettingsDTO, Boolean> read,
      BiConsumer<NotificationsSettingsDTO, Boolean> write) {}

  static final List<NotificationSetting> NOTIFICATION_SETTINGS =
      List.of(
          new NotificationSetting(
              NotificationsSettingsDTO::getAppointmentNotificationEnabled,
              NotificationsSettingsDTO::setAppointmentNotificationEnabled),
          new NotificationSetting(
              NotificationsSettingsDTO::getNewChatMessageNotificationEnabled,
              NotificationsSettingsDTO::setNewChatMessageNotificationEnabled),
          new NotificationSetting(
              NotificationsSettingsDTO::getInitialEnquiryNotificationEnabled,
              NotificationsSettingsDTO::setInitialEnquiryNotificationEnabled),
          new NotificationSetting(
              NotificationsSettingsDTO::getReassignmentNotificationEnabled,
              NotificationsSettingsDTO::setReassignmentNotificationEnabled),
          new NotificationSetting(
              NotificationsSettingsDTO::getAssignmentNotificationEnabled,
              NotificationsSettingsDTO::setAssignmentNotificationEnabled),
          new NotificationSetting(
              NotificationsSettingsDTO::getInternalChatNotificationEnabled,
              NotificationsSettingsDTO::setInternalChatNotificationEnabled),
          new NotificationSetting(
              NotificationsSettingsDTO::getFeedbackNotificationEnabled,
              NotificationsSettingsDTO::setFeedbackNotificationEnabled),
          new NotificationSetting(
              NotificationsSettingsDTO::getServiceNoticeNotificationEnabled,
              NotificationsSettingsDTO::setServiceNoticeNotificationEnabled));

  private NotificationsSettingsDTO patchNotificationsSettingsDTO(
      NotificationsAware user, EmailNotificationsDTO emailNotifications) {
    NotificationsSettingsDTO newSettings = emailNotifications.getSettings();
    NotificationsSettingsDTO existingSettings =
        deserializeNotificationSettingsDTOOrDefaultIfNull(user);

    // A null means "not sent in this patch", not "switch it off": the settings
    // screen sends one switch at a time.
    for (NotificationSetting setting : NOTIFICATION_SETTINGS) {
      Boolean value = setting.read().apply(newSettings);
      if (value != null) {
        setting.write().accept(existingSettings, value);
      }
    }
    return existingSettings;
  }

  private boolean nullAsFalse(Boolean topicsInRegistrationEnabled) {
    return Boolean.TRUE.equals(topicsInRegistrationEnabled);
  }

  public List<Long> agencyIdsOf(List<ConsultantAgencyBase> consultantAgencies) {
    return consultantAgencies.stream()
        .map(ConsultantAgencyBase::getAgencyId)
        .distinct()
        .collect(Collectors.toList());
  }

  /**
   * Merges a preferences patch into the stored preferences (ORISO-Frontend#2558): a value sets the
   * preference, an empty string clears it, and a preference missing from the patch stays as it is.
   * Returns a new map so the change is always detected, or null once nothing is left.
   */
  static Map<String, String> mergeUiPreferences(
      Map<String, String> stored, Map<String, String> patch) {
    var merged = new HashMap<String, String>();
    if (stored != null) {
      merged.putAll(stored);
    }
    if (patch != null) {
      patch.forEach(
          (key, value) -> {
            if (value == null || value.isEmpty()) {
              merged.remove(key);
            } else {
              merged.put(key, value);
            }
          });
    }
    return merged.isEmpty() ? null : merged;
  }
}
