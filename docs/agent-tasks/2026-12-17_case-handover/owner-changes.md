# Keeping the responsible counsellor able to reply

A failed database assignment must leave the incoming counsellor at their previous
room level. A reclaim must restore the returning owner even if the only privileged
cover is a supervisor. An old cleanup must never use the new owner's token to
lower that owner to reader.

## Decisions

1. **Assignment (#1898).** Validate identities and join before saving. Keep the
   promotion as a short-lived operation in memory. Execute it after the existing
   transactional ownership update returns, under a fresh ownership check. For
   marked rooms, the existing after-commit handler may have already promoted the
   new owner and lowered the old one. Recognize this success without using the
   old token again. A refusal invokes the existing revision-checked compensation
   before removal, mail or supervision. A competing assignment wins.
2. **Reclaim (#1897).** The set of people who may authorize recovery differs
   from the set of people to lower. An active supervisor present in the room can
   restore posting rights while retaining their own level. Read the actual room
   thresholds used by takeover.
3. **Concurrent cleanup (#1851).** Lock the session row in an independent
   transaction for promotion, recovery and peer self-demotion. Match owner,
   Matrix identity, room and ownership revision. A different revision also
   catches an A to B to A transition. Ordinary lower-powered colleagues keep
   the existing cheaper path. A marked case with a joined but muted owner and
   no sufficiently privileged colleague can attempt Matrix admin recovery.
   Read the level back. Report incomplete work if recovery fails.

## Limits and operations

No distributed transaction spans MariaDB and Matrix. The join can precede a
failed save. In particular a standing member must keep their membership.
A process exit between a commit and room updates can require reconciliation.
A server administrator may be unable to restore a room where no eligible
member can change levels. Check the existing repair job and room state if an
owner stays muted. Do not retry an obsolete assignment by hand.

Sensitive writes hold one session row during the Matrix operation. Monitor
lock waits and Matrix latency on the same case during rollout. Different cases
do not share a global lock. No schema, HTTP or configuration change is required.

## Reproduction

Use Java 21 and disposable services with synthetic users. Run the MariaDB suite
with the repository integration environment and Redis configured. The Synapse
suite starts its own containers. Check skipped counts before accepting a run.

```sh
./mvnw -B -Dtest='TeamSession*Test,AssignSession*Test,MatrixSessionAssignmentGatewayTest,SessionOwnership*Test,CaseHandover*Test,MatrixTeamSessionRoomAccessTest' test
./mvnw -B -Dtest=CaseHandoverTakeoverMatrixMariaDbIT,SessionOwnershipMariaDbIT,CaseHandoverLeaveAdminPowerMariaDbIT,CaseHandoverStatusHttpMariaDbIT surefire:test@integration-tests
./mvnw -B -Dtest=AgencyPasswordFreeSynapseIT,CaseHandoverCoAccessHttpSynapseIT surefire:test@integration-tests
```

The regression suite injects a failed save and a refused promotion, changes
the owner between discovery and the lock, changes only the revision, and uses
a second MariaDB connection to attempt a competing NOWAIT lock. The real
Synapse team scenario sends messages as the owner, reader and supervisor.
