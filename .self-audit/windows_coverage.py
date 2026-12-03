"""Measure the original compiler, runner and Windows-specific plugin tests with the project's JaCoCo setup."""

import json
from pathlib import Path
import shutil
import subprocess
from xml.etree import ElementTree

root = Path.cwd()
out = root / "audit-output/windows-coverage"
out.mkdir(parents=True, exist_ok=True)
args = [str(root / "gradlew.bat"), "--console=plain", "--max-workers=2", "--no-build-cache",
        "-Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_11_X64",
        "-I", "gradle/self-coverage.init.gradle", ":compiler-plugin:test", ":runner:test", ":gradle-plugin:test",
        "--tests", "dev.mutakt.gradle.IsolationTest", "--tests", "dev.mutakt.gradle.MutateLockFilesTest",
        "--tests", "dev.mutakt.gradle.MutationOutputsTest.a locked report fails withdrawal*",
        "--tests", "dev.mutakt.gradle.RunMetadataTest.paths outside the project are not recorded"]
with (out / "gradle.log").open("w", encoding="utf-8") as log:
    proc = subprocess.Popen(args, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, errors="replace", encoding="utf-8")
    for line in proc.stdout:
        print(line, end="", flush=True)
        log.write(line)
    code = proc.wait()
counts = {}
for module, expected in (("compiler-plugin", 206), ("runner", 247), ("gradle-plugin", None)):
    execution = root / module / "build/jacoco/test.exec"
    if execution.is_file():
        shutil.copy2(execution, out / (module + ".exec"))
    cases = {}
    for path in (root / module / "build/test-results/test").glob("TEST-*.xml"):
        for case in ElementTree.parse(path).iter("testcase"):
            key = case.get("classname") + "|" + case.get("name")
            assert key not in cases
            cases[key] = ("failed" if case.find("failure") is not None or case.find("error") is not None
                          else "skipped" if case.find("skipped") is not None else "passed")
    counts[module] = cases
    with (out / (module + ".json")).open("w", encoding="utf-8") as f:
        json.dump(cases, f, indent=2)
    print(module, len(cases), {s: list(cases.values()).count(s) for s in set(cases.values())})
    if not code:
        assert execution.stat().st_size > 0 and "failed" not in cases.values() and (
            len(cases) == expected if expected else len(cases) > 3)
if code:
    raise SystemExit(code)
