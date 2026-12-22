package de.caritas.cob.userservice.api.adapters.web.controller;

import static de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason.USERNAME_NOT_AVAILABLE;
import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.model.Session.RegistrationType.REGISTERED;
import static de.caritas.cob.userservice.api.testHelper.PathConstants.*;
import static de.caritas.cob.userservice.api.testHelper.RequestBodyConstants.*;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.slf4j.Logger.ROOT_LOGGER_NAME;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.web.controller.interceptor.ApiResponseEntityExceptionHandler;
import de.caritas.cob.userservice.api.adapters.web.dto.*;
import de.caritas.cob.userservice.api.adapters.web.dto.serialization.EncodeUsernameJsonDeserializer;
import de.caritas.cob.userservice.api.adapters.web.dto.serialization.UrlDecodePasswordJsonDeserializer;
import de.caritas.cob.userservice.api.adapters.web.dto.validation.MandatoryFieldsProvider;
import de.caritas.cob.userservice.api.adapters.web.mapping.ConsultantDtoMapper;
import de.caritas.cob.userservice.api.adapters.web.mapping.UserDtoMapper;
import de.caritas.cob.userservice.api.admin.facade.AdminUserFacade;
import de.caritas.cob.userservice.api.admin.service.consultant.update.ConsultantUpdateService;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.config.VideoChatConfig;
import de.caritas.cob.userservice.api.config.auth.Authority;
import de.caritas.cob.userservice.api.config.auth.Authority.AuthorityValue;
import de.caritas.cob.userservice.api.config.auth.RoleAuthorizationAuthorityMapper;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.exception.httpresponses.*;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.facade.*;
import de.caritas.cob.userservice.api.facade.DeleteCircleFacade;
import de.caritas.cob.userservice.api.facade.assignsession.AssignEnquiryFacade;
import de.caritas.cob.userservice.api.facade.assignsession.AssignSessionFacade;
import de.caritas.cob.userservice.api.facade.sessionlist.SessionListFacade;
import de.caritas.cob.userservice.api.facade.userdata.*;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ChatPermissionVerifier;
import de.caritas.cob.userservice.api.helper.Helper;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.identity.IdentityOtpCredential;
import de.caritas.cob.userservice.api.manager.consultingtype.ConsultingTypeManager;
import de.caritas.cob.userservice.api.manager.consultingtype.registration.mandatoryfields.MandatoryFields;
import de.caritas.cob.userservice.api.model.*;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.identity.IdentitySession;
import de.caritas.cob.userservice.api.port.in.AccountManaging;
import de.caritas.cob.userservice.api.port.in.IdentityManaging;
import de.caritas.cob.userservice.api.port.in.IdentityPolicy;
import de.caritas.cob.userservice.api.port.in.Messaging;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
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
import de.caritas.cob.userservice.api.service.*;
import de.caritas.cob.userservice.api.service.AgencyAdminContactService;
import de.caritas.cob.userservice.api.service.AskerEmailCollectionPolicy;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteService;
import de.caritas.cob.userservice.api.service.agency.EffectiveAgencySettingsLookup;
import de.caritas.cob.userservice.api.service.archive.SessionArchiveService;
import de.caritas.cob.userservice.api.service.archive.SessionDeleteService;
import de.caritas.cob.userservice.api.service.auth.MagicLinkLoginService;
import de.caritas.cob.userservice.api.service.auth.PasswordResetService;
import de.caritas.cob.userservice.api.service.chat.ChatOccurrenceCommandService;
import de.caritas.cob.userservice.api.service.chat.ChatOccurrenceQueryService;
import de.caritas.cob.userservice.api.service.chat.GroupChatFeatureGate;
import de.caritas.cob.userservice.api.service.chat.GroupChatRoleService;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.api.service.enquiry.EnquiryRejectionService;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.notification.RequestedContactSheetService;
import de.caritas.cob.userservice.api.service.session.EnquiryOpenedService;
import de.caritas.cob.userservice.api.service.session.SessionConsentService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import java.util.*;
import org.apache.commons.lang3.RandomStringUtils;
import org.hibernate.service.spi.ServiceException;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.hateoas.autoconfigure.HypermediaAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.hateoas.client.LinkDiscoverers;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(
    value = UserController.class,
    excludeAutoConfiguration = HypermediaAutoConfiguration.class)
@AutoConfigureMockMvc(addFilters = false)
@Import({
  UserChatControllerDelegate.class,
  GroupChatFeatureGate.class,
  UserSessionControllerDelegate.class,
  UserAccountControllerDelegate.class,
  UserTwoFactorAuthControllerDelegate.class,
  UserRegistrationControllerDelegate.class,
  UserConsultantControllerDelegate.class,
  UserSupportControllerDelegate.class,
  ApiResponseEntityExceptionHandler.class,
  EncodeUsernameJsonDeserializer.class,
  UrlDecodePasswordJsonDeserializer.class,
  Helper.class
})
@TestPropertySource(
    properties = {
      "spring.profiles.active=testing",
      "user.username.invalid.length=Please provide a username with at least 5 and at most 20 characters"
    })
class UserControllerIT {
  @MockitoBean
  private de.caritas.cob.userservice.api.service.livechat.LiveChatAccountConversionService
      liveChatAccountConversionService;

  /** The agencyId carried by PATH_GET_CONSULTANTS_FOR_AGENCY. */
  private static final long REQUESTED_AGENCY_ID = 10L;

  private final String VALID_ENQUIRY_MESSAGE_BODY = "{\"message\": \"" + MESSAGE + "\"}";
  private final User USER = new User(USER_ID, null, "username", "name@domain.de", false);
  private final Consultant TEAM_CONSULTANT =
      Consultant.builder()
          .id(CONSULTANT_ID)
          .matrixUserId(MATRIX_USER_ID)
          .username("consultant")
          .firstName("first name")
          .lastName("last name")
          .email("consultant@cob.de")
          .absent(false)
          .teamConsultant(true)
          .absenceMessage("")
          .languageFormal(false)
          .encourage2fa(true)
          .magicLinkLoginEnabled(true)
          .notifyEnquiriesRepeating(true)
          .notifyNewChatMessageFromAdviceSeeker(true)
          .status(ConsultantStatus.CREATED)
          .walkThroughEnabled(false)
          .languageCode(LanguageCode.de)
          .notificationsEnabled(false)
          .build();
  private final Set<String> ROLES_WITH_USER =
      new HashSet<>(Arrays.asList("dummyRoleA", UserRole.USER.getValue(), "dummyRoleB"));
  private final SessionDTO SESSION_DTO =
      new SessionDTO()
          .id(SESSION_ID)
          .agencyId(AGENCY_ID)
          .consultingType(0)
          .status(2)
          .postcode(POSTCODE)
          .matrixRoomId(MATRIX_ROOM_ID)
          .askerMatrixUserId(MATRIX_USER_ID_3)
          .messageDate(MESSAGE_DATE)
          .isTeamSession(IS_NO_TEAM_SESSION);
  private final AgencyDTO AGENCY_DTO =
      new AgencyDTO()
          .id(AGENCY_ID)
          .name(NAME)
          .postcode(POSTCODE)
          .city(CITY)
          .description(DESCRIPTION)
          .teamAgency(false)
          .offline(false)
          .consultingType(CONSULTING_TYPE_ID_SUCHT);
  private final SessionConsultantForUserDTO SESSION_CONSULTANT_DTO =
      new SessionConsultantForUserDTO(null, NAME, IS_ABSENT, ABSENCE_MESSAGE, null, null, null);
  private final UserSessionResponseDTO USER_SESSION_RESPONSE_DTO =
      new UserSessionResponseDTO()
          .session(SESSION_DTO)
          .agency(AGENCY_DTO)
          .consultant(SESSION_CONSULTANT_DTO);
  protected static final String PATH_GET_PUBLIC_CONSULTANT_DATA =
      "/users/consultants/65c1095e-b977-493a-a34f-064b729d1d6c";
  private final String ERROR = "error";
  private final Session SESSION =
      Session.builder()
          .id(SESSION_ID)
          .user(USER)
          .consultant(TEAM_CONSULTANT)
          .consultingTypeId(CONSULTING_TYPE_ID_SUCHT)
          .registrationType(REGISTERED)
          .agencyId(AGENCY_ID)
          .enquiryMessageDate(nowInUtc())
          .matrixRoomId(MATRIX_ROOM_ID)
          .postcode(POSTCODE)
          .status(SessionStatus.IN_PROGRESS)
          .createDate(nowInUtc())
          .updateDate(nowInUtc())
          .teamSession(false)
          .build();

  private final Session SESSION_WITHOUT_CONSULTANT =
      Session.builder()
          .id(SESSION_ID)
          .user(USER)
          .consultingTypeId(CONSULTING_TYPE_ID_SUCHT)
          .registrationType(REGISTERED)
          .agencyId(AGENCY_ID)
          .enquiryMessageDate(nowInUtc())
          .matrixRoomId(MATRIX_ROOM_ID)
          .postcode(POSTCODE)
          .status(SessionStatus.NEW)
          .createDate(nowInUtc())
          .updateDate(nowInUtc())
          .teamSession(false)
          .build();

  private final Session TEAM_SESSION =
      Session.builder()
          .id(SESSION_ID)
          .user(USER)
          .consultant(TEAM_CONSULTANT)
          .consultingTypeId(CONSULTING_TYPE_ID_SUCHT)
          .registrationType(REGISTERED)
          .agencyId(AGENCY_ID)
          .enquiryMessageDate(nowInUtc())
          .matrixRoomId(MATRIX_ROOM_ID)
          .postcode(POSTCODE)
          .status(SessionStatus.IN_PROGRESS)
          .createDate(nowInUtc())
          .updateDate(nowInUtc())
          .teamSession(true)
          .build();

  private final Session TEAM_SESSION_WITHOUT_GROUP_ID =
      Session.builder()
          .id(SESSION_ID)
          .user(USER)
          .consultant(TEAM_CONSULTANT)
          .consultingTypeId(CONSULTING_TYPE_ID_SUCHT)
          .registrationType(REGISTERED)
          .agencyId(AGENCY_ID)
          .enquiryMessageDate(nowInUtc())
          .postcode(POSTCODE)
          .status(SessionStatus.IN_PROGRESS)
          .createDate(nowInUtc())
          .updateDate(nowInUtc())
          .teamSession(true)
          .build();

  private final ConsultantResponseDTO CONSULTANT_RESPONSE_DTO =
      new ConsultantResponseDTO()
          .consultantId(CONSULTANT_ID)
          .firstName(FIRST_NAME)
          .lastName(LAST_NAME);
  private final List<ConsultantResponseDTO> CONSULTANT_RESPONSE_DTO_LIST =
      Collections.singletonList(CONSULTANT_RESPONSE_DTO);
  private final Set<String> AUTHORITIES_ASSIGN_SESSION_AND_ENQUIRY =
      new HashSet<>(
          Arrays.asList(
              AuthorityValue.ASSIGN_CONSULTANT_TO_ENQUIRY,
              AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION));
  private final Set<String> AUTHORITY_ASSIGN_SESSION =
      new HashSet<>(Collections.singletonList(AuthorityValue.ASSIGN_CONSULTANT_TO_SESSION));

