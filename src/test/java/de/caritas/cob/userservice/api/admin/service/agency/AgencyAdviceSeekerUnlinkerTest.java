package de.caritas.cob.userservice.api.admin.service.agency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.agency.AgencyAdviceSeekerUnlinker.Gone;
import de.caritas.cob.userservice.api.admin.service.agency.AgencyAdviceSeekerUnlinker.Kept;
import de.caritas.cob.userservice.api.admin.service.agency.AgencyAdviceSeekerUnlinker.OnlyHere;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserAgencyRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

@ExtendWith(MockitoExtension.class)
class AgencyAdviceSeekerUnlinkerTest {

  private static final Long AGENCY = 7L;
  private static final Long CENTRE_TENANT = 7L;
  private static final CentreOwner OWNER = new CentreOwner(CENTRE_TENANT, true);
  private static final CentreOwner UNCONFIRMED = new CentreOwner(CENTRE_TENANT, false);
  private static final String USER = "asker";
  private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 24, 10, 0);

  @Mock private UserRepository userRepository;
  @Mock private SessionRepository sessionRepository;
  @Mock private UserAgencyRepository userAgencyRepository;
  @Mock private PlatformTransactionManager transactionManager;

  private AgencyAdviceSeekerUnlinker unlinker;

  @BeforeEach
  void setUp() {
    unlinker =
        new AgencyAdviceSeekerUnlinker(
            userRepository, sessionRepository, userAgencyRepository, transactionManager);
    when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
  }

  @Test
  void unlink_Should_takeSessionsAndMembershipHere_underTheRowLock_When_linkedElsewhere() {
    when(userRepository.findByUserIdForUpdate(USER)).thenReturn(Optional.of(registeredHere()));
    when(sessionRepository.hasActiveSessionOutsideAgency(USER, AGENCY)).thenReturn(false);
    when(userAgencyRepository.hasMembershipOutsideAgency(USER, AGENCY)).thenReturn(true);
    when(sessionRepository.markSessionsOfUserInAgencyForDeletion(USER, AGENCY, NOW)).thenReturn(2);

    var outcome = unlinker.unlink(USER, AGENCY, OWNER, NOW);

    assertThat(outcome).isEqualTo(new Kept(2));
    var order =
        inOrder(transactionManager, userRepository, sessionRepository, userAgencyRepository);
    order.verify(transactionManager).getTransaction(any());
    order.verify(userRepository).findByUserIdForUpdate(USER);
    order.verify(sessionRepository).markSessionsOfUserInAgencyForDeletion(USER, AGENCY, NOW);
    order.verify(userAgencyRepository).deleteMembershipsOfUserInAgency(USER, AGENCY);
    order.verify(transactionManager).commit(any());
  }

  @Test
  void unlink_Should_takeNothing_When_theAdviceSeekerBelongsOnlyHere() {
    when(userRepository.findByUserIdForUpdate(USER)).thenReturn(Optional.of(registeredHere()));
    when(sessionRepository.hasActiveSessionOutsideAgency(USER, AGENCY)).thenReturn(false);
    when(userAgencyRepository.hasMembershipOutsideAgency(USER, AGENCY)).thenReturn(false);

    var outcome = unlinker.unlink(USER, AGENCY, OWNER, NOW);

    // Their link here is what lets the next call find them if marking the account fails.
    assertThat(outcome).isInstanceOf(OnlyHere.class);
    verify(sessionRepository, never()).markSessionsOfUserInAgencyForDeletion(any(), any(), any());
    verify(userAgencyRepository, never()).deleteMembershipsOfUserInAgency(any(), any());
  }

  @Test
  void unlink_Should_doNothing_When_theAdviceSeekerIsAlreadyMarked() {
    var marked = new User();
    marked.setDeleteDate(NOW.minusDays(1));
    when(userRepository.findByUserIdForUpdate(USER)).thenReturn(Optional.of(marked));

    assertThat(unlinker.unlink(USER, AGENCY, OWNER, NOW)).isInstanceOf(Gone.class);
    verify(sessionRepository, never()).markSessionsOfUserInAgencyForDeletion(any(), any(), any());
  }

  @Test
  void unlink_Should_doNothing_When_theAdviceSeekerIsGone() {
    when(userRepository.findByUserIdForUpdate(USER)).thenReturn(Optional.empty());

    assertThat(unlinker.unlink(USER, AGENCY, OWNER, NOW)).isInstanceOf(Gone.class);
    verify(userAgencyRepository, never()).deleteMembershipsOfUserInAgency(any(), any());
  }

  @Test
  void unlink_Should_compareNothing_When_thereAreNoSeveralTenants() {
    var registered = new User();
    registered.setTenantId(8L);
    when(userRepository.findByUserIdForUpdate(USER)).thenReturn(Optional.of(registered));

    assertThat(unlinker.unlink(USER, AGENCY, new CentreOwner(null, false), NOW))
        .isInstanceOf(OnlyHere.class);
  }

  /** Accounts without a Träger belong to the first one. */
  @Test
  void unlink_Should_countALegacyAccountToTheFirstTenant() {
    when(userRepository.findByUserIdForUpdate(USER)).thenReturn(Optional.of(new User()));

    assertThat(unlinker.unlink(USER, AGENCY, new CentreOwner(1L, true), NOW))
        .isInstanceOf(OnlyHere.class);
    assertThat(unlinker.unlink(USER, AGENCY, OWNER, NOW)).isInstanceOf(Kept.class);
  }

  @Test
  void unlink_Should_keepTheAccount_When_registeredWithAnotherTenant() {
    // ORISO-Frontend#3066: only the conversation here is this Träger's, the account is not.
    var registeredElsewhere = new User();
    registeredElsewhere.setTenantId(8L);
    when(userRepository.findByUserIdForUpdate(USER)).thenReturn(Optional.of(registeredElsewhere));
    when(sessionRepository.markSessionsOfUserInAgencyForDeletion(USER, AGENCY, NOW)).thenReturn(1);

    TenantContext.setCurrentTenant(7L);
    try {
      assertThat(unlinker.unlink(USER, AGENCY, OWNER, NOW)).isEqualTo(new Kept(1));
      assertThat(TenantContext.getCurrentTenant()).isEqualTo(7L);
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void unlink_Should_lookForOtherConversationsInEveryTenant() {
    var registeredHere = new User();
    registeredHere.setTenantId(7L);
    when(userRepository.findByUserIdForUpdate(USER)).thenReturn(Optional.of(registeredHere));
    var tenantOfTheQuestion = new java.util.concurrent.atomic.AtomicReference<Long>();
    when(sessionRepository.hasActiveSessionOutsideAgency(USER, AGENCY))
        .thenAnswer(
            call -> {
              tenantOfTheQuestion.set(TenantContext.getCurrentTenant());
              return true;
            });

    TenantContext.setCurrentTenant(7L);
    try {
      assertThat(unlinker.unlink(USER, AGENCY, OWNER, NOW)).isInstanceOf(Kept.class);
    } finally {
      TenantContext.clear();
    }
    assertThat(tenantOfTheQuestion.get()).isEqualTo(TenantContext.TECHNICAL_TENANT_ID);
  }

  /** ORISO-Frontend#3066: no conversation and no membership elsewhere, only the group chat. */
  @Test
  void unlink_Should_keepTheAccount_When_onlyAGroupChatElsewhereIsLeft() {
    when(userRepository.findByUserIdForUpdate(USER)).thenReturn(Optional.of(registeredHere()));
    when(sessionRepository.hasActiveSessionOutsideAgency(USER, AGENCY)).thenReturn(false);
    when(userAgencyRepository.hasMembershipOutsideAgency(USER, AGENCY)).thenReturn(false);
    var tenantOfTheQuestion = new java.util.concurrent.atomic.AtomicReference<Long>();
    when(userRepository.isInGroupChatOutsideAgency(USER, AGENCY))
        .thenAnswer(
            call -> {
              tenantOfTheQuestion.set(TenantContext.getCurrentTenant());
              return true;
            });
    when(sessionRepository.markSessionsOfUserInAgencyForDeletion(USER, AGENCY, NOW)).thenReturn(1);

    // Unconfirmed: only what is asked about other centres reaches beyond the caller's Träger.
    TenantContext.setCurrentTenant(CENTRE_TENANT);
    try {
      assertThat(unlinker.unlink(USER, AGENCY, UNCONFIRMED, NOW)).isEqualTo(new Kept(1));
    } finally {
      TenantContext.clear();
    }

    assertThat(tenantOfTheQuestion.get()).isEqualTo(TenantContext.TECHNICAL_TENANT_ID);
    verify(userAgencyRepository).deleteMembershipsOfUserInAgency(USER, AGENCY);
  }

  @Test
  void unlink_Should_keepTheAccountOfAnotherTenant_When_aPlatformAdminDeletesTheCentre() {
    var registeredElsewhere = new User();
    registeredElsewhere.setTenantId(8L);
    when(userRepository.findByUserIdForUpdate(USER)).thenReturn(Optional.of(registeredElsewhere));

    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
    try {
      assertThat(unlinker.unlink(USER, AGENCY, OWNER, NOW)).isInstanceOf(Kept.class);
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void unlink_Should_takeOnlyWithinTheCallersTenant_When_theCentreIsUnconfirmed() {
    var tenants = new java.util.HashMap<String, Long>();
    when(userRepository.findByUserIdForUpdate(USER))
        .thenAnswer(
            call -> {
              tenants.put("account", TenantContext.getCurrentTenant());
              return Optional.of(registeredHere());
            });
    when(sessionRepository.hasActiveSessionOutsideAgency(USER, AGENCY))
        .thenAnswer(
            call -> {
              tenants.put("elsewhere", TenantContext.getCurrentTenant());
              return true;
            });
    when(sessionRepository.markSessionsOfUserInAgencyForDeletion(USER, AGENCY, NOW))
        .thenAnswer(
            call -> {
              tenants.put("sessions", TenantContext.getCurrentTenant());
              return 1;
            });

    TenantContext.setCurrentTenant(CENTRE_TENANT);
    try {
      assertThat(unlinker.unlink(USER, AGENCY, UNCONFIRMED, NOW)).isEqualTo(new Kept(1));
    } finally {
      TenantContext.clear();
    }
    assertThat(tenants)
        .containsEntry("account", CENTRE_TENANT)
        .containsEntry("sessions", CENTRE_TENANT)
        .containsEntry("elsewhere", TenantContext.TECHNICAL_TENANT_ID);
    verify(userAgencyRepository).deleteMembershipsOfUserInAgency(USER, AGENCY);
  }

  @Test
  void unlink_Should_keepAccountAndMembership_When_anotherTenantCounselsAtTheUnconfirmedCentre() {
    when(userRepository.findByUserIdForUpdate(USER)).thenReturn(Optional.of(registeredHere()));
    var tenantOfTheQuestion = new java.util.concurrent.atomic.AtomicReference<Long>();
    when(sessionRepository.hasActiveSessionInAgencyOfAnotherTenant(USER, AGENCY, CENTRE_TENANT))
        .thenAnswer(
            call -> {
              tenantOfTheQuestion.set(TenantContext.getCurrentTenant());
              return true;
            });

    TenantContext.setCurrentTenant(CENTRE_TENANT);
    try {
      assertThat(unlinker.unlink(USER, AGENCY, UNCONFIRMED, NOW)).isEqualTo(new Kept(0));
    } finally {
      TenantContext.clear();
    }

    assertThat(tenantOfTheQuestion.get()).isEqualTo(TenantContext.TECHNICAL_TENANT_ID);
    verify(userAgencyRepository, never()).deleteMembershipsOfUserInAgency(any(), any());
  }

  private static User registeredHere() {
    var user = new User();
    user.setTenantId(CENTRE_TENANT);
    return user;
  }
}
