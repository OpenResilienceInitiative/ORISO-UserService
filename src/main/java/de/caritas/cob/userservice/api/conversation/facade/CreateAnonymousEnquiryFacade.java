package de.caritas.cob.userservice.api.conversation.facade;

import static org.apache.commons.lang3.BooleanUtils.isFalse;

import de.caritas.cob.userservice.api.adapters.web.dto.CreateAnonymousEnquiryDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateAnonymousEnquiryResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.conversation.service.user.anonymous.AnonymousUsernameRegistry;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.facade.CreateUserFacade;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.manager.consultingtype.ConsultingTypeManager;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Opens a live chat for a guest. The guest account itself is created by the one registration entry,
 * {@link CreateUserFacade}; this facade only decides whether a guest may enter and under which
 * name.
 */
@Service
@RequiredArgsConstructor
public class CreateAnonymousEnquiryFacade {

  private final @NonNull CreateUserFacade createUserFacade;
  private final @NonNull de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy
      dpaPolicy;
  private final @NonNull AnonymousUsernameRegistry usernameRegistry;
  private final @NonNull UserHelper userHelper;
  private final @NonNull ConsultingTypeManager consultingTypeManager;
  private final @NonNull de.caritas.cob.userservice.api.admin.service.tenant.TenantService
      tenantService;

  private static final String DEFAULT_ANONYMOUS_POSTCODE = "00000";

  /**
   * @param skipConsultingTypeAnonymousCheck when {@code true} the consulting-type-level "anonymous
   *     conversation allowed" gate is skipped. Used by invite-link redeem, where the link itself is
   *     explicitly anonymous and the consulting type may not enable anonymous chats globally.
   * @param chosenUsername the handle the guest rolled on the entry page. Required: only the
   *     Frontend rolls names (ADR-041), so a missing one is refused (400), as is a handle the
   *     generator cannot produce; a taken one is reported (409) — always before anything is
   *     created.
   */
  public CreateAnonymousEnquiryResponseDTO createAnonymousEnquiry(
      CreateAnonymousEnquiryDTO createAnonymousEnquiryDTO,
      boolean skipConsultingTypeAnonymousCheck,
      String chosenUsername) {

    tenantService.requireOperationalTenant(TenantContext.getCurrentTenant());
    if (!skipConsultingTypeAnonymousCheck) {
      checkIfConsultingTypeHasAnonymousConsulting(createAnonymousEnquiryDTO.getConsultingType());
    }

    dpaPolicy.requireForTenant(TenantContext.getCurrentTenant());
    var userDto = buildUserDto(createAnonymousEnquiryDTO, chosenUsername);
    var guest =
        createUserFacade.createUserAccountWithInitializedConsultingType(
            userDto, RegistrationType.ANONYMOUS);

    return new CreateAnonymousEnquiryResponseDTO()
        .userName(userDto.getUsername())
        .accessToken(guest.login().accessToken())
        .refreshToken(guest.login().refreshToken())
        .expiresIn(guest.login().expiresIn())
        .refreshExpiresIn(guest.login().refreshExpiresIn())
        .sessionId(guest.sessionId());
  }

  private void checkIfConsultingTypeHasAnonymousConsulting(int consultingTypeId) {
    var consultingTypeSettings = consultingTypeManager.getConsultingTypeSettings(consultingTypeId);

    if (isFalse(consultingTypeSettings.getIsAnonymousConversationAllowed())) {
      throw new BadRequestException("Consulting type does not support anonymous conversations.");
    }
  }

  private UserDTO buildUserDto(
      CreateAnonymousEnquiryDTO createAnonymousEnquiryDTO, String chosenUsername) {
    if (chosenUsername == null || chosenUsername.isBlank()) {
      // ADR-041: the server never rolls a guest name, and never falls back to anon_N.
      throw new BadRequestException("A guest name rolled by the client is required");
    }
    var username = usernameRegistry.claimChosenUsername(chosenUsername);
    return UserDTO.builder()
        .consultingType(String.valueOf(createAnonymousEnquiryDTO.getConsultingType()))
        .username(username)
        .password(userHelper.getRandomPassword())
        .postcode(DEFAULT_ANONYMOUS_POSTCODE)
        .termsAccepted("true")
        .mainTopicId(createAnonymousEnquiryDTO.getMainTopicId())
        .consultantId(createAnonymousEnquiryDTO.getConsultantId())
        .build();
  }
}
