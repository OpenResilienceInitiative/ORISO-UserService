package de.caritas.cob.userservice.api.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.common.collect.Lists;
import de.caritas.cob.userservice.api.adapters.web.dto.NewRegistrationDto;
import de.caritas.cob.userservice.api.adapters.web.dto.NewRegistrationResponseDto;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.exception.MissingConsultingTypeException;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.facade.rollback.RollbackFacade;
import de.caritas.cob.userservice.api.manager.consultingtype.ConsultingTypeManager;
import de.caritas.cob.userservice.api.model.NewSessionValidationConstraint;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserAgency;
import de.caritas.cob.userservice.api.service.UserAgencyService;
import de.caritas.cob.userservice.consultingtypeservice.generated.web.model.ExtendedConsultingTypeResponseDTO;
import java.util.List;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.auditing.AuditingHandler;
import org.springframework.http.HttpStatus;

@ExtendWith(MockitoExtension.class)
class CreateNewSessionFacadeTest {

  private static final String CONSULTANT_ID = "consultant-1";
  private static final String CONSULTING_TYPE = "0";
  private static final Long AGENCY_ID = 15L;
  private static final String POSTCODE = "79098";

  private final EasyRandom easyRandom = new EasyRandom();

  @Mock private ConsultingTypeManager consultingTypeManager;
  @Mock private CreateUserChatRelationFacade createUserChatRelationFacade;
  @Mock private CreateSessionFacade createSessionFacade;
  @Mock private User user;
  @InjectMocks private CreateNewSessionFacade createNewSessionFacade;

  private UserDTO userDto(String consultantId) {
    var userDTO = new UserDTO();
    userDTO.setConsultingType(CONSULTING_TYPE);
    userDTO.setAgencyId(AGENCY_ID);
    userDTO.setPostcode(POSTCODE);
    userDTO.setConsultantId(consultantId);
    return userDTO;
  }

  private ExtendedConsultingTypeResponseDTO consultingTypeWithGroupChat(boolean isGroupChat) {
    var dto = easyRandom.nextObject(ExtendedConsultingTypeResponseDTO.class);
    dto.getGroupChat().setIsGroupChat(isGroupChat);
    return dto;
  }

  private ExtendedConsultingTypeResponseDTO consultingTypeWithoutGroupChat() {
    var dto = easyRandom.nextObject(ExtendedConsultingTypeResponseDTO.class);
    dto.setGroupChat(null);
    return dto;
  }

  @Test
  void initializeNewSession_Should_createDirectSession_When_consultantIdIsPresent() {
    var extended = consultingTypeWithoutGroupChat();
    when(consultingTypeManager.getConsultingTypeSettings(anyString())).thenReturn(extended);
    var directResponse = new NewRegistrationResponseDto().sessionId(99L).status(HttpStatus.CREATED);
    when(createSessionFacade.createDirectUserSession(
            eq(CONSULTANT_ID), any(UserDTO.class), eq(user), eq(extended)))
        .thenReturn(directResponse);

    var result = createNewSessionFacade.initializeNewSession(userDto(CONSULTANT_ID), user);

    assertThat(result.getSessionId()).isEqualTo(99L);
    verify(createSessionFacade, never()).createUserSession(any(), any(), any(), anyList());
    verifyNoInteractions(createUserChatRelationFacade);
  }

  @Test
  void
      initializeNewSession_Should_initializeChatRelationAndCreateSession_When_consultingTypeIsGroupChat() {
    var extended = consultingTypeWithGroupChat(true);
    when(consultingTypeManager.getConsultingTypeSettings(anyString())).thenReturn(extended);
    when(createSessionFacade.createUserSession(
            any(UserDTO.class), eq(user), eq(extended), anyList()))
        .thenReturn(77L);

    var result = createNewSessionFacade.initializeNewSession(userDto(null), user);

    assertThat(result.getSessionId()).isEqualTo(77L);
    assertThat(result.getStatus()).isEqualTo(HttpStatus.CREATED);
    verify(createUserChatRelationFacade)
        .initializeUserChatAgencyRelation(any(UserDTO.class), eq(user));
    verify(createSessionFacade)
        .createUserSession(any(UserDTO.class), eq(user), eq(extended), anyList());
    verify(createSessionFacade, never()).createDirectUserSession(anyString(), any(), any(), any());
  }

  /** CodeRabbit on #2046: a session without its membership would block every further attempt. */
  @Test
  void initializeNewSession_Should_createNoSession_When_theMembershipCannotBeSaved() {
    var userAgencyService = org.mockito.Mockito.mock(UserAgencyService.class);
    when(userAgencyService.saveUserAgency(any()))
        .thenThrow(new InternalServerErrorException("database"));

    assertThatThrownBy(() -> requestAtGroupCentre(userAgencyService))
        .isInstanceOf(InternalServerErrorException.class);

    verify(createSessionFacade, never()).createUserSession(any(), any(), any(), anyList());
  }

