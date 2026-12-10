package de.caritas.cob.userservice.api.service.accountinvite.mail;

import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.service.email.OrisoEmailBrand;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.RenderedEmail;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.Tone;
import de.caritas.cob.userservice.api.service.email.TenantEmailBrandValues;
import de.caritas.cob.userservice.api.service.email.layout.BrandedEmail;
import de.caritas.cob.userservice.api.service.email.layout.EmailBranding;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import de.caritas.cob.userservice.api.service.email.layout.EmailContentSanitizer;
import de.caritas.cob.userservice.api.service.email.sender.SenderOrganisation;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import lombok.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

/**
 * Renders an operator-authored invite mail inside the ORISO e-mail frame.
 *
 * <p>The frame uses the canonical design-system template ({@code
 * emails/{tone}/einladung-freitext.html}, ADR-020), and the operator's subject and body are the
 * only content in it. The order inside the card is header → subject → authored body → call to
 * action → copy-paste fallback line → footer.
 *
 * <p><b>Why the body is a fragment and not a value.</b> The authored body is not a string that can
 * be escaped into the document: it has paragraphs, it may carry the operator's own emphasis, and
 * its bare URLs must become anchors. {@link EmailContentSanitizer} already turns it into exactly
 * one safe thing — an allow-listed HTML fragment — so it is handed to the renderer as a fragment
 * and inserted verbatim. Sanitisation is unchanged, and so is the escaping of every other value.
 *
 * <p><b>Why the branding is an overlay.</b> {@link OrisoEmailBrand} is platform-level by contract
 * (ADR-021) and has no TenantService wiring; {@link EmailBrandingResolver} already resolves the
 * tenant-varying half — name, absolute logo URL, accent colour, imprint and privacy URLs — with
 * every fallback the invite path needs, including "the tenant does not exist yet". The overlay
 * itself lives in {@link TenantEmailBrandValues}, shared with the DPA signing mail, so there is
 * exactly one implementation of tenant branding in the service rather than two that can disagree.
 *
 * <p><b>Why every invitation carries a privacy notice (ORISO-UserService#1029).</b> An invitee's
 * name and e-mail address were entered by an administrator, often through the CSV import, so the
 * invitee is told who processes them, why, where they came from, which rights they have and where
 * the full privacy policy is (Art. 14 GDPR / KDG). The notice is added here, after the call to
 * action, and not to the operator's template: editing or emptying a template cannot remove it.
 * Every invitation sent through this frame carries it; the account-setup mail of a directly created
 * account ({@code konto-einrichten}) is a separate catalogue template and not covered.
 */
@Component
public class InviteFrameMailRenderer {

  /** The generic catalogue template: frame plus an empty slot for the operator's text. */
  static final String TEMPLATE_ID = "einladung-freitext";

  private static final int PREHEADER_LENGTH = 120;

  /** Stands for the controller's name in {@link Labels#privacyNoticeText()}. */
  static final String CONTROLLER_TOKEN = "{controller}";

  private final EmailBrandingResolver emailBrandingResolver;
  private final EmailContentSanitizer sanitizer;
  private final TenantEmailBrandValues tenantEmailBrandValues;
  private final OrisoEmailRenderer orisoEmailRenderer;

  public InviteFrameMailRenderer(
      @NonNull EmailBrandingResolver emailBrandingResolver,
      @NonNull EmailContentSanitizer sanitizer,
      @NonNull TenantEmailBrandValues tenantEmailBrandValues,
      @NonNull OrisoEmailRenderer orisoEmailRenderer) {
    this.emailBrandingResolver = emailBrandingResolver;
    this.sanitizer = sanitizer;
    this.tenantEmailBrandValues = tenantEmailBrandValues;
    this.orisoEmailRenderer = orisoEmailRenderer;
  }

  /**
   * @param subject the operator's subject, placeholders already substituted
   * @param bodyContent the operator's body, placeholders already substituted; content, not markup
   * @param primaryActionUrl the accept URL rendered as a button plus a copy-paste fallback line, or
   *     {@code null} for a mail without an action
   * @param tenantId tenant whose branding the frame carries, or {@code null} for platform branding
   * @param language BCP-47 tag selecting the frame wording and tone; {@code null} means German
   */
  public BrandedEmail render(
      String subject, String bodyContent, String primaryActionUrl, Long tenantId, String language) {
    return render(subject, bodyContent, primaryActionUrl, tenantId, language, null);
  }

