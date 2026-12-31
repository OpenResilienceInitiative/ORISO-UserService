package de.caritas.cob.userservice.api.exception.httpresponses.customheader;

public enum HttpStatusExceptionReason {
  ONE_TOPIC_PER_AGENCY,
  SETTINGS_UNAVAILABLE,
  USERNAME_NOT_AVAILABLE,
  /**
   * The username still belongs to a counsellor whose deletion is in progress. It becomes free once
   * the hard deletion has run after the read-only safeguard window (#1489).
   */
  USERNAME_IN_DELETION,
  USERNAME_NOT_VALID,
  /**
   * The caller's temporary (guest) account has been deleted after its conversation; the browser
   * still holds a token. Tells the client to say so instead of showing an error page.
   */
  TEMPORARY_ACCOUNT_DELETED,
  EMAIL_NOT_AVAILABLE,
  EMAIL_NOT_VALID,
  MISSING_ABSENCE_MESSAGE_FOR_ABSENT_USER,
  CONSULTANT_AGENCY_RELATION_DOES_NOT_EXIST,
  CONSULTANT_IS_THE_LAST_OF_AGENCY_AND_AGENCY_IS_STILL_ACTIVE,
  CONSULTANT_IS_THE_LAST_OF_AGENCY_AND_AGENCY_HAS_OPEN_ENQUIRIES,
  CONSULTANT_HAS_ACTIVE_OR_ARCHIVE_SESSIONS,
  ADMIN_AGENCY_RELATION_DOES_NOT_EXIST,
  DEMOGRAPHICS_ATTRIBUTE_MISSING,
  USER_ALREADY_REGISTERED_WITH_AGENCY_AND_TOPIC,
  USER_ALREADY_REGISTERED_TO_CONSULTING_TYPE,
  NUMBER_OF_LICENSES_EXCEEDED,
  TENANT_LICENSING_NOT_CONFIGURED,
  PASSWORD_NOT_VALID,
  CONSULTANT_IDENTITY_ALREADY_GRANTED,
  CHAT_RECOVERY_POLICY_UNAVAILABLE,
  DPA_NEW_COUNSELLING_NOT_ALLOWED,
  DPA_POLICY_UNAVAILABLE,
  ROLE_NOT_FOUND,
  /** The admin already holds the role they tried to assign themselves. */
  SELF_ASSIGNMENT_ALREADY_EXISTS,
  /** An invite into a not-yet-created unit needs a pending admin invite for that unit. */
  NO_PENDING_UNIT_ADMIN,
  /** A waiting invite cannot be sent before its unit exists. */
  UNIT_NOT_CREATED,
  /** The invite's account exists; its roles change in the Users area or by adding a role. */
  INVITE_ALREADY_ACCEPTED,
  /** The invite was revoked, replaced or has expired. */
  INVITE_NOT_PENDING,
  /** Träger-level and agency-level invites differ in placement and link: revoke, invite anew. */
  ROLE_CHANGE_NEEDS_NEW_INVITE,
  /** The change would leave a new unit without any pending admin invite. */
  ONLY_UNIT_ADMIN,
  /** The account already holds that role, or a higher admin role. */
  ROLE_ALREADY_GRANTED,
  /** Another request is changing this invite right now; try again. */
  INVITE_BUSY,
  /** The invite changed while the invitee filled in the wizard; reload the link. */
  INVITE_CHANGED,
  /**
   * A case takeover would leave the new owner unable to write in the Matrix room: they are
   * read-only and no room member is left who could restore their right to write.
   */
  CASE_HANDOVER_REQUESTER_CANNOT_WRITE,

  // Moving a counsellor to another Träger (#1419, #1421). Stable codes: the Admin maps them.

