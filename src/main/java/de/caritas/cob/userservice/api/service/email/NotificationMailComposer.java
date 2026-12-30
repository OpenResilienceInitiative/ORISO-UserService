package de.caritas.cob.userservice.api.service.email;

import static de.caritas.cob.userservice.api.service.emailsupplier.EmailSupplier.TEMPLATE_ADDON_MESSAGE;
import static de.caritas.cob.userservice.api.service.emailsupplier.EmailSupplier.TEMPLATE_ADDON_NOTIFICATION;
import static de.caritas.cob.userservice.api.service.emailsupplier.EmailSupplier.TEMPLATE_ASSIGN_ENQUIRY_NOTIFICATION;
import static de.caritas.cob.userservice.api.service.emailsupplier.EmailSupplier.TEMPLATE_DAILY_ENQUIRY_NOTIFICATION;
import static de.caritas.cob.userservice.api.service.emailsupplier.EmailSupplier.TEMPLATE_INQUIRY_ACCEPTED_NOTIFICATION;
import static de.caritas.cob.userservice.api.service.emailsupplier.EmailSupplier.TEMPLATE_NEW_DIRECT_ENQUIRY_NOTIFICATION;
import static de.caritas.cob.userservice.api.service.emailsupplier.EmailSupplier.TEMPLATE_NEW_ENQUIRY_NOTIFICATION;
import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import de.caritas.cob.userservice.mailservice.generated.web.model.Dialect;
import de.caritas.cob.userservice.mailservice.generated.web.model.LanguageCode;
import de.caritas.cob.userservice.mailservice.generated.web.model.MailDTO;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

