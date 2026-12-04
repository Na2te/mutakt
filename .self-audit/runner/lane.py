"""Judge runner mutants with the original Gradle tests and an external observer."""

import argparse
import csv
import hashlib
import json
import os
import platform
import subprocess
import sys
import tempfile
import time
from collections import Counter
from pathlib import Path
from xml.etree import ElementTree


VERSION = "0.2.2-SNAPSHOT"
REVISION = "f9702bc2bcb7227174caedba4bb38d2611553afd"
COMPILER_SHA = "524178f96c0a1c6d97ef099e77d8b30c7bdf55cb4c8c89a7cf87831421efa24a"
TOOLS = Path(__file__).resolve().parent
FIELDS = ["id", "active_id", "operator", "file", "line", "column"]
MODULE_COUNT = 912
PKG = "dev.mutakt.runner."
WITNESSES = {
    "ClassFingerprint": "ClassFingerprintTest", "ClasspathSnapshot": "ClasspathSnapshotTest",
    "DiagnosticTail": "TestRunMainDiagnosticsTest", "DiagnosticLimits": "FailureLogTest",
    "FailureLog": "FailureLogTest", "ForkedTests": "ForkedTestsTest",
    "GradleTestCommand": "GradleTestCommandTest", "JUnit4ClassFiles": "JUnit4SelectionTest",
    "JavaArgumentFiles": "ForkedTestsTest", "JavaArgumentFile": "ForkedTestsTest",
    "LockWatch": "WorkDirLockTest", "Main": "MainTest", "MutantCatalog": "MutantCatalogTest",
    "MutationReport": "MutationReportTest",
    "MutationRunner": "MutationRunnerTest,VerdictVerificationTest,ParallelVerificationTest",
    "NestedRunTempDirectory": "NestedRunTempDirectoryTest", "ProcessTree": "ForkedTestsTest",
    "RunTempDirectories": "NestedRunTempDirectoryTest", "TestFailure": "FailureIdentityTest",
    "TestResultFile": "TestResultFileTest",
    "TestRunMain": "TestRunMainTest,TestRunMainErrorTest,TestRunMainDiagnosticsTest",
    "WindowsFiles": "WorkDirLockTest", "WorkDirLock": "WorkDirLockTest",
}


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def write_json(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    tmp.replace(path)


def read_table(path):
    with path.open(encoding="utf-8-sig", newline="") as handle:
        return list(csv.DictReader(handle, delimiter="\t"))


def write_table(path, fields, rows):
    tmp = path.with_suffix(".tsv.tmp")
    with tmp.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fields, extrasaction="ignore", delimiter="\t", lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)
    tmp.replace(path)


def select_rows(catalog, pending, shard, shards):
    all_rows = read_table(catalog)
    rows = [r for r in all_rows if r["id"].startswith(":runner#")]
    if len(rows) != MODULE_COUNT or len({r["active_id"] for r in rows}) != MODULE_COUNT:
        raise ValueError("Expected exactly 912 independently mapped runner sites")
    if pending is not None:
        requested = [r["id"] for r in read_table(pending)]
        if len(requested) != len(set(requested)) or set(requested) - {r["id"] for r in all_rows}:
            raise ValueError("Invalid or duplicate reference ID in pending plan")
        keep = set(requested)
        rows = [r for r in rows if r["id"] in keep]
    rows.sort(key=lambda r: int(r["id"].split("#")[1]))
    return rows[shard::shards]


