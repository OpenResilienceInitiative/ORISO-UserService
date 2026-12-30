# Controller routes outside the generated OpenAPI contracts

`ApiRouteContractIT` compares the actual application mappings in the testing
profile with `api/*.yaml` and this list. Each line records a method and the
literal Spring path, including any path constraints. A `/service` alias is
counted under its canonical path only when both are registered. Infrastructure
handlers from Spring itself are outside this inventory.

These existing controller routes include browser and privileged operations.
Listing a path here grants no access. The security filter and the handler still
decide who may use it. Only the two policy callbacks below are internal tasks.

Document new client operations in OpenAPI. Remove a line here when migrating
a controller to a published contract, or when retiring its last mapping.
Record the reason and caller for any new internal exception in review.

## Internal Matrix policy callbacks

```text
POST /internal/matrix/group-join-policy
POST /internal/matrixrtc/call-policy
```

## Version checks

```text
GET /version
GET /version/info
```

## Conversations and handovers

```text
GET /conversations/anonymous/availability
GET /conversations/consultants/availability
PUT /conversations/consultants/availability
POST /conversations/consultants/availability/heartbeat
POST /users/case-handover/batch
GET /users/case-handover/logs
GET /users/case-handover/reason-policies
PUT /users/case-handover/reason-policies
GET /users/case-handover/reasons
GET /users/sessions/supervision/reasons
GET /users/sessions/{sessionId}/case-handover
POST /users/sessions/{sessionId}/case-handover
POST /users/sessions/{sessionId}/case-handover/extend
POST /users/sessions/{sessionId}/case-handover/offers
GET /users/sessions/{sessionId}/case-handover/recipients
POST /users/sessions/{sessionId}/case-handover/{requestId}/recipient-decision
POST /users/sessions/{sessionId}/supervision/opt-out
POST /users/sessions/{sessionId}/supervisors
DELETE /users/sessions/{sessionId}/supervisors/{supervisorId}
DELETE /users/sessions/{sessionId}/team-discussion
GET /users/sessions/{sessionId}/team-discussion
POST /users/sessions/{sessionId}/team-discussion
POST /users/sessions/{sessionId}/team-discussion/join
```

## Matrix calls and device sessions

```text
POST /matrix/calls/circle/end
POST /matrix/calls/guests
POST /matrix/calls/observations
POST /matrix/calls/observations/end
GET /matrix/calls/share-links
POST /matrix/calls/share-links
PATCH /matrix/calls/share-links/{linkId:[0-9]+}
POST /matrix/calls/share-links/{linkId:[0-9]+}/guests/remove
POST /matrix/calls/share-links/{token}/join
GET /matrix/calls/state
GET /matrix/me/token
GET /matrix/media/download/{serverName}/{mediaId}
GET /matrix/sessions/{sessionId}/messages
POST /matrix/sessions/{sessionId}/messages
GET /matrix/sessions/{sessionId}/sync
POST /matrix/sessions/{sessionId}/upload
DELETE /matrix/sync/register/{sessionId}
POST /matrix/sync/register/{sessionId}
```

## User administration

