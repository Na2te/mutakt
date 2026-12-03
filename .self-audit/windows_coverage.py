"""Measure original Windows tests and keep the default-temp and resolved-temp controls."""

from collections import Counter
import json
import os
from pathlib import Path
import shutil
import subprocess
from xml.etree import ElementTree

root = Path.cwd()
out = root / "audit-output/windows-coverage"
out.mkdir(parents=True, exist_ok=True)
temp = (Path(os.getenv("RUNNER_TEMP", out)) / "mutakt-test-temp").resolve()
temp.mkdir(exist_ok=True)
base = [str(root / "gradlew.bat"), "--console=plain", "--max-workers=2", "--no-build-cache",
        "-Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_11_X64",
        "-I", ".self-audit/windows-temp.init.gradle"]
filters = ["--tests", "*ClasspathSnapshotTest.directories and jars outside*", "--tests",
           "*ClasspathSnapshotTest.only verified artifacts*"]


def run(command, directory, temp_root=None):
    directory.mkdir(exist_ok=True)
    env = os.environ.copy()
    env.pop("MUTAKT_AUDIT_JAVA_TMP", None)
    if temp_root is not None:
        env["MUTAKT_AUDIT_JAVA_TMP"] = str(temp_root)
    with (directory / "gradle.log").open("w", encoding="utf-8") as log:
        proc = subprocess.Popen(command, cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, errors="replace", encoding="utf-8", env=env)
        for line in proc.stdout:
            print(line, end="", flush=True)
            log.write(line)
        return proc.wait()


def results(module, directory):
    cases = {}
    target = directory / module
    target.mkdir(exist_ok=True)
    for path in (root / module / "build/test-results/test").glob("TEST-*.xml"):
        shutil.copy2(path, target / path.name)
        for case in ElementTree.parse(path).iter("testcase"):
            key = case.get("classname") + "|" + case.get("name")
            assert key not in cases
            cases[key] = ("failed" if case.find("failure") is not None or case.find("error") is not None
                          else "skipped" if case.find("skipped") is not None else "passed")
    (directory / (module + ".json")).write_text(json.dumps(cases, indent=2), encoding="utf-8")
    return cases


probe_command = [*base, ":runner:test", "--rerun", *filters]
for kind, temp_root in (("default-temp", None), ("resolved-temp", temp)):
    directory = out / kind
    code = run(probe_command, directory, temp_root)
    cases = results("runner", directory)
    assert len(cases) == 2 and set(cases.values()) <= {"passed", "failed"} and ("failed" in cases.values()) == bool(code)
    if temp_root is not None:
        assert code == 0, "Resolved-temp neutral control failed"

command = [*base, "--continue", "-I", "gradle/self-coverage.init.gradle", ":compiler-plugin:test", ":runner:test", "--rerun",
           ":gradle-plugin:test", "--tests", "dev.mutakt.gradle.IsolationTest", "--tests", "dev.mutakt.gradle.MutateLockFilesTest",
           "--tests", "dev.mutakt.gradle.MutationOutputsTest.a locked report fails withdrawal*",
           "--tests", "dev.mutakt.gradle.RunMetadataTest.paths outside the project are not recorded"]
code = run(command, out, temp)
for module, expected in (("compiler-plugin", 206), ("runner", 247), ("gradle-plugin", None)):
    execution = root / module / "build/jacoco/test.exec"
    if execution.is_file():
        shutil.copy2(execution, out / (module + ".exec"))
    cases = results(module, out)
    print(module, len(cases), dict(Counter(cases.values())), flush=True)
    if not code:
        assert execution.stat().st_size > 0 and "failed" not in cases.values() and (
            len(cases) == expected if expected else len(cases) > 3)
raise SystemExit(code)
