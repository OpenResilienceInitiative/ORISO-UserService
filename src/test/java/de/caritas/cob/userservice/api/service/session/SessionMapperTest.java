package de.caritas.cob.userservice.api.service.session;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.toIsoTime;
import static de.caritas.cob.userservice.api.model.Session.RegistrationType.ANONYMOUS;
import static de.caritas.cob.userservice.api.model.Session.RegistrationType.REGISTERED;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasEntry;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForUserDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.config.AppConfig;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionData;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorMarkerRow;
import java.time.LocalDateTime;
import java.util.List;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.Test;

class SessionMapperTest {

  /**
   * ORISO-Frontend#2974, ADR-049: the chat says until when it stays readable and who deleted it.
   */
  @Test
  void sessionDtoTellsWhenAChatTheAdviceSeekerDeletedIsGone() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setDeletionDueAt(java.time.LocalDateTime.of(2026, 12, 25, 10, 0));
    session.setDeletionRequestedBy(
        de.caritas.cob.userservice.api.model.SessionDeletionRequester.ADVICE_SEEKER);

    var dto = new SessionMapper().convertToSessionDTO(session);

    assertEquals("2026-12-25T10:00:00Z", dto.getDeletionDueAt());
    assertEquals("ADVICE_SEEKER", dto.getDeletionRequestedBy());

