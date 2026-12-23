package de.caritas.cob.userservice.api.conversation.facade;

import static de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason.PASSWORD_NOT_VALID;
import static org.apache.commons.lang3.BooleanUtils.isFalse;

import de.caritas.cob.userservice.api.adapters.web.dto.CreateAnonymousEnquiryDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.CreateAnonymousEnquiryResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.conversation.service.user.anonymous.AnonymousUsernameRegistry;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.facade.CreateUserFacade;
import de.caritas.cob.userservice.api.helper.PasswordPolicy;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.manager.consultingtype.ConsultingTypeManager;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.service.legal.LiveChatCentreGate;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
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
  private final @NonNull LiveChatCentreGate liveChatCentreGate;

  private static final String DEFAULT_ANONYMOUS_POSTCODE = "00000";

  /**
   * @param skipConsultingTypeAnonymousCheck when {@code true} the consulting-type-level "anonymous
   *     conversation allowed" gate is skipped. Used by invite-link redeem, where the link itself is
   *     explicitly anonymous and the consulting type may not enable anonymous chats globally.
   * @param chosenUsername the handle the guest rolled on the entry page. Required: only the
   *     Frontend rolls names (ADR-041), so a missing one is refused (400), as is a handle the
   *     generator cannot produce; a taken one is reported (409) — always before anything is
   *     created.
   * @param chosenPassword the password the guest rolled next to the handle, so they can sign in
   *     again after the automatic sign-out and return to the same chat (FE#2988). Optional: without
   *     one the guest gets a random password nobody knows (the behaviour before FE#2988). A given
   *     one must meet {@link PasswordPolicy}, or the request is refused (400, {@code X-Reason:
   *     PASSWORD_NOT_VALID}) before anything is created. Never logged or echoed.
   */
  public CreateAnonymousEnquiryResponseDTO createAnonymousEnquiry(
      CreateAnonymousEnquiryDTO createAnonymousEnquiryDTO,
      boolean skipConsultingTypeAnonymousCheck,
      String chosenUsername,
      String chosenPassword) {

    tenantService.requireOperationalTenant(TenantContext.getCurrentTenant());
    if (!skipConsultingTypeAnonymousCheck) {
      checkIfConsultingTypeHasAnonymousConsulting(createAnonymousEnquiryDTO.getConsultingType());
    }

    dpaPolicy.requireForTenant(TenantContext.getCurrentTenant());
    liveChatCentreGate.requireServingCentre(createAnonymousEnquiryDTO.getMainTopicId());
    var userDto = buildUserDto(createAnonymousEnquiryDTO, chosenUsername, chosenPassword);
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

  private static final int MAX_GUEST_PASSWORD_LENGTH = 128;

  /** A guest without a password of their own: the server rolls one nobody learns. */
  public CreateAnonymousEnquiryResponseDTO createAnonymousEnquiry(
      CreateAnonymousEnquiryDTO createAnonymousEnquiryDTO,
      boolean skipConsultingTypeAnonymousCheck,
      String chosenUsername) {
    return createAnonymousEnquiry(
        createAnonymousEnquiryDTO, skipConsultingTypeAnonymousCheck, chosenUsername, null);
  }

  private void checkIfConsultingTypeHasAnonymousConsulting(int consultingTypeId) {
    var consultingTypeSettings = consultingTypeManager.getConsultingTypeSettings(consultingTypeId);

    if (isFalse(consultingTypeSettings.getIsAnonymousConversationAllowed())) {
      throw new BadRequestException("Consulting type does not support anonymous conversations.");
    }
  }

  private UserDTO buildUserDto(
      CreateAnonymousEnquiryDTO createAnonymousEnquiryDTO,
      String chosenUsername,
      String chosenPassword) {
    if (chosenUsername == null || chosenUsername.isBlank()) {
      // ADR-041: the server never rolls a guest name, and never falls back to anon_N.
      throw new BadRequestException("A guest name rolled by the client is required");
    }
    // #2988 review: a public field, so also an upper bound and no blank-only value, before
    // Keycloak sees it.
    if (chosenPassword != null
        && (!PasswordPolicy.isLongEnough(chosenPassword)
            || chosenPassword.length() > MAX_GUEST_PASSWORD_LENGTH
            || chosenPassword.isBlank())) {
      // Same rule and reason as a password the identity provider refuses; the text never holds it.
      throw new CustomValidationHttpStatusException(PASSWORD_NOT_VALID, HttpStatus.BAD_REQUEST);
    }
    var username = usernameRegistry.claimChosenUsername(chosenUsername);
    return UserDTO.builder()
        .consultingType(String.valueOf(createAnonymousEnquiryDTO.getConsultingType()))
        .username(username)
        .password(chosenPassword != null ? chosenPassword : userHelper.getRandomPassword())
        .postcode(DEFAULT_ANONYMOUS_POSTCODE)
        .termsAccepted("true")
        .mainTopicId(createAnonymousEnquiryDTO.getMainTopicId())
        .consultantId(createAnonymousEnquiryDTO.getConsultantId())
        .build();
  }
}
