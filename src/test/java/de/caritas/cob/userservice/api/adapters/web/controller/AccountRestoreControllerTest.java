package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AccountRestoreRequestDTO;
import de.caritas.cob.userservice.api.service.user.restore.AccountRestoreOutcome;
import de.caritas.cob.userservice.api.service.user.restore.AccountRestoreService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

@ExtendWith(MockitoExtension.class)
class AccountRestoreControllerTest {

  @InjectMocks private AccountRestoreController controller;
  @Mock private AccountRestoreService accountRestoreService;

  @Test
  void answersNoContentWhenRestored() {
    assertThat(answerTo(AccountRestoreOutcome.RESTORED).getStatusCode())
        .isEqualTo(HttpStatus.NO_CONTENT);
  }

  @Test
  void answersConflictWithAReasonWhenACodeIsNeeded() {
    var response = answerTo(AccountRestoreOutcome.SECOND_FACTOR_REQUIRED);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(response.getHeaders().getFirst("X-Reason")).isEqualTo("SECOND_FACTOR_REQUIRED");
  }

  @Test
  void answersTooManyRequestsWhenTheTriesAreUsedUp() {
    assertThat(answerTo(AccountRestoreOutcome.TOO_MANY_ATTEMPTS).getStatusCode())
        .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
  }

  @Test
  void answersBadRequestWithoutAReasonForEveryOtherRefusal() {
    var response = answerTo(AccountRestoreOutcome.REJECTED);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(response.getHeaders().getFirst("X-Reason")).isNull();
    assertThat(response.getBody()).isNull();
  }

  @Test
  void keepsPasswordAndCodeOutOfTheRequestsText() {
    var request = request();

    assertThat(request.toString()).doesNotContain("a-password-of-anna").doesNotContain("123456");
  }

  private org.springframework.http.ResponseEntity<Void> answerTo(AccountRestoreOutcome outcome) {
    when(accountRestoreService.restore("anna", "a-password-of-anna", "123456")).thenReturn(outcome);
    return controller.restoreAccount(request());
  }

  private static AccountRestoreRequestDTO request() {
    var request = new AccountRestoreRequestDTO();
    request.setUsername("anna");
    request.setPassword("a-password-of-anna");
    request.setOtp("123456");
    return request;
  }
}