```text
POST /useradmin/admins/{adminId}/grant-consultant-identity
POST /useradmin/askers/deletion/reactivate
POST /useradmin/askers/{askerId}/deletion/pause
GET /useradmin/consultants/{consultantId}/deletion
POST /useradmin/consultants/{consultantId}/deletion
POST /useradmin/consultants/{consultantId}/deletion/cancel
POST /useradmin/consultants/{consultantId}/deletion/pause
GET /useradmin/configuration-changes
GET /useradmin/deletion-settings
PUT /useradmin/deletion-settings
POST /useradmin/dpa-invites/email
POST /useradmin/dpa-invites/preview
GET /useradmin/erstantwort/agencies/{agencyId}
PUT /useradmin/erstantwort/agencies/{agencyId}
GET /useradmin/erstantwort/platform
PUT /useradmin/erstantwort/platform
GET /useradmin/id-allocation
GET /useradmin/invite-email-templates
POST /useradmin/invite-email-templates
GET /useradmin/invite-email-templates/preview
POST /useradmin/invite-email-templates/preview
DELETE /useradmin/invite-email-templates/{templateId}
PUT /useradmin/invite-email-templates/{templateId}
GET /useradmin/invitelinks
POST /useradmin/invitelinks
GET /useradmin/invitelinks/topics
DELETE /useradmin/invitelinks/{linkId}
POST /useradmin/invitelinks/{linkId}/deactivate
POST /useradmin/invitelinks/{linkId}/reactivate
GET /useradmin/journeys/agencies/{agencyId}/layers
PUT /useradmin/journeys/agencies/{agencyId}/layers/{journeyId}
GET /useradmin/journeys/platform
DELETE /useradmin/journeys/platform/{journeyId}
PUT /useradmin/journeys/platform/{journeyId}
GET /useradmin/journeys/tenants/{tenantId}/layers
PUT /useradmin/journeys/tenants/{tenantId}/layers/{journeyId}
GET /useradmin/statistics/dashboard
GET /useradmin/statistics/settings
PUT /useradmin/statistics/settings
GET /useradmin/statistics/settings/history
GET /useradmin/statistics/tutorials
POST /useradmin/statisticsreaders
GET /useradmin/statisticsreaders/search
DELETE /useradmin/statisticsreaders/{adminId}
GET /useradmin/statisticsreaders/{adminId}
PUT /useradmin/statisticsreaders/{adminId}
GET /useradmin/supportadmins/search
GET /useradmin/users/{userId}/identities
```

## Accounts, invitations and notifications

```text
GET /users/account-invites/{token}
POST /users/account-invites/{token}/accept
GET /users/account-invites/{token}/onboarding
POST /users/account-invites/{token}/onboarding/dpa-forward
GET /users/account-invites/{token}/onboarding/dpa-mail-preview
POST /users/account-invites/{token}/onboarding/register
POST /users/account-invites/{token}/onboarding/two-factor
POST /users/account-invites/{token}/onboarding/two-factor/email
GET /users/addon-context
GET /users/addon-context/client-profile
GET /users/addon-context/registration
GET /users/admin/temporary-account-settings
PUT /users/admin/temporary-account-settings
GET /users/altcha/challenge
GET /users/availability/{username}
GET /users/deletion-audit-logs
GET /users/deletion-windows
DELETE /users/drafts
GET /users/drafts
PATCH /users/drafts
DELETE /users/drafts/legacy/{id}
POST /users/drafts/migrate
DELETE /users/drafts/protected
GET /users/drafts/protected
PATCH /users/drafts/protected
GET /users/drafts/single
DELETE /users/event-notifications
GET /users/event-notifications
PATCH /users/event-notifications/active-view
POST /users/event-notifications/addon
PATCH /users/event-notifications/conversation-level
POST /users/event-notifications/message-events
PATCH /users/event-notifications/read
PATCH /users/event-notifications/read-all
GET /users/event-notifications/unread-count
PATCH /users/event-notifications/{notificationId}/read
POST /users/handshakes
GET /users/handshakes/pending
POST /users/handshakes/{handshakeId}/confirm
GET /users/inactive-accounts/audit-logs
POST /users/invitelinks/{token}/redeem
GET /users/journeys/links/{slug}
GET /users/journeys/registration
POST /users/magic-link/consume
POST /users/magic-link/request
GET /users/notifications/do-not-disturb
PUT /users/notifications/do-not-disturb
POST /users/password-reset/confirm
POST /users/password-reset/request
GET /users/statistics/consultant
GET /users/supervisors/logs
GET /users/support-rooms/active
POST /users/support-rooms/{roomId}/terminate
GET /users/system-notification-emails/platform-settings
POST /users/system-notification-emails/test
POST /users/temporary-account/keep
POST /users/tenants/{tenantId}/dpa-signed-notices
GET /users/tutorials/progress
PUT /users/tutorials/progress
```

## Other client routes

```text
POST /error-reports
PUT /slug
```
