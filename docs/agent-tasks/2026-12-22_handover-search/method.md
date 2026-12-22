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
  p50 and p95 within each run. Warm p95 is observation 38 of 40 in sorted
  order, connection-cold p95 is 19 of 20. A few slow calls can therefore
  move either result substantially. A single first observation has no
  distribution. No time threshold gates CI.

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

## Local environment and commands

The baseline adds the harness to dev without changing production code.
Use the same Java, Maven, image and host for all four isolated forks. The
Cloud workspace used a temporary Maven proxy setting and a JDK extracted
from the Temurin image because the preinstalled Java 21 was a JRE. No
repository configuration was changed.

```text
dev 12c87855a64c18f5c125ee84b6c731d9fbc8f45a
A   dev with the benchmark only
B   A with the three search files and corresponding tests from this PR
Debian 13, 4 CPU quota, 16 GiB cgroup memory, Docker 28.4.0
Temurin JDK 21.0.13.1, Maven wrapper 3.9.15, Spring Boot 4.0.8
Hibernate 7.2.24.Final, MariaDB Connector/J 3.5.10, Testcontainers 1.21.4
MariaDB 10.11.20 (mariadb:10.11)
sha256:c337adf7a93246ddfda55015e45c8c7a0c7cb04674e4fcde7f8c471dd4f1cf71
```

From the PR head, with Java 21 and Docker ready,
run one check of the optimized version with the following commands.
The benchmark has its own class name and opt-in flag. The mandatory H2
suite discovers every unassigned `*IT` and rejects skipped tests.

```bash
./mvnw -B -ntp clean test-compile
./mvnw -B -ntp surefire:test \
    -Dtest=CandidateSearchMariaDbBenchmark -Dcandidate.benchmark=true \
    -DargLine="-Xms1g -Xmx2g -Duser.timezone=UTC"
```

To reproduce the paired runs with the original benchmark class name,
create two clean worktrees. Run the measurement outside coverage. Use
`surefire:test` after compilation to avoid repeating source generation.
Both local builds started clean. Pin both worktrees to the same measured
revision. Later changes on dev are excluded from both sides.
All output redirection below is local. Only the numeric candidate records
should be shared, since infrastructure logs can contain connection details.

```bash
set -e
out=$(mktemp -d)
base=12c87855a64c18f5c125ee84b6c731d9fbc8f45a
pr_base=7c260a792a7d9a03731f76a07b420efbdc43bf12
measured_head=79697c2b7afe71610f255d9033a96e825811188b
tests=src/test/java/de/caritas/cob/userservice/api/service
git worktree add --detach "$out/A" "$base"
git worktree add --detach "$out/B" "$base"
for file in CandidateSearch{Dataset,MariaDbIT}.java; do
  git show "$measured_head:$tests/$file" >"$out/A/$tests/$file"
done
git diff "$pr_base" "$measured_head" -- src | git -C "$out/B" apply -
for tree in A B; do
  (cd "$out/$tree" && ./mvnw -B -ntp clean test-compile) >"$out/$tree.build" 2>&1
done
for run in A1 B1 B2 A2; do
  (cd "$out/${run:0:1}" && ./mvnw -B -ntp surefire:test \
      -Dtest=CandidateSearchMariaDbIT -Dcandidate.benchmark=true \
      -DargLine="-Xms1g -Xmx2g -Duser.timezone=UTC") >"$out/$run.log" 2>&1
done
python3 docs/agent-tasks/2026-12-22_handover-search/summarize.py \
    "$out"/{A1,B1,B2,A2}.log >"$out/results.csv"
```

Use Python 3.10 or later. Each `CANDIDATE` line carries size, case, phase,
three durations in nanoseconds (endpoint, selection, projection), projected
rows, SELECT count, rows read, Matrix calls and Agency calls. The summary
preserves the observed min–max range whenever a counter varies. It requires
four successful runs and the full sample counts. The separate `check`
records are correctness checks and do not enter the percentiles.

