package de.caritas.cob.userservice.api.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatAgency;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GuestAccountMode;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.service.ChatService;
import de.caritas.cob.userservice.api.service.agencyinvitelink.GuestAccountModePolicy;
import de.caritas.cob.userservice.api.service.agencyinvitelink.InviteLinkChatType;
import de.caritas.cob.userservice.api.service.agencyinvitelink.PlatformGuestAccountModePolicy;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** #1662: a Gesprächskreis invite admits the accounts its guest account mode allows. */
class GroupInviteRegistrationTest {

  private static final long GROUP = 600L;
  private static final long AGENCY = 70L;
  private static final String TOKEN = "invite-secret";

  private final ChatAgencyRepository chatAgencies = mock(ChatAgencyRepository.class);
  private boolean temporaryAllowed = true;
  private final GuestAccountModePolicy policy =
      new PlatformGuestAccountModePolicy((tenant, agency, medium) -> temporaryAllowed);
  private final de.caritas.cob.userservice.api.service.chat.GroupSeriesEndService seriesEnd =
      mock(de.caritas.cob.userservice.api.service.chat.GroupSeriesEndService.class);
  private final GroupInviteRegistration registration =
      new GroupInviteRegistration(chatAgencies, mock(ChatService.class), policy, seriesEnd);
  private Chat group;

  @BeforeEach
  void setUp() {
    group =
        Chat.builder()
            .id(GROUP)
            .topic("Kreis")
            .initialStartDate(java.time.LocalDateTime.now())
            .startDate(java.time.LocalDateTime.now())
            .conversationType(ConversationType.SELF_HELP)
            .inviteToken(TOKEN)
            .build();
    when(chatAgencies.findByChat_Id(GROUP))
        .thenReturn(List.of(ChatAgency.builder().chat(group).agencyId(AGENCY).build()));
  }

  @ParameterizedTest
  @CsvSource({
    "TEMPORARY, true, true",
    "TEMPORARY, false, false",
    "PERMANENT, true, false",
    "PERMANENT, false, true",
    "GUEST_CHOOSES, true, true",
    "GUEST_CHOOSES, false, true"
  })
  void theModeDecidesWhichAccountMayJoin(GuestAccountMode mode, boolean temporary, boolean ok) {
    group.setGuestAccountMode(mode);

    if (ok) {
      assertThat(registration.resolveInvitedGroup(invite(temporary))).contains(group);
    } else {
      assertThatThrownBy(() -> registration.resolveInvitedGroup(invite(temporary)))
          .isInstanceOf(BadRequestException.class);
    }
  }

  @Test
  void theDefaultLetsGuestsChoose() {
    var fresh = new Chat();

    assertThat(fresh.getGuestAccountMode()).isEqualTo(GuestAccountMode.GUEST_CHOOSES);
  }

  @Test
  void noTemporaryAccountWhileThePlatformForbidsThem() {
    group.setGuestAccountMode(GuestAccountMode.GUEST_CHOOSES);
    temporaryAllowed = false;

    assertThatThrownBy(() -> registration.resolveInvitedGroup(invite(true)))
        .isInstanceOf(BadRequestException.class);
    assertThat(registration.resolveInvitedGroup(invite(false))).contains(group);
    assertThat(policy.allowedModes(null, AGENCY, InviteLinkChatType.CHAT))
        .containsExactly(GuestAccountMode.PERMANENT);
  }

  @Test
  void theInvitationNamesTheModeTheGuestJoinsUnder() {
    group.setGuestAccountMode(GuestAccountMode.GUEST_CHOOSES);

    var invitation = registration.resolveInvitation(invite(true)).orElseThrow();

    assertThat(invitation.group()).isSameAs(group);
    assertThat(invitation.mode()).isEqualTo(GuestAccountMode.GUEST_CHOOSES);
  }

  @Test
  void theCircleFollowsTheCapOfTheTraegerItRegistersIn() {
    var capping = mock(GuestAccountModePolicy.class);
    when(capping.cap(5L, AGENCY, InviteLinkChatType.CHAT, GuestAccountMode.GUEST_CHOOSES))
        .thenReturn(GuestAccountMode.PERMANENT);
    var inTraeger =
        new GroupInviteRegistration(chatAgencies, mock(ChatService.class), capping, seriesEnd);
    de.caritas.cob.userservice.api.tenant.TenantContext.setCurrentTenant(5L);
    try {
      assertThatThrownBy(() -> inTraeger.resolveInvitation(invite(true)))
          .isInstanceOf(BadRequestException.class);
    } finally {
      de.caritas.cob.userservice.api.tenant.TenantContext.clear();
    }
  }

