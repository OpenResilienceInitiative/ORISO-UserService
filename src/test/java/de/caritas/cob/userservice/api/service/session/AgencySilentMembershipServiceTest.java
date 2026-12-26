package de.caritas.cob.userservice.api.service.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixInviteRateLimitedException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixInviteUserException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixJoinRateLimitedException;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRoomGateway;
import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * FE#811 / ADR-002 §1. A counsellor can only read an enquiry their own Matrix client syncs, and
 * {@code /sync} is empty for a non-member — so "the department are real members from room creation"
 * is the whole fix. These tests pin the membership contract: everyone joins, one broken counsellor
 * never costs the others their membership, and the advice seeker's enquiry never fails because of
 * it.
 */
@ExtendWith(MockitoExtension.class)
class AgencySilentMembershipServiceTest {

  private static final Long AGENCY_ID = 4711L;
  private static final String ROOM_ID = "!holding:example.org";
  private static final String AGENCY_TOKEN = "agency-access-token";

  @Mock private ConsultantRepository consultantRepository;
  @Mock private de.caritas.cob.userservice.api.port.out.UserRepository userRepository;
  @Mock private SessionRoomGateway sessionRoomGateway;
  @Mock private UserHelper userHelper;
  @Mock private UsernameTranscoder usernameTranscoder;
  // ADR-002 §2: provisioning must never register the counsellor's real name (see
  // ConsultantDisplayNameResolverTest for the invariant itself).
  @Mock private ConsultantDisplayNameResolver consultantDisplayNameResolver;

  @InjectMocks private AgencySilentMembershipService underTest;

  private Consultant consultantWithAccount(String id, String matrixUserId) {
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setUsername(id);
    consultant.setFirstName("First");
    consultant.setLastName("Last");
    consultant.setMatrixUserId(matrixUserId);
    return consultant;
  }

  @BeforeEach
  void setUp() {
    lenient().when(userHelper.getRandomPassword()).thenReturn("generated-password");
  }

  @Test
  @DisplayName("every active consultant of the agency is invited and joined into the room")
  void joinAgencyConsultants_joinsEveryConsultantOfTheAgency() throws Exception {
    var first = consultantWithAccount("c-1", "@c1:example.org");
    var second = consultantWithAccount("c-2", "@c2:example.org");
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(first, second));
    when(sessionRoomGateway.loginAsUser("@c1:example.org")).thenReturn("token-1");
    when(sessionRoomGateway.loginAsUser("@c2:example.org")).thenReturn("token-2");
    when(sessionRoomGateway.joinRoom(ROOM_ID, "token-1")).thenReturn(true);
    when(sessionRoomGateway.joinRoom(ROOM_ID, "token-2")).thenReturn(true);

    var joined = underTest.joinAgencyConsultants(AGENCY_ID, ROOM_ID, AGENCY_TOKEN);

