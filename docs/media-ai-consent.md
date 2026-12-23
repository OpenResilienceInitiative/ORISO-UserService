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
Nothing stored: 200, consented=false, both timestamps null (never 404).
PUT: idempotent; an active consent keeps consentedAt; a revoked one gets a new consentedAt and
     revokedAt=null. A new room beyond media-ai-consent.max-rows-per-user (default 1000): 400.
DELETE: idempotent; the first revokedAt is kept; with nothing stored nothing is created.
roomId missing, longer than 255 or not !opaque:server: 400. No token: 401.
Authorities: ANONYMOUS_DEFAULT, USER_DEFAULT, CONSULTANT_DEFAULT. Always the caller's own row
(user id from the token); room membership is not checked.
Table media_ai_consent (user_id, room_id, consented_at, revoked_at), unique (user_id, room_id).
Account deletion: DeleteAskerMediaAiConsentsAction / DeleteConsultantMediaAiConsentsAction remove
every row of the person (asker, consultant and inactive-asker deletion chains).
```

Room membership is deliberately not checked: rooms belong to sessions, live chats, group chats,
supervision and team rooms, and only Matrix knows every member. The row records the caller's own
choice and grants nothing, so a foreign room id only costs the caller one of their own rows.
