package de.caritas.cob.userservice.api.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;
import de.caritas.cob.userservice.api.facade.EmailNotificationFacade;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.facade.TeamDiscussionFacade;
import de.caritas.cob.userservice.api.facade.assignsession.AnonymousEnquiryDepartmentResolver;
import de.caritas.cob.userservice.api.facade.assignsession.AssignEnquiryFacade;
import de.caritas.cob.userservice.api.facade.assignsession.SessionToConsultantVerifier;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.in.Messaging;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixUserClient;
import de.caritas.cob.userservice.api.port.out.SessionRoomGateway;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyMatrixCredentialClient;
import de.caritas.cob.userservice.api.service.consultant.ConsultantChatIdentityService;
import de.caritas.cob.userservice.api.service.consultant.ConsultantChatIdentityWriter;
import de.caritas.cob.userservice.api.service.furthercounselling.TopicDuplicateService;
import de.caritas.cob.userservice.api.service.matrix.InquiryAcceptanceNoticeDelivery;
import de.caritas.cob.userservice.api.service.matrix.InquiryAcceptanceNoticeStore;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.tenant.TenantFixtures;
import de.caritas.cob.userservice.api.tenant.Tenants;
import de.caritas.cob.userservice.api.tenant.WithTenant;
import de.caritas.cob.userservice.api.testHelper.PermittingDpaOwnerFixture;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Chat account ids are shared by every Träger, and a deleted advice seeker's row is kept while
 * their account is still active (#1973). An active account with such a holder is never given to
 * somebody else (#1203).
 */
@DataJpaTest
@TestPropertySource(properties = {"spring.profiles.active=testing", "multitenancy.enabled=true"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({
  TenantFixtures.class,
  ConsultantChatIdentityService.class,
  ConsultantChatIdentityWriter.class
})
@WithTenant(HeldMatrixAccountIT.OWN_TENANT)
class HeldMatrixAccountIT {

  static final long OWN_TENANT = 1L;
  private static final long OTHER_TENANT = 2L;
  private static final String ACCOUNT = "@held-account:synthetic.oriso.test";

  enum Holder {
    DELETED_ADVICE_SEEKER,
    ADVICE_SEEKER_OF_ANOTHER_TENANT,
    DELETED_ADVICE_SEEKER_OF_ANOTHER_TENANT,
    COUNSELLOR_OF_ANOTHER_TENANT
  }

  @Autowired private TenantFixtures fixtures;
  @Autowired private ConsultantRepository consultantRepository;
  @Autowired private UserRepository userRepository;
  @Autowired private ConsultantChatIdentityService chatIdentityRepair;
  @Autowired private PlatformTransactionManager transactionManager;

  @MockitoBean private MatrixUserClient matrixUsers;
  @MockitoBean private UserHelper userHelper;
  @MockitoBean private ConsultantDisplayNameResolver names;

  private final SessionRoomGateway gateway = mock(SessionRoomGateway.class);
  private AgencySilentMembershipService silentMembership;

  @BeforeEach
  void anActiveAccountAlreadyExistsBehindTheUsername() throws Exception {
    when(names.resolveMatrixDisplayName(any(Consultant.class))).thenReturn("pseudonym");
    when(gateway.createUser(anyString(), any(), anyString()))
        .thenThrow(new MatrixCreateUserException("User ID already taken"));
    when(gateway.userIdFor(anyString())).thenReturn(ACCOUNT);
    when(gateway.isUsableAccount(ACCOUNT)).thenReturn(true);
    when(gateway.loginAsUser(ACCOUNT)).thenReturn("token");
    when(gateway.updateUserDisplayName(anyString(), anyString())).thenReturn(true);
    silentMembership =
        new AgencySilentMembershipService(
            consultantRepository,
            userRepository,
            gateway,
            userHelper,
            new UsernameTranscoder(),
            names);
  }

  @AfterEach
  void removeSeededRows() {
    fixtures.removeAll();
  }

  @ParameterizedTest
  @EnumSource(Holder.class)
  void silentMembership_Should_LeaveTheAccountAlone(Holder holder) {
    seed(holder);
    var counsellor = counsellorWithoutAccount();

    assertThat(silentMembership.ensureMatrixAccount(counsellor)).isNull();

    assertThatTheAccountStaysUntouched();
  }

  /** The filter's tenant must follow the lookup even in a session that already queried. */
  @ParameterizedTest
  @EnumSource(Holder.class)
  void silentMembership_Should_LeaveTheAccountAlone_InsideTheCallersTransaction(Holder holder) {
    seed(holder);
    var counsellor = counsellorWithoutAccount();

    var account =
        new TransactionTemplate(transactionManager)
            .execute(
                status -> {
                  assertThat(consultantRepository.findByIdAndDeleteDateIsNull(counsellor.getId()))
                      .isPresent();
                  return silentMembership.ensureMatrixAccount(counsellor);
                });

    assertThat(account).isNull();
    assertThatTheAccountStaysUntouched();
  }

  @Test
  void silentMembership_Should_UseTheAccount_When_NobodyHoldsIt() {
    var counsellor = counsellorWithoutAccount();

    assertThat(silentMembership.ensureMatrixAccount(counsellor)).isEqualTo(ACCOUNT);
  }

  @ParameterizedTest
  @EnumSource(Holder.class)
  void assignment_Should_NotGiveTheAccountToTheCounsellor(Holder holder) {
    seed(holder);
    var adviceSeeker = fixtures.adviceSeeker(OWN_TENANT);
    adviceSeeker.setMatrixUserId("@own-account:synthetic.oriso.test");
    var enquiry = enquiryOf(adviceSeeker);
    var counsellor = counsellorWithoutAccount();

    assertThatThrownBy(() -> assignment().assignRegisteredEnquiry(enquiry, counsellor))
        .isInstanceOf(InternalServerErrorException.class);

    assertThat(counsellor.getMatrixUserId()).isNull();
    assertThatTheAccountStaysUntouched();
  }

  @ParameterizedTest
  @EnumSource(Holder.class)
  void assignment_Should_NotGiveTheAccountToTheAdviceSeeker(Holder holder) {
    seed(holder);
    var adviceSeeker = fixtures.adviceSeeker(OWN_TENANT);
    var enquiry = enquiryOf(adviceSeeker);
    var counsellor = fixtures.consultant(OWN_TENANT);

    assertThatThrownBy(() -> assignment().assignRegisteredEnquiry(enquiry, counsellor))
        .isInstanceOf(InternalServerErrorException.class);

    assertThat(adviceSeeker.getMatrixUserId()).isNull();
    assertThatTheAccountStaysUntouched();
  }

  @Test
  void repair_Should_Refuse_When_ACounsellorOfAnotherTenantHoldsTheAccount() throws Exception {
    seed(Holder.COUNSELLOR_OF_ANOTHER_TENANT);
    var counsellor = counsellorWithoutAccount();
    when(matrixUsers.createUserIdWithoutReactivation(anyString(), any(), anyString()))
        .thenThrow(new MatrixCreateUserException("User ID already taken"));
    when(matrixUsers.findUserId(anyString())).thenReturn(ACCOUNT);
    when(matrixUsers.updateUserDisplayName(anyString(), anyString())).thenReturn(true);

    assertThatThrownBy(() -> chatIdentityRepair.provisionMissingChatIdentity(counsellor.getId()))
        .isInstanceOf(ConflictException.class);

    verify(matrixUsers, never()).updateUserDisplayName(anyString(), anyString());
  }

  private void seed(Holder holder) {
    switch (holder) {
      case DELETED_ADVICE_SEEKER -> adviceSeekerWithTheAccount(OWN_TENANT, LocalDateTime.now());
      case ADVICE_SEEKER_OF_ANOTHER_TENANT -> adviceSeekerWithTheAccount(OTHER_TENANT, null);
      case DELETED_ADVICE_SEEKER_OF_ANOTHER_TENANT ->
          adviceSeekerWithTheAccount(OTHER_TENANT, LocalDateTime.now());
      case COUNSELLOR_OF_ANOTHER_TENANT -> {
        var counsellor = fixtures.consultant(OTHER_TENANT);
        counsellor.setMatrixUserId(ACCOUNT);
        Tenants.in(OTHER_TENANT, () -> consultantRepository.save(counsellor));
      }
    }
  }

  private void adviceSeekerWithTheAccount(long tenantId, LocalDateTime deleteDate) {
    var adviceSeeker = fixtures.adviceSeeker(tenantId);
    adviceSeeker.setMatrixUserId(ACCOUNT);
    adviceSeeker.setDeleteDate(deleteDate);
    Tenants.in(tenantId, () -> userRepository.save(adviceSeeker));
  }

  private Consultant counsellorWithoutAccount() {
    var counsellor = fixtures.consultant(OWN_TENANT);
    counsellor.setMatrixUserId(null);
    return consultantRepository.save(counsellor);
  }

  private static Session enquiryOf(User adviceSeeker) {
    var enquiry = new Session();
    enquiry.setId(1L);
    enquiry.setAgencyId(7L);
    enquiry.setStatus(SessionStatus.NEW);
    enquiry.setUser(adviceSeeker);
    return enquiry;
  }

  private void assertThatTheAccountStaysUntouched() {
    verify(gateway, never()).updateUserDisplayName(anyString(), anyString());
  }

  private AssignEnquiryFacade assignment() {
    return new AssignEnquiryFacade(
        mock(SessionService.class),
        PermittingDpaOwnerFixture.policy(),
        gateway,
        mock(SessionToConsultantVerifier.class),
        mock(EmailNotificationFacade.class),
        consultantRepository,
        userRepository,
        userHelper,
        new UsernameTranscoder(),
        names,
        mock(AgencyMatrixCredentialClient.class),
        mock(AgencyEnquiryRoomRetirements.class),
        mock(EventNotificationService.class),
        mock(AnonymousEnquiryDepartmentResolver.class),
        mock(SessionSupervisorFacade.class),
        mock(TeamDiscussionFacade.class),
        mock(InquiryAcceptanceNoticeStore.class),
        mock(InquiryAcceptanceNoticeDelivery.class),
        mock(TopicDuplicateService.class),
        mock(Messaging.class),
        mock(TeamSessionReadOnlyService.class));
  }
}