  /**
   * As above; {@code notice} marks the mail as an invitation that carries the Art. 14 privacy
   * notice, or is {@code null} for any other mail.
   */
  public BrandedEmail render(
      String subject,
      String bodyContent,
      String primaryActionUrl,
      Long tenantId,
      String language,
      InviteNotice notice) {
    return render(
        subject, bodyContent, primaryActionUrl, tenantId, Labels.forLanguage(language), notice);
  }

  /** As above, with the frame wording already chosen; lets a test reach every catalogue tone. */
  BrandedEmail render(
      String subject, String bodyContent, String primaryActionUrl, Long tenantId, Labels labels) {
    return render(subject, bodyContent, primaryActionUrl, tenantId, labels, null);
  }

  BrandedEmail render(
      String subject,
      String bodyContent,
      String primaryActionUrl,
      Long tenantId,
      Labels labels,
      InviteNotice notice) {
    // Keep the invitation's labels in the same approved language as the template frame.
    labels = Labels.of(orisoEmailRenderer.deliveryTone(labels.tone()));
    EmailBranding branding = emailBrandingResolver.resolvePendingTenant(tenantId);

    String safeSubject = isBlank(subject) ? "" : subject.trim();
    String bodyHtml = sanitizer.toContentHtml(bodyContent, branding.linkColor());
    String bodyText = sanitizer.toPlainText(bodyHtml);

    Map<String, String> values = tenantEmailBrandValues.values(branding, tenantId);
    values.put("subject", safeSubject);
    values.put("preheader", preheader(bodyText));
    values.put("linkColor", branding.linkColor());
    values.put("actionLabel", labels.ctaLabel());
    values.put("fallbackHint", labels.fallbackHint());
    values.put("assurance", labels.assurance());
    String actionUrl = safeActionUrl(primaryActionUrl);
    Map<String, String> fragments = new LinkedHashMap<>();
    fragments.put("bodyHtml", bodyHtml);
    fragments.put("bodyText", bodyText);
    if (actionUrl != null) {
      values.put("actionUrl", actionUrl);
    }
    // The caller says whether this mail is an invitation; the notice follows that intent, not
    // whether an accept link survived safeActionUrl, so an invitation never goes out without it.
    if (notice != null) {
      String controller =
          controllerLine(
              tenantEmailBrandValues.controllerFor(
                  notice.controllerTenantId(), notice.mayBeReserved()),
              labels.unnamedController());
      String privacyUrl = values.get("privacyUrl");
      fragments.put(
          OrisoEmailRenderer.INVITE_NOTICE_HTML,
          privacyNoticeHtml(
              labels, controller, privacyUrl, branding.linkColor(), actionUrl == null));
      fragments.put(
          OrisoEmailRenderer.INVITE_NOTICE_TEXT, privacyNoticeText(labels, controller, privacyUrl));
    }
    // Without an action this frame carries a notice, not an invitation (the "contract signed"
    // mail is one): {{assuranceBlock}} then drops the "do not pass this link on" line, and the
    // footer must not claim the mail belongs to an invitation either.
    values.put(
        "footerNote",
        actionUrl != null || notice != null ? labels.invitationNote() : labels.neutralNote());

    RenderedEmail rendered =
        orisoEmailRenderer.render(TEMPLATE_ID, labels.tone(), values, fragments);

    // The catalogue subject of this template is {{subject}} itself, so the rendered subject is the
    // operator's, unchanged — the Admin preview and the sent mail therefore show the same line.
    String logoUrl = values.get("logoUrl");
    boolean image = !isBlank(logoUrl);
    return new BrandedEmail(
        rendered.subject(),
        rendered.html(),
        rendered.text().replaceAll("\n{3,}", "\n\n"),
        new BrandedEmail.BrandingSnapshot(
            values.get("platformName"),
            image ? logoUrl : null,
            values.get("accentColor"),
            values.get("primaryColor"),
            values.get("primaryTextColor"),
            image ? BrandedEmail.LogoRendering.IMAGE : BrandedEmail.LogoRendering.TEXT_WORDMARK));
  }

