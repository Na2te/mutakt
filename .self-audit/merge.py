"""Merge completed shards by reference ID. Keep missing, conflicting and unresolved evidence visible."""

import argparse
from collections import Counter, defaultdict
from pathlib import Path
import hashlib
import json

from catalog import FIELDS, MODULES, REVIEWED_JARS, REVISION, read_table, write_table

RESULTS = {"KILLED", "TIMED_OUT", "SURVIVED", "CRASHED", "UNSTABLE", "UNRESOLVED"}


def proof_path(artifact, table, raw_path):
    attempts = [artifact / raw_path, table.parent / raw_path, table.parent.parent / raw_path]
    if raw_path.startswith("audit-output/"):
        attempts.insert(0, artifact / raw_path.removeprefix("audit-output/"))
    for path in attempts:
        if path.is_file() and path.resolve().is_relative_to(artifact.resolve()):
            return path
    raise ValueError(f"Missing evidence {raw_path!r} in {table}")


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
    for provenance_file in sorted(args.artifacts.rglob("provenance.json")):
        archive = provenance_file.parent
        if not (archive / "build.json").is_file():
            continue
        prov = json.loads(provenance_file.read_text(encoding="utf-8"))
        build = json.loads((archive / "build.json").read_text(encoding="utf-8"))
        assert prov["source_revision"] == build["source"] == REVISION and build["catalog"] == MODULES
        assert build["production_sha256"] == REVIEWED_JARS
        assert build["reference_sha256"] == hashlib.sha256(reference.read_bytes()).hexdigest()
        mapping = {r["id"]: r for r in read_table(archive / "catalog.tsv")}
        assert mapping.keys() == originals.keys()
        for table in sorted(archive.rglob("verdicts.tsv")):
            assert table not in archived
            archived.add(table)
            for row in read_table(table):
                id_ = row["id"]
                assert all(row[k] == originals[id_][k] == mapping[id_][k] for k in FIELDS)
                assert row["active_id"] == mapping[id_]["active_id"]
                if row["verdict"] not in RESULTS:
                    continue
                assert row["basis"]
                path = proof_path(archive, table, row["evidence"])
                observations[id_].append({
                    "verdict": row["verdict"], "basis": row["basis"], "run": prov["RUN_ID"], "attempt": prov["RUN_ATTEMPT"],
                    "file": path.relative_to(args.artifacts).as_posix(), "sha256": hashlib.sha256(path.read_bytes()).hexdigest()
                })
        files.append(str(archive.relative_to(args.artifacts)))
    rows = []
    for id_, original in originals.items():
        entries = observations.get(id_, [])
        results = {e["verdict"] for e in entries}
        status = "PENDING" if not entries else next(iter(results)) if len(results) == 1 else "CONFLICT"
        rows.append({**original, "verdict": status, "observations": len(entries)})
    write_table(args.output / "results.tsv", FIELDS + ["verdict","observations"], rows)
    write_table(args.output / "pending.tsv", FIELDS, [
        {k:row[k] for k in FIELDS} for row in rows if row["verdict"] in {"PENDING", "CONFLICT", "UNRESOLVED", "CRASHED","UNSTABLE"}])
    states = {module: dict(Counter(r["verdict"] for r in rows if r["id"].startswith(f":{module}#"))) for module in MODULES}
    report = {"source": REVISION, "by_module": states, "archives": files, "evidence": observations}
    (args.output / "evidence.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(states))


if __name__ == "__main__":
    main()
