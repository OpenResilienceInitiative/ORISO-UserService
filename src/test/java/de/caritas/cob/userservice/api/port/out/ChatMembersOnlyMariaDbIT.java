package de.caritas.cob.userservice.api.port.out;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupSessionConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserChatDTO;
import de.caritas.cob.userservice.api.adapters.web.mapping.UserDtoMapper;
import de.caritas.cob.userservice.api.container.SessionListQueryParameter;
import de.caritas.cob.userservice.api.conversation.service.EnquiryReader;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.facade.sessionlist.SessionListFacade;
import de.caritas.cob.userservice.api.facade.userdata.ConsultantDataFacade;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.in.AccountManaging;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.calendar.CalendarRoomAccess;
import de.caritas.cob.userservice.api.service.chat.DatabaseMemberSetLock;
import de.caritas.cob.userservice.api.service.chat.GroupChatConsultantAccess;
import de.caritas.cob.userservice.api.service.chat.GroupChatInviteTokenService;
import de.caritas.cob.userservice.api.service.chat.InternalGroupChatRecipientScopeResolver;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAcceptance;
import de.caritas.cob.userservice.api.service.matrix.MatrixRoomMembershipProvider;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.session.SessionSupervisionMarkerService;
import de.caritas.cob.userservice.api.service.sessionappointment.AbsenceAppointmentCancellation;
import de.caritas.cob.userservice.api.service.sessionlist.ChatListService;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantChatEnricher;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionEnricher;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionListService;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionReader;
import de.caritas.cob.userservice.api.service.sessionlist.UserSessionListService;
import jakarta.persistence.EntityManagerFactory;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * #1418: the room for a selection of colleagues is members-only. On the real MariaDB schema built
 * by Liquibase this proves the new {@code chat.members_only} column (existing rows stay open), the
 * queries that select it and the participant lookups used for room reuse. The list cases also
 * exercise the migrated indexes, access predicates and SQL budgets on the production dialect.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ChatMembersOnlyMariaDbIT {

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry r) {
    r.add("spring.datasource.url", () -> System.getenv("LIQUIBASE_IT_DB_URL"));
    r.add(
        "spring.datasource.username",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_USERNAME", "root"));
    r.add(
        "spring.datasource.password",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_PASSWORD", "root"));
    r.add("spring.liquibase.enabled", () -> "true");
    r.add("spring.liquibase.change-log", () -> "classpath:db/changelog/userservice-master.xml");
    r.add("spring.liquibase.contexts", () -> "dev,seed,session-room-index");
    r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    r.add("multitenancy.enabled", () -> "false");
  }

  @Autowired JdbcTemplate jdbc;
  @Autowired DataSource dataSource;
  @Autowired ChatRepository chats;
  @Autowired SessionRepository sessions;
  @Autowired SessionSupervisorRepository supervisors;
  @Autowired PlatformTransactionManager transactions;
  @Autowired EntityManagerFactory entityManagerFactory;
  @Autowired ChatAgencyRepository chatAgencies;
  @Autowired ConsultantRepository consultants;
  @Autowired ConsultantSessionListRepository sessionLists;
  @Autowired GroupChatParticipantRepository participants;

  /** The chat id has no database default; a range of its own keeps the rows apart from seeds. */
  private static final AtomicLong nextChatId = new AtomicLong(918_000_000L);

  private String owner;
  private String colleague;
  private String third;
  private String advice;
  private final List<Long> chatIds = new ArrayList<>();

  @BeforeEach
  void givenThreeColleaguesAndAnAdviceSeeker() {
    owner = consultant("owner");
    colleague = consultant("colleague");
    third = consultant("third");
    advice = asker();
  }

  private String asker() {
    var id = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO user (user_id, username, email, language_formal, language_code,"
            + " encourage_2fa, create_date, update_date, magic_link_login_enabled,"
            + " temporary_account, tenant_id)"
            + " VALUES (?, ?, ?, 0, 'de', 0, NOW(), NOW(), 0, 0, 1)",
        id,
        id,
        id + "@example.invalid");
    return id;
  }

  @AfterEach
  void cleanup() {
    jdbc.update("DELETE FROM group_chat_participant WHERE consultant_id = ?", owner);
    jdbc.update("DELETE FROM consultant_agency WHERE consultant_id = ?", owner);
    jdbc.update("DELETE FROM user_chat WHERE user_id = ?", advice);
    jdbc.update("DELETE FROM user_agency WHERE user_id = ?", advice);
    for (Long id : chatIds) {
      jdbc.update("DELETE FROM group_chat_participant WHERE series_id = ?", id);
      jdbc.update("DELETE FROM chat_agency WHERE chat_id = ?", id);
      jdbc.update("DELETE FROM chat WHERE id = ?", id);
    }
    jdbc.update("DELETE FROM session_supervisor WHERE supervisor_consultant_id = ?", owner);
    jdbc.update("DELETE FROM session WHERE user_id = ?", advice);
    jdbc.update("DELETE FROM user WHERE user_id = ?", advice);
    for (String id : List.of(owner, colleague, third)) {
      jdbc.update("DELETE FROM consultant WHERE consultant_id = ?", id);
    }
  }

  @Test
  void aChatCreatedWithoutTheColumnIsNotMembersOnly() {
    var id = chat(null);

    assertThat(chats.findById(id).orElseThrow().isMembersOnly()).isFalse();
  }

  @Test
  void theFlagIsStoredAndReadBackThroughTheUserListQueries() {
    var open = chat(false);
    var closed = chat(true);
    jdbc.update(
        "INSERT INTO user_chat (id, user_id, chat_id) VALUES (?, ?, ?)", open, advice, open);
    jdbc.update(
        "INSERT INTO user_chat (id, user_id, chat_id) VALUES (?, ?, ?)", closed, advice, closed);

    assertThat(chats.findById(closed).orElseThrow().isMembersOnly()).isTrue();
    assertThat(chats.findById(open).orElseThrow().isMembersOnly()).isFalse();
    var links = chats.findUserChatLinks(advice);
    assertThat(links)
        .allMatch(UserChatLink::assigned)
        .extracting(UserChatLink::chatId)
        .containsExactlyInAnyOrder(open, closed);
    assertThat(chats.findVisibleUserPage(advice, List.of(open, closed)))
        .filteredOn(c -> c.isMembersOnly())
        .extracting(c -> c.getId())
        .containsExactly(closed);
  }

  @Test
  void listLookupsHaveIndexesStartingWithTheColumnsUsedForSelection() {
    var indexes =
        jdbc.queryForList(
            """
        SELECT CONCAT(table_name, '(', GROUP_CONCAT(column_name ORDER BY seq_in_index), ')')
        FROM information_schema.statistics
        WHERE table_schema = DATABASE()
          AND table_name IN ('chat', 'group_chat_participant', 'chat_agency',
            'consultant_agency', 'session_supervisor', 'session', 'calendar_group_appointment')
        GROUP BY table_name, index_name
        """,
            String.class);

    assertThat(indexes)
        .contains(
            "chat(matrix_room_id,members_only)",
            "session(matrix_room_id)",
            "session(main_topic_id,status,consultant_id)",
            "calendar_group_appointment(chat_id)",
            "chat_agency(agency_id,chat_id)",
            "group_chat_participant(consultant_id,series_id,chat_id)",
            "session_supervisor(supervisor_consultant_id,is_active,session_id)",
            "session_supervisor(session_id,is_active)",
            "consultant_agency(agency_id,delete_date,consultant_id)");
  }

  private void linkViewer(Long agency) {
    jdbc.update(
        "INSERT INTO consultant_agency (id, tenant_id, consultant_id, agency_id) VALUES (?, 1, ?, ?)",
        nextChatId.incrementAndGet(),
        owner,
        agency);
  }

  private void caseInAgency(long sessionId, long agency, boolean team) {
    caseInAgency(sessionId, agency, team, advice, colleague);
  }

  private void caseInAgency(
      long sessionId, long agency, boolean team, String asker, String assigned) {
    jdbc.update(
        """
        INSERT INTO session (id,tenant_id,user_id,consultant_id,consulting_type,postcode,status,
          is_team_session,agency_id,matrix_room_id,conversation_type,message_date)
        VALUES (?,1,?,?,0,'12345',2,?,?,?,'INTERNAL_GROUP','2026-02-01')
        """,
        sessionId,
        asker,
        assigned,
        team,
        agency,
        "!case-" + sessionId);
  }

  @Test
  void removingTheViewerAgencyBetweenReadsRevokesAgencyOnlyCasesAndRooms() {
    var agency = nextChatId.incrementAndGet();
    linkViewer(agency);
    var open = chat(false);
    jdbc.update("UPDATE chat SET matrix_room_id=? WHERE id=?", "room-" + open, open);
    jdbc.update(
        "INSERT INTO chat_agency (id,chat_id,agency_id) VALUES (?,?,?)", open, open, agency);
    var sessionId = nextChatId.incrementAndGet();
    caseInAgency(sessionId, agency, true);
    var statuses = Set.of(SessionStatus.IN_PROGRESS);
    var initialAgencies = Set.of(agency);
    assertThat(chats.findVisibleListRows(owner, initialAgencies))
        .extracting(ChatListRow::id)
        .contains(open);
    assertThat(sessionLists.team(owner, statuses, initialAgencies))
        .extracting(row -> row.getId())
        .contains(sessionId);

    jdbc.update("UPDATE consultant_agency SET delete_date=NOW() WHERE consultant_id=?", owner);

    assertThat(chats.findVisibleListPage(owner, initialAgencies, List.of(open))).isEmpty();
    assertThat(sessionLists.teamPage(owner, statuses, initialAgencies, List.of(sessionId)))
        .isEmpty();
  }

  @Test
  void aLegacySelfHelpRoomNeedsTheOwnersTenantEvenIfTheAgencyIdMatches() {
    var agency = nextChatId.incrementAndGet();
    linkViewer(agency);
    var viewer = consultants.findById(owner).orElseThrow();
    viewer.setConsultantAgencies(
        Set.of(ConsultantAgency.builder().id(1L).agencyId(agency).build()));
    var room = chat(false);
    jdbc.update("UPDATE consultant SET tenant_id=2 WHERE consultant_id=?", colleague);
    jdbc.update(
        "UPDATE chat SET consultant_id_owner=?,matrix_room_id=?,conversation_type='SELF_HELP' WHERE id=?",
        colleague,
        "room-" + room,
        room);
    jdbc.update(
        "INSERT INTO chat_agency (id,chat_id,agency_id) VALUES (?,?,?)", room, room, agency);
    var tokens = mock(GroupChatInviteTokenService.class);
    var service = lists(tokens);
    assertThat(service.candidates(viewer)).isEmpty();
    assertThat(service.getChatsForConsultant(viewer, Map.of(room, "room-" + room))).isEmpty();
    org.mockito.Mockito.verifyNoInteractions(tokens);
  }

  @Test
  void calendarMembershipCannotGrantAnUnrelatedSessionWithTheSameNumber() {
    var calendar = chat(true);
    var sameNumber = chat(true);
    var legacy = nextChatId.incrementAndGet();
    jdbc.update(
        "UPDATE chat SET conversation_type='SELF_HELP',appointment_room=1 WHERE id=?", calendar);
    for (var id : List.of(calendar, sameNumber, legacy)) {
      caseInAgency(id, 42, false);
      jdbc.update(
          "INSERT INTO group_chat_participant (chat_id,series_id,consultant_id,participant_role) VALUES (?,?,?,'OWNER')",
          id,
          id.equals(legacy) ? null : id,
          owner);
    }
    var ids = List.of(calendar, sameNumber, legacy);
    assertThat(participants.findMemberSessionIds(owner, ids))
        .containsExactlyInAnyOrder(sameNumber, legacy);
    assertThat(participants.existsByChatIdAndConsultantId(calendar, owner)).isFalse();
    assertThat(participants.existsByChatIdAndConsultantId(sameNumber, owner)).isTrue();
    assertThat(sessionLists.participating(owner))
        .extracting(row -> row.getId())
        .containsExactlyInAnyOrder(sameNumber, legacy);
    assertThat(sessionLists.teamPage(owner, Set.of(SessionStatus.IN_PROGRESS), Set.of(42L), ids))
        .extracting(Session::getId)
        .containsExactlyInAnyOrder(sameNumber, legacy);
    assertThat(participants.findBySeriesId(calendar)).hasSize(1);
  }

  @Test
  void aCalendarRoomWithoutLiveAdmissionIsExcludedBeforeCountingAndBeforeMinting() {
    var room = chat(true);
    jdbc.update(
        "UPDATE chat SET matrix_room_id=?, conversation_type='SELF_HELP',appointment_room=1 WHERE id=?",
        "room-" + room,
        room);
    jdbc.update(
        "INSERT INTO group_chat_participant (chat_id,series_id,consultant_id,participant_role) VALUES (?,?,?,'OWNER')",
        room,
        room,
        owner);
    var viewer = consultants.findById(owner).orElseThrow();
    viewer.setConsultantAgencies(Set.of());
    var tokens = mock(GroupChatInviteTokenService.class);
    var service = lists(tokens);
    assertThat(service.candidates(viewer)).isEmpty();
    assertThat(service.getChatsForConsultant(viewer, Map.of(room, "room-" + room))).isEmpty();
    assertThat(service.getChatSessionsForConsultantByIds(Set.of(room), viewer)).isEmpty();
    org.mockito.Mockito.verifyNoInteractions(tokens);
  }

  @Test
  void theDirectSupervisionLookupIgnoresInactiveAndUnrequestedGrants() {
    var selected = nextChatId.incrementAndGet();
    var removed = nextChatId.incrementAndGet();
    var other = nextChatId.incrementAndGet();
    for (var id : List.of(selected, removed, other)) {
      caseInAgency(id, 42, false);
      jdbc.update(
          """
          INSERT INTO session_supervisor
            (session_id, supervisor_consultant_id, added_by_consultant_id, added_date, is_active)
          VALUES (?, ?, ?, NOW(), ?)
          """,
          id,
          owner,
          colleague,
          id != removed);
    }
    var requested = List.of(selected, removed);
    assertThat(supervisors.findSupervisedSessionIds(owner, requested)).containsExactly(selected);
    assertThat(supervisors.findSupervisedSessionIds(third, requested)).isEmpty();
    jdbc.update("UPDATE session_supervisor SET is_active=0 WHERE session_id=?", selected);
    assertThat(supervisors.findSupervisedSessionIds(owner, requested)).isEmpty();
  }

  @Test
  void concurrentReadersDoNotRotateLegacyGroupInvitations() throws Exception {
    var first = chat(true);
    var second = chat(true);
    var service =
        new GroupChatInviteTokenService(
            new NamedParameterJdbcTemplate(jdbc),
            transactions,
            GroupChatInviteTokenService.Mode.COMPATIBLE,
            1);
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var a =
          pool.submit(
              () -> {
                start.await();
                return service.tokensFor(List.of(first, second));
              });
      var b =
          pool.submit(
              () -> {
                start.await();
                return service.tokensFor(List.of(second, first));
              });
      start.countDown();
      var tokens = a.get(30, TimeUnit.SECONDS);
      assertThat(b.get(30, TimeUnit.SECONDS)).isEqualTo(tokens);
      assertThat(tokens).containsOnlyKeys(first, second);
      assertThat(tokens.get(first)).isNotBlank().isNotEqualTo(tokens.get(second));
      assertThat(
              jdbc.queryForObject("SELECT invite_token FROM chat WHERE id=?", String.class, first))
          .isEqualTo(tokens.get(first));
    }
  }

  @Test
  void anOlderChatEditCannotOverwriteAnInviteMintedByAnotherTransaction() {
    var id = chat(true);
    var writer = new TransactionTemplate(transactions);
    var other = new TransactionTemplate(transactions);
    other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    var service =
        new GroupChatInviteTokenService(
            new NamedParameterJdbcTemplate(jdbc),
            transactions,
            GroupChatInviteTokenService.Mode.COMPATIBLE,
            1);
    var issued =
        writer.execute(
            status -> {
              var stale = chats.findById(id).orElseThrow();
              assertThat(stale.getInviteToken()).isNull();
              var token = other.execute(nested -> service.tokensFor(List.of(id)).get(id));
              stale.setTopic("Changed topic");
              return token;
            });
    var updated = chats.findById(id).orElseThrow();
    assertThat(updated.getTopic()).isEqualTo("Changed topic");
    assertThat(updated.getInviteToken()).isNotBlank().isEqualTo(issued);
  }

  private enum Selection {
    ROOM,
    ID,
    ASKER
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(Selection.class)
  @Transactional
  void directDetailsIncludeDistinctAccountsAndBatchTheirSessionData(Selection selection) {
    var rooms = new java.util.HashSet<String>();
    var ids = new java.util.HashSet<Long>();
    for (int i = 0; i < 20; i++) {
      var id = nextChatId.incrementAndGet();
      caseInAgency(
          id, 42, false, selection == Selection.ASKER ? advice : asker(), consultant("owner-" + i));
      rooms.add("!case-" + id);
      ids.add(id);
    }
    var stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    var wasEnabled = stats.isStatisticsEnabled();
    stats.setStatisticsEnabled(true);
    try {
      long before = stats.getPrepareStatementCount();
      var rows =
          switch (selection) {
            case ROOM -> sessions.findByMatrixRoomIdIn(rooms);
            case ID -> sessions.findListDetailsByIds(ids);
            case ASKER -> sessions.findByUserUserId(advice);
          };
      assertThat(rows).hasSize(20);
      for (var row : rows) {
        assertThat(row.getUser().getUsername()).isNotBlank();
        assertThat(row.getConsultant().getUsername()).isNotBlank();
        assertThat(row.getSessionData()).isEmpty();
      }
      assertThat(stats.getPrepareStatementCount() - before).isLessThanOrEqualTo(2);
    } finally {
      stats.setStatisticsEnabled(wasEnabled);
    }
  }

  @Test
  void bothCandidateAndPageQueriesRespectRosterAgencyAndMembershipChanges() {
    var agency = nextChatId.incrementAndGet();
    linkViewer(agency);
    var open = chat(false);
    var explicit = chat(false);
    var notInvited = chat(false);
    var empty = chat(true);
    var memberElsewhere = chat(true);
    var outsideAgency = chat(false);
    for (var id : chatIds) {
      jdbc.update("UPDATE chat SET matrix_room_id = ? WHERE id = ?", "room-" + id, id);
      if (id != memberElsewhere && id != outsideAgency) {
        jdbc.update(
            "INSERT INTO chat_agency (id, chat_id, agency_id) VALUES (?, ?, ?)", id, id, agency);
      }
    }
    member(explicit, owner, "CO_MODERATOR");
    member(notInvited, colleague, "OWNER");
    member(memberElsewhere, owner, "OWNER");
    member(outsideAgency, owner, "OWNER");

    assertThat(chats.findVisibleListRows(owner, Set.of(agency)))
        .extracting(ChatListRow::id)
        .containsExactlyInAnyOrder(open, explicit, memberElsewhere);
    assertThat(chats.findVisibleListRows(owner, Set.of()))
        .extracting(ChatListRow::id)
        .containsExactly(memberElsewhere);
    jdbc.update("DELETE FROM group_chat_participant WHERE series_id = ?", memberElsewhere);
    assertThat(chats.findVisibleListPage(owner, Set.of(agency), chatIds))
        .extracting(chat -> chat.getId())
        .containsExactlyInAnyOrder(open, explicit);
  }

  @Test
  void legacyModeratorLookupExcludesDeletedConsultantsAndRemovedAgencyLinks() {
    var agency = nextChatId.incrementAndGet();
    try {
      for (var id : List.of(owner, colleague, third)) {
        jdbc.update(
            "UPDATE consultant SET matrix_user_id = ? WHERE consultant_id = ?", "@" + id, id);
        jdbc.update(
            "INSERT INTO consultant_agency (id, tenant_id, consultant_id, agency_id) VALUES (?, 1, ?, ?)",
            nextChatId.incrementAndGet(),
            id,
            agency);
      }
      jdbc.update("UPDATE consultant SET delete_date=NOW() WHERE consultant_id = ?", third);
      jdbc.update(
          "UPDATE consultant_agency SET delete_date=NOW() WHERE consultant_id = ?", colleague);

      assertThat(consultants.findChatModerators(List.of(agency)))
          .containsExactly(new ChatModeratorRow(agency, "@" + owner));
    } finally {
      jdbc.update("DELETE FROM consultant_agency WHERE agency_id = ?", agency);
    }
  }

  @Test
  void userListQueriesDoNotLoadEveryOwnerSeparatelyOrHydrateUnrequestedChats() {
    var agency = nextChatId.incrementAndGet();
    for (var advisor : List.of(owner, colleague, third)) {
      var id = chat(false);
      jdbc.update(
          "UPDATE chat SET matrix_room_id = ?, consultant_id_owner = ? WHERE id = ?",
          "room-" + id,
          advisor,
          id);
      jdbc.update(
          "INSERT INTO chat_agency (id, chat_id, agency_id) VALUES (?, ?, ?)", id, id, agency);
      jdbc.update("INSERT INTO user_chat (id, user_id, chat_id) VALUES (?, ?, ?)", id, advice, id);
    }
    jdbc.update(
        "INSERT INTO user_agency (id, user_id, agency_id) VALUES (?, ?, ?)",
        agency,
        advice,
        agency);
    var service = lists(mock(GroupChatInviteTokenService.class));
    var stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    var wasEnabled = stats.isStatisticsEnabled();
    stats.setStatisticsEnabled(true);
    try {
      long before = stats.getPrepareStatementCount();
      var all = service.getChatsForUserId(advice);
      assertThat(all).hasSize(3);
      assertThat(stats.getPrepareStatementCount() - before).isLessThanOrEqualTo(5);

      var wanted = chatIds.getFirst();
      var loaded = stats.getEntityLoadCount();
      var byId = service.getChatsForUserByIds(advice, Set.of(wanted));
      assertThat(byId).extracting(row -> row.getChat().getId()).containsExactly(wanted);
      assertThat(stats.getEntityLoadCount() - loaded)
          .as("only the requested chat and owner")
          .isLessThanOrEqualTo(2);
      assertThat(service.getChatsForUserByRoomIds(advice, Set.of("room-" + wanted)))
          .extracting(row -> row.getChat().getId())
          .containsExactly(wanted);
    } finally {
      stats.setStatisticsEnabled(wasEnabled);
    }
  }

  @Test
  void userListRechecksBothAssignmentAndAgencyBeforeReturningChatDetails() {
    var assigned = chat(false);
    var viaAgency = chat(false);
    var agency = nextChatId.incrementAndGet();
    jdbc.update(
        "INSERT INTO user_chat (id, user_id, chat_id) VALUES (?, ?, ?)",
        assigned,
        advice,
        assigned);
    jdbc.update(
        "INSERT INTO user_agency (id, user_id, agency_id) VALUES (?, ?, ?)",
        agency,
        advice,
        agency);
    jdbc.update(
        "INSERT INTO chat_agency (id, chat_id, agency_id) VALUES (?, ?, ?)",
        viaAgency,
        viaAgency,
        agency);
    var changing = mock(ChatRepository.class, delegatesTo(chats));
    doAnswer(
            call -> {
              var links = chats.findUserChatLinks(advice);
              assertThat(links)
                  .extracting(UserChatLink::chatId)
                  .containsExactlyInAnyOrder(assigned, viaAgency);
              jdbc.update("DELETE FROM consultant_agency WHERE consultant_id = ?", owner);
              jdbc.update("DELETE FROM user_chat WHERE user_id = ?", advice);
              jdbc.update("DELETE FROM user_agency WHERE user_id = ?", advice);
              return links;
            })
        .when(changing)
        .findUserChatLinks(advice);

    assertThat(lists(changing, mock(GroupChatInviteTokenService.class)).getChatsForUserId(advice))
        .isEmpty();
  }

  @Test
  void listingManySeriesReadsMembershipsAndProfilesInBatches() {
    var agency = nextChatId.incrementAndGet();
    var viewer = consultants.findById(owner).orElseThrow();
    viewer.setConsultantAgencies(
        Set.of(ConsultantAgency.builder().id(1L).agencyId(agency).build()));
    for (int i = 0; i < 21; i++) {
      var id = chat(true);
      jdbc.update(
          "INSERT INTO chat_agency (id, chat_id, agency_id) VALUES (?, ?, ?)", id, id, agency);
      jdbc.update("UPDATE chat SET matrix_room_id = ? WHERE id = ?", "room-" + id, id);
      member(id, i == 20 ? third : owner, "OWNER");
      member(id, colleague, "CO_MODERATOR");
    }

    var service = lists(mock(GroupChatInviteTokenService.class));
    var stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    var wasEnabled = stats.isStatisticsEnabled();
    stats.setStatisticsEnabled(true);
    try {
      long before = stats.getPrepareStatementCount();
      var candidates = service.candidates(viewer);
      var rows =
          service.getChatsForConsultant(
              viewer,
              candidates.stream()
                  .collect(Collectors.toMap(ChatListRow::id, ChatListRow::matrixRoomId)));
      long statements = stats.getPrepareStatementCount() - before;

      assertThat(candidates).hasSize(20);
      assertThat(rows)
          .hasSize(20)
          .allSatisfy(
              row -> {
                assertThat(row.getChat().getId()).isNotEqualTo(chatIds.getLast());
                assertThat(row.getChat().getModerators())
                    .containsExactlyInAnyOrder(owner, colleague);
                assertThat(row.getChat().getParticipants())
                    .extracting(p -> p.getConsultantId())
                    .containsExactlyInAnyOrder(owner, colleague);
              });
      assertThat(statements)
          .as("SQL statements for 21 series, two participants per visible chat")
          .isLessThanOrEqualTo(5);
    } finally {
      stats.setStatisticsEnabled(wasEnabled);
    }
  }

  private ChatListService lists(GroupChatInviteTokenService tokens) {
    return lists(chats, tokens);
  }

  private ChatListService lists(ChatRepository repository, GroupChatInviteTokenService tokens) {
    return new ChatListService(
        repository,
        participants,
        chatAgencies,
        consultants,
        mock(AgencyService.class),
        new GroupChatConsultantAccess(
            participants,
            mock(InternalGroupChatRecipientScopeResolver.class),
            new MembersOnlyChatAccess(chats, participants)),
        new MembersOnlyChatAccess(chats, participants),
        mock(CalendarRoomAccess.class),
        tokens,
        new ConsultantDisplayNameResolver(),
        de.caritas.cob.userservice.api.service.chat.CrossTraegerNamesFixture.unrestricted());
  }

  private ConsultantDataFacade nameFacade() {
    return new ConsultantDataFacade(
        new ConsultantService(consultants, mock(ConsultantMobileTokenRepository.class)),
        mock(AccountManaging.class),
        mock(UserDtoMapper.class),
        new MembersOnlyChatAccess(chats, participants),
        mock(AbsenceAppointmentCancellation.class));
  }

  @Test
  void directRoomOwnerNamesNeedOneScopeQueryAndOneProjectionPerScope() {
    var names = nameFacade();
    var encoded = new UsernameTranscoder().encodeUsername("Public name");
    jdbc.update(
        "UPDATE consultant SET display_name=?, internal_display_name='Private' WHERE consultant_id=?",
        encoded,
        owner);
    jdbc.update(
        "UPDATE consultant SET delete_date=NOW(), display_name='Deleted' WHERE consultant_id=?",
        third);
    var rows = new ArrayList<GroupSessionResponseDTO>();
    for (int i = 0; i < 20; i++) {
      var row =
          new GroupSessionResponseDTO()
              .chat(new UserChatDTO())
              .consultant(new GroupSessionConsultantDTO());
      row.getChat().setId(chat(i % 2 == 0));
      row.getConsultant().setId(i == 19 ? third : i == 18 ? colleague : owner);
      rows.add(row);
    }
    var stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    var wasEnabled = stats.isStatisticsEnabled();
    stats.setStatisticsEnabled(true);
    try {
      long before = stats.getPrepareStatementCount();
      long loaded = stats.getEntityLoadCount();

      names.addConsultantDisplayNameToSessionList(new GroupSessionListResponseDTO().sessions(rows));

      assertThat(stats.getPrepareStatementCount() - before).isEqualTo(3);
      assertThat(stats.getEntityLoadCount() - loaded).isZero();
      assertThat(rows.subList(0, 18))
          .allSatisfy(
              row -> {
                assertThat(row.getConsultant().getUsername()).isEqualTo(owner);
                assertThat(row.getConsultant().getDisplayName()).isEqualTo("Public name");
              });
      assertThat(rows.get(18).getConsultant().getUsername()).isEqualTo(colleague);
      assertThat(rows.get(18).getConsultant().getDisplayName()).isNull();
      assertThat(rows.getLast().getConsultant().getUsername()).isNull();
      assertThat(rows.getLast().getConsultant().getDisplayName()).isNull();
    } finally {
      stats.setStatisticsEnabled(wasEnabled);
    }
  }

  @Test
  void ownerNamesUseOneScopedQueryWithoutLoadingFullAccounts() {
    var encoded = new UsernameTranscoder().encodeUsername("Public name");
    jdbc.update("UPDATE consultant SET display_name = ? WHERE consultant_id = ?", encoded, owner);
    jdbc.update(
        "UPDATE consultant SET display_name='Public', internal_display_name='Private' WHERE consultant_id = ?",
        colleague);
    jdbc.update(
        "UPDATE consultant SET display_name='Deleted', delete_date=NOW() WHERE consultant_id = ?",
        third);

    var names = nameFacade();
    var rows =
        List.of(owner, colleague, third, owner).stream()
            .map(
                id ->
                    new ConsultantSessionResponseDTO()
                        .consultant(
                            new SessionConsultantForConsultantDTO()
                                .id(id)
                                .username("username-" + id)))
            .toList();
    var stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    var wasEnabled = stats.isStatisticsEnabled();
    stats.setStatisticsEnabled(true);
    try {
      long before = stats.getPrepareStatementCount();
      long loaded = stats.getEntityLoadCount();

      names.addConsultantDisplayNameToSessionList(rows);

      assertThat(rows)
          .extracting(row -> row.getConsultant().getDisplayName())
          .containsExactly("Public name", "Public", null, "Public name");
      assertThat(stats.getPrepareStatementCount() - before).isEqualTo(1);
      assertThat(stats.getEntityLoadCount() - loaded).isZero();
    } finally {
      stats.setStatisticsEnabled(wasEnabled);
    }
  }

  @Test
  void theLinkedChatUsesOnePageSlotAndOnlyTheVisiblePageCanMintTokens() {
    var agency = nextChatId.incrementAndGet();
    var viewer = consultants.findById(owner).orElseThrow();
    viewer.setConsultantAgencies(
        Set.of(ConsultantAgency.builder().id(1L).agencyId(agency).build()));
    for (int i = 0; i < 4; i++) {
      var id = chat(true);
      jdbc.update(
          "INSERT INTO chat_agency (id, chat_id, agency_id) VALUES (?, ?, ?)", id, id, agency);
      jdbc.update(
          "UPDATE chat SET matrix_room_id = ?, start_date = ? WHERE id = ?",
          "room-" + id,
          LocalDateTime.of(2026, 1, i + 1, 12, 0),
          id);
      member(id, i == 3 ? third : owner, "OWNER");
    }
    var linked = chatIds.getFirst();
    // The founder remains assigned to the case, while the chat now belongs to the viewer.
    var sessionId = linked + 1000;
    jdbc.update(
        """
        INSERT INTO session (id, tenant_id, user_id, consultant_id, consulting_type, postcode,
          status, is_team_session, agency_id, matrix_room_id, conversation_type, message_date)
        VALUES (?, 1, ?, ?, 0, '12345', 2, 1, ?, ?, 'INTERNAL_GROUP', '2026-02-01')
        """,
        sessionId,
        advice,
        colleague,
        agency,
        "room-" + linked);
    jdbc.update(
        """
        INSERT INTO session_supervisor (session_id, supervisor_consultant_id, added_by_consultant_id, added_date)
        VALUES (?, ?, ?, NOW())
        """,
        sessionId,
        owner,
        colleague);
    var reader =
        new ConsultantSessionReader(
            sessionLists,
            new MembersOnlyChatAccess(chats, participants),
            de.caritas.cob.userservice.api.service.chat.CrossTraegerNamesFixture.unrestricted());
    var tokens = mock(GroupChatInviteTokenService.class);
    var chatEnricher =
        new ConsultantChatEnricher(
            mock(MatrixRoomMembershipProvider.class), mock(ConsultantDataFacade.class));
    var service =
        new ConsultantSessionListService(
            mock(SessionService.class),
            mock(EnquiryReader.class),
            lists(tokens),
            reader,
            mock(ConsultantSessionEnricher.class),
            chatEnricher,
            mock(SessionSupervisionMarkerService.class),
            mock(LiveChatAcceptance.class));
    var facade = new SessionListFacade(mock(UserSessionListService.class), service);

    var page =
        facade.retrieveSessionsDtoForAuthenticatedConsultant(
            viewer,
            SessionListQueryParameter.builder().sessionStatus(2).offset(0).count(1).build());

    assertThat(page.getTotal()).isEqualTo(3);
    assertThat(page.getSessions()).hasSize(1);
    assertThat(page.getSessions().getFirst().getSession().getId()).isEqualTo(sessionId);
    assertThat(page.getSessions().getFirst().getChat().getId()).isEqualTo(linked);
    assertThat(page.getSessions().getFirst().getConsultant().getId()).isEqualTo(owner);
    verify(tokens).tokensFor(List.of(linked));
    var team =
        facade.retrieveTeamSessionsDtoForAuthenticatedConsultant(
            viewer, SessionListQueryParameter.builder().offset(0).count(2).build());
    assertThat(team.getTotal()).isEqualTo(3);
    assertThat(team.getSessions())
        .extracting(row -> row.getChat().getId())
        .containsExactly(linked, chatIds.get(2));
    assertThat(team.getSessions().getFirst().getSession().getId()).isEqualTo(sessionId);
    assertThat(team.getSessions().getFirst().getConsultant().getId()).isEqualTo(owner);
  }

  @Test
  void aRoomIsFoundOnlyForExactlyTheSameMembers() {
    var pair = chat(true);
    member(pair, owner, "OWNER");
    member(pair, colleague, "CO_MODERATOR");
    var trio = chat(true);
    member(trio, owner, "OWNER");
    member(trio, colleague, "CO_MODERATOR");
    member(trio, third, "CO_MODERATOR");
    var otherPair = chat(true);
    member(otherPair, colleague, "OWNER");
    member(otherPair, third, "CO_MODERATOR");

    assertThat(participants.findSeriesIdsWithExactParticipants(owner, List.of(owner, colleague), 2))
        .containsExactly(pair);
    assertThat(
            participants.findSeriesIdsWithExactParticipants(
                owner, List.of(owner, colleague, third), 3))
        .containsExactly(trio);
    assertThat(participants.findSeriesIdsWithExactParticipants(owner, List.of(owner, third), 2))
        .isEmpty();
    // The creator narrows the search: a room the creator is not in is never offered.
    assertThat(
            participants.findSeriesIdsWithExactParticipants(
                colleague, List.of(colleague, third), 2))
        .containsExactly(otherPair);
  }

  @Test
  void membershipOfASessionsGroupChatIsLookedUpByItsSessionId() {
    var chat = chat(true);
    member(chat, owner, "OWNER");

    assertThat(participants.existsByChatIdAndConsultantId(chat + 1000, owner)).isTrue();
    assertThat(participants.existsByChatIdAndConsultantId(chat + 1000, colleague)).isFalse();
    assertThat(participants.existsByChatIdAndConsultantId(chat + 2000, owner)).isFalse();
  }

  @Test
  void theMemberSetLockExcludesAnotherReplicaOnTheDatabase() {
    // Two instances stand for two replicas: they share no JVM lock, only the database.
    var replicaA = new DatabaseMemberSetLock(dataSource, 1);
    var replicaB = new DatabaseMemberSetLock(dataSource, 1);
    var people = List.of(owner, colleague);

    try (var held = replicaA.acquire(people)) {
      assertThat(held).isNotNull();
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> replicaB.acquire(List.of(colleague, owner)))
          .isInstanceOfSatisfying(
              CustomValidationHttpStatusException.class,
              busy ->
                  assertThat(busy.getCustomHttpHeaders().getFirst("X-Reason"))
                      .isEqualTo("INTERNAL_CHAT_BUSY"));
      // Other people are not held up.
      try (var other = replicaB.acquire(List.of(owner, third))) {
        assertThat(other).isNotNull();
      }
    }
    // Released: the next request gets it.
    try (var again = replicaB.acquire(people)) {
      assertThat(again).isNotNull();
    }
  }

  private String consultant(String name) {
    var id = UUID.randomUUID().toString();
    jdbc.update(
        "INSERT INTO consultant (consultant_id, username, first_name, last_name, email, tenant_id)"
            + " VALUES (?, ?, ?, 'Synthetic', ?, 1)",
        id,
        id,
        name,
        id + "@example.invalid");
    return id;
  }

  /**
   * @param membersOnly {@code null} leaves the column out, as a row from before #1418 does
   */
  private long chat(Boolean membersOnly) {
    var id = nextChatId.incrementAndGet();
    var columns =
        "id, topic, consulting_type, initial_start_date, start_date, duration, is_repetitive,"
            + " is_active, consultant_id_owner, conversation_type";
    var values = "?, 'Synthetic', 0, NOW(), NOW(), 60, 0, 1, ?, 'INTERNAL_GROUP'";
    var args = new ArrayList<Object>(List.of(id, owner));
    if (membersOnly != null) {
      columns += ", members_only";
      values += ", ?";
      args.add(membersOnly);
    }
    jdbc.update("INSERT INTO chat (" + columns + ") VALUES (" + values + ")", args.toArray());
    chatIds.add(id);
    return id;
  }

  private void member(long chat, String consultantId, String role) {
    jdbc.update(
        "INSERT INTO group_chat_participant (chat_id, series_id, consultant_id, participant_role)"
            + " VALUES (?, ?, ?, ?)",
        chat + 1000,
        chat,
        consultantId,
        role);
  }
}
