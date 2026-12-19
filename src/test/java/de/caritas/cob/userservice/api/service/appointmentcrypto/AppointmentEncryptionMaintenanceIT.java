package de.caritas.cob.userservice.api.service.appointmentcrypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.caritas.cob.userservice.api.model.AgencyInviteLink;
import de.caritas.cob.userservice.api.model.CalendarConsultationOnce;
import de.caritas.cob.userservice.api.model.CalendarConsultationOnceBlocker;
import de.caritas.cob.userservice.api.model.CalendarMoveProposal;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR-042 §4 (UserService#1880): the maintenance job seals plaintext rows with their own tenant's
 * key, re-seals them after a rotation and removes the old key version only after its grace period.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({AppointmentEncryptionListener.class, AppointmentEncryptionMaintenanceIT.Keys.class})
class AppointmentEncryptionMaintenanceIT {

  private static final long TENANT = 5L;
  private static final BlockerFingerprint FINGERPRINT = BlockerFingerprint.withKey(new byte[32]);

  static final class MovableClock extends Clock {
    private Instant now = Instant.parse("2026-12-07T10:00:00Z");

    void advance(Duration duration) {
      now = now.plus(duration);
    }

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  /** Imported only by this test; deliberately not a scanned configuration. */
  static class Keys {
    @Bean
    MovableClock maintenanceItClock() {
      return new MovableClock();
    }

    @Bean
    InMemoryDataKeyStore maintenanceItKeyStore() {
      return new InMemoryDataKeyStore();
    }

    @Bean
    AppointmentKeyring maintenanceItKeyring(InMemoryDataKeyStore store, MovableClock clock) {
      var bytes = new byte[32];
      new SecureRandom().nextBytes(bytes);
      return new AppointmentKeyring(
          MasterKey.of(Base64.getEncoder().encodeToString(bytes), "it"), store, clock);
    }

    @Bean
    AppointmentFieldCipher maintenanceItCipher(AppointmentKeyring keyring) {
      return new AppointmentFieldCipher(keyring);
    }
  }

  @Autowired private EntityManager entityManager;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private AppointmentKeyring keyring;
  @Autowired private InMemoryDataKeyStore store;
  @Autowired private MovableClock clock;

  @Test
  void plaintextRowsShouldBeSealedWithTheirTenantReSealedAfterARotationAndOldKeysRemovedLate() {
    var id = UUID.randomUUID();
    inTransaction(
        () -> {
          entityManager
              .createNativeQuery("UPDATE session SET tenant_id = :tenant WHERE id = 1")
              .setParameter("tenant", TENANT)
              .executeUpdate();
          entityManager
              .createNativeQuery(
                  "INSERT INTO session_appointment (id, session_id, start_time, end_time, "
                      + "status, kind, auto_declined, notice_pending, stat_recorded) VALUES "
                      + "(:id, 1, '2026-12-08 10:00:00', '2026-12-08 11:00:00', 'SCHEDULED', "
                      + "'VIDEO', false, false, false)")
              .setParameter("id", id.toString())
              .executeUpdate();
        });
    var plaintextStart = startOf(id);
    var maintenance =
        new AppointmentEncryptionMaintenance(
            entityManager, transactionManager, keyring, clock, Duration.ofDays(2), FINGERPRINT);

    assertThat(maintenance.run(1000).sealed()).isGreaterThanOrEqualTo(1);
    assertThat(keyOf(id)).containsExactly(TENANT, 1);
    assertThat(startOf(id)).isEqualTo(plaintextStart);

    keyring.rotate(TENANT);
    var afterRotation = maintenance.run(1000);
    assertThat(keyOf(id)).containsExactly(TENANT, 2);
    assertThat(afterRotation.removedKeyVersions()).isZero();
    assertThat(store.versions(TENANT)).containsExactly(1, 2);

    clock.advance(Duration.ofDays(3));
    assertThat(maintenance.run(1000).removedKeyVersions()).isEqualTo(1);
    assertThat(store.versions(TENANT)).containsExactly(2);
    assertThat(startOf(id)).isEqualTo(plaintextStart);

    inTransaction(
        () ->
            entityManager
                .createNativeQuery("DELETE FROM session_appointment WHERE id = :id")
                .setParameter("id", id.toString())
                .executeUpdate());
  }

  /**
   * An unopened direct invitation's appointment has no conversation yet: it is sealed for the
   * tenant of its invitation link, as a new one is when it is written, not under the shared default
   * key (CodeRabbit on #1884).
   */
  @Test
  void anUnopenedInvitationsAppointmentShouldBeSealedWithTheTenantOfItsLink() {
    var id = UUID.randomUUID();
    inTransaction(
        () -> {
          entityManager
              .createNativeQuery(
                  "INSERT INTO session_appointment (id, session_id, start_time, end_time, "
                      + "status, kind, auto_declined, notice_pending, stat_recorded) VALUES "
                      + "(:id, NULL, '2026-12-08 10:00:00', '2026-12-08 11:00:00', 'SCHEDULED', "
                      + "'VIDEO', false, false, false)")
              .setParameter("id", id.toString())
              .executeUpdate();
          entityManager.persist(
              de.caritas.cob.userservice.api.model.AgencyInviteLink.builder()
                  .token("maintenance-it-" + id)
                  .tenantId(TENANT)
                  .linkKind("DIRECT")
                  .chatType("SINGLE")
                  .anonymity("NAMED")
                  .createdByUserId("counsellor")
                  .createDate(java.time.LocalDateTime.parse("2026-12-01T10:00:00"))
                  .status("ACTIVE")
                  .appointmentId(id)
                  .knock(true)
                  .build());
        });
    var maintenance =
        new AppointmentEncryptionMaintenance(
            entityManager, transactionManager, keyring, clock, Duration.ofDays(2), FINGERPRINT);

    maintenance.run(1000);

    assertThat(keyOf(id)).containsExactly(TENANT, keyring.current(TENANT).version());
    inTransaction(
        () -> {
          entityManager
              .createNativeQuery("DELETE FROM agency_invite_link WHERE appointment_id = :id")
              .setParameter("id", id.toString())
              .executeUpdate();
          entityManager
              .createNativeQuery("DELETE FROM session_appointment WHERE id = :id")
              .setParameter("id", id.toString())
              .executeUpdate();
        });
  }

  /**
   * A row sealed before a column joined the encryption (UserService#1947) still holds that column
   * in plaintext: the run seals it although the row already has a key version.
   */
  @Test
  void aSealedRowWithANewlyEncryptedColumnInPlaintextShouldBeSealedAgain() {
    var ids = new UUID[2];
    inTransaction(
        () -> {
          var appointment = new SessionAppointment();
          appointment.setSession(entityManager.find(Session.class, 1L));
          appointment.setStartTime(Instant.parse("2026-12-08T10:00:00Z"));
          appointment.setEndTime(Instant.parse("2026-12-08T11:00:00Z"));
          appointment.setStatus(SessionAppointment.Status.SCHEDULED);
          appointment.setKind(SessionAppointment.Kind.VIDEO);
          entityManager.persist(appointment);
          var proposal = new CalendarMoveProposal();
          proposal.setAppointment(appointment);
          proposal.setProposerId("a");
          proposal.setApproverId("b");
          proposal.setProposedStart(Instant.parse("2026-12-08T12:00:00Z"));
          proposal.setProposedEnd(Instant.parse("2026-12-08T13:00:00Z"));
          proposal.setEntryStart(appointment.getStartTime());
          proposal.setEntryEnd(appointment.getEndTime());
          proposal.setStatus(CalendarMoveProposal.Status.OPEN);
          proposal.setCreatedAt(Instant.parse("2026-12-07T10:00:00Z"));
          entityManager.persist(proposal);
          ids[0] = appointment.getId();
          ids[1] = proposal.getId();
        });
    // As the previous release left it: times sealed, the reason in plaintext.
    inTransaction(
        () ->
            entityManager
                .createNativeQuery(
                    "UPDATE calendar_move_proposal SET reason = 'Bin krank' WHERE id = :id")
                .setParameter("id", ids[1].toString())
                .executeUpdate());
    var maintenance =
        new AppointmentEncryptionMaintenance(
            entityManager, transactionManager, keyring, clock, Duration.ofDays(2), FINGERPRINT);

    maintenance.run(1000);

    var row =
        (Object[])
            entityManager
                .createNativeQuery(
                    "SELECT reason, reason_enc FROM calendar_move_proposal WHERE id = :id")
                .setParameter("id", ids[1].toString())
                .getSingleResult();
    assertThat(row[0]).isNull();
    assertThat(row[1]).isNotNull();
    String reason =
        new TransactionTemplate(transactionManager)
            .execute(s -> entityManager.find(CalendarMoveProposal.class, ids[1]).getReason());
    assertThat(reason).isEqualTo("Bin krank");
    inTransaction(
        () ->
            entityManager
                .createNativeQuery("DELETE FROM session_appointment WHERE id = :id")
                .setParameter("id", ids[0].toString())
                .executeUpdate());
  }

  /**
   * An invite link an older release inserted after the migration has no crypto_row_id
   * (UserService#1947): the run gives it one and seals its name and notes.
   */
  @Test
  void anInviteLinkWithoutCryptoRowIdShouldGetOneAndBeSealed() {
    var link =
        AgencyInviteLink.builder()
            .token("maintenance-it-" + UUID.randomUUID())
            .tenantId(TENANT)
            .linkKind("COUNSELLOR")
            .chatType("VIDEO")
            .anonymity("FULL")
            .createdByUserId("counsellor")
            .createDate(LocalDateTime.parse("2026-12-01T10:00:00"))
            .status("ACTIVE")
            .build();
    inTransaction(() -> entityManager.persist(link));
    // As the previous release writes it: plaintext name and notes, no crypto_row_id, no key.
    inTransaction(
        () ->
            entityManager
                .createNativeQuery(
                    "UPDATE agency_invite_link SET name = 'Flyer Schule', notes = 'für Frau M.', "
                        + "name_enc = NULL, notes_enc = NULL, crypto_row_id = NULL, "
                        + "key_tenant_id = NULL, key_version = NULL WHERE id = :id")
                .setParameter("id", link.getId())
                .executeUpdate());
    var maintenance =
        new AppointmentEncryptionMaintenance(
            entityManager, transactionManager, keyring, clock, Duration.ofDays(2), FINGERPRINT);

    maintenance.run(1000);

    var row =
        (Object[])
            entityManager
                .createNativeQuery(
                    "SELECT name, notes, name_enc, notes_enc, crypto_row_id, key_tenant_id, "
                        + "key_version FROM agency_invite_link WHERE id = :id")
                .setParameter("id", link.getId())
                .getSingleResult();
    assertThat(row[0]).isNull();
    assertThat(row[1]).isNull();
    assertThat(new Object[] {row[2], row[3], row[4], row[5], row[6]}).doesNotContainNull();
    assertThat(((Number) row[5]).longValue()).isEqualTo(TENANT);
    var loaded =
        new TransactionTemplate(transactionManager)
            .execute(
                s -> {
                  entityManager.clear();
                  return entityManager.find(AgencyInviteLink.class, link.getId());
                });
    assertThat(loaded.getName()).isEqualTo("Flyer Schule");
    assertThat(loaded.getNotes()).isEqualTo("für Frau M.");
    inTransaction(
        () ->
            entityManager
                .createNativeQuery("DELETE FROM agency_invite_link WHERE id = :id")
                .setParameter("id", link.getId())
                .executeUpdate());
  }

  /** A summary whose only plaintext is the deleted appointment's date is sealed too. */
  @Test
  void aSummaryWithOnlyAPurgedDateInPlaintextShouldBeSealed() {
    inTransaction(
        () ->
            entityManager
                .createNativeQuery(
                    "INSERT INTO session_appointment_summary (session_id, appointment_count, "
                        + "purged_last_date) VALUES (1, 1, '2026-03-10')")
                .executeUpdate());
    var maintenance =
        new AppointmentEncryptionMaintenance(
            entityManager, transactionManager, keyring, clock, Duration.ofDays(2), FINGERPRINT);

    maintenance.run(1000);

    var row =
        (Object[])
            entityManager
                .createNativeQuery(
                    "SELECT purged_last_date, key_version FROM session_appointment_summary "
                        + "WHERE session_id = 1")
                .getSingleResult();
    assertThat(row[0]).isNull();
    assertThat(row[1]).isNotNull();
    inTransaction(
        () ->
            entityManager
                .createNativeQuery("DELETE FROM session_appointment_summary WHERE session_id = 1")
                .executeUpdate());
  }

  /** A one-off's released-over blocker stored with plaintext times gets its fingerprint instead. */
  @Test
  void aOnceBlockerInPlaintextShouldGetItsFingerprintAndLoseItsTimes() {
    var blockerId = UUID.randomUUID();
    var start = Instant.parse("2026-12-08T09:30:00Z");
    var end = Instant.parse("2026-12-08T10:30:00Z");
    var once = new CalendarConsultationOnce();
    once.setConsultantId(UUID.randomUUID().toString());
    once.setStartAt(Instant.parse("2026-12-08T09:00:00Z"));
    once.setEndAt(Instant.parse("2026-12-08T11:00:00Z"));
    once.setOverBlocker(true);
    once.getReleasedOver().add(new CalendarConsultationOnceBlocker(blockerId, start, end, null));
    inTransaction(() -> entityManager.persist(once));

    var maintenance =
        new AppointmentEncryptionMaintenance(
            entityManager, transactionManager, keyring, clock, Duration.ofDays(2), FINGERPRINT);
    assertThat(maintenance.run(1000).sealed()).isGreaterThanOrEqualTo(1);
    assertThat(maintenance.run(1000).sealed()).as("nothing left").isZero();

    var row =
        (Object[])
            entityManager
                .createNativeQuery(
                    "SELECT start_time, end_time, fingerprint FROM "
                        + "calendar_consultation_once_blocker WHERE blocker_id = :id")
                .setParameter("id", blockerId.toString())
                .getSingleResult();
    assertThat(row[0]).isNull();
    assertThat(row[1]).isNull();
    assertThat(row[2]).isNotNull();
    var reloaded =
        new TransactionTemplate(transactionManager)
            .execute(
                status -> {
                  entityManager.clear();
                  return entityManager.find(CalendarConsultationOnce.class, once.getId());
                });
    assertThat(reloaded.isReleasedOver(blockerId.toString(), start, end, FINGERPRINT)).isTrue();
    assertThat(
            reloaded.isReleasedOver(
                blockerId.toString(), start, end.plus(Duration.ofMinutes(15)), FINGERPRINT))
        .as("moved since")
        .isFalse();
    inTransaction(
        () ->
            entityManager.remove(entityManager.find(CalendarConsultationOnce.class, once.getId())));
  }

  @Test
  void aRetiredKeyGraceOfZeroShouldStopTheStart() {
    assertThatThrownBy(
            () ->
                new AppointmentEncryptionMaintenance(
                    entityManager, transactionManager, keyring, clock, Duration.ZERO, FINGERPRINT))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("retired-key-grace");
  }

  /** The grace must outlast any write transaction that may still hold the version. */
  @Test
  void aRetiredKeyGraceShorterThanADayShouldStopTheStart() {
    assertThatThrownBy(
            () ->
                new AppointmentEncryptionMaintenance(
                    entityManager,
                    transactionManager,
                    keyring,
                    clock,
                    Duration.ofHours(23),
                    FINGERPRINT))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("retired-key-grace");
  }

  private Object[] keyOf(UUID id) {
    var row =
        (Object[])
            entityManager
                .createNativeQuery(
                    "SELECT key_tenant_id, key_version FROM session_appointment WHERE id = :id")
                .setParameter("id", id.toString())
                .getSingleResult();
    return new Object[] {((Number) row[0]).longValue(), ((Number) row[1]).intValue()};
  }

  private Instant startOf(UUID id) {
    return new TransactionTemplate(transactionManager)
        .execute(
            status -> {
              entityManager.clear();
              return entityManager.find(SessionAppointment.class, id).getStartTime();
            });
  }

  private void inTransaction(Runnable work) {
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              work.run();
            });
  }
}
