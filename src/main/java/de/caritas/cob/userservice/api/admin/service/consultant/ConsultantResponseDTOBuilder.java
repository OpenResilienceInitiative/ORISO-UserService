package de.caritas.cob.userservice.api.admin.service.consultant;

import static java.util.Objects.requireNonNull;
import static org.springframework.hateoas.server.mvc.WebMvcLinkBuilder.methodOn;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAdminResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantLinks;
import de.caritas.cob.userservice.api.adapters.web.dto.HalLink;
import de.caritas.cob.userservice.api.adapters.web.dto.HalLink.MethodEnum;
import de.caritas.cob.userservice.api.adapters.web.dto.TopicPermissionDTO;
import de.caritas.cob.userservice.api.admin.hallink.HalLinkBuilder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.service.consultant.ConsultantChatIdentityService;
import de.caritas.cob.userservice.generated.api.adapters.web.controller.UseradminApi;

/**
 * Builder class to generate a {@link ConsultantAdminResponseDTO} containing available hal links and
 * result of {@link ConsultantDTO} element.
 */
public class ConsultantResponseDTOBuilder implements HalLinkBuilder {

  private final Consultant consultant;

  /**
   * Whether {@code adminRemarks} may be exposed. Defaults to {@code false} (fail closed): only
   * callers that verified tenant-level admin access opt in via {@link
   * #includeAdminRemarks(boolean)}.
   */
  private boolean includeAdminRemarks;

  private ConsultantResponseDTOBuilder(Consultant consultant) {
    this.consultant = requireNonNull(consultant);
  }

  /**
   * Opts into exposing {@code adminRemarks} for tenant-level admin callers.
   *
   * @param includeAdminRemarks true if the caller may read admin remarks
   * @return this builder
   */
  public ConsultantResponseDTOBuilder includeAdminRemarks(boolean includeAdminRemarks) {
    this.includeAdminRemarks = includeAdminRemarks;
    return this;
  }

  /**
   * Creates the {@link ConsultantResponseDTOBuilder} instance.
   *
   * @param consultant the source consultant
   * @return a instance of {@link ConsultantResponseDTOBuilder}
   */
  public static ConsultantResponseDTOBuilder getInstance(Consultant consultant) {
    return new ConsultantResponseDTOBuilder(consultant);
  }

  /**
   * Generates the {@link ConsultantAdminResponseDTO} containing the {@link ConsultantDTO} resource
   * and navigation hal links.
   *
   * @return the generated {@link ConsultantAdminResponseDTO}
   */
  public ConsultantAdminResponseDTO buildResponseDTO() {
    var consultantLinks =
        new ConsultantLinks()
            .self(buildSelfLink())
            .update(buildUpdateLink())
            .delete(buildDeleteLink())
            .agencies(buildAgenciesLink())
            .addAgency(buildAddAgencyLink());

    return new ConsultantAdminResponseDTO()
        .embedded(buildConsultantDTO(consultant))
        .links(consultantLinks);
  }

  private ConsultantDTO buildConsultantDTO(Consultant consultant) {
    return new ConsultantDTO()
        .id(consultant.getId())
        .username(consultant.getUsername())
        .firstname(consultant.getFirstName())
        .lastname(consultant.getLastName())
        .email(consultant.getEmail())
        .formalLanguage(consultant.isLanguageFormal())
        .teamConsultant(consultant.isTeamConsultant())
        .absent(consultant.isAbsent())
        .absenceMessage(consultant.getAbsenceMessage())
        .createDate(String.valueOf(consultant.getCreateDate()))
        .updateDate(String.valueOf(consultant.getUpdateDate()))
        .deleteDate(String.valueOf(consultant.getDeleteDate()))
        .deletionImmediate(consultant.isDeletionImmediate())
        .status(String.valueOf(consultant.getStatus()))
        .tenantId(consultant.getTenantId() != null ? consultant.getTenantId().intValue() : null)
        .internalDisplayName(consultant.getInternalDisplayName())
        .salutation(consultant.getSalutation())
        .position(consultant.getPosition())
        .title(consultant.getTitle())
        .adminRemarks(includeAdminRemarks ? consultant.getAdminRemarks() : null)
        .publicSlug(consultant.getPublicSlug())
        .pendingPublicSlug(consultant.getPendingPublicSlug())
        .publicSlugStatus(
            consultant.getPublicSlugStatus() != null
                ? ConsultantDTO.PublicSlugStatusEnum.fromValue(
                    consultant.getPublicSlugStatus().name())
                : null)
        .avatarKind(
            consultant.getAvatarKind() != null
                ? ConsultantDTO.AvatarKindEnum.fromValue(consultant.getAvatarKind().name())
                : null)
        .avatarId(consultant.getAvatarId())
        .topicPermission(
            consultant.getTopicPermission() != null
                ? TopicPermissionDTO.fromValue(consultant.getTopicPermission().name())
                : null)
        .isSupervisor(consultant.isSupervisor())
        .assignedSupervisorId(consultant.getAssignedSupervisorId())
        // A consultant with no chat identity was created while the chat server was
        // unreachable. Creation stays successful on purpose, so this is the only place the
        // administrator can learn that the account is not usable for counselling yet.
        .chatIdentityStatus(
            ConsultantChatIdentityService.hasChatIdentity(consultant)
                ? ConsultantDTO.ChatIdentityStatusEnum.PROVISIONED
                : ConsultantDTO.ChatIdentityStatusEnum.MISSING);
  }

  private HalLink buildSelfLink() {
    return buildHalLink(
        methodOn(UseradminApi.class).getConsultant(this.consultant.getId()), MethodEnum.GET);
  }

  private HalLink buildUpdateLink() {
    return buildHalLink(
        methodOn(UseradminApi.class).updateConsultant(this.consultant.getId(), null),
        MethodEnum.PUT);
  }

  private HalLink buildDeleteLink() {
    return buildHalLink(
        methodOn(UseradminApi.class).markConsultantForDeletion(this.consultant.getId(), false),
        MethodEnum.DELETE);
  }

  private HalLink buildAgenciesLink() {
    return buildHalLink(
        methodOn(UseradminApi.class).getConsultantAgencies(this.consultant.getId()),
        MethodEnum.GET);
  }

  private HalLink buildAddAgencyLink() {
    return buildHalLink(
        methodOn(UseradminApi.class).createConsultantAgency(this.consultant.getId(), null),
        MethodEnum.POST);
  }
}