  @Test
  void theRegistrationIsCappedByTheCirclesTraegerNotTheRequestTenant() {
    // The entry page caps with the circle owner's Träger; the registration must use the same one,
    // whatever tenant the unauthenticated request was resolved to.
    var owner = new de.caritas.cob.userservice.api.model.Consultant();
    owner.setTenantId(7L);
    group.setChatOwner(owner);
    group.setGuestAccountMode(GuestAccountMode.GUEST_CHOOSES);
    var capping = mock(GuestAccountModePolicy.class);
    when(capping.cap(7L, AGENCY, InviteLinkChatType.CHAT, GuestAccountMode.GUEST_CHOOSES))
        .thenReturn(GuestAccountMode.PERMANENT);
    when(capping.cap(5L, AGENCY, InviteLinkChatType.CHAT, GuestAccountMode.GUEST_CHOOSES))
        .thenReturn(GuestAccountMode.GUEST_CHOOSES);
    var inTraeger =
        new GroupInviteRegistration(chatAgencies, mock(ChatService.class), capping, seriesEnd);
    de.caritas.cob.userservice.api.tenant.TenantContext.setCurrentTenant(5L);
    try {
      assertThat(inTraeger.publicInvite(GROUP, AGENCY, TOKEN).mode())
          .isEqualTo(GuestAccountMode.PERMANENT);
      assertThatThrownBy(() -> inTraeger.resolveInvitation(invite(true)))
          .isInstanceOf(BadRequestException.class);
      assertThat(inTraeger.resolveInvitation(invite(false)).orElseThrow().mode())
          .isEqualTo(GuestAccountMode.PERMANENT);
    } finally {
      de.caritas.cob.userservice.api.tenant.TenantContext.clear();
    }
  }

  // --- #1662: the Gesprächskreis entry page reads the mode before anybody logs in ---

  @ParameterizedTest
  @CsvSource({
    "TEMPORARY, true, TEMPORARY",
    "GUEST_CHOOSES, true, GUEST_CHOOSES",
    "PERMANENT, true, PERMANENT",
    "GUEST_CHOOSES, false, PERMANENT",
    "TEMPORARY, false, PERMANENT"
  })
  void theEntryPageReadsTheCirclesCappedMode(
      GuestAccountMode stored, boolean temporaryAllowedNow, GuestAccountMode expected) {
    group.setGuestAccountMode(stored);
    temporaryAllowed = temporaryAllowedNow;

    assertThat(registration.publicInvite(GROUP, AGENCY, TOKEN).mode()).isEqualTo(expected);
  }

  @Test
  void theEntryPageLearnsNothingWithoutTheLinksSecret() {
    assertThatThrownBy(() -> registration.publicInvite(GROUP, AGENCY, "guessed").mode())
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class);
    assertThatThrownBy(() -> registration.publicInvite(GROUP, AGENCY, null).mode())
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class);
  }

  @Test
  void theEntryPageLearnsNothingForAnotherAgencyOrAnInternalGroup() {
    assertThatThrownBy(() -> registration.publicInvite(GROUP, AGENCY + 1, TOKEN).mode())
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class);
    group.setConversationType(ConversationType.INTERNAL_GROUP);
    assertThatThrownBy(() -> registration.publicInvite(GROUP, AGENCY, TOKEN).mode())
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class);
  }

  // --- #1484: an ended circle says so to the holder of the link, and admits nobody ---

  @Test
  void anEndedCircleAdmitsNoRegistrationAndTellsTheEntryPage() {
    when(seriesEnd.isEnded(group)).thenReturn(true);

    assertThatThrownBy(() -> registration.resolveInvitation(invite(false)))
        .satisfies(GroupInviteRegistrationTest::isSeriesEnded);
    assertThat(registration.publicInvite(GROUP, AGENCY, TOKEN))
        .isEqualTo(new GroupInviteRegistration.PublicInvite(true, null));
  }

  @Test
  void aDeletedCircleThatEndedIsStillRecognisedByItsLink() {
    when(chatAgencies.findByChat_Id(GROUP)).thenReturn(List.of());
    when(seriesEnd.endedBehind(GROUP, AGENCY, TOKEN)).thenReturn(true);

    assertThatThrownBy(() -> registration.resolveInvitation(invite(false)))
        .satisfies(GroupInviteRegistrationTest::isSeriesEnded);
    assertThat(registration.publicInvite(GROUP, AGENCY, TOKEN).ended()).isTrue();
  }

  @Test
  void aWrongSecretForAnEndedCircleIsInvalidNeverEnded() {
    when(seriesEnd.isEnded(group)).thenReturn(true);

    assertThatThrownBy(() -> registration.publicInvite(GROUP, AGENCY, "guessed"))
        .satisfies(
            error ->
                assertThat(reasonOf(error))
                    .isEqualTo(
                        de.caritas.cob.userservice.api.exception.httpresponses.customheader
                            .HttpStatusExceptionReason.GROUP_INVITE_INVALID
                            .name()));
  }

  private static void isSeriesEnded(Throwable error) {
    assertThat(reasonOf(error)).isEqualTo("GROUP_SERIES_ENDED");
  }

  private static String reasonOf(Throwable error) {
    var refusal =
        (de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException)
            error;
    return refusal.getCustomHttpHeaders().getFirst("X-Reason");
  }

  private static UserDTO invite(boolean temporary) {
    var dto = new UserDTO();
    dto.setGroupChatId(GROUP);
    dto.setAgencyId(AGENCY);
    dto.setGroupChatInviteToken(TOKEN);
    dto.setTemporary(temporary);
    return dto;
  }
}