/** Composes legacy notification data into ORISO MIME content without selecting a transport. */
@Component
@RequiredArgsConstructor
public class NotificationMailComposer {
  private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*[\\w.]+\\s*}}");
  private static final String PREVIEW_PATH = "/sessions/consultant/sessionPreview";
  private static final String ASSIGNED_PATH = "/sessions/consultant/sessionView";
  private static final int PREHEADER_LENGTH = 110;
  private static final Pattern APP_PATH = Pattern.compile("/(?![/\\\\])[\\x21-\\x7E]*");
  private static final Pattern HTTPS_URL =
      Pattern.compile("https://[A-Za-z0-9.-]+(?::\\d{1,5})?(?:[/?#][\\x21-\\x7E]*)?");
  private static final Pattern LINK_IN_TEXT = Pattern.compile("https://[^\\s<>\"']+");
  private static final String TRAILING_PUNCTUATION = ".,;:!?)]}'\"";

  private final OrisoEmailRenderer renderer;
  private final EmailBrandingResolver brandingResolver;
  private final TenantEmailBrandValues brandValues;

  public OrisoEmailRenderer.RenderedEmail compose(MailDTO mail, long tenantId) {
    if (mail == null || isBlank(mail.getEmail()) || isBlank(mail.getTemplate()) || tenantId < 0) {
      throw new IllegalArgumentException("Notification recipient, occasion or tenant is missing");
    }
    Map<String, String> attributes = attributesOf(mail);
    String template = templateFor(mail.getTemplate(), attributes.get("recipientRole"));
    String encodedTenantId = attributes.get("tenantId");
    if (encodedTenantId != null && !Long.toString(tenantId).equals(encodedTenantId)) {
      throw new IllegalArgumentException("Notification tenantId does not match recipient tenant");
    }

    String baseUrl = requireBaseUrl(attributes);
    var branding = brandingResolver.resolveNotification(tenantId, baseUrl);
    var values = new LinkedHashMap<>(brandValues.values(branding, tenantId));
    values.put("appUrl", baseUrl);
    values.put("settingsUrl", baseUrl + "/profile/einstellungen");
    values.put("unsubscribeUrl", baseUrl + "/profile/einstellungen/email");
    values.put(
        "requestUrl",
        baseUrl
            + (TEMPLATE_ASSIGN_ENQUIRY_NOTIFICATION.equals(mail.getTemplate())
                ? ASSIGNED_PATH
                : PREVIEW_PATH));

    var tone = renderer.deliveryTone(toneFor(mail.getLanguage(), mail.getDialect()));
    Map<String, String> fragments = Map.of();
    if (TEMPLATE_ADDON_MESSAGE.equals(mail.getTemplate())) {
      // The add-on's subject, text and button label, checked by AddonNotificationService: plain
      // text, escaped here like every value, with https addresses as links that show where they
      // lead. The button leads to a path of the web app or to the add-on's own https address. Name
      // and logo are the Träger's, as in every notice.
      String text = require(attributes, "text");
      values.put("subject", require(attributes, "subject"));
      values.put("preheader", preheaderOf(text));
      values.put("bodyText", text);
      values.put("actionLabel", require(attributes, "actionLabel"));
      values.put(
          "actionUrl",
          attributes.containsKey("actionUrl")
              ? requireHttpsUrl(attributes)
              : baseUrl + requireAppPath(attributes));
      fragments = Map.of("bodyHtml", paragraphs(text, branding.linkColor()));
    } else if (TEMPLATE_INQUIRY_ACCEPTED_NOTIFICATION.equals(mail.getTemplate())
        || TEMPLATE_ADDON_NOTIFICATION.equals(mail.getTemplate())) {
      // Only catalogue-authored neutral copy enters the mail; input subject/text and case data do
      // not. Name and logo inside the mail are the Träger's (ORISO-Frontend#2926 decision B).
      String prompt = renderer.preheaderOf(template, tone);
      values.put("messageHeadline", prompt);
      values.put("messageBody", prompt);
      values.put("loginUrl", baseUrl);
    } else if (TEMPLATE_DAILY_ENQUIRY_NOTIFICATION.equals(mail.getTemplate())) {
      values.put("openRequestCount", require(attributes, "enquiries"));
      values.put("oldestRequestAge", require(attributes, "oldestRequestAge"));
      values.put("digestGeneratedAt", require(attributes, "digestGeneratedAt"));
    } else {
      values.put("requestTopic", require(attributes, "requestTopic"));
      values.put("requestReceivedAt", require(attributes, "requestReceivedAt"));
      if (!TEMPLATE_NEW_DIRECT_ENQUIRY_NOTIFICATION.equals(mail.getTemplate())) {
        values.put("requestPostcode", require(attributes, "requestPostcode"));
      }
    }

    var rendered = renderer.render(template, tone, values, fragments);
    if (PLACEHOLDER.matcher(rendered.subject()).find()
        || PLACEHOLDER.matcher(rendered.html()).find()
        || PLACEHOLDER.matcher(rendered.text()).find()) {
      throw new IllegalArgumentException("Notification template data is incomplete");
    }
    return rendered;
  }

  // Others may see an advice seeker's subject on a phone, so only a mail explicitly addressed to
  // a counsellor names the Träger there (ORISO-Frontend#2926).
  private static String templateFor(String occasion, String recipientRole) {
    return switch (occasion) {
      case TEMPLATE_NEW_ENQUIRY_NOTIFICATION -> "neue-anfrage";
      case TEMPLATE_NEW_DIRECT_ENQUIRY_NOTIFICATION -> "direkte-anfrage";
      case TEMPLATE_ASSIGN_ENQUIRY_NOTIFICATION -> "anfrage-zugewiesen";
      case TEMPLATE_DAILY_ENQUIRY_NOTIFICATION -> "tagesuebersicht";
      case TEMPLATE_INQUIRY_ACCEPTED_NOTIFICATION -> "mitteilung";
      case TEMPLATE_ADDON_NOTIFICATION ->
          "consultant".equals(recipientRole) ? "mitteilung-beratung" : "mitteilung";
      case TEMPLATE_ADDON_MESSAGE -> "addon-nachricht";
      default ->
          throw new IllegalArgumentException("Unsupported notification occasion: " + occasion);
    };
  }

  /** A path of the web app; anything that could leave the tenant's host is refused. */
  private static String requireAppPath(Map<String, String> attributes) {
    String path = require(attributes, "actionPath");
    if (!APP_PATH.matcher(path).matches()) {
      throw new IllegalArgumentException("Notification actionPath is invalid");
    }
    return path;
  }

  /** The add-on's own button address; user info would let it pose as another host. */
  private static String requireHttpsUrl(Map<String, String> attributes) {
    String url = require(attributes, "actionUrl");
    if (!HTTPS_URL.matcher(url).matches()) {
      throw new IllegalArgumentException("Notification actionUrl is invalid");
    }
    return url;
  }

  /**
   * Blank lines start a paragraph, single line breaks stay; every character is escaped, and https
   * addresses become links whose text is the address itself.
   */
  private static String paragraphs(String text, String linkColor) {
    // EmailBranding.linkColor() is always a colour readable on the white content area.
    String style = "color:" + linkColor + ";text-decoration:underline;word-break:break-word;";
    return Pattern.compile("\\n\\s*\\n")
        .splitAsStream(text.strip())
        .map(String::strip)
        .filter(paragraph -> !paragraph.isEmpty())
        .map(paragraph -> "<p>" + withLinks(paragraph, style).replace("\n", "<br>") + "</p>")
        .collect(Collectors.joining());
  }

  private static String withLinks(String paragraph, String style) {
    var out = new StringBuilder();
    var matcher = LINK_IN_TEXT.matcher(paragraph);
    int tail = 0;
    while (matcher.find()) {
      String url = matcher.group();
      while (url.length() > "https://".length()
          && TRAILING_PUNCTUATION.indexOf(url.charAt(url.length() - 1)) >= 0) {
        url = url.substring(0, url.length() - 1);
      }
      out.append(escape(paragraph.substring(tail, matcher.start())));
      String link = escape(url);
      out.append("<a href=\"")
          .append(link)
          .append("\" target=\"_blank\" rel=\"noopener noreferrer\" style=\"")
          .append(style)
          .append("\">")
          .append(link)
          .append("</a>");
      tail = matcher.start() + url.length();
    }
    return out.append(escape(paragraph.substring(tail))).toString();
  }

  private static String escape(String value) {
    return HtmlUtils.htmlEscape(value, StandardCharsets.UTF_8.name());
  }

  private static String preheaderOf(String text) {
    String flat = text.replaceAll("\\s+", " ").strip();
    if (flat.codePointCount(0, flat.length()) <= PREHEADER_LENGTH) {
      return flat;
    }
    return flat.substring(0, flat.offsetByCodePoints(0, PREHEADER_LENGTH - 1)).strip() + "…";
  }

  private static OrisoEmailRenderer.Tone toneFor(LanguageCode language, Dialect dialect) {
    if (language == null) {
      throw new IllegalArgumentException("Notification language is missing");
    }
    return switch (language) {
      case DE -> {
        if (dialect == null) {
          throw new IllegalArgumentException("German notification dialect is missing");
        }
        yield dialect == Dialect.INFORMAL
            ? OrisoEmailRenderer.Tone.DE_INFORMAL
            : OrisoEmailRenderer.Tone.DE_FORMAL;
      }
      case EN -> OrisoEmailRenderer.Tone.EN;
      case FR -> OrisoEmailRenderer.Tone.FR;
      case RU -> OrisoEmailRenderer.Tone.RU;
      case TI -> OrisoEmailRenderer.Tone.TI;
      case TR -> OrisoEmailRenderer.Tone.TR;
      default ->
          throw new IllegalArgumentException(
              "Notification language has no installed template: " + language);
    };
  }

  private static Map<String, String> attributesOf(MailDTO mail) {
    Map<String, String> attributes = new LinkedHashMap<>();
    if (mail.getTemplateData() == null) {
      return attributes;
    }
    mail.getTemplateData()
        .forEach(
            item -> {
              if (item == null || isBlank(item.getKey()) || item.getValue() == null) {
                throw new IllegalArgumentException("Notification attribute is invalid");
              }
              if (attributes.putIfAbsent(item.getKey(), item.getValue()) != null) {
                throw new IllegalArgumentException(
                    "Duplicate notification attribute: " + item.getKey());
              }
            });
    return attributes;
  }

  private static String require(Map<String, String> attributes, String key) {
    String value = attributes.get(key);
    if (isBlank(value)) {
      throw new IllegalArgumentException("Notification attribute is missing: " + key);
    }
    return value.trim();
  }

  private static String requireBaseUrl(Map<String, String> attributes) {
    String base = require(attributes, "url");
    try {
      URI uri = URI.create(base);
      if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
          || uri.getHost() == null
          || uri.getUserInfo() != null
          || uri.getQuery() != null
          || uri.getFragment() != null) {
        throw new IllegalArgumentException("Notification url is invalid");
      }
      return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    } catch (IllegalArgumentException exception) {
      throw new IllegalArgumentException("Notification url is invalid", exception);
    }
  }
}