  /**
   * Marks a mail as an invitation that carries the Art. 14 privacy notice (ORISO-UserService#1029).
   *
   * @param controllerTenantId the Träger whose legal entity the notice names as controller, or
   *     {@code null} for a platform invitation, where the platform owner entered the invitee
   * @param mayBeReserved the id may belong to a Träger that is only reserved (a founding admin's
   *     invitation): while it does not exist the platform owner is named, once it exists the Träger
   */
  public record InviteNotice(Long controllerTenantId, boolean mayBeReserved) {

    public InviteNotice(Long controllerTenantId) {
      this(controllerTenantId, false);
    }
  }

  /**
   * The controller as the notice names it: name, address and contact line as entered for the Träger
   * (or, for a platform invitation, the platform owner). A brand or product name is never named as
   * controller; without an entered name the notice says "the organisation inviting you".
   */
  static String controllerLine(SenderOrganisation controller, String unnamed) {
    if (controller == null || controller.name() == null) {
      return unnamed;
    }
    StringBuilder line = new StringBuilder(controller.name());
    if (controller.address() != null) {
      line.append(", ").append(controller.address());
    }
    if (controller.contactLine() != null) {
      line.append(", ").append(controller.contactLine());
    }
    return line.toString();
  }

  /** One table row, styled like the frame's other fine print, placed after the call to action. */
  private static String privacyNoticeHtml(
      Labels labels, String controller, String privacyUrl, String linkColor, boolean closesCard) {
    // Without an action no assurance row follows to close the card, so this row does.
    return "<tr><td class=\"sp\" style=\"padding:28px 40px "
        + (closesCard ? "32px" : "0px")
        + " 40px;"
        + "font-family:Inter, 'Helvetica Neue', Helvetica, Arial, sans-serif;font-size:12px;"
        + "line-height:18px;color:#5c5555;word-break:break-word;\">"
        + "<div style=\"color:#1d1b1b;font-weight:600;font-size:13px;line-height:20px;\">"
        + escape(labels.privacyNoticeHeading())
        + "</div><div style=\"padding-top:2px;\">"
        + escape(withController(labels.privacyNoticeText(), controller))
        + "</div><div style=\"padding-top:6px;\"><a href=\""
        + escape(privacyUrl)
        + "\" style=\"color:"
        + escape(linkColor)
        + ";text-decoration:underline;\">"
        + escape(labels.privacyNoticeLinkLabel())
        + "</a></div></td></tr>";
  }

  private static String privacyNoticeText(Labels labels, String controller, String privacyUrl) {
    return labels.privacyNoticeHeading()
        + "\n"
        + withController(labels.privacyNoticeText(), controller)
        + "\n"
        + labels.privacyNoticeLinkLabel()
        + ": "
        + privacyUrl
        + "\n\n";
  }

  /** Fills in the controller; a name ending in "e.V." also ends the sentence, so no "e.V..". */
  private static String withController(String text, String controller) {
    String filled =
        controller.endsWith(".") ? text.replace(CONTROLLER_TOKEN + ".", CONTROLLER_TOKEN) : text;
    return filled.replace(CONTROLLER_TOKEN, controller);
  }

  private static String escape(String value) {
    return HtmlUtils.htmlEscape(value, StandardCharsets.UTF_8.name());
  }

  /** The hidden line mail clients show next to the subject in the inbox list. */
  private String preheader(String bodyText) {
    String text = bodyText == null ? "" : bodyText.replaceAll("\\s+", " ").trim();
    return text.length() <= PREHEADER_LENGTH ? text : text.substring(0, PREHEADER_LENGTH) + "…";
  }

  /**
   * Only absolute {@code http(s)} URLs become a button. Anything else (relative paths, {@code
   * javascript:}, {@code data:}) is dropped rather than interpolated into an {@code href} — the
   * same rule the previous layout applied.
   */
  static String safeActionUrl(String url) {
    if (isBlank(url)) {
      return null;
    }
    String trimmed = url.trim();
    String lower = trimmed.toLowerCase(Locale.ROOT);
    return lower.startsWith("http://") || lower.startsWith("https://") ? trimmed : null;
  }