  @Test
  void initializeNewSession_Should_leaveNoNewMembership_When_theSessionIsRefused() {
    var userAgencyService = org.mockito.Mockito.mock(UserAgencyService.class);
    var refusal = new BadRequestException("refused");
    when(createSessionFacade.createUserSession(any(), any(), any(), anyList())).thenThrow(refusal);
    org.mockito.Mockito.doThrow(new InternalServerErrorException("database"))
        .when(userAgencyService)
        .deleteUserAgency(any());

    // The reason of the refusal is what the caller has to see, whatever the clean-up does.
    assertThatThrownBy(() -> requestAtGroupCentre(userAgencyService)).isSameAs(refusal);

    var saved = ArgumentCaptor.forClass(UserAgency.class);
    verify(userAgencyService).saveUserAgency(saved.capture());
    verify(userAgencyService).deleteUserAgency(saved.getValue());
  }

  @Test
  void initializeNewSession_Should_keepAnEarlierMembership_When_theSessionIsRefused() {
    var userAgencyService = org.mockito.Mockito.mock(UserAgencyService.class);
    when(userAgencyService.getUserAgenciesByUser(user))
        .thenReturn(List.of(new UserAgency(user, AGENCY_ID)));
    when(createSessionFacade.createUserSession(any(), any(), any(), anyList()))
        .thenThrow(new BadRequestException("refused"));

    assertThatThrownBy(() -> requestAtGroupCentre(userAgencyService))
        .isInstanceOf(BadRequestException.class);

    verify(userAgencyService, never()).deleteUserAgency(any());
  }

  private void requestAtGroupCentre(UserAgencyService userAgencyService) {
    var facade =
        new CreateNewSessionFacade(
            consultingTypeManager,
            new CreateUserChatRelationFacade(
                userAgencyService,
                org.mockito.Mockito.mock(RollbackFacade.class),
                org.mockito.Mockito.mock(AuditingHandler.class)),
            createSessionFacade);
    facade.initializeNewSession(userDto(null), user, consultingTypeWithGroupChat(true));
  }

  @Test
  void initializeNewSession_Should_createUserSessionOnly_When_consultingTypeHasNoGroupChat() {
    var extended = consultingTypeWithoutGroupChat();
    when(consultingTypeManager.getConsultingTypeSettings(anyString())).thenReturn(extended);
    when(createSessionFacade.createUserSession(
            any(UserDTO.class), eq(user), eq(extended), anyList()))
        .thenReturn(42L);

    var result = createNewSessionFacade.initializeNewSession(userDto(null), user);

    assertThat(result.getSessionId()).isEqualTo(42L);
    assertThat(result.getStatus()).isEqualTo(HttpStatus.CREATED);
    verifyNoInteractions(createUserChatRelationFacade);
  }

  @Test
  void initializeNewSession_Should_createUserSessionOnly_When_groupChatFlagIsFalse() {
    var extended = consultingTypeWithGroupChat(false);
    when(consultingTypeManager.getConsultingTypeSettings(anyString())).thenReturn(extended);
    when(createSessionFacade.createUserSession(
            any(UserDTO.class), eq(user), eq(extended), anyList()))
        .thenReturn(43L);

    var result = createNewSessionFacade.initializeNewSession(userDto(null), user);

    assertThat(result.getSessionId()).isEqualTo(43L);
    verifyNoInteractions(createUserChatRelationFacade);
  }

  @Test
  void initializeNewSession_Should_throwBadRequest_When_consultingTypeIsMissing() {
    when(consultingTypeManager.getConsultingTypeSettings(anyString()))
        .thenThrow(new MissingConsultingTypeException("missing"));

    assertThatThrownBy(() -> createNewSessionFacade.initializeNewSession(userDto(null), user))
        .isInstanceOf(BadRequestException.class);

    verifyNoInteractions(createSessionFacade);
    verifyNoInteractions(createUserChatRelationFacade);
  }

  @Test
  void initializeNewSession_Should_throwBadRequest_When_consultingTypeIsIllegal() {
    when(consultingTypeManager.getConsultingTypeSettings(anyString()))
        .thenThrow(new IllegalArgumentException("not a number"));

    assertThatThrownBy(() -> createNewSessionFacade.initializeNewSession(userDto(null), user))
        .isInstanceOf(BadRequestException.class);

    verifyNoInteractions(createSessionFacade);
  }

  @Test
  void initializeNewSession_Should_notLookUpConsultingType_When_extendedDtoOverloadIsUsed() {
    var extended = consultingTypeWithoutGroupChat();
    when(createSessionFacade.createUserSession(
            any(UserDTO.class), eq(user), eq(extended), anyList()))
        .thenReturn(51L);

    var result = createNewSessionFacade.initializeNewSession(userDto(null), user, extended);

    assertThat(result.getSessionId()).isEqualTo(51L);
    verifyNoInteractions(consultingTypeManager);
  }

