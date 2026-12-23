# Faster, resilient session lists

Counsellors need to see their conversations even if a topic name is unavailable. A page of ten results used to wait for work on every accessible group chat. A team conversation could also appear several times when the same person was its owner, participant and supervisor.

## How a page is built

1. `ConsultantSessionReader` and `ChatListService` query only the keys, room links and fields needed to decide visibility and order. The personal view includes assigned and supervised cases in progress or done. The team view includes team cases, participations and active supervisions. The existing exception for accepted anonymous live chats of other tenants still requires direct assignment. The viewer's tenant context is restored after the read.
2. The reader deduplicates session IDs and applies the members-only and missing-room rules. The two IDs in a group participation have different meanings. `chat_id` identifies the technical session. `series_id` identifies the group chat.
3. `ConsultantConversation` matches a session and chat in the same Matrix room before counting or slicing. The session supplies the activity date and the chat supplies the current owner. Standalone chats use their start time. Activity sorts newest first. On the same activity date, order in-progress cases first, then other cases, then standalone chats. Use ascending IDs within each group. When several cases share a room, list and direct reads both attach the chat to the in-progress case, with the lowest case ID breaking a tie. Enquiries keep their existing repository order.
4. Only the selected IDs are expanded. Queries repeat the access predicates and verify the room before attaching its contents. A revoked or moved row is omitted. In that race, `total` describes the original selection, while `count` is the actual number returned. The next request recomputes both.
5. The visible page shares rosters, agency links, public owner names and participant profiles. The mapper performs no lookups. A members-only profile read across tenants cannot populate an ordinary chat. Legacy chats without a roster use active agency moderators. Client-facing participant names never fall back to real names. Only visible counsellor chats can mint missing invite tokens.
6. Markers, Matrix membership and optional topic names are added to the result. The team response takes the same path once. The topic cache distinguishes method, viewer tenant and supported language. On a failed catalogue read, the counsellor keeps the IDs and gets one warning and one increment of `userservice.session.list.topic.failures` per affected list. The next request can retry. Authorisation failures remain outside that fallback.

The asker's chat reads use both agency links and direct assignments, and recheck those links before returning details. Calendar admission remains a live check. The asker's existing error contract for the topic service is unchanged.

## Regression evidence

The baseline was `db97e00ae`. The table includes further regressions found and reproduced during review. Counts describe the named layer only. The numeric limits in tests count calls or SQL statements, so they do not depend on runner speed.

| Case | Failing observation | Passing contract |
| --- | --- | --- |
| 100 sessions with a topic, simulated timeout | 100 attempts | One catalogue read, next request can recover |
| Team list, three sessions | Six topic resolutions, an upstream 502 could escape the second pass | One resolution, no second pass |
| Topic cache | Two return types could collide and different tenants could share entries | Separate list and map, tenant and language, no cached exception |
| 1,000 visible chat series passed to the reader | 3,000 individual roster reads | Five batches of 200, one shared agency lookup |
| Same owner on 1,000 legacy rows | 1,000 username lookups | One per distinct username in the response |
| 1,000 different owner IDs | One username lookup per owner | Five queries for public names, no full accounts |
| 21 series, 20 visible, two participants per visible series | 106 Hibernate statements | At most five for candidate and chat detail reads |
| Direct lookup of 20 sessions with 20 distinct askers and counsellors | 42 SQL statements each for the ID and room paths | At most two statements including session data |
| Opening four live chat requests | Six statements including four separate guest reads | At most two statements including all four guests and session data, verified on both H2 and MariaDB |
| Opening 401 requested live chat IDs | One unbounded ID query | Read the assigned topics once. Check access on batches of 200, 200 and one ID. An error in the second batch restores the original tenant and fails the read without a partial result |
| 20 candidate cases for handover and 20 cases for a single asker | 42 SQL statements for the candidate details, 23 for the asker | Both use the same detail loader, at most two statements per group of 20 |
| Tenant filter on, same agency in two tenants | A native query returned the other tenant’s session to the service | Scoped query sees only its tenant. Explicit cross-tenant read requires an individual grant |
| 20 appointment rooms | One admission request per room | Batched seat and join checks. An ambiguous appointment binding grants nothing |
| Direct lookup of a reused room | Two invitations could be generated even though only one chat was returned | Check the current roster, then keep the newest visible chat before creating an invitation |
| Ongoing case shares a room with a completed or archived case | A lower ID could take the chat, owner and invitation away from the ongoing case | Prefer the ongoing case in both the paged list and the room lookup, even when both cases have messages on the same day |
| Session plus an unrelated chat with the same room ID | The asker’s session could bring in the other chat | Retain the session and apply the same chat and calendar checks as on the main list |
| A chat edited during invite creation | An ordinary topic update wrote an older null value back | JPA writes the token on insert only. A committed backfill survives the concurrent edit |
| Asker with three owners, linked both ways | 11 Hibernate statements | At most five, one result per chat |
| Team owner who also participates and supervises | Duplicate rows and incorrect total | One session ID before pagination |
| Revocation between selection and details | An obsolete link could return chat data | Access rechecked for both assignment and agency, stale linked rooms skipped |

