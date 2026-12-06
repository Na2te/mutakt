"""Execute real Gradle-plugin tests against one fixed, compiler-generated mutant at a time."""
import argparse
import csv
import errno
import gzip
import hashlib
import json
import os
import platform
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
from zipfile import ZipFile
import profiles
import identities


PREFIX = "dev.mutakt.gradle."
MODULE = "gradle-plugin"
VERSION = "0.2.2-SNAPSHOT"
FIELDS = "id active_id operator file line column verdict basis evidence".split()
HERE = Path(__file__).resolve().parent
DIGESTS = ("sha512", "sha256", "sha1", "md5")
INFRA = ("MUTAKT_SELF_AUDIT_OBSERVATION_FAILED", "OutOfMemoryError", "DaemonDisappearedException",
         "Gradle build daemon disappeared unexpectedly", "No space left on device",
         "Could not resolve all artifacts", "Could not resolve all files for configuration",
         "Received status code 429 from server", "Received status code 502 from server",
         "Received status code 503 from server", "Received status code 504 from server",
         "org.junit.jupiter.api.extension.TimeoutException", "java.util.concurrent.TimeoutException",
         "Gradle Test Executor finished with non-zero exit value")

UNIT = ["KotlinVersionCheckTest", "GradleVersionCheckTest", "TestJavaVersionCheckTest",
        "MutateLockFilesTest", "MutationReportAggregationTest", "TestValueInputsTest.hashes distinguish*",
        *["RunMetadataTest." + pattern for pattern in ("report rows must*", "an invalid catalog*",
          "no mutants is*", "not judged reason*", "unresolved results*", "a report that does*",
          "a complete report*", "paths outside*", "scope entries label*", "rendering escapes*",
          "scope facts belong*", "explicit compiler skips*")],
        *["MutationOutputsTest." + pattern for pattern in ("an oversized staged*", "cached ownership*",
          "failure logs preserve*", "all nested forks*", "custom destinations*", "a run that loses*",
          "a locked report*", "changing destinations*")]]
GROUPS = {"unit": UNIT, "injected": ["RuntimeDependencyTest.the mutation runtime stays out*"],
          "published": ["PublishedPluginTest.a project taking mutakt by id and version*"]}
WINDOWS = ["IsolationTest", "MutateLockFilesTest", "MutationOutputsTest.a locked report fails withdrawal*",
           "RunMetadataTest.paths outside the project are not recorded*"]


def digest(data):
    return hashlib.sha256(data).hexdigest()


def dump(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    tmp.replace(path)


def table(path):
    with path.open(encoding="utf-8", newline="") as stream:
        return list(csv.DictReader(stream, delimiter="\t"))


def write_table(path, rows):
    tmp = path.with_suffix(".tmp")
    with tmp.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, FIELDS, delimiter="\t", lineterminator="\n", extrasaction="ignore")
        writer.writeheader()
        writer.writerows(rows)
    tmp.replace(path)


def module_index(value):
    match = re.fullmatch(r":gradle-plugin#(0|[1-9]\d*)", value)
    if not match:
        raise ValueError(value)
    return int(match[1])


def checksums(path):
    content = path.read_bytes()
    return {algo: hashlib.new(algo, content).hexdigest() for algo in DIGESTS}


def remove_trial(work, slot, record_dir):
    transient = (work / slot).resolve()
    if (transient.parent != work.resolve() or not transient.name.startswith("r") or
            record_dir.resolve().is_relative_to(transient)):
        raise ValueError("unsafe transient directory " + str(transient))
    for attempt in range(3):
        try:
            shutil.rmtree(transient)
            return
        except FileNotFoundError:
            if not transient.exists():
                return
            raise
        except OSError as error:
            if error.errno not in {errno.ENOTEMPTY, errno.EBUSY, errno.EACCES}:
                raise
            if attempt == 2:
                dump(record_dir / "cleanup.json", {"directory": str(transient), "errno": error.errno,
                                                    "message": str(error), "attempts": 3})
                return
            time.sleep(attempt + 1)


