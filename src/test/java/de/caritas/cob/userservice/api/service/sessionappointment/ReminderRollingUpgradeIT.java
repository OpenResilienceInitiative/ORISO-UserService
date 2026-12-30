package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.model.PersonalReminder;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.mobilepushmessage.FirebasePushMessageService;
import de.caritas.cob.userservice.api.service.notification.TenantSystemEmailClient;
import de.caritas.cob.userservice.api.tenant.TenantFixtures;
import de.caritas.cob.userservice.api.tenant.WithTenant;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(
    properties = {
      "personal.reminder.opaque-claims-enabled=false",
      "appointment.encryption.enabled=false",
      "multitenancy.enabled=true",
      "email.branding.name=Synthetic ORISO"
    })
@ActiveProfiles("testing")
@Import(TenantFixtures.class)
@WithTenant(71L)
class ReminderRollingUpgradeIT {
  @Autowired TenantFixtures fixtures;
  @Autowired UserRepository users;
  @Autowired ReminderDispatch dispatch;
  @Autowired EntityManager db;
  @Autowired TransactionTemplate tx;
  @Autowired JdbcTemplate jdbc;
  @MockitoBean TenantService tenants;
  @MockitoBean FirebasePushMessageService firebase;
  @MockitoBean TenantSystemEmailClient mail;

  @AfterEach
  void cleanup() {
    fixtures.removeAll();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void bothSchedulerGenerationsRecognizeEachOthersPushAndMailClaims(boolean temporaryMailFailure) {
    var consultant = fixtures.consultant(71L, 72L);
    var asker = fixtures.adviceSeeker(71L);
    asker.setMobileToken("synthetic-device");
    asker.setEmail("synthetic@example.test");
    asker.setNotificationsEnabled(true);
    asker.setNotificationsSettings("{\"appointmentNotificationEnabled\":true}");
    users.save(asker);
    var session = fixtures.session(asker, 72L, consultant);
    when(tenants.getRestrictedTenantDataFresh(71L))
        .thenReturn(new RestrictedTenantDTO().id(71L).subdomain("synthetic"));
    var available = new TenantSystemEmailClient.MailContext(true, "OWN", null, true, true);
    var routes = when(mail.readMailContext(71L)).thenReturn(available);
    if (temporaryMailFailure)
      routes.thenThrow(new IllegalStateException("before handoff")).thenReturn(available);
    var start = Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(3600);
    tx.executeWithoutResult(
        status -> {
          var appointment = new SessionAppointment();
          appointment.setStartTime(start);
          appointment.setEndTime(start.plusSeconds(1800));
          appointment.setStatus(SessionAppointment.Status.SCHEDULED);
          appointment.setSession(session);
          db.persist(appointment);
          for (String person : new String[] {consultant.getId(), asker.getUserId()}) {
            var reminder = new PersonalReminder();
            reminder.setAppointment(appointment);
            reminder.setPersonId(person);
            reminder.setLeadMinutes(15);
            reminder.setEmail(true);
            reminder.setPush(true);
            if (person.equals(consultant.getId())) {
              // This participant was already notified by a legacy replica.
              reminder.setPushStart(start);
              reminder.setMailStart(start);
            }
            db.persist(reminder);
          }
        });
    dispatch.publish(start.minusSeconds(900));
    dispatch.publish(start.minusSeconds(840));
    // The old release's eligibility check must stay false for both participants on every tick.
    assertThat(
            jdbc.queryForObject(
                """
        select count(*) from personal_reminder r join session_appointment a on a.id=r.appointment_id
        where a.session_id=? and ((r.push=true and (r.push_start is null or r.push_start<>a.start_time))
        or (r.email=true and (r.mail_start is null or r.mail_start<>a.start_time)))
        """,
                Integer.class,
                session.getId()))
        .isZero();
    // In the second rollout a fully upgraded replica may already have scrubbed both markers.
    jdbc.update(
        "update personal_reminder set push_start=null,mail_start=null where person_id=?",
        asker.getUserId());
    dispatch.publish(start.minusSeconds(780));
    verify(firebase).pushAppointmentReminder(eq("synthetic-device"), anyString());
    verify(mail)
        .deliver(eq(71L), anyString(), eq("synthetic@example.test"), any(), any(UUID.class));
  }
}