  /** 400 - multi-tenancy is off, so there is no other Träger to move to. */
  TENANT_CHANGE_MULTITENANCY_OFF,
  /** 400 - the counsellor already belongs to the requested Träger. */
  TENANT_CHANGE_SAME_TENANT,
  /** 400 - no centre was sent, or one entry has no centre id. */
  TENANT_CHANGE_AGENCIES_REQUIRED,
  /** 400 - a requested centre does not exist. */
  TENANT_CHANGE_AGENCY_UNKNOWN,
  /** 400 - a requested centre belongs to a Träger other than the new one. */
  TENANT_CHANGE_AGENCY_OTHER_TENANT,
  /** 400 - the requested topics are not offered by the requested centres. */
  TENANT_CHANGE_TOPICS_NOT_COVERED,
  /** 409 - the counsellor is the last one of a centre of the old Träger that still needs one. */
  TENANT_CHANGE_LAST_COUNSELLOR,
  /** 409 - the account also holds an admin identity, which would move with it. */
  TENANT_CHANGE_ADMIN_IDENTITY,
  /** An internal chat to selected colleagues was asked without any colleague besides the caller. */
  INTERNAL_CHAT_RECIPIENTS_REQUIRED,
  /** A selected colleague the caller may pick has no chat identity and cannot join a room. */
  INTERNAL_CHAT_RECIPIENT_UNKNOWN,
  /** A selected colleague is outside the Träger's recipient scope (ORISO-TenantService#319). */
  INTERNAL_CHAT_RECIPIENT_OUT_OF_SCOPE,
  /** The chat service could not add or remove every selected colleague in the room. */
  INTERNAL_CHAT_MEMBERSHIP_FAILED,
  /** A private room is only created when end-to-end encryption is enabled. */
  INTERNAL_CHAT_ENCRYPTION_REQUIRED,
  /** Another request for the same people is still being processed; try again. */
  INTERNAL_CHAT_BUSY,
  /**
   * 409 - the room shows earlier messages to people who join later, so nobody new is admitted
   * (ORISO-UserService#1580).
   */
  INTERNAL_CHAT_HISTORY_SHARED,
  /** 409 - only an active members-only internal chat takes new colleagues. */
  INTERNAL_CHAT_NOT_INVITABLE,
  /** The session of a members-only chat ends with its chat; stop the chat instead. */
  MEMBERS_ONLY_CHAT_STOP_REQUIRED,
  /**
   * The advice seeker deleted this chat: it waits read-only in the archive and only the advice
   * seeker can take it back out (ADR-049 D3).
   */
  SESSION_DELETION_PENDING,
  /**
   * 409 - the owner deleted this self-help circle: its dates are cancelled and it waits read-only
   * in the archive until it is deleted (ORISO-Frontend#2730, ADR-049). Nothing brings it back.
   */
  GROUP_CHAT_DELETION_PENDING,
  /** 502 - a deleted chat's Matrix room could not be closed for writing; nothing was deleted. */
  MATRIX_ROOM_NOT_CLOSED,
  /** 502 - an undo could not open the Matrix room again; the deletion stays pending. */
  MATRIX_ROOM_NOT_REOPENED,
  /** The advice seeker's account is deleted: the chat stays read-only and cannot be restored. */
  ACCOUNT_DELETED,
  /** The case owner changed after the case handover request or offer was created. */
  CASE_OWNER_CHANGED,
  /** A moderator banned the caller from this group chat; joining again is refused. */
  USER_BANNED_FROM_CHAT,
  /**
   * An audio or video self-help circle is entered by knocking: the caller has not been let in from
   * its waiting room (ORISO-UserService#1747).
   */
  GROUP_ADMISSION_REQUIRED,
  /**
   * 409 - the group chat (self-help circle) has not been started by its moderation, or was stopped:
   * nobody joins its room yet. The client keeps the person waiting and joins once it runs.
   */
  GROUP_CHAT_NOT_STARTED,
  /**
   * A self-help group invite link was refused: unknown or foreign group, not a self-help group, or
   * a wrong token. Says only that the link does not work, never whether the group exists (#1483).
   */
  GROUP_INVITE_INVALID,
  /**
   * #1662: the running call has no share-link binding this counsellor may use (a group call a plain
   * member or an advice seeker started, or a call the server has not registered yet). Unlike a
   * plain 404 ("no link yet") this one stays: the app stops asking after a bounded number of tries.
   */
  CALL_SHARE_LINK_NO_CALL,
  /**
   * An admin switched this feature off for the Träger or Beratungsstelle (#1564), or the switch
   * cannot be read. The counselling app hides the button; this is the server refusing the action.
   */
  FEATURE_DISABLED,
  /** A guest who arrived earlier is still waiting in the same live-chat queue. */
  LIVE_CHAT_QUEUE_NOT_FIRST,
  /**
   * A technical {@code group-chat-system*} account: it owns its Träger's group chats and is never
   * deleted on its own, only with the Träger (#1521, #1525).
   */
  TECHNICAL_GROUP_CHAT_ACCOUNT,
  /** The advice seeker is already marked for deletion; marking again changes nothing (#1521). */
  ASKER_ALREADY_MARKED_FOR_DELETION,
  /**
   * Self-booking (ORISO-Frontend#1050): the conversation already has an upcoming appointment; an
   * advice seeker books one at a time (security review, calendar flooding).
   */
  SELF_BOOKING_LIMIT_REACHED,
  /**
   * Self-booking (ORISO-Frontend#1050): the start lies inside the lead time or beyond the booking
   * horizon, the window the free slots are offered in.
   */
  SLOT_OUTSIDE_BOOKING_WINDOW,
  /** ORISO-Frontend#2287: only a request waiting for the counsellor is confirmed or declined. */
  APPOINTMENT_NOT_REQUESTED,
  /**
   * ORISO-Frontend#2287: the requested time has passed or something else takes it now, so the
   * request cannot be confirmed; the counsellor declines it instead.
   */
  REQUESTED_TIME_TAKEN,
  /**
   * ORISO-Frontend#2494: a one-off Sprechstunde overlaps one of the counsellor's own blockers and
   * they have not confirmed releasing it over their Sperrzeit (overBlocker); nothing is stored.
   */
  CONSULTATION_ONCE_OVER_BLOCKER,
  /** ORISO-Frontend#2494: the end of a one-off Sprechstunde is not after its start. */
  CONSULTATION_ONCE_END_NOT_AFTER_START,
  /** ORISO-Frontend#2494: a one-off Sprechstunde whose end does not lie in the future. */
  CONSULTATION_ONCE_END_IN_PAST,
  /** ORISO-Frontend#2494: a one-off Sprechstunde lasts more than 12 hours. */
  CONSULTATION_ONCE_TOO_LONG,
  /** ORISO-Frontend#2494: the notice of a one-off is not one of 0, 30, 60, 120, 720, 1440. */
  CONSULTATION_ONCE_NOTICE_NOT_OFFERED,
  /** ORISO-Frontend#2494: a one-off Sprechstunde overlaps another one-off of the counsellor. */
  CONSULTATION_ONCE_OVERLAP,
  /** ORISO-Frontend#2494: the counsellor has 50 upcoming one-off Sprechstunden already. */
  CONSULTATION_ONCE_LIMIT_REACHED,
  /**
   * ORISO-Frontend#2357: the knock's waiting page stopped asking (tab closed, connection lost), so
   * the person is not let in. The knock stays pending and is listed again once the page is back.
   */
  CALL_KNOCK_NOT_WAITING,
  /**
   * ORISO-Admin#940: a second factor is already active. Replacing it goes through DELETE
   * /users/2fa, which asks for its code.
   */
  SECOND_FACTOR_ALREADY_ACTIVE,
  /**
   * ORISO-Admin#940: the e-mail second factor is active and sends its codes to the account's e-mail
   * address. Changing or removing the address needs DELETE /users/2fa first.
   */
  EMAIL_SECOND_FACTOR_ACTIVE,
  /**
   * ORISO-Frontend#3068: the counselling centre has not published its own privacy policy, imprint
   * and consent text, so it takes no new counselling. Counselling that already began continues.
   */
  CENTRE_LEGAL_TEXTS_MISSING,
  /**
   * ORISO-Frontend#3138: every centre through which the counsellor could accept this live chat is
   * switched inactive, so it takes no new counselling.
   */
  CENTRE_INACTIVE,
  /**
   * ORISO-Helm#99: the ALTCHA solution for a live-chat entry or registration is missing, wrong,
   * expired or already used. Nothing was created; the client may retry with a fresh challenge.
   */
  BOT_CHECK_FAILED,
  /**
   * ORISO-Frontend#2974: the counsellor owns self-help circles or team chats and the request does
   * not say what happens to exactly these circles, or was confirmed under another platform setting.
   * Nothing was deleted; the client reads the circles again and asks.
   */
  CIRCLE_DECISION_REQUIRED,
  /**
   * ORISO-Frontend#2974: the platform requires a new owner for every self-help circle and team
   * chat, so the account cannot be deleted together with one.
   */
  CIRCLE_TAKEOVER_REQUIRED,
  /**
   * ORISO-Frontend#2974: the chosen person cannot own the circle: not an active counsellor of one
   * of its counselling centres, no participant of a private team chat, or outside the caller's
   * reach.
   */
  CIRCLE_NEW_OWNER_NOT_ELIGIBLE,
  /**
   * ORISO-Frontend#2974: the chat server did not make the chosen person the owner of the circle's
   * room. Nothing was deleted or moved; the request can be repeated.
   */
  CIRCLE_TAKEOVER_FAILED,
  /**
   * US#1029: an invitation's data-protection notice cannot name a controller because neither a
   * sender organisation nor the platform operator is entered in the Admin (Dokument-Stammdaten).
   */
  DATA_CONTROLLER_NOT_ENTERED
}