    assertEquals(2, joined);
    verify(sessionRoomGateway).inviteUser(ROOM_ID, "@c1:example.org", AGENCY_TOKEN);
    verify(sessionRoomGateway).inviteUser(ROOM_ID, "@c2:example.org", AGENCY_TOKEN);
    verify(sessionRoomGateway).joinRoom(ROOM_ID, "token-1");
    verify(sessionRoomGateway).joinRoom(ROOM_ID, "token-2");
  }

  @Test
  @DisplayName("a consultant without a Matrix account gets one provisioned and persisted")
  void joinAgencyConsultants_provisionsMissingMatrixAccount() throws Exception {
    var fresh = consultantWithAccount("c-new", null);
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(fresh));
    when(usernameTranscoder.decodeUsername("c-new")).thenReturn("c-new");
    when(consultantDisplayNameResolver.resolveMatrixDisplayName(any(Consultant.class)))
        .thenReturn("pseudonym");
    when(sessionRoomGateway.createUser("c-new", "generated-password", "pseudonym"))
        .thenReturn("@c-new:example.org");
    when(sessionRoomGateway.loginAsUser("@c-new:example.org")).thenReturn("token-new");
    when(sessionRoomGateway.joinRoom(ROOM_ID, "token-new")).thenReturn(true);

    var joined = underTest.joinAgencyConsultants(AGENCY_ID, ROOM_ID, AGENCY_TOKEN);

    assertEquals(1, joined);
    assertEquals("@c-new:example.org", fresh.getMatrixUserId());
    verify(consultantRepository).save(fresh);
    verify(sessionRoomGateway).joinRoom(ROOM_ID, "token-new");
  }

  @Test
  @DisplayName("an already-registered Matrix account is resolved via login probe, not duplicated")
  void joinAgencyConsultants_resolvesExistingMatrixAccountAfterCreateRejection() throws Exception {
    var fresh = consultantWithAccount("c-known", null);
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(fresh));
    when(usernameTranscoder.decodeUsername("c-known")).thenReturn("c-known");
    when(sessionRoomGateway.createUser(eq("c-known"), anyString(), anyString()))
        .thenThrow(new MatrixCreateUserException("already exists"));
    when(sessionRoomGateway.userIdFor("c-known")).thenReturn("@c-known:example.org");
    when(sessionRoomGateway.isUsableAccount("@c-known:example.org")).thenReturn(true);
    when(sessionRoomGateway.loginAsUser("@c-known:example.org")).thenReturn("token-known");
    when(consultantDisplayNameResolver.resolveMatrixDisplayName(any(Consultant.class)))
        .thenReturn("pseudonym");
    when(sessionRoomGateway.updateUserDisplayName("@c-known:example.org", "pseudonym"))
        .thenReturn(true);
    when(sessionRoomGateway.joinRoom(ROOM_ID, "token-known")).thenReturn(true);

    var joined = underTest.joinAgencyConsultants(AGENCY_ID, ROOM_ID, AGENCY_TOKEN);

    assertEquals(1, joined);
    assertEquals("@c-known:example.org", fresh.getMatrixUserId());
    // ORISO-UserService#1203: renamed before it is attached, never under an earlier holder's name.
    verify(sessionRoomGateway).updateUserDisplayName("@c-known:example.org", "pseudonym");
  }

  @Test
  @DisplayName("an existing Matrix account whose name cannot be set is not adopted")
  void joinAgencyConsultants_doesNotAdoptAnAccountItCannotRename() throws Exception {
    var fresh = consultantWithAccount("c-known", null);
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(fresh));
    when(usernameTranscoder.decodeUsername("c-known")).thenReturn("c-known");
    when(consultantDisplayNameResolver.resolveMatrixDisplayName(any(Consultant.class)))
        .thenReturn("pseudonym");
    when(sessionRoomGateway.createUser(eq("c-known"), anyString(), anyString()))
        .thenThrow(new MatrixCreateUserException("already exists"));
    when(sessionRoomGateway.userIdFor("c-known")).thenReturn("@c-known:example.org");
    when(sessionRoomGateway.isUsableAccount("@c-known:example.org")).thenReturn(true);
    when(sessionRoomGateway.loginAsUser("@c-known:example.org")).thenReturn("token-known");
    when(sessionRoomGateway.updateUserDisplayName("@c-known:example.org", "pseudonym"))
        .thenReturn(false);

    var joined = underTest.joinAgencyConsultants(AGENCY_ID, ROOM_ID, AGENCY_TOKEN);

    assertEquals(0, joined);
    assertEquals(null, fresh.getMatrixUserId());
    verify(consultantRepository, never()).save(fresh);
  }

  @Test
  @DisplayName("an account that another counsellor holds is neither renamed nor adopted (#1203)")
  void joinAgencyConsultants_leavesAnAccountOfAnotherCounsellorAlone() throws Exception {
    var fresh = consultantWithAccount("c-known", null);
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(fresh));
    when(usernameTranscoder.decodeUsername("c-known")).thenReturn("c-known");
    when(consultantDisplayNameResolver.resolveMatrixDisplayName(any(Consultant.class)))
        .thenReturn("pseudonym");
    when(sessionRoomGateway.createUser(eq("c-known"), anyString(), anyString()))
        .thenThrow(new MatrixCreateUserException("already exists"));
    when(sessionRoomGateway.userIdFor("c-known")).thenReturn("@c-known:example.org");
    when(sessionRoomGateway.isUsableAccount("@c-known:example.org")).thenReturn(true);
    when(sessionRoomGateway.loginAsUser("@c-known:example.org")).thenReturn("token-known");
    when(consultantRepository.findByMatrixUserId("@c-known:example.org"))
        .thenReturn(List.of(consultantWithAccount("c-former", "@c-known:example.org")));

    var joined = underTest.joinAgencyConsultants(AGENCY_ID, ROOM_ID, AGENCY_TOKEN);

    assertEquals(0, joined);
    assertEquals(null, fresh.getMatrixUserId());
    verify(sessionRoomGateway, never()).updateUserDisplayName(anyString(), anyString());
  }

  @Test
  @DisplayName("an account that an advice seeker holds is neither renamed nor adopted (#1203)")
  void joinAgencyConsultants_leavesAnAccountOfAnAdviceSeekerAlone() throws Exception {
    var fresh = consultantWithAccount("c-known", null);
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(fresh));
    when(usernameTranscoder.decodeUsername("c-known")).thenReturn("c-known");
    when(consultantDisplayNameResolver.resolveMatrixDisplayName(any(Consultant.class)))
        .thenReturn("pseudonym");
    when(sessionRoomGateway.createUser(eq("c-known"), anyString(), anyString()))
        .thenThrow(new MatrixCreateUserException("already exists"));
    when(sessionRoomGateway.userIdFor("c-known")).thenReturn("@c-known:example.org");
    when(sessionRoomGateway.isUsableAccount("@c-known:example.org")).thenReturn(true);
    when(sessionRoomGateway.loginAsUser("@c-known:example.org")).thenReturn("token-known");
    // Only a lookup across every Träger finds the holder.
    when(userRepository.existsByMatrixUserId("@c-known:example.org"))
        .thenAnswer(
            lookup ->
                de.caritas.cob.userservice.api.tenant.TenantContext
                    .isTechnicalOrSuperAdminContext());

    var joined = underTest.joinAgencyConsultants(AGENCY_ID, ROOM_ID, AGENCY_TOKEN);

    assertEquals(0, joined);
    assertEquals(null, fresh.getMatrixUserId());
    verify(sessionRoomGateway, never()).updateUserDisplayName(anyString(), anyString());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  @DisplayName("an erased (or possibly erased) Matrix account is not bound through the login probe")
  void joinAgencyConsultants_doesNotBindAnErasedMatrixAccount(boolean confirmedErased)
      throws Exception {
    // Frank's decision (21 Dec 2026): an erased account is never handed to a new person.
    var fresh = consultantWithAccount("c-erased", null);
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(fresh));
    when(usernameTranscoder.decodeUsername("c-erased")).thenReturn("c-erased");
    when(sessionRoomGateway.createUser(eq("c-erased"), anyString(), any()))
        .thenThrow(
            confirmedErased
                ? new de.caritas.cob.userservice.api.exception.matrix.MatrixErasedAccountException(
                    "erased")
                : new de.caritas.cob.userservice.api.exception.matrix
                    .MatrixAccountNotReactivatedException("erased status unknown"));
    org.mockito.Mockito.lenient()
        .when(sessionRoomGateway.userIdFor("c-erased"))
        .thenReturn("@c-erased:example.org");
    org.mockito.Mockito.lenient()
        .when(sessionRoomGateway.loginAsUser("@c-erased:example.org"))
        .thenReturn("token-erased");
    // Even an account the usable-account check would let through: the refusal stops first.
    org.mockito.Mockito.lenient().when(sessionRoomGateway.isUsableAccount(any())).thenReturn(true);

    var joined = underTest.joinAgencyConsultants(AGENCY_ID, ROOM_ID, AGENCY_TOKEN);

    assertEquals(0, joined);
    assertNull(fresh.getMatrixUserId());
    verify(sessionRoomGateway, never()).isUsableAccount(any());
    verify(sessionRoomGateway, never()).loginAsUser("@c-erased:example.org");
    verify(consultantRepository, never()).save(fresh);
  }

  @Test
  @DisplayName("the login probe never binds a deactivated account, whatever made creation fail")
  void joinAgencyConsultants_doesNotProbeIntoADeactivatedAccount() throws Exception {
    // A timeout or 502 at registration says nothing about the account behind the localpart; the
    // admin login-as-user probe answers for a deactivated (maybe erased) account too.
    var fresh = consultantWithAccount("c-gone", null);
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(fresh));
    when(usernameTranscoder.decodeUsername("c-gone")).thenReturn("c-gone");
    when(sessionRoomGateway.createUser(eq("c-gone"), anyString(), any()))
        .thenThrow(new MatrixCreateUserException("Could not create user: 502"));
    when(sessionRoomGateway.userIdFor("c-gone")).thenReturn("@c-gone:example.org");
    when(sessionRoomGateway.isUsableAccount("@c-gone:example.org")).thenReturn(false);
    org.mockito.Mockito.lenient()
        .when(sessionRoomGateway.loginAsUser("@c-gone:example.org"))
        .thenReturn("token-gone");

    var joined = underTest.joinAgencyConsultants(AGENCY_ID, ROOM_ID, AGENCY_TOKEN);

    assertEquals(0, joined);
    assertNull(fresh.getMatrixUserId());
    verify(sessionRoomGateway, never()).loginAsUser("@c-gone:example.org");
  }

  @Test
  @DisplayName("an invite rejection (already invited) does not stop the join")
  void joinAgencyConsultants_ignoresInviteRejection() throws Exception {
    var consultant = consultantWithAccount("c-1", "@c1:example.org");
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(consultant));
    doThrow(new MatrixInviteUserException("already in room"))
        .when(sessionRoomGateway)
        .inviteUser(ROOM_ID, "@c1:example.org", AGENCY_TOKEN);
    when(sessionRoomGateway.loginAsUser("@c1:example.org")).thenReturn("token-1");
    when(sessionRoomGateway.joinRoom(ROOM_ID, "token-1")).thenReturn(true);

    assertEquals(1, underTest.joinAgencyConsultants(AGENCY_ID, ROOM_ID, AGENCY_TOKEN));
  }

  @Test
  @DisplayName("one unusable consultant does not cost the remaining consultants their membership")
  void joinAgencyConsultants_isBestEffortPerConsultant() throws Exception {
    var broken = consultantWithAccount("c-broken", "@broken:example.org");
    var healthy = consultantWithAccount("c-ok", "@ok:example.org");
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(broken, healthy));
    when(sessionRoomGateway.loginAsUser("@broken:example.org"))
        .thenThrow(new RuntimeException("synapse down for this user"));
    when(sessionRoomGateway.loginAsUser("@ok:example.org")).thenReturn("token-ok");
    when(sessionRoomGateway.joinRoom(ROOM_ID, "token-ok")).thenReturn(true);

    assertEquals(1, underTest.joinAgencyConsultants(AGENCY_ID, ROOM_ID, AGENCY_TOKEN));
    verify(sessionRoomGateway).joinRoom(ROOM_ID, "token-ok");
  }

  @Test
  @DisplayName("a consultant whose Matrix account cannot be provisioned is skipped, not joined")
  void joinAgencyConsultants_skipsConsultantWithoutResolvableAccount() throws Exception {
    var fresh = consultantWithAccount("c-new", null);
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(fresh));
    when(usernameTranscoder.decodeUsername("c-new")).thenReturn("c-new");
    when(sessionRoomGateway.createUser(eq("c-new"), anyString(), anyString())).thenReturn(null);

    assertEquals(0, underTest.joinAgencyConsultants(AGENCY_ID, ROOM_ID, AGENCY_TOKEN));
    verify(consultantRepository, never()).save(any());
    verify(sessionRoomGateway, never()).joinRoom(anyString(), anyString());
  }

  @Test
  @DisplayName("missing agency, room or agency token short-circuits without touching Matrix")
  void joinAgencyConsultants_shortCircuitsOnMissingInput() {
    assertEquals(0, underTest.joinAgencyConsultants(null, ROOM_ID, AGENCY_TOKEN));
    assertEquals(0, underTest.joinAgencyConsultants(AGENCY_ID, "", AGENCY_TOKEN));
    assertEquals(0, underTest.joinAgencyConsultants(AGENCY_ID, ROOM_ID, ""));

    verifyNoInteractions(sessionRoomGateway);
    verifyNoInteractions(consultantRepository);
  }

  @Test
  @DisplayName(
      "the in-request pass stops at the first rate-limited invite and defers everyone left, unwaited")
  void joinAgencyConsultantsWithoutWaiting_defersTheRestOnFirstRateLimit() throws Exception {
    var consultants =
        IntStream.range(0, 64)
            .mapToObj(i -> consultantWithAccount("c" + i, "@c" + i + ":example.org"))
            .toList();
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(consultants);
    // Synapse's per-room burst: ten invites pass, the eleventh is refused with a retry delay.
    doThrow(new MatrixInviteRateLimitedException("limited", 3_300L))
        .when(sessionRoomGateway)
        .inviteUserOnce(ROOM_ID, "@c10:example.org", AGENCY_TOKEN);
    lenient().when(sessionRoomGateway.loginAsUser(anyString())).thenReturn("consultant-token");
    lenient().when(sessionRoomGateway.joinRoomOnce(ROOM_ID, "consultant-token")).thenReturn(true);

    var fanOut =
        underTest.joinAgencyConsultantsWithoutWaiting(
            AGENCY_ID, ROOM_ID, AGENCY_TOKEN, Duration.ofSeconds(10));

    assertEquals(10, fanOut.joined());
    assertEquals(54, fanOut.deferred().size());
    assertEquals("c10", fanOut.deferred().get(0).getId());
    assertEquals(3_300L, fanOut.retryAfterMs());
    assertEquals(10, fanOut.contacts().size());
    assertEquals("c9", fanOut.contacts().getLast().consultantId());
    // Eleven invite attempts, not 64 — and never the retrying invite that sleeps on the request.
    verify(sessionRoomGateway, org.mockito.Mockito.times(11))
        .inviteUserOnce(eq(ROOM_ID), anyString(), eq(AGENCY_TOKEN));
    verify(sessionRoomGateway, never()).inviteUser(anyString(), anyString(), anyString());
  }

  @Test
  @DisplayName("FE#2710: the room's owner is not invited into their own direct room again")
  void joinAgencyConsultantsWithoutWaiting_skipsCounsellorsAlreadyInTheRoom() throws Exception {
    var owner = consultantWithAccount("owner", "@owner:example.org");
    var colleague = consultantWithAccount("colleague", "@colleague:example.org");
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(owner, colleague));
    when(sessionRoomGateway.loginAsUser("@colleague:example.org")).thenReturn("colleague-token");
    when(sessionRoomGateway.joinRoomOnce(ROOM_ID, "colleague-token")).thenReturn(true);

    var fanOut =
        underTest.joinAgencyConsultantsWithoutWaiting(
            AGENCY_ID, ROOM_ID, AGENCY_TOKEN, Duration.ofSeconds(10), java.util.Set.of("owner"));

    assertEquals(1, fanOut.joined());
    assertEquals(List.of(), fanOut.deferred());
    verify(sessionRoomGateway).inviteUserOnce(ROOM_ID, "@colleague:example.org", AGENCY_TOKEN);
    verify(sessionRoomGateway, never())
        .inviteUserOnce(eq(ROOM_ID), eq("@owner:example.org"), anyString());
  }

  @Test
  @DisplayName("an exhausted in-request budget defers the remaining consultants")
  void joinAgencyConsultantsWithoutWaiting_defersEveryoneWhenBudgetIsSpent() {
    var consultants =
        List.of(
            consultantWithAccount("a", "@a:example.org"),
            consultantWithAccount("b", "@b:example.org"));
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(consultants);

    var fanOut =
        underTest.joinAgencyConsultantsWithoutWaiting(
            AGENCY_ID, ROOM_ID, AGENCY_TOKEN, Duration.ZERO);

    assertEquals(0, fanOut.joined());
    assertEquals(consultants, fanOut.deferred());
    assertEquals(0L, fanOut.retryAfterMs());
    assertEquals(List.of(), fanOut.contacts());
    verifyNoInteractions(sessionRoomGateway);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void ambiguousMembershipStillCarriesTheContactForReconciliation(boolean inviteFailed)
      throws Exception {
    var consultant = consultantWithAccount("a", "@a:example.org");
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(consultant));
    if (inviteFailed) {
      doThrow(new MatrixInviteUserException("indeterminate invite"))
          .when(sessionRoomGateway)
          .inviteUserOnce(ROOM_ID, "@a:example.org", AGENCY_TOKEN);
    }
    when(sessionRoomGateway.loginAsUser("@a:example.org")).thenReturn("consultant-token");
    when(sessionRoomGateway.joinRoomOnce(ROOM_ID, "consultant-token")).thenReturn(false);

    var fanOut =
        underTest.joinAgencyConsultantsWithoutWaiting(
            AGENCY_ID, ROOM_ID, AGENCY_TOKEN, Duration.ofSeconds(10));

    assertEquals(0, fanOut.joined());
    assertEquals(List.of(consultant), fanOut.deferred());
    assertEquals(
        List.of(new AgencySilentMembershipService.InitialRoomContact("a", "@a:example.org")),
        fanOut.contacts());
  }

  @Test
  @DisplayName("a rate-limited invite is reported with the server's delay instead of a 403 join")
  void tryJoinConsultantIntoRoom_reportsRateLimit() throws Exception {
    var consultant = consultantWithAccount("a", "@a:example.org");
    doThrow(new MatrixInviteRateLimitedException("limited", 1_234L))
        .when(sessionRoomGateway)
        .inviteUserOnce(ROOM_ID, "@a:example.org", AGENCY_TOKEN);

    var attempt = underTest.tryJoinConsultantIntoRoom(consultant, ROOM_ID, AGENCY_TOKEN);

    assertEquals(false, attempt.joined());
    assertEquals(true, attempt.rateLimited());
    assertEquals(1_234L, attempt.retryAfterMs());
    verify(sessionRoomGateway, never()).joinRoomOnce(anyString(), anyString());
    // A refused invite changed nothing, so the membership is not asked for again.
    verify(sessionRoomGateway, never()).isJoinedMember(anyString(), anyString());
  }

  @Test
  void aRateLimitedJoinRetainsTheContactAndTheServerDelay() throws Exception {
    var consultant = consultantWithAccount("a", "@a:example.org");
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(consultant));
    when(sessionRoomGateway.loginAsUser("@a:example.org")).thenReturn("consultant-token");
    when(sessionRoomGateway.joinRoomOnce(ROOM_ID, "consultant-token"))
        .thenThrow(new MatrixJoinRateLimitedException("limited", 4_000L));

    var fanOut =
        underTest.joinAgencyConsultantsWithoutWaiting(
            AGENCY_ID, ROOM_ID, AGENCY_TOKEN, Duration.ofSeconds(10));

    assertEquals(List.of(consultant), fanOut.deferred());
    assertEquals(4_000L, fanOut.retryAfterMs());
    assertEquals(
        List.of(new AgencySilentMembershipService.InitialRoomContact("a", "@a:example.org")),
        fanOut.contacts());
  }

  @Test
  @DisplayName(
      "an invite refused again after the pause defers the counsellor with the new delay, uncontacted")
  void beforeRequester_aRetriedInviteRefusedAgainDefersWithTheServerDelay() throws Exception {
    var first = consultantWithAccount("a", "@a:example.org");
    var second = consultantWithAccount("b", "@b:example.org");
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(first, second));
    doThrow(
            new MatrixInviteRateLimitedException("limited", 1_000L),
            new MatrixInviteRateLimitedException("limited", 2_500L))
        .when(sessionRoomGateway)
        .inviteUserOnce(ROOM_ID, "@a:example.org", AGENCY_TOKEN);
    var pause = org.mockito.Mockito.mock(MatrixRateLimitPause.class);
    when(pause.pause(1_000L)).thenReturn(true);

    var fanOut =
        underTest.joinAgencyConsultantsBeforeRequester(
            AGENCY_ID, ROOM_ID, AGENCY_TOKEN, Duration.ofSeconds(10), pause);

    verify(pause).pause(1_000L);
    verify(sessionRoomGateway, org.mockito.Mockito.times(2))
        .inviteUserOnce(ROOM_ID, "@a:example.org", AGENCY_TOKEN);
    verify(sessionRoomGateway, never()).inviteUserOnce(ROOM_ID, "@b:example.org", AGENCY_TOKEN);
    verify(sessionRoomGateway, never()).joinRoomOnce(anyString(), anyString());
    assertEquals(0, fanOut.joined());
    assertEquals(List.of(first, second), fanOut.deferred());
    assertEquals(2_500L, fanOut.retryAfterMs());
    assertEquals(List.of(), fanOut.contacts());
  }

  @Test
  @DisplayName("an interrupted pause sends no second invite and defers with the server delay")
  void beforeRequester_anInterruptedPauseDefersWithoutASecondInvite() throws Exception {
    var first = consultantWithAccount("a", "@a:example.org");
    var second = consultantWithAccount("b", "@b:example.org");
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(first, second));
    doThrow(new MatrixInviteRateLimitedException("limited", 1_000L))
        .when(sessionRoomGateway)
        .inviteUserOnce(ROOM_ID, "@a:example.org", AGENCY_TOKEN);
    var pause = org.mockito.Mockito.mock(MatrixRateLimitPause.class);
    when(pause.pause(1_000L)).thenReturn(false);

    var fanOut =
        underTest.joinAgencyConsultantsBeforeRequester(
            AGENCY_ID, ROOM_ID, AGENCY_TOKEN, Duration.ofSeconds(10), pause);

    verify(sessionRoomGateway, org.mockito.Mockito.times(1))
        .inviteUserOnce(eq(ROOM_ID), anyString(), eq(AGENCY_TOKEN));
    verify(sessionRoomGateway, never()).joinRoomOnce(anyString(), anyString());
    assertEquals(0, fanOut.joined());
    assertEquals(List.of(first, second), fanOut.deferred());
    assertEquals(1_000L, fanOut.retryAfterMs());
    assertEquals(List.of(), fanOut.contacts());
  }

  @Test
  @DisplayName("after a throttled join the retry joins without inviting a second time")
  void beforeRequester_retriesOnlyTheJoinAfterAThrottledJoin() throws Exception {
    var first = consultantWithAccount("a", "@a:example.org");
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(first));
    when(sessionRoomGateway.loginAsUser("@a:example.org")).thenReturn("consultant-token");
    // The invite reaches Synapse; the join is throttled once and succeeds after the pause.
    when(sessionRoomGateway.joinRoomOnce(ROOM_ID, "consultant-token"))
        .thenThrow(new MatrixJoinRateLimitedException("limited", 1_000L))
        .thenReturn(true);
    var pause = org.mockito.Mockito.mock(MatrixRateLimitPause.class);
    when(pause.pause(1_000L)).thenReturn(true);

    var fanOut =
        underTest.joinAgencyConsultantsBeforeRequester(
            AGENCY_ID, ROOM_ID, AGENCY_TOKEN, Duration.ofSeconds(10), pause);

    verify(pause).pause(1_000L);
    verify(sessionRoomGateway, org.mockito.Mockito.times(1))
        .inviteUserOnce(ROOM_ID, "@a:example.org", AGENCY_TOKEN);
    verify(sessionRoomGateway, org.mockito.Mockito.times(2))
        .joinRoomOnce(ROOM_ID, "consultant-token");
    assertEquals(1, fanOut.joined());
    assertEquals(List.of(), fanOut.deferred());
    assertEquals(
        List.of(new AgencySilentMembershipService.InitialRoomContact("a", "@a:example.org")),
        fanOut.contacts());
  }

  @Test
  @DisplayName("a contact from the first invite survives a join that stays throttled")
  void beforeRequester_keepsTheContactWhenTheJoinStaysThrottled() throws Exception {
    var first = consultantWithAccount("a", "@a:example.org");
    var second = consultantWithAccount("b", "@b:example.org");
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(first, second));
    when(sessionRoomGateway.loginAsUser("@a:example.org")).thenReturn("consultant-token");
    when(sessionRoomGateway.joinRoomOnce(ROOM_ID, "consultant-token"))
        .thenThrow(
            new MatrixJoinRateLimitedException("limited", 1_000L),
            new MatrixJoinRateLimitedException("limited", 2_500L));
    var pause = org.mockito.Mockito.mock(MatrixRateLimitPause.class);
    when(pause.pause(1_000L)).thenReturn(true);

    var fanOut =
        underTest.joinAgencyConsultantsBeforeRequester(
            AGENCY_ID, ROOM_ID, AGENCY_TOKEN, Duration.ofSeconds(10), pause);

    verify(sessionRoomGateway, org.mockito.Mockito.times(1))
        .inviteUserOnce(ROOM_ID, "@a:example.org", AGENCY_TOKEN);
    verify(sessionRoomGateway, never()).inviteUserOnce(ROOM_ID, "@b:example.org", AGENCY_TOKEN);
    assertEquals(0, fanOut.joined());
    assertEquals(List.of(first, second), fanOut.deferred());
    assertEquals(2_500L, fanOut.retryAfterMs());
    assertEquals(
        List.of(new AgencySilentMembershipService.InitialRoomContact("a", "@a:example.org")),
        fanOut.contacts());
  }
}
