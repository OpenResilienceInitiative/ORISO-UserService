package de.caritas.cob.userservice.api.service.livechat;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.PasswordPolicy;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** Promotes the authenticated anonymous Live Chat identity without replacing its Matrix user. */
@Service
@RequiredArgsConstructor
public class LiveChatAccountConversionService {
  private final @NonNull LiveChatAccountClaimService claims;
  private final @NonNull LiveChatAccountConversionExecutor executor;
  private final @NonNull AuthenticatedUser authenticated;
  private final @NonNull LiveChatAccountConversionSwitch conversionSwitch;

  public LiveChatAccountClaimService.Status status() {
    var userId = authenticated.getUserId();
    if (hasStaffRole())
      return new LiveChatAccountClaimService.Status(userId, "NOT_ELIGIBLE", null, false);
    var status = claims.status(userId);
    if (notStarted(status) && !offeredTo(userId)) {
      return new LiveChatAccountClaimService.Status(
          userId, "NOT_ELIGIBLE", null, status.finishedOrigin());
    }
    return status;
  }

  /** No password was claimed yet. A started or finished conversion is never cut off. */
  private static boolean notStarted(LiveChatAccountClaimService.Status status) {
    // FINISH_PENDING counts: a request can wait on the finish's locks and claim right after it.
    return "ELIGIBLE".equals(status.state())
        || "FINISH_PENDING".equals(status.state())
        || "ANONYMOUS_FINISHED".equals(status.state());
  }

  /** Fails closed, but keeps the status readable: sign-out clean-up depends on it. */
  private boolean offeredTo(String userId) {
    try {
      return conversionSwitch.isOnFor(userId);
    } catch (ServiceUnavailableException unavailable) {
      return false;
    }
  }

  public void convert(String expectedUserId, String intentId, String password) {
    if (!PasswordPolicy.isLongEnough(password))
      throw new BadRequestException("Password is too short");
    var userId = authenticated.getUserId();
    if (!java.util.Objects.equals(userId, expectedUserId)) {
      throw new de.caritas.cob.userservice.api.exception.httpresponses.ConflictException(
          "Account changed");
    }
    if (hasStaffRole())
      throw new de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException(
          "Account is not eligible for conversion");
    if (notStarted(claims.status(userId)) && !conversionSwitch.isOnFor(userId)) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.FEATURE_DISABLED, HttpStatus.FORBIDDEN);
    }
    claims.claimConversion(userId, intentId, password);
    executor.execute(userId, authenticated.getUsername(), intentId, password);
  }

  private boolean hasStaffRole() {
    var roles = authenticated.getRoles();
    if (roles != null
        && roles.stream()
            .anyMatch(
                role ->
                    java.util.Set.of(
                            "user-admin",
                            "topic-admin",
                            "restricted-consultant-admin",
                            "supervisor-consultant",
                            "global-support-admin",
                            "technical",
                            "group-chat-consultant",
                            "notifications-technical")
                        .contains(role))) return true;
    return authenticated.isConsultant()
        || authenticated.isRestrictedAgencyAdmin()
        || authenticated.isAgencySuperAdmin()
        || authenticated.isSingleTenantAdmin()
        || authenticated.isTenantSuperAdmin()
        || authenticated.isPlatformAdmin()
        || authenticated.hasTenantLevelAdminRole();
  }
}
