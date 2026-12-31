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
GET    /users/media-ai-consent/picture?roomId=&eventId=&contentUri=mxc://...[&originEventId=]
200 response: {"covered": true|false}
PUT: idempotent; an active consent keeps consentedAt; a revoked one gets a new consentedAt and
     revokedAt=null. A new room beyond media-ai-consent.max-rows-per-user (default 1000): 400.
     PUT is refused with 409 once the account is being deleted, so no row outlives the person.
DELETE: idempotent; the first revokedAt is kept; with nothing stored nothing is created.
roomId missing, longer than 255 bytes or neither !opaque:server nor a room-version-12 id: 400.
No token: 401.
Authorities: ANONYMOUS_DEFAULT, USER_DEFAULT, CONSULTANT_DEFAULT. GET, PUT and DELETE act on the
caller's own row (user id from the token); room membership is not checked for them.
GET .../room: the active consents of every person in the room, for its current members only
(otherwise 403; 503 when Matrix cannot be asked). GET .../picture: the same members-only rule.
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

A forwarded picture needs a second yes: the person who sent the original must also have consented,
in the room of the original and when sending it, and must not have revoked since. `GET .../picture`
answers both questions for one picture. The service reads sender, room and time of both messages
and the account that uploaded the file from the Matrix server (Synapse admin API); it does not
believe the app. A forward does not upload the file again, so a file that somebody else uploaded is
a forward, even if the copy does not say so. The copy names the original message
(`originEventId`); that counts only if the uploader sent that message.

What a changed app can still do:

- Leave the origin out: the uploader is not the sender, so the picture is not covered.
- Name a message of another person: that person is not the uploader, so it is not covered.
- Name another message of the same uploader, from a room where that person had consented. The
  Matrix server cannot read which file an encrypted message carries, so this is not noticed.
- Save the opened picture and upload it again. It is then the forwarder's own picture, and only the
  forwarder's consent counts. Nobody can tell this from any other picture the person has.
- Send any picture it can open to the AI route itself. The route does not check consents.

## Room membership

For the caller's own row, room membership is deliberately not checked: rooms belong to sessions, live chats, group chats,
supervision and team rooms, and only Matrix knows every member. The row records the caller's own
choice and grants nothing, so a foreign room id only costs the caller one of their own rows.
