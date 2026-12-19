# Case handover search and workflow boundaries

## Problem and scope

A counsellor waiting for agency display names can hold a database read transaction open.
Candidates must still respect department membership, private-chat exclusions, the state of
handover requests and the Matrix read gate. The search contract is missing from the provider
specification. Keep the existing endpoints, authorization rules, data model and deployment.

## Plan

1. Exercise both HTTP prefixes and compare the documented defaults, page limits and response with
   the existing controller. Keep the handwritten mapping out of the generated server interface.
2. Measure the transaction state at the scope, page, latest request, Matrix and Agency boundaries.
   Keep the selection and DTOs in one repeatable read. Resolve agency names afterwards.
3. Isolate workflow rules and notification delivery. Check status and audit outcomes, consent,
   idempotency, notification order and rollback using synthetic cases.
4. Verify with the focused unit tests and the existing MariaDB HTTP test locally.

## Decisions

* `GET /users/case-handover/candidates` and the `/service` alias use the existing handwritten
  controller. The provider documents the canonical path and marks the operation `x-internal`
  to suppress a second mapping in the generated Spring interface. Bearer authentication and
  counsellor authorization apply to both paths. A blank query matches all eligible rows.
  The defaults are offset 0, count 15 and archived false. Negative offsets and counts outside
  1–200 return 400. The total includes every match before paging, even on an empty page.
* `CaseHandoverService.searchCandidates` suspends an ambient transaction. A read-only
  repeatable-read transaction covers the validated caller, projected cases, members-only
  exclusions, department topics, ordered page, latest request state and DTO mapping.
  `CaseHandoverCandidateSearch` reads secondary topics in batches of 500. The scan still
  considers the whole eligible projection in memory. The page size limits how many sessions
  are fully loaded and how many agency IDs the directory receives.
* `CaseHandoverScope` evaluates agency and topic together. The transaction captures the
  requester’s Matrix ID and only those page entries eligible for team access. After commit,
  one joined-room lookup confirms membership before the service releases the result.
  Neither external call holds the search transaction open. Unavailable or missing
  membership confers no team read access. Copy only the scalar request status, access type
  and expiry during the read. Check the clock after both external calls so a co-access
  grant that expires while waiting cannot appear valid. A thrown membership lookup aborts
  the search before agency enrichment. An otherwise eligible locked row is metadata only.
* After the membership gate, the service sends distinct agency IDs from the returned page to the
  existing tenant-scoped directory. Only the name is copied back. Directory failure leaves
  the ID and the original access decision intact. No directory call is needed for an empty page.
* The recipient picker uses the same repeatable read boundary. The query requires an
  current agency link, an active account and at least one of the case's main or secondary
  topics. The topic must belong to that agency or have no agency on a legacy assignment.
  A database existence check avoids fetching each colleague's full topic collection.
  The service excludes absent colleagues and the owner and copies the response fields.
  Only after commit does it request the agency name. An empty selection skips the lookup.
  Offering the case still rechecks the recipient and current eligibility.
* `CaseHandoverTransitions` pairs status and audit outcome for consent and checks withdrawal
  and expiry. The orchestrator still validates actors and policy, owns locks, performs Matrix
  changes and compensation, persists decisions and schedules mail.
* `CaseHandoverNotifications` retains event keys and recipients. Offer events and takeover
  cards follow commit in registration order. A rollback discards those callbacks. Other
  timeline writes stay in the transaction and co-access cards keep their original timing.
  Delivery failures are isolated. Warnings use the exception class without exception text,
  identifiers or stack traces.

## Red, green and refactor evidence

