package de.caritas.cob.userservice.api.service.user;

import static de.caritas.cob.userservice.api.helper.EmailNotificationUtils.deserializeNotificationSettingsDTOOrDefaultIfNull;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.web.dto.NotificationsSettingsDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.facade.userdata.EmailNotificationMapper;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.IdentityClient;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.port.out.IdentityDeactivator;
import de.caritas.cob.userservice.api.port.out.IdentityEmailAddressUpdater;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.notification.SupervisorAddedEmailNotificationService;
import de.caritas.cob.userservice.api.service.session.DeletionNoticeService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionLifecycleService;
import java.util.Optional;
import org.apache.commons.lang3.RandomStringUtils;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class UserAccountServiceTest {

  private static final EasyRandom EASY_RANDOM = new EasyRandom();

  @Mock
  private de.caritas.cob.userservice.api.service.AskerEmailCollectionPolicy emailCollectionPolicy;

  @InjectMocks private UserAccountService accountProvider;

  @Mock
  private de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService
      liveChatClaims;

  @Mock private UserService userService;

  @Mock
  private de.caritas.cob.userservice.api.workflow.delete.service.AskerEnquiryCloser
      askerEnquiryCloser;

  @Mock private de.caritas.cob.userservice.api.port.out.SessionRepository sessions;
  @Mock private de.caritas.cob.userservice.api.admin.service.tenant.TenantService tenantService;
  @Mock private ConsultantService consultantService;
  @Mock private AuthenticatedUser authenticatedUser;
  @Mock private IdentityClient identityClient;
  @Mock private IdentityEmailAddressUpdater identityEmailAddressUpdater;
  @Mock private IdentityDeactivator identityDeactivator;
  @Mock private UserHelper userHelper;
  @Mock private IdentityClientConfig identityClientConfig;

  @Mock private SupervisorAddedEmailNotificationService supervisorAddedEmailNotificationService;

  @Mock private DeletionLifecycleService deletionLifecycleService;
  @Mock private DeletionNoticeService deletionNoticeService;

  @org.junit.jupiter.api.BeforeEach
  void currentTenantAllowsEmailByDefault() {
    org.springframework.test.util.ReflectionTestUtils.setField(
        accountProvider,
        "emailCollectionPolicy",
        new de.caritas.cob.userservice.api.service.AskerEmailCollectionPolicy(
            tenantService,
            sessions,
            mock(de.caritas.cob.userservice.api.port.out.UserChatRepository.class),
            mock(org.springframework.transaction.PlatformTransactionManager.class)));
    org.mockito.Mockito.lenient()
        .when(tenantService.getRestrictedTenantDataFresh(org.mockito.ArgumentMatchers.anyLong()))
        .thenAnswer(
            invocation ->
                new de.caritas.cob.userservice.tenantservice.generated.web.model
                        .RestrictedTenantDTO()
                    .id(invocation.getArgument(0))
                    .settings(
                        new de.caritas.cob.userservice.tenantservice.generated.web.model.Settings()
                            .featureAskerEmailEnabled(true)));
  }

  /** A random asker that is not a temporary account (#1662 gives those no e-mail address). */
  private static User permanentAsker() {
    User user = EASY_RANDOM.nextObject(User.class);
    user.setTemporaryAccount(false);
    return user;
  }

  private void givenOwnedCounsellingSession(User user) {
    var session = new de.caritas.cob.userservice.api.model.Session();
    session.setUser(user);
    session.setConversationType(
        de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING);
    when(sessions.findByUser(user)).thenReturn(java.util.List.of(session));
  }

  @Test
  void disabledAskerEmailCollectionRejectsChangeBeforeAnyIdentityWrite() {
    var user = permanentAsker();
    user.setTenantId(42L);
    user.setEmail("old@example.org");
    when(authenticatedUser.getUserId()).thenReturn("user");
    when(userService.getUser("user")).thenReturn(Optional.of(user));
    org.mockito.Mockito.lenient()
        .when(tenantService.getRestrictedTenantDataFresh(42L))
        .thenReturn(
            new de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO()
                .id(42L)
                .settings(
                    new de.caritas.cob.userservice.tenantservice.generated.web.model.Settings()
                        .featureAskerEmailEnabled(false)));
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> accountProvider.changeUserAccountEmailAddress(Optional.of("new@example.org")))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class);
    verifyNoInteractions(identityEmailAddressUpdater);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {
        "featureAskerEmailCollectionAgencyCounsellingEnabled",
        "featureAskerEmailCollectionSelfHelpEnabled"
      })
  void restrictedCollectionCannotBeBypassedByTheGlobalProfileWithoutAnOwnedContext(String key) {
    var user = permanentAsker();
    user.setTenantId(42L);
    user.setEmail("old@example.org");
    when(authenticatedUser.getUserId()).thenReturn("user");
    when(userService.getUser("user")).thenReturn(Optional.of(user));
    var settings =
        new com.fasterxml.jackson.databind.ObjectMapper()
            .convertValue(
                java.util.Map.of("featureAskerEmailEnabled", true, key, false),
                de.caritas.cob.userservice.tenantservice.generated.web.model.Settings.class);
    when(tenantService.getRestrictedTenantDataFresh(42L))
        .thenReturn(
            new de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO()
                .id(42L)
                .settings(settings));
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> accountProvider.changeUserAccountEmailAddress(Optional.of("new@example.org")))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class);
    verifyNoInteractions(identityEmailAddressUpdater, supervisorAddedEmailNotificationService);
    org.assertj.core.api.Assertions.assertThat(user.getEmail()).isEqualTo("old@example.org");
  }

  @Test
  void legacySingleTenantEmailChangeStillEnforcesConfiguredCollectionProhibition() {
    var user = permanentAsker();
    user.setTenantId(null);
    user.setEmail("old@example.org");
    when(authenticatedUser.getUserId()).thenReturn("user");
    when(userService.getUser("user")).thenReturn(Optional.of(user));
    when(tenantService.getSingleTenancyTenantDataFresh())
        .thenReturn(
            new de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO()
                .id(42L)
                .settings(
                    new de.caritas.cob.userservice.tenantservice.generated.web.model.Settings()
                        .featureAskerEmailEnabled(false)));
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> accountProvider.changeUserAccountEmailAddress(Optional.of("new@example.org")))
        .isInstanceOf(ForbiddenException.class);
    verifyNoInteractions(identityEmailAddressUpdater);
  }

  @Test
  public void findUserByEmail_Should_CallUserService() {
    // given
    String email = "mail@mail.de";

    // when
    accountProvider.findUserByEmail(email);

    // then
    Mockito.verify(userService).findUserByEmail(email);
  }

  @Test
  public void findConsultantByEmail_Should_CallConsultantService() {
    // given
    String email = "mail@mail.de";

    // when
    accountProvider.findConsultantByEmail(email);

    // then
    Mockito.verify(consultantService).findConsultantByEmail(email);
  }

  @Test
  public void updateUserEmail_setInitialEmailNotifications() {
    // when
    User user = new User();
    accountProvider.updateUserEmail(user, "some@email.com");

    assertThat(user.getEmail()).isNotNull();
    var notificationsSettingsDTO = deserializeNotificationSettingsDTOOrDefaultIfNull(user);
    assertThat(user.getNotificationsSettings()).isNotNull();
    assertThat(notificationsSettingsDTO.getNewChatMessageNotificationEnabled()).isTrue();
    assertThat(notificationsSettingsDTO.getAppointmentNotificationEnabled()).isTrue();
    assertThat(notificationsSettingsDTO.getReassignmentNotificationEnabled()).isTrue();
  }

  @Test
  public void retrieveValidatedUser_Should_ReturnUser_When_UserIsPresent() {
    User userMock = mock(User.class);
    when(userService.getUser(any())).thenReturn(Optional.of(userMock));

    User resultUser = this.accountProvider.retrieveValidatedUser();

    assertThat(resultUser).isEqualTo(userMock);
  }

  @Test
  public void
      retrieveValidatedUser_Should_Throw_InternalServerErrorException_When_UserIsNotPresent() {
    assertThrows(
        InternalServerErrorException.class,
        () -> {
          when(userService.getUser(any())).thenReturn(Optional.empty());

          this.accountProvider.retrieveValidatedUser();
        });
  }

  @Test
  public void retrieveValidatedUser_Should_Throw_ForbiddenException_When_UserIsSoftDeleted() {
    User deletedUser = mock(User.class);
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUser(USER_ID)).thenReturn(Optional.empty());
    when(userService.findDeletedById(USER_ID)).thenReturn(Optional.of(deletedUser));

    assertThrows(ForbiddenException.class, () -> accountProvider.retrieveValidatedUser());
  }

  @Test
  public void retrieveValidatedConsultant_Should_ReturnConsultant_When_ConsultantIsPresent() {
    Consultant consultantMock = mock(Consultant.class);
    when(consultantService.getConsultant(any())).thenReturn(Optional.of(consultantMock));

    Consultant resultUser = this.accountProvider.retrieveValidatedConsultant();

    assertThat(resultUser).isEqualTo(consultantMock);
  }

  @Test
  public void
      retrieveValidatedConsultant_Should_Throw_InternalServerErrorException_When_ConsultantIsNotPresent() {
    assertThrows(
        InternalServerErrorException.class,
        () -> {
          when(consultantService.getConsultant(any())).thenReturn(Optional.empty());

          this.accountProvider.retrieveValidatedConsultant();
        });
  }

  @Test
  public void
      retrieveValidatedTeamConsultant_Should_ReturnTeamConsultant_When_TeamConsultantIsPresent() {
    Consultant teamConsultantMock = mock(Consultant.class);
    when(teamConsultantMock.isTeamConsultant()).thenReturn(true);
    when(consultantService.getConsultant(any())).thenReturn(Optional.of(teamConsultantMock));

    Consultant resultUser = this.accountProvider.retrieveValidatedTeamConsultant();

    assertThat(resultUser).isEqualTo(teamConsultantMock);
  }

  @Test
  public void
      retrieveValidatedTeamConsultant_Should_Throw_ForbiddenException_When_ConsultantIsNotATeamConsultant() {
    assertThrows(
        ForbiddenException.class,
        () -> {
          Consultant consultantMock = mock(Consultant.class);
          when(consultantService.getConsultant(any())).thenReturn(Optional.of(consultantMock));

          this.accountProvider.retrieveValidatedTeamConsultant();
        });
  }

  @Test
  public void
      changeUserAccountEmailAddress_Should_changeNonEmptyAddressInKeycloakAndConsultantRepository_When_authenticatedUserIsConsultant() {
    Consultant consultant = EASY_RANDOM.nextObject(Consultant.class);
    when(this.authenticatedUser.getUserId()).thenReturn("consultant");
    when(this.consultantService.getConsultant("consultant")).thenReturn(Optional.of(consultant));

    this.accountProvider.changeUserAccountEmailAddress(Optional.of("newMail"));

    verify(identityEmailAddressUpdater).updateCurrentUserEmail("newMail");
    consultant.setEmail("newMail");
    verify(this.consultantService, times(1)).saveConsultant(consultant);
    verify(this.userService, times(2)).getUser(any());
    // getUser cannot return a soft-deleted account, so the writability guard falls back to the
    // lookup that can.
    verify(this.userService).findDeletedById(any());
    verifyNoMoreInteractions(this.userService);
    verifyNoInteractions(userHelper);
  }

  // #1662: a temporary account never saves an e-mail address; clearing one stays possible.

  @Test
  public void changeUserAccountEmailAddress_Should_Return403_When_TheAccountIsTemporary() {
    User guest = permanentAsker();
    guest.setTenantId(42L);
    guest.setTemporaryAccount(true);
    when(this.authenticatedUser.getUserId()).thenReturn("user");
    when(this.userService.getUser("user")).thenReturn(Optional.of(guest));

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class,
        () -> accountProvider.changeUserAccountEmailAddress(Optional.of("new@example.org")));
    verifyNoInteractions(identityEmailAddressUpdater);
    verify(userService, never()).saveUser(any());
  }

  @Test
  public void changeUserAccountEmailAddress_Should_ClearTheAddress_When_TheAccountIsTemporary() {
    User guest = permanentAsker();
    guest.setTenantId(42L);
    guest.setTemporaryAccount(true);
    guest.setEmail("guest@example.org");
    when(this.authenticatedUser.getUserId()).thenReturn("user");
    when(this.userService.getUser("user")).thenReturn(Optional.of(guest));
    when(userHelper.getDummyEmail("user")).thenReturn("user@dummy.example");

    accountProvider.changeUserAccountEmailAddress(Optional.empty());

    var saved = ArgumentCaptor.forClass(User.class);
    verify(userService).saveUser(saved.capture());
    assertThat(saved.getValue().getEmail()).isEqualTo("user@dummy.example");
    verify(identityEmailAddressUpdater).deleteCurrentUserEmail();
  }

  @Test
  public void
      changeUserAccountEmailAddress_Should_changeNonEmptyAddressInKeycloakAndUserRepository_When_authenticatedUserIsUser() {
    User user = permanentAsker();
    user.setTenantId(42L);
    givenOwnedCounsellingSession(user);
    when(this.authenticatedUser.getUserId()).thenReturn("user");
    when(this.userService.getUser("user")).thenReturn(Optional.of(user));

    final String newMail = "newMail";
    this.accountProvider.changeUserAccountEmailAddress(Optional.of(newMail));

    verify(identityEmailAddressUpdater).updateCurrentUserEmail(newMail);
    user.setEmail(newMail);
    verify(this.userService, times(1)).saveUser(user);
    verify(this.consultantService, times(2)).getConsultant(any());
    // the writability check also looks for a consultant in the safeguard window
    verify(this.consultantService).findConsultantIncludingDeleted(any());
    verifyNoMoreInteractions(this.consultantService);
    verifyNoInteractions(userHelper);
  }

  @Test
  public void changeUserAccountEmailAddress_Should_UseGermanNotice_WhenUserLanguageIsMissing() {
    User user = permanentAsker();
    user.setTenantId(42L);
    givenOwnedCounsellingSession(user);
    user.setLanguageCode(null);
    when(authenticatedUser.getUserId()).thenReturn("user");
    when(userService.getUser("user")).thenReturn(Optional.of(user));

    accountProvider.changeUserAccountEmailAddress(Optional.of("newMail"));

    verify(identityEmailAddressUpdater).updateCurrentUserEmail("newMail");
    verify(supervisorAddedEmailNotificationService)
        .notifyEmailAddressChanged(
            user.getUsername(), "newMail", user.getTenantId(), null, null, LanguageCode.de);
  }

  @Test
  public void
      changeUserAccountEmailAddress_Should_changeNonEmptyAddressInKeycloakAndUserRepository_When_authenticatedUserHasNoLegacyChatId() {
    User user = permanentAsker();
    user.setTenantId(42L);
    givenOwnedCounsellingSession(user);
    user.setMatrixUserId(null);
    when(this.authenticatedUser.getUserId()).thenReturn("user");
    when(this.userService.getUser("user")).thenReturn(Optional.of(user));

    final String newMail = "newMail";
    this.accountProvider.changeUserAccountEmailAddress(Optional.of(newMail));

    verify(identityEmailAddressUpdater).updateCurrentUserEmail(newMail);
    user.setEmail(newMail);
    verify(this.userService, times(1)).saveUser(user);
    verify(this.consultantService, times(2)).getConsultant(any());
    // the writability check also looks for a consultant in the safeguard window
    verify(this.consultantService).findConsultantIncludingDeleted(any());
    verifyNoMoreInteractions(this.consultantService);
    verifyNoInteractions(userHelper);
  }

  @Test
  public void
      changeUserAccountEmailAddress_Should_changeEmptyAddressInKeycloakAndConsultantRepository_When_authenticatedUserIsConsultant() {
    var consultant = EASY_RANDOM.nextObject(Consultant.class);
    var consultantId = RandomStringUtils.randomAlphabetic(16);
    var dummyEmail = RandomStringUtils.randomAlphabetic(16);
    when(authenticatedUser.getUserId()).thenReturn(consultantId);
    when(consultantService.getConsultant(consultantId)).thenReturn(Optional.of(consultant));
    when(userHelper.getDummyEmail(consultantId)).thenReturn(dummyEmail);

    accountProvider.changeUserAccountEmailAddress(Optional.empty());

    verify(identityEmailAddressUpdater).deleteCurrentUserEmail();
    verify(identityEmailAddressUpdater, never()).updateCurrentUserEmail(anyString());
    consultant.setEmail(dummyEmail);
    verify(consultantService).saveConsultant(consultant);
    verify(userService, times(2)).getUser(any());
    verify(userService).findDeletedById(any());
    verifyNoMoreInteractions(userService);
  }

  @Test
  public void
      changeUserAccountEmailAddress_Should_changeEmptyAddressInKeycloakAndUserRepository_When_authenticatedUserIsUser() {
    var user = permanentAsker();
    var userId = RandomStringUtils.randomAlphabetic(16);
    var dummyEmail = RandomStringUtils.randomAlphabetic(16);
    when(authenticatedUser.getUserId()).thenReturn(userId);
    user.setEmail(dummyEmail);
    when(userService.getUser(userId)).thenReturn(Optional.of(user));
    when(userHelper.getDummyEmail(userId)).thenReturn(dummyEmail);
    when(identityClientConfig.getEmailDummySuffix()).thenReturn(dummyEmail);

    accountProvider.changeUserAccountEmailAddress(Optional.empty());

    verify(identityEmailAddressUpdater).deleteCurrentUserEmail();
    verify(identityEmailAddressUpdater, never()).updateCurrentUserEmail(anyString());
    user.setEmail(dummyEmail);
    verify(userService).saveUser(user);
    assertAllAdviceSeekerNotificationsAreEnabled(user);
    verify(consultantService, times(2)).getConsultant(any());
    // the writability check also looks for a consultant in the safeguard window
    verify(this.consultantService).findConsultantIncludingDeleted(any());
    verifyNoMoreInteractions(consultantService);
  }

  private void assertAllAdviceSeekerNotificationsAreEnabled(User user) {
    assertThat(user.isNotificationsEnabled()).isTrue();
    NotificationsSettingsDTO notificationsSettingsDTO =
        EmailNotificationMapper.mapNotificationsFromJson(user.getNotificationsSettings());
    assertThat(notificationsSettingsDTO.getReassignmentNotificationEnabled()).isTrue();
    assertThat(notificationsSettingsDTO.getAppointmentNotificationEnabled()).isTrue();
    assertThat(notificationsSettingsDTO.getNewChatMessageNotificationEnabled()).isTrue();
  }

  // Extended coverage — 2026-07-03

  @Test
  public void
      retrieveValidatedConsultantById_Should_ThrowForbiddenException_When_ConsultantIsSoftDeleted() {
    String consultantId = "soft-deleted-id";
    when(consultantService.getConsultant(consultantId)).thenReturn(Optional.empty());
    when(consultantService.findConsultantIncludingDeleted(consultantId))
        .thenReturn(Optional.of(new Consultant()));

    assertThrows(
        ForbiddenException.class,
        () -> accountProvider.retrieveValidatedConsultantById(consultantId));
  }

  @Test
  public void
      retrieveValidatedConsultantById_Should_ThrowInternalServerErrorException_When_ConsultantNotFoundAtAll() {
    String consultantId = "unknown-id";
    when(consultantService.getConsultant(consultantId)).thenReturn(Optional.empty());
    when(consultantService.findConsultantIncludingDeleted(consultantId))
        .thenReturn(Optional.empty());

    assertThrows(
        InternalServerErrorException.class,
        () -> accountProvider.retrieveValidatedConsultantById(consultantId));
  }

  @Test
  public void updateUserMobileToken_Should_DoNothing_When_UserIsNotPresent() {
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUser(USER_ID)).thenReturn(Optional.empty());

    accountProvider.updateUserMobileToken("mobileToken");

    verify(userService, never()).saveUser(any());
  }

  /**
   * Every one of these goes through findDeletedById, not getUser. getUser is
   * findByUserIdAndDeleteDateIsNull, so it cannot return a soft-deleted account — stubbing it with
   * one forces a result production can never produce and the safeguard would pass while never
   * running.
   */
  @ParameterizedTest
  @EnumSource(
      value = DeletionLifecycleState.class,
      names = {
        "READ_ONLY_SAFEGUARD",
        "REACTIVATION_IN_PROGRESS",
        "REACTIVATION_REPAIR_REQUIRED",
        "HARD_DELETE_IN_PROGRESS",
        "HARD_DELETE_PARTIAL_FAILURE"
      })
  void ensureCurrentAccountIsWritable_Should_ThrowForbiddenException_When_UserIsFrozen(
      DeletionLifecycleState frozenState) {
    var user = new User();
    user.setDeleteDate(java.time.LocalDateTime.now());
    user.setDeletionLifecycleState(frozenState);
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUser(USER_ID)).thenReturn(Optional.empty());
    when(userService.findDeletedById(USER_ID)).thenReturn(Optional.of(user));

    assertThrows(ForbiddenException.class, () -> accountProvider.updateUserMobileToken("token"));
  }

  @ParameterizedTest
  @EnumSource(
      value = DeletionLifecycleState.class,
      names = {"PENDING_DELETION", "HARD_DELETED"})
  void ensureCurrentAccountIsWritable_Should_NotThrow_When_LifecycleStateIsNotFrozen(
      DeletionLifecycleState writableState) {
    var user = new User();
    user.setDeleteDate(java.time.LocalDateTime.now());
    user.setDeletionLifecycleState(writableState);
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUser(USER_ID)).thenReturn(Optional.empty());
    when(userService.findDeletedById(USER_ID)).thenReturn(Optional.of(user));

    accountProvider.updateUserMobileToken("token");
  }

  @ParameterizedTest
  @EnumSource(
      value = DeletionLifecycleState.class,
      names = {
        "READ_ONLY_SAFEGUARD",
        "REACTIVATION_IN_PROGRESS",
        "REACTIVATION_REPAIR_REQUIRED",
        "HARD_DELETE_IN_PROGRESS",
        "HARD_DELETE_PARTIAL_FAILURE"
      })
  void ensureCurrentAccountIsWritable_Should_ThrowForbiddenException_When_ConsultantIsFrozen(
      DeletionLifecycleState frozenState) {
    when(userService.getUser(USER_ID)).thenReturn(Optional.empty());
    Consultant consultant = new Consultant();
    consultant.setDeleteDate(java.time.LocalDateTime.now());
    consultant.setDeletionLifecycleState(frozenState);
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    // getConsultant is findByIdAndDeleteDateIsNull: it can never return a soft-deleted account,
    // so the safeguard has to look the consultant up including deleted ones.
    when(consultantService.getConsultant(USER_ID)).thenReturn(Optional.empty());
    when(consultantService.findConsultantIncludingDeleted(USER_ID))
        .thenReturn(Optional.of(consultant));

    assertThrows(ForbiddenException.class, () -> accountProvider.addMobileAppToken("token"));
    verify(consultantService, never()).addMobileAppToken(any(), any());
  }

  @Test
  void aTemporaryAccountCannotRegisterADeviceForPushNotifications() {
    var guest = new User();
    guest.setUserId(USER_ID);
    guest.setTemporaryAccount(true);
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUser(USER_ID)).thenReturn(Optional.of(guest));

    assertThrows(ForbiddenException.class, () -> accountProvider.updateUserMobileToken("token"));
    assertThrows(ForbiddenException.class, () -> accountProvider.addMobileAppToken("token"));
    verify(userService, never()).saveUser(any());
    verify(userService, never()).addMobileAppToken(any(), any());
  }

  @Test
  void aTemporaryAccountMayStillClearItsDeviceToken() {
    var guest = new User();
    guest.setUserId(USER_ID);
    guest.setTemporaryAccount(true);
    guest.setMobileToken("old-device-token");
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUser(USER_ID)).thenReturn(Optional.of(guest));
    when(userService.getUserForUpdate(USER_ID)).thenReturn(Optional.of(guest));

    accountProvider.updateUserMobileToken("");

    var saved = org.mockito.ArgumentCaptor.forClass(User.class);
    verify(userService).saveUser(saved.capture());
    org.assertj.core.api.Assertions.assertThat(saved.getValue().getMobileToken()).isEmpty();
  }

  @Test
  void theMobileTokenIsWrittenToTheRowReadUnderTheKeepLock() {
    // #1662: a copy read before a concurrent "Konto behalten" must not merge temporary_account
    // back; the write uses the row read under the lock the keep takes.
    var stale = new User();
    stale.setUserId(USER_ID);
    stale.setTemporaryAccount(true);
    var locked = new User();
    locked.setUserId(USER_ID);
    locked.setTemporaryAccount(false);
    locked.setMobileToken("old-device-token");
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUser(USER_ID)).thenReturn(Optional.of(stale));
    when(userService.getUserForUpdate(USER_ID)).thenReturn(Optional.of(locked));

    accountProvider.updateUserMobileToken("");

    var saved = org.mockito.ArgumentCaptor.forClass(User.class);
    verify(userService).saveUser(saved.capture());
    org.assertj.core.api.Assertions.assertThat(saved.getValue()).isSameAs(locked);
    org.assertj.core.api.Assertions.assertThat(saved.getValue().isTemporaryAccount()).isFalse();
    org.assertj.core.api.Assertions.assertThat(saved.getValue().getMobileToken()).isEmpty();
  }

  @Test
  public void ensureCurrentAccountIsWritable_Should_NotThrow_When_ConsultantIsActive() {
    when(userService.getUser(USER_ID)).thenReturn(Optional.empty());
    when(userService.findDeletedById(USER_ID)).thenReturn(Optional.empty());
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(consultantService.getConsultant(USER_ID)).thenReturn(Optional.of(new Consultant()));

    accountProvider.addMobileAppToken("token");

    verify(consultantService).addMobileAppToken(USER_ID, "token");
  }

  @Test
  public void selfDeletionDoesNotDisableIdentityWhenConversionIsPending() {
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUser(USER_ID)).thenReturn(Optional.of(USER));
    Mockito.doThrow(
            new de.caritas.cob.userservice.api.exception.httpresponses.ConflictException("pending"))
        .when(liveChatClaims)
        .claimIntentionalDeletion(USER.getUserId());
    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class,
        () -> accountProvider.deactivateAndFlagUserAccountForDeletion());
    verify(identityDeactivator, never()).deactivateUser(any());
    verify(userService, never()).saveUser(any());
    verify(askerEnquiryCloser, never()).closeOpenEnquiries(any());
  }

  @Test
  public void
      deactivateAndFlagUserAccountForDeletion_Should_DeactivateKeycloakAccountAndSetDeleteDate() {
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUser(USER_ID)).thenReturn(Optional.of(USER));

    this.accountProvider.deactivateAndFlagUserAccountForDeletion();

    verify(identityDeactivator, times(1)).deactivateUser(USER.getUserId());
    verify(deletionLifecycleService, times(1)).beginUserDeletion(USER, USER.getUserId());
    verify(deletionNoticeService).accountDeletionScheduled(USER);
    verify(userService, times(1)).saveUser(USER);
  }

  /** A login switched off without the flag would be locked out and never deleted. */
  @Test
  void deactivateAndFlagUserAccountForDeletion_Should_LeaveTheLoginOn_When_theFlagCannotBeSaved() {
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUser(USER_ID)).thenReturn(Optional.of(USER));
    when(userService.saveUser(USER)).thenThrow(new IllegalStateException("database down"));

    org.junit.jupiter.api.Assertions.assertThrows(
        IllegalStateException.class,
        () -> accountProvider.deactivateAndFlagUserAccountForDeletion());

    verify(identityDeactivator, never()).deactivateUser(any());
    verify(deletionNoticeService, never()).accountDeletionScheduled(any());
  }

  @Test
  void deactivateAndFlagUserAccountForDeletion_Should_KeepTheDeletion_When_theLoginStaysOn() {
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUser(USER_ID)).thenReturn(Optional.of(USER));
    org.mockito.Mockito.doThrow(new IllegalStateException("keycloak down"))
        .when(identityDeactivator)
        .deactivateUser(USER.getUserId());

    accountProvider.deactivateAndFlagUserAccountForDeletion();

    verify(userService).saveUser(USER);
    verify(askerEnquiryCloser).closeOpenEnquiries(USER);
    verify(deletionNoticeService).accountDeletionScheduled(USER);
  }

  @Test
  public void updateUserMobileToken_Should_updateUsersMobileToken_When_mobileTokenIsValidString() {
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUser(USER_ID)).thenReturn(Optional.of(USER));
    when(userService.getUserForUpdate(USER_ID)).thenReturn(Optional.of(USER));

    this.accountProvider.updateUserMobileToken("mobileToken");

    ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
    verify(this.userService, times(1)).saveUser(captor.capture());
    assertThat(captor.getValue().getMobileToken()).isEqualTo("mobileToken");
  }

  @Test
  public void updateUserMobileToken_Should_updateUsersMobileToken_When_mobileTokenIsNull() {
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUser(USER_ID)).thenReturn(Optional.of(USER));
    when(userService.getUserForUpdate(USER_ID)).thenReturn(Optional.of(USER));

    this.accountProvider.updateUserMobileToken(null);

    ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
    verify(this.userService, times(1)).saveUser(captor.capture());
    assertThat(captor.getValue().getMobileToken()).isNull();
  }

  @Test
  public void updateUserMobileToken_Should_updateUsersMobileToken_When_mobileTokenIsEmptyString() {
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUser(USER_ID)).thenReturn(Optional.of(USER));
    when(userService.getUserForUpdate(USER_ID)).thenReturn(Optional.of(USER));

    this.accountProvider.updateUserMobileToken("");

    ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
    verify(this.userService, times(1)).saveUser(captor.capture());
    assertThat(captor.getValue().getMobileToken()).isEmpty();
  }

  @Test
  public void addMobileAppToken_Should_callUserServiceAndConsultantService() {
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);

    this.accountProvider.addMobileAppToken("token");

    verify(this.userService, times(1)).addMobileAppToken(USER_ID, "token");
    verify(this.consultantService, times(1)).addMobileAppToken(USER_ID, "token");
  }
}
