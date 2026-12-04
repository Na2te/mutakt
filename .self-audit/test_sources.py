"""Bind the tests on disk, including fixture resources, to the original Git revision."""
import argparse
import hashlib
import io
import json
from pathlib import Path
import subprocess

from catalog import REVISION


def digest(data):
    return hashlib.sha256(data).hexdigest()


def tracked(root, revision):
    listing = subprocess.check_output(["git", "ls-tree", "--full-tree", "-r", "-z", revision], cwd=root)
    files = {}
    for row in listing.split(b"\0"):
        if not row:
            continue
        meta, name = row.split(b"\t", 1)
        path = name.decode("utf-8")
        if "/src/test/" in path:
            mode, objtype, blob = meta.split()
            if mode != b"100644" or objtype != b"blob":
                raise ValueError(f"Unexpected test input type at {path}")
            files[path] = blob
    if not files:
        raise ValueError(f"No test sources in {revision}")
    return files


def snapshot(root, checkout=True, revision=REVISION):
    files = tracked(root, revision)
    if checkout:
        test_roots = {str(name.split("/src/test/", 1)[0]) + "/src/test" for name in files}
        actual = {entry.relative_to(root).as_posix() for source in test_roots
                  for entry in (root / source).rglob("*") if entry.is_file() or entry.is_symlink()}
        if actual != files.keys():
            raise ValueError(f"Missing or additional test files: {sorted(actual ^ files.keys())}")
    data = subprocess.check_output(["git", "cat-file", "--batch"], cwd=root,
                                   input=b"".join(obj + b"\n" for obj in files.values()))
    stream = io.BytesIO(data)
    rows = []
    for path, blob in files.items():
        oid, kind, length = stream.readline().split()
        original = stream.read(int(length))
        if oid != blob or kind != b"blob" or stream.read(1) != b"\n":
            raise ValueError(f"Invalid Git object for {path}")
        row = {"path": path, "source_sha256": digest(original)}
        if checkout:
            target = root / path
            if target.is_symlink():
                raise ValueError(f"Expected a regular test source at {path}")
            physical = target.read_bytes()
            if physical != original and (b"\0" in original or physical.replace(b"\r\n", b"\n") != original):
                raise ValueError(f"Test contents differ from {revision}: {path}")
            row["checkout_sha256"] = digest(physical)
        rows.append(row)
    canonical = "".join(f"{r['source_sha256']}  {r['path']}\n" for r in rows).encode("utf-8")
    return {"source_revision": revision, "source_sha256": digest(canonical), "files": rows}


def record(workspace, destination):
    receipt = snapshot(workspace.resolve())
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(json.dumps(receipt, indent=2) + "\n", encoding="utf-8")
    return receipt["source_sha256"]


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("workspace", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    print(record(args.workspace, args.destination))
