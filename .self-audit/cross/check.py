"""Validate the archived Gradle XML, each parameter's interval and every started test JVM."""
import csv
import hashlib
import json
from pathlib import Path
import subprocess
import sys
from xml.etree import ElementTree
from zipfile import ZipFile

here=Path(__file__).resolve().parent
sys.path.insert(0,str(here.parent))
from catalog import REVISION,REVIEWED_JARS,read_table

def sha(path): return hashlib.sha256(path.read_bytes()).hexdigest()
def read(path): return json.loads(path.read_text(encoding="utf-8"))

def check_trial(folder,row,mapped):
    stage=folder.name
    n=row["site"]
    strict=n is not None
    assert row["stage"]==stage and row["start"]<row["end"]
    assert row["selector"]==(-1 if not strict or stage.startswith("hand-") else mapped[n])
    assert sha(folder/"test.xml")==row["xmlSHA256"] and sha(folder/"gradle.log")==row["logSHA256"]
    assert sha(folder/"invocations.tsv")==row["invocationsSHA256"]
    framed={key:{} for key in ("junit","gradle")}
    for line in (folder/"invocations.tsv").read_text(encoding="utf-8").splitlines():
        event,stamp,name,identity,test_digest=line.split("\t")
        mode,=[m for m in framed if '"'+m+'"' in name]
        assert test_digest==row["classSHA256"] and "[class:dev.mutakt.gradle.ModuleWithoutTestsTest]" in identity
        assert "test helpers without tests leave dependency mutants to the consumer" in identity
        assert name=={"junit":'[1] "junit"',"gradle":'[2] "gradle"'}[mode]
        record=framed[mode]
        previous=record.setdefault("id",identity)
        assert previous==identity
        key="start" if event=="start" else "end"
        assert key not in record
        record[key]=int(stamp)
        if key=="end":
            assert event==("FAILED" if strict and mode=="junit" else "SUCCESSFUL")
    assert framed["junit"]["end"]<=framed["gradle"]["start"] or framed["gradle"]["end"]<=framed["junit"]["start"]
    scopes={m:{} for m in framed}
    activated={m:[] for m in framed}
    forks={p.name:sha(p) for p in (folder/"forks").glob("*.tsv")}
    assert forks==row["forks"] and bool(forks)==(stage!="ordinary")
    for name in forks:
        with (folder/"forks"/name).open(encoding="utf-8",newline="") as stream:
            first,*events=list(csv.reader(stream,delimiter="\t"))
        event,stamp,trial,selected,jar,workdir=first
        assert event=="start" and trial=="trials/"+stage and selected==str(row["selector"]) and jar==row["jarSHA256"]
        mode,=[key for key,v in framed.items() if v["start"]<=int(stamp)<=v["end"]]
        bucket=scopes[mode].setdefault(workdir,{"jvms":0,"selectedReached":0})
        bucket["jvms"]+=1
        marked=False
        for key,idx,enabled in events:
            assert key=="gate" and int(idx) in mapped.values() and enabled==str(int(idx)==row["selector"]).lower()
            if enabled=="true":
                marked=True
        if marked:
            bucket["selectedReached"]+=1
            activated[mode].append(name)
        if stage.startswith("hand-"): assert not events
    if strict and not stage.startswith("hand-"): assert activated["junit"],(stage,scopes)
    subjects={}
    for case in ElementTree.parse(folder/"test.xml").iter("testcase"):
        mode,=[m for m in framed if '"'+m+'"' in case.get("name","")]
        assert mode not in subjects and case.get("classname")=="dev.mutakt.gradle.ModuleWithoutTestsTest"
        assert case.find("skipped") is None and case.find("error") is None
        failure=case.find("failure")
        if strict and mode=="junit":
            assert failure is not None
            text=failure.get("message","")+" "+(failure.text or "")
            line=137 if n==798 else 121
            exception="org.gradle.testkit.runner.UnexpectedBuildSuccess" if n==798 else "org.gradle.testkit.runner.UnexpectedBuildFailure"
            assert failure.get("type")==exception and f"ModuleWithoutTestsTest.kt:{line}" in text and ":core:mutate" in text
            if n==798:
                assert "BUILD SUCCESSFUL" in text and "no test classes with runnable tests were discovered" in text
            else:
                assert "mutateAggregate" in text and "no test passed" in text
            subjects[mode]={"id":framed[mode]["id"],"outcome":"failed","exception":exception,"sourceLine":line}
        else:
            assert failure is None
            subjects[mode]={"id":framed[mode]["id"],"outcome":"passed"}
    assert set(subjects)==set(framed) and row["exit"]==int(strict)
    return {"cases":subjects,"forksByParameterAndDirectory":scopes}

