"""Bind Linux build outputs to the reviewed source locations without storing local paths."""

import argparse
import csv
import hashlib
import json
from collections import Counter
from pathlib import Path

MODULES = {"compiler-plugin": 1663, "gradle-plugin": 868, "runner": 912}
FIELDS = ["id", "operator", "file", "line", "column"]
REVISION = "f9702bc2bcb7227174caedba4bb38d2611553afd"
VERSION = "0.2.2-SNAPSHOT"
REVIEWED_JARS = {
    "compiler-plugin": "524178f96c0a1c6d97ef099e77d8b30c7bdf55cb4c8c89a7cf87831421efa24a",
    "gradle-plugin": "7ebc2002c5cd9fab03ecdd076d0c37319930672cf1ca4f9175cfaa349056434d",
    "runner": "5238f379d370294c51aec6992ceaa1aa3ac2aae2febd26df7a7ab43ac0c2f05e",
    "runtime": "2db284ea1bc617a440e2e041c49fb78635841474e17fe9b6bae945ff3b7157f9",
}


def read_table(path):
    with path.open(encoding="utf-8", newline="") as stream:
        return list(csv.DictReader(stream, delimiter="\t"))


def write_table(path, fields, rows):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fields, delimiter="\t", lineterminator="\n")
        writer.writeheader()
        writer.writerows(rows)


def source_rows(source_root, catalogs, archived):
    result = []
    for module, count in MODULES.items():
        directory = catalogs / module if archived else catalogs / module / "mutakt/catalog"
        records = read_table(directory / "mutants.tsv")
        assert len(records) == count, (module, len(records), count)
        assert len({row["id"] for row in records}) == count
        for row in records:
            assert row["id"].startswith(f":{module}#") and row["id"].split("#")[-1].isdigit(), row
            assert int(row["line"]) > 0 and int(row["column"]) > 0, row
            row["file"] = Path(row["file"]).resolve().relative_to(source_root).as_posix()
            assert (source_root / row["file"]).is_file()
            result.append(row)
    return result


def coordinate(row):
    return (row["id"].split("#")[0], row["file"], row["line"], row["column"], row["operator"])


def verify(reference_rows, actual_rows, workdir):
    assert Counter(map(coordinate, reference_rows)) == Counter(map(coordinate, actual_rows)), "source sites differ"
    by_id = {row["id"]: row for row in actual_rows}
    by_site = {}
    for row in actual_rows:
        by_site.setdefault(coordinate(row), []).append(row["id"])
    mapped = []
    for row in reference_rows:
        key = coordinate(row)
        same_id = by_id.get(row["id"])
        if same_id and coordinate(same_id) == key:
            actual_id = row["id"]
        else:
            [actual_id] = by_site[key]
        mapped.append({**row, "active_id": actual_id})
    assert len(set(row["active_id"] for row in mapped)) == len(mapped) == 3443
    write_table(workdir / "catalog.tsv", FIELDS + ["active_id"], mapped)
    return sum(row["id"] != row["active_id"] for row in mapped)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["reference", "verify"])
    parser.add_argument("source_root", type=Path)
    parser.add_argument("catalogs", type=Path)
    parser.add_argument("evidence", type=Path)
    args = parser.parse_args()
    reference = Path(__file__).with_name("reference.tsv")
    rows = source_rows(args.source_root.resolve(), args.catalogs.resolve(), args.mode == "reference")
    if args.mode == "reference":
        write_table(reference, FIELDS, rows)
        return
    remapped = verify(read_table(reference), rows, args.evidence)
    hashes = {}
    repository = args.source_root / "build/repo/io/github/na2te"
    for name in (*MODULES, "runtime"):
        basename = "mutakt-" + name
        jars = (repository / basename / VERSION).glob("*.jar")
        [jar] = [item for item in jars if item.stem.split("-")[-1].isdigit()]
        hashes[name] = hashlib.sha256(jar.read_bytes()).hexdigest()
    if hashes != REVIEWED_JARS:
        raise ValueError(f"Rebuilt JARs differ from reviewed candidate: {hashes}")
    summary = {"source": REVISION, "catalog": MODULES, "remapped_ids": remapped,
               "reference_sha256": hashlib.sha256(reference.read_bytes()).hexdigest(), "production_sha256": hashes}
    (args.evidence / "build.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(summary))


if __name__ == "__main__":
    main()
