package de.caritas.cob.userservice.api.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupSessionConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForUserDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserChatDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.mapping.UserDtoMapper;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.facade.userdata.ConsultantDataFacade;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.in.AccountManaging;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.sessionlist.ChatListService;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * PR #1960 swapped the per-row username lookup for one id batch. The owner's public display name in
 * the lists must stay what the per-row lookup returned, under the same tenant scope: the display
 * name of an owner of another Träger comes only through a members-only chat, as before. The
 * expected value is always the pre-batch lookup itself, so the tests pin parity, not a policy. The
 * query budget is in {@link ConsultantListOwnerNameQueryBudgetIT}, which starts no schedulers.
 *
 * <p>The real first name, last name and username of a counsellor follow the same rule (Frank's
 * decision of 21 Dec 2026, after #1960): across Träger only in a members-only chat, otherwise
 * empty. Inside one Träger nothing changes. Those tests go through the services that build the
 * chat, room and session responses, because the names are mapped there, not in the facade.
 */
@SpringBootTest
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {"multitenancy.enabled=true"})
@Import(TenantFixtures.class)
@WithTenant(ConsultantListOwnerNameTenantParityIT.OWN)
class ConsultantListOwnerNameTenantParityIT {

  static final long OWN = 1L;
  private static final long FOREIGN = 2L;
  private static final long AGENCY = 1L;

  @Autowired private TenantFixtures fixtures;
  @Autowired private ConsultantDataFacade facade;
  @Autowired private AccountManaging accountManager;
  @Autowired private UserDtoMapper userDtoMapper;
  @Autowired private ConsultantRepository consultantRepository;
  @Autowired private ChatRepository chatRepository;
  @Autowired private GroupChatParticipantRepository participantRepository;
  @Autowired private SessionRepository sessionRepository;
  @Autowired private ChatListService chatListService;
  @Autowired private SessionService sessionService;
  @MockitoBean private AgencyService agencyService;

  private final List<Long> chatIds = new ArrayList<>();
  private final List<Long> participantIds = new ArrayList<>();

  @AfterEach
  void removeSeededRows() {
    Tenants.acrossAll(
        () -> {
          participantIds.forEach(participantRepository::deleteById);
          chatIds.forEach(chatRepository::deleteById);
          return null;
        });
    fixtures.removeAll();
  }

  @Test
  void anOwnerOfTheSameTraegerKeepsTheNameThePerRowLookupGave() {
    var owner = named(fixtures.consultant(OWN), "Same Träger");

    var row = consultantRow(owner);
    facade.addConsultantDisplayNameToSessionList(List.of(row));

    assertThat(row.getConsultant().getDisplayName())
        .isEqualTo(perRowName(owner))
        .isEqualTo("Same Träger");
  }

  @Test
  void aCrossTraegerChatPartnerGetsNoMoreThanThePerRowLookupGave() {
    var partner = named(fixtures.consultant(FOREIGN), "Other Träger");

    var row = consultantRow(partner);
    facade.addConsultantDisplayNameToSessionList(List.of(row));

    // The per-row lookup ran under the caller's tenant filter and found nobody.
    assertThat(perRowName(partner)).isNull();
    assertThat(row.getConsultant().getDisplayName()).isNull();
  }

  @Test
  void aGuestOfAnotherTraegerSeesTheSameOwnerNameAsBefore() {
    // #774: the guest keeps their own tenant; the accepting counsellor works for another Träger.
    var counsellor = Tenants.in(OWN, () -> named(fixtures.consultant(OWN), "Accepting"));

    Tenants.in(
        FOREIGN,
        () -> {
          var owner = new SessionConsultantForUserDTO();
          owner.setConsultantId(counsellor.getId());
          owner.setUsername(counsellor.getUsername());
          var response =
              new UserSessionListResponseDTO()
                  .sessions(List.of(new UserSessionResponseDTO().consultant(owner)));

          facade.addConsultantDisplayNameToSessionList(response);

          assertThat(owner.getDisplayName()).isEqualTo(perRowName(counsellor));
          return null;
        });
  }

