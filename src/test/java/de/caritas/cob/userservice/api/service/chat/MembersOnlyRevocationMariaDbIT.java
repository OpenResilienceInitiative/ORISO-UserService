package de.caritas.cob.userservice.api.service.chat;

import static de.caritas.cob.userservice.api.model.Session.RegistrationType.REGISTERED;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.DONE;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.IN_PROGRESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import de.caritas.cob.userservice.api.actions.chat.MatrixChatShutdownService;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatMatrixRoom;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ChatMatrixRoomRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.service.matrix.GroupModeratorPowerService;
import de.caritas.cob.userservice.api.service.teamdiscussion.TeamDiscussionRoomCleanupService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * ORISO-UserService#2067: retiring a members-only chat touches its own technical session only, not
 * the counselling case that happens to carry the number a participation names. Every test rolls
 * back.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
class MembersOnlyRevocationMariaDbIT {

  private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 23, 12, 0);
  private static final String OWNER = "retire-2067-owner";
  private static final String COLLEAGUE = "retire-2067-colleague";
  private static final String ROOM = "!appointment-2067:test";

  @Autowired private SessionRepository sessions;
  @Autowired private ConsultantRepository consultants;
  @Autowired private GroupChatParticipantRepository participants;
  @Autowired private SessionSupervisorRepository supervisors;
  @Autowired private ChatRepository chats;
  @Autowired private ChatMatrixRoomRepository chatRooms;
  @Autowired private UserRepository users;

  private final TeamDiscussionRoomCleanupService roomCleanup =
      mock(TeamDiscussionRoomCleanupService.class);
  private MembersOnlyRevocation revocation;
  private Chat chat;

  @DynamicPropertySource
  private static void databaseProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", () -> System.getenv("LIQUIBASE_IT_DB_URL"));
    registry.add(
        "spring.datasource.username",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_USERNAME", "root"));
    registry.add(
        "spring.datasource.password",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_PASSWORD", "root"));
    registry.add("spring.liquibase.enabled", () -> "true");
    registry.add(
        "spring.liquibase.change-log", () -> "classpath:db/changelog/userservice-master.xml");
    registry.add("spring.liquibase.contexts", () -> "dev,seed");
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
  }

  @BeforeEach
  void aMembersOnlyRoom() {
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
    consultants.save(consultant(OWNER));
    consultants.save(consultant(COLLEAGUE));
    chat = series(ROOM);
    revocation =
        new MembersOnlyRevocation(
            sessions,
            consultants,
            participants,
            supervisors,
            mock(GroupChatMembershipService.class),
            chats,
            chatRooms,
            mock(MatrixChatShutdownService.class),
            mock(GroupModeratorPowerService.class),
            mock(CallIdentityErasure.class),
            roomCleanup,
            new TechnicalSessionHome(sessions, users, participants, chatRooms),
            mock(de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.class));
  }

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  @Test
  void aCounsellingCaseWithTheParticipationsNumberStaysAsItIs() {
    var counselling = session("retire-2067-asker", "!case-2067:test");
    var supervision = supervision(counselling);
    participation(counselling.getId(), OWNER, ParticipantRole.OWNER);
    var leaving = participation(counselling.getId(), COLLEAGUE, ParticipantRole.PARTICIPANT);

    revocation.retireCaseOf(chat);
    revocation.handOverAfterVerifiedGroupDeparture(chat, leaving);
    counselling.setConsultant(consultants.findById(OWNER).orElseThrow());
    revocation.handOverAfterVerifiedGroupDeparture(
        chat, participants.findByConsultantId(OWNER).getFirst());

    assertThat(counselling.getStatus()).isEqualTo(IN_PROGRESS);
    assertThat(counselling.getConsultant().getId()).isEqualTo(OWNER);
    assertThat(supervision.getIsActive()).isTrue();
    verifyNoInteractions(roomCleanup);
  }

  /** An appointment room's participation carries the room's chat id, here a case's number. */
  @Test
  void anAppointmentRoomParticipationIsNoMemberOfTheCaseWithThatNumber() {
    chat.setAppointmentRoom(true);
    chats.save(chat);
    var counselling = session("retire-2067-asker", "!case-2067:test");
    var supervision = supervision(counselling);
    var leaving = participation(counselling.getId(), COLLEAGUE, ParticipantRole.OWNER);

    // Internal chat mail and the hand-over of a case on deletion read participants like this.
    assertThat(participants.findByChatId(counselling.getId())).isEmpty();
    assertThat(
            revocation.keepCaseOnDeletionOf(counselling, consultants.findById(OWNER).orElseThrow()))
        .isFalse();
    revocation.revokeAccessOf(chat, leaving);

    assertThat(counselling.getStatus()).isEqualTo(IN_PROGRESS);
    assertThat(supervision.getIsActive()).isTrue();
  }

  @Test
  void theTechnicalSessionOfTheRoomIsRetired() {
    var technical = session("group-chat-system-2067", ROOM);
    var supervision = supervision(technical);
    participation(technical.getId(), OWNER, ParticipantRole.OWNER);

    revocation.retireCaseOf(chat);

    assertThat(technical.getStatus()).isEqualTo(DONE);
    assertThat(supervision.getIsActive()).isFalse();
    verify(roomCleanup).purgeAfterCommit(technical.getId(), "!side-2067:test");
  }

  @Test
  void theTechnicalSessionInAnEarlierOccurrencesRoomIsRetired() {
    var technical = session("group-chat-system-2067", "!earlier-2067:test");
    chatRooms.save(new ChatMatrixRoom("!earlier-2067:test", chat, 0, 7L));
    participation(technical.getId(), OWNER, ParticipantRole.OWNER);

    revocation.retireCaseOf(chat);

    assertThat(technical.getStatus()).isEqualTo(DONE);
  }

  /** The room of another chat's earlier date, on record for that chat. */
  @Test
  void theTechnicalSessionInARoomRecordedForAnotherSeriesStaysAsItIs() {
    var other = series("!other-current-2067:test");
    chatRooms.save(new ChatMatrixRoom("!other-earlier-2067:test", other, 0, 7L));
    var technical = session("group-chat-system-2067", "!other-earlier-2067:test");
    var supervision = supervision(technical);
    participation(technical.getId(), OWNER, ParticipantRole.OWNER);
    var leaving = participation(technical.getId(), COLLEAGUE, ParticipantRole.PARTICIPANT);

    revocation.revokeAccessOf(chat, leaving);
    revocation.handOverAfterVerifiedGroupDeparture(chat, leaving);

    assertThat(technical.getConsultant().getId()).isEqualTo(COLLEAGUE);
    assertThat(supervision.getIsActive()).isTrue();

    revocation.retireCaseOf(chat);

    assertThat(technical.getStatus()).isEqualTo(IN_PROGRESS);
    assertThat(technical.getConsultant().getId()).isEqualTo(COLLEAGUE);
    assertThat(supervision.getIsActive()).isTrue();
    assertThat(supervision.getRemovedDate()).isNull();
    verifyNoInteractions(roomCleanup);
  }

  /** Both rows carry the session's number; only the group next to the session has members in it. */
  @Test
  void onlyTheGroupsParticipationCountsNextToAnAppointmentRoomsOnTheSameSession() {
    chat.setAppointmentRoom(true);
    chats.save(chat);
    var group = series("!group-2067:test");
    var technical = session("group-chat-system-2067", "!group-2067:test");
    participation(technical.getId(), COLLEAGUE, ParticipantRole.OWNER);
    var member = participation(group, technical.getId(), OWNER, ParticipantRole.OWNER);

    assertThat(participants.findByChatId(technical.getId())).containsExactly(member);
  }

  private Chat series(String room) {
    return chats.save(
        Chat.builder()
            .topic("Appointment")
            .consultingTypeId(1)
            .initialStartDate(NOW)
            .startDate(NOW)
            .duration(60)
            .membersOnly(true)
            .conversationType(ConversationType.SELF_HELP)
            .matrixRoomId(room)
            .chatOwner(consultants.findById(OWNER).orElseThrow())
            .createDate(NOW)
            .updateDate(NOW)
            .build());
  }

  private GroupChatParticipant participation(
      Long chatIdColumn, String consultantId, ParticipantRole role) {
    return participation(chat, chatIdColumn, consultantId, role);
  }

  private GroupChatParticipant participation(
      Chat series, Long chatIdColumn, String consultantId, ParticipantRole role) {
    return participants.save(
        GroupChatParticipant.builder()
            .chatId(chatIdColumn)
            .seriesId(series.getId())
            .consultantId(consultantId)
            .role(role)
            .build());
  }

  private Session session(String userId, String room) {
    var user =
        users.save(
            User.builder()
                .userId(userId)
                .username(userId)
                .email(userId + "@example.invalid")
                .languageFormal(false)
                .encourage2fa(true)
                .magicLinkLoginEnabled(false)
                .languageCode(com.neovisionaries.i18n.LanguageCode.de)
                .tenantId(7L)
                .notificationsEnabled(false)
                .createDate(NOW)
                .updateDate(NOW)
                .build());
    return sessions.save(
        Session.builder()
            .user(user)
            .consultant(consultants.findById(COLLEAGUE).orElseThrow())
            .tenantId(7L)
            .agencyId(2067L)
            .consultingTypeId(0)
            .registrationType(REGISTERED)
            .conversationType(ConversationType.AGENCY_COUNSELLING)
            .postcode("00000")
            .languageCode(com.neovisionaries.i18n.LanguageCode.de)
            .status(IN_PROGRESS)
            .matrixRoomId(room)
            .teamSession(false)
            .isConsultantDirectlySet(false)
            .createDate(NOW)
            .updateDate(NOW)
            .ownershipRevision(0L)
            .rowVersion(0L)
            .build());
  }

  private SessionSupervisor supervision(Session session) {
    var colleague = consultants.findById(COLLEAGUE).orElseThrow();
    return supervisors.save(
        SessionSupervisor.builder()
            .session(session)
            .supervisorConsultant(colleague)
            .addedByConsultant(colleague)
            .addedDate(NOW)
            .isActive(true)
            .matrixRoomId("!side-2067:test")
            .build());
  }

  private static Consultant consultant(String id) {
    return Consultant.builder()
        .id(id)
        .matrixUserId("@" + id + ":matrix.test")
        .username(id)
        .firstName(id)
        .lastName("Proof")
        .email(id + "@example.invalid")
        .encourage2fa(true)
        .magicLinkLoginEnabled(false)
        .notifyEnquiriesRepeating(true)
        .notifyNewChatMessageFromAdviceSeeker(true)
        .walkThroughEnabled(true)
        .languageCode(com.neovisionaries.i18n.LanguageCode.de)
        .tenantId(7L)
        .status(ConsultantStatus.IN_PROGRESS)
        .createDate(NOW)
        .updateDate(NOW)
        .build();
  }
}
