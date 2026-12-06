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
if phase == "cross-discovery":
    assert module == "runner" and not suite and not plan and os.environ["SHARDS"] == "3"
    site = (791, 796, 798)[int(os.environ["SHARD"])]
    sys.exit(subprocess.call([sys.executable, ".self-audit/cross/suite.py", "--sites", str(site)]))
if phase == "runner-oracle":
    assert module == "runner" and not suite and os.environ["SHARDS"] == "1"
    oracle = [sys.executable, ".self-audit/runner_oracles.py"]
    if plan:
        from catalog import read_table
        sites = read_table(path)
        revision, = {site["testRevision"] for site in sites}
        assert re.fullmatch(r"[0-9a-f]{40}", revision)
        ids = [site["id"] for site in sites]
        assert len(ids) == len(set(ids)) and all(re.fullmatch(r":runner#[0-9]+", id_) for id_ in ids)
        oracle += ["--test-revision", revision, "--ids", *[id_.split("#")[1] for id_ in ids]]
    sys.exit(subprocess.call(oracle))
if phase == "lock-timeout":
    assert module == "gradle-plugin" and not suite and not plan and os.environ["SHARDS"] == "1"
    subprocess.run([sys.executable, ".self-audit/lock_timeout.py"],check=True)
    sys.exit(subprocess.call([sys.executable, ".self-audit/lock_hand.py",".","audit-output/lock-timeout"]))
if phase in {"published-coverage","consumer-suites"}:
    assert module == "gradle-plugin" and not suite and not plan
    assert os.environ["SHARDS"] == ("9" if phase == "consumer-suites" else "2")
    sys.exit(subprocess.call([sys.executable, ".self-audit/published_coverage.py"]))
if phase == "inventory":
    assert module == "compiler" and not plan and not suite
    import json
    import time
    sys.path.insert(0, str(Path(".self-audit/compiler").resolve()))
    from lane import export
    from judge import read_inputs
    from platform_inventory import inventory
    output = Path("audit-output/compiler-inventory").resolve()
    output.mkdir(exist_ok=True)
    end = time.monotonic() + 3600
    cfg, _, _ = read_inputs(export(Path.cwd(), output, None, end))
    suites = json.loads(Path(".self-audit/compiler/tests.json").read_text(encoding="utf-8"))
    print(json.dumps(inventory(cfg, suites, output / "original", end, all_tests=True)), flush=True)
    sys.exit(0)
if phase == "windows-coverage":
    assert os.name == "nt" and not suite and not plan
    sys.exit(subprocess.call([sys.executable, ".self-audit/windows_coverage.py"]))
if phase == "oracle":
    assert module == "gradle-plugin" and not suite and not plan
    sys.exit(subprocess.call([sys.executable, ".self-audit/hand_edits.py"]))
groups = ("1","2","3","4","5","6","7","8","android")
if phase == "windows-retry":
    assert os.name == "nt"
    temp_root = (Path(os.environ["RUNNER_TEMP"]) / "mutakt-test-temp").resolve()
    temp_root.mkdir(exist_ok=True)
    os.environ["MUTAKT_AUDIT_JAVA_TMP"] = str(temp_root)
    if suite == "windows-roster":
        assert module == "gradle-plugin" and not plan and int(os.environ["SHARDS"]) == len(groups)
        sys.exit(subprocess.call([*args, "--phase", "roster", "--suite", groups[int(os.environ["SHARD"])]]))
if phase in {"retry", "windows-retry"} and not suite:
    assert plan
    if module == "gradle-plugin":
        assert phase == "windows-retry"
        args.extend(["--phase", "full", "--suite", "windows", "--pending", str(path)])
    else:
        args.extend(["--phase", "full"] if module == "runner" else ["--mode", "full"])
if phase == "profile":
    assert module == "gradle-plugin" and not suite
    args.extend(["--phase", "profile"])
elif phase == "targeted":
    assert module == "gradle-plugin" and not suite and plan
    profiles = Path(".self-audit/plans/profiles.tsv").resolve(strict=True)
    args.extend(["--phase", "targeted", "--profiles", str(profiles)])
if suite:
    assert phase in {"judge","windows-retry"} and module == "gradle-plugin" and plan
    if suite == "all-groups":
        total = int(os.environ["SHARDS"])
        assert plan and total % len(groups) == 0
        site_shard, group_index = divmod(int(os.environ["SHARD"]), len(groups))
        assert 0 <= site_shard < total // len(groups)
        args[args.index("--shard") + 1] = str(site_shard)
        args[args.index("--shards") + 1] = str(total // len(groups))
        suite = groups[group_index]
    assert suite in groups
    args.extend(["--phase", "full", "--suite", suite, "--pending", str(path)])
sys.exit(subprocess.call(args))
