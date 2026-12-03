"""Pass the hosted checkout and optional retry plan to the module's test driver."""

import os
from pathlib import Path
import re
import subprocess
import sys

module = os.environ["MODULE"]
assert module in {"compiler", "gradle-plugin", "runner"}
args = [sys.executable, f".self-audit/{module}/lane.py", "--workspace", ".",
        "--output", f"audit-output/{module}", "--shard", os.environ["SHARD"], "--shards", os.environ["SHARDS"]]
plan = os.environ.get("PLAN")
if plan:
    assert re.fullmatch(r"[A-Za-z0-9_-]+", plan)
    path = Path(".self-audit/plans", plan + ".tsv").resolve(strict=True)
    os.environ["MUTAKT_AUDIT_PENDING"] = str(path)
suite = os.environ.get("SUITE")
phase = os.environ.get("PHASE", "judge")
if phase == "windows-coverage":
    assert os.name == "nt" and not suite and not plan
    sys.exit(subprocess.call([sys.executable, ".self-audit/windows_coverage.py"]))
if phase == "oracle":
    assert module == "gradle-plugin" and not suite and not plan
    sys.exit(subprocess.call([sys.executable, ".self-audit/hand_edits.py"]))
if phase in {"retry", "windows-retry"}:
    assert plan and not suite and module in {"runner","compiler"}
    if phase == "windows-retry":
        assert os.name == "nt"
    args.extend(["--phase", "full"] if module == "runner" else ["--mode","full"])
if phase == "profile":
    assert module == "gradle-plugin" and not suite
    args.extend(["--phase", "profile"])
elif phase == "targeted":
    assert module == "gradle-plugin" and not suite and plan
    profiles = Path(".self-audit/plans/profiles.tsv").resolve(strict=True)
    args.extend(["--phase", "targeted", "--profiles", str(profiles)])
if suite:
    assert phase == "judge" and module == "gradle-plugin" and suite in {"1","2","3","4","5","6","7","8","android"} and plan
    args.extend(["--phase", "full", "--suite", suite, "--pending", str(path)])
sys.exit(subprocess.call(args))
