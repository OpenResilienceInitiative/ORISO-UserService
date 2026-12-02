package de.caritas.cob.userservice.api.service.absence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.model.AdminAgency;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency.ConsultantAgencyBase;
import de.caritas.cob.userservice.api.port.out.AdminAgencyRepository;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.RenderedEmail;
import de.caritas.cob.userservice.api.service.email.OrisoEmailRenderer.Tone;
import de.caritas.cob.userservice.api.service.notification.AdminPanelUrl;
import de.caritas.cob.userservice.api.service.notification.TenantSystemEmailDelivery;
import de.caritas.cob.userservice.api.service.notification.TenantSystemEmailRouteService;
import de.caritas.cob.userservice.api.service.servicenotice.ServiceNoticeAudience;
import de.caritas.cob.userservice.api.service.servicenotice.ServiceNoticeAudience.MailTarget;
import de.caritas.cob.userservice.api.service.servicenotice.ServiceNoticeMailComposer;
import de.caritas.cob.userservice.api.service.servicenotice.ServiceNoticeMailComposer.Composed;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** ORISO-Frontend#2500: who is listed in the 3 January mail, and to which admin it goes. */
class AbsenceYearlyCheckTest {

  private static final String ADMIN_URL = "https://admin.example.test/admin";
  private static final TenantSystemEmailRouteService.Route ROUTE =
      new TenantSystemEmailRouteService.Route(TenantSystemEmailRouteService.Mode.OWN, "#123456");

  private final ConsultantRepository consultants = mock(ConsultantRepository.class);
  private final ConsultantAgencyRepository consultantAgencies =
      mock(ConsultantAgencyRepository.class);
  private final AdminRepository admins = mock(AdminRepository.class);
  private final AdminAgencyRepository adminAgencies = mock(AdminAgencyRepository.class);
  private final ServiceNoticeAudience audience = mock(ServiceNoticeAudience.class);
  private final ServiceNoticeMailComposer composer = mock(ServiceNoticeMailComposer.class);
  private final TenantSystemEmailDelivery delivery = mock(TenantSystemEmailDelivery.class);
  private final OrisoEmailRenderer renderer = mock(OrisoEmailRenderer.class);
  private final AbsenceYearlyCheck check =
      new AbsenceYearlyCheck(
          consultants,
          consultantAgencies,
          admins,
          adminAgencies,
          audience,
          composer,
          delivery,
          renderer,
          new AdminPanelUrl("https://admin.example.test"));

  private final List<ConsultantAgencyBase> memberships = new ArrayList<>();

  @BeforeEach
  void setUp() {
    when(renderer.fragment(AbsenceYearlyCheck.ROW_HTML))
        .thenReturn(
            "<tr><td>{{counsellorName}}</td><td>{{absentSince}}</td>"
                + "<td><a href=\"{{counsellorUrl}}\">open</a></td></tr>");
    when(renderer.fragment(AbsenceYearlyCheck.ROW_TEXT))
        .thenReturn("- {{counsellorName}}, {{absentSince}}: {{counsellorUrl}}");
    when(renderer.deliveryTone(any())).thenAnswer(call -> call.getArgument(0));
    // Like the query: only the memberships of the counsellors asked for.
    when(consultantAgencies.findByConsultantIdInAndDeleteDateIsNull(any(List.class)))
        .thenAnswer(
            call -> {
              List<String> asked = call.getArgument(0);
              return memberships.stream()
                  .filter(membership -> asked.contains(membership.getConsultantId()))
                  .toList();
            });
    when(audience.agencyAdminTarget(any()))
        .thenAnswer(
            call -> {
              Admin admin = call.getArgument(0);
              return Optional.of(new MailTarget(admin.getId() + "@centre.org", 7L, Tone.EN));
            });
    when(composer.compose(eq(AbsenceYearlyCheck.TEMPLATE), any(), anyMap(), anyMap()))
        .thenAnswer(
            call -> {
              MailTarget target = call.getArgument(1);
              return Optional.of(
                  new Composed(7L, ROUTE, target.email(), new RenderedEmail("s", "h", "t")));
            });
    when(delivery.sendConfirmed(anyLong(), any(), any(), any(), any())).thenReturn(true);
  }

  @Test
  void anAdminOfTwoAgencies_Should_GetOneMailListingBoth_ByName() {
    absent("c-1", "Zoe", "Zimmer", null, null, LocalDateTime.of(2026, 11, 30, 23, 30));
    absent("c-2", "Anna", "Adler", null, null, null);
    member("c-1", 1L);
    member("c-2", 2L);
    admin("admin-both", 1L, 2L);

    assertThat(check.run()).isEqualTo(1);

    var fragments = sentFragments("admin-both");
    // 30 Nov 23:30 UTC is 1 December in Berlin; an absence from before the column shows "–".
    assertThat(fragments.get("absentCounsellorRowsText"))
        .isEqualTo(
            "- Anna Adler, –: "
                + ADMIN_URL
                + "/users/consultants/c-2\n"
                + "- Zoe Zimmer, Dec 1, 2026: "
                + ADMIN_URL
                + "/users/consultants/c-1");
    verify(delivery)
        .sendConfirmed(
            eq(7L), eq(ROUTE), eq(AbsenceYearlyCheck.PURPOSE), eq("admin-both@centre.org"), any());
  }