def verify(out):
    receipt=read(out/"complete.json")
    assert receipt["source"]==REVISION and receipt["integrationSourceSHA256"]=="7cc4afe6a33813aef7cb2f7b576d53bc3fe6529ffe730463fe262069fe92a8c5"
    assert receipt["originalRunnerSHA256"]==sha(out/"jars/ordinary.jar")==REVIEWED_JARS["runner"]
    assert receipt["platform"] in {"Linux","Windows"}
    mapped={int(k):v for k,v in receipt["mapped"].items()}
    ids=sorted(mapped)
    assert set(ids)<={791,796,798} and ids and len(set(mapped.values()))==len(ids)
    sequence=["ordinary","before",*[f"initial-{n}" for n in ids],"control",*[f"repeat{r}-{n}" for r in (1,2) for n in ids],"after",*[f"hand-{n}" for n in ids]]
    assert receipt["schedule"]==sequence and set(receipt["trials"])==set(sequence)
    reference={r["id"]:r for r in read_table(here.parent/"reference.tsv")}
    changes={791:("testsFoundCount == 0L","testsFoundCount != 0L"),796:("containersAbortedCount == 0L","containersAbortedCount != 0L"),798:("containersAbortedCount == 0L &&","containersAbortedCount == 0L ||")}
    for n in ids:
        ref=reference[f":runner#{n}"]
        original=subprocess.check_output(["git","show",REVISION+":"+ref["file"]],cwd=here)
        hand=receipt["handEdits"][str(n)]
        assert hashlib.sha256(original).hexdigest()==hand["original"] and sha(out/hand["path"])==hand["sha256"]
        lines=original.decode().splitlines(keepends=True)
        at=int(ref["line"])-1
        old,new=changes[n]
        assert lines[at].count(old)==1
        lines[at]=lines[at].replace(old,new)
        assert (out/hand["path"]).read_bytes()=="".join(lines).encode()
    def surrounding(jar):
        with ZipFile(jar) as z:
            return {n:hashlib.sha256(z.read(n)).hexdigest() for n in z.namelist() if n.endswith(".class") and
                    n!="dev/mutakt/runner/TestRunMain.class" and not n.startswith("dev/mutakt/runner/TestRunMain$") and n!="audit/cross/CrossSuiteGate.class"}
    original=surrounding(out/"jars/ordinary.jar")
    for jar in (out/"jars").glob("*.jar"): assert surrounding(jar)==original
    measured={}
    previous=0
    sources=set()
    for stage in sequence:
        folder=out/"trials"/stage
        row=read(folder/"trial.json")
        assert sha(folder/"trial.json")==receipt["trials"][stage] and previous<=row["start"]
        previous=row["end"]
        kind=stage if stage.startswith("hand-") or stage=="ordinary" else "gated"
        assert sha(out/"jars"/(kind+".jar"))==row["jarSHA256"]
        expected=int(stage.rsplit("-",1)[1]) if "-" in stage else None
        assert row["site"]==expected
        sources.add((row["classSHA256"],row["sampleClassSHA256"]))
        measured[stage]=check_trial(folder,row,mapped)
    assert len(sources)==1
    for stage in ("before","control","after"): assert measured[stage]["cases"]==measured["ordinary"]["cases"]
    for n in ids:
        assert all(measured[f"{stage}-{n}"]["cases"]==measured[f"initial-{n}"]["cases"] for stage in ("repeat1","repeat2","hand"))
    summary={"source":REVISION,"platform":receipt["platform"],"sites":ids,"suite":"ModuleWithoutTestsTest, both original parameter invocations",
             "outcomes":measured,"scope":"supplemental cross-module detection with controls, repeats and compiled hand edits"}
    return summary

if __name__=="__main__":
    output=Path(sys.argv[1]).resolve()
    result=verify(output)
    (output/"verified.json").write_text(json.dumps(result,indent=2)+"\n",encoding="utf-8")
    print(result["platform"],result["sites"],len(result["outcomes"]))
