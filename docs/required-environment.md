# Required environment

The variables UserService refuses to start without, and why each one is guarded.
`config.env.example` carries all of them; this page is the reasoning behind it.

Answers issue
[#1099](https://github.com/OpenResilienceInitiative/ORISO-UserService/issues/1099).

## Getting a local service running

```bash
cp config.env.example config.env      # then fill every CHANGE_ME
cp run-local-remote-db.sh.example run-local-remote-db.sh
chmod +x run-local-remote-db.sh
./run-local-remote-db.sh
```

Full walkthrough, including the frontend pairing and the dev CA truststore:
[`documentation/local-development.md`](../documentation/local-development.md).

## The startup guards

Each of these aborts the Spring context in `@PostConstruct`, before a single
request is served. They fail one at a time, so a missing set is met one restart
at a time.

| Variable | Guard | Without it |
|---|---|---|
| `STATISTICS_MESSAGE_COUNT_HMAC_SECRET` | `ConsultantIdentityHasher` | `IllegalStateException` naming the variable |
| `MATRIXRTC_CALL_POLICY_HMAC_SECRET` | `MatrixRtcCorrelationIdHasher` | `IllegalStateException` naming the variable |
| `APPOINTMENT_ENCRYPTION_MASTER_KEY` (only with `APPOINTMENT_ENCRYPTION_ENABLED=true`) | `MasterKey` | `IllegalStateException` naming the variable; also when not base64 or not 256 bits |
| `APPOINTMENT_ENCRYPTION_MASTER_KEY_ID`, `APPOINTMENT_ENCRYPTION_PREVIOUS_MASTER_KEY(_ID)` (same condition) | `AppointmentKeyring.checkMasterKeys` at start | `IllegalStateException` when a stored data key, any version, is wrapped by a master key that is neither current nor previous, or does not open with the configured key |
| `APPOINTMENT_ENCRYPTION_ROTATE_BEFORE` (optional, same condition) | `AppointmentKeyRotationScheduler` | `IllegalStateException` when not an ISO-8601 instant or in the future |
| `APPOINTMENT_ENCRYPTION_RETIRED_KEY_GRACE` (optional, default `P2D`) | `AppointmentEncryptionMaintenance` | `IllegalStateException` when shorter than `P1D`. An old key version is removed only after this grace, and it must outlast the longest write transaction: a write seals its row with the newest version before it commits, and the removal sees only committed rows. ORISO writes last seconds (a lock wait ends after `innodb_lock_wait_timeout`, 50 s by MariaDB default), so the minimum of one day leaves ample room. The service does not enforce this: no appointment write sets a transaction timeout, and a lock-wait timeout does not end a transaction that sits open idle. Bound it in the database with `idle_write_transaction_timeout` well below the grace (for example 3600 s), and check that `SELECT trx_started FROM information_schema.innodb_trx WHERE trx_started < NOW() - INTERVAL 1 HOUR` stays empty. A write that commits after its key version was removed leaves a row that can no longer be read |
| `ALTCHA_HMAC_KEY` (only with `ALTCHA_ENABLED=true`; at least 32 characters, the same on every replica) | `AltchaService` | `IllegalStateException` naming the variable |
| `SPRING_LIQUIBASE_ENABLED` / `ORISO_MIGRATIONS_EXTERNALLY_MANAGED` | `SchemaMigrationGuard` | `IllegalStateException`: changesets in the image would never be applied |
| `SPRING_JPA_HIBERNATE_DDL_AUTO` | `SchemaMigrationGuard` | `IllegalStateException` unless the value is `validate` |

### Changing the appointment master key

Every replica writes new data keys under its current master key, and the
nightly run re-wraps old ones under it. A replica that does not know the
new key cannot open those keys. Change the key in three rollouts and let
each finish on every replica before the next:

1. Add the new key as `APPOINTMENT_ENCRYPTION_PREVIOUS_MASTER_KEY(_ID)`.
   The old key stays current, so nothing is written under the new one yet.
2. Swap them: the new key becomes current, the old one previous. Every
   replica, old or new, can now open keys under both, so the re-wrap and new
   keys are safe during this rollout.
3. Check the database before removing the previous key. The nightly log
   only counts the keys it re-wrapped; it is no proof that none are left.
   This query must return `0`:

   ```sql
   SELECT COUNT(*) FROM appointment_data_key
   WHERE BINARY master_key_id <> BINARY '<current master key id>';
   ```

   Then remove the previous key. The query compares bytes, as the re-wrap
   does: ids the column's collation takes for one (case, accents such as
   `schlüssel-2` and `schlussel-2`, trailing spaces) count as different.
   If the count stays above `0` after a scheduled run, look for the
   warning "Appointment data keys not re-wrapped under the current master
   key" with the number of keys that failed, or "Re-wrapping appointment
   data keys failed" when the whole run failed. Without either warning,
   the run has not happened yet (one replica runs it at each scheduled
   run, `APPOINTMENT_ENCRYPTION_ROTATION_CRON`, default 04:00) or the
   remaining keys are wrapped by neither configured master key, which
   stops every replica at its next start.

