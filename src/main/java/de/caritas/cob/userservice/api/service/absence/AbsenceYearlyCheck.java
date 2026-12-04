package de.caritas.cob.userservice.api.service.absence;

import static de.caritas.cob.userservice.api.service.helper.MailService.safeFailureReason;

import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency.ConsultantAgencyBase;
import de.caritas.cob.userservice.api.port.out.AdminAgencyRepository;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.Tone;
import de.caritas.cob.userservice.api.service.notification.AdminPanelUrl;
import de.caritas.cob.userservice.api.service.notification.TenantSystemEmailDelivery;
import de.caritas.cob.userservice.api.service.servicenotice.ServiceNoticeAudience;
import de.caritas.cob.userservice.api.service.servicenotice.ServiceNoticeMailComposer;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

/**
 * ORISO-Frontend#2500: once a year every counselling-centre admin gets one mail listing the
 * counsellors of their agencies whose absence without dates is still running, so they can
 * deactivate or delete them. Such an absence extends itself every Monday and never ends on its own.
 * An admin with nobody to list gets no mail; a mail that fails is logged and the others still go.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AbsenceYearlyCheck {

  static final String TEMPLATE = "absence-yearly-check";
  static final String ROW_HTML = "absence-row.html";
  static final String ROW_TEXT = "absence-row.txt";

  /** TenantService tells purposes apart only as notification or not; this is the generic one. */
  static final TenantSystemEmailDelivery.Purpose PURPOSE =
      TenantSystemEmailDelivery.Purpose.FREE_TEXT_NOTICE;

  private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{(\\w+)}}");
  private static final String UNKNOWN = "–";

  private final @NonNull ConsultantRepository consultants;
  private final @NonNull ConsultantAgencyRepository consultantAgencies;
  private final @NonNull AdminRepository admins;
  private final @NonNull AdminAgencyRepository adminAgencies;
  private final @NonNull ServiceNoticeAudience audience;
  private final @NonNull ServiceNoticeMailComposer composer;
  private final @NonNull TenantSystemEmailDelivery delivery;
  private final @NonNull OrisoEmailRenderer renderer;
  private final @NonNull AdminPanelUrl adminPanelUrl;

  /** Sends this year's mails; returns how many were accepted for delivery. */
  public int run() {
    var absentByAgency = longTermAbsentByAgency();
    if (absentByAgency.isEmpty()) {
      return 0;
    }
    int sent = 0;
    // ponytail: no retry queue; a mail lost to SMTP is logged. Add an outbox like the planned
    // notice's if admins report missing yearly mails.
    for (var admin : admins.findAssignedToAnAgencyByType(Admin.AdminType.AGENCY)) {
      try {
        if (send(admin, absentOf(admin, absentByAgency))) {
          sent++;
        }
      } catch (RuntimeException failure) {
        log.error(
            "The yearly absence check mail failed for one admin: {}", safeFailureReason(failure));
      }
    }
    return sent;
  }

  private Map<Long, List<Consultant>> longTermAbsentByAgency() {
    Map<String, Consultant> absent =
        consultants.findByAbsentIsTrueAndDeleteDateIsNull().stream()
            .filter(consultant -> consultant.getAbsenceStart() == null)
            .filter(consultant -> consultant.getAbsenceEnd() == null)
            .collect(Collectors.toMap(Consultant::getId, Function.identity()));
    var byAgency = new HashMap<Long, List<Consultant>>();
    if (absent.isEmpty()) {
      return byAgency;
    }
    for (ConsultantAgencyBase membership :
        consultantAgencies.findByConsultantIdInAndDeleteDateIsNull(List.copyOf(absent.keySet()))) {
      byAgency
          .computeIfAbsent(membership.getAgencyId(), agency -> new ArrayList<>())
          .add(absent.get(membership.getConsultantId()));
    }
    return byAgency;
  }

  /** The counsellors of the admin's agencies, each once, by name. */
  private List<Consultant> absentOf(Admin admin, Map<Long, List<Consultant>> absentByAgency) {
    var listed = new LinkedHashMap<String, Consultant>();
    for (var agency : adminAgencies.findByAdminId(admin.getId())) {
      absentByAgency
          .getOrDefault(agency.getAgencyId(), List.of())
          .forEach(consultant -> listed.putIfAbsent(consultant.getId(), consultant));
    }
    return listed.values().stream()
        .sorted(Comparator.comparing(Consultant::getFullName, String.CASE_INSENSITIVE_ORDER))
        .toList();
  }

  private boolean send(Admin admin, List<Consultant> absent) {
    if (absent.isEmpty()) {
      return false;
    }
    var target = audience.agencyAdminTarget(admin);
    if (target.isEmpty()) {
      return false;
    }
    var tone = renderer.deliveryTone(target.get().tone());
    var values =
        Map.of(
            "absentCount",
            String.valueOf(absent.size()),
            "adminUrl",
            adminPanelUrl.value() + "/users/consultants");
    var fragments =
        Map.of(
            "absentCounsellorRowsHtml", rows(absent, ROW_HTML, tone, true),
            "absentCounsellorRowsText", rows(absent, ROW_TEXT, tone, false));
    var composed = composer.compose(TEMPLATE, target.get(), values, fragments);
    if (composed.isEmpty()) {
      return false;
    }
    var mail = composed.get();
    delivery.requireConfigured(mail.route());
    if (!delivery.sendConfirmed(
        mail.tenantId(), mail.route(), PURPOSE, mail.recipient(), mail.email())) {
      log.error(
          "The yearly absence check mail was rejected by platform SMTP for tenant {}",
          mail.tenantId());
      return false;
    }
    return true;
  }

  private String rows(List<Consultant> absent, String file, Tone tone, boolean html) {
    var row = renderer.fragment(file);
    var date =
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
            .withLocale(Locale.forLanguageTag(tone.directory().substring(0, 2)));
    var filled = new ArrayList<String>();
    for (var consultant : absent) {
      var since =
          consultant.getAbsentSince() == null
              ? UNKNOWN
              : consultant
                  .getAbsentSince()
                  .atZone(ZoneOffset.UTC)
                  .withZoneSameInstant(Consultant.ABSENCE_ZONE)
                  .format(date);
      filled.add(
          fill(
              row,
              Map.of(
                  "counsellorName",
                  consultant.getFullName(),
                  "absentSince",
                  since,
                  "counsellorUrl",
                  adminPanelUrl.value() + "/users/consultants/" + consultant.getId()),
              html));
    }
    // The text row carries no line break of its own.
    return String.join(html ? "" : "\n", filled);
  }

  /**
   * One pass over the row, so a value can never fill a placeholder of its own. The HTML row is
   * inserted verbatim by the renderer, so every value is escaped here; unknown placeholders stay
   * and the composer refuses the mail.
   */
  static String fill(String row, Map<String, String> values, boolean html) {
    Matcher matcher = PLACEHOLDER.matcher(row);
    var out = new StringBuilder();
    while (matcher.find()) {
      var value = values.getOrDefault(matcher.group(1), matcher.group(0));
      matcher.appendReplacement(
          out,
          Matcher.quoteReplacement(
              html ? HtmlUtils.htmlEscape(value, StandardCharsets.UTF_8.name()) : value));
    }
    matcher.appendTail(out);
    return out.toString();
  }
}
