"""Merge completed shards by reference ID. Keep missing, conflicting and unresolved evidence visible."""

import argparse
from collections import Counter, defaultdict
from pathlib import Path
import hashlib
import json
import re
import subprocess

from catalog import FIELDS, MODULES, REVIEWED_JARS, REVISION, read_table, write_table
from test_sources import snapshot, tracked
from lock_proof import verify as verify_lock_timeout

RESULTS = {"KILLED", "TIMED_OUT", "SURVIVED", "CRASHED", "UNSTABLE", "UNRESOLVED"}
GROUPS = set(map(str, range(1, 9))) | {"android"}
PASSED = {"SUITE_PASSED_NOT_REACHED", "SUITE_PASSED_REACHED"}


def proof_path(artifact, table, raw_path):
    attempts = [artifact / raw_path, table.parent / raw_path, table.parent.parent / raw_path]
    if raw_path.startswith("audit-output/"):
        attempts.insert(0, artifact / raw_path.removeprefix("audit-output/"))
    for path in attempts:
        if path.is_file() and path.resolve().is_relative_to(artifact.resolve()):
            return path
    raise ValueError(f"Missing evidence {raw_path!r} in {table}")


def checked_group(archive, table, row, proof):
    assert row["id"].startswith(":gradle-plugin#")
    with proof.open(encoding="utf-8") as stream:
        receipt = json.load(stream)
    assert receipt["verdict"] == row["verdict"] and receipt["basis"] == row["basis"]
    assert all(receipt["source_site"][k] == row[k] for k in FIELDS + ["active_id"])
    [event] = receipt["events"]
    group = event["group"].removeprefix("full-")
    assert group in GROUPS | {"windows"}
    control, selected = [json.loads(proof_path(archive, table, event[key]).read_text(encoding="utf-8"))
                         for key in ("baseline", "selected")]
    assert all(r["exit"] == 0 and r["valid"] and not r["failures"] and not r["infrastructure"] for r in (control, selected))
    assert selected["cases"] == control["cases"] and selected["skipped"] == control["skipped"]
    assert set(control["cases"]) - set(control["skipped"])
    index = int(row["active_id"].split("#")[-1])
    assert control["selection"] == "off" and selected["selection"] == str(index)
    assert (index in selected["reached"]) == (row["verdict"] == "SUITE_PASSED_REACHED")
    return group