def cases_at(directory, selection, classes_dir):
    evidence = {}
    attest_path = directory / "runtime.tsv"
    attest = [line.split("\t") for line in attest_path.read_text("utf-8").splitlines()]
    if not attest or not all(len(r) == 6 and r[:3] == [selection] * 3 and r[3].isdigit()
                             and Path(r[4]).resolve() == classes_dir and r[5] == "true" for r in attest):
        raise ValueError("Test worker selection or production code source did not match")
    hashes = {}
    for doc in sorted((directory / "xml").glob("TEST-*.xml")):
        suite = ElementTree.parse(doc).getroot()
        tests = suite.findall("testcase")
        suite_counts = Counter()
        if int(suite.get("tests", "-1")) != len(tests) or suite.tag != "testsuite":
            raise ValueError("Incomplete Gradle XML " + doc.name)
        for case in tests:
            key = case.attrib["classname"] + "#" + case.attrib["name"]
            if key in evidence:
                raise ValueError("Duplicate test case " + key)
            failures = case.findall("failure") + case.findall("error")
            if failures:
                evidence[key] = ["failed", [f.get("type", "") for f in failures]]
            elif case.find("skipped") is not None:
                evidence[key] = ["skipped"]
            else:
                evidence[key] = ["passed"]
            suite_counts[evidence[key][0]] += 1
        if (int(suite.get("failures", "0")) + int(suite.get("errors", "0")) != suite_counts["failed"]
                or int(suite.get("skipped", "0")) != suite_counts["skipped"]):
            raise ValueError("Inconsistent Gradle XML " + doc.name)
        hashes[doc.name] = sha(doc)
    if not evidence:
        raise ValueError("No completed Gradle JUnit tests")
    details = {"selection": selection, "attestation": attest, "xmlSha256": hashes,
               "results": evidence, "counts": dict(Counter(v[0] for v in evidence.values()))}
    if classes_dir.is_file():
        from pinned import evidence as gate_evidence
        details["pinnedRunnerGates"] = gate_evidence(directory, selection)
    write_json(directory / "observation.json", details)
    return evidence


def failed_cases(cases):
    return {k: v for k, v in cases.items() if v[0] == "failed"}


def scope(cases, classes):
    return {k: v for k, v in cases.items() if k.split("#", 1)[0] in classes}


def baseline_inventory():
    # On Windows, JUnit records each disabled parameterized test as one skipped template.
    # On Linux it records each enabled invocation. Both fixtures specify these exact values.
    names = {r["classname"] + "#" + r["name"] for r in read_table(TOOLS / "reference-tests.tsv")}
    if len(names) != 247:
        raise ValueError("Wrong externally verified Windows test inventory")
    if platform.system() == "Linux":
        conditional = [
            ("ForkedTestsTest", "detached helpers are reaped after a halt or timeout(String, File)",
             ["halt-detached", "timeout-detached"]),
            ("WorkDirLockTest", "a runner that loses a lock file stops its test JVM and judges nothing more(String, File)",
             ["work directory lock deleted", "work directory lock replaced", "work directory deleted",
              "task lock deleted", "mutate: runner lock deleted", "mutate: task lock deleted"]),
        ]
        for owner, template, values in conditional:
            names.remove(PKG + owner + "#" + template)
            names.update(f"{PKG}{owner}#[{index}] {value}" for index, value in enumerate(values, 1))
    return names


class BudgetExpired(Exception):
    pass


