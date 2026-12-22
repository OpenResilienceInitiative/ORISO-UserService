# Reproducing the candidate search measurement

## What the timer includes

Call `CaseHandoverController.searchCandidates` directly for the default 15 rows.
The timer covers the controller method, the Spring service proxy, validated caller
lookup by ID, the repeatable-read selection, DTO creation, commit and enrichment.
Authentication is replaced with a fixed identity and a real consultant repository
lookup. This excludes the servlet filters, HTTP transport and JSON serialization.
The numbers describe local server work for one sequential caller. They do not
predict production network latency or throughput under concurrency.

* The selection interval starts as the validated consultant lookup returns and
  ends at the transaction's before-commit callback. It includes scope construction
  and `CaseHandoverCandidateSearch.select`. The projection is timed inside that
  interval around the Spring Data repository call, including transfer and hydration.
  Percentiles of nested intervals cannot be subtracted to compute a residual.
* The JPA slice runs the master Liquibase changelog with dev and seed contexts,
  validates the schema and enables multitenancy. Each fork starts its own local
  MariaDB container. A one-connection pool pins the before/after
  `SHOW SESSION STATUS` probes to the session doing the work. `Com_select`
  counts database SELECTs, excluding transaction control and the probes.
  `Rows_read` counts logical table rows the server read, including repeated
  reads. It differs from both disk reads and the number of Java projections.
* Count Matrix joined-room and Agency directory invocations at their service
  boundaries. Both are local doubles with no artificial latency. The Matrix
  double reports one joined room. A separate outage check returns unavailable
  membership and throws during directory lookup. Assert no team read and
  id-only agencies in that case. Unhandled exceptions and mismatches fail the
  run. Keep failed logs out of the timings and investigate before rerunning.
* For every size and scenario, retain the first observation separately. Only
  the first request of a fork is also the first call in that JVM. For 20
  connection-cold observations, evict the physical connection before the
  counter probe. Connection establishment is outside the timer. The JVM,
  query plans and InnoDB buffer pool can be warm. Discard five warm-ups,
  then take 40 measurements on the reused connection. Use nearest-rank
  p50 and p95 within each run. A single first observation has no distribution.
  No time threshold gates CI.

## Fixture and independent checks

Grow the same synthetic population from 100 to 1,000 to 10,000 **per status
set**, with the same number of archived cases alongside the active ones.
The caller belongs to tenant 7. A foreign session and an unrelated centre
are negative controls. Check an owned case separately after the timed runs.
All usernames of advice seekers are encoded with the production transcoder.
Every block of ten has a newer timestamp than its predecessor. Sort newest
blocks first and ascending ID within a block.

| Final ID digit | Case |
| --- | --- |
| 0 | Members-only chat, only these askers match `restricted` |
| 1 | Orphaned internal group |
| 2 | Wrong department |
| 3 | Matches only via an additional topic |
| 4 | Owner in another tenant, private names hidden |
| 5 | Team case |
| 6 | Completed case in the active set |
| 7–9 | Ordinary cases, including topic 3 on IDs ending in 09 |

The ordinary reader covers topics 1 and 3. Expect 70% eligible, including
the foreign owner's case. Check the first page, last 15 rows, exact end
offset and archive. The mixed-case full-name query with surrounding spaces
matches 60%. Separate checks search for each hidden name component and
username. Verify the complete ordered IDs of ordinary, archived and text
results in pages of 200 outside the measurements. The narrow reader has
only topic 3 and matches 1%, with and without decoded username search.
The unassigned reader has the same centre and no topics. Both the restricted
search and the unassigned reader must yield zero results. Assertions on each
timed response cover ordered IDs, counts, totals, name fields, internal-name
fallback, agency, team read and remote call counts.
