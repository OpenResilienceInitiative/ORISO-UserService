package de.caritas.cob.userservice.api.service.sessionappointment;

import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.service.appointmentcrypto.AppointmentCryptoException;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import java.time.Instant;
import java.util.*;
import java.util.function.BiConsumer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Scans a fixed high-water mark by id. Only routing metadata is read across tenants. */
@Component
@RequiredArgsConstructor
@Slf4j
class ReminderScan {
  private final EntityManager db;
  private final ReminderOccurrenceKey occurrenceKey;

  void visit(TransactionTemplate tx, Instant now, BiConsumer<Candidate, Long> visit) {
    var ceiling =
        TenantContext.supplyAcrossTenants(
            () ->
                tx.execute(
                    status ->
                        db.createQuery("select max(r.id) from PersonalReminder r", Long.class)
                            .getSingleResult()));
    long cursor = 0;
    while (ceiling != null && cursor < ceiling) {
      final long after = cursor;
      var rows =
          TenantContext.supplyAcrossTenants(
              () ->
                  tx.execute(
                      status ->
                          db.createQuery(
                                  "select r.id,s.tenantId from PersonalReminder r join r.appointment a join a.session s "
                                      + "where r.id > :after and r.id <= :ceiling order by r.id",
                                  Object[].class)
                              .setParameter("after", after)
                              .setParameter("ceiling", ceiling)
                              .setMaxResults(500)
                              .getResultList()));
      if (rows.isEmpty()) return;
      var byTenant = new LinkedHashMap<Long, List<Long>>();
      for (var row : rows) {
        cursor = (Long) row[0];
        byTenant
            .computeIfAbsent(row[1] == null ? 1L : (Long) row[1], ignored -> new ArrayList<>())
            .add(cursor);
      }
      byTenant.forEach(
          (tenant, ids) ->
              TenantContext.runIn(
                  tenant,
                  () -> {
                    scanPage(tx, ids, tenant, now, visit);
                  }));
    }
  }

  // Upgrade legacy claims even for disabled channels and unreadable appointments. A compare-and-set
  // preserves a concurrent change; neither locks nor decryption of the appointment are needed here.
  private void scrubLegacyClaims(List<Long> ids, long tenant) {
    var rows =
        db.createQuery(
                """
        select r.id,a.id,r.pushStart,r.mailStart from PersonalReminder r join r.appointment a join a.session s
        where r.id in :ids and coalesce(s.tenantId,1L)=:tenant and (r.pushStart is not null or r.mailStart is not null)
        order by r.id
        """,
                Object[].class)
            .setParameter("ids", ids)
            .setParameter("tenant", tenant)
            .getResultList();
    for (var row : rows) {
      if (row[2] != null) scrubClaim((Long) row[0], (UUID) row[1], (Instant) row[2], true);
      if (row[3] != null) scrubClaim((Long) row[0], (UUID) row[1], (Instant) row[3], false);
    }
  }

  private void scrubClaim(long id, UUID appointment, Instant previous, boolean push) {
    String statement =
        push
            ? "update PersonalReminder r set r.pushClaim=:key,r.pushStart=null where r.id=:id and r.pushStart=:previous"
            : "update PersonalReminder r set r.mailClaim=:key,r.mailStart=null where r.id=:id and r.mailStart=:previous";
    db.createQuery(statement)
        .setParameter("key", occurrenceKey.forClaim(appointment, previous))
        .setParameter("id", id)
        .setParameter("previous", previous)
        .executeUpdate();
  }

  // Load the appointment entity so an appointment field decryption listener (#1884) can open its
  // start time. Select no session columns, so Hibernate does not hydrate the session and its eager
  // participant accounts for every candidate.
  private record Row(
      long id,
      SessionAppointment appointment,
      int leadMinutes,
      boolean push,
      boolean email,
      String pushClaim,
      String mailClaim) {}

  record Candidate(long id, UUID appointment) {}

  private void scanPage(
      TransactionTemplate tx,
      List<Long> ids,
      long tenant,
      Instant now,
      BiConsumer<Candidate, Long> visit) {
    List<Candidate> candidates;
    try {
      tx.executeWithoutResult(status -> scrubLegacyClaims(ids, tenant));
      candidates =
          tx.execute(
              status ->
                  db
                      .createQuery(
                          """
              select r.id,a,r.leadMinutes,r.push,r.email,r.pushClaim,r.mailClaim
              from PersonalReminder r join r.appointment a join a.session s
              where r.id in :ids and coalesce(s.tenantId,1L)=:tenant
              """,
                          Row.class)
                      .setParameter("ids", ids)
                      .setParameter("tenant", tenant)
                      .getResultList()
                      .stream()
                      .filter(r -> needsWork(r, now))
                      .map(r -> new Candidate(r.id(), r.appointment().getId()))
                      .toList());
    } catch (AppointmentCryptoException | PersistenceException | DataAccessException failure) {
      // Split a failed tenant batch in fresh transactions so a bad row cannot hold up its peers.
      if (ids.size() == 1) {
        log.error(
            "Personal reminder scan failed ({}); retrying on the next scan",
            failure.getClass().getSimpleName());
      } else {
        int middle = ids.size() / 2;
        scanPage(tx, ids.subList(0, middle), tenant, now, visit);
        scanPage(tx, ids.subList(middle, ids.size()), tenant, now, visit);
      }
      return;
    }
    for (var candidate : candidates) visit.accept(candidate, tenant);
  }

  private boolean needsWork(Row r, Instant now) {
    var a = r.appointment();
    var start = a.getStartTime();
    // Cancelled or started appointments are cleaned up at once. An archived, finished or deleted
    // conversation waits until its reminder is due, as it may be reopened before then.
    if (a.getStatus() != SessionAppointment.Status.SCHEDULED || !start.isAfter(now)) return true;
    if (start.minusSeconds(60L * r.leadMinutes()).isAfter(now)) return false;
    var key = occurrenceKey.forClaim(a.getId(), start);
    return (r.push() && !key.equals(r.pushClaim())) || (r.email() && !key.equals(r.mailClaim()));
  }
}
