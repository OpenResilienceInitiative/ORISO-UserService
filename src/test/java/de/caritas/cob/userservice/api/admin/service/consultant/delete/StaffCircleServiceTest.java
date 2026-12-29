package de.caritas.cob.userservice.api.admin.service.consultant.delete;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.admin.AdminScope;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.CircleAction;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.CircleDecision;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.CircleKind;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.HandedOver;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.StaffCircleService.NewOwner;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.picture.ConsultantPictureStore;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRow;
import de.caritas.cob.userservice.api.port.out.ChatOccurrenceExceptionRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.archive.PendingCircleDeletionService;
import de.caritas.cob.userservice.api.service.chat.CircleTakeoverService;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.service.deletionsettings.StaffCircleRule;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#2974: no circle goes with its owner's account without a decision about it. */
@ExtendWith(MockitoExtension.class)
class StaffCircleServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-25T10:00:00Z");
  private static final Long TENANT = 3L;

  @Mock ConsultantPictureStore rows;
  @Mock ChatRepository chats;
  @Mock ChatAgencyRepository chatAgencies;
  @Mock ChatOccurrenceExceptionRepository occurrenceExceptions;
  @Mock ConsultantAgencyRepository consultantAgencies;
  @Mock GroupChatParticipantRepository participants;
  @Mock SessionRepository sessions;
  @Mock DeletionSettingsService settings;
  @Mock CircleTakeoverService takeover;
  @Mock PendingCircleDeletionService circleDeletion;
  @Mock AdminScope adminScope;
  @Mock AuthenticatedUser authenticatedUser;
  @Mock EntityManager entityManager;

  private final Consultant leaving = consultant("m-leaving", "Lea", TENANT);
  private final Consultant admin = consultant("z-admin", "Zoe", TENANT);
  private final Consultant anna = consultant("a-anna", "Anna", TENANT);
  private final List<Chat> owned = new ArrayList<>();
  private final List<GroupChatParticipant> roster = new ArrayList<>();
  private final List<ConsultantAgency> relations = new ArrayList<>();
  private final List<ChatAgencyRow> centres = new ArrayList<>();
  private StaffCircleService service;

  @BeforeEach
  void setUp() {
    lenient()
        .when(settings.circleRuleForStaffDeletion())
        .thenReturn(StaffCircleRule.TAKEOVER_PROPOSED);
    lenient().when(chats.findByChatOwnerId(leaving.getId())).thenReturn(owned);
    lenient().when(chats.findByChatOwnerIdForUpdate(leaving.getId())).thenReturn(owned);
    lenient().when(adminScope.current()).thenReturn(new AdminScope.Tenant(TENANT));
    lenient().when(authenticatedUser.getUserId()).thenReturn(admin.getId());
    for (var consultant : List.of(leaving, admin, anna)) {
      lenient().when(rows.lockActiveConsultant(consultant.getId())).thenReturn(consultant);
    }
    lenient()
        .when(participants.findBySeriesIdInOrderById(anyCollection()))
        .thenAnswer(
            call ->
                roster.stream()
                    .filter(
                        row -> call.<Collection<Long>>getArgument(0).contains(row.getSeriesId()))
                    .toList());
    lenient()
        .when(chatAgencies.findAgencyIdsByChatIds(anyCollection()))
        .thenAnswer(
            call ->
                centres.stream()
                    .filter(row -> call.<Collection<Long>>getArgument(0).contains(row.chatId()))
                    .toList());
    lenient()
        .when(consultantAgencies.findByConsultantIdInAndDeleteDateIsNull(anySet()))
        .thenAnswer(
            call ->
                relations.stream()
                    .filter(
                        row ->
                            call.<Set<String>>getArgument(0).contains(row.getConsultant().getId()))
                    .toList());
    service =
        new StaffCircleService(
            rows,
            chats,
            chatAgencies,
            occurrenceExceptions,
            consultantAgencies,
            participants,
            sessions,
            settings,
            takeover,
            circleDeletion,
            adminScope,
            authenticatedUser,
            entityManager,
            Clock.fixed(NOW, ZoneOffset.UTC));
  }

  // --- what the dialog shows

  @Test
  void preview_listsNoOtherChats_andProposesTheDeletingAdmin() {
    circle(7L);
    var appointmentRoom = chat(8L, ConversationType.INTERNAL_GROUP);
    appointmentRoom.setAppointmentRoom(true);
    owned.add(appointmentRoom);
    colleagues(leaving, admin, anna);

    var preview = service.preview(leaving.getId());

    assertThat(preview.rule()).isEqualTo(StaffCircleRule.TAKEOVER_PROPOSED);
    assertThat(preview.archivedCircles()).isZero();
    assertThat(preview.circles()).singleElement();
    var circle = preview.circles().getFirst();
    assertThat(circle.id()).isEqualTo(7L);
    assertThat(circle.kind()).isEqualTo(CircleKind.CIRCLE);
    assertThat(circle.proposedNewOwnerId()).isEqualTo(admin.getId());
    assertThat(circle.newOwners())
        .containsExactly(
            new NewOwner(anna.getId(), "Anna", "Muster"),
            new NewOwner(admin.getId(), "Zoe", "Muster"));
  }

  @Test
  void preview_offersATeamChatLikeACircle_andSaysWhatItIs() {
    teamChat(8L);
    colleagues(leaving, admin, anna);

    var teamChat = service.preview(leaving.getId()).circles().getFirst();

    assertThat(teamChat.id()).isEqualTo(8L);
    assertThat(teamChat.kind()).isEqualTo(CircleKind.TEAM_CHAT);
    assertThat(teamChat.nextDate()).isNull();
    assertThat(teamChat.proposedNewOwnerId()).isEqualTo(admin.getId());
    assertThat(teamChat.newOwners()).hasSize(2);
  }

  /** Review of ORISO-UserService#2025: read together, but decided for each chat on its own. */
  @Test
  void preview_readsOnceForAllChats_andKeepsTheirCandidatesApart() {
    var berta = consultant("b-berta", "Berta", TENANT);
    circle(1L);
    circle(2L);
    centres.set(1, new ChatAgencyRow(2L, 12L));
    privateTeamChat(3L, leaving, anna);
    privateTeamChat(4L, leaving, berta);
    var elsewhere = atTheCentre(berta);
    elsewhere.setAgencyId(12L);
    when(consultantAgencies.findByAgencyIdInAndDeleteDateIsNull(Set.of(11L, 12L)))
        .thenReturn(List.of(atTheCentre(anna), elsewhere));

    var circles = service.preview(leaving.getId()).circles();

    assertThat(circles.stream().map(circle -> circle.newOwners().getFirst().id()))
        .containsExactly(anna.getId(), berta.getId(), anna.getId(), berta.getId());
    assertThat(circles).allSatisfy(circle -> assertThat(circle.newOwners()).hasSize(1));
    verify(chatAgencies).findAgencyIdsByChatIds(anyCollection());
    verify(participants).findBySeriesIdInOrderById(anyCollection());
    verify(consultantAgencies).findByConsultantIdInAndDeleteDateIsNull(anySet());
    verify(occurrenceExceptions).findBySeries_IdIn(List.of(1L, 2L));
  }

  /** Private: neither the deleting admin nor a colleague of the centre gets into it this way. */
  @Test
  void preview_offersAPrivateTeamChatOnlyToThoseWhoTakePart() {
    privateTeamChat(8L, leaving, anna);

    var teamChat = service.preview(leaving.getId()).circles().getFirst();

    assertThat(teamChat.newOwners()).containsExactly(new NewOwner(anna.getId(), "Anna", "Muster"));
    assertThat(teamChat.proposedNewOwnerId()).isEqualTo(anna.getId());
    verify(consultantAgencies, never()).findByAgencyIdInAndDeleteDateIsNull(anyCollection());
  }

  @Test
  void preview_offersAnAgencyAdminOnlyParticipantsOfTheirOwnCentres() {
    privateTeamChat(8L, leaving, anna);
    when(adminScope.current()).thenReturn(new AdminScope.Agencies(TENANT, Set.of(999L)));

    assertThat(service.preview(leaving.getId()).circles()).isEmpty();
  }

  /** It is closed with the account as before; a decision nobody can make must not block that. */
  @Test
  void aPrivateTeamChatThatNobodyElseUses_needsNoDecision_evenWhenATakeoverIsRequired() {
    privateTeamChat(8L, leaving);
    when(settings.circleRuleForStaffDeletion()).thenReturn(StaffCircleRule.TAKEOVER_REQUIRED);

    assertThat(service.preview(leaving.getId()).circles()).isEmpty();
    var plan = service.prepare(leaving.getId(), StaffCircleRule.TAKEOVER_REQUIRED, List.of());
    assertThat(plan.takeovers()).isEmpty();
    assertThat(plan.deletions()).isEmpty();
    assertThat(service.lockForDeletionWithoutDecision(leaving.getId())).isSameAs(leaving);
  }

  @Test
  void prepare_refusesToDeleteTheAccount_whenATeamChatIsNotAnswered() {
    teamChat(8L);

    assertRefused(List.of(), HttpStatusExceptionReason.CIRCLE_DECISION_REQUIRED);
  }

  @Test
  void prepare_refusesAnOutsiderForAPrivateTeamChat() {
    privateTeamChat(8L, leaving, anna);

    assertRefused(
        List.of(takeOver(8L, admin)), HttpStatusExceptionReason.CIRCLE_NEW_OWNER_NOT_ELIGIBLE);
  }

  @Test
  void preview_proposesTheCoModerator_whenTheAdminIsNoCounsellorOfTheCentre() {
    circle(7L);
    var berta = consultant("b-berta", "Berta", TENANT);
    colleagues(leaving, anna, berta);
    roster.add(participant(7L, 1L, anna, ParticipantRole.PARTICIPANT));
    roster.add(participant(7L, 2L, berta, ParticipantRole.CO_MODERATOR));

    assertThat(service.preview(leaving.getId()).circles().getFirst().proposedNewOwnerId())
        .isEqualTo(berta.getId());
  }

  @Test
  void preview_offersNobodyWhoCannotTakeOver() {
    circle(7L);
    var deleted = consultant("deleted", "D", TENANT);
    deleted.setDeleteDate(LocalDateTime.now());
    var paused = consultant("paused", "P", TENANT);
    paused.setManagedPaused(true);
    var broken = consultant("broken", "B", TENANT);
    broken.setStatus(ConsultantStatus.ERROR);
    colleagues(leaving, deleted, paused, broken, consultant("foreign", "F", 99L));

    var circle = service.preview(leaving.getId()).circles().getFirst();

    assertThat(circle.newOwners()).isEmpty();
    assertThat(circle.proposedNewOwnerId()).isNull();
  }

  @Test
  void preview_showsAnAgencyAdminOnlyColleaguesOfTheirOwnCentres() {
    circle(7L);
    when(adminScope.current()).thenReturn(new AdminScope.Agencies(TENANT, Set.of(999L)));

    assertThat(service.preview(leaving.getId()).circles().getFirst().newOwners()).isEmpty();

    verify(consultantAgencies, never()).findByAgencyIdInAndDeleteDateIsNull(anyCollection());
  }

  @Test
  void preview_namesTheCirclesThatAlreadyWaitInTheArchive() {
    var due = LocalDateTime.of(2027, 1, 5, 12, 0);
    circle(7L).setDeletionDueAt(due.minusDays(1));
    circle(8L).setDeletionDueAt(due);

    var preview = service.preview(leaving.getId());

    assertThat(preview.circles()).isEmpty();
    assertThat(preview.archivedCircles()).isEqualTo(2);
    assertThat(preview.archivedUntil()).isEqualTo(due);
  }

  // --- the answer of the admin

  @Test
  void prepare_locksAllCounsellorsInOneOrder_beforeTheCircles() {
    circle(7L);
    circle(8L);
    colleagues(leaving, admin, anna);

    var plan =
        service.prepare(
            leaving.getId(),
            settings.circleRuleForStaffDeletion(),
            List.of(takeOver(7L, admin), takeOver(8L, anna)));

    assertThat(plan.leaving()).isSameAs(leaving);
    assertThat(plan.takeovers()).containsEntry(7L, admin.getId()).containsEntry(8L, anna.getId());
    assertThat(plan.deletions()).isEmpty();
    var order = inOrder(rows, chats);
    order.verify(rows).lockActiveConsultant(anna.getId());
    order.verify(rows).lockActiveConsultant(leaving.getId());
    order.verify(rows).lockActiveConsultant(admin.getId());
    order.verify(chats).findByChatOwnerIdForUpdate(leaving.getId());
  }

  static Stream<List<CircleDecision>> answersThatDoNotFit() {
    var delete7 = new CircleDecision(7L, CircleAction.DELETE, null);
    var delete9 = new CircleDecision(9L, CircleAction.DELETE, null);
    return Stream.of(List.of(), List.of(delete9), List.of(delete7, delete9));
  }

  @ParameterizedTest
  @MethodSource("answersThatDoNotFit")
  void prepare_refusesAnAnswerThatDoesNotCoverExactlyTheCircles(List<CircleDecision> answer) {
    circle(7L);

    assertRefused(answer, HttpStatusExceptionReason.CIRCLE_DECISION_REQUIRED);

    verifyNoInteractions(takeover, circleDeletion, sessions);
  }

  @Test
  void prepare_refusesToDeleteACircle_whenATakeoverIsRequired() {
    circle(7L);
    when(settings.circleRuleForStaffDeletion()).thenReturn(StaffCircleRule.TAKEOVER_REQUIRED);

    assertRefused(List.of(delete(7L)), HttpStatusExceptionReason.CIRCLE_TAKEOVER_REQUIRED);
  }

  @Test
  void prepare_asksAgain_whenCirclesAreAlwaysDeletedSinceTheDialogOpened() {
    circle(7L);
    when(settings.circleRuleForStaffDeletion()).thenReturn(StaffCircleRule.ALWAYS_DELETE);

    assertRefused(List.of(takeOver(7L, admin)), HttpStatusExceptionReason.CIRCLE_DECISION_REQUIRED);
  }

  @Test
  void prepare_refusesANewOwnerOfAnotherCentre() {
    circle(7L);
    colleagues(leaving, admin);

    assertRefused(
        List.of(takeOver(7L, anna)), HttpStatusExceptionReason.CIRCLE_NEW_OWNER_NOT_ELIGIBLE);
  }

  @Test
  void prepare_refusesANewOwnerWhoIsDeletedMeanwhile() {
    circle(7L);
    when(rows.lockActiveConsultant(anna.getId())).thenThrow(new NotFoundException("gone"));

    assertRefused(
        List.of(takeOver(7L, anna)), HttpStatusExceptionReason.CIRCLE_NEW_OWNER_NOT_ELIGIBLE);
  }

  @Test
  void prepare_answersNotFound_whenTheCounsellorIsDeletedMeanwhile() {
    when(rows.lockActiveConsultant(leaving.getId())).thenThrow(new NotFoundException("gone"));

    assertThatThrownBy(
            () ->
                service.prepare(leaving.getId(), settings.circleRuleForStaffDeletion(), List.of()))
        .isInstanceOf(NotFoundException.class);
  }

  static Stream<Arguments> changedRules() {
    return Stream.of(StaffCircleRule.values())
        .flatMap(
            shown ->
                Stream.of(StaffCircleRule.values())
                    .filter(current -> current != shown)
                    .map(current -> Arguments.of(shown, current)));
  }

  /** A deletion confirmed under one rule is no answer under another, also where it is allowed. */
  @ParameterizedTest
  @MethodSource("changedRules")
  void prepare_asksAgain_whenTheSettingChangedWhileTheDialogWasOpen(
      StaffCircleRule shown, StaffCircleRule current) {
    circle(7L);
    when(settings.circleRuleForStaffDeletion()).thenReturn(current);
    var answer = List.of(shown == StaffCircleRule.ALWAYS_DELETE ? delete(7L) : takeOver(7L, admin));

    assertThatThrownBy(() -> service.prepare(leaving.getId(), shown, answer))
        .satisfies(
            refused -> assertReason(refused, HttpStatusExceptionReason.CIRCLE_DECISION_REQUIRED));
  }

  /** Without circles the dialog said nothing that the setting could change. */
  @Test
  void prepare_ignoresAChangedSetting_whenThereAreNoCircles() {
    var plan = service.prepare(leaving.getId(), StaffCircleRule.ALWAYS_DELETE, List.of());

    assertThat(plan.deletions()).isEmpty();
  }

  @Test
  void prepare_refusesAnAnswerThatDoesNotSayWhichSettingItWasGivenUnder() {
    assertThatThrownBy(() -> service.prepare(leaving.getId(), null, List.of()))
        .isInstanceOf(BadRequestException.class);

    verifyNoInteractions(rows, chats);
  }

  static Stream<List<CircleDecision>> malformedAnswers() {
    return Stream.of(
        // Not sent at all: unlike an empty list this is no answer about the circles.
        null,
        Arrays.asList((CircleDecision) null),
        List.of(new CircleDecision(null, CircleAction.DELETE, null)),
        List.of(new CircleDecision(7L, null, null)),
        List.of(new CircleDecision(7L, CircleAction.TAKE_OVER, " ")),
        List.of(new CircleDecision(7L, CircleAction.DELETE, "a-anna")),
        List.of(
            new CircleDecision(7L, CircleAction.DELETE, null),
            new CircleDecision(7L, CircleAction.DELETE, null)));
  }

  @ParameterizedTest
  @MethodSource("malformedAnswers")
  void prepare_refusesAMalformedAnswerBeforeAnyLock(List<CircleDecision> answer) {
    assertThatThrownBy(
            () -> service.prepare(leaving.getId(), settings.circleRuleForStaffDeletion(), answer))
        .isInstanceOf(BadRequestException.class);

    verifyNoInteractions(rows, chats);
  }

  @Test
  void prepare_keepsTheDateOfCirclesAlreadyInTheArchive() {
    var due = LocalDateTime.of(2027, 1, 5, 12, 0);
    circle(7L).setDeletionDueAt(due);

    var plan = service.prepare(leaving.getId(), settings.circleRuleForStaffDeletion(), List.of());

    assertThat(plan.archivedUntil()).isEqualTo(due);
    assertThat(plan.deletions()).isEmpty();
  }

  @Test
  void carryOut_takesOverFirst_thenDeletes_andReturnsWhatWasDeleted() {
    var deleted = circle(8L);
    circle(7L);
    colleagues(leaving, admin);
    var plan =
        service.prepare(
            leaving.getId(),
            settings.circleRuleForStaffDeletion(),
            List.of(takeOver(7L, admin), delete(8L)));
    when(takeover.takeOver(7L, leaving, admin.getId())).thenReturn(owned.getLast());
    when(circleDeletion.deleteWithOwnerAccount(8L, leaving)).thenReturn(Optional.of(deleted));

    var outcome = service.carryOut(plan);

    assertThat(outcome.deletedCircles()).containsExactly(deleted);
    assertThat(outcome.handedOver())
        .containsExactly(new HandedOver(7L, CircleKind.CIRCLE, "!room-7", admin.getId()));

    var order = inOrder(takeover, circleDeletion);
    order.verify(takeover).takeOver(7L, leaving, admin.getId());
    order.verify(circleDeletion).deleteWithOwnerAccount(8L, leaving);
  }

  /** It has no dates, so nobody is told about a cancelled one. */
  @Test
  void carryOut_deletesATeamChat_withoutACancelledDate() {
    var teamChat = teamChat(8L);
    var plan =
        service.prepare(
            leaving.getId(), settings.circleRuleForStaffDeletion(), List.of(delete(8L)));
    when(circleDeletion.deleteWithOwnerAccount(8L, leaving)).thenReturn(Optional.of(teamChat));

    assertThat(service.carryOut(plan).deletedCircles()).isEmpty();

    verify(circleDeletion).deleteWithOwnerAccount(8L, leaving);
  }

  // --- the former request without a decision

  @Test
  void theFormerRequestCannotGetAroundARequiredTakeover() {
    circle(7L);
    when(settings.circleRuleForStaffDeletion()).thenReturn(StaffCircleRule.TAKEOVER_REQUIRED);

    assertThatThrownBy(() -> service.lockForDeletionWithoutDecision(leaving.getId()))
        .satisfies(
            refused -> assertReason(refused, HttpStatusExceptionReason.CIRCLE_TAKEOVER_REQUIRED));
  }

  @Test
  void theFormerRequestCannotGetAroundARequiredTakeoverOfATeamChat() {
    teamChat(8L);
    when(settings.circleRuleForStaffDeletion()).thenReturn(StaffCircleRule.TAKEOVER_REQUIRED);

    assertThatThrownBy(() -> service.lockForDeletionWithoutDecision(leaving.getId()))
        .satisfies(
            refused -> assertReason(refused, HttpStatusExceptionReason.CIRCLE_TAKEOVER_REQUIRED));
  }

  @Test
  void theFormerRequestStaysPossible_withoutCirclesOrWhenATakeoverIsOnlyProposed() {
    circle(7L);
    service.lockForDeletionWithoutDecision(leaving.getId());

    owned.clear();
    when(settings.circleRuleForStaffDeletion()).thenReturn(StaffCircleRule.TAKEOVER_REQUIRED);
    service.lockForDeletionWithoutDecision(leaving.getId());
  }

  private void assertRefused(List<CircleDecision> answer, HttpStatusExceptionReason reason) {
    assertThatThrownBy(
            () -> service.prepare(leaving.getId(), settings.circleRuleForStaffDeletion(), answer))
        .satisfies(refused -> assertReason(refused, reason));
  }

  private static void assertReason(Throwable refused, HttpStatusExceptionReason reason) {
    assertThat(refused).isInstanceOf(CustomValidationHttpStatusException.class);
    var exception = (CustomValidationHttpStatusException) refused;
    assertThat(exception.getHttpStatus().value()).isEqualTo(409);
    assertThat(exception.getCustomHttpHeaders().get("X-Reason")).containsExactly(reason.name());
  }

  private static CircleDecision takeOver(Long id, Consultant newOwner) {
    return new CircleDecision(id, CircleAction.TAKE_OVER, newOwner.getId());
  }

  private static CircleDecision delete(Long id) {
    return new CircleDecision(id, CircleAction.DELETE, null);
  }

  private Chat circle(Long id) {
    return owned(chat(id, ConversationType.SELF_HELP));
  }

  private Chat teamChat(Long id) {
    return owned(chat(id, ConversationType.INTERNAL_GROUP));
  }

  private void privateTeamChat(Long id, Consultant... members) {
    teamChat(id).setMembersOnly(true);
    for (var member : members) {
      roster.add(participant(id, 1L, member, ParticipantRole.CO_MODERATOR));
      relations.add(atTheCentre(member));
    }
  }

  private Chat owned(Chat chat) {
    chat.setMatrixRoomId("!room-" + chat.getId());
    owned.add(chat);
    centres.add(new ChatAgencyRow(chat.getId(), 11L));
    return chat;
  }

  private Chat chat(Long id, ConversationType type) {
    return Chat.builder()
        .id(id)
        .topic("Circle " + id)
        .initialStartDate(LocalDateTime.of(2026, 12, 1, 10, 0))
        .startDate(LocalDateTime.of(2026, 12, 29, 10, 0))
        .conversationType(type)
        .chatOwner(leaving)
        .build();
  }

  private void colleagues(Consultant... consultants) {
    when(consultantAgencies.findByAgencyIdInAndDeleteDateIsNull(Set.of(11L)))
        .thenReturn(Arrays.stream(consultants).map(StaffCircleServiceTest::atTheCentre).toList());
  }

  private static ConsultantAgency atTheCentre(Consultant consultant) {
    var relation = new ConsultantAgency();
    relation.setConsultant(consultant);
    relation.setAgencyId(11L);
    return relation;
  }

  private static GroupChatParticipant participant(
      Long seriesId, Long id, Consultant consultant, ParticipantRole role) {
    var participant = new GroupChatParticipant();
    participant.setId(id);
    participant.setSeriesId(seriesId);
    participant.setConsultantId(consultant.getId());
    participant.setRole(role);
    return participant;
  }

  private static Consultant consultant(String id, String firstName, Long tenantId) {
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setFirstName(firstName);
    consultant.setLastName("Muster");
    consultant.setTenantId(tenantId);
    consultant.setStatus(ConsultantStatus.CREATED);
    return consultant;
  }
}