A replica that starts without a key it needs stops at start
(`AppointmentKeyring.checkMasterKeys`) instead of failing reads later.

**Effect on one-off Sprechstunden released over a blocker.** The keyed
fingerprint that remembers which blocker gives way to a one-off
(`BlockerFingerprint`) uses a key derived from the *current* master key, not
from a data key. Step 2 changes that key and nothing re-fingerprints the stored
blockers, so every stored fingerprint stops matching: from then on those
blockers take their time again and the one-off's slots over them are no longer
offered. While step 2 rolls out, replicas still on the old key and replicas on
the new one disagree about the same one-off, so the offered slots can differ
between requests. Nothing is lost: the one-off and its blockers stay stored.

Recovery: once step 2 has finished on every replica, the counsellor deletes
each affected one-off and creates it again with "release over blockers"
switched on, which stores fresh fingerprints under the new key. There is no
way to refresh the release of an existing one-off: creating the same window
again while the old one-off exists is refused as an overlap
(`CalendarConsultationOnceService.create`). Deleting the one-off keeps the
appointments already booked in it (`CalendarConsultationOnceService.delete`).

Before recreating, the counsellor reviews their current blockers in the
one-off's window: "release over blockers" releases *every* ORISO blocker that
overlaps the window at the moment of creation
(`CalendarConsultationOnceService.create`), not only the ones the original
one-off released. A blocker entered or moved into the window after the original
release, which today blocks its time, would be released too, and its time
offered for booking. Move or shorten such a blocker first, or recreate the
one-off without that time. The one-offs still ahead that need it:

```sql
SELECT o.id, o.consultant_id, o.end_at
FROM calendar_consultation_once o
WHERE o.end_at > UTC_TIMESTAMP()
  AND EXISTS (SELECT 1 FROM calendar_consultation_once_blocker b
              WHERE b.once_id = o.id AND b.fingerprint IS NOT NULL);
```

Swap outside office hours and tell the affected counsellors beforehand.

### Public mail-link origins