  @Test
  void aMembersOnlyChatStillNamesItsOwnerOfAnotherTraeger() {
    var owner = named(fixtures.consultant(FOREIGN), "Members-only owner");
    var chat = chat(owner, true);

    var dto = new GroupSessionConsultantDTO();
    dto.setId(owner.getId());
    var response = groupResponse(dto, chat.getId());

    facade.addConsultantDisplayNameToSessionList(response);

    // The pre-batch read went across tenants for members-only chats only.
    var before = Tenants.acrossAll(() -> perRowName(owner));
    assertThat(dto.getDisplayName()).isEqualTo(before).isEqualTo("Members-only owner");
    assertThat(dto.getUsername()).isEqualTo(owner.getUsername());
  }

  @Test
  void anOrdinaryChatDoesNotNameItsOwnerOfAnotherTraeger() {
    var owner = named(fixtures.consultant(FOREIGN), "Ordinary owner");
    var chat = chat(owner, false);

    var dto = new GroupSessionConsultantDTO();
    dto.setId(owner.getId());
    var response = groupResponse(dto, chat.getId());

    facade.addConsultantDisplayNameToSessionList(response);

    assertThat(perRowName(owner)).isNull();
    assertThat(dto.getDisplayName()).isNull();
    assertThat(dto.getUsername()).isNull();
  }

  @Test
  void anOrdinaryChatOfAnotherTraegerDoesNotGiveItsOwnersRealNameOrUsername() {
    var viewer = fixtures.consultant(OWN);
    var owner = named(fixtures.consultant(FOREIGN), "Ordinary owner");
    var chat = chat(owner, false);
    join(chat, viewer);

    var row = chatRowFor(chat, viewer);

    assertThat(row.getId()).isEqualTo(owner.getId());
    assertThat(row.getFirstName()).isNull();
    assertThat(row.getLastName()).isNull();
    assertThat(row.getUsername()).isNull();
  }

  @Test
  void aMembersOnlyChatStillGivesItsOwnersRealNameAndUsernameAcrossTraeger() {
    var viewer = fixtures.consultant(OWN);
    var owner = named(fixtures.consultant(FOREIGN), "Members-only owner");
    var chat = chat(owner, true);
    join(chat, viewer);

    var row = chatRowFor(chat, viewer);

    assertThat(row.getFirstName()).isEqualTo(owner.getFirstName());
    assertThat(row.getLastName()).isEqualTo(owner.getLastName());
    assertThat(row.getUsername()).isEqualTo(owner.getUsername());
  }

  @Test
  void anOrdinaryChatOfTheSameTraegerStillGivesItsOwnersRealNameAndUsername() {
    var viewer = fixtures.consultant(OWN);
    var owner = named(fixtures.consultant(OWN), "Same Träger owner");
    var chat = chat(owner, false);
    join(chat, viewer);

    var row = chatRowFor(chat, viewer);

    assertThat(row.getFirstName()).isEqualTo(owner.getFirstName());
    assertThat(row.getLastName()).isEqualTo(owner.getLastName());
    assertThat(row.getUsername()).isEqualTo(owner.getUsername());
  }

  @Test
  void aTeamSessionAdvisedFromAnotherTraegerDoesNotGiveTheAdvisorsRealName() {
    var viewer = fixtures.consultant(OWN, AGENCY);
    var advisor = fixtures.consultant(FOREIGN);
    var session = teamSession(fixtures.adviceSeeker(OWN), advisor);

    var row = sessionRowFor(session, viewer);

    assertThat(row.getId()).isEqualTo(advisor.getId());
    assertThat(row.getFirstName()).isNull();
    assertThat(row.getLastName()).isNull();
  }

  @Test
  void aTeamSessionAdvisedInTheSameTraegerStillGivesTheAdvisorsRealName() {
    var viewer = fixtures.consultant(OWN, AGENCY);
    var advisor = fixtures.consultant(OWN, AGENCY);
    var session = teamSession(fixtures.adviceSeeker(OWN), advisor);

    var row = sessionRowFor(session, viewer);

    assertThat(row.getFirstName()).isEqualTo(advisor.getFirstName());
    assertThat(row.getLastName()).isEqualTo(advisor.getLastName());
  }

  @Test
  void anAskerOfTheCounsellorsTraegerStillSeesTheCounsellorsUsername() {
    var counsellor = fixtures.consultant(OWN, AGENCY);
    var asker = fixtures.adviceSeeker(OWN);
    fixtures.session(asker, AGENCY, counsellor);

    var owner = askerRow(OWN, asker.getUserId());

    assertThat(owner.getConsultantId()).isEqualTo(counsellor.getId());
    assertThat(owner.getUsername()).isEqualTo(counsellor.getUsername());
  }