The SQL budgets in `ChatMembersOnlyMariaDbIT` use the real Liquibase schema, Hibernate and MariaDB. External agency requests, Matrix, invite-token generation and the separate public-name query are outside the five-statement chat budget. The owner-name test checks one statement for three distinct IDs, no loaded account entities, the public name of an active account and no name for a deleted account.

The standalone roster migration test starts with only a legacy participant table. Loading every
membership query there failed because that fixture has no Chat entity. It now uses the same
Spring Data JPA implementation for participant reads and versioned updates, and verifies that
recording and accepting intents never consults session membership. Both migration tests passed.
The calendar collision and real membership queries are exercised in `ChatMembersOnlyMariaDbIT`.

### Hidden rooms and failed lookups

The single-room endpoint previously caught every exception and returned 204. Propagating
every denial instead caused the existing rejection history scenario to return 403 for a
stranger. It must reveal as little as an empty result. Two service tests also detected
user and session IDs in the exceptions sent to the logger.

`AskerSessionNotVisibleException` identifies a row the caller cannot see. The single-room
endpoint returns an empty 204 and never retries a chat with the same numeric ID in this
case. A real miss still allows the chat fallback. The same denial remains forbidden for
batch reads and writes. Separate tests retain 403 for missing permissions and a sanitised
error for unexpected failures. The owner still sees the rejected conversation in both
history views. No upstream error body or identifier is needed to report a denial.
The 89 rejection integration cases and 62 service and controller tests passed together.

## Enquiry pages and counts

A 23-row list requested at offset 5 used to start at row zero. Offset 30 repeated the last three entries. Both enquiries now use the requested row offset in SQL. Registered enquiries sort by creation time descending and ID ascending. The anonymous queue puts the oldest first with ID ascending for ties. An out-of-range request returns no rows. Personal and team archives now use the same ID tie-breaker.

The consultant-only `GET /conversations/consultants/enquiries/counts` returns the registered and anonymous totals in one non-cacheable response. The two aggregates reuse the feed predicates and the same presence cutoff. The registered query stays in the caller's tenant. Only the anonymous queue reads across tenants, restricted to assigned topics. It excludes cases in cleanup. A registered guest with a legacy postcode can appear in both feeds. The registered aggregate counts that overlap so the badge can use `uniqueCount` without fetching case details.

| Situation | HTTP response | Client behaviour |
| --- | --- | --- |
| Both counts available | 200 with both numbers and `uniqueCount` | Use the distinct total. A confirmed zero clears the badge. |
| One aggregate fails | 200 with `available=false` on that feed and no distinct total | Show a confirmed subtotal where useful. Never turn a missing count into a confirmed empty queue. |
| Scope or both queries fail | 503 | Keep the prior value and retry at the next refresh. |
| Older UserService | 404 or 405 | The updated Frontend can use the two existing feeds during rollout. |

The two queries have separate transaction boundaries so that the second can still work when the first fails. A case changing between the two reads can temporarily change the badge. The number is a navigation aid. A fresh permission check applies when opening or accepting a case. Never reuse this response for authorization.

