package de.caritas.cob.userservice.api.service.agencyinvitelink;

import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.model.AgencyInviteLink;
import de.caritas.cob.userservice.api.model.GuestAccountMode;
import de.caritas.cob.userservice.api.port.out.AgencyInviteLinkRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.Objects;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Validates counsellor direct links and links to a running call before Keycloak or Matrix account
 * creation (ADR-029 §3).
 */
@Component
@RequiredArgsConstructor
public class TemporaryAccountLinkResolver {

  private final @NonNull AgencyInviteLinkRepository repository;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull DirectInvitePolicy directInvitePolicy;
  private final @NonNull CallShareLinkService callShareLinks;
  private final @NonNull GuestAccountModePolicy guestAccountModes;
  private final @NonNull ObjectProvider<DirectInvitationService> directInvitations;

  /**
   * The link a registration came through and the guest account mode it admits the guest under
   * (#1662): the link's mode as capped now. A temporary account stores it as the mode it entered
   * under.
   */
  public record Entry(AgencyInviteLink link, GuestAccountMode mode) {}

  /** The direct link the registration names, or empty for every other registration. */
  public Optional<AgencyInviteLink> resolve(UserDTO userDTO) {
    return resolveEntry(userDTO).map(Entry::link);
  }

  /** {@link #resolve} with the mode the registration enters under. */
  public Optional<Entry> resolveEntry(UserDTO userDTO) {
    if (isBlank(userDTO.getDirectLinkToken())) {
      return Optional.empty();
    }
    if (userDTO.getGroupChatId() != null || userDTO.isConsultantSet()) {
      throw new BadRequestException(
          "A direct link cannot be combined with a group invite or a consultant link.");
    }
    var link =
        repository
            .findByToken(userDTO.getDirectLinkToken())
            .orElseThrow(
                () ->
                    // A token replaced by "Neuen Link senden" reads as expired (#2252).
                    repository.findFirstByPreviousToken(userDTO.getDirectLinkToken()).isPresent()
                        ? new DirectLinkExpiredException()
                        : new ForbiddenException("The direct link is not valid"));
    if (InviteLinkKind.CALL.name().equals(link.getLinkKind())) {
      return Optional.of(new Entry(link, requireCallRegistration(link, userDTO)));
    }
    if (!InviteLinkKind.COUNSELLOR.name().equals(link.getLinkKind())
        || !InviteLinkChatType.isDirectMedium(link.getChatType())) {
      throw new ForbiddenException("The direct link is not valid");
    }
    if (InviteLinkStatus.DISABLED.name().equals(link.getStatus())) {
      throw new DirectLinkInactiveException();
    }
    // The one expiry decision, in UTC (410 DIRECT_LINK_EXPIRED); here only the status is left.
    CounsellorDirectLinkService.requireNotExpired(link);
    var invitations = directInvitations == null ? null : directInvitations.getIfAvailable();
    if (invitations != null) {
      invitations.requireAppointmentNotCancelled(link);
    }
    if (!InviteLinkStatus.ACTIVE.name().equals(link.getStatus())) {
      throw new BadRequestException("Invite link expired");
    }
    // #1662: the link's mode, capped by what the platform and the Träger allow now.
    var mode =
        guestAccountModes.cap(
            link.getTenantId(),
            link.getAgencyId(),
            InviteLinkChatType.valueOf(link.getChatType()),
            link.effectiveGuestAccountMode());
    requireAdmittedAccountType(userDTO, mode);
    var registrationTenant = TenantContext.getCurrentTenant();
    if (registrationTenant != null && !Objects.equals(registrationTenant, link.getTenantId())) {
      throw new ForbiddenException("Invite link belongs to another tenant");
    }
    if (!directInvitePolicy.allows(
        link.getTenantId(), link.getAgencyId(), InviteLinkChatType.valueOf(link.getChatType()))) {
      throw new DirectLinkInactiveException();
    }
    DirectLinkOwner.requireStillServing(consultantRepository, link);
    return Optional.of(new Entry(link, mode));
  }

  private GuestAccountMode requireCallRegistration(AgencyInviteLink link, UserDTO userDTO) {
    if (link.getTenantId() == null
        || !Objects.equals(TenantContext.getCurrentTenant(), link.getTenantId())
        || link.getAgencyId() == null
        || !Objects.equals(link.getAgencyId(), userDTO.getAgencyId())
        || link.getConsultingTypeId() == null
        || !link.getConsultingTypeId().toString().equals(userDTO.getConsultingType())
        || !Objects.equals(link.getTopicId(), userDTO.getMainTopicId())) {
      throw new ForbiddenException("Registration does not match the call invitation");
    }
    if (!"true".equals(userDTO.getTermsAccepted())) {
      throw new BadRequestException("The terms must be accepted before joining the call");
    }
    callShareLinks.requireUsable(link);
    callShareLinks.requireDirectInviteAllowed(link);
    var mode = callShareLinks.effectiveGuestAccountMode(link);
    requireAdmittedAccountType(userDTO, mode);
    return mode;
  }

  /**
   * #1662: TEMPORARY takes only temporary registrations, PERMANENT only permanent ones,
   * GUEST_CHOOSES both.
   */
  private static void requireAdmittedAccountType(UserDTO userDTO, GuestAccountMode mode) {
    if (!mode.admits(userDTO.isTemporary())) {
      throw new BadRequestException(
          mode == GuestAccountMode.TEMPORARY
              ? "This direct link creates temporary accounts."
              : "This direct link does not create temporary accounts.");
    }
  }
}
