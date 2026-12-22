# Delayed Matrix power restoration · #1992 · v2.0.22

A delayed rollback could give a counsellor write access after a newer read-only grant if the
comparison stopped treating the same second as a tie. This is a regression test for an existing
safeguard. The original implementation already handles the tie.

## Reproduce locally

Use a JDK 21 on PATH and in JAVA_HOME, Python 3, Docker and the Maven wrapper. Run from the
repository root. The test data is synthetic. The MariaDB IT starts a disposable container.

```sh
./mvnw -B test -Dtest=CaseHandoverPowerRestoreTest,CaseHandoverPowerRestoreMariaDbIT
python3 scripts/case-handover-mutations.py --before
python3 scripts/case-handover-mutations.py --only strict --mariadb
python3 scripts/case-handover-mutations.py --mariadb
```

The pilot copies the build inputs into a temporary directory, runs a clean baseline and uses
its Surefire classpath to compile one changed Java file at a time. Each fork reads a fresh
set of reports. The runner restores the original classes between mutations. A missing or
ambiguous source match, a failed build, a test error, a skipped suite or a changed test count
invalidates a run. Only assertion failures count as kills. A surviving mutant gives a nonzero
exit status. For a survivor, check the baseline JaCoCo line counters first. A covered line
still needs inspection for missing inputs or an unobserved result.

## Case and oracle

The worker receives a real persisted POWER_RESTORE row after a rolled-back transaction and
a refused Matrix restore. The fixed clock includes 750 ms to exercise truncation to the grant
table's whole seconds. A separate expired co-access request was created earlier with a different
operation ID. Only its resolution time can supersede the repair. One second earlier must log in
as the owner and restore the member from -1 to 50. Equal or later must make no Matrix call.
A missing resolution also permits the restore. All four paths must retire the row.

A second delivery after success must do nothing. A failed worker attempt must retain the
row and timestamp, exclude it at exactly one minute and admit it a second later. A new
rollback for the same room and member must reuse the row, advance the generation and reset
the retry state. Neither success nor failure from the old generation may change the new one.
The worker must restore the replacement power level. If a newer ownership revision
committed in the meantime, the old repair must disappear without any Matrix call.

## Pilot design and evidence

The table reports the pilot on `7c260a792`. The ticket describes the strict mutant
from #1960 but does not list the other nine edits.
This is a reconstructed sample on current dev. The script contains the exact substitutions.
The sample is deliberately small and cannot estimate mutation coverage for the service.

The baseline runs CaseHandoverTransitionsTest, CaseHandoverServiceTest and both
CaseHandoverMatrixRepairService suites. Each mutant reruns the closest suites. The
transition tests cover expiry, the opt-out state, legacy classification and the audit result.
The service tests cover withdrawal. Both repair suites run for every recovery mutant.
The default pilot adds the H2 contract for recovery. With `--mariadb`, the migrated contract
runs in the baseline and again for the strict comparison.

| Mutant | Fault | Original suites (seconds) | With new tests (seconds) |
| --- | --- | ---: | ---: |
| expiry | Require expiry strictly before now | killed 26.6 | killed 50.9 |
| opt-out | Omit provisional grants from granted access | killed 19.0 | killed 40.0 |
| legacy | Treat missing access type as takeover | killed 18.4 | killed 37.5 |
| withdraw | Leave the request status unchanged | killed 45.2 | killed 79.1 |
| audit | Record a grant on expiry | killed 26.8 | killed 26.4 |
| generation | Accept a result from any generation | killed 28.2 | killed 106.8 |
| attempts | Leave the attempt counter unchanged | killed 33.2 | killed 71.2 |
| join | Skip the access recheck after joining | killed 66.0 | killed 94.1 |
| owner | Invert the result of the guarded power raise | killed 57.3 | killed 91.9 |
| strict | Require the event to be strictly later | survived 68.5 | killed 123.2 |

**Before.** All 489 baseline tests passed in 392.7 s. The full run took 783.2 s
including the build and detected 9/10. Both original repair suites passed the strict
mutant (49 tests). JaCoCo recorded 0/12 instructions and 0/6 branches in `atOrAfter`.
This was missing execution. There was no reached survivor to attribute to weak assertions.

**Red.** In an isolated copy with `eventAt.isAfter(attemptAt)`, only parameter row 2
(zero seconds) failed on each database. Mockito reported an unexpected login and restore.
The initial five cases on each database had one assertion failure, zero errors and zero skips.
An earlier fixture attempt failed on MariaDB's mandatory audit timestamps. Those setup
errors were excluded. The final fixture supplies the timestamps before insertion.