Opening a live chat uses the same topic, status, modality and cleanup rules as the queue. An entry can age out between display and click. The hold cutoff therefore applies to the page and badge only. `GuestRegistrationTypeQueriesContract` checks both sides of that boundary and rejects ordinary requests even if the account name resembles a guest.

Four unused consulting-type and registration-based queue selectors and a superseded single-status query were removed. The series deletion method still uses `series_id`. Removing the unused deletion by `chat_id` avoids treating an older session reference as a series ID.

## Contracts and operating checks

* Deploy the Frontend that splits large refreshes before enforcing the [new request limits](../../adr-drafts/ADR-US-1959-list-request-limits.md) on installations with large queues. Review the 13 OpenAPI maximum changes and verify integrations and exports. The old feeds stay available.
* `ApiRouteContractIT` starts the application, checks the published operations and their aliases, and compares additional endpoints with the [explicit route list](../../api-handwritten-routes.md). It exercises anonymous, wrong-role, valid and oversized requests. Missing authentication and an empty collection have distinct responses. Use the identity provider for logout.
* The Agency Admin client declared six referenced schemas twice. Removing the redundant object types cleared six generator errors. All 53 generated Java files compared equal after normalizing the generation timestamp.
* The runtime image upgrades the existing Ubuntu login defaults and password packages and checks their patched versions during the image build.
* Inspect aggregate list duration, row count and correlation IDs. Do not log room identifiers, usernames, chat topics or upstream response bodies. Check the [gateway route](../../agency-service-route.md) before considering any network cutover.
* Keep handover permission checks separate from display data. See the [transaction boundaries and tests](../2026-12-17_case-handover/TDD.md).

The Spring MVC response writer also logged a synthetic session topic at DEBUG under the dev, staging and testing profiles. `SessionListLoggingTest` reproduces this with a real MVC response and checks the four packaged profiles. The shared properties keep Spring Web, the MVC method handlers, RestTemplate and HTTP logging at INFO. Logging overrides in a deployment need separate review. The changes do not suppress application-level aggregate timings.

### Client compatibility

The packaged UserService directory client called a local AgencyService with a freshly migrated database. For 205 agencies in the caller's tenant, one soft-deleted, the client read pages 1, 2 and 3 in ascending ID order, both with and without deleted rows. The active count was 204 and a second tenant's three agencies stayed hidden. A separate exercise used the packaged UserService and its runtime image with two accounts, two languages and a simulated tenant-specific catalogue. Four cold reads made four catalogue requests. Forty concurrent repeats made none. Both enquiry count pairs agreed with their lists.

## Indexes and rollout

The nine additive indexes are in `db/changelog/changeset/20261217_consultant_list_indexes/changeSet.xml`. They support selection by agency, by participant, by room, by active supervisor, by active agency membership and by session for supervision markers. Additional lookups cover session room IDs, group appointment chat IDs and open enquiries by topic. Keeping ordinary and members-only chat selection as two disjoint branches lets MariaDB start at the viewer's links.

A local synthetic database had 50,000 rows each in chat, chat agency, session, supervision and consultant agency, plus 23,333 group participations. With the indexes present, a combined OR still examined 50,000 chats. The split query returned the same 22 IDs via 20 agency links and 12 viewer participations. The plan made 14 plus 12 chat primary-key probes. The reverse supervision lookup read three matching keys instead of scanning 50,000 rows. Three selected rooms in a 50,000-row session table and three selected chats in a 50,000-row appointment table each went from a table scan to three matching rows. These observations use MariaDB `ANALYZE` and `ANALYZE FORMAT=JSON` on synthetic data. They are separate from HTTP latency.

A second fixture had 50,000 sessions, 4,545 of them unassigned and new, across 17 tenants and 113 topics. With a single topic and agency, the registered count examined 61 session rows instead of 4,545. The anonymous count examined 40 instead of 4,545. Both counts were identical. The plan combined the new topic index with the agency index already present. A separate tenant index did not reduce those reads and was left out.

### Room changes and concurrent departures

