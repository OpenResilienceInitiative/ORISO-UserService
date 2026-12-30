#!/usr/bin/env python3
"""Opt-in Java 21 mutation sample for #1992. Only write mutants in a disposable build."""

import argparse
import shutil
import subprocess
import tempfile
import time
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "de/caritas/cob/userservice/api/service"
TRANSITIONS = "CaseHandoverTransitions"
REPAIR = "CaseHandoverMatrixRepairService"
RECOVERY = "CaseHandoverPowerRestoreTest"
DATABASE = "CaseHandoverPowerRestoreMariaDbIT"
SUITES = [
    TRANSITIONS + "Test",
    "CaseHandoverServiceTest",
    REPAIR + "Test",
    REPAIR + "AdminPowerTest",
]

# One source change per fresh fork. Match exactly once or stop on source drift.
MUTATIONS = {
    "expiry": (TRANSITIONS, "!expiresAt.isAfter(now)", "expiresAt.isBefore(now)"),
    "opt-out": (TRANSITIONS, "status == Status.GRANTED_PENDING_CLIENT_OPTOUT", "false"),
    "legacy": (
        TRANSITIONS,
        "recordedType : accessType(reasonCode)",
        "recordedType : AccessType.TAKEOVER",
    ),
    "withdraw": (TRANSITIONS, "request.setStatus(Status.WITHDRAWN);", ""),
    "audit": (TRANSITIONS, '"ACCESS_EXPIRED"', '"ACCESS_GRANTED"'),
    "generation": (REPAIR, "task.getGeneration() == generation", "true"),
    "attempts": (
        REPAIR,
        "task.setAttemptCount(task.getAttemptCount() + 1);",
        "task.setAttemptCount(task.getAttemptCount());",
    ),
    "join": (
        REPAIR,
        "return hasActiveAccess(task) || leaveOrConfirmAbsent(task, memberToken);",
        "return true;",
    ),
    "owner": (
        REPAIR,
        "return raisePowerWhileStillOwner(task);",
        "return !raisePowerWhileStillOwner(task);",
    ),
    "strict": (REPAIR, "!eventAt.isBefore(attemptAt)", "eventAt.isAfter(attemptAt)"),
}


def affected_suites(name, suites):
    # Exercise each rule at its closest boundary. The service owns withdrawal coverage.
    if name == "withdraw":
        return ["CaseHandoverServiceTest"]
    if MUTATIONS[name][0] == TRANSITIONS:
        return [TRANSITIONS + "Test"]
    selected = [s for s in suites if s.startswith(REPAIR) or s == RECOVERY]
    if name == "strict" and DATABASE in suites:
        selected.append(DATABASE)
    return selected


def run(build, command):
    with (build / "run.log").open("w") as log:
        result = subprocess.run(command, cwd=build, stdout=log, stderr=subprocess.STDOUT)
    return result.returncode


def check(build, ok):
    if not ok:
        print((build / "run.log").read_text()[-3000:])
        raise SystemExit("Invalid run. Check compilation, test errors and suite discovery.")


def reports(build, suites):
    files = sorted((build / "target/surefire-reports").glob("TEST-*.xml"))
    tests = [ET.parse(file).getroot() for file in files]
    check(build, {t.get("name").split(".")[-1] for t in tests} == set(suites))
    check(
        build,
        all(
            int(t.get("tests")) and not int(t.get("errors")) and not int(t.get("skipped"))
            for t in tests
        ),
    )
    return tests


def pilot(build, suites, names):
    for directory in ("src", "api", "services", ".mvn"):
        shutil.copytree(ROOT / directory, build / directory)
    for file in ("pom.xml", "mvnw", ".swagger-codegen-ignore"):
        shutil.copy2(ROOT / file, build / file)
    mvn = ["./mvnw", "-B", "-ntp"]
    start = time.monotonic()
    check(build, run(build, mvn + ["test", "-Dtest=" + ",".join(suites)]) == 0)
    baseline = reports(build, suites)
    count = sum(int(t.get("tests")) for t in baseline)
    print(f"baseline: {count} passed in {time.monotonic()-start:.1f}s", flush=True)
    cp = baseline[0].find("./properties/property[@name='java.class.path']").get("value")
    coverage = ET.parse(build / "target/site/jacoco/jacoco.xml")
    classes = build / "target/classes"
    killed = 0
    for name in names:
        tick = time.monotonic()
        selected = affected_suites(name, suites)
        expected = sum(
            int(t.get("tests")) for t in baseline if t.get("name").split(".")[-1] in selected
        )
        target, old, new = MUTATIONS[name]
        file = target + ".java"
        source = (build / "src/main/java" / PACKAGE / file).read_text()
        if source.count(old) != 1:
            raise SystemExit(f"{name}: expected one matching site")
        line = source[: source.index(old)].count("\n") + 1
        site = coverage.find(
            f"./package[@name='{PACKAGE}']/sourcefile[@name='{file}']/line[@nr='{line}']"
        )
        with tempfile.TemporaryDirectory(dir=build) as temp:
            mutant = Path(temp) / file
            mutant.write_text(source.replace(old, new))
            # Restore every class (including nested classes) before the next mutant.
            original = Path(temp) / "original"
            shutil.copytree(classes / PACKAGE, original)
            check(
                build,
                run(
                    build,
                    [
                        "javac",
                        "--release",
                        "21",
                        "-parameters",
                        "-cp",
                        cp,
                        "-d",
                        str(classes),
                        str(mutant),
                    ],
                )
                == 0,
            )
            shutil.rmtree(build / "target/surefire-reports")
            result = run(build, mvn + ["-o", "surefire:test", "-Dtest=" + ",".join(selected)])
            shutil.rmtree(classes / PACKAGE)
            shutil.copytree(original, classes / PACKAGE)
        tests = reports(build, selected)
        check(build, sum(int(t.get("tests")) for t in tests) == expected)
        failures = [
            case.get("name")
            for t in tests
            for case in t.findall("testcase")
            if case.find("failure") is not None
        ]
        check(build, bool(result) == bool(failures))
        if failures:
            killed += 1
            outcome = "KILLED " + failures[0]
        elif site is None:
            outcome = "SURVIVED (coverage unknown)"
        elif int(site.get("ci")) == 0:
            outcome = "NO COVERAGE"
        else:
            outcome = "SURVIVED (line reached, inspect inputs and assertions)"
        print(f"{name} {expected} tests {time.monotonic()-tick:.1f}s {outcome}", flush=True)
    print(f"{killed}/{len(names)} killed in {time.monotonic()-start:.1f}s")
    return killed == len(names)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--before", action="store_true", help="run only the four original suites")
    mode.add_argument(
        "--mariadb", action="store_true", help="also check the strict mutant on MariaDB"
    )
    parser.add_argument("--only", choices=MUTATIONS)
    args = parser.parse_args()
    suites = SUITES if args.before else SUITES + [RECOVERY]
    if args.mariadb:
        suites.append(DATABASE)
    with tempfile.TemporaryDirectory(prefix="handover-") as directory:
        success = pilot(
            Path(directory),
            suites,
            [args.only] if args.only else list(MUTATIONS),
        )
    raise SystemExit(0 if success else 1)
