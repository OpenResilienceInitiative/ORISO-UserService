package de.caritas.cob.userservice.api.service.sessionappointment;

import static de.caritas.cob.userservice.api.helper.EmailNotificationUtils.deserializeNotificationSettingsOrDefaultIfNull;

import de.caritas.cob.userservice.api.model.*;
import de.caritas.cob.userservice.api.service.mobilepushmessage.FirebasePushMessageService;
import de.caritas.cob.userservice.api.service.notification.AskerNotificationChannelPolicy;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.accountinactivity.AccountInactivityService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
@Slf4j
public class ReminderDispatch {
  private final EntityManager db;
  private final PlatformTransactionManager transactions;
  private final FirebasePushMessageService firebase;
  private final EventNotificationService events;
  private final ReminderOccurrenceKey occurrenceKey;
  private final ReminderMail mail;
  private final AccountInactivityService lifecycle;

  @Scheduled(cron = "${personal.reminder.cron:0 * * * * ?}")
  public void tick() {
    publish(Instant.now());
  }

  public void publish(Instant now) {
    var tx = new TransactionTemplate(transactions);
    long cursor = 0;
    while (true) {
      final long after = cursor;
      var rows =
          TenantContext.supplyAcrossTenants(
              () ->
                  tx.execute(
                      status ->
                          db.createQuery(
                                  """
 select r.id,a.id,s.tenantId from PersonalReminder r join r.appointment a join a.session s
 where r.id > :after and (a.status <> 'SCHEDULED' or a.startTime <= :now or
 (((r.push = true and (r.pushStart is null or r.pushStart <> a.startTime))
 or (r.email = true and (r.mailStart is null or r.mailStart <> a.startTime)))
 and timestampadd(minute,-r.leadMinutes,a.startTime) <= :now))
 order by r.id
 """,
                                  Object[].class)
                              .setParameter("after", after)
                              .setParameter("now", now)
                              .setMaxResults(500)
                              .getResultList()));
      if (rows.isEmpty()) return;
      for (var row : rows) {
        long id = (Long) row[0];
        cursor = id;
        UUID appointment = (UUID) row[1];
        long tenant = row[2] == null ? 1L : (Long) row[2];
        for (var channel : Channel.values()) {
          try {
            TenantContext.runIn(
                tenant,
                () -> {
                  // Policy lookup failures roll back only this channel. Commit the claim
                  // before handing off. A crash or ambiguous transport result cannot be
                  // safely retried without provider idempotency.
                  var preflight =
                      channel == Channel.MAIL ? tx.execute(status -> preflight(id, tenant)) : null;
                  if (channel == Channel.MAIL && preflight == null) return;
                  var claim =
                      tx.execute(status -> claim(id, appointment, now, tenant, channel, preflight));
                  if (claim != null) deliver(tx, id, appointment, claim, tenant);
                });
          } catch (RuntimeException failure) {
            log.warn(
                "Personal {} reminder failed ({})", channel, failure.getClass().getSimpleName());
          }
        }
      }
      if (rows.size() < 500) return;
    }
  }

  private enum Channel {
    PUSH,
    MAIL
  }

  private record Claim(Instant start, String address) {}

  // Tenant policy and routing require network calls. Do them outside both row locks.
  private Claim preflight(long id, long tenant) {
    var r = db.find(PersonalReminder.class, id);
    if (r == null || !r.isEmail() || !PersonalReminders.active(r.getAppointment())) return null;
    var start = r.getAppointment().getStartTime();
    if (start.equals(r.getMailStart())) return null;
    var recipient = recipient(r, tenant);
    if (recipient == null) return null;
    var prepared =
        mail.prepare(r, tenant, recipient.consultant(), recipient.path(), recipient.title());
    return prepared == null ? null : new Claim(start, prepared.address());
  }

  private PersonalReminder locked(long id, UUID appointment) {
    if (db.find(SessionAppointment.class, appointment, LockModeType.PESSIMISTIC_WRITE) == null)
      return null;
    return db.find(PersonalReminder.class, id, LockModeType.PESSIMISTIC_WRITE);
  }

  private Claim claim(
      long id, UUID appointment, Instant now, long tenant, Channel channel, Claim preflight) {
    var r = locked(id, appointment);
    if (r == null) return null;
    var a = r.getAppointment();
    var start = a.getStartTime();
    if (!PersonalReminders.active(a) || !start.isAfter(now)) {
      db.remove(r);
      return null;
    }
    var due = start.minusSeconds(60L * r.getLeadMinutes());
    if (due.isAfter(now)) return null;
    if (channel == Channel.PUSH
        ? (!r.isPush() || start.equals(r.getPushStart()))
        : (!r.isEmail() || start.equals(r.getMailStart()))) return null;
    var recipient = recipient(r, tenant);
    if (recipient == null) return null;
    if (channel == Channel.MAIL) {
      if (!start.equals(preflight.start())) return null;
      r.setMailStart(start);
      return preflight;
    }
    // The inbox reminder is due even while the device transport is starting.
    events.recordPersonalReminder(
        occurrenceKey.forStart(appointment, start),
        r.getPersonId(),
        recipient.title(),
        recipient.path(),
        a.getSession().getId(),
        tenant);
    if (firebase.isAwaitingInitialization()) return null;
    r.setPushStart(start);
    return new Claim(start, null);
  }

  private record Recipient(boolean consultant, String path, String title) {}