def classify(entries):
    timeout_rechecked = any(e.get("packaged_timeout") for e in entries)
    final = {entry["verdict"] for entry in entries if entry["verdict"] in RESULTS and not entry.get("invalid_neutral")
             and not (timeout_rechecked and entry.get("junit_timeout_without_verdict"))}
    groups = {entry["group"] for entry in entries if entry.get("group")}
    if GROUPS <= groups:
        reached = any(entry["verdict"] == "SUITE_PASSED_REACHED" for entry in entries if entry.get("group") in GROUPS)
        final.add("SURVIVED" if reached else "NO_COVERAGE")
    if not final:
        return "PENDING"
    if len(final) == 1:
        return next(iter(final))
    return "CONFLICT"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("artifacts", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    reference = Path(__file__).with_name("reference.tsv")
    originals = {r["id"]: r for r in read_table(reference)}
    assert len(originals) == sum(MODULES.values())
    observations = defaultdict(list)
    archived = set()
    files = []
    repo = Path(__file__).resolve().parents[1]
    canonical = snapshot(repo, checkout=False)
    reference_files = tracked(repo, REVISION)
    revisions = {}
    test_evidence = {}
    for provenance_file in sorted(args.artifacts.rglob("provenance.json")):
        archive = provenance_file.parent
        if not (archive / "build.json").is_file():
            continue
        prov = json.loads(provenance_file.read_text(encoding="utf-8"))
        build = json.loads((archive / "build.json").read_text(encoding="utf-8"))
        assert prov["source_revision"] == build["source"] == REVISION and build["catalog"] == MODULES
        assert build["production_sha256"] == REVIEWED_JARS
        assert build["reference_sha256"] == hashlib.sha256(reference.read_bytes()).hexdigest()
        sha = prov["SHA"]
        assert re.fullmatch("[0-9a-f]{40}",sha)
        if sha not in revisions:
            assert tracked(repo, sha) == reference_files, f"{sha} changed original test inputs"
            revisions[sha] = subprocess.run(["git","cat-file","-e",sha+":.self-audit/test_sources.py"],
                                            cwd=repo,stderr=subprocess.DEVNULL).returncode == 0
        archive_name = archive.relative_to(args.artifacts).as_posix()
        if revisions[sha]:
            receipt = json.loads((archive/"test-sources.json").read_text(encoding="utf-8"))
            assert prov["test_sources_sha256"] == receipt["source_sha256"] == canonical["source_sha256"]
            assert receipt["source_revision"] == REVISION
            assert [{k:row[k] for k in ("path","source_sha256")} for row in receipt["files"]] == canonical["files"]
            assert all(re.fullmatch("[0-9a-f]{64}",row["checkout_sha256"]) for row in receipt["files"])
        test_evidence[archive_name] = {
            "checkoutCommit": sha, "sourceSha256": canonical["source_sha256"],
            "verification": "working-tree bytes and Git blobs" if revisions[sha] else "committed Git blobs"
        }
        mapping = {r["id"]: r for r in read_table(archive / "catalog.tsv")}
        assert mapping.keys() == originals.keys()
        for table in sorted(archive.rglob("verdicts.tsv")):
            if revisions[sha]:
                module_dir = archive / table.relative_to(archive).parts[0]
                assert json.loads((module_dir/"test-sources.json").read_text(encoding="utf-8")) == receipt
            assert table not in archived
            archived.add(table)
            for row in read_table(table):
                id_ = row["id"]
                assert all(row[k] == originals[id_][k] == mapping[id_][k] for k in FIELDS)
                assert row["active_id"] == mapping[id_]["active_id"]
                if row["verdict"] not in RESULTS | PASSED:
                    continue
                assert row["basis"]
                path = proof_path(archive, table, row["evidence"])
                entry = {
                    "verdict": row["verdict"], "basis": row["basis"], "run": prov["RUN_ID"], "attempt": prov["RUN_ATTEMPT"],
                    "platform": prov.get("platform", "Linux"),
                    "file": path.relative_to(args.artifacts).as_posix(), "sha256": hashlib.sha256(path.read_bytes()).hexdigest()
                }
                if id_.startswith(":gradle-plugin#") and row["verdict"] == "UNRESOLVED" and row["basis"] == "measurement failed":
                    error = json.loads(path.read_text(encoding="utf-8"))
                    message = error["error"]
                    if message.startswith("invalid baseline. See "):
                        assert all(error["source_site"][k] == row[k] for k in FIELDS + ["active_id"])
                        neutral_file = proof_path(archive, table, message.removeprefix("invalid baseline. See "))
                        neutral = json.loads(neutral_file.read_text(encoding="utf-8"))
                        assert neutral["selection"] == "off" and (not neutral["valid"] or neutral["exit"] != 0)
                        entry["invalid_neutral"] = neutral_file.relative_to(args.artifacts).as_posix()
                if row["verdict"] in PASSED:
                    entry["group"] = checked_group(archive, table, row, path)
                if id_==":gradle-plugin#332" and row["verdict"]=="UNRESOLVED" and row["basis"]=="invalid, inconclusive or inconsistent test identities":
                    details=json.loads(path.read_text(encoding="utf-8"))
                    assert details["source_site"]["id"]==id_
                    for event in details["events"]:
                        if "selected" not in event:
                            continue
                        selected=json.loads(proof_path(archive,table,event["selected"]).read_text(encoding="utf-8"))
                        if (not selected["valid"] and selected["exit"]!=0 and selected["selection"]=="332" and 332 in selected["reached"]
                                and selected["failures"] and all(f["type"]=="java.util.concurrent.TimeoutException" for f in selected["failures"].values())):
                            entry["junit_timeout_without_verdict"]=True
                observations[id_].append(entry)
        supplemental=archive/"lock-timeout"
        if (supplemental/"hand-comparison.json").is_file():
            id_=":gradle-plugin#332"
            assert mapping[id_]["active_id"]==id_ and revisions[sha]
            assert json.loads((supplemental/"test-sources.json").read_text(encoding="utf-8"))==receipt
            path=supplemental/"receipt.json"
            digest=verify_lock_timeout(supplemental,originals[id_],canonical["source_sha256"],prov["platform"])
            observations[id_].append({"verdict":"TIMED_OUT","basis":"two timed-out packaged-runner rounds and matching hand-edited source",
                "run":prov["RUN_ID"],"attempt":prov["RUN_ATTEMPT"],"platform":prov["platform"],
                "file":path.relative_to(args.artifacts).as_posix(),"sha256":digest,"packaged_timeout":True})
        files.append(str(archive.relative_to(args.artifacts)))
    rows = []
    windows = []
    for id_, original in originals.items():
        entries = observations.get(id_, [])
        linux = [e for e in entries if e["platform"] == "Linux"]
        native = [e for e in entries if e["platform"] == "Windows"]
        rows.append({**original, "verdict": classify(linux), "observations": len(linux)})
        if native:
            native_state = classify(native)
            if native_state == "PENDING" and any(e.get("group") == "windows" for e in native):
                native_state = "WINDOWS_CHECKS_PASSED"
            windows.append({**original, "linux":classify(linux), "windows":native_state, "observations":len(native)})
    write_table(args.output / "results.tsv", FIELDS + ["verdict","observations"], rows)
    write_table(args.output / "windows-results.tsv", FIELDS + ["linux","windows","observations"], windows)
    write_table(args.output / "pending.tsv", FIELDS, [
        {k:row[k] for k in FIELDS} for row in rows if row["verdict"] in {"PENDING", "CONFLICT", "UNRESOLVED", "CRASHED","UNSTABLE"}])
    states = {module: dict(Counter(r["verdict"] for r in rows if r["id"].startswith(f":{module}#"))) for module in MODULES}
    report = {"source": REVISION, "by_module": states, "archives": files, "evidence": observations}
    (args.output/"test-sources.json").write_text(json.dumps({"source":REVISION,"files":len(reference_files),
            "sourceSha256":canonical["source_sha256"],"archives":test_evidence},indent=2)+"\n",encoding="utf-8")
    (args.output / "evidence.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(states))


if __name__ == "__main__":
    main()
