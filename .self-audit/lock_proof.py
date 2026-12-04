"""Validate the original-runner report and the independent source-edit observation."""
import csv
import hashlib
import json
from pathlib import Path

from catalog import REVIEWED_JARS, REVISION


def verify(directory, reference, test_digest, platform):
    read=lambda file:json.loads((directory/file).read_text(encoding="utf-8"))
    receipt=read("receipt.json")
    assert receipt["source"]==REVISION and receipt["site"]==reference and receipt["platform"]==platform
    assert receipt["runner"]==REVIEWED_JARS["runner"] and receipt["testSourceSha256"]==test_digest
    assert receipt["owner"]=="dev.mutakt.gradle.MutateLockFilesTest"
    row,=list(csv.reader((directory/"report.tsv").read_text(encoding="utf-8").splitlines(),delimiter="\t"))
    assert receipt["report"]==row and (row[0],row[1],row[3],row[5])==tuple(reference[k] for k in ("id","operator","line","column"))
    assert row[4]=="TIMED_OUT" and row[2].replace("\\","/").endswith("/"+reference["file"])
    assert any("running at last checkpoint:" in t and "[class:"+receipt["owner"]+"]" in t for t in row[6:])
    args=read("command.json")
    assert args[args.index("--max-parallel-forks")+1]=="1" and args[args.index("--failure-repeats")+1]=="2"
    assert (directory/"tests.txt").read_text(encoding="utf-8").splitlines()==[receipt["owner"]]
    hand=read("hand-comparison.json")
    assert len(hand["results"])==9 and [r["mode"] for r in hand["results"]]==[
        "original","offBefore","active","offControl","repeat1","repeat2","offAfter","hand1","hand2"]
    for r in hand["results"]:
        raw=dict(row.split("=",1) for row in (directory/"worker"/(r["mode"]+".txt")).read_text(encoding="utf-8").splitlines())
        assert raw=={k:v for k,v in r.items() if k!="mode"}
        active=r["mode"] in ("active","repeat1","repeat2")
        assert r["selection"]==(reference["id"] if active else "")
        if active or r["mode"].startswith("hand"):
            assert r["result"]=="running" and int(r["sameMethodMillis"])>=3000
        else:
            assert r["result"]=="acquired"
    a=(directory/"original/MutateFileLock.kt").read_text(encoding="utf-8")
    b=(directory/"hand/MutateFileLock.kt").read_text(encoding="utf-8")
    expression="while (read.hasRemaining() && reader.read"
    assert a.count(expression)==1 and a.replace(expression,expression.replace(" && "," || "))==b
    source=(Path(__file__).resolve().parents[1]/reference["file"]).read_bytes().replace(b"\r\n",b"\n").decode("utf-8")
    assert source==a
    return hashlib.sha256((directory/"receipt.json").read_bytes()).hexdigest()
