# Consent to the AI image check per chat room

Before a person sends their first picture in a chat room whose AI image check is switched on,
they confirm that pictures are checked automatically by an AI before they are shown
(ORISO-Frontend #2976). The service keeps that choice per person and room, so the notice is not
asked again, and the person can withdraw it later in the room's "Einwilligungen" menu item.
Only the choice is stored, never a picture.

For developers — HTTP contract (`api/userservice.yaml`, tag `media-ai-consent-controller`):

```text
GET    /users/media-ai-consent?roomId=<Matrix room id>
PUT    /users/media-ai-consent          body {"roomId": "<Matrix room id>"}
DELETE /users/media-ai-consent?roomId=<Matrix room id>
200 response (all three): {"roomId": "...", "consented": true|false,
                           "consentedAt": "<ISO-8601 UTC>"|null, "revokedAt": "<ISO-8601 UTC>"|null}
GET    /users/media-ai-consent/room?roomId=<Matrix room id>
200 response: [{"matrixUserId": "@...", "consentedAt": "<ISO-8601 UTC>"}, ...]
Nothing stored: 200, consented=false, both timestamps null (never 404).
PUT: idempotent; an active consent keeps consentedAt; a revoked one gets a new consentedAt and
     revokedAt=null. A new room beyond media-ai-consent.max-rows-per-user (default 1000): 400.
DELETE: idempotent; the first revokedAt is kept; with nothing stored nothing is created.
     Refused with 409 once the account is being deleted, so no row outlives the person.
roomId missing, longer than 255 or neither !opaque:server nor a room-version-12 id: 400.
No token: 401.
Authorities: ANONYMOUS_DEFAULT, USER_DEFAULT, CONSULTANT_DEFAULT. GET, PUT and DELETE act on the
caller's own row (user id from the token); room membership is not checked for them.
GET .../room: the active consents of every person in the room, for its current members only
(otherwise 403; 503 when Matrix cannot be asked).
Table media_ai_consent (user_id, room_id, consented_at, revoked_at), unique (user_id, room_id).
Account deletion: DeleteAskerMediaAiConsentsAction / DeleteConsultantMediaAiConsentsAction remove
every row of the person (asker, consultant and inactive-asker deletion chains);
DirectLinkTemporaryAccountCleanup does so for temporary accounts, whose row stays.
```

## Which pictures may go to the AI check

A picture goes to the AI provider only if its sender had consented when sending it and has not
revoked since. The recipient's app decides how a picture is fetched, so it asks for the room's
active consents: the sender must be listed, with a `consentedAt` not after the time of the message.
Revoking takes the person off the list, and a new consent starts at a new time, so pictures from
before stay uncovered. If the answer is missing, the app does not send the picture to the AI and
shows it as not AI-checked.

## Room membership

For the caller's own row, room membership is deliberately not checked: rooms belong to sessions, live chats, group chats,
supervision and team rooms, and only Matrix knows every member. The row records the caller's own
choice and grants nothing, so a foreign room id only costs the caller one of their own rows.