    session.setDeletionDueAt(null);
    session.setDeletionRequestedBy(null);
    var none = new SessionMapper().convertToSessionDTO(session);
    org.junit.jupiter.api.Assertions.assertNull(none.getDeletionDueAt());
    org.junit.jupiter.api.Assertions.assertNull(none.getDeletionRequestedBy());
  }

  @Test
  void sessionDtoCarriesTheCaseSharingModelTheCaseWasCreatedUnder() {
    // FE#2494 *4: the UI offers case handover by the case's own model.
    Session session = new EasyRandom().nextObject(Session.class);
    session.setCaseSharingModel(de.caritas.cob.userservice.api.model.CaseSharingModel.NONE);
    org.junit.jupiter.api.Assertions.assertEquals(
        "NONE", new SessionMapper().convertToSessionDTO(session).getCaseSharingModel());
    session.setCaseSharingModel(null);
    org.junit.jupiter.api.Assertions.assertNull(
        new SessionMapper().convertToSessionDTO(session).getCaseSharingModel());
  }

  @Test
  void theCounsellorsRealNameGoesOutOnlyWhereTheNameRuleAllowsIt() {
    // Frank's decision of 21 Dec 2026: none for a counsellor of another Träger.
    Session session = new EasyRandom().nextObject(Session.class);
    session.getConsultant().setFirstName("Real");
    session.getConsultant().setLastName("Name");

    var named = new SessionMapper(row -> row == session).toConsultantSessionDto(session);
    var withheld = new SessionMapper(row -> false).toConsultantSessionDto(session);
    var byDefault = new SessionMapper().toConsultantSessionDto(session);

    assertEquals("Real", named.getConsultant().getFirstName());
    assertEquals("Name", named.getConsultant().getLastName());
    for (var dto : java.util.List.of(withheld, byDefault)) {
      assertEquals(session.getConsultant().getId(), dto.getConsultant().getId());
      org.junit.jupiter.api.Assertions.assertNull(dto.getConsultant().getFirstName());
      org.junit.jupiter.api.Assertions.assertNull(dto.getConsultant().getLastName());
    }
  }

  @Test
  void serializedSessionShouldCarryBothParticipantsStoredAvatarChoices() throws Exception {
    Session session = new EasyRandom().nextObject(Session.class);
    session.getUser().setAvatarId("fox");
    session
        .getConsultant()
        .setAvatarKind(de.caritas.cob.userservice.api.model.ConsultantAvatarKind.ICON);
    session.getConsultant().setAvatarId("magpie");
    var mapper = new AppConfig().objectMapper();
    var response =
        mapper.readTree(
            mapper.writeValueAsString(new SessionMapper().toConsultantSessionDto(session)));
    assertEquals("fox", response.path("user").path("avatarId").asText());
    assertEquals("ICON", response.path("consultant").path("avatarKind").asText());
    assertEquals("magpie", response.path("consultant").path("avatarId").asText());
    var room =
        mapper.readTree(
            mapper.writeValueAsString(
                new SessionMapper()
                    .toGroupSessionResponse(new SessionMapper().toConsultantSessionDto(session))));
    assertEquals("magpie", room.path("consultant").path("avatarId").asText());
    assertEquals("fox", room.path("user").path("avatarId").asText());
  }

  @Test
  void clearedAskerAvatarShouldNotCarryThePreviousChoiceInSessionResponse() throws Exception {
    Session session = new EasyRandom().nextObject(Session.class);
    session.getUser().setAvatarId(null);
    var mapper = new AppConfig().objectMapper();
    var response =
        mapper.readTree(
            mapper.writeValueAsString(new SessionMapper().toConsultantSessionDto(session)));
    org.assertj.core.api.Assertions.assertThat(
            response.path("user").path("avatarId").isNull()
                || response.path("user").path("avatarId").isMissingNode())
        .isTrue();
  }

  @Test
  void convertToSessionDTOShouldCarryTheEnquiryMessageDateAsMessageDate() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setEnquiryMessageDate(LocalDateTime.of(2026, 10, 27, 8, 15, 0));

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    // 2026-10-27T08:15:00Z, not the time the list was loaded (FE#1800)
    assertEquals(1793088900L, sessionDTO.getMessageDate());
  }

  @Test
  void convertToSessionDTOShouldFlagAnEnquiryThatCameThroughTheAgencyLink() {
    // ORISO-Frontend#1870: only the channel travels, never the raw referer.
    Session session = new EasyRandom().nextObject(Session.class);

    session.setReferer("aidlink");
    assertEquals(true, new SessionMapper().convertToSessionDTO(session).getViaAgencyLink());

    session.setReferer("partner1");
    assertEquals(false, new SessionMapper().convertToSessionDTO(session).getViaAgencyLink());

    session.setReferer(null);
    assertEquals(false, new SessionMapper().convertToSessionDTO(session).getViaAgencyLink());
  }

  @Test
  void convertToSessionDTOShouldProjectConversationType() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setConversationType(ConversationType.LIVE_CHAT);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    assertThat(
        sessionDTO.getConversationType().get(),
        is(de.caritas.cob.userservice.api.adapters.web.dto.ConversationType.LIVE_CHAT));
  }

  @Test
  void convertToSessionDTOShouldSerializeConversationTypeAsApiEnum() throws Exception {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setConversationType(ConversationType.LIVE_CHAT);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    org.assertj.core.api.Assertions.assertThat(
            new AppConfig().objectMapper().writeValueAsString(sessionDTO))
        .contains("\"conversationType\":\"LIVE_CHAT\"")
        .doesNotContain("\"conversationType\":{\"present\":true}");
  }

  /** FE#1952: the list labels a direct-link conversation by its medium instead of "Mail". */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"CHAT", "AUDIO", "VIDEO"})
  void convertToSessionDTO_Should_projectTheDirectLinkMedium(String medium) throws Exception {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setConversationType(ConversationType.AGENCY_COUNSELLING);
    session.setDirectLinkMedium(medium);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    org.assertj.core.api.Assertions.assertThat(
            new AppConfig().objectMapper().writeValueAsString(sessionDTO))
        .contains("\"directLinkMedium\":\"" + medium + "\"")
        // The modality stays ADR-006's: a direct-link conversation is still agency counselling.
        .contains("\"conversationType\":\"AGENCY_COUNSELLING\"");
  }

  /** ORISO-Frontend#2170: the call is called what the direct link is called. */
  @Test
  void convertToSessionDTO_Should_projectTheDirectLinkName() throws Exception {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setDirectLinkMedium("VIDEO");
    session.setDirectLinkName("Flyer Schule");

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    org.assertj.core.api.Assertions.assertThat(
            new AppConfig().objectMapper().writeValueAsString(sessionDTO))
        .contains("\"directLinkName\":\"Flyer Schule\"");
  }

  @Test
  void convertToSessionDTO_Should_leaveTheDirectLinkNameEmpty_ForOtherConversations()
      throws Exception {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setDirectLinkName(null);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    org.assertj.core.api.Assertions.assertThat(
            new AppConfig().objectMapper().writeValueAsString(sessionDTO))
        .doesNotContain("\"directLinkName\":\"");
  }

  /** An unknown stored value is left out; it never fails the whole session list. */
  @Test
  void convertToSessionDTO_Should_leaveAnUnknownDirectLinkMediumOut() throws Exception {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setDirectLinkMedium("FAX");

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    org.assertj.core.api.Assertions.assertThat(
            new AppConfig().objectMapper().writeValueAsString(sessionDTO))
        .doesNotContain("\"directLinkMedium\":\"");
  }

  @Test
  void convertToSessionDTO_Should_leaveTheDirectLinkMediumEmpty_ForOtherConversations()
      throws Exception {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setDirectLinkMedium(null);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    org.assertj.core.api.Assertions.assertThat(
            new AppConfig().objectMapper().writeValueAsString(sessionDTO))
        .doesNotContain("\"directLinkMedium\":\"");
  }

  @Test
  void
      convertToSessionDTO_Should_returnSessionDTOWithRegistrationType_When_registrationTypeIsAnonymous() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setRegistrationType(ANONYMOUS);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    assertThat(sessionDTO.getRegistrationType(), is("ANONYMOUS"));
  }

  @Test
  void
      convertToSessionDTO_Should_returnSessionDTOWithCreateDateInIsoFormat_When_registrationTypeIsAnonymous() {
    Session session = new EasyRandom().nextObject(Session.class);
    LocalDateTime createDate = new EasyRandom().nextObject(LocalDateTime.class);
    session.setCreateDate(createDate);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    assertThat(sessionDTO.getCreateDate(), is(toIsoTime(createDate)));
  }

  @Test
  void
      convertToSessionDTO_Should_returnSessionDTOWithRegistrationType_When_registrationTypeIsRegistered() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setRegistrationType(REGISTERED);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    assertThat(sessionDTO.getRegistrationType(), is("REGISTERED"));
  }

  @Test
  void convertToSessionDTO_Should_projectTheConsentPointerAndClearTheGate() {
    // ADR-022 decision 2: the read path exists so the client can open the composer.
    Session session = new EasyRandom().nextObject(Session.class);
    session.setConversationType(ConversationType.AGENCY_COUNSELLING);
    session.setConsentedLegalVersionId(7L);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    assertThat(sessionDTO.getConsentedLegalVersionId(), is(7L));
    assertThat(sessionDTO.getConsentRequired(), is(false));
  }

  @Test
  void convertToSessionDTO_Should_requireConsent_When_noPointerIsRecorded() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setConversationType(ConversationType.LIVE_CHAT);
    session.setConsentedLegalVersionId(null);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    assertNull(sessionDTO.getConsentedLegalVersionId());
    assertThat(sessionDTO.getConsentRequired(), is(true));
  }

  @Test
  void convertToSessionDTO_Should_notRequireConsent_When_theRoomHasNoHelpSeeker() {
    // Internal rooms (supervision, Team-Besprechung) have no help-seeker and therefore no gate.
    Session session = new EasyRandom().nextObject(Session.class);
    session.setConversationType(ConversationType.INTERNAL_GROUP);
    session.setConsentedLegalVersionId(null);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    assertThat(sessionDTO.getConsentRequired(), is(false));
  }

  @Test
  void convertToSessionDTO_Should_notRequireConsent_When_theRoomIsASelfHelpGroup() {
    /* A SELF_HELP session is owned by a tenant system user, not by a help-seeker
    (CreateChatFacade#createMatrixGroupChat). Reporting consentRequired there would
    park a gate on a room nobody can ever clear, and one shared pointer could never
    express per-participant consent anyway. */
    Session session = new EasyRandom().nextObject(Session.class);
    session.setConversationType(ConversationType.SELF_HELP);
    session.setConsentedLegalVersionId(null);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    assertThat(sessionDTO.getConsentRequired(), is(false));
  }

  @Test
  void convertToSessionDTO_Should_requireConsent_When_theModalityPredatesAdr006() {
    // Legacy 1:1 rooms carry no conversation type; their user IS the help-seeker.
    Session session = new EasyRandom().nextObject(Session.class);
    session.setConversationType(null);
    session.setConsentedLegalVersionId(null);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    assertThat(sessionDTO.getConsentRequired(), is(true));
  }

  @Test
  void convertToSessionDTO_Should_leaveConversationTypeAndAskerMatrixUserIdNull_When_userIsNull() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setConversationType(null);
    session.setUser(null);
    session.setRegistrationType(REGISTERED);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    assertNull(sessionDTO.getAskerMatrixUserId());
  }

  @Test
  void convertToSessionDTO_Should_leaveAskerMatrixUserIdNull_When_userRcIdMissing() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setRegistrationType(REGISTERED);
    User user = new User();
    user.setMatrixUserId(null);
    session.setUser(user);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    assertNull(sessionDTO.getAskerMatrixUserId());
  }

  @Test
  void convertToSessionDTO_Should_carryTheAssignedConsultantsMatrixUserId() {
    // ADR-002 silent membership: the room header shows only asker, assigned counsellor and
    // active supervisors, so the list/room DTO has to name the counsellor's Matrix id itself.
    Session session = new EasyRandom().nextObject(Session.class);
    session.setRegistrationType(REGISTERED);
    Consultant consultant = new Consultant();
    consultant.setMatrixUserId("@counsellor:matrix.example");
    consultant.setUsername("must-not-leak");
    session.setConsultant(consultant);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    assertEquals("@counsellor:matrix.example", sessionDTO.getConsultantMatrixUserId().orElse(null));
  }

  @Test
  void convertToSessionDTO_Should_leaveConsultantMatrixUserIdNull_When_noConsultantIsAssigned() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setRegistrationType(REGISTERED);
    session.setConsultant(null);

    SessionDTO sessionDTO = new SessionMapper().convertToSessionDTO(session);

    assertNull(sessionDTO.getConsultantMatrixUserId().orElse(null));
  }

  @Test
  void toConsultantSessionDto_Should_populateUserConsultantAndLatestMessage() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setRegistrationType(REGISTERED);
    session.setEnquiryMessageDate(LocalDateTime.of(2024, 5, 1, 10, 0));

    ConsultantSessionResponseDTO dto = new SessionMapper().toConsultantSessionDto(session);

    assertThat(dto.getSession(), notNullValue());
    assertThat(dto.getUser(), notNullValue());
    assertThat(dto.getConsultant(), notNullValue());
    assertEquals(java.sql.Date.valueOf("2024-05-01"), dto.getLatestMessage());
  }

  @Test
  void toConsultantSessionDto_Should_returnNullLatestMessage_When_enquiryDateMissing() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setRegistrationType(REGISTERED);
    session.setEnquiryMessageDate(null);

    ConsultantSessionResponseDTO dto = new SessionMapper().toConsultantSessionDto(session);

    assertNull(dto.getLatestMessage());
  }

  @Test
  void toConsultantSessionDto_Should_returnNullUser_When_sessionUserIsNull() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setRegistrationType(REGISTERED);
    session.setUser(null);

    ConsultantSessionResponseDTO dto = new SessionMapper().toConsultantSessionDto(session);

    assertNull(dto.getUser());
  }

  @Test
  void toConsultantSessionDto_Should_returnNullConsultant_When_consultantMissing() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setRegistrationType(REGISTERED);
    session.setConsultant(null);

    ConsultantSessionResponseDTO dto = new SessionMapper().toConsultantSessionDto(session);

    assertNull(dto.getConsultant());
  }

  @Test
  void buildSessionDataMapFromSession_Should_includeOnlyRegisteredKeys() {
    Session session = new EasyRandom().nextObject(Session.class);
    SessionData knownKey = new SessionData();
    knownKey.setKey("age");
    knownKey.setValue("30");
    SessionData unknownKey = new SessionData();
    unknownKey.setKey("random-key");
    unknownKey.setValue("value");
    session.setSessionData(java.util.List.of(knownKey, unknownKey));

    var map = new SessionMapper().buildSessionDataMapFromSession(session);

    assertThat(map, hasEntry("age", "30"));
    assertEquals(1, map.size());
  }

  @Test
  void toConsultantSessionDto_Should_ProjectSessionScopedDisplayName() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setRegistrationType(ANONYMOUS);
    SessionData displayName = new SessionData();
    displayName.setKey("displayName");
    displayName.setValue("Behutsames Pferd Jules");
    session.setSessionData(java.util.List.of(displayName));

    ConsultantSessionResponseDTO dto = new SessionMapper().toConsultantSessionDto(session);

    assertEquals("Behutsames Pferd Jules", dto.getUser().getDisplayName());
    assertThat(dto.getUser().getSessionData(), hasEntry("displayName", "Behutsames Pferd Jules"));
  }

  @Test
  void
      toGroupSessionResponse_userVariant_Should_returnResponseWithoutConsultant_When_consultantNull() {
    UserSessionResponseDTO input = new UserSessionResponseDTO();
    input.setSession(new SessionDTO());
    input.setConsultant(null);

    var response = new SessionMapper().toGroupSessionResponse(input);

    assertThat(response.getConsultant(), nullValue());
    assertThat(response.getSession(), notNullValue());
  }

  @Test
  void toGroupSessionResponse_userVariant_Should_mapConsultant_When_present() {
    UserSessionResponseDTO input = new UserSessionResponseDTO();
    SessionConsultantForUserDTO consultant = new SessionConsultantForUserDTO();
    consultant.setConsultantId("c-1");
    consultant.setUsername("uname");
    consultant.setDisplayName("Alice");
    consultant.setAbsent(true);
    consultant.setAbsenceMessage("out");
    input.setConsultant(consultant);

    var response = new SessionMapper().toGroupSessionResponse(input);

    assertEquals("c-1", response.getConsultant().getId());
    assertEquals("uname", response.getConsultant().getUsername());
    assertEquals("Alice", response.getConsultant().getDisplayName());
    assertEquals(true, response.getConsultant().isAbsent());
    assertEquals("out", response.getConsultant().getAbsenceMessage());
  }

  @Test
  void toGroupSessionResponse_userVariant_Should_carryTheChosenAvatarToTheAdviceSeeker() {
    // #1047: the seeker's chat has to show the avatar the counsellor picked (#1046).
    UserSessionResponseDTO input = new UserSessionResponseDTO();
    SessionConsultantForUserDTO consultant = new SessionConsultantForUserDTO();
    consultant.setConsultantId("c-1");
    consultant.setAvatarKind("ICON");
    consultant.setAvatarId("motif-24");
    input.setConsultant(consultant);

    var response = new SessionMapper().toGroupSessionResponse(input);

    assertEquals("ICON", response.getConsultant().getAvatarKind());
    assertEquals("motif-24", response.getConsultant().getAvatarId());
  }

  @Test
  void toGroupSessionResponse_userVariant_Should_leaveAvatarNull_When_noChoiceWasMade() {
    UserSessionResponseDTO input = new UserSessionResponseDTO();
    SessionConsultantForUserDTO consultant = new SessionConsultantForUserDTO();
    consultant.setConsultantId("c-1");
    input.setConsultant(consultant);

    var response = new SessionMapper().toGroupSessionResponse(input);

    assertNull(response.getConsultant().getAvatarKind());
    assertNull(response.getConsultant().getAvatarId());
  }

  @Test
  void
      toGroupSessionResponse_consultantVariant_Should_returnResponseWithoutConsultant_When_consultantNull() {
    ConsultantSessionResponseDTO input = new ConsultantSessionResponseDTO();
    input.setSession(new SessionDTO());
    input.setConsultant(null);

    var response = new SessionMapper().toGroupSessionResponse(input);

    assertThat(response.getConsultant(), nullValue());
  }

  @Test
  void toGroupSessionResponse_consultantVariant_Should_mapConsultant_When_present() {
    ConsultantSessionResponseDTO input = new ConsultantSessionResponseDTO();
    SessionConsultantForConsultantDTO consultant = new SessionConsultantForConsultantDTO();
    consultant.setId("c-9");
    consultant.setFirstName("Alice");
    consultant.setLastName("Smith");
    consultant.setDisplayName("Alice S.");
    input.setConsultant(consultant);

    var response = new SessionMapper().toGroupSessionResponse(input);

    assertEquals("c-9", response.getConsultant().getId());
    assertEquals("Alice", response.getConsultant().getFirstName());
    assertEquals("Smith", response.getConsultant().getLastName());
    assertEquals("Alice S.", response.getConsultant().getDisplayName());
  }

  // toSupervisionDTO — ADR-008 supervisor marker for consultant session lists

  @Test
  void toSupervisionDTOShouldMarkRequesterAsSupervisorAndListAllActiveSupervisors() {
    var rows =
        List.of(
            new SessionSupervisorMarkerRow(1L, "sup-1", "u1", "Public One", "Internal One"),
            new SessionSupervisorMarkerRow(1L, "sup-2", "u2", null, null));

    var dto = new SessionMapper().toSupervisionDTO(rows, "sup-2", row -> row.consultantId() + "!");

    assertThat(dto.getSupervisedByMe(), is(true));
    assertThat(dto.getSupervisorConsultantIds(), contains("sup-1", "sup-2"));
    assertThat(dto.getSupervisorDisplayNames(), contains("sup-1!", "sup-2!"));
  }

  @Test
  void toSupervisionDTOShouldNotMarkRequesterWhoIsNotAmongTheSupervisors() {
    var rows = List.of(new SessionSupervisorMarkerRow(1L, "sup-1", "u1", "Public One", null));

    var dto = new SessionMapper().toSupervisionDTO(rows, "owner", row -> row.consultantId());

    assertThat(dto.getSupervisedByMe(), is(false));
    assertThat(dto.getSupervisorConsultantIds(), contains("sup-1"));
  }

  @Test
  void toSupervisionDTOShouldReportEmptyMarkerWhenNothingIsSupervised() {
    var dto = new SessionMapper().toSupervisionDTO(List.of(), "me", row -> row.consultantId());

    assertThat(dto.getSupervisedByMe(), is(false));
    assertThat(dto.getSupervisorConsultantIds(), is(empty()));
    assertThat(dto.getSupervisorDisplayNames(), is(empty()));
  }

  @Test
  void toSupervisionDTOShouldTreatNullRowsAndNullRequesterAsNothingSupervised() {
    var dto = new SessionMapper().toSupervisionDTO(null, null, row -> row.consultantId());

    assertThat(dto.getSupervisedByMe(), is(false));
    assertThat(dto.getSupervisorConsultantIds(), is(empty()));
    assertThat(dto.getCounsellorDisplayName().orElse(null), is(nullValue()));
  }

  @Test
  void toSupervisionDTOShouldCarryTheCounsellorDisplayNameNextToTheSupervisors() {
    var rows = List.of(new SessionSupervisorMarkerRow(1L, "sup-1", "u1", "Public One", null));

    var dto =
        new SessionMapper()
            .toSupervisionDTO(rows, "sup-1", row -> row.consultantId(), "Anna (int)");

    assertThat(dto.getSupervisedByMe(), is(true));
    assertThat(dto.getSupervisorConsultantIds(), contains("sup-1"));
    assertThat(dto.getCounsellorDisplayName().orElse(null), is("Anna (int)"));
  }

  @Test
  void toSupervisionDTOShouldLeaveTheCounsellorDisplayNameNullWhenNoneIsGiven() {
    var dto =
        new SessionMapper().toSupervisionDTO(List.of(), "me", row -> row.consultantId(), null);

    assertThat(dto.getSupervisedByMe(), is(false));
    assertThat(dto.getCounsellorDisplayName().orElse(null), is(nullValue()));
  }
}
