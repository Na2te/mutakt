"""Build the pinned product in the current checkout and verify the mutation sites."""

import json
import os
import platform
from pathlib import Path
import re
import subprocess
import sys
import time

from catalog import REVISION, VERSION
from test_sources import record

root = Path.cwd()
work = root / "audit-output"
work.mkdir(exist_ok=True)
changes = subprocess.check_output(
    ["git", "diff", "--name-only", REVISION, "HEAD"], text=True
).splitlines()
assert all(path.startswith(".self-audit/") or path == ".github/workflows/ci.yml" for path in changes), changes
test_digest = record(root, work / "test-sources.json")
wrapper = str(root / ("gradlew.bat" if os.name == "nt" else "gradlew"))


def run(label, command):
    started = time.monotonic()
    for attempt in range(1, 4):
        path = work / (label + ".log")
        if attempt > 1:
            path.replace(work / f"{label}-attempt-{attempt-1}.log")
        repository_failure = False
        with path.open("w", encoding="utf-8") as log:
            process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
            for line in process.stdout:
                print(line, end="", flush=True)
                log.write(line)
                if re.search(r"Received status code (429|502|503|504) from server", line):
                    repository_failure = True
            result = process.wait()
        if not result:
            print(f"{label} took {time.monotonic() - started:.1f}s", flush=True)
            return
        if not repository_failure or attempt == 3:
            sys.exit(result)
        wait = 15 * attempt + os.getpid() % 13
        print(f"Repository temporarily refused an artifact request. Retrying {label} in {wait}s.", flush=True)
        time.sleep(wait)


options = ["--console=plain", "--max-workers=2", "--stacktrace",
           "-Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_11_X64"]
run("publish-locally", [wrapper, *options, "publishAllPublicationsToLocalRepository"])
modules = ["compiler-plugin", "gradle-plugin", "runner"]
tasks = [f":{module}:{name}" for module in modules for name in ("compileMutaktKotlin", "testClasses")]
run("instrument", [wrapper, *options, "-I", "gradle/self-mutation.init.gradle", f"-PselfMutaktVersion={VERSION}",
                   f"-PselfMutaktRepository={root / 'build/repo'}", "-Pmutakt=true", *tasks])
run("verify-sites", [sys.executable, ".self-audit/catalog.py", "verify", str(root),
                     f"build/self-mutation/{VERSION}/modules", str(work)])
provenance = {key: os.getenv("GITHUB_" + key) for key in ("SHA", "RUN_ID", "RUN_ATTEMPT")}
provenance["source_revision"] = REVISION
provenance["test_sources_sha256"] = test_digest
provenance["platform"] = platform.system()
(work / "provenance.json").write_text(json.dumps(provenance, indent=2) + "\n", encoding="utf-8")
