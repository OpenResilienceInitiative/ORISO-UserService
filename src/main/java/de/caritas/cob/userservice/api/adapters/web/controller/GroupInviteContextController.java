package de.caritas.cob.userservice.api.adapters.web.controller;

import de.caritas.cob.userservice.api.facade.GroupInviteRegistration;
import de.caritas.cob.userservice.api.model.GuestAccountMode;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * #1662: public context of a Gesprächskreis invite link. The entry page needs the circle's guest
 * account mode before anybody logs in, to offer "Ohne Konto beitreten", "Konto anlegen" or both,
 * like a direct link does. Only the holder of the link learns it, and nothing else about the
 * circle, except whether it has ended (#1484). The secret comes in the X-Invite-Token header; the
 * inviteToken query parameter is deprecated (ORISO-Frontend#1684).
 */
@RestController
@RequiredArgsConstructor
public class GroupInviteContextController {
  private final GroupInviteRegistration registration;

  @GetMapping("/users/chat/{chatId}/invite-context")
  public ResponseEntity<GroupInviteContext> context(
      @PathVariable Long chatId,
      @RequestParam Long agencyId,
      @RequestHeader(name = GroupChatInviteTokenTransport.HEADER, required = false)
          String headerToken,
      @RequestParam(name = "inviteToken", required = false) String queryToken)
      throws MissingServletRequestParameterException {
    var inviteToken = GroupChatInviteTokenTransport.resolve(headerToken, queryToken);
    if (inviteToken == null) {
      // Unchanged from before ORISO-Frontend#1684: no secret at all is a bad request.
      throw new MissingServletRequestParameterException("inviteToken", "String");
    }
    var invite = registration.publicInvite(chatId, agencyId, inviteToken);
    // The contract keeps the mode non-null; for an ended circle it is a fixed value without use.
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new GroupInviteContext(
                invite.ended() ? GroupInviteState.ENDED : GroupInviteState.OPEN,
                invite.ended() ? GuestAccountMode.PERMANENT : invite.mode()));
  }

  public enum GroupInviteState {
    OPEN,
    ENDED
  }

  public record GroupInviteContext(GroupInviteState state, GuestAccountMode guestAccountMode) {}
}
