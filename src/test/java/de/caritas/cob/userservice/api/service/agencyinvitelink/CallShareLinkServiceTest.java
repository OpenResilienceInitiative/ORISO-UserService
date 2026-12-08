package de.caritas.cob.userservice.api.service.agencyinvitelink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.model.AgencyInviteLink;
import de.caritas.cob.userservice.api.model.ChatAgency;
import de.caritas.cob.userservice.api.model.DirectInvitationMember;
import de.caritas.cob.userservice.api.model.GroupChatJoinRequest;
import de.caritas.cob.userservice.api.model.GuestAccountMode;
import de.caritas.cob.userservice.api.model.MatrixCallBinding;
import de.caritas.cob.userservice.api.model.MatrixCallDevice;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.TemporaryAccountSnapshot;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.AgencyInviteLinkRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.DirectInvitationMemberRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.matrix.MatrixCallGuestService;
import de.caritas.cob.userservice.api.service.matrix.MatrixCallGuestService.Admission;
import de.caritas.cob.userservice.api.service.matrix.MatrixCallGuestService.CounsellorCall;
import de.caritas.cob.userservice.api.service.matrix.MatrixCallGuestService.Outcome;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.web.server.ResponseStatusException;

/** ORISO-UserService#1487: the share link of one running call. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CallShareLinkServiceTest {

  private static final long TENANT = 7L;
  private static final String COUNSELLOR = "counsellor-1";
  private static final String SOURCE = "!source:example";
  private static final String CALL_ID = "call-1";
  private static final String MEDIA = "!media:example";

  @Mock private AgencyInviteLinkRepository links;
  @Mock private MatrixCallBindingRepository bindings;
  @Mock private MatrixCallGuestService callGuests;
  @Mock private SessionRepository sessions;
  @Mock private DirectCallKnockService knocks;
  @Mock private DirectInvitePolicy directInvitePolicy;
  @Mock private TemporaryAccountPolicy temporaryAccountPolicy;

  @org.mockito.Spy
  private GuestAccountModePolicy guestAccountModes =
      new PlatformGuestAccountModePolicy(
          (tenant, agency, medium) -> temporaryAccountPolicy.allows(tenant, agency, medium));

  @Mock private TenantService tenantService;
  @Mock private de.caritas.cob.userservice.api.port.out.UserRepository users;

  @Mock private ChatAgencyRepository chatAgencies;

  @Mock private DirectInvitationMemberRepository invitationMembers;

  @Mock private de.caritas.cob.userservice.api.service.matrix.GroupCallCreatorAgency creatorAgency;

  @InjectMocks private CallShareLinkService service;
  private MatrixCallBinding binding;
  private Session session;
  private User guest;

  @BeforeEach
  void setUp() {
    org.mockito.Mockito.lenient().when(callGuests.grantsGuestAuthority(any())).thenReturn(true);
    useBinding(runningCall(500L, null, MEDIA));
    session = new Session();
    session.setAgencyId(99L);
    session.setConsultingTypeId(1);
    session.setMainTopicId(11L);
    when(sessions.findById(500L)).thenReturn(Optional.of(session));
    when(directInvitePolicy.allows(eq(TENANT), any(), any())).thenReturn(true);
    when(temporaryAccountPolicy.allows(eq(TENANT), any(), any())).thenReturn(true);
    when(links.save(any())).thenAnswer(call -> call.getArgument(0));
    guest = new User();
    guest.setUserId("guest-1");
    guest.setTenantId(TENANT);
    guest.setMatrixUserId("@guest:example");
  }

  private void useBinding(MatrixCallBinding replacement) {
    binding = replacement;
    when(bindings.findById(binding.getId())).thenReturn(Optional.of(binding));
    when(callGuests.counsellorCall(TENANT, COUNSELLOR, SOURCE, CALL_ID))
        .thenReturn(new CounsellorCall(Outcome.ADMITTED, binding, "@c:example", List.of()));
  }

  @Test
  void groupShareChecksEveryAssociatedAgencyPermission() {
    useBinding(runningCall(null, 600L, MEDIA));
    when(chatAgencies.findByChat_Id(600L))
        .thenReturn(
            List.of(
                ChatAgency.builder().agencyId(99L).build(),
                ChatAgency.builder().agencyId(101L).build()));
    when(directInvitePolicy.allows(TENANT, 101L, InviteLinkChatType.VIDEO)).thenReturn(false);

    assertThatThrownBy(() -> service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, true, true))
        .isInstanceOf(ForbiddenException.class);
  }

  @Test
  void groupWithoutRegistrationContextCannotOfferTemporaryAccounts() {
    useBinding(runningCall(null, 600L, MEDIA));

    var share = service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, true, true);

    assertThat(share.temporaryAccountAllowed()).isFalse();
    assertThat(share.temporaryAccount()).isFalse();
  }

  // --- #1662: a group call's link registers under the call creator's Beratungsstelle ---

  @Test
  void groupCallLinkCarriesTheCallCreatorsAgencyAndItsConsultingType() {
    useBinding(runningCall(null, 600L, MEDIA));
    when(creatorAgency.of(binding)).thenReturn(Optional.of(99L));
    when(creatorAgency.consultingTypeOf(99L)).thenReturn(Optional.of(3));

    var share = service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, true, true);

    assertThat(share.link().getAgencyId()).isEqualTo(99L);
    assertThat(share.link().getConsultingTypeId()).isEqualTo(3);
    // A group has no main topic of its own; the registration names none.
    assertThat(share.link().getTopicId()).isNull();
    assertThat(share.temporaryAccountAllowed()).isTrue();
    assertThat(share.temporaryAccount()).isTrue();
    assertThat(share.allowedGuestAccountModes()).contains(GuestAccountMode.GUEST_CHOOSES);
  }

  @Test
  void groupCallLinkStillNeedsEveryAgencyOfTheGroupToAllowDirectInvites() {
    useBinding(runningCall(null, 600L, MEDIA));
    when(creatorAgency.of(binding)).thenReturn(Optional.of(99L));
    when(creatorAgency.consultingTypeOf(99L)).thenReturn(Optional.of(3));
    when(chatAgencies.findByChat_Id(600L))
        .thenReturn(
            List.of(
                ChatAgency.builder().agencyId(99L).build(),
                ChatAgency.builder().agencyId(101L).build()));
    when(directInvitePolicy.allows(TENANT, 101L, InviteLinkChatType.VIDEO)).thenReturn(false);

    assertThatThrownBy(() -> service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, true, true))
        .isInstanceOf(ForbiddenException.class);
  }

  @Test
  void groupCallLinkEndsOnceTheCreatorNoLongerStandsForItsAgency() {
    useBinding(runningCall(null, 600L, MEDIA));
    when(creatorAgency.of(binding)).thenReturn(Optional.of(99L));
    var link = link(true, true);
    assertThat(catchThrowable(() -> service.requireUsable(link))).isNull();

    when(creatorAgency.of(binding)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.requireUsable(link))
        .isInstanceOf(CallShareLinkEndedException.class);
  }

  @Test
  void aGroupCallLinkIsNotCreatedWhileTheAgencyLookupFailsAndIsCompleteOnceItRecovers() {
    useBinding(runningCall(null, 600L, MEDIA));
    when(creatorAgency.of(binding)).thenReturn(Optional.of(99L));
    when(creatorAgency.consultingTypeOf(99L))
        .thenThrow(
            new de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException(
                "down"))
        .thenReturn(Optional.of(3));

    assertThatThrownBy(() -> service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, true, true))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException
                .class);
    verify(links, never()).save(any());

    var share = service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, true, true);

    assertThat(share.link().getConsultingTypeId()).isEqualTo(3);
    assertThat(share.temporaryAccountAllowed()).isTrue();
  }

  @Test
  void groupCallWhoseAgencyHasNoKnownConsultingTypeOnlyTakesExistingAccounts() {
    useBinding(runningCall(null, 600L, MEDIA));
    when(creatorAgency.of(binding)).thenReturn(Optional.of(99L));
    when(creatorAgency.consultingTypeOf(99L)).thenReturn(Optional.empty());

    var share = service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, true, true);

    assertThat(share.temporaryAccountAllowed()).isFalse();
    assertThat(share.guestAccountMode()).isEqualTo(GuestAccountMode.PERMANENT);
  }

  @Test
  void callInSourceRoomCannotBeSharedWithGuests() {
    useBinding(runningCall(500L, null, SOURCE));

    assertThatThrownBy(() -> service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, true, true))
        .isInstanceOf(CallShareLinkEndedException.class);
    assertThatThrownBy(() -> service.requireUsable(link(true, true)))
        .isInstanceOf(CallShareLinkEndedException.class);
  }

  @Test
  void requireUsable_Should_Return410_When_TheCallCarriesNoGuestAuthority() {
    // CodeRabbit 4585785793: a 1:1 session call placed by anybody but its assigned, active
    // counsellor rings, but its link is not usable.
    when(callGuests.grantsGuestAuthority(binding)).thenReturn(false);

    assertThatThrownBy(() -> service.requireUsable(link(true, true)))
        .isInstanceOf(CallShareLinkEndedException.class);
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "knock = {0}")
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void join_Should_Return410_AndNeitherKnockNorSeat_When_TheCallCarriesNoGuestAuthority(
      boolean knock) {
    joinable(knock);
    when(callGuests.grantsGuestAuthority(binding)).thenReturn(false);

    assertThatThrownBy(() -> service.join("token-5", guest))
        .isInstanceOf(CallShareLinkEndedException.class);
    verify(knocks, never()).knockOnCallLink(any(), any(), anyString());
    verify(callGuests, never()).admitAs(any(), any(), any(), any(), any());
  }

  @Test
  void create_Should_OpenALinkForTheRunningCall_WithBothSettingsOnByDefault() {
    when(links.findByCallBindingId(binding.getId())).thenReturn(Optional.empty());

    var view = service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, null, null);

    assertThat(view.created()).isTrue();
    assertThat(view.temporaryAccount()).isTrue();
    assertThat(view.temporaryAccountAllowed()).isTrue();
    var link = view.link();
    assertThat(link.getLinkKind()).isEqualTo("CALL");
    assertThat(link.getChatType()).isEqualTo("VIDEO");
    assertThat(link.isKnock()).isTrue();
    assertThat(link.getCallBindingId()).isEqualTo(binding.getId());
    assertThat(link.getTenantId()).isEqualTo(TENANT);
    // Kept for the entry room's consent and registration (finding 2 on hold, #1487).
    assertThat(link.getAgencyId()).isEqualTo(99L);
    assertThat(link.getConsultingTypeId()).isEqualTo(1);
    assertThat(link.getTopicId()).isEqualTo(11L);
    assertThat(link.getConsultantId()).isEqualTo(COUNSELLOR);
    assertThat(link.getStatus()).isEqualTo("ACTIVE");
    assertThat(link.getExpiresAt()).isAfter(LocalDateTime.now());
    // 24 random bytes, URL-safe: unguessable.
    assertThat(link.getToken()).hasSize(32).matches("[A-Za-z0-9_-]+");
  }

  @Test
  void create_Should_ReturnTheExistingLinkOfTheCall_WithoutChangingIt() {
    var existing = link(false, false);
    when(links.findByCallBindingId(binding.getId())).thenReturn(Optional.of(existing));

    var view = service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, true, true);

    assertThat(view.created()).isFalse();
    assertThat(view.link()).isSameAs(existing);
    assertThat(existing.isKnock()).isFalse();
    verify(links, never()).save(any());
  }

  @Test
  void create_Should_NeverOfferTemporaryAccounts_When_PlatformOrTraegerForbidsThem() {
    when(links.findByCallBindingId(binding.getId())).thenReturn(Optional.empty());
    when(temporaryAccountPolicy.allows(eq(TENANT), any(), any())).thenReturn(false);

    var view = service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, null, true);

    assertThat(view.link().isTemporaryAccount()).isFalse();
    assertThat(view.temporaryAccount()).isFalse();
    assertThat(view.temporaryAccountAllowed()).isFalse();
  }

  /*
   * #1662 (Frank, 17 Nov): a group call started by a plain member or an advice seeker has no
   * binding and never gets a link. The app must tell that from "no link yet" so it can stop asking
   * after a bounded number of tries instead of every 10 s for the whole call.
   */
  @Test
  void current_Should_NameTheMissingCall_When_TheCallHasNoBindingForThisCounsellor() {
    when(callGuests.counsellorCall(TENANT, "stranger", SOURCE, CALL_ID))
        .thenReturn(new CounsellorCall(Outcome.NOT_FOUND, null, null, null));

    var refusal = catchThrowable(() -> service.current(TENANT, "stranger", SOURCE, CALL_ID));

    assertThat(refusal).isInstanceOf(CustomValidationHttpStatusException.class);
    var custom = (CustomValidationHttpStatusException) refusal;
    assertThat(custom.getHttpStatus()).isEqualTo(org.springframework.http.HttpStatus.NOT_FOUND);
    assertThat(custom.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo("CALL_SHARE_LINK_NO_CALL");
  }

  @Test
  void create_Should_Return404_When_TheCounsellorIsNotInTheCall() {
    when(callGuests.counsellorCall(TENANT, "stranger", SOURCE, CALL_ID))
        .thenReturn(new CounsellorCall(Outcome.NOT_FOUND, null, null, null));

    assertThatThrownBy(() -> service.create(TENANT, "stranger", SOURCE, CALL_ID, null, null))
        .isInstanceOf(NotFoundException.class);
    verify(links, never()).save(any());
  }

  @Test
  void create_Should_Return502_When_MatrixCannotTellWhoIsInTheCall() {
    when(callGuests.counsellorCall(TENANT, COUNSELLOR, SOURCE, CALL_ID))
        .thenReturn(new CounsellorCall(Outcome.MATRIX_UNAVAILABLE, null, null, null));

    assertThatThrownBy(() -> service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, null, null))
        .isInstanceOf(ResponseStatusException.class)
        .hasMessageContaining("502");
  }

  @Test
  void create_Should_Return403_When_DirectInvitationsAreNotAllowedForTheMedium() {
    when(links.findByCallBindingId(binding.getId())).thenReturn(Optional.empty());
    when(directInvitePolicy.allows(TENANT, 99L, InviteLinkChatType.VIDEO)).thenReturn(false);

    assertThatThrownBy(() -> service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, null, null))
        .isInstanceOf(ForbiddenException.class);
  }

  /** A link the call already has is not handed out again once the permission is withdrawn. */
  @Test
  void create_Should_Return403_ForAnExistingLink_When_TheMediumWasSwitchedOff() {
    joinable(false);
    when(directInvitePolicy.allows(TENANT, 99L, InviteLinkChatType.VIDEO)).thenReturn(false);

    assertThatThrownBy(() -> service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, null, null))
        .isInstanceOf(ForbiddenException.class);
  }

  @Test
  void requireDirectInviteAllowed_Should_Return410_WhileTheMediumIsSwitchedOff() {
    var link = joinable(false);
    when(directInvitePolicy.allows(TENANT, 99L, InviteLinkChatType.VIDEO)).thenReturn(false);

    assertThatThrownBy(() -> service.requireDirectInviteAllowed(link))
        .isInstanceOf(DirectLinkInactiveException.class);
  }

  @Test
  void withdrawingDirectInvitesAlsoDisablesThePreviouslySharedLink() {
    var link = link(true, true);
    when(links.findByCallBindingId(binding.getId())).thenReturn(Optional.of(link));
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link));
    when(directInvitePolicy.allows(TENANT, 99L, InviteLinkChatType.VIDEO)).thenReturn(false);

    assertThatThrownBy(() -> service.requireDirectInviteAllowed(link))
        .isInstanceOf(DirectLinkInactiveException.class);
    assertThatThrownBy(() -> service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, null, null))
        .isInstanceOf(ForbiddenException.class);
    assertThatThrownBy(() -> service.current(TENANT, COUNSELLOR, SOURCE, CALL_ID))
        .isInstanceOf(ForbiddenException.class);
    assertThatThrownBy(() -> service.update(TENANT, COUNSELLOR, 5L, false, null))
        .isInstanceOf(ForbiddenException.class);
  }

  @Test
  void temporaryGuestCannotJoinViaAnotherLink() {
    joinable(true);
    guest.setTemporaryAccountSnapshot(
        de.caritas.cob.userservice.api.model.TemporaryAccountSnapshot.builder()
            .inviteLinkId(55L)
            .build());

    assertThatThrownBy(() -> service.join("token-5", guest)).isInstanceOf(ForbiddenException.class);
    verify(knocks, never()).knockOnCallLink(any(), any(), anyString());
  }

  // --- Dev, 4 Dec 2026: a temporary account opens another link of its own conversation's call ---

  @Test
  void join_Should_Signal409_When_ATemporaryAccountOwnsTheCallsConversationAndOpensAnotherLink() {
    joinable(false);
    temporaryAccountOf(55L);
    session.setUser(guest);
    when(callGuests.admitAs(TENANT, COUNSELLOR, SOURCE, CALL_ID, "guest-1"))
        .thenReturn(new Admission(Outcome.ALREADY_PARTICIPANT, null, null, null));

    assertThatThrownBy(() -> service.join("token-5", guest))
        .isInstanceOf(CallShareLinkService.AlreadyInConversationException.class)
        .hasFieldOrPropertyWithValue("sessionId", 500L);
  }

  @Test
  void join_Should_NameTheConversation_When_AnAdmittedMemberComesBackAfterTheKnock() {
    joinable(true);
    temporaryAccountOf(55L);
    session.setUser(guest);
    when(knocks.callLinkAdmission(5L, guest))
        .thenReturn(Optional.of(knock(GroupChatJoinRequest.Status.ADMITTED)));
    when(callGuests.admitAs(TENANT, COUNSELLOR, SOURCE, CALL_ID, "guest-1"))
        .thenReturn(new Admission(Outcome.ALREADY_PARTICIPANT, null, null, null));

    assertThatThrownBy(() -> service.join("token-5", guest))
        .isInstanceOf(CallShareLinkService.AlreadyInConversationException.class)
        .hasFieldOrPropertyWithValue("sessionId", 500L);
    verify(knocks, never()).knockOnCallLink(any(), any(), anyString());
  }

  @Test
  void join_Should_SeatATemporaryAccount_That_IsAConfirmedInvitationMemberOfTheConversation() {
    joinable(false);
    temporaryAccountOf(55L);
    when(invitationMembers.findBySessionIdAndUserId(500L, "guest-1"))
        .thenReturn(Optional.of(invitationMember(null)));
    when(callGuests.admitAs(TENANT, COUNSELLOR, SOURCE, CALL_ID, "guest-1"))
        .thenReturn(new Admission(Outcome.ADMITTED, MEDIA, "@guest:example", 1L));

    var join = service.join("token-5", guest);

    assertThat(join.callAdmitted()).isTrue();
    assertThat(join.callRoomId()).isEqualTo(MEDIA);
  }

  @Test
  void join_Should_Return403_When_ATemporaryAccountIsNoMemberOfTheCallsConversation() {
    joinable(false);
    temporaryAccountOf(55L);
    var owner = new User();
    owner.setUserId("somebody-else");
    session.setUser(owner);
    // A removal that is due is no membership.
    when(invitationMembers.findBySessionIdAndUserId(500L, "guest-1"))
        .thenReturn(Optional.of(invitationMember(LocalDateTime.now())));
    when(callGuests.admitAs(any(), any(), any(), any(), any()))
        .thenReturn(new Admission(Outcome.ADMITTED, MEDIA, "@guest:example", 1L));

    assertThatThrownBy(() -> service.join("token-5", guest)).isInstanceOf(ForbiddenException.class);
    verify(callGuests, never()).admitAs(any(), any(), any(), any(), any());
    verify(knocks, never()).knockOnCallLink(any(), any(), anyString());
  }

  @Test
  void join_Should_Return403_When_ATemporaryAccountOpensAnotherLinkOfAGroupCall() {
    useBinding(runningCall(null, 600L, MEDIA));
    when(creatorAgency.of(binding)).thenReturn(Optional.of(99L));
    joinable(false);
    temporaryAccountOf(55L);
    when(callGuests.admitAs(any(), any(), any(), any(), any()))
        .thenReturn(new Admission(Outcome.ADMITTED, MEDIA, "@guest:example", 1L));

    assertThatThrownBy(() -> service.join("token-5", guest)).isInstanceOf(ForbiddenException.class);
    verify(callGuests, never()).admitAs(any(), any(), any(), any(), any());
  }

  @Test
  void join_Should_Return403_When_TheTemporaryAccountIsDeletedOrBeingDeleted() {
    joinable(false);
    session.setUser(guest);
    when(callGuests.admitAs(any(), any(), any(), any(), any()))
        .thenReturn(new Admission(Outcome.ADMITTED, MEDIA, "@guest:example", 1L));

    // Even its own link and its own conversation do not let a deleted account back in.
    temporaryAccountOf(5L).setDeletionStartedAt(LocalDateTime.now());
    assertThatThrownBy(() -> service.join("token-5", guest)).isInstanceOf(ForbiddenException.class);

    temporaryAccountOf(55L).setDeletedAt(LocalDateTime.now());
    assertThatThrownBy(() -> service.join("token-5", guest)).isInstanceOf(ForbiddenException.class);

    verify(callGuests, never()).admitAs(any(), any(), any(), any(), any());
  }

  @Test
  void create_Should_Return410_When_EveryCallMembershipHasExpired() {
    expireDevices();

    assertThatThrownBy(() -> service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, null, null))
        .isInstanceOf(CallShareLinkEndedException.class);
  }

  @Test
  void update_Should_ApplyToTheSameLink_AndLetEverybodyWaitingIn_When_KnockIsSwitchedOff() {
    var link = link(true, true);
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link));

    var view = service.update(TENANT, COUNSELLOR, 5L, false, null);

    assertThat(view.link()).isSameAs(link);
    assertThat(link.isKnock()).isFalse();
    assertThat(link.isTemporaryAccount()).isTrue();
    assertThat(link.getToken()).isEqualTo("token-5");
    verify(knocks).admitWaitingOnCallLink(5L, COUNSELLOR);
  }

  @Test
  void update_Should_CancelEarlierAdmissionsForRejoins_When_KnockIsSwitchedBackOn() {
    var link = link(false, true);
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link));

    service.update(TENANT, COUNSELLOR, 5L, true, false);

    assertThat(link.isKnock()).isTrue();
    assertThat(link.isTemporaryAccount()).isFalse();
    verify(knocks, never()).admitWaitingOnCallLink(any(), any());
    verify(knocks).cancelAdmissionsOnCallLink(5L);
    // Guests already in the call keep their seat.
    verify(callGuests, never()).revokeSeat(any(), any(), any());
  }

  @Test
  void join_Should_Return403_When_ACounsellorRemovedTheGuestFromThisCall() {
    joinable(true);
    when(callGuests.wasRemoved(binding, "@guest:example")).thenReturn(true);

    assertThatThrownBy(() -> service.join("token-5", guest)).isInstanceOf(ForbiddenException.class);
    verify(knocks, never()).knockOnCallLink(any(), any(), anyString());
    verify(callGuests, never()).admitAs(any(), any(), any(), any(), any());
  }

  @Test
  void removeGuest_Should_RevokeTheSeatAndDeclineTheGuestsKnocks() {
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link(true, true)));
    when(callGuests.revokeSeat(binding, "@guest:example", "@c:example")).thenReturn(true);
    when(users.findByMatrixUserIdAndDeleteDateIsNull("@guest:example"))
        .thenReturn(Optional.of(guest));

    service.removeGuest(TENANT, COUNSELLOR, 5L, "@guest:example");

    verify(callGuests).revokeSeat(binding, "@guest:example", "@c:example");
    verify(knocks).declineGuestOnCallLink(5L, "guest-1", COUNSELLOR);
  }

  @Test
  void removeGuest_Should_Return404_When_TheCounsellorIsNotInThatCall() {
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link(true, true)));
    when(callGuests.counsellorCall(TENANT, "other", SOURCE, CALL_ID))
        .thenReturn(new CounsellorCall(Outcome.NOT_FOUND, null, null, null));

    assertThatThrownBy(() -> service.removeGuest(TENANT, "other", 5L, "@guest:example"))
        .isInstanceOf(NotFoundException.class);
    verify(callGuests, never()).revokeSeat(any(), any(), any());
  }

  @Test
  void removeGuest_Should_Return404_ForSomebodyWhoIsNoGuest() {
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link(true, true)));

    assertThatThrownBy(() -> service.removeGuest(TENANT, COUNSELLOR, 5L, "@nobody:example"))
        .isInstanceOf(NotFoundException.class);
  }

  // --- guest account mode (#1662) ---

  @Test
  void create_Should_StoreTheChosenGuestAccountMode() {
    when(links.findByCallBindingId(binding.getId())).thenReturn(Optional.empty());

    var view =
        service.create(
            TENANT, COUNSELLOR, SOURCE, CALL_ID, null, null, GuestAccountMode.GUEST_CHOOSES);

    assertThat(view.link().getGuestAccountMode()).isEqualTo(GuestAccountMode.GUEST_CHOOSES);
    assertThat(view.guestAccountMode()).isEqualTo(GuestAccountMode.GUEST_CHOOSES);
    assertThat(view.temporaryAccount()).isTrue();
    assertThat(view.allowedGuestAccountModes())
        .containsExactlyInAnyOrder(GuestAccountMode.values());
  }

  @Test
  void create_Should_ReadTheOldSwitch_When_NoModeIsGiven() {
    when(links.findByCallBindingId(binding.getId())).thenReturn(Optional.empty());

    var byDefault = service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, null, null);
    assertThat(byDefault.guestAccountMode()).isEqualTo(GuestAccountMode.TEMPORARY);

    var off = service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, null, false);
    assertThat(off.guestAccountMode()).isEqualTo(GuestAccountMode.PERMANENT);
    assertThat(off.link().isTemporaryAccount()).isFalse();
  }

  @Test
  void create_Should_Refuse_AChosenModeThatIsNotAllowed() {
    when(links.findByCallBindingId(binding.getId())).thenReturn(Optional.empty());
    when(temporaryAccountPolicy.allows(eq(TENANT), any(), any())).thenReturn(false);

    assertThatThrownBy(
            () ->
                service.create(
                    TENANT, COUNSELLOR, SOURCE, CALL_ID, null, null, GuestAccountMode.TEMPORARY))
        .isInstanceOf(ForbiddenException.class);
  }

  @Test
  void aTraegerWithoutPermanentGuestAccountsFallsBackToTheClosestAllowedMode() {
    when(links.findByCallBindingId(binding.getId())).thenReturn(Optional.empty());
    org.mockito.Mockito.doReturn(
            java.util.EnumSet.of(GuestAccountMode.TEMPORARY, GuestAccountMode.GUEST_CHOOSES))
        .when(guestAccountModes)
        .allowedModes(eq(TENANT), any(), any());

    // the old switch "off" asks for permanent accounts, which this Träger does not offer
    var share = service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, null, false);

    assertThat(share.guestAccountMode()).isEqualTo(GuestAccountMode.GUEST_CHOOSES);
    assertThat(share.link().getGuestAccountMode()).isEqualTo(GuestAccountMode.GUEST_CHOOSES);
    assertThat(share.allowedGuestAccountModes())
        .containsExactlyInAnyOrder(GuestAccountMode.TEMPORARY, GuestAccountMode.GUEST_CHOOSES);
    assertThat(service.effectiveGuestAccountMode(share.link()))
        .isEqualTo(GuestAccountMode.GUEST_CHOOSES);
  }

  @Test
  void anExistingPermanentLinkShowsTheClosestModeTheTraegerStillAllows() {
    var link = link(true, false);
    link.applyGuestAccountMode(GuestAccountMode.PERMANENT);
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link));
    org.mockito.Mockito.doReturn(java.util.EnumSet.of(GuestAccountMode.TEMPORARY))
        .when(guestAccountModes)
        .allowedModes(eq(TENANT), any(), any());

    var view = service.update(TENANT, COUNSELLOR, 5L, null, null);

    assertThat(view.guestAccountMode()).isEqualTo(GuestAccountMode.TEMPORARY);
    assertThat(view.allowedGuestAccountModes()).containsExactly(GuestAccountMode.TEMPORARY);
  }

  @Test
  void aGroupCallLinkOffersOnlyPermanentAccounts() {
    useBinding(runningCall(null, 600L, MEDIA));

    var share = service.create(TENANT, COUNSELLOR, SOURCE, CALL_ID, null, null);

    assertThat(share.guestAccountMode()).isEqualTo(GuestAccountMode.PERMANENT);
    assertThat(share.allowedGuestAccountModes()).containsExactly(GuestAccountMode.PERMANENT);
  }

  @Test
  void update_Should_ChangeTheGuestAccountMode() {
    var link = link(true, true);
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link));

    var view = service.update(TENANT, COUNSELLOR, 5L, null, null, GuestAccountMode.GUEST_CHOOSES);

    assertThat(link.getGuestAccountMode()).isEqualTo(GuestAccountMode.GUEST_CHOOSES);
    assertThat(view.guestAccountMode()).isEqualTo(GuestAccountMode.GUEST_CHOOSES);
  }

  @Test
  void update_Should_ClampTemporaryAccount_When_NotAllowed() {
    var link = link(true, false);
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link));
    when(temporaryAccountPolicy.allows(eq(TENANT), any(), any())).thenReturn(false);

    var view = service.update(TENANT, COUNSELLOR, 5L, null, true);

    assertThat(link.isTemporaryAccount()).isFalse();
    assertThat(view.temporaryAccountAllowed()).isFalse();
  }

  @Test
  void update_Should_Return404_When_TheCounsellorIsNotInThatCall() {
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link(true, true)));
    when(callGuests.counsellorCall(TENANT, "other", SOURCE, CALL_ID))
        .thenReturn(new CounsellorCall(Outcome.NOT_FOUND, null, null, null));

    assertThatThrownBy(() -> service.update(TENANT, "other", 5L, false, null))
        .isInstanceOf(NotFoundException.class);
    verify(links, never()).save(any());
  }

  @Test
  void update_Should_Return404_ForALinkOfAnotherTraeger() {
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link(true, true)));

    assertThatThrownBy(() -> service.update(8L, COUNSELLOR, 5L, false, null))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void update_Should_Return404_ForAnotherKindOfLink() {
    var direct = link(true, true);
    direct.setLinkKind("COUNSELLOR");
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(direct));

    assertThatThrownBy(() -> service.update(TENANT, COUNSELLOR, 5L, false, null))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void update_Should_Return410_AfterHangUp() {
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link(true, true)));
    binding.finish(System.currentTimeMillis());

    assertThatThrownBy(() -> service.update(TENANT, COUNSELLOR, 5L, false, null))
        .isInstanceOf(CallShareLinkEndedException.class);
  }

  @Test
  void join_Should_Knock_When_KnockIsOn() {
    var link = joinable(true);
    var knock = knock(GroupChatJoinRequest.Status.PENDING);
    when(knocks.knockOnCallLink(5L, guest, "VIDEO")).thenReturn(knock);

    var join = service.join("token-5", guest);

    assertThat(join.callAdmitted()).isFalse();
    assertThat(join.admission()).isEqualTo(InviteLinkAdmission.KNOCK);
    assertThat(join.knockId()).isEqualTo(77L);
    assertThat(join.callRoomId()).as("no call data before admission").isNull();
    assertThat(join.sourceRoomId()).isNull();
    verify(callGuests, never()).admitAs(any(), any(), any(), any(), any());
    assertThat(link.isKnock()).isTrue();
  }

  @Test
  void join_Should_SeatTheGuestInTheCallRoom_OnTheLinkOwnersAuthority_When_KnockIsOff() {
    joinable(false);
    when(callGuests.admitAs(TENANT, COUNSELLOR, SOURCE, CALL_ID, "guest-1"))
        .thenReturn(new Admission(Outcome.ADMITTED, MEDIA, "@guest:example", 1L));

    var join = service.join("token-5", guest);

    assertThat(join.callAdmitted()).isTrue();
    assertThat(join.admission()).isEqualTo(InviteLinkAdmission.DIRECT);
    assertThat(join.callRoomId()).isEqualTo(MEDIA);
    assertThat(join.sourceRoomId()).isEqualTo(SOURCE);
    assertThat(join.callId()).isEqualTo(CALL_ID);
    verify(knocks, never()).knockOnCallLink(any(), any(), anyString());
  }

  @Test
  void join_Should_LetInOnce_When_TheGuestWasAdmittedBefore() {
    joinable(true);
    when(knocks.callLinkAdmission(5L, guest))
        .thenReturn(Optional.of(knock(GroupChatJoinRequest.Status.ADMITTED)));
    when(callGuests.admitAs(TENANT, COUNSELLOR, SOURCE, CALL_ID, "guest-1"))
        .thenReturn(new Admission(Outcome.ADMITTED, MEDIA, "@guest:example", 1L));

    var join = service.join("token-5", guest);

    assertThat(join.callAdmitted()).isTrue();
    assertThat(join.admission()).isEqualTo(InviteLinkAdmission.KNOCK);
    assertThat(join.knockStatus()).isEqualTo(GroupChatJoinRequest.Status.ADMITTED);
    verify(knocks, never()).knockOnCallLink(any(), any(), anyString());
  }

  @Test
  void join_Should_SeatAnAdmittedGuest_OnTheAdmittingCoModeratorsAuthority() {
    joinable(true);
    var admitted = knock(GroupChatJoinRequest.Status.ADMITTED);
    admitted.setDecidedBy("co-moderator");
    when(knocks.callLinkAdmission(5L, guest)).thenReturn(Optional.of(admitted));
    when(callGuests.admitAs(TENANT, "co-moderator", SOURCE, CALL_ID, "guest-1"))
        .thenReturn(new Admission(Outcome.ADMITTED, MEDIA, "@guest:example", 1L));

    assertThat(service.join("token-5", guest).callAdmitted()).isTrue();
    verify(callGuests, never()).admitAs(TENANT, COUNSELLOR, SOURCE, CALL_ID, "guest-1");
  }

  @Test
  void join_Should_FallBackToTheLinkOwner_When_TheAdmittingCoModeratorLeftTheCall() {
    joinable(true);
    var admitted = knock(GroupChatJoinRequest.Status.ADMITTED);
    admitted.setDecidedBy("co-moderator");
    when(knocks.callLinkAdmission(5L, guest)).thenReturn(Optional.of(admitted));
    when(callGuests.admitAs(TENANT, "co-moderator", SOURCE, CALL_ID, "guest-1"))
        .thenReturn(new Admission(Outcome.NOT_FOUND, null, null, null));
    when(callGuests.admitAs(TENANT, COUNSELLOR, SOURCE, CALL_ID, "guest-1"))
        .thenReturn(new Admission(Outcome.ADMITTED, MEDIA, "@guest:example", 1L));

    assertThat(service.join("token-5", guest).callAdmitted()).isTrue();
  }

  @Test
  void
      join_Should_SeatOnAnotherCounsellorsAuthority_When_TheLinkOwnerIsNoLongerInTheConversation() {
    joinable(false);
    when(callGuests.admitAs(TENANT, COUNSELLOR, SOURCE, CALL_ID, "guest-1"))
        .thenReturn(new Admission(Outcome.NOT_FOUND, null, null, null));
    when(callGuests.counsellorsInCall(eq(TENANT), any())).thenReturn(List.of("co-moderator"));
    when(callGuests.admitAs(TENANT, "co-moderator", SOURCE, CALL_ID, "guest-1"))
        .thenReturn(new Admission(Outcome.ADMITTED, MEDIA, "@guest:example", 1L));

    var join = service.join("token-5", guest);

    assertThat(join.callAdmitted()).isTrue();
    assertThat(join.admission()).isEqualTo(InviteLinkAdmission.DIRECT);
  }

  @Test
  void join_Should_Return404_When_NoCounsellorIsLeftInTheConversation() {
    joinable(false);
    when(callGuests.admitAs(TENANT, COUNSELLOR, SOURCE, CALL_ID, "guest-1"))
        .thenReturn(new Admission(Outcome.NOT_FOUND, null, null, null));
    when(callGuests.counsellorsInCall(eq(TENANT), any())).thenReturn(List.of());

    assertThatThrownBy(() -> service.join("token-5", guest)).isInstanceOf(NotFoundException.class);
  }

  @Test
  void join_Should_Return403_ForAGuestOfAnotherTraeger() {
    joinable(false);
    guest.setTenantId(8L);

    assertThatThrownBy(() -> service.join("token-5", guest)).isInstanceOf(ForbiddenException.class);
    verify(callGuests, never()).admitAs(any(), any(), any(), any(), any());
  }

  @Test
  void join_Should_Return410_When_DirectInvitationsWereSwitchedOffDuringTheCall() {
    joinable(false);
    when(directInvitePolicy.allows(TENANT, 99L, InviteLinkChatType.VIDEO)).thenReturn(false);

    assertThatThrownBy(() -> service.join("token-5", guest))
        .isInstanceOf(DirectLinkInactiveException.class);
    verify(links, never()).findByIdForUpdate(any());
  }

  @Test
  void join_Should_Return410_AfterHangUp() {
    joinable(false);
    binding.finish(System.currentTimeMillis());

    assertThatThrownBy(() -> service.join("token-5", guest))
        .isInstanceOf(CallShareLinkEndedException.class);
    verify(knocks, never()).knockOnCallLink(any(), any(), anyString());
  }

  @Test
  void join_Should_Return410_When_TheHangUpWasMissedButNoMembershipIsValid() {
    joinable(true);
    expireDevices();

    assertThatThrownBy(() -> service.join("token-5", guest))
        .isInstanceOf(CallShareLinkEndedException.class);
  }

  @Test
  void join_Should_Return410_When_TheLinkOutlivedItsBackstop() {
    var link = joinable(false);
    link.setExpiresAt(LocalDateTime.now().minusMinutes(1));

    assertThatThrownBy(() -> service.join("token-5", guest))
        .isInstanceOf(CallShareLinkEndedException.class);
  }

  @Test
  void join_Should_Return404_ForAnUnknownTokenOrAnotherKindOfLink() {
    var direct = link(false, true);
    direct.setLinkKind("COUNSELLOR");
    when(links.findByToken("direct")).thenReturn(Optional.of(direct));

    assertThatThrownBy(() -> service.join("nope", guest)).isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> service.join("direct", guest)).isInstanceOf(NotFoundException.class);
  }

  @Test
  void join_Should_Signal409_When_TheGuestIsAlreadyInTheConversation() {
    joinable(false);
    when(callGuests.admitAs(TENANT, COUNSELLOR, SOURCE, CALL_ID, "guest-1"))
        .thenReturn(new Admission(Outcome.ALREADY_PARTICIPANT, null, null, null));

    assertThatThrownBy(() -> service.join("token-5", guest))
        .isInstanceOf(CallShareLinkService.AlreadyInConversationException.class);
  }

  @Test
  void expireIfOver_Should_CloseTheLinkAndCancelWaitingKnocks_When_TheCallEnded() {
    var link = link(true, true);
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link));
    binding.finish(System.currentTimeMillis());

    assertThat(service.expireIfOver(5L)).isTrue();

    assertThat(link.getStatus()).isEqualTo("EXPIRED");
    verify(knocks).cancelWaitingOnCallLink(5L);
  }

  @Test
  void expireIfOver_Should_CloseTheLink_When_TheHangUpEventWasMissed() {
    var link = link(true, true);
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link));
    expireDevices();

    assertThat(service.expireIfOver(5L)).isTrue();
    assertThat(link.getStatus()).isEqualTo("EXPIRED");
  }

  @Test
  void expireIfOver_Should_CloseTheLink_When_ItsCallIsGone() {
    var link = link(true, true);
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link));
    when(bindings.findById(binding.getId())).thenReturn(Optional.empty());

    assertThat(service.expireIfOver(5L)).isTrue();
  }

  @Test
  void expireIfOver_Should_KeepTheLinkOfARunningCall() {
    var link = link(true, true);
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link));

    assertThat(service.expireIfOver(5L)).isFalse();
    assertThat(link.getStatus()).isEqualTo("ACTIVE");
    verify(links, never()).save(any());
  }

  @Test
  void isLive_Should_FollowTheEndAndTheMemberships() {
    long now = System.currentTimeMillis();
    assertThat(CallShareLinkService.isLive(binding, now)).isTrue();
    var ringing = MatrixCallBinding.builder().inviteExpiresAt(now + 1000).build();
    assertThat(CallShareLinkService.isLive(ringing, now)).isTrue();
    var unanswered = MatrixCallBinding.builder().inviteExpiresAt(now - 1).build();
    assertThat(CallShareLinkService.isLive(unanswered, now)).isFalse();
    binding.finish(now);
    assertThat(CallShareLinkService.isLive(binding, now)).isFalse();
  }

  @Test
  void activeLinkIds_Should_PageByIdForTheSweep() {
    var captor = ArgumentCaptor.forClass(org.springframework.data.domain.Pageable.class);
    when(links.findByLinkKindAndStatusAndIdGreaterThanOrderByIdAsc(
            eq("CALL"), eq("ACTIVE"), eq(40L), captor.capture()))
        .thenReturn(List.of(link(true, true)));

    assertThat(service.activeLinkIds(40L, 100)).containsExactly(5L);
    assertThat(captor.getValue().getPageSize()).isEqualTo(100);
  }

  private AgencyInviteLink joinable(boolean knock) {
    var link = link(knock, true);
    when(links.findByToken("token-5")).thenReturn(Optional.of(link));
    when(links.findByIdForUpdate(5L)).thenReturn(Optional.of(link));
    when(knocks.callLinkAdmission(5L, guest)).thenReturn(Optional.empty());
    return link;
  }

  private AgencyInviteLink link(boolean knock, boolean temporaryAccount) {
    return AgencyInviteLink.builder()
        .id(5L)
        .token("token-5")
        .tenantId(TENANT)
        .agencyId(99L)
        .consultingTypeId(1)
        .linkKind("CALL")
        .chatType("VIDEO")
        .anonymity("FULL")
        .consultantId(COUNSELLOR)
        .createdByUserId(COUNSELLOR)
        .createDate(LocalDateTime.now())
        .expiresAt(LocalDateTime.now().plusHours(1))
        .status("ACTIVE")
        .knock(knock)
        .temporaryAccount(temporaryAccount)
        .callBindingId(binding.getId())
        .build();
  }

  private TemporaryAccountSnapshot temporaryAccountOf(Long inviteLinkId) {
    var snapshot =
        TemporaryAccountSnapshot.builder()
            .medium(InviteLinkChatType.VIDEO)
            .inviteLinkId(inviteLinkId)
            .build();
    guest.setTemporaryAccountSnapshot(snapshot);
    return snapshot;
  }

  private static DirectInvitationMember invitationMember(LocalDateTime revokeDueAt) {
    return DirectInvitationMember.builder()
        .id(9L)
        .sessionId(500L)
        .userId("guest-1")
        .inviteLinkId(55L)
        .guest(true)
        .joinedAt(LocalDateTime.now())
        .revokeDueAt(revokeDueAt)
        .build();
  }

  private static GroupChatJoinRequest knock(GroupChatJoinRequest.Status status) {
    return GroupChatJoinRequest.builder()
        .id(77L)
        .via(GroupChatJoinRequest.Via.CALL_LINK)
        .status(status)
        .inviteLinkId(5L)
        .userId("guest-1")
        .medium("VIDEO")
        .requestedAt(LocalDateTime.now())
        .build();
  }

  private void expireDevices() {
    long now = System.currentTimeMillis();
    binding.getDevices().replaceAll((key, device) -> device(now - 1));
  }

  private static MatrixCallDevice device(long expiresAt) {
    return new MatrixCallDevice("@c:example", expiresAt - 1000, expiresAt, true, "$e");
  }

  private static MatrixCallBinding runningCall(Long sessionId, Long chatId, String mediaRoom) {
    long now = System.currentTimeMillis();
    var call =
        MatrixCallBinding.builder()
            .id(3L)
            .sourceRoomId(SOURCE)
            .callId(CALL_ID)
            .mediaRoomId(mediaRoom)
            .callerMatrixId("@c:example")
            .sessionId(sessionId)
            .chatId(chatId)
            .tenantId(TENANT)
            .invitedAt(now - 1000)
            .inviteExpiresAt(now - 500)
            .startedAt(now - 900)
            .video(true)
            .build();
    call.getDevices().put("_c_device", device(now + 60000));
    return call;
  }
}