  private final EasyRandom easyRandom = new EasyRandom();
  private final ObjectMapper objectMapper = new ObjectMapper();

  @Autowired private MockMvc mvc;

  @MockitoBean private EnquiryRejectionService enquiryRejectionService;
  @MockitoBean private UserAccountService userAccountService;
  @MockitoBean private AskerEmailCollectionPolicy askerEmailCollectionPolicy;
  @MockitoBean private PasswordResetService passwordResetService;
  @MockitoBean private AccountInviteService accountInviteService;
  @MockitoBean private TenantService tenantService;
  @MockitoBean private AgencyAdminContactService agencyAdminContactService;
  @MockitoBean private EffectiveAgencySettingsLookup effectiveAgencySettingsLookup;
  @MockitoBean private ChatOccurrenceCommandService chatOccurrenceCommandService;
  @MockitoBean private ChatOccurrenceQueryService chatOccurrenceQueryService;
  @MockitoBean private GroupChatRoleService groupChatRoleService;

  @MockitoBean
  private de.caritas.cob.userservice.api.service.chat.GroupChatPermissionService
      groupChatPermissionService;

  @MockitoBean private GroupChatJoinRequestControllerDelegate groupChatJoinRequestDelegate;
  @MockitoBean private SessionService sessionService;
  @MockitoBean private EnquiryOpenedService enquiryOpenedService;
  @MockitoBean private AuthenticatedUser authenticatedUser;
  @MockitoBean private CreateEnquiryMessageFacade createEnquiryMessageFacade;

  @MockitoBean
  @SuppressWarnings("unused")
  private ConsultantImportService consultantImportService;

  @MockitoBean private EmailNotificationFacade emailNotificationFacade;

  @MockitoBean private SessionListFacade sessionListFacade;

  @MockitoBean private SessionConsentService sessionConsentService;
  @MockitoBean private ConsultantAgencyService consultantAgencyService;
  @MockitoBean private AssignSessionFacade assignSessionFacade;
  @MockitoBean private AssignEnquiryFacade assignEnquiryFacade;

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

  @MockitoBean private DecryptionService encryptionService;
  @MockitoBean private ConsultingTypeManager consultingTypeManager;
  @MockitoBean private UserHelper userHelper;
  @MockitoBean private UsernameTranscoder usernameTranscoder;
  @MockitoBean private ChatService chatService;
  @MockitoBean private StartChatFacade startChatFacade;
  @MockitoBean private GetChatFacade getChatFacade;
  @MockitoBean private JoinAndLeaveChatFacade joinAndLeaveChatFacade;
  @MockitoBean private AssignChatFacade assignChatFacade;
  @MockitoBean private CreateChatFacade createChatFacade;
  @MockitoBean private InternalSubsetChatFacade internalSubsetChatFacade;
  @MockitoBean private InternalChatInvitationFacade internalChatInvitationFacade;
  @MockitoBean private ChatPermissionVerifier chatPermissionVerifier;
  @MockitoBean private StopChatFacade stopChatFacade;
  @MockitoBean private DeleteCircleFacade deleteCircleFacade;
  @MockitoBean private GetChatMembersFacade getChatMembersFacade;
  @MockitoBean private CreateUserFacade createUserFacade;

  @MockitoBean
  @SuppressWarnings("unused")
  private RoleAuthorizationAuthorityMapper roleAuthorizationAuthorityMapper;

  @MockitoBean
  @SuppressWarnings("unused")
  private LinkDiscoverers linkDiscoverers;

  @MockitoBean private CreateNewSessionFacade createNewSessionFacade;
  @MockitoBean private MandatoryFieldsProvider mandatoryFieldsProvider;
  @MockitoBean private ConsultantDataFacade consultantDataFacade;
  @MockitoBean private SessionDataService sessionDataService;
  @MockitoBean private SessionArchiveService sessionArchiveService;

  @MockitoBean
  private de.caritas.cob.userservice.api.service.furthercounselling
          .FurtherCounsellingRecommendationService
      furtherCounsellingRecommendationService;

  @MockitoBean
  @SuppressWarnings("unused")
  private IdentityPolicy identityPolicy;

  @MockitoBean
  @SuppressWarnings("unused")
  private IdentityManaging identityManager;

  @MockitoBean
  @SuppressWarnings("unused")
  private AccountManaging accountManager;

  @MockitoBean
  @SuppressWarnings("unused")
  private Messaging messenger;

  @MockitoBean private ConsultantUpdateService consultantUpdateService;

  @MockitoBean
  @SuppressWarnings("unused")
  private ConsultantDtoMapper consultantDtoMapper;

  @MockitoBean
  @SuppressWarnings("unused")
  private ConsultantTopicRepository consultantTopicRepository;

  @MockitoBean
  @SuppressWarnings("unused")
  private TopicService topicService;

  @MockitoBean
  @SuppressWarnings("unused")
  private UserDtoMapper userDtoMapper;

  @MockitoBean private ConsultantService consultantService;
  @MockitoBean private ConsultantPublicSlugService consultantPublicSlugService;

  @MockitoBean
  @SuppressWarnings("unused")
  private ConsultantDataProvider consultantDataProvider;

  @MockitoBean
  @SuppressWarnings("unused")
  private AskerDataProvider askerDataProvider;

  @MockitoBean
  @SuppressWarnings("unused")
  private KeycloakUserDataProvider keycloakUserDataProvider;

  @MockitoBean
  @SuppressWarnings("unused")
  private AgencyAdminDataProvider agencyAdminDataProvider;

  @MockitoBean
  @SuppressWarnings("unused")
  private VideoChatConfig videoChatConfig;

  @MockitoBean private AdminUserFacade adminUserFacade;

  @MockitoBean
  private de.caritas.cob.userservice.api.adapters.web.controller
          .IdentitySuggestionControllerDelegate
      identitySuggestionControllerDelegate;

  @MockitoBean
  @SuppressWarnings("unused")
  private DirectLinkControllerDelegate directLinkControllerDelegate;

  @MockitoBean
  @SuppressWarnings("unused")
  private MagicLinkLoginService magicLinkLoginService;

  @MockitoBean private SessionDeleteService sessionDeleteService;

  @MockitoBean
  @SuppressWarnings("unused")
  private EventNotificationService eventNotificationService;

  @MockitoBean private RequestedContactSheetService requestedContactSheetService;

  @MockitoBean
  private de.caritas.cob.userservice.api.service.botprotection.AltchaService altchaService;

  @BeforeEach
  void setUp() {
    when(usernameTranscoder.encodeUsername(anyString())).thenAnswer(inv -> inv.getArgument(0));
    TenantContext.clear();
  }

  @Test
  void userExists_Should_Return404_When_UserDoesNotExist() throws Exception {
    /* given */
    var username = "john@doe.com";
    when(identityManager.isUsernameAvailable(username)).thenReturn(Boolean.TRUE);
    /* when */
    mvc.perform(get("/users/{username}", username).accept(MediaType.APPLICATION_JSON))
        /* then */
        .andExpect(status().isNotFound());
  }

  @Test
  void rejectEnquiryReturnsNoContentOnlyForAVerifiedClosure() throws Exception {
    when(enquiryRejectionService.rejectEnquiry(5L)).thenReturn(true);
    mvc.perform(post("/users/sessions/{sessionId}/rejection", 5L))
        .andExpect(status().isNoContent());
    when(enquiryRejectionService.rejectEnquiry(5L)).thenReturn(false);
    mvc.perform(post("/users/sessions/{sessionId}/rejection", 5L))
        .andExpect(status().isServiceUnavailable());
  }

  @Test
  void userExists_Should_Return200_When_UserDoesExist() throws Exception {
    /* given */
    var username = "john@doe.com";
    when(identityManager.isUsernameAvailable(username)).thenReturn(Boolean.FALSE);

    /* when */
    mvc.perform(get("/users/{username}", username).accept(MediaType.APPLICATION_JSON))
        /* then */
        .andExpect(status().isOk());
  }

  @Test
  void usernameAvailability_Should_ReturnNoContent_When_UserDoesNotExist() throws Exception {
    /* given */
    var username = "john@doe.com";
    when(identityManager.isUsernameAvailable(username)).thenReturn(Boolean.TRUE);

    /* when */
    mvc.perform(get("/users/availability/{username}", username).accept(MediaType.APPLICATION_JSON))
        /* then */
        .andExpect(status().isNoContent());
  }

