package de.caritas.cob.userservice.api.facade;

import static java.util.Objects.nonNull;
import static org.apache.commons.lang3.BooleanUtils.isTrue;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

import com.google.common.collect.Lists;
import de.caritas.cob.userservice.api.adapters.web.dto.NewRegistrationDto;
import de.caritas.cob.userservice.api.adapters.web.dto.NewRegistrationResponseDto;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserRegistrationDTO;
import de.caritas.cob.userservice.api.exception.MissingConsultingTypeException;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.manager.consultingtype.ConsultingTypeManager;
import de.caritas.cob.userservice.api.model.NewSessionValidationConstraint;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserAgency;
import de.caritas.cob.userservice.consultingtypeservice.generated.web.model.ExtendedConsultingTypeResponseDTO;
import java.util.List;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** Facade to encapsulate the steps to initialize a new consulting type. */
@Service
@RequiredArgsConstructor
@Slf4j
public class CreateNewSessionFacade {

  private final @NonNull ConsultingTypeManager consultingTypeManager;
  private final @NonNull CreateUserChatRelationFacade createUserChatRelationFacade;
  private final @NonNull CreateSessionFacade createSessionFacade;

  public NewRegistrationResponseDto initializeNewSession(
      UserRegistrationDTO userRegistrationDTO, User user) {
    return initializeNewSession(
        userRegistrationDTO,
        user,
        Lists.newArrayList(NewSessionValidationConstraint.ONE_SESSION_PER_CONSULTING_TYPE));
  }

  /**
   * Initializes the new consulting type settings and creates a session or a chat-agency relation
   * depending on its type. This method should be used for new consulting type registrations.
   *
   * @param userRegistrationDTO {@link UserRegistrationDTO}
   * @param user {@link User}
   * @return session ID of created session (if not consulting id refers to a group only consulting
   *     type)
   */
  public NewRegistrationResponseDto initializeNewSession(
      UserRegistrationDTO userRegistrationDTO,
      User user,
      List<NewSessionValidationConstraint> validationConstraints) {
    try {
      var extendedConsultingTypeResponseDTO =
          consultingTypeManager.getConsultingTypeSettings(userRegistrationDTO.getConsultingType());

      return createSessionOrChat(
          userRegistrationDTO, user, extendedConsultingTypeResponseDTO, validationConstraints);
    } catch (MissingConsultingTypeException | IllegalArgumentException e) {
      throw new BadRequestException(e.getMessage(), e);
    }
  }

  /**
   * Initializes the new consulting type settings and creates a session or a chat-agency relation
   * depending on its type. This method should be used for new user account registrations.
   *
   * @param userRegistrationDTO {@link UserRegistrationDTO}
   * @param user {@link User}
   * @param extendedConsultingTypeResponseDTO {@link ExtendedConsultingTypeResponseDTO}
   */
  public NewRegistrationResponseDto initializeNewSession(
      UserRegistrationDTO userRegistrationDTO,
      User user,
      ExtendedConsultingTypeResponseDTO extendedConsultingTypeResponseDTO) {

    return createSessionOrChat(
        userRegistrationDTO,
        user,
        extendedConsultingTypeResponseDTO,
        Lists.newArrayList(NewSessionValidationConstraint.ONE_SESSION_PER_CONSULTING_TYPE));
  }

  /**
   * The shared conversation of a direct invitation with an appointment (ORISO-Frontend#2252):
   * always a new conversation assigned to the counsellor, never the person's existing one.
   */
  public NewRegistrationResponseDto initializeAppointmentSession(
      NewRegistrationDto registration, User user) {
    try {
      var consultingType =
          consultingTypeManager.getConsultingTypeSettings(registration.getConsultingType());
      return createSessionFacade.createNewDirectUserSession(
          registration.getConsultantId(), convertToUserDTO(registration), user, consultingType);
    } catch (MissingConsultingTypeException | IllegalArgumentException e) {
      throw new BadRequestException(e.getMessage(), e);
    }
  }

  private NewRegistrationResponseDto createSessionOrChat(
      UserRegistrationDTO userRegistrationDTO,
      User user,
      ExtendedConsultingTypeResponseDTO extendedConsultingTypeResponseDTO,
      List<NewSessionValidationConstraint> validationConstraints) {

    createSessionFacade.refuseStaffAtAnotherTenant(
        convertToUserDTO(userRegistrationDTO), user, extendedConsultingTypeResponseDTO);

    if (isNotBlank(userRegistrationDTO.getConsultantId())) {
      return createSessionFacade.createDirectUserSession(
          userRegistrationDTO.getConsultantId(),
          convertToUserDTO(userRegistrationDTO),
          user,
          extendedConsultingTypeResponseDTO);
    }

    // The membership goes first: if it cannot be saved, no session is left to block the next
    // attempt. If the session is refused, a membership made here is taken back.
    var groupChat = extendedConsultingTypeResponseDTO.getGroupChat();
    Optional<UserAgency> newMembership =
        nonNull(groupChat) && isTrue(groupChat.getIsGroupChat())
            ? createUserChatRelationFacade.initializeUserChatAgencyRelation(
                convertToUserDTO(userRegistrationDTO), user)
            : Optional.empty();
    try {
      var sessionId =
          createSessionFacade.createUserSession(
              convertToUserDTO(userRegistrationDTO),
              user,
              extendedConsultingTypeResponseDTO,
              validationConstraints);
      return new NewRegistrationResponseDto().sessionId(sessionId).status(HttpStatus.CREATED);
    } catch (RuntimeException refused) {
      newMembership.ifPresent(createUserChatRelationFacade::withdraw);
      throw refused;
    }
  }

  private UserDTO convertToUserDTO(UserRegistrationDTO userRegistrationDTO) {
    if (userRegistrationDTO instanceof NewRegistrationDto) {
      var userDTO = new UserDTO();
      userDTO.setAgencyId(userRegistrationDTO.getAgencyId());
      userDTO.setPostcode(userRegistrationDTO.getPostcode());
      userDTO.setConsultingType(userRegistrationDTO.getConsultingType());
      userDTO.setMainTopicId(userRegistrationDTO.getMainTopicId());
      userDTO.setUserGender(userRegistrationDTO.getUserGender());
      userDTO.setAge(String.valueOf(userRegistrationDTO.getUserAge()));
      userDTO.setCounsellingRelation(userRegistrationDTO.getCounsellingRelation());
      userDTO.setTopicIds(userRegistrationDTO.getTopicIds());
      userDTO.setMainTopicId(userRegistrationDTO.getMainTopicId());
      return userDTO;
    }

    return (UserDTO) userRegistrationDTO;
  }
}
