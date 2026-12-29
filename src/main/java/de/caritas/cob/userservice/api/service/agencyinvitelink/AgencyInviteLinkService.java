package de.caritas.cob.userservice.api.service.agencyinvitelink;

import com.fasterxml.jackson.annotation.JsonInclude;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateAnonymousEnquiryDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateAnonymousEnquiryResponseDTO;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.admin.AdminScope.Target;
import de.caritas.cob.userservice.api.conversation.facade.CreateAnonymousEnquiryFacade;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.AgencyInviteLink;
import de.caritas.cob.userservice.api.model.GuestAccountMode;
import de.caritas.cob.userservice.api.port.out.AgencyInviteLinkRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.service.ConsultingTypeService;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.botprotection.AltchaService;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantData;
import de.caritas.cob.userservice.topicservice.generated.web.model.TopicDTO;
import jakarta.servlet.http.HttpServletRequest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Manages published invite links that remain reusable until expiry. Live Chat redemption creates an
 * anonymous topic session; other supported invite types return routing metadata for the frontend
 * registration flow.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AgencyInviteLinkService {

  private static final int TOKEN_BYTES = 24;
  private static final SecureRandom RANDOM = new SecureRandom();

  private final @NonNull AgencyInviteLinkRepository repository;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull TopicService topicService;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull ConsultingTypeService consultingTypeService;
  private final @NonNull AgencyService agencyService;
  private final @NonNull CreateAnonymousEnquiryFacade createAnonymousEnquiryFacade;
  private final @NonNull AdminScope adminScope;
  private final @NonNull de.caritas.cob.userservice.api.admin.service.tenant.TenantService
      tenantService;
  private final @NonNull de.caritas.cob.userservice.api.service.temporaryaccount
          .TemporaryAccountSettingsService
      temporaryAccountSettings;

  private final @NonNull DirectInvitePolicy directInvitePolicy;

  /** Call share links (#1487) in the public context; not {@code @NonNull} for older test wiring. */
  private final CallShareLinkService callShareLinkService;

  /**
   * Direct invitations with an appointment (ORISO-Frontend#2252). Optional, so a slim context that
   * wires only the invite-link beans (for example GuestIdentityHttpTest) still starts.
   */
  private final ObjectProvider<DirectInvitationService> directInvitations;

  /** The end of an invitation with an appointment (#2252); optional for the same reason. */
  private final ObjectProvider<DirectInvitationExpiryService> invitationEnd;

  /**
   * #1662: caps the guest account mode the entry page shows. Not {@code @NonNull} for older test
   * wiring; without it the link's own mode applies.
   */
  private final GuestAccountModePolicy guestAccountModes;

  private final @NonNull AltchaService altchaService;

  /** Create a new invite link. All classification fields are optional — defaults are applied. */
  public AgencyInviteLink create(CreateInviteLinkCommand cmd) {
    if (cmd == null) {
      throw new BadRequestException("Request body is required");
    }
    applyDefaults(cmd);
    validateEnums(cmd);
    requireLiveChatLinkWriter(cmd.getLinkKind(), cmd.getChatType());
    if (InviteLinkKind.CALL.name().equals(cmd.getLinkKind())) {
      // Only a counsellor in a running call creates its share link (#1487).
      throw new BadRequestException("Call share links are created from the call");
    }

    if (InviteLinkKind.COUNSELLOR.name().equals(cmd.getLinkKind())
        && isBlank(cmd.getConsultantId())) {
      throw new BadRequestException("consultantId is required when linkKind = COUNSELLOR");
    }

    Long callerTenantId = requireCallerTenantId();
    if (isExternalLiveChat(cmd.getLinkKind(), cmd.getChatType())
        && adminScope.current() instanceof AdminScope.Platform) {
      requireExistingLiveChatManagementTenant(callerTenantId);
    }

    Integer consultingTypeId = null;
    if (cmd.getAgencyId() != null) {
      AgencyDTO agency = agencyService.getAgencyWithoutCaching(cmd.getAgencyId());
      if (agency == null) {
        throw new NotFoundException("Agency %s not found", cmd.getAgencyId());
      }
      if (!Objects.equals(agency.getTenantId(), callerTenantId)) {
        throw new ForbiddenException("Agency is outside caller's tenant");
      }
      consultingTypeId = agency.getConsultingType();
    }

    if (cmd.getTopicId() != null) {
      TopicDTO topic =
          isExternalLiveChat(cmd.getLinkKind(), cmd.getChatType())
              ? topicService.getActiveTopicsForTenant(callerTenantId).stream()
                  .filter(candidate -> Objects.equals(candidate.getId(), cmd.getTopicId()))
                  .findFirst()
                  .orElse(null)
              : topicService.getTopicById(cmd.getTopicId());
      if (topic == null) {
        throw new NotFoundException("Topic %s not found", cmd.getTopicId());
      }
    }

    if (InviteLinkKind.COUNSELLOR.name().equals(cmd.getLinkKind())) {
      validateConsultantInTenant(cmd.getConsultantId(), callerTenantId);
    }
    adminScope.assertMay(Target.placedIn(callerTenantId, cmd.getAgencyId()));
    if (InviteLinkKind.COUNSELLOR.name().equals(cmd.getLinkKind())) {
      adminScope.assertMay(Target.counsellor(cmd.getConsultantId()));
    }

    LocalDateTime now = LocalDateTime.now();
    AgencyInviteLink link =
        AgencyInviteLink.builder()
            .token(generateToken())
            .tenantId(callerTenantId)
            .agencyId(cmd.getAgencyId())
            .consultingTypeId(consultingTypeId)
            .topicId(cmd.getTopicId())
            .linkKind(cmd.getLinkKind())
            .chatType(cmd.getChatType())
            .anonymity(cmd.getAnonymity())
            .notes(cmd.getNotes())
            .consultantId(
                InviteLinkKind.COUNSELLOR.name().equals(cmd.getLinkKind())
                    ? cmd.getConsultantId()
                    : null)
            .createdByUserId(authenticatedUser.getUserId())
            .createdByUsername(authenticatedUser.getUsername())
            .createDate(now)
            .expiresAt(
                cmd.getExpiresInDays() != null && cmd.getExpiresInDays() > 0
                    ? now.plusDays(cmd.getExpiresInDays())
                    : null)
            .status(InviteLinkStatus.ACTIVE.name())
            .build();
    return repository.save(link);
  }

  /** List invite links for the caller's tenant, optionally filtered and paged. */
  public Page<AgencyInviteLink> list(
      String linkKind, Long topicId, String chatType, String status, int page, int size) {

    if (linkKind != null && !isValidEnumValue(linkKind, InviteLinkKind.class)) {
      throw new BadRequestException("Unknown linkKind: " + linkKind);
    }
    if (InviteLinkKind.CALL.name().equals(linkKind)) {
      // Call share links are never listed for admins (#1487).
      throw new BadRequestException("Call share links are not listed");
    }
    if (chatType != null && !isValidEnumValue(chatType, InviteLinkChatType.class)) {
      throw new BadRequestException("Unknown chatType: " + chatType);
    }
    if (status != null && !isValidEnumValue(status, InviteLinkStatus.class)) {
      throw new BadRequestException("Unknown status: " + status);
    }

    Pageable pageable = PageRequest.of(Math.max(page, 0), clampSize(size));
    Long callerTenantId = resolveCallerTenantId();
    if (callerTenantId == null) {
      return Page.empty(pageable);
    }

    var reach = adminScope.current();
    if (reach instanceof AdminScope.Platform
        && InviteLinkKind.EXTERNAL_INBOUND.name().equals(linkKind)
        && (chatType == null || InviteLinkChatType.LIVE_CHAT.name().equals(chatType))) {
      requireExistingLiveChatManagementTenant(callerTenantId);
    }
    Page<AgencyInviteLink> result;
    if (reach instanceof AdminScope.Agencies agencies) {
      if (agencies.ids().isEmpty()) {
        return Page.empty(pageable);
      }
      result =
          repository.findAllByTenantIdAndAgencyIdsAndFilters(
              callerTenantId, agencies.ids(), linkKind, topicId, chatType, status, pageable);
    } else {
      result =
          repository.findAllByTenantIdAndFilters(
              callerTenantId, linkKind, topicId, chatType, status, pageable);
    }

    // Only auto-expire when no status filter was requested, to avoid returning EXPIRED
    // rows to a caller who explicitly asked for ACTIVE.
    if (status == null) {
      result.getContent().forEach(this::autoExpireIfNeeded);
    }
    return result;
  }

  /**
   * Switch an active link off (status {@code DISABLED}); the public context and redeem routes
   * already refuse such a link. A link of another tenant, or a call share link, reads as not found;
   * an agency admin is held to the agencies they manage, as when creating.
   */
  @Transactional
  public AgencyInviteLink deactivate(Long linkId) {
    Long callerTenantId = resolveCallerTenantId();
    // Locked by the first read (ORISO-Frontend#2252): a first visitor creating the conversation
    // holds this lock, so the switch-off sees that conversation and ends its access.
    AgencyInviteLink link =
        repository
            .findByIdForUpdate(linkId)
            .filter(l -> Objects.equals(l.getTenantId(), callerTenantId))
            .filter(l -> !InviteLinkKind.CALL.name().equals(l.getLinkKind()))
            .orElseThrow(() -> new NotFoundException("Invite link %s not found", linkId));
    assertMayWriteLink(link);

    if (InviteLinkStatus.DISABLED.name().equals(link.getStatus())) {
      return link;
    }
    if (!InviteLinkStatus.ACTIVE.name().equals(link.getStatus())) {
      throw new ConflictException("Only an active invite link can be deactivated");
    }
    link.setStatus(InviteLinkStatus.DISABLED.name());
    link.setUpdateDate(LocalDateTime.now());
    var saved = repository.save(link);
    // ORISO-Frontend#2252: switched off by an admin ends access as when its counsellor does it.
    var end = invitationEnd == null ? null : invitationEnd.getIfAvailable();
    if (end != null && link.getAppointmentId() != null) {
      end.revoke(link);
    }
    return saved;
  }

  /**
   * Switch a disabled external link back on. Only {@code EXTERNAL_INBOUND} links of the caller's
   * Träger exist for this route; any other link reads as not found. A link whose {@code expiresAt}
   * has passed stays dead (the list and redeem routes derive EXPIRED from it), so it is refused
   * even while its stored status still says ACTIVE or DISABLED.
   */
  @Transactional
  public AgencyInviteLink reactivate(Long linkId) {
    AgencyInviteLink link = findExternalLinkOfCallerTenant(linkId);
    assertMayWriteLink(link);

    if (link.getExpiresAt() != null && link.getExpiresAt().isBefore(LocalDateTime.now())) {
      throw new ConflictException("An expired invite link cannot be reactivated");
    }
    if (InviteLinkStatus.ACTIVE.name().equals(link.getStatus())) {
      return link;
    }
    if (!InviteLinkStatus.DISABLED.name().equals(link.getStatus())) {
      throw new ConflictException("Only a deactivated invite link can be reactivated");
    }
    link.setStatus(InviteLinkStatus.ACTIVE.name());
    link.setUpdateDate(LocalDateTime.now());
    return repository.save(link);
  }

  /**
   * Hard-delete an external link of any status. Nothing references such a row by foreign key, and
   * no code reads it again for a conversation that started from it (redeem of a live-chat link
   * creates its own session and stores no link id).
   */
  @Transactional
  public void delete(Long linkId) {
    AgencyInviteLink link = findExternalLinkOfCallerTenant(linkId);
    assertMayWriteLink(link);
    repository.delete(link);
  }

  private void assertMayWriteLink(AgencyInviteLink link) {
    requireLiveChatLinkWriter(link.getLinkKind(), link.getChatType());
    adminScope.assertMay(Target.placedIn(link.getTenantId(), link.getAgencyId()));
  }

  public List<TopicDTO> getLiveChatLinkTopics() {
    requireLiveChatLinkWriter(
        InviteLinkKind.EXTERNAL_INBOUND.name(), InviteLinkChatType.LIVE_CHAT.name());
    Long tenantId = requireCallerTenantId();
    requireExistingLiveChatManagementTenant(tenantId);
    return topicService.getActiveTopicsForTenant(tenantId);
  }

  private void requireExistingLiveChatManagementTenant(Long tenantId) {
    try {
      var tenant = tenantService.getRestrictedTenantDataFresh(tenantId);
      if (tenant == null || !Objects.equals(tenantId, tenant.getId())) {
        throw new NotFoundException("Tenant %s not found", tenantId);
      }
    } catch (RestClientException unavailable) {
      Integer status =
          unavailable instanceof RestClientResponseException response
              ? response.getStatusCode().value()
              : null;
      // The exception message and stack trace may include the provider's response body.
      log.warn(
          "Could not verify live-chat link tenant (provider error {}, HTTP status {})",
          unavailable.getClass().getSimpleName(),
          status);
      if (Objects.equals(status, 404)) {
        throw new NotFoundException("Tenant %s not found", tenantId);
      }
      throw new ServiceUnavailableException("Selected tenant could not be verified");
    }
  }

  public static boolean isExternalLiveChat(String kind, String chatType) {
    return InviteLinkKind.EXTERNAL_INBOUND.name().equals(kind)
        && InviteLinkChatType.LIVE_CHAT.name().equals(chatType);
  }

  private void requireLiveChatLinkWriter(String kind, String chatType) {
    if (isExternalLiveChat(kind, chatType) && !authenticatedUser.isPlatformAdmin()) {
      throw new ForbiddenException("Only platform admins can manage external live-chat links");
    }
  }

  private AgencyInviteLink findExternalLinkOfCallerTenant(Long linkId) {
    Long callerTenantId = requireCallerTenantId();
    return repository
        .findById(linkId)
        .filter(l -> Objects.equals(l.getTenantId(), callerTenantId))
        .filter(l -> InviteLinkKind.EXTERNAL_INBOUND.name().equals(l.getLinkKind()))
        .orElseThrow(() -> new NotFoundException("Invite link %s not found", linkId));
  }

  /**
   * Public entry metadata of any link (the {@code /context} route): a call share link (#1487) has
   * its own, smaller shape.
   */
  @Transactional(readOnly = true)
  public Object getPublicContext(String token) {
    // A token replaced by "Neuen Link senden" reads as expired (ORISO-Frontend#2252).
    AgencyInviteLink link = CounsellorDirectLinkService.findForEntry(repository, token);
    return InviteLinkKind.CALL.name().equals(link.getLinkKind())
        ? callShareContext(link)
        : contextOf(link);
  }

  /** Read public entry metadata without provisioning a session or changing the link. */
  @Transactional(readOnly = true)
  public InvitationContext getContext(String token) {
    AgencyInviteLink link =
        repository
            .findByToken(token)
            .orElseThrow(() -> new NotFoundException("Invite link not found"));
    if (InviteLinkKind.CALL.name().equals(link.getLinkKind())) {
      throw new BadRequestException("Not a registration link");
    }
    return contextOf(link);
  }

  /**
   * An admin who withdrew "Direkteinladung erlauben" stops the links that already exist, on every
   * route a person uses to open one (context and redeem): 410, so the page says "no longer active".
   */
  private void requireDirectInviteAllowed(AgencyInviteLink link) {
    if (InviteLinkChatType.isDirectMedium(link.getChatType())
        && !directInvitePolicy.allows(
            link.getTenantId(),
            link.getAgencyId(),
            InviteLinkChatType.valueOf(link.getChatType()))) {
      throw new DirectLinkInactiveException();
    }
  }

  private static void rejectPausedLink(AgencyInviteLink link) {
    if (!InviteLinkStatus.DISABLED.name().equals(link.getStatus())) return;
    if (InviteLinkChatType.isDirectMedium(link.getChatType())) {
      throw new DirectLinkInactiveException();
    }
    if (!InviteLinkKind.CALL.name().equals(link.getLinkKind())) {
      throw new InviteLinkPausedException();
    }
  }

  private GuestAccountMode cappedMode(AgencyInviteLink link) {
    var mode = link.effectiveGuestAccountMode();
    return guestAccountModes == null
        ? mode
        : guestAccountModes.cap(
            link.getTenantId(),
            link.getAgencyId(),
            InviteLinkChatType.valueOf(link.getChatType()),
            mode);
  }

  private InvitationContext contextOf(AgencyInviteLink link) {
    rejectPausedLink(link);
    if (InviteLinkChatType.isDirectMedium(link.getChatType())) {
      CounsellorDirectLinkService.requireNotExpired(link);
      requireAppointmentNotCancelled(link);
    }
    if (!InviteLinkStatus.ACTIVE.name().equals(link.getStatus())) {
      throw new BadRequestException("Invite link is not active");
    }
    // An invitation with an appointment expires in UTC, decided above (410); the rest as before.
    if (link.getAppointmentId() == null
        && link.getExpiresAt() != null
        && link.getExpiresAt().isBefore(LocalDateTime.now())) {
      throw new BadRequestException("Invite link expired");
    }
    requireDirectInviteAllowed(link);
    TenantData previousTenant = TenantContext.getCurrentTenantData();
    try {
      TenantContext.setCurrentTenantData(new TenantData(link.getTenantId(), null));
      // The owner lookup is tenant-filtered and this route runs without a tenant.
      DirectLinkOwner.requireStillServing(consultantRepository, link);
      Integer consultingTypeId = pickConsultingTypeId(link);
      Long agencyId =
          InviteLinkChatType.LIVE_CHAT.name().equals(link.getChatType())
              ? null
              : resolveAgencyIdForRegistration(link, consultingTypeId);
      boolean direct = InviteLinkChatType.isDirectMedium(link.getChatType());
      // #1662: the mode the registration will accept, capped as TemporaryAccountLinkResolver caps.
      var mode = direct ? cappedMode(link) : null;
      boolean temporary = mode != null && mode.offersTemporaryAccounts();
      // A link that creates temporary accounts tells the registration page what applies to
      // people who join now (ADR-029 §3–§5, #1476).
      var settings = temporary ? temporaryAccountSettings.current() : null;
      return new InvitationContext(
          link.getTenantId(),
          agencyId,
          consultingTypeId,
          link.getTopicId(),
          link.getChatType(),
          direct ? temporary : null,
          direct ? admissionOf(link) : null,
          settings == null ? null : settings.hidePasswordField(),
          settings == null ? null : settings.messageRetention().name(),
          direct ? mode.toAccessMode().name() : null,
          direct && !InviteLinkChatType.CHAT.name().equals(link.getChatType())
              ? link.isKnock()
              : null,
          direct ? scheduleOf(link) : null,
          direct && link.getAppointmentId() != null ? link.getExpiresAt() : null,
          direct ? mode.name() : null);
    } finally {
      if (previousTenant == null) {
        TenantContext.clear();
      } else {
        TenantContext.setCurrentTenantData(previousTenant);
      }
    }
  }

  /**
   * Call share link (#1487): 410 once the call is over. {@code temporaryAccount} is effective (the
   * counsellor's setting, and allowed by platform and Träger); {@code admission} follows
   * "Anklopfen" and changes while the call runs. Beratungsstelle, consulting type and topic stay in
   * the context for the entry room's consent and registration (decision pending, #1487); nothing
   * about the call or its conversation is exposed.
   */
  private CallShareContext callShareContext(AgencyInviteLink link) {
    TenantData previousTenant = TenantContext.getCurrentTenantData();
    try {
      TenantContext.setCurrentTenantData(new TenantData(link.getTenantId(), null));
      callShareLinkService.requireUsable(link);
      callShareLinkService.requireDirectInviteAllowed(link);
      var mode = callShareLinkService.effectiveGuestAccountMode(link);
      boolean temporary = mode.offersTemporaryAccounts();
      var settings = temporary ? temporaryAccountSettings.current() : null;
      return new CallShareContext(
          link.getTenantId(),
          link.getAgencyId(),
          link.getConsultingTypeId(),
          link.getTopicId(),
          link.getChatType(),
          temporary,
          (link.isKnock() ? InviteLinkAdmission.KNOCK : InviteLinkAdmission.DIRECT).name(),
          InviteLinkKind.CALL.name(),
          settings == null ? null : settings.hidePasswordField(),
          settings == null ? null : settings.messageRetention().name(),
          mode.name());
    } finally {
      if (previousTenant == null) {
        TenantContext.clear();
      } else {
        TenantContext.setCurrentTenantData(previousTenant);
      }
    }
  }

  /** Public context of a call share link (#1487). */
  public record CallShareContext(
      Long tenantId,
      Long agencyId,
      Integer consultingTypeId,
      Long topicId,
      String chatType,
      boolean temporaryAccount,
      String admission,
      String linkKind,
      @JsonInclude(JsonInclude.Include.NON_NULL) Boolean hidePasswordField,
      @JsonInclude(JsonInclude.Include.NON_NULL) String messageRetention,
      String guestAccountMode) {}

  /**
   * Public context deliberately excludes credentials and invitation administration data, including
   * the owner of a direct link. The direct-link fields are omitted for every other link.
   */
  public record InvitationContext(
      Long tenantId,
      Long agencyId,
      Integer consultingTypeId,
      Long topicId,
      String chatType,
      @JsonInclude(JsonInclude.Include.NON_NULL) Boolean temporaryAccount,
      @JsonInclude(JsonInclude.Include.NON_NULL) String admission,
      @JsonInclude(JsonInclude.Include.NON_NULL) Boolean hidePasswordField,
      @JsonInclude(JsonInclude.Include.NON_NULL) String messageRetention,
      @JsonInclude(JsonInclude.Include.NON_NULL) String accessMode,
      @JsonInclude(JsonInclude.Include.NON_NULL) Boolean knock,
      @JsonInclude(JsonInclude.Include.NON_NULL) String appointmentStartTime,
      @JsonInclude(JsonInclude.Include.NON_NULL) String appointmentEndTime,
      @JsonInclude(JsonInclude.Include.NON_NULL) String callOpensAt,
      @JsonInclude(JsonInclude.Include.NON_NULL) String expiresAt,
      @JsonInclude(JsonInclude.Include.NON_NULL) String guestAccountMode) {

    InvitationContext(
        Long tenantId,
        Long agencyId,
        Integer consultingTypeId,
        Long topicId,
        String chatType,
        Boolean temporaryAccount,
        String admission,
        Boolean hidePasswordField,
        String messageRetention,
        String accessMode,
        Boolean knock,
        DirectInvitationSchedule schedule,
        LocalDateTime expiresAt,
        String guestAccountMode) {
      this(
          tenantId,
          agencyId,
          consultingTypeId,
          topicId,
          chatType,
          temporaryAccount,
          admission,
          hidePasswordField,
          messageRetention,
          accessMode,
          knock,
          schedule == null ? null : iso(schedule.start()),
          schedule == null ? null : iso(schedule.end()),
          schedule == null ? null : iso(schedule.callOpensAt()),
          expiresAt == null ? null : iso(expiresAt),
          guestAccountMode);
    }

    private static String iso(LocalDateTime utc) {
      return utc.atOffset(java.time.ZoneOffset.UTC).toString();
    }
  }

  private DirectInvitationSchedule scheduleOf(AgencyInviteLink link) {
    var invitations = directInvitations == null ? null : directInvitations.getIfAvailable();
    return invitations == null || link.getAppointmentId() == null
        ? null
        : invitations.scheduleOf(link).orElse(null);
  }

  private void requireAppointmentNotCancelled(AgencyInviteLink link) {
    var invitations = directInvitations == null ? null : directInvitations.getIfAvailable();
    if (invitations != null) {
      invitations.requireAppointmentNotCancelled(link);
    }
  }

  /** Calls knock, unless an invitation with an appointment switched "Anklopfen" off (#2252). */
  private static String admissionOf(AgencyInviteLink link) {
    var admission = InviteLinkChatType.valueOf(link.getChatType()).admission();
    if (admission == InviteLinkAdmission.KNOCK
        && link.getAppointmentId() != null
        && !link.isKnock()) {
      admission = InviteLinkAdmission.DIRECT;
    }
    return admission.name();
  }

  /**
   * Validate the token and return a Live Chat session or registration routing metadata. The active
   * link remains reusable until expiry. The frontend initializes its Matrix client.
   *
   * @param chosenUsername the handle a Live Chat guest rolled on the entry page. Required for a
   *     Live Chat link (400 without it, ADR-041); ignored for links that register on the client.
   * @param chosenPassword the password the Live Chat guest rolled with the handle (FE#2988), so
   *     they can sign in again after the automatic sign-out. Optional: without it the guest gets a
   *     random password, as before. Ignored for links that register on the client.
   * @param altchaSolution the solved ALTCHA challenge a Live Chat link asks for while the bot check
   *     is switched on (ORISO-Helm#99). Ignored for links that register on the client.
   */
  @Transactional
  public RedeemContext redeemWithContext(
      String token, String chosenUsername, String chosenPassword, String altchaSolution) {
    return redeem(token, chosenUsername, chosenPassword, altchaSolution);
  }

  @Transactional
  RedeemContext redeem(String token) {
    return redeem(token, null, null, null);
  }

  private RedeemContext redeem(
      String token, String chosenUsername, String chosenPassword, String altchaSolution) {
    // The remote policy reads must not run while the row lock below is held. Read the token
    // unlocked first; status, expiry and the other checks still decide on the locked row.
    var unlockedLink =
        repository
            .findByToken(token)
            .filter(unlocked -> InviteLinkStatus.ACTIVE.name().equals(unlocked.getStatus()))
            .filter(unlocked -> !InviteLinkKind.CALL.name().equals(unlocked.getLinkKind()));
    unlockedLink.ifPresent(this::requireDirectInviteAllowed);
    // The bot check may wait for Redis, so it must not hold up other visitors of this link either.
    boolean botCheckPassed =
        unlockedLink.filter(AgencyInviteLinkService::opensLiveChat).isPresent();
    if (botCheckPassed) {
      altchaService.requireSolved(altchaSolution);
    }
    AgencyInviteLink link =
        repository
            .findByTokenAndStatus(token, InviteLinkStatus.ACTIVE.name())
            .orElseGet(() -> null);

    if (link == null) {
      // A replaced token, or an invitation the sweep closed, still answers 410 (#2252).
      AgencyInviteLink existing = CounsellorDirectLinkService.findForEntry(repository, token);
      if (InviteLinkStatus.USED.name().equals(existing.getStatus())) {
        throw new BadRequestException("Invite link already used");
      }
      if (existing.getAppointmentId() != null) {
        CounsellorDirectLinkService.requireNotExpired(existing);
      }
      rejectPausedLink(existing);
      throw new BadRequestException("Invite link is not active");
    }

    if (InviteLinkKind.CALL.name().equals(link.getLinkKind())) {
      // A call share link opens one running call only (#1487), never a registration context.
      throw new BadRequestException("Not a registration link");
    }
    // An invitation with an appointment: UTC, 410, and its status stays for the sweep (#2252).
    if (link.getAppointmentId() != null) {
      CounsellorDirectLinkService.requireNotExpired(link);
      requireAppointmentNotCancelled(link);
    } else if (link.getExpiresAt() != null && link.getExpiresAt().isBefore(LocalDateTime.now())) {
      link.setStatus(InviteLinkStatus.EXPIRED.name());
      repository.save(link);
      throw new BadRequestException("Invite link expired");
    }
    tenantService.requireOperationalTenant(link.getTenantId());

    Long previousTenant = TenantContext.getCurrentTenant();
    try {
      TenantContext.setCurrentTenant(link.getTenantId());
      // The owner lookup is tenant-filtered and this route runs without a tenant.
      DirectLinkOwner.requireStillServing(consultantRepository, link);

      Integer consultingTypeId = pickConsultingTypeId(link);

      // A Live Chat link binds only to a topic. Redeem creates a real anonymous session for the
      // link's topic and returns it directly — no agency/tenant binding at entry. The client
      // enters the cross-agency/cross-tenant topic queue; binding to a concrete agency/tenant and
      // that agency's data-protection declaration happen only when a live consultant accepts.
      if (InviteLinkChatType.LIVE_CHAT.name().equals(link.getChatType())) {
        // No account, session or room without the bot check, also when the link became usable only
        // between the unlocked read and the lock.
        if (!botCheckPassed) {
          altchaService.requireSolved(altchaSolution);
        }
        var dto = new CreateAnonymousEnquiryDTO(consultingTypeId).mainTopicId(link.getTopicId());
        var session =
            createAnonymousEnquiryFacade.createAnonymousEnquiry(
                dto, true, chosenUsername, chosenPassword);
        // Public Live Chat entry points are reusable until expiry so multiple clients can enter
        // the shared topic queue through the same published link.
        return new RedeemContext(
            session, link.getTenantId(), null, consultingTypeId, link.getTopicId());
      }

      // Registered (non-live-chat) links use the client-side registration path.
      Long agencyId = resolveAgencyIdForRegistration(link, consultingTypeId);

      // Link is reusable until expiry date — stay ACTIVE, do not mark USED.

      return new RedeemContext(
          null, link.getTenantId(), agencyId, consultingTypeId, link.getTopicId());
    } finally {
      if (previousTenant == null) {
        TenantContext.clear();
      } else {
        TenantContext.setCurrentTenant(previousTenant);
      }
    }
  }

  /** An expired link is refused as such later, not with a request to solve a challenge. */
  private static boolean opensLiveChat(AgencyInviteLink link) {
    return InviteLinkChatType.LIVE_CHAT.name().equals(link.getChatType())
        && (link.getExpiresAt() == null || !link.getExpiresAt().isBefore(LocalDateTime.now()));
  }

  private Long resolveAgencyIdForRegistration(AgencyInviteLink link, Integer consultingTypeId) {
    if (link.getAgencyId() != null) {
      return link.getAgencyId();
    }
    List<AgencyDTO> agencies = agencyService.getAgenciesByConsultingType(consultingTypeId);
    if (agencies == null || agencies.isEmpty()) {
      throw new BadRequestException(
          "No agency available for this invite link — set agencyId on the link or configure a topic fallback agency");
    }
    return agencies.stream()
        .filter(agency -> Objects.equals(agency.getTenantId(), link.getTenantId()))
        .filter(
            agency ->
                link.getTopicId() == null
                    || (agency.getTopicIds() != null
                        && agency.getTopicIds().contains(link.getTopicId())))
        .map(AgencyDTO::getId)
        .findFirst()
        .orElseThrow(
            () ->
                new BadRequestException(
                    "No agency in the invite link tenant serves the configured consulting type and topic"));
  }

  private void applyDefaults(CreateInviteLinkCommand cmd) {
    if (isBlank(cmd.getLinkKind())) cmd.setLinkKind(InviteLinkKind.EXTERNAL_INBOUND.name());
    if (isBlank(cmd.getChatType())) cmd.setChatType(InviteLinkChatType.LIVE_CHAT.name());
    if (isBlank(cmd.getAnonymity())) cmd.setAnonymity(InviteLinkAnonymity.FULL.name());
  }

  private void validateEnums(CreateInviteLinkCommand cmd) {
    if (!isValidEnumValue(cmd.getLinkKind(), InviteLinkKind.class)) {
      throw new BadRequestException(
          "linkKind must be one of " + Arrays.toString(InviteLinkKind.values()));
    }
    // Direct links (CHAT/AUDIO/VIDEO) belong to a counsellor: /users/directlinks (#1475).
    if (!InviteLinkChatType.LIVE_CHAT.name().equals(cmd.getChatType())) {
      throw new BadRequestException("chatType must be LIVE_CHAT");
    }
    if (!isValidEnumValue(cmd.getAnonymity(), InviteLinkAnonymity.class)) {
      throw new BadRequestException(
          "anonymity must be one of " + Arrays.toString(InviteLinkAnonymity.values()));
    }
    if (cmd.getNotes() != null && cmd.getNotes().length() > 500) {
      throw new BadRequestException("notes cannot exceed 500 characters");
    }
    if (cmd.getExpiresInDays() != null
        && (cmd.getExpiresInDays() < 1 || cmd.getExpiresInDays() > 365)) {
      throw new BadRequestException("expiresInDays must be between 1 and 365 (or null = never)");
    }
  }

  private void validateConsultantInTenant(String consultantId, Long callerTenantId) {
    var consultant =
        consultantRepository
            .findByIdAndDeleteDateIsNull(consultantId)
            .orElseThrow(() -> new NotFoundException("Consultant %s not found", consultantId));
    if (!Objects.equals(consultant.getTenantId(), callerTenantId)) {
      throw new ForbiddenException("Consultant is outside caller's tenant");
    }
  }

  private Integer pickConsultingTypeId(AgencyInviteLink link) {
    if (link.getConsultingTypeId() != null) {
      return link.getConsultingTypeId();
    }
    List<Integer> ids = consultingTypeService.getAllConsultingTypeIds(link.getTenantId());
    if (ids == null || ids.isEmpty()) {
      throw new InternalServerErrorException(
          "No consulting types configured for tenant " + link.getTenantId());
    }
    return ids.get(0);
  }

  /**
   * An invitation with an appointment is left to the expiry sweep (ORISO-Frontend#2252): it only
   * closes ACTIVE ones, and closing removes the guests; marked EXPIRED here it would skip both.
   */
  private AgencyInviteLink autoExpireIfNeeded(AgencyInviteLink link) {
    if (InviteLinkStatus.ACTIVE.name().equals(link.getStatus())
        && link.getAppointmentId() == null
        && link.getExpiresAt() != null
        && link.getExpiresAt().isBefore(LocalDateTime.now())) {
      link.setStatus(InviteLinkStatus.EXPIRED.name());
      repository.save(link);
    }
    return link;
  }

  private Long requireCallerTenantId() {
    Long callerTenantId = resolveCallerTenantId();
    if (callerTenantId == null) {
      throw new ForbiddenException("No tenant context — caller must be tenant-scoped");
    }
    return callerTenantId;
  }

  /** The platform picks the Träger with the X-Tenant-Id header; everybody else has their own. */
  private Long resolveCallerTenantId() {
    var reach = adminScope.current();
    return reach instanceof AdminScope.Platform ? resolveTenantFromHeader() : reach.tenantId();
  }

  private Long resolveTenantFromHeader() {
    try {
      ServletRequestAttributes attrs =
          (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
      if (attrs == null) return null;
      HttpServletRequest request = attrs.getRequest();
      String header = request.getHeader("X-Tenant-Id");
      if (header == null || header.isBlank()) return null;
      long tenantId = Long.parseLong(header.trim());
      return tenantId > 0 ? tenantId : null;
    } catch (Exception ex) {
      return null;
    }
  }

  private String generateToken() {
    byte[] buf = new byte[TOKEN_BYTES];
    RANDOM.nextBytes(buf);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
  }

  private static <E extends Enum<E>> boolean isValidEnumValue(String value, Class<E> cls) {
    try {
      Enum.valueOf(cls, value);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private static boolean isBlank(String s) {
    return s == null || s.trim().isEmpty();
  }

  private static int clampSize(int size) {
    if (size < 1) {
      return 20;
    }
    return Math.min(size, 100);
  }

  /** Service-layer carrier for a create request. */
  public static class CreateInviteLinkCommand {
    private Long agencyId;
    private Long topicId;
    private String linkKind;
    private String chatType;
    private String anonymity;
    private String consultantId;
    private String notes;
    private Long expiresInDays;

    public Long getAgencyId() {
      return agencyId;
    }

    public void setAgencyId(Long agencyId) {
      this.agencyId = agencyId;
    }

    public Long getTopicId() {
      return topicId;
    }

    public void setTopicId(Long topicId) {
      this.topicId = topicId;
    }

    public String getLinkKind() {
      return linkKind;
    }

    public void setLinkKind(String linkKind) {
      this.linkKind = linkKind;
    }

    public String getChatType() {
      return chatType;
    }

    public void setChatType(String chatType) {
      this.chatType = chatType;
    }

    public String getAnonymity() {
      return anonymity;
    }

    public void setAnonymity(String anonymity) {
      this.anonymity = anonymity;
    }

    public String getConsultantId() {
      return consultantId;
    }

    public void setConsultantId(String consultantId) {
      this.consultantId = consultantId;
    }

    public String getNotes() {
      return notes;
    }

    public void setNotes(String notes) {
      this.notes = notes;
    }

    public Long getExpiresInDays() {
      return expiresInDays;
    }

    public void setExpiresInDays(Long expiresInDays) {
      this.expiresInDays = expiresInDays;
    }
  }

  /** Redeem metadata for the controller response (session is null for legacy redeem). */
  public static class RedeemContext {
    private final CreateAnonymousEnquiryResponseDTO session;
    private final Long tenantId;
    private final Long agencyId;
    private final Integer consultingTypeId;
    private final Long topicId;

    public RedeemContext(
        CreateAnonymousEnquiryResponseDTO session,
        Long tenantId,
        Long agencyId,
        Integer consultingTypeId,
        Long topicId) {
      this.session = session;
      this.tenantId = tenantId;
      this.agencyId = agencyId;
      this.consultingTypeId = consultingTypeId;
      this.topicId = topicId;
    }

    public CreateAnonymousEnquiryResponseDTO getSession() {
      return session;
    }

    public Long getTenantId() {
      return tenantId;
    }

    public Long getAgencyId() {
      return agencyId;
    }

    public Integer getConsultingTypeId() {
      return consultingTypeId;
    }

    public Long getTopicId() {
      return topicId;
    }
  }
}