  @Test
  void consumeMagicLinkShouldPreservePublicSnakeCaseSessionContract() throws Exception {
    when(magicLinkLoginService.consumeMagicLink("one-time-token"))
        .thenReturn(
            Optional.of(
                new IdentitySession(
                    "access-token",
                    300,
                    600,
                    "refresh-token",
                    "Bearer",
                    "session-state",
                    "openid profile")));

    mvc.perform(
            post("/users/magic-link/consume")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\":\"one-time-token\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.access_token").value("access-token"))
        .andExpect(jsonPath("$.expires_in").value(300))
        .andExpect(jsonPath("$.refresh_expires_in").value(600))
        .andExpect(jsonPath("$.refresh_token").value("refresh-token"))
        .andExpect(jsonPath("$.token_type").value("Bearer"))
        .andExpect(jsonPath("$.session_state").value("session-state"))
        .andExpect(jsonPath("$.scope").value("openid profile"))
        .andExpect(jsonPath("$.accessToken").doesNotExist())
        .andExpect(jsonPath("$.refreshToken").doesNotExist());
  }

  @Test
  void usernameAvailability_Should_ReturnConflict_When_UserDoesExist() throws Exception {
    /* given */
    var username = "john@doe.com";
    when(identityManager.isUsernameAvailable(username)).thenReturn(Boolean.FALSE);

    /* when */
    mvc.perform(get("/users/availability/{username}", username).accept(MediaType.APPLICATION_JSON))
        /* then */
        .andExpect(status().isConflict());
  }

  @Test
  void usernameAvailability_Should_ReturnNoContent_When_KeycloakAvailabilityCheckFails()
      throws Exception {
    /* given */
    var username = "john@doe.com";
    when(identityManager.isUsernameAvailable(username))
        .thenThrow(new RuntimeException("Keycloak 401 for " + username));
    var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(UserController.class);
    var appender =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);

    try {
      /* when */
      mvc.perform(
              get("/users/availability/{username}", username).accept(MediaType.APPLICATION_JSON))
          /* then */
          .andExpect(status().isNoContent());
    } finally {
      logger.detachAppender(appender);
    }

    assertThat(appender.list).hasSize(1);
    var event = appender.list.get(0);
    assertThat(event.getFormattedMessage())
        .contains("RuntimeException")
        .doesNotContain("john@doe.com");
    assertThat(event.getThrowableProxy()).isNull();
  }

  /** Method: registerUser */
  @Test
  void registerUser_Should_ReturnBadRequest_WhenProvidedWithInvalidRequestBody() throws Exception {

    mvc.perform(
            post(PATH_REGISTER_USER)
                .content(INVALID_USER_REQUEST_BODY)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void
      registerUser_Should_ReturnBadRequest_WhenProvidedWithConsultingTypeWithMandatoryFieldsAndInvalidAge()
          throws Exception {

    when(consultingTypeManager.getConsultingTypeSettings(1))
        .thenReturn(CONSULTING_TYPE_SETTINGS_U25);

    mvc.perform(
            post(PATH_REGISTER_USER)
                .content(INVALID_U25_USER_REQUEST_BODY_AGE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void
      registerUser_Should_ReturnBadRequest_WhenProvidedWithConsultingTypeWithMandatoryFieldsAndInvalidState()
          throws Exception {

    when(mandatoryFieldsProvider.fetchMandatoryFieldsForConsultingType(anyString()))
        .thenReturn(
            MandatoryFields.convertMandatoryFieldsDTOtoMandatoryFields(
                CONSULTING_TYPE_SETTINGS_WITH_MANDATORY_FIELDS
                    .getRegistration()
                    .getMandatoryFields()));

    mvc.perform(
            post(PATH_REGISTER_USER)
                .content(INVALID_U25_USER_REQUEST_BODY_STATE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void registerUser_Should_ReturnBadRequest_WhenProvidedUsernameIsTooShort() throws Exception {

    when(consultingTypeManager.getConsultingTypeSettings(0))
        .thenReturn(CONSULTING_TYPE_SETTINGS_WITHOUT_MANDATORY_FIELDS);
    when(mandatoryFieldsProvider.fetchMandatoryFieldsForConsultingType(anyString()))
        .thenReturn(
            MandatoryFields.convertMandatoryFieldsDTOtoMandatoryFields(
                CONSULTING_TYPE_SETTINGS_WITHOUT_MANDATORY_FIELDS
                    .getRegistration()
                    .getMandatoryFields()));
    when(userHelper.isUsernameValid(anyString())).thenReturn(false);

    mvc.perform(
            post(PATH_REGISTER_USER)
                .content(USER_REQUEST_BODY_WITH_USERNAME_TOO_SHORT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void activateTwoFactorAuthByApp_Should_NotActivateIfSingleTenantAdminButNotConfiguredToUse2Fa()
      throws Exception {
    when(authenticatedUser.getRoles()).thenReturn(Set.of(UserRole.SINGLE_TENANT_ADMIN.getValue()));
    when(identityPolicy.isTwoFactorAuthenticationAllowed(anySet())).thenReturn(false);

    mvc.perform(
            put(PATH_ACTIVATE_2FA)
                .content(ACTIVATE_2FA_BODY)
                .characterEncoding("UTF-8")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isConflict());
  }

  @Test
  void activateTwoFactorAuthByApp_Should_NotActivateIfTenantSuperAdminButNotConfiguredToUse2Fa()
      throws Exception {
    when(authenticatedUser.getRoles()).thenReturn(Set.of(UserRole.TENANT_ADMIN.getValue()));
    when(identityPolicy.isTwoFactorAuthenticationAllowed(anySet())).thenReturn(false);

    mvc.perform(
            put(PATH_ACTIVATE_2FA)
                .content(ACTIVATE_2FA_BODY)
                .characterEncoding("UTF-8")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isConflict());
  }

  @Test
  void activateTwoFactorAuthByApp_Should_Activate() throws Exception {
    when(authenticatedUser.getUsername()).thenReturn("username");
    when(authenticatedUser.getRoles()).thenReturn(Set.of(UserRole.CONSULTANT.getValue()));
    when(identityPolicy.isTwoFactorAuthenticationAllowed(anySet())).thenReturn(true);
    when(identityManager.setUpOneTimePassword(anyString(), anyString(), anyString()))
        .thenReturn(true);
    when(identityManager.getOtpCredential(anyString())).thenReturn(IdentityOtpCredential.empty());

    mvc.perform(
            put(PATH_ACTIVATE_2FA)
                .content(ACTIVATE_2FA_BODY)
                .characterEncoding("UTF-8")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  void registerUser_Should_ReturnBadRequest_WhenProvidedUsernameIsTooLong() throws Exception {

    when(consultingTypeManager.getConsultingTypeSettings(0))
        .thenReturn(CONSULTING_TYPE_SETTINGS_WITHOUT_MANDATORY_FIELDS);
    when(mandatoryFieldsProvider.fetchMandatoryFieldsForConsultingType(anyString()))
        .thenReturn(
            MandatoryFields.convertMandatoryFieldsDTOtoMandatoryFields(
                CONSULTING_TYPE_SETTINGS_WITHOUT_MANDATORY_FIELDS
                    .getRegistration()
                    .getMandatoryFields()));
    when(userHelper.isUsernameValid(anyString())).thenReturn(false);

    mvc.perform(
            post(PATH_REGISTER_USER)
                .content(USER_REQUEST_BODY_WITH_USERNAME_TOO_LONG)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void
      registerUser_Should_ReturnCreated_WhenProvidedWithValidRequestBodyAndKeycloakResponseIsSuccessful()
          throws Exception {
    when(userHelper.isUsernameValid(anyString())).thenReturn(true);
    when(mandatoryFieldsProvider.fetchMandatoryFieldsForConsultingType(anyString()))
        .thenReturn(
            MandatoryFields.convertMandatoryFieldsDTOtoMandatoryFields(
                CONSULTING_TYPE_SETTINGS_WITHOUT_MANDATORY_FIELDS
                    .getRegistration()
                    .getMandatoryFields()));

    mvc.perform(
            post(PATH_REGISTER_USER)
                .content(VALID_USER_REQUEST_BODY)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isCreated());
  }

  @Test
  void
      registerUser_Should_ReturnCreated_WhenProvidedWithValidU25RequestBodyAndKeycloakResponseIsSuccessful()
          throws Exception {
    when(userHelper.isUsernameValid(anyString())).thenReturn(true);
    when(mandatoryFieldsProvider.fetchMandatoryFieldsForConsultingType(anyString()))
        .thenReturn(
            MandatoryFields.convertMandatoryFieldsDTOtoMandatoryFields(
                CONSULTING_TYPE_SETTINGS_WITH_MANDATORY_FIELDS
                    .getRegistration()
                    .getMandatoryFields()));

    mvc.perform(
            post(PATH_REGISTER_USER)
                .content(VALID_U25_USER_REQUEST_BODY)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isCreated());
  }

  @Test
  void
      registerUser_Should_ReturnConflict_WhenProvidedWithValidRequestBodyAndKeycloakResponseIsConflict()
          throws Exception {
    when(userHelper.isUsernameValid(anyString())).thenReturn(true);
    when(mandatoryFieldsProvider.fetchMandatoryFieldsForConsultingType(anyString()))
        .thenReturn(
            MandatoryFields.convertMandatoryFieldsDTOtoMandatoryFields(
                CONSULTING_TYPE_SETTINGS_WITH_MANDATORY_FIELDS
                    .getRegistration()
                    .getMandatoryFields()));
    doThrow(new CustomValidationHttpStatusException(USERNAME_NOT_AVAILABLE, HttpStatus.CONFLICT))
        .when(createUserFacade)
        .createUserAccountWithInitializedConsultingType(Mockito.any());

    mvc.perform(
            post(PATH_REGISTER_USER)
                .content(VALID_U25_USER_REQUEST_BODY)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isConflict());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {
        "",
        "with space",
        "slash/ref",
        "umlaut-ä",
        "0123456789012345678901234567890123456789012345678901234567890123x"
      })
  void registerUser_Should_ReturnBadRequest_When_RegistrationRefIsInvalid(String registrationRef)
      throws Exception {
    when(userHelper.isUsernameValid(anyString())).thenReturn(true);
    when(mandatoryFieldsProvider.fetchMandatoryFieldsForConsultingType(anyString()))
        .thenReturn(
            MandatoryFields.convertMandatoryFieldsDTOtoMandatoryFields(
                CONSULTING_TYPE_SETTINGS_WITHOUT_MANDATORY_FIELDS
                    .getRegistration()
                    .getMandatoryFields()));

    mvc.perform(
            post(PATH_REGISTER_USER)
                .content(withRegistrationRef(registrationRef))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void registerUser_Should_ReturnCreated_When_RegistrationRefIsValid() throws Exception {
    when(userHelper.isUsernameValid(anyString())).thenReturn(true);
    when(mandatoryFieldsProvider.fetchMandatoryFieldsForConsultingType(anyString()))
        .thenReturn(
            MandatoryFields.convertMandatoryFieldsDTOtoMandatoryFields(
                CONSULTING_TYPE_SETTINGS_WITHOUT_MANDATORY_FIELDS
                    .getRegistration()
                    .getMandatoryFields()));

    mvc.perform(
            post(PATH_REGISTER_USER)
                .content(withRegistrationRef("ref_42-A" + "b".repeat(56)))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isCreated());
  }

  private static String withRegistrationRef(String registrationRef) {
    return VALID_USER_REQUEST_BODY.substring(0, VALID_USER_REQUEST_BODY.length() - 1)
        + ", \"registrationRef\": \""
        + registrationRef
        + "\"}";
  }

  @Test
  void registerUser_Should_ReturnBadRequest_When_PostcodeIsMissing() throws Exception {

    when(mandatoryFieldsProvider.fetchMandatoryFieldsForConsultingType(anyString()))
        .thenReturn(
            MandatoryFields.convertMandatoryFieldsDTOtoMandatoryFields(
                CONSULTING_TYPE_SETTINGS_SUCHT.getRegistration().getMandatoryFields()));

    mvc.perform(
            post(PATH_POST_REGISTER_USER)
                .content(INVALID_USER_REQUEST_BODY_WITH_INVALID_POSTCODE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void registerUser_Should_ReturnBadRequest_When_PostcodeIsInvalid() throws Exception {

    when(mandatoryFieldsProvider.fetchMandatoryFieldsForConsultingType(anyString()))
        .thenReturn(
            MandatoryFields.convertMandatoryFieldsDTOtoMandatoryFields(
                CONSULTING_TYPE_SETTINGS_SUCHT.getRegistration().getMandatoryFields()));

    mvc.perform(
            post(PATH_POST_REGISTER_USER)
                .content(INVALID_USER_REQUEST_BODY_WITOUT_POSTCODE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  /** Method: registerNewConsultingType */
  @Test
  void registerNewConsultingType_Should_ReturnBadRequest_When_ProvidedWithInvalidRequestBody()
      throws Exception {
    mvc.perform(
            post(PATH_POST_REGISTER_NEW_CONSULTING_TYPE)
                .content(INVALID_USER_REQUEST_BODY)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void registerNewConsultingType_Should_ReturnBadRequest_When_PostcodeIsInvalid() throws Exception {
    mvc.perform(
            post(PATH_POST_REGISTER_NEW_CONSULTING_TYPE)
                .content(INVALID_NEW_REGISTRATION_BODY_WITH_INVALID_POSTCODE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void registerNewConsultingType_Should_ReturnBadRequest_When_PostcodeIsMissing() throws Exception {
    mvc.perform(
            post(PATH_POST_REGISTER_NEW_CONSULTING_TYPE)
                .content(INVALID_NEW_REGISTRATION_BODY_WITHOUT_POSTCODE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void registerNewConsultingType_Should_ReturnBadRequest_When_AgencyIdMissing() throws Exception {
    when(consultingTypeManager.getConsultingTypeSettings(any()))
        .thenReturn(CONSULTING_TYPE_SETTINGS_SUCHT);

    mvc.perform(
            post(PATH_POST_REGISTER_NEW_CONSULTING_TYPE)
                .content(INVALID_NEW_REGISTRATION_BODY_WITHOUT_AGENCY_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void registerNewConsultingType_Should_ReturnBadRequest_When_ConsultingTypeMissing()
      throws Exception {
    mvc.perform(
            post(PATH_POST_REGISTER_NEW_CONSULTING_TYPE)
                .content(INVALID_NEW_REGISTRATION_BODY_WITHOUT_CONSULTING_TYPE)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void registerNewConsultingTyp_Should_ReturnCreated_When_ProvidedWithValidRequestBody()
      throws Exception {

    when(userAccountService.retrieveValidatedUser()).thenReturn(USER);
    when(createNewSessionFacade.initializeNewSession(
            any(), any(), Mockito.<List<NewSessionValidationConstraint>>any()))
        .thenReturn(new NewRegistrationResponseDto().sessionId(1L).status(HttpStatus.CREATED));
    when(consultingTypeManager.getConsultingTypeSettings(any()))
        .thenReturn(CONSULTING_TYPE_SETTINGS_SUCHT);

    mvc.perform(
            post(PATH_POST_REGISTER_NEW_CONSULTING_TYPE)
                // exactly the frontend payload - newUserAccount is never sent by clients
                .content(VALID_NEW_REGISTRATION_BODY)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isCreated());
  }

  /** Method: acceptEnquiry */
  @Test
  void acceptEnquiry_Should_ReturnInternalServerError_WhenNoConsultantInDbFound() throws Exception {

    when(sessionService.getSession(SESSION_ID)).thenReturn(Optional.of(SESSION));
    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant())
        .thenThrow(new InternalServerErrorException(""));

    mvc.perform(
            put(PATH_ACCEPT_ENQUIRY + SESSION_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.INTERNAL_SERVER_ERROR.value()));
  }

  @Test
  void acceptEnquiry_Should_ReturnInternalServerError_WhenSessionNotFoundInDb() throws Exception {

    when(sessionService.getSession(SESSION_ID)).thenReturn(Optional.empty());
    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);

    mvc.perform(
            put(PATH_ACCEPT_ENQUIRY + SESSION_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.INTERNAL_SERVER_ERROR.value()));
  }

  @Test
  void acceptEnquiry_Should_ReturnSuccess_WhenSessionHasNoMatrixRoomId() throws Exception {

    when(sessionService.getSession(SESSION_ID))
        .thenReturn(Optional.of(TEAM_SESSION_WITHOUT_GROUP_ID));
    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);

    mvc.perform(
            put(PATH_ACCEPT_ENQUIRY + SESSION_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.OK.value()));
  }

  @Test
  void acceptEnquiry_Should_ReturnSuccess_WhenAcceptEnquiryIsSuccessfull() throws Exception {

    when(sessionService.getSession(SESSION_ID)).thenReturn(Optional.of(TEAM_SESSION));
    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);

    mvc.perform(
            put(PATH_ACCEPT_ENQUIRY + SESSION_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.OK.value()));
  }

  @Test
  void acceptEnquiry_Should_ReturnConflict_WhenEnquiryIsAlreadyAssigned() throws Exception {

    when(sessionService.getSession(SESSION_ID)).thenReturn(Optional.of(TEAM_SESSION));
    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);
    doThrow(new ConflictException(""))
        .when(assignEnquiryFacade)
        .assignRegisteredEnquiry(TEAM_SESSION, TEAM_CONSULTANT);

    mvc.perform(
            put(PATH_ACCEPT_ENQUIRY + SESSION_ID)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.CONFLICT.value()));
  }

  @Test
  void
      acceptEnquiry_Should_ReturnInternalServerError_WhenAuthenticatedUserIsNotPresentInApplicationDb()
          throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userAccountService.retrieveValidatedUser())
        .thenThrow(new InternalServerErrorException(""));

    mvc.perform(
            post(PATH_CREATE_ENQUIRY_MESSAGE)
                .content(VALID_ENQUIRY_MESSAGE_BODY)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.INTERNAL_SERVER_ERROR.value()));
  }

  @Test
  void createEnquiryMessage_Should_ReturnConflict_WhenMessageIsAlreadyCreated() throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userAccountService.retrieveValidatedUser()).thenReturn(USER);
    doThrow(new ConflictException(ERROR))
        .when(createEnquiryMessageFacade)
        .createEnquiryMessage(any(EnquiryData.class));

    mvc.perform(
            post(PATH_CREATE_ENQUIRY_MESSAGE)
                .content(VALID_ENQUIRY_MESSAGE_BODY)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.CONFLICT.value()));
  }

  @Test
  void createEnquiryMessage_Should_ReturnCreated_WhenMessageWasCreated() throws Exception {
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userAccountService.retrieveValidatedUser()).thenReturn(USER);
    var expectedEnquiryData = new EnquiryData(USER, SESSION_ID, MESSAGE, null);
    when(createEnquiryMessageFacade.createEnquiryMessage(expectedEnquiryData))
        .thenReturn(
            new CreateEnquiryMessageResponseDTO()
                .matrixRoomId(MATRIX_ROOM_ID)
                .sessionId(SESSION_ID));

    mvc.perform(
            post(PATH_CREATE_ENQUIRY_MESSAGE)
                .content(VALID_ENQUIRY_MESSAGE_BODY)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.CREATED.value()))
        .andExpect(jsonPath("$.sessionId", is(SESSION_ID.intValue())))
        .andExpect(jsonPath("$.matrixRoomId", is(MATRIX_ROOM_ID)));
  }

  @Test
  void
      createEnquiryMessage_Should_ReturnInternalServerError_WhenAuthenticatedUserIsNotPresentInApplicationDb()
          throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userAccountService.retrieveValidatedUser())
        .thenThrow(new InternalServerErrorException(""));

    mvc.perform(
            post(PATH_CREATE_ENQUIRY_MESSAGE)
                .content(VALID_ENQUIRY_MESSAGE_BODY)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.INTERNAL_SERVER_ERROR.value()));
  }

  /** Method: getSessionsForAuthenticatedUser (role: user) */
  @Test
  void getSessionsForAuthenticatedUser_Should_ReturnUserSessionsAndOk_WhenAuthorized()
      throws Exception {

    List<UserSessionResponseDTO> sessions = new ArrayList<>();
    sessions.add(USER_SESSION_RESPONSE_DTO);
    UserSessionListResponseDTO response = new UserSessionListResponseDTO().sessions(sessions);

    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userAccountService.retrieveValidatedUser()).thenReturn(USER);

    when(sessionListFacade.retrieveSortedSessionsForAuthenticatedUser(anyString()))
        .thenReturn(response);

    var displayName = RandomStringUtils.randomAlphanumeric(16);
    Map<String, Object> map = Map.of("displayName", displayName);
    when(userDtoMapper.displayNameOf(map)).thenReturn(displayName);
    when(accountManager.findConsultantByUsername(anyString())).thenReturn(Optional.of(map));

    response.getSessions().get(0).getConsultant().setDisplayName(displayName);
    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_USER)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk())
        .andExpect(jsonPath("sessions[0].consultant.displayName", is(displayName)))
        .andExpect(jsonPath("sessions[0].session.id", is(SESSION_ID.intValue())))
        .andExpect(jsonPath("sessions[0].agency.id", is(AGENCY_ID.intValue())));

    verify(userAccountService, atLeastOnce()).retrieveValidatedUser();
  }

  @Test
  void
      getSessionsForAuthenticatedUser_Should_ReturnInternalServerError_WhenAuthorizedButUserNotFound()
          throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userAccountService.retrieveValidatedUser())
        .thenThrow(new InternalServerErrorException(""));

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_USER)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isInternalServerError());

    verify(sessionListFacade, times(0)).retrieveSortedSessionsForAuthenticatedUser(Mockito.any());
  }

  @Test
  void
      getSessionsForAuthenticatedUser_Should_ReturnNoContent_WhenAuthorizedAndNoOpenSessionsAvailableAndSessionListIsEmpty()
          throws Exception {
    List<UserSessionResponseDTO> session = new ArrayList<>();
    UserSessionListResponseDTO response = new UserSessionListResponseDTO().sessions(session);

    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userAccountService.retrieveValidatedUser()).thenReturn(USER);

    when(sessionListFacade.retrieveSortedSessionsForAuthenticatedUser(anyString()))
        .thenReturn(response);

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_USER)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNoContent());
  }

  @Test
  void getSessionsForAuthenticatedUser_Should_ReturnNoContent_WhenNoSessionsExist()
      throws Exception {
    List<UserSessionResponseDTO> session = new ArrayList<>();
    UserSessionListResponseDTO response = new UserSessionListResponseDTO().sessions(session);

    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userAccountService.retrieveValidatedUser()).thenReturn(USER);

    when(sessionListFacade.retrieveSortedSessionsForAuthenticatedUser(anyString()))
        .thenReturn(response);

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_USER)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNoContent());
  }

  @Test
  void updateAbsence_Should_ReturnOk_When_Saved() throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedTeamConsultant()).thenReturn(TEAM_CONSULTANT);

    var validAbsentMessageBody = "{\"absent\": true, \"message\": \"" + MESSAGE + "\"}";
    mvc.perform(
            put(PATH_PUT_CONSULTANT_ABSENT)
                .content(validAbsentMessageBody)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  void updateAbsence_Should_ReturnBadRequest_When_RequestBodyIsMissing() throws Exception {
    mvc.perform(
            put(PATH_PUT_CONSULTANT_ABSENT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  /** Method: getSessionsForAuthenticatedConsultant (role: consultant) */
  @Test
  void getSessionsForAuthenticatedConsultant_Should_ReturnBadRequest_WhenStatusParamIsMissing()
      throws Exception {
    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_CONSULTANT_WITHOUT_STATUS)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(authenticatedUser, sessionService);
  }

  @Test
  void getSessionsForAuthenticatedConsultant_Should_Succeed() throws Exception {
    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNoContent());
  }

  @Test
  void
      getSessionsForAuthenticatedConsultant_Should_ReturnInternalServerError_WhenNoConsultantInDbFound()
          throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant())
        .thenThrow(new InternalServerErrorException(""));

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isInternalServerError());
  }

  @Test
  void
      getSessionsForAuthenticatedConsultant_Should_ReturnSuccess_WhenAuthorizedAndSessionAvailable()
          throws Exception {
    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is2xxSuccessful());
  }

  @Test
  void
      getSessionsForAuthenticatedConsultant_Should_ReturnNoContent_WhenAuthorizedAndNoSessionsAvailable()
          throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNoContent());
  }

  @Test
  void
      getSessionsForAuthenticatedConsultant_Should_ReturnNoContent_WhenAuthorizedAndSessionListIsEmpty()
          throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNoContent());
  }

  @Test
  void getSessionsForAuthenticatedConsultant_Should_ReturnBadRequest_WhenParamOffestIsMissing()
      throws Exception {

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_CONSULTANT_WITHOUT_OFFSET)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void
      getSessionsForAuthenticatedConsultant_Should_ReturnBadRequest_WhenParamOffestHasANegativeValue()
          throws Exception {

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_CONSULTANT_WITH_NEGATIVE_OFFSET)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void getSessionsForAuthenticatedConsultant_Should_ReturnBadRequest_WhenParamCountIsMissing()
      throws Exception {

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_CONSULTANT_WITHOUT_COUNT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void
      getSessionsForAuthenticatedConsultant_Should_ReturnBadRequest_WhenParamCountHasANegativeValue()
          throws Exception {

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_CONSULTANT_WITH_NEGATIVE_COUNT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void getSessionsForAuthenticatedConsultant_Should_ReturnNotContent_WhenFilterParamIsInvalid()
      throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);

    mvc.perform(
            get(PATH_GET_SESSIONS_FOR_AUTHENTICATED_CONSULTANT_WITH_INVALID_FILTER)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNoContent());
  }

  /** Method: getUserData (role: consultant / user) */
  @Test
  void
      getUserData_ForUser_Should_ReturnInternalServerError_WhenAuthenticatedUserIsNotPresentInApplicationDb()
          throws Exception {

    when(authenticatedUser.getRoles()).thenReturn(ROLES_WITH_USER);
    when(authenticatedUser.getGrantedAuthorities())
        .thenReturn(new HashSet<>(Authority.getAuthoritiesByUserRole(UserRole.USER)));
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userAccountService.retrieveValidatedUser())
        .thenThrow(new InternalServerErrorException(""));

    mvc.perform(
            get(PATH_USER_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.INTERNAL_SERVER_ERROR.value()));
  }

  @Test
  void getUserData_ForSoftDeletedUser_Should_ReturnForbidden() throws Exception {
    when(authenticatedUser.getRoles()).thenReturn(ROLES_WITH_USER);
    when(authenticatedUser.getGrantedAuthorities())
        .thenReturn(new HashSet<>(Authority.getAuthoritiesByUserRole(UserRole.USER)));
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userAccountService.retrieveValidatedUser()).thenThrow(new ForbiddenException(""));

    mvc.perform(
            get(PATH_USER_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());
  }

  @Test
  void getUserData_ForSingleTenantAdmin_Should_ReturnUserDataFromKeycloak() throws Exception {
    when(authenticatedUser.isSingleTenantAdmin()).thenReturn(true);
    when(keycloakUserDataProvider.retrieveAuthenticatedUserData())
        .thenReturn(new UserDataResponseDTO());

    mvc.perform(
            get(PATH_USER_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.OK.value()));
  }

  @Test
  void getUserData_ForTenantSuperAdmin_Should_ReturnUserDataFromKeycloak() throws Exception {
    when(authenticatedUser.isTenantSuperAdmin()).thenReturn(true);
    when(keycloakUserDataProvider.retrieveAuthenticatedUserData())
        .thenReturn(new UserDataResponseDTO());

    mvc.perform(
            get(PATH_USER_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.OK.value()));
  }

  @Test
  void getUserData_ForAgencySuperAdmin_Should_ReturnUserDataWithAssignedAgencies()
      throws Exception {
    when(authenticatedUser.isAgencySuperAdmin()).thenReturn(true);
    when(agencyAdminDataProvider.retrieveData()).thenReturn(new UserDataResponseDTO());

    mvc.perform(
            get(PATH_USER_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.OK.value()));
  }

  @Test
  void getUserData_ForRestrictedAgencyAdmin_Should_ReturnUserDataWithAssignedAgencies()
      throws Exception {
    when(authenticatedUser.isRestrictedAgencyAdmin()).thenReturn(true);
    when(agencyAdminDataProvider.retrieveData()).thenReturn(new UserDataResponseDTO());

    mvc.perform(
            get(PATH_USER_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.OK.value()));
  }

  /** Method: getTeamSessionsForAuthenticatedConsultant (role: consultant) */
  @Test
  void getTeamSessionsForAuthenticatedConsultant_Should_ReturnNoContent_WhenNoSessionsExist()
      throws Exception {
    mvc.perform(
            get(PATH_GET_TEAM_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNoContent());
  }

  @Test
  void
      getTeamSessionsForAuthenticatedConsultant_Should_ReturnInternalServerError_WhenNoConsultantInDbFound()
          throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedTeamConsultant())
        .thenThrow(new InternalServerErrorException(""));

    mvc.perform(
            get(PATH_GET_TEAM_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isInternalServerError());
  }

  @Test
  void
      getTeamSessionsForAuthenticatedConsultant_Should_ReturnForbidden_WhenConsultantIsNoTeamConsultant()
          throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedTeamConsultant())
        .thenThrow(new ForbiddenException(""));

    mvc.perform(
            get(PATH_GET_TEAM_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isForbidden());
  }

  @Test
  void
      getTeamSessionsForAuthenticatedConsultant_Should_ReturnNoContent_WhenAuthorizedAndNoSessionsAvailable()
          throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);

    mvc.perform(
            get(PATH_GET_TEAM_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNoContent());
  }

  @Test
  void
      getTeamSessionsForAuthenticatedConsultant_Should_ReturnSucess_WhenAuthorizedAndSessionsAvailable()
          throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);

    mvc.perform(
            get(PATH_GET_TEAM_SESSIONS_FOR_AUTHENTICATED_CONSULTANT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is2xxSuccessful());
  }

  @Test
  void getTeamSessionsForAuthenticatedConsultant_Should_ReturnBadRequest_WhenParamOffestIsMissing()
      throws Exception {
    mvc.perform(
            get(PATH_GET_TEAM_SESSIONS_FOR_AUTHENTICATED_CONSULTANT_WITHOUT_OFFSET)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void
      getTeamSessionsForAuthenticatedConsultant_Should_ReturnBadRequest_WhenParamOffestHasANegativeValue()
          throws Exception {
    mvc.perform(
            get(PATH_GET_TEAM_SESSIONS_FOR_AUTHENTICATED_CONSULTANT_WITH_NEGATIVE_OFFSET)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void getTeamSessionsForAuthenticatedConsultant_Should_ReturnBadRequest_WhenParamCountIsMissing()
      throws Exception {
    mvc.perform(
            get(PATH_GET_TEAM_SESSIONS_FOR_AUTHENTICATED_CONSULTANT_WITHOUT_COUNT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void
      getTeamSessionsForAuthenticatedConsultant_Should_ReturnBadRequest_WhenParamCountHasANegativeValue()
          throws Exception {
    mvc.perform(
            get(PATH_GET_TEAM_SESSIONS_FOR_AUTHENTICATED_CONSULTANT_WITH_NEGATIVE_COUNT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void getTeamSessionsForAuthenticatedConsultant_Should_ReturnNotContent_WhenFilterParamIsInvalid()
      throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);

    mvc.perform(
            get(PATH_GET_TEAM_SESSIONS_FOR_AUTHENTICATED_CONSULTANT_WITH_INVALID_FILTER)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNoContent());
  }

  /** Method: getConsultants (authority: VIEW_AGENCY_CONSULTANTS) */
  @Test
  void getConsultants_Should_ReturnBadRequest_WhenQueryParamIsMissing() throws Exception {

    mvc.perform(
            get(PATH_GET_CONSULTANTS_FOR_AGENCY_WITHOUT_PARAM)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void getConsultants_Should_ReturnNoContent_WhenNoConsultantInDbFound() throws Exception {
    givenCallerIsAssignedToRequestedAgency();

    mvc.perform(
            get(PATH_GET_CONSULTANTS_FOR_AGENCY)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNoContent());
  }

  @Test
  void getConsultants_Should_ReturnInternalServerError_WhenConsultantAgencyServiceThrowsException()
      throws Exception {
    givenCallerIsAssignedToRequestedAgency();

    when(consultantAgencyService.getConsultantsOfAgency(Mockito.anyLong()))
        .thenThrow(new ServiceException(ERROR));

    mvc.perform(
            get(PATH_GET_CONSULTANTS_FOR_AGENCY)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.INTERNAL_SERVER_ERROR.value()));
  }

  @Test
  void
      getConsultants_Should_ReturnOkAndValidContent_WhenConsultantAgencyServiceReturnsListWithEntries()
          throws Exception {
    givenCallerIsAssignedToRequestedAgency();

    when(consultantAgencyService.getConsultantsOfAgency(Mockito.anyLong()))
        .thenReturn(CONSULTANT_RESPONSE_DTO_LIST);

    var validConsultantResponseDtoResult =
        "[{\"consultantId\": \""
            + CONSULTANT_ID
            + "\", \"firstName\": \""
            + FIRST_NAME
            + "\", \"lastName\": \""
            + LAST_NAME
            + "\"}]";
    mvc.perform(
            get(PATH_GET_CONSULTANTS_FOR_AGENCY)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk())
        .andExpect(content().json(validConsultantResponseDtoResult));
  }

  @Test
  void getConsultants_Should_ReturnForbidden_WhenCallerIsNotAssignedToRequestedAgency()
      throws Exception {
    // #1107: VIEW_AGENCY_CONSULTANTS is carried by every consultant, so before the membership
    // check one query parameter enumerated any agency's roster within the tenant.
    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(consultantAgencyService.isConsultantAssignedToAgency(CONSULTANT_ID, REQUESTED_AGENCY_ID))
        .thenReturn(false);

    var rootLogger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(ROOT_LOGGER_NAME);
    var logAppender = new ListAppender<ILoggingEvent>();
    logAppender.start();
    rootLogger.addAppender(logAppender);
    try {
      mvc.perform(
              get(PATH_GET_CONSULTANTS_FOR_AGENCY)
                  .contentType(MediaType.APPLICATION_JSON)
                  .accept(MediaType.APPLICATION_JSON))
          .andExpect(status().isForbidden())
          .andExpect(content().string(""));
    } finally {
      rootLogger.detachAppender(logAppender);
    }

    verify(consultantAgencyService, never()).getConsultantsOfAgency(Mockito.anyLong());

    // Through the real handler, not just the delegate: ForbiddenException logs itself via
    // ApiResponseEntityExceptionHandler#handleForbidden, so a second warning here would mean the
    // endpoint costs two log events per probe of the agencyId range.
    // Warnings only. Spring's ExceptionHandlerExceptionResolver also emits a DEBUG "Resolved [...]"
    // line for every handled exception; that is framework bookkeeping, off at production levels,
    // and not what abuse would amplify.
    var denialWarnings =
        logAppender.list.stream()
            .filter(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
            .filter(event -> event.getFormattedMessage().contains("may not read its consultants"))
            .toList();
    assertThat(denialWarnings).hasSize(1);
    assertThat(logAppender.list)
        .filteredOn(event -> event.getLevel().isGreaterOrEqual(Level.WARN))
        .as("no warning may carry the exception's stack trace")
        .noneMatch(
            event -> event.getFormattedMessage().contains(ForbiddenException.class.getName()));
  }

  private void givenCallerIsAssignedToRequestedAgency() {
    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(consultantAgencyService.isConsultantAssignedToAgency(CONSULTANT_ID, REQUESTED_AGENCY_ID))
        .thenReturn(true);
  }

  /** Method: assignSession (role: consultant) */
  @Test
  void assignSession_Should_ReturnBadRequest_WhenQueryParamsAreInvalid() throws Exception {

    mvc.perform(
            put(PATH_PUT_ASSIGN_SESSION_INVALID_PARAMS)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void assignSession_Should_ReturnInternalServerErrorAndLogError_WhenSessionServiceThrowsException()
      throws Exception {

    when(sessionService.getSession(Mockito.anyLong())).thenThrow(new ServiceException(ERROR));

    mvc.perform(
            put(PATH_PUT_ASSIGN_SESSION)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.INTERNAL_SERVER_ERROR.value()));
  }

  @Test
  void assignSession_Should_ReturnHttpStatusOfAssignSessionFacade() throws Exception {

    when(userAccountService.retrieveValidatedConsultantById(any())).thenReturn(TEAM_CONSULTANT);
    when(sessionService.getSession(Mockito.anyLong())).thenReturn(Optional.of(SESSION));
    when(authenticatedUser.getGrantedAuthorities())
        .thenReturn(AUTHORITIES_ASSIGN_SESSION_AND_ENQUIRY);
    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT.getId());
    when(consultantService.getConsultant(anyString())).thenReturn(Optional.of(CONSULTANT));
    when(sessionService.isConsultantPermittedToSession(CONSULTANT, SESSION)).thenReturn(true);
    doThrow(new ConflictException(""))
        .when(assignSessionFacade)
        .assignSession(SESSION, TEAM_CONSULTANT, CONSULTANT);

    mvc.perform(
            put(PATH_PUT_ASSIGN_SESSION)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.CONFLICT.value()));
  }

  @Test
  void assignSession_Should_ReturnInternalServerErrorAndLogError_WhenConsultantIsNotFoundInDb()
      throws Exception {

    when(sessionService.getSession(Mockito.anyLong())).thenReturn(Optional.of(SESSION));
    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT.getId());
    when(consultantService.getConsultant(anyString())).thenReturn(Optional.of(CONSULTANT));
    when(sessionService.isConsultantPermittedToSession(CONSULTANT, SESSION)).thenReturn(true);
    when(userAccountService.retrieveValidatedConsultantById(anyString()))
        .thenThrow(new InternalServerErrorException(""));

    mvc.perform(
            put(PATH_PUT_ASSIGN_SESSION)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.INTERNAL_SERVER_ERROR.value()));
  }

  @Test
  void assignSession_Should_ReturnNotFound_WhenSessionIsNotFoundInDb() throws Exception {

    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);
    when(sessionService.getSession(Mockito.anyLong())).thenReturn(Optional.empty());

    mvc.perform(
            put(PATH_PUT_ASSIGN_SESSION)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.NOT_FOUND.value()));
  }

  @Test
  void
      assignSession_Should_ReturnForbiddenAndLogError_WhenCallerDoesNotHaveTheRightToAssignEnquiries()
          throws Exception {

    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);
    when(sessionService.getSession(Mockito.anyLong()))
        .thenReturn(Optional.of(SESSION_WITHOUT_CONSULTANT));
    when(authenticatedUser.getGrantedAuthorities()).thenReturn(AUTHORITY_ASSIGN_SESSION);

    mvc.perform(
            put(PATH_PUT_ASSIGN_SESSION)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.FORBIDDEN.value()));
  }

  @Test
  void registerUser_Should_DecodePassword() throws Exception {
    when(userHelper.isUsernameValid(anyString())).thenReturn(true);
    when(mandatoryFieldsProvider.fetchMandatoryFieldsForConsultingType(anyString()))
        .thenReturn(
            MandatoryFields.convertMandatoryFieldsDTOtoMandatoryFields(
                CONSULTING_TYPE_SETTINGS_WITHOUT_MANDATORY_FIELDS
                    .getRegistration()
                    .getMandatoryFields()));

    mvc.perform(
            post(PATH_REGISTER_USER)
                .content(VALID_USER_REQUEST_BODY_WITH_ENCODED_PASSWORD)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isCreated());

    ArgumentCaptor<UserDTO> argument = ArgumentCaptor.forClass(UserDTO.class);
    verify(createUserFacade, times(1))
        .createUserAccountWithInitializedConsultingType(argument.capture());
    assertEquals(DECODED_PASSWORD, argument.getValue().getPassword());
  }

  /** updatePassword() */
  @Test
  void updatePassword_Should_ReturnBadRequest_When_PasswordsAreMissing() throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_PASSWORD)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.BAD_REQUEST.value()));

    verify(identityClient, times(0)).changePassword(anyString(), anyString());
  }

  @Test
  void updateKey_Should_ReturnConflict_WhenProvidedWithSameKey() throws Exception {

    when(encryptionService.getMasterKey()).thenReturn(MASTER_KEY_1);

    mvc.perform(
            post(PATH_UPDATE_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content(MASTER_KEY_DTO_KEY_1)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isConflict());
  }

  @Test
  void updateKey_Should_ReturnAccepted_WhenProvidedWithNewKey() throws Exception {

    when(encryptionService.getMasterKey()).thenReturn(MASTER_KEY_1);

    mvc.perform(
            post(PATH_UPDATE_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .content(MASTER_KEY_DTO_KEY_2)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  void createChat_Should_ReturnBadRequest_WhenQueryParamsAreInvalid() throws Exception {

    mvc.perform(
            post(PATH_POST_CHAT_NEW)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(userAccountService);
  }

  @Test
  void createChat_Should_ReturnInternalServerErrorAndLogError_When_ChatCouldNotBeCreated()
      throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(tenantTeamConsultant());
    givenTenantGroupChatV2Enabled();
    when(createChatFacade.createChatV1(Mockito.any(), Mockito.any()))
        .thenThrow(new InternalServerErrorException(""));

    mvc.perform(
            post(PATH_POST_CHAT_NEW)
                .content(giveValidCreateChatBodyWithAgencyId(1L))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.INTERNAL_SERVER_ERROR.value()));
  }

  private String giveValidCreateChatBodyWithAgencyId(Long agencyId) {
    return VALID_CREATE_CHAT_BODY_WITH_AGENCY_PLACEHOLDER.replace(
        "${AGENCY_ID}", agencyId.toString());
  }

  @Test
  void createChat_Should_ReturnCreated_When_ChatWasCreated() throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(tenantTeamConsultant());
    givenTenantGroupChatV2Enabled();
    when(createChatFacade.createChatV1(Mockito.any(), Mockito.any()))
        .thenReturn(CREATE_CHAT_RESPONSE_DTO);

    mvc.perform(
            post(PATH_POST_CHAT_NEW)
                .content(giveValidCreateChatBodyWithAgencyId(1L))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.CREATED.value()));
  }

  @Test
  void createChatV2_Should_ReturnBadRequest_WhenQueryParamsAreInvalid() throws Exception {

    mvc.perform(
            post(PATH_POST_CHAT_NEW_V2)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(userAccountService);
  }

  @Test
  void createChatV2_Should_ReturnInternalServerErrorAndLogError_When_ChatCouldNotBeCreated()
      throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(tenantTeamConsultant());
    givenTenantGroupChatV2Enabled();
    when(createChatFacade.createChatV2(Mockito.any(), Mockito.any()))
        .thenThrow(new InternalServerErrorException(""));

    mvc.perform(
            post(PATH_POST_CHAT_NEW_V2)
                .content(giveValidCreateChatBodyWithAgencyId(1L))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.INTERNAL_SERVER_ERROR.value()));
  }

  @Test
  void createChatV2_Should_ReturnCreated_When_ChatWasCreated() throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(tenantTeamConsultant());
    givenTenantGroupChatV2Enabled();
    when(createChatFacade.createChatV2(Mockito.any(), Mockito.any()))
        .thenReturn(CREATE_CHAT_RESPONSE_DTO);

    mvc.perform(
            post(PATH_POST_CHAT_NEW_V2)
                .content(giveValidCreateChatBodyWithAgencyId(1L))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.CREATED.value()));
  }

  /**
   * US#1171: the Traeger allows group chats, but Beratungsstelle 1 has switched conversation
   * circles off. The AgencyService serves that effective value; the create endpoint must refuse
   * even though the app would already hide the button.
   */
  @Test
  void createChatV2_Should_ReturnForbidden_When_BeratungsstelleHasCirclesOff() throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(tenantTeamConsultant());
    givenTenantGroupChatV2Enabled();
    when(effectiveAgencySettingsLookup.findEffectiveSettings(1L, 7L))
        .thenReturn(
            Optional.of(
                new de.caritas.cob.userservice.agencyserivce.generated.web.model.Settings()
                    .featureGroupChatV2Enabled(true)
                    .featureInternalGroupChatEnabled(true)
                    .featureSelfHelpGroupsEnabled(false)));

    mvc.perform(
            post(PATH_POST_CHAT_NEW_V2)
                .content(
                    VALID_CREATE_CIRCLE_BODY_WITH_AGENCY_PLACEHOLDER.replace("${AGENCY_ID}", "1"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.FORBIDDEN.value()));

    verify(createChatFacade, never()).createChatV2(Mockito.any(), Mockito.any());
  }

  @Test
  void createChatV2_Should_ReturnCreated_When_BeratungsstelleAllowsCircles() throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(tenantTeamConsultant());
    givenTenantGroupChatV2Enabled();
    when(effectiveAgencySettingsLookup.findEffectiveSettings(1L, 7L))
        .thenReturn(
            Optional.of(
                new de.caritas.cob.userservice.agencyserivce.generated.web.model.Settings()
                    .featureGroupChatV2Enabled(true)
                    .featureInternalGroupChatEnabled(true)
                    .featureSelfHelpGroupsEnabled(true)));
    when(createChatFacade.createChatV2(Mockito.any(), Mockito.any()))
        .thenReturn(CREATE_CHAT_RESPONSE_DTO);

    mvc.perform(
            post(PATH_POST_CHAT_NEW_V2)
                .content(
                    VALID_CREATE_CIRCLE_BODY_WITH_AGENCY_PLACEHOLDER.replace("${AGENCY_ID}", "1"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.CREATED.value()));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "1,false,SUGGESTED,true,true", "2,false,SUGGESTED,true,true",
    "1,false,ENFORCED,true,false", "2,false,ENFORCED,true,false",
    "1,true,ENFORCED,false,true", "2,true,ENFORCED,false,true",
    "1,true,SUGGESTED,false,false", "2,true,SUGGESTED,false,false"
  })
  void createChatVersionsApplyCanonicalPolicyBeforeAnyCreateEffects(
      int version, boolean parentValue, String mode, boolean agencyValue, boolean allowed)
      throws Exception {
    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(tenantTeamConsultant());
    var policy =
        new de.caritas.cob.userservice.tenantservice.generated.web.model.BooleanPermissionPolicy()
            .value(parentValue)
            .mode(
                de.caritas.cob.userservice.tenantservice.generated.web.model.PermissionPolicyMode
                    .fromValue(mode));
    when(tenantService.getRestrictedTenantDataFresh(7L))
        .thenReturn(
            new RestrictedTenantDTO(java.util.Map.of("featureSelfHelpGroupsEnabled", policy))
                .id(7L)
                .settings(
                    new de.caritas.cob.userservice.tenantservice.generated.web.model.Settings()
                        .featureGroupChatV2Enabled(false)));
    when(effectiveAgencySettingsLookup.findEffectiveSettings(1L, 7L))
        .thenReturn(
            Optional.of(
                new de.caritas.cob.userservice.agencyserivce.generated.web.model.Settings()
                    .featureGroupChatV2Enabled(false)
                    .featureSelfHelpGroupsEnabled(agencyValue)));
    if (allowed) {
      if (version == 1)
        when(createChatFacade.createChatV1(Mockito.any(), Mockito.any()))
            .thenReturn(CREATE_CHAT_RESPONSE_DTO);
      else
        when(createChatFacade.createChatV2(Mockito.any(), Mockito.any()))
            .thenReturn(CREATE_CHAT_RESPONSE_DTO);
    }
    mvc.perform(
            post(version == 1 ? PATH_POST_CHAT_NEW : PATH_POST_CHAT_NEW_V2)
                .content(
                    VALID_CREATE_CIRCLE_BODY_WITH_AGENCY_PLACEHOLDER.replace("${AGENCY_ID}", "1"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(allowed ? 201 : 403));
    if (!allowed) {
      verify(createChatFacade, never()).createChatV1(Mockito.any(), Mockito.any());
      verify(createChatFacade, never()).createChatV2(Mockito.any(), Mockito.any());
    }
  }

  private Consultant tenantTeamConsultant() {
    return Consultant.builder()
        .id(CONSULTANT_ID)
        .matrixUserId(MATRIX_USER_ID)
        .username("consultant")
        .firstName("first name")
        .lastName("last name")
        .email("consultant@cob.de")
        .absent(false)
        .teamConsultant(true)
        .tenantId(7L)
        .build();
  }

  private void givenTenantGroupChatV2Enabled() {
    when(tenantService.getRestrictedTenantDataFresh(7L))
        .thenReturn(
            new RestrictedTenantDTO()
                .id(7L)
                .name("Tenant")
                .settings(
                    new de.caritas.cob.userservice.tenantservice.generated.web.model.Settings()
                        .featureGroupChatV2Enabled(true)));
  }

  /** Method: startChat */
  @Test
  void startChat_Should_ReturnBadRequest_WhenPathParamsAreInvalid() throws Exception {

    mvc.perform(
            put(PATH_PUT_CHAT_START_WITH_INVALID_PATH_PARAMS)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(startChatFacade);
    verifyNoMoreInteractions(chatPermissionVerifier);
  }

  @Test
  void startChat_Should_ReturnOK_When_ChatWasStarted() throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);
    when(chatService.getChat(Mockito.any())).thenReturn(Optional.of(INACTIVE_CHAT));

    mvc.perform(
            put(PATH_PUT_CHAT_START)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  void startChat_Should_ReturnBadRequest_When_StartChatThrowsBadRequest() throws Exception {
    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(chatService.getChat(Mockito.any())).thenReturn(Optional.empty());

    mvc.perform(
            put(PATH_PUT_CHAT_START)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void startChat_Should_ReturnBadRequest_When_ChatWasNotFound() throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant())
        .thenThrow(new InternalServerErrorException(""));
    when(chatService.getChat(Mockito.any())).thenReturn(Optional.empty());

    mvc.perform(
            put(PATH_PUT_CHAT_START)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  /** Method: getChat */
  @Test
  void getChat_Should_ReturnBadRequest_WhenPathParamsAreInvalid() throws Exception {

    mvc.perform(
            get(PATH_GET_CHAT_WITH_INVALID_PATH_PARAMS)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(getChatFacade);
    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(userAccountService);
    verifyNoMoreInteractions(chatPermissionVerifier);
  }

  @Test
  void getChat_Should_ReturnOk_When_RequestOk() throws Exception {

    mvc.perform(
            get(PATH_GET_CHAT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(getChatFacade, times(1)).getChat(CHAT_ID, null);
  }

  @Test
  void assignChat_Should_ReturnOk_When_ChatWasAssigned() throws Exception {
    mvc.perform(
            put(PATH_PUT_ASSIGN_CHAT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(assignChatFacade).assignChat(MATRIX_ROOM_ID, authenticatedUser);
  }

  /** Method: joinChat */
  @Test
  void joinChat_Should_ReturnBadRequest_WhenPathParamsAreInvalid() throws Exception {

    mvc.perform(
            put(PATH_PUT_JOIN_CHAT_WITH_INVALID_PATH_PARAMS)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(joinAndLeaveChatFacade);
    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(userAccountService);
    verifyNoMoreInteractions(chatPermissionVerifier);
  }

  @Test
  void joinChat_Should_ReturnOk_When_ChatWasJoined() throws Exception {

    mvc.perform(
            put(PATH_PUT_JOIN_CHAT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(joinAndLeaveChatFacade, times(1)).joinChat(Mockito.any(), Mockito.any());
  }

  @Test
  void stopChat_Should_ReturnBadRequest_WhenQueryParamsAreInvalid() throws Exception {

    mvc.perform(
            put(PATH_PUT_CHAT_STOP_INVALID)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(userAccountService);
    verifyNoMoreInteractions(stopChatFacade);
  }

  @Test
  void stopChat_Should_ReturnInternalServerError_When_CallingConsultantDoesNotExist()
      throws Exception {

    when(chatService.getChat(any())).thenReturn(Optional.of(mock(Chat.class)));
    when(userAccountService.retrieveValidatedConsultant())
        .thenThrow(new InternalServerErrorException(""));

    mvc.perform(put(PATH_PUT_CHAT_STOP).accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.INTERNAL_SERVER_ERROR.value()));

    verifyNoMoreInteractions(stopChatFacade);
  }

  @Test
  void stopChat_Should_ReturnBadRequest_When_ChatNotFound() throws Exception {

    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);
    when(chatService.getChat(Mockito.anyLong())).thenReturn(Optional.empty());

    mvc.perform(put(PATH_PUT_CHAT_STOP).accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.BAD_REQUEST.value()));
  }

  @Test
  void stopChat_Should_ReturnOk_When_ChatWasStopped() throws Exception {

    when(userAccountService.retrieveValidatedConsultant()).thenReturn(TEAM_CONSULTANT);
    when(chatService.getChat(Mockito.anyLong())).thenReturn(Optional.of(mock(Chat.class)));

    mvc.perform(put(PATH_PUT_CHAT_STOP).accept(MediaType.APPLICATION_JSON))
        .andExpect(status().is(HttpStatus.OK.value()));
  }

  /** Method: getChat */
  @Test
  void getChatMembers_Should_ReturnBadRequest_WhenPathParamsAreInvalid() throws Exception {

    mvc.perform(
            get(PATH_GET_CHAT_MEMBERS_WITH_INVALID_PATH_PARAMS)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(getChatMembersFacade);
    verifyNoMoreInteractions(chatService);
    verifyNoMoreInteractions(userAccountService);
    verifyNoMoreInteractions(chatPermissionVerifier);
    verifyNoMoreInteractions(userHelper);
  }

  @Test
  void getChatMembers_Should_ReturnOk_When_RequestOk() throws Exception {

    mvc.perform(
            get(PATH_GET_CHAT_MEMBERS)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(getChatMembersFacade, times(1)).getChatMembers(Mockito.any());
  }

  /** Method: updateChat */
  @Test
  void updateChat_Should_ReturnBadRequest_WhenPathParamsAreInvalid() throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_CHAT_INVALID_PATH_PARAMS)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(chatService);
  }

  @Test
  void updateChat_Should_ReturnOk_When_RequestOk() throws Exception {

    mvc.perform(
            put(PATH_PUT_UPDATE_CHAT)
                .contentType(MediaType.APPLICATION_JSON)
                .content(VALID_UPDATE_CHAT_BODY)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(chatService, times(1)).updateChat(Mockito.anyLong(), Mockito.any(), Mockito.any());
  }

  /** Method: fetchSessionForConsultant */
  @Test
  void fetchSessionForConsultant_Should_ReturnOk_WhenRequestOk() throws Exception {

    mvc.perform(
            get(PATH_GET_SESSION_FOR_CONSULTANT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(sessionService, atLeastOnce()).fetchSessionForConsultant(Mockito.any(), Mockito.any());
  }

  @Test
  void fetchSessionForConsultant_Should_ReturnInternalServerError_WhenAuthorizedButUserNotFound()
      throws Exception {

    when(authenticatedUser.getUserId()).thenReturn(CONSULTANT_ID);
    when(userAccountService.retrieveValidatedConsultant())
        .thenThrow(new InternalServerErrorException(""));

    mvc.perform(
            get(PATH_GET_SESSION_FOR_CONSULTANT)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isInternalServerError());

    verify(sessionService, never()).fetchSessionForConsultant(Mockito.any(), Mockito.any());
  }

  @Test
  void updateEmailAddress_Should_ReturnOk_When_RequestOk() throws Exception {
    mvc.perform(
            put(PATH_PUT_UPDATE_EMAIL)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString("email"))
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(userAccountService).changeUserAccountEmailAddress(Optional.of("email"));
  }

  @Test
  void deleteEmailAddress_Should_ReturnOk_When_RequestOk() throws Exception {
    mvc.perform(delete("/users/email").accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(userAccountService).changeUserAccountEmailAddress(Optional.empty());
  }

  @Test
  void updateEmailAddress_Should_ReturnBadRequest_When_bodyIsEmpty() throws Exception {
    mvc.perform(
            put(PATH_PUT_UPDATE_EMAIL)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(userAccountService);
  }

  @Test
  void deactivateAndFlagUserAccountForDeletion_Should_ReturnBadRequest_When_BodyValuesAreMissing()
      throws Exception {

    mvc.perform(
            delete(PATH_DELETE_FLAG_USER_DELETED)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(identityClient);
  }

  @Test
  void deleteSessionAndInactiveUser_Should_ReturnNotFound_When_SessionIdIsUnknown()
      throws Exception {
    var sessionId = easyRandom.nextLong();

    doThrow(new NotFoundException("")).when(sessionDeleteService).deleteSession(sessionId);
    mvc.perform(delete("/users/sessions/{sessionId}", sessionId).accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNotFound());

    verify(sessionDeleteService).deleteSession(sessionId);
  }

  @Test
  void deleteSessionAndInactiveUser_Should_ReturnOK_When_SessionIdIsKnown() throws Exception {
    var sessionId = givenAPresentSession(false);

    mvc.perform(delete("/users/sessions/{sessionId}", sessionId).accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(sessionDeleteService).deleteSession(sessionId);
  }

  @Test
  void updateMobileToken_Should_ReturnOk_When_RequestOk() throws Exception {
    mvc.perform(
            put(PATH_PUT_UPDATE_MOBILE_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(new MobileTokenDTO().token("token")))
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(userAccountService, times(1)).updateUserMobileToken("token");
  }

  @Test
  void updateMobileToken_Should_ReturnBadRequest_When_bodyIsEmpty() throws Exception {
    mvc.perform(
            put(PATH_PUT_UPDATE_MOBILE_TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(userAccountService);
  }

  @Test
  void updateSessionData_Should_ReturnBadRequest_When_BodyIsEmpty() throws Exception {
    mvc.perform(
            put(PATH_PUT_UPDATE_SESSION_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(sessionDataService);
  }

  @Test
  void updateSessionData_Should_ReturnBadRequest_When_PathVariableIsInvalid() throws Exception {
    mvc.perform(
            put(PATH_PUT_UPDATE_SESSION_DATA_INVALID_PATH_VAR)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(sessionDataService);
  }

  @Test
  void updateSessionData_Should_ReturnOk_When_RequestIsOk() throws Exception {
    mvc.perform(
            put(PATH_PUT_UPDATE_SESSION_DATA)
                .content(objectMapper.writeValueAsString(new SessionDTO()))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  void updateUserData_Should_ReturnNotFound_When_ConsultantDoesNotExist() throws Exception {
    when(consultantService.getConsultant(anyString())).thenReturn(Optional.empty());
    var updateConsultant =
        objectMapper.writeValueAsString(givenAMinimalUpdateConsultantDto(givenAValidEmail()));

    mvc.perform(
            put(PATH_GET_USER_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .content(updateConsultant)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isNotFound());

    verifyNoMoreInteractions(consultantDataFacade);
  }

  @Test
  void updateUserData_Should_ReturnBadRequest_When_PathVariableIsInvalid() throws Exception {
    mvc.perform(
            put(PATH_GET_USER_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(consultantDataFacade);
  }

  @Test
  void updateUserData_Should_ReturnBadRequest_When_LanguageIsInvalid() throws Exception {
    var updateConsultantDTO = givenAnUpdateConsultantDtoWithInvalidLanguage();

    mvc.perform(
            put(PATH_GET_USER_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(updateConsultantDTO))
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(authenticatedUser);
  }

  @Test
  void updateUserData_Should_ReturnOk_When_RequestIsOk() throws Exception {
    var consultant = givenAValidConsultant();
    var updateConsultantDTO = givenAMinimalUpdateConsultantDto(consultant.getEmail());
    var expectedUpdateAdminConsultantDTO =
        new UpdateAdminConsultantDTO()
            .email(updateConsultantDTO.getEmail().toLowerCase())
            .firstname(updateConsultantDTO.getFirstname())
            .lastname(updateConsultantDTO.getLastname())
            .formalLanguage(consultant.isLanguageFormal())
            .absent(consultant.isAbsent())
            .absenceMessage(consultant.getAbsenceMessage());
    when(consultantDtoMapper.updateAdminConsultantOf(updateConsultantDTO, consultant))
        .thenReturn(expectedUpdateAdminConsultantDTO);

    mvc.perform(
            put(PATH_GET_USER_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(updateConsultantDTO))
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    var captor = ArgumentCaptor.forClass(UpdateAdminConsultantDTO.class);
    verify(consultantUpdateService).updateConsultant(any(), captor.capture(), eq(false));

    var updateAdminConsultantDTO = captor.getValue();
    assertEquals(updateConsultantDTO.getEmail().toLowerCase(), updateAdminConsultantDTO.getEmail());
    assertEquals(updateConsultantDTO.getFirstname(), updateAdminConsultantDTO.getFirstname());
    assertEquals(updateConsultantDTO.getLastname(), updateAdminConsultantDTO.getLastname());
    assertEquals(consultant.isAbsent(), updateAdminConsultantDTO.getAbsent());
    assertEquals(consultant.isLanguageFormal(), updateAdminConsultantDTO.getFormalLanguage());
    assertEquals(consultant.getAbsenceMessage(), updateAdminConsultantDTO.getAbsenceMessage());
  }

  @Test
  void updateUserData_Should_ReturnBadRequest_When_emailAddressIsNotValid() throws Exception {
    var updateConsultantDto = givenAMinimalUpdateConsultantDto("invalid");

    mvc.perform(
            put(PATH_GET_USER_DATA)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(updateConsultantDto))
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void archiveSession_Should_ReturnBadRequest_When_PathVariableIsInvalid() throws Exception {
    mvc.perform(
            put(PATH_ARCHIVE_SESSION_INVALID_PATH_VAR)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(sessionArchiveService);
  }

  @Test
  void archiveSession_Should_ReturnOk_When_RequestIsOk() throws Exception {
    mvc.perform(put(PATH_ARCHIVE_SESSION)).andExpect(status().isOk());
  }

  @Test
  void dearchiveSession_Should_ReturnBadRequest_When_PathVariableIsInvalid() throws Exception {
    mvc.perform(
            put(PATH_DEARCHIVE_SESSION_INVALID_PATH_VAR)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());

    verifyNoMoreInteractions(sessionArchiveService);
  }

  @Test
  void dearchiveSession_Should_ReturnOk_When_RequestIsOk() throws Exception {
    mvc.perform(put(PATH_DEARCHIVE_SESSION)).andExpect(status().isOk());
  }

  @Test
  void addMobileAppToken_Should_returnOk_When_RequestIsOk() throws Exception {
    mvc.perform(
            put(PATH_PUT_ADD_MOBILE_TOKEN)
                .content(objectMapper.writeValueAsString(new MobileTokenDTO()))
                .contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());
  }

  @Test
  void addMobileAppToken_Should_returnBadRequest_When_RequestIsEmpty() throws Exception {
    mvc.perform(put(PATH_PUT_ADD_MOBILE_TOKEN).contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isBadRequest());
  }

  @Test
  void getConsultantPublicData_Should_returnOk_When_consultantIdIsGiven() throws Exception {
    var consultant = givenAValidConsultant();

    mvc.perform(get(PATH_GET_PUBLIC_CONSULTANT_DATA).contentType(MediaType.APPLICATION_JSON))
        .andExpect(status().isOk());

    verify(consultantAgencyService).getOnlineAgenciesOfConsultant(consultant.getId());
  }

  @Test
  void
      registerNewSession_Should_ReturnResponseStatusFromConsultingTypeFasade_When_ProvidedWithValidRequestBody()
          throws Exception {
    var newRegistrationDto = new NewRegistrationDto();
    newRegistrationDto.setMainTopicId(1L);
    newRegistrationDto.setPostcode("00001");
    newRegistrationDto.setAgencyId(1L);
    newRegistrationDto.setConsultingType("1");
    when(userAccountService.retrieveValidatedUser()).thenReturn(new User());
    when(createNewSessionFacade.initializeNewSession(
            Mockito.any(UserRegistrationDTO.class),
            Mockito.any(),
            Mockito.<List<NewSessionValidationConstraint>>any()))
        .thenReturn(new NewRegistrationResponseDto().status(HttpStatus.CREATED));

    // when
    var result =
        mvc.perform(
                post("/users/askers/session/new")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(new ObjectMapper().writeValueAsString(newRegistrationDto)))
            .andExpect(status().isCreated())
            .andReturn();

    // then
    assertEquals(HttpStatus.CREATED.value(), result.getResponse().getStatus());
  }

  private long givenAPresentSession(boolean isOnlySession) {
    var sessionId = easyRandom.nextLong();
    var session = easyRandom.nextObject(Session.class);
    if (isOnlySession) {
      session.getUser().setSessions(Set.of(session));
    }

    when(sessionService.getSession(sessionId)).thenReturn(Optional.of(session));

    return sessionId;
  }

  private Map<String, Object> givenAnUpdateConsultantDtoWithInvalidLanguage() {
    return Map.of(
        "firstname",
        "firstname",
        "lastname",
        "lastname",
        "email",
        givenAValidEmail(),
        "languages",
        List.of("de", "xx"));
  }

  private UpdateConsultantDTO givenAMinimalUpdateConsultantDto(String email) {
    return new UpdateConsultantDTO().email(email).firstname("firstname").lastname("lastname");
  }

  private Consultant givenAValidConsultant() {
    var consultant = easyRandom.nextObject(Consultant.class);
    consultant.setEmail(givenAValidEmail());
    when(consultantService.getConsultant(any())).thenReturn(Optional.of(consultant));
    when(consultantPublicSlugService.resolveActiveConsultant(any()))
        .thenReturn(Optional.of(consultant));

    return consultant;
  }

  private String givenAValidEmail() {
    return RandomStringUtils.randomAlphabetic(8)
        + "@"
        + RandomStringUtils.randomAlphabetic(8)
        + ".com";
  }
}