| Check | Red observation | Green observation |
| --- | --- | --- |
| Provider path | The new Python test failed because the GET operation was missing. | The published parameters, response schema and security match the controller. |
| Candidate read | Three of 46 focused tests failed before the change. The directory saw an active transaction, an ambient write transaction leaked into the read, and a throwing membership check still reached the directory. | All 46 passed after separating the read from enrichment. The resource and commit assertions use Spring transactions over H2. |
| Membership boundary | The first extraction still held a database connection while asking Matrix, with and without a caller transaction. | Both variants observe commit, membership, then agency. The caller transaction resumes afterwards. |
| Recipient selection | The directory saw an open transaction with and without an ambient transaction. The authenticated MariaDB fixture prepared 15 statements for one eligible person and 74 for 20. | The directory call follows commit. The same probe prepared 8 statements for one and 8 for 20, including request setup. The regression test bounds growth instead of relying on a fixed statement count. Colleagues with two matching topics appear once. Deleted accounts, inactive links and a matching topic at another agency are excluded. |
| Direct reassignment | A notification warning exposed the synthetic session ID and provider error. | The warning retains only the failure type and the reassignment stays saved. |
| Consent, withdrawal and notification timing | In an isolated test copy, swapped consent audit labels, weakened withdrawal guards and early delivery triggered six assertions in seven cases. | All seven passed with the original rules. After the candidate extraction the combined 53 tests passed. |
| Many topics | 20 visible colleagues caused Hibernate to materialize 73 topic entities, including 50 for an unrelated agency. | No topic entities loaded. A legacy secondary match qualifies. A missing or unrelated topic does not. |
| Expiry during lookup | A 30-second grant looked valid after a 30- or 31-second directory call. | A controlled clock verifies expiry at the deadline, a valid grant at 29 seconds and independent team access at 31 seconds. |
| Expiry | Replacing inclusive expiry with strict expiry in a test copy failed both exact-boundary cases, including a legacy grant. | Explicit and inferred co-access expire at the deadline. Extended grants, takeovers and settled requests are unchanged. |
| Notification privacy | Injected delivery failures exposed a stack trace and a synthetic session ID and exception message in warnings. | The other recipient still received the event. All seven direct transition and notification cases passed. |
| Shared list row | The schema required two names with no matching JSON properties. | Dropping those names lets the shared type represent session candidates and chat-only rows. The controller still returns the same DTO. |

The deliberate mutations checked test sensitivity during extraction. They were never applied
to the working branch. The boundary check also covers the intermediate extraction.

## Verification

The local run used Java 21 and JUnit Platform 6. Changed sources were recompiled with
`javac --release 21` against isolated copies of the project build outputs and dependency
classpath. This avoids repeating a full build for each test cycle. Use the normal Maven
commands below for a clean checkout.

```bash
python -m unittest discover -s tests/contracts
./mvnw -B -Dtest=CaseHandoverServiceTest,CaseHandoverControllerTest,CaseHandoverTransitionsTest,CaseHandoverNotificationsTest,CaseHandoverPolicyHttpContractTest,CaseHandoverEmailNotificationTest,RealNameDisplayGuardTest test
./mvnw -B -Dtest=CaseHandoverStatusHttpMariaDbIT test
```

For the last command, point `LIQUIBASE_IT_DB_URL`, `LIQUIBASE_IT_DB_USERNAME` and
`LIQUIBASE_IT_DB_PASSWORD` at a disposable empty MariaDB 10.11 database as in the repository's
MariaDB workflow. The test is skipped without the URL. It applies the real Liquibase changes,
exercises the security chain and service through MockMvc and uses synthetic fixtures. JWT
decoding, tenant lookup, Matrix membership and the agency directory are test doubles.

These checks establish ordering and access behavior. They do not measure production latency,
test live remote services or change routing.

Initial checks against the isolated checkout based on `db97e00ae7511ad7225f5969615695bb52187ec8`
passed, including 500 service, controller, policy, email and display-name tests, seven direct
transition and delivery tests, 15 Python contract tests and five MariaDB HTTP tests. The HTTP
tests include both prefixes, 401 and 403 responses, the team read gate, tenant-aware directory
access after the read and fallback to ID-only agencies.

The subsequent integrated run passed all 456 checks across `CaseHandoverServiceTest`,
`CaseHandoverStatusHttpMariaDbIT` and `TenantsIT`. This includes the sixth MariaDB HTTP
test for the recipient chooser and a cross-tenant room change. Exercise the exact provider
limits with the [list request review](../../adr-drafts/ADR-US-1959-list-request-limits.md)
when checking the combined API diff. The isolated generator comparison below applies to
the initial handover change only.

OpenAPI Generator 7.17.0 produced the same `ConsultantSessionListResponseDTO`,
`ConsultantSessionResponseDTO` and `UsersApi` sources as the baseline after excluding generated
timestamps. The no-argument DTO constructors are preserved. With the base spec and its relative
references in a separate checkout, the compatibility check also passed without exemptions.

```bash
oasdiff breaking "$BASE/api/userservice.yaml" api/userservice.yaml --flatten-allof --fail-on WARN
```
