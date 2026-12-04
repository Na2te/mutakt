"""Exercise each selected runner gate with the frozen gradle-plugin integration assertions."""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import time
from zipfile import ZipFile, ZIP_DEFLATED

tools=Path(__file__).resolve().parent
sys.path.insert(0,str(tools.parent))
from catalog import REVISION, VERSION, REVIEWED_JARS, read_table
from test_sources import snapshot

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def save(path,data):
    temp=path.with_suffix(".new")
    temp.write_text(json.dumps(data,indent=2)+"\n",encoding="utf-8")
    temp.replace(path)

def cp(paths):
    return os.pathsep.join(map(str,paths))

def run(args,directory,log,env):
    with log.open("wb") as output:
        return subprocess.run(args,cwd=directory,stdout=output,stderr=subprocess.STDOUT,env=env,timeout=1000).returncode

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    for name in ("project","instrumented-project","repository","out","inputs"):
        parser.add_argument("--"+name,type=Path)
    parser.add_argument("--sites",type=int,nargs="+",default=[791,796,798])
    opt=parser.parse_args()
    ids=opt.sites
    assert ids==sorted(set(ids)) and set(ids)<={791,796,798}
    project=(opt.project or Path.cwd()).resolve()
    buildroot=(opt.instrumented_project or project).resolve()
    repo=(opt.repository or project/"build/repo").resolve()
    out=(opt.out or project/"audit-output/cross-confirmed").resolve()
    tmp=out/"tmp"
    tmp.mkdir(parents=True,exist_ok=False)
    (out/"jars").mkdir()
    (out/"trials").mkdir()
    source=snapshot(project)
    source_hash=source["source_sha256"]
    pinned={r["path"]:r["source_sha256"] for r in source["files"]}
    owner="dev/mutakt/gradle/ModuleWithoutTestsTest"
    test_path="gradle-plugin/src/test/kotlin/"+owner+".kt"
    assert pinned[test_path]=="7cc4afe6a33813aef7cb2f7b576d53bc3fe6529ffe730463fe262069fe92a8c5"
    wrapper=project/("gradlew.bat" if os.name=="nt" else "gradlew")
    registry="-Dorg.gradle.daemon.registry.base="+str(tmp/"daemon")
    env={k:v for k,v in os.environ.items() if k not in {"_JAVA_OPTIONS","JAVA_TOOL_OPTIONS","JDK_JAVA_OPTIONS","MUTAKT_MUTANT","GRADLE_RO_DEP_CACHE"}}
    env["GRADLE_OPTS"]=registry
    options=[str(wrapper),registry,"--console=plain","--no-build-cache","--no-configuration-cache","--max-workers=2","-Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_11_X64"]
    if os.name=="nt": options.append("--offline")
    config=opt.inputs or tmp/"inputs.json"
    if not opt.inputs:
        assert run([*options,"-I",str(tools.parent/"runner-oracle.init.gradle"),"-PrunnerOracleInputs="+str(config),":runner:exportRunnerOracle"],project,tmp/"export.log",env)==0
    cfg=json.loads(config.read_text(encoding="utf-8"))
    java=Path(cfg["java"])
    javac=java.with_name("javac.exe" if os.name=="nt" else "javac")
    cache=Path(cfg["gradleHome"])/"caches"
    def cached(group,artifact,version):
        return next((cache/"modules-2/files-2.1"/group/artifact/version).glob(f"*/{artifact}-{version}.jar"))
    asm=cached("org.ow2.asm","asm","9.11.1")
    lib=tmp/"tools"
    lib.mkdir()
    junit=[cached("org.junit.platform","junit-platform-"+n,"6.1.3") for n in ("launcher","engine","commons")]
    assert run([javac,"-cp",asm,"-d",lib,tools/"CrossSuiteTransform.java"],project,tmp/"asm.log",env)==0
    assert run([javac,"--release","11","-d",lib,tools/"CrossSuiteGate.java"],project,tmp/"gate.log",env)==0
    assert run([javac,"--release","17","-cp",cp(junit),"-d",lib,tools/"CrossTestListener.java"],project,tmp/"listener.log",env)==0
    listener=tmp/"observer.jar"
    with ZipFile(listener,"w") as jar:
        jar.write(lib/"audit/cross/CrossTestListener.class","audit/cross/CrossTestListener.class")
        jar.writestr("META-INF/services/org.junit.platform.launcher.TestExecutionListener","audit.cross.CrossTestListener\n")
    rel=Path("io/github/na2te/mutakt-runner")/VERSION
    regular,=(repo/rel).glob("*.module")
    regular=regular.with_suffix(".jar")
    assert sha(regular)==REVIEWED_JARS["runner"]
    module=buildroot/"build/self-mutation"/VERSION/"modules/runner"
    catalog=read_table(module/"mutakt/catalog/mutants.tsv")
    reference={r["id"]:r for r in read_table(tools.parent/"reference.tsv")}
    mapped={}
    for n in ids:
        ref=reference[f":runner#{n}"]
        row,=[r for r in catalog if all(r[k]==ref[k] for k in ("line","column","operator")) and
              Path(r["file"]).resolve()==(buildroot/ref["file"]).resolve()]
        mapped[n]=int(row["id"].split("#")[1])
    assert len(set(mapped.values()))==len(ids)
    codebase=module/"classes/kotlin/mutakt"
    kit=tmp/"kit"
    kit.mkdir()
    (kit/"gradle.properties").write_text("org.gradle.jvmargs=-Xmx512m -XX:MaxMetaspaceSize=384m -XX:ActiveProcessorCount=2 -Dfile.encoding=UTF-8\n",encoding="utf-8")
    kotlin=[cached("org.jetbrains.kotlin",n,"2.4.21") for n in ("kotlin-stdlib","kotlin-compiler-embeddable","kotlin-build-tools-api","kotlin-daemon-embeddable","kotlin-script-runtime")]
    kotlin += [cached("org.jetbrains","annotations","13.0"),cached("org.jetbrains.kotlin","kotlin-reflect","1.6.10"),cached("org.jetbrains.kotlinx","kotlinx-coroutines-core-jvm","1.8.0")]
    runtime_module,=(repo/"io/github/na2te/mutakt-runtime"/VERSION).glob("*.module")
    runtime=runtime_module.with_suffix(".jar")
    assert sha(runtime)==REVIEWED_JARS["runtime"]
    package="dev/mutakt/runner/"
    gates={"ordinary":(repo,sha(regular))}
    shutil.copyfile(regular,out/"jars/ordinary.jar")
    physical={}
    changes={791:("testsFoundCount == 0L","testsFoundCount != 0L"),796:("containersAbortedCount == 0L","containersAbortedCount != 0L"),
             798:("containersAbortedCount == 0L &&","containersAbortedCount == 0L ||")}
    for kind in ["gated",*[f"hand-{n}" for n in ids]]:
        classes=codebase
        if kind.startswith("hand-"):
            n=int(kind[5:])
            ref=reference[f":runner#{n}"]
            raw=subprocess.check_output(["git","show",REVISION+":"+ref["file"]],cwd=project).decode("utf-8")
            lines=raw.splitlines(keepends=True)
            line=int(ref["line"])-1
            old,new=changes[n]
            assert lines[line].count(old)==1
            lines[line]=lines[line].replace(old,new)
            files=out/"sources"/kind
            files.mkdir(parents=True)
            edit=files/"TestRunMain.kt"
            edit.write_bytes("".join(lines).encode("utf-8"))
            physical[str(n)]={"path":edit.relative_to(out).as_posix(),"sha256":sha(edit),"original":hashlib.sha256(raw.encode()).hexdigest()}
            classes=tmp/(kind+"-kotlin")
            args=[java,"-Xmx384m","-cp",cp(kotlin),"org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-no-stdlib","-no-reflect","-module-name","runner","-jvm-target","11",
                  "-classpath",cp([regular,runtime,*cfg["classpath"]]),"-Xfriend-paths="+str(regular),"-d",classes,edit]
            assert run(args,project,files/"compile.log",env)==0
        transformed=tmp/(kind+"-transformed")
        transformed.mkdir()
        assert run([java,"-cp",cp([lib,asm]),"CrossSuiteTransform",classes/package,transformed],project,tmp/(kind+"-asm.log"),env)==0
        repository=tmp/("repo-"+kind)
        shutil.copytree(repo,repository)
        product=repository/rel/regular.name
        with ZipFile(regular) as old,ZipFile(product,"w",compression=ZIP_DEFLATED) as jar:
            for entry in old.infolist():
                if entry.filename==package+"TestRunMain.class" or entry.filename.startswith(package+"TestRunMain$"): continue
                jar.writestr(entry,old.read(entry))
            for cls in sorted(transformed.glob("*.class")): jar.write(cls,package+cls.name)
            jar.write(lib/"audit/cross/CrossSuiteGate.class","audit/cross/CrossSuiteGate.class")
            jar.writestr("audit-cross.properties","root="+out.as_posix()+"\nobserved="+",".join(map(str,mapped.values()))+"\n")
        metadata=product.with_suffix(".module")
        def hashes(file):
            data=file.read_bytes()
            return {k:hashlib.new(k,data).hexdigest() for k in ("md5","sha1","sha256","sha512")}
        info=json.loads(metadata.read_text(encoding="utf-8"))
        for variant in info["variants"]:
            for entry in variant.get("files",[]):
                if entry["name"].endswith(".jar"): entry.update(hashes(product),size=product.stat().st_size)
        save(metadata,info)
        for file in (metadata,product):
            for k,value in hashes(file).items(): file.with_suffix(file.suffix+"."+k).write_text(value,encoding="ascii")
        shutil.copyfile(product,out/"jars"/(kind+".jar"))
        gates[kind]=(repository,sha(product))
    schedule=[("ordinary",None),("before",None),*[("initial-"+str(n),n) for n in ids],("control",None)]
    schedule += [(f"repeat{attempt}-{n}",n) for attempt in (1,2) for n in ids]+[("after",None)]
    schedule += [(f"hand-{n}",n) for n in ids]
    for stage,n in schedule:
        hand=stage.startswith("hand-")
        kind=stage if hand or stage=="ordinary" else "gated"
        repository,jar_sha=gates[kind]
        selected=-1 if n is None or hand else mapped[n]
        folder=out/"trials"/stage
        (folder/"forks").mkdir(parents=True)
        marker=out/"selection.new"
        marker.write_text("trials/"+stage+"\t"+str(selected)+"\n",encoding="utf-8")
        marker.replace(out/"selection.tsv")
        result=project/"gradle-plugin/build/test-results/test/TEST-dev.mutakt.gradle.ModuleWithoutTestsTest.xml"
        result.unlink(missing_ok=True)
        cmd=[*options,"-I",str(tools/"consumer.init.gradle"),"-PcrossRepo="+str(repository),"-PcrossKit="+str(kit),
             "-PcrossListener="+str(listener),"-PcrossInvocations="+str(folder/"invocations.tsv"),"-PcrossReadCache="+str(cache),
             ":gradle-plugin:test","--tests","dev.mutakt.gradle.ModuleWithoutTestsTest.test helpers without tests leave dependency mutants to the consumer*",
             "--rerun","-x","publishAllPublicationsToLocalRepository"]
        start=time.time_ns()
        code=run(cmd,project,folder/"gradle.log",env)
        assert result.is_file(),f"Missing test XML for {stage}. Inspect {folder}/gradle.log"
        shutil.copyfile(result,folder/"test.xml")
        actual_class=project/"gradle-plugin/build/classes/kotlin/test"/(owner+".class")
        sample_class=actual_class.with_name("SampleProject.class")
        assert actual_class.is_file() and sample_class.is_file()
        row={"stage":stage,"site":n,"selector":selected,"start":start,"end":time.time_ns(),"exit":code,"jarSHA256":jar_sha,
             "xmlSHA256":sha(folder/"test.xml"),"logSHA256":sha(folder/"gradle.log"),"classSHA256":sha(actual_class),
             "sampleClassSHA256":sha(sample_class),"invocationsSHA256":sha(folder/"invocations.tsv"),
             "forks":{f.name:sha(f) for f in sorted((folder/"forks").glob("*.tsv"))}}
        save(folder/"trial.json",row)
        from check import check_trial
        check_trial(folder,row,mapped)
        print(platform.system(),stage,code,flush=True)
    assert snapshot(project)==source
    save(out/"complete.json",{"source":REVISION,"testSourceSHA256":source_hash,"method":"test helpers without tests leave dependency mutants to the consumer",
         "originalRunnerSHA256":sha(regular),"integrationSourceSHA256":pinned[test_path],"harnessSourceSHA256":pinned[test_path.replace("ModuleWithoutTestsTest","SampleProject")],
         "platform":platform.system(),"mapped":mapped,"schedule":[s for s,_ in schedule],"handEdits":physical,
         "trials":{s:sha(out/"trials"/s/"trial.json") for s,_ in schedule}})
    from check import verify
    result=verify(out)
    save(out/"verified.json",result)
    print(result["platform"],result["sites"],len(result["outcomes"]),"verified Gradle trials",flush=True)

if __name__=="__main__":
    main()