`PublicUrlStartupValidator` checks these before any bean is created and reports
every problem in one message, so a missing set costs one restart, not six.
Each must be an absolute `http(s)` origin with a host, no user info, and no query or fragment.
Outside the `local` and `testing` profiles, template hosts (`your-domain…`,
`example.com/.org/.net`) are refused as well
([ORISO-Helm#368](https://github.com/OpenResilienceInitiative/ORISO-Helm/issues/368)).

| Variable | Used for |
|---|---|
| `APP_BASE_URL` | enquiry/welcome/inactivity mails, tenant links, OTP URL derivation |
| `SYSTEM_NOTIFICATION_FRONTEND_BASE_URL` | supervisor-added notice, SMTP test mail |
| `DPA_SIGN_FRONTEND_BASE_URL` | DPA signing link (forwarded to a Träger) |
| `MAGIC_LINK_FRONTEND_BASE_URL` | magic-link login mail |
| `ACCOUNT_INVITE_APP_FRONTEND_BASE_URL` | app-level invite accept link |
| `ACCOUNT_INVITE_ADMIN_FRONTEND_BASE_URL` | tenant-admin and counsellor onboarding links, Admin panel links |

`PASSWORD_RESET_FRONTEND_BASE_URL` and `PASSWORD_RESET_ADMIN_FRONTEND_BASE_URL`
stay optional: blank keeps self-service password reset switched off. A value
that is set must still pass the same shape check.

None of them falls back to another. An environment where App and Admin share one
host sets the same origin in each variable.

`SPRING_DATASOURCE_URL` is required too, but the local path gets it from
`run-local-remote-db.sh`, not from `config.env`. A value in `config.env`
overrides it, because the script sources that file after its own exports.

### The two HMAC secrets

Both pseudonymize an identifier that would otherwise be readable by anyone with
database or log access: a consultant id in message-count statistics, and a
room/user pair in MatrixRTC call-policy denial logs. Both reject a blank value
rather than falling back to a default, because a shared or empty key would make
the pseudonymization decorative.

Locally any random value works — `openssl rand -hex 32`. Keep them distinct from
each other and from `service.encryption.appkey`; that independence is what stops
one leaked secret from unmasking the other purpose. In a real deployment
`MATRIXRTC_CALL_POLICY_HMAC_SECRET` must match the platform-wide MatrixRTC
secret, or correlation ids stop lining up between the services that log them.

### The migration settings

`SchemaMigrationGuard` refuses a deployment that would run against a schema
nobody migrates or verifies. The reasoning, the escape hatch and how to audit an
environment are in [`schema-migrations.md`](schema-migrations.md).

For local work the shipped example sets `SPRING_LIQUIBASE_ENABLED=false` with
`ORISO_MIGRATIONS_EXTERNALLY_MANAGED=true`, because the documented local setup
talks to the **remote dev database**, which the deployed dev UserService
migrates. A laptop running Liquibase against it would apply changesets — and in
time the seed/demo changesets — to a database the whole team shares, and an
interrupted run would leave `DATABASECHANGELOGLOCK` held against the real
deployment. Against a database only you use, set `SPRING_LIQUIBASE_ENABLED=true`
and drop the escape hatch.

`SPRING_JPA_HIBERNATE_DDL_AUTO` must stay `validate` either way. That check is
the one that catches an entity change nobody wrote a changeset for, so the guard
accepts no other value — `update` and `create` let Hibernate alter the schema
behind Liquibase's back, and `none` skips the comparison entirely.

### Upgrading personal reminder delivery (#1844)

The default `PERSONAL_REMINDER_OPAQUE_CLAIMS_ENABLED=false` supports a rolling
upgrade from legacy schedulers. With appointment encryption off, each new
delivery records both the legacy start and the opaque claim. Both scheduler
generations therefore recognise deliveries made by the other.

1. Before rotating the statistics secret, pin its **current bytes** in an
   independently managed per-environment secret and expose it as
   `PERSONAL_REMINDER_HMAC_SECRET`. This preserves existing feed and delivery
   identities. A compatible pod without this setting uses the statistics
   secret during the initial upgrade.
2. Deploy all claims-aware replicas with the switch off. Confirm the previous
   image has stopped on every scheduler, including terminating pods, and that
   in-flight deliveries have drained. Now enable
   `PERSONAL_REMINDER_OPAQUE_CLAIMS_ENABLED=true` in a second rollout.
   This mode requires the pinned secret and supports appointment encryption.
3. After the second rollout and a complete successful scan, require this
   count to be zero, including reminders for disabled channels:

   ```sql
   SELECT COUNT(*) FROM personal_reminder
   WHERE push_start IS NOT NULL OR mail_start IS NOT NULL;
   ```

Roll forward with a claims-aware release once conversion begins. Rolling back
to a legacy scheduler can resend push and email. Enable appointment field
encryption in a third rollout only after the zero count. Configuration can
validate the switch combination but cannot verify that an operator completed
the earlier rollouts. Before the first encrypted write, gracefully drain and
stop every UserService process that cannot read encrypted fields, including
HTTP traffic, background jobs and terminating replicas. The normal rolling
strategy alone permits those processes to overlap. The chart uses
`Recreate` on first encryption activation. Once every serving replica can
decrypt, set `userService.appointmentEncryption.readersReady=true` to restore
normal rolling updates. Once encrypted fields exist, keep encryption enabled
and use a release that can decrypt them.

If appointment encryption is already active, drain all legacy schedulers before starting
the new image directly in opaque mode. Existing backups retain plaintext
markers until expiry.

After all replicas use the pinned reminder key, the statistics secret can
rotate independently. Retain the reminder key across deployments and
restores. Changing that key itself requires migrating existing identities.

### Rolling out the appointment statistics (#1880)

`APPOINTMENT_STATISTICS_ENABLED` (default `true`) switches the job that counts
settled appointments into the counsellor statistics' counters. A counted
appointment carries a mark, and every later cancellation, reschedule or kind
change takes it out of its counter again. Pods from before #1880 do not know the
mark: if one of them cancels an appointment a new pod has already counted as
held, the counter keeps it as held and the cancellation is never counted.

1. Deploy the first release with #1880 with `APPOINTMENT_STATISTICS_ENABLED=false`
   and `APPOINTMENT_RETENTION_DRY_RUN=true` (the default). The statistics stay
   correct meanwhile: they count every appointment not in a counter from its row.
   Keep retention in dry run: with the statistics job off, a real retention run
   deletes every uncounted appointment past its period at once, and its count is
   lost with the row.
2. Once no pod of the old release is running, set `APPOINTMENT_STATISTICS_ENABLED`
   to `true` (or remove it). The backfill then walks all settled appointments
   not counted yet (cancelled, or scheduled and already ended; later ones are
   counted once they end), over one or more runs. Appointments of tenants with
   statistics switched off, and of sessions without a tenant, are only marked and
   never get a counter. Appointments of a tenant whose switch cannot be read stay
   uncounted, are marked as held back (`stat_held_since`) and are retried by
   later runs: while the TenantService is unreachable, when a page runs out of
   its tenant-lookup budget (`appointment.statistics.switch-lookup-budget`,
   default 20 s), and for good for a tenant the TenantService no longer knows. A
   scheduled run stops after `appointment.statistics.max-run-duration` (default
   one minute) or 500 pages of up to 200 appointments, and the next one carries
   on. The time limit is checked between pages, not during a page, so a slow
   page can take a run past it. At start-up with
   `APPOINTMENT_RETENTION_RUN_ON_STARTUP=true`, a real
   (`APPOINTMENT_RETENTION_DRY_RUN=false`) retention run first walks the settled
   appointments without that time limit (up to 100,000 pages), before the pod
   reports ready: a large backlog delays readiness accordingly. If the start-up
   run fails, the pod logs "Appointment retention (start-up): run failed" and
   starts anyway; the daily run retries. After a database restore, check for
   this line before the restored data is used.

   This start-up count is best-effort, and the purge runs after it whatever it
   reached. It counts nothing while `APPOINTMENT_STATISTICS_ENABLED=false`, and
   the purge then deletes uncounted appointments at their normal period. A
   failing page ends it ("Appointment statistics: page … of this run … failed"),
   an unreadable statistics switch leaves that tenant's appointments uncounted
   ("Appointment statistics: … settled appointments held back because their
   tenant's statistics switch could not be read"), and the page cap can stop it
   ("Appointment statistics: start-up recording stopped after … pages"). The
   purge keeps an uncounted appointment for the statistics grace
   (`APPOINTMENT_RETENTION_STATISTICS_GRACE`, default 7 days, from
   when it was first held back), so these are recovered as long as a later run
   reads them within that grace. The grace applies only to appointments marked
   as held back (`stat_held_since` set, which only an unreadable statistics
   switch does). An uncounted appointment that was never marked, for example one
   a failing page or the page cap left unread, gets no grace of its own: it is
   due once it is older than its period plus the statistics grace plus
   `APPOINTMENT_RETENTION_UNCOUNTED_CAP` (default 30 days), with the defaults
   127 days after a scheduled appointment and 67 days after a cancelled one. The
   next real purge then deletes it, and its count may not be recoverable. This
   bound is intended (product owner decision, ADR-042: retention comes first).
3. Only once the statistics have caught up set `APPOINTMENT_RETENTION_DRY_RUN=false`.
   Caught up means a full day in which none of these lines was logged:
   "Appointment statistics: run stopped at its limit", "Appointment statistics:
   page … of this run … failed" and "Appointment statistics: … settled
   appointments held back". Each of them leaves appointments uncounted, and a
   real purge deletes an uncounted appointment once its grace has run out, with
   its count.
4. Rolling back after step 2, and only while appointment encryption has never
   been switched on. Once `APPOINTMENT_ENCRYPTION_ENABLED=true` has sealed a row
   (any `key_version` set in `session_appointment`, `calendar_move_proposal`,
   `calendar_colleague_appointment`, `calendar_blocker`,
   `session_appointment_summary`, `calendar_group_appointment` or
   `agency_invite_link`), do not roll back to a release before #1880:
   a sealed row's plaintext columns are empty, so it leaves sealed
   appointments out of its lists and fails converting them. This release has no
   way back to plaintext: switching encryption off leaves sealed rows sealed,
   and reading them then fails (`AppointmentEncryptionListener`). After sealing,
   recover by rolling forward to a fixed release with #1880, with encryption on
   and the same master keys.

   Without sealed rows, the old release ignores the counters and counts the
   rows, so its statistics are right. Before rolling forward again, reset the
   counting, because the old release changed appointments without updating their
   marks. First make sure no recorder is running: no pod with
   `APPOINTMENT_STATISTICS_ENABLED=true` (or unset) may be up during the reset.
   Otherwise such a pod can count an appointment right after the reset, an old
   pod can then cancel it, and that counter stays wrong, because repeating steps
   1 and 2 does not reset it again.

   ```sql
   START TRANSACTION;
   UPDATE session_appointment_summary s
     JOIN (SELECT session_id, COUNT(*) AS counted
             FROM session_appointment
            WHERE stat_recorded = b'1' AND status = 'SCHEDULED'
              AND (stat_consultant_id IS NULL OR stat_consultant_id <> 'deleted')
            GROUP BY session_id) r ON r.session_id = s.session_id
     SET s.appointment_count = GREATEST(0, s.appointment_count - r.counted);
   DELETE FROM consultant_appointment_stat;
   UPDATE session_appointment
     SET stat_recorded = b'0', stat_consultant_id = NULL, stat_held_since = NULL
     WHERE stat_consultant_id IS NULL OR stat_consultant_id <> 'deleted';
   COMMIT;
   ```

   Run all three statements in this one transaction and `ROLLBACK` if any
   fails: counters deleted without their marks reset would leave the marked
   appointments in neither the counters nor the row count. Rows marked `deleted`
   belong to deleted counsellors and must stay out of every counter. The first
   statement takes the appointments about to be unmarked out of their
   conversation's summary (`SessionAppointmentSummaryWriter.add` counted each one
   that took place); without it, the summary endpoint would add them again as
   not yet counted, and the next recorder run would add them to the stored count
   a second time. What stays in `appointment_count` is the contribution of
   appointments the retention job already deleted, which no row can restore.
   Two limits: an appointment the old release cancelled after it was counted as
   taken place is no longer `SCHEDULED`, so it stays in its conversation's count;
   and `last_date` is left as it is (the recorder only ever moves it later), so
   it can name such an appointment's day until a later one is counted. Then repeat
   steps 1 to 3, with retention back in dry run. The next run counts everything again from the rows.

   The reset changes history: an appointment is counted again under the
   counsellor its conversation has at that moment, not the one it was first
   counted for. After a handover, the earlier counsellor's statistics lose those
   appointments and the current one's gain them. Appointments the retention job
   has deleted since are gone for good, with their counts.

### Rolling out the free-text encryption (#1947)

The release with #1947 also seals a group appointment's times, kind and title,
a move proposal's reason, and a direct link's name and notes. No mixed versions,
and no rollback past this release: a pod from before #1947 does not read the new
columns, so it leaves sealed group appointments (their `start_time`, `end_time`
and `kind` are empty) out of its lists and may fail on an empty kind or start.
Deploy it with no old pod running alongside it, and once a row is sealed, roll
forward only, with encryption on and the same master keys.

## Adding the next required variable

All three variables in #1099 slipped through because nothing tied a new startup
guard to the example file. `ConfigEnvExampleContractTest` now does: it fails the
build when a guard in `src/main/java` names an environment variable that
`config.env.example` does not declare.

It finds them by convention — the message ends `must be set (THE_ENV_VAR)`, as
in:

```java
throw new IllegalStateException(
    "statistics.message-count.hmac-secret must be set (STATISTICS_MESSAGE_COUNT_HMAC_SECRET)");
```

So a new guard needs three things: that message shape, a placeholder line in
`config.env.example`, and a row in the table above. The cluster side is separate
— see [ORISO-Helm#272](https://github.com/OpenResilienceInitiative/ORISO-Helm/issues/272).

### Dedicated backend identities

Backend calls use two separate confidential clients. Human password and OTP
login keeps the existing app client. A missing backend secret, reuse of a
backend client for the app, or reuse of the same secret for both backends stops
startup. There is no fallback to the old technical or admin passwords.

**For developers — source configuration and rollout dependencies:**
```text
IDENTITY_TECHNICAL_CLIENT_ID=backend-technical
KEYCLOAK_BACKEND_TECHNICAL_CLIENT_SECRET=<separately provisioned technical client secret>
KEYCLOAK_CONFIG_ADMIN_CLIENTID=backend-admin
KEYCLOAK_BACKEND_ADMIN_CLIENT_SECRET=<different separately provisioned admin client secret>
KEYCLOAK_BACKEND_ADMIN_SERVICE_SUBJECT=<actual backend-admin service-account UUID>

Technical calls: IdentityAuthentication.loginService(clientId, clientSecret).
Admin REST: client_credentials using backend-admin; no admin username/password.
Trusted user exchange: administrative token acquired via backend-admin and pinned
to its subject, azp, expiry and otp-config-admin realm role; tokens with technical
or realm-admin are rejected. Original app client and requested_subject exchange
contract retained.

Deploy reviewed matching Keycloak client/role and Helm configuration first.
Read actual service-account subjects in each existing realm and keep incoming
helper subject/client/role checks pinned to those actual values. Fresh import
UUIDs do not prove an existing realm uses the same subjects. Provision secrets
outside source; do not commit or log them. Verify all consumers before disabling
legacy technical/admin accounts. No shared deployment is implied by this patch.
```
