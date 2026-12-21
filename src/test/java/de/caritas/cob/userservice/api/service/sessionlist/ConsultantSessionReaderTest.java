package de.caritas.cob.userservice.api.service.sessionlist;

import static de.caritas.cob.userservice.api.model.Session.SessionStatus.DONE;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.IN_PROGRESS;
import static de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionReader.View.PERSONAL;
import static de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionReader.View.TEAM;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantSessionCandidate;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.ConsultantSessionListRepository;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ConsultantSessionReaderTest {

  private static final Set<Session.SessionStatus> ACTIVE_AND_DONE = Set.of(IN_PROGRESS, DONE);
  private final Consultant viewer = new Consultant();
  @Mock private ConsultantSessionListRepository sessions;
  @Mock private MembersOnlyChatAccess membersOnly;

  @org.mockito.Spy
  private de.caritas.cob.userservice.api.service.chat.CrossTraegerNames crossTraegerNames =
      de.caritas.cob.userservice.api.service.chat.CrossTraegerNamesFixture.unrestricted();

  @InjectMocks private ConsultantSessionReader reader;

  @BeforeEach
  void setUp() {
    viewer.setId("viewer");
    viewer.setConsultantAgencies(Set.of(ConsultantAgency.builder().id(1L).agencyId(22L).build()));
    TenantContext.setCurrentTenant(1L);
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  @Test
  void aConsultantWithNoCentresHasNoAgencyCandidates() {
    viewer.setConsultantAgencies(null);
    assertThat(ConsultantSessionReader.agencies(viewer)).isEmpty();
  }

  @Test
  void oneSupervisionReadCoversInProgressAndDone() {
    when(sessions.assigned("viewer", ACTIVE_AND_DONE)).thenReturn(List.of(row(1), row(2)));
    when(sessions.supervised("viewer", ACTIVE_AND_DONE)).thenReturn(List.of(row(1), row(3)));

    var list = reader.candidates(viewer, PERSONAL);

    assertThat(list).extracting(ConsultantSessionCandidate::getId).containsExactly(1L, 2L, 3L);
    verify(sessions).supervised("viewer", ACTIVE_AND_DONE);
    verify(sessions).assigned("viewer", ACTIVE_AND_DONE);
  }

  @Test
  void teamOwnerParticipantAndSupervisorAreCombinedBySessionIdBeforeExclusions() {
    when(sessions.team("viewer", Set.of(IN_PROGRESS), Set.of(22L)))
        .thenReturn(List.of(row(1), row(2)));
    when(sessions.participating("viewer")).thenReturn(List.of(row(2), row(3)));
    when(sessions.supervised("viewer", Set.of(IN_PROGRESS))).thenReturn(List.of(row(2), row(4)));
    when(membersOnly.excludedSessionIds(any(), any())).thenReturn(Set.of(1L));

    var list = reader.candidates(viewer, TEAM);

    assertThat(list).extracting(ConsultantSessionCandidate::getId).containsExactly(2L, 3L, 4L);
    verify(sessions, never()).acceptedLiveChats(any(), any());
  }

  @Test
  void acceptedLiveChatsRequireDirectAssignmentAndNeverDuplicateLocalRows() {
    when(sessions.assigned("viewer", ACTIVE_AND_DONE)).thenReturn(List.of(row(1)));
    when(sessions.acceptedLiveChats("viewer", ACTIVE_AND_DONE))
        .thenAnswer(
            invocation -> {
              assertThat(TenantContext.isTechnicalOrSuperAdminContext()).isTrue();
              return List.of(
                  row(1),
                  row(2),
                  new ConsultantSessionCandidate(
                      3L, null, null, false, null, null, "other", IN_PROGRESS));
            });
    when(sessions.supervised("viewer", ACTIVE_AND_DONE))
        .thenAnswer(
            invocation -> {
              assertThat(TenantContext.getCurrentTenant()).isEqualTo(1L);
              return List.of();
            });

    assertThat(reader.candidates(viewer, PERSONAL))
        .extracting(ConsultantSessionCandidate::getId)
        .containsExactly(1L, 2L);
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(1L);
  }

  @Test
  void aReassignedLiveChatCannotBeReadAcrossTenantsWithAnOldCandidateId() {
    var reassigned = new Session();
    reassigned.setId(7L);
    reassigned.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    var other = new Consultant();
    other.setId("other");
    reassigned.setConsultant(other);
    when(sessions.acceptedLiveChatPage("viewer", ACTIVE_AND_DONE, List.of(7L)))
        .thenAnswer(
            invocation -> {
              assertThat(TenantContext.isTechnicalOrSuperAdminContext()).isTrue();
              return List.of(reassigned);
            });

    assertThat(reader.page(viewer, PERSONAL, List.of(7L))).isEmpty();
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(1L);
  }

  @Test
  void revokedMembershipRemovesEvenAnAssignedSessionBeforeMapping() {
    var session = new Session();
    session.setId(42L);
    when(sessions.personalPage("viewer", ACTIVE_AND_DONE, List.of(42L)))
        .thenReturn(List.of(session));
    when(membersOnly.excludedSessionIds(List.of(session), viewer)).thenReturn(Set.of(42L));

    assertThat(reader.page(viewer, PERSONAL, List.of(42L))).isEmpty();
    verify(sessions, never()).acceptedLiveChatPage(any(), any(), any());
  }

  private static ConsultantSessionCandidate row(long id) {
    return new ConsultantSessionCandidate(
        id, "room-" + id, null, false, null, null, "viewer", IN_PROGRESS);
  }
}