In the MariaDB contract suite, accepting an enquiry and replacing its room could deadlock with a counsellor leaving the agency. InnoDB showed that the departure held a shared lock on the old room index entry while waiting for the session row. Acceptance already held the row and needed to update that index entry. H2 did not reproduce it.

Both departure reads still acquire a shared lock and respect the tenant filter. `TRIM(room) <> ''` excludes null and blank rooms by itself. The additional `IS NOT NULL` made a range scan on the mutable room index possible. Removing it kept the agency index eligible and excluded the room index from the range candidates. The MariaDB regression test uses the optimizer trace of the actual queries. It replaces an approximation that only checked whether an agency index was available. The failing transaction race passed 20 consecutive runs after the fix.

1. Budget for metadata locks, disk space and write latency. Run the regular migration and deploy the updated UserService. Eight changesets run by default. Existing pods must never see the ninth index while serving departure requests.
2. Confirm that all older instances and their transactions have drained. Add `session-room-index` to the existing Liquibase contexts for one migration, for example `SPRING_LIQUIBASE_CONTEXTS=prod,session-room-index` in production. Keep the environment's original context. Check that `idx_session_matrix_room` exists on `session(matrix_room_id)`. Measure list latency, writes, deadlocks and topic failures. The direct room lookup improvement above requires this index.
3. Before bringing back an older version, remove the opt-in from the rollout configuration and roll back the room index with the updated changelog. Removing the context alone leaves the index in place. Review the rollback SQL and verify that `20261217-idx-session-matrix-room` is the last applied change before using a one-change rollback. If there are later changes, coordinate a targeted migration. Confirm the index is absent before resuming old writers. The other eight indexes can remain in place.

The local migration check uses both packaged changelogs against an empty MariaDB 10.11.20 database with the production context and no demo data. The baseline has 374 changesets. Eight more bring it to 382, and explicit activation brings it to 383. The check compares the index definitions and a sample chat across updates and rollbacks. Thirteen SELECT controls returned identical results with and without the nine indexes.

These page reads stay inside the UserService. The read path still collects and sorts the eligible lightweight rows in memory to return an exact total across both sources. Optional enrichment and full entity loading scale with the page. A catalogue timeout can still cost one upstream wait. There is no cross-request outage suppression or production capacity claim.

## Retire invitation writes from lists

The compatibility default allows a rolling upgrade. Newly persisted chats receive a token on insert. Older chats can still have a null token. The series ID (`group_chat_participant.series_id`) identifies the chat. The legacy `chat_id` column identifies a session, except for calendar rows, which do not convey session membership. These identifiers must remain distinct.

1. Deploy all writers on the compatible version. An older binary can still overwrite a freshly minted token when editing an unrelated field. The default `CHAT_INVITE_TOKENS_MODE=COMPATIBLE` runs no startup migration. On a list it locks only visible chats missing a token and reuses a concurrently issued token.
2. Run one instance with `CHAT_INVITE_TOKENS_MODE=AUDIT`. Read the aggregate missing count in startup logs. For an independent check run `SELECT COUNT(*) FROM chat WHERE invite_token IS NULL`. Never export the token column.
3. For nonzero counts, start one instance with `CHAT_INVITE_TOKENS_MODE=BACKFILL` and a positive `CHAT_INVITE_TOKENS_MAX_BATCHES` (default 10). Each ordered batch of up to 200 rows checks again under primary-key locks and commits separately. Monitor the remaining count and lock waits between runs. Restarting resumes from the remaining nulls. Existing links are preserved.
4. Only when all writers are upgraded and the count stays zero, roll out `CHAT_INVITE_TOKENS_MODE=READ_ONLY`. Startup rejects a nonzero count. A missing token introduced after startup is omitted and counted in a warning. A list does not attempt to repair it in this mode. Inspect the writer before another audited backfill.
5. For rollback, restore `COMPATIBLE` without clearing any tokens. Retire the compatibility code only after checking all installations. No migration mode or chart flag was enabled on a shared installation by this patch.

