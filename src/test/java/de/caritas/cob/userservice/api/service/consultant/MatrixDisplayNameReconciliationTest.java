package de.caritas.cob.userservice.api.service.consultant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Admin;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.AdminRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixUserClient;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

/**
 * ORISO-UserService#1203 finding 3: accounts provisioned before the repair still carry a real name
 * on their Matrix profile. The reconciliation finds exactly those, reports them in a dry run, and
 * changes nothing on a second real run.
 */
class MatrixDisplayNameReconciliationTest {

  private static final String SERVER = "oriso.test";

  private final InMemoryProfiles synapse = new InMemoryProfiles();
  private final List<Consultant> consultants = new ArrayList<>();
  private final List<Admin> admins = new ArrayList<>();
  private MatrixDisplayNameReconciliation reconciliation;
  private ListAppender<ILoggingEvent> logs;

  @BeforeEach
  void setUp() {
    var consultantRepository = mock(ConsultantRepository.class);
    when(consultantRepository.findAll(any(Pageable.class)))
        .thenAnswer(invocation -> page(consultants, invocation.getArgument(0)));
    var adminRepository = mock(AdminRepository.class);
    when(adminRepository.findAll(any(Pageable.class)))
        .thenAnswer(invocation -> page(admins, invocation.getArgument(0)));
    var matrixConfig = new MatrixConfig();
    matrixConfig.setServerName(SERVER);
    reconciliation =
        new MatrixDisplayNameReconciliation(
            consultantRepository,
            adminRepository,
            synapse,
            matrixConfig,
            new ConsultantDisplayNameResolver());

    logs = new ListAppender<>();
    logs.start();
    ((Logger) LoggerFactory.getLogger(MatrixDisplayNameReconciliation.class)).addAppender(logs);

    // Pre-#1200 counsellor: real name on the profile, no public display name.
    consultant("c-legacy", "anna.alt", "Anna", "Altmann", null, "Anna Altmann");
    // Pre-#1200 counsellor with a public display name, profile still the real name.
    consultant("c-pseudonym", "berta.b", "Berta", "Brandt", "Beraterin B", "Brandt, Berta");
    // Already right: the username.
    consultant("c-clean", "carl.c", "Carl", "Clausen", null, "carl.c");
    // Chose their real name as public display name: their decision, left alone.
    consultant("c-chosen", "dora.d", "Dora", "Diehl", "Dora Diehl", "Dora Diehl");
    // Soft-deleted, account not yet erased by the deletion workflow: still in its rooms.
    var deleted = consultant("c-deleted", "emil.e", "Emil", "Ernst", null, "Emil Ernst");
    deleted.setDeleteDate(LocalDateTime.now());
    // Soft-deleted and erased: no profile name left.
    var erased = consultant("c-erased", "fritz.f", "Fritz", "Fuchs", null, null);
    erased.setDeleteDate(LocalDateTime.now());
    // Support Admin registered by the old handshake code with first + last name.
    admin("a-support", "sam.support", "Sam", "Support", "Sam Support");
    // Admin without any Matrix account.
    admin("a-none", "no.matrix", "Nora", "None", null);
    // Admin who is also a counsellor on the same account: handled as the counsellor, not twice.
    admin("c-legacy", "anna.alt", "Anna", "Altmann", null);
    // Admin who is also a counsellor, but the counsellor row points at another account: the
    // support account is still checked under the admin rule.
    consultant("a-both", "gina.chat", "Gina", "Graf", null, "gina.chat");
    admin("a-both", "gina.g", "Gina", "Graf", "Gina Graf");
  }

  @AfterEach
  void detach() {
    ((Logger) LoggerFactory.getLogger(MatrixDisplayNameReconciliation.class)).detachAppender(logs);
  }

  @Test
  void dryRunListsExactlyTheAccountsHoldingARealName_andChangesNothing() {
    var before = new HashMap<>(synapse.profiles);

    var report = reconciliation.run(true);

    assertThat(report.dryRun()).isTrue();
    assertThat(report.plannedUserIds())
        .containsExactlyInAnyOrder("c-legacy", "c-pseudonym", "c-deleted", "a-support", "a-both");
    assertThat(report.changed()).isZero();
    assertThat(synapse.profiles).isEqualTo(before);
    assertThat(synapse.updates).isEmpty();
  }

