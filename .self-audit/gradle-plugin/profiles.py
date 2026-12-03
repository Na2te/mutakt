"""Per-class, neutral gate observations used only for prioritizing real mutant executions."""
import csv
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess

FIELDS = ("class suite valid seconds tests skipped cases_sha256 skipped_sha256 ids source_revision "
          "reference_sha256 plugin_sha256 platform run_id evidence").split()


def fingerprint(items):
    return hashlib.sha256(json.dumps(sorted(items), ensure_ascii=False, separators=(",", ":")).encode("utf-8")).hexdigest()


def write_rows(path, rows):
    temporary = path.with_suffix(".tmp")
    with temporary.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, FIELDS, delimiter="\t", lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)
    temporary.replace(path)


def provenance(lane):
    pinned = json.loads((lane.audit / "build.json").read_text(encoding="utf-8"))
    return {"source_revision": pinned["source"], "reference_sha256": pinned["reference_sha256"],
            "plugin_sha256": pinned["production_sha256"]["gradle-plugin"], "platform": platform.system()}


def profile(lane, catalog, save, module_index):
    expected = sorted(p.stem for p in (lane.root / "gradle-plugin/src/test/kotlin/dev/mutakt/gradle").glob("*Test.kt")
                      if p.stem != "AndroidMutationTest") + ["AndroidMutationTest"]
    assert len(expected) == 56
    classes = expected[lane.opt.shard::lane.opt.shards]
    canonical = {module_index(row["active_id"]): row["id"] for row in catalog}
    android_sites = {module_index(row["active_id"]) for row in catalog if row["file"].endswith("/AndroidMutation.kt")}
    stamp = provenance(lane)
    out = lane.out / "profiles.tsv"
    rows = []
    write_rows(out, rows)
    save(lane.out / "assignment.json", {"phase": "profile", "classes": classes, **stamp})
    if classes:
        lane.prepare()
    for name in classes:
        if lane.time_left() < 120:
            break
        suite = "android" if name == "AndroidMutationTest" else "jvm"
        try:
            result = lane.test("off", "profile-" + name, [name], "android" if suite == "android" else None)
            got = {case.split("|", 1)[0].split("$", 1)[0] for case in result["cases"]}
            valid = result["exit"] == 0 and result["valid"] and "dev.mutakt.gradle." + name in got
            if suite == "android":
                valid &= bool(android_sites.intersection(result["reached"]))
            row = {"class": name, "suite": suite, "valid": int(valid), "seconds": result["seconds"],
                   "tests": len(result["cases"]), "skipped": len(result["skipped"]), "cases_sha256": fingerprint(result["cases"]),
                   "skipped_sha256": fingerprint(result["skipped"]), "ids": ",".join(canonical[i] for i in result["reached"]),
                   **stamp, "run_id": os.getenv("GITHUB_RUN_ID", "local"), "evidence": result["path"]}
        except (RuntimeError, subprocess.SubprocessError, OSError) as error:
            details = lane.receipts / ("profile-error-" + name + ".json")
            save(details, {"class": name, "error": str(error)})
            row = {"class": name, "suite": suite, "valid": 0, **stamp, "run_id": os.getenv("GITHUB_RUN_ID", "local"),
                   "evidence": details.relative_to(lane.out.parent.parent).as_posix()}
        rows.append(row)
        write_rows(out, rows)
        print(f"profile {name}: valid={row['valid']}, gates={len((row.get('ids') or '').split(',')) if row.get('ids') else 0}", flush=True)
    save(lane.out / "progress.json", {"assigned": classes, "measured": [r["class"] for r in rows],
         "pending": classes[len(rows):], "invalid": [r["class"] for r in rows if not r["valid"]]})
    return 0 if len(rows) == len(classes) and all(row["valid"] for row in rows) else 3


def load(lane, source, catalog, save):
    stamp = provenance(lane)
    canonical = {row["id"] for row in catalog}
    files = sorted(source.rglob("profiles.tsv")) if source.is_dir() else [source]
    if not files:
        raise ValueError("cannot find profiles.tsv at " + str(source))
    records = {}
    for file in files:
        with file.open(encoding="utf-8", newline="") as stream:
            for row in csv.DictReader(stream, delimiter="\t"):
                if any(row.get(key) != value for key, value in stamp.items()):
                    raise ValueError("incompatible class profile pin or host at " + str(file))
                if row["valid"] != "1":
                    continue
                name = row["class"]
                if not name.isidentifier() or row["suite"] not in ("jvm", "android") or int(row["tests"]) <= int(row["skipped"]):
                    raise ValueError("invalid class profile " + name)
                sites = set(filter(None, row["ids"].split(",")))
                if not sites <= canonical:
                    raise ValueError("unknown reference IDs in " + name)
                # Retain one complete observation per class rather than synthesizing one by merging executions.
                if name not in records or float(row["seconds"]) < float(records[name]["seconds"]):
                    records[name] = row
    if not records:
        raise ValueError("no successful class profiles")
    base = lane.receipts / "profiles"
    ranked = {}
    for name, row in records.items():
        local = base / (name + ".json")
        save(local, row)
        archived = local.relative_to(lane.out.parent.parent).as_posix()
        for site in filter(None, row["ids"].split(",")):
            ranked.setdefault(site, []).append((float(row["seconds"]), name, row["suite"], archived, row))
    for choices in ranked.values():
        choices.sort(key=lambda candidate: candidate[:2])
    return ranked
