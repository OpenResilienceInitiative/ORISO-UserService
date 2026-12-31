package de.caritas.cob.userservice.api.service.session;

import static de.caritas.cob.userservice.api.model.Session.SessionStatus.IN_PROGRESS;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class SessionOwnershipServiceTest {

  private static final LocalDateTime UPDATED_AT = LocalDateTime.of(2026, 9, 13, 12, 0);

  @Mock private SessionRepository sessionRepository;
  @Mock private EntityManager entityManager;
  @Mock private AgencyEnquiryRoomDecisions roomDecisions;

  @Mock
  private de.caritas.cob.userservice.api.service.matrix.InquiryAcceptanceNoticeStore
      acceptanceNotices;

  @Mock private TeamSessionReadOnlyService teamSessionReadOnly;

  @InjectMocks private SessionOwnershipService ownershipService;

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = de.caritas.cob.userservice.api.model.ConversationType.class,
      names = {"LIVE_CHAT", "AGENCY_COUNSELLING"})
  void lockedAssignmentCarriesTheExistingConversationTypeFallback(
      de.caritas.cob.userservice.api.model.ConversationType type) {
    var current = session(33L, null, 0L);
    var expected = session(33L, null, 0L);
    for (var enquiry : List.of(current, expected)) {
      enquiry.setStatus(NEW);
      enquiry.setAgencyId(1L);
      enquiry.setTenantId(1L);
      enquiry.setMatrixRoomId("!agency-room:example.invalid");
    }
    expected.setConversationType(type);
    when(sessionRepository.findByIdForUpdate(33L)).thenReturn(Optional.of(current));
    ownershipService.updateOwnerAndStatus(expected, consultant("a"), IN_PROGRESS);
    assertThat(current.getConversationType()).isEqualTo(type);
    if (type == de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING) {
      verify(roomDecisions).begin(current, NEW);
    } else {
      verify(roomDecisions, never()).begin(current, NEW);
    }
  }

  @Test
  void refreshedRejectedSessionCannotAcquireAnOwner() {
    var current = session(34L, null, 0L);
    var expected = session(34L, null, 0L);
    when(sessionRepository.findByIdForUpdate(34L)).thenReturn(Optional.of(current));
    doAnswer(
            ignored -> {
              current.setStatus(
                  de.caritas.cob.userservice.api.model.Session.SessionStatus.REJECTED);
              return null;
            })
        .when(entityManager)
        .refresh(current, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);

    assertThatThrownBy(
            () ->
                ownershipService.updateOwnerAndStatus(
                    expected, mock(Consultant.class), IN_PROGRESS))
        .isInstanceOf(ConflictException.class);
    assertThat(current.getStatus())
        .isEqualTo(de.caritas.cob.userservice.api.model.Session.SessionStatus.REJECTED);
    assertThat(current.getConsultant()).isNull();
    verify(sessionRepository, never()).save(current);
  }

  /** ORISO-Frontend#3066: the purge that follows the mark would take the accepted chat along. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = Session.SessionStatus.class,
      names = {"INITIAL", "NEW"})
  void anEnquiryMarkedForDeletionCannotBeAccepted(Session.SessionStatus waiting) {
    var current = session(39L, null, 0L);
    var expected = session(39L, null, 0L);
    for (var enquiry : List.of(current, expected)) {
      enquiry.setStatus(waiting);
      enquiry.setDeleteDate(UPDATED_AT);
    }
    when(sessionRepository.findByIdForUpdate(39L)).thenReturn(Optional.of(current));

    assertThatThrownBy(
            () ->
                ownershipService.updateOwnerAndStatus(
                    expected, mock(Consultant.class), IN_PROGRESS))
        .isInstanceOf(ConflictException.class);

    assertThat(current.getStatus()).isEqualTo(waiting);
    assertThat(current.getConsultant()).isNull();
    verify(sessionRepository, never()).save(current);
  }

  @Test
  void matchingOldCompensationCannotReopenRejectedSession() {
    var current = session(35L, null, 0L);
    current.setStatus(de.caritas.cob.userservice.api.model.Session.SessionStatus.REJECTED);
    current.setAgencyId(70L);
    when(sessionRepository.findByIdForUpdate(35L)).thenReturn(Optional.of(current));

    assertThat(
            ownershipService.compensateOwnerChange(
                35L,
                new SessionOwnershipService.OwnershipChange(35L, null, 0L),
                null,
                NEW,
                UPDATED_AT,
                true))
        .isFalse();
    assertThat(current.getStatus())
        .isEqualTo(de.caritas.cob.userservice.api.model.Session.SessionStatus.REJECTED);
    assertThat(current.getAgencyId()).isEqualTo(70L);
    verify(sessionRepository, never()).save(current);
  }

  @Test
  void assignmentPreservesTheValidatedAnonymousEnquiryDepartment() {
    var owner = consultant("a");
    var current = session(31L, null, 0L);
    var expected = session(31L, null, 0L);
    expected.setAgencyId(10L);
    when(sessionRepository.findByIdForUpdate(31L)).thenReturn(Optional.of(current));
    ownershipService.updateOwnerAndStatus(expected, owner, IN_PROGRESS);
    assertThat(current.getAgencyId()).isEqualTo(10L);
    assertThat(current.getConsultant()).isSameAs(owner);
  }

  /** FE#2494 *4: the accepting save marks a team case read-only; a reassignment does not. */
  @Test
  void acceptingATeamEnquiryMarksItReadOnlyInTheSameSave() {
    var owner = consultant("a");
    var current = session(35L, null, 0L);
    current.setStatus(Session.SessionStatus.NEW);
    current.setConversationType(
        de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING);
    current.setCaseSharingModel(
        de.caritas.cob.userservice.api.model.CaseSharingModel.TEAM_COUNSELLING);
    var expected = session(35L, null, 0L);
    expected.setStatus(Session.SessionStatus.NEW);
    when(sessionRepository.findByIdForUpdate(35L)).thenReturn(Optional.of(current));

    ownershipService.updateOwnerAndStatus(expected, owner, IN_PROGRESS);

    assertThat(current.getTeamReadOnlySince()).isNotNull();
    assertThat(expected.getTeamReadOnlySince()).isEqualTo(current.getTeamReadOnlySince());
    verify(sessionRepository).save(current);
  }

  /** FE#2710 (ADR-019): accepting any 1:1 enquiry makes its silent members readers. */
  @Test
  void aReassignmentIsNotMarkedButANonTeamAcceptanceIs() {
    var reassigned = session(36L, consultant("a"), 1L);
    reassigned.setConversationType(
        de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING);
    reassigned.setTeamSession(true);
    when(sessionRepository.findByIdForUpdate(36L)).thenReturn(Optional.of(reassigned));
    ownershipService.updateOwnerAndStatus(
        session(36L, consultant("a"), 1L), consultant("b"), IN_PROGRESS);
    assertThat(reassigned.getTeamReadOnlySince()).isNull();

    var handover = session(37L, null, 0L);
    handover.setStatus(Session.SessionStatus.NEW);
    handover.setConversationType(
        de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING);
    handover.setCaseSharingModel(
        de.caritas.cob.userservice.api.model.CaseSharingModel.CASE_HANDOVER);
    var expected = session(37L, null, 0L);
    expected.setStatus(Session.SessionStatus.NEW);
    when(sessionRepository.findByIdForUpdate(37L)).thenReturn(Optional.of(handover));
    ownershipService.updateOwnerAndStatus(expected, consultant("a"), IN_PROGRESS);
    assertThat(handover.getTeamReadOnlySince()).isNotNull();
  }

  /**
   * FE#2710 (ADR-019): a handover swaps writer and reader. Every owner change of a marked case
   * (takeover, offer, consent, reclaim) re-enforces the reader level once it is committed.
   */
  @Test
  void anOwnerChangeOfAMarkedCaseReenforcesTheReaders() {
    var handover = session(38L, consultant("a"), 1L);
    handover.setStatus(IN_PROGRESS);
    handover.setTeamReadOnlySince(java.time.LocalDateTime.now());
    when(sessionRepository.findByIdForUpdate(38L)).thenReturn(Optional.of(handover));
    var expected = session(38L, consultant("a"), 1L);
    expected.setStatus(IN_PROGRESS);

    ownershipService.updateOwner(expected, consultant("b"), IN_PROGRESS, UPDATED_AT);

    verify(teamSessionReadOnly).reenforceAfterCommitIfMarked(38L);
  }

  @Test
  void anOwnerChangeOfAnUnmarkedCaseOrAnAcceptanceIsNotReenforcedHere() {
    var legacy = session(39L, consultant("a"), 1L);
    legacy.setStatus(IN_PROGRESS);
    when(sessionRepository.findByIdForUpdate(39L)).thenReturn(Optional.of(legacy));
    var expected = session(39L, consultant("a"), 1L);
    expected.setStatus(IN_PROGRESS);
    ownershipService.updateOwner(expected, consultant("b"), IN_PROGRESS, UPDATED_AT);

    var enquiry = session(40L, null, 0L);
    enquiry.setStatus(Session.SessionStatus.NEW);
    enquiry.setConversationType(
        de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING);
    when(sessionRepository.findByIdForUpdate(40L)).thenReturn(Optional.of(enquiry));
    var open = session(40L, null, 0L);
    open.setStatus(Session.SessionStatus.NEW);
    // The accepting facade enforces after the commit; the ownership write does not repeat it.
    ownershipService.updateOwnerAndStatus(open, consultant("a"), IN_PROGRESS);

    verify(teamSessionReadOnly, never())
        .reenforceAfterCommitIfMarked(org.mockito.ArgumentMatchers.any());
  }

  @Test
  void guardedAssignmentCompensationClearsOnlyItsNewlyBoundDepartment() {
    var owner = consultant("a");
    var current = session(32L, owner, 1L);
    current.setAgencyId(10L);
    when(sessionRepository.findByIdForUpdate(32L)).thenReturn(Optional.of(current));
    boolean restored =
        ownershipService.compensateOwnerChange(
            32L,
            new SessionOwnershipService.OwnershipChange(32L, "a", 1L),
            null,
            NEW,
            UPDATED_AT,
            true);
    assertThat(restored).isTrue();
    assertThat(current.getAgencyId()).isNull();
    assertThat(current.getConsultant()).isNull();
    assertThat(current.getOwnershipRevision()).isEqualTo(2L);
  }

  @Test
  void ownerChangesIncrementRevisionButSameOwnerIsANoOp() {
    var ownerA = consultant("a");
    var ownerB = consultant("b");
    var session = session(17L, ownerA, 4L);
    when(sessionRepository.findByIdForUpdate(17L)).thenReturn(Optional.of(session));

    var changed =
        ownershipService.updateOwnerAndStatus(session(17L, ownerA, 4L), ownerB, IN_PROGRESS);

    assertThat(changed.revision()).isEqualTo(5L);
    assertThat(session.getConsultant()).isSameAs(ownerB);
    assertThat(session.getOwnershipRevision()).isEqualTo(5L);

    var unchanged = ownershipService.updateOwnerAndStatus(session, ownerB, IN_PROGRESS);

    verify(acceptanceNotices, never()).prepare(org.mockito.ArgumentMatchers.any());
    assertThat(unchanged.revision()).isEqualTo(5L);
    assertThat(session.getOwnershipRevision()).isEqualTo(5L);
  }

  @Test
  void flushedRowVersionIsPropagatedBackToDetachedCaller() {
    var ownerA = consultant("a");
    var ownerB = consultant("b");
    var current = session(21L, ownerA, 0L);
    current.setRowVersion(6L);
    var detachedCaller = session(21L, ownerA, 0L);
    detachedCaller.setRowVersion(6L);
    when(sessionRepository.findByIdForUpdate(21L)).thenReturn(Optional.of(current));
    doAnswer(
            ignored -> {
              current.setRowVersion(7L);
              return null;
            })
        .when(entityManager)
        .flush();

    ownershipService.updateOwnerAndStatus(detachedCaller, ownerB, IN_PROGRESS);

    assertThat(detachedCaller.getRowVersion()).isEqualTo(7L);
  }

  @Test
  void staleCallerRowVersionCannotBeBlessedByOwnershipUpdate() {
    var ownerA = consultant("a");
    Consultant ownerB = mock(Consultant.class);
    var current = session(22L, ownerA, 0L);
    current.setRowVersion(9L);
    var staleCaller = session(22L, ownerA, 0L);
    staleCaller.setRowVersion(8L);
    when(sessionRepository.findByIdForUpdate(22L)).thenReturn(Optional.of(current));

    assertThatThrownBy(
            () -> ownershipService.updateOwnerAndStatus(staleCaller, ownerB, IN_PROGRESS))
        .isInstanceOf(ConflictException.class);

    assertThat(current.getConsultant()).isSameAs(ownerA);
    assertThat(staleCaller.getRowVersion()).isEqualTo(8L);
    verify(sessionRepository, never()).save(current);
  }

  @Test
  void clearingOwnerIncrementsRevisionAndPreservesNonnegativeMonotonicValue() {
    var owner = consultant("a");
    var session = session(18L, owner, 0L);
    when(sessionRepository.findByIdForUpdate(18L)).thenReturn(Optional.of(session));

    ownershipService.updateOwnerAndStatus(session(18L, owner, 0L), null, NEW);

    assertThat(session.getConsultant()).isNull();
    assertThat(session.getOwnershipRevision()).isOne();
  }

  @Test
  void staleExpectedOwnerOrRevisionCannotOverwriteCurrentOwner() {
    var ownerA = consultant("a");
    var ownerB = consultant("b");
    var current = session(19L, ownerB, 8L);
    when(sessionRepository.findByIdForUpdate(19L)).thenReturn(Optional.of(current));

    assertThatThrownBy(
            () ->
                ownershipService.updateOwnerAndStatus(
                    session(19L, ownerA, 7L), ownerA, IN_PROGRESS))
        .isInstanceOf(ConflictException.class);

    assertThat(current.getConsultant()).isSameAs(ownerB);
    assertThat(current.getOwnershipRevision()).isEqualTo(8L);
    verify(sessionRepository, never()).save(current);
  }

  @Test
  void compensationOnlyRevertsItsOwnStillCurrentAssignmentEvenAfterActorReturns() {
    var ownerA = consultant("a");
    var ownerB = consultant("b");
    var current = session(20L, ownerA, 2L);
    when(sessionRepository.findByIdForUpdate(20L)).thenReturn(Optional.of(current));

    var assignment =
        ownershipService.updateOwnerAndStatus(session(20L, ownerA, 2L), ownerB, IN_PROGRESS);
    ownershipService.updateOwnerAndStatus(session(20L, ownerB, 3L), ownerA, IN_PROGRESS);

    assertThat(
            ownershipService.compensateOwnerChange(
                20L, assignment, ownerA, NEW, LocalDateTime.now()))
        .isFalse();
    assertThat(current.getConsultant()).isSameAs(ownerA);
    assertThat(current.getOwnershipRevision()).isEqualTo(4L);
    verify(acceptanceNotices, never()).cancelPreparation(20L, assignment.revision());
  }

  @Test
  void removalLocksIdsInStableOrderAndRechecksOwner() {
    var deleting = consultant("delete");
    var newer = consultant("newer");
    var first = session(1L, newer, 6L);
    var second = session(2L, deleting, 3L);
    second.setStatus(NEW);
    when(sessionRepository.findIdsByConsultantAndStatusInOrderById(deleting, List.of(NEW)))
        .thenReturn(List.of(2L, 1L));
    when(sessionRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(first));
    when(sessionRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(second));

    ownershipService.clearOwnerFromSessions(deleting, List.of(NEW));

    var order = inOrder(sessionRepository);
    order.verify(sessionRepository).findByIdForUpdate(1L);
    order.verify(sessionRepository).findByIdForUpdate(2L);
    assertThat(first.getConsultant()).isSameAs(newer);
    assertThat(first.getOwnershipRevision()).isEqualTo(6L);
    assertThat(second.getConsultant()).isNull();
    assertThat(second.getOwnershipRevision()).isEqualTo(4L);
  }

  @Test
  void removalKeepsOwnerWhenStatusChangedAfterCandidateSelection() {
    var deleting = consultant("delete");
    var nowInProgress = session(3L, deleting, 2L);
    when(sessionRepository.findIdsByConsultantAndStatusInOrderById(deleting, List.of(NEW)))
        .thenReturn(List.of(3L));
    when(sessionRepository.findByIdForUpdate(3L)).thenReturn(Optional.of(nowInProgress));

    ownershipService.clearOwnerFromSessions(deleting, List.of(NEW));

    assertThat(nowInProgress.getConsultant()).isSameAs(deleting);
    assertThat(nowInProgress.getOwnershipRevision()).isEqualTo(2L);
    verify(sessionRepository, never()).save(nowInProgress);
  }

  private static Consultant consultant(String id) {
    Consultant consultant = mock(Consultant.class);
    when(consultant.getId()).thenReturn(id);
    return consultant;
  }

  private static Session session(Long id, Consultant owner, long revision) {
    return Session.builder()
        .id(id)
        .consultant(owner)
        .ownershipRevision(revision)
        .registrationType(Session.RegistrationType.REGISTERED)
        .postcode("00000")
        .status(IN_PROGRESS)
        .build();
  }
}
