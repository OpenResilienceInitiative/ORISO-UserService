package de.caritas.cob.userservice.api.service;

import static org.apache.commons.lang3.StringUtils.isBlank;

import com.google.common.collect.Lists;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CaseHandoverListStatusDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionUserDTO;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.CaseHandoverConsentMode;
import de.caritas.cob.userservice.api.model.CaseHandoverReasonPolicy;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Direction;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest.Status;
import de.caritas.cob.userservice.api.model.CaseSharingModel;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantTopic;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.HandoverCandidate;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.SessionTopic;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CaseHandoverReasonPolicyRepository;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository.CandidateStatusRequest;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.agency.CaseSharingGate;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import de.caritas.cob.userservice.api.service.notification.AskerNotificationChannelPolicy;
import de.caritas.cob.userservice.api.service.notification.CaseHandoverEmailNotification;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.session.SessionMapper;
import de.caritas.cob.userservice.api.service.session.SessionOwnershipService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.BooleanPermissionPolicy;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverConsentValue;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.ConsentPermissionPolicy;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.ExplanationLevelPermissionPolicy;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.IntegerPermissionPolicy;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.MultilingualTextPermissionPolicy;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.PermissionPolicyMode;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.StringListPermissionPolicy;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
@Slf4j
public class CaseHandoverService {

  private static final String ADVICE_NEEDED = CaseHandoverReasonCodes.ADVICE_REQUESTED;
  private static final int DEFAULT_ADVICE_ACCESS_DURATION_MINUTES = 180;
  private static final int CANDIDATE_TOPIC_BATCH_SIZE = 500;
  private static final String POLICY_AUTHORITY = "platform-admin-default-case-handover-policy";
  private static final String TENANT_POLICY_AUTHORITY = "tenant-service-resolved";
  private static final String OUTCOME_ACTIVE_OWNER = "ACTIVE_OWNER";
  private static final String OUTCOME_ACCESS_GRANTED = "ACCESS_GRANTED";
  private static final String OUTCOME_ACCESS_DENIED = "ACCESS_DENIED";
  private static final String OUTCOME_PENDING_CLIENT_CONSENT = "PENDING_CLIENT_CONSENT";
  private static final String OUTCOME_PENDING_RECIPIENT_ACCEPTANCE = "PENDING_RECIPIENT_ACCEPTANCE";
  private static final String OUTCOME_RECIPIENT_DECLINED = "RECIPIENT_DECLINED";
  private static final String OUTCOME_OFFER_WITHDRAWN = "OFFER_WITHDRAWN";
  private static final String OUTCOME_ACCESS_REQUEST_WITHDRAWN = "ACCESS_REQUEST_WITHDRAWN";
  private static final String OUTCOME_ACCESS_GRANTED_PENDING_CLIENT_OPTOUT =
      "ACCESS_GRANTED_PENDING_CLIENT_OPTOUT";
  private static final String OUTCOME_CLIENT_OPTOUT_CONFIRMED = "CLIENT_OPTOUT_CONFIRMED";
  private static final String OUTCOME_CLIENT_OPTOUT_DECLINED_AFTER_TAKEOVER =
      "CLIENT_OPTOUT_DECLINED_AFTER_TAKEOVER";
  private static final String OUTCOME_CLIENT_CONSENT_DECLINED = "CLIENT_CONSENT_DECLINED";
  private static final String OUTCOME_ACCESS_EXPIRED = "ACCESS_EXPIRED";
  private static final String OUTCOME_ALREADY_ANSWERED = "ALREADY_ANSWERED";
  private static final String OUTCOME_NOT_REQUESTED = "NOT_REQUESTED";
  static final String OUTCOME_TEAM_READER = "TEAM_READER";
  private static final String OUTCOME_RECLAIMED = "RECLAIMED";

  /** ADR-002: "counsellor left" has no reclaim. ASSIGNMENT_ENDED is its successor (#1245). */
  static final Set<String> PERMANENT_HANDOVER_REASONS =
      Set.of("COUNSELLOR_LEFT", "ASSIGNMENT_ENDED");

  private static final String CO_ACCESS_EXPIRY_TASK = "case-handover-co-access-expiry";

  /**
   * Session rooms are created with the private_chat preset, so events_default is 0 and every member
   * may post. A co-access requester sits below that for the lifetime of the grant: they read the
   * case, Synapse refuses anything they send (#200, ADR-002 "read-only co-access").
   */
  private static final int CO_ACCESS_POWER_LEVEL = -1;

  private static final int MEMBER_POWER_LEVEL = 0;

  /** The level an assigned counsellor gets on assignment (AssignEnquiryFacade). */
  private static final int OWNER_POWER_LEVEL = 100;

  private record ClientHandoverCopy(
      String grantedTitle,
      String grantedDescription,
      String pendingTitle,
      String pendingDescription,
      String optOutTitle,
      String optOutDescription) {}

  /**
   * Built-in client-safe copy used until the tenant-scoped effective policy cache in
   * ORISO-UserService#201 becomes the canonical source. No entry contains reason-derived wording;
   * internal illness, absence, emergency, and staffing details stay on staff and audit surfaces.
   * Unknown languages deliberately fall back to German, while every currently supported language
   * has an explicit entry. fr/ru/tr/uk/ti copy requires native-speaker review before final release.
   */
  private static final Map<String, ClientHandoverCopy> CLIENT_SAFE_HANDOVER_COPY =
      Map.of(
          "de",
          new ClientHandoverCopy(
              "Neue Beratungsperson hat deinen Fall übernommen",
              "{{newAdvisor}} hat deinen Fall übernommen und führt deine Beratung ab jetzt weiter.",
              "Zugriffsanfrage einer Beratungsperson",
              "{{newAdvisor}} bittet um Zugriff auf deinen Fall. Deine Zustimmung ist erforderlich.",
              "Vorläufiger Zugriff einer Beratungsperson",
              "{{newAdvisor}} hat vorläufig Zugriff auf deinen Fall. Du kannst diesen Zugriff ablehnen."),
          "en",
          new ClientHandoverCopy(
              "New counsellor took over your case",
              "{{newAdvisor}} has taken over your case and will continue your counselling from now on.",
              "Counsellor access request",
              "{{newAdvisor}} requested access to your case. Your consent is required.",
              "Temporary counsellor access",
              "{{newAdvisor}} currently has access to your case. You can decline this access."),
          "fr",
          new ClientHandoverCopy(
              "Un nouveau conseiller ou une nouvelle conseillère a repris votre dossier",
              "{{newAdvisor}} a repris votre dossier et poursuivra désormais votre accompagnement.",
              "Demande d’accès d’un conseiller ou d’une conseillère",
              "{{newAdvisor}} demande l’accès à votre dossier. Votre consentement est requis.",
              "Accès temporaire d’un conseiller ou d’une conseillère",
              "{{newAdvisor}} a actuellement accès à votre dossier. Vous pouvez refuser cet accès."),
          "ru",
          new ClientHandoverCopy(
              "Новый консультант принял ваше дело",
              "{{newAdvisor}} принял(а) ваше дело и с этого момента продолжит консультирование.",
              "Запрос консультанта на доступ",
              "{{newAdvisor}} запросил(а) доступ к вашему делу. Требуется ваше согласие.",
              "Временный доступ консультанта",
              "{{newAdvisor}} временно получил(а) доступ к вашему делу. Вы можете отказаться от этого доступа."),
          "tr",
          new ClientHandoverCopy(
              "Yeni bir danışman vakanızı devraldı",
              "{{newAdvisor}} vakanızı devraldı ve bundan sonra danışmanlığınıza devam edecek.",
              "Danışman erişim talebi",
              "{{newAdvisor}} vakanıza erişim istedi. Onayınız gerekiyor.",
              "Geçici danışman erişimi",
              "{{newAdvisor}} şu anda vakanıza erişebiliyor. Bu erişimi reddedebilirsiniz."),
          "uk",
          new ClientHandoverCopy(
              "Новий консультант перейняв вашу справу",
              "{{newAdvisor}} перейняв(-ла) вашу справу й відтепер продовжуватиме консультування.",
              "Запит консультанта на доступ",
              "{{newAdvisor}} запитує доступ до вашої справи. Потрібна ваша згода.",
              "Тимчасовий доступ консультанта",
              "{{newAdvisor}} тимчасово має доступ до вашої справи. Ви можете відмовитися від цього доступу."),
          "ti",
          new ClientHandoverCopy(
              "ሓድሽ ኣማኻሪ ጉዳይካ ተረኪቡ",
              "{{newAdvisor}} ጉዳይካ ተረኪቡ ካብ ሕጂ ንደሓር ምኽሪ ክቕጽል እዩ።",
              "ናይ ኣማኻሪ ናይ ምእታው ሕቶ",
              "{{newAdvisor}} ናብ ጉዳይካ ክኣቱ ሓቲቱ። ፍቓድካ የድሊ።",
              "ግዝያዊ ናይ ኣማኻሪ ምእታው",
              "{{newAdvisor}} ንግዚኡ ናብ ጉዳይካ ክኣቱ ይኽእል። ነዚ ምእታው ክትነጽጎ ትኽእል።"));

  private static final String ADVISOR_PLACEHOLDER = "{{newAdvisor}}";

  // Old snapshots may still contain the original opt-in-only copy during a provider outage.
  // Match a whole shipped translation, never a prefix of a tenant's own text.
  private static final Map<String, String> ORIGINAL_ADVICE_TEMPLATES =
      Map.of(
          "de",
              "Du hast einem zeitlich begrenzten Einblick zugestimmt. {{newAdvisor}} kann diese Sitzung für {{duration}} mitlesen. Deine bisherige Berater:in bleibt für dich zuständig.",
          "en",
              "You agreed to a time-limited review. {{newAdvisor}} can read this session for {{duration}}. Your current counsellor remains responsible for you.",
          "fr",
              "Vous avez accepté une consultation temporaire. {{newAdvisor}} peut consulter cette session pendant {{duration}}. Votre conseiller·ère habituel·le reste responsable de votre accompagnement.",
          "ru",
              "Вы согласились на временный просмотр консультации. {{newAdvisor}} может просматривать её в течение {{duration}}. Ваш текущий консультант по-прежнему отвечает за ваше консультирование.",
          "tr",
              "Süreli incelemeyi onayladınız. {{newAdvisor}} bu oturumu {{duration}} boyunca okuyabilir. Mevcut danışmanınız sizden sorumlu olmaya devam eder.",
          "uk",
              "Ви погодилися на тимчасовий перегляд консультації. {{newAdvisor}} може читати цю сесію протягом {{duration}}. Ваш поточний консультант залишається відповідальним за вас.",
          "ti",
              "ንግዜኡ ዝተወሰነ ምርኣይ ተሰማሚዕኩም። {{newAdvisor}} ነዚ ክፍለ ግዜ ን{{duration}} ከንብቦ ይኽእል። እቲ ሕጂ ዘሎ ኣማኻሪኹም ብሓላፍነት ይቕጽል።");

  private static final Map<String, String> DEFAULT_ADVICE_TEMPLATES =
      Map.of(
          "de",
              "{{newAdvisor}} kann diese Sitzung für {{duration}} mitlesen. Deine bisherige Berater:in bleibt für dich zuständig.",
          "en",
              "{{newAdvisor}} can read this session for {{duration}}. Your current counsellor remains responsible for you.",
          "fr",
              "{{newAdvisor}} peut consulter cette session pendant {{duration}}. Votre conseiller·ère habituel·le reste responsable de votre accompagnement.",
          "ru",
              "{{newAdvisor}} может просматривать эту консультацию в течение {{duration}}. Ваш текущий консультант по-прежнему отвечает за ваше консультирование.",
          "tr",
              "{{newAdvisor}} bu oturumu {{duration}} boyunca okuyabilir. Mevcut danışmanınız sizden sorumlu olmaya devam eder.",
          "uk",
              "{{newAdvisor}} може читати цю сесію протягом {{duration}}. Ваш поточний консультант залишається відповідальним за вас.",
          "ti", "{{newAdvisor}} ነዚ ክፍለ ግዜ ን{{duration}} ከንብቦ ይኽእል። እቲ ሕጂ ዘሎ ኣማኻሪኹም ብሓላፍነት ይቕጽል።");

  private static final Map<String, Map<String, String>> DEFAULT_CLIENT_NOTIFICATION_TEMPLATES =
      Map.of(
          CaseHandoverReasonCodes.ADVICE_REQUESTED,
          DEFAULT_ADVICE_TEMPLATES,
          CaseHandoverReasonCodes.PLANNED_ABSENCE,
          Map.of(
              "de",
              "Deine bisherige Berater:in ist zurzeit abwesend. Während dieser Zeit betreut {{newAdvisor}} deinen Fall.",
              "en",
              "Your previous counsellor is currently away. During this time, {{newAdvisor}} is looking after your case.",
              "tr",
              "Önceki danışmanınız şu anda izinde. Bu süre boyunca vakanızla {{newAdvisor}} ilgilenecek.",
              "uk",
              "Ваш попередній консультант наразі відсутній. У цей час вашою справою опікується {{newAdvisor}}."),
          "OTHER_EMERGENCY",
          Map.of(
              "de",
              "Aus einem dringenden Grund hat {{newAdvisor}} deinen Fall übernommen. Du musst nichts weiter tun.",
              "en",
              "For an urgent reason, {{newAdvisor}} has taken over your case. You don't need to do anything.",
              "tr",
              "Acil bir nedenden dolayı vakanızı {{newAdvisor}} devraldı. Herhangi bir şey yapmanız gerekmiyor.",
              "uk",
              "З невідкладної причини вашу справу перейняв(-ла) {{newAdvisor}}. Вам нічого не потрібно робити."),
          CaseHandoverReasonCodes.UNPLANNED_ABSENCE,
          Map.of(
              "de",
              "Deine bisherige Berater:in ist derzeit nicht erreichbar. {{newAdvisor}} betreut dich weiter.",
              "en",
              "Your previous counsellor is currently unavailable. {{newAdvisor}} will continue to look after you.",
              "tr",
              "Önceki danışmanınıza şu anda ulaşılamıyor. {{newAdvisor}} size destek olmaya devam edecek.",
              "uk",
              "Ваш попередній консультант наразі недоступний. {{newAdvisor}} продовжить вас супроводжувати."),
          CaseHandoverReasonCodes.ASSIGNMENT_ENDED,
          Map.of(
              "de",
              "Deine bisherige Berater:in ist nicht mehr in dieser Beratungsstelle tätig. Deine Beratung führt ab jetzt {{newAdvisor}} weiter.",
              "en",
              "Your previous counsellor no longer works at this counselling centre. From now on, {{newAdvisor}} will continue your counselling.",
              "tr",
              "Önceki danışmanınız artık bu danışma merkezinde çalışmıyor. Danışmanlığınıza bundan sonra {{newAdvisor}} devam edecek.",
              "uk",
              "Ваш попередній консультант більше не працює в цьому консультаційному центрі. Відтепер ваше консультування продовжить {{newAdvisor}}."));

  static final String EXPLANATION_OFF = "OFF";
  static final String EXPLANATION_OPTIONAL = "OPTIONAL";
  static final String EXPLANATION_REQUIRED = "REQUIRED";

  private static final List<CaseHandoverReason> DEFAULT_REASONS =
      List.of(
          CaseHandoverReason.builder()
              .code(CaseHandoverReasonCodes.ADVICE_REQUESTED)
              .explanationLevel(EXPLANATION_OFF)
              .clientNotificationTemplates(
                  DEFAULT_CLIENT_NOTIFICATION_TEMPLATES.get(
                      CaseHandoverReasonCodes.ADVICE_REQUESTED))
              .label("Advice requested")
              .clientConsent(CaseHandoverConsentMode.OPT_IN)
              .clientConsentRequired(true)
              .accessAllowed(true)
              .enabled(true)
              .displayOrder(10)
              .maxAccessDurationMinutes(DEFAULT_ADVICE_ACCESS_DURATION_MINUTES)
              .policyAuthority(POLICY_AUTHORITY)
              .build(),
          CaseHandoverReason.builder()
              .code(CaseHandoverReasonCodes.PLANNED_ABSENCE)
              .explanationLevel(EXPLANATION_OFF)
              .clientNotificationTemplates(
                  DEFAULT_CLIENT_NOTIFICATION_TEMPLATES.get(
                      CaseHandoverReasonCodes.PLANNED_ABSENCE))
              .label("Planned absence")
              .clientConsent(CaseHandoverConsentMode.NONE)
              .clientConsentRequired(false)
              .accessAllowed(true)
              .enabled(true)
              .displayOrder(20)
              .policyAuthority(POLICY_AUTHORITY)
              .build(),
          CaseHandoverReason.builder()
              .code("OTHER_EMERGENCY")
              .explanationLevel(EXPLANATION_OFF)
              .clientNotificationTemplates(
                  DEFAULT_CLIENT_NOTIFICATION_TEMPLATES.get("OTHER_EMERGENCY"))
              .label("Other emergency")
              .clientConsent(CaseHandoverConsentMode.NONE)
              .clientConsentRequired(false)
              .accessAllowed(false)
              .enabled(false)
              .displayOrder(30)
              .policyAuthority(POLICY_AUTHORITY)
              .build(),
          CaseHandoverReason.builder()
              .code(CaseHandoverReasonCodes.UNPLANNED_ABSENCE)
              .explanationLevel(EXPLANATION_OFF)
              .clientNotificationTemplates(
                  DEFAULT_CLIENT_NOTIFICATION_TEMPLATES.get(
                      CaseHandoverReasonCodes.UNPLANNED_ABSENCE))
              .label("Unplanned absence")
              .clientConsent(CaseHandoverConsentMode.NONE)
              .clientConsentRequired(false)
              .accessAllowed(true)
              .enabled(true)
              .displayOrder(40)
              .policyAuthority(POLICY_AUTHORITY)
              .build(),
          CaseHandoverReason.builder()
              .code(CaseHandoverReasonCodes.ASSIGNMENT_ENDED)
              .explanationLevel(EXPLANATION_OFF)
              .clientNotificationTemplates(
                  DEFAULT_CLIENT_NOTIFICATION_TEMPLATES.get(
                      CaseHandoverReasonCodes.ASSIGNMENT_ENDED))
              .label("Assignment ended")
              .clientConsent(CaseHandoverConsentMode.NONE)
              .clientConsentRequired(false)
              .accessAllowed(true)
              .enabled(true)
              .displayOrder(50)
              .policyAuthority(POLICY_AUTHORITY)
              .build());

  private final @NonNull CaseHandoverRequestRepository caseHandoverRequestRepository;

  /**
   * ADR-008 "Supervision (auto-assigned)": a takeover hands the case to a new owner, so the new
   * owner's standing supervisor must attach. Invoked after commit — see {@link
   * #attachStandingSupervisorAfterCommit}.
   */
  private final @NonNull SessionSupervisorFacade sessionSupervisorFacade;

  private final @NonNull CaseHandoverReasonPolicyRepository caseHandoverReasonPolicyRepository;
  private final @NonNull CaseHandoverPolicyCacheService caseHandoverPolicyCacheService;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull SessionOwnershipService sessionOwnershipService;
  private final @NonNull ConsultantAgencyRepository consultantAgencyRepository;
  private final @NonNull UserAccountService userAccountService;
  private final @NonNull EventNotificationService eventNotificationService;
  private final @NonNull CaseHandoverEmailNotification caseHandoverEmailNotification;
  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull CaseHandoverMatrixRepairService matrixRepairService;
  private final @NonNull MatrixSessionSystemMessageService matrixSessionSystemMessageService;
  private final @NonNull ConsultantService consultantService;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull ConsultantDisplayNameResolver consultantDisplayNameResolver;
  private final @NonNull ScheduledTaskClaimService scheduledTaskClaimService;
  private final @NonNull Clock clock;
  private final @NonNull PlatformTransactionManager transactionManager;
  private final @NonNull AgencyService agencyService;
  private final @NonNull AdminScope adminScope;
  private final @NonNull MembersOnlyChatAccess membersOnlyChatAccess;

  /** #374 / UserService#1687: case handover only where it is the centre's case sharing mode. */
  private final @NonNull CaseSharingGate caseSharingGate;

  private final @NonNull de.caritas.cob.userservice.api.port.out.MatrixRoomMembershipLookup
      matrixRoomMembershipLookup;

  /** FE#2494 *4: after a team takeover the new owner writes and the previous one reads. */
  private final @NonNull de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService
      teamSessionReadOnlyService;

  @Value("${case.handover.co-access-claim-duration:PT2M}")
  private Duration coAccessClaimDuration = Duration.ofMinutes(2);

  public List<CaseHandoverReason> listReasons() {
    Long tenantId = TenantContext.getCurrentTenant();
    // Single-tenant deployments do not run HttpTenantFilter; use the validated stored actor,
    // never a global/default permission or a caller-supplied tenant header.
    if (tenantId == null || tenantId <= 0) tenantId = retrieveCurrentConsultant().getTenantId();
    return listReasons(tenantId);
  }

  public List<CaseHandoverReason> listReasons(Long tenantId) {
    if (tenantId == null || tenantId <= 0) {
      throw new ServiceUnavailableException("No tenant is available for Case Handover policy");
    }
    return listReasons(tenantId, "de", false, false);
  }

  private List<CaseHandoverReason> listReasons(
      Long tenantId, String language, boolean includeDisabled, boolean allowLegacyFallback) {
    if (tenantId != null && tenantId > 0) {
      de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverPolicies cached;
      try {
        if (allowLegacyFallback) {
          cached = caseHandoverPolicyCacheService.getEffective(tenantId);
        } else {
          var current = caseHandoverPolicyCacheService.getCurrent(tenantId);
          if (!current.enabled()) return List.of();
          cached = current.policies();
        }
      } catch (RuntimeException exception) {
        var legacy =
            allowLegacyFallback ? legacyReasons(includeDisabled) : List.<CaseHandoverReason>of();
        if (allowLegacyFallback && !legacy.isEmpty()) {
          log.warn(
              "Tenant {} Case Handover policy unavailable; using explicitly configured legacy policy during migration: {}",
              tenantId,
              exception.getMessage());
          return legacy;
        }
        throw exception;
      }
      if (cached != null && cached.getReasons() != null) {
        return cached.getReasons().values().stream()
            .map(policy -> toReason(policy, language))
            .filter(reason -> includeDisabled || reason.isEnabled())
            .sorted(
                java.util.Comparator.comparing(
                        CaseHandoverReason::getDisplayOrder,
                        java.util.Comparator.nullsLast(Integer::compareTo))
                    .thenComparing(CaseHandoverReason::getCode))
            .collect(Collectors.toList());
      }
      if (!allowLegacyFallback) {
        throw new ServiceUnavailableException(
            "No enforceable tenant Case Handover policy is available");
      }
    }
    return legacyOrDefaults(includeDisabled);
  }

  private List<CaseHandoverReason> legacyReasons(boolean includeDisabled) {
    List<CaseHandoverReasonPolicy> policies =
        includeDisabled
            ? caseHandoverReasonPolicyRepository.findAllByOrderByDisplayOrderAscCodeAsc()
            : caseHandoverReasonPolicyRepository.findByEnabledTrueOrderByDisplayOrderAscCodeAsc();
    // Retired rows stay in the table for history only (#1536).
    return policies.stream()
        .filter(policy -> !CaseHandoverReasonCodes.isRetired(policy.getCode()))
        .map(this::toReason)
        .collect(Collectors.toList());
  }

  private List<CaseHandoverReason> legacyOrDefaults(boolean includeDisabled) {
    var legacy = legacyReasons(includeDisabled);
    return legacy.isEmpty()
        ? (includeDisabled
            ? DEFAULT_REASONS
            : DEFAULT_REASONS.stream()
                .filter(CaseHandoverReason::isEnabled)
                .collect(Collectors.toList()))
        : legacy;
  }

