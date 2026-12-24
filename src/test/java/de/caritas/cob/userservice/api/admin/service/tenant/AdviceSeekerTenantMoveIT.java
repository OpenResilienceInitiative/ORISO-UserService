package de.caritas.cob.userservice.api.admin.service.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.config.JpaAuditingConfiguration;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserAgency;
import de.caritas.cob.userservice.api.port.out.IdentityTenantUpdater;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserAgencyRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Which account survives the deletion of its Träger, with committed transactions (#3066). */
@DataJpaTest
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingConfiguration.class, AdviceSeekerTenantMove.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AdviceSeekerTenantMoveIT {

  private static final long DELETED = 990_201L;
  private static final long OTHER = 990_202L;
  private static final long NEWEST = 990_203L;
  private static final LocalDateTime LONG_AGO = LocalDateTime.of(2026, 1, 1, 10, 0);

  @Autowired private AdviceSeekerTenantMove move;
  @Autowired private UserRepository users;
  @Autowired private SessionRepository sessions;
  @Autowired private UserAgencyRepository memberships;
  @Autowired private JdbcTemplate jdbc;

  @MockitoBean private AgencyService agencies;
  @MockitoBean private IdentityTenantUpdater identity;
  @TestBean private Clock clock;

  static Clock clock() {
    return Clock.systemUTC();
  }

  private final List<String> createdUsers = new ArrayList<>();
  private final List<Long> createdSessions = new ArrayList<>();

  @AfterEach
  void cleanUp() {
    sessions.deleteAllById(createdSessions);
    memberships.deleteAll(memberships.findByUserUserIdIn(createdUsers));
    users.deleteAllById(createdUsers);
  }

  @Test
  void onlyTheConversationsOfTheDeletedTraegerGo_andTheAccountMovesToTheNewestOther() {
    var anna = adviceSeeker();
    var here = session(anna, DELETED, LONG_AGO.plusDays(9));
    var older = session(anna, OTHER, LONG_AGO);
    var newest = session(anna, NEWEST, LONG_AGO.plusDays(5));
    var ben = adviceSeeker();
    var bens = session(ben, DELETED, LONG_AGO);

    assertThat(move.moveAwayFrom(anna, DELETED)).isTrue();

    assertThat(tenantOf(anna)).isEqualTo(NEWEST);
    assertThat(users.findById(anna).orElseThrow().getDeleteDate()).isNull();
    assertThat(isMarked(here)).isTrue();
    assertThat(isMarked(older)).isFalse();
    assertThat(isMarked(newest)).isFalse();
    verify(identity).updateTenant(anna, NEWEST);
    // Somebody else at the same Träger is not touched.
    assertThat(isMarked(bens)).isFalse();
    assertThat(tenantOf(ben)).isEqualTo(DELETED);
  }

  @Test
  void anAccountNobodyElseCounselsIsLeftToTheDeletion() {
    var anna = adviceSeeker();
    var here = session(anna, DELETED, LONG_AGO);
    var gone = session(anna, OTHER, LONG_AGO);
    jdbc.update("UPDATE session SET delete_date = ? WHERE id = ?", LONG_AGO, gone);

    assertThat(move.moveAwayFrom(anna, DELETED)).isFalse();

    assertThat(tenantOf(anna)).isEqualTo(DELETED);
    assertThat(isMarked(here)).isFalse();
    verify(identity, never()).updateTenant(anyString(), anyLong());
  }

  @Test
  void belongingToACentreOfAnotherTraegerIsEnough() {
    var anna = adviceSeeker();
    var membership = new UserAgency();
    membership.setUser(users.findById(anna).orElseThrow());
    membership.setAgencyId(990_721L);
    memberships.save(membership);
    when(agencies.getAgenciesWithoutCaching(List.of(990_721L)))
        .thenReturn(List.of(new AgencyDTO().id(990_721L).tenantId(OTHER)));

    assertThat(move.moveAwayFrom(anna, DELETED)).isTrue();

    assertThat(tenantOf(anna)).isEqualTo(OTHER);
  }

  @Test
  void aConversationWithoutATraegerCountsForTraegerOne() {
    var anna = adviceSeeker();
    var legacy = session(anna, OTHER, LONG_AGO);
    jdbc.update("UPDATE session SET tenant_id = NULL WHERE id = ?", legacy);

    assertThat(move.moveAwayFrom(anna, DELETED)).isTrue();

    assertThat(tenantOf(anna)).isEqualTo(1L);
  }

  @Test
  void anAccountAnotherRunAlreadyMovedStays() {
    var anna = adviceSeeker();
    jdbc.update("UPDATE user SET tenant_id = ? WHERE user_id = ?", OTHER, anna);

    assertThat(move.moveAwayFrom(anna, DELETED)).isTrue();

    assertThat(tenantOf(anna)).isEqualTo(OTHER);
    verify(identity, never()).updateTenant(anyString(), anyLong());
  }

  @Test
  void nothingChangesWhenTheIdentityProviderRefuses() {
    var anna = adviceSeeker();
    var here = session(anna, DELETED, LONG_AGO);
    session(anna, OTHER, LONG_AGO);
    doThrow(new IllegalStateException("down")).when(identity).updateTenant(any(), any());

    assertThatThrownBy(() -> move.moveAwayFrom(anna, DELETED))
        .isInstanceOf(IllegalStateException.class);

    assertThat(tenantOf(anna)).isEqualTo(DELETED);
    assertThat(isMarked(here)).isFalse();
    var order = inOrder(identity);
    order.verify(identity).updateTenant(anna, OTHER);
    order.verify(identity).updateTenant(anna, DELETED);
  }

  private Long tenantOf(String userId) {
    return users.findById(userId).orElseThrow().getTenantId();
  }

  private boolean isMarked(Long sessionId) {
    return sessions.findById(sessionId).orElseThrow().getDeleteDate() != null;
  }

  private String adviceSeeker() {
    var id = UUID.randomUUID().toString();
    var user = new User();
    user.setUserId(id);
    user.setUsername("enc." + id);
    user.setEmail(id + "@example.org");
    user.setTenantId(DELETED);
    user.setEncourage2fa(false);
    user.setMagicLinkLoginEnabled(false);
    user.setLanguageCode(LanguageCode.de);
    users.save(user);
    createdUsers.add(id);
    return id;
  }

  private Long session(String userId, long tenantId, LocalDateTime created) {
    var session = new Session();
    session.setUser(users.findById(userId).orElseThrow());
    session.setPostcode("12345");
    session.setAgencyId(990_700L + tenantId % 10);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setTenantId(tenantId);
    session.setLanguageCode(LanguageCode.de);
    session.setIsConsultantDirectlySet(false);
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setCreateDate(created);
    session.setUpdateDate(created);
    var id = sessions.save(session).getId();
    // Auditing writes the current time on the first save.
    jdbc.update("UPDATE session SET create_date = ? WHERE id = ?", created, id);
    createdSessions.add(id);
    return id;
  }
}