  @Test
  void realRunRewritesThemToTheResolvedName_andASecondRunChangesNothing() {
    var first = reconciliation.run(false);

    assertThat(first.changed()).isEqualTo(5);
    assertThat(synapse.profiles)
        .containsEntry(mxid("anna.alt"), "anna.alt")
        .containsEntry(mxid("berta.b"), "Beraterin B")
        .containsEntry(mxid("emil.e"), "emil.e")
        .containsEntry(mxid("sam.support"), "sam.support")
        .containsEntry(mxid("gina.g"), "gina.g")
        .containsEntry(mxid("dora.d"), "Dora Diehl")
        .containsEntry(mxid("fritz.f"), null);

    synapse.updates.clear();
    var second = reconciliation.run(false);

    assertThat(second.plannedUserIds()).isEmpty();
    assertThat(second.changed()).isZero();
    assertThat(synapse.updates).isEmpty();
  }

  @Test
  void anUnreadableProfileIsSkippedAndCounted_neverGuessed() {
    synapse.unreadable.add(mxid("anna.alt"));

    var report = reconciliation.run(false);

    assertThat(report.unreadable()).isEqualTo(1);
    assertThat(report.plannedUserIds()).doesNotContain("c-legacy");
    assertThat(synapse.profiles).containsEntry(mxid("anna.alt"), "Anna Altmann");
  }

  @Test
  void aHomeserverThatCannotAnswerStopsTheRun_insteadOfLoggingEveryAccount() {
    for (int i = 0; i < MatrixDisplayNameReconciliation.MAX_CONSECUTIVE_UNREADABLE; i++) {
      consultant("c-more-" + i, "more." + i, "More", "Person" + i, null, "More Person" + i);
    }
    synapse.down = true;

    var report = reconciliation.run(false);

    assertThat(report.aborted()).isTrue();
    assertThat(report.unreadable())
        .isEqualTo(MatrixDisplayNameReconciliation.MAX_CONSECUTIVE_UNREADABLE);
    assertThat(synapse.updates).isEmpty();
  }

  @Test
  void aRefusedUpdateIsReportedAsFailed() {
    synapse.refused.add(mxid("sam.support"));

    var report = reconciliation.run(false);

    assertThat(report.failedUserIds()).containsExactly("a-support");
    assertThat(report.changed()).isEqualTo(4);
  }

  @Test
  void logsCarryCountsAndUserIds_neverANameOrAMatrixId() {
    synapse.unreadable.add(mxid("carl.c"));
    synapse.refused.add(mxid("sam.support"));

    reconciliation.run(false);

    assertThat(logs.list).isNotEmpty();
    var text = logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList().toString();
    for (var forbidden :
        List.of("Anna", "Altmann", "Berta", "Brandt", "Sam Support", "Support", "@", SERVER)) {
      assertThat(text).doesNotContain(forbidden);
    }
    assertThat(text).contains("c-legacy").contains("a-support");
  }

  @Test
  void anActiveCounsellorDecidesTheName_whenASoftDeletedRowSharesTheAccount() {
    // A re-created counsellor reactivates the same Matrix account, so a soft-deleted row and the
    // active one point at it. The soft-deleted row must not decide the name, even when it sorts
    // first.
    var active = consultant("c-new", "nina.n", "Nina", "Neu", "Beraterin N", "Nina Neu");
    consultants.remove(active);
    var old = consultant("c-old", "nina.n", "Nina", "Neu", null, "Nina Neu");
    old.setDeleteDate(LocalDateTime.now());
    consultants.remove(old);
    consultants.add(0, old);
    consultants.add(active);

    var report = reconciliation.run(false);

    assertThat(synapse.profiles).containsEntry(mxid("nina.n"), "Beraterin N");
    assertThat(report.plannedUserIds()).contains("c-new").doesNotContain("c-old");
  }

  @Test
  void anUnexpectedReadFailureIsLoggedByItsKind_notByItsMessage() {
    // A failure that is not the client's own may quote the request path, which carries the
    // Matrix id.
    synapse.foreignFailure.add(mxid("carl.c"));

    var report = reconciliation.run(true);

    assertThat(report.unreadable()).isEqualTo(1);
    var text = logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList().toString();
    assertThat(text).doesNotContain("carl.c").doesNotContain(SERVER).contains("c-clean");
  }