  private Recipient recipient(PersonalReminder r, long tenant) {
    var a = r.getAppointment();
    var s = a.getSession();
    if ((s.getTenantId() == null ? 1L : s.getTenantId()) != tenant) return null;
    var person = r.getPersonId();
    boolean consultant = PersonalReminders.participant(s, person, true);
    if (!consultant && !PersonalReminders.participant(s, person, false)) return null;
    if (lifecycle
        .snapshot(person)
        .map(account -> account.status() != AccountInactivityService.Status.ACTIVE)
        .orElse(false)) return null;
    var path =
        (consultant ? "/sessions/consultant/sessionView/session/" : "/sessions/user/view/session/")
            + s.getId();
    var language = consultant ? s.getConsultant().getLanguageCode() : s.getUser().getLanguageCode();
    var title =
        switch (String.valueOf(language)) {
          case "en" -> "Appointment reminder";
          case "fr" -> "Rappel de rendez-vous";
          case "tr" -> "Randevu hatırlatması";
          case "ru" -> "Напоминание о встрече";
          case "ti" -> "መዘኻኸሪ ቆጸራ";
          default -> "Terminerinnerung";
        };
    return new Recipient(consultant, path, title);
  }

  // These local values determined the address, content and eligibility of the prepared mail.
  private record MailTarget(
      Recipient recipient,
      String address,
      boolean appointmentMailEnabled,
      ConversationType modality) {}

  private MailTarget mailTarget(PersonalReminder r, Recipient recipient) {
    var s = r.getAppointment().getSession();
    NotificationsAware account = recipient.consultant() ? s.getConsultant() : s.getUser();
    return new MailTarget(
        recipient,
        recipient.consultant() ? s.getConsultant().getEmail() : s.getUser().getEmail(),
        account.isNotificationsEnabled()
            && deserializeNotificationSettingsOrDefaultIfNull(account)
                .isAppointmentNotificationEnabled(),
        AskerNotificationChannelPolicy.conversationType(s));
  }

  private boolean confirmMailHandoff(
      long id, UUID appointment, Claim claim, long tenant, MailTarget prepared) {
    var r = locked(id, appointment);
    if (r == null || !claim.start().equals(r.getMailStart())) return false;
    var a = r.getAppointment();
    if (prepared != null
        && r.isEmail()
        && PersonalReminders.active(a)
        && claim.start().equals(a.getStartTime())) {
      var current = recipient(r, tenant);
      if (current != null && prepared.equals(mailTarget(r, current))) return true;
    }
    // No provider has seen this attempt. A later scan can prepare the same occurrence
    // again using the new address, language and policy. The current scan has passed this ID.
    r.setMailStart(null);
    return false;
  }

  private record Handoff(Runnable send, MailTarget mailTarget) {}

  private void deliver(
      TransactionTemplate tx, long id, UUID appointment, Claim claim, long tenant) {
    Handoff handoff;
    try {
      handoff = tx.execute(status -> prepareHandoff(id, claim, tenant));
      // Read in a fresh transaction after remote policy/route preparation. The provider call
      // below runs only after the appointment and reminder locks have been released.
      if (claim.address() != null
          && !tx.execute(
              status ->
                  confirmMailHandoff(
                      id,
                      appointment,
                      claim,
                      tenant,
                      handoff == null ? null : handoff.mailTarget()))) return;
    } catch (RuntimeException failure) {
      // No provider has been called. Only a known pre-handoff mail failure
      // can safely release its claim. The inbox push already committed.
      if (claim.address() != null)
        tx.executeWithoutResult(
            status -> {
              var r = locked(id, appointment);
              if (r != null && claim.start().equals(r.getMailStart())) r.setMailStart(null);
            });
      throw failure;
    }
    if (handoff != null && claim.start().isAfter(Instant.now())) handoff.send().run();
  }

  private Handoff prepareHandoff(long id, Claim claim, long tenant) {
    var r = db.find(PersonalReminder.class, id);
    if (r == null) return null;
    var start = claim.start();
    var a = r.getAppointment();
    if (!PersonalReminders.active(a) || !start.equals(a.getStartTime())) return null;
    var recipient = recipient(r, tenant);
    if (recipient == null) return null;
    var s = a.getSession();

    boolean consultant = recipient.consultant();
    var path = recipient.path();
    var title = recipient.title();
    if (claim.address() != null) {
      if (!r.isEmail() || !start.equals(r.getMailStart())) return null;
      var target = mailTarget(r, recipient);
      var fresh = mail.prepare(r, tenant, consultant, path, title);
      if (fresh != null && claim.address().equals(fresh.address()) && start.isAfter(Instant.now()))
        return new Handoff(mail.prepareHandoff(tenant, fresh), target);
      return null;
    }
    if (r.isPush() && start.equals(r.getPushStart())) {
      var tokens = new HashSet<String>();
      if (consultant) {
        s.getConsultant()
            .getConsultantMobileTokens()
            .forEach(token -> tokens.add(token.getMobileAppToken()));
      } else {
        tokens.add(s.getUser().getMobileToken());
        s.getUser().getUserMobileTokens().forEach(token -> tokens.add(token.getMobileAppToken()));
      }
      return new Handoff(
          () ->
              tokens.stream()
                  .filter(token -> token != null && !token.isBlank())
                  .forEach(token -> firebase.pushAppointmentReminder(token, title)),
          null);
    }
    return null;
  }
}
