package de.caritas.cob.userservice.api.service.session;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AgencyOpenEnquiryMembershipTest {

  private static final Long AGENCY_ID = 7L;

  private static Session openEnquiry() {
    var session = new Session();
    session.setId(1L);
    session.setAgencyId(AGENCY_ID);
    session.setStatus(SessionStatus.NEW);
    session.setMatrixRoomId("!room:example.org");
    session.setIsConsultantDirectlySet(false);
    return session;
  }

  @Test
  @DisplayName("FE#2710: a directly addressed open enquiry is open to its department")
  void directlyAddressedOpenEnquiryIsOpenToTheDepartment() {
    var session = openEnquiry();
    session.setIsConsultantDirectlySet(true);

    assertThat(AgencyOpenEnquiryMembership.isOpenToDepartment(session, AGENCY_ID)).isTrue();
  }

  @Test
  void regularOpenEnquiryIsOpenToTheDepartment() {
    assertThat(AgencyOpenEnquiryMembership.isOpenToDepartment(openEnquiry(), AGENCY_ID)).isTrue();
  }

  @Test
  void acceptedOtherAgencyOrRoomlessEnquiryIsNotOpen() {
    var accepted = openEnquiry();
    accepted.setConsultant(new Consultant());
    var roomless = openEnquiry();
    roomless.setMatrixRoomId(" ");
    var done = openEnquiry();
    done.setStatus(SessionStatus.DONE);

    assertThat(AgencyOpenEnquiryMembership.isOpenToDepartment(accepted, AGENCY_ID)).isFalse();
    assertThat(AgencyOpenEnquiryMembership.isOpenToDepartment(roomless, AGENCY_ID)).isFalse();
    assertThat(AgencyOpenEnquiryMembership.isOpenToDepartment(done, AGENCY_ID)).isFalse();
    assertThat(AgencyOpenEnquiryMembership.isOpenToDepartment(openEnquiry(), 8L)).isFalse();
  }

  private static Session ownedDirectCase() {
    var session = openEnquiry();
    session.setIsConsultantDirectlySet(true);
    session.setStatus(SessionStatus.IN_PROGRESS);
    var owner = new Consultant();
    owner.setId("owner");
    session.setConsultant(owner);
    return session;
  }

  @Test
  @DisplayName("FE#2710: a direct case owned from creation keeps its department room")
  void ownedDirectCaseIsADepartmentRoom() {
    assertThat(
            AgencyOpenEnquiryMembership.isDepartmentRoomOfDirectCase(ownedDirectCase(), AGENCY_ID))
        .isTrue();
  }

  @Test
  void acceptedRegularEnquiryOrOtherAgencyOrFinishedDirectCaseIsNotADirectDepartmentRoom() {
    var accepted = ownedDirectCase();
    accepted.setIsConsultantDirectlySet(false);
    var done = ownedDirectCase();
    done.setStatus(SessionStatus.DONE);
    var roomless = ownedDirectCase();
    roomless.setMatrixRoomId(null);

    assertThat(AgencyOpenEnquiryMembership.isDepartmentRoomOfDirectCase(accepted, AGENCY_ID))
        .isFalse();
    assertThat(AgencyOpenEnquiryMembership.isDepartmentRoomOfDirectCase(done, AGENCY_ID)).isFalse();
    assertThat(AgencyOpenEnquiryMembership.isDepartmentRoomOfDirectCase(roomless, AGENCY_ID))
        .isFalse();
    assertThat(AgencyOpenEnquiryMembership.isDepartmentRoomOfDirectCase(ownedDirectCase(), 8L))
        .isFalse();
  }

  @Test
  @DisplayName("FE#2710: the background fan-out of a direct room still joins the department")
  void joinIfCurrentAdmitsADeferredCounsellorIntoAnOwnedDirectRoom() {
    var consultants =
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.port.out.ConsultantRepository.class);
    var assignments =
        org.mockito.Mockito.mock(
            de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository.class);
    var sessions =
        org.mockito.Mockito.mock(de.caritas.cob.userservice.api.port.out.SessionRepository.class);
    var matrix = org.mockito.Mockito.mock(AgencySilentMembershipService.class);
    var membership = new AgencyOpenEnquiryMembership(consultants, assignments, sessions, matrix);
    var colleague = new Consultant();
    colleague.setId("colleague");
    var room = ownedDirectCase();
    org.mockito.Mockito.when(consultants.findActiveByIdForUpdate("colleague"))
        .thenReturn(java.util.Optional.of(colleague));
    org.mockito.Mockito.when(
            assignments.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull("colleague", AGENCY_ID))
        .thenReturn(true);
    org.mockito.Mockito.when(sessions.findByIdForUpdate(1L))
        .thenReturn(java.util.Optional.of(room));
    var joined = new AgencySilentMembershipService.JoinAttempt(true, 0);
    org.mockito.Mockito.when(
            matrix.tryJoinConsultantIntoRoom(colleague, room.getMatrixRoomId(), "inviter-token"))
        .thenReturn(joined);

    assertThat(
            membership.joinIfCurrent(
                "colleague", AGENCY_ID, 1L, room.getMatrixRoomId(), "inviter-token"))
        .contains(joined);
  }
}