An isolated test restarted the packaged service against MariaDB with 201 missing invitations. The audit reported 201 and read-only startup refused the incomplete data. Two runs limited to one batch each left one and then zero missing invitations. Existing values stayed unchanged. Read-only startup then succeeded. A later null from a simulated old writer produced no invitation and the list left the database unchanged.

The Matrix return and DPA admission fixtures used to replace a newly issued token with a constant on a second JPA save. The insert-only mapping correctly ignored it, which made 22 checks submit a link that had never been issued. The fixtures now use the link returned on creation. All 78 return, admission, link and token tests passed together. The revoked-link check still rejects the wrong token before reading history.

## Concurrent writes

An independent real MariaDB suite exposed a tutorial progress race. Releasing the advisory lock before commit allowed a second writer to count too few scopes. Tutorial and legacy draft writes now use the same transaction-bound lock helper. It keeps the original per-user lock names on the Hibernate write connection through commit or rollback. The tutorial store repeats the existence check at `READ_COMMITTED`. Failed or unconfirmed database unlocks retire the connection. The test checks the lock from an after-commit callback and verifies that two simultaneous requests cannot both create a scope when only one slot is free.

This coordination requires the replicas to use the same MariaDB writer. The H2 fallback covers a single process only. During a rolling upgrade an old replica can still release its lock early. The fix neither deletes scopes nor retroactively reduces counts already over the limit.

### Local replica prerequisites

Two existing tests reproduced a false positive in the Java check. A failed home resolver
returned an empty string and the script silently selected `/bin/java` when that happened
to be Java 21. Extra tests covered a failed resolver that printed a path and a JVM options
notice before the version. Only a successful, non-empty resolution can override the selected
runtime now. The version check reads the release line without printing JVM options. This
applies to the local load scripts and does not change the server runtime.

```sh
python3 -m pytest -q tests/contracts tests/ci tests/load
```

### Post-merge regressions from #1959

On dev at cbc21c3b1, the initial five test classes had 15 failing cases out of 35
with the new assertions and paging fixtures. These include expectations about
outgoing requests. They represent four concerns. A separate Berlin run also
exposed incorrect timestamps for advice seekers.

- Compare chat ordering keys and returned timestamps in UTC, including the day
  clocks change in Berlin. Enquiry dates keep their calendar day at UTC midnight.
- Read agency IDs in ascending order. Each subsequent offset page repeats at
  least the previous final ID. Abort on inconsistent overlap, totals or order
  before using the list in a report or cascade. This costs some extra rows and
  cannot detect every concurrent change. A consistent snapshot would require
  support from AgencyService.
- Treat only an explicit zero from GET_LOCK as contention. A missing row or
  SQL NULL must propagate as a database error.
- Count lifecycle reads at the HTTP boundary. Human and mixed roles still go
  through locked admission. Only a purely technical account with no lifecycle
  record skips it. Check background reads separately from deliberate activity.

Run the focused checks from the repository root with Java 21. Use a disposable
MariaDB for the final command with the repository's integration settings.

```sh
./mvnw -B -Dtest='MariaDbNamedLockTest,SessionListTimeZoneTest,AgencyAdminServiceTest,AccountInactivityHttpTest,ConsultantChatEnricherTest,UserSessionListServiceTest,ConsultantSessionOrderTest,ConsultantSessionEnricherTest,ConsultantListPageTest,AccountInactivity*Test,AdminAgencyRelationServiceTest,ConsultantAgencyAdminServiceTest,TenantDeletionCascadeServiceTest,ChatListServiceTest,DatabaseMemberSetLockTest,TutorialProgressServiceTest,CustomLocalDateTimeTest' test
for zone in Europe/Berlin America/Los_Angeles; do
  JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -Duser.timezone=$zone" \
    ./mvnw -B -Dtest='SessionListTimeZoneTest,ConsultantChatEnricherTest,UserSessionListServiceTest,ConsultantSessionOrderTest,ConsultantListPageTest' surefire:test
done
./mvnw -B -Dtest=TutorialProgressServiceMariaDbReplicaIT,ChatMembersOnlyMariaDbIT surefire:test@integration-tests
```
