package de.caritas.cob.userservice.api.service.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.config.observability.DpaSignedNoticeMetrics;
import de.caritas.cob.userservice.api.exception.SmtpSendException;
import de.caritas.cob.userservice.api.exception.SmtpSendException.Category;
import de.caritas.cob.userservice.api.exception.SmtpSendException.DeliveryDisposition;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.model.AccountInvite;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.model.DpaSignedNotice;
import de.caritas.cob.userservice.api.model.DpaSignedNotice.NoticeRole;
import de.caritas.cob.userservice.api.port.out.AccountInviteRepository;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.DpaSignedNoticeRepository;
import de.caritas.cob.userservice.api.port.out.IdentityLocaleLookup;
import de.caritas.cob.userservice.api.port.out.InviteEmailTemplateRepository;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteTargetRole;
import de.caritas.cob.userservice.api.service.accountinvite.InviteEmailTemplateKind;
import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteMailDispatchService;
import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteMailOrigin;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.DpaSignatureDTO;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * DPA_SIGNED_NOTICE recipient resolution, exactly-once behaviour and the untrusted-hint contract
 * (ORISO-UserService#1005).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DpaSignedNoticeServiceTest {

  private static final Long TENANT_ID = 42L;
  private static final String DPA_VERSION = "2026-07-01T12:00:00";

  @Mock private TenantDpaSignatureReadClient signatureReadClient;
  @Mock private DpaSignedNoticeRepository noticeRepository;
  @Mock private AdminRepository adminRepository;
  @Mock private AccountInviteRepository accountInviteRepository;
  @Mock private IdentityLocaleLookup identityLocaleLookup;

  @Mock
  private org.springframework.beans.factory.ObjectProvider<IdentityLocaleLookup>
      localeLookupProvider;

  @Mock private InviteEmailTemplateRepository templateRepository;
  @Mock private InviteMailDispatchService inviteMailDispatchService;
  @Mock private TenantService tenantService;
  @Mock private PlatformTransactionManager transactionManager;

  // real metrics over an in-memory registry: the counters are part of what #1341 delivers, so the
  // tests assert them instead of a mock's interactions
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final DpaSignedNoticeMetrics metrics = new DpaSignedNoticeMetrics(meterRegistry);

  private DpaSignedNoticeService service;

  @BeforeEach
  void setUp() {
    TransactionStatus transactionStatus = new SimpleTransactionStatus();
    when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
    var nextNoticeId = new AtomicLong(1);
    when(noticeRepository.save(any(DpaSignedNotice.class)))
        .thenAnswer(
            invocation -> {
              DpaSignedNotice notice = invocation.getArgument(0);
              if (notice.getId() == null) notice.setId(nextNoticeId.getAndIncrement());
              return notice;
            });
    when(noticeRepository.lockAdminPreparation(anyLong(), any()))
        .thenReturn(Optional.of(new DpaSignedNotice()));
    when(templateRepository.findByKindAndActiveTrueAndTenantIdIsNullOrderByCreateDateDesc(
            InviteEmailTemplateKind.DPA_SIGNED_NOTICE))
        .thenReturn(List.of());
    when(identityLocaleLookup.findLocaleById(anyString())).thenReturn(Optional.empty());
    when(tenantService.getRestrictedTenantData(anyLong()))
        .thenReturn(new RestrictedTenantDTO().name("Träger Nord e.V."));
    service =
        new DpaSignedNoticeService(
            signatureReadClient,
            noticeRepository,
            adminRepository,
            accountInviteRepository,
            identityLocaleLookup,
            templateRepository,
            inviteMailDispatchService,
            tenantService,
            transactionManager,
            metrics,
            new AdminPanelUrl("https://admin.example.org"),
            Clock.systemUTC());
    // the endpoint dispatches asynchronously; run it inline so these tests keep asserting the
    // work itself rather than the hand-off
    service.useExecutor(Runnable::run);
  }

  private static Admin forwardingAdmin() {
    return Admin.builder()
        .id("kc-admin-1")
        .username("toni")
        .firstName("Toni")
        .lastName("Tenantadmin")
        .email("toni@example.org")
        .build();
  }

  private static DpaSignatureDTO forwardedSignature(String forwardedByUserId) {
    return new DpaSignatureDTO()
        .tenantId(TENANT_ID)
        .status("SIGNED")
        .source("FORWARDED_EXTERNAL")
        .dpaVersion(DPA_VERSION)
        .signedAt("2026-08-14T09:15:00")
        .signerName("Erika Mustermann")
        .signerPosition("Geschäftsführerin")
        .forwardedByUserId(forwardedByUserId);
  }

  private void givenSignatures(DpaSignatureDTO... signatures) {
    when(signatureReadClient.readSignatures(TENANT_ID)).thenReturn(List.of(signatures));
  }

  @Test
  void onSignatureHint_runsTheDispatchInTheHintedTenantContextAndClearsItAfterwards() {
    // The dispatch runs on a pooled daemon thread that starts with no TenantContext. TenantAspect
    // calls filter.validate() with the current tenant before every repository call, so without an
    // established context the forwarding admin is filtered away and the notice is silently lost.
    givenSignatures(forwardedSignature("kc-admin-1"));
    var tenantSeenByTheRepository = new AtomicReference<Long>();
    when(adminRepository.findById("kc-admin-1"))
        .thenAnswer(
            invocation -> {
              tenantSeenByTheRepository.set(TenantContext.getCurrentTenant());
              return Optional.of(forwardingAdmin());
            });

    service.onSignatureHint(TENANT_ID);

    assertEquals(TENANT_ID, tenantSeenByTheRepository.get());
    // the pool reuses the thread, so the context must not survive the task
    assertFalse(TenantContext.contextIsSet());
  }

  @Test
  void onSignatureHint_sendsToTheForwardingAdminsAccountEmailAndLanguage() {
    // given a forward created by a logged-in admin
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    when(identityLocaleLookup.findLocaleById("kc-admin-1")).thenReturn(Optional.of("en"));

    // when
    service.onSignatureHint(TENANT_ID);

    // then
    var subject = ArgumentCaptor.forClass(String.class);
    var body = ArgumentCaptor.forClass(String.class);
    verify(inviteMailDispatchService)
        .send(
            eq("toni@example.org"),
            subject.capture(),
            body.capture(),
            // no primary action: the layout would render a CTA button on top of the {{adminUrl}}
            // the body already carries, and the preview passes null for this kind — a delivered
            // button the operator never saw in the preview is the drift this asserts against
            isNull(),
            eq(TENANT_ID),
            eq("en"),
            any());
    // the account language wins
    assertTrue(subject.getValue().contains("Contract documents confirmed"));
    // tenant, version, timestamp and signer as recorded
    assertTrue(body.getValue().contains("Träger Nord e.V."));
    // version 12:00 UTC and signedAt 09:15 UTC are shown in German summer time, as in the Admin
    assertTrue(body.getValue().contains("2026-07-01 14:00"));
    assertTrue(body.getValue().contains("2026-08-14 11:15"));
    assertTrue(body.getValue().contains("Erika Mustermann"));
    assertTrue(body.getValue().contains("Geschäftsführerin"));
    // the Admin link is not lost by dropping the primary action — it lives inline in the prose
    assertTrue(body.getValue().contains("https://admin.example.org/admin"));
    // no raw sign token can leak into the mail — the signature carries none
    assertTrue(!body.getValue().contains("/dpa-sign/"));
  }

  /** Frank, 2026-09-23: "Vertragsunterlagen", never "AVV" or "Auftragsverarbeitungsvertrag". */
  @Test
  void onSignatureHint_saysVertragsunterlagen_inTheGermanSubjectAndBody() {
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));

    service.onSignatureHint(TENANT_ID);

    var subject = ArgumentCaptor.forClass(String.class);
    var body = ArgumentCaptor.forClass(String.class);
    verify(inviteMailDispatchService)
        .send(
            eq("toni@example.org"),
            subject.capture(),
            body.capture(),
            isNull(),
            eq(TENANT_ID),
            eq("de"),
            any());
    assertThat(subject.getValue()).isEqualTo("Vertragsunterlagen bestätigt – Träger Nord e.V.");
    assertThat(body.getValue())
        .contains("die Vertragsunterlagen für Träger Nord e.V. wurden bestätigt.")
        .doesNotContain("AVV")
        .doesNotContain("Auftragsverarbeitungsvertrag");
  }

  /** The English default follows: "contract documents", not "data processing agreement". */
  @Test
  void defaultCopy_saysContractDocuments_inEnglish() {
    assertThat(DpaSignedNoticeService.defaultSubject("en"))
        .isEqualTo("Contract documents confirmed – {{tenantName}}");
    assertThat(DpaSignedNoticeService.defaultBody("en"))
        .contains("the contract documents for {{tenantName}} have been confirmed.")
        .doesNotContainIgnoringCase("data processing agreement");
  }

  /** Measured on dev 2026-09-23: signed at 00:45 German time, mailed as "22.09.2026 22:45 Uhr". */
  @Test
  void onSignatureHint_rendersTheSummerSignatureTimeInGermanLocalTime() {
    assertThat(germanNoticeBodyForSignedAt("2026-09-22T22:45:00"))
        .contains("Bestätigt am: 23.09.2026 00:45 Uhr");
  }

  /** Staging 25.09.: published 09:55 German time, mailed as "07:55 Uhr" (#1064). */
  @Test
  void onSignatureHint_rendersTheContractVersionInGermanLocalTime() {
    assertThat(germanNoticeBodyForSignedAt("2026-09-25T09:14:00"))
        .contains("Vertragsversion: 01.07.2026 14:00 Uhr");
  }

  @Test
  void onSignatureHint_rendersTheWinterSignatureTimeInGermanLocalTime() {
    assertThat(germanNoticeBodyForSignedAt("2027-01-15T22:45:00"))
        .contains("Bestätigt am: 15.01.2027 23:45 Uhr");
  }

  private String germanNoticeBodyForSignedAt(String utcSignedAt) {
    givenSignatures(forwardedSignature("kc-admin-1").signedAt(utcSignedAt));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));

    service.onSignatureHint(TENANT_ID);

    var body = ArgumentCaptor.forClass(String.class);
    verify(inviteMailDispatchService)
        .send(
            eq("toni@example.org"),
            any(),
            body.capture(),
            isNull(),
            eq(TENANT_ID),
            eq("de"),
            eq(
                InviteMailOrigin.of(
                    TENANT_ID, TenantSystemEmailDelivery.Purpose.DPA_SIGNED_NOTICE)));
    return body.getValue();
  }

  @Test
  void onSignatureHint_fallsBackToTheOnboardingContact_When_theForwardHadNoAccount() {
    // given a pre-account wizard forward (no forwardedByUserId)
    givenSignatures(forwardedSignature(null));
    when(accountInviteRepository
            .findFirstByTenantIdAndTargetRoleAndDpaForwardedAtIsNotNullOrderByDpaForwardedAtDesc(
                TENANT_ID, AccountInviteTargetRole.TENANT_ADMIN))
        .thenReturn(
            Optional.of(
                AccountInvite.builder().recipientEmail("wizard.admin@example.org").build()));

    // when
    service.onSignatureHint(TENANT_ID);

    // then: the onboarding contact address, default language
    verify(inviteMailDispatchService)
        .send(eq("wizard.admin@example.org"), any(), any(), any(), eq(TENANT_ID), eq("de"), any());
    verify(adminRepository, never()).findById(anyString());
  }

  /**
   * Signed before the onboarding admin registered: tenant only reserved, platform sends (#1724).
   */
  @Test
  void onSignatureHint_sendsThroughThePlatform_When_theOnboardingTenantIsOnlyReserved() {
    givenSignatures(forwardedSignature(null));
    when(accountInviteRepository
            .findFirstByTenantIdAndTargetRoleAndDpaForwardedAtIsNotNullOrderByDpaForwardedAtDesc(
                TENANT_ID, AccountInviteTargetRole.TENANT_ADMIN))
        .thenReturn(
            Optional.of(
                AccountInvite.builder()
                    .recipientEmail("wizard.admin@example.org")
                    .status(AccountInviteStatus.EMAIL_SENT)
                    .build()));

    service.onSignatureHint(TENANT_ID);

    verify(inviteMailDispatchService)
        .send(
            eq("wizard.admin@example.org"),
            any(),
            any(),
            any(),
            eq(TENANT_ID),
            eq("de"),
            eq(InviteMailOrigin.platform(TenantSystemEmailDelivery.Purpose.DPA_SIGNED_NOTICE)));
  }

  /** Once the onboarding admin registered, the tenant exists and its own mail routing applies. */
  @Test
  void onSignatureHint_keepsTenantRouting_When_theOnboardingInviteWasAccepted() {
    givenSignatures(forwardedSignature(null));
    when(accountInviteRepository
            .findFirstByTenantIdAndTargetRoleAndDpaForwardedAtIsNotNullOrderByDpaForwardedAtDesc(
                TENANT_ID, AccountInviteTargetRole.TENANT_ADMIN))
        .thenReturn(
            Optional.of(
                AccountInvite.builder()
                    .recipientEmail("wizard.admin@example.org")
                    .status(AccountInviteStatus.ACCEPTED)
                    .build()));

    service.onSignatureHint(TENANT_ID);

    verify(inviteMailDispatchService)
        .send(
            eq("wizard.admin@example.org"),
            any(),
            any(),
            any(),
            eq(TENANT_ID),
            eq("de"),
            eq(
                InviteMailOrigin.of(
                    TENANT_ID, TenantSystemEmailDelivery.Purpose.DPA_SIGNED_NOTICE)));
  }

  @Test
  void onSignatureHint_keepsTheAdminClaimPending_When_renderingFailsBeforeHandoff() {
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    when(templateRepository.findByKindAndActiveTrueAndTenantIdIsNullOrderByCreateDateDesc(
            InviteEmailTemplateKind.DPA_SIGNED_NOTICE))
        .thenThrow(new IllegalStateException("template store unavailable"));

    service.onSignatureHint(TENANT_ID);

    var captured = ArgumentCaptor.forClass(DpaSignedNotice.class);
    verify(noticeRepository).save(captured.capture());
    assertThat(captured.getValue().getAdminNextAttemptAt()).isNotNull();
    assertThat(captured.getValue().getAdminRecoverySignatureAt()).isEqualTo("2026-08-14T09:15:00");
    verify(noticeRepository, never()).lockAdminPreparation(anyLong(), any());
    verify(noticeRepository, never()).delete(any(DpaSignedNotice.class));
    verify(inviteMailDispatchService, never())
        .send(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void onSignatureHint_keepsSignaturesApart_When_theProviderOmitsTheDpaVersion() {
    // pre-dev's provider contract has no dpaVersion on the signature shape, so it is absent for
    // every signature today; keying on "unknown" would collapse them all onto one ledger row and
    // silently treat later signatures as duplicates
    var signature = forwardedSignature("kc-admin-1").dpaVersion(null);
    when(signatureReadClient.readSignatures(TENANT_ID)).thenReturn(List.of(signature));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));

    service.onSignatureHint(TENANT_ID);

    // one signature only proves the key is not the literal "unknown"; a fallback that derived a
    // single fixed key for EVERY signature would pass that. Two signatures with different
    // timestamps must claim two different ledger keys.
    var second = forwardedSignature("kc-admin-1").dpaVersion(null).signedAt("2026-09-02T11:00:00");
    when(signatureReadClient.readSignatures(TENANT_ID)).thenReturn(List.of(second));
    service.onSignatureHint(TENANT_ID);

    var captor = ArgumentCaptor.forClass(DpaSignedNotice.class);
    verify(noticeRepository, org.mockito.Mockito.atLeastOnce()).save(captor.capture());
    var keys =
        captor.getAllValues().stream().map(DpaSignedNotice::getDpaVersion).distinct().toList();
    assertFalse(keys.contains("unknown"));
    assertEquals(2, keys.size(), "each signature must claim its own ledger key");
  }

  @Test
  void onSignatureHint_keepsTheClaim_When_theMailWasSentButSentAtCouldNotBeRecorded() {
    // the compensation window: releasing the claim AFTER a successful handoff would let a later
    // hint mail the same administrator a second notice about the same signature, and for a
    // message about a signed contract a duplicate is worse than a missing timestamp
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    when(noticeRepository.save(any(DpaSignedNotice.class)))
        .thenAnswer(
            invocation -> {
              DpaSignedNotice notice = invocation.getArgument(0);
              notice.setId(1L);
              return notice;
            }) // the claim
        .thenThrow(new IllegalStateException("connection lost")); // recording sent_at

    service.onSignatureHint(TENANT_ID);

    verify(inviteMailDispatchService).send(any(), any(), any(), any(), any(), any(), any());
    verify(noticeRepository, never()).delete(any(DpaSignedNotice.class));
  }

  @Test
  void onSignatureHint_sendsNothing_When_theTenantSelfSigned() {
    // given only an in-app/onboarding signature — no forwarded row at all
    givenSignatures(new DpaSignatureDTO().tenantId(TENANT_ID).status("SIGNED").source("OWNER"));

    service.onSignatureHint(TENANT_ID);

    verify(inviteMailDispatchService, never())
        .send(any(), any(), any(), any(), any(), any(), any());
    verify(noticeRepository, never()).save(any());
    // the notice chain must only ever stamp verified FORWARDED_EXTERNAL signatures - the
    // self-sign path stamps its own invite at registration
    verify(accountInviteRepository, never()).markDpaSigned(any(), any(), any());
  }

  @Test
  void onSignatureHint_sendsNothing_When_theForwardedLinkIsStillPending() {
    givenSignatures(
        new DpaSignatureDTO().tenantId(TENANT_ID).status("PENDING").source("FORWARDED_EXTERNAL"));

    service.onSignatureHint(TENANT_ID);

    verify(inviteMailDispatchService, never())
        .send(any(), any(), any(), any(), any(), any(), any());
    // a pending forward is NOT a signature: a reordering that stamps before the SIGNED filter
    // would mark unsigned DPAs as signed on the Admin board
    verify(accountInviteRepository, never()).markDpaSigned(any(), any(), any());
  }

  @Test
  void onSignatureHint_sendsNothing_When_theUpstreamReadIsEmpty() {
    // a spoofed hint for a tenant with nothing signed must stay silent
    when(signatureReadClient.readSignatures(TENANT_ID)).thenReturn(List.of());

    service.onSignatureHint(TENANT_ID);

    verify(inviteMailDispatchService, never())
        .send(any(), any(), any(), any(), any(), any(), any());
    verify(accountInviteRepository, never()).markDpaSigned(any(), any(), any());
  }

  @Test
  void onSignatureHint_sendsOnlyOnce_When_theLedgerRowWasAlreadyClaimed() {
    // given a concurrent/duplicate hint losing the unique constraint
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    when(noticeRepository.save(any(DpaSignedNotice.class)))
        .thenThrow(new DataIntegrityViolationException("duplicate"));

    service.onSignatureHint(TENANT_ID);

    verify(inviteMailDispatchService, never())
        .send(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void onSignatureHint_releasesTheClaimOnPurpose_When_theSmtpOutcomeIsUncertain() {
    // #1341: an uncertain outcome means the mail MAY already be out. We still release the claim, so
    // a later hint can send the notice again — "better twice than never" (Frank, 2026-10-02). If
    // this assertion is ever inverted to "keeps the claim", the rule in the DpaSignedNoticeService
    // javadoc and in the DeliveryDisposition contract must be rewritten in the same change.
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    when(inviteMailDispatchService.send(any(), any(), any(), any(), any(), any(), any()))
        .thenThrow(new SmtpSendException("relay timed out"));

    service.onSignatureHint(TENANT_ID);

    verify(noticeRepository).delete(any(DpaSignedNotice.class));
    assertEquals(1.0, releasedCount("delivery_uncertain"));
    assertEquals(0.0, releasedCount("confirmed_not_sent"));
  }

  @Test
  void onSignatureHint_releasesTheClaim_When_theMailWasConfirmedNotSent() {
    // the harmless half of the same code path: nothing left the building, so a retry cannot
    // duplicate anything. It must be counted apart from the uncertain case.
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    when(inviteMailDispatchService.send(any(), any(), any(), any(), any(), any(), any()))
        .thenThrow(
            new SmtpSendException(Category.SMTP_CREDENTIALS_MISSING, "no credentials for tenant"));

    service.onSignatureHint(TENANT_ID);

    verify(noticeRepository).delete(any(DpaSignedNotice.class));
    assertEquals(1.0, releasedCount("confirmed_not_sent"));
    assertEquals(0.0, releasedCount("delivery_uncertain"));
  }

  @ParameterizedTest
  @EnumSource(DeliveryDisposition.class)
  void onSignatureHint_releasesTheClaimForEveryDisposition_AndCountsItUnderItsOwnTag(
      DeliveryDisposition disposition) {
    // Guard for a future third disposition: whoever adds one has to come here and state what it
    // does to the claim, instead of silently inheriting "release".
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    when(inviteMailDispatchService.send(any(), any(), any(), any(), any(), any(), any()))
        .thenThrow(
            new SmtpSendException(Category.SMTP_TRANSPORT_FAILED, disposition, "handover failed"));

    service.onSignatureHint(TENANT_ID);

    verify(noticeRepository).delete(any(DpaSignedNotice.class));
    assertEquals(1.0, counter("oriso.dpa_signed_notice.dispatch", "outcome", "released"));
    assertEquals(1.0, releasedCount(expectedTagFor(disposition)));
  }

  @Test
  void onSignatureHint_releasesAnUnmarkedAdminClaim_When_tenantLookupFailsBeforeHandoff() {
    // The owner supplied a version but no exact signing timestamp, so recovery cannot prove
    // which signature this ADMIN claim represents. An ordinary later hint can still retry it.
    givenSignatures(forwardedSignature("kc-admin-1").signedAt(null));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    when(tenantService.getRestrictedTenantData(anyLong()))
        .thenThrow(new IllegalStateException("tenant lookup down"));

    service.onSignatureHint(TENANT_ID);

    var released = ArgumentCaptor.forClass(DpaSignedNotice.class);
    verify(noticeRepository).delete(released.capture());
    assertThat(released.getValue().getAdminRecoverySignatureAt()).isNull();
    assertThat(released.getValue().getAdminNextAttemptAt()).isNull();
    verify(noticeRepository, never()).lockAdminPreparation(anyLong(), any());
    verify(inviteMailDispatchService, never())
        .send(any(), any(), any(), any(), any(), any(), any());
    assertEquals(1.0, releasedCount("confirmed_not_sent"));
  }

  @Test
  void onSignatureHint_releasesTheMarkedAdminClaim_When_dispatchThrowsAnUnexpectedFailure() {
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    when(inviteMailDispatchService.send(any(), any(), any(), any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("dispatch failed"));

    service.onSignatureHint(TENANT_ID);

    var released = ArgumentCaptor.forClass(DpaSignedNotice.class);
    var sequence = inOrder(noticeRepository, inviteMailDispatchService);
    sequence.verify(noticeRepository).lockAdminPreparation(anyLong(), any());
    sequence
        .verify(inviteMailDispatchService)
        .send(any(), any(), any(), any(), any(), any(), any());
    sequence.verify(noticeRepository).delete(released.capture());
    assertThat(released.getValue().getAdminRecoverySignatureAt()).isEqualTo("2026-08-14T09:15:00");
    assertThat(released.getValue().getAdminNextAttemptAt()).isNull();
    assertEquals(1.0, releasedCount("confirmed_not_sent"));
  }

  @Test
  void onSignatureHint_sendsASecondNotice_When_aLaterHintFollowsAnUncertainOutcome() {
    // the end-to-end shape of the accepted duplicate: first hint uncertain, claim released, second
    // hint sends again. Exactly one more notice, not a loop.
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    when(inviteMailDispatchService.send(any(), any(), any(), any(), any(), any(), any()))
        .thenThrow(new SmtpSendException("relay timed out"))
        .thenReturn(null);

    service.onSignatureHint(TENANT_ID);
    service.onSignatureHint(TENANT_ID);

    verify(inviteMailDispatchService, times(2))
        .send(any(), any(), any(), any(), any(), any(), any());
    verify(noticeRepository, times(1)).delete(any(DpaSignedNotice.class));
    assertEquals(1.0, releasedCount("delivery_uncertain"));
    assertEquals(1.0, counter("oriso.dpa_signed_notice.dispatch", "outcome", "sent"));
  }

  /** ORISO-Admin#1624: a claim without a signing time has no next attempt, yet it is being sent. */
  @Test
  void anUnmarkedClaimIsNotOfferedForResendWhileItsMailIsBeingSent() {
    givenSignatures(forwardedSignature("kc-admin-1").signedAt(null));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    var claimed = new AtomicReference<DpaSignedNotice>();
    when(noticeRepository.save(any(DpaSignedNotice.class)))
        .thenAnswer(
            invocation -> {
              DpaSignedNotice notice = invocation.getArgument(0);
              notice.setId(5L);
              if (notice.getNoticeRole() == NoticeRole.ADMIN) claimed.set(notice);
              return notice;
            });
    when(noticeRepository.findById(5L)).thenAnswer(invocation -> Optional.of(claimed.get()));
    var desk =
        new DpaConfirmationDesk(
            noticeRepository, service, mock(UserHelper.class), Clock.systemUTC());
    var refusedWhileSending = new AtomicBoolean();
    doAnswer(
            invocation -> {
              assertThrows(ConflictException.class, () -> desk.send(5L, null));
              refusedWhileSending.set(true);
              return null;
            })
        .when(inviteMailDispatchService)
        .send(eq("toni@example.org"), any(), any(), any(), any(), any(), any());

    service.onSignatureHint(TENANT_ID);

    assertTrue(refusedWhileSending.get());
  }

  @Test
  void onSignatureHint_keepsTheClaim_When_theMailWasHandedOver() {
    // the claim is the only thing stopping a second notice, so a successful send must never
    // release it
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));

    service.onSignatureHint(TENANT_ID);

    verify(noticeRepository, never()).delete(any(DpaSignedNotice.class));
    assertEquals(1.0, counter("oriso.dpa_signed_notice.dispatch", "outcome", "sent"));
    assertEquals(0.0, counter("oriso.dpa_signed_notice.dispatch", "outcome", "released"));
  }

  @Test
  void onSignatureHint_countsAStuckClaim_When_theReleaseItselfFails() {
    // worst case: the notice is dead for this signature and the counter is the only trace
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    when(inviteMailDispatchService.send(any(), any(), any(), any(), any(), any(), any()))
        .thenThrow(new SmtpSendException("relay timed out"));
    org.mockito.Mockito.doThrow(new IllegalStateException("db gone"))
        .when(noticeRepository)
        .delete(any(DpaSignedNotice.class));

    service.onSignatureHint(TENANT_ID);

    assertEquals(1.0, counter("oriso.dpa_signed_notice.dispatch", "outcome", "claim_stuck"));
    assertEquals(0.0, releasedCount("delivery_uncertain"));
  }

  private static String expectedTagFor(DeliveryDisposition disposition) {
    return switch (disposition) {
      case CONFIRMED_NOT_SENT -> "confirmed_not_sent";
      case DELIVERY_UNCERTAIN -> "delivery_uncertain";
    };
  }

  private double releasedCount(String disposition) {
    return counter("oriso.dpa_signed_notice.claim.released", "disposition", disposition);
  }

  private double counter(String name, String tagName, String tagValue) {
    var found = meterRegistry.find(name).tag(tagName, tagValue).counter();
    return found == null ? 0.0 : found.count();
  }

  @Test
  void onSignatureHint_sendsNothing_When_noRecipientCanBeResolved() {
    givenSignatures(forwardedSignature(null));
    when(accountInviteRepository
            .findFirstByTenantIdAndTargetRoleAndDpaForwardedAtIsNotNullOrderByDpaForwardedAtDesc(
                TENANT_ID, AccountInviteTargetRole.TENANT_ADMIN))
        .thenReturn(Optional.empty());

    service.onSignatureHint(TENANT_ID);

    verify(inviteMailDispatchService, never())
        .send(any(), any(), any(), any(), any(), any(), any());
    verify(noticeRepository, never()).save(any());
  }

  @Test
  void onSignatureHint_stillAnswers_When_theDispatchQueueIsFull() {
    // the 202 must hold by construction at the boundary: a saturated queue is shed, never raised
    service.useExecutor(
        task -> {
          throw new java.util.concurrent.RejectedExecutionException("queue full");
        });

    assertDoesNotThrow(() -> service.onSignatureHint(TENANT_ID));
    verify(signatureReadClient, never()).readSignatures(any());
  }

  @Test
  void onSignatureHint_stillAnswers_When_theExecutorIsShutDown() {
    // a shut-down executor throws IllegalStateException, NOT RejectedExecutionException — the
    // hole the same pattern had elsewhere in this codebase
    service.useExecutor(
        task -> {
          throw new IllegalStateException("executor shut down");
        });

    assertDoesNotThrow(() -> service.onSignatureHint(TENANT_ID));
  }

  @Test
  void onSignatureHint_stillAnswers_When_aCollaboratorThrows() {
    // e.g. NotAuthorizedException escaping the locale lookup: the boundary contains it, so the
    // endpoint keeps its documented 202 without every collaborator being individually defensive
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    when(identityLocaleLookup.findLocaleById(anyString()))
        .thenThrow(new IllegalStateException("token expired"));

    assertDoesNotThrow(() -> service.onSignatureHint(TENANT_ID));
  }

  @Test
  void onSignatureHint_ignoresANullTenant() {
    service.onSignatureHint(null);

    verify(signatureReadClient, never()).readSignatures(any());
  }

  @Test
  void onSignatureHint_recordsTheClaimWithTenantVersionAndRecipient() {
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));

    service.onSignatureHint(TENANT_ID);

    var captor = ArgumentCaptor.forClass(DpaSignedNotice.class);
    verify(noticeRepository, org.mockito.Mockito.atLeastOnce()).save(captor.capture());
    var claim = captor.getAllValues().get(0);
    assertEquals(TENANT_ID, claim.getTenantId());
    assertEquals(DPA_VERSION, claim.getDpaVersion());
    assertEquals("toni@example.org", claim.getRecipientEmail());
  }

  @Test
  void recoveryCanRunWhileThePublicHintExecutorRejectsWork() throws InterruptedException {
    service.useExecutor(
        command -> {
          throw new RejectedExecutionException("saturated hint executor");
        });
    var ran = new CountDownLatch(1);
    try {
      service.submitAdminRecovery(ran::countDown);
      assertThat(ran.await(2, TimeUnit.SECONDS)).isTrue();
    } finally {
      service.shutdownNoticeExecutor();
    }
  }

  @Test
  void recoveryDeliversTheRecordedSignatureEvenAfterALaterSignatureAppears() {
    var signature = forwardedSignature("kc-admin-1");
    var later = forwardedSignature("kc-admin-2").signedAt("2026-08-14T10:15:00");
    var pending = dueAdminNotice(signature);
    givenPending(pending);
    givenSignatures(later, signature);
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));

    service.retryPendingAdminNotices();

    verify(adminRepository, never()).findById("kc-admin-2");
    verify(noticeRepository).lockAdminPreparation(eq(pending.getId()), any());
    verify(inviteMailDispatchService)
        .send(eq("toni@example.org"), any(), any(), isNull(), eq(TENANT_ID), eq("de"), any());
    assertThat(pending.getSentAt()).isNotNull();
    assertThat(pending.getAdminNextAttemptAt()).isNull();
  }

  @Test
  void recoveryKeepsItsClaimPendingWhenTheExactSignatureIsUnavailable() {
    var signature = forwardedSignature("kc-admin-1");
    var pending = dueAdminNotice(signature);
    givenPending(pending);
    givenSignatures(signature.signedAt("2026-08-14T10:15:00"));

    service.retryPendingAdminNotices();

    verify(inviteMailDispatchService, never())
        .send(any(), any(), any(), any(), any(), any(), any());
    assertProofDeferred(pending);
    assertThat(pending.getSentAt()).isNull();
  }

  @Test
  void recoveryDoesNotDeliverToAnAddressThatNoLongerMatchesTheRecordedRecipient() {
    var signature = forwardedSignature("kc-admin-1");
    var pending = dueAdminNotice(signature);
    givenPending(pending);
    givenSignatures(signature);
    var currentAdmin = forwardingAdmin();
    currentAdmin.setEmail("changed@example.org");
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(currentAdmin));

    service.retryPendingAdminNotices();

    verify(inviteMailDispatchService, never())
        .send(any(), any(), any(), any(), any(), any(), any());
    assertProofDeferred(pending);
    assertEquals(
        0.0, counter("oriso.dpa_signed_notice.dispatch", "outcome", "parked_recipient_mismatch"));
  }

  @Test
  void recoveryParksALongMismatchedClaimForReconciliationInsteadOfRetryingForever() {
    // A changed address is not authority to readdress the receipt, and retrying every 15 minutes
    // forever only repeats upstream reads. After a day the claim leaves automatic recovery, unsent
    // and still holding the recorded recipient, until an operator reconciles it.
    var signature = forwardedSignature("kc-admin-1");
    var pending = dueAdminNotice(signature);
    pending.setCreateDate(LocalDateTime.now().minusHours(25));
    givenPending(pending);
    givenSignatures(signature);
    var currentAdmin = forwardingAdmin();
    currentAdmin.setEmail("changed@example.org");
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(currentAdmin));

    service.retryPendingAdminNotices();

    verify(inviteMailDispatchService, never())
        .send(any(), any(), any(), any(), any(), any(), any());
    var deadline = ArgumentCaptor.forClass(LocalDateTime.class);
    verify(noticeRepository)
        .reserveAdminPreparation(eq(pending.getId()), any(), deadline.capture());
    verify(noticeRepository).lockAdminPreparation(pending.getId(), deadline.getValue());
    verify(noticeRepository, never()).delete(any(DpaSignedNotice.class));
    assertThat(pending.getAdminNextAttemptAt()).isNull();
    assertThat(pending.getSentAt()).isNull();
    assertThat(pending.getRecipientEmail()).isEqualTo("toni@example.org");
    assertThat(pending.getAdminRecoverySignatureAt()).isEqualTo("2026-08-14T09:15:00");
    assertEquals(
        1.0, counter("oriso.dpa_signed_notice.dispatch", "outcome", "parked_recipient_mismatch"));
  }

  @Test
  void recoveryKeepsBackingOffALongPendingClaimWhoseRecipientIsOnlyUnavailable() {
    // An unresolvable recipient can be transient (directory outage, admin row being rebuilt);
    // only a positive mismatch with the recorded address parks the claim.
    var signature = forwardedSignature("kc-admin-1");
    var pending = dueAdminNotice(signature);
    pending.setCreateDate(LocalDateTime.now().minusHours(25));
    givenPending(pending);
    givenSignatures(signature);
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.empty());

    service.retryPendingAdminNotices();

    assertProofDeferred(pending);
    assertEquals(
        0.0, counter("oriso.dpa_signed_notice.dispatch", "outcome", "parked_recipient_mismatch"));
  }

  @Test
  void recoveryRetainsTheClaimWhenTheRecipientIsUnavailable() {
    var signature = forwardedSignature("kc-admin-1");
    var pending = dueAdminNotice(signature);
    givenPending(pending);
    givenSignatures(signature);
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.empty());

    service.retryPendingAdminNotices();

    verify(inviteMailDispatchService, never())
        .send(any(), any(), any(), any(), any(), any(), any());
    assertProofDeferred(pending);
  }

  private void assertProofDeferred(DpaSignedNotice pending) {
    var deadline = ArgumentCaptor.forClass(LocalDateTime.class);
    verify(noticeRepository)
        .reserveAdminPreparation(eq(pending.getId()), any(), deadline.capture());
    verify(noticeRepository).lockAdminPreparation(pending.getId(), deadline.getValue());
    verify(noticeRepository, never()).delete(any(DpaSignedNotice.class));
    assertThat(pending.getAdminNextAttemptAt()).isAfter(deadline.getValue().plusMinutes(10));
    assertThat(pending.getAdminRecoverySignatureAt()).isEqualTo("2026-08-14T09:15:00");
    assertThat(pending.getRecipientEmail()).isEqualTo("toni@example.org");
    assertThat(pending.getSentAt()).isNull();
  }

  @Test
  void recoveryDoesNotSendWhenAnotherWorkerHasAlreadyStartedHandoff() {
    var signature = forwardedSignature("kc-admin-1");
    var pending = dueAdminNotice(signature);
    givenPending(pending);
    givenSignatures(signature);
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    when(noticeRepository.lockAdminPreparation(eq(pending.getId()), any()))
        .thenReturn(Optional.empty());

    service.retryPendingAdminNotices();

    verify(inviteMailDispatchService, never())
        .send(any(), any(), any(), any(), any(), any(), any());
    verify(noticeRepository, never()).delete(any(DpaSignedNotice.class));
  }

  private DpaSignedNotice dueAdminNotice(DpaSignatureDTO signature) {
    return DpaSignedNotice.builder()
        .id(99L)
        .tenantId(TENANT_ID)
        .dpaVersion(DPA_VERSION)
        .recipientEmail("toni@example.org")
        .adminRecoverySignatureAt(signature.getSignedAt())
        .adminNextAttemptAt(LocalDateTime.parse("2026-08-15T00:00:00"))
        .createDate(LocalDateTime.now())
        .build();
  }

  private void givenPending(DpaSignedNotice pending) {
    when(noticeRepository.findDueAdminNoticeIds(any(), any())).thenReturn(List.of(pending.getId()));
    when(noticeRepository.reserveAdminPreparation(eq(pending.getId()), any(), any()))
        .thenAnswer(
            invocation -> {
              pending.setAdminNextAttemptAt(invocation.getArgument(2));
              return 1;
            });
    when(noticeRepository.lockAdminPreparation(eq(pending.getId()), any()))
        .thenReturn(Optional.of(pending));
    when(noticeRepository.findById(pending.getId())).thenReturn(Optional.of(pending));
  }

  // --- DPA signed write-back to the invite (ORISO-Admin#896, epic #725) ---

  @Test
  void onSignatureHint_writesTheSignatureTimestampBackToTheTenantAdminInvites() {
    // The Admin invite progress board proves its final "Vertrag unterschrieben" phase from the
    // invite's dpaSignedAt — the verified signature must reach the invite row, not only the mail.
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));

    service.onSignatureHint(TENANT_ID);

    verify(accountInviteRepository)
        .markDpaSigned(
            TENANT_ID,
            AccountInviteTargetRole.TENANT_ADMIN,
            java.time.LocalDateTime.parse("2026-08-14T09:15:00"));
  }

  @Test
  void onSignatureHint_duplicateNotice_stillWritesTheSignatureBackButSendsNoSecondMail() {
    // Repeated hints must stay idempotent end to end: the ledger dedupes the mail, and the
    // write-back only fills a still-null dpa_signed_at (guarded in the repository query), so a
    // duplicate can never regress the invite state — but it must also not skip the write-back,
    // because the first hint may have raced a deploy after claiming and before stamping.
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.of(forwardingAdmin()));
    when(noticeRepository.save(any(DpaSignedNotice.class)))
        .thenThrow(new DataIntegrityViolationException("duplicate"));

    service.onSignatureHint(TENANT_ID);

    verify(accountInviteRepository)
        .markDpaSigned(
            eq(TENANT_ID),
            eq(AccountInviteTargetRole.TENANT_ADMIN),
            any(java.time.LocalDateTime.class));
    verify(inviteMailDispatchService, never())
        .send(anyString(), anyString(), anyString(), any(), anyLong(), anyString(), any());
  }

  @Test
  void onSignatureHint_unresolvableRecipient_stillWritesTheSignatureBack() {
    // No resolvable notice recipient (admin gone, no forwarding invite) must not lose the
    // signature on the board: the write-back anchors on the verified signature alone.
    givenSignatures(forwardedSignature("kc-admin-1"));
    when(adminRepository.findById("kc-admin-1")).thenReturn(Optional.empty());
    when(accountInviteRepository
            .findFirstByTenantIdAndTargetRoleAndDpaForwardedAtIsNotNullOrderByDpaForwardedAtDesc(
                TENANT_ID, AccountInviteTargetRole.TENANT_ADMIN))
        .thenReturn(Optional.empty());

    service.onSignatureHint(TENANT_ID);

    verify(accountInviteRepository)
        .markDpaSigned(
            eq(TENANT_ID),
            eq(AccountInviteTargetRole.TENANT_ADMIN),
            any(java.time.LocalDateTime.class));
    verify(inviteMailDispatchService, never())
        .send(anyString(), anyString(), anyString(), any(), anyLong(), anyString(), any());
  }
}
