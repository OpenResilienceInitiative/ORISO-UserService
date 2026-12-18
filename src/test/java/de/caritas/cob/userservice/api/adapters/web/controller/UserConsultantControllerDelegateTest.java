package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyAdminResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantAdminResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSearchResultDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.LanguageResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.mapping.ConsultantDtoMapper;
import de.caritas.cob.userservice.api.admin.facade.AdminUserFacade;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.in.AccountManaging;
import de.caritas.cob.userservice.api.port.out.SearchFilter;
import de.caritas.cob.userservice.api.service.ConsultantAgencyService;
import de.caritas.cob.userservice.api.service.ConsultantService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

@ExtendWith(MockitoExtension.class)
class UserConsultantControllerDelegateTest {

  private static final long AGENCY_ID = 42L;
  private static final long OTHER_AGENCY_ID = 43L;
  private static final String CALLER_ID = "caller-consultant-id";
  private static final String ADMIN_ID = "admin-id";
  private static final UUID CONSULTANT_ID = UUID.fromString("65c1095e-b977-493a-a34f-064b729d1d6c");

  @Mock private AuthenticatedUser authenticatedUser;
  @Mock private ConsultantAgencyService consultantAgencyService;
  @Mock private AccountManaging accountManager;
  @Mock private ConsultantDtoMapper consultantDtoMapper;
  @Mock private ConsultantService consultantService;
  @Mock private AdminUserFacade adminUserFacade;

  @InjectMocks private UserConsultantControllerDelegate delegate;

