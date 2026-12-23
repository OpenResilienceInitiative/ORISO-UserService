package de.caritas.cob.userservice.api.facade.conversation;

import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTING_TYPE_ID_KREUZBUND;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTING_TYPE_ID_SUCHT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.CreateAnonymousEnquiryDTO;
import de.caritas.cob.userservice.api.conversation.facade.CreateAnonymousEnquiryFacade;
import de.caritas.cob.userservice.api.conversation.service.user.anonymous.AnonymousUsernameRegistry;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.facade.CreateUserFacade;
import de.caritas.cob.userservice.api.facade.CreateUserFacade.CreatedAccount;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.manager.consultingtype.ConsultingTypeManager;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.port.out.IdentityLogin;
import de.caritas.cob.userservice.api.service.legal.CentreLegalTextsPolicy;
import de.caritas.cob.userservice.api.service.legal.LiveChatCentreGate;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.consultingtypeservice.generated.web.model.ExtendedConsultingTypeResponseDTO;
import java.util.concurrent.atomic.AtomicReference;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
public class CreateAnonymousEnquiryFacadeTest {

  private static final String CHOSEN = "katze_sam_4821";

  private CreateAnonymousEnquiryFacade createAnonymousEnquiryFacade;
  @Mock private CreateUserFacade createUserFacade;
  @Mock private AnonymousUsernameRegistry usernameRegistry;
  @Mock private UserHelper userHelper;
  @Mock private ConsultingTypeManager consultingTypeManager;
  @Mock private LiveChatCentreGate liveChatCentreGate;

  @org.junit.jupiter.api.BeforeEach
  void realDpaPolicyFixture() {
    createAnonymousEnquiryFacade =
        new CreateAnonymousEnquiryFacade(
            createUserFacade,
            de.caritas.cob.userservice.api.testHelper.PermittingDpaOwnerFixture.policy(),
            usernameRegistry,
            userHelper,
            consultingTypeManager,
            mock(de.caritas.cob.userservice.api.admin.service.tenant.TenantService.class),
            liveChatCentreGate);
  }

  EasyRandom easyRandom = new EasyRandom();

  @Test
  void pausedTenantStopsAnonymousCreationBeforeIdentityRowsUsernameOrConversationWork() {
    ReflectionTestUtils.setField(
        createAnonymousEnquiryFacade,
        "tenantService",
        de.caritas.cob.userservice.api.testHelper.PausedTenantAuthorityFixture.paused(79L));
    TenantContext.setCurrentTenant(79L);
    var refused =
        org.junit.jupiter.api.Assertions.assertThrows(
            org.springframework.web.server.ResponseStatusException.class,
            () ->
                createAnonymousEnquiryFacade.createAnonymousEnquiry(
                    new CreateAnonymousEnquiryDTO(1), false, CHOSEN));
    org.junit.jupiter.api.Assertions.assertEquals(
        org.springframework.http.HttpStatus.FORBIDDEN, refused.getStatusCode());
    org.mockito.Mockito.verifyNoInteractions(
        createUserFacade, usernameRegistry, userHelper, consultingTypeManager);
  }