**Green.** The original implementation passed all 503 tests, including the same seven
on H2 and MariaDB, in 596.4 s with the build. The full `--mariadb` pilot detected 10/10
in 1,318.2 s. The strict fork ran 63 tests. The formerly unexecuted method now has
12/12 instructions and 5/6 branches covered. The nullable resolution is exercised.
The remaining branch would require a null creation date on a task, which the schema
forbids. The table shows wall time per mutant including compilation and a new test JVM.
Other builds shared this machine, so the timings are indicative only.

## Additional review checks

Three extra probes use isolated copies and stay outside the fixed ten-mutant sample.
Each probe survived the preceding H2 suite. Each added check then caught the fault
with one assertion failure and no test errors. Replay each change separately against
`CaseHandoverMatrixRepairService` in a fresh test copy.

1. In `atOrAfter`, replace `eventAt != null && attemptAt != null` with
   `eventAt == null || attemptAt != null`. A missing resolution now blocks a valid restore.
   The fourth parameter row detects the missing Matrix calls.
2. In `restorePowerUnlessSuperseded`, omit the comparison between session and task
   ownership revisions. A repair for an earlier revision now logs in and restores power.
   The test advances the committed revision but keeps the same room and owner to isolate it.
3. In `recordResult`, replace the generation filter with the following code.
   The old success still leaves the replacement row in place but dirty checking persists an
   extra attempt. Comparing every field after each stale result catches 1 instead of 0.

```java
.filter(task -> {
  if (repaired && task.getGeneration() != generation) {
    task.setAttemptCount(task.getAttemptCount() + 1);
  }
  return task.getGeneration() == generation;
})
```

The local probes used the pilot's javac and Surefire approach to avoid recompiling
unrelated classes. To replay a probe with Maven, format the edited copy and run the test.

```sh
./mvnw -B spotless:apply -DspotlessFiles='.*CaseHandoverMatrixRepairService.java'
./mvnw -B test -Dtest=CaseHandoverPowerRestoreTest
```

## Regression checks on dev

```sh
./mvnw -o -B -ntp clean package -Dspring.test.context.cache.maxSize=8 -Dtest='*Test,CaseHandoverPowerRestoreMariaDbIT'
python3 scripts/ci/check-no-test-quarantine.py
git diff --check origin/dev
```

On `7c260a792`, the build before adding the ownership-revision case passed 12,213 tests
with no failures, errors or skips (20:41). The seven-case results are in the pilot above.
See the PR for the final package and CI results. Offline Maven commands assume a warm
dependency cache. Omit `-o` on a fresh machine. The mutation runner stays opt-in.
The existing CI selection, build configuration and production sources are unchanged.

## Local environment and limits

```text
Initial dev cbc21c3b1c61abbd989e8e6ca380e48ad74c9088
PR base after refresh 7c260a792a7d9a03731f76a07b420efbdc43bf12
Temurin JDK 21.0.13.1 (eclipse-temurin:21-jdk), Maven wrapper 3.9.15
Docker Engine 28.4.0, Testcontainers 1.21.4, MariaDB 10.11.20 (mariadb:10.11)
Spring Boot parent 4.0.8, JaCoCo 0.8.10, Python 3.12
```

The cloud image supplied a Java runtime only. The build used the JDK from the container
image and a local Maven proxy setting. No repository configuration changed.

No approved credentials or live local connections were available for the shared SigNoz,
test mailbox or broker. Trace correlation, receipt in the test mailbox and shared queue
delivery remain unverified. Isolated Mailpit 1.31.3 and RabbitMQ 4.1.4 containers
passed readiness checks only. They are outside the repair workflow.

```sh
docker exec issue1992-mail /mailpit readyz
docker exec issue1992-broker rabbitmq-diagnostics -q ping
docker exec issue1992-broker rabbitmq-diagnostics -q check_running
docker exec issue1992-broker rabbitmq-diagnostics -q check_port_connectivity
```

The new tests use a Mockito Matrix gateway and real repositories. They cannot establish
Synapse token validity, remote power-level enforcement or eventual state after a network
timeout. Replaying a stale result is deterministic. It does not simulate concurrent workers
racing during remote I/O. There was no deployment or shared-environment change.

## Parallel work

The four new paths do not overlap files under review for #1959 or #1454.
PR #2003 changes both classes targeted by the pilot. All ten source matches were unique
on that snapshot. In a separate export of its head with only the two new test classes
copied in, the following compatibility check passed. After the review additions, the
updated test was recompiled against the same snapshot and the same selection passed
again using Surefire. No branch was merged.

```sh
# PR #2003 at 9ea7b46241fc41084f1254bf6072e25fe9f2b412
./mvnw -B -ntp -o test -Dtest='CaseHandoverPowerRestoreTest,CaseHandoverPowerRestoreMariaDbIT,CaseHandoverGrantRulesTest,CaseHandoverTransitionsTest,CaseHandoverMatrixRepairService*Test,CaseHandoverServiceTest'
# Final rerun with surefire:test and the same selection: 510 passed, 0 failures, 0 errors, 0 skipped (02:55).
```
