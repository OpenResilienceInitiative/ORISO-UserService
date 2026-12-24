---
name: verify
description: Verify an ORISO-UserService (or sibling Java service) change or QA-internal issue end to end before claiming it works. Use after any code change in the backend, before opening or updating a PR.
---

# Verify ORISO backend changes

Also applies to AgencyService, TenantService and ConsultingTypeService.

Goal: evidence that the API behaves as the issue's **Goal** says.

## 1. Tests

```bash
mvn -B test -Dtest='<ChangedClass>Test'      # while working
mvn -B test                                  # once before the PR
```

`mvn test` does not run `*IT` tests (they need `mvn verify`).
Use the installed `mvn`: `./mvnw` downloads Maven from Maven Central, which answers 429 in cloud sessions.
For a bug, write the test first and watch it fail without the fix.

## 2. Call the running API on the local stack

Starts the four Java services, Admin, Keycloak and databases from your sibling checkouts, including your uncommitted change.
The runner lives in `ORISO-Docs/services-local-setup` (read its README).

```bash
(dockerd >/tmp/dockerd.log 2>&1 &)           # cloud sessions only, if `docker ps` fails
export ORISO_WORKSPACE_ROOT=<folder holding the ORISO-* checkouts>
export MVNW_REPOURL=https://maven-central.storage-download.googleapis.com/maven2   # cloud sessions only
R=$ORISO_WORKSPACE_ROOT/ORISO-Docs/services-local-setup/run-oriso-local.sh
"$R" doctor --json
ORISO_READY_TIMEOUT=900 "$R" start all    # 5 to 10 minutes; run it in the background
"$R" status
"$R" stop all
```

- Shell variables do not survive between tool calls: set them again in each call.
- One stack per machine. A second agent on the same machine would share it, and its `stop all` stops yours (isolation variables: section 1 of the runbook).
- Logs: `$ORISO_WORKSPACE_ROOT/.oriso-local/*/logs/<service>.log`. Read the first `APPLICATION FAILED` or `IllegalStateException`.
- `port ... is occupied` right after a stop: wait one minute.
- Call the gateway and check status code, body and database row:

  ```bash
  T=$(curl -s --noproxy '*' http://localhost:8080/realms/online-beratung/protocol/openid-connect/token \
    -d grant_type=password -d client_id=app -d username=local-admin -d password=local-only-admin | python3 -c 'import json,sys;print(json.load(sys.stdin)["access_token"])')
  curl -s --noproxy '*' -H "Authorization: Bearer $T" http://localhost:8088/service/useradmin
  ```

  Writing requests also need the CSRF header and cookie (see `application-dev.properties`).
- The only human user is `local-admin`. Counsellor and advice-seeker behaviour is **not** verified by calling with this admin token.
- Not covered by this stack: chat (Matrix), calls, outbound mail delivery, DPA signing, custom registration flows.

## 3. QA internal: check what Dev serves

Dev runs merged `dev`. Confirm the PR is merged. There is no version readout for the services here, so say whether you could confirm the deployed version. Then exercise the behaviour through the UI with the Frontend or Admin `verify` skill (`--live`).
Sign-in: `test-access session open oriso/dev/<account>` with a `ready` account. Delete the state folder when done. Never change passwords or settings for good.

## 4. Report

Each acceptance criterion: PASS, FAIL or NOT VERIFIED, plus where it ran and the request and response that show it (no tokens, passwords or personal data).
Never write PASS for something you did not watch.
