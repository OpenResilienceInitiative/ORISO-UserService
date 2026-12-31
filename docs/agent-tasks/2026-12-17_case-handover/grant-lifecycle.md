# Temporary case access

The application decides who may see the case. Matrix enforces whether a room
member can reply. Removing application access cannot erase history a device
has already decrypted.

| Decision | Responsible code | What must remain true |
| --- | --- | --- |
| Interpret reason settings | CaseHandoverReasonRules | Prefer explicit consent, preserve historical flags and labels, apply the 180-minute fallback only for advice, and reject unsupported approval roles. |
| Decide live grant facts | CaseHandoverTransitions | Explicit type precedes the legacy reason. A temporary grant is due at the exact expiry timestamp. A missing expiry does not invent a deadline. |
| Authorize and persist | CaseHandoverService | Tenant scope, consent, ownership checks, request locks and transaction boundaries remain here. Reading a grant never confers ownership. |
| Join and revoke | CaseHandoverRoomAccess | Record rollback work for newly joined members. Preserve standing members. A failed read-only change aborts the grant. Check for a newer grant before and after removal. |
| Recover delayed work | CaseHandoverMatrixRepairService | Use the same time boundary. A newer ended grant or matching operation can still supersede old work. Keep those checks separate from live access. |

The four parts of #1454 share the existing HTTP and persistence contracts.
There is no new endpoint, migration, configuration or notification channel.
The candidate search and the separate notification changes remain outside this
refactor.

## Local verification

Use a clean checkout and Java 21. For MariaDB, set the documented integration
variables to a disposable database. Use Docker for the Synapse fixture. Keep
test data local. A skipped suite does not count as a successful verification.

```sh
./mvnw -B -Dtest='CaseHandover*Test,TenantAdminCaseHandover*Test,TenantCaseHandover*Test,*SessionAppointment*Test,*CalendarMoveProposal*Test,AbsenceAppointmentCancellationTest,RealNameDisplayGuardTest' test
./mvnw -B -Dtest=CaseHandoverReasonPolicyAuthorizationIT,CaseHandoverReasonsEndpointIT,CaseHandoverWithdrawAuthorizationIT,CaseHandoverRequiredConsentMailIT surefire:test@integration-tests
./mvnw -B -Dtest=CaseHandoverTakeoverMatrixMariaDbIT,CaseHandoverLeaveAdminPowerMariaDbIT,CaseHandoverStatusHttpMariaDbIT surefire:test@integration-tests
./mvnw -B -Dtest=CaseHandoverCoAccessHttpSynapseIT surefire:test@integration-tests
```

Review consent policy round trips and inherited restrictions separately from
room behavior. Confirm the read-only recipient can read but cannot post, the
owner can reply, objection closes access and delayed recovery preserves a newer
grant. Browser key sharing and post-deployment checks require separate evidence.
