"""Compare already-observed kills with ordinary Gradle tests of two single-token edits."""

import csv
import json
import os
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET

root = Path.cwd()
out = root / "audit-output/hand-edits"
out.mkdir(parents=True, exist_ok=True)
sources = root / "gradle-plugin/src/main/kotlin/dev/mutakt/gradle"
cases = [
    ("157", "MutaktGradlePlugin.kt", 55, 23, "!=", "==", "KotlinVersionCheckTest"),
    ("705", "RunMetadata.kt", 103, 67, "/", "*", "RunMetadataTest.a complete report scores caught mutants rounded down"),
]
base_class = "dev.mutakt.gradle."
seen = {}
wrapper = str(root / ("gradlew.bat" if os.name == "nt" else "gradlew"))


def run(label, filters, expect_failure):
    folder = out / label
    folder.mkdir()
    args = [wrapper, "--no-build-cache", "--console=plain", "--max-workers=2", ":gradle-plugin:test", "--rerun"]
    for test in filters:
        args += ["--tests", base_class + test]
    with (folder / "gradle.log").open("wb") as log:
        code = subprocess.run(args, cwd=root, stdout=log, stderr=subprocess.STDOUT).returncode
    result = {}
    for path in (root / "gradle-plugin/build/test-results/test").glob("TEST-*.xml"):
        for test in ET.parse(path).iter("testcase"):
            name = test.get("classname") + "|" + test.get("name")
            error = test.find("failure")
            assert name not in result and test.find("skipped") is None and test.find("error") is None
            result[name] = {"type": error.get("type"), "message": error.get("message")} if error is not None else None
    (folder / "tests.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    assert bool(code) == expect_failure and bool([x for x in result.values() if x]) == expect_failure, (label, code, result)
    return result


def replace_token(path, line_no, column, old, new):
    content = path.read_text(encoding="utf-8")
    lines = content.splitlines(keepends=True)
    line = lines[line_no-1]
    at = column - 1
    assert line[at:at+len(old)] == old, line
    lines[line_no-1] = line[:at] + new + line[at+len(old):]
    return "".join(lines)


with (root / "audit-output/catalog.tsv").open(encoding="utf-8", newline="") as f:
    catalog = {r["id"]:r for r in csv.DictReader(f, delimiter="\t")}
baseline = run("neutral", [r[-1] for r in cases], False)
assert len(baseline) == 3
for number, name, line, column, old, new, selected in cases:
    row = catalog[":gradle-plugin#" + number]
    assert (Path(row["file"]).name, int(row["line"]), int(row["column"])) == (name, line, column)
    target = sources / name
    before = target.read_bytes()
    try:
        target.write_bytes(replace_token(target, line, column, old, new).encode("utf-8"))
        observed = run(number, [selected], True)
        assert set(observed) <= set(baseline) and all(observed.values())
        assert len(observed) == (2 if number == "157" else 1)
        seen[number] = observed
    finally:
        target.write_bytes(before)
assert run("restored", [r[-1] for r in cases], False) == baseline
assert not subprocess.check_output(["git", "diff", "--name-only", "--", "gradle-plugin/src"])
(out / "results.json").write_text(json.dumps(seen, indent=2) + "\n", encoding="utf-8")
