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
The worker must restore the replacement power level.

## Pilot design and evidence

The table reports the repeat on `12c87855a`. The ticket describes the strict mutant from #1960 but does not list the other nine edits.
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
| expiry | Require expiry strictly before now | killed 39.2 | killed 46.4 |
| opt-out | Omit provisional grants from granted access | killed 34.7 | killed 28.3 |
| legacy | Treat missing access type as takeover | killed 48.0 | killed 29.2 |
| withdraw | Leave the request status unchanged | killed 77.5 | killed 90.9 |
| audit | Record a grant on expiry | killed 42.4 | killed 44.8 |
| generation | Accept a result from any generation | killed 73.2 | killed 172.4 |
| attempts | Leave the attempt counter unchanged | killed 61.9 | killed 146.6 |
| join | Skip the access recheck after joining | killed 55.9 | killed 85.3 |
| owner | Invert the result of the guarded power raise | killed 46.2 | killed 73.4 |
| strict | Require the event to be strictly later | survived 65.0 | killed 147.9 |

**Before.** All 489 baseline tests passed in 438.9 s. The full run took 983.6 s
including the build and detected 9/10. Both original repair suites passed the strict
mutant (49 tests). JaCoCo recorded 0/12 instructions and 0/6 branches in `atOrAfter`.
This was missing execution. There was no reached survivor to attribute to weak assertions.

**Red.** In an isolated copy with `eventAt.isAfter(attemptAt)`, only parameter row 2
(zero seconds) failed on each database. Mockito reported an unexpected login and restore.
The initial five cases on each database had one assertion failure, zero errors and zero skips.
An earlier fixture attempt failed on MariaDB's mandatory audit timestamps. Those setup
errors were excluded. The final fixture supplies the timestamps before insertion.

**Green.** The original implementation passed all 501 tests, including the same six
on H2 and MariaDB, in 569.2 s with the build. The full `--mariadb` pilot detected 10/10
in 1,436.4 s. The strict fork ran 61 tests. The formerly unexecuted method now has
12/12 instructions and 5/6 branches covered. The nullable resolution is exercised.
The remaining branch would require a null creation date on a task, which the schema
forbids. The table shows wall time per mutant including compilation and a new test JVM.
Other builds shared this machine, so the timings are indicative only.

## Two additional review checks

The initial five H2 cases passed both faulty variants in separate disposable copies. The six-case suite caught each fault with one assertion failure and no test errors.
The ten-mutant sample above stays fixed for comparison.

1. In `atOrAfter`, replace `eventAt != null && attemptAt != null` with
   `eventAt == null || attemptAt != null`. A missing resolution now blocks a valid restore.
   The new fourth parameter row detects the missing Matrix calls.
2. In `recordResult`, replace the generation filter with the following code in a test copy.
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

With a fresh copy for each change, run the focused test as follows. The local probes used
the pilot's javac and Surefire approach to avoid recompiling unrelated classes.

```sh
./mvnw -B test -Dspotless.check.skip=true -Dtest=CaseHandoverPowerRestoreTest
```

## Regression checks on dev

```sh
# dev 12c87855a, including the review additions
./mvnw -o -B -ntp package -Dspring.test.context.cache.maxSize=8 -Dtest='*Test,CaseHandoverPowerRestoreMariaDbIT'
# 12,145 unit tests and 6 MariaDB cases, 0 failures, 0 errors, 0 skipped (28:28)
# dev 1c53d4481
./mvnw -o -B -ntp clean package -Dtest='CaseHandover*Test,CaseHandoverPowerRestoreMariaDbIT'
# 714 tests, 0 failures, 0 errors, 0 skipped (13:51)
python3 scripts/ci/check-no-test-quarantine.py
git diff --check origin/dev
```

These counts overlap. Both package builds passed the configured Spotless check.
Offline Maven commands assume a warm dependency cache. Omit `-o` on a fresh machine.
The handover files and build configuration remained unchanged through `7c260a792`.
The mutation runner stays opt-in. The existing CI selection and production sources are unchanged.

## Local environment and limits

```text
Initial dev cbc21c3b1c61abbd989e8e6ca380e48ad74c9088
Pilot repeat 12c87855a64c18f5c125ee84b6c731d9fbc8f45a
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

The four new paths avoid the existing files under review for #1959 and #1454.
PR #2003 changes both classes targeted by the pilot. All ten source matches were unique
on that snapshot. In a separate export of its head with only the two new test classes
copied in, the following compatibility check passed. After the review additions, the
updated test was recompiled against the same snapshot and the same selection passed
again using Surefire. No branch was merged.

```sh
# PR #2003 at 9ea7b46241fc41084f1254bf6072e25fe9f2b412
./mvnw -B -ntp -o test -Dtest='CaseHandoverPowerRestoreTest,CaseHandoverPowerRestoreMariaDbIT,CaseHandoverGrantRulesTest,CaseHandoverTransitionsTest,CaseHandoverMatrixRepairService*Test,CaseHandoverServiceTest'
# Initial 506 passed (04:50). After review 508 passed, 0 failures, 0 errors, 0 skipped (03:15).
```
