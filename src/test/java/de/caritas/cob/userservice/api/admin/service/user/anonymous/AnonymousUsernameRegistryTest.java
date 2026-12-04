package de.caritas.cob.userservice.api.admin.service.user.anonymous;

import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.conversation.service.user.anonymous.AnonymousUsernameRegistry;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.port.out.IdentityUsernameAvailability;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.GeneratedPseudonyms;
import de.caritas.cob.userservice.api.service.user.UserService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantData;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * Anonymous guests get an animal User-ID from the one global identity catalog, never a counter name
 * such as {@code anon_7} (ORISO-Frontend#2346). The namespace is global: a name is free only when
 * the database (across tenants), Keycloak and Matrix all agree.
 */
@MockitoSettings(strictness = Strictness.LENIENT)
class AnonymousUsernameRegistryTest {

  private static final String CHOSEN = "katze_sam_4821";

  @Mock private UserService userService;
  @Mock private ConsultantService consultantService;
  @Mock private IdentityUsernameAvailability identityUsernameAvailability;
  @Mock private MatrixSynapseService matrixSynapseService;

  private final UsernameTranscoder transcoder = new UsernameTranscoder();
  private AnonymousUsernameRegistry registry;

  @BeforeEach
  void setUp() {
    registry =
        new AnonymousUsernameRegistry(
            userService,
            consultantService,
            identityUsernameAvailability,
            matrixSynapseService,
            new GeneratedPseudonyms());
    when(identityUsernameAvailability.isUsernameAvailable(anyString())).thenReturn(true);
    when(userService.findUserByUsername(any())).thenReturn(Optional.empty());
    when(consultantService.getConsultantByUsername(any())).thenReturn(Optional.empty());
  }

  @AfterEach
  void clearTenantContext() {
    TenantContext.clear();
  }

  @Test
  void claimChosenUsername_Should_CheckAcrossTenants_AndRestoreTheCallersTenantData() {
    var callers = new TenantData(null, "synthetic");
    TenantContext.setCurrentTenantData(callers);
    var lookedUpIn = new AtomicReference<Long>();
    when(userService.findUserByUsername(any()))
        .thenAnswer(
            call -> {
              lookedUpIn.set(TenantContext.getCurrentTenant());
              return Optional.empty();
            });

    registry.claimChosenUsername(CHOSEN);

    assertThat(lookedUpIn.get()).isEqualTo(TenantContext.TECHNICAL_TENANT_ID);
    assertThat(TenantContext.getCurrentTenantData()).isSameAs(callers);
  }

  @Test
  void claimChosenUsername_Should_ReportACollision_When_AConsultantOwnsTheHandle() {
    when(consultantService.getConsultantByUsername(CHOSEN)).thenReturn(Optional.of(CONSULTANT));

    assertThatThrownBy(() -> registry.claimChosenUsername(CHOSEN))
        .isInstanceOf(ConflictException.class);
  }

  @Test
  void claimChosenUsername_Should_ReportACollision_When_TheHandleIsOrphanedInMatrix() {
    when(matrixSynapseService.userExists(transcoder.encodeUsername(CHOSEN))).thenReturn(true);

    assertThatThrownBy(() -> registry.claimChosenUsername(CHOSEN))
        .isInstanceOf(ConflictException.class);
  }

  @Test
  void registry_Should_OfferNoServerRoll() {
    // ADR-041: only the Frontend rolls guest names; the server only validates and claims them.
    assertThat(AnonymousUsernameRegistry.class.getDeclaredMethods())
        .extracting(java.lang.reflect.Method::getName)
        .doesNotContain("generateUniqueUsername");
  }

  @Test
  void claimChosenUsername_Should_KeepTheHandleTheGuestRolled() {
    var username = transcoder.decodeUsername(registry.claimChosenUsername(CHOSEN));

    assertThat(username).isEqualTo(CHOSEN).doesNotStartWith("anon_");
  }

  @Test
  void claimChosenUsername_Should_RefuseANameTheGeneratorCannotProduce() {
    // Anonymity rests on the dice: a typed name such as a real name must never become the login.
    for (var typed : new String[] {"max_mustermann", "anon_7", "katze_sam_12", "Katze_Sam_4821"}) {
      assertThatThrownBy(() -> registry.claimChosenUsername(typed))
          .as(typed)
          .isInstanceOf(BadRequestException.class);
    }
  }

  @Test
  void claimChosenUsername_Should_ReportACollision_So_TheGuestCanRollAgain() {
    when(identityUsernameAvailability.isUsernameAvailable(CHOSEN)).thenReturn(false);

    assertThatThrownBy(() -> registry.claimChosenUsername(CHOSEN))
        .isInstanceOf(ConflictException.class);
  }

  @Test
  void claimChosenUsername_Should_ReportACollision_When_TheHandleLivesInAnotherTenant() {
    TenantContext.setCurrentTenant(83L);
    when(userService.findUserByUsername(any()))
        .thenAnswer(
            call ->
                TenantContext.isTechnicalOrSuperAdminContext() && CHOSEN.equals(call.getArgument(0))
                    ? Optional.of(USER)
                    : Optional.empty());

    assertThatThrownBy(() -> registry.claimChosenUsername(CHOSEN))
        .isInstanceOf(ConflictException.class);
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(83L);
  }

  @Test
  void removeRegistryIdByUsername_Should_AcceptAnyName_WithoutFailingTheDeletionWorkflow() {
    registry.removeRegistryIdByUsername(transcoder.encodeUsername(CHOSEN));
    registry.removeRegistryIdByUsername(transcoder.encodeUsername("anon_12"));
    registry.removeRegistryIdByUsername(null);
  }
}
