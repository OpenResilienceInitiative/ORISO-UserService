package de.caritas.cob.userservice.api.adapters.web.controller.interceptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import de.caritas.cob.userservice.api.admin.service.consultant.TransactionalStep;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.CreateEnquiryMessageException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.DistributedTransactionException;
import de.caritas.cob.userservice.api.exception.httpresponses.DistributedTransactionInfo;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.NoContentException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.exception.identity.IdentityReactivationCompensationException;
import de.caritas.cob.userservice.api.exception.identity.IdentityReactivationUpstreamException;
import jakarta.persistence.OptimisticLockException;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.hibernate.NonUniqueObjectException;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.context.request.WebRequest;

class ApiResponseEntityExceptionHandlerTest {

  private final ApiResponseEntityExceptionHandler handler = new ApiResponseEntityExceptionHandler();
  private final WebRequest request = mock(WebRequest.class);

  @Test
  void pictureFailuresLogOnlyFixedServerStatusAndReason() {
    var logger =
        (ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(ApiResponseEntityExceptionHandler.class);
    var previousLevel = logger.getLevel();
    boolean previousAdditive = logger.isAdditive();
    logger.setLevel(ch.qos.logback.classic.Level.TRACE);
    logger.setAdditive(false);
    try (var logs =
        de.caritas.cob.userservice.testutils.LogbackCaptor.forClass(
            ApiResponseEntityExceptionHandler.class)) {
      var errors =
          List.of(
              de.caritas.cob.userservice.api.picture.PictureException.tooLarge(),
              de.caritas.cob.userservice.api.picture.PictureException.unsupported(),
              de.caritas.cob.userservice.api.picture.PictureException.invalid(),
              de.caritas.cob.userservice.api.picture.PictureException.rejected(),
              de.caritas.cob.userservice.api.picture.PictureException.unavailable());
      for (var error : errors) {
        error.initCause(new IOException("synthetic-private-cause"));
        error.addSuppressed(new IOException("synthetic-private-suppressed"));
        var response = handler.handlePicture(error, request);
        assertEquals(error.getStatus(), response.getStatusCode());
        assertEquals(Map.of("reason", error.getMessage()), response.getBody());
        assertEquals("no-store", response.getHeaders().getCacheControl());
      }
      org.assertj.core.api.Assertions.assertThat(logs.events())
          .singleElement()
          .satisfies(
              event -> {
                assertEquals(ch.qos.logback.classic.Level.ERROR, event.getLevel());
                assertEquals(
                    "Picture request failed: status=503, reason=PICTURE_SCAN_UNAVAILABLE",
                    event.getFormattedMessage());
                org.assertj.core.api.Assertions.assertThat(event.getArgumentArray())
                    .containsExactly(503, "PICTURE_SCAN_UNAVAILABLE");
                assertNull(event.getThrowableProxy());
              });
      org.mockito.Mockito.verifyNoInteractions(request);
    } finally {
      logger.setLevel(previousLevel);
      logger.setAdditive(previousAdditive);
    }
  }

  @Test
  void unavailableRecoveryPolicyReturnsRetryableStatusAndReason() {
    var response =
        handler.handleCustomBadRequest(
            new CustomValidationHttpStatusException(
                HttpStatusExceptionReason.CHAT_RECOVERY_POLICY_UNAVAILABLE, HttpStatus.BAD_GATEWAY),
            request);
    assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
    assertEquals("CHAT_RECOVERY_POLICY_UNAVAILABLE", response.getHeaders().getFirst("X-Reason"));
  }

  @Test
  void handleCustomBadRequest_badRequestException_returnsBadRequest() {
    // Business reason: clients must receive the semantic validation reason, not a silent failure.
    var response = handler.handleCustomBadRequest(new BadRequestException("bad"), request);

    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    var body = assertInstanceOf(Map.class, response.getBody());
    assertEquals("bad", body.get("message"));
  }

  @Test
  void handleCustomBadRequest_customValidationException_returnsConfiguredStatusAndReasonBody() {
    // Business reason: validation reasons must be exposed in a stable response contract.
    var ex =
        new CustomValidationHttpStatusException(
            HttpStatusExceptionReason.USERNAME_NOT_AVAILABLE, HttpStatus.CONFLICT);
    var response = handler.handleCustomBadRequest(ex, request);

    assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
    assertEquals("USERNAME_NOT_AVAILABLE", response.getHeaders().getFirst("X-Reason"));
    var body = assertInstanceOf(Map.class, response.getBody());
    assertEquals("USERNAME_NOT_AVAILABLE", body.get("reason"));
  }

  @Test
  void handleSmtpSendFailure_returnsBadGatewayWithMachineReadableReason() {
    // TEN-INV-U6 (#890): a failed SMTP handover must never look like success to any client.
    var ex = new de.caritas.cob.userservice.api.exception.SmtpSendException("handover failed");
    var response = handler.handleSmtpSendFailure(ex, request);

    assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
    var body = assertInstanceOf(Map.class, response.getBody());
    assertEquals("SMTP_SEND_FAILED", body.get("reason"));
    // Review 3893231984 / AGENTS.md error contract: the body carries only a stable coarse
    // category — the detailed diagnosis (field names, remedies, causes) stays in the server log.
    assertEquals("SMTP_TRANSPORT_FAILED", body.get("detail"));
    assertNull(body.get("message"));
    org.junit.jupiter.api.Assertions.assertFalse(body.toString().contains("handover failed"));
  }

  @Test
  void handleSmtpSendFailure_answersConflict_When_noDataControllerIsEntered() {
    // US#1029: missing master data is a state the operator fixes in the Admin, not a gateway fault.
    var ex =
        new de.caritas.cob.userservice.api.exception.SmtpSendException(
            de.caritas.cob.userservice.api.exception.SmtpSendException.Category
                .DATA_CONTROLLER_NOT_ENTERED,
            "Invite mail not sent: the notice names no controller");
    var response = handler.handleSmtpSendFailure(ex, request);

    assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
    assertEquals("DATA_CONTROLLER_NOT_ENTERED", response.getHeaders().getFirst("X-Reason"));
    var body = assertInstanceOf(Map.class, response.getBody());
    assertEquals("DATA_CONTROLLER_NOT_ENTERED", body.get("reason"));
    org.junit.jupiter.api.Assertions.assertFalse(body.toString().contains("names no controller"));
  }

  @Test
  void handleSmtpSendFailure_carriesTheCoarseCategoryOfTheFailure() {
    // #1006: the Admin UI companion surfaces the detail field, so it must follow the category.
    var ex =
        new de.caritas.cob.userservice.api.exception.SmtpSendException(
            de.caritas.cob.userservice.api.exception.SmtpSendException.Category
                .SMTP_CREDENTIALS_MISSING,
            "no SMTP credentials available — set SMTP_USER and SMTP_PASSWORD");
    var response = handler.handleSmtpSendFailure(ex, request);

    var body = assertInstanceOf(Map.class, response.getBody());
    assertEquals("SMTP_SEND_FAILED", body.get("reason"));
    assertEquals("SMTP_CREDENTIALS_MISSING", body.get("detail"));
    org.junit.jupiter.api.Assertions.assertFalse(body.toString().contains("SMTP_USER"));
  }

  @Test
  void handleAccountInviteLinkGone_returnsGoneWithDistinctReason() {
    // TEN-INV-U6 (#890): consumed/revoked/expired links surface a distinct machine-readable code.
    var ex =
        new de.caritas.cob.userservice.api.service.accountinvite.AccountInviteLinkException(
            de.caritas.cob.userservice.api.service.accountinvite.AccountInviteLinkException.Reason
                .CONSUMED);
    var response = handler.handleAccountInviteLinkGone(ex, request);

    assertEquals(HttpStatus.GONE, response.getStatusCode());
    var body = assertInstanceOf(Map.class, response.getBody());
    assertEquals("CONSUMED", body.get("reason"));
  }

  @Test
  void handleJPAConstraintViolationException_usernameConflict_returnsConflictReason() {
    // Business reason: duplicate usernames must return machine-readable conflict reasons.
    var ex = new ConstraintViolationException("duplicate username", null, null);
    var response = handler.handleJPAConstraintViolationException(ex, request);

    assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
    assertEquals("USERNAME_NOT_AVAILABLE", response.getHeaders().getFirst("X-Reason"));
    var body = assertInstanceOf(Map.class, response.getBody());
    assertEquals("USERNAME_NOT_AVAILABLE", body.get("reason"));
  }

  @Test
  void handleJPAConstraintViolationException_nullMessage_returnsConflictWithoutReason() {
    // Business reason: malformed persistence errors should still produce deterministic HTTP status.
    var ex = new ConstraintViolationException(null, null, null);
    var response = handler.handleJPAConstraintViolationException(ex, request);

    assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
    assertNull(response.getBody());
    assertNull(response.getHeaders().getFirst("X-Reason"));
  }

  @Test
  void handleJPAConstraintViolationException_springWrappedConstraint_returnsConflictReason() {
    var ex =
        new DataIntegrityViolationException(
            "could not execute statement",
            new ConstraintViolationException("duplicate email", null, null));
    var response = handler.handleJPAConstraintViolationException(ex, request);

    assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
    assertEquals("EMAIL_NOT_AVAILABLE", response.getHeaders().getFirst("X-Reason"));
  }

  @Test
  void handleJPAConstraintViolationException_sessionConflict_returnsServerError() {
    // A second profile save once failed here with a Hibernate session conflict; the handler threw
    // and the client saw a 403 instead of a server error.
    var ex =
        new DuplicateKeyException(
            "A different object with the same identifier value was already associated",
            new NonUniqueObjectException("Language", "de"));
    var response = handler.handleJPAConstraintViolationException(ex, request);

    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
    assertNull(response.getHeaders().getFirst("X-Reason"));
  }

  @Test
  void handleCustomConflict_withReason_exposesItInTheReasonHeader() {
    // Business reason: a client must tell "the case owner changed" from a transient lock conflict.
    var response =
        handler.handleCustomConflict(
            new ConflictException("owner changed", HttpStatusExceptionReason.CASE_OWNER_CHANGED),
            request);

    assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
    assertEquals("CASE_OWNER_CHANGED", response.getHeaders().getFirst("X-Reason"));
    assertNull(response.getBody());
  }

  @Test
  void handleCustomConflict_withoutReason_andLockConflicts_carryNoReasonHeader() {
    assertNull(
        handler
            .handleCustomConflict(new ConflictException("c"), request)
            .getHeaders()
            .getFirst("X-Reason"));
    assertNull(
        handler
            .handleConflict(new OptimisticLockingFailureException("stale"), request)
            .getHeaders()
            .getFirst("X-Reason"));
  }

  @Test
  void handleDistributedTransactionException_returnsFailedDependencyWithReasonHeader() {
    // Business reason: partial transaction failures need explicit step metadata for support teams.
    var info =
        DistributedTransactionInfo.builder()
            .name("create-consultant")
            .completedTransactionalOperations(
                List.of(TransactionalStep.CREATE_CONSULTANT_IN_MARIADB))
            .failedStep(TransactionalStep.CREATE_ACCOUNT_IN_KEYCLOAK)
            .build();
    var ex = new DistributedTransactionException(new RuntimeException("boom"), info);
    var response = handler.handleDistributedTransactionException(ex, request);

    assertEquals(HttpStatus.FAILED_DEPENDENCY, response.getStatusCode());
    assertEquals(
        "DISTRIBUTED_TRANSACTION_FAILED_ON_STEP_CREATE_ACCOUNT_IN_KEYCLOAK",
        response.getHeaders().getFirst("X-Reason"));
  }

  @Test
  void handleIdentityReactivationUpstreamFailure_returnsBadGateway() {
    var response =
        handler.handleIdentityReactivationUpstreamFailure(
            new IdentityReactivationUpstreamException("Keycloak failed", new RuntimeException()),
            request);

    assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
    var body = assertInstanceOf(Map.class, response.getBody());
    assertEquals("IDENTITY_REACTIVATION_UPSTREAM_FAILED", body.get("reason"));
  }

  @Test
  void handleIdentityReactivationCompensationFailure_returnsFailedDependency() {
    var response =
        handler.handleIdentityReactivationCompensationFailure(
            new IdentityReactivationCompensationException(
                "disable failed", new RuntimeException(), new RuntimeException()),
            request);

    assertEquals(HttpStatus.FAILED_DEPENDENCY, response.getStatusCode());
    var body = assertInstanceOf(Map.class, response.getBody());
    assertEquals("IDENTITY_REACTIVATION_COMPENSATION_FAILED", body.get("reason"));
  }

  @Test
  void handleCreateEnquiryMessageException_returnsBadRequest() {
    // Business reason: broken enquiry payloads should map to client-fixable 400 responses.
    var response =
        handler.handleCreateEnquiryMessageException(
            new CreateEnquiryMessageException("bad"), request);
    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
  }

  @Test
  void handleAccessDenied_returnsForbidden() {
    var response =
        handler.handleAccessDenied(new AccessDeniedException("cross-tenant request"), request);

    assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
  }

  @Test
  void handleBadRequest_constraintViolation_returnsBadRequest() {
    // Business reason: bean validation failures must not leak as server errors.
    var response =
        handler.handleBadRequest(
            new jakarta.validation.ConstraintViolationException("invalid", null), request);
    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
  }

  @Test
  void handleHttpMessageNotReadable_returnsGivenStatus() {
    // Business reason: malformed JSON should preserve framework-selected status for API clients.
    var response =
        handler.handleHttpMessageNotReadable(
            new org.springframework.http.converter.HttpMessageNotReadableException(
                "oops", mock(HttpInputMessage.class)),
            new HttpHeaders(),
            HttpStatus.BAD_REQUEST,
            request);
    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
  }

  @Test
  void validationLogsOnlyFieldNames() {
    var error = mock(MethodArgumentNotValidException.class);
    org.mockito.Mockito.when(error.getFieldErrors())
        .thenReturn(
            List.of(
                new org.springframework.validation.FieldError(
                    "restore", "otp", "private-code", false, null, null, "bad code")));
    try (var logs =
        de.caritas.cob.userservice.testutils.LogbackCaptor.forClass(
            ApiResponseEntityExceptionHandler.class)) {
      handler.handleMethodArgumentNotValid(
          error, new HttpHeaders(), HttpStatus.BAD_REQUEST, request);
      org.assertj.core.api.Assertions.assertThat(logs.events())
          .singleElement()
          .satisfies(
              event -> {
                org.assertj.core.api.Assertions.assertThat(event.getFormattedMessage())
                    .contains("otp")
                    .doesNotContain("private-code");
                assertNull(event.getThrowableProxy());
              });
    }
  }

  @Test
  void handleMethodArgumentNotValid_returnsGivenStatus() {
    // Business reason: invalid method arguments should keep consistent HTTP 400 behavior.
    var response =
        handler.handleMethodArgumentNotValid(
            mock(MethodArgumentNotValidException.class),
            new HttpHeaders(),
            HttpStatus.BAD_REQUEST,
            request);
    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
  }

  @Test
  void mappedExceptionHandlers_returnExpectedHttpStatus() throws Exception {
    var pictureStatuses =
        java.util.Map.of(
            de.caritas.cob.userservice.api.picture.PictureException.tooLarge(),
                HttpStatus.PAYLOAD_TOO_LARGE,
            de.caritas.cob.userservice.api.picture.PictureException.unsupported(),
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
            de.caritas.cob.userservice.api.picture.PictureException.invalid(),
                HttpStatus.BAD_REQUEST,
            de.caritas.cob.userservice.api.picture.PictureException.rejected(),
                HttpStatus.UNPROCESSABLE_ENTITY,
            de.caritas.cob.userservice.api.picture.PictureException.unavailable(),
                HttpStatus.SERVICE_UNAVAILABLE);
    pictureStatuses.forEach(
        (error, expectedStatus) -> {
          var result = handler.handlePicture(error, request);
          assertEquals(expectedStatus, result.getStatusCode());
          assertEquals(java.util.Map.of("reason", error.getMessage()), result.getBody());
        });
    // Business reason: each domain exception type must map to the documented status code.
    var expired =
        handler.handleDirectLinkExpired(
            new de.caritas.cob.userservice.api.service.agencyinvitelink
                .DirectLinkExpiredException(),
            request);
    assertEquals(HttpStatus.GONE, expired.getStatusCode());
    assertEquals(java.util.Map.of("reason", "DIRECT_LINK_EXPIRED"), expired.getBody());
    // The API contract (ORISO-Frontend#2252), written out so a swapped mapping fails here.
    var refusalStatuses =
        java.util.Map.of(
            "DIRECT_INVITATION_GUESTS_ONLY", HttpStatus.FORBIDDEN,
            "DIRECT_INVITATION_ACCOUNTS_ONLY", HttpStatus.FORBIDDEN,
            "DIRECT_INVITATION_ROOM_NOT_ENCRYPTED", HttpStatus.CONFLICT);
    var reasons =
        de.caritas.cob.userservice.api.service.agencyinvitelink.DirectInvitationRefusedException
            .Reason.values();
    assertEquals(refusalStatuses.size(), reasons.length);
    for (var reason : reasons) {
      var refused =
          handler.handleDirectInvitationRefused(
              new de.caritas.cob.userservice.api.service.agencyinvitelink
                  .DirectInvitationRefusedException(reason),
              request);
      assertEquals(refusalStatuses.get(reason.name()), refused.getStatusCode(), reason.name());
      assertEquals(java.util.Map.of("reason", reason.name()), refused.getBody());
    }
    assertEquals(
        HttpStatus.CONFLICT,
        handler
            .handleConflict(new InvalidDataAccessApiUsageException("c"), request)
            .getStatusCode());
    assertEquals(
        HttpStatus.CONFLICT,
        handler
            .handleConflict(new OptimisticLockingFailureException("stale"), request)
            .getStatusCode());
    assertEquals(
        HttpStatus.CONFLICT,
        handler.handleConflict(new OptimisticLockException("stale"), request).getStatusCode());
    assertTrue(
        Arrays.asList(
                ApiResponseEntityExceptionHandler.class
                    .getDeclaredMethod("handleConflict", RuntimeException.class, WebRequest.class)
                    .getAnnotation(ExceptionHandler.class)
                    .value())
            .contains(OptimisticLockingFailureException.class));
    assertTrue(
        Arrays.asList(
                ApiResponseEntityExceptionHandler.class
                    .getDeclaredMethod("handleConflict", RuntimeException.class, WebRequest.class)
                    .getAnnotation(ExceptionHandler.class)
                    .value())
            .contains(OptimisticLockException.class));
    assertEquals(
        HttpStatus.CONFLICT,
        handler.handleCustomConflict(new ConflictException("c"), request).getStatusCode());
    assertEquals(
        HttpStatus.FORBIDDEN,
        handler.handleForbidden(new ForbiddenException("f"), request).getStatusCode());
    assertEquals(
        HttpStatus.NOT_FOUND,
        handler.handleForbidden(new NotFoundException("n"), request).getStatusCode());
    assertEquals(
        HttpStatus.INTERNAL_SERVER_ERROR,
        handler.handleInternal(new IllegalStateException("ise"), request).getStatusCode());
    assertEquals(
        HttpStatus.INTERNAL_SERVER_ERROR,
        handler.handleInternal(new InternalServerErrorException("ise"), request).getStatusCode());
    assertEquals(
        HttpStatus.NO_CONTENT,
        handler.handleInternal(new NoContentException("none"), request).getStatusCode());
  }

  @Test
  void handleExceptionInternal_internalServerError_setsRequestAttribute() {
    // Business reason: internal errors must populate servlet attributes for downstream error
    // handling.
    var ex = new RuntimeException("boom");
    var response =
        handler.handleExceptionInternal(
            ex, null, new HttpHeaders(), HttpStatus.INTERNAL_SERVER_ERROR, request);

    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
    verify(request).setAttribute("jakarta.servlet.error.exception", ex, 0);
  }
}
