package de.caritas.cob.userservice.api.service.appointmentcrypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import de.caritas.cob.userservice.api.model.AgencyInviteLink;
import de.caritas.cob.userservice.api.model.CalendarBlocker;
import de.caritas.cob.userservice.api.model.CalendarColleagueAppointment;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment;
import de.caritas.cob.userservice.api.model.CalendarMoveProposal;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Kind;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.model.SessionAppointmentSummary;
import de.caritas.cob.userservice.api.port.out.CalendarBlockerRepository;
import de.caritas.cob.userservice.api.port.out.CalendarGroupRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

/**
 * ADR-042 §4 (UserService#1880 checkpoints 4+5): with encryption on, start, end, kind and the
 * blocker note reach the database only sealed, come back unchanged, and the time finders still
 * work, now filtering in memory.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Import({AppointmentEncryptionListener.class, AppointmentFieldEncryptionIT.Keys.class})
class AppointmentFieldEncryptionIT {

  private static final Instant START = Instant.parse("2026-07-02T10:00:00Z");
  private static final Instant END = Instant.parse("2026-07-02T11:00:00Z");

  /** Imported only by this test; deliberately not a scanned configuration. */
  static class Keys {
    @Bean
    AppointmentFieldCipher fieldEncryptionItCipher() {
      var bytes = new byte[32];
      new SecureRandom().nextBytes(bytes);
      return new AppointmentFieldCipher(
          new AppointmentKeyring(
              MasterKey.of(Base64.getEncoder().encodeToString(bytes), "it"),
              new InMemoryDataKeyStore(),
              java.time.Clock.systemUTC()));
    }
  }

  @Autowired private EntityManager entityManager;
  @Autowired private SessionAppointmentRepository appointments;
  @Autowired private CalendarBlockerRepository blockers;
  @Autowired private CalendarGroupRepository groups;

  @Test
  void anAppointmentShouldBeStoredSealedAndReadBackUnchanged() {
    var session = session();
    var id = appointment(session, START, END, Status.SCHEDULED, Kind.VIDEO).getId();
    entityManager.flush();

    var row = row("session_appointment", "start_time, end_time, kind", id);
    assertThat(row).containsOnlyNulls();
    var sealed =
        row("session_appointment", "start_time_enc, end_time_enc, kind_enc, key_version", id);
    assertThat(sealed).doesNotContainNull();
    assertThat(sealed[3]).isEqualTo(1);

    entityManager.clear();
    var loaded = entityManager.find(SessionAppointment.class, id);
    assertThat(loaded.getStartTime()).isEqualTo(START);
    assertThat(loaded.getEndTime()).isEqualTo(END);
    assertThat(loaded.getKind()).isEqualTo(Kind.VIDEO);
  }

  @Test
  void readingAnAppointmentShouldNotRewriteIt() {
    var id = appointment(session(), START, END, Status.SCHEDULED, Kind.PHONE).getId();
    entityManager.flush();
    var before = (byte[]) row("session_appointment", "start_time_enc", id)[0];

    entityManager.clear();
    entityManager.find(SessionAppointment.class, id);
    entityManager.flush();

    assertThat((byte[]) row("session_appointment", "start_time_enc", id)[0]).isEqualTo(before);
  }

  @Test
  void aChangedTimeShouldBeSealedAgain() {
    var id = appointment(session(), START, END, Status.SCHEDULED, Kind.PHONE).getId();
    entityManager.flush();
    entityManager.clear();

    var loaded = entityManager.find(SessionAppointment.class, id);
    loaded.setStartTime(START.plusSeconds(1800));
    entityManager.flush();
    entityManager.clear();

    assertThat(row("session_appointment", "start_time", id)).containsOnlyNulls();
    assertThat(entityManager.find(SessionAppointment.class, id).getStartTime())
        .isEqualTo(START.plusSeconds(1800));
  }

  @Test
  void aValueCopiedToAnotherRowShouldNotOpen() {
    var session = session();
    var first = appointment(session, START, END, Status.SCHEDULED, Kind.VIDEO).getId();
    var second =
        appointment(session, START.plusSeconds(7200), END.plusSeconds(7200), Status.CANCELLED, null)
            .getId();
    entityManager.flush();
    entityManager
        .createNativeQuery(
            "UPDATE session_appointment SET start_time_enc = "
                + "(SELECT x.start_time_enc FROM (SELECT start_time_enc FROM session_appointment "
                + "WHERE id = :first) x) WHERE id = :second")
        .setParameter("first", first.toString())
        .setParameter("second", second.toString())
        .executeUpdate();
    entityManager.clear();

    var thrown = catchThrowable(() -> entityManager.find(SessionAppointment.class, second));

    assertThat(rootCauses(thrown)).hasAtLeastOneElementOfType(AppointmentCryptoException.class);
  }

  @Test
  void theTimeFindersShouldFilterTheDecryptedTimes() {
    var session = session();
    var consultantId = session.getConsultant().getId();
    appointment(session, START, END, Status.SCHEDULED, Kind.VIDEO);
    appointment(
        session, START.plusSeconds(86400), END.plusSeconds(86400), Status.SCHEDULED, Kind.CHAT);
    entityManager.flush();
    entityManager.clear();

    var found =
        appointments.findScheduledOfConsultantBetween(
            consultantId, List.of(-1L), START.minusSeconds(60), START.plusSeconds(60), null);

    assertThat(found).extracting(SessionAppointment::getKind).containsExactly(Kind.VIDEO);
    assertThat(
            appointments.findScheduledOfSessionAt(
                session.getId(), START.plusSeconds(86400), END.plusSeconds(86400)))
        .extracting(SessionAppointment::getKind)
        .containsExactly(Kind.CHAT);
  }

  @Test
  void blockerTimesAndNoteShouldBeSealed() {
    var blocker = new CalendarBlocker();
    blocker.setConsultantId("blocker-consultant");
    blocker.setTenantId(7L);
    blocker.setStartTime(START);
    blocker.setEndTime(END);
    blocker.setNote("Arzttermin");
    blocker.setSource(CalendarBlocker.Source.ORISO);
    blocker.setCreateDate(START);
    entityManager.persist(blocker);
    entityManager.flush();

    assertThat(row("calendar_blocker", "start_time, end_time, note", blocker.getId()))
        .containsOnlyNulls();
    assertThat(row("calendar_blocker", "note_enc, key_tenant_id", blocker.getId()))
        .doesNotContainNull()
        .contains(7L);
    entityManager.clear();
    assertThat(blockers.findOverlapping("blocker-consultant", START, END))
        .singleElement()
        .satisfies(b -> assertThat(b.getNote()).isEqualTo("Arzttermin"));
  }

  @Test
  void moveProposalColleagueAppointmentAndSummaryShouldBeSealed() {
    var session = session();
    var appointment = appointment(session, START, END, Status.SCHEDULED, Kind.VIDEO);
    var proposal = new CalendarMoveProposal();
    proposal.setAppointment(appointment);
    proposal.setProposerId("a");
    proposal.setApproverId("b");
    proposal.setProposedStart(START.plusSeconds(3600));
    proposal.setProposedEnd(END.plusSeconds(3600));
    proposal.setEntryStart(START);
    proposal.setEntryEnd(END);
    proposal.setStatus(CalendarMoveProposal.Status.OPEN);
    proposal.setCreatedAt(START);
    entityManager.persist(proposal);
    var colleague = new CalendarColleagueAppointment();
    colleague.setOrganizerId("a");
    colleague.setInviteeId("b");
    colleague.setStartTime(START);
    colleague.setEndTime(END);
    colleague.setKind(Kind.ONSITE);
    colleague.setStatus(CalendarColleagueAppointment.Status.PENDING);
    colleague.setCreatedAt(START);
    entityManager.persist(colleague);
    var summary = new SessionAppointmentSummary();
    summary.setSessionId(session.getId());
    summary.setTenantId(session.getTenantId());
    summary.setAppointmentCount(2);
    summary.setLastDate("2026-07-02");
    entityManager.persist(summary);
    entityManager.flush();

    assertThat(
            row(
                "calendar_move_proposal",
                "proposed_start, proposed_end, entry_start, entry_end",
                proposal.getId()))
        .containsOnlyNulls();
    assertThat(row("calendar_colleague_appointment", "start_time, kind", colleague.getId()))
        .containsOnlyNulls();
    assertThat(
            entityManager
                .createNativeQuery(
                    "SELECT last_date FROM session_appointment_summary WHERE session_id = :id")
                .setParameter("id", session.getId())
                .getSingleResult())
        .isNull();

    entityManager.clear();
    assertThat(entityManager.find(CalendarMoveProposal.class, proposal.getId()).getProposedStart())
        .isEqualTo(START.plusSeconds(3600));
    assertThat(entityManager.find(CalendarColleagueAppointment.class, colleague.getId()).getKind())
        .isEqualTo(Kind.ONSITE);
    assertThat(entityManager.find(SessionAppointmentSummary.class, session.getId()).getLastDate())
        .isEqualTo("2026-07-02");
  }

  /** UserService#1947: the free texts next to the appointment values are sealed like them. */
  @Test
  void moveReasonGroupTitleAndLinkNameAndNotesShouldBeSealed() {
    var proposal = proposal(appointment(session(), START, END, Status.SCHEDULED, Kind.VIDEO));
    proposal.setReason("Bin krank");
    entityManager.persist(proposal);
    var group = new CalendarGroupAppointment();
    group.setOwnerId("group-owner");
    group.setTenantId(7L);
    group.setStart(START);
    group.setEnd(END);
    group.setKind(Kind.VIDEO);
    group.setTitle("Trauergruppe");
    entityManager.persist(group);
    var link = link("Flyer Schule", "für Frau M.");
    entityManager.persist(link);
    entityManager.flush();

    assertThat(row("calendar_move_proposal", "reason", proposal.getId())).containsOnlyNulls();
    assertThat(row("calendar_move_proposal", "reason_enc", proposal.getId())).doesNotContainNull();
    assertThat(
            row("calendar_group_appointment", "start_time, end_time, kind, title", group.getId()))
        .containsOnlyNulls();
    assertThat(
            row(
                "calendar_group_appointment",
                "start_time_enc, end_time_enc, kind_enc, title_enc, key_tenant_id",
                group.getId()))
        .doesNotContainNull()
        .contains(7L);
    assertThat(linkRow("name, notes", link.getId())).containsOnlyNulls();
    assertThat(linkRow("name_enc, notes_enc, crypto_row_id, key_tenant_id", link.getId()))
        .doesNotContainNull()
        .contains(7L);

    entityManager.clear();
    assertThat(entityManager.find(CalendarMoveProposal.class, proposal.getId()).getReason())
        .isEqualTo("Bin krank");
    var loadedGroup = entityManager.find(CalendarGroupAppointment.class, group.getId());
    assertThat(loadedGroup.getTitle()).isEqualTo("Trauergruppe");
    assertThat(loadedGroup.getStart()).isEqualTo(START);
    assertThat(loadedGroup.getKind()).isEqualTo(Kind.VIDEO);
    assertThat(groups.owned("group-owner", START, END, 7L)).hasSize(1);
    assertThat(groups.owned("group-owner", END, END.plusSeconds(3600), 7L)).isEmpty();
    var loaded = entityManager.find(AgencyInviteLink.class, link.getId());
    assertThat(loaded.getName()).isEqualTo("Flyer Schule");
    assertThat(loaded.getNotes()).isEqualTo("für Frau M.");
  }

  /**
   * A sealed row keeps its plaintext column empty, so clearing a value must not depend on that
   * column changing.
   */
  @Test
  void clearingASealedTextShouldReachTheDatabase() {
    var link = link("Flyer Schule", "für Frau M.");
    entityManager.persist(link);
    entityManager.flush();
    entityManager.clear();

    entityManager.find(AgencyInviteLink.class, link.getId()).setNotes(null);
    entityManager.flush();
    entityManager.clear();

    assertThat(linkRow("notes, notes_enc", link.getId())).containsOnlyNulls();
    var loaded = entityManager.find(AgencyInviteLink.class, link.getId());
    assertThat(loaded.getNotes()).isNull();
    assertThat(loaded.getName()).isEqualTo("Flyer Schule");
  }

  private CalendarMoveProposal proposal(SessionAppointment appointment) {
    var proposal = new CalendarMoveProposal();
    proposal.setAppointment(appointment);
    proposal.setProposerId("a");
    proposal.setApproverId("b");
    proposal.setProposedStart(START.plusSeconds(3600));
    proposal.setProposedEnd(END.plusSeconds(3600));
    proposal.setEntryStart(START);
    proposal.setEntryEnd(END);
    proposal.setStatus(CalendarMoveProposal.Status.OPEN);
    proposal.setCreatedAt(START);
    return proposal;
  }

  private static AgencyInviteLink link(String name, String notes) {
    return AgencyInviteLink.builder()
        .token("field-encryption-it-" + UUID.randomUUID())
        .tenantId(7L)
        .linkKind("COUNSELLOR")
        .chatType("VIDEO")
        .anonymity("FULL")
        .createdByUserId("counsellor")
        .createDate(LocalDateTime.parse("2026-12-01T10:00:00"))
        .status("ACTIVE")
        .name(name)
        .notes(notes)
        .build();
  }

  private Object[] linkRow(String columns, Long id) {
    var result =
        entityManager
            .createNativeQuery("SELECT " + columns + " FROM agency_invite_link WHERE id = :id")
            .setParameter("id", id)
            .getSingleResult();
    return result instanceof Object[] values ? values : new Object[] {result};
  }

  private Session session() {
    return entityManager.find(Session.class, 1L);
  }

  private SessionAppointment appointment(
      Session session, Instant start, Instant end, Status status, Kind kind) {
    var appointment = new SessionAppointment();
    appointment.setSession(session);
    appointment.setStartTime(start);
    appointment.setEndTime(end);
    appointment.setStatus(status);
    appointment.setKind(kind);
    entityManager.persist(appointment);
    return appointment;
  }

  private Object[] row(String table, String columns, UUID id) {
    var result =
        entityManager
            .createNativeQuery("SELECT " + columns + " FROM " + table + " WHERE id = :id")
            .setParameter("id", id.toString())
            .getSingleResult();
    return result instanceof Object[] values ? values : new Object[] {result};
  }

  private static List<Throwable> rootCauses(Throwable thrown) {
    var causes = new java.util.ArrayList<Throwable>();
    for (var t = thrown; t != null; t = t.getCause()) {
      causes.add(t);
    }
    return causes;
  }
}