## Larger pool control

To check whether results hold with less pressure on the 16 MiB default
InnoDB buffer pool, repeat both orders with 256 MiB in identical disposable
containers. Keep the same data, JDBC connection pool and production code.
Use the same benchmark class on both sides. The benchmark checks the
configured pool size before inserting data.
After retaining the first request separately, discard ten calls, then
measure 120 warm calls. Keep these figures separate from the first series.

```bash
for run in A3 B3 B4 A4; do
  (cd "$out/${run:0:1}" && ./mvnw -B -ntp surefire:test \
      -Dtest=CandidateSearchMariaDbIT -Dcandidate.benchmark=true \
      -DargLine="-Xms1g -Xmx2g -Duser.timezone=UTC" \
      -Dcandidate.largePool=true -Dcandidate.cold=0 \
      -Dcandidate.runs=120 -Dcandidate.warmup=10) >"$out/$run.log" 2>&1
done
python3 docs/agent-tasks/2026-12-22_handover-search/summarize.py --control \
    "$out"/{A3,B3,B4,A4}.log >"$out/control.csv"
```

## Confirmation on the PR base

Repeat the default series in a fresh directory with `base=$pr_base` and
`measured_head=3c8124031c02637f13cdf305c017bce6b1eb380c` after setting
the revisions above. This revision added the counter checks and preceded
the rename from `CandidateSearchMariaDbIT` to `CandidateSearchMariaDbBenchmark`.
This keeps both sides on `7c260a792` including the later migrations. The
new run labels A1, B1, B2 and A2 are local to [confirmation.csv](confirmation.csv).
Do not pool these observations with the earlier results.

The final harness checks counter limits after stopping the timer. These
are guards for the synthetic population, allowing even the original query
plan on either side. Budget four SELECTs for the reader, one projection,
one lookup per 200 room IDs and per 500 secondary-topic candidates, and
two page queries if the page has rows. In every ten cases, two rooms need
a membership check and one needs an orphan check. The original scan checks
additional topics for 20% of cases for the ordinary reader, 79% for the
narrow reader and none for the unassigned reader.

Allow eight logical reads per candidate for the initial scan, joins, sorting
and page details, plus a full `chat` or `session_topic` scan per batch.
Each table has one row per ten cases in each of two status sets. This
conservative allowance accommodates the different MariaDB plans observed
on identical fixtures. It catches gross increases in work without setting
a production limit or a latency threshold.

## Diagnostic profiling

The first pair of series used the earlier dev (`cbc21c3b1`) with the topic
prefilter and blank projection changes. The broad name query had worse
p95 in both orders at both buffer sizes. This prompted a separate Java
Flight Recorder check and the final short-circuit change. The published CSVs
are the reruns from clean builds on the newer dev, with all changes applied.

For the diagnostic only, use the benchmark fixture at 10,000 rows per
status set and the `text` scenario. The two forks used the 256 MiB pool,
10 warm-ups, 100 warm observations, the full-page and privacy checks, and
the JVM option below. No timings from these forks enter the main tables.

```text
-XX:StartFlightRecording=settings=profile,filename=search.jfr
```

Sum the weights of `jdk.ObjectAllocationSample` events under
`CaseHandoverCandidateSearch.select`, `matchesCandidateQuery` or
`findHandoverCandidates`, counting each sample once. Before short-circuiting,
stacks containing `UsernameTranscoder` accounted for 7.74 GB out of 11.44 GB.
Afterwards the corresponding figures were 0.45 GB out of 3.81 GB. These
are sampling estimates over the forks, sensitive to stack attribution and
JIT compilation. They do not measure retained heap. The isolated endpoint
p50 went from 169 to 144 ms and p95 from 253 to 260 ms. The allocation
improvement alone gives no basis for claiming a tail latency improvement.
