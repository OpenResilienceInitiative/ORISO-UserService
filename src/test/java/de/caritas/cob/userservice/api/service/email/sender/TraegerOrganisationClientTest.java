package de.caritas.cob.userservice.api.service.email.sender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.config.apiclient.TenantAdminServiceApiControllerFactory;
import de.caritas.cob.userservice.api.config.auth.TechnicalUserConfig;
import de.caritas.cob.userservice.api.port.out.IdentityAuthentication;
import de.caritas.cob.userservice.api.port.out.IdentityClientConfig;
import de.caritas.cob.userservice.api.port.out.IdentityLogin;
import de.caritas.cob.userservice.api.service.httpheader.SecurityHeaderSupplier;
import de.caritas.cob.userservice.tenantadminservice.generated.ApiClient;
import de.caritas.cob.userservice.tenantadminservice.generated.web.TenantControllerApi;
import de.caritas.cob.userservice.tenantadminservice.generated.web.model.TenantDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

/**
 * A Träger's own organisation data: its legal name (else its display name), the address it entered
 * at onboarding (or a platform admin entered under Träger → Allgemein) and its contact e-mail and
 * phone. The address is not in the public tenant view, so the read goes through the admin view as
 * the technical user.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TraegerOrganisationClientTest {

  private static final long TRAEGER_ID = 84L;

  @Mock private SecurityHeaderSupplier securityHeaderSupplier;
  @Mock private IdentityAuthentication identityAuthentication;
  @Mock private IdentityClientConfig identityClientConfig;
  @Mock private TenantAdminServiceApiControllerFactory controllerFactory;
  @Mock private TenantControllerApi tenantControllerApi;
  @Mock private ApiClient apiClient;

  private TraegerOrganisationClient client;

  @BeforeEach
  void setUp() {
    TechnicalUserConfig technicalUser = new TechnicalUserConfig();
    technicalUser.setClientId("technical");
    technicalUser.setClientSecret("secret");
    when(identityClientConfig.getTechnicalUser()).thenReturn(technicalUser);
    when(identityAuthentication.loginService(anyString(), anyString()))
        .thenReturn(new IdentityLogin("token", 0, 0, null));
    when(securityHeaderSupplier.getKeycloakAndCsrfHttpHeaders(anyString()))
        .thenReturn(new HttpHeaders());
    when(controllerFactory.createControllerApi()).thenReturn(tenantControllerApi);
    when(tenantControllerApi.getApiClient()).thenReturn(apiClient);
    client =
        new TraegerOrganisationClient(
            securityHeaderSupplier,
            identityAuthentication,
            identityClientConfig,
            controllerFactory);
  }

  @Test
  void mapsNameAndAddress_andHasNoContactLine_When_theTraegerEnteredNoContact() {
    when(tenantControllerApi.getTenantById(TRAEGER_ID))
        .thenReturn(
            new TenantDTO().id(TRAEGER_ID).name("Träger Nord e.V.").address("Nordstraße 5, Kiel"));

    assertThat(client.fetch(TRAEGER_ID))
        .contains(new SenderOrganisation("Träger Nord e.V.", "Nordstraße 5, Kiel", null));
  }

  // --- Träger legal name and contact (Frank, 2026-09-23) ---

  @Test
  void namesTheTraegerByItsFullLegalName_When_itEnteredOne() {
    when(tenantControllerApi.getTenantById(TRAEGER_ID))
        .thenReturn(
            new TenantDTO()
                .id(TRAEGER_ID)
                .name("Caritas Nord")
                .legalName("Caritasverband für die Erzdiözese Nord e.V."));

    assertThat(client.fetch(TRAEGER_ID))
        .contains(
            new SenderOrganisation("Caritasverband für die Erzdiözese Nord e.V.", null, null));
  }

  // Tenant names and addresses are stored HTML-encoded; the mail escapes them itself.
  @Test
  void decodesTheStoredNameAndAddress() {
    when(tenantControllerApi.getTenantById(TRAEGER_ID))
        .thenReturn(
            new TenantDTO().id(TRAEGER_ID).name("Caritas &amp; Diakonie").address("Weg 1 &amp; 2"));

    assertThat(client.fetch(TRAEGER_ID))
        .contains(new SenderOrganisation("Caritas & Diakonie", "Weg 1 & 2", null));
  }

  // The legal name is plain text: a typed "&lt;" stays as typed.
  @Test
  void keepsThePlainTextLegalNameAsTyped() {
    when(tenantControllerApi.getTenantById(TRAEGER_ID))
        .thenReturn(new TenantDTO().id(TRAEGER_ID).name("Nord").legalName("A &lt; B e.V."));

    assertThat(client.fetch(TRAEGER_ID))
        .contains(new SenderOrganisation("A &lt; B e.V.", null, null));
  }

  @Test
  void fallsBackToTheTraegersDisplayName_When_theLegalNameIsOnlyControlCharacters() {
    when(tenantControllerApi.getTenantById(TRAEGER_ID))
        .thenReturn(new TenantDTO().id(TRAEGER_ID).name("Caritas Nord").legalName("\u202E\n"));

    assertThat(client.fetch(TRAEGER_ID))
        .contains(new SenderOrganisation("Caritas Nord", null, null));
  }

  @Test
  void fallsBackToTheDisplayName_When_theLegalNameIsBlank() {
    when(tenantControllerApi.getTenantById(TRAEGER_ID))
        .thenReturn(new TenantDTO().id(TRAEGER_ID).name("Caritas Nord").legalName("  "));

    assertThat(client.fetch(TRAEGER_ID))
        .contains(new SenderOrganisation("Caritas Nord", null, null));
  }

  @Test
  void buildsTheContactLineFromTheTraegersEmailAndPhone_likeThePlatformOwners() {
    when(tenantControllerApi.getTenantById(TRAEGER_ID))
        .thenReturn(
            new TenantDTO()
                .id(TRAEGER_ID)
                .name("Caritas Nord")
                .contactEmail("beratung@caritas-nord.example")
                .contactPhone("+49 431 123-0"));

    assertThat(client.fetch(TRAEGER_ID))
        .contains(
            new SenderOrganisation(
                "Caritas Nord", null, "beratung@caritas-nord.example · +49 431 123-0"));
  }

  @Test
  void buildsTheContactLineFromWhatIsThere_When_onlyThePhoneWasEntered() {
    when(tenantControllerApi.getTenantById(TRAEGER_ID))
        .thenReturn(
            new TenantDTO().id(TRAEGER_ID).name("Caritas Nord").contactPhone("+49 431 123-0"));

    assertThat(client.fetch(TRAEGER_ID))
        .contains(new SenderOrganisation("Caritas Nord", null, "+49 431 123-0"));
  }

  @Test
  void isEmpty_When_theTenantIsOnlyReserved() {
    when(tenantControllerApi.getTenantById(anyLong()))
        .thenThrow(
            HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null));

    assertThat(client.fetch(TRAEGER_ID)).isEmpty();
  }

  @Test
  void isEmpty_When_theTechnicalUserMayNotReadTenants() {
    when(tenantControllerApi.getTenantById(anyLong()))
        .thenThrow(
            HttpClientErrorException.create(HttpStatus.FORBIDDEN, "Forbidden", null, null, null));

    assertThat(client.fetch(TRAEGER_ID)).isEmpty();
  }

  @Test
  void neverLogsIn_forThePlatformTenantOrNoTenant() {
    assertThat(client.fetch(null)).isEmpty();
    assertThat(client.fetch(0L)).isEmpty();
    verifyNoInteractions(identityAuthentication);
  }

  // --- The controller an invitation's privacy notice names (ORISO-UserService#1029) ---

  @Test
  void legalEntityUsesOnlyTheLegalName_withTheTraegersOwnAddressAndContact() {
    when(tenantControllerApi.getTenantById(TRAEGER_ID))
        .thenReturn(
            new TenantDTO()
                .id(TRAEGER_ID)
                .name("Caritas Nord")
                .legalName("Caritasverband Nord e.V.")
                .address("Nordstraße 5, Kiel")
                .contactEmail("info@caritas-nord.example"));

    assertThat(client.legalEntity(TRAEGER_ID))
        .contains(
            new SenderOrganisation(
                "Caritasverband Nord e.V.", "Nordstraße 5, Kiel", "info@caritas-nord.example"));
  }

  /**
   * Without a legal name the notice names the Träger's own display name, read from the same answer.
   * It must never fall through to the merged footer organisation, which a failed footer lookup
   * fills with the platform operator, the Träger's processor and never its controller.
   */
  @Test
  void legalEntityNamesTheTraegersDisplayName_When_noLegalNameIsEntered() {
    when(tenantControllerApi.getTenantById(TRAEGER_ID))
        .thenReturn(new TenantDTO().id(TRAEGER_ID).name("Online-Beratung Nord").legalName(" "));

    assertThat(client.legalEntity(TRAEGER_ID))
        .contains(new SenderOrganisation("Online-Beratung Nord", null, null));
  }

  /** A Träger that has no name at all cannot be named: the invitation fails closed. */
  @Test
  void legalEntityFails_When_theTraegerHasNoNameAtAll() {
    when(tenantControllerApi.getTenantById(TRAEGER_ID))
        .thenReturn(new TenantDTO().id(TRAEGER_ID).name(" ").legalName(null));

    assertThatThrownBy(() -> client.legalEntity(TRAEGER_ID))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void legalEntityIsEmpty_forNoTenantOrThePlatformTenant() {
    assertThat(client.legalEntity(null)).isEmpty();
    assertThat(client.legalEntity(0L)).isEmpty();
    verifyNoInteractions(tenantControllerApi);
  }

  /**
   * The caller passes no id for a Träger that is only reserved, so a 404 here is a stale id, not a
   * Träger in the making: naming the operator instead would be wrong, so it fails.
   */
  @Test
  void legalEntityFails_When_theTraegerDoesNotExist() {
    when(tenantControllerApi.getTenantById(anyLong()))
        .thenThrow(
            HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null));

    assertThatThrownBy(() -> client.legalEntity(TRAEGER_ID))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void legalEntityFails_When_tenantServiceAnswersWithoutATenant() {
    when(tenantControllerApi.getTenantById(TRAEGER_ID)).thenReturn(null);

    assertThatThrownBy(() -> client.legalEntity(TRAEGER_ID))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void legalEntityFails_When_theTraegerCannotBeRead() {
    when(tenantControllerApi.getTenantById(anyLong()))
        .thenThrow(
            HttpClientErrorException.create(HttpStatus.FORBIDDEN, "Forbidden", null, null, null));

    assertThatThrownBy(() -> client.legalEntity(TRAEGER_ID))
        .isInstanceOf(IllegalStateException.class);
  }

  /**
   * The first admins of a new Träger are invited while its id is only reserved. For such an
   * invitation — and only for it — a missing tenant means "no Träger yet", not a stale id.
   */
  @Test
  void legalEntityIsEmpty_When_aPossiblyReservedTenantDoesNotExistYet() {
    when(tenantControllerApi.getTenantById(anyLong()))
        .thenThrow(
            HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null));

    assertThat(client.legalEntity(TRAEGER_ID, true)).isEmpty();
    assertThatThrownBy(() -> client.legalEntity(TRAEGER_ID, false))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void legalEntityNamesTheTraeger_When_aReservedTenantHasBeenCreatedSince() {
    when(tenantControllerApi.getTenantById(TRAEGER_ID))
        .thenReturn(new TenantDTO().id(TRAEGER_ID).name("Nord").legalName("Caritas Nord e.V."));

    assertThat(client.legalEntity(TRAEGER_ID, true))
        .contains(new SenderOrganisation("Caritas Nord e.V.", null, null));
  }
}
