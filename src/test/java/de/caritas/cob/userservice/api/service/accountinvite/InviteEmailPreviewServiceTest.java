package de.caritas.cob.userservice.api.service.accountinvite;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.model.InviteEmailTemplate;
import de.caritas.cob.userservice.api.port.out.InviteEmailTemplateRepository;
import de.caritas.cob.userservice.api.service.accountinvite.InviteEmailPreviewService.InviteEmailPreview;
import de.caritas.cob.userservice.api.service.accountinvite.InviteEmailPreviewService.PreviewCommand;
import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteFrameMailRendererFixture;
import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteMailDispatchService;
import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteMailSendReceipt;
import de.caritas.cob.userservice.api.service.accountinvite.mail.InviteMailTransport;
import de.caritas.cob.userservice.api.service.email.layout.EmailBranding;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Admin preview must show what is actually sent (ORISO-UserService#914). The decisive test here
 * renders a preview and pushes the identical content through the real dispatcher, then asserts the
 * two HTML documents are byte-identical — that is the guarantee replacing a second implementation
 * of the markup in the Admin repository.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class InviteEmailPreviewServiceTest {

  @Mock private InviteEmailTemplateRepository templateRepository;
  @Mock private InviteMailTransport inviteMailTransport;
  @Mock private EmailBrandingResolver emailBrandingResolver;

  private InviteAcceptUrlBuilder acceptUrlBuilder;
  private InviteMailDispatchService dispatchService;
  private InviteEmailPreviewService previewService;

  /**
   * A preview reads a stored template's subject and body, so it is scoped like a send
   * (ORISO-Admin#1026). The mock passes everything except where a test makes it refuse.
   */
  @Mock private AccountInviteAccessPolicy accessPolicy;

  @BeforeEach
  void setUp() {
    acceptUrlBuilder =
        new InviteAcceptUrlBuilder("https://app.example.org", "https://admin.example.org");
    dispatchService =
        new InviteMailDispatchService(
            de.caritas.cob.userservice.api.service.email.PlatformSmtpSettingsFixture.configured(
                "smtp-user", "smtp-pass"),
            inviteMailTransport,
            InviteFrameMailRendererFixture.inviteFrameMailRenderer(emailBrandingResolver),
            de.caritas.cob.userservice.api.service.accountinvite.mail.TenantMailRoutingFixture
                .platformRoutes(),
            de.caritas.cob.userservice.api.service.accountinvite.mail.TenantMailRoutingFixture
                .unusedRelay());
    previewService =
        new InviteEmailPreviewService(
            templateRepository,
            accessPolicy,
            acceptUrlBuilder,
            dispatchService,
            new de.caritas.cob.userservice.api.service.notification.AdminPanelUrl(
                "https://admin.configured.example"));

    when(emailBrandingResolver.resolvePendingTenant(any()))
        .thenReturn(
            new EmailBranding(
                "Nord",
                null,
                "#f8e71c",
                "https://app.example.org/impressum",
                "https://app.example.org/datenschutz"));
    when(inviteMailTransport.send(any(), any(), any(), any(), any()))
        .thenReturn(new InviteMailSendReceipt("to@example.org", Instant.now()));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void previewShouldExposeTheBrandingActuallyUsedByItsSingleRender(boolean image) {
    String logo = image ? "https://app.example.org/service/tenants/42/logo" : null;
    when(emailBrandingResolver.resolvePendingTenant(42L))
        .thenReturn(
            new EmailBranding(
                "Resolved Nord",
                logo,
                "#246b45",
                "https://app.example.org/impressum",
                "https://app.example.org/datenschutz"));
    var preview =
        previewService.preview(
            new PreviewCommand(
                null,
                InviteEmailTemplateKind.TENANT_INVITE,
                "Invitation",
                "Sample body",
                42L,
                "de"));
    var branding = JsonMapper.builder().build().valueToTree(preview).path("branding");
    assertThat(branding.path("brandName").asString()).isEqualTo("Resolved Nord");
    assertThat(branding.path("accentColor").asString()).isEqualTo("#246b45");
    assertThat(branding.path("primaryColor").asString()).isEqualTo("#246b45");
    assertThat(branding.path("logoRendering").asString())
        .isEqualTo(image ? "IMAGE" : "TEXT_WORDMARK");
    if (image) {
      assertThat(branding.path("logoUrl").asString()).isEqualTo(logo);
      assertThat(preview.html()).contains(logo);
    } else {
      assertThat(branding.path("logoUrl").isNull()).isTrue();
      assertThat(preview.html()).contains("Resolved Nord");
    }
    verify(emailBrandingResolver).resolvePendingTenant(42L);
    org.mockito.Mockito.verifyNoMoreInteractions(emailBrandingResolver);
  }

  @Test
  void previewShouldReportTheButtonAndLabelColoursActuallyRendered() {
    var preview =
        previewService.preview(
            new PreviewCommand(
                null,
                InviteEmailTemplateKind.TENANT_INVITE,
                "Invitation",
                "Sample body",
                42L,
                "de"));
    var branding = JsonMapper.builder().build().valueToTree(preview).path("branding");
    assertThat(branding.path("accentColor").asString()).isEqualTo("#f8e71c");
    assertThat(branding.path("primaryColor").asString())
        .as("a light colour is no longer replaced, the button keeps it")
        .isEqualTo("#f8e71c");
    assertThat(branding.path("buttonLabelColor").asString()).isEqualTo("#1f1c00");
    assertThat(preview.html())
        .contains("bgcolor=\"" + branding.path("primaryColor").asString() + "\"")
        .contains(
            "color:" + branding.path("buttonLabelColor").asString() + ";text-decoration:none");
    verify(emailBrandingResolver).resolvePendingTenant(42L);
    org.mockito.Mockito.verifyNoMoreInteractions(emailBrandingResolver);
  }

  @Test
  void preview_Should_renderExactlyWhatTheDispatcherBuilds() {
    String subject = "Ihre Einladung";
    String body = "Hallo Maren Muster,\n\nbitte richten Sie Ihr Konto ein.";

    InviteEmailPreview preview =
        previewService.preview(
            new PreviewCommand(
                null, InviteEmailTemplateKind.TENANT_INVITE, subject, body, null, "de"));

    dispatchService.send(
        "to@example.org",
        subject,
        body,
        preview.sampleAcceptUrl(),
        null,
        "de",
        de.caritas.cob.userservice.api.service.accountinvite.mail.InviteMailOrigin.platform(
            de.caritas.cob.userservice.api.service.notification.TenantSystemEmailDelivery.Purpose
                .ACCOUNT_INVITE));

    ArgumentCaptor<String> html = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
    verify(inviteMailTransport).send(any(), any(), any(), html.capture(), text.capture());

    assertThat(preview.html()).isEqualTo(html.getValue());
    assertThat(preview.plainText()).isEqualTo(text.getValue());
  }

  /**
   * US#1029: the preview shows the data-protection notice exactly where the sent mail carries it:
   * on an invitation, not on the DPA forward (which is sent as avv-unterschrift without it).
   */
  @Test
  void preview_Should_showTheDataProtectionNotice_OnlyForInvitationKinds() {
    InviteEmailPreview invite =
        previewService.preview(
            new PreviewCommand(null, InviteEmailTemplateKind.COUNSELLOR_INVITE, null, null, null));
    InviteEmailPreview dpaForward =
        previewService.preview(
            new PreviewCommand(null, InviteEmailTemplateKind.DPA_FORWARD, null, null, null));

    assertThat(invite.html()).contains("data-notice=\"art14\"");
    assertThat(dpaForward.html()).doesNotContain("data-notice=");
  }

  /**
   * US#1029: with neither a sender organisation nor an operator entered, an invitation cannot name
   * its controller. Sending fails closed; the preview reports that as a 409 with a reason the Admin
   * can act on, not as a 500 (docs/api-error-contract.md: an expected state never answers 5xx).
   */
  @Test
  void preview_Should_answerConflict_When_noControllerIsEntered() {
    var previewWithoutController =
        new InviteEmailPreviewService(
            templateRepository,
            accessPolicy,
            acceptUrlBuilder,
            new InviteMailDispatchService(
                de.caritas.cob.userservice.api.service.email.PlatformSmtpSettingsFixture.configured(
                    "smtp-user", "smtp-pass"),
                inviteMailTransport,
                InviteFrameMailRendererFixture.inviteFrameMailRenderer(
                    emailBrandingResolver,
                    de.caritas.cob.userservice.api.service.email.sender.SenderOrganisationFixture
                        .nobody()),
                de.caritas.cob.userservice.api.service.accountinvite.mail.TenantMailRoutingFixture
                    .platformRoutes(),
                de.caritas.cob.userservice.api.service.accountinvite.mail.TenantMailRoutingFixture
                    .unusedRelay()),
            new de.caritas.cob.userservice.api.service.notification.AdminPanelUrl(
                "https://admin.configured.example"));

    assertThatThrownBy(
            () ->
                previewWithoutController.preview(
                    new PreviewCommand(
                        null, InviteEmailTemplateKind.COUNSELLOR_INVITE, null, null, null)))
        .isInstanceOf(ConflictException.class)
        .satisfies(
            failure ->
                assertThat(((ConflictException) failure).getReason())
                    .contains(HttpStatusExceptionReason.DATA_CONTROLLER_NOT_ENTERED));
    // A mail that carries no notice still previews without a controller.
    assertThat(
            previewWithoutController
                .preview(
                    new PreviewCommand(null, InviteEmailTemplateKind.DPA_FORWARD, null, null, null))
                .html())
        .doesNotContain("data-notice=");
  }

  @Test
  void preview_Should_useTheRealAcceptUrlShapePerTemplateKind() {
    InviteEmailPreview tenantPreview =
        previewService.preview(
            new PreviewCommand(null, InviteEmailTemplateKind.TENANT_INVITE, null, null, null));
    InviteEmailPreview counsellorPreview =
        previewService.preview(
            new PreviewCommand(null, InviteEmailTemplateKind.COUNSELLOR_INVITE, null, null, null));

    assertThat(tenantPreview.sampleAcceptUrl())
        .isEqualTo(
            "https://admin.example.org/admin/tenant-onboarding/"
                + InviteEmailPreviewService.SAMPLE_TOKEN);
    // #997: counsellor invites land on the PUBLIC ADMIN wizard, not the app acceptance page.
    assertThat(counsellorPreview.sampleAcceptUrl())
        .isEqualTo(
            "https://admin.example.org/admin/counsellor-onboarding/"
                + InviteEmailPreviewService.SAMPLE_TOKEN);
  }

  /** A preview must never mint something that looks like a usable invite token. */
  @Test
  void preview_Should_useAnObviousSampleToken() {
    assertThat(
            previewService
                .preview(new PreviewCommand(null, null, null, null, null))
                .sampleAcceptUrl())
        .contains("SAMPLE-PREVIEW-TOKEN");
  }

  @Test
  void preview_Should_renderSampleContent_When_NothingIsGiven() {
    InviteEmailPreview preview =
        previewService.preview(new PreviewCommand(null, null, null, null, null));

    assertThat(preview.subject()).isEqualTo(InviteEmailPreviewService.SAMPLE_SUBJECT);
    assertThat(preview.html()).contains("Maren").contains("Muster");
    assertThat(preview.kind()).isEqualTo(InviteEmailTemplateKind.TENANT_INVITE);
  }

  @Test
  void preview_Should_renderAStoredTemplateWithItsPlaceholdersSubstituted() {
    InviteEmailTemplate template =
        InviteEmailTemplate.builder()
            .id(5L)
            .kind(InviteEmailTemplateKind.COUNSELLOR_INVITE)
            .name("Counsellor DE")
            .language("de")
            .subject("Willkommen {{firstName}}")
            .body("Hallo {{firstName}} {{lastName}}, Link: {{inviteLink}}")
            .active(true)
            .build();
    when(templateRepository.findById(5L)).thenReturn(Optional.of(template));

    InviteEmailPreview preview =
        previewService.preview(new PreviewCommand(5L, null, null, null, null));

    assertThat(preview.subject()).isEqualTo("Willkommen Maren");
    assertThat(preview.templateName()).isEqualTo("Counsellor DE");
    assertThat(preview.html())
        .contains("Maren Muster")
        .doesNotContain("{{inviteLink}}")
        .contains(preview.sampleAcceptUrl());
  }

  @Test
  void preview_Should_refuseAnotherTraegersTemplate_BeforeRenderingIt() {
    InviteEmailTemplate foreign =
        InviteEmailTemplate.builder()
            .id(6L)
            .tenantId(2L)
            .kind(InviteEmailTemplateKind.COUNSELLOR_INVITE)
            .subject("B's subject")
            .body("B's body")
            .active(true)
            .build();
    when(templateRepository.findById(6L)).thenReturn(Optional.of(foreign));
    org.mockito.Mockito.doThrow(new ForbiddenException("foreign template"))
        .when(accessPolicy)
        .authorizeTemplateUse(2L, InviteEmailTemplateKind.COUNSELLOR_INVITE, false);

    assertThatThrownBy(() -> previewService.preview(new PreviewCommand(6L, null, null, null, null)))
        .isInstanceOf(ForbiddenException.class);
    org.mockito.Mockito.verifyNoInteractions(emailBrandingResolver, inviteMailTransport);
  }

  @Test
  void preview_Should_throwNotFound_When_TemplateDoesNotExist() {
    when(templateRepository.findById(99L)).thenReturn(Optional.empty());

    assertThatThrownBy(
            () -> previewService.preview(new PreviewCommand(99L, null, null, null, null)))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void preview_Should_resolveBrandingForTheRequestedTenant() {
    previewService.preview(new PreviewCommand(null, null, null, null, 21L));

    verify(emailBrandingResolver).resolvePendingTenant(21L);
  }

  @Test
  void preview_Should_useTheDispatchersOwnDefaults_When_noSignedNoticeTemplateIsActive() {
    // Without an active template the dispatcher sends DpaSignedNoticeService's signed-notice
    // defaults. Falling back to the generic invite sample here previewed a mail that is never
    // sent: invitation prose with a literal {{inviteLink}}.
    var preview =
        previewService.preview(
            new InviteEmailPreviewService.PreviewCommand(
                null, InviteEmailTemplateKind.DPA_SIGNED_NOTICE, null, null, null, "de"));

    // the preview substitutes sample values, so compare against the literal head of the
    // dispatcher's own default rather than the raw template
    String dispatcherDefault =
        de.caritas.cob.userservice.api.service.notification.DpaSignedNoticeService.defaultSubject(
            "de");
    assertThat(preview.subject())
        .startsWith(dispatcherDefault.substring(0, dispatcherDefault.indexOf("{{")));
    // and it is no longer the generic invitation sample
    assertThat(preview.subject()).isNotEqualTo(InviteEmailPreviewService.SAMPLE_SUBJECT);
    // no invite vocabulary leaks into the notice preview
    assertThat(preview.plainText()).doesNotContain("{{inviteLink}}");
    assertThat(preview.html()).doesNotContain("{{inviteLink}}");
  }

  @Test
  void preview_Should_renderTheConfiguredAdminUrl_ForTheSignedNotice() {
    // supplying a URL and never asserting it appears is the shape that made the previous version
    // of this test unable to fail: a preview ignoring the configured value entirely would pass.
    // The host asserted here is deliberately not one any other path defaults to.
    var preview =
        previewService.preview(
            new InviteEmailPreviewService.PreviewCommand(
                null,
                InviteEmailTemplateKind.DPA_SIGNED_NOTICE,
                "Signed",
                "Continue here: {{adminUrl}}",
                null,
                "de"));

    assertThat(preview.plainText()).contains("https://admin.configured.example/admin");
    // and the notice must not advertise an invite accept link it never carries. The accept URL
    // is .../admin/tenant-onboarding/<token>, so it never contains "/account-invite" — asserting
    // that string could not fail. The sample token is what an accept link would actually carry.
    assertThat(preview.plainText()).doesNotContain(InviteEmailPreviewService.SAMPLE_TOKEN);
    // the HTML body is what the recipient actually sees, so it carries the same two invariants:
    // asserting only the plain text left the rendered mail free to carry a wrong Admin URL or an
    // accept action (CodeRabbit, #1065)
    assertThat(preview.html()).contains("https://admin.configured.example/admin");
    assertThat(preview.html()).doesNotContain(InviteEmailPreviewService.SAMPLE_TOKEN);
    // that includes the machine-readable field: a consumer must not receive an accept URL
    // for a mail that has no primary action (CodeRabbit, #1065)
    assertThat(preview.sampleAcceptUrl()).isNull();
  }
}
