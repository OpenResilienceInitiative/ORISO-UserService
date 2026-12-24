package de.caritas.cob.userservice.api.testConfig;

import com.google.common.collect.Maps;
import de.caritas.cob.userservice.api.adapters.keycloak.KeycloakAuthClient;
import de.caritas.cob.userservice.api.adapters.keycloak.KeycloakClient;
import de.caritas.cob.userservice.api.adapters.keycloak.KeycloakMapper;
import de.caritas.cob.userservice.api.adapters.keycloak.KeycloakService;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.admin.service.consultant.validation.UserAccountInputValidator;
import de.caritas.cob.userservice.api.config.auth.UserRole;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.port.out.IdentityDummyEmailUpdate;
import de.caritas.cob.userservice.api.port.out.IdentityLogin;
import de.caritas.cob.userservice.api.port.out.identity.CreatedIdentity;
import java.util.Arrays;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.RandomStringUtils;
import org.keycloak.admin.client.resource.UserResource;
import org.keycloak.representations.idm.UserRepresentation;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.web.client.RestTemplate;

@TestConfiguration
@Slf4j
public class KeycloakTestConfig {

  @Bean
  public KeycloakService keycloakService(
      RestTemplate restTemplate,
      AuthenticatedUser authenticatedUser,
      UserAccountInputValidator userAccountInputValidator,
      IdentityClientConfig identityClientConfig,
      KeycloakClient keycloakClient,
      KeycloakMapper keycloakMapper,
      UserHelper userHelper) {

    var keycloakAuthClient =
        new KeycloakAuthClient(
            restTemplate,
            authenticatedUser,
            identityClientConfig,
            new de.caritas.cob.userservice.api.adapters.keycloak.ServiceTokenRenewal());

    return new KeycloakService(
        authenticatedUser,
        userAccountInputValidator,
        identityClientConfig,
        keycloakClient,
        keycloakMapper,
        userHelper,
        keycloakAuthClient) {
      @Override
      public boolean changePassword(String userId, String password) {
        return super.changePassword(userId, password);
      }

      @Override
      public void changeLanguage(String userId, String locale) {
        UserResource userResource = keycloakClient.getUsersResource().get(userId);
        UserRepresentation user = getUserRepresentationAndCreateNewUserIfNotExist(userResource);
        super.changeLanguageForTheUser(locale, userResource, user);
      }

      private UserRepresentation getUserRepresentationAndCreateNewUserIfNotExist(
          UserResource userResource) {
        var user = userResource.toRepresentation();
        if (user == null) {
          user = new UserRepresentation();
          user.setAttributes(Maps.newHashMap());
        }
        return user;
      }

      @Override
      public IdentityLogin login(String userName, String password) {
        // Human password sign-in remains separate from backend service authentication.
        return new IdentityLogin("synthetic-human-token", 0, 0, "");
      }

      @Override
      public IdentityLogin loginService(String clientId, String clientSecret) {
        return new IdentityLogin("synthetic-service-token", 0, 0, "");
      }

      @Override
      public boolean logout(String refreshToken) {
        return true;
      }

      @Override
      public void updateCurrentUserEmail(String emailAddress) {
        log.debug("KeycloakService.updateCurrentUserEmail called");
      }

      @Override
      public void deleteCurrentUserEmail() {}

      @Override
      public void updateEmailByUsername(String username, String emailAddress) {}

      @Override
      public CreatedIdentity createUser(UserDTO user) {

        CreatedIdentity keycloakUserDTO = new CreatedIdentity();
        keycloakUserDTO.setUserId("keycloak-user-id " + RandomStringUtils.randomNumeric(5));
        return keycloakUserDTO;
      }

      @Override
      public boolean isUsernameAvailable(String username) {
        return true;
      }

      private boolean shouldGenerateNewUsername(UserDTO user) {
        return user.getUserGender() != null;
      }

      @Override
      public String updateDummyEmail(String userId, IdentityDummyEmailUpdate update) {
        var dummyMail = userId + "@dummy.du";
        return dummyMail;
      }

      @Override
      public void updateUserRole(String userId) {}

      @Override
      public void updateRole(String userId, UserRole role) {}

      @Override
      public void updateRole(String userId, String roleName) {}

      @Override
      public void removeRoleIfPresent(String userId, String roleName) {}

      @Override
      public void updatePassword(String userId, String password) {}

      @Override
      public void updateProfile(
          String userId, de.caritas.cob.userservice.api.port.out.IdentityProfileUpdate profile) {}

      @Override
      public void rollbackUser(String userId) {}

      @Override
      public void deleteUser(String userId) {}

      @Override
      public void deactivateUser(String userId) {}

      @Override
      public List<String> findAllByUserId(String userId) {
        // Preserves the previous `userHasRole -> true` behaviour of this shared double:
        // every role is reported, so role-gated integration paths stay open.
        return Arrays.stream(UserRole.values()).map(UserRole::getValue).toList();
      }
    };
  }
}