  @Test
  void aDatedAbsence_Should_NotBeListed_AndAnAdminWithNobodyToList_Should_GetNoMail() {
    absent("dated", "Dora", "Dated", LocalDate.of(2026, 12, 20), LocalDate.of(2027, 1, 10), null);
    absent("open-start", "Olga", "Open", LocalDate.of(2026, 12, 20), null, null);
    absent("weekly", "Wanda", "Weekly", null, null, null);
    member("dated", 1L);
    member("open-start", 1L);
    member("weekly", 2L);
    admin("admin-1", 1L);
    admin("admin-2", 2L);

    assertThat(check.run()).isEqualTo(1);

    verify(composer, never()).compose(any(), eq(target("admin-1")), anyMap(), anyMap());
    assertThat(sentFragments("admin-2").get("absentCounsellorRowsText"))
        .startsWith("- Wanda Weekly,");
  }

  @Test
  void nobodyLongTermAbsent_Should_SendNothing() {
    when(consultants.findByAbsentIsTrueAndDeleteDateIsNull()).thenReturn(List.of());

    assertThat(check.run()).isZero();

    verify(admins, never()).findAssignedToAnAgencyByType(any());
  }

  @Test
  void oneAdminFailing_Should_NotStopTheOthers() {
    absent("c-1", "Anna", "Adler", null, null, null);
    member("c-1", 1L);
    admin("broken", 1L);
    admin("fine", 1L);
    when(composer.compose(any(), eq(target("broken")), anyMap(), anyMap()))
        .thenThrow(new IllegalStateException("tenant unavailable"));

    assertThat(check.run()).isEqualTo(1);

    verify(delivery).sendConfirmed(anyLong(), any(), any(), eq("fine@centre.org"), any());
  }

  @Test
  void aNameWithMarkup_Should_StayEscapedInTheHtmlRow_AndPlainInTheText() {
    absent("c-1", "<b>Anna", "& Co</b>", null, null, null);
    member("c-1", 1L);
    admin("admin-1", 1L);

    check.run();

    var fragments = sentFragments("admin-1");
    assertThat(fragments.get("absentCounsellorRowsHtml"))
        .contains("&lt;b&gt;Anna &amp; Co&lt;/b&gt;")
        .doesNotContain("<b>");
    assertThat(fragments.get("absentCounsellorRowsText")).startsWith("- <b>Anna & Co</b>,");
  }

  @Test
  void aValue_Should_NeverFillAPlaceholderOfItsOwn() {
    assertThat(
            AbsenceYearlyCheck.fill(
                "{{counsellorName}} {{absentSince}}",
                Map.of("counsellorName", "{{absentSince}}", "absentSince", "1 Dec"),
                false))
        .isEqualTo("{{absentSince}} 1 Dec");
  }

  @SuppressWarnings("unchecked")
  private Map<String, String> sentFragments(String adminId) {
    ArgumentCaptor<Map<String, String>> fragments = ArgumentCaptor.forClass(Map.class);
    verify(composer)
        .compose(
            eq(AbsenceYearlyCheck.TEMPLATE), eq(target(adminId)), anyMap(), fragments.capture());
    return fragments.getValue();
  }

  private static MailTarget target(String adminId) {
    return new MailTarget(adminId + "@centre.org", 7L, Tone.EN);
  }

  private final List<Consultant> absentConsultants = new ArrayList<>();
  private final List<Admin> agencyAdmins = new ArrayList<>();

  private void absent(
      String id,
      String firstName,
      String lastName,
      LocalDate start,
      LocalDate end,
      LocalDateTime since) {
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setFirstName(firstName);
    consultant.setLastName(lastName);
    consultant.setAbsent(true);
    consultant.setAbsenceStart(start);
    consultant.setAbsenceEnd(end);
    consultant.setAbsentSince(since);
    absentConsultants.add(consultant);
    when(consultants.findByAbsentIsTrueAndDeleteDateIsNull()).thenReturn(absentConsultants);
  }

  private void member(String consultantId, Long agencyId) {
    var membership = mock(ConsultantAgencyBase.class);
    when(membership.getConsultantId()).thenReturn(consultantId);
    when(membership.getAgencyId()).thenReturn(agencyId);
    memberships.add(membership);
  }

  private void admin(String id, Long... agencyIds) {
    var admin =
        Admin.builder()
            .id(id)
            .username(id)
            .firstName("First")
            .lastName("Last")
            .email(id + "@centre.org")
            .type(Admin.AdminType.AGENCY)
            .tenantId(7L)
            .build();
    agencyAdmins.add(admin);
    when(admins.findAssignedToAnAgencyByType(Admin.AdminType.AGENCY)).thenReturn(agencyAdmins);
    var agencies = new ArrayList<AdminAgency>();
    for (var agencyId : agencyIds) {
      agencies.add(AdminAgency.builder().admin(admin).agencyId(agencyId).build());
    }
    when(adminAgencies.findByAdminId(id)).thenReturn(agencies);
  }
}