  /**
   * Frame wording and tone. Only the frame is localised — the body itself is authored per language
   * in the {@code InviteEmailTemplate} rows. German is the platform default and resolves to the
   * formal tone, exactly as the previous layout did; the informal German templates exist in the
   * catalogue but no invite reaches them yet.
   *
   * <p>{@code assurance} and {@code invitationNote} are only true of a mail with an action link;
   * {@code neutralNote} is the footer line for one without. The {@code privacyNotice*} wording is
   * the invitation's Art. 14 notice; {@code privacyNoticeText} names the controller through {@link
   * InviteFrameMailRenderer#CONTROLLER_TOKEN}. German and English are the source drafts awaiting
   * legal review; the other languages are translations of them, released with the same review
   * status as their catalogue locale.
   */
  record Labels(
      Tone tone,
      String ctaLabel,
      String fallbackHint,
      String assurance,
      String invitationNote,
      String neutralNote,
      String privacyNoticeHeading,
      String privacyNoticeText,
      String privacyNoticeLinkLabel,
      String unnamedController) {

    private static final Labels GERMAN =
        new Labels(
            Tone.DE_FORMAL,
            "Einladung annehmen",
            "Falls der Button nicht funktioniert, kopieren Sie diesen Link in Ihren Browser:",
            "Wir fragen Sie nie per E-Mail nach Ihrem Passwort. Geben Sie diesen Link an niemanden"
                + " weiter.",
            "Diese E-Mail gehört zu Ihrer Einladung und lässt sich nicht abbestellen. Bitte antworten"
                + " Sie nicht darauf.",
            "Diese E-Mail wurde automatisch versendet. Bitte antworten Sie nicht darauf.",
            "Datenschutzhinweis",
            "Ihr Name und Ihre E-Mail-Adresse wurden von der Organisation, die Sie einlädt, hier eingetragen, um Sie auf diese Plattform einzuladen. Verantwortlich für die Verarbeitung: {controller}. Die Daten werden nur verwendet, um Ihnen diese Einladung zu senden und, wenn Sie sie annehmen, Ihr Konto einzurichten. Sie haben das Recht auf Auskunft, Berichtigung, Löschung, Einschränkung der Verarbeitung, Datenübertragbarkeit und Widerspruch sowie das Recht, sich bei der zuständigen Datenschutzaufsicht zu beschweren. Alles Weitere, auch zur Rechtsgrundlage, zur Speicherdauer und zum Datenschutzbeauftragten, steht in der Datenschutzerklärung.",
            "Datenschutzerklärung",
            "die Organisation, die Sie einlädt (siehe Impressum)");

    private static final Labels GERMAN_INFORMAL =
        new Labels(
            Tone.DE_INFORMAL,
            "Einladung annehmen",
            "Falls der Button nicht funktioniert, kopiere diesen Link in deinen Browser:",
            "Wir fragen dich nie per E-Mail nach deinem Passwort. Gib diesen Link an niemanden"
                + " weiter.",
            "Diese E-Mail gehört zu deiner Einladung und lässt sich nicht abbestellen. Bitte"
                + " antworte nicht darauf.",
            "Diese E-Mail wurde automatisch versendet. Bitte antworte nicht darauf.",
            "Datenschutzhinweis",
            "Dein Name und deine E-Mail-Adresse wurden von der Organisation, die dich einlädt, hier eingetragen, um dich auf diese Plattform einzuladen. Verantwortlich für die Verarbeitung: {controller}. Die Daten werden nur verwendet, um dir diese Einladung zu senden und, wenn du sie annimmst, dein Konto einzurichten. Du hast das Recht auf Auskunft, Berichtigung, Löschung, Einschränkung der Verarbeitung, Datenübertragbarkeit und Widerspruch sowie das Recht, dich bei der zuständigen Datenschutzaufsicht zu beschweren. Alles Weitere, auch zur Rechtsgrundlage, zur Speicherdauer und zum Datenschutzbeauftragten, steht in der Datenschutzerklärung.",
            "Datenschutzerklärung",
            "die Organisation, die dich einlädt (siehe Impressum)");

    private static final Labels ENGLISH =
        new Labels(
            Tone.EN,
            "Accept invitation",
            "If the button does not work, copy this link into your browser:",
            "We will never ask for your password by email. Do not pass this link on to anyone.",
            "This email is part of your invitation and cannot be unsubscribed from. Please do not"
                + " reply to it.",
            "This email was sent automatically. Please do not reply to it.",
            "Privacy notice",
            "Your name and email address were entered here by the organisation inviting you, so that it can invite you to this platform. Controller: {controller}. The data is used only to send you this invitation and, if you accept it, to set up your account. You have the right of access, rectification, erasure, restriction of processing, data portability and objection, and the right to lodge a complaint with the competent data protection supervisory authority. Everything else, including the legal basis, how long the data is kept and how to reach the data protection officer, is in the privacy policy.",
            "Privacy policy",
            "the organisation inviting you (see legal notice)");

    private static final Labels FRENCH =
        new Labels(
            Tone.FR,
            "Accepter l’invitation",
            "Si le bouton ne fonctionne pas, copiez ce lien dans votre navigateur :",
            "Nous ne vous demanderons jamais votre mot de passe par e-mail. Ne transmettez ce lien à personne.",
            "Cet e-mail fait partie de votre invitation et ne peut pas être désactivé. Merci de ne pas y répondre.",
            "Cet e-mail a été envoyé automatiquement. Merci de ne pas y répondre.",
            "Information sur la protection des données",
            "Votre nom et votre adresse e-mail ont été saisis ici par l’organisation qui vous invite, afin de vous inviter sur cette plateforme. Responsable du traitement : {controller}. Les données servent uniquement à vous envoyer cette invitation et, si vous l’acceptez, à créer votre compte. Vous disposez d’un droit d’accès, de rectification, d’effacement, de limitation du traitement, de portabilité et d’opposition, ainsi que du droit d’introduire une réclamation auprès de l’autorité de contrôle compétente. Tout le reste, notamment la base juridique, la durée de conservation et le contact du délégué à la protection des données, figure dans la politique de confidentialité.",
            "Politique de confidentialité",
            "l’organisation qui vous invite (voir les mentions légales)");

    private static final Labels RUSSIAN =
        new Labels(
            Tone.RU,
            "Принять приглашение",
            "Если кнопка не работает, скопируйте эту ссылку в браузер:",
            "Мы никогда не запрашиваем ваш пароль по электронной почте. Никому не передавайте эту ссылку.",
            "Это письмо связано с вашим приглашением, и от него нельзя отписаться. Пожалуйста, не отвечайте на него.",
            "Это письмо отправлено автоматически. Пожалуйста, не отвечайте на него.",
            "Уведомление о защите данных",
            "Ваше имя и адрес электронной почты внесла сюда организация, которая вас приглашает, чтобы пригласить вас на эту платформу. Ответственный за обработку данных: {controller}. Данные используются только для отправки этого приглашения и, если вы его примете, для создания вашей учётной записи. Вы имеете право на доступ, исправление, удаление, ограничение обработки, переносимость данных и возражение, а также право подать жалобу в компетентный надзорный орган по защите данных. Всё остальное, в том числе правовое основание, срок хранения и контакты уполномоченного по защите данных, указано в политике конфиденциальности.",
            "Политика конфиденциальности",
            "организация, которая вас приглашает (см. выходные данные)");

    private static final Labels TIGRINYA =
        new Labels(
            Tone.TI,
            "ዕድመ ተቐበሉ",
            "እታ መጠወቒ እንተዘይሰሪሓ፣ ነዚ መላግቦ ናብ መርበብ መርኣዪኹም ቅድሑዎ፦",
            "ብኢመይል ምስጢራዊ ቃልኩም ፈጺምና ኣይንሓትትን። ነዚ መላግቦ ንኻልእ ሰብ ኣይትሃቡዎ።",
            "እዛ ኢመይል ናይ ዕድመኹም ኣካል እያ፣ ምስራዛ ኣይከኣልን። በጃኹም ኣይትምልሱላ።",
            "እዛ ኢመይል ብራስ ሰዲድናያ። በጃኹም ኣይትምልሱላ።",
            "ሓበሬታ ብዛዕባ ሓለዋ ውልቃዊ ሓበሬታ",
            "ስምኩምን ኣድራሻ ኢመይልኩምን፣ ናብዚ መድረኽ ንምዕዳምኩም፣ እቲ ዝዕድመኩም ትካል ኣብዚ ኣእቲዎ። ሓላፍነት ዝወስድ ኣካል፦ {controller}። እዚ ሓበሬታ ነዚ ዕድመ ንምልኣኽን፣ እንተ ተቐቢልኩምዎ ድማ ሕሳብኩም ንምኽፋትን ጥራይ እዩ ዝጥቀመሉ። ሓበሬታ ናይ ምርካብ፣ ናይ ምእራም፣ ናይ ምድምሳስ፣ ምስራሑ ናይ ምድራት፣ ሓበሬታ ናይ ምስግጋርን ናይ ምቅዋምን መሰል ኣለኩም፣ ከምኡ’ውን ናብቲ ብዛዕባ ሓለዋ ሓበሬታ ዝምልከቶ ተቖጻጻሪ ኣካል ናይ ምጥርዓን መሰል ኣለኩም። ካልእ ኩሉ፣ ንኣብነት ሕጋዊ መሰረት፣ ሓበሬታ ክንደይ ግዜ ከም ዝዕቀብን ምስ ሓላፊ ሓለዋ ሓበሬታ ከመይ ከም እትራኸቡን፣ ኣብ ፖሊሲ ብሕትውና ይርከብ።",
            "ፖሊሲ ብሕትውና",
            "እቲ ዝዕድመኩም ትካል (ኣብ ሕጋዊ ሓበሬታ ርኣዩ)");

    private static final Labels TURKISH =
        new Labels(
            Tone.TR,
            "Daveti kabul et",
            "Düğme çalışmazsa bu bağlantıyı tarayıcınıza kopyalayın:",
            "Şifrenizi hiçbir zaman e-postayla istemeyiz. Bu bağlantıyı kimseyle paylaşmayın.",
            "Bu e-posta davetinizin bir parçasıdır ve abonelikten çıkılamaz. Lütfen yanıtlamayın.",
            "Bu e-posta otomatik olarak gönderildi. Lütfen yanıtlamayın.",
            "Veri koruma bilgilendirmesi",
            "Adınız ve e-posta adresiniz, sizi bu platforma davet etmek için sizi davet eden kuruluş tarafından buraya girildi. Veri sorumlusu: {controller}. Veriler yalnızca size bu daveti göndermek ve daveti kabul ederseniz hesabınızı oluşturmak için kullanılır. Erişim, düzeltme, silme, işlemenin kısıtlanması, veri taşınabilirliği ve itiraz haklarınız ile yetkili veri koruma denetim makamına şikâyette bulunma hakkınız vardır. Hukuki dayanak, saklama süresi ve veri koruma görevlisine nasıl ulaşacağınız dahil diğer tüm bilgiler gizlilik politikasında yer alır.",
            "Gizlilik politikası",
            "sizi davet eden kuruluş (bkz. künye)");

    static Labels of(Tone tone) {
      return switch (tone) {
        case EN -> ENGLISH;
        case FR -> FRENCH;
        case RU -> RUSSIAN;
        case TI -> TIGRINYA;
        case TR -> TURKISH;
        case DE_INFORMAL -> GERMAN_INFORMAL;
        case DE_FORMAL -> GERMAN;
      };
    }

    static Labels forLanguage(String language) {
      if (language == null) return GERMAN; // Explicit platform invite default.
      String normalized = language.trim().toLowerCase(Locale.ROOT);
      if ("de@informal".equals(normalized)) return GERMAN_INFORMAL;
      String code = normalized.split("[-@]", 2)[0];
      return switch (code) {
        case "de" -> GERMAN;
        case "en" -> ENGLISH;
        case "fr" -> FRENCH;
        case "ru" -> RUSSIAN;
        case "ti" -> TIGRINYA;
        case "tr" -> TURKISH;
        default ->
            throw new IllegalArgumentException(
                "Invitation language has no installed template: " + language);
      };
    }
  }
}
