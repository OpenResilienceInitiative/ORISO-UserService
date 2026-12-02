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
}
