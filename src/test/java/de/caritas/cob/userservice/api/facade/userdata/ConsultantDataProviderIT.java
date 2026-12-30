package de.caritas.cob.userservice.api.facade.userdata;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.UserServiceApplication;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.manager.consultingtype.ConsultingTypeManager;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Language;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.consultingtypeservice.generated.web.model.ExtendedConsultingTypeResponseDTO;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.jeasy.random.EasyRandom;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(classes = UserServiceApplication.class)
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
public class ConsultantDataProviderIT {

  private final EasyRandom easyRandom = new EasyRandom();

  @Autowired private ConsultantDataProvider underTest;

  @MockitoBean private AgencyService agencyService;

  @MockitoBean
  @SuppressWarnings("unused")
  private AuthenticatedUser authenticatedUser;

  @MockitoBean private ConsultingTypeManager consultingTypeManager;

  @Test
  public void
      retrieveData_Should_returnDataWithHasArchiveTrue_When_ConsultantHasRegisteredSessions() {
    var consultant = giveRandomConsultant();
    consultant.setId("94c3e0b1-0677-4fd2-a7ea-56a71aefd0e8");
    consultant.setTeamConsultant(false);
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(List.of(new AgencyDTO().consultingType(1)));
    when(consultingTypeManager.getConsultingTypeSettings(anyInt()))
        .thenReturn(new ExtendedConsultingTypeResponseDTO().isAnonymousConversationAllowed(false));

    var result = underTest.retrieveData(consultant);

    assertTrue(result.isHasArchive());
  }

  @Test
  public void
      retrieveData_Should_returnDataWithHasArchiveFalse_When_NonTeamConsultantHasNoRegisteredSessions() {
    var consultant = giveRandomConsultant();

    consultant.setId("42c3x532-0677-4fd2-a7ea-56a71aefd088");
    consultant.setTeamConsultant(false);
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(List.of(new AgencyDTO().consultingType(1)));
    when(consultingTypeManager.getConsultingTypeSettings(anyInt()))
        .thenReturn(new ExtendedConsultingTypeResponseDTO().isAnonymousConversationAllowed(false));

    var result = underTest.retrieveData(consultant);

    assertFalse(result.isHasArchive());
  }

  @Test
  public void teamConsultantWithoutRegisteredSessionsStillHasArchive() {
    var consultant = giveRandomConsultant();
    consultant.setId("team-without-registered-sessions");
    consultant.setTeamConsultant(true);
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(List.of(new AgencyDTO().consultingType(1)));
    when(consultingTypeManager.getConsultingTypeSettings(anyInt()))
        .thenReturn(new ExtendedConsultingTypeResponseDTO().isAnonymousConversationAllowed(false));
    assertTrue(underTest.retrieveData(consultant).isHasArchive());
  }

  @Test
  public void retrieveDataShouldMapMultipleConsultantLanguages() {
    Consultant consultant = giveRandomConsultant();

    var languages =
        consultant.getLanguages().stream()
            .map(Language::getLanguageCode)
            .map(LanguageCode::name)
            .collect(Collectors.toSet());

    var result = underTest.retrieveData(consultant);

    assertEquals(languages, result.getLanguages());
  }

  @Test
  public void retrieveDataShouldMapDefaultConsultantLanguages() {
    Consultant consultant = giveRandomConsultant();

    consultant.setLanguages(Set.of());

    var result = underTest.retrieveData(consultant);

    assertEquals(Set.of("de"), result.getLanguages());
  }

  @NotNull
  private Consultant giveRandomConsultant() {
    var consultant = easyRandom.nextObject(Consultant.class);
    consultant.setNotificationsSettings("");
    return consultant;
  }
}
