package de.caritas.cob.userservice.api.adapters.web.controller;

import static de.caritas.cob.userservice.api.adapters.web.controller.UserControllerIT.PATH_GET_PUBLIC_CONSULTANT_DATA;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_ACCEPT_ENQUIRY;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_ARCHIVE_SESSION;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_CREATE_ENQUIRY_MESSAGE;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_DEARCHIVE_SESSION;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_DELETE_FLAG_USER_DELETED;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_GET_CHAT;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_GET_CHAT_MEMBERS;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_GET_CONSULTANTS;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_GET_ENQUIRIES_FOR_AGENCY;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_GET_OPEN_SESSIONS_FOR_AUTHENTICATED_CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_GET_SESSIONS_FOR_AUTHENTICATED_CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_GET_SESSIONS_FOR_AUTHENTICATED_USER;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_GET_SESSION_FOR_CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_GET_TEAM_SESSIONS_FOR_AUTHENTICATED_CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_GET_USER_DATA;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_POST_CHAT_NEW;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_POST_IMPORT_CONSULTANTS;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_POST_REGISTER_NEW_CONSULTING_TYPE;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_PUT_ADD_MOBILE_TOKEN;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_PUT_ASSIGN_SESSION;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_PUT_CHAT_START;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_PUT_CHAT_STOP;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_PUT_CONSULTANT_ABSENT;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_PUT_JOIN_CHAT;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_PUT_LEAVE_CHAT;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_PUT_UPDATE_CHAT;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_PUT_UPDATE_EMAIL;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_PUT_UPDATE_MOBILE_TOKEN;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_PUT_UPDATE_PASSWORD;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_PUT_UPDATE_SESSION_DATA;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_RECORD_SESSION_CONSENT;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.PATH_UPDATE_KEY;
import static de.caritas.cob.userservice.api.testHelper.RequestBodyConstants.VALID_UPDATE_CHAT_BODY;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CHAT_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.MATRIX_ROOM_ID;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.IdentityManager;
import de.caritas.cob.userservice.api.Messenger;
import de.caritas.cob.userservice.api.adapters.web.dto.ChatInfoResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ChatInfoResponseDTO.CallerBanStateEnum;
import de.caritas.cob.userservice.api.adapters.web.dto.EmailDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.MobileTokenDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.OneTimePasswordDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionDataDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UpdateConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDataResponseDTO;
import de.caritas.cob.userservice.api.admin.service.consultant.update.ConsultantUpdateService;
import de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.facade.CreateSessionFacade;
import de.caritas.cob.userservice.api.facade.DeleteCircleFacade;
import de.caritas.cob.userservice.api.facade.EmailNotificationFacade;
import de.caritas.cob.userservice.api.facade.GetChatFacade;
import de.caritas.cob.userservice.api.facade.GetChatMembersFacade;
import de.caritas.cob.userservice.api.facade.JoinAndLeaveChatFacade;
import de.caritas.cob.userservice.api.facade.StartChatFacade;
import de.caritas.cob.userservice.api.facade.StopChatFacade;
import de.caritas.cob.userservice.api.facade.userdata.AskerDataProvider;
import de.caritas.cob.userservice.api.facade.userdata.ConsultantDataFacade;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ChatPermissionVerifier;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.identity.IdentityOtpCredential;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.IdentityAccountRemover;
import de.caritas.cob.userservice.api.port.out.IdentityAccountStatusLookup;
import de.caritas.cob.userservice.api.port.out.IdentityAuthentication;
import de.caritas.cob.userservice.api.port.out.IdentityClient;
import de.caritas.cob.userservice.api.port.out.IdentityDeactivator;
import de.caritas.cob.userservice.api.port.out.IdentityDummyEmailUpdater;
import de.caritas.cob.userservice.api.port.out.IdentityEmailAddressUpdater;
import de.caritas.cob.userservice.api.port.out.IdentityEmailOwnerLookup;
import de.caritas.cob.userservice.api.port.out.IdentityLocaleLookup;
import de.caritas.cob.userservice.api.port.out.IdentityPasswordChangeRequirement;
import de.caritas.cob.userservice.api.port.out.IdentityPasswordUpdater;
import de.caritas.cob.userservice.api.port.out.IdentityProfileLookup;
import de.caritas.cob.userservice.api.port.out.IdentityProfileUpdater;
import de.caritas.cob.userservice.api.port.out.IdentityReactivator;
import de.caritas.cob.userservice.api.port.out.IdentityRoleLookup;
import de.caritas.cob.userservice.api.port.out.IdentityRoleUpdater;
import de.caritas.cob.userservice.api.port.out.IdentitySecondFactor;
import de.caritas.cob.userservice.api.port.out.IdentityTenantUpdater;
import de.caritas.cob.userservice.api.port.out.IdentityUsernameAvailability;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.ChatService;
import de.caritas.cob.userservice.api.service.ConsultantAgencyService;
import de.caritas.cob.userservice.api.service.ConsultantImportService;
import de.caritas.cob.userservice.api.service.ConsultantPublicSlugService;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.DecryptionService;
import de.caritas.cob.userservice.api.service.LogService;
import de.caritas.cob.userservice.api.service.SessionDataService;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteService;
import de.caritas.cob.userservice.api.service.archive.SessionArchiveService;
import de.caritas.cob.userservice.api.service.notification.RequestedContactSheetService;
import de.caritas.cob.userservice.api.service.session.SessionConsentService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.session.SessionTopicEnrichmentService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.service.user.UserService;
import jakarta.servlet.http.Cookie;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.apache.commons.lang3.RandomStringUtils;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@TestPropertySource(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:user-controller-auth;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE;MODE=MariaDB;NON_KEYWORDS=USER",
      "spring.datasource.username=sa",
      "spring.datasource.password=sa",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.jpa.hibernate.ddl-auto=create-drop",
      "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
      "keycloak.auth-server-url=https://auth.testing",
      "keycloak.realm=testing",
      "keycloak.config.admin-username=admin",
      "keycloak.config.admin-password=secret",
      "identity.openid-connect-url=https://auth.testing/realms/testing/protocol/openid-connect",
      "consulting.type.service.api.url=https://consulting-type.testing/service",
      "tenant.service.api.url=https://tenant.testing/service",
      "matrix.apiUrl=https://matrix.testing",
      "matrix.registrationSharedSecret=secret",
      "csrf.whitelist.config-uris=/actuator/health",
      "identity.otp-allowed-for-users=true",
      "identity.otp-allowed-for-consultants=true"
    })
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureTestDatabase(replace = Replace.NONE)
@ActiveProfiles("testing")
class UserControllerAuthorizationIT {

  private static final EasyRandom easyRandom = new EasyRandom();
  private static final ObjectMapper objectMapper = new ObjectMapper();

  private static final String CSRF_HEADER = "X-CSRF-Token";
  private static final String CSRF_VALUE = "test";
  private static final Cookie CSRF_COOKIE = new Cookie("CSRF-TOKEN", CSRF_VALUE);

  @Autowired private MockMvc mvc;

  @MockitoBean
  private de.caritas.cob.userservice.api.service.session.DeletedAskerSessionService
      deletedAskerSessionService;

  @MockitoBean
  private de.caritas.cob.userservice.api.service.livechat.LiveChatAccountConversionService
      liveChatAccountConversionService;

  @MockitoBean
  private de.caritas.cob.userservice.api.service.temporaryaccount.TemporaryAccountKeepService
      temporaryAccountKeepService;

  @MockitoBean private UserService userService;
  @MockitoBean private SessionService sessionService;
  @MockitoBean private SessionRepository sessionRepository;
  @MockitoBean private UserRepository userRepository;
  @MockitoBean private LogService logService;
  @MockitoBean private AuthenticatedUser authenticatedUser;
  @MockitoBean private ConsultantDataFacade consultantDataFacade;
  @MockitoBean private EmailNotificationFacade emailNotificationFacade;
  @MockitoBean private ConsultantImportService consultantImportService;
  @MockitoBean private ConsultantAgencyService consultantAgencyService;