class Audit:
    def __init__(self, work, output, shard, shards, rows, deadline, phase):
        self.work = work
        self.shard = shard
        self.shards = shards
        self.out = output / ("shard-" + str(shard))
        self.out.mkdir(parents=True, exist_ok=True)
        self.run = Path(tempfile.mkdtemp(prefix="evidence-", dir=self.out))
        self.module = work / "build/self-mutation" / VERSION / "modules/runner"
        self.classes_dir = (self.module / "classes/kotlin/mutakt").resolve()
        self.rows = rows
        self.pending = {r["id"]: "not tried" for r in rows}
        self.verdicts = {}
        self.deadline = deadline
        self.phase = phase
        self.baseline = {}
        self.seq = 0

    def checkpoint(self, state, error=None):
        rows = [self.verdicts[r["id"]] for r in self.rows if r["id"] in self.verdicts]
        left = [dict(r, reason=self.pending[r["id"]]) for r in self.rows if r["id"] in self.pending]
        write_table(self.out / "verdicts.tsv", FIELDS + ["verdict", "basis", "evidence"], rows)
        write_table(self.out / "pending.tsv", FIELDS + ["reason"], left)
        record = {"source": REVISION, "compilerSha256": COMPILER_SHA, "module": "runner",
                  "shard": self.shard, "shards": self.shards, "phase": self.phase, "platform": platform.platform(),
                  "published": len(rows), "pending": len(left), "assigned": len(self.rows), "state": state,
                  "verdicts": dict(Counter(r["verdict"] for r in rows)), "evidenceDir": self.run.name, "error": error}
        write_json(self.out / "progress.json", record)
        print(json.dumps({k: record[k] for k in ("shard", "published", "pending", "state", "error")}), flush=True)

    def gradle(self, folder, args):
        remaining = self.deadline - time.monotonic()
        if remaining < 20:
            raise BudgetExpired()
        folder.mkdir(parents=True, exist_ok=True)
        env = dict(os.environ)
        for key in ("MUTAKT_MUTANT", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "JAVA_OPTS",
                    "GRADLE_OPTS"):
            env.pop(key, None)
        wrapper = self.work / ("gradlew.bat" if os.name == "nt" else "gradlew")
        command = [str(wrapper), "--console=plain", "--max-workers=2", "--no-build-cache",
                   "-Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_11_X64",
                   "-I", str(self.work / "gradle/self-mutation.init.gradle"), "-I", str(TOOLS / "runner-audit.init.gradle"),
                   "-PselfMutaktVersion=" + VERSION, "-PselfMutaktRepository=" + str(self.work / "build/repo"),
                   "-Pmutakt=true", "-PrunnerAuditPinned=true", "-PrunnerAuditTools=" + str(TOOLS), "-PrunnerAuditOutput=" + str(folder), *args]
        if os.name == "nt" and env.get("MUTAKT_AUDIT_JAVA_TMP"):
            command[1:1] = ["-I", str(TOOLS.parent / "windows-temp.init.gradle")]
        start = time.monotonic()
        print("Gradle", folder.name, *args[-2:], flush=True)
        with (folder / "gradle.log").open("wb") as log:
            try:
                result = subprocess.run(command, cwd=self.work, env=env, stdout=log, stderr=subprocess.STDOUT,
                                        timeout=remaining)
            except subprocess.TimeoutExpired:
                write_json(folder / "command.json", {"argv": command, "timeLimit": True,
                                                     "seconds": round(time.monotonic() - start, 1)})
                raise BudgetExpired() from None
        write_json(folder / "command.json", {"argv": command, "exit": result.returncode,
                                             "seconds": round(time.monotonic() - start, 1)})
        return result.returncode

    def next_dir(self, label):
        self.seq += 1
        directory = self.run / f"{self.seq:04}-{label}"
        directory.mkdir()
        return directory

    def full(self, selection, label):
        folder = self.next_dir(label)
        self.pinned.build(folder, selection)
        code = self.gradle(folder, ["-PrunnerAuditSingle=" + selection, ":runner:test", "--rerun"])
        observed = cases_at(folder, selection, folder/"runner-fixed.jar")
        from pinned import evidence as gate_evidence
        gate_evidence(folder,selection,require_supervisor=True)
        if code != (1 if failed_cases(observed) else 0):
            raise ValueError(f"Unexpected original Gradle exit {code} in {folder.name}")
        return observed, folder

    def verify_sites(self):
        catalog = self.work / "audit-output/catalog.tsv"
        meta = json.loads((catalog.parent / "build.json").read_text(encoding="utf-8"))
        repo = self.work / "build/repo/io/github/na2te/mutakt-compiler-plugin" / VERSION
        [jar] = [p for p in repo.glob("*.jar") if p.stem.split("-")[-1].isdigit()]
        if (meta["source"] != REVISION or meta["catalog"]["runner"] != MODULE_COUNT or
                sha(jar) != COMPILER_SHA or meta["production_sha256"]["compiler-plugin"] != COMPILER_SHA or
                sha(TOOLS.parent / "reference.tsv") != meta["reference_sha256"]):
            raise ValueError("Wrong production/compiler/reference input")
        raw = read_table(self.module / "mutakt/catalog/mutants.tsv")
        expected = {r["active_id"]: (r["file"], r["operator"], r["line"], r["column"])
                    for r in read_table(catalog) if r["id"].startswith(":runner#")}
        actual = {r["id"]: (Path(r["file"]).resolve().relative_to(self.work).as_posix(), r["operator"], r["line"],
                            r["column"]) for r in raw}
        if len(raw) != MODULE_COUNT or actual != expected:
            raise ValueError("Local native catalogue diverged from bootstrap sites and activation IDs")

    def calibration(self):
        site = next(r for r in read_table(self.work / "audit-output/catalog.tsv") if r["id"] == ":runner#759")
        if (Path(site["file"]).name, site["operator"], site["line"], site["column"]) != (
                "TestResultFile.kt", "ReplaceLogical", "40", "26"):
            raise ValueError("Calibration site changed")
        classes = [PKG + "TestResultFileTest"]
        active, _ = self.batch([("Calibration", site["active_id"], classes)], "activation-control")["Calibration"]
        expected = {classes[0] + "#invalid counts and incomplete evidence cannot publish a success or failure(File)":
                    ["failed", ["java.lang.IndexOutOfBoundsException"]]}
        if not self.compatible(active, scope(self.baseline, classes)) or failed_cases(active) != expected:
            raise ValueError("The known failing #759 full-suite control did not reproduce in this workspace")

    def batch(self, specs, label):
        folder = self.next_dir(label)
        for name, selected, _ in specs:
            self.pinned.build(folder/name,selected)
        plan = folder / "plan.tsv"
        write_table(plan, ["stage", "selection", "testClasses"], [
            {"stage": name, "selection": selected, "testClasses": ",".join(classes)}
            for name, selected, classes in specs])
        code = self.gradle(folder, ["-PrunnerAuditPlan=" + str(plan), ":runner:mutaktAuditBatch"])
        if code:
            raise ValueError(f"Gradle failed independently of ordinary test failures in {folder.name} (exit {code})")
        return {name: (cases_at(folder / name, selected, folder/name/"runner-fixed.jar"), folder / name)
                for name, selected, _ in specs}

    def claim(self, row, verdict, basis, paths):
        identifier = row["id"]
        proof = self.run / ("judgment-" + identifier.split("#")[1] + ".json")
        snapshots = [json.loads((p/"observation.json").read_text(encoding="utf-8")) for p in paths]
        if verdict == "KILLED" and not all(s["pinnedRunnerGates"]["hit"] for s in snapshots if s["selection"]):
            self.pending[identifier] = "failing assertion without the selected runner gate being reached"
            return
        write_json(proof, {**row, "verdict": verdict, "basis": basis, "source": REVISION,
                           "runnerSelection":"embedded-constant",
                           "compilerSha256": COMPILER_SHA, "platform": platform.platform(), "evidence": [
                               {"observation": (p / "observation.json").relative_to(self.out).as_posix(),
                                "sha256": sha(p / "observation.json")} for p in paths]})
        self.verdicts[identifier] = dict(row, verdict=verdict, basis=basis,
                                         evidence=proof.relative_to(self.out).as_posix())
        del self.pending[identifier]
        self.checkpoint("running")

    def compatible(self, active, neutral):
        return (bool(neutral) and active.keys() == neutral.keys() and not failed_cases(neutral) and
                {k for k, v in active.items() if v[0] == "skipped"} ==
                {k for k, v in neutral.items() if v[0] == "skipped"})

    def confirm(self, jobs):
        if not jobs:
            return
        specs = []
        for row, classes, _, _, _, _ in jobs:
            number = row["id"].split("#")[1]
            for tag, selection in (("Before", ""), ("Repeat1", row["active_id"]), ("Repeat2", row["active_id"]),
                                   ("After", "")):
                specs.append(("M" + number + tag, selection, classes))
        verified = self.batch(specs, "controls")
        for row, _, active, neutral, paths, prefix in jobs:
            stem = "M" + row["id"].split("#")[1]
            observed = [verified[stem + tag] for tag in ("Before", "Repeat1", "Repeat2", "After")]
            if (self.compatible(active, neutral) and failed_cases(active) and
                    [cases for cases, _ in observed] == [neutral, active, active, neutral]):
                self.claim(row, "KILLED", prefix + "; same failing Gradle cases in three independently attested "
                           "active workers, with passing bracket controls", [*paths, *(p for _, p in observed)])
            else:
                self.pending[row["id"]] = "inconsistent neutral controls or repeated active witnesses"

    def scan(self, group):
        specs = []
        targets = {}
        for row in group:
            names = WITNESSES[Path(row["file"]).stem]
            classes = [PKG + name for name in names.split(",")]
            key = "M" + row["id"].split("#")[1]
            specs.append((key, row["active_id"], classes))
            targets[key] = classes
        initial = self.batch(specs, "focused")
        jobs = []
        for row in group:
            name = "M" + row["id"].split("#")[1]
            active, path = initial[name]
            neutral = scope(self.baseline, targets[name])
            if self.compatible(active, neutral) and failed_cases(active):
                jobs.append((row, targets[name], active, neutral, [self.baseline_path, path], "focused class witness"))
            else:
                self.pending[row["id"]] = "focused run did not establish a kill; original full suite required"
        self.confirm(jobs)
        self.checkpoint("running")

    def adjudicate_full(self, row):
        active, path = self.full(row["active_id"], "full-" + row["id"].split("#")[1])
        if not self.compatible(active, self.baseline):
            self.pending[row["id"]] = "original full suite produced different test IDs or skips"
        elif active == self.baseline:
            self.claim(row, "SURVIVED", "unfiltered original :runner:test --rerun; all expected tests and skips "
                       "match the fresh neutral suite, verified active runtime", [self.baseline_path, path])
        else:
            failing = failed_cases(active)
            classes = sorted({name.split("#", 1)[0] for name in failing})
            self.confirm([(row, classes, scope(active, classes), scope(self.baseline, classes),
                           [self.baseline_path, path], "original full suite failure and focused reproduction")])

    def execute(self, batch_size):
        if not self.rows:
            self.checkpoint("complete")
            return
        self.checkpoint("starting")
        from pinned import Artifacts
        self.pinned = Artifacts(self.work, self.work/"build/repo", self.work/"build/runner-audit-tools"/self.run.name)
        self.baseline, self.baseline_path = self.full("", "original-neutral")
        expected = baseline_inventory()
        if self.baseline.keys() != expected or failed_cases(self.baseline) or not any(
                v[0] == "passed" for v in self.baseline.values()):
            raise ValueError(f"Unexpected original neutral test inventory; missing {sorted(expected - self.baseline.keys())}, "
                             f"additional {sorted(self.baseline.keys() - expected)}; see {self.baseline_path}")
        self.verify_sites()
        self.calibration()
        if self.phase != "full":
            for offset in range(0, len(self.rows), batch_size):
                self.scan(self.rows[offset:offset + batch_size])
        if self.phase != "focused":
            for row in self.rows:
                if row["id"] in self.pending:
                    self.adjudicate_full(row)
                    self.checkpoint("running")
        self.checkpoint("partial" if self.pending else "complete")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--shard", type=int, required=True)
    parser.add_argument("--shards", type=int, required=True)
    parser.add_argument("--phase", choices=["all", "focused", "full"], default="all")
    parser.add_argument("--pending", type=Path, default=os.environ.get("MUTAKT_AUDIT_PENDING"))
    parser.add_argument("--budget-minutes", type=int, default=240)
    parser.add_argument("--batch-size", type=int, default=3)
    args = parser.parse_args()
    if not 0 <= args.shard < args.shards or not 1 <= args.budget_minutes <= 250 or not 1 <= args.batch_size <= 8:
        parser.error("Invalid shard, budget or batch size")
    work = args.workspace.resolve(strict=True)
    output = args.output.resolve()
    subprocess.run([sys.executable, TOOLS.parent / "test_sources.py", work, output / "test-sources.json"], check=True)
    rows = select_rows(work / "audit-output/catalog.tsv", args.pending, args.shard, args.shards)
    audit = Audit(work, output, args.shard, args.shards, rows, time.monotonic() + args.budget_minutes * 60, args.phase)
    try:
        audit.execute(args.batch_size)
    except BudgetExpired:
        audit.checkpoint("partial-budget")
    except Exception as exc:
        audit.checkpoint("interrupted", str(exc))
        raise


if __name__ == "__main__":
    main()
