package de.caritas.cob.userservice.api.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.Admin.AdminType;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ConsultantTopic;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** The tenant test support behaves like production's tenant model, filter on. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = Replace.NONE)
@TestPropertySource(properties = {"spring.profiles.active=testing", "multitenancy.enabled=true"})
@Import(TenantFixtures.class)
@WithTenant(TenantsIT.OWN)
class TenantsIT {

  static final long OWN = 1L;
  static final long FOREIGN = 2L;

  @Autowired private TenantFixtures fixtures;
  @Autowired private ConsultantRepository consultantRepository;
  @Autowired private SessionRepository sessionRepository;
  @Autowired private AdminRepository adminRepository;
  @Autowired private EntityManager entityManager;
  @Autowired private ConsultantTopicRepository topics;
  @MockitoBean private TenantResolverService tenantResolverService;

  @Test
  void aRowSeededInTheActingTraegerIsVisibleToIt() {
    var consultant = fixtures.consultant(OWN, 1L);

    assertThat(consultantRepository.findById(consultant.getId())).isPresent();
  }

  @Test
  void aRowSeededInAnotherTraegerIsHiddenFromTheActingOne() {
    var consultant = fixtures.consultant(FOREIGN, 1L);

    assertThat(consultantRepository.findById(consultant.getId())).isEmpty();
    assertThat(Tenants.acrossAll(() -> consultantRepository.findById(consultant.getId())))
        .isPresent();
  }

  @Test
  void everySeededRowCarriesItsTraeger() {
    var asker = fixtures.adviceSeeker(FOREIGN);
    var session = fixtures.session(asker, 7L, fixtures.consultant(FOREIGN, 7L));
    var admin = fixtures.admin(FOREIGN, AdminType.AGENCY, 7L);

    Tenants.in(
        FOREIGN,
        () -> {
          assertThat(sessionRepository.findById(session.getId()).orElseThrow().getTenantId())
              .isEqualTo(FOREIGN);
          assertThat(adminRepository.findById(admin.getId()).orElseThrow().getTenantId())
              .isEqualTo(FOREIGN);
        });
    assertThat(sessionRepository.findById(session.getId())).isEmpty();
  }

  @Test
  @WithTenant(FOREIGN)
  void aMethodOverridesTheTraegerOfItsClass() {
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(FOREIGN);
  }

  @Test
  @AsTechnicalUser
  void theTechnicalUserSeesEveryTraeger() {
    var own = fixtures.consultant(OWN);
    var foreign = fixtures.consultant(FOREIGN);

    assertThat(consultantRepository.findById(own.getId())).isPresent();
    assertThat(consultantRepository.findById(foreign.getId())).isPresent();
  }

  @Test
  void aRequestResolvesToTheTraegerTheTestActsIn() {
    assertThat(tenantResolverService.resolve(null)).isEqualTo(OWN);

    Tenants.actIn(FOREIGN);

    assertThat(tenantResolverService.resolve(null)).isEqualTo(FOREIGN);
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(FOREIGN);
  }

  @Test
  void workInAnotherTraegerLeavesTheActingOneInPlace() {
    Tenants.in(FOREIGN, () -> fixtures.consultant(FOREIGN));

    assertThat(TenantContext.getCurrentTenant()).isEqualTo(OWN);
  }

  @Test
  void roomAndIdListsStartWithATenantScopedRootEvenForTheSameAgency() {
    var viewer = fixtures.consultant(OWN, 7L);
    var local = fixtures.session(fixtures.adviceSeeker(OWN), 7L, viewer);
    var foreign =
        fixtures.session(fixtures.adviceSeeker(FOREIGN), 7L, fixtures.consultant(FOREIGN, 7L));
    local.setMatrixRoomId("!local:example.test");
    foreign.setMatrixRoomId("!foreign:example.test");
    Tenants.acrossAll(
        () -> {
          entityManager.flush();
          entityManager.clear();
        });

    assertThat(
            sessionRepository.findByMatrixRoomIdIn(
                Set.of(local.getMatrixRoomId(), foreign.getMatrixRoomId())))
        .extracting(Session::getId)
        .containsExactly(local.getId());
    assertThat(sessionRepository.findListDetailsByIds(Set.of(local.getId(), foreign.getId())))
        .extracting(Session::getId)
        .containsExactly(local.getId());
  }