  @MockitoBean(
      extraInterfaces = {
        IdentityAccountRemover.class,
        IdentityAccountStatusLookup.class,
        IdentityAuthentication.class,
        IdentityDeactivator.class,
        IdentityReactivator.class,
        IdentityDummyEmailUpdater.class,
        IdentityEmailAddressUpdater.class,
        IdentityEmailOwnerLookup.class,
        IdentityLocaleLookup.class,
        IdentityPasswordChangeRequirement.class,
        IdentityPasswordUpdater.class,
        IdentityProfileLookup.class,
        IdentityProfileUpdater.class,
        IdentityRoleLookup.class,
        IdentityRoleUpdater.class,
        IdentitySecondFactor.class,
        IdentityTenantUpdater.class,
        IdentityUsernameAvailability.class
      })
  private IdentityClient identityClient;

  @MockitoBean private IdentityManager identityManager;
  @MockitoBean private AccountInviteService accountInviteService;
  @MockitoBean private DecryptionService encryptionService;
  @MockitoBean private ChatService chatService;
  @MockitoBean private StartChatFacade startChatFacade;
  @MockitoBean private JoinAndLeaveChatFacade joinChatFacade;
  @MockitoBean private GetChatFacade getChatFacade;
  @MockitoBean private ChatPermissionVerifier chatPermissionVerifier;
  @MockitoBean private StopChatFacade stopChatFacade;
  @MockitoBean private DeleteCircleFacade deleteCircleFacade;
  @MockitoBean private GetChatMembersFacade getChatMembersFacade;
  @MockitoBean private UserHelper userHelper;
  @MockitoBean private CreateSessionFacade createSessionFacade;
  @MockitoBean private UserAccountService userAccountService;
  @MockitoBean private SessionDataService sessionDataService;
  @MockitoBean private SessionArchiveService sessionArchiveService;

  @MockitoBean
  private de.caritas.cob.userservice.api.service.furthercounselling
          .FurtherCounsellingRecommendationService
      furtherCounsellingRecommendationService;

  @MockitoBean private SessionConsentService sessionConsentService;
  @MockitoBean private RequestedContactSheetService requestedContactSheetService;
  @MockitoBean private ConsultantUpdateService consultantUpdateService;
  @MockitoBean private ConsultantService consultantService;
  @MockitoBean private ConsultantPublicSlugService consultantPublicSlugService;
  @MockitoBean private AskerDataProvider askerDataProvider;

  @MockitoBean private SessionTopicEnrichmentService sessionTopicEnrichmentService;

  @MockitoBean(name = "messenger")
  @SuppressWarnings("unused")
  private Messenger concreteMessenger;

