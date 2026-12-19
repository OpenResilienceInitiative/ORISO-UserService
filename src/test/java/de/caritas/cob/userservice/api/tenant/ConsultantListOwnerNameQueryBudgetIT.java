package de.caritas.cob.userservice.api.tenant;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForUserDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.mapping.UserDtoMapper;
import de.caritas.cob.userservice.api.facade.userdata.ConsultantDataFacade;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.in.AccountManaging;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantMobileTokenRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.sessionappointment.AbsenceAppointmentCancellation;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * PR #1960: naming the owners of a list costs one statement, whatever the number of rows and
 * whichever Träger they belong to. No per-row lookup and no second, wider lookup for the misses. A
 * JPA slice starts no schedulers, so the statement count is this test's own.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = Replace.NONE)
@TestPropertySource(properties = {"spring.profiles.active=testing", "multitenancy.enabled=true"})
@Import(TenantFixtures.class)
@WithTenant(ConsultantListOwnerNameQueryBudgetIT.OWN)
class ConsultantListOwnerNameQueryBudgetIT {

  static final long OWN = 1L;
  private static final long FOREIGN = 2L;
  private static final int ROWS = 12;

  @Autowired private TenantFixtures fixtures;
  @Autowired private ConsultantRepository consultantRepository;
  @Autowired private ConsultantMobileTokenRepository consultantMobileTokenRepository;
  @Autowired private ChatRepository chatRepository;
  @Autowired private GroupChatParticipantRepository groupChatParticipantRepository;
  @Autowired private EntityManager entityManager;
  @MockitoBean private TenantResolverService tenantResolverService;

  private final AccountManaging accountManager = Mockito.mock(AccountManaging.class);
  private ConsultantDataFacade facade;
  private List<Consultant> owners;

  @BeforeEach
  void seedOwners() {
    facade =
        new ConsultantDataFacade(
            new ConsultantService(consultantRepository, consultantMobileTokenRepository),
            accountManager,
            Mockito.mock(UserDtoMapper.class),
            new MembersOnlyChatAccess(chatRepository, groupChatParticipantRepository),
            Mockito.mock(AbsenceAppointmentCancellation.class));
    owners =
        IntStream.range(0, ROWS)
            .mapToObj(i -> named(fixtures.consultant(foreign(i) ? FOREIGN : OWN), "Owner " + i))
            .toList();
    entityManager.flush();
    entityManager.clear();
  }

  @Test
  void theCounsellorListNamesItsOwnersWithOneStatement() {
    var rows =
        owners.stream()
            .map(
                owner ->
                    new ConsultantSessionResponseDTO()
                        .consultant(
                            new SessionConsultantForConsultantDTO()
                                .id(owner.getId())
                                .username(owner.getUsername())))
            .toList();

    assertThat(statementsOf(() -> facade.addConsultantDisplayNameToSessionList(rows))).isEqualTo(1);

    for (int i = 0; i < ROWS; i++) {
      assertThat(rows.get(i).getConsultant().getDisplayName())
          .isEqualTo(foreign(i) ? null : "Owner " + i);
    }
    Mockito.verifyNoInteractions(accountManager);
  }

  @Test
  void theAskerListNamesItsOwnersWithOneStatement() {
    var owners =
        this.owners.stream()
            .map(
                owner -> {
                  var dto = new SessionConsultantForUserDTO();
                  dto.setConsultantId(owner.getId());
                  dto.setUsername(owner.getUsername());
                  return dto;
                })
            .toList();
    var response =
        new UserSessionListResponseDTO()
            .sessions(
                owners.stream()
                    .map(owner -> new UserSessionResponseDTO().consultant(owner))
                    .toList());

    assertThat(statementsOf(() -> facade.addConsultantDisplayNameToSessionList(response)))
        .isEqualTo(1);

    for (int i = 0; i < ROWS; i++) {
      assertThat(owners.get(i).getDisplayName()).isEqualTo(foreign(i) ? null : "Owner " + i);
    }
    Mockito.verifyNoInteractions(accountManager);
  }

  private static boolean foreign(int i) {
    return i % 3 == 0;
  }

  private Consultant named(Consultant consultant, String displayName) {
    return Tenants.acrossAll(
        (Supplier<Consultant>)
            () -> {
              var stored = consultantRepository.findById(consultant.getId()).orElseThrow();
              stored.setDisplayName(displayName);
              return consultantRepository.save(stored);
            });
  }

  private long statementsOf(Runnable work) {
    Statistics statistics =
        entityManager.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
    statistics.setStatisticsEnabled(true);
    statistics.clear();
    try {
      work.run();
      assertThat(statistics.getEntityLoadCount()).isZero();
      return statistics.getPrepareStatementCount();
    } finally {
      statistics.setStatisticsEnabled(false);
    }
  }
}