  /** Reads the rules of {@code tenantId} (the Träger), checked against the caller (FE#1725). */
  @Transactional(readOnly = true)
  public List<CaseHandoverReason> listReasonPolicies(Long tenantId) {
    return listReasons(resolvePolicyTenant(tenantId, false), "de", true, true);
  }

  /**
   * Compatibility bridge until ORISO-Admin writes tenant-owned policy settings directly. Writes the
   * rules of {@code requestedTenantId} (the Träger), checked against the caller (FE#1725).
   */
  public List<CaseHandoverReason> updateReasonPolicies(
      Long requestedTenantId, List<CaseHandoverReason> requestedReasons) {
    Long tenantId = resolvePolicyTenant(requestedTenantId, true);
    if (requestedReasons == null || requestedReasons.isEmpty()) {
      throw new BadRequestException("At least one handover reason policy is required");
    }
    if (tenantId == null || tenantId <= 0) {
      throw new BadRequestException("A tenant is required to update handover policies");
    }

    var current = caseHandoverPolicyCacheService.getForUpdate(tenantId);
    Map<
            String,
            de.caritas.cob.userservice.tenantadminservice.generated.web.model
                .CaseHandoverReasonPolicy>
        policies = new LinkedHashMap<>();
    for (CaseHandoverReason requested : requestedReasons) {
      String code = CaseHandoverReasonCodes.canonical(requested.getCode());
      // TenantService still keys policies by the retired codes.
      var selected =
          current.getReasons().entrySet().stream()
              .filter(entry -> CaseHandoverReasonCodes.canonical(entry.getKey()).equals(code))
              .findFirst()
              .orElseThrow(() -> new BadRequestException("Unknown handover reason"));
      applyPolicyUpdate(selected.getValue(), requested);
      policies.put(selected.getKey(), selected.getValue());
    }

    var effective =
        caseHandoverPolicyCacheService.updateEffective(
            tenantId,
            new de.caritas.cob.userservice.tenantadminservice.generated.web.model
                    .CaseHandoverPolicies()
                .reasons(policies));
    return effective.getReasons().values().stream()
        .map(policy -> toReason(policy, "de"))
        .sorted(
            java.util.Comparator.comparing(
                    CaseHandoverReason::getDisplayOrder,
                    java.util.Comparator.nullsLast(Integer::compareTo))
                .thenComparing(CaseHandoverReason::getCode))
        .toList();
  }

  /**
   * The Träger whose rules are meant, within the caller's {@link AdminScope}. Platform reach: the
   * Träger must be named (tenant 0 has no rules of its own). Träger admins: their own only; omitted
   * means it. Agency (BST) admins: read their own Träger, never write. The technical user gets no
   * access although AdminScope gives it platform reach: these rules are for humans
   * (ORISO-Helm#367).
   */
  private Long resolvePolicyTenant(Long requestedTenantId, boolean write) {
    AdminScope.Reach reach = adminScope.current();
    if (reach instanceof AdminScope.Platform && isTechnicalWithoutPlatformAdmin()) {
      throw new ForbiddenException("The technical user may not access handover rules");
    }
    if (reach instanceof AdminScope.Platform) {
      if (requestedTenantId != null && requestedTenantId > 0) {
        return requestedTenantId;
      }
      if (requestedTenantId != null || TenantContext.isTechnicalOrSuperAdminContext()) {
        throw new BadRequestException(
            "tenantId is required: name the Träger whose handover rules are meant");
      }
      // Single-tenant deployment: no Träger to name.
      return TenantContext.getCurrentTenant();
    }
    Long tenantId = requestedTenantId != null ? requestedTenantId : reach.tenantId();
    if (write) {
      adminScope.assertMay(AdminScope.Target.tenant(tenantId));
    } else if (!Objects.equals(tenantId, reach.tenantId())) {
      throw new ForbiddenException("Handover rules of another Träger are not accessible");
    }
    return tenantId;
  }

  private boolean isTechnicalWithoutPlatformAdmin() {
    var roles = authenticatedUser.getRoles();
    return roles != null
        && roles.contains(UserRole.TECHNICAL.getValue())
        && !authenticatedUser.isPlatformAdmin();
  }

  private void applyPolicyUpdate(
      de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverReasonPolicy
          policy,
      CaseHandoverReason requested) {
    if (requested.getLabel() != null && !requested.getLabel().isBlank()) {
      var labels = new LinkedHashMap<>(valueOf(policy.getLabels()));
      labels.put("de", requested.getLabel().trim());
      policy.setLabels(updateText(policy.getLabels(), labels));
    }
    policy.setEnabled(updateFlag(policy.getEnabled(), requested.isEnabled()));
    policy.setAccessAllowed(updateFlag(policy.getAccessAllowed(), isAccessAllowed(requested)));
    applyExplanationLevel(policy, requested.getExplanationLevel());
    applyConsentUpdate(policy, requested);
    var roles = policy.getApprovalRoles();
    // Normalize the empty value exactly as GET does, retaining the authority and lock.
    if (roles != null && roles.getValue() == null) roles.setValue(Set.of());
    var requestedRoles = requested.getApprovalRoles();
    boolean silent =
        policy.getClientConsent() != null
            && Boolean.TRUE.equals(policy.getClientConsent().getSilent());
    // Older policies may omit the empty set. A silent write must send it explicitly.
    if (silent && requestedRoles == null && roles == null) {
      requestedRoles = Set.of();
    }
    if (requestedRoles != null) {
      validateSupportedApprovalRoles(requestedRoles);
      if (roles == null || !requestedRoles.equals(approvalRolesOf(roles))) {
        var mode =
            roles == null
                ? PermissionPolicyMode.SUGGESTED
                : editableMode(roles.getMode(), roles.getInherited());
        policy.setApprovalRoles(
            new StringListPermissionPolicy(false).mode(mode).value(Set.copyOf(requestedRoles)));
      }
    }
    if (silent && !approvalRolesOf(policy.getApprovalRoles()).isEmpty()) {
      throw new BadRequestException("Silent handover conflicts with required client approval");
    }
    if (requested.getClientNotificationTemplates() != null
        && !Objects.equals(
            requested.getClientNotificationTemplates(),
            clientTemplates(
                CaseHandoverReasonCodes.canonical(requested.getCode()),
                valueOf(policy.getClientNotificationTemplates())))) {
      policy.setClientNotificationTemplates(
          updateText(
              policy.getClientNotificationTemplates(), requested.getClientNotificationTemplates()));
    }
    if (ADVICE_NEEDED.equals(CaseHandoverReasonCodes.canonical(requested.getCode()))
        && requested.getMaxAccessDurationMinutes() != null) {
      var duration = policy.getMaxAccessDurationMinutes();
      var minutes =
          validateMaxAccessDuration(ADVICE_NEEDED, requested.getMaxAccessDurationMinutes());
      if (duration == null || !minutes.equals(duration.getValue())) {
        policy.setMaxAccessDurationMinutes(
            new IntegerPermissionPolicy(false)
                .mode(
                    duration == null
                        ? PermissionPolicyMode.SUGGESTED
                        : editableMode(duration.getMode(), duration.getInherited()))
                .value(minutes));
      }
    }
  }

  // The legacy Admin sends back its entire GET. Keep unchanged fields inherited, including
  // platform locks. A changed value needs an explicit tenant override on the wire.
  private static PermissionPolicyMode editableMode(PermissionPolicyMode mode, Boolean inherited) {
    if (Boolean.TRUE.equals(inherited) && mode == PermissionPolicyMode.ENFORCED) {
      throw new ForbiddenException("The platform requires this handover setting");
    }
    return mode;
  }

  private static BooleanPermissionPolicy updateFlag(
      BooleanPermissionPolicy current, boolean value) {
    return Objects.equals(current.getValue(), value)
        ? current
        : new BooleanPermissionPolicy(false)
            .mode(editableMode(current.getMode(), current.getInherited()))
            .value(value);
  }

  private static MultilingualTextPermissionPolicy updateText(
      MultilingualTextPermissionPolicy current, Map<String, String> values) {
    return values.equals(current.getValue())
        ? current
        : new MultilingualTextPermissionPolicy(false)
            .mode(editableMode(current.getMode(), current.getInherited()))
            .value(Map.copyOf(values));
  }

  private void applyConsentUpdate(
      de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverReasonPolicy
          policy,
      CaseHandoverReason requested) {
    var current = policy.getClientConsent();
    var mirror = policy.getClientConsentRequired();
    var currentMode = current == null ? mirror.getMode() : current.getMode();
    var mode =
        requested.getClientConsentMode() == null
            ? currentMode
            : parsePermissionPolicyMode(requested.getClientConsentMode());
    CaseHandoverConsentValue value;
    boolean silent = requested.getClientConsent() == CaseHandoverConsentMode.SILENT;
    if (requested.getClientConsent() != null) {
      value =
          silent
              ? CaseHandoverConsentValue.NONE
              : CaseHandoverConsentValue.valueOf(requested.getClientConsent().name());
    } else if (current != null
        && Objects.equals(mirror.getValue(), requested.isClientConsentRequired())) {
      // A boolean-only client cannot distinguish SILENT, NONE and OPT_OUT.
      value = current.getValue();
      silent = Boolean.TRUE.equals(current.getSilent());
    } else {
      value =
          requested.isClientConsentRequired()
              ? CaseHandoverConsentValue.OPT_IN
              : CaseHandoverConsentValue.NONE;
    }
    if (current != null
        && current.getValue() == value
        && silent == Boolean.TRUE.equals(current.getSilent())
        && currentMode == mode) return;
    if (current != null) editableMode(current.getMode(), current.getInherited());
    editableMode(mirror.getMode(), mirror.getInherited());
    if (silent && mode != PermissionPolicyMode.SUGGESTED) {
      throw new BadRequestException("Silent handover requires SUGGESTED mode");
    }
    policy.setClientConsent(
        new ConsentPermissionPolicy(false).value(value).silent(silent).mode(mode));
    policy.setClientConsentRequired(
        new BooleanPermissionPolicy(false)
            .value(value == CaseHandoverConsentValue.OPT_IN)
            .mode(mode));
  }

  private static PermissionPolicyMode parsePermissionPolicyMode(String mode) {
    try {
      return PermissionPolicyMode.valueOf(mode.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException exception) {
      throw new BadRequestException("Unsupported handover policy mode: " + mode);
    }
  }

  @Transactional(readOnly = true)
  public CaseHandoverStatus getStatus(Long sessionId) {
    Consultant requester = retrieveCurrentConsultant();
    Session session = getSession(sessionId);
    verifyEligibleForSession(session, requester);

    if (isActiveOwner(session, requester)) {
      return CaseHandoverStatus.builder()
          .sessionId(sessionId)
          .status(Status.GRANTED.name())
          .canViewContent(true)
          .clientConsent(CaseHandoverConsentMode.NONE)
          .clientConsentRequired(false)
          .ownershipRevision(session.getOwnershipRevision())
          .policyAuthority(POLICY_AUTHORITY)
          .auditOutcome(OUTCOME_ACTIVE_OWNER)
          .openOffer(openOfferOf(sessionId, requester).map(this::toStatus).orElse(null))
          .build();
    }

    CaseHandoverStatus status =
        latestFor(sessionId, requester)
            .map(this::toStatus)
            .orElse(
                CaseHandoverStatus.builder()
                    .sessionId(sessionId)
                    .status(OUTCOME_NOT_REQUESTED)
                    .canViewContent(false)
                    .clientConsent(CaseHandoverConsentMode.NONE)
                    .clientConsentRequired(false)
                    .ownershipRevision(session.getOwnershipRevision())
                    .policyAuthority(POLICY_AUTHORITY)
                    .auditOutcome(OUTCOME_NOT_REQUESTED)
                    .build());
    status.setCanReclaim(
        takeoverFrom(session, requester)
            .filter(takeover -> isReclaimable(session, takeover))
            .isPresent());
    // FE#2494 *4 (decision d): in Teamberatung a room member of the department reads the case
    // without a request; writing stays with the owner (TeamSessionReadOnlyService). Only the read
    // fields change, so a pending offer, a takeover and its reclaim keep their state.
    if (!status.isCanViewContent() && isTeamReader(session, joinedRooms(requester))) {
      status.setCanViewContent(true);
      if (OUTCOME_NOT_REQUESTED.equals(status.getStatus())) {
        status.setStatus(Status.GRANTED.name());
        status.setAuditOutcome(OUTCOME_TEAM_READER);
      }
    }
    return status;
  }

  /**
   * The rooms the requester is joined to, asked at most once. A team read grant is only reported
   * where it can be exercised: the requester must already be a member of the case room.
   */
  private java.util.function.Supplier<java.util.Set<String>> joinedRooms(Consultant requester) {
    var memo = new java.util.concurrent.atomic.AtomicReference<java.util.Set<String>>();
    return () -> {
      if (memo.get() == null) {
        java.util.Set<String> rooms =
            requester == null || requester.getMatrixUserId() == null
                ? java.util.Set.of()
                : matrixRoomMembershipLookup
                    .findJoinedRoomsForMatrixUser(requester.getMatrixUserId())
                    .map(java.util.Set::copyOf)
                    .orElse(java.util.Set.of());
        memo.set(rooms);
      }
      return memo.get();
    };
  }

  /**
   * #200: the colleague holding an advice co-access extends it once while it is still open, so an
   * OPT_IN consent cannot be stretched indefinitely; more time needs a new request and its consent.
   * The advice seeker is not asked again; a consent step for OPT_IN would wrap {@link
   * #applyCoAccessExtension}.
   */
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public CaseHandoverStatus extendCoAccess(Long sessionId) {
    return withCurrentPolicy(locked -> prepareExtension(sessionId, locked));
  }

  private PreparedAction prepareExtension(Long sessionId, boolean locked) {
    Consultant requester = retrieveCurrentConsultant();
    Session session = sessionForAction(sessionId, locked, false);
    verifyEligibleForSession(session, requester);
    CaseHandoverRequest candidate =
        caseHandoverRequestRepository
            .findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
                sessionId, requester.getId())
            .stream()
            .filter(this::isExtendable)
            .findFirst()
            .orElseThrow(() -> new ConflictException("No active co-access to extend"));
    CaseHandoverRequest grant =
        locked
            ? caseHandoverRequestRepository
                .findByIdAndSessionIdForUpdate(candidate.getId(), sessionId)
                .orElseThrow(() -> new ConflictException("No active co-access to extend"))
            : candidate;
    if (!isExtendable(grant)
        || grant.getRequesterConsultant() == null
        || !Objects.equals(requester.getId(), grant.getRequesterConsultant().getId())) {
      throw new ConflictException("No active co-access to extend");
    }
    return preparedAction(
        session,
        grant,
        true,
        current -> {
          current.requireEnabled();
          return toStatus(applyCoAccessExtension(grant));
        });
  }

  /**
   * Adds the granted duration to the current end, so an early click does not waste the single
   * extension; the total stays within two durations. Audited on the same row, like expiry: once the
   * access expires, the log no longer shows that it was extended.
   */
  private CaseHandoverRequest applyCoAccessExtension(CaseHandoverRequest grant) {
    grant.setExpiresAt(
        grant
            .getExpiresAt()
            .plusMinutes(
                validateMaxAccessDuration(ADVICE_NEEDED, grant.getMaxAccessDurationMinutes())));
    // Its own column: the grant's outcome and time stay, and the expiry sweep, which overwrites the
    // outcome, cannot erase that the access was extended.
    grant.setExtendedAt(LocalDateTime.now(clock));
    return caseHandoverRequestRepository.save(grant);
  }

  private boolean isExtendable(CaseHandoverRequest request) {
    return hasGrantedAccess(request.getStatus())
        && effectiveAccessType(request) == AccessType.CO_ACCESS
        && request.getExpiresAt() != null
        && request.getExpiresAt().isAfter(LocalDateTime.now(clock))
        && request.getExtendedAt() == null;
  }

  @Transactional(readOnly = true)
  public CaseHandoverStatus getRequestStatus(Long sessionId, Long requestId) {
    Session session = getSession(sessionId);
    CaseHandoverRequest request =
        caseHandoverRequestRepository
            .findWithoutLockByIdAndSessionId(requestId, sessionId)
            .orElseThrow(() -> new NotFoundException("Case handover request not found"));

    if (authenticatedUser.isConsultant()) {
      Consultant caller = retrieveCurrentConsultant();
      verifyConsultantTenant(caller, session);
      if (!isRequestParty(request, caller)) {
        throw new NotFoundException("Case handover request not found");
      }
      verifyRequestTenant(request, session);
      CaseHandoverStatus status = toStatus(request);
      status.setCanViewContent(
          status.isCanViewContent()
              && request.getRequesterConsultant() != null
              && Objects.equals(caller.getId(), request.getRequesterConsultant().getId()));
      return status;
    }
    if (authenticatedUser.isAdviceSeeker()) {
      User user = userAccountService.retrieveValidatedUser();
      verifyUserTenant(user, session);
      if (session.getUser() == null
          || !Objects.equals(session.getUser().getUserId(), user.getUserId())
          || !isReadableBySessionAsker(request)) {
        throw new NotFoundException("Case handover request not found");
      }
      verifyRequestTenant(request, session);
      return toClientStatus(request);
    }
    throw new ForbiddenException("Current user is not allowed to read this request");
  }

  /**
   * Whether the session's own advice seeker may read this request (#1705). A consent card that went
   * stale must be able to settle on the request's real final status, so closed requests are
   * readable too, but only those the advice seeker was actually asked about. The stored consent
   * mode is no proof of that (a request denied at once stores it as well), so it is read from how
   * the request got where it is:
   *
   * <ul>
   *   <li>colleague offers (PENDING_RECIPIENT_ACCEPTANCE, RECIPIENT_DECLINED) are never shown;
   *   <li>a withdrawn offer (PUSH) is shown only once the colleague had accepted, i.e. after the
   *       consent prompt; a withdrawn access request (PULL) always, because it could only be
   *       withdrawn while the advice seeker's consent prompt was open;
   *   <li>DENIED is never shown: it arises either before the advice seeker is asked or from their
   *       own just-returned decision, which the decision response already carries;
   *   <li>GRANTED, CLIENT_CONSENT_DECLINED and EXPIRED are reached only through the consent prompt
   *       (opt-in decision, or opt-out notice), unless no consent applies at all.
   * </ul>
   */
  private boolean isReadableBySessionAsker(CaseHandoverRequest request) {
    if (request.getClientConsent() == CaseHandoverConsentMode.SILENT) return false;
    Status status = request.getStatus();
    if (status == Status.PENDING
        || status == Status.PENDING_CLIENT_CONSENT
        || status == Status.GRANTED_PENDING_CLIENT_OPTOUT) {
      return true;
    }
    if (status == Status.WITHDRAWN) {
      // A PULL request is withdrawable only while the advice seeker's consent is pending, so they
      // were asked and must be able to settle that prompt. An offer withdrawn after the colleague
      // accepted likewise; withdrawn before that, the offer stays staff-only.
      return request.getDirection() == Direction.PULL || request.getRecipientDecisionAt() != null;
    }
    if (status != Status.GRANTED
        && status != Status.CLIENT_CONSENT_DECLINED
        && status != Status.EXPIRED) {
      return false;
    }
    CaseHandoverConsentMode consent =
        request.getClientConsent() != null
            ? request.getClientConsent()
            : (Boolean.TRUE.equals(request.getClientConsentRequired())
                ? CaseHandoverConsentMode.OPT_IN
                : CaseHandoverConsentMode.NONE);
    return consent != CaseHandoverConsentMode.NONE;
  }

  // The eligibility scan and page hydration must observe the same database snapshot.
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ConsultantSessionListResponseDTO searchCandidates(
      String query, int offset, int count, boolean archived) {
    Consultant requester = retrieveCurrentConsultant();
    Set<Long> agencyIds = consultantAgencyIds(requester);
    int safeOffset = Math.max(0, offset);
    int safeCount = Math.max(1, Math.min(count, 200));

    if (agencyIds.isEmpty()) {
      return emptyCandidateResponse(safeOffset);
    }

    List<SessionStatus> statuses =
        archived
            ? List.of(SessionStatus.IN_ARCHIVE)
            : List.of(SessionStatus.IN_PROGRESS, SessionStatus.DONE);
    String normalizedQuery = normalizeSearchText(query);
    List<HandoverCandidate> candidates =
        sessionRepository.findHandoverCandidates(
            new ArrayList<>(agencyIds), requester, statuses, !normalizedQuery.isBlank());

    var membersOnlyCases = membersOnlyChatAccess.membersOnlySessionIds(candidates);
    Set<Long> topicMatches =
        candidateIdsInTopicScope(candidates, agencyIds, membersOnlyCases, requester);
    List<Long> pageIds = new ArrayList<>();
    int total = 0;
    for (HandoverCandidate candidate : candidates) {
      if (!topicMatches.contains(candidate.getId())
          || !matchesCandidateQuery(candidate, normalizedQuery)) {
        continue;
      }
      if (total >= safeOffset && pageIds.size() < safeCount) {
        pageIds.add(candidate.getId());
      }
      total++;
    }
    List<Session> pageSessions = loadCandidatePage(pageIds);
    Map<Long, String> agencyNames = candidateAgencyNames(pageSessions);
    List<Long> authorizedPageIds = pageSessions.stream().map(Session::getId).toList();
    Map<Long, CandidateStatusRequest> requestsBySession =
        authorizedPageIds.isEmpty()
            ? Map.of()
            : caseHandoverRequestRepository
                .findLatestCandidateStatusRequests(authorizedPageIds, requester.getId())
                .stream()
                .collect(
                    Collectors.toMap(CandidateStatusRequest::getSessionId, Function.identity()));
    LocalDateTime now = LocalDateTime.now(clock);
    var requesterRooms = joinedRooms(requester);
    List<ConsultantSessionResponseDTO> page =
        pageSessions.stream()
            .map(
                candidate ->
                    toCandidateDto(candidate, agencyNames)
                        .caseHandoverStatus(
                            isTeamReader(candidate, requesterRooms)
                                ? teamReaderCandidateStatus()
                                : candidateStatus(requestsBySession.get(candidate.getId()), now)))
            .collect(Collectors.toList());

    return new ConsultantSessionListResponseDTO()
        .sessions(page)
        .offset(safeOffset)
        .count(page.size())
        .total(total);
  }

  /** FE#2494 *4: a colleague's team case opens for reading straight from the search. */
  private static CaseHandoverListStatusDTO teamReaderCandidateStatus() {
    return new CaseHandoverListStatusDTO()
        .status(Status.GRANTED.name())
        .canViewContent(true)
        .hasRequest(false);
  }

  private CaseHandoverListStatusDTO candidateStatus(
      CandidateStatusRequest request, LocalDateTime now) {
    if (request == null) {
      return new CaseHandoverListStatusDTO()
          .status(OUTCOME_NOT_REQUESTED)
          .canViewContent(false)
          .hasRequest(false);
    }
    Status status = request.getStatus();
    AccessType accessType = effectiveAccessType(request.getAccessType(), request.getReasonCode());
    boolean expired = isExpired(status, accessType, request.getExpiresAt(), now);
    // The candidate page excludes cases the requester already owns.
    boolean canView = hasGrantedAccess(status) && accessType == AccessType.CO_ACCESS && !expired;
    return new CaseHandoverListStatusDTO()
        .status(expired ? Status.EXPIRED.name() : status.name())
        .canViewContent(canView)
        .hasRequest(true);
  }

  private List<Session> loadCandidatePage(List<Long> pageIds) {
    if (pageIds.isEmpty()) {
      return List.of();
    }
    Map<Long, Session> byId =
        sessionRepository.findHandoverCandidatePage(pageIds).stream()
            .collect(Collectors.toMap(Session::getId, Function.identity()));
    return pageIds.stream().map(byId::get).filter(Objects::nonNull).toList();
  }

