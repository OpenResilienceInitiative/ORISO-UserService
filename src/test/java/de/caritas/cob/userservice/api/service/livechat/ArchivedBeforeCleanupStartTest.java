package de.caritas.cob.userservice.api.service.livechat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ArchivedBeforeCleanupStartTest {

  private final LiveChatArchiveKeptRepository marks = mock(LiveChatArchiveKeptRepository.class);
  private final ArchivedBeforeCleanupStart rule = new ArchivedBeforeCleanupStart(marks);

  @Test
  void keepsAMarkedArchivedChat() {
    when(marks.existsById(7L)).thenReturn(true);

    assertThat(rule.keeps(session(7L, SessionStatus.IN_ARCHIVE))).isTrue();
  }

  @Test
  void doesNotKeepAnArchivedChatWithoutMark() {
    // Archived after the deploy: removed 48 hours later.
    assertThat(rule.keeps(session(8L, SessionStatus.IN_ARCHIVE))).isFalse();
  }

  @Test
  void doesNotKeepAMarkedChatOnceItIsNoLongerArchived() {
    // The mark counts only while the chat is archived; ended chats go after 48 hours as before.
    assertThat(rule.keeps(session(7L, SessionStatus.DONE))).isFalse();
    verify(marks, never()).existsById(7L);
  }

  @Test
  void theSnapshotReadsTheMarksOnceForAWholeRun() {
    when(marks.findAllSessionIds()).thenReturn(List.of(7L));

    var kept = rule.snapshot();

    assertThat(kept.test(session(7L, SessionStatus.IN_ARCHIVE))).isTrue();
    assertThat(kept.test(session(8L, SessionStatus.IN_ARCHIVE))).isFalse();
    assertThat(kept.test(session(7L, SessionStatus.DONE))).isFalse();
    verify(marks, times(1)).findAllSessionIds();
  }

  @Test
  void withoutMarksNothingIsKept() {
    // An empty table protects nothing: it never silently stops the clean-up.
    when(marks.findAllSessionIds()).thenReturn(List.of());

    assertThat(rule.snapshot().test(session(7L, SessionStatus.IN_ARCHIVE))).isFalse();
  }

  @Test
  void guestsKeptAreTheGuestsWithAMark() {
    when(marks.findUserIdsStillArchivedIn(Set.of("a", "b"))).thenReturn(List.of("a"));

    assertThat(rule.guestsKept(Set.of("a", "b"))).containsExactly("a");
    assertThat(rule.guestsKept(Set.of())).isEmpty();
  }

  @Test
  void forgetsTheMarksOfChatsThatLeftTheArchive() {
    when(marks.deleteMarksNoLongerArchived()).thenReturn(2);

    assertThat(rule.forgetThoseNoLongerArchived()).isEqualTo(2);
  }

  @Test
  void forgetRemovesTheMark() {
    when(marks.existsById(7L)).thenReturn(true);

    rule.forget(7L);
    rule.forget(8L);

    verify(marks).deleteById(7L);
    verify(marks, never()).deleteById(8L);
  }

  private static Session session(Long id, SessionStatus status) {
    var session = new Session();
    session.setId(id);
    session.setStatus(status);
    return session;
  }
}