  /** POST on /users/askers/consultingType/new (role: asker) */
  @Test
  void
      registerNewConsultingType_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
          throws Exception {

    mvc.perform(
            post(PATH_POST_REGISTER_NEW_CONSULTING_TYPE)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(authenticatedUser, sessionService, sessionRepository);
  }

  @Test
  void userExists_Should_ReturnUnauthorized_WhenNoKeycloakAuthorization() throws Exception {
    var username = "john@doe.com";

    mvc.perform(get("/users/{username}", username).accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoInteractions(identityManager);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.TECHNICAL_DEFAULT})
  void userExists_Should_ReturnNotFound_WhenTechnicalUserIsAuthorized() throws Exception {
    var username = "john@doe.com";
    when(identityManager.isUsernameAvailable(username)).thenReturn(true);

    mvc.perform(get("/users/{username}", username).accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNotFound());

    verify(identityManager).isUsernameAvailable(username);
  }

  @Test
  void usernameAvailability_Should_StayPublic_WhenNoKeycloakAuthorization() throws Exception {
    var username = "john@doe.com";
    when(identityManager.isUsernameAvailable(username)).thenReturn(true);

    mvc.perform(get("/users/availability/{username}", username).accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNoContent());

    verify(identityManager).isUsernameAvailable(username);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      registerNewConsultingType_Should_ReturnForbiddenAndCallNoMethods_WhenNoAskerDefaultAuthority()
          throws Exception {

    mvc.perform(
            post(PATH_POST_REGISTER_NEW_CONSULTING_TYPE)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(authenticatedUser, userService, createSessionFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void registerNewConsultingType_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens()
      throws Exception {

    mvc.perform(
            post(PATH_POST_REGISTER_NEW_CONSULTING_TYPE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(authenticatedUser, sessionService, sessionRepository);
  }

  /** GET on /users/sessions/open (role: consultant) */
  @Test
  void
      getOpenSessionsForAuthenticatedConsultant_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
          throws Exception {

    mvc.perform(
            get(PATH_GET_OPEN_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(authenticatedUser, sessionService, sessionRepository);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      getOpenSessionsForAuthenticatedConsultant_Should_ReturnForbiddenAndCallNoMethods_WhenNoConsultantDefaultAuthority()
          throws Exception {

    mvc.perform(
            get(PATH_GET_OPEN_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(authenticatedUser, sessionService, sessionRepository);
  }

  /** GET on /users/sessions/consultants/new (role: consultant) */
  @Test
  void getEnquiriesForAgency_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            get(PATH_GET_ENQUIRIES_FOR_AGENCY)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(authenticatedUser, sessionService, sessionRepository);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      getEnquiriesForAgency_Should_ReturnForbiddenAndCallNoMethods_WhenNoConsultantDefaultAuthority()
          throws Exception {

    mvc.perform(
            get(PATH_GET_ENQUIRIES_FOR_AGENCY)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(authenticatedUser, sessionService, sessionRepository);
  }

  /** PUT on /users/sessions/new/{sessionId} (role: consultant) */
  @Test
  void acceptEnquiry_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            put(PATH_ACCEPT_ENQUIRY + "/1")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(authenticatedUser, sessionService, sessionRepository);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void acceptEnquiry_Should_ReturnForbiddenAndCallNoMethods_WhenNoConsultantDefaultAuthority()
      throws Exception {

    mvc.perform(
            put(PATH_ACCEPT_ENQUIRY + "/1")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(authenticatedUser, sessionService, sessionRepository);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void acceptEnquiry_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens() throws Exception {

    mvc.perform(
            put(PATH_ACCEPT_ENQUIRY + "/1")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(authenticatedUser, sessionService, sessionRepository);
  }

  /** POST on /users/sessions/askers/new (role: user) */
  @Test
  void createEnquiryMessage_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            post(PATH_CREATE_ENQUIRY_MESSAGE)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(
        authenticatedUser, sessionService, sessionRepository, userService, userRepository);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void createEnquiryMessage_Should_ReturnForbiddenAndCallNoMethods_WhenNoUserDefaultAuthority()
      throws Exception {

    mvc.perform(
            post(PATH_CREATE_ENQUIRY_MESSAGE)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(
        authenticatedUser, sessionService, sessionRepository, userService, userRepository);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void createEnquiryMessage_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens()
      throws Exception {

    mvc.perform(
            post(PATH_CREATE_ENQUIRY_MESSAGE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(
        authenticatedUser, sessionService, sessionRepository, userService, userRepository);
  }

  /** GET on /users/sessions/askers (role: user) */
  @Test
  void
      getSessionsForAuthenticatedUser_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
          throws Exception {

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_USER)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(authenticatedUser, sessionService, sessionRepository);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      getSessionsForAuthenticatedUser_Should_ReturnForbiddenAndCallNoMethods_WhenNoUserDefaultAuthority()
          throws Exception {

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_USER)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(authenticatedUser, sessionService, sessionRepository);
  }

  /** PUT on /users/consultants/absences (role: consultant) */
  @Test
  void updateAbsence_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_CONSULTANT_ABSENT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantDataFacade, logService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void updateAbsence_Should_ReturnForbiddenAndCallNoMethods_WhenNoConsultantDefaultAuthority()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_CONSULTANT_ABSENT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantDataFacade, logService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void updateAbsence_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens() throws Exception {

    mvc.perform(
            put(PATH_PUT_CONSULTANT_ABSENT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantDataFacade, logService);
  }

  // "Keep account" (#1662): only the authenticated advice seeker, for their own account.

  @ParameterizedTest
  @ValueSource(strings = {"/users/temporary-account/keep", "/service/users/temporary-account/keep"})
  void keepTemporaryAccountRequiresAuthentication(String path) throws Exception {
    mvc.perform(
            post(path)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\"chosen-password-123\"}"))
        .andExpect(status().isUnauthorized());
    verifyNoMoreInteractions(temporaryAccountKeepService);
  }

  @ParameterizedTest
  @ValueSource(strings = {"/users/temporary-account/keep", "/service/users/temporary-account/keep"})
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void keepTemporaryAccountRejectsCounsellors(String path) throws Exception {
    mvc.perform(
            post(path)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\"chosen-password-123\"}"))
        .andExpect(status().isForbidden());
    verifyNoMoreInteractions(temporaryAccountKeepService);
  }

  @ParameterizedTest
  @ValueSource(strings = {"/users/temporary-account/keep", "/service/users/temporary-account/keep"})
  @WithMockUser(authorities = AuthorityValue.USER_DEFAULT)
  void keepTemporaryAccountActsOnTheCallersOwnAccountOnly(String path) throws Exception {
    when(authenticatedUser.getUserId()).thenReturn("guest-id");
    mvc.perform(
            post(path)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\"chosen-password-123\",\"userId\":\"someone-else\"}"))
        .andExpect(status().isNoContent());
    verify(temporaryAccountKeepService).keep("guest-id", "chosen-password-123");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/live-chat-account/conversion",
        "/service/users/live-chat-account/conversion"
      })
  void liveChatConversionStatusRequiresAuthentication(String path) throws Exception {
    mvc.perform(get(path)).andExpect(status().isUnauthorized());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/live-chat-account/conversion",
        "/service/users/live-chat-account/conversion"
      })
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void liveChatConversionStatusRejectsCounsellors(String path) throws Exception {
    mvc.perform(get(path)).andExpect(status().isForbidden());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/live-chat-account/conversion",
        "/service/users/live-chat-account/conversion"
      })
  @WithMockUser(authorities = AuthorityValue.USER_DEFAULT)
  void liveChatConversionStatusReturnsOnlyOwnState(String path) throws Exception {
    when(authenticatedUser.getUsername()).thenReturn("guest-name");
    when(liveChatAccountConversionService.status())
        .thenReturn(
            new de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService.Status(
                "guest-id", "PROMOTION_PENDING", "intent", false));
    mvc.perform(get(path))
        .andExpect(status().isOk())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.state")
                .value("PROMOTION_PENDING"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.intentId")
                .value("intent"));
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.USER_DEFAULT)
  void liveChatConversionStatusExposesFinishedOrigin() throws Exception {
    when(authenticatedUser.getUsername()).thenReturn("guest-name");
    when(liveChatAccountConversionService.status())
        .thenReturn(
            new de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService.Status(
                "guest-id", "PROMOTION_PENDING", "intent", true));
    mvc.perform(get("/users/live-chat-account/conversion"))
        .andExpect(status().isOk())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                    "$.finishedOrigin")
                .value(true));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/live-chat-account/conversion",
        "/service/users/live-chat-account/conversion"
      })
  void liveChatConversionRequiresAuthentication(String path) throws Exception {
    mvc.perform(
            post(path)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"expectedUserId\":\"guest-id\",\"intentId\":\"123e4567-e89b-12d3-a456-426614174000\",\"password\":\"chosen-password-123\",\"recoveryKeySaved\":true}"))
        .andExpect(status().isUnauthorized());
    verifyNoMoreInteractions(liveChatAccountConversionService);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/live-chat-account/conversion",
        "/service/users/live-chat-account/conversion"
      })
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void liveChatConversionRejectsCounsellors(String path) throws Exception {
    mvc.perform(
            post(path)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"expectedUserId\":\"guest-id\",\"intentId\":\"123e4567-e89b-12d3-a456-426614174000\",\"password\":\"chosen-password-123\",\"recoveryKeySaved\":true}"))
        .andExpect(status().isForbidden());
    verifyNoMoreInteractions(liveChatAccountConversionService);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/live-chat-account/conversion",
        "/service/users/live-chat-account/conversion"
      })
  @WithMockUser(authorities = AuthorityValue.USER_DEFAULT)
  void liveChatConversionAllowsTheAuthenticatedAsker(String path) throws Exception {
    when(authenticatedUser.getUsername()).thenReturn("synthetic-guest");
    mvc.perform(
            post(path)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"expectedUserId\":\"guest-id\",\"intentId\":\"123e4567-e89b-12d3-a456-426614174000\",\"password\":\"chosen-password-123\",\"recoveryKeySaved\":true}"))
        .andExpect(status().isOk());
    verify(liveChatAccountConversionService)
        .convert("guest-id", "123e4567-e89b-12d3-a456-426614174000", "chosen-password-123");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/live-chat-account/conversion",
        "/service/users/live-chat-account/conversion"
      })
  @WithMockUser(authorities = AuthorityValue.USER_DEFAULT)
  void liveChatConversionRejectsUnconfirmedRecoveryKey(String path) throws Exception {
    mvc.perform(
            post(path)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"expectedUserId\":\"guest-id\",\"intentId\":\"123e4567-e89b-12d3-a456-426614174000\",\"password\":\"chosen-password-123\",\"recoveryKeySaved\":false}"))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(liveChatAccountConversionService);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/live-chat-account/conversion",
        "/service/users/live-chat-account/conversion"
      })
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT, AuthorityValue.CONSULTANT_DEFAULT})
  void mixedUserAndConsultantCannotConvert(String path) throws Exception {
    mvc.perform(
            post(path)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"expectedUserId\":\"guest-id\",\"intentId\":\"123e4567-e89b-12d3-a456-426614174000\",\"password\":\"chosen-password-123\",\"recoveryKeySaved\":true}"))
        .andExpect(status().isForbidden());
    verifyNoInteractions(liveChatAccountConversionService);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/live-chat-account/conversion",
        "/service/users/live-chat-account/conversion"
      })
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT, AuthorityValue.USER_ADMIN})
  void mixedUserAndAdminCannotConvert(String path) throws Exception {
    mvc.perform(
            post(path)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"expectedUserId\":\"guest-id\",\"intentId\":\"123e4567-e89b-12d3-a456-426614174000\",\"password\":\"chosen-password-123\",\"recoveryKeySaved\":true}"))
        .andExpect(status().isForbidden());
    verifyNoInteractions(liveChatAccountConversionService);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/sessions/consultants/deleted-askers",
        "/service/users/sessions/consultants/deleted-askers"
      })
  void deletedAskerSessionsRequireAuthentication(String path) throws Exception {
    mvc.perform(get(path)).andExpect(status().isUnauthorized());
    verifyNoMoreInteractions(deletedAskerSessionService);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/sessions/consultants/deleted-askers",
        "/service/users/sessions/consultants/deleted-askers"
      })
  @WithMockUser(authorities = AuthorityValue.USER_DEFAULT)
  void deletedAskerSessionsRejectAskers(String path) throws Exception {
    mvc.perform(get(path)).andExpect(status().isForbidden());
    verifyNoMoreInteractions(deletedAskerSessionService);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/sessions/consultants/deleted-askers",
        "/service/users/sessions/consultants/deleted-askers"
      })
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void deletedAskerSessionsReturnOnlyCallingCounsellorsData(String path) throws Exception {
    when(authenticatedUser.getUserId()).thenReturn("consultant-1");
    mvc.perform(get(path)).andExpect(status().isOk());
    verify(deletedAskerSessionService).findForConsultant("consultant-1", false);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/sessions/consultants/deleted-askers/77/archive",
        "/service/users/sessions/consultants/deleted-askers/77/archive"
      })
  @WithMockUser(authorities = AuthorityValue.USER_DEFAULT)
  void archiveDeletedAskerSessionRejectsAskers(String path) throws Exception {
    mvc.perform(put(path).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());
    verifyNoMoreInteractions(deletedAskerSessionService);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/sessions/consultants/deleted-askers/77/archive",
        "/service/users/sessions/consultants/deleted-askers/77/archive"
      })
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void archiveDeletedAskerSessionArchivesOnlyTheCallingCounsellorsPlaceholder(String path)
      throws Exception {
    when(authenticatedUser.getUserId()).thenReturn("consultant-1");
    when(deletedAskerSessionService.archive("consultant-1", 77L)).thenReturn(true);
    mvc.perform(put(path).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isNoContent());
    verify(deletedAskerSessionService).archive("consultant-1", 77L);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/users/sessions/consultants/deleted-askers/77/archive",
        "/service/users/sessions/consultants/deleted-askers/77/archive"
      })
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void archiveDeletedAskerSessionRequiresCsrfToken(String path) throws Exception {
    mvc.perform(put(path)).andExpect(status().isForbidden());
    verifyNoMoreInteractions(deletedAskerSessionService);
  }

  /** GET on /users/sessions/consultants (role: consultants) */
  @Test
  void
      getSessionsForAuthenticatedConsultant_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
          throws Exception {

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(authenticatedUser, sessionService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      getSessionsForAuthenticatedConsultant_Should_ReturnForbiddenAndCallNoMethods_WhenNoConsultantDefaultAuthority()
          throws Exception {

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(authenticatedUser, sessionService);
  }

  @Test
  void getUserData_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            get(PATH_GET_USER_DATA)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantDataFacade, logService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      getUserData_Should_ReturnForbiddenAndCallNoMethods_WhenNoUserDefaultAuthorityOrConsultantDefaultAuthority()
          throws Exception {

    mvc.perform(
            get(PATH_GET_USER_DATA)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantDataFacade, logService);
  }

  /** GET on /users/sessions/consultants (role: consultants) */
  @Test
  void
      getTeamSessionsForAuthenticatedConsultant_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
          throws Exception {

    mvc.perform(
            get(PATH_GET_TEAM_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(authenticatedUser, sessionService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      getTeamSessionsForAuthenticatedConsultant_Should_ReturnForbiddenAndCallNoMethods_WhenNoConsultantDefaultAuthority()
          throws Exception {

    mvc.perform(
            get(PATH_GET_TEAM_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(authenticatedUser, sessionService);
  }

  /** POST on /users/consultants/import (role: technical) */
  @Test
  void importConsultants_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            post(PATH_POST_IMPORT_CONSULTANTS)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantImportService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void importConsultants_Should_ReturnForbiddenAndCallNoMethods_WhenNoTechnicalDefaultAuthority()
      throws Exception {

    mvc.perform(
            post(PATH_POST_IMPORT_CONSULTANTS)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantImportService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.TECHNICAL_DEFAULT})
  void importConsultants_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens()
      throws Exception {

    mvc.perform(
            post(PATH_POST_IMPORT_CONSULTANTS)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantImportService);
  }

  @Test
  void getLanguages_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens() throws Exception {
    mvc.perform(
            post("/users/consultants/languages")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantAgencyService);
  }

  @Test
  void getLanguages_Should_ReturnOkForAnonymousCaller_WhenPathIsServicePrefixed() throws Exception {
    when(consultantAgencyService.getLanguageCodesOfAgency(1L)).thenReturn(Set.of("de"));

    mvc.perform(
            get("/service/users/consultants/languages")
                .param("agencyId", "1")
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.languages[0]").value("de"));

    verify(consultantAgencyService).getLanguageCodesOfAgency(1L);
  }

  @Test
  void getLanguages_Should_ReturnOkForAnonymousCaller_WhenPathIsUnprefixed() throws Exception {
    when(consultantAgencyService.getLanguageCodesOfAgency(1L)).thenReturn(Set.of("de"));

    mvc.perform(
            get("/users/consultants/languages")
                .param("agencyId", "1")
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.languages[0]").value("de"));

    verify(consultantAgencyService).getLanguageCodesOfAgency(1L);
  }

  @Test
  void getSessionForId_Should_StillRejectAnonymousCaller_WhenPathIsServicePrefixed()
      throws Exception {
    mvc.perform(get("/service/users/sessions/room/1").accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void searchConsultantsShouldReturnUnauthorizedWhenNoKeycloakAuthorization() throws Exception {
    mvc.perform(
            get("/users/consultants/search")
                .accept("application/hal+json")
                .param("query", "e")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ANONYMOUS_DEFAULT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS
      })
  void searchConsultantsShouldReturnForbiddenWhenNoUserAdminAuthority() throws Exception {
    mvc.perform(
            get("/users/consultants/search")
                .accept("application/hal+json")
                .param("query", "e")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());
  }

  /** GET on /users/consultants (authority: VIEW_AGENCY_CONSULTANTS) */
  @Test
  void getConsultants_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            get(PATH_GET_CONSULTANTS)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantAgencyService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void getConsultants_Should_ReturnForbiddenAndCallNoMethods_WhenNoViewAgencyConsultantsAuthority()
      throws Exception {

    mvc.perform(
            get(PATH_GET_CONSULTANTS)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantAgencyService);
  }

  /**
   * PUT on /users/sessions/{sessionId}/consultant/{consultantId} (authority:
   * ASSIGN_CONSULTANT_TO_ENQUIRY and/or ASSIGN_CONSULTANT_TO_SESSION)
   */
  @Test
  void assignSession_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_ASSIGN_SESSION)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantDataFacade, sessionService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY})
  void assignSession_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens() throws Exception {

    mvc.perform(
            put(PATH_PUT_ASSIGN_SESSION)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantDataFacade, sessionService);
  }

  /** PUT on /users/password/change (authorities: CONSULTANT_DEFAULT, USER_DEFAULT) */
  @Test
  void updatePassword_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_PASSWORD)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(identityClient, authenticatedUser);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      updatePassword_Should_ReturnForbiddenAndCallNoMethods_WhenNoDefaultConsultantOrDefaultUserAuthority()
          throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_PASSWORD)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(identityClient, authenticatedUser);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.USER_DEFAULT
      })
  void updatePassword_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens() throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_PASSWORD)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(identityClient, authenticatedUser);
  }

  /** POST on /users/messages/key */
  @Test
  void updateKey_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            post(PATH_UPDATE_KEY)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(encryptionService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void updateKey_Should_ReturnForbiddenAndCallNoMethods_WhenNoTechnicalDefaultAuthority()
      throws Exception {

    mvc.perform(
            post(PATH_UPDATE_KEY)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(encryptionService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.TECHNICAL_DEFAULT})
  void updateKey_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens() throws Exception {

    mvc.perform(
            post(PATH_UPDATE_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(encryptionService);
  }

  /** POST on /users/chat/new */
  @Test
  void createChat_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            post(PATH_POST_CHAT_NEW)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void createChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoCreateNewChatAuthority()
      throws Exception {

    mvc.perform(
            post(PATH_POST_CHAT_NEW)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CREATE_NEW_CHAT})
  void createChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens() throws Exception {

    mvc.perform(
            post(PATH_POST_CHAT_NEW)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CREATE_NEW_CHAT})
  void createChat_Should_ReturnBadRequest_WhenProperlyAuthorized() throws Exception {

    mvc.perform(
            post(PATH_POST_CHAT_NEW)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  /** PUT on /users/chat/{chatId}/start */
  @Test
  void startChat_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_CHAT_START)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(startChatFacade);
    verifyNoMoreInteractions(chatPermissionVerifier);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void startChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoStartChatAuthority()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_CHAT_START)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(startChatFacade);
    verifyNoMoreInteractions(chatPermissionVerifier);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.START_CHAT})
  void startChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens() throws Exception {

    mvc.perform(
            put(PATH_PUT_CHAT_START)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(startChatFacade);
    verifyNoMoreInteractions(chatPermissionVerifier);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.START_CHAT})
  void startChat_Should_ReturnBadRequest_WhenProperlyAuthorized() throws Exception {

    mvc.perform(
            put(PATH_PUT_CHAT_START)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  /** PUT on /users/chat/{chatId}/join */
  @Test
  void joinChat_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_JOIN_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
    verifyNoMoreInteractions(userService);
    verifyNoMoreInteractions(joinChatFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void joinChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoUserOrConsultantAuthority()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_JOIN_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
    verifyNoMoreInteractions(userService);
    verifyNoMoreInteractions(joinChatFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void joinChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens() throws Exception {

    mvc.perform(
            put(PATH_PUT_JOIN_CHAT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
    verifyNoMoreInteractions(userService);
    verifyNoMoreInteractions(joinChatFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void joinChat_Should_ReturnOK_WhenProperlyAuthorizedAsConsultant() throws Exception {

    mvc.perform(
            put(PATH_PUT_JOIN_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void joinChat_Should_ReturnOK_WhenProperlyAuthorizedAsUser() throws Exception {

    mvc.perform(
            put(PATH_PUT_JOIN_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  /** GET on /users/chat/{chatId} */
  @Test
  void getChat_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            get(PATH_GET_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(getChatFacade);
    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
    verifyNoMoreInteractions(userService);
    verifyNoMoreInteractions(chatPermissionVerifier);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void getChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoUserOrConsultantAuthority()
      throws Exception {

    mvc.perform(
            get(PATH_GET_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(getChatFacade);
    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
    verifyNoMoreInteractions(userService);
    verifyNoMoreInteractions(chatPermissionVerifier);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void getChat_Should_ReturnOK_WhenProperlyAuthorizedAsConsultant() throws Exception {

    mvc.perform(
            get(PATH_GET_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void getChat_Should_ReturnOK_WhenProperlyAuthorizedAsUser() throws Exception {

    mvc.perform(
            get(PATH_GET_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void getChatSerializesOptedInOwnBanStateAndPreservesPlainPollResponse() throws Exception {
    var ordinaryChat =
        new ChatInfoResponseDTO().id(CHAT_ID).matrixRoomId(MATRIX_ROOM_ID).active(true);
    var checkedChat =
        new ChatInfoResponseDTO()
            .id(CHAT_ID)
            .matrixRoomId(MATRIX_ROOM_ID)
            .active(true)
            .callerBanState(CallerBanStateEnum.BANNED);
    when(getChatFacade.getChat(CHAT_ID, null)).thenReturn(ordinaryChat);
    when(getChatFacade.getChat(CHAT_ID, true)).thenReturn(checkedChat);

    mvc.perform(get(PATH_GET_CHAT).queryParam("includeCallerBan", "true"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.callerBanState").value("BANNED"));
    mvc.perform(get(PATH_GET_CHAT))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.callerBanState").doesNotHaveJsonPath());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.ANONYMOUS_DEFAULT})
  void anonymousAccountCannotOptIntoCallerBanLookup() throws Exception {
    mvc.perform(get(PATH_GET_CHAT).queryParam("includeCallerBan", "true"))
        .andExpect(status().isForbidden());
    verifyNoMoreInteractions(getChatFacade);
  }

  /** PUT on /users/chat/{chatId}/stop */
  @Test
  void stopChat_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_CHAT_STOP)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
    verifyNoMoreInteractions(stopChatFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void stopChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoStopChatAuthority() throws Exception {

    mvc.perform(
            put(PATH_PUT_CHAT_STOP)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
    verifyNoMoreInteractions(stopChatFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.STOP_CHAT})
  void stopChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens() throws Exception {

    mvc.perform(
            put(PATH_PUT_CHAT_STOP)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
    verifyNoMoreInteractions(stopChatFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.STOP_CHAT})
  void stopChat_Should_ReturnBadRequest_WhenProperlyAuthorized() throws Exception {

    mvc.perform(
            put(PATH_PUT_CHAT_STOP)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  /** DELETE on /users/chat/{chatId} (ORISO-Frontend#2730) */
  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.USER_ADMIN
      })
  void deleteChat_Should_ReturnForbidden_WhenNoUpdateChatAuthority() throws Exception {
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                    "/users/chat/1")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(deleteCircleFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.UPDATE_CHAT})
  void deleteChat_Should_ReturnForbidden_WhenNoCsrfTokens() throws Exception {
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                "/users/chat/1"))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(deleteCircleFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.UPDATE_CHAT})
  void deleteChat_Should_ReturnNoContent_WhenProperlyAuthorized() throws Exception {
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                    "/users/chat/1")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isNoContent());
  }

  /** GET on /users/chat/{chatId}/members */
  @Test
  void getChatMembers_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {
    mvc.perform(
            put(PATH_GET_CHAT_MEMBERS)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(getChatMembersFacade);
    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
    verifyNoMoreInteractions(userService);
    verifyNoMoreInteractions(chatPermissionVerifier);
    verifyNoMoreInteractions(userHelper);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void getChatMembers_Should_ReturnForbiddenAndCallNoMethods_WhenNoUserOrConsultantAuthority()
      throws Exception {

    mvc.perform(
            get(PATH_GET_CHAT_MEMBERS)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(getChatMembersFacade);
    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
    verifyNoMoreInteractions(userService);
    verifyNoMoreInteractions(chatPermissionVerifier);
    verifyNoMoreInteractions(userHelper);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void getChatMembers_Should_ReturnOK_WhenProperlyAuthorizedAsConsultant() throws Exception {

    mvc.perform(
            get(PATH_GET_CHAT_MEMBERS)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void getChatMembers_Should_ReturnOK_WhenProperlyAuthorizedAsUser() throws Exception {

    mvc.perform(
            get(PATH_GET_CHAT_MEMBERS)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  /** PUT on /users/chat/{chatId}/leave */
  @Test
  void leaveChat_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_LEAVE_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
    verifyNoMoreInteractions(userService);
    verifyNoMoreInteractions(joinChatFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void leaveChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoUserOrConsultantAuthority()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_LEAVE_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
    verifyNoMoreInteractions(userService);
    verifyNoMoreInteractions(joinChatFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void leaveChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens() throws Exception {

    mvc.perform(
            put(PATH_PUT_LEAVE_CHAT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(consultantDataFacade);
    verifyNoMoreInteractions(userService);
    verifyNoMoreInteractions(joinChatFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void leaveChat_Should_ReturnOK_WhenProperlyAuthorizedAsConsultant() throws Exception {

    mvc.perform(
            put(PATH_PUT_LEAVE_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void leaveChat_Should_ReturnOK_WhenProperlyAuthorizedAsUser() throws Exception {

    mvc.perform(
            put(PATH_PUT_LEAVE_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  void banUserFromChat_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {
    mvc.perform(
            post("/users/{userId}/chat/{chatId}/ban", UUID.randomUUID(), aPositiveLong())
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.USER_ADMIN,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY
      })
  void banUserFromChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoUpdateChatAuthority()
      throws Exception {
    mvc.perform(
            post("/users/{userId}/chat/{chatId}/ban", UUID.randomUUID(), aPositiveLong())
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.UPDATE_CHAT)
  void banUserFromChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfTokens() throws Exception {
    mvc.perform(
            post("/users/{userId}/chat/{chatId}/ban", UUID.randomUUID(), aPositiveLong())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());
  }

  /** PUT on /users/chat/{chatId}/update */
  @Test
  void updateChat_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(chatService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void updateChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoUserOrConsultantAuthority()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(chatService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.UPDATE_CHAT})
  void updateChat_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfToken() throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_CHAT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(chatService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.UPDATE_CHAT})
  void updateChat_Should_ReturnOK_WhenProperlyAuthorizedWithUpdateChatAuthority() throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_CHAT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(VALID_UPDATE_CHAT_BODY)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  /** GET on /users/consultants/sessions (role: consultants) */
  @Test
  void
      fetchSessionForConsultant_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
          throws Exception {

    mvc.perform(
            get(PATH_GET_SESSION_FOR_CONSULTANT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(userAccountService, sessionService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.START_CHAT,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.UPDATE_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      fetchSessionForConsultant_Should_ReturnForbiddenAndCallNoMethods_WhenNoConsultantDefaultAuthority()
          throws Exception {

    mvc.perform(
            get(PATH_GET_SESSION_FOR_CONSULTANT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(userAccountService, sessionService);
  }

  @Test
  void updateEmailAddress_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_EMAIL)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void updateEmailAddress_Should_ReturnForbiddenAndCallNoMethods_WhenNoUserOrConsultantAuthority()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_EMAIL)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void updateEmailAddress_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfToken()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_EMAIL)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void updateEmailAddress_Should_ReturnOK_WhenProperlyAuthorizedWithUpdateChatAuthority()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_EMAIL)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(givenAValidEmailDTO().getEmail()))
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  void deleteEmailAddress_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            delete("/users/email")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void deleteEmailAddress_Should_ReturnForbiddenAndCallNoMethods_WhenNoUserOrConsultantAuthority()
      throws Exception {

    mvc.perform(
            delete("/users/email")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void deleteEmailAddress_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfToken()
      throws Exception {

    mvc.perform(delete("/users/email").accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void deleteEmailAddress_Should_ReturnOK_WhenProperlyAuthorizedWithUpdateChatAuthority()
      throws Exception {

    mvc.perform(
            delete("/users/email")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  void
      deactivateAndFlagUserAccountForDeletion_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
          throws Exception {

    mvc.perform(
            delete(PATH_DELETE_FLAG_USER_DELETED)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN,
        AuthorityValue.CONSULTANT_DEFAULT
      })
  void
      deactivateAndFlagUserAccountForDeletion_Should_ReturnForbiddenAndCallNoMethods_WhenNoUserAuthority()
          throws Exception {

    mvc.perform(
            delete(PATH_DELETE_FLAG_USER_DELETED)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void
      deactivateAndFlagUserAccountForDeletion_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfToken()
          throws Exception {

    mvc.perform(
            delete(PATH_DELETE_FLAG_USER_DELETED)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  void updateMobileToken_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_MOBILE_TOKEN)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(userAccountService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void updateMobileToken_Should_ReturnForbiddenAndCallNoMethods_WhenNoUserOrConsultantAuthority()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_MOBILE_TOKEN)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(userAccountService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void updateMobileToken_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfToken() throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_MOBILE_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(userAccountService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void updateMobileToken_Should_ReturnOK_WhenProperlyAuthorizedWithUpdateChatAuthority()
      throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_MOBILE_TOKEN)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(new ObjectMapper().writeValueAsString(new MobileTokenDTO().token("token")))
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  void updateSessionData_Should_ReturnUnauthorizedAndCallNoMethods_When_NoKeycloakAuthorization()
      throws Exception {
    mvc.perform(
            put(PATH_PUT_UPDATE_SESSION_DATA)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(sessionDataService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void updateSessionData_Should_ReturnForbiddenAndCallNoMethods_When_NoUserOrConsultantAuthority()
      throws Exception {
    mvc.perform(
            put(PATH_PUT_UPDATE_SESSION_DATA)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(sessionDataService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void updateSessionData_Should_ReturnForbiddenAndCallNoMethods_When_NoCsrfToken()
      throws Exception {
    mvc.perform(
            put(PATH_PUT_UPDATE_SESSION_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(sessionDataService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.ANONYMOUS_DEFAULT})
  void updateSessionDataAllowsAnonymousAuthorityBeforeOwningServiceChecks() throws Exception {
    mvc.perform(
            put(PATH_PUT_UPDATE_SESSION_DATA)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    new ObjectMapper()
                        .writeValueAsString(new SessionDataDTO().displayName("katze_mika_1234"))))
        .andExpect(status().isOk());
    verify(sessionDataService)
        .saveSessionData(org.mockito.ArgumentMatchers.anyLong(), any(SessionDataDTO.class));
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void updateSessionData_Should_ReturnOK_When_ProperlyAuthorizedWithUserAuthority()
      throws Exception {
    mvc.perform(
            put(PATH_PUT_UPDATE_SESSION_DATA)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(new ObjectMapper().writeValueAsString(new SessionDataDTO().age("2")))
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  void patchUser_Should_ReturnUnauthorizedAndCallNoMethods_When_NoKeycloakAuthorization()
      throws Exception {
    mvc.perform(
            patch(PATH_GET_USER_DATA)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void patchUser_Should_ReturnForbiddenAndCallNoMethods_When_NoUserOrConsultantAuthority()
      throws Exception {
    mvc.perform(
            patch(PATH_GET_USER_DATA)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void patchUser_Should_ReturnForbiddenAndCallNoMethods_When_NoCsrfToken() throws Exception {
    mvc.perform(
            patch(PATH_GET_USER_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());
  }

  @Test
  void updateUserData_Should_ReturnUnauthorizedAndCallNoMethods_When_NoKeycloakAuthorization()
      throws Exception {
    mvc.perform(
            put(PATH_GET_USER_DATA)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(consultantDataFacade);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void updateUserData_Should_ReturnForbiddenAndCallNoMethods_When_NoUserOrConsultantAuthority()
      throws Exception {
    mvc.perform(
            put(PATH_GET_USER_DATA)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantDataFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void updateUserData_Should_ReturnForbiddenAndCallNoMethods_When_NoCsrfToken() throws Exception {
    mvc.perform(
            put(PATH_GET_USER_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(consultantDataFacade);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void updateUserData_Should_ReturnOK_When_ProperlyAuthorizedWithConsultantAuthority()
      throws Exception {
    var consultant = givenAValidConsultant();
    var updateConsultantDTO = givenAMinimalUpdateConsultantDto(consultant.getEmail());
    when(consultantUpdateService.updateConsultant(anyString(), any(), eq(false)))
        .thenReturn(consultant);

    mvc.perform(
            put(PATH_GET_USER_DATA)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(updateConsultantDTO))
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.ANONYMOUS_DEFAULT})
  void getUserData_Should_ReturnOK_When_AnonymousAuthority() throws Exception {

    when(this.authenticatedUser.getRoles()).thenReturn(Set.of(UserRole.ANONYMOUS.getValue()));
    // A live account: the random fill would also mark it as a deleted temporary account.
    var liveUser = new EasyRandom().nextObject(User.class);
    liveUser.setTemporaryAccountSnapshot(null);
    when(this.userAccountService.retrieveValidatedUser()).thenReturn(liveUser);
    when(askerDataProvider.retrieveData(any()))
        .thenReturn(easyRandom.nextObject(UserDataResponseDTO.class));

    mvc.perform(
            get(PATH_GET_USER_DATA)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  /** US#1796: the reason reaches the browser as a real response header, so the app can say why. */
  @Test
  @WithMockUser(authorities = {AuthorityValue.ANONYMOUS_DEFAULT})
  void getUserData_Should_Return401WithReason_When_TemporaryAccountDeletionStarted()
      throws Exception {

    when(this.authenticatedUser.getRoles()).thenReturn(Set.of(UserRole.ANONYMOUS.getValue()));
    var deletedGuest = new EasyRandom().nextObject(User.class);
    var snapshot = new de.caritas.cob.userservice.api.model.TemporaryAccountSnapshot();
    snapshot.setDeletionStartedAt(java.time.LocalDateTime.now().minusMinutes(5));
    deletedGuest.setTemporaryAccountSnapshot(snapshot);
    when(this.userAccountService.retrieveValidatedUser()).thenReturn(deletedGuest);

    mvc.perform(
            get(PATH_GET_USER_DATA)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                .string("X-Reason", "TEMPORARY_ACCOUNT_DELETED"));
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.ANONYMOUS_DEFAULT})
  void getAskerSessions_Should_ReturnNoContent_When_AnonymousAuthority() throws Exception {

    when(this.authenticatedUser.getRoles()).thenReturn(Set.of(UserRole.ANONYMOUS.getValue()));
    when(this.userAccountService.retrieveValidatedUser())
        .thenReturn(new EasyRandom().nextObject(User.class));

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_USER)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNoContent());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void archiveSession_Should_ReturnOK_When_ProperlyAuthorizedWithConsultantAuthority()
      throws Exception {
    mvc.perform(put(PATH_ARCHIVE_SESSION).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isOk());

    verify(this.sessionArchiveService).archiveSession(any());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.ANONYMOUS_DEFAULT})
  void recordSessionConsent_Should_BeAllowed_When_CallerIsAnAnonymousHelpSeeker() throws Exception {
    /* Gate 2 is passed by anonymous help-seekers above all, and they hold
    ANONYMOUS_DEFAULT rather than USER_DEFAULT. */
    mvc.perform(
            put(PATH_RECORD_SESSION_CONSENT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"legalVersionId\":7}"))
        .andExpect(status().isNoContent());

    verify(this.sessionConsentService).recordConsent(eq(123L), any(), eq(7L));
  }

  /**
   * ORISO-Frontend#2252: an invitation member may agree without a version when the advice centre
   * has no consent text of its own; the service decides who may (owners still get 400).
   */
  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void recordSessionConsent_Should_PassAnAbsentVersionOnToTheService() throws Exception {
    for (var body : new String[] {"{}", "{\"legalVersionId\":null}"}) {
      mvc.perform(
              put(PATH_RECORD_SESSION_CONSENT)
                  .cookie(CSRF_COOKIE)
                  .header(CSRF_HEADER, CSRF_VALUE)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(body))
          .andExpect(status().isNoContent());
    }

    verify(this.sessionConsentService, org.mockito.Mockito.times(2))
        .recordConsent(eq(123L), any(), org.mockito.ArgumentMatchers.isNull());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void recordSessionConsent_Should_ReturnForbiddenAndCallNoMethods_When_CallerIsAConsultant()
      throws Exception {
    // A counsellor can never agree on the help-seeker's behalf.
    mvc.perform(
            put(PATH_RECORD_SESSION_CONSENT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"legalVersionId\":7}"))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(sessionConsentService);
  }

  @Test
  void recordSessionConsent_Should_ReturnUnauthorizedAndCallNoMethods_When_NoKeycloakAuthorization()
      throws Exception {
    mvc.perform(
            put(PATH_RECORD_SESSION_CONSENT)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"legalVersionId\":7}"))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(sessionConsentService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.ANONYMOUS_DEFAULT})
  void contactSheetRequestAllowsTheAuthenticatedSeeker() throws Exception {
    when(authenticatedUser.getUserId()).thenReturn("asker");
    mvc.perform(
            post("/users/sessions/123/contact-sheet-email")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isNoContent());
    verify(requestedContactSheetService).send(123L, "asker");
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void contactSheetRequestRejectsConsultants() throws Exception {
    mvc.perform(
            post("/users/sessions/123/contact-sheet-email")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());
    verifyNoMoreInteractions(requestedContactSheetService);
  }

  @Test
  void contactSheetRequestRequiresAuthentication() throws Exception {
    mvc.perform(
            post("/users/sessions/123/contact-sheet-email")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());
    verifyNoMoreInteractions(requestedContactSheetService);
  }

  // ── FE#1876 ─────────────────────────────────────────────────────────────

  private static final String PATH_RECOMMEND_FURTHER_COUNSELLING =
      "/users/sessions/123/further-counselling-recommendation";
  private static final String PATH_END_TOPIC_DUPLICATE = "/users/askers/sessions/123/end-duplicate";

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void recommendFurtherCounselling_Should_ReturnNoContent_ForAConsultant() throws Exception {
    mvc.perform(
            post(PATH_RECOMMEND_FURTHER_COUNSELLING)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"topicId\":3,\"note\":\"Bitte melden\"}"))
        .andExpect(status().isNoContent());

    verify(furtherCounsellingRecommendationService).recommend(123L, 3L, "Bitte melden");
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void recommendFurtherCounselling_Should_ReturnBadRequest_WithoutTopic() throws Exception {
    mvc.perform(
            post(PATH_RECOMMEND_FURTHER_COUNSELLING)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"note\":\"x\"}"))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(furtherCounsellingRecommendationService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.USER_DEFAULT,
        AuthorityValue.ANONYMOUS_DEFAULT,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.USER_ADMIN
      })
  void recommendFurtherCounselling_Should_ReturnForbidden_ForEveryoneButConsultants()
      throws Exception {
    mvc.perform(
            post(PATH_RECOMMEND_FURTHER_COUNSELLING)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"topicId\":3}"))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(furtherCounsellingRecommendationService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void endTopicDuplicate_Should_ReturnNoContent_ForAnAsker() throws Exception {
    mvc.perform(put(PATH_END_TOPIC_DUPLICATE).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isNoContent());

    verify(sessionArchiveService).endTopicDuplicate(123L);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.CONSULTANT_DEFAULT,
        AuthorityValue.ANONYMOUS_DEFAULT,
        AuthorityValue.TECHNICAL_DEFAULT
      })
  void endTopicDuplicate_Should_ReturnForbidden_ForEveryoneButAskers() throws Exception {
    mvc.perform(put(PATH_END_TOPIC_DUPLICATE).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(sessionArchiveService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT})
  void endTopicDuplicate_Should_ReturnForbidden_WithoutCsrfToken() throws Exception {
    mvc.perform(put(PATH_END_TOPIC_DUPLICATE)).andExpect(status().isForbidden());

    verifyNoMoreInteractions(sessionArchiveService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT})
  void archiveSession_Should_ReturnForbiddenAndCallNoMethods_When_NoCsrfToken() throws Exception {
    mvc.perform(put(PATH_ARCHIVE_SESSION)).andExpect(status().isForbidden());

    verifyNoMoreInteractions(sessionArchiveService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN,
        AuthorityValue.USER_DEFAULT
      })
  void archiveSession_Should_ReturnForbiddenAndCallNoMethods_When_NoConsultantAuthority()
      throws Exception {
    mvc.perform(put(PATH_ARCHIVE_SESSION).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(sessionArchiveService);
  }

  @Test
  void archiveSession_Should_ReturnUnauthorizedAndCallNoMethods_When_NoKeycloakAuthorization()
      throws Exception {
    mvc.perform(put(PATH_ARCHIVE_SESSION).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(sessionArchiveService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT, AuthorityValue.USER_DEFAULT})
  void dearchiveSession_Should_ReturnOK_When_ProperlyAuthorizedWithConsultantAuthority()
      throws Exception {
    mvc.perform(put(PATH_DEARCHIVE_SESSION).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isOk());

    verify(this.sessionArchiveService).dearchiveSession(any());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT, AuthorityValue.USER_DEFAULT})
  void dearchiveSession_Should_ReturnForbiddenAndCallNoMethods_When_NoCsrfToken() throws Exception {
    mvc.perform(put(PATH_DEARCHIVE_SESSION)).andExpect(status().isForbidden());

    verifyNoMoreInteractions(sessionArchiveService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void dearchiveSession_Should_ReturnForbiddenAndCallNoMethods_When_NoConsultantAuthority()
      throws Exception {
    mvc.perform(put(PATH_DEARCHIVE_SESSION).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(sessionArchiveService);
  }

  @Test
  void dearchiveSession_Should_ReturnUnauthorizedAndCallNoMethods_When_NoKeycloakAuthorization()
      throws Exception {
    mvc.perform(put(PATH_DEARCHIVE_SESSION).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(sessionArchiveService);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT, AuthorityValue.USER_DEFAULT})
  void addMobileAppToken_Should_ReturnOK_When_ProperlyAuthorizedWithConsultantAuthority()
      throws Exception {
    mvc.perform(
            put(PATH_PUT_ADD_MOBILE_TOKEN)
                .cookie(CSRF_COOKIE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(new ObjectMapper().writeValueAsString(new MobileTokenDTO().token("test")))
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isOk());

    verify(this.userAccountService).addMobileAppToken("test");
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.CONSULTANT_DEFAULT, AuthorityValue.USER_DEFAULT})
  void addMobileAppToken_Should_ReturnForbiddenAndCallNoMethods_When_NoCsrfToken()
      throws Exception {
    mvc.perform(put(PATH_PUT_ADD_MOBILE_TOKEN)).andExpect(status().isForbidden());

    verifyNoMoreInteractions(userAccountService);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void addMobileAppToken_Should_ReturnForbiddenAndCallNoMethods_When_NoConsultantAuthority()
      throws Exception {
    mvc.perform(put(PATH_PUT_ADD_MOBILE_TOKEN).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(userAccountService);
  }

  @Test
  void addMobileAppToken_Should_ReturnUnauthorizedAndCallNoMethods_When_NoKeycloakAuthorization()
      throws Exception {
    mvc.perform(put(PATH_PUT_ADD_MOBILE_TOKEN).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(userAccountService);
  }

  @Test
  void
      deleteSessionAndInactiveUser_Should_ReturnUnauthorizedAndCallNoMethods_WhenNoKeycloakAuthorization()
          throws Exception {
    mvc.perform(
            delete("/users/sessions/" + aPositiveLong())
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void deleteSessionAndInactiveUser_Should_ReturnForbiddenAndCallNoMethods_WhenNoCsrfToken()
      throws Exception {
    mvc.perform(delete("/users/sessions/" + aPositiveLong())).andExpect(status().isForbidden());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.USER_ADMIN,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION
      })
  void deactivateAndFlagUserAccountForDeletion_Should_ReturnForbidden_WhenNoConsultantAuthority()
      throws Exception {
    mvc.perform(
            delete("/users/sessions/" + aPositiveLong())
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(authorities = AuthorityValue.CONSULTANT_DEFAULT)
  void
      deactivateAndFlagUserAccountForDeletion_Should_ReturnSessionNotFound_WhenProperlyAuthorizedWithConsultantAuthority()
          throws Exception {
    var sessionId = aPositiveLong();
    var path = "/users/sessions/" + sessionId;

    mvc.perform(delete(path).cookie(CSRF_COOKIE).header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isNotFound());

    verify(sessionService).getSession(sessionId);
  }

  /**
   * ORISO-Frontend#2974, ADR-049: an advice seeker may delete their own chat (it goes into the
   * archive first). The service decides whose chat it is; the security layer lets them in.
   */
  @Test
  @WithMockUser(authorities = AuthorityValue.USER_DEFAULT)
  void deleteSession_Should_ReachTheService_When_AnAdviceSeekerDeletesTheirChat() throws Exception {
    var sessionId = aPositiveLong();

    mvc.perform(
            delete("/users/sessions/" + sessionId)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isNotFound());

    verify(sessionService).getSession(sessionId);
  }

  /** Only DELETE opens for the advice seeker: archiving stays the counsellor's. */
  @Test
  @WithMockUser(authorities = AuthorityValue.USER_DEFAULT)
  void archiveSession_Should_StayForbidden_ForAnAdviceSeeker() throws Exception {
    mvc.perform(
            put("/users/sessions/" + aPositiveLong() + "/archive")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE))
        .andExpect(status().isForbidden());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT, AuthorityValue.CONSULTANT_DEFAULT})
  void
      deactivateTwoFactorAuthByApp_Should_ReturnOK_When_ProperlyAuthorizedWithConsultant_Or_UserAuthority()
          throws Exception {
    when(authenticatedUser.getUsername()).thenReturn("user");
    // ORISO-Admin#940: removal needs the password and the current code.
    when(identityManager.validatePasswordAndSecondFactor(any(), any(), any()))
        .thenReturn(IdentityAuthentication.SecondFactorCheck.VERIFIED);

    mvc.perform(
            delete("/users/2fa")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\"password\",\"otp\":\"123456\"}")
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(identityManager).deleteOneTimePassword(any());
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      deactivateTwoFactorAuthByApp_Should_ReturnForbiddenAndCallNoMethods_When_NoUserOrConsultantAuthority()
          throws Exception {
    mvc.perform(
            delete("/users/2fa")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT, AuthorityValue.CONSULTANT_DEFAULT})
  void deactivateTwoFactorAuthByApp_Should_ReturnForbiddenAndCallNoMethods_When_NoCsrfToken()
      throws Exception {
    mvc.perform(
            delete("/users/2fa")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT, AuthorityValue.CONSULTANT_DEFAULT})
  void startTwoFactorAuthByEmailSetup_Should_ReturnForbiddenAndCallNoMethods_When_NoCsrfToken()
      throws Exception {
    var payload = givenAValidEmailDTO();

    mvc.perform(
            put("/users/2fa/email")
                .content(objectMapper.writeValueAsString(payload))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoInteractions(identityManager);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      startTwoFactorAuthByEmailSetup_Should_ReturnForbiddenAndCallNoMethods_When_NoUserOrConsultantAuthority()
          throws Exception {
    var payload = givenAValidEmailDTO();

    mvc.perform(
            put("/users/2fa/email")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(payload))
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoInteractions(identityManager);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT, AuthorityValue.CONSULTANT_DEFAULT})
  void
      activateTwoFactorAuthByApp_Should_ReturnOK_When_ProperlyAuthorizedWithConsultant_Or_UserAuthority()
          throws Exception {
    var payload = givenAValidOneTimePasswordDto();
    when(authenticatedUser.getUsername()).thenReturn("user");
    when(authenticatedUser.getUserId()).thenReturn("user-id");
    when(authenticatedUser.getRoles()).thenReturn(Set.of(UserRole.USER.getValue()));
    when(identityManager.getOtpCredential(any())).thenReturn(IdentityOtpCredential.empty());
    givenAValidOtpResponse();

    mvc.perform(
            put("/users/2fa/app")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(payload))
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(identityManager).setUpOneTimePassword(any(), any(), any());
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT, AuthorityValue.CONSULTANT_DEFAULT})
  void activateTwoFactorAuthByApp_Should_ReturnBadRequest_When_RequestBody_Is_Missing()
      throws Exception {
    mvc.perform(
            put("/users/2fa/app")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      activateTwoFactorAuthByApp_Should_ReturnForbiddenAndCallNoMethods_When_NoUserOrConsultantAuthority()
          throws Exception {
    mvc.perform(
            put("/users/2fa/app")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  @WithMockUser(authorities = {AuthorityValue.USER_DEFAULT, AuthorityValue.CONSULTANT_DEFAULT})
  void activateTwoFactorAuthByApp_Should_ReturnForbiddenAndCallNoMethods_When_NoCsrfToken()
      throws Exception {
    mvc.perform(
            put("/users/2fa/app")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  void getConsultantPublicData_Should_ReturnOk_When_calledWithPublicSlugInsteadOfUuid()
      throws Exception {
    // review: the permitAll matcher must accept public slugs, not only UUIDs — otherwise a
    // slug link is rejected by the security chain before ConsultantPublicSlugService runs
    givenAValidConsultant();

    mvc.perform(
            get("/users/consultants/some-public-slug")
                .contentType(MediaType.APPLICATION_JSON)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  void getConsultantPublicData_Should_ReturnOk_When_CsrfTokensAreGiven() throws Exception {
    var consultant = givenAValidConsultant();

    mvc.perform(
            get(PATH_GET_PUBLIC_CONSULTANT_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(consultantAgencyService).getOnlineAgenciesOfConsultant(consultant.getId());
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      getSessionsForGroupOrGroupIds_should_return_forbidden_and_call_no_methods_when_no_user_or_consultant_authority()
          throws Exception {
    mvc.perform(
            get("/users/sessions/room?roomIds%5B%5D=!room:matrix.example")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoInteractions(identityManager);
  }

  @Test
  void
      getSessionsForGroupOrGroupIds_should_return_unauthorized_and_call_no_methods_when_no_keycloak_authorization()
          throws Exception {
    mvc.perform(
            get("/users/sessions/room?roomIds%5B%5D=!room:matrix.example")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(authenticatedUser, sessionService, sessionRepository);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      getSessionForId_should_return_forbidden_and_call_no_methods_when_no_user_or_consultant_authority()
          throws Exception {
    mvc.perform(
            get("/users/sessions/room/1235678")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoInteractions(identityManager);
  }

  @Test
  void
      getSessionForId_should_return_unauthorized_and_call_no_methods_when_no_keycloak_authorization()
          throws Exception {
    mvc.perform(
            get("/users/sessions/room/1235678")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(authenticatedUser, sessionService, sessionRepository);
  }

  @Test
  @WithMockUser(
      authorities = {
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.TECHNICAL_DEFAULT,
        AuthorityValue.VIEW_AGENCY_CONSULTANTS,
        AuthorityValue.CREATE_NEW_CHAT,
        AuthorityValue.START_CHAT,
        AuthorityValue.STOP_CHAT,
        AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION,
        AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
        AuthorityValue.USER_ADMIN
      })
  void
      getChatById_should_return_forbidden_and_call_no_methods_when_no_user_or_consultant_authority()
          throws Exception {
    mvc.perform(
            get("/users/chat/room/1235678")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());

    verifyNoInteractions(identityManager);
  }

  @Test
  void getChatById_should_return_unauthorized_and_call_no_methods_when_no_keycloak_authorization()
      throws Exception {
    mvc.perform(
            get("/users/chat/room/1235678")
                .cookie(CSRF_COOKIE)
                .header(CSRF_HEADER, CSRF_VALUE)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isUnauthorized());

    verifyNoMoreInteractions(authenticatedUser, sessionService, sessionRepository);
  }

  private UpdateConsultantDTO givenAMinimalUpdateConsultantDto(String email) {
    return new UpdateConsultantDTO().email(email).firstname("firstname").lastname("lastname");
  }

  private OneTimePasswordDTO givenAValidOneTimePasswordDto() {
    return new OneTimePasswordDTO().otp("111111").secret(RandomStringUtils.randomAlphanumeric(32));
  }

  private Consultant givenAValidConsultant() {
    var consultant = easyRandom.nextObject(Consultant.class);
    consultant.setEmail(
        RandomStringUtils.randomAlphabetic(8)
            + "@"
            + RandomStringUtils.randomAlphabetic(8)
            + ".com");
    when(consultantService.getConsultant(any())).thenReturn(Optional.of(consultant));
    when(consultantPublicSlugService.resolveActiveConsultant(any()))
        .thenReturn(Optional.of(consultant));

    return consultant;
  }

  private long aPositiveLong() {
    return Math.abs(easyRandom.nextLong());
  }

  private EmailDTO givenAValidEmailDTO() {
    var email =
        RandomStringUtils.randomAlphabetic(8)
            + "@"
            + RandomStringUtils.randomAlphabetic(8)
            + ".com";

    var emailDTO = new EmailDTO();
    emailDTO.setEmail(email);

    return emailDTO;
  }

  private void givenAValidOtpResponse() {
    when(identityManager.setUpOneTimePassword(any(), any(), any())).thenReturn(true);
  }
}
