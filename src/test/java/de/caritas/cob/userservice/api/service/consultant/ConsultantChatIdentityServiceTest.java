package de.caritas.cob.userservice.api.service.consultant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.DistributedTransactionException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixUserClient;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * The repair path for a consultant that {@code CreateConsultantSaga} persisted without a chat
 * (Matrix) identity because the chat server was unreachable (#1194).
 */
@ExtendWith(MockitoExtension.class)
class ConsultantChatIdentityServiceTest {

  private static final String CONSULTANT_ID = "3b0b5d59-1a19-4e5e-9f0e-9a2f1a2b3c4d";

  @InjectMocks private ConsultantChatIdentityService consultantChatIdentityService;

  @Mock private ConsultantRepository consultantRepository;
  @Mock private ConsultantChatIdentityWriter consultantChatIdentityWriter;
  @Mock private MatrixUserClient matrixUserClient;
  @Mock private UserHelper userHelper;
  @Mock private UserRepository userRepository;

  @Spy
  private ConsultantDisplayNameResolver consultantDisplayNameResolver =
      new ConsultantDisplayNameResolver();

  private Consultant incompleteConsultant;

  @BeforeEach
  void setUp() {
    incompleteConsultant = new Consultant();
    incompleteConsultant.setId(CONSULTANT_ID);
    incompleteConsultant.setUsername(new UsernameTranscoder().encodeUsername("anna.beispiel"));
    incompleteConsultant.setFirstName("Anna");
    incompleteConsultant.setLastName("Beispiel");
    incompleteConsultant.setMatrixUserId(null);
  }

  @Test
  void hasChatIdentity_Should_beFalse_When_matrixUserIdIsNullOrBlank() {
    assertThat(ConsultantChatIdentityService.hasChatIdentity(incompleteConsultant)).isFalse();

    incompleteConsultant.setMatrixUserId("   ");
    assertThat(ConsultantChatIdentityService.hasChatIdentity(incompleteConsultant)).isFalse();
  }

  @Test
  void hasChatIdentity_Should_beTrue_When_matrixUserIdIsPresent() {
    incompleteConsultant.setMatrixUserId("@anna.beispiel:matrix.local");

    assertThat(ConsultantChatIdentityService.hasChatIdentity(incompleteConsultant)).isTrue();
  }

  @Test
  void missingChatIdentityMessage_Should_nameTheCauseTheRecordAndTheRepair() {
    var message =
        ConsultantChatIdentityService.missingChatIdentityMessage("Consultant", CONSULTANT_ID);

    assertThat(message).contains("Consultant");
    assertThat(message).contains(CONSULTANT_ID);
    assertThat(message).contains("no chat identity");
    assertThat(message).contains("/useradmin/consultants/" + CONSULTANT_ID + "/chat-identity");
  }

  @Test
  void findConsultantsWithoutChatIdentity_Should_returnWhatTheRepositoryReports() {
    when(consultantRepository.findWithoutChatIdentity()).thenReturn(List.of(incompleteConsultant));

    assertThat(consultantChatIdentityService.findConsultantsWithoutChatIdentity())
        .containsExactly(incompleteConsultant);
  }

  @Test
  void provisionMissingChatIdentity_Should_createAndPersistTheMatrixAccount() throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenReturn("@anna.beispiel:matrix.local");
    when(consultantChatIdentityWriter.attachChatIdentity(eq(CONSULTANT_ID), anyString()))
        .thenAnswer(
            invocation -> {
              incompleteConsultant.setMatrixUserId(invocation.getArgument(1));
              return incompleteConsultant;
            });

    var repaired = consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID);

    assertThat(repaired.getMatrixUserId()).isEqualTo("@anna.beispiel:matrix.local");
    verify(matrixUserClient)
        .createUserIdWithoutReactivation(
            eq("anna.beispiel"), eq("s3cret-Pass!"), eq("anna.beispiel"));
    var saved = ArgumentCaptor.forClass(String.class);
    verify(consultantChatIdentityWriter).attachChatIdentity(eq(CONSULTANT_ID), saved.capture());
    assertThat(saved.getValue()).isEqualTo("@anna.beispiel:matrix.local");
  }

  @Test
  void provisionMissingChatIdentity_Should_publishThePublicDisplayName_NeverTheRealName()
      throws Exception {
    incompleteConsultant.setDisplayName("Beraterin Sonnenblume");
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenReturn("@anna.beispiel:matrix.local");
    when(consultantChatIdentityWriter.attachChatIdentity(eq(CONSULTANT_ID), anyString()))
        .thenReturn(incompleteConsultant);

    consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID);

    var published = ArgumentCaptor.forClass(String.class);
    verify(matrixUserClient)
        .createUserIdWithoutReactivation(anyString(), anyString(), published.capture());
    assertThat(published.getValue())
        .isEqualTo("Beraterin Sonnenblume")
        .doesNotContainIgnoringCase("Anna")
        .doesNotContainIgnoringCase("Beispiel");
  }

  @Test
  void provisionMissingChatIdentity_Should_doNothing_When_theConsultantAlreadyHasOne() {
    incompleteConsultant.setMatrixUserId("@anna.beispiel:matrix.local");
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));

    var result = consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID);

    assertThat(result.getMatrixUserId()).isEqualTo("@anna.beispiel:matrix.local");
    verifyNoInteractions(matrixUserClient);
    verify(consultantChatIdentityWriter, never()).attachChatIdentity(anyString(), anyString());
  }

  @Test
  void provisionMissingChatIdentity_Should_beIdempotent_When_calledTwice() throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenReturn("@anna.beispiel:matrix.local");
    when(consultantChatIdentityWriter.attachChatIdentity(eq(CONSULTANT_ID), anyString()))
        .thenAnswer(
            invocation -> {
              incompleteConsultant.setMatrixUserId(invocation.getArgument(1));
              return incompleteConsultant;
            });

    consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID);
    var second = consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID);

    assertThat(second.getMatrixUserId()).isEqualTo("@anna.beispiel:matrix.local");
    verify(matrixUserClient, times(1))
        .createUserIdWithoutReactivation(anyString(), anyString(), any());
    verify(consultantChatIdentityWriter, times(1)).attachChatIdentity(anyString(), anyString());
  }

  @Test
  void provisionMissingChatIdentity_Should_failWithoutTouchingTheRecord_When_matrixThrows()
      throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenThrow(new MatrixCreateUserException("Synapse is down"));

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(DistributedTransactionException.class);

    assertThat(incompleteConsultant.getMatrixUserId()).isNull();
    verify(consultantChatIdentityWriter, never()).attachChatIdentity(anyString(), anyString());
  }

  @Test
  void provisionMissingChatIdentity_Should_fail_When_matrixAnswersWithoutAUserId()
      throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenReturn(null);

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(DistributedTransactionException.class);

    verify(consultantChatIdentityWriter, never()).attachChatIdentity(anyString(), anyString());
  }

  /**
   * The interleaving the repair was written to cure, and must not reproduce: Matrix succeeds, the
   * database write then fails. The chat account now exists, so a plain retry can only ever get
   * M_USER_IN_USE back — unless the retry adopts what is already there. If it cannot, the repair
   * tool produces records that no repair can finish.
   */
  @Test
  void
      provisionMissingChatIdentity_Should_stillFinishTheJob_When_aPriorAttemptFailedAfterMatrixSucceeded()
          throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");

    // first attempt: Matrix provisions the account, the database write then fails
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenReturn("@anna.beispiel:matrix.local");
    doThrow(new RuntimeException("commit failed"))
        .when(consultantChatIdentityWriter)
        .attachChatIdentity(eq(CONSULTANT_ID), anyString());

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(DistributedTransactionException.class)
        .extracting(
            failure ->
                ((DistributedTransactionException) failure)
                    .getCustomHttpHeaders()
                    .getFirst("X-Reason"))
        .isEqualTo("DISTRIBUTED_TRANSACTION_FAILED_ON_STEP_SAVE_CONSULTANT_IN_MARIADB");
    assertThat(incompleteConsultant.getMatrixUserId()).isNull();

    // second attempt: Matrix now refuses to mint the same user, the existing one is adopted
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenThrow(new MatrixCreateUserException("Matrix user (anna.beispiel) is already active"));
    when(matrixUserClient.findUserId("anna.beispiel")).thenReturn("@anna.beispiel:matrix.local");
    when(matrixUserClient.updateUserDisplayName(anyString(), anyString())).thenReturn(true);
    doAnswer(
            invocation -> {
              incompleteConsultant.setMatrixUserId(invocation.getArgument(1));
              return incompleteConsultant;
            })
        .when(consultantChatIdentityWriter)
        .attachChatIdentity(CONSULTANT_ID, "@anna.beispiel:matrix.local");

    var repaired = consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID);

    assertThat(repaired.getMatrixUserId()).isEqualTo("@anna.beispiel:matrix.local");
  }

  @Test
  void provisionMissingChatIdentity_Should_reportTheDatabaseStep_When_theWriteFails()
      throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenReturn("@anna.beispiel:matrix.local");
    doThrow(new RuntimeException("commit failed"))
        .when(consultantChatIdentityWriter)
        .attachChatIdentity(eq(CONSULTANT_ID), anyString());

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(DistributedTransactionException.class)
        .extracting(
            failure ->
                ((DistributedTransactionException) failure)
                    .getCustomHttpHeaders()
                    .getFirst("X-Reason"))
        .isEqualTo("DISTRIBUTED_TRANSACTION_FAILED_ON_STEP_SAVE_CONSULTANT_IN_MARIADB");
  }

  @Test
  void provisionMissingChatIdentity_Should_refuseToAdopt_When_anotherConsultantAlreadyHoldsIt()
      throws Exception {
    // Uniqueness on this table is findByUsernameAndDeleteDateIsNull, so a soft-deleted colleague
    // can leave their username free while still owning the chat account behind it. Adopting on the
    // localpart alone would hand this consultant that colleague's rooms and history, and would put
    // two rows on one matrixUserId — which is what makes findByMatrixUserIdAndDeleteDateIsNull
    // throw NonUniqueResultException afterwards.
    var colleague = new Consultant();
    colleague.setId("6f2e9a41-0000-4000-8000-1a2b3c4d5e6f");
    colleague.setMatrixUserId("@anna.beispiel:matrix.local");

    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenThrow(new MatrixCreateUserException("Matrix user is already active"));
    when(matrixUserClient.findUserId("anna.beispiel")).thenReturn("@anna.beispiel:matrix.local");
    when(consultantRepository.findByMatrixUserId("@anna.beispiel:matrix.local"))
        .thenReturn(List.of(colleague));

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(ConflictException.class)
        .hasMessageContaining(CONSULTANT_ID);

    verify(consultantChatIdentityWriter, never()).attachChatIdentity(anyString(), anyString());
  }

  /**
   * ORISO-Admin#1489: the deleted counsellor's row survived, but its username was released, which
   * only happens after their account was deactivated and erased. A successor whose onboarding
   * failed half-way must be able to repair onto it.
   */
  @Test
  void provisionMissingChatIdentity_Should_adopt_When_onlyARowWithAReleasedUsernameHoldsIt()
      throws Exception {
    var released = new Consultant();
    released.setId("6f2e9a41-0000-4000-8000-1a2b3c4d5e6f");
    released.setUsername("deleted:6f2e9a41-0000-4000-8000-1a2b3c4d5e6f");
    released.setMatrixUserId("@anna.beispiel:matrix.local");

    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenThrow(new MatrixCreateUserException("Matrix user is already active"));
    when(matrixUserClient.findUserId("anna.beispiel")).thenReturn("@anna.beispiel:matrix.local");
    when(consultantRepository.findByMatrixUserId("@anna.beispiel:matrix.local"))
        .thenReturn(List.of(released));
    when(matrixUserClient.updateUserDisplayName("@anna.beispiel:matrix.local", "anna.beispiel"))
        .thenReturn(true);
    when(consultantChatIdentityWriter.attachChatIdentity(
            CONSULTANT_ID, "@anna.beispiel:matrix.local"))
        .thenReturn(incompleteConsultant);

    consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID);

    verify(consultantChatIdentityWriter)
        .attachChatIdentity(CONSULTANT_ID, "@anna.beispiel:matrix.local");
  }

  @Test
  void provisionMissingChatIdentity_Should_adopt_When_noOtherConsultantHoldsTheAccount()
      throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenThrow(new MatrixCreateUserException("Matrix user is already active"));
    when(matrixUserClient.findUserId("anna.beispiel")).thenReturn("@anna.beispiel:matrix.local");
    when(consultantRepository.findByMatrixUserId("@anna.beispiel:matrix.local"))
        .thenReturn(List.of());
    when(matrixUserClient.updateUserDisplayName("@anna.beispiel:matrix.local", "anna.beispiel"))
        .thenReturn(true);
    when(consultantChatIdentityWriter.attachChatIdentity(
            CONSULTANT_ID, "@anna.beispiel:matrix.local"))
        .thenReturn(incompleteConsultant);

    consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID);

    // The adopted account was minted by an earlier attempt, possibly under the real name.
    verify(matrixUserClient).updateUserDisplayName("@anna.beispiel:matrix.local", "anna.beispiel");
    verify(consultantChatIdentityWriter)
        .attachChatIdentity(CONSULTANT_ID, "@anna.beispiel:matrix.local");
  }

  @Test
  void provisionMissingChatIdentity_Should_notAttach_When_theAdoptedAccountKeepsItsOldName()
      throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenThrow(new MatrixCreateUserException("Matrix user is already active"));
    when(matrixUserClient.findUserId("anna.beispiel")).thenReturn("@anna.beispiel:matrix.local");
    when(consultantRepository.findByMatrixUserId("@anna.beispiel:matrix.local"))
        .thenReturn(List.of());
    when(matrixUserClient.updateUserDisplayName(anyString(), anyString())).thenReturn(false);

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(DistributedTransactionException.class);

    verify(consultantChatIdentityWriter, never()).attachChatIdentity(anyString(), anyString());
  }

  @Test
  void provisionMissingChatIdentity_Should_stillFail_When_matrixThrowsAndNoAccountExists()
      throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenThrow(new MatrixCreateUserException("Synapse is down"));
    when(matrixUserClient.findUserId("anna.beispiel")).thenReturn(null);

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(DistributedTransactionException.class);

    verify(consultantChatIdentityWriter, never()).attachChatIdentity(anyString(), anyString());
  }

  /**
   * A username released by a deleted colleague can leave a deactivated account behind. The repair
   * never reactivates, so retrying cannot help: the caller must see that an administrator is
   * needed, not a transient chat server failure.
   */
  @Test
  void
      provisionMissingChatIdentity_Should_answerConflict_When_theAccountBehindTheUsernameIsDeactivated()
          throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenThrow(new MatrixCreateUserException("M_USER_IN_USE"));
    when(matrixUserClient.findUserId("anna.beispiel")).thenReturn(null);
    when(matrixUserClient.isDeactivated("anna.beispiel")).thenReturn(true);

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(ConflictException.class);

    verify(consultantChatIdentityWriter, never()).attachChatIdentity(anyString(), anyString());
  }

  @Test
  void provisionMissingChatIdentity_Should_neverCallMatrixInsideADatabaseTransaction() {
    // The repair must not be @Transactional: a Synapse call inside a database transaction is
    // exactly the defect this service exists to avoid.
    var method =
        java.util.Arrays.stream(ConsultantChatIdentityService.class.getDeclaredMethods())
            .filter(m -> m.getName().equals("provisionMissingChatIdentity"))
            .findFirst()
            .orElseThrow();

    assertThat(method.getAnnotation(org.springframework.transaction.annotation.Transactional.class))
        .isNull();
    assertThat(
            ConsultantChatIdentityService.class.getAnnotation(
                org.springframework.transaction.annotation.Transactional.class))
        .isNull();
  }

  @Test
  void noCallerOfTheRepairMayWrapItInADatabaseTransaction() throws java.io.IOException {
    // Reflection on this class alone cannot see the other half of the hazard: a @Transactional
    // *caller* puts the Synapse call back inside a transaction just as effectively, and nothing
    // in this class would change. Correct today (ConsultantAdminFacade.repairConsultantChatIdentity
    // is unannotated) but previously undefended, so it is asserted from the caller's source.
    var callSites = new java.util.ArrayList<String>();
    try (var paths = java.nio.file.Files.walk(java.nio.file.Path.of("src/main/java"))) {
      for (var path : paths.filter(java.nio.file.Files::isRegularFile).toList()) {
        if (!path.toString().endsWith(".java")
            || path.getFileName().toString().equals("ConsultantChatIdentityService.java")) {
          continue;
        }
        var lines = java.nio.file.Files.readAllLines(path);
        for (int i = 0; i < lines.size(); i++) {
          if (!lines.get(i).contains("provisionMissingChatIdentity(")
              || lines.get(i).strip().startsWith("*")) {
            continue;
          }
          callSites.add(path + ":" + (i + 1));
          // The enclosing member starts after the previous member's closing brace.
          int start = i;
          while (start > 0 && !lines.get(start - 1).equals("  }")) {
            start--;
          }
          var enclosingMember = String.join("\n", lines.subList(start, i + 1));
          assertThat(enclosingMember)
              .as("the method calling the repair at %s:%d must not be transactional", path, i + 1)
              .doesNotContain("@Transactional");
          assertThat(lines.stream().anyMatch(line -> line.startsWith("@Transactional")))
              .as("the class calling the repair at %s must not be transactional", path)
              .isFalse();
        }
      }
    }

    // Guard against a vacuous pass: if nobody calls the repair any more, this test is meaningless.
    assertThat(callSites).as("call sites of provisionMissingChatIdentity").isNotEmpty();
  }

  @Test
  void provisionMissingChatIdentity_Should_neverAskMatrixToReactivateAReservedLocalpart()
      throws Exception {
    // createUserId answers M_USER_IN_USE by reactivating the account behind the localpart and
    // returning its id, without throwing. The repair would then attach it having run neither
    // adoptExisting nor the ownership check below, so a username freed by a soft-deleted
    // colleague would hand this consultant that colleague's rooms and history.
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenReturn("@anna.beispiel:matrix.local");
    when(consultantRepository.findByMatrixUserId("@anna.beispiel:matrix.local"))
        .thenReturn(List.of());
    when(consultantChatIdentityWriter.attachChatIdentity(
            CONSULTANT_ID, "@anna.beispiel:matrix.local"))
        .thenReturn(incompleteConsultant);

    consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID);

    verify(matrixUserClient, never()).createUserId(anyString(), anyString(), any());
  }

  @Test
  void provisionMissingChatIdentity_Should_refuse_When_theProvisionedIdIsHeldByAnotherConsultant()
      throws Exception {
    // The ownership check used to sit inside adoptExisting, which only the failure path reaches.
    // Whatever produced the id, it is the id that gets attached, so it is the id that is checked.
    var colleague = new Consultant();
    colleague.setId("6f2e9a41-0000-4000-8000-1a2b3c4d5e6f");
    colleague.setMatrixUserId("@anna.beispiel:matrix.local");

    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenReturn("@anna.beispiel:matrix.local");
    when(consultantRepository.findByMatrixUserId("@anna.beispiel:matrix.local"))
        .thenReturn(List.of(colleague));

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(ConflictException.class)
        .hasMessageContaining(CONSULTANT_ID);

    verify(consultantChatIdentityWriter, never()).attachChatIdentity(anyString(), anyString());
  }

  @Test
  void provisionMissingChatIdentity_Should_answerNotFound_When_theConsultantDoesNotExist() {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID)).thenReturn(Optional.empty());

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(NotFoundException.class);
  }

  // --- US#1779 sweeper: who else may hold the account behind the localpart ---

  private static final String ANNA_MATRIX_ID = "@anna.beispiel:matrix.local";

  /** The localpart is taken, so minting fails and the repair would adopt what Synapse holds. */
  private void givenAnExistingAccountBehindTheUsername() throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenThrow(new MatrixCreateUserException("Matrix user is already active"));
    when(matrixUserClient.findUserId("anna.beispiel")).thenReturn(ANNA_MATRIX_ID);
  }

  private static User adviceSeekerHolding(String matrixUserId, LocalDateTime deleteDate) {
    var asker = new User();
    asker.setUserId("9d1c7e20-0000-4000-8000-0a0b0c0d0e0f");
    asker.setUsername("enc.someone");
    asker.setEmail("asker@example.invalid");
    asker.setMatrixUserId(matrixUserId);
    asker.setDeleteDate(deleteDate);
    return asker;
  }

  @Test
  void provisionMissingChatIdentity_Should_refuseToAdopt_When_anActiveAdviceSeekerHoldsIt()
      throws Exception {
    givenAnExistingAccountBehindTheUsername();
    when(userRepository.findAllByMatrixUserId(ANNA_MATRIX_ID))
        .thenReturn(List.of(adviceSeekerHolding(ANNA_MATRIX_ID, null)));

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(ConflictException.class)
        .hasMessageContaining(CONSULTANT_ID);

    verify(matrixUserClient, never()).updateUserDisplayName(anyString(), anyString());
    verify(consultantChatIdentityWriter, never()).attachChatIdentity(anyString(), anyString());
  }

  /**
   * A deleted advice seeker whose chat account was not (yet) deactivated still owns it: deletion is
   * asynchronous and can fail. Adopting it would hand the counsellor that person's conversations.
   */
  @Test
  void provisionMissingChatIdentity_Should_refuseToAdopt_When_aSoftDeletedAdviceSeekerStillHoldsIt()
      throws Exception {
    givenAnExistingAccountBehindTheUsername();
    when(userRepository.findAllByMatrixUserId(ANNA_MATRIX_ID))
        .thenReturn(List.of(adviceSeekerHolding(ANNA_MATRIX_ID, LocalDateTime.now())));

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(ConflictException.class);

    verify(matrixUserClient, never()).updateUserDisplayName(anyString(), anyString());
    verify(consultantChatIdentityWriter, never()).attachChatIdentity(anyString(), anyString());
  }

  @Test
  void provisionMissingChatIdentity_Should_refuseToAdopt_When_theAccountIsATechnicalAccount()
      throws Exception {
    givenAnExistingAccountBehindTheUsername();
    when(matrixUserClient.isTechnicalAccount(ANNA_MATRIX_ID)).thenReturn(true);

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(ConflictException.class);

    verify(matrixUserClient, never()).updateUserDisplayName(anyString(), anyString());
    verify(consultantChatIdentityWriter, never()).attachChatIdentity(anyString(), anyString());
  }

  /** Not knowing whether the account is technical must not be read as "it is not". */
  @Test
  void provisionMissingChatIdentity_Should_failTransiently_When_theTechnicalCheckIsUnavailable()
      throws Exception {
    givenAnExistingAccountBehindTheUsername();
    when(matrixUserClient.isTechnicalAccount(ANNA_MATRIX_ID))
        .thenThrow(new IllegalStateException("admin lookup failed"));

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(DistributedTransactionException.class)
        .isNotInstanceOf(ConflictException.class);

    verify(consultantChatIdentityWriter, never()).attachChatIdentity(anyString(), anyString());
  }

  @Test
  void provisionMissingChatIdentity_Should_refuse_When_theMintedIdIsStillHeldByAnAdviceSeekerRow()
      throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenReturn(ANNA_MATRIX_ID);
    when(userRepository.findAllByMatrixUserId(ANNA_MATRIX_ID))
        .thenReturn(List.of(adviceSeekerHolding(ANNA_MATRIX_ID, LocalDateTime.now())));

    assertThatThrownBy(
            () -> consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID))
        .isInstanceOf(ConflictException.class);

    verify(consultantChatIdentityWriter, never()).attachChatIdentity(anyString(), anyString());
  }

  /** The unattended backfill: an account it did not mint itself is never adopted. */
  @Test
  void provisionWithoutAdopting_Should_answerAConflict_When_anAccountAlreadyExists()
      throws Exception {
    givenAnExistingAccountBehindTheUsername();

    assertThatThrownBy(
            () ->
                consultantChatIdentityService.provisionMissingChatIdentityWithoutAdopting(
                    CONSULTANT_ID))
        .isInstanceOf(ConflictException.class)
        .hasMessageContaining(CONSULTANT_ID);

    verify(matrixUserClient, never()).updateUserDisplayName(anyString(), anyString());
    verify(consultantChatIdentityWriter, never()).attachChatIdentity(anyString(), anyString());
  }

  @Test
  void provisionWithoutAdopting_Should_stillMintAndStoreANewAccount() throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenReturn(ANNA_MATRIX_ID);
    when(consultantChatIdentityWriter.attachChatIdentity(CONSULTANT_ID, ANNA_MATRIX_ID))
        .thenReturn(incompleteConsultant);

    consultantChatIdentityService.provisionMissingChatIdentityWithoutAdopting(CONSULTANT_ID);

    verify(consultantChatIdentityWriter).attachChatIdentity(CONSULTANT_ID, ANNA_MATRIX_ID);
  }

  @Test
  void provisionWithoutAdopting_Should_stillFailTransiently_When_noAccountExists()
      throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenThrow(new MatrixCreateUserException("Synapse is down"));
    when(matrixUserClient.findUserId("anna.beispiel")).thenReturn(null);

    assertThatThrownBy(
            () ->
                consultantChatIdentityService.provisionMissingChatIdentityWithoutAdopting(
                    CONSULTANT_ID))
        .isInstanceOf(DistributedTransactionException.class)
        .isNotInstanceOf(ConflictException.class);
  }

  /** The backfill must be able to tell "I minted it, storing failed" from every other failure. */
  @Test
  void provisionMissingChatIdentity_Should_signalAnUnstoredMint_When_theWriteFails()
      throws Exception {
    when(consultantChatIdentityWriter.find(CONSULTANT_ID))
        .thenReturn(Optional.of(incompleteConsultant));
    when(userHelper.getRandomPassword()).thenReturn("s3cret-Pass!");
    when(matrixUserClient.createUserIdWithoutReactivation(anyString(), anyString(), any()))
        .thenReturn(ANNA_MATRIX_ID);
    doThrow(new RuntimeException("commit failed"))
        .when(consultantChatIdentityWriter)
        .attachChatIdentity(eq(CONSULTANT_ID), anyString());

    assertThatThrownBy(
            () ->
                consultantChatIdentityService.provisionMissingChatIdentityWithoutAdopting(
                    CONSULTANT_ID))
        .isInstanceOf(ChatIdentityNotStoredException.class);
  }

  /**
   * Matrix localparts are shared by every tenant, so the holder lookups must see the rows of every
   * tenant, not only the calling admin's.
   */
  @Test
  void provisionMissingChatIdentity_Should_lookForHoldersAcrossAllTenants() throws Exception {
    givenAnExistingAccountBehindTheUsername();
    var tenantsSeen = new java.util.ArrayList<Long>();
    when(userRepository.findAllByMatrixUserId(ANNA_MATRIX_ID))
        .thenAnswer(
            ignored -> {
              tenantsSeen.add(
                  de.caritas.cob.userservice.api.tenant.TenantContext.getCurrentTenant());
              return List.of();
            });
    when(consultantRepository.findByMatrixUserId(ANNA_MATRIX_ID))
        .thenAnswer(
            ignored -> {
              tenantsSeen.add(
                  de.caritas.cob.userservice.api.tenant.TenantContext.getCurrentTenant());
              return List.of();
            });
    when(matrixUserClient.updateUserDisplayName(anyString(), anyString())).thenReturn(true);
    when(consultantChatIdentityWriter.attachChatIdentity(CONSULTANT_ID, ANNA_MATRIX_ID))
        .thenReturn(incompleteConsultant);

    de.caritas.cob.userservice.api.tenant.TenantContext.setCurrentTenant(5L);
    try {
      consultantChatIdentityService.provisionMissingChatIdentity(CONSULTANT_ID);
      assertThat(de.caritas.cob.userservice.api.tenant.TenantContext.getCurrentTenant())
          .isEqualTo(5L);
    } finally {
      de.caritas.cob.userservice.api.tenant.TenantContext.clear();
    }

    assertThat(tenantsSeen)
        .containsExactly(
            de.caritas.cob.userservice.api.tenant.TenantContext.TECHNICAL_TENANT_ID,
            de.caritas.cob.userservice.api.tenant.TenantContext.TECHNICAL_TENANT_ID);
  }
}