  @Test
  void realNameDetection() {
    assertThat(MatrixDisplayNameReconciliation.isRealName("Anna Altmann", "Anna", "Altmann"))
        .isTrue();
    assertThat(MatrixDisplayNameReconciliation.isRealName(" anna   ALTMANN ", "Anna", "Altmann"))
        .isTrue();
    assertThat(MatrixDisplayNameReconciliation.isRealName("Altmann, Anna", "Anna", "Altmann"))
        .isTrue();
    assertThat(MatrixDisplayNameReconciliation.isRealName("Altmann ,Anna", "Anna", "Altmann"))
        .isTrue();
    // A decomposed umlaut is the same name.
    assertThat(MatrixDisplayNameReconciliation.isRealName("Anna Mu\u0308ller", "Anna", "Müller"))
        .isTrue();
    assertThat(MatrixDisplayNameReconciliation.isRealName("Anna", "Anna", null)).isTrue();
    assertThat(MatrixDisplayNameReconciliation.isRealName("anna.alt", "Anna", "Altmann")).isFalse();
    assertThat(MatrixDisplayNameReconciliation.isRealName("Anna", "Anna", "Altmann")).isFalse();
    assertThat(MatrixDisplayNameReconciliation.isRealName(null, "Anna", "Altmann")).isFalse();
    assertThat(MatrixDisplayNameReconciliation.isRealName("x", null, " ")).isFalse();
  }

  // fixtures

  private Consultant consultant(
      String id,
      String username,
      String firstName,
      String lastName,
      String displayName,
      String profile) {
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setUsername(new UsernameTranscoder().encodeUsername(username));
    consultant.setFirstName(firstName);
    consultant.setLastName(lastName);
    consultant.setDisplayName(displayName);
    consultant.setMatrixUserId(mxid(username));
    consultants.add(consultant);
    synapse.profiles.put(mxid(username), profile);
    return consultant;
  }

  private void admin(
      String id, String username, String firstName, String lastName, String profile) {
    admins.add(
        Admin.builder()
            .id(id)
            .username(username)
            .firstName(firstName)
            .lastName(lastName)
            .email(username + "@example.org")
            .build());
    if (profile != null) {
      synapse.profiles.put(mxid(username), profile);
    }
  }

  private static String mxid(String localpart) {
    return "@" + localpart + ":" + SERVER;
  }

  /** Two rows per page, so paging is exercised. */
  private static <T> PageImpl<T> page(List<T> rows, Pageable requested) {
    var pageable =
        org.springframework.data.domain.PageRequest.of(
            requested.getPageNumber(), 2, requested.getSort());
    int from = (int) Math.min(pageable.getOffset(), rows.size());
    int to = Math.min(from + 2, rows.size());
    return new PageImpl<>(rows.subList(from, to), pageable, rows.size());
  }

  /** Profiles as Synapse holds them. */
  private static final class InMemoryProfiles implements MatrixUserClient {
    @Override
    public boolean deactivateUser(String matrixUserId) {
      throw new UnsupportedOperationException();
    }

    private final Map<String, String> profiles = new HashMap<>();
    private final List<String> updates = new ArrayList<>();
    private final Set<String> unreadable = new HashSet<>();
    private final Set<String> refused = new HashSet<>();
    private final Set<String> foreignFailure = new HashSet<>();
    private boolean down;

    @Override
    public String readDisplayName(String matrixUserId) {
      if (down || unreadable.contains(matrixUserId)) {
        throw new IllegalStateException("Could not read the Matrix profile");
      }
      if (foreignFailure.contains(matrixUserId)) {
        throw new IllegalArgumentException("Invalid character in path " + matrixUserId);
      }
      return profiles.get(matrixUserId);
    }

    @Override
    public boolean updateUserDisplayName(String matrixUserId, String displayName) {
      if (refused.contains(matrixUserId)) {
        return false;
      }
      updates.add(matrixUserId);
      profiles.put(matrixUserId, displayName);
      return true;
    }

    @Override
    public String createUserId(String username, String password, String displayName)
        throws MatrixCreateUserException {
      throw new UnsupportedOperationException();
    }

    @Override
    public String createUserIdWithoutReactivation(
        String username, String password, String displayName) throws MatrixCreateUserException {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean userExistsStrict(String username) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean isDeactivated(String localpart) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean isTechnicalAccount(String matrixUserId) {
      throw new UnsupportedOperationException();
    }

    @Override
    public String findUserId(String localpart) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean isHeldByErasedAccount(String localpart) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean deactivateWithoutErasure(String matrixUserId) {
      throw new UnsupportedOperationException();
    }
  }
}
