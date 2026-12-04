"""Confirm a stalled lock-file read with the release runner's two-round timeout rule."""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import time

from catalog import REVIEWED_JARS, REVISION, read_table
from test_sources import record

tools = Path(__file__).resolve().parent
parser = argparse.ArgumentParser()
parser.add_argument("--workspace", type=Path, default=Path.cwd())
parser.add_argument("--repo", type=Path)
parser.add_argument("--output", type=Path, default=Path("audit-output/lock-timeout"))
parser.add_argument("--registry", type=Path)
opts = parser.parse_args()
root, out = opts.workspace.resolve(), opts.output.resolve()
out.mkdir(parents=True, exist_ok=True)
repo = (opts.repo or root/"build/repo").resolve()
test_digest = record(root,out/"test-sources.json")
env = dict(os.environ, MUTAKT_MUTANT="")
for key in ("JAVA_TOOL_OPTIONS","_JAVA_OPTIONS","JDK_JAVA_OPTIONS"):
    env.pop(key,None)
wrapper = root/("gradlew.bat" if os.name=="nt" else "gradlew")
command = [str(wrapper),"--console=plain","--max-workers=1","--no-build-cache","-I",str(root/"gradle/self-mutation.init.gradle"),
           "-I",str(tools/"gradle-plugin/lock-timeout-inputs.init.gradle"),"-PselfMutaktVersion=0.2.2-SNAPSHOT",
           "-PselfMutaktRepository="+str(repo),"-Pmutakt=true","-PlockAuditInputs="+str(out/"inputs.json"),
           "-Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_11_X64",":gradle-plugin:exportLockAuditInputs"]
if opts.registry:
    argument = "-Dorg.gradle.daemon.registry.base="+str(opts.registry.resolve())
    env["GRADLE_OPTS"] = argument
    command.insert(1,argument)
with (out/"export.log").open("wb") as log:
    subprocess.run(command,cwd=root,env=env,stdout=log,stderr=subprocess.STDOUT,check=True)
cfg=json.loads((out/"inputs.json").read_text(encoding="utf-8"))
assert cfg["repeats"]==2 and cfg["floor"] is None
for name in ("runner","runtime"):
    jar, = [Path(p) for p in cfg["runner"] if Path(p).name.startswith("mutakt-"+name+"-")]
    assert hashlib.sha256(jar.read_bytes()).hexdigest()==REVIEWED_JARS[name]
ref, = [r for r in read_table(tools/"reference.tsv") if r["id"]==":gradle-plugin#332"]
site, = [r for r in read_table(Path(cfg["catalog"])) if r["id"]==ref["id"]]
assert all(site[k]==ref[k] for k in ("operator","line","column"))
assert site["file"].replace("\\","/").endswith("/"+ref["file"])
assert "read.hasRemaining() && reader.read" in (root/ref["file"]).read_text(encoding="utf-8").splitlines()[int(ref["line"])-1]
with (out/"sites.tsv").open("w",encoding="utf-8",newline="") as f:
    writer=csv.DictWriter(f,fieldnames=list(ref),delimiter="\t",lineterminator="\n")
    writer.writeheader()
    writer.writerow({**site,"file":(root/ref["file"]).as_posix()})
owner="dev.mutakt.gradle.MutateLockFilesTest"
(out/"tests.txt").write_text(owner+"\n",encoding="utf-8")
(out/"classpath.txt").write_text("\n".join(cfg["classpath"]),encoding="utf-8")
(out/"args.txt").write_bytes("\0".join(cfg["jvmArgs"]).encode("utf-8"))
args=[cfg["java"],"-Xmx256m","-cp",os.pathsep.join(cfg["runner"]),"dev.mutakt.runner.MainKt",
      "--catalog",out/"sites.tsv","--report",out/"report.tsv","--failure-log",out/"failures.tsv",
      "--failure-log-checksum",out/"failures.sha256","--test-class-names-file",out/"tests.txt",
      "--classpath-file",out/"classpath.txt","--jvm-args-file",out/"args.txt","--java",cfg["java"],
      "--work-dir",out/"work","--root-dir",root,"--gradle-user-home",cfg["gradleHome"],
      "--max-parallel-forks","1","--failure-repeats","2","--fail-on-empty-discovery","true"]
args=list(map(str,args))
(out/"command.json").write_text(json.dumps(args,indent=2),encoding="utf-8")
start=time.monotonic()
with (out/"run.log").open("wb") as log:
    subprocess.run(args,cwd=cfg["cwd"],env=env,stdout=log,stderr=subprocess.STDOUT,check=True,timeout=1200)
row, = list(csv.reader((out/"report.tsv").read_text(encoding="utf-8").splitlines(),delimiter="\t"))
assert (row[0],row[1],row[3],row[5])==(ref["id"],ref["operator"],ref["line"],ref["column"])
assert row[4] in {"TIMED_OUT","UNSTABLE","CRASHED","UNRESOLVED","SURVIVED","KILLED"}
result={"source":REVISION,"platform":platform.system(),"site":ref,"owner":owner,"testSourceSha256":test_digest,
        "runner":REVIEWED_JARS["runner"],"seconds":round(time.monotonic()-start,1),"report":row}
(out/"receipt.json").write_text(json.dumps(result,indent=2)+"\n",encoding="utf-8")
print(json.dumps(result),flush=True)