  @Test
  void createAnonymousEnquiry_Should_CreateNothing_When_OnlyBlockedCentresServeTheTopic() {
    org.mockito.Mockito.doThrow(CentreLegalTextsPolicy.refusal())
        .when(liveChatCentreGate)
        .requireServingCentre(20L);

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException
            .class,
        () ->
            createAnonymousEnquiryFacade.createAnonymousEnquiry(
                new CreateAnonymousEnquiryDTO(CONSULTING_TYPE_ID_SUCHT).mainTopicId(20L),
                true,
                CHOSEN));
    verifyNoInteractions(createUserFacade, usernameRegistry);
  }

  @Test
  void createAnonymousEnquiry_Should_CreateTheHandleTheGuestRolled_When_OneIsChosen() {
    when(usernameRegistry.claimChosenUsername("katze_sam_4821")).thenReturn("enc.katze");
    givenTheEntryCreatesAGuest();

    var response =
        createAnonymousEnquiryFacade.createAnonymousEnquiry(
            new CreateAnonymousEnquiryDTO(CONSULTING_TYPE_ID_SUCHT), true, "katze_sam_4821");

    var created =
        org.mockito.ArgumentCaptor.forClass(
            de.caritas.cob.userservice.api.adapters.web.dto.UserDTO.class);
    verify(createUserFacade)
        .createUserAccountWithInitializedConsultingType(
            created.capture(), eq(RegistrationType.ANONYMOUS));
    assertEquals("enc.katze", created.getValue().getUsername());
    assertEquals("enc.katze", response.getUserName());
  }

  @Test
  void createAnonymousEnquiry_Should_CreateNothing_When_TheChosenHandleIsRefused() {
    when(usernameRegistry.claimChosenUsername("max_mustermann"))
        .thenThrow(new BadRequestException("typed"));

    assertThrows(
        BadRequestException.class,
        () ->
            createAnonymousEnquiryFacade.createAnonymousEnquiry(
                new CreateAnonymousEnquiryDTO(CONSULTING_TYPE_ID_SUCHT), true, "max_mustermann"));
    verifyNoInteractions(createUserFacade);
  }

  @Test
  void createAnonymousEnquiry_Should_RefuseAndCreateNothing_When_NoHandleIsChosen() {
    // ADR-041: only the client rolls; the server never rolls a name or falls back to anon_N.
    for (var missing : new String[] {null, "", "  "}) {
      assertThrows(
          BadRequestException.class,
          () ->
              createAnonymousEnquiryFacade.createAnonymousEnquiry(
                  new CreateAnonymousEnquiryDTO(CONSULTING_TYPE_ID_SUCHT), true, missing));
    }
    verifyNoInteractions(createUserFacade, usernameRegistry);
  }

  // --- the password the guest rolled (FE#2988) ------------------------------------------------

  /** Exactly the platform minimum ({@code PasswordPolicy.MIN_LENGTH} = 16). */
  private static final String ROLLED_PASSWORD = "Mond-Eule-7-Wald";

  @Test
  void createAnonymousEnquiry_Should_GiveTheGuestThePasswordTheyRolled_So_TheyCanSignInAgain() {
    when(usernameRegistry.claimChosenUsername(CHOSEN)).thenReturn("enc.katze");
    givenTheEntryCreatesAGuest();

    createAnonymousEnquiryFacade.createAnonymousEnquiry(
        new CreateAnonymousEnquiryDTO(CONSULTING_TYPE_ID_SUCHT), true, CHOSEN, ROLLED_PASSWORD);

    var created =
        org.mockito.ArgumentCaptor.forClass(
            de.caritas.cob.userservice.api.adapters.web.dto.UserDTO.class);
    verify(createUserFacade)
        .createUserAccountWithInitializedConsultingType(
            created.capture(), eq(RegistrationType.ANONYMOUS));
    assertEquals(ROLLED_PASSWORD, created.getValue().getPassword());
    verifyNoInteractions(userHelper);
  }

  @Test
  void createAnonymousEnquiry_Should_KeepARandomPassword_When_TheClientSendsNone() {
    // Backward compatible with a Frontend that does not send a password yet.
    when(usernameRegistry.claimChosenUsername(CHOSEN)).thenReturn("enc.katze");
    when(userHelper.getRandomPassword()).thenReturn("server-rolled-random-password");
    givenTheEntryCreatesAGuest();

    createAnonymousEnquiryFacade.createAnonymousEnquiry(
        new CreateAnonymousEnquiryDTO(CONSULTING_TYPE_ID_SUCHT), true, CHOSEN, null);

    var created =
        org.mockito.ArgumentCaptor.forClass(
            de.caritas.cob.userservice.api.adapters.web.dto.UserDTO.class);
    verify(createUserFacade)
        .createUserAccountWithInitializedConsultingType(
            created.capture(), eq(RegistrationType.ANONYMOUS));
    assertEquals("server-rolled-random-password", created.getValue().getPassword());
  }

  @Test
  void createAnonymousEnquiry_Should_RefuseAndCreateNothing_When_TheRolledPasswordIsTooShort() {
    for (var weak : new String[] {"", "Mond-Eule-7-Wal", "x".repeat(129), " ".repeat(20)}) {
      var refused =
          assertThrows(
              de.caritas.cob.userservice.api.exception.httpresponses
                  .CustomValidationHttpStatusException.class,
              () ->
                  createAnonymousEnquiryFacade.createAnonymousEnquiry(
                      new CreateAnonymousEnquiryDTO(CONSULTING_TYPE_ID_SUCHT), true, CHOSEN, weak));

      assertEquals(org.springframework.http.HttpStatus.BAD_REQUEST, refused.getHttpStatus());
      assertEquals("PASSWORD_NOT_VALID", refused.getCustomHttpHeaders().getFirst("X-Reason"));
      if (!weak.isEmpty()) {
        org.junit.jupiter.api.Assertions.assertFalse(
            String.valueOf(refused.getMessage()).contains(weak), "the password is never echoed");
      }
    }
    verifyNoInteractions(createUserFacade, usernameRegistry, userHelper);
  }

  @Test
  void createAnonymousEnquiry_Should_ReturnTheTokensAndSessionOfTheCreatedGuest() {
    when(usernameRegistry.claimChosenUsername(CHOSEN)).thenReturn("enc.eule");
    when(createUserFacade.createUserAccountWithInitializedConsultingType(
            any(), eq(RegistrationType.ANONYMOUS)))
        .thenReturn(
            new CreatedAccount(
                "user-id", 42L, new IdentityLogin("access-token", 300, 600, "refresh-token")));

    var response =
        createAnonymousEnquiryFacade.createAnonymousEnquiry(
            new CreateAnonymousEnquiryDTO(CONSULTING_TYPE_ID_SUCHT), true, CHOSEN);

    assertEquals("access-token", response.getAccessToken());
    assertEquals("refresh-token", response.getRefreshToken());
    assertEquals(300, response.getExpiresIn());
    assertEquals(600, response.getRefreshExpiresIn());
    assertEquals(42L, response.getSessionId());
    assertEquals("enc.eule", response.getUserName());
  }

  @Test
  public void
      createAnonymousEnquiry_Should_ThrowBadRequestException_When_GivenConsultingTypeDoesNotSupportAnonymousConversations() {
    CreateAnonymousEnquiryDTO anonymousEnquiryDTO =
        easyRandom.nextObject(CreateAnonymousEnquiryDTO.class);
    anonymousEnquiryDTO.setConsultingType(CONSULTING_TYPE_ID_KREUZBUND);
    var consultingTypeResponseDTO = easyRandom.nextObject(ExtendedConsultingTypeResponseDTO.class);
    consultingTypeResponseDTO.setIsAnonymousConversationAllowed(false);
    when(consultingTypeManager.getConsultingTypeSettings(anonymousEnquiryDTO.getConsultingType()))
        .thenReturn(consultingTypeResponseDTO);

    assertThrows(
        BadRequestException.class,
        () ->
            createAnonymousEnquiryFacade.createAnonymousEnquiry(
                anonymousEnquiryDTO, false, CHOSEN));

    verifyNoInteractions(createUserFacade);
    verifyNoInteractions(usernameRegistry);
    verifyNoInteractions(userHelper);
  }

  @Test
  void createAnonymousEnquiry_Should_CreateTheGuestOnce_When_TheConsultingTypeAllowsGuests() {
    CreateAnonymousEnquiryDTO anonymousEnquiryDTO = anonymousEnquiry();
    givenTheEntryCreatesAGuest();

    createAnonymousEnquiryFacade.createAnonymousEnquiry(anonymousEnquiryDTO, false, CHOSEN);

    verify(createUserFacade, times(1))
        .createUserAccountWithInitializedConsultingType(any(), eq(RegistrationType.ANONYMOUS));
    verify(consultingTypeManager, times(1))
        .getConsultingTypeSettings(anonymousEnquiryDTO.getConsultingType());
  }

  // --- which tenant the enquiry is written in ---------------------------------------------------

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  @Test
  void createAnonymousEnquiry_Should_WriteInTheCallersTenant_When_OneIsSet() {
    TenantContext.setCurrentTenant(5L);
    var writtenIn = givenCreationRecordsItsTenant();

    createAnonymousEnquiryFacade.createAnonymousEnquiry(anonymousEnquiry(), false, CHOSEN);

    assertEquals(5L, writtenIn.get());
  }

  @Test
  void createAnonymousEnquiry_Should_Proceed_When_SingleTenantDeploymentHasNoTenant() {
    TenantContext.clear();
    var writtenIn = givenCreationRecordsItsTenant();

    createAnonymousEnquiryFacade.createAnonymousEnquiry(anonymousEnquiry(), false, CHOSEN);

    assertNull(writtenIn.get());
    verify(createUserFacade)
        .createUserAccountWithInitializedConsultingType(any(), eq(RegistrationType.ANONYMOUS));
  }

  private CreateAnonymousEnquiryDTO anonymousEnquiry() {
    var dto = new CreateAnonymousEnquiryDTO(CONSULTING_TYPE_ID_SUCHT);
    var settings = easyRandom.nextObject(ExtendedConsultingTypeResponseDTO.class);
    settings.setIsAnonymousConversationAllowed(true);
    when(consultingTypeManager.getConsultingTypeSettings(CONSULTING_TYPE_ID_SUCHT))
        .thenReturn(settings);
    return dto;
  }

  private static final CreatedAccount GUEST =
      new CreatedAccount("user-id", 42L, new IdentityLogin("access", 300, 600, "refresh"));

  private void givenTheEntryCreatesAGuest() {
    when(createUserFacade.createUserAccountWithInitializedConsultingType(
            any(), eq(RegistrationType.ANONYMOUS)))
        .thenReturn(GUEST);
  }

  private AtomicReference<Long> givenCreationRecordsItsTenant() {
    var writtenIn = new AtomicReference<Long>();
    when(createUserFacade.createUserAccountWithInitializedConsultingType(
            any(), eq(RegistrationType.ANONYMOUS)))
        .thenAnswer(
            call -> {
              writtenIn.set(TenantContext.getCurrentTenant());
              return GUEST;
            });
    return writtenIn;
  }
}