class Lane:
    def __init__(self, opt):
        self.opt = opt
        self.root = opt.workspace.resolve()
        self.audit = self.root / "audit-output"
        self.out = opt.output.resolve() / f"shard-{opt.shard}"
        self.out.mkdir(parents=True, exist_ok=True)
        suffix = opt.suite or opt.phase
        self.receipts = self.out / "evidence" / suffix
        scratch = Path(os.environ.get("MUTAKT_AUDIT_SCRATCH", self.root / ".gradle/self-mutation-audit"))
        self.work = scratch / digest(f"{opt.shard}-{opt.shards}-{suffix}".encode())[:8]
        self.work.mkdir(parents=True, exist_ok=True)
        self.compiled = self.work / "tools"
        self.compiled.mkdir(exist_ok=True)
        self.orig_repo = self.work / ("bootstrap-" + str(time.time_ns()))
        self.plugin_dir = Path("io/github/na2te/mutakt-gradle-plugin") / VERSION
        self.instrumented = self.root / f"build/self-mutation/{VERSION}/modules/gradle-plugin"
        self.wrapper = str(self.root / ("gradlew.bat" if os.name == "nt" else "gradlew"))
        self.deadline = time.monotonic() + opt.budget_minutes * 60
        self.java_home = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
        self.controls = {}

    def time_left(self):
        return self.deadline - time.monotonic()

    def prepare(self):
        shutil.copytree(self.root / "build/repo", self.orig_repo)
        args = [self.wrapper, ":gradle-plugin:testClasses", ":gradle-plugin:pluginUnderTestMetadata",
                "--console=plain", "--max-workers=2"]
        with (self.out / "prepare.log").open("wb") as capture:
            subprocess.run(args, cwd=self.root, stdout=capture, stderr=subprocess.STDOUT,
                           check=True, timeout=max(1, self.time_left()))
        libs = next((self.java_home / "wrapper/dists/gradle-9.8.2-bin").glob("*/gradle-9.8.2/lib"))
        jars = [next(libs.glob(name)) for name in ("asm-[0-9]*.jar", "asm-tree-*.jar")]
        self.cp = os.pathsep.join(map(str, [self.compiled, *jars]))
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", str(self.compiled), "-cp", self.cp,
                        str(HERE / "FreezeGeneratedGates.java")], check=True)
        subprocess.run(["javac", "--release", "8", "-d", str(self.compiled),
                        str(HERE / "PluginGateObservation.java")], check=True)
        metadata = list((self.orig_repo / self.plugin_dir).glob("*.module"))
        assert len(metadata) == 1, metadata
        self.metadata_name = metadata[0].name
        self.original_jar = metadata[0].with_suffix(".jar")
        expected = json.loads((self.audit / "build.json").read_text())["production_sha256"][MODULE]
        assert digest(self.original_jar.read_bytes()) == expected, "bootstrap artifact identity changed"

    def materialize(self, index, slot):
        repo = self.work / slot / "repo"
        hits = self.work / slot / "hits"
        # Each invocation gets an independent observation directory, even when the suite is repeated.
        if hits.exists():
            raise RuntimeError("observation directory already exists: " + str(hits))
        hits.mkdir(parents=True)
        shutil.copytree(self.orig_repo, repo)
        metadata = repo / self.plugin_dir / self.metadata_name
        jar = metadata.with_suffix(".jar")
        if index == "original":
            assert self.opt.phase == "roster" and os.name == "nt"
            original_sha = digest(jar.read_bytes())
            assert original_sha == json.loads((self.audit / "build.json").read_text())["production_sha256"][MODULE]
            return repo, jar, hits, {"selected_jar_sha256": original_sha, "generated_gates": ""}
        generated = self.instrumented / "classes/kotlin/mutakt"
        catalog = self.instrumented / "mutakt/catalog/mutants.tsv"
        args = ["java", "-cp", self.cp, "FreezeGeneratedGates", str(self.original_jar), str(generated),
                str(catalog), str(index), str(jar), str(hits), str(self.compiled / "dev/mutakt/selfaudit/PluginGateObservation.class")]
        proc = subprocess.run(args, check=True, text=True, capture_output=True)
        assert "ids=868 " in proc.stdout, proc.stdout
        record = json.loads(metadata.read_text(encoding="utf-8"))
        jar_hashes = checksums(jar)
        for variant in record["variants"]:
            for artifact in variant.get("files", []):
                if artifact["name"] == f"mutakt-gradle-plugin-{VERSION}.jar":
                    artifact.update(jar_hashes, size=jar.stat().st_size)
        metadata.write_text(json.dumps(record, indent=2), encoding="utf-8")
        for target in (jar, metadata):
            for algo, value in checksums(target).items():
                target.with_suffix(target.suffix + "." + algo).write_text(value, encoding="ascii")
        return repo, jar, hits, {"selected_jar_sha256": jar_hashes["sha256"], "generated_gates": proc.stdout.strip()}

    def test(self, index, label, patterns, suite=None):
        # A retry uses new physical paths. Existing XML, Maven resolution and gate witnesses cannot leak into it.
        slot = Path(tempfile.mkdtemp(prefix="r", dir=self.work)).name
        record_dir = self.receipts / f"{label}-{slot}"
        record_dir.mkdir(parents=True)
        repo, jar, hits, result = self.materialize(index, slot)
        xml_dir = self.work / slot / "xml"
        classes = self.work / slot / "classes"
        # Real plugin-under-test metadata exposes class/resource directories. Some tests intentionally
        # filter out dependency JARs to build an isolated plugin loader of their own.
        with ZipFile(jar) as packaged:
            packaged.extractall(classes)
        args = [self.wrapper, "-I", str(HERE / "overlay.init.gradle"), ":gradle-plugin:test", "--rerun", "--no-build-cache",
                "--no-configuration-cache", "--max-workers=2", "--console=plain",
                "-x", "publishAllPublicationsToLocalRepository",
                "-Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_11_X64",
                f"-PauditPluginClasses={classes}", f"-PauditPluginRepo={repo}", f"-PauditTestXml={xml_dir}",
                f"-PauditMetadata={self.work / slot / 'metadata'}"]
        if os.name == "nt" and os.environ.get("MUTAKT_AUDIT_JAVA_TMP"):
            args.extend(["-I", str(HERE.parent / "windows-temp.init.gradle")])
        if suite == "android":
            args += ["-PandroidTests=true"]
        elif suite and suite.isdecimal():
            args += [f"-PmutaktCiTestShard={suite}/8"]
        for pattern in patterns:
            args += ["--tests", PREFIX + pattern]
        log_path = record_dir / "gradle.log"
        start = time.monotonic()
        with log_path.open("wb") as capture:
            try:
                rc = subprocess.run(args, cwd=self.root, stdout=capture, stderr=subprocess.STDOUT,
                                    timeout=max(1, self.time_left())).returncode
            except subprocess.TimeoutExpired:
                rc = 124
        result.update(command=args, exit=rc, seconds=round(time.monotonic() - start, 2), selection=str(index), host=platform.system())
        xml_rows = []
        infra = rc == 124
        for report in sorted(xml_dir.glob("TEST-*.xml")):
            data = report.read_bytes()
            with gzip.open(record_dir / (report.name + ".gz"), "wb") as archived:
                archived.write(data)
            try:
                root = ET.fromstring(data)
            except ET.ParseError:
                infra = True
                continue
            for case in root.iter("testcase"):
                row = {"class": case.attrib["classname"], "name": case.attrib["name"]}
                failed = list(case.findall("failure")) + list(case.findall("error"))
                if failed:
                    element = failed[0]
                    details = (element.get("message", "") + "\n" + (element.text or ""))
                    row.update(status="FAILURE", failure={"type": element.get("type", ""), "details": details[:2000]})
                    infra |= any(token in details for token in INFRA)
                elif case.find("skipped") is not None:
                    row["status"] = "SKIPPED"
                else:
                    row["status"] = "SUCCESS"
                xml_rows.append(row)
        try:
            identified, collisions = identities.resolve(xml_rows, self.work / slot / "test-identities.jsonl")
            if collisions:
                dump(record_dir / "display-name-collisions.json", collisions)
        except (ValueError, OSError) as error:
            identified = []
            infra = True
            result["identity_error"] = str(error)
            descriptors = self.work / slot / "test-identities.jsonl"
            if descriptors.is_file():
                with descriptors.open("rb") as events, gzip.open(record_dir / "rejected-identities.jsonl.gz","wb") as kept:
                    shutil.copyfileobj(events,kept)
        labels = {key for key, _ in identified}
        failures = {key: row["failure"] for key, row in identified if row["status"] == "FAILURE"}
        skipped = [key for key, row in identified if row["status"] == "SKIPPED"]
        if len(labels) != len(identified):
            infra = True
        with log_path.open("rb") as raw, gzip.open(record_dir / "gradle.log.gz", "wb") as gz:
            shutil.copyfileobj(raw, gz)
        log_path.unlink()
        result.update(cases=sorted(labels), failures=failures, skipped=sorted(skipped),
                      reached=sorted(int(f.name) for f in hits.iterdir()), infrastructure=bool(infra))
        result["valid"] = (not infra and bool(labels - set(skipped)) and
                           ((rc == 0 and not failures) or (rc != 0 and bool(failures))))
        if suite == "android" and skipped:
            result["valid"] = False
        result["path"] = (record_dir / "result.json").relative_to(self.out.parent.parent).as_posix()
        dump(record_dir / "result.json", result)
        # Recreate each immutable JAR from the recorded candidate bytes when needed. Only transient files owned by this run.
        remove_trial(self.work, slot, record_dir)
        print(f"{label}: exit {rc}, {len(labels)} cases, {len(failures)} failures, {len(result['reached'])} gates in {result['seconds']}s", flush=True)
        return result

    def control(self, group, patterns, suite):
        if group not in self.controls:
            result = self.test("off", "baseline-" + group, patterns, suite)
            self.controls[group] = result
            if not result["valid"] or result["exit"] != 0:
                raise RuntimeError("invalid baseline. See " + result["path"])
            if group in GROUPS and not result["reached"]:
                raise RuntimeError("zero plugin gates in " + group + " baseline")
            if self.opt.phase == "full":
                expected = self.expected_classes(suite)
                actual = {case.split("|", 1)[0].split("$", 1)[0] for case in result["cases"]}
                missing = sorted(expected - actual)
                if missing:
                    raise RuntimeError(f"full-suite baseline missing test classes in {suite}: {missing}")
                if suite == "windows":
                    ran = set(result["cases"]) - set(result["skipped"])
                    required = ("MutateLockFilesTest|a held lock file cannot be deleted", "MutationOutputsTest|a locked report fails withdrawal",
                                "RunMetadataTest|paths outside the project are not recorded")
                    if any(not any(key.startswith(PREFIX + prefix) for key in ran) for prefix in required):
                        raise RuntimeError("missing native Windows locking or path observation")
        return self.controls[group]

    def expected_classes(self, suite):
        if suite == "android":
            return {PREFIX + "AndroidMutationTest"}
        if suite == "windows":
            return {PREFIX + pattern.split(".", 1)[0] for pattern in WINDOWS}
        result = set()
        source_dir = self.root / "gradle-plugin/src/test/kotlin/dev/mutakt/gradle"
        for path in source_dir.glob("*Test.kt"):
            if path.stem == "AndroidMutationTest":
                continue
            # Mirrors the production CI Test task's floorMod(Java String.hashCode(), 8) + 1.
            value = 0
            for ch in ("dev/mutakt/gradle/" + path.stem):
                value = (31 * value + ord(ch)) & 0xffffffff
            if value % 8 + 1 == int(suite):
                result.add(PREFIX + path.stem)
        return result

    def narrower(self, raw_case):
        cls, display = raw_case.split("|", 1)
        short = cls.removeprefix(PREFIX)
        name = display.split("(", 1)[0]
        path = self.root / "gradle-plugin/src/test/kotlin/dev/mutakt/gradle" / (short.split("$")[0] + ".kt")
        if name and path.is_file() and f"fun `{name}`" in path.read_text(encoding="utf-8"):
            return short + "." + name
        return short

    def confirm(self, ref, index, first, suite):
        # Repeat only the failed existing test(s) in an independent worker. An unrelated new failure cannot confirm the first.
        original = sorted(first["failures"])[0]
        filter_name = self.narrower(original)
        before = self.test("off", f"{ref}-verify-before", [filter_name], suite if suite == "android" else None)
        reruns = [self.test(index, f"{ref}-verify-{i}", [filter_name], suite if suite == "android" else None) for i in (1, 2)]
        after = self.test("off", f"{ref}-verify-after", [filter_name], suite if suite == "android" else None)
        complete = (before["valid"] and before["exit"] == 0 and after["valid"] and after["exit"] == 0 and
                    original in before["cases"] and original not in before["skipped"] and
                    before["cases"] == after["cases"] and before["skipped"] == after["skipped"] and
                    index in before["reached"] and index in after["reached"])
        for run in reruns:
            complete &= (run["valid"] and run["exit"] != 0 and index in run["reached"] and
                         run["cases"] == before["cases"] and run["skipped"] == before["skipped"] and
                         original in run["failures"] and run["failures"][original]["type"] == first["failures"][original]["type"])
        def signature(run):
            return sorted((key, item["type"]) for key, item in run["failures"].items())
        complete &= signature(reruns[0]) == signature(reruns[1])
        return bool(complete), [run["path"] for run in (before, *reruns, after)]

    def process(self, row, groups, prioritization=None):
        ref, active = module_index(row["id"]), module_index(row["active_id"])
        events = []
        verdict, basis = "PENDING", "candidate groups completed without a confirmed failure"
        if self.opt.phase == "targeted" and not groups:
            basis = "no observed class profile available at the requested target rank"
        for group, patterns, suite in groups:
            if prioritization is None:
                base = self.control(group, patterns, suite)
                baseline_path = base["path"]
                cases_sha = profiles.fingerprint(base["cases"])
                skipped_sha = profiles.fingerprint(base["skipped"])
                reached_in_base = active in base["reached"]
            else:
                baseline_path, profile = prioritization[group]
                cases_sha, skipped_sha = profile["cases_sha256"], profile["skipped_sha256"]
                reached_in_base = row["id"] in profile["ids"].split(",")
            events.append({"group": group, "baseline": baseline_path})
            if self.opt.phase != "full" and not reached_in_base:
                events[-1]["status"] = "outside_observed_candidate_group"
                continue
            run = self.test(active, f"{ref}-{group}", patterns, suite)
            events[-1]["selected"] = run["path"]
            if not run["valid"] or profiles.fingerprint(run["cases"]) != cases_sha or profiles.fingerprint(run["skipped"]) != skipped_sha:
                verdict, basis = "UNRESOLVED", "invalid, inconclusive or inconsistent test identities"
                break
            if run["failures"]:
                if active not in run["reached"]:
                    verdict, basis = "UNRESOLVED", "failure without a witness for the active gate"
                else:
                    ok, verification = self.confirm(ref, active, run, suite)
                    events[-1]["verification"] = verification
                    verdict = "KILLED" if ok else "UNRESOLVED"
                    basis = "same active failure, two independent confirmations and passing adjacent controls" if ok else "failure verification did not match"
                break
            if self.opt.phase == "full":
                reached = active in run["reached"]
                verdict = "SUITE_PASSED_REACHED" if reached else "SUITE_PASSED_NOT_REACHED"
                basis = f"suite {suite} passed all observed cases; selected gate reached={reached}"
            elif active not in run["reached"]:
                events[-1]["status"] = "selected_gate_not_observed"
        path = self.receipts / f"mutant-{ref}.json"
        dump(path, {"source_site": row, "verdict": verdict, "basis": basis, "events": events})
        return {**row, "verdict": verdict, "basis": basis, "evidence": path.relative_to(self.out.parent.parent).as_posix()}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--workspace", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--shard", type=int, required=True)
    parser.add_argument("--shards", type=int, required=True)
    parser.add_argument("--phase", choices=["candidate", "profile", "targeted", "full", "roster"], default="candidate")
    parser.add_argument("--suite", choices=[str(i) for i in range(1, 9)] + ["android", "windows"])
    parser.add_argument("--pending", type=Path, default=os.environ.get("MUTAKT_AUDIT_PENDING"))
    parser.add_argument("--profiles", type=Path, default=os.environ.get("MUTAKT_AUDIT_PROFILES"))
    parser.add_argument("--target-offset", type=int, default=0)
    parser.add_argument("--max-targets", type=int, default=1)
    parser.add_argument("--budget-minutes", type=int, default=250)
    opt = parser.parse_args()
    if not 0 <= opt.shard < opt.shards or (opt.phase in {"full","roster"}) != (opt.suite is not None):
        parser.error("a full or roster run requires a valid shard and exactly one suite")
    if opt.suite == "windows" and os.name != "nt":
        parser.error("--suite windows needs a native Windows runner")
    if opt.phase == "targeted" and (not opt.profiles or opt.target_offset < 0 or opt.max_targets < 1):
        parser.error("targeted requires --profiles PATH and a valid offset/maximum")
    subprocess.run([sys.executable, HERE.parent / "test_sources.py", opt.workspace,
                    opt.output / "test-sources.json"], check=True)
    lane = Lane(opt)
    if opt.phase == "roster":
        assert os.name == "nt" and opt.suite != "windows" and not opt.pending
        lane.prepare()
        patterns = ["AndroidMutationTest"] if opt.suite == "android" else []
        ordinary = lane.test("original","original",patterns,opt.suite)
        owners = {case.split("|",1)[0].split("$",1)[0] for case in ordinary["cases"]}
        assert ordinary["valid"] and ordinary["exit"] == 0 and not ordinary["failures"] and not ordinary["reached"]
        assert owners == lane.expected_classes(opt.suite)
        dump(lane.out/"original-roster.json", {"group":opt.suite, "run":ordinary["path"]})
        return 0
    rows = [r for r in table(lane.audit / "catalog.tsv") if r["id"].startswith(":gradle-plugin#")]
    assert len(rows) == 868 and len({r["active_id"] for r in rows}) == 868
    if opt.phase == "profile":
        return profiles.profile(lane, rows, dump, module_index)
    ranked = profiles.load(lane, opt.profiles, rows, dump) if opt.phase == "targeted" else None
    if opt.pending:
        allowed = {r["id"] for r in table(opt.pending)}
        rows = [r for r in rows if r["id"] in allowed]
    assigned = rows[opt.shard::opt.shards] if opt.pending else [
        r for r in rows if module_index(r["id"]) % opt.shards == opt.shard]
    groups = [(name, patterns, None) for name, patterns in GROUPS.items()]
    if opt.phase == "full":
        tests = {"android": ["AndroidMutationTest"], "windows": WINDOWS}.get(opt.suite, [])
        groups = [("full-" + opt.suite, tests, opt.suite)]
    results = []
    output = lane.out / "verdicts.tsv"
    write_table(output, results)
    dump(lane.out / "assignment.json", {"phase": opt.phase, "suite": opt.suite, "shard": opt.shard,
          "shards": opt.shards, "ids": [r["id"] for r in assigned]})
    if assigned:
        lane.prepare()
    for row in assigned:
        if lane.time_left() < 120:
            break
        try:
            if ranked is None:
                result = lane.process(row, groups)
            else:
                choices = ranked.get(row["id"], [])[opt.target_offset:opt.target_offset + opt.max_targets]
                targets = [(name, [name], "android" if suite == "android" else None) for _, name, suite, _, _ in choices]
                sources = {name: (receipt, record) for _, name, _, receipt, record in choices}
                result = lane.process(row, targets, sources)
        except (RuntimeError, subprocess.SubprocessError, OSError) as error:
            path = lane.receipts / ("error-" + str(module_index(row["id"])) + ".json")
            dump(path, {"source_site": row, "error": str(error)})
            result = {**row, "verdict": "UNRESOLVED", "basis": "measurement failed",
                      "evidence": path.relative_to(lane.out.parent.parent).as_posix()}
            results.append(result)
            write_table(output, results)
            raise
        results.append(result)
        write_table(output, results)
        print(f"{row['id']} {result['verdict']} ({len(results)}/{len(assigned)})", flush=True)
    dump(lane.out / "progress.json", {"assigned": len(assigned), "measured": len(results),
         "pending": [r["id"] for r in assigned[len(results):]], "seconds_left": round(lane.time_left())})
    return 0 if len(results) == len(assigned) else 3


if __name__ == "__main__":
    raise SystemExit(main())