  @Test
  void aGuestOfAnotherTraegerGetsNoUsernameOfTheAcceptingCounsellor() {
    // #774: the guest keeps their own tenant; the display name already stays empty for them.
    var counsellor = fixtures.consultant(OWN, AGENCY);
    var guest = fixtures.adviceSeeker(FOREIGN);
    fixtures.session(guest, AGENCY, counsellor);

    var owner = askerRow(FOREIGN, guest.getUserId());

    assertThat(owner.getConsultantId()).isEqualTo(counsellor.getId());
    assertThat(owner.getUsername()).isNull();
  }

  private SessionConsultantForConsultantDTO chatRowFor(Chat chat, Consultant viewer) {
    var rows = chatListService.getChatSessionsForConsultantByIds(Set.of(chat.getId()), viewer);
    assertThat(rows).hasSize(1);
    return rows.getFirst().getConsultant();
  }

  private SessionConsultantForConsultantDTO sessionRowFor(Session session, Consultant viewer) {
    // The fixture links the agency after saving the counsellor; the caller's account carries it.
    viewer
        .getConsultantAgencies()
        .add(ConsultantAgency.builder().consultant(viewer).agencyId(AGENCY).tenantId(OWN).build());
    var rows =
        sessionService.getSessionsByIds(
            viewer, Set.of(session.getId()), Set.of(UserRole.CONSULTANT.getValue()));
    assertThat(rows).hasSize(1);
    return rows.getFirst().getConsultant();
  }

  private SessionConsultantForUserDTO askerRow(long tenant, String userId) {
    var rows = Tenants.in(tenant, () -> sessionService.getSessionsForUserId(userId));
    assertThat(rows).hasSize(1);
    return rows.getFirst().getConsultant();
  }

  private Session teamSession(de.caritas.cob.userservice.api.model.User asker, Consultant advisor) {
    var session = fixtures.session(asker, AGENCY, advisor);
    return Tenants.acrossAll(
        () -> {
          var stored = sessionRepository.findById(session.getId()).orElseThrow();
          stored.setTeamSession(true);
          return sessionRepository.save(stored);
        });
  }

  private void join(Chat chat, Consultant consultant) {
    var saved =
        Tenants.acrossAll(
            () ->
                participantRepository.save(
                    GroupChatParticipant.builder()
                        .chatId(chat.getId())
                        .seriesId(chat.getId())
                        .consultantId(consultant.getId())
                        .role(ParticipantRole.PARTICIPANT)
                        .build()));
    participantIds.add(saved.getId());
  }

  private String perRowName(Consultant owner) {
    return accountManager
        .findConsultantByUsername(owner.getUsername())
        .map(userDtoMapper::displayNameOf)
        .orElse(null);
  }

  private static GroupSessionListResponseDTO groupResponse(
      GroupSessionConsultantDTO owner, Long chatId) {
    var chat = new UserChatDTO();
    chat.setId(chatId);
    var row = new GroupSessionResponseDTO();
    row.setChat(chat);
    row.setConsultant(owner);
    var response = new GroupSessionListResponseDTO();
    response.setSessions(List.of(row));
    return response;
  }

  private static ConsultantSessionResponseDTO consultantRow(Consultant owner) {
    return new ConsultantSessionResponseDTO()
        .consultant(
            new SessionConsultantForConsultantDTO()
                .id(owner.getId())
                .username(owner.getUsername()));
  }

  private Consultant named(Consultant consultant, String displayName) {
    return Tenants.acrossAll(
        () -> {
          var stored = consultantRepository.findById(consultant.getId()).orElseThrow();
          stored.setDisplayName(displayName);
          return consultantRepository.save(stored);
        });
  }

  private Chat chat(Consultant owner, boolean membersOnly) {
    var start = LocalDateTime.now().plusDays(1);
    var chat =
        Chat.builder()
            .topic("Parity " + UUID.randomUUID().toString().substring(0, 8))
            .initialStartDate(start)
            .startDate(start)
            .duration(60)
            .consultingTypeId(1)
            .membersOnly(membersOnly)
            .chatOwner(owner)
            .conversationType(ConversationType.INTERNAL_GROUP)
            .build();
    var saved = Tenants.acrossAll(() -> chatRepository.save(chat));
    chatIds.add(saved.getId());
    return saved;
  }
}