  @Test
  void roomFallbackNeedsDirectAssignmentMembershipOrALiveQueueGrant() {
    var viewer = fixtures.consultant(OWN, 7L);
    var other = fixtures.consultant(FOREIGN, 7L);
    var assigned = fixtures.session(fixtures.adviceSeeker(FOREIGN), 7L, viewer);
    assigned.setRegistrationType(RegistrationType.ANONYMOUS);
    assigned.setMatrixRoomId("!accepted");
    var hidden = fixtures.session(fixtures.adviceSeeker(FOREIGN), 7L, other);
    hidden.setTeamSession(true);
    hidden.setMatrixRoomId("!agency-only");
    var queue = fixtures.session(fixtures.adviceSeeker(FOREIGN), 7L, null);
    queue.setMatrixRoomId("!offer");
    queue.setStatus(SessionStatus.NEW);
    queue.setRegistrationType(RegistrationType.ANONYMOUS);
    queue.setConversationType(ConversationType.LIVE_CHAT);
    queue.setMainTopicId(11L);
    var otherTopic = fixtures.session(fixtures.adviceSeeker(FOREIGN), 7L, null);
    otherTopic.setMatrixRoomId("!other-topic");
    otherTopic.setStatus(SessionStatus.NEW);
    otherTopic.setRegistrationType(RegistrationType.ANONYMOUS);
    otherTopic.setConversationType(ConversationType.LIVE_CHAT);
    otherTopic.setMainTopicId(22L);
    var now = LocalDateTime.now();
    topics.save(
        ConsultantTopic.builder()
            .consultant(viewer)
            .agencyId(7L)
            .topicId(11L)
            .createDate(now)
            .updateDate(now)
            .build());
    Tenants.acrossAll(
        () -> {
          entityManager.flush();
          entityManager.clear();
        });

    var visible =
        Tenants.acrossAll(
            () ->
                sessionRepository.findCrossTenantRoomsForConsultant(
                    Set.of("!accepted", "!agency-only", "!offer", "!other-topic"),
                    viewer.getId(),
                    RegistrationType.ANONYMOUS));
    assertThat(visible)
        .extracting(Session::getId)
        .containsExactlyInAnyOrder(assigned.getId(), queue.getId());
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(OWN);
  }

  @Test
  void aForeignMemberNeedsTheSameSessionSeriesAndRoomForAnOrdinaryGroup() {
    var viewer = fixtures.consultant(OWN, 7L);
    var owner = fixtures.consultant(FOREIGN, 9L);
    var session = fixtures.session(fixtures.adviceSeeker(FOREIGN), 9L, owner);
    var room = "!team:example.test";
    session.setTeamSession(true);
    session.setConversationType(ConversationType.INTERNAL_GROUP);
    session.setMatrixRoomId(room);
    var start = LocalDateTime.now().plusDays(1);
    var group =
        Chat.builder()
            .topic("Ordinary")
            .initialStartDate(start)
            .startDate(start)
            .duration(60)
            .consultingTypeId(1)
            .membersOnly(false)
            .chatOwner(owner)
            .conversationType(ConversationType.INTERNAL_GROUP)
            .matrixRoomId(room)
            .build();
    Tenants.acrossAll(
        () -> {
          entityManager.persist(group);
          entityManager.flush();
          var grant =
              GroupChatParticipant.builder()
                  .chatId(session.getId())
                  .seriesId(group.getId())
                  .consultantId(viewer.getId())
                  .role(ParticipantRole.PARTICIPANT)
                  .build();
          entityManager.persist(grant);
          entityManager.flush();

          assertThat(visibleSessionIds(room, viewer.getId())).containsExactly(session.getId());
          group.setMatrixRoomId("!replacement:example.test");
          assertThat(visibleSessionIds(room, viewer.getId())).isEmpty();

          group.setMatrixRoomId(room);
          group.setConversationType(ConversationType.SELF_HELP);
          group.setAppointmentRoom(true);
          assertThat(visibleSessionIds(room, viewer.getId())).isEmpty();

          group.setConversationType(ConversationType.INTERNAL_GROUP);
          group.setAppointmentRoom(false);
          grant.setSeriesId(null);
          assertThat(visibleSessionIds(room, viewer.getId())).isEmpty();

          // Members-only rows can predate the series relation.
          group.setMembersOnly(true);
          assertThat(visibleSessionIds(room, viewer.getId())).containsExactly(session.getId());
          entityManager.remove(grant);
          assertThat(visibleSessionIds(room, viewer.getId())).isEmpty();
        });
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(OWN);
  }

  private List<Long> visibleSessionIds(String room, String viewer) {
    entityManager.flush();
    return sessionRepository
        .findCrossTenantRoomsForConsultant(Set.of(room), viewer, RegistrationType.ANONYMOUS)
        .stream()
        .map(Session::getId)
        .toList();
  }
}
