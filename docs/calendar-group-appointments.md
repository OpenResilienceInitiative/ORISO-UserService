# Private calendar appointments

On-site appointments have no chat. Digital appointments require encryption and
explicit tenant permission to share Matrix identities. Keep
`calendar.groups.matrix-identity-tenants` empty by default. List only approved
tenant IDs (comma-separated). Every caller must consent when joining. The
counsellor opens the encrypted, invite-only room first during the appointment.
Confirmation alone never joins anyone. Other invitations and answers stay
private. Moving the appointment resets answers. Membership changes require
cancelling and recreating the appointment. Only upcoming appointments may be
moved or cancelled.

Before enabling a tenant, verify the complete client and Synapse flow including
informed consent, Element Call, denial of guest and nonmember access, and room
cleanup at expiry. Room creation needs the technical Matrix account. The
UserService scheduler attempts room cleanup every 15 seconds and retries purges
after failures. An outage can delay teardown. No service can recall messages
already delivered to participating devices. Conversation notices are sent by
the client to individual sessions, as for existing appointments.
