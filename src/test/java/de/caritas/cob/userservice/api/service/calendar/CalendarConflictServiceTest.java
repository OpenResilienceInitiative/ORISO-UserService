package de.caritas.cob.userservice.api.service.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.CalendarBlocker;
import de.caritas.cob.userservice.api.model.CalendarBlocker.Source;
import de.caritas.cob.userservice.api.model.CalendarBookingSetting;
import de.caritas.cob.userservice.api.model.CalendarConflict;
import de.caritas.cob.userservice.api.model.CalendarConflict.Reason;
import de.caritas.cob.userservice.api.model.CalendarConflict.Status;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.port.out.CalendarBlockerRepository;
import de.caritas.cob.userservice.api.port.out.CalendarBookingSettingRepository;
import de.caritas.cob.userservice.api.port.out.CalendarConflictRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-UserService#1000: a blocker over a confirmed appointment opens a persisted conflict. */
@ExtendWith(MockitoExtension.class)
class CalendarConflictServiceTest {

  private static final String ME = "counsellor";
  private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");

  @Mock CalendarConflictRepository conflicts;
  @Mock SessionAppointmentRepository appointments;
  @Mock CalendarBlockerRepository blockers;
  @Mock CalendarBookingSettingRepository settings;

  private CalendarConflictService service;

  @BeforeEach
  void setUp() {
    service = new CalendarConflictService(conflicts, appointments, blockers, settings);
    lenient().when(conflicts.save(any())).thenAnswer(call -> call.getArgument(0));
    lenient().when(settings.findById(ME)).thenReturn(Optional.empty());
  }

  @Test
  void deadline_Should_BeTheConfiguredTimeAfterTheConflict_When_TheAppointmentIsFarAway() {
    var created = NOW;
    var start = NOW.plus(Duration.ofDays(30));

    assertThat(CalendarConflict.deadline(created, 7 * 24 * 60, start))
        .isEqualTo(NOW.plus(Duration.ofDays(7)));
  }

  @Test
  void deadline_Should_Be15MinutesBeforeTheStart_When_TheAppointmentComesFirst() {
    var start = NOW.plus(Duration.ofDays(2));

    assertThat(CalendarConflict.deadline(NOW, 7 * 24 * 60, start))
        .isEqualTo(start.minus(Duration.ofMinutes(15)));
    // The two branches meet: configured == start - 15 min.
    assertThat(CalendarConflict.deadline(NOW, 60, NOW.plus(Duration.ofMinutes(75))))
        .isEqualTo(NOW.plus(Duration.ofMinutes(60)));
  }

  @Test
  void blockerSaved_Should_OpenAConflict_WithEveryConfirmedUpcomingAppointmentItOverlaps() {
    var blocker = blocker(hours(24), hours(26));
    var overlapped = appointment(hours(25), hours(27), SessionAppointment.Status.SCHEDULED);
    var touching = appointment(hours(26), hours(27), SessionAppointment.Status.SCHEDULED);
    var request = appointment(hours(24), hours(25), SessionAppointment.Status.REQUESTED);
    when(appointments.findOwnActive(ME)).thenReturn(List.of(overlapped, touching, request));
    when(conflicts.findByBlockerIdAndStatus(blocker.getId(), Status.OPEN)).thenReturn(List.of());

    var opened = service.blockerSaved(blocker, NOW);

    assertThat(opened).hasSize(1);
    var conflict = opened.get(0);
    assertThat(conflict.getAppointmentId()).isEqualTo(overlapped.getId());
    assertThat(conflict.getBlockerId()).isEqualTo(blocker.getId());
    assertThat(conflict.getConsultantId()).isEqualTo(ME);
    assertThat(conflict.getTenantId()).isEqualTo(3L);
    assertThat(conflict.getStatus()).isEqualTo(Status.OPEN);
    assertThat(conflict.getCreateDate()).isEqualTo(NOW);
    // One week unless the counsellor set something else.
    assertThat(conflict.getResolveWithinMinutes()).isEqualTo(10080);
    // The appointment itself is left exactly as it was.
    assertThat(overlapped.getStatus()).isEqualTo(SessionAppointment.Status.SCHEDULED);
  }

