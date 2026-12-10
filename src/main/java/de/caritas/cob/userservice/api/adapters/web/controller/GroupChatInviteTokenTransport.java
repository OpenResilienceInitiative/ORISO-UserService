package de.caritas.cob.userservice.api.adapters.web.controller;

/**
 * ORISO-Frontend#1684: how the secret part of a group invite link reaches the join endpoints. The
 * {@value #HEADER} header is the preferred transport because a query string ends up in proxy and
 * ingress access logs. The {@code inviteToken} query parameter stays accepted for a transition
 * period and only counts when the header is absent. The token value is never logged here.
 */
final class GroupChatInviteTokenTransport {

  static final String HEADER = "X-Invite-Token";

  private GroupChatInviteTokenTransport() {}

  /**
   * The token to check: the header when the request carries a non-blank one (even a wrong one),
   * else the deprecated query parameter. A blank header is never a valid token, so it counts as
   * absent and does not lock out an older client that still sends the query parameter.
   */
  static String resolve(String headerToken, String queryToken) {
    return headerToken != null && !headerToken.isBlank() ? headerToken : queryToken;
  }
}