  private Set<Long> candidateIdsInTopicScope(
      List<HandoverCandidate> candidates,
      Set<Long> agencyIds,
      Set<Long> membersOnlyCases,
      Consultant requester) {
    Set<Long> matches = new HashSet<>();
    Map<Long, Set<Long>> topicsByAgency = new HashMap<>();
    Map<Long, List<Long>> secondaryTopicCandidates = new HashMap<>();
    for (HandoverCandidate candidate : candidates) {
      Long agencyId = candidate.getAgencyId();
      Long sessionId = candidate.getId();
      if (agencyId == null
          || !agencyIds.contains(agencyId)
          || membersOnlyCases.contains(sessionId)) {
        continue;
      }
      Set<Long> topics =
          topicsByAgency.computeIfAbsent(agencyId, id -> consultantTopicIds(requester, id));
      // #202: an empty topic set must not widen the search to every case in the agency.
      if (topics.isEmpty()) {
        continue;
      }
      if (topics.contains(candidate.getMainTopicId())) {
        matches.add(sessionId);
      } else {
        secondaryTopicCandidates.computeIfAbsent(agencyId, id -> new ArrayList<>()).add(sessionId);
      }
    }
    secondaryTopicCandidates.forEach(
        (agencyId, sessionIds) -> {
          for (var batch : Lists.partition(sessionIds, CANDIDATE_TOPIC_BATCH_SIZE)) {
            matches.addAll(
                sessionRepository.findSessionIdsWithAnyAdditionalTopic(
                    batch, topicsByAgency.get(agencyId)));
          }
        });
    return matches;
  }

  @Value("${multitenancy.enabled:true}")
  private boolean preferenceMultitenancyEnabled = true;

  public record ConsentPreference(Long sessionId, boolean alwaysAskBeforeAdditionalAccess) {}

  @Transactional(readOnly = true)
  public ConsentPreference getConsentPreference(Long sessionId) {
    Session session = getSession(sessionId);
    verifyPreferenceOwner(session);
    return new ConsentPreference(session.getId(), session.isAlwaysAskBeforeAdditionalAccess());
  }

  @Transactional
  public ConsentPreference updateConsentPreference(Long sessionId, boolean alwaysAsk) {
    Session session = getSessionForMutation(sessionId);
    verifyPreferenceOwner(session);
    sessionRepository.updateAdditionalAccessPreference(sessionId, alwaysAsk);
    // Bulk writes bypass managed state. Keep reads in this transaction consistent with the
    // database.
    session.setAlwaysAskBeforeAdditionalAccess(alwaysAsk);
    return new ConsentPreference(session.getId(), session.isAlwaysAskBeforeAdditionalAccess());
  }

  private void verifyPreferenceOwner(Session session) {
    User user = userAccountService.retrieveValidatedUser();
    Long tenantId = TenantContext.getCurrentTenant();
    boolean sessionTenantMatches =
        Objects.equals(tenantId, session.getTenantId())
            || (Long.valueOf(1L).equals(tenantId) && session.getTenantId() == null);
    if (user == null
        || user.getUserId() == null
        || session.getUser() == null
        || !user.getUserId().equals(session.getUser().getUserId())
        || (preferenceMultitenancyEnabled
            && (tenantId == null
                || tenantId <= 0
                || !sessionTenantMatches
                || !tenantId.equals(user.getTenantId())))) {
      throw new ForbiddenException(
          "Current user is not allowed to change this conversation preference");
    }
    if (AskerNotificationChannelPolicy.conversationType(session)
        != ConversationType.AGENCY_COUNSELLING) {
      throw new ForbiddenException(
          "Additional access preference is only available for agency counselling");
    }
  }