  @Test
  void blockerSaved_Should_TakeTheCounsellorsOwnConflictTime() {
    var blocker = blocker(hours(24), hours(26));
    var setting = CalendarBookingSetting.defaults(ME);
    setting.setConflictMinutes(120);
    when(settings.findById(ME)).thenReturn(Optional.of(setting));
    when(appointments.findOwnActive(ME))
        .thenReturn(
            List.of(appointment(hours(25), hours(27), SessionAppointment.Status.SCHEDULED)));
    when(conflicts.findByBlockerIdAndStatus(blocker.getId(), Status.OPEN)).thenReturn(List.of());

    assertThat(service.blockerSaved(blocker, NOW).get(0).getResolveWithinMinutes()).isEqualTo(120);
  }

  @Test
  void blockerSaved_Should_ChangeNothing_When_TheConflictIsAlreadyOpen() {
    var blocker = blocker(hours(24), hours(26));
    var appointment = appointment(hours(25), hours(27), SessionAppointment.Status.SCHEDULED);
    var existing = conflict(blocker, appointment);
    when(appointments.findOwnActive(ME)).thenReturn(List.of(appointment));
    when(conflicts.findByBlockerIdAndStatus(blocker.getId(), Status.OPEN))
        .thenReturn(List.of(existing));

    var open = service.blockerSaved(blocker, NOW.plusSeconds(60));

    assertThat(open).containsExactly(existing);
    assertThat(existing.getCreateDate()).isEqualTo(NOW);
    verify(conflicts, never()).save(any());
  }

  @Test
  void blockerSaved_Should_CloseTheConflict_When_TheMovedBlockerNoLongerOverlaps() {
    var blocker = blocker(hours(40), hours(41));
    var appointment = appointment(hours(25), hours(27), SessionAppointment.Status.SCHEDULED);
    var existing = conflict(blocker, appointment);
    when(appointments.findOwnActive(ME)).thenReturn(List.of(appointment));
    when(conflicts.findByBlockerIdAndStatus(blocker.getId(), Status.OPEN))
        .thenReturn(List.of(existing));

    assertThat(service.blockerSaved(blocker, NOW.plusSeconds(60))).isEmpty();

    assertThat(existing.getStatus()).isEqualTo(Status.RESOLVED);
    assertThat(existing.getReason()).isEqualTo(Reason.NO_LONGER_OVERLAPPING);
    assertThat(existing.getCloseDate()).isEqualTo(NOW.plusSeconds(60));
  }

  @Test
  void blockerSaved_Should_IgnoreAnAppointmentThatHasStarted_AndImportedBusyTimes() {
    var blocker = blocker(NOW.minusSeconds(600), hours(2));
    when(appointments.findOwnActive(ME))
        .thenReturn(
            List.of(
                appointment(NOW.minusSeconds(300), hours(1), SessionAppointment.Status.SCHEDULED)));
    when(conflicts.findByBlockerIdAndStatus(blocker.getId(), Status.OPEN)).thenReturn(List.of());
    var imported = blocker(hours(24), hours(26));
    imported.setSource(Source.EXTERNAL);

    assertThat(service.blockerSaved(blocker, NOW)).isEmpty();
    assertThat(service.blockerSaved(imported, NOW)).isEmpty();
    verify(conflicts, never()).save(any());
  }

  /** Review of #1978: a case handed over is no longer in conflict with the old blocker. */
  @Test
  void why_Should_SayCounsellorChanged_When_TheCaseWentToAnotherCounsellor() {
    var blocker = blocker(hours(24), hours(26));
    var appointment = appointment(hours(25), hours(27), SessionAppointment.Status.SCHEDULED);

    assertThat(CalendarConflictService.why(appointment, blocker)).isNull();

    appointment.setSession(sessionOf("successor"));
    assertThat(CalendarConflictService.why(appointment, blocker))
        .isEqualTo(Reason.COUNSELLOR_CHANGED);

    appointment.getSession().setConsultant(null);
    assertThat(CalendarConflictService.why(appointment, blocker))
        .isEqualTo(Reason.COUNSELLOR_CHANGED);
  }

