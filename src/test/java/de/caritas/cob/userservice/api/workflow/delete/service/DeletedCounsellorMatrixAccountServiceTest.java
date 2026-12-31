package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixUserClient;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteMatrixConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

/** ORISO-Frontend#2974: a deleted counsellor reads on in no room, however long the row stays. */
@ExtendWith(MockitoExtension.class)
class DeletedCounsellorMatrixAccountServiceTest {

  private static final String MATRIX_ID = "@c-1:matrix.test";

  @Mock private ConsultantRepository consultantRepository;
  @Mock private UserRepository userRepository;
  @Mock private MatrixUserClient matrixUserClient;
  @Mock private DeleteMatrixConsultantAction roomPreparation;
  @Mock private PlatformTransactionManager transactionManager;
  @InjectMocks private DeletedCounsellorMatrixAccountService service;

  private final Consultant consultant = new Consultant();

  @BeforeEach
  void aCounsellorDeletedAtOnceWithACircleInTheArchive() {
    consultant.setId("c-1");
    consultant.setMatrixUserId(MATRIX_ID);
    consultant.setDeleteDate(LocalDateTime.now());
    consultant.setDeletionImmediate(true);
    consultant.setDeletionLifecycleState(DeletionLifecycleState.READ_ONLY_SAFEGUARD);
    consultant.setDeletionReadOnlyUntil(LocalDateTime.now().plusDays(30));
    lenient()
        .when(consultantRepository.findPictureOwnerForUpdate("c-1"))
        .thenReturn(Optional.of(consultant));
  }

  @Test
  void close_closesTheAccountWithoutErasingItAndRemembersThat() {
    when(matrixUserClient.deactivateWithoutErasure(MATRIX_ID)).thenReturn(true);

    service.close("c-1");

    assertThat(consultant.isMatrixAccountClosed()).isTrue();
    verify(consultantRepository).save(consultant);
  }

  @Test
  void close_leavesTheAccountToTheNextRun_whenMatrixDoesNotConfirm() {
    when(matrixUserClient.deactivateWithoutErasure(MATRIX_ID)).thenReturn(false);

    assertThatCode(() -> service.close("c-1")).doesNotThrowAnyException();

    assertThat(consultant.isMatrixAccountClosed()).isFalse();
    verify(consultantRepository, never()).save(any());
  }

  /**
   * The homeserver was away during the final deletion, too. The login is gone by now: an account
   * that is only closed would be reactivated for the next person who registers the name.
   */
  @ParameterizedTest
  @EnumSource(
      value = DeletionLifecycleState.class,
      names = {"HARD_DELETE_PARTIAL_FAILURE", "HARD_DELETE_IN_PROGRESS"})
  void close_erasesOnceTheFinalDeletionHasStarted(DeletionLifecycleState state) {
    consultant.setDeletionLifecycleState(state);
    when(matrixUserClient.deactivateUser(MATRIX_ID)).thenReturn(true);

    service.close("c-1");

    verify(matrixUserClient, never()).deactivateWithoutErasure(MATRIX_ID);
    assertThat(consultant.isMatrixAccountClosed()).isTrue();
    // The claim of a run that may still be alive is not touched.
    assertThat(consultant.getDeletionLifecycleState()).isEqualTo(state);
  }

  @ParameterizedTest
  @MethodSource("accountsToLeaveAlone")
  void close_leavesEveryOtherAccountAlone(Consumer<Consultant> difference) {
    difference.accept(consultant);

    service.close("c-1");

    verifyNoInteractions(matrixUserClient);
  }

  static Stream<Consumer<Consultant>> accountsToLeaveAlone() {
    return Stream.of(
        // Can still be cancelled.
        account -> account.setDeletionImmediate(false),
        account -> account.setDeleteDate(null),
        account -> account.setMatrixAccountClosed(true),
        account -> account.setMatrixUserId(null),
        // A released name may belong to somebody else.
        account -> {
          account.setDeletionLifecycleState(DeletionLifecycleState.HARD_DELETE_PARTIAL_FAILURE);
          account.setUsername("deleted:c-1");
        });
  }

  /** The Matrix id is not unique: closing it would lock out somebody who is not deleted. */
  @Test
  void close_leavesAnAccountOpenThatAnotherCounsellorUses() {
    when(consultantRepository.isMatrixAccountUsedByAnother(MATRIX_ID, "c-1")).thenReturn(true);

    service.close("c-1");

    verifyNoInteractions(matrixUserClient);
    assertThat(consultant.isMatrixAccountClosed()).isFalse();
  }

  @Test
  void close_leavesAnAccountOpenThatAnAdviceSeekerUses() {
    when(userRepository.isMatrixAccountUsedByAnother(MATRIX_ID, "c-1")).thenReturn(true);

    service.close("c-1");

    verifyNoInteractions(matrixUserClient);
    assertThat(consultant.isMatrixAccountClosed()).isFalse();
  }

  @Test
  void closeOpenAccounts_goesOnAfterAFailure() {
    when(consultantRepository.findIdsDeletedAtOnceWithOpenMatrixAccount(any()))
        .thenReturn(List.of("broken", "c-1"));
    when(consultantRepository.findPictureOwnerForUpdate("broken"))
        .thenThrow(new IllegalStateException("lock timeout"));
    when(matrixUserClient.deactivateWithoutErasure(MATRIX_ID)).thenReturn(true);

    service.closeOpenAccounts(() -> true);

    assertThat(consultant.isMatrixAccountClosed()).isTrue();
  }

  @Test
  void closeOpenAccounts_stops_whenTheRunIsNotOwnedAnyMore() {
    when(consultantRepository.findIdsDeletedAtOnceWithOpenMatrixAccount(any()))
        .thenReturn(List.of("c-1"));

    service.closeOpenAccounts(() -> false);

    verifyNoInteractions(matrixUserClient);
  }
}