  @Test
  void getLanguagesShouldReturnMappedLanguages() {
    var languageCodes = Set.of("de", "en");
    var languageResponse = new LanguageResponseDTO();
    when(consultantAgencyService.getLanguageCodesOfAgency(AGENCY_ID)).thenReturn(languageCodes);
    when(consultantDtoMapper.languageResponseDtoOf(languageCodes)).thenReturn(languageResponse);

    var response = delegate.getLanguages(AGENCY_ID);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).isSameAs(languageResponse);
  }

  @Test
  void getConsultantsShouldReturnOkWhenConsultantsExist() {
    var consultants = List.of(new ConsultantResponseDTO());
    givenCallerIsAssignedTo(AGENCY_ID);
    when(consultantAgencyService.getConsultantsOfAgency(AGENCY_ID)).thenReturn(consultants);

    var response = delegate.getConsultants(AGENCY_ID);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).isSameAs(consultants);
  }

  @Test
  void getConsultantsShouldReturnNoContentWhenConsultantsAreMissing() {
    givenCallerIsAssignedTo(AGENCY_ID);
    when(consultantAgencyService.getConsultantsOfAgency(AGENCY_ID)).thenReturn(List.of());

    var response = delegate.getConsultants(AGENCY_ID);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
  }

  @Test
  void getConsultantsRejectsAnAgencyTheCallerIsNotAssignedTo() {
    // #1107: VIEW_AGENCY_CONSULTANTS says the caller may read *an* agency roster, not which one.
    // Every consultant carries it, so before this check one query parameter enumerated any agency.
    when(authenticatedUser.getUserId()).thenReturn(CALLER_ID);
    when(consultantAgencyService.isConsultantAssignedToAgency(CALLER_ID, OTHER_AGENCY_ID))
        .thenReturn(false);

    assertThatThrownBy(() -> delegate.getConsultants(OTHER_AGENCY_ID))
        .isInstanceOf(ForbiddenException.class);
  }

  @Test
  void getConsultantsDoesNotQueryTheRosterItRejects() {
    // The roster must not be read at all, so a rejection cannot leak through a log, a metric or a
    // later refactor that starts returning what was already fetched.
    when(authenticatedUser.getUserId()).thenReturn(CALLER_ID);
    when(consultantAgencyService.isConsultantAssignedToAgency(CALLER_ID, OTHER_AGENCY_ID))
        .thenReturn(false);

    assertThatThrownBy(() -> delegate.getConsultants(OTHER_AGENCY_ID))
        .isInstanceOf(ForbiddenException.class);

    verify(consultantAgencyService, never()).getConsultantsOfAgency(any());
  }

  @Test
  void getConsultantsLogsADeniedRosterRequestExactlyOnceAndWithoutAStackTrace() {
    // The endpoint invites enumeration, so a refusal must not cost two warnings — one here plus
    // ForbiddenException's default stack-trace logger — nor print a trace for what is an expected
    // authorization outcome.
    when(authenticatedUser.getUserId()).thenReturn(CALLER_ID);
    when(consultantAgencyService.isConsultantAssignedToAgency(CALLER_ID, OTHER_AGENCY_ID))
        .thenReturn(false);

    // Root, not LogService: "exactly once" has to mean once in total, so that re-adding a
    // delegate-side log.warn next to the exception fails here rather than slipping through.
    var logger = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      var denial =
          catchThrowableOfType(
              ForbiddenException.class, () -> delegate.getConsultants(OTHER_AGENCY_ID));
      // The handler is what logs; do what ApiResponseEntityExceptionHandler#handleForbidden does.
      denial.executeLogging();
    } finally {
      logger.detachAppender(appender);
    }

    assertThat(appender.list).hasSize(1);
    assertThat(appender.list.get(0).getFormattedMessage())
        .contains(CALLER_ID, String.valueOf(OTHER_AGENCY_ID))
        .doesNotContain("\tat ", ForbiddenException.class.getName());
  }

  @Test
  void getConsultantsServesEveryAgencyTheCallerBelongsTo() {
    // Multi-agency consultants are normal; membership is per agency, not one home agency.
    var first = List.of(new ConsultantResponseDTO().consultantId("in-agency-42"));
    var second = List.of(new ConsultantResponseDTO().consultantId("in-agency-43"));
    when(authenticatedUser.getUserId()).thenReturn(CALLER_ID);
    when(consultantAgencyService.isConsultantAssignedToAgency(CALLER_ID, AGENCY_ID))
        .thenReturn(true);
    when(consultantAgencyService.isConsultantAssignedToAgency(CALLER_ID, OTHER_AGENCY_ID))
        .thenReturn(true);
    when(consultantAgencyService.getConsultantsOfAgency(AGENCY_ID)).thenReturn(first);
    when(consultantAgencyService.getConsultantsOfAgency(OTHER_AGENCY_ID)).thenReturn(second);

    assertThat(delegate.getConsultants(AGENCY_ID).getBody()).isSameAs(first);
    assertThat(delegate.getConsultants(OTHER_AGENCY_ID).getBody()).isSameAs(second);
  }

  private void givenCallerIsAssignedTo(long agencyId) {
    when(authenticatedUser.getUserId()).thenReturn(CALLER_ID);
    when(consultantAgencyService.isConsultantAssignedToAgency(CALLER_ID, agencyId))
        .thenReturn(true);
  }

  @Test
  void getTenantConsultantsUsesTheAuthenticatedTenantBoundary() {
    var consultant = new Consultant();
    consultant.setId("consultant-1");
    consultant.setFirstName("Ada");
    consultant.setLastName("Lovelace");
    consultant.setUsername("ada");
    consultant.setDisplayName("Ada L.");
    when(authenticatedUser.getTenantId()).thenReturn(7L);
    when(consultantService.findActiveConsultantsForTenant(7L)).thenReturn(List.of(consultant));

    var response = delegate.getTenantConsultants();

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.getConsultantId()).isEqualTo("consultant-1");
              assertThat(item.getDisplayName()).isEqualTo("Ada L.");
            });
  }

  @Test
  void getTenantConsultantsPrefersTheInternalDisplayName() {
    var consultant = new Consultant();
    consultant.setId("consultant-1");
    consultant.setFirstName("Ada");
    consultant.setLastName("Lovelace");
    consultant.setUsername("ada");
    consultant.setDisplayName("Ada L.");
    consultant.setInternalDisplayName("Ada Lovelace (Standort Nord)");
    when(authenticatedUser.getTenantId()).thenReturn(7L);
    when(consultantService.findActiveConsultantsForTenant(7L)).thenReturn(List.of(consultant));

    var response = delegate.getTenantConsultants();

    // The tenant team list is an internal surface (#996): internal name first,
    // public display name as fallback.
    assertThat(response.getBody())
        .singleElement()
        .satisfies(
            item -> assertThat(item.getDisplayName()).isEqualTo("Ada Lovelace (Standort Nord)"));
  }

  @Test
  void searchConsultantsShouldFilterAgenciesForRestrictedAdmin() {
    var resultMap = Map.<String, Object>of("consultants", List.of(), "totalElements", 1);
    var searchResult =
        new ConsultantSearchResultDTO()
            .embedded(
                List.of(
                    new ConsultantAdminResponseDTO()
                        .embedded(
                            new ConsultantDTO()
                                .agencies(
                                    List.of(
                                        new AgencyAdminResponseDTO().id(1L),
                                        new AgencyAdminResponseDTO().id(2L))))));
    when(authenticatedUser.hasRestrictedAgencyPriviliges()).thenReturn(true);
    when(authenticatedUser.getUserId()).thenReturn(ADMIN_ID);
    when(adminUserFacade.findAdminUserAgencyIds(ADMIN_ID)).thenReturn(List.of(1L));
    when(consultantDtoMapper.mappedFieldOf("LASTNAME")).thenReturn("lastName");
    when(accountManager.findConsultantsByInfix(
            "person@example.org", true, List.of(1L), SearchFilter.NONE, 0, 20, "lastName", true))
        .thenReturn(resultMap);
    when(consultantDtoMapper.consultantSearchResultOf(
            resultMap, "person@example.org", 1, 20, "LASTNAME", "asc", SearchFilter.NONE))
        .thenReturn(searchResult);

    var response =
        delegate.searchConsultants(
            "person@example.org", 1, 20, "LASTNAME", "asc", SearchFilter.NONE);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).isSameAs(searchResult);
    assertThat(searchResult.getEmbedded().get(0).getEmbedded().getAgencies())
        .extracting(AgencyAdminResponseDTO::getId)
        .containsExactly(1L);
  }

  @Test
  void searchConsultants_nonRestrictedAdmin_noAgencyFilteringApplied() {
    // Non-restricted admins see all agencies attached to each consultant result.
    var resultMap = Map.<String, Object>of("consultants", List.of(), "totalElements", 1);
    var searchResult =
        new ConsultantSearchResultDTO()
            .embedded(
                List.of(
                    new ConsultantAdminResponseDTO()
                        .embedded(
                            new ConsultantDTO()
                                .agencies(
                                    List.of(
                                        new AgencyAdminResponseDTO().id(1L),
                                        new AgencyAdminResponseDTO().id(2L))))));
    when(authenticatedUser.hasRestrictedAgencyPriviliges()).thenReturn(false);
    when(consultantDtoMapper.mappedFieldOf("LASTNAME")).thenReturn("lastName");
    when(accountManager.findConsultantsByInfix(
            "smith", false, List.of(), SearchFilter.NONE, 0, 20, "lastName", true))
        .thenReturn(resultMap);
    when(consultantDtoMapper.consultantSearchResultOf(
            resultMap, "smith", 1, 20, "LASTNAME", "asc", SearchFilter.NONE))
        .thenReturn(searchResult);

    var response = delegate.searchConsultants("smith", 1, 20, "LASTNAME", "asc", SearchFilter.NONE);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(searchResult.getEmbedded().get(0).getEmbedded().getAgencies())
        .extracting(AgencyAdminResponseDTO::getId)
        .containsExactly(1L, 2L);
    verifyNoInteractions(adminUserFacade);
  }

  @Test
  void searchConsultants_nonEmailQuery_preservesBoundText() {
    // The controller receives already-decoded request parameters.
    var resultMap = Map.<String, Object>of("consultants", List.of(), "totalElements", 0);
    var searchResult = new ConsultantSearchResultDTO();
    when(authenticatedUser.hasRestrictedAgencyPriviliges()).thenReturn(false);
    when(consultantDtoMapper.mappedFieldOf("FIRSTNAME")).thenReturn("firstName");
    when(accountManager.findConsultantsByInfix(
            "Müller", false, List.of(), SearchFilter.NONE, 0, 20, "firstName", true))
        .thenReturn(resultMap);
    when(consultantDtoMapper.consultantSearchResultOf(
            resultMap, "Müller", 1, 20, "FIRSTNAME", "asc", SearchFilter.NONE))
        .thenReturn(searchResult);

    var response =
        delegate.searchConsultants("Müller", 1, 20, "FIRSTNAME", "asc", SearchFilter.NONE);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    verify(accountManager)
        .findConsultantsByInfix(
            "Müller", false, List.of(), SearchFilter.NONE, 0, 20, "firstName", true);
  }

  @Test
  void searchConsultants_orderDesc_isAscendingFalsePassedToService() {
    // Descending sort order is forwarded as isAscending=false to the search service.
    var resultMap = Map.<String, Object>of("consultants", List.of(), "totalElements", 0);
    var searchResult = new ConsultantSearchResultDTO();
    when(authenticatedUser.hasRestrictedAgencyPriviliges()).thenReturn(false);
    when(consultantDtoMapper.mappedFieldOf("LASTNAME")).thenReturn("lastName");
    when(accountManager.findConsultantsByInfix(
            "smith", false, List.of(), SearchFilter.NONE, 0, 20, "lastName", false))
        .thenReturn(resultMap);
    when(consultantDtoMapper.consultantSearchResultOf(
            resultMap, "smith", 1, 20, "LASTNAME", "desc", SearchFilter.NONE))
        .thenReturn(searchResult);

    var response =
        delegate.searchConsultants("smith", 1, 20, "LASTNAME", "desc", SearchFilter.NONE);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    var isAscendingCaptor = ArgumentCaptor.forClass(Boolean.class);
    verify(accountManager)
        .findConsultantsByInfix(
            eq("smith"),
            eq(false),
            eq(List.of()),
            eq(SearchFilter.NONE),
            eq(0),
            eq(20),
            eq("lastName"),
            isAscendingCaptor.capture());
    assertThat(isAscendingCaptor.getValue()).isFalse();
  }

  @Test
  void getConsultantPublicDataShouldReturnMappedConsultant() {
    var consultant = new Consultant();
    var agencies = List.of(new AgencyDTO().id(AGENCY_ID));
    var consultantResponse = new ConsultantResponseDTO();
    when(consultantService.getConsultant(CONSULTANT_ID.toString()))
        .thenReturn(Optional.of(consultant));
    when(consultantAgencyService.getOnlineAgenciesOfConsultant(CONSULTANT_ID.toString()))
        .thenReturn(agencies);
    when(consultantDtoMapper.consultantResponseDtoOf(consultant, agencies, false))
        .thenReturn(consultantResponse);

    var response = delegate.getConsultantPublicData(CONSULTANT_ID);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).isSameAs(consultantResponse);
  }

  @Test
  void getConsultantPublicDataShouldThrowNotFoundWhenConsultantDoesNotExist() {
    when(consultantService.getConsultant(CONSULTANT_ID.toString())).thenReturn(Optional.empty());

    assertThatThrownBy(() -> delegate.getConsultantPublicData(CONSULTANT_ID))
        .isInstanceOf(NotFoundException.class);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"1,10001", "1,2147483647", "1073741825,4"})
  void oversizedConsultantSearchPagesAreClientErrors(int page, int size) {
    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException.class,
        () -> delegate.searchConsultants("term", page, size, "LASTNAME", "asc", SearchFilter.NONE));
  }
}