  @Test
  void blockerRemoved_Should_ResolveItsOpenConflicts() {
    var blocker = blocker(hours(24), hours(26));
    var existing =
        conflict(blocker, appointment(hours(25), hours(27), SessionAppointment.Status.SCHEDULED));
    when(conflicts.findByBlockerIdAndStatus(blocker.getId(), Status.OPEN))
        .thenReturn(List.of(existing));

    service.blockerRemoved(blocker.getId(), NOW);

    assertThat(existing.getStatus()).isEqualTo(Status.RESOLVED);
    assertThat(existing.getReason()).isEqualTo(Reason.BLOCKER_REMOVED);
  }

  @Test
  void openOf_Should_OnlyShowConflictsThatStillHold_WithTheirDeadline() {
    var blocker = blocker(hours(24), hours(26));
    var holding = appointment(hours(25), hours(27), SessionAppointment.Status.SCHEDULED);
    var movedAway = appointment(hours(50), hours(51), SessionAppointment.Status.SCHEDULED);
    var cancelled = appointment(hours(25), hours(27), SessionAppointment.Status.CANCELLED);
    when(conflicts.findByConsultantIdAndStatus(ME, Status.OPEN))
        .thenReturn(
            List.of(
                conflict(blocker, holding),
                conflict(blocker, movedAway),
                conflict(blocker, cancelled)));
    // A cancelled appointment is no longer among the counsellor's active ones.
    when(appointments.findOwnActive(ME)).thenReturn(List.of(holding, movedAway));
    when(blockers.findOfConsultant(ME)).thenReturn(List.of(blocker));

    var open = service.openOf(ME);

    assertThat(open).hasSize(1);
    assertThat(open.get(0).appointment()).isSameAs(holding);
    // 25 h away: 15 minutes before the start comes before one week after the conflict.
    assertThat(open.get(0).deadline()).isEqualTo(hours(25).minus(Duration.ofMinutes(15)));
  }

  private static Instant hours(long hours) {
    return NOW.plus(Duration.ofHours(hours));
  }

  private static CalendarBlocker blocker(Instant start, Instant end) {
    var blocker = new CalendarBlocker();
    blocker.setId(UUID.randomUUID());
    blocker.setConsultantId(ME);
    blocker.setTenantId(3L);
    blocker.setSource(Source.ORISO);
    blocker.setStartTime(start);
    blocker.setEndTime(end);
    return blocker;
  }

  private static SessionAppointment appointment(
      Instant start, Instant end, SessionAppointment.Status status) {
    var appointment = new SessionAppointment();
    appointment.setId(UUID.randomUUID());
    appointment.setStartTime(start);
    appointment.setEndTime(end);
    appointment.setStatus(status);
    appointment.setSession(sessionOf(ME));
    return appointment;
  }

  private static de.caritas.cob.userservice.api.model.Session sessionOf(String consultantId) {
    var consultant = new de.caritas.cob.userservice.api.model.Consultant();
    consultant.setId(consultantId);
    var session = new de.caritas.cob.userservice.api.model.Session();
    session.setConsultant(consultant);
    return session;
  }

  private static CalendarConflict conflict(
      CalendarBlocker blocker, SessionAppointment appointment) {
    var conflict = new CalendarConflict();
    conflict.setId(UUID.randomUUID());
    conflict.setConsultantId(ME);
    conflict.setBlockerId(blocker.getId());
    conflict.setAppointmentId(appointment.getId());
    conflict.setStatus(Status.OPEN);
    conflict.setResolveWithinMinutes(CalendarConflict.DEFAULT_RESOLVE_WITHIN_MINUTES);
    conflict.setCreateDate(NOW);
    return conflict;
  }
}
