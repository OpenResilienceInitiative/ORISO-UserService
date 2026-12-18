package de.caritas.cob.userservice.api.service.support;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.model.Admin;
import java.util.Locale;
import java.util.UUID;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * The Matrix account a Support Admin joins a support room with (ADR-018 §2).
 *
 * <p>Its localpart is the admin's username: the same one a later consultant identity grant for that
 * admin provisions, so whatever this account is registered with can end up in advice-seeker rooms
 * (ORISO-UserService#1203). It is therefore registered under the name {@link
 * ConsultantDisplayNameResolver} decides for an account without a public display name, never the
 * admin's real name.
 */
@Component
@RequiredArgsConstructor
class SupportAdminMatrixAccount {

  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull MatrixConfig matrixConfig;
  private final @NonNull ConsultantDisplayNameResolver consultantDisplayNameResolver;

  /**
   * @param supportAdmin the admin opening the support room
   * @return the admin's Matrix user id, registered first when the homeserver has none
   * @throws de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException when
   *     the homeserver cannot say whether the account exists; nothing is registered on a guess
   */
  String ensure(Admin supportAdmin) throws Exception {
    var localpart = supportAdmin.getUsername().toLowerCase(Locale.ROOT);
    if (!matrixSynapseService.userExistsOrFail(localpart)) {
      // An Admin has no public display name, so the resolver answers with the decoded username,
      // which the Matrix ID already shows. The rule is not repeated here.
      var displayName =
          consultantDisplayNameResolver.resolveMatrixDisplayName(null, supportAdmin.getUsername());
      var response =
          matrixSynapseService.createUser(
              supportAdmin.getUsername(), UUID.randomUUID().toString(), displayName);
      if (response.getBody() != null && response.getBody().getUserId() != null) {
        return response.getBody().getUserId();
      }
    }
    return "@" + localpart + ":" + matrixConfig.getServerName();
  }
}