  @Test
  void
      initializeNewSession_Should_defaultToOneSessionPerConsultingTypeConstraint_When_defaultOverloadUsed() {
    var extended = consultingTypeWithoutGroupChat();
    when(consultingTypeManager.getConsultingTypeSettings(anyString())).thenReturn(extended);
    var constraintCaptor = ArgumentCaptor.forClass(List.class);
    when(createSessionFacade.createUserSession(
            any(UserDTO.class), eq(user), eq(extended), constraintCaptor.capture()))
        .thenReturn(1L);

    createNewSessionFacade.initializeNewSession(userDto(null), user);

    assertThat(constraintCaptor.getValue())
        .containsExactly(NewSessionValidationConstraint.ONE_SESSION_PER_CONSULTING_TYPE);
  }

  @Test
  void initializeNewSession_Should_passThroughProvidedValidationConstraints() {
    var extended = consultingTypeWithoutGroupChat();
    when(consultingTypeManager.getConsultingTypeSettings(anyString())).thenReturn(extended);
    var constraintCaptor = ArgumentCaptor.forClass(List.class);
    when(createSessionFacade.createUserSession(
            any(UserDTO.class), eq(user), eq(extended), constraintCaptor.capture()))
        .thenReturn(2L);
    List<NewSessionValidationConstraint> noConstraints = Lists.newArrayList();

    createNewSessionFacade.initializeNewSession(userDto(null), user, noConstraints);

    assertThat(constraintCaptor.getValue()).isEmpty();
  }

  @Test
  void
      initializeNewSession_Should_mapNewRegistrationDtoFieldsToUserDto_When_registrationIsNewRegistrationDto() {
    var extended = consultingTypeWithoutGroupChat();
    when(consultingTypeManager.getConsultingTypeSettings(anyString())).thenReturn(extended);
    var userDtoCaptor = ArgumentCaptor.forClass(UserDTO.class);
    when(createSessionFacade.createUserSession(
            userDtoCaptor.capture(), eq(user), eq(extended), anyList()))
        .thenReturn(5L);

    var registration = new NewRegistrationDto();
    registration.setAgencyId(AGENCY_ID);
    registration.setPostcode(POSTCODE);
    registration.setConsultingType(CONSULTING_TYPE);
    registration.setMainTopicId(3L);
    registration.setAge("27");

    createNewSessionFacade.initializeNewSession(registration, user);

    var mapped = userDtoCaptor.getValue();
    assertThat(mapped.getAgencyId()).isEqualTo(AGENCY_ID);
    assertThat(mapped.getPostcode()).isEqualTo(POSTCODE);
    assertThat(mapped.getConsultingType()).isEqualTo(CONSULTING_TYPE);
    assertThat(mapped.getMainTopicId()).isEqualTo(3L);
    assertThat(mapped.getAge()).isEqualTo("27");
  }

  @Test
  void
      initializeNewSession_Should_createNewEnquiry_When_existingAskerAlreadyHasAChatRelationToTheGroupChatAgency() {
    // #1646: "further counselling" at a centre the asker already knows. The consulting type
    // is a group-chat type, and the asker already has a user-agency relation to that centre.
    // The request must create the new enquiry instead of failing with 400.
    var userAgencyService = org.mockito.Mockito.mock(UserAgencyService.class);
    var auditingHandler = org.mockito.Mockito.mock(AuditingHandler.class);
    var rollbackFacade = org.mockito.Mockito.mock(RollbackFacade.class);
    var realChatRelationFacade =
        new CreateUserChatRelationFacade(userAgencyService, rollbackFacade, auditingHandler);
    var facade =
        new CreateNewSessionFacade(
            consultingTypeManager, realChatRelationFacade, createSessionFacade);
    var askerEntity = new User();
    askerEntity.setUserId("asker-1");
    when(userAgencyService.getUserAgenciesByUser(askerEntity))
        .thenReturn(List.of(new UserAgency(askerEntity, AGENCY_ID)));
    var extended = consultingTypeWithGroupChat(true);
    when(consultingTypeManager.getConsultingTypeSettings("1")).thenReturn(extended);
    when(createSessionFacade.createUserSession(
            any(UserDTO.class), eq(askerEntity), eq(extended), eq(List.of())))
        .thenReturn(501L);
    var furtherCounselling = new NewRegistrationDto();
    furtherCounselling.setPostcode("13353");
    furtherCounselling.setAgencyId(AGENCY_ID);
    furtherCounselling.setConsultingType("1");
    furtherCounselling.setMainTopicId(1L);

    var result = facade.initializeNewSession(furtherCounselling, askerEntity, List.of());

    assertThat(result.getSessionId()).isEqualTo(501L);
    assertThat(result.getStatus()).isEqualTo(HttpStatus.CREATED);
    verify(userAgencyService, never()).saveUserAgency(any());
  }
}
