package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.DirectInvitationMemberRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.CaseHandoverService;
import de.caritas.cob.userservice.api.service.appointmentdelegation.AppointmentDelegationService;
import de.caritas.cob.userservice.api.service.calendar.CounsellorFreeTime;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * ORISO-Frontend#2712: a colleague the absent counsellor lets manage her appointments cancels one,
 * without becoming a participant of the conversation for anything else.
 */
@ExtendWith(MockitoExtension.class)
class SessionAppointmentServiceDelegateCancelTest {

  private static final Long SESSION_ID = 4711L;
  private static final Long AGENCY_ID = 1L;
  private static final String MARGE = "marge";
  private static final String HERB = "herb";
  private static final UUID APPOINTMENT_ID =
      UUID.fromString("56707845-9ba3-47f8-9836-f47090b02d65");

  @Mock private SessionAppointmentRepository appointments;
  @Mock private SessionRepository sessions;
  @Mock private AuthenticatedUser caller;
  @Mock private CaseHandoverService caseHandovers;
  @Mock private CounsellorFreeTime freeTime;
  @Mock private ConsultantRepository consultants;
  @Mock private DirectInvitationMemberRepository invitationMembers;
  @Mock private AppointmentDelegationService delegation;
  @Mock private AppointmentStatisticsRecorder statistics;
  @InjectMocks private SessionAppointmentService service;

  private SessionAppointment appointment;
  private Consultant owner;

  @BeforeEach
  void setUp() {
    owner = new Consultant();
    owner.setId(MARGE);
    owner.setAbsent(true);
    var session = new Session();
    session.setId(SESSION_ID);
    session.setAgencyId(AGENCY_ID);
    session.setConsultant(owner);
    session.setUser(new User("lisa", null, "lisa-mainz", "lisa@example.org", false));
    when(sessions.findById(SESSION_ID)).thenReturn(Optional.of(session));
    appointment = new SessionAppointment();
    appointment.setId(APPOINTMENT_ID);
    appointment.setSession(session);
    appointment.setStatus(Status.SCHEDULED);
    appointment.setStartTime(Instant.parse("2026-12-08T09:00:00Z"));
    appointment.setEndTime(Instant.parse("2026-12-08T10:00:00Z"));
    lenient()
        .when(appointments.findOfSessionForUpdate(APPOINTMENT_ID, SESSION_ID))
        .thenReturn(Optional.of(appointment));
    lenient().when(caller.getUserId()).thenReturn(HERB);
    lenient().when(caller.isConsultant()).thenReturn(true);
    lenient().when(caller.getTenantId()).thenReturn(null);
  }

  @Test
  void cancel_ShouldCancel_WhenTheOwnerLetsTheColleagueManageHerAppointments() {
    when(delegation.mayManageAppointmentsOf(MARGE, AGENCY_ID, HERB)).thenReturn(true);
    // Already counted as realised: the case where the retraction moves a counter.
    appointment.setStatRecorded(true);
    var statusAtRetraction = new Status[1];
    doAnswer(
            invocation -> {
              statusAtRetraction[0] = invocation.<SessionAppointment>getArgument(0).getStatus();
              return null;
            })
        .when(statistics)
        .retract(appointment);

    var cancelled = service.cancel(SESSION_ID, APPOINTMENT_ID);

    assertThat(cancelled.getStatus().getValue()).isEqualTo("CANCELLED");
    assertThat(appointment.getStatus()).isEqualTo(Status.CANCELLED);
    // UserService#1880: an appointment already counted as realised leaves that counter while it is
    // still scheduled, so the realised counter goes down, not the cancelled one.
    assertThat(statusAtRetraction[0]).isEqualTo(Status.SCHEDULED);
  }

  /**
   * UserService#1880: cancelling again changes nothing. A second retraction would move the counted
   * cancellation to the conversation's current counsellor.
   */
  @Test
  void cancel_ShouldNotRetractAgain_WhenTheAppointmentIsAlreadyCancelled() {
    when(delegation.mayManageAppointmentsOf(MARGE, AGENCY_ID, HERB)).thenReturn(true);
    appointment.setStatus(Status.CANCELLED);

    service.cancel(SESSION_ID, APPOINTMENT_ID);

    verify(statistics, never()).retract(any());
  }

  @Test
  void cancel_ShouldStayHidden_WhenTheOwnerDoesNotLetTheColleague() {
    when(delegation.mayManageAppointmentsOf(MARGE, AGENCY_ID, HERB)).thenReturn(false);

    assertThatThrownBy(() -> service.cancel(SESSION_ID, APPOINTMENT_ID))
        .isInstanceOf(NotFoundException.class);
    assertThat(appointment.getStatus()).isEqualTo(Status.SCHEDULED);
  }

  /**
   * Until the product owner decides between this gate and an explicit opt-in, the rule only applies
   * while the counsellor is absent: a colleague never cancels for a counsellor who is at work.
   */
  @Test
  void cancel_ShouldStayHidden_WhileTheOwnerIsNotAbsent() {
    owner.setAbsent(false);
    lenient().when(delegation.mayManageAppointmentsOf(MARGE, AGENCY_ID, HERB)).thenReturn(true);

    assertThatThrownBy(() -> service.cancel(SESSION_ID, APPOINTMENT_ID))
        .isInstanceOf(NotFoundException.class);
    assertThat(appointment.getStatus()).isEqualTo(Status.SCHEDULED);
    verify(delegation, never()).mayManageAppointmentsOf(any(), any(), any());
  }

  @Test
  void cancel_ShouldStayHidden_OutsideTheOwnersPlannedAbsence() {
    owner.setAbsenceStart(java.time.LocalDate.now(Consultant.ABSENCE_ZONE).plusDays(3));
    lenient().when(delegation.mayManageAppointmentsOf(MARGE, AGENCY_ID, HERB)).thenReturn(true);

    assertThatThrownBy(() -> service.cancel(SESSION_ID, APPOINTMENT_ID))
        .isInstanceOf(NotFoundException.class);
    verify(delegation, never()).mayManageAppointmentsOf(any(), any(), any());
  }

  @Test
  void cancel_ShouldNotAskTheDelegation_ForAnAsker() {
    when(caller.isConsultant()).thenReturn(false);
    when(caller.getUserId()).thenReturn("someone-else");

    assertThatThrownBy(() -> service.cancel(SESSION_ID, APPOINTMENT_ID))
        .isInstanceOf(NotFoundException.class);
    verify(delegation, never()).mayManageAppointmentsOf(any(), any(), any());
  }

  @Test
  void reschedule_ShouldStayClosedToADelegate_TheDelegationCoversCancellingOnly() {
    lenient().when(delegation.mayManageAppointmentsOf(MARGE, AGENCY_ID, HERB)).thenReturn(true);

    assertThatThrownBy(() -> service.reschedule(SESSION_ID, APPOINTMENT_ID, null))
        .isInstanceOfAny(NotFoundException.class, ForbiddenException.class);
  }
}
