package de.caritas.cob.userservice.api.adapters.web.controller;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import de.caritas.cob.userservice.api.adapters.web.controller.interceptor.ApiResponseEntityExceptionHandler;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.facade.GroupInviteRegistration;
import de.caritas.cob.userservice.api.model.GuestAccountMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** #1662: the public context of a Gesprächskreis invite carries the guest account mode only. */
class GroupInviteContextControllerTest {
  private final GroupInviteRegistration registration = mock(GroupInviteRegistration.class);
  private MockMvc mvc;

  @BeforeEach
  void setUp() {
    mvc =
        MockMvcBuilders.standaloneSetup(new GroupInviteContextController(registration))
            .setControllerAdvice(new ApiResponseEntityExceptionHandler())
            .build();
  }

  @Test
  void theContextNamesTheCappedModeAndNothingElse() throws Exception {
    when(registration.publicInvite(600L, 70L, "secret"))
        .thenReturn(
            new GroupInviteRegistration.PublicInvite(false, GuestAccountMode.GUEST_CHOOSES));

    mvc.perform(
            get("/users/chat/600/invite-context")
                .param("agencyId", "70")
                .param("inviteToken", "secret"))
        .andExpect(status().isOk())
        .andExpect(
            content()
                .json(
                    "{\"state\":\"OPEN\",\"guestAccountMode\":\"GUEST_CHOOSES\"}",
                    org.springframework.test.json.JsonCompareMode.STRICT));
  }

  @Test
  void anEndedCircleSaysSoWithoutAMode() throws Exception {
    when(registration.publicInvite(600L, 70L, "secret"))
        .thenReturn(new GroupInviteRegistration.PublicInvite(true, null));

    mvc.perform(
            get("/users/chat/600/invite-context")
                .param("agencyId", "70")
                .header("X-Invite-Token", "secret"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("ENDED"))
        .andExpect(jsonPath("$.guestAccountMode").value("PERMANENT"));
  }

  @Test
  void aWrongSecretIsRefusedLikeTheRegistration() throws Exception {
    when(registration.publicInvite(600L, 70L, "guessed"))
        .thenThrow(
            new CustomValidationHttpStatusException(
                HttpStatusExceptionReason.GROUP_INVITE_INVALID, HttpStatus.FORBIDDEN));

    mvc.perform(
            get("/users/chat/600/invite-context")
                .param("agencyId", "70")
                .param("inviteToken", "guessed"))
        .andExpect(status().isForbidden());
  }

  /** ORISO-Frontend#1684: the secret travels in X-Invite-Token, not in the logged URL. */
  @Test
  void theSecretIsReadFromTheInviteTokenHeader() throws Exception {
    when(registration.publicInvite(600L, 70L, "secret"))
        .thenReturn(
            new GroupInviteRegistration.PublicInvite(false, GuestAccountMode.GUEST_CHOOSES));

    mvc.perform(
            get("/users/chat/600/invite-context")
                .param("agencyId", "70")
                .header("X-Invite-Token", "secret"))
        .andExpect(status().isOk())
        .andExpect(
            content()
                .json(
                    "{\"state\":\"OPEN\",\"guestAccountMode\":\"GUEST_CHOOSES\"}",
                    org.springframework.test.json.JsonCompareMode.STRICT));
  }

  @Test
  void theHeaderSecretWinsOverTheQuerySecret() throws Exception {
    when(registration.publicInvite(600L, 70L, "secret"))
        .thenReturn(new GroupInviteRegistration.PublicInvite(false, GuestAccountMode.PERMANENT));
    when(registration.publicInvite(600L, 70L, "guessed"))
        .thenThrow(
            new CustomValidationHttpStatusException(
                HttpStatusExceptionReason.GROUP_INVITE_INVALID, HttpStatus.FORBIDDEN));

    mvc.perform(
            get("/users/chat/600/invite-context")
                .param("agencyId", "70")
                .param("inviteToken", "secret")
                .header("X-Invite-Token", "guessed"))
        .andExpect(status().isForbidden());
    mvc.perform(
            get("/users/chat/600/invite-context")
                .param("agencyId", "70")
                .param("inviteToken", "guessed")
                .header("X-Invite-Token", "secret"))
        .andExpect(status().isOk());
  }

  @Test
  void aBlankHeaderCountsAsAbsent() throws Exception {
    when(registration.publicInvite(600L, 70L, "secret"))
        .thenReturn(new GroupInviteRegistration.PublicInvite(false, GuestAccountMode.TEMPORARY));

    mvc.perform(
            get("/users/chat/600/invite-context")
                .param("agencyId", "70")
                .param("inviteToken", "secret")
                .header("X-Invite-Token", ""))
        .andExpect(status().isOk());
    mvc.perform(
            get("/users/chat/600/invite-context")
                .param("agencyId", "70")
                .header("X-Invite-Token", " "))
        .andExpect(status().isBadRequest());
  }

  @Test
  void theSecretAndTheAgencyAreRequired() throws Exception {
    mvc.perform(get("/users/chat/600/invite-context").param("agencyId", "70"))
        .andExpect(status().isBadRequest());
    mvc.perform(get("/users/chat/600/invite-context").param("inviteToken", "secret"))
        .andExpect(status().isBadRequest());
  }
}