  /**
   * The case of a members-only chat belongs to the participants of the chat. It is never handed
   * over, never offered and never open to a request for access, whoever asks.
   */
  private Session requireHandable(Session session) {
    if (membersOnlyChatAccess.concerns(session)) {
      throw new NotFoundException("Session not found: " + session.getId());
    }
    return session;
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public CaseHandoverStatus requestAccess(Long sessionId, String reasonCode, String explanation) {
    return requestAccess(sessionId, reasonCode, explanation, null, null);
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public CaseHandoverStatus requestAccess(
      Long sessionId,
      String reasonCode,
      String explanation,
      Long expectedOwnershipRevision,
      UUID operationId) {
    return withCurrentPolicy(
        locked ->
            prepareRequestAccess(
                sessionId,
                reasonCode,
                explanation,
                expectedOwnershipRevision,
                operationId,
                locked));
  }

  /**
   * Validates the policy-dependent fields shared by every operation in a batch before the first
   * operation is started. This keeps malformed batch input on the API's HTTP 400 path instead of
   * turning the validation error into a per-operation result under HTTP 201.
   */
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public void validateBatchExplanation(String reasonCode, String explanation) {
    Consultant consultant = retrieveCurrentConsultant();
    Long tenantId = consultant.getTenantId();
    if (tenantId == null || tenantId <= 0) {
      throw new ServiceUnavailableException("No tenant is available for Case Handover policy");
    }
    var current = caseHandoverPolicyCacheService.getCurrent(tenantId);
    current.requireEnabled();
    String normalized = CaseHandoverReasonCodes.canonical(reasonCode);
    CaseHandoverReason reason =
        current.policies().getReasons().values().stream()
            .map(policy -> toReason(policy, "de"))
            .filter(CaseHandoverReason::isEnabled)
            .filter(candidate -> candidate.getCode().equals(normalized))
            .findFirst()
            .orElseThrow(() -> new BadRequestException("Unknown handover reason"));
    explanationFor(reason, explanation);
  }

  private PreparedAction prepareRequestAccess(
      Long sessionId,
      String reasonCode,
      String explanation,
      Long expectedOwnershipRevision,
      UUID operationId,
      boolean locked) {
    // Order preference saves and creation so every new request freezes one committed choice.
    Session session = sessionForAction(sessionId, locked, true);
    Consultant requester = retrieveCurrentConsultant();

    boolean guarded = expectedOwnershipRevision != null || operationId != null;
    if (guarded && (expectedOwnershipRevision == null || operationId == null)) {
      throw new BadRequestException(
          "Ownership revision and operation identity must be supplied together");
    }
    Optional<CaseHandoverRequest> replay =
        guarded ? findOperation(requester, operationId) : Optional.empty();
    if (replay.isPresent()) {
      verifyConsultantTenant(requester, session);
      verifyReplay(
          replay.get(),
          session,
          Direction.PULL,
          requester,
          requester,
          reasonCode,
          explanation,
          expectedOwnershipRevision);
      return terminalAction(toStatus(replay.get()));
    }

    verifyFreshPullEligibility(session, requester);
    if (guarded) {
      verifyOwnershipRevision(session, expectedOwnershipRevision);
    }
    boolean teamTakeover = CaseHandoverReasonCodes.isTeamTakeover(reasonCode);
    if (teamTakeover) {
      verifyTeamTakeover(session, requester, locked);
    }

    if (isActiveOwner(session, requester)) {
      return terminalAction(getStatus(sessionId));
    }

    // A team takeover needs no case handover policy: the team case itself allows it, checked above
    // and again under the lock. Every other reason still needs the centre's case handover choice.
    return preparedAction(
        session,
        null,
        !teamTakeover,
        current -> {
          CaseHandoverReason reason = findReason(current, session, reasonCode, false);
          String normalizedExplanation = explanationFor(reason, explanation);

          Optional<CaseHandoverRequest> existing =
              guarded
                  ? latestForCurrentPeriod(session, requester)
                  : latestFor(sessionId, requester);
          if (existing.filter(this::isOpenOrGranted).isPresent()) {
            return toStatus(existing.get());
          }

          LocalDateTime now = LocalDateTime.now(clock);
          if ((guarded
                  ? latestGrantedForOtherRequester(sessionId, requester, expectedOwnershipRevision)
                  : latestGrantedForOtherRequester(sessionId, requester))
              .isPresent()) {
            return denyRequest(
                session,
                requester,
                reason,
                normalizedExplanation,
                OUTCOME_ALREADY_ANSWERED,
                now,
                expectedOwnershipRevision,
                operationId);
          }
          if (!isAccessAllowed(reason)) {
            return denyRequest(
                session,
                requester,
                reason,
                normalizedExplanation,
                OUTCOME_ACCESS_DENIED,
                now,
                expectedOwnershipRevision,
                operationId);
          }

          CaseHandoverConsentMode clientConsent = effectiveClientConsent(session, reason);
          boolean clientConsentRequired = clientConsent == CaseHandoverConsentMode.OPT_IN;
          Status status =
              switch (clientConsent) {
                case OPT_IN -> Status.PENDING_CLIENT_CONSENT;
                case OPT_OUT -> Status.GRANTED_PENDING_CLIENT_OPTOUT;
                case NONE, SILENT -> Status.GRANTED;
              };
          String auditOutcome =
              switch (clientConsent) {
                case OPT_IN -> OUTCOME_PENDING_CLIENT_CONSENT;
                case OPT_OUT -> OUTCOME_ACCESS_GRANTED_PENDING_CLIENT_OPTOUT;
                case NONE, SILENT -> OUTCOME_ACCESS_GRANTED;
              };

          CaseHandoverRequest request =
              CaseHandoverRequest.builder()
                  .session(session)
                  .requesterConsultant(requester)
                  .initiatorConsultant(requester)
                  .previousConsultant(session.getConsultant())
                  .direction(Direction.PULL)
                  .expectedOwnershipRevision(expectedOwnershipRevision)
                  .operationId(operationId)
                  .reasonCode(reason.getCode())
                  .reasonLabel(reason.getLabel())
                  .explanation(normalizedExplanation)
                  .explanationLevel(explanationLevel(reason))
                  .status(status)
                  .clientConsent(clientConsent)
                  .clientConsentRequired(clientConsentRequired)
                  .policyAuthority(reason.getPolicyAuthority())
                  .auditOutcome(auditOutcome)
                  .createdAt(now)
                  .resolvedAt(status == Status.GRANTED ? now : null)
                  .accessType(accessType(reason.getCode()))
                  .maxAccessDurationMinutes(maxAccessDurationMinutes(reason))
                  .expiresAt(expiresAt(reason, status, now))
                  .tenantId(session.getTenantId())
                  .build();

          CaseHandoverRequest saved;
          if (hasGrantedAccess(status)) {
            request.setMatrixMembershipAdded(
                ensureRequesterJoinedMatrixRoom(
                    session,
                    requester,
                    session.getConsultant(),
                    request.getAccessType(),
                    request.getOperationId()));
            if (request.getAccessType() == AccessType.TAKEOVER) {
              sessionOwnershipService.updateOwner(session, requester, session.getStatus(), now);
              attachStandingSupervisorAfterCommit(session.getId(), requester);
              reenforceTeamReadOnlyAfterCommit(session);
            }
            saved = caseHandoverRequestRepository.save(request);
            notifyGranted(saved, reason);
            if (status == Status.GRANTED_PENDING_CLIENT_OPTOUT) {
              notifyPendingConsent(saved);
            }
          } else {
            saved = caseHandoverRequestRepository.save(request);
            notifyPendingConsent(saved);
          }

          return toStatus(saved);
        });
  }

  /**
   * The colleagues this session may actually be offered to.
   *
   * <p>It applies exactly the rule {@link #createOffer} enforces — same tenant, present, inside the
   * session's department (its agency AND an overlapping topic), not the current owner — so the
   * picker can no longer show a name whose offer the very next request rejects with a 403. A
   * previous owner is listed too: a case can be handed back, just as it can be taken back with a
   * request (FE#2851). Only the active owner may ask; a colleague browsing someone else's case
   * learns nothing about who could take it.
   */
  @Transactional(readOnly = true)
  public List<CaseHandoverRecipient> listEligibleRecipients(Long sessionId) {
    Session session = getSession(sessionId);
    Consultant initiator = retrieveCurrentConsultant();
    verifyConsultantTenant(initiator, session);
    if (!isActiveOwner(session, initiator)) {
      throw new ForbiddenException("Only the current owner may list case handover recipients");
    }
    if (session.getAgencyId() == null) {
      return List.of();
    }

    Map<String, Consultant> byId = new LinkedHashMap<>();
    consultantAgencyRepository
        .findByAgencyIdAndDeleteDateIsNullOrderByConsultantFirstNameAsc(session.getAgencyId())
        .stream()
        .map(ConsultantAgency::getConsultant)
        .filter(Objects::nonNull)
        .filter(candidate -> candidate.getId() != null)
        .forEach(candidate -> byId.putIfAbsent(candidate.getId(), candidate));

    List<Consultant> eligible =
        byId.values().stream()
            .filter(candidate -> !Objects.equals(initiator.getId(), candidate.getId()))
            .filter(candidate -> Objects.equals(session.getTenantId(), candidate.getTenantId()))
            .filter(candidate -> !candidate.isAbsent())
            .filter(candidate -> isInRequesterDepartment(session, candidate))
            .toList();
    if (eligible.isEmpty()) {
      return List.of();
    }

    // Every recipient sits in the session's agency, so one lookup names it for all rows; a
    // failing lookup leaves the name out instead of failing the picker.
    String agencyName = candidateAgencyNames(List.of(session)).get(session.getAgencyId());
    return eligible.stream()
        .map(
            candidate ->
                CaseHandoverRecipient.builder()
                    .consultantId(candidate.getId())
                    .displayName(colleagueName(candidate))
                    .username(
                        isBlank(candidate.getUsername())
                            ? null
                            : decodeUsername(candidate.getUsername()))
                    .agencyName(agencyName)
                    .build())
        .collect(Collectors.toList());
  }

  /** An offer still waiting for the recipient or the advice seeker blocks a second one. */
  private boolean hasOpenOffer(Long sessionId) {
    return openOffers(sessionId).findAny().isPresent();
  }

  /** The open colleague offer this counsellor made, if any (the owner's view of it). */
  private Optional<CaseHandoverRequest> openOfferOf(Long sessionId, Consultant initiator) {
    return openOffers(sessionId)
        .filter(
            request ->
                request.getInitiatorConsultant() != null
                    && Objects.equals(request.getInitiatorConsultant().getId(), initiator.getId()))
        .findFirst();
  }

  private java.util.stream.Stream<CaseHandoverRequest> openOffers(Long sessionId) {
    return List.of(Status.PENDING_RECIPIENT_ACCEPTANCE, Status.PENDING_CLIENT_CONSENT).stream()
        .flatMap(
            status ->
                caseHandoverRequestRepository
                    .findBySessionIdAndStatusOrderByCreatedAtDesc(sessionId, status)
                    .stream())
        .filter(request -> request.getDirection() == Direction.PUSH);
  }

  /**
   * Internal name rule (#996), then the legacy full-name fallback, then the username — the picker
   * otherwise shows a bare consultant id for colleagues who never set a display name.
   */
  private String colleagueName(Consultant consultant) {
    String name = consultant.getInternalDisplayNameOrFallback();
    if (isBlank(name)) {
      name =
          (Objects.toString(consultant.getFirstName(), "")
                  + " "
                  + Objects.toString(consultant.getLastName(), ""))
              .trim();
    }
    return decodeUsername(isBlank(name) ? consultant.getUsername() : name);
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public CaseHandoverStatus createOffer(
      Long sessionId,
      String targetConsultantId,
      String reasonCode,
      String explanation,
      Long expectedOwnershipRevision,
      UUID operationId) {
    return withCurrentPolicy(
        locked ->
            prepareCreateOffer(
                sessionId,
                targetConsultantId,
                reasonCode,
                explanation,
                expectedOwnershipRevision,
                operationId,
                locked));
  }

  private PreparedAction prepareCreateOffer(
      Long sessionId,
      String targetConsultantId,
      String reasonCode,
      String explanation,
      Long expectedOwnershipRevision,
      UUID operationId,
      boolean locked) {
    Session session = sessionForAction(sessionId, locked, false);
    Consultant initiator = retrieveCurrentConsultant();
    verifyConsultantTenant(initiator, session);

    Optional<CaseHandoverRequest> replay = findOperation(initiator, operationId);
    if (replay.isPresent()) {
      Consultant storedRecipient = replay.get().getRequesterConsultant();
      verifyReplay(
          replay.get(),
          session,
          Direction.PUSH,
          initiator,
          storedRecipient,
          reasonCode,
          explanation,
          expectedOwnershipRevision);
      if (storedRecipient == null || !Objects.equals(storedRecipient.getId(), targetConsultantId)) {
        throw new ConflictException("Operation identity was already used with another payload");
      }
      return terminalAction(toStatus(replay.get()));
    }

    // FE#2494 *4: a team takeover is only ever taken by the colleague who reads the case
    // (requestAccess checks that); it can never be offered to someone else.
    if (CaseHandoverReasonCodes.isTeamTakeover(reasonCode)) {
      throw new ForbiddenException("Team takeover is only available as a self-takeover");
    }
    if (!isActiveOwner(session, initiator)) {
      throw new ForbiddenException("Only the current owner may offer a case handover");
    }
    verifyOwnershipRevision(session, expectedOwnershipRevision);
    if (hasOpenOffer(sessionId)) {
      throw new ConflictException("This session already has an open case handover offer");
    }
    Consultant recipient =
        consultantService
            .getConsultant(targetConsultantId)
            .orElseThrow(() -> new NotFoundException("Target consultant not found"));
    if (Objects.equals(initiator.getId(), recipient.getId())) {
      throw new BadRequestException("A case handover offer requires another consultant");
    }
    if (!Objects.equals(session.getTenantId(), recipient.getTenantId())
        || recipient.isAbsent()
        || !isInRequesterDepartment(session, recipient)) {
      throw new ForbiddenException("Target consultant is not eligible for this case");
    }

    return preparedAction(
        session,
        null,
        true,
        current -> {
          CaseHandoverReason reason = findReason(current, session, reasonCode, false);
          if (accessType(reason.getCode()) == AccessType.CO_ACCESS || !isAccessAllowed(reason)) {
            throw new ForbiddenException("Selected handover reason does not allow access");
          }

          LocalDateTime now = LocalDateTime.now(clock);
          CaseHandoverRequest saved =
              caseHandoverRequestRepository.save(
                  CaseHandoverRequest.builder()
                      .session(session)
                      .requesterConsultant(recipient)
                      .initiatorConsultant(initiator)
                      .previousConsultant(initiator)
                      .direction(Direction.PUSH)
                      .expectedOwnershipRevision(expectedOwnershipRevision)
                      .operationId(operationId)
                      .reasonCode(reason.getCode())
                      .reasonLabel(reason.getLabel())
                      .explanation(explanationFor(reason, explanation))
                      .explanationLevel(explanationLevel(reason))
                      .status(Status.PENDING_RECIPIENT_ACCEPTANCE)
                      .clientConsent(effectiveClientConsent(session, reason))
                      .clientConsentRequired(
                          effectiveClientConsent(session, reason) == CaseHandoverConsentMode.OPT_IN)
                      .accessType(AccessType.TAKEOVER)
                      .policyAuthority(reason.getPolicyAuthority())
                      .auditOutcome(OUTCOME_PENDING_RECIPIENT_ACCEPTANCE)
                      .createdAt(now)
                      .tenantId(session.getTenantId())
                      .build());
          notifyRecipientOffer(saved);
          notifyOfferSent(saved);
          return toStatus(saved);
        });
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public CaseHandoverStatus resolveRecipientDecision(
      Long sessionId, Long requestId, boolean approved) {
    return withCurrentPolicy(
        locked -> prepareResolveRecipientDecision(sessionId, requestId, approved, locked));
  }

  private PreparedAction prepareResolveRecipientDecision(
      Long sessionId, Long requestId, boolean approved, boolean locked) {
    Session session = sessionForAction(sessionId, locked, false);
    Consultant recipient = retrieveCurrentConsultant();
    verifyConsultantTenant(recipient, session);
    CaseHandoverRequest request =
        (locked
                ? caseHandoverRequestRepository.findByIdAndSessionIdForUpdate(requestId, sessionId)
                : caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(
                    requestId, sessionId))
            .orElseThrow(() -> new NotFoundException("Case handover request not found"));
    verifyRequestTenant(request, session);
    if (request.getDirection() != Direction.PUSH
        || request.getRequesterConsultant() == null
        || !Objects.equals(request.getRequesterConsultant().getId(), recipient.getId())) {
      throw new ForbiddenException("Only the selected recipient may decide this offer");
    }
    if (request.getStatus() != Status.PENDING_RECIPIENT_ACCEPTANCE) {
      return terminalAction(toStatus(request));
    }
    verifyOwnershipRevision(session, request.getExpectedOwnershipRevision());
    if (request.getInitiatorConsultant() == null
        || !isActiveOwner(session, request.getInitiatorConsultant())) {
      throw new ConflictException(
          "The case owner changed after this offer was created",
          HttpStatusExceptionReason.CASE_OWNER_CHANGED);
    }
    if (recipient.isAbsent() || !isInRequesterDepartment(session, recipient)) {
      throw new ForbiddenException("Recipient is no longer eligible for this case");
    }

    return preparedAction(
        session,
        request,
        approved,
        current -> {
          CaseHandoverReason reason =
              approved ? findReason(current, session, request.getReasonCode(), false) : null;
          LocalDateTime now = LocalDateTime.now(clock);
          request.setRecipientDecisionAt(now);
          if (!approved) {
            request.setStatus(Status.RECIPIENT_DECLINED);
            request.setAuditOutcome(OUTCOME_RECIPIENT_DECLINED);
            request.setResolvedAt(now);
            CaseHandoverRequest declined = caseHandoverRequestRepository.save(request);
            notifyOfferDeclined(declined);
            return toStatus(declined);
          }

          if (accessType(reason.getCode()) == AccessType.CO_ACCESS || !isAccessAllowed(reason)) {
            request.setStatus(Status.DENIED);
            request.setAuditOutcome(OUTCOME_ACCESS_DENIED);
            request.setResolvedAt(now);
            return toStatus(caseHandoverRequestRepository.save(request));
          }
          // New offers freeze consent when created; historical null-policy offers retain their
          // fallback.
          CaseHandoverConsentMode consent =
              request.getClientConsent() != null
                  ? request.getClientConsent()
                  : effectiveClientConsent(reason);
          request.setClientConsent(consent);
          request.setClientConsentRequired(consent == CaseHandoverConsentMode.OPT_IN);
          request.setAccessType(AccessType.TAKEOVER);
          request.setPolicyAuthority(reason.getPolicyAuthority());
          if (consent == CaseHandoverConsentMode.OPT_IN) {
            request.setStatus(Status.PENDING_CLIENT_CONSENT);
            request.setAuditOutcome(OUTCOME_PENDING_CLIENT_CONSENT);
            CaseHandoverRequest saved = caseHandoverRequestRepository.save(request);
            notifyPendingConsent(saved);
            return toStatus(saved);
          }

          Consultant liveRecipient = resolveEligibleRecipientForGrant(session, request);
          request.setRequesterConsultant(liveRecipient);
          request.setStatus(
              consent == CaseHandoverConsentMode.OPT_OUT
                  ? Status.GRANTED_PENDING_CLIENT_OPTOUT
                  : Status.GRANTED);
          request.setAuditOutcome(
              consent == CaseHandoverConsentMode.OPT_OUT
                  ? OUTCOME_ACCESS_GRANTED_PENDING_CLIENT_OPTOUT
                  : OUTCOME_ACCESS_GRANTED);
          request.setResolvedAt(now);
          request.setMatrixMembershipAdded(
              ensureRequesterJoinedMatrixRoom(
                  session,
                  liveRecipient,
                  request.getPreviousConsultant(),
                  AccessType.TAKEOVER,
                  request.getOperationId()));
          sessionOwnershipService.updateOwner(session, liveRecipient, session.getStatus(), now);
          attachStandingSupervisorAfterCommit(session.getId(), liveRecipient);
          CaseHandoverRequest saved = caseHandoverRequestRepository.save(request);
          notifyGranted(saved, reason);
          if (consent == CaseHandoverConsentMode.OPT_OUT) {
            notifyPendingConsent(saved);
          }
          return toStatus(saved);
        });
  }

  /**
   * The counsellor who started a still-open handover takes it back: the offering counsellor an
   * offer (PUSH), or the requesting counsellor their own access request (PULL). Idempotent: a
   * repeated call answers with the withdrawn request and notifies nobody again. A request that was
   * already settled can no longer be withdrawn and answers 409; anybody else gets 403.
   *
   * <p>The room is deliberately left alone. A colleague offer is staff-only and never shown to the
   * advice seeker, so both counsellors are told through their activity timeline instead. An access
   * request is withdrawn without any timeline entry (the requester did it themselves; the owner was
   * never told about the open request); the advice seeker's open consent prompt settles on
   * WITHDRAWN when it reads the request (see {@link #isReadableBySessionAsker}).
   */
  @Transactional
  public CaseHandoverStatus withdrawOffer(Long sessionId, Long requestId) {
    Session session = sessionForAction(sessionId, true, false);
    Consultant caller = retrieveCurrentConsultant();
    verifyConsultantTenant(caller, session);
    CaseHandoverRequest request =
        caseHandoverRequestRepository
            .findByIdAndSessionIdForUpdate(requestId, sessionId)
            .orElseThrow(() -> new NotFoundException("Case handover request not found"));
    verifyRequestTenant(request, session);
    boolean accessRequest = request.getDirection() == Direction.PULL;
    if (accessRequest) {
      if (!isSameConsultant(request.getRequesterConsultant(), caller)) {
        throw new ForbiddenException("Only the requesting counsellor may withdraw this request");
      }
    } else if (request.getDirection() != Direction.PUSH
        || !isSameConsultant(request.getInitiatorConsultant(), caller)) {
      throw new ForbiddenException("Only the offering counsellor may withdraw this offer");
    }
    if (request.getStatus() == Status.WITHDRAWN) {
      return toStatus(request);
    }
    if (accessRequest
        ? request.getStatus() != Status.PENDING
            && request.getStatus() != Status.PENDING_CLIENT_CONSENT
        : request.getStatus() != Status.PENDING_RECIPIENT_ACCEPTANCE
            && request.getStatus() != Status.PENDING_CLIENT_CONSENT) {
      throw new ConflictException(
          accessRequest
              ? "This case handover request was already decided"
              : "This case handover offer was already decided");
    }
    request.setStatus(Status.WITHDRAWN);
    request.setAuditOutcome(
        accessRequest ? OUTCOME_ACCESS_REQUEST_WITHDRAWN : OUTCOME_OFFER_WITHDRAWN);
    request.setResolvedAt(LocalDateTime.now(clock));
    CaseHandoverRequest saved = caseHandoverRequestRepository.save(request);
    if (!accessRequest) {
      notifyOfferWithdrawn(saved);
    }
    return toStatus(saved);
  }

  private static boolean isSameConsultant(Consultant consultant, Consultant caller) {
    return consultant != null && Objects.equals(consultant.getId(), caller.getId());
  }

  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public CaseHandoverStatus resolveClientConsent(Long sessionId, Long requestId, boolean approved) {
    return withCurrentPolicy(
        locked -> prepareResolveClientConsent(sessionId, requestId, approved, locked));
  }

  private PreparedAction prepareResolveClientConsent(
      Long sessionId, Long requestId, boolean approved, boolean locked) {
    Session session = sessionForAction(sessionId, locked, true);
    User user = userAccountService.retrieveValidatedUser();
    verifyUserTenant(user, session);
    CaseHandoverRequest request =
        (locked
                ? caseHandoverRequestRepository.findByIdAndSessionId(requestId, sessionId)
                : caseHandoverRequestRepository.findWithoutLockByIdAndSessionId(
                    requestId, sessionId))
            .orElseThrow(() -> new NotFoundException("Case handover request not found"));

    // A terminal replay must not disclose a silent request, even to the session owner.
    if (request.getClientConsent() == CaseHandoverConsentMode.SILENT) {
      throw new NotFoundException("Case handover request not found");
    }
    if (session.getUser() == null || !user.getUserId().equals(session.getUser().getUserId())) {
      throw new ForbiddenException("Current user is not allowed to decide this request");
    }

    boolean optOutDecision = request.getStatus() == Status.GRANTED_PENDING_CLIENT_OPTOUT;
    boolean optInDecision =
        request.getStatus() == Status.PENDING_CLIENT_CONSENT
            || request.getStatus() == Status.PENDING;
    if (!optInDecision && !optOutDecision) {
      return terminalAction(toClientStatus(request));
    }

    verifyRequestTenant(request, session);
    if (!optOutDecision && request.getExpectedOwnershipRevision() != null) {
      verifyOwnershipRevision(session, request.getExpectedOwnershipRevision());
    }
    if (!optOutDecision
        && request.getDirection() == Direction.PUSH
        && (request.getInitiatorConsultant() == null
            || !isActiveOwner(session, request.getInitiatorConsultant()))) {
      throw new ConflictException(
          "The case owner changed after this request was created",
          HttpStatusExceptionReason.CASE_OWNER_CHANGED);
    }

    return preparedAction(
        session,
        request,
        approved
            && !optOutDecision
            && !CaseHandoverReasonCodes.isTeamTakeover(request.getReasonCode()),
        current -> {
          CaseHandoverReason reason =
              approved && !optOutDecision
                  ? findReason(current, session, request.getReasonCode(), true)
                  : null;
          LocalDateTime now = LocalDateTime.now(clock);
          request.setResolvedAt(now);
          if (approved) {
            if (optOutDecision) {
              request.setStatus(Status.GRANTED);
              request.setAuditOutcome(OUTCOME_CLIENT_OPTOUT_CONFIRMED);
              return toClientStatus(caseHandoverRequestRepository.save(request));
            }
            if (hasAlreadyGrantedOrTakenOver(session, request)) {
              request.setStatus(Status.DENIED);
              request.setAuditOutcome(OUTCOME_ALREADY_ANSWERED);
              CaseHandoverRequest saved = caseHandoverRequestRepository.save(request);
              return toClientStatus(saved);
            }

            Consultant liveRecipient = resolveEligibleRecipientForGrant(session, request);
            request.setRequesterConsultant(liveRecipient);
            request.setStatus(Status.GRANTED);
            request.setAuditOutcome(OUTCOME_ACCESS_GRANTED);
            request.setAccessType(accessType(request.getReasonCode()));
            if (request.getAccessType() == AccessType.CO_ACCESS) {
              Integer capturedDuration = request.getMaxAccessDurationMinutes();
              if (capturedDuration == null) {
                capturedDuration = maxAccessDurationMinutes(reason);
              }
              request.setMaxAccessDurationMinutes(
                  validateMaxAccessDuration(request.getReasonCode(), capturedDuration));
              request.setExpiresAt(now.plusMinutes(request.getMaxAccessDurationMinutes()));
            } else {
              request.setMaxAccessDurationMinutes(null);
              request.setExpiresAt(null);
            }
            request.setMatrixMembershipAdded(
                ensureRequesterJoinedMatrixRoom(
                    session,
                    request.getRequesterConsultant(),
                    request.getPreviousConsultant(),
                    request.getAccessType(),
                    request.getOperationId()));
            if (request.getAccessType() == AccessType.TAKEOVER) {
              sessionOwnershipService.updateOwner(
                  session, request.getRequesterConsultant(), session.getStatus(), now);
              attachStandingSupervisorAfterCommit(
                  session.getId(), request.getRequesterConsultant());
              reenforceTeamReadOnlyAfterCommit(session);
            }
            CaseHandoverRequest saved = caseHandoverRequestRepository.save(request);
            notifyGranted(saved, reason);
            return toClientStatus(saved);
          }

          if (optOutDecision && effectiveAccessType(request) == AccessType.CO_ACCESS) {
            if (!removeCoAccessRequesterFromMatrixRoom(request)) {
              throw new InternalServerErrorException(
                  "Could not revoke declined Case Handover access");
            }
            registerMatrixRemovalRollbackCompensation(request);
            request.setStatus(Status.CLIENT_CONSENT_DECLINED);
            request.setAuditOutcome(OUTCOME_CLIENT_CONSENT_DECLINED);
          } else if (optOutDecision) {
            request.setStatus(Status.GRANTED);
            request.setAuditOutcome(OUTCOME_CLIENT_OPTOUT_DECLINED_AFTER_TAKEOVER);
          } else {
            request.setStatus(Status.CLIENT_CONSENT_DECLINED);
            request.setAuditOutcome(OUTCOME_CLIENT_CONSENT_DECLINED);
          }
          CaseHandoverRequest saved = caseHandoverRequestRepository.save(request);
          notifyConsentDeclined(saved);
          return toClientStatus(saved);
        });
  }

  /**
   * ADR-002 reveal lifecycle: the counsellor a takeover moved the case away from takes it back on
   * return. The cover counsellor keeps their Matrix membership (under Megolm a removed member could
   * never be given the history back) and the curtain re-hides them, the mirror image of the
   * takeover. A permanent reason has no reclaim.
   */
  @Transactional
  public CaseHandoverStatus reclaim(Long sessionId) {
    Consultant original = retrieveCurrentConsultant();
    Session session = getSession(sessionId);
    // Same gate as getStatus(): a counsellor moved out of the case's department after the takeover
    // must not pull the case back out of it with a direct POST.
    verifyEligibleForSession(session, original);
    CaseHandoverRequest takeover =
        takeoverFrom(session, original)
            .orElseThrow(
                () ->
                    new ForbiddenException(
                        "Only the counsellor a takeover moved the case away from can reclaim it"));
    if (!isReclaimable(session, takeover)) {
      throw new ConflictException("This takeover cannot be reclaimed");
    }

    LocalDateTime now = LocalDateTime.now(clock);
    sessionOwnershipService.updateOwner(session, original, session.getStatus(), now);
    takeover.setStatus(Status.RECLAIMED);
    takeover.setAuditOutcome(OUTCOME_RECLAIMED);
    takeover.setResolvedAt(now);
    caseHandoverRequestRepository.save(takeover);
    // ORISO-Frontend#2934: the advice seeker is told the case is back with the original counsellor,
    // the same way as a takeover, and mailed under the takeover's consent rule.
    // Product owner, 11 Dec: a reclaim is a hand-back ("... ist wieder für Sie da.").
    if (takeover.getClientConsent() != CaseHandoverConsentMode.SILENT) {
      notifyClientOwnerChangedWithoutRequest(session, original, true);
      caseHandoverEmailNotification.clientInformedOfReclaim(takeover);
    }
    if (isReadOnlyCase(session)) {
      // The takeover left the returning owner at reader level. Only the cover counsellor still
      // holds a level that may raise them, so the cover is not lowered to member level here: the
      // re-enforcement restores the owner with the cover's token and then makes the cover a reader.
      // FE#2710: every marked 1:1 case, and only after commit, guarded by the committed owner, so a
      // failed reclaim never leaves the original counsellor with the owner level.
      teamSessionReadOnlyService.reenforceAfterCommitIfMarked(session.getId());
    } else {
      demoteCoverCounsellor(session, takeover.getRequesterConsultant(), original);
    }
    attachStandingSupervisorAfterCommit(sessionId, original);
    return getStatus(sessionId);
  }

  /**
   * A 1:1 case in which colleagues are held at reader level: Teamberatung since FE#2494 *4, every
   * accepted or direct 1:1 case since FE#2710 (ADR-019).
   */
  private static boolean isReadOnlyCase(Session session) {
    return session.isOneToOneCase() && session.getTeamReadOnlySince() != null;
  }

  /**
   * The takeover gave the cover counsellor the owner's level with the original counsellor's token,
   * so both sit at the same level now, and Matrix refuses to lower another member whose level is
   * not below your own. Lowering your own entry is always allowed, so the cover counsellor does it.
   * Best effort like the takeover side: the reclaim never fails over room rights.
   *
   * <p>Only for cases that are not read-only for colleagues ({@link #isReadOnlyCase}); there the
   * original counsellor was never lowered, so handing the owner level back is a no-op safeguard.
   */
  private void demoteCoverCounsellor(Session session, Consultant cover, Consultant original) {
    String roomId = session.getMatrixRoomId();
    if (isBlank(roomId) || cover == null || isBlank(cover.getMatrixUserId())) {
      return;
    }
    try {
      String coverToken = matrixSynapseService.loginAsUserAccessToken(cover.getMatrixUserId());
      if (!isBlank(coverToken)
          && original != null
          && !isBlank(original.getMatrixUserId())
          && !matrixSynapseService.setUserPowerLevel(
              roomId, original.getMatrixUserId(), OWNER_POWER_LEVEL, coverToken)) {
        log.warn(
            "Could not give the owner level back to the original counsellor of session {}",
            session.getId());
      }
      if (isBlank(coverToken)
          || !matrixSynapseService.setUserPowerLevel(
              roomId, cover.getMatrixUserId(), MEMBER_POWER_LEVEL, coverToken)) {
        log.warn(
            "Could not return the cover counsellor of session {} to member level in room {}",
            session.getId(),
            roomId);
      }
    } catch (RuntimeException exception) {
      log.warn(
          "Could not return the cover counsellor of session {} to member level ({})",
          session.getId(),
          exception.getClass().getSimpleName());
    }
  }

  private Optional<CaseHandoverRequest> takeoverFrom(Session session, Consultant consultant) {
    return java.util.stream.Stream.of(Status.GRANTED, Status.GRANTED_PENDING_CLIENT_OPTOUT)
        .flatMap(
            status ->
                caseHandoverRequestRepository
                    .findBySessionIdAndStatusOrderByCreatedAtDesc(session.getId(), status)
                    .stream())
        .filter(request -> effectiveAccessType(request) == AccessType.TAKEOVER)
        .max(
            java.util.Comparator.comparing(
                CaseHandoverRequest::getCreatedAt,
                java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())))
        .filter(
            takeover ->
                takeover.getPreviousConsultant() != null
                    && takeover.getPreviousConsultant().getId().equals(consultant.getId()));
  }

  /** Not for a permanent reason, and the cover counsellor still owns the case. */
  private boolean isReclaimable(Session session, CaseHandoverRequest takeover) {
    return !PERMANENT_HANDOVER_REASONS.contains(
            CaseHandoverReasonCodes.canonical(takeover.getReasonCode()))
        && isActiveOwner(session, takeover.getRequesterConsultant());
  }

  /**
   * ADR-008 "Supervision (auto-assigned)": attach the new owner's standing supervisor once the
   * takeover has actually committed.
   *
   * <p>Deliberately NOT a direct call. {@code addSupervisor} is itself {@code @Transactional}, so
   * called from inside this service's transaction it would join it — and any exception it raises
   * (client opted out, that supervisor is already on the case, no Matrix user id) marks the shared
   * transaction rollback-only. The facade swallowing the exception would not save us: the handover
   * would still fail at commit with an UnexpectedRollbackException. Running after commit keeps the
   * facade's contract intact — a supervision problem leaves the case unsupervised, it never undoes
   * the handover.
   *
   * <p>Outside a transaction (unit tests, future non-transactional callers) it runs inline, which
   * carries the same guarantee because the facade never throws.
   *
   * <p>The PREVIOUS counsellor's supervisor is deliberately left attached. ADR-008 leaves this
   * open, and stripping oversight from a live case is not something a handover should do silently;
   * removing a supervisor stays an explicit act.
   */
  private void attachStandingSupervisorAfterCommit(Long sessionId, Consultant newOwner) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      sessionSupervisorFacade.attachStandingSupervisorIfAssigned(sessionId, newOwner);
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            try {
              // Must be the REQUIRES_NEW entry point: at afterCommit the committed transaction's
              // resources are still bound, so a write through the plain method would join a
              // transaction that can no longer commit and the SessionSupervisor row would be lost.
              sessionSupervisorFacade.attachStandingSupervisorInNewTransaction(sessionId, newOwner);
            } catch (RuntimeException supervisionFailure) {
              // The catch has to sit OUTSIDE the proxied boundary. The facade swallows its own
              // exceptions, but a swallowed persistence failure has already marked the new
              // transaction rollback-only, so the commit the proxy attempts afterwards throws
              // UnexpectedRollbackException — after this method returned. Escaping here would
              // surface as a 500 on a handover that has already committed, which is exactly the
              // guarantee this indirection exists to protect.
              log.warn(
                  "Standing supervisor attach failed after the handover of session {} committed;"
                      + " the case stays unsupervised",
                  sessionId,
                  supervisionFailure);
            }
          }
        });
  }

  private Consultant retrieveCurrentConsultant() {
    Consultant consultant = userAccountService.retrieveValidatedConsultant();
    if (consultant == null) {
      throw new ForbiddenException("Current user is not a consultant");
    }
    return consultant;
  }

  private Session getSessionForMutation(Long sessionId) {
    var current =
        sessionRepository
            .findByIdForUpdate(sessionId)
            .orElseThrow(() -> new NotFoundException("Session not found: " + sessionId));
    if (current.getStatus() == Session.SessionStatus.REJECTED) {
      throw new ConflictException("Rejected enquiry cannot grant case access");
    }
    return requireHandable(current);
  }

  private Session getSession(Long sessionId) {
    return requireHandable(
        sessionRepository
            .findById(sessionId)
            .orElseThrow(() -> new NotFoundException("Session not found: " + sessionId)));
  }

  private ConsultantSessionListResponseDTO emptyCandidateResponse(int offset) {
    return new ConsultantSessionListResponseDTO()
        .sessions(List.of())
        .offset(offset)
        .count(0)
        .total(0);
  }

  private boolean matchesCandidateQuery(HandoverCandidate session, String normalizedQuery) {
    if (normalizedQuery.isBlank()) {
      return true;
    }

    List<String> haystack =
        List.of(
            String.valueOf(session.getId()),
            nullable(session.getAgencyId()),
            nullable(session.getPostcode()),
            nullable(session.getMainTopicId()),
            nullable(session.getAskerUsername()),
            nullable(decodeUsername(session.getAskerUsername())),
            nullable(session.getConsultantUsername()),
            nullable(decodeUsername(session.getConsultantUsername())),
            nullable(decodeUsername(session.getConsultantDisplayName())),
            nullable(session.getConsultantFirstName()),
            nullable(session.getConsultantLastName()),
            nullable(decodeUsername(session.getConsultantInternalDisplayNameOrRealName())));

    return haystack.stream()
        .map(this::normalizeSearchText)
        .anyMatch(value -> value.contains(normalizedQuery));
  }

  /**
   * A department is an (agency × topic) pair. The counsellor's departments are the cartesian
   * product of their agencies and their topics; a session is in scope when its agency is one of
   * theirs and it shares at least one topic — the union across those departments (#202).
   *
   * <p>Topics are always on, so an empty topic assignment must not fall back to every case in the
   * agency: that would be wider than least-privilege.
   */
  private boolean isInRequesterDepartment(Session session, Consultant requester) {
    if (session.getAgencyId() == null
        || !consultantAgencyIds(requester).contains(session.getAgencyId())) {
      return false;
    }
    return isInTopicScope(session, consultantTopicIds(requester, session.getAgencyId()));
  }

  private boolean isInTopicScope(Session session, Set<Long> requesterTopicIds) {
    if (requesterTopicIds.isEmpty()) {
      return false;
    }
    return !Collections.disjoint(sessionTopicIds(session), requesterTopicIds);
  }

  /** #1264: topics held at that centre, plus legacy rows without a centre (every centre). */
  private Set<Long> consultantTopicIds(Consultant consultant, Long agencyId) {
    Set<ConsultantTopic> topics = consultant.getConsultantTopics();
    if (topics == null) {
      return Set.of();
    }
    return topics.stream()
        .filter(topic -> topic.getAgencyId() == null || topic.getAgencyId().equals(agencyId))
        .map(ConsultantTopic::getTopicId)
        .filter(Objects::nonNull)
        .collect(Collectors.toSet());
  }

  /**
   * The topics that place a session in a department: its main topic plus every topic assigned to
   * it, so a session tagged with several topics is reachable from each corresponding department.
   */
  private Set<Long> sessionTopicIds(Session session) {
    Set<Long> topicIds = new HashSet<>();
    if (session.getMainTopicId() != null) {
      topicIds.add(session.getMainTopicId());
    }
    List<SessionTopic> sessionTopics = session.getSessionTopics();
    if (sessionTopics != null) {
      sessionTopics.stream()
          .filter(Objects::nonNull)
          .map(SessionTopic::getTopicId)
          .filter(Objects::nonNull)
          .forEach(topicIds::add);
    }
    return topicIds;
  }

  private String nullable(Object value) {
    return value == null ? "" : String.valueOf(value);
  }

  private String normalizeSearchText(String value) {
    return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
  }

  /** Agency names for one candidate page; a failing lookup degrades to id-only agencies. */
  private Map<Long, String> candidateAgencyNames(List<Session> sessions) {
    List<Long> agencyIds =
        sessions.stream().map(Session::getAgencyId).filter(Objects::nonNull).distinct().toList();
    if (agencyIds.isEmpty()) {
      return Map.of();
    }
    try {
      List<AgencyDTO> agencies = agencyService.getAgencies(agencyIds);
      return agencies == null
          ? Map.of()
          : agencies.stream()
              .filter(
                  agency -> agency != null && agency.getId() != null && agency.getName() != null)
              .collect(
                  Collectors.toMap(AgencyDTO::getId, AgencyDTO::getName, (first, second) -> first));
    } catch (RuntimeException e) {
      log.warn(
          "Case-handover candidates: agency lookup failed for {} ({})",
          agencyIds,
          e.getClass().getSimpleName());
      return Map.of();
    }
  }

  private ConsultantSessionResponseDTO toCandidateDto(
      Session session, Map<Long, String> agencyNames) {
    ConsultantSessionResponseDTO dto =
        new ConsultantSessionResponseDTO()
            .session(new SessionMapper().convertToSessionDTO(session));
    if (session.getAgencyId() != null) {
      // id + name only: candidates are metadata, not the full agency record
      dto.agency(
          new AgencyDTO().id(session.getAgencyId()).name(agencyNames.get(session.getAgencyId())));
    }

    User user = session.getUser();
    if (user != null) {
      SessionUserDTO userDto = new SessionUserDTO();
      userDto.setId(user.getUserId());
      userDto.setAvatarId(user.getAvatarId());
      userDto.setUsername(decodeUsername(user.getUsername()));
      userDto.setDeleted(user.getDeleteDate() != null);
      dto.user(userDto);
    }

    Consultant consultant = session.getConsultant();
    if (consultant != null) {
      dto.consultant(
          new SessionConsultantForConsultantDTO()
              .id(consultant.getId())
              .firstName(consultant.getFirstName())
              .lastName(consultant.getLastName())
              .username(decodeUsername(consultant.getUsername()))
              // #1725: public profile name; colleagues read internalName (#996)
              .displayName(decodeUsername(consultant.getDisplayName()))
              .internalName(decodeUsername(consultant.getInternalDisplayNameOrRealName()))
              .avatarKind(
                  consultant.getAvatarKind() == null ? null : consultant.getAvatarKind().name())
              .avatarId(consultant.getAvatarId()));
    }

    return dto;
  }

  private String decodeUsername(String username) {
    return username == null ? null : new UsernameTranscoder().decodeUsername(username);
  }

  /**
   * Department eligibility is checked before. The team reader needs an accepted Teamberatung 1:1
   * case: the case keeps the model it was created under, so a later switch of the centre neither
   * opens a case handover case to colleagues nor closes a team case (FE#2494 *4, 2026-11-25).
   */
  private boolean isTeamReader(
      Session session, java.util.function.Supplier<java.util.Set<String>> requesterRooms) {
    if (!session.isTeamCounsellingCase()
        || session.getConsultant() == null
        || session.getStatus() != Session.SessionStatus.IN_PROGRESS
        || session.getMatrixRoomId() == null) {
      return false;
    }
    return requesterRooms.get().contains(session.getMatrixRoomId());
  }

  private void verifyEligibleForSession(Session session, Consultant requester) {
    if (isActiveOwner(session, requester)) {
      return;
    }
    if (!isInRequesterDepartment(session, requester)) {
      throw new ForbiddenException("Consultant is not eligible for this case");
    }
  }

  private void verifyFreshPullEligibility(Session session, Consultant requester) {
    Long tenantId = session.getTenantId();
    if (tenantId != null && tenantId > 0) {
      verifyConsultantTenant(requester, session);
    }
    if (requester.isAbsent()) {
      throw new ForbiddenException("Consultant is not eligible for this case");
    }
    verifyEligibleForSession(session, requester);
  }

  private Set<Long> consultantAgencyIds(Consultant consultant) {
    Set<ConsultantAgency> loadedAgencies = consultant.getConsultantAgencies();
    if (loadedAgencies != null && !loadedAgencies.isEmpty()) {
      return loadedAgencies.stream().map(ConsultantAgency::getAgencyId).collect(Collectors.toSet());
    }
    return consultantAgencyRepository
        .findByConsultantIdAndDeleteDateIsNull(consultant.getId())
        .stream()
        .map(ConsultantAgency::getAgencyId)
        .collect(Collectors.toSet());
  }

  private boolean isActiveOwner(Session session, Consultant consultant) {
    return session.getConsultant() != null
        && consultant != null
        && session.getConsultant().getId().equals(consultant.getId());
  }

  private boolean isRequestParty(CaseHandoverRequest request, Consultant consultant) {
    if (consultant == null || consultant.getId() == null) {
      return false;
    }
    return request.getInitiatorConsultant() != null
            && consultant.getId().equals(request.getInitiatorConsultant().getId())
        || request.getRequesterConsultant() != null
            && consultant.getId().equals(request.getRequesterConsultant().getId());
  }

  private void verifyRequestTenant(CaseHandoverRequest request, Session session) {
    if (!Objects.equals(request.getTenantId(), session.getTenantId())) {
      throw new NotFoundException("Case handover request not found");
    }
  }

  private void verifyConsultantTenant(Consultant consultant, Session session) {
    if (consultant == null || !Objects.equals(consultant.getTenantId(), session.getTenantId())) {
      throw new NotFoundException("Case handover request not found");
    }
  }

  private void verifyUserTenant(User user, Session session) {
    if (user == null || !Objects.equals(user.getTenantId(), session.getTenantId())) {
      throw new NotFoundException("Case handover request not found");
    }
  }

  private Consultant resolveEligibleRecipientForGrant(
      Session session, CaseHandoverRequest request) {
    Consultant storedRecipient = request.getRequesterConsultant();
    if (storedRecipient == null || storedRecipient.getId() == null) {
      throw new ForbiddenException("Recipient is no longer eligible for this case");
    }
    Consultant currentRecipient =
        consultantService
            .getConsultant(storedRecipient.getId())
            .orElseThrow(
                () -> new ForbiddenException("Recipient is no longer eligible for this case"));
    verifyConsultantTenant(currentRecipient, session);
    if (currentRecipient.isAbsent() || !isInRequesterDepartment(session, currentRecipient)) {
      throw new ForbiddenException("Recipient is no longer eligible for this case");
    }
    return currentRecipient;
  }

  private void verifyOwnershipRevision(Session session, Long expectedOwnershipRevision) {
    if (expectedOwnershipRevision == null
        || expectedOwnershipRevision < 0
        || session.getOwnershipRevision() != expectedOwnershipRevision) {
      throw new ConflictException(
          "Case ownership changed; refresh before handover",
          HttpStatusExceptionReason.CASE_OWNER_CHANGED);
    }
  }

  private Optional<CaseHandoverRequest> findOperation(Consultant initiator, UUID operationId) {
    if (operationId == null) {
      throw new BadRequestException("Operation identity is required");
    }
    return caseHandoverRequestRepository.findByInitiatorConsultantIdAndOperationId(
        initiator.getId(), operationId);
  }

  private void verifyReplay(
      CaseHandoverRequest stored,
      Session session,
      Direction direction,
      Consultant initiator,
      Consultant recipient,
      String reasonCode,
      String explanation,
      Long expectedOwnershipRevision) {
    String expectedExplanation = normalizeOptionalExplanation(explanation);
    if (stored.getSession() == null
        || !Objects.equals(stored.getSession().getId(), session.getId())
        || !Objects.equals(stored.getTenantId(), session.getTenantId())
        || stored.getDirection() != direction
        || stored.getInitiatorConsultant() == null
        || !Objects.equals(stored.getInitiatorConsultant().getId(), initiator.getId())
        || stored.getRequesterConsultant() == null
        || !Objects.equals(stored.getRequesterConsultant().getId(), recipient.getId())
        || !Objects.equals(
            CaseHandoverReasonCodes.canonical(stored.getReasonCode()),
            CaseHandoverReasonCodes.canonical(reasonCode))
        || !replayedExplanationMatches(stored, expectedExplanation)
        || !Objects.equals(stored.getExpectedOwnershipRevision(), expectedOwnershipRevision)) {
      throw new ConflictException("Operation identity was already used with another payload");
    }
  }

  /**
   * FE#2040: a reason set to OFF stores no text, so a replay may carry the text the client sent the
   * first time. Only a creation-time OFF level permits that comparison; an empty OPTIONAL text or a
   * legacy request without a captured level still has to be replayed unchanged.
   */
  private boolean replayedExplanationMatches(
      CaseHandoverRequest stored, String expectedExplanation) {
    String storedExplanation = stored.getExplanation() == null ? "" : stored.getExplanation();
    if (Objects.equals(storedExplanation, expectedExplanation)) {
      return true;
    }
    return storedExplanation.isEmpty() && EXPLANATION_OFF.equals(stored.getExplanationLevel());
  }

  private Optional<CaseHandoverRequest> latestFor(Long sessionId, Consultant requester) {
    return caseHandoverRequestRepository
        .findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(sessionId, requester.getId())
        .stream()
        .findFirst();
  }

  private Optional<CaseHandoverRequest> latestForCurrentPeriod(
      Session session, Consultant requester) {
    return caseHandoverRequestRepository
        .findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            session.getId(), requester.getId())
        .stream()
        .filter(
            request ->
                Objects.equals(
                    request.getExpectedOwnershipRevision(), session.getOwnershipRevision()))
        .findFirst();
  }

  private boolean isOpenOrGranted(CaseHandoverRequest request) {
    return List.of(
                Status.PENDING,
                Status.PENDING_RECIPIENT_ACCEPTANCE,
                Status.PENDING_CLIENT_CONSENT,
                Status.GRANTED_PENDING_CLIENT_OPTOUT,
                Status.GRANTED)
            .contains(request.getStatus())
        && !isExpired(request);
  }

  private Optional<CaseHandoverRequest> latestGrantedForOtherRequester(
      Long sessionId, Consultant requester) {
    return java.util.stream.Stream.concat(
            caseHandoverRequestRepository
                .findBySessionIdAndStatusOrderByCreatedAtDesc(sessionId, Status.GRANTED)
                .stream(),
            caseHandoverRequestRepository
                .findBySessionIdAndStatusOrderByCreatedAtDesc(
                    sessionId, Status.GRANTED_PENDING_CLIENT_OPTOUT)
                .stream())
        .filter(request -> !isExpired(request))
        .filter(
            request ->
                request.getRequesterConsultant() != null
                    && requester != null
                    && requester.getId() != null
                    && !requester.getId().equals(request.getRequesterConsultant().getId()))
        .findFirst();
  }

  private Optional<CaseHandoverRequest> latestGrantedForOtherRequester(
      Long sessionId, Consultant requester, Long revision) {
    return java.util.stream.Stream.concat(
            caseHandoverRequestRepository
                .findBySessionIdAndStatusOrderByCreatedAtDesc(sessionId, Status.GRANTED)
                .stream(),
            caseHandoverRequestRepository
                .findBySessionIdAndStatusOrderByCreatedAtDesc(
                    sessionId, Status.GRANTED_PENDING_CLIENT_OPTOUT)
                .stream())
        .filter(request -> !isExpired(request))
        .filter(request -> Objects.equals(request.getExpectedOwnershipRevision(), revision))
        .filter(
            request ->
                request.getRequesterConsultant() != null
                    && requester != null
                    && !Objects.equals(requester.getId(), request.getRequesterConsultant().getId()))
        .findFirst();
  }

  private boolean hasAlreadyGrantedOrTakenOver(Session session, CaseHandoverRequest request) {
    return (request.getExpectedOwnershipRevision() == null
                ? latestGrantedForOtherRequester(session.getId(), request.getRequesterConsultant())
                : latestGrantedForOtherRequester(
                    session.getId(),
                    request.getRequesterConsultant(),
                    request.getExpectedOwnershipRevision()))
            .isPresent()
        || isTakenOverByAnotherCounsellor(session, request);
  }

  private boolean isTakenOverByAnotherCounsellor(Session session, CaseHandoverRequest request) {
    Consultant currentConsultant = session.getConsultant();
    Consultant requester = request.getRequesterConsultant();
    if (currentConsultant == null
        || requester == null
        || currentConsultant.getId() == null
        || requester.getId() == null) {
      return false;
    }
    if (currentConsultant.getId().equals(requester.getId())) {
      return false;
    }

    Consultant previousConsultant = request.getPreviousConsultant();
    return previousConsultant == null
        || previousConsultant.getId() == null
        || !currentConsultant.getId().equals(previousConsultant.getId());
  }

  private CaseHandoverReason findReason(
      CaseHandoverPolicyCacheService.CurrentPolicy current,
      Session session,
      String reasonCode,
      boolean includeDisabled) {
    String normalized = CaseHandoverReasonCodes.canonical(reasonCode);
    if (CaseHandoverReasonCodes.isTeamTakeover(normalized)) {
      return teamTakeoverReason(session);
    }
    current.requireEnabled();
    String language = resolveSessionLanguage(session);
    return current.policies().getReasons().values().stream()
        .map(policy -> toReason(policy, language))
        .filter(reason -> includeDisabled || reason.isEnabled())
        .filter(reason -> reason.getCode().equals(normalized))
        .findFirst()
        .orElseThrow(() -> new BadRequestException("Unknown handover reason"));
  }

  private Long policyTenant(Session session) {
    Long tenantId = session.getTenantId();
    if (tenantId == null) {
      Long contextTenant = TenantContext.getCurrentTenant();
      Long storedUserTenant = session.getUser() == null ? null : session.getUser().getTenantId();
      if (contextTenant != null && contextTenant > 0 && contextTenant.equals(storedUserTenant)) {
        return contextTenant;
      }
    }
    if (tenantId == null || tenantId <= 0) {
      throw new ServiceUnavailableException("No tenant is available for Case Handover policy");
    }
    return tenantId;
  }

  /**
   * FE#2494 *4 (Frank, 30 Nov): in a Teamberatung case a colleague who reads it may take it over,
   * always with the advice seeker's consent. Only in a team 1:1 Mailberatung case, and only by a
   * colleague who reads it (a room member of the department). The room read is a Matrix call, so it
   * runs only in the unlocked first pass; the locked pass re-checks the case itself.
   */
  private void verifyTeamTakeover(Session session, Consultant requester, boolean locked) {
    if (!session.isTeamCounsellingCase()
        || AskerNotificationChannelPolicy.conversationType(session)
            != ConversationType.AGENCY_COUNSELLING) {
      throw new ForbiddenException("Team takeover is only available in Teamberatung cases");
    }
    if (!locked
        && !isActiveOwner(session, requester)
        && !isTeamReader(session, joinedRooms(requester))) {
      throw new ForbiddenException("Only a colleague who reads this team case can take it over");
    }
  }

  private CaseHandoverReason teamTakeoverReason(Session session) {
    if (!session.isTeamCounsellingCase()) {
      throw new BadRequestException("Unknown handover reason");
    }
    return CaseHandoverReason.builder()
        .code(CaseHandoverReasonCodes.TEAM_TAKEOVER)
        .label("Teamberatung: Fallübernahme")
        .explanationLevel(EXPLANATION_OFF)
        .clientConsent(CaseHandoverConsentMode.OPT_IN)
        .clientConsentRequired(true)
        .accessAllowed(true)
        .enabled(true)
        .policyAuthority(POLICY_AUTHORITY)
        .build();
  }

  /** The new owner writes, the previous owner becomes a reader (TeamSessionReadOnlyService). */
  private void reenforceTeamReadOnlyAfterCommit(Session session) {
    if (session.isTeamCounsellingCase()) {
      teamSessionReadOnlyService.reenforceAfterCommitIfMarked(session.getId());
    }
  }

  /** No provider call or suspended cache transaction may run while a session/grant is locked. */
  private CaseHandoverStatus withCurrentPolicy(Function<Boolean, PreparedAction> prepare) {
    var read = new TransactionTemplate(transactionManager);
    read.setReadOnly(true);
    PreparedAction initial = read.execute(ignored -> prepare.apply(false));
    if (initial.terminal() != null) return initial.terminal();
    var policy =
        initial.needsPolicy()
            ? caseHandoverPolicyCacheService.getCurrent(initial.tenantId())
            : null;
    if (initial.needsPolicy()) {
      // outside any lock, like the policy read: the centre must have chosen case handover
      caseSharingGate.requireCaseHandover(
          initial.agencyId(),
          initial.tenantId(),
          initial.conversationType(),
          initial.caseSharingModel());
    }
    return inNewTransaction(
        () -> {
          PreparedAction current = prepare.apply(true);
          if (current.terminal() != null) return current.terminal();
          if (!initial.stamp().equals(current.stamp())
              || initial.needsPolicy() != current.needsPolicy()
              // the locked case must still carry the model the gate checked above
              || !Objects.equals(initial.caseSharingModel(), current.caseSharingModel())
              || !Objects.equals(initial.tenantId(), current.tenantId())
              || !Objects.equals(initial.agencyId(), current.agencyId())) {
            throw new ConflictException("Case handover changed while its policy was checked");
          }
          return current.effect().apply(policy);
        });
  }

  private Session sessionForAction(Long sessionId, boolean locked, boolean rejectRejected) {
    Session session =
        (locked
                ? sessionRepository.findByIdForUpdate(sessionId)
                : sessionRepository.findById(sessionId))
            .orElseThrow(() -> new NotFoundException("Session not found: " + sessionId));
    if (rejectRejected && session.getStatus() == SessionStatus.REJECTED) {
      throw new ConflictException("Rejected enquiry cannot grant case access");
    }
    return requireHandable(session);
  }

  private PreparedAction terminalAction(CaseHandoverStatus status) {
    return new PreparedAction(null, null, null, null, null, false, status, null);
  }

  private PreparedAction preparedAction(
      Session session,
      CaseHandoverRequest request,
      boolean needsPolicy,
      Function<CaseHandoverPolicyCacheService.CurrentPolicy, CaseHandoverStatus> effect) {
    return new PreparedAction(
        PolicyStamp.capture(session, request),
        needsPolicy ? policyTenant(session) : null,
        session.getAgencyId(),
        AskerNotificationChannelPolicy.conversationType(session),
        session.getCaseSharingModel(),
        needsPolicy,
        null,
        effect);
  }

  private record PreparedAction(
      PolicyStamp stamp,
      Long tenantId,
      Long agencyId,
      ConversationType conversationType,
      CaseSharingModel caseSharingModel,
      boolean needsPolicy,
      CaseHandoverStatus terminal,
      Function<CaseHandoverPolicyCacheService.CurrentPolicy, CaseHandoverStatus> effect) {}

  // Compare authority/ownership and the pending grant, not unrelated message/read row versions.
  private record PolicyStamp(
      Long tenantId,
      String ownerId,
      long ownershipRevision,
      String userId,
      Long userTenantId,
      RequestStamp request) {
    static PolicyStamp capture(Session session, CaseHandoverRequest request) {
      return new PolicyStamp(
          session.getTenantId(),
          session.getConsultant() == null ? null : session.getConsultant().getId(),
          session.getOwnershipRevision(),
          session.getUser() == null ? null : session.getUser().getUserId(),
          session.getUser() == null ? null : session.getUser().getTenantId(),
          request == null ? null : RequestStamp.capture(request));
    }
  }

  private record RequestStamp(
      Long id,
      Long tenantId,
      Status status,
      String reasonCode,
      String recipientId,
      String initiatorId,
      String previousOwnerId,
      Long expectedRevision,
      Direction direction,
      AccessType accessType,
      CaseHandoverConsentMode consent,
      Integer duration,
      LocalDateTime expiresAt,
      LocalDateTime extendedAt) {
    static RequestStamp capture(CaseHandoverRequest request) {
      return new RequestStamp(
          request.getId(),
          request.getTenantId(),
          request.getStatus(),
          request.getReasonCode(),
          request.getRequesterConsultant() == null
              ? null
              : request.getRequesterConsultant().getId(),
          request.getInitiatorConsultant() == null
              ? null
              : request.getInitiatorConsultant().getId(),
          request.getPreviousConsultant() == null ? null : request.getPreviousConsultant().getId(),
          request.getExpectedOwnershipRevision(),
          request.getDirection(),
          request.getAccessType(),
          request.getClientConsent(),
          request.getMaxAccessDurationMinutes(),
          request.getExpiresAt(),
          request.getExtendedAt());
    }
  }

  private CaseHandoverReason toReason(CaseHandoverReasonPolicy policy) {
    CaseHandoverConsentMode consent =
        policy.getClientConsent() != null
            ? policy.getClientConsent()
            : (Boolean.TRUE.equals(policy.getClientConsentRequired())
                ? CaseHandoverConsentMode.OPT_IN
                : CaseHandoverConsentMode.NONE);
    String code = CaseHandoverReasonCodes.canonical(policy.getCode());
    return CaseHandoverReason.builder()
        .code(code)
        .label(policy.getLabel())
        .explanationLevel(EXPLANATION_OFF)
        .clientConsent(consent)
        .clientConsentRequired(consent == CaseHandoverConsentMode.OPT_IN)
        .accessAllowed(!Boolean.FALSE.equals(policy.getAccessAllowed()))
        .enabled(Boolean.TRUE.equals(policy.getEnabled()))
        .displayOrder(policy.getDisplayOrder())
        .policyAuthority(policy.getPolicyAuthority())
        .clientNotificationTemplates(
            clientTemplates(
                CaseHandoverReasonCodes.canonical(policy.getCode()),
                policy.getClientNotificationTemplates()))
        .maxAccessDurationMinutes(
            ADVICE_NEEDED.equals(code)
                ? Optional.ofNullable(policy.getMaxAccessDurationMinutes())
                    .orElse(DEFAULT_ADVICE_ACCESS_DURATION_MINUTES)
                : null)
        .build();
  }

  private CaseHandoverReason toReason(
      de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverReasonPolicy
          policy,
      String language) {
    String code =
        CaseHandoverReasonCodes.canonical(
            policy.getCode() == null ? null : policy.getCode().getValue());
    Map<String, String> labels = valueOf(policy.getLabels());
    Set<String> approvalRoles = approvalRolesOf(policy.getApprovalRoles());
    validateSupportedApprovalRoles(approvalRoles);
    CaseHandoverConsentMode clientConsent = clientConsent(policy, approvalRoles);
    Integer duration =
        ADVICE_NEEDED.equals(code) && policy.getMaxAccessDurationMinutes() != null
            ? validateMaxAccessDuration(code, policy.getMaxAccessDurationMinutes().getValue())
            : null;
    String clientConsentMode =
        policy.getClientConsent() != null && policy.getClientConsent().getMode() != null
            ? policy.getClientConsent().getMode().getValue()
            : policy.getClientConsentRequired() != null
                    && policy.getClientConsentRequired().getMode() != null
                ? policy.getClientConsentRequired().getMode().getValue()
                : null;
    return CaseHandoverReason.builder()
        .code(code)
        .label(localizedValue(labels, language, code))
        .clientConsent(clientConsent)
        .clientConsentMode(clientConsentMode)
        .clientConsentRequired(clientConsent == CaseHandoverConsentMode.OPT_IN)
        .accessAllowed(booleanValue(policy.getAccessAllowed(), false))
        .enabled(booleanValue(policy.getEnabled(), false))
        .displayOrder(displayOrder(code))
        .policyAuthority(TENANT_POLICY_AUTHORITY)
        .approvalRoles(approvalRoles)
        .clientNotificationTemplates(
            clientTemplates(code, valueOf(policy.getClientNotificationTemplates())))
        .maxAccessDurationMinutes(duration)
        .explanationLevel(
            policy.getExplanationLevel() == null || policy.getExplanationLevel().getValue() == null
                ? EXPLANATION_OFF
                : policy.getExplanationLevel().getValue().getValue())
        .build();
  }

  private Map<String, String> clientTemplates(String code, Map<String, String> templates) {
    if (!ADVICE_NEEDED.equals(code) || templates == null || templates.isEmpty()) return templates;
    var result = new LinkedHashMap<>(templates);
    ORIGINAL_ADVICE_TEMPLATES.forEach(
        (language, original) ->
            result.replace(language, original, DEFAULT_ADVICE_TEMPLATES.get(language)));
    return Map.copyOf(result);
  }

  private boolean booleanValue(
      de.caritas.cob.userservice.tenantadminservice.generated.web.model.BooleanPermissionPolicy
          policy,
      boolean fallback) {
    return policy == null || policy.getValue() == null ? fallback : policy.getValue();
  }

  private CaseHandoverConsentMode clientConsent(
      de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverReasonPolicy
          policy,
      Set<String> approvalRoles) {
    if (policy.getClientConsent() != null && policy.getClientConsent().getValue() != null) {
      if (Boolean.TRUE.equals(policy.getClientConsent().getSilent()))
        return CaseHandoverConsentMode.SILENT;
      return CaseHandoverConsentMode.valueOf(policy.getClientConsent().getValue().getValue());
    }
    return booleanValue(policy.getClientConsentRequired(), false)
            || approvalRoles.contains("CLIENT")
        ? CaseHandoverConsentMode.OPT_IN
        : CaseHandoverConsentMode.NONE;
  }

  private static Set<String> approvalRolesOf(StringListPermissionPolicy roles) {
    return roles == null || roles.getValue() == null ? Set.of() : Set.copyOf(roles.getValue());
  }

  private void validateSupportedApprovalRoles(Set<String> approvalRoles) {
    var unsupported =
        approvalRoles.stream().filter(role -> !"CLIENT".equals(role)).sorted().toList();
    if (!unsupported.isEmpty()) {
      throw new ServiceUnavailableException(
          "Tenant Case Handover policy requires unsupported approval roles");
    }
  }

  private Map<String, String> valueOf(
      de.caritas.cob.userservice.tenantadminservice.generated.web.model
              .MultilingualTextPermissionPolicy
          policy) {
    return policy == null || policy.getValue() == null ? Map.of() : Map.copyOf(policy.getValue());
  }

  private String localizedValue(Map<String, String> values, String language, String fallback) {
    if (values.isEmpty()) {
      return fallback;
    }
    return values.getOrDefault(
        language,
        values.getOrDefault("de", values.getOrDefault("en", values.values().iterator().next())));
  }

  private int displayOrder(String code) {
    return switch (code) {
      case ADVICE_NEEDED -> 10;
      case CaseHandoverReasonCodes.PLANNED_ABSENCE -> 20;
      case "OTHER_EMERGENCY" -> 30;
      case CaseHandoverReasonCodes.UNPLANNED_ABSENCE -> 40;
      case CaseHandoverReasonCodes.ASSIGNMENT_ENDED -> 50;
      default -> 100;
    };
  }

  private String normalizeExplanation(String explanation) {
    String normalized = explanation == null ? "" : explanation.trim();
    if (normalized.isEmpty()) {
      throw new BadRequestException("Explanation is required");
    }
    return normalized;
  }

  private String normalizeOptionalExplanation(String explanation) {
    return explanation == null ? "" : explanation.trim();
  }

  static String explanationLevel(CaseHandoverReason reason) {
    String level = reason == null ? null : reason.getExplanationLevel();
    return EXPLANATION_REQUIRED.equals(level) || EXPLANATION_OPTIONAL.equals(level)
        ? level
        : EXPLANATION_OFF;
  }

  /**
   * The explanation stored for {@code reason} (FE#2040): REQUIRED refuses a blank text, OPTIONAL
   * keeps what was typed, OFF stores nothing even when a text was sent.
   */
  private String explanationFor(CaseHandoverReason reason, String explanation) {
    return switch (explanationLevel(reason)) {
      case EXPLANATION_REQUIRED -> normalizeExplanation(explanation);
      case EXPLANATION_OPTIONAL -> normalizeOptionalExplanation(explanation);
      default -> "";
    };
  }

  private void applyExplanationLevel(
      de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverReasonPolicy
          policy,
      String requestedLevel) {
    if (requestedLevel == null) {
      return;
    }
    de.caritas.cob.userservice.tenantadminservice.generated.web.model.CaseHandoverExplanationLevel
        value;
    try {
      value =
          de.caritas.cob.userservice.tenantadminservice.generated.web.model
              .CaseHandoverExplanationLevel.fromValue(requestedLevel);
    } catch (IllegalArgumentException exception) {
      throw new BadRequestException("Unknown explanation level");
    }
    var current = policy.getExplanationLevel();
    if (current == null || current.getValue() != value) {
      policy.setExplanationLevel(
          new ExplanationLevelPermissionPolicy(false)
              .mode(
                  current == null
                      ? PermissionPolicyMode.SUGGESTED
                      : editableMode(current.getMode(), current.getInherited()))
              .value(value));
    }
  }

  private boolean isAccessAllowed(CaseHandoverReason reason) {
    return !Boolean.FALSE.equals(reason.getAccessAllowed());
  }

  private CaseHandoverConsentMode effectiveClientConsent(
      Session session, CaseHandoverReason reason) {
    return session.isAlwaysAskBeforeAdditionalAccess()
            && AskerNotificationChannelPolicy.conversationType(session)
                == ConversationType.AGENCY_COUNSELLING
        ? CaseHandoverConsentMode.OPT_IN
        : effectiveClientConsent(reason);
  }

  private CaseHandoverConsentMode effectiveClientConsent(CaseHandoverReason reason) {
    if (reason.getClientConsent() != null) {
      return reason.getClientConsent();
    }
    return reason.isClientConsentRequired()
        ? CaseHandoverConsentMode.OPT_IN
        : CaseHandoverConsentMode.NONE;
  }

  private AccessType accessType(String reasonCode) {
    return ADVICE_NEEDED.equals(CaseHandoverReasonCodes.canonical(reasonCode))
        ? AccessType.CO_ACCESS
        : AccessType.TAKEOVER;
  }

  private AccessType effectiveAccessType(CaseHandoverRequest request) {
    return effectiveAccessType(request.getAccessType(), request.getReasonCode());
  }

  private AccessType effectiveAccessType(AccessType recordedType, String reasonCode) {
    return recordedType != null ? recordedType : accessType(reasonCode);
  }

  private Integer maxAccessDurationMinutes(CaseHandoverReason reason) {
    if (!ADVICE_NEEDED.equals(reason.getCode())) {
      return null;
    }
    return reason.getMaxAccessDurationMinutes() != null
        ? reason.getMaxAccessDurationMinutes()
        : DEFAULT_ADVICE_ACCESS_DURATION_MINUTES;
  }

  private LocalDateTime expiresAt(
      CaseHandoverReason reason, Status status, LocalDateTime grantedAt) {
    return hasGrantedAccess(status) && accessType(reason.getCode()) == AccessType.CO_ACCESS
        ? grantedAt.plusMinutes(maxAccessDurationMinutes(reason))
        : null;
  }

  private boolean hasGrantedAccess(Status status) {
    return status == Status.GRANTED || status == Status.GRANTED_PENDING_CLIENT_OPTOUT;
  }

  private Integer validateMaxAccessDuration(String reasonCode, Integer durationMinutes) {
    if (!ADVICE_NEEDED.equals(CaseHandoverReasonCodes.canonical(reasonCode))) {
      return null;
    }
    int duration =
        durationMinutes == null ? DEFAULT_ADVICE_ACCESS_DURATION_MINUTES : durationMinutes;
    if (duration < 15 || duration % 15 != 0) {
      throw new BadRequestException(
          "Advice Needed access duration must be at least 15 minutes in 15-minute steps");
    }
    return duration;
  }

  /** Whether this counsellor holds a live co-access grant on this session right now. */
  public boolean hasActiveCoAccess(Long sessionId, String consultantId) {
    return caseHandoverRequestRepository
        .findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(sessionId, consultantId)
        .stream()
        .anyMatch(this::isActiveCoAccess);
  }

  /** Whether any counsellor holds a live co-access grant on this session right now (FE#2500). */
  public boolean hasAnyActiveCoAccess(Long sessionId) {
    return caseHandoverRequestRepository.findBySessionId(sessionId).stream()
        .anyMatch(this::isActiveCoAccess);
  }

  /** The sessions on which this counsellor holds a live co-access grant right now. */
  public Set<Long> sessionIdsWithActiveCoAccess(String consultantId) {
    return caseHandoverRequestRepository
        .findLiveCoAccessCandidates(
            consultantId,
            List.of(Status.GRANTED, Status.GRANTED_PENDING_CLIENT_OPTOUT),
            AccessType.CO_ACCESS,
            LocalDateTime.now(clock))
        .stream()
        .filter(this::isActiveCoAccess)
        .map(request -> request.getSession().getId())
        .collect(Collectors.toSet());
  }

  private boolean isActiveCoAccess(CaseHandoverRequest request) {
    return effectiveAccessType(request) == AccessType.CO_ACCESS && canViewContent(request);
  }

  private boolean isExpired(CaseHandoverRequest request) {
    return isExpired(
        request.getStatus(),
        effectiveAccessType(request),
        request.getExpiresAt(),
        LocalDateTime.now(clock));
  }

  private boolean isExpired(
      Status status, AccessType accessType, LocalDateTime expiresAt, LocalDateTime now) {
    return hasGrantedAccess(status)
        && accessType == AccessType.CO_ACCESS
        && expiresAt != null
        && !expiresAt.isAfter(now);
  }

  /**
   * Scheduler entrypoint must be {@code void}; the shared scheduler logging advice returns void.
   */
  @Scheduled(
      fixedDelayString = "${case.handover.co-access-sweep-delay-ms:60000}",
      initialDelayString = "${case.handover.co-access-sweep-initial-delay-ms:60000}")
  public void expireCoAccessSchedule() {
    if (!scheduledTaskClaimService.tryClaim(CO_ACCESS_EXPIRY_TASK, coAccessClaimDuration)) {
      return;
    }
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
    try {
      expireCoAccess();
    } finally {
      TenantContext.clear();
    }
  }

  /** Exact persisted expiry sweep; API reads also close the curtain at {@code expiresAt}. */
  public int expireCoAccess() {
    LocalDateTime now = LocalDateTime.now(clock);
    List<CaseHandoverRequest> expired =
        inNewTransaction(
            () -> {
              List<CaseHandoverRequest> due = new ArrayList<>();
              due.addAll(
                  caseHandoverRequestRepository.findByStatusAndAccessTypeAndExpiresAtLessThanEqual(
                      Status.GRANTED, AccessType.CO_ACCESS, now));
              due.addAll(
                  caseHandoverRequestRepository.findByStatusAndAccessTypeAndExpiresAtLessThanEqual(
                      Status.GRANTED_PENDING_CLIENT_OPTOUT, AccessType.CO_ACCESS, now));
              return due;
            });
    int revoked = 0;
    for (CaseHandoverRequest request : expired) {
      if (!removeCoAccessRequesterFromMatrixRoom(request)) {
        log.warn(
            "Could not remove Case Handover requester for request {}; retrying on the next expiry sweep",
            request.getId());
        continue;
      }
      boolean persisted =
          inNewTransaction(
              () -> {
                var current = caseHandoverRequestRepository.findByIdForUpdate(request.getId());
                if (current.isEmpty() || !isDueForExpiry(current.get(), now)) {
                  return false;
                }
                current.get().setStatus(Status.EXPIRED);
                current.get().setAuditOutcome(OUTCOME_ACCESS_EXPIRED);
                current.get().setResolvedAt(now);
                caseHandoverRequestRepository.save(current.get());
                return true;
              });
      if (persisted) {
        revoked++;
      }
    }
    return revoked;
  }

  private <T> T inNewTransaction(java.util.function.Supplier<T> action) {
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return transaction.execute(status -> action.get());
  }

  private boolean isDueForExpiry(CaseHandoverRequest request, LocalDateTime now) {
    return hasGrantedAccess(request.getStatus())
        && effectiveAccessType(request) == AccessType.CO_ACCESS
        && request.getExpiresAt() != null
        && !request.getExpiresAt().isAfter(now);
  }

  private CaseHandoverStatus denyRequest(
      Session session,
      Consultant requester,
      CaseHandoverReason reason,
      String explanation,
      String auditOutcome,
      LocalDateTime now,
      Long expectedOwnershipRevision,
      UUID operationId) {
    CaseHandoverRequest request =
        CaseHandoverRequest.builder()
            .session(session)
            .requesterConsultant(requester)
            .initiatorConsultant(requester)
            .previousConsultant(session.getConsultant())
            .direction(Direction.PULL)
            .expectedOwnershipRevision(expectedOwnershipRevision)
            .operationId(operationId)
            .reasonCode(reason.getCode())
            .reasonLabel(reason.getLabel())
            .explanation(explanation)
            .explanationLevel(explanationLevel(reason))
            .status(Status.DENIED)
            .clientConsent(effectiveClientConsent(reason))
            .clientConsentRequired(reason.isClientConsentRequired())
            .policyAuthority(reason.getPolicyAuthority())
            .auditOutcome(auditOutcome)
            .createdAt(now)
            .resolvedAt(now)
            .tenantId(session.getTenantId())
            .build();

    return toStatus(caseHandoverRequestRepository.save(request));
  }

  private CaseHandoverStatus toStatus(CaseHandoverRequest request) {
    boolean expired = isExpired(request);
    AccessType accessType = effectiveAccessType(request);
    return CaseHandoverStatus.builder()
        .requestId(request.getId())
        .sessionId(request.getSession().getId())
        .status(expired ? Status.EXPIRED.name() : request.getStatus().name())
        .canViewContent(canViewContent(request))
        .direction(request.getDirection() == null ? null : request.getDirection().name())
        .initiatorConsultantId(
            request.getInitiatorConsultant() == null
                ? null
                : request.getInitiatorConsultant().getId())
        .recipientConsultantId(
            request.getRequesterConsultant() == null
                ? null
                : request.getRequesterConsultant().getId())
        .recipientDecisionAt(request.getRecipientDecisionAt())
        .expectedOwnershipRevision(request.getExpectedOwnershipRevision())
        .ownershipRevision(request.getSession().getOwnershipRevision())
        .operationId(request.getOperationId())
        .reasonCode(request.getReasonCode())
        .reasonLabel(reasonLabelOf(request))
        .clientConsent(
            request.getClientConsent() != null
                ? request.getClientConsent()
                : (Boolean.TRUE.equals(request.getClientConsentRequired())
                    ? CaseHandoverConsentMode.OPT_IN
                    : CaseHandoverConsentMode.NONE))
        .clientConsentRequired(Boolean.TRUE.equals(request.getClientConsentRequired()))
        .policyAuthority(request.getPolicyAuthority())
        .auditOutcome(request.getAuditOutcome())
        .createdAt(request.getCreatedAt())
        .resolvedAt(request.getResolvedAt())
        .accessType(accessType.name())
        .expiresAt(request.getExpiresAt())
        .canExtend(isExtendable(request))
        .build();
  }

  private String reasonLabelOf(CaseHandoverRequest request) {
    return CaseHandoverReasonCodes.displayLabel(request.getReasonCode(), request.getReasonLabel());
  }

  private CaseHandoverStatus toClientStatus(CaseHandoverRequest request) {
    AccessType accessType = effectiveAccessType(request);
    boolean expired = isExpired(request);
    return CaseHandoverStatus.builder()
        .requestId(request.getId())
        .sessionId(request.getSession().getId())
        .status(expired ? Status.EXPIRED.name() : request.getStatus().name())
        .canViewContent(request.getStatus() == Status.GRANTED && canViewContent(request))
        .clientConsent(
            request.getClientConsent() != null
                ? request.getClientConsent()
                : (Boolean.TRUE.equals(request.getClientConsentRequired())
                    ? CaseHandoverConsentMode.OPT_IN
                    : CaseHandoverConsentMode.NONE))
        .ownershipRevision(request.getSession().getOwnershipRevision())
        .clientConsentRequired(Boolean.TRUE.equals(request.getClientConsentRequired()))
        .auditOutcome(request.getAuditOutcome())
        .createdAt(request.getCreatedAt())
        .resolvedAt(request.getResolvedAt())
        .accessType(accessType.name())
        .expiresAt(request.getExpiresAt())
        .build();
  }

  private boolean canViewContent(CaseHandoverRequest request) {
    return hasGrantedAccess(request.getStatus())
        && !isExpired(request)
        && (effectiveAccessType(request) == AccessType.CO_ACCESS
            || (request.getSession().getConsultant() != null
                && request.getRequesterConsultant() != null
                && Objects.equals(
                    request.getSession().getConsultant().getId(),
                    request.getRequesterConsultant().getId())));
  }

  private void notifyRecipientOffer(CaseHandoverRequest request) {
    Consultant recipient = request.getRequesterConsultant();
    Session session = request.getSession();
    if (recipient == null || recipient.getId() == null) {
      return;
    }
    Runnable notification =
        () ->
            eventNotificationService.createEventOnce(
                "case-handover-offer:" + request.getId(),
                recipient.getId(),
                "case.handover.offer.received",
                EventNotificationService.CATEGORY_SYSTEM,
                "Case handover offer",
                String.format("A colleague offered you case #%s", session.getId()),
                eventNotificationService.buildCaseHandoverOfferParams(
                    session,
                    resolveConsultantName(request.getInitiatorConsultant()),
                    request.getId()),
                "/sessions/consultant/sessionView/session/"
                    + session.getId()
                    + "?caseHandoverRequestId="
                    + request.getId(),
                session.getId(),
                session.getTenantId());
    runAfterCommit(notification);
  }

  /** The offering counsellor's own record that the offer went out. */
  private void notifyOfferSent(CaseHandoverRequest request) {
    publishOfferTimelineEvent(
        "case-handover-offer-sent:" + request.getId(),
        request.getInitiatorConsultant(),
        "case.handover.offer.sent",
        "Case handover offer sent",
        String.format(
            "You offered case #%s to %s",
            request.getSession().getId(), resolveConsultantName(request.getRequesterConsultant())),
        request);
  }

  private void notifyOfferDeclined(CaseHandoverRequest request) {
    publishOfferTimelineEvent(
        "case-handover-offer-declined:" + request.getId(),
        request.getInitiatorConsultant(),
        "case.handover.offer.declined",
        "Case handover offer declined",
        String.format(
            "%s declined your offer for case #%s",
            resolveConsultantName(request.getRequesterConsultant()), request.getSession().getId()),
        request);
  }

  /** Both counsellors learn that the offer is off; the recipient's open offer card goes stale. */
  private void notifyOfferWithdrawn(CaseHandoverRequest request) {
    Session session = request.getSession();
    publishOfferTimelineEvent(
        "case-handover-offer-withdrawn:" + request.getId() + ":recipient",
        request.getRequesterConsultant(),
        "case.handover.offer.withdrawn",
        "Case handover offer withdrawn",
        String.format(
            "%s withdrew the offer for case #%s",
            resolveConsultantName(request.getInitiatorConsultant()), session.getId()),
        request);
    publishOfferTimelineEvent(
        "case-handover-offer-withdrawn:" + request.getId() + ":requester",
        request.getInitiatorConsultant(),
        "case.handover.offer.withdrawn",
        "Case handover offer withdrawn",
        String.format("You withdrew your offer for case #%s", session.getId()),
        request);
  }

  private void publishOfferTimelineEvent(
      String deduplicationKey,
      Consultant recipient,
      String eventType,
      String title,
      String text,
      CaseHandoverRequest request) {
    if (recipient == null || recipient.getId() == null) {
      return;
    }
    Session session = request.getSession();
    runAfterCommit(
        () ->
            eventNotificationService.createEventOnce(
                deduplicationKey,
                recipient.getId(),
                eventType,
                EventNotificationService.CATEGORY_SYSTEM,
                title,
                text,
                eventNotificationService.buildCaseHandoverOfferParams(
                    session,
                    resolveConsultantName(request.getInitiatorConsultant()),
                    request.getId()),
                "/sessions/consultant/sessionView/session/"
                    + session.getId()
                    + "?caseHandoverRequestId="
                    + request.getId(),
                session.getId(),
                session.getTenantId()));
  }

  /**
   * Runs a notification after the caller's commit. Each action is isolated: one failing
   * notification must not stop the ones registered after it, since a retry of the already settled
   * request notifies nobody again.
   */
  private void runAfterCommit(Runnable action) {
    Runnable isolated =
        () -> {
          try {
            action.run();
          } catch (RuntimeException notificationFailure) {
            log.warn("Case handover after-commit notification failed", notificationFailure);
          }
        };
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      isolated.run();
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            isolated.run();
          }
        });
  }

  private void notifyClientGranted(CaseHandoverRequest request, CaseHandoverReason reason) {
    if (request.getClientConsent() == CaseHandoverConsentMode.SILENT) return;
    caseHandoverEmailNotification.clientInformed(request);
    Session session = request.getSession();
    Consultant requester = request.getRequesterConsultant();
    // FE#2934: what the advice seeker reads names the counsellor by public display name, or by a
    // neutral phrase, never by login. Staff events use requesterName.
    String clientName = consultantDisplayNameResolver.resolveClientDisplayName(requester);
    ClientHandoverCopy clientCopy = resolveClientHandoverCopy(session);
    boolean coAccess = effectiveAccessType(request) == AccessType.CO_ACCESS;
    boolean handBack = !coAccess && ownedTheCaseBefore(session, requester, request);
    String clientDescription;
    if (handBack) {
      clientDescription = handBackDescription(clientName, session);
    } else {
      clientDescription =
          resolveTenantClientTemplate(request, reason)
              .map(template -> renderClientTemplate(template, clientName, request, session))
              .orElseGet(
                  () ->
                      coAccess
                          ? renderAdvisor(
                                  DEFAULT_CLIENT_NOTIFICATION_TEMPLATES
                                      .get(ADVICE_NEEDED)
                                      .getOrDefault(
                                          resolveSessionLanguage(session),
                                          DEFAULT_CLIENT_NOTIFICATION_TEMPLATES
                                              .get(ADVICE_NEEDED)
                                              .get("de")),
                                  clientName,
                                  session)
                              .replace(
                                  "{{duration}}",
                                  formatDuration(
                                      request.getMaxAccessDurationMinutes(),
                                      resolveSessionLanguage(session)))
                          : renderClientCopy(clientCopy.grantedDescription(), clientName, session));
    }
    notifyClientOwnerChanged(
        session,
        clientName,
        handBack,
        clientDescription,
        new MatrixSessionSystemMessageService.GrantedAccessMetadata(
            request.getId(), request.getClientConsent(), effectiveAccessType(request)),
        // A takeover raises the new owner's room power level only after the commit; the card is
        // posted as that owner, so it has to follow the raise (registration order) or Matrix
        // answers 403 and the advice seeker is never told (ORISO-Frontend#2934).
        !coAccess);
  }

  private void notifyGranted(CaseHandoverRequest request, CaseHandoverReason reason) {
    caseHandoverEmailNotification.ownershipGranted(request);
    notifyClientGranted(request, reason);
    Session session = request.getSession();
    Consultant requester = request.getRequesterConsultant();
    String requesterName = resolveConsultantName(requester);
    boolean coAccess = effectiveAccessType(request) == AccessType.CO_ACCESS;
    // #1010 task 1a: the explanation is counsellor-written free text that can reference case
    // content. It is no longer copied into the notification, which kept it in plaintext for good;
    // the handover-request API serves it on demand instead.
    String params =
        eventNotificationService.buildCaseHandoverParams(
            session, requesterName, request.getReasonCode(), reasonLabelOf(request), null);

    if (requester != null && requester.getId() != null) {
      eventNotificationService.createEvent(
          requester.getId(),
          "case.handover.granted",
          EventNotificationService.CATEGORY_SYSTEM,
          "Case handover completed",
          String.format(
              "You took over case #%s. Reason: %s", session.getId(), request.getReasonLabel()),
          params,
          buildConsultantSessionActionPath(session),
          session.getId(),
          session.getTenantId());
    }

    Consultant previousConsultant = request.getPreviousConsultant();
    if (previousConsultant != null && previousConsultant.getId() != null) {
      eventNotificationService.createEvent(
          previousConsultant.getId(),
          "case.handover.granted",
          EventNotificationService.CATEGORY_SYSTEM,
          coAccess ? "Time-limited case review granted" : "Case handover completed",
          coAccess
              ? String.format(
                  "%s may read case #%s for %d minutes. Reason: %s",
                  requesterName,
                  session.getId(),
                  request.getMaxAccessDurationMinutes(),
                  reasonLabelOf(request))
              : String.format(
                  "%s took over case #%s. Reason: %s",
                  requesterName, session.getId(), reasonLabelOf(request)),
          params,
          buildConsultantSessionActionPath(session),
          session.getId(),
          session.getTenantId());
    }
  }

  /**
   * ORISO-Frontend#2934: a direct reassign of a case that already had a counsellor tells the advice
   * seeker the same way a takeover does. There is no handover request, so no consent mode and no
   * e-mail. Never fails the reassignment, which has already been saved.
   */
  public void notifyClientOfReassignment(Session session, Consultant newOwner) {
    try {
      notifyClientOwnerChangedWithoutRequest(
          session, newOwner, ownedTheCaseBefore(session, newOwner, null));
    } catch (RuntimeException notificationFailure) {
      log.warn(
          "Advice seeker of session {} could not be told about the reassignment: {}",
          session.getId(),
          notificationFailure.getMessage());
    }
  }

  /**
   * ORISO-Frontend#2934: the advice seeker learns of an owner change that did not come from a grant
   * (reclaim, direct reassign) through the same card and event as a takeover, or through the
   * hand-back card when the case goes back to a counsellor who had it before (a reclaim always
   * does). The card carries no handover metadata, since no request is being granted here.
   */
  private void notifyClientOwnerChangedWithoutRequest(
      Session session, Consultant newOwner, boolean handBack) {
    String clientName = consultantDisplayNameResolver.resolveClientDisplayName(newOwner);
    notifyClientOwnerChanged(
        session,
        clientName,
        handBack,
        handBack
            ? handBackDescription(clientName, session)
            : renderClientCopy(
                resolveClientHandoverCopy(session).grantedDescription(), clientName, session),
        new MatrixSessionSystemMessageService.GrantedAccessMetadata(
            null, null, AccessType.TAKEOVER),
        true);
  }

  /**
   * ORISO-Frontend#2934: what the advice seeker is told whenever the case owner changes: the
   * designed chat card, posted as the new owner, and the in-app event. {@code chatAfterCommit}
   * posts the card only once the owner change is committed, so a rolled-back change leaves no card;
   * the event is a row in the same transaction and rolls back with it.
   */
  private void notifyClientOwnerChanged(
      Session session,
      String clientName,
      boolean handBack,
      String clientDescription,
      MatrixSessionSystemMessageService.GrantedAccessMetadata metadata,
      boolean chatAfterCommit) {
    Runnable card =
        () ->
            postGrantedChatSystemMessage(
                session, clientName, clientDescription, metadata, handBack);
    if (chatAfterCommit) {
      runAfterCommit(card);
    } else {
      card.run();
    }
    if (session.getUser() == null || session.getUser().getUserId() == null) {
      return;
    }
    boolean coAccess = metadata.accessType() == AccessType.CO_ACCESS;
    // No name means no name: the client has its own neutral wording for an empty requesterName.
    String clientParams =
        handBack
            ? eventNotificationService.buildCaseHandBackParams(session, clientName)
            : eventNotificationService.buildCaseHandoverParams(
                session, clientName, null, null, null, null, metadata.accessType().name());
    eventNotificationService.createEvent(
        session.getUser().getUserId(),
        "case.handover.granted",
        EventNotificationService.CATEGORY_SYSTEM,
        coAccess
            ? "Time-limited case review granted"
            : handBack ? "Your counsellor is back" : "New counsellor took over your case",
        clientDescription,
        clientParams,
        buildAskerSessionActionPath(session),
        session.getId(),
        session.getTenantId());
  }

  /**
   * Posts the designed in-chat system notification ("new counsellor took over your case") into the
   * session's Matrix room. Emission failures must never fail the handover itself.
   */
  private void postGrantedChatSystemMessage(
      Session session,
      String clientName,
      String description,
      MatrixSessionSystemMessageService.GrantedAccessMetadata metadata,
      boolean handBack) {
    try {
      if (handBack) {
        matrixSessionSystemMessageService.postCaseHandBackMessage(
            session, clientName, description, metadata);
      } else {
        matrixSessionSystemMessageService.postCaseHandoverGrantedMessage(
            session, clientName, description, metadata);
      }
    } catch (RuntimeException exception) {
      log.warn(
          "Case-handover system message for session {} could not be posted: {}",
          session.getId(),
          exception.getMessage());
    }
  }

  /**
   * FE#2934: fills {{newAdvisor}} in client-facing text with the counsellor's public display name.
   * Without one it never falls back to the login: it says "Eine andere Beratungsperson", lower-case
   * inside a sentence. "Another" on purpose: in a consent prompt or a co-access notice the
   * colleague is not the advice seeker's own counsellor, and after a takeover it is a different
   * person.
   */
  private String renderAdvisor(String template, String clientName, Session session) {
    if (template == null) {
      return null;
    }
    if (clientName != null) {
      return template.replace(ADVISOR_PLACEHOLDER, clientName);
    }
    String label =
        NEUTRAL_ADVISOR_LABEL.getOrDefault(
            resolveSessionLanguage(session), NEUTRAL_ADVISOR_LABEL.get("de"));
    var rendered = new StringBuilder();
    int from = 0;
    int at;
    while ((at = template.indexOf(ADVISOR_PLACEHOLDER, from)) >= 0) {
      rendered.append(template, from, at);
      rendered.append(startsSentence(template, at) ? label : lowerFirst(label));
      from = at + ADVISOR_PLACEHOLDER.length();
    }
    return rendered.append(template.substring(from)).toString();
  }

  private static boolean startsSentence(String text, int index) {
    for (int i = index - 1; i >= 0; i--) {
      char previous = text.charAt(i);
      if (!Character.isWhitespace(previous)) {
        return previous == '.' || previous == '!' || previous == '?' || previous == ':';
      }
    }
    return true;
  }

  private static String lowerFirst(String value) {
    return value.isEmpty()
        ? value
        : value.substring(0, 1).toLowerCase(Locale.ROOT) + value.substring(1);
  }

  /** Product owner, 11 Dec: "Ihre Beratungsperson {Name} ist wieder für Sie da." */
  private String handBackDescription(String clientName, Session session) {
    String[] copy =
        HAND_BACK_COPY.getOrDefault(resolveSessionLanguage(session), HAND_BACK_COPY.get("de"));
    return clientName == null ? copy[1] : copy[0].replace("{{advisor}}", clientName);
  }

  /**
   * Whether {@code consultant} owned this case before. Every handover request records the owner at
   * the time it was made (previous consultant), and a takeover that took effect made its requester
   * the owner. {@code current} is the request being granted right now and is not evidence. Direct
   * reassignments and requests removed by the retention job leave no trace; those changes read as a
   * takeover. Never fails the caller: a lookup error reads as "not before".
   */
  private boolean ownedTheCaseBefore(
      Session session, Consultant consultant, CaseHandoverRequest current) {
    if (session == null || session.getId() == null || consultant == null) {
      return false;
    }
    String consultantId = consultant.getId();
    if (isBlank(consultantId)) {
      return false;
    }
    Long currentId = current == null ? null : current.getId();
    // Its own short read-only transaction: a failed query marks the transaction it runs in
    // rollback-only, and inside the grant's transaction that would undo a valid grant at commit
    // although the failure is caught here. Only committed history counts, which is all it needs.
    var lookup = new TransactionTemplate(transactionManager);
    lookup.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    lookup.setReadOnly(true);
    try {
      return Boolean.TRUE.equals(
          lookup.execute(
              status ->
                  caseHandoverRequestRepository.findBySessionId(session.getId()).stream()
                      .filter(request -> request != current)
                      .filter(
                          request ->
                              currentId == null || !Objects.equals(request.getId(), currentId))
                      .anyMatch(
                          request ->
                              isConsultant(request.getPreviousConsultant(), consultantId)
                                  || (EFFECTIVE_TAKEOVER_STATUSES.contains(request.getStatus())
                                      && effectiveAccessType(request) == AccessType.TAKEOVER
                                      && isConsultant(
                                          request.getRequesterConsultant(), consultantId)))));
    } catch (RuntimeException lookupFailure) {
      log.warn(
          "Could not tell whether session {} goes back to a previous owner: {}",
          session.getId(),
          lookupFailure.getMessage());
      return false;
    }
  }

  private static boolean isConsultant(Consultant consultant, String consultantId) {
    return consultant != null && consultantId.equals(consultant.getId());
  }

  private static final Set<Status> EFFECTIVE_TAKEOVER_STATUSES =
      Set.of(Status.GRANTED, Status.GRANTED_PENDING_CLIENT_OPTOUT, Status.RECLAIMED);

  /**
   * Neutral stand-in for a counsellor without a public display name (FE#2934), in the form that
   * starts a sentence; {@link #renderAdvisor} lowers it inside one.
   */
  private static final Map<String, String> NEUTRAL_ADVISOR_LABEL =
      Map.of(
          "de", "Eine andere Beratungsperson",
          "en", "Another counsellor",
          "fr", "Une autre personne consultante",
          "ru", "Другой консультант",
          "tr", "Başka bir danışman",
          "uk", "Інший консультант",
          "ti", "ካልእ ኣማኻሪ");

  /** Hand-back sentence with and without the counsellor's public name, per session language. */
  private static final Map<String, String[]> HAND_BACK_COPY =
      Map.of(
          "de",
          new String[] {
            "Ihre Beratungsperson {{advisor}} ist wieder für Sie da.",
            "Ihre bisherige Beratungsperson ist wieder für Sie da."
          },
          "en",
          new String[] {
            "Your counsellor {{advisor}} is back for you.",
            "Your previous counsellor is back for you."
          },
          "fr",
          new String[] {
            "Votre personne consultante {{advisor}} est de nouveau là pour vous.",
            "Votre précédente personne consultante est de nouveau là pour vous."
          },
          "ru",
          new String[] {
            "Ваш консультант {{advisor}} снова с вами.", "Ваш прежний консультант снова с вами."
          },
          "tr",
          new String[] {
            "Danışmanınız {{advisor}} yeniden sizin için burada.",
            "Önceki danışmanınız yeniden sizin için burada."
          },
          "uk",
          new String[] {
            "Ваш консультант {{advisor}} знову з вами.", "Ваш попередній консультант знову з вами."
          },
          "ti",
          new String[] {"ኣማኻሪኹም {{advisor}} ደጊሙ ምሳኹም ኣሎ።", "ናይ ቀደም ኣማኻሪኹም ደጊሙ ምሳኹም ኣሎ።"});

  private ClientHandoverCopy resolveClientHandoverCopy(Session session) {
    var language = resolveSessionLanguage(session);
    return CLIENT_SAFE_HANDOVER_COPY.getOrDefault(language, CLIENT_SAFE_HANDOVER_COPY.get("de"));
  }

  /** FE#2494 *4: a team takeover asks to take the case over, not for access to it. */
  private ClientHandoverCopy teamTakeoverCopy(Session session, ClientHandoverCopy copy) {
    String[] pending =
        TEAM_TAKEOVER_PENDING_COPY.getOrDefault(
            resolveSessionLanguage(session), TEAM_TAKEOVER_PENDING_COPY.get("de"));
    return new ClientHandoverCopy(
        copy.grantedTitle(),
        copy.grantedDescription(),
        pending[0],
        pending[1],
        copy.optOutTitle(),
        copy.optOutDescription());
  }

  /** Pending-consent title and description of a team takeover, per supported language. */
  private static final Map<String, String[]> TEAM_TAKEOVER_PENDING_COPY =
      Map.of(
          "de",
          new String[] {
            "Neue:r Berater:in möchte Ihren Fall übernehmen",
            "{{newAdvisor}} möchte Ihren Fall übernehmen und Ihre Beratung weiterführen. Ihre Zustimmung ist erforderlich."
          },
          "en",
          new String[] {
            "A new counsellor would like to take over your case",
            "{{newAdvisor}} would like to take over your case and continue your counselling. Your consent is required."
          },
          "fr",
          new String[] {
            "Un nouveau conseiller ou une nouvelle conseillère souhaite reprendre votre dossier",
            "{{newAdvisor}} souhaite reprendre votre dossier et poursuivre votre accompagnement. Votre consentement est requis."
          },
          "ru",
          new String[] {
            "Новый консультант хочет принять ваше дело",
            "{{newAdvisor}} хочет принять ваше дело и продолжить консультирование. Требуется ваше согласие."
          },
          "tr",
          new String[] {
            "Yeni bir danışman vakanızı devralmak istiyor",
            "{{newAdvisor}} vakanızı devralmak ve danışmanlığınıza devam etmek istiyor. Onayınız gerekiyor."
          },
          "uk",
          new String[] {
            "Новий консультант хоче перейняти вашу справу",
            "{{newAdvisor}} хоче перейняти вашу справу й продовжити консультування. Потрібна ваша згода."
          },
          "ti",
          new String[] {
            "ሓድሽ ኣማኻሪ ጉዳይካ ክርከብ ይደሊ", "{{newAdvisor}} ጉዳይካ ተረኪቡ ምኽሪ ክቕጽል ይደሊ። ፍቓድካ የድሊ።"
          });

  private String renderClientCopy(String template, String clientName, Session session) {
    return renderAdvisor(template, clientName, session);
  }

  /**
   * Tenant-configured client notification template for the request's reason, resolved through the
   * same resolved snapshot that authorized this grant. Only a TenantService-resolved policy may
   * override the built-in client-safe copy; the built-in defaults keep the generic wording that the
   * PR #1053 privacy contract asserts. Resolution failures fall back to the built-in copy - a
   * notification must never fail the grant.
   */
  private Optional<String> resolveTenantClientTemplate(
      CaseHandoverRequest request, CaseHandoverReason reason) {
    try {
      Session requestSession = request.getSession();
      if (!TENANT_POLICY_AUTHORITY.equals(reason.getPolicyAuthority())) {
        return Optional.empty();
      }
      Map<String, String> templates = reason.getClientNotificationTemplates();
      if (templates == null || templates.isEmpty()) {
        return Optional.empty();
      }
      String language = resolveSessionLanguage(requestSession);
      String template = templates.get(language);
      if (template == null) {
        template = templates.get("de");
      }
      if (template == null) {
        template = templates.get("en");
      }
      return Optional.ofNullable(template).filter(text -> !text.isBlank());
    } catch (RuntimeException exception) {
      log.warn(
          "Tenant client notification template could not be resolved for request {}; using built-in copy: {}",
          request.getId(),
          exception.getMessage());
      return Optional.empty();
    }
  }

  private String renderClientTemplate(
      String template, String clientName, CaseHandoverRequest request, Session session) {
    return renderAdvisor(template, clientName, session)
        .replace(
            "{{duration}}",
            formatDuration(request.getMaxAccessDurationMinutes(), resolveSessionLanguage(session)));
  }

  private String formatDuration(Integer durationMinutes, String language) {
    int minutes =
        durationMinutes == null ? DEFAULT_ADVICE_ACCESS_DURATION_MINUTES : durationMinutes;
    if (minutes % 60 == 0) {
      int hours = minutes / 60;
      return switch (language) {
        case "de" -> hours + (hours == 1 ? " Stunde" : " Stunden");
        case "fr" -> hours + (hours == 1 ? " heure" : " heures");
        case "ru" -> hours + russianUnitSuffix(hours, " час", " часа", " часов");
        case "tr" -> hours + " saat";
        case "uk" -> hours + ukHourSuffix(hours);
        case "ti" -> hours + (hours == 1 ? " ሰዓት" : " ሰዓታት");
        default -> hours + (hours == 1 ? " hour" : " hours");
      };
    }
    return switch (language) {
      case "de" -> minutes + " Minuten";
      case "fr" -> minutes + (minutes == 1 ? " minute" : " minutes");
      case "ru" -> minutes + russianUnitSuffix(minutes, " минута", " минуты", " минут");
      case "tr" -> minutes + " dakika";
      case "uk" -> minutes + " хвилин";
      case "ti" -> minutes + " ደቓይቕ";
      default -> minutes + " minutes";
    };
  }

  private String russianUnitSuffix(int value, String singular, String paucal, String plural) {
    int mod100 = value % 100;
    int mod10 = value % 10;
    if (mod10 == 1 && mod100 != 11) {
      return singular;
    }
    if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) {
      return paucal;
    }
    return plural;
  }

  private String ukHourSuffix(int hours) {
    int mod100 = hours % 100;
    int mod10 = hours % 10;
    if (mod10 == 1 && mod100 != 11) {
      return " година";
    }
    if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) {
      return " години";
    }
    return " годин";
  }

  private boolean removeCoAccessRequesterFromMatrixRoom(CaseHandoverRequest request) {
    boolean membershipAdded = Boolean.TRUE.equals(request.getMatrixMembershipAdded());
    try {
      Session accessSession = request.getSession();
      Consultant requester = request.getRequesterConsultant();
      if (accessSession == null || isBlank(accessSession.getMatrixRoomId())) {
        return true;
      }
      if (requester == null || isBlank(requester.getMatrixUserId())) {
        return true;
      }
      String roomId = accessSession.getMatrixRoomId();
      String requesterId = requester.getMatrixUserId();
      boolean anotherGrantStillNeedsAccess =
          membershipAdded
              ? transferMembershipOwnershipToAnotherActiveGrant(request)
              : findAnotherActiveGrant(request).isPresent();
      if (anotherGrantStillNeedsAccess) {
        return true;
      }
      Consultant operator = coAccessOperator(request, accessSession, requester);
      if (operator == null || isBlank(operator.getMatrixUserId())) {
        return false;
      }
      String operatorToken =
          matrixSynapseService.loginAsUserAccessToken(operator.getMatrixUserId());
      if (isBlank(operatorToken)) {
        return false;
      }
      // Undo the read-only level first, also for a requester who is removed below: a stale -1
      // would silence them again whenever they rejoin, even as the case owner. FE#2710: a standing
      // silent member of a case that is read-only for colleagues stays a reader, though.
      int restoredLevel =
          !membershipAdded && teamSessionReadOnlyService.keepsReaderLevel(accessSession, requester)
              ? CO_ACCESS_POWER_LEVEL
              : MEMBER_POWER_LEVEL;
      if (!matrixSynapseService.setUserPowerLevel(
          roomId, requesterId, restoredLevel, operatorToken)) {
        return false;
      }
      if (!membershipAdded) {
        return true;
      }
      var membersBefore = matrixSynapseService.getRoomMembers(roomId);
      if (membersBefore.isEmpty()) {
        return false;
      }
      if (!membersBefore.get().contains(requesterId)) {
        return true;
      }
      if (matrixSynapseService.removeUserFromRoom(roomId, requesterId, operatorToken)) {
        return restoreIfAnotherGrantBecameActive(request, roomId, requesterId);
      }
      boolean absent =
          matrixSynapseService
              .getRoomMembers(roomId)
              .map(members -> !members.contains(requesterId))
              .orElse(false);
      return absent && restoreIfAnotherGrantBecameActive(request, roomId, requesterId);
    } catch (RuntimeException exception) {
      log.warn(
          "Could not reconcile Matrix access for Case Handover request {} ({})",
          request.getId(),
          exception.getClass().getSimpleName());
      return false;
    }
  }

  /**
   * The account that undoes a co-access in Matrix: the case's current owner, who holds the room's
   * owner level. FE#2710: after a later takeover the granting counsellor is a reader in a case that
   * is read-only for colleagues, and their token can no longer change levels or remove anyone. The
   * granting counsellor stays the operator only when the case has no other owner (or the requester
   * owns it now), as before.
   */
  private static Consultant coAccessOperator(
      CaseHandoverRequest request, Session accessSession, Consultant requester) {
    Consultant owner = accessSession.getConsultant();
    if (owner != null
        && !isBlank(owner.getMatrixUserId())
        && !owner.getMatrixUserId().equals(requester.getMatrixUserId())) {
      return owner;
    }
    return request.getPreviousConsultant() != null ? request.getPreviousConsultant() : owner;
  }

  private Optional<CaseHandoverRequest> findAnotherActiveGrant(CaseHandoverRequest request) {
    LocalDateTime now = LocalDateTime.now(clock);
    return caseHandoverRequestRepository
        .findActiveGrantExcluding(
            request.getSession().getId(),
            request.getRequesterConsultant().getId(),
            request.getId(),
            List.of(Status.GRANTED, Status.GRANTED_PENDING_CLIENT_OPTOUT),
            now,
            PageRequest.of(0, 1))
        .stream()
        .findFirst();
  }

  private boolean transferMembershipOwnershipToAnotherActiveGrant(CaseHandoverRequest request) {
    return findAnotherActiveGrant(request)
        .map(
            activeGrant -> {
              if (!Boolean.TRUE.equals(activeGrant.getMatrixMembershipAdded())) {
                activeGrant.setMatrixMembershipAdded(true);
                caseHandoverRequestRepository.save(activeGrant);
              }
              return true;
            })
        .orElse(false);
  }

  private boolean restoreIfAnotherGrantBecameActive(
      CaseHandoverRequest request, String roomId, String requesterId) {
    Optional<CaseHandoverRequest> activeGrant = findAnotherActiveGrant(request);
    if (activeGrant.isEmpty()) {
      return true;
    }
    String requesterToken = matrixSynapseService.loginAsUserAccessToken(requesterId);
    if (!isBlank(requesterToken) && matrixSynapseService.joinRoom(roomId, requesterToken)) {
      activeGrant.get().setMatrixMembershipAdded(true);
      caseHandoverRequestRepository.save(activeGrant.get());
      return true;
    }
    matrixRepairService.enqueueJoin(
        roomId,
        requesterId,
        request.getSession().getId(),
        request.getRequesterConsultant().getId());
    return false;
  }

  /** Restores a handover-created membership if declining consent later rolls the database back. */
  private void registerMatrixRemovalRollbackCompensation(CaseHandoverRequest request) {
    if (!Boolean.TRUE.equals(request.getMatrixMembershipAdded())
        || !TransactionSynchronizationManager.isSynchronizationActive()) {
      return;
    }
    Session session = request.getSession();
    Consultant requester = request.getRequesterConsultant();
    if (session == null
        || requester == null
        || isBlank(session.getMatrixRoomId())
        || isBlank(requester.getMatrixUserId())) {
      return;
    }
    String roomId = session.getMatrixRoomId();
    String requesterId = requester.getMatrixUserId();
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status != TransactionSynchronization.STATUS_ROLLED_BACK) {
              return;
            }
            try {
              String token = matrixSynapseService.loginAsUserAccessToken(requesterId);
              if (isBlank(token) || !matrixSynapseService.joinRoom(roomId, token)) {
                log.error(
                    "Rolled-back Case Handover decline could not restore Matrix membership for session {}",
                    session.getId());
                matrixRepairService.enqueueJoin(
                    roomId, requesterId, session.getId(), requester.getId());
              }
            } catch (RuntimeException exception) {
              log.error(
                  "Rolled-back Case Handover decline could not restore Matrix membership ({})",
                  exception.getClass().getSimpleName());
              matrixRepairService.enqueueJoin(
                  roomId, requesterId, session.getId(), requester.getId());
            }
          }
        });
  }

  private String resolveSessionLanguage(Session session) {
    if (session == null || session.getLanguageCode() == null) {
      return "de";
    }
    return session.getLanguageCode().name().toLowerCase(Locale.ROOT);
  }

  private void notifyPendingConsent(CaseHandoverRequest request) {
    caseHandoverEmailNotification.consentRequested(request);
    Session session = request.getSession();
    if (session.getUser() == null || session.getUser().getUserId() == null) {
      return;
    }
    // FE#2934: the consent prompt is read by the advice seeker: public name or a neutral phrase,
    // never the login. The params carry no name then; the client words that case itself.
    String requesterName =
        consultantDisplayNameResolver.resolveClientDisplayName(request.getRequesterConsultant());
    ClientHandoverCopy clientCopy = resolveClientHandoverCopy(session);
    boolean teamTakeover = CaseHandoverReasonCodes.isTeamTakeover(request.getReasonCode());
    if (teamTakeover) {
      clientCopy = teamTakeoverCopy(session, clientCopy);
    }
    boolean optOut = request.getClientConsent() == CaseHandoverConsentMode.OPT_OUT;
    // The request id remains so the advice seeker can answer the consent prompt. The configured
    // reason and counsellor-written explanation stay staff-only and are never copied into the
    // advice seeker's notification payload.
    eventNotificationService.createEvent(
        session.getUser().getUserId(),
        "case.handover.consent.requested",
        EventNotificationService.CATEGORY_SYSTEM,
        optOut ? clientCopy.optOutTitle() : clientCopy.pendingTitle(),
        renderClientCopy(
            optOut ? clientCopy.optOutDescription() : clientCopy.pendingDescription(),
            requesterName,
            session),
        teamTakeover
            ? eventNotificationService.buildCaseHandoverTakeoverParams(
                session,
                requesterName,
                request.getId(),
                request.getClientConsent() == null ? null : request.getClientConsent().name())
            : eventNotificationService.buildCaseHandoverParams(
                session,
                requesterName,
                null,
                null,
                request.getId(),
                request.getClientConsent() == null ? null : request.getClientConsent().name(),
                effectiveAccessType(request).name()),
        buildAskerSessionActionPath(session) + "?caseHandoverRequestId=" + request.getId(),
        session.getId(),
        session.getTenantId());
  }

  private void notifyConsentDeclined(CaseHandoverRequest request) {
    Consultant requester = request.getRequesterConsultant();
    Session session = request.getSession();
    if (requester == null || requester.getId() == null) {
      return;
    }
    eventNotificationService.createEvent(
        requester.getId(),
        "case.handover.consent.declined",
        EventNotificationService.CATEGORY_SYSTEM,
        "Case handover declined",
        String.format(
            "Client consent was declined for case #%s. Reason: %s",
            session.getId(), reasonLabelOf(request)),
        eventNotificationService.buildCaseHandoverParams(
            session,
            resolveConsultantName(requester),
            request.getReasonCode(),
            reasonLabelOf(request),
            request.getId()),
        buildConsultantSessionActionPath(session),
        session.getId(),
        session.getTenantId());
  }

  private String buildAskerSessionActionPath(Session session) {
    return "/sessions/user/view/session/" + session.getId();
  }

  private String buildConsultantSessionActionPath(Session session) {
    String roomRef = session.getMatrixRoomId();
    return roomRef != null
        ? "/sessions/consultant/sessionView/" + roomRef + "/" + session.getId()
        : null;
  }

  private boolean ensureRequesterJoinedMatrixRoom(
      Session session,
      Consultant requester,
      Consultant previousConsultant,
      AccessType accessType,
      UUID operationId) {
    if (session == null || isBlank(session.getMatrixRoomId())) {
      return false;
    }
    if (requester == null || isBlank(requester.getMatrixUserId())) {
      throw new InternalServerErrorException(
          "Case handover requester does not have Matrix credentials");
    }

    String roomId = session.getMatrixRoomId();
    var membersBefore = matrixSynapseService.getRoomMembers(roomId);
    if (membersBefore.isEmpty()) {
      throw new ServiceUnavailableException(
          "Case Handover Matrix membership could not be verified");
    }

    // After a Traeger change the previous owner has left the room (the LEAVE repair task), so
    // there is nobody whose token could invite the new owner or raise their power level. Only a
    // takeover can end up here: a co-access needs the owner in the room to be made read-only.
    boolean previousOwnerInRoom =
        previousConsultant != null
            && !isBlank(previousConsultant.getMatrixUserId())
            && membersBefore.get().contains(previousConsultant.getMatrixUserId());
    if (accessType == AccessType.TAKEOVER && !previousOwnerInRoom) {
      return ensureRequesterJoinedWithoutPreviousOwner(session, requester, membersBefore.get());
    }

    if (previousConsultant == null || isBlank(previousConsultant.getMatrixUserId())) {
      throw new InternalServerErrorException(
          "Previous consultant does not have Matrix credentials for case handover");
    }

    String previousConsultantToken =
        matrixSynapseService.loginAsUserAccessToken(previousConsultant.getMatrixUserId());
    if (isBlank(previousConsultantToken)) {
      throw new InternalServerErrorException(
          "Failed to create previous consultant Matrix token for case handover");
    }

    // Since #905 the department's counsellors are already members of the room (ADR-002 §1), so
    // Synapse answers this invite with 403 "<user> is already in the room" — the normal case, not
    // a failure. The join below is the actual assertion, so let it decide. Mirrors the same
    // tolerance in AgencySilentMembershipService.joinSilently.
    try {
      matrixSynapseService.inviteUserToRoom(
          roomId, requester.getMatrixUserId(), previousConsultantToken);
    } catch (Exception exception) {
      log.debug(
          "Invite of case handover requester {} to Matrix room {} did not succeed: {}",
          requester.getUsername(),
          roomId,
          exception.getMessage());
    }

    String requesterToken =
        matrixSynapseService.loginAsUserAccessToken(requester.getMatrixUserId());
    if (isBlank(requesterToken)) {
      throw new InternalServerErrorException(
          "Failed to create requester Matrix token for case handover");
    }

    boolean wasMemberBefore = membersBefore.get().contains(requester.getMatrixUserId());

    boolean joined = matrixSynapseService.joinRoom(roomId, requesterToken);
    if (!joined) {
      // The owner may have left between the member snapshot and the invite: then the invite was
      // refused and the join fails, although the force-join path could complete the takeover.
      if (accessType == AccessType.TAKEOVER) {
        var current = matrixSynapseService.getRoomMembers(roomId);
        if (current.isPresent() && !current.get().contains(previousConsultant.getMatrixUserId())) {
          return ensureRequesterJoinedWithoutPreviousOwner(session, requester, current.get());
        }
      }
      throw new InternalServerErrorException(
          "Failed to join case handover requester to Matrix room");
    }
    registerMatrixJoinRollbackCompensation(
        roomId,
        requester.getMatrixUserId(),
        session.getId(),
        requester.getId(),
        previousConsultant.getMatrixUserId(),
        previousConsultantToken,
        wasMemberBefore);

    // Fail closed: a co-access that could write to the advice seeker must not be granted at all.
    if (accessType == AccessType.CO_ACCESS) {
      var originalPower =
          matrixSynapseService.makeUserReadOnly(
              roomId,
              requester.getMatrixUserId(),
              CO_ACCESS_POWER_LEVEL,
              previousConsultant.getMatrixUserId(),
              previousConsultantToken,
              requesterToken);
      if (originalPower.isEmpty()) {
        throw new InternalServerErrorException(
            "Case handover co-access could not be made read-only");
      }
      if (wasMemberBefore) {
        matrixRepairService.registerPowerRollback(
            roomId,
            requester.getMatrixUserId(),
            session.getId(),
            requester.getId(),
            originalPower.get(),
            session.getOwnershipRevision(),
            operationId);
      }
    }
    // The new owner needs the owner's room rights: later co-access grants on this case lower and
    // restore levels and remove members with the owner's token. Never block an absence cover over
    // this, though: at level 0 the new owner can still post. Raised only once the takeover is
    // committed, like on the owner-left path: this level survives a rollback (and the join
    // compensation never removes a standing department member), which would leave a colleague as
    // room admin of a case they do not own.
    if (accessType == AccessType.TAKEOVER) {
      String requesterMatrixId = requester.getMatrixUserId();
      // A colleague left at -1 by a failed co-access restore cannot post without this raise, so
      // a failed raise goes to the persistent repair queue instead of staying a log line. Unknown
      // power levels count as "relies on it": the queue is only used when the raise failed.
      boolean reliesOnRaise = !requesterCanPostNow(roomId, requesterMatrixId, requesterToken);
      raiseOwnerPowerOnceCommitted(
          session.getId(),
          requester.getId(),
          roomId,
          () ->
              matrixSynapseService.setUserPowerLevel(
                  roomId, requesterMatrixId, OWNER_POWER_LEVEL, previousConsultantToken),
          "the previous owner's token is no longer accepted or lacks the power to raise it",
          reliesOnRaise
              ? () ->
                  matrixRepairService.stagePowerRaise(
                      roomId, requesterMatrixId, session.getId(), requester.getId())
              : null);
    }

    // The previous counsellor deliberately keeps their membership. ADR-002's reveal lifecycle has
    // a takeover re-hide the original counsellor while they stay a member, so they can reclaim the
    // case when they return — and under Megolm a counsellor removed here could never be given the
    // history back. Hiding the conversation is the application curtain's job, not Matrix's.
    return !wasMemberBefore;
  }

  /**
   * Takeover when the previous owner is no longer in the Matrix room, e.g. because the repair queue
   * made them leave after a Traeger change. Their token can neither invite the new owner nor raise
   * a power level any more, so the technical Matrix admin does both instead: a force-join (it
   * invites as the admin, the pattern {@code ensureAdminInRoom} uses) and {@code make_room_admin}.
   *
   * <p>The join is mandatory - without it the case would stay with someone who is gone, so a
   * failure ends the takeover and the surrounding transaction rolls back. The owner power level is
   * best effort: Synapse hands it out through a joined member who still holds power, and in a room
   * where nobody does the new owner stays at level 0, which still lets them answer the advice
   * seeker.
   *
   * @return true when this call added the requester to the room
   */
  private boolean ensureRequesterJoinedWithoutPreviousOwner(
      Session session, Consultant requester, List<String> membersBefore) {
    String requesterMatrixId = requester.getMatrixUserId();
    String requesterToken = matrixSynapseService.loginAsUserAccessToken(requesterMatrixId);
    if (isBlank(requesterToken)) {
      throw new InternalServerErrorException(
          "Failed to create requester Matrix token for case handover");
    }

    String roomId = session.getMatrixRoomId();
    boolean wasMemberBefore = membersBefore.contains(requesterMatrixId);
    if (!wasMemberBefore) {
      // Registered before the join: Synapse's admin join is an invite followed by a join, so a
      // failure in between (or a lost answer) can leave the colleague invited or joined while the
      // takeover ends in an error. The previous owner is gone, so the colleague removes
      // themselves with their own token.
      registerMatrixJoinRollbackCompensation(
          roomId,
          requesterMatrixId,
          session.getId(),
          requester.getId(),
          requesterMatrixId,
          requesterToken,
          false);
      if (!matrixSynapseService.forceJoinUserToRoom(
          roomId,
          requesterMatrixId,
          staffMembersInRoom(session, requesterMatrixId, membersBefore))) {
        throw new InternalServerErrorException(
            "Failed to join case handover requester to Matrix room: the previous owner has left"
                + " and the technical Matrix admin could not add the requester");
      }
    }

    // Also after a force-join: Synapse keeps the power entry of someone who left, so a colleague
    // who left at -1 comes back mute. A refusal rolls back, which removes a force-joined member.
    boolean mutedWithoutRaise =
        requireRequesterCanPost(roomId, requesterMatrixId, requesterToken, membersBefore);
    raiseOwnerPowerOnceCommitted(
        session.getId(),
        requester.getId(),
        roomId,
        () -> matrixSynapseService.makeRoomAdmin(roomId, requesterMatrixId),
        "no joined room member holds power to raise it",
        // The takeover was only allowed because this raise restores writing, so a failure must
        // not stay a log line: hand it to the persistent Matrix repair queue.
        mutedWithoutRaise
            ? () ->
                matrixRepairService.stagePowerRaise(
                    roomId, requesterMatrixId, session.getId(), requester.getId())
            : null);
    return !wasMemberBefore;
  }

  /** Whether the requester can write right now; false also when the levels cannot be read. */
  private boolean requesterCanPostNow(String roomId, String requesterMatrixId, String token) {
    return matrixSynapseService
        .getPowerLevels(roomId, token)
        .map(levels -> powerOfMember(levels, requesterMatrixId) >= eventsDefaultOf(levels))
        .orElse(false);
  }

  private static int eventsDefaultOf(Map<String, Object> levels) {
    return powerLevelOf(levels.get("events_default"), 0);
  }

  private static int powerOfMember(Map<String, Object> levels, String member) {
    Map<?, ?> users = levels.get("users") instanceof Map<?, ?> map ? map : Map.of();
    return powerLevelOf(users.get(member), powerLevelOf(levels.get("users_default"), 0));
  }

  /**
   * A member who skips the join (or rejoins with a kept power entry) is not guaranteed to be able
   * to answer the advice seeker: an expired read-only co-access leaves them at power -1 when the
   * owner had already left (the owner's token can no longer restore level 0, the sweep keeps
   * retrying). The after-commit {@code make_room_admin} is the only thing that could fix that, and
   * it only works while a joined member still holds the power to change power levels. A takeover
   * that would leave the new owner mute is refused before anything is committed instead.
   */
  private boolean requireRequesterCanPost(
      String roomId, String requesterMatrixId, String requesterToken, List<String> members) {
    var power = matrixSynapseService.getPowerLevels(roomId, requesterToken);
    if (power.isEmpty()) {
      throw new ServiceUnavailableException(
          "Case Handover Matrix power levels could not be verified");
    }
    Map<String, Object> levels = power.get();
    int usersDefault = powerLevelOf(levels.get("users_default"), 0);
    int eventsDefault = powerLevelOf(levels.get("events_default"), 0);
    Map<?, ?> users = levels.get("users") instanceof Map<?, ?> map ? map : Map.of();
    java.util.function.ToIntFunction<String> powerOf =
        member -> powerLevelOf(users.get(member), usersDefault);
    if (powerOf.applyAsInt(requesterMatrixId) >= eventsDefault) {
      return false;
    }
    int needed = powerLevelOf(levels.get("state_default"), 50);
    if (levels.get("events") instanceof Map<?, ?> events) {
      needed = powerLevelOf(events.get("m.room.power_levels"), needed);
    }
    final int powerLevelsEvent = needed;
    boolean someoneCanRaise =
        members.stream()
            .filter(member -> !member.equals(requesterMatrixId))
            .anyMatch(member -> powerOf.applyAsInt(member) >= powerLevelsEvent);
    if (!someoneCanRaise) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.CASE_HANDOVER_REQUESTER_CANNOT_WRITE,
          HttpStatus.CONFLICT,
          "Case handover refused: the requester is read-only in the Matrix room and no room member"
              + " can restore their right to write");
    }
    return true;
  }

  private static int powerLevelOf(Object value, int fallback) {
    if (value instanceof Number number) {
      return number.intValue();
    }
    try {
      return value == null ? fallback : Integer.parseInt(String.valueOf(value));
    } catch (NumberFormatException malformed) {
      return fallback;
    }
  }

  /**
   * Synapse keeps a user's power-level entry after they leave, and a standing department member is
   * never removed by the join compensation, so a raise must not happen before the takeover is
   * committed: after a rollback the colleague would keep owner rights in a room of a case they do
   * not own. Used by both takeover paths (previous owner left or still present). Best effort - a
   * refused or failed raise only logs, the colleague then stays at level 0 and can still answer.
   *
   * @param ownerConsultantId the new owner; after the commit the raise only runs while they still
   *     own the case (see {@link SessionOwnerLock})
   * @param raise performs the raise and returns whether Synapse accepted it
   * @param refusalReason why a refused raise is expected to happen, for the log line
   * @param stageRepair persists the durable repair row (nullable). Runs synchronously inside the
   *     takeover transaction, so the row commits atomically with it and a failure to persist it
   *     fails the takeover instead of being swallowed. After a successful raise the row is removed.
   */
  private void raiseOwnerPowerOnceCommitted(
      Long sessionId,
      String ownerConsultantId,
      String roomId,
      BooleanSupplier raise,
      String refusalReason,
      Supplier<CaseHandoverMatrixRepairService.StagedRepair> stageRepair) {
    var staged = stageRepair == null ? null : stageRepair.get();
    Function<BooleanSupplier, Runnable> safely =
        attempt ->
            () -> {
              boolean raised;
              try {
                raised = attempt.getAsBoolean();
                if (!raised) {
                  log.warn(
                      "Could not give the new owner of session {} the owner power level in room {}: {}",
                      sessionId,
                      roomId,
                      refusalReason);
                }
              } catch (RuntimeException exception) {
                raised = false;
                log.warn(
                    "Could not give the new owner of session {} the owner power level in room {} ({})",
                    sessionId,
                    roomId,
                    exception.getClass().getSimpleName());
              }
              if (raised && staged != null) {
                try {
                  matrixRepairService.completeStagedRepair(staged);
                } catch (RuntimeException exception) {
                  // Harmless: the retry is idempotent and removes the row itself.
                  log.warn(
                      "Could not remove the completed owner power repair of session {} ({})",
                      sessionId,
                      exception.getClass().getSimpleName());
                }
              }
            };
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      safely.apply(raise).run();
      return;
    }
    // After the commit the session row lock is gone: a back-to-back takeover may already own the
    // case, so the raise only runs while the new owner still does, under the same lock.
    Runnable afterCommitRaise =
        safely.apply(
            () ->
                SessionOwnerLock.runWhileStillOwner(
                    transactionManager, sessionRepository, sessionId, ownerConsultantId, raise));
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            afterCommitRaise.run();
          }
        });
  }

  /**
   * Room members who may let the technical admin into the room: consultants of the session's centre
   * (same tenant). An allow-list, not "anybody but the seeker": a bot or any other account must
   * never be impersonated. Without a known Matrix id for the advice seeker nobody is offered,
   * because then the seeker could not be told apart from a member we have no record of.
   */
  private List<String> staffMembersInRoom(
      Session session, String requesterMatrixId, List<String> members) {
    String askerMatrixId = session.getUser() == null ? null : session.getUser().getMatrixUserId();
    if (isBlank(askerMatrixId) || session.getAgencyId() == null) {
      return List.of();
    }
    Set<String> centreStaff =
        consultantAgencyRepository
            .findByAgencyIdAndDeleteDateIsNullOrderByConsultantFirstNameAsc(session.getAgencyId())
            .stream()
            .map(ConsultantAgency::getConsultant)
            .filter(Objects::nonNull)
            .filter(consultant -> Objects.equals(session.getTenantId(), consultant.getTenantId()))
            .map(Consultant::getMatrixUserId)
            .filter(matrixId -> !isBlank(matrixId))
            .collect(Collectors.toSet());
    return members.stream()
        .filter(centreStaff::contains)
        .filter(member -> !member.equals(requesterMatrixId) && !member.equals(askerMatrixId))
        .toList();
  }

  /**
   * The Matrix join above runs inside the granting transaction. If that transaction rolls back
   * after the join (session save, notification write or commit failure), the database grant
   * disappears but the Matrix membership would survive. This compensation removes the requester
   * again on rollback - only when the join actually added them, so a counsellor who was already a
   * room member (ADR-002 department membership) is never kicked out of their own room.
   */
  private void registerMatrixJoinRollbackCompensation(
      String roomId,
      String requesterId,
      Long sessionId,
      String requesterConsultantId,
      String operatorId,
      String operatorToken,
      boolean wasMemberBefore) {
    if (wasMemberBefore || !TransactionSynchronizationManager.isSynchronizationActive()) {
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status != TransactionSynchronization.STATUS_ROLLED_BACK) {
              return;
            }
            try {
              if (!matrixSynapseService.removeUserFromRoom(roomId, requesterId, operatorToken)) {
                log.error(
                    "Rolled-back Case Handover left Matrix membership for session {}; durable repair queued",
                    sessionId);
                matrixRepairService.enqueueRemoval(
                    roomId, requesterId, operatorId, sessionId, requesterConsultantId);
              }
            } catch (RuntimeException exception) {
              log.error(
                  "Rolled-back Case Handover Matrix cleanup failed; durable repair queued ({})",
                  exception.getClass().getSimpleName());
              matrixRepairService.enqueueRemoval(
                  roomId, requesterId, operatorId, sessionId, requesterConsultantId);
            }
          }
        });
  }

  /**
   * The counsellor name for <em>staff-facing</em> handover texts (colleague events and offers). It
   * may fall back to the username. Since FE#2934 client-facing text uses {@link
   * ConsultantDisplayNameResolver#resolveClientDisplayName} and {@link #renderAdvisor} instead,
   * which never show the login.
   *
   * <p>ADR-002 §2 / #1200: never the real name. This used to fall back to {@link
   * Consultant#getFullName()} whenever the public display name was blank — which is exactly the
   * population the pseudonymity rule exists to protect, so the counsellor's Matrix profile showed a
   * pseudonym while their real name sat in a chat message in the same room. {@link
   * ConsultantDisplayNameResolver} is the single place that decides which name may go there.
   */
  private String resolveConsultantName(Consultant consultant) {
    if (consultant == null) {
      return "A counsellor";
    }
    var resolved =
        consultantDisplayNameResolver.resolveMatrixDisplayName(
            consultant.getDisplayName(), consultant.getUsername());
    return resolved == null || resolved.isBlank() ? "A counsellor" : resolved;
  }

  @Data
  @Builder
  @NoArgsConstructor
  @AllArgsConstructor(access = AccessLevel.PRIVATE)
  public static class CaseHandoverReason {
    private String code;
    private String label;

    /**
     * Wire-compatible with both consumers: the Frontend reads and writes the bare {@code
     * CaseHandoverConsentMode} string, the Admin writes the typed TenantService policy object
     * {@code {"value": "OPT_IN", "mode": "SUGGESTED"}} (Admin PR #772). Both shapes are accepted;
     * the response keeps emitting the string so the Frontend contract is unchanged.
     */
    @lombok.Setter(AccessLevel.NONE)
    private CaseHandoverConsentMode clientConsent;

    /**
     * {@code ENFORCED} or {@code SUGGESTED}. Emitted on every tenant-backed response, so the Admin
     * echoes the previous value back on the next PUT.
     */
    @lombok.Setter(AccessLevel.NONE)
    private String clientConsentMode;

    /**
     * The Admin re-sends the list it last read, so a stale {@code clientConsentMode} travels next
     * to the freshly chosen {@code clientConsent} object — and, being the later field, would
     * otherwise overwrite it. The typed object is the caller's intent; the loose string is only a
     * fallback for callers that do not send one.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.Getter(AccessLevel.NONE)
    @lombok.Setter(AccessLevel.NONE)
    @lombok.EqualsAndHashCode.Exclude
    @lombok.ToString.Exclude
    @Builder.Default
    private boolean consentModeFromPolicyObject = false;

    private boolean clientConsentRequired;
    private Boolean accessAllowed;
    private boolean enabled;
    private Integer displayOrder;
    private String policyAuthority;
    private Set<String> approvalRoles;
    private Map<String, String> clientNotificationTemplates;
    private Integer maxAccessDurationMinutes;

    /**
     * {@code OFF}, {@code OPTIONAL} or {@code REQUIRED}: whether the counsellor writes an
     * explanation for this reason (FE#2040). Absent or unknown reads as {@code OFF}.
     */
    private String explanationLevel;

    public void setClientConsent(CaseHandoverConsentMode clientConsent) {
      this.clientConsent = clientConsent;
    }

    public void setClientConsentMode(String clientConsentMode) {
      if (consentModeFromPolicyObject) {
        return;
      }
      this.clientConsentMode = clientConsentMode;
    }

    @com.fasterxml.jackson.annotation.JsonSetter("clientConsent")
    public void setClientConsentFromJson(Object raw) {
      if (raw == null) {
        this.clientConsent = null;
        return;
      }
      if (raw instanceof Map<?, ?> policy) {
        Object value = policy.get("value");
        Object mode = policy.get("mode");
        if (value == null || mode == null) {
          throw new BadRequestException("Handover client consent requires value and mode");
        }
        var parsed = parseConsentMode(value.toString());
        Object silent = policy.get("silent");
        if (silent != null && !(silent instanceof Boolean)) {
          throw new BadRequestException("Handover silent must be a boolean");
        }
        if (Boolean.TRUE.equals(silent) && parsed == CaseHandoverConsentMode.NONE) {
          parsed = CaseHandoverConsentMode.SILENT;
        } else if (silent != null
            && Boolean.TRUE.equals(silent) != (parsed == CaseHandoverConsentMode.SILENT)) {
          throw new BadRequestException("Handover silent conflicts with the consent value");
        }
        this.clientConsent = parsed;
        this.clientConsentMode = mode.toString();
        this.consentModeFromPolicyObject = true;
        return;
      }
      this.clientConsent = parseConsentMode(raw.toString());
    }

    private static CaseHandoverConsentMode parseConsentMode(String value) {
      try {
        return CaseHandoverConsentMode.valueOf(value.trim().toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException exception) {
        throw new BadRequestException("Unsupported handover client consent: " + value);
      }
    }
  }

  @Data
  @Builder
  public static class CaseHandoverRecipient {
    private String consultantId;
    private String displayName;

    /**
     * The colleague's login name, decoded. Tells two colleagues with the same display name apart in
     * the handover picker (ORISO-Frontend#2681).
     */
    private String username;

    /**
     * The session's agency, which every eligible recipient belongs to; null if the lookup failed.
     */
    private String agencyName;
  }

  @Data
  @Builder
  public static class CaseHandoverStatus {
    private Long requestId;
    private Long sessionId;
    private String status;
    private boolean canViewContent;
    private String direction;
    private String initiatorConsultantId;
    private String recipientConsultantId;
    private LocalDateTime recipientDecisionAt;
    private Long expectedOwnershipRevision;
    private long ownershipRevision;
    private UUID operationId;
    private String reasonCode;
    private String reasonLabel;
    private CaseHandoverConsentMode clientConsent;
    private boolean clientConsentRequired;
    private String policyAuthority;
    private String auditOutcome;
    private LocalDateTime createdAt;
    private LocalDateTime resolvedAt;
    private String accessType;
    private LocalDateTime expiresAt;
    private boolean canExtend;
    private boolean canReclaim;

    /**
     * Only on the owner's own status: the colleague offer they made that is still open, so the
     * offer can be found again (and withdrawn) after a reload.
     */
    private CaseHandoverStatus openOffer;
  }
}
