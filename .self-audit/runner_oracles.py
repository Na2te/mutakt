"""Compare a frozen, single selected site with an ordinary build of its one source edit."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import subprocess
import tempfile
from catalog import REVISION, VERSION, REVIEWED_JARS, read_table
from test_sources import snapshot

tools = Path(__file__).resolve().parent
test_revision = "0adf358cfa8c3a871dd5a754ad2efabbf7ee75b6"
discovery_prefix = ("summary.testsFoundCount == 0L && summary.totalFailureCount == 0L &&\n"
                    "        summary.containersSkippedCount == 0L && summary.containersAbortedCount == 0L")
enclosed_test = "only the Enclosed runner owns its static JUnit 4 member classes"
tags_test = "nested Jupiter tests obey tag filters without Vintage on the classpath"
missing_test = "missing class diagnostics count names beyond the first five"
foreign_details = "foreign failure details require binary class names and positive source lines"
gradle_launcher = "the nested command selects the Gradle launcher among distribution libraries"
junit4_selection = "JUnit 4 classes are selected from their class files like Gradle"
specs = {
    15: ("ClasspathSnapshot","ClasspathSnapshotTest",missing_test,"NegateComparison","missing.size > 5","missing.size <= 5"),
    16: ("ClasspathSnapshot","ClasspathSnapshotTest",missing_test,"ConditionalBoundary","missing.size > 5","missing.size >= 5"),
    17: ("ClasspathSnapshot","ClasspathSnapshotTest",missing_test,"ReplaceArithmetic","missing.size - 5","missing.size + 5"),
    59: ("ClasspathSnapshot","ClasspathSnapshotTest","standalone classpath jars count toward the file limit",
         "RemoveUnitCall","budget.addFile(source)","Unit"),
    60: ("ClasspathSnapshot","ClasspathSnapshotTest","classpath copies preserve POSIX permissions on standalone and nested files",
         "RemoveUnitCall","copyPermissions(source, copy)","Unit"),
    61: ("ClasspathSnapshot","ClasspathSnapshotTest","a link inside a classpath directory stops the copy without following it",
         "NegateEquality","dir != root","dir == root"),
    62: ("ClasspathSnapshot","ClasspathSnapshotTest","a link inside a classpath directory stops the copy without following it",
         "ReplaceLogical","attributes.isSymbolicLink || attributes.isOther","attributes.isSymbolicLink && attributes.isOther"),
    83: ("ClasspathSnapshot","ClasspathSnapshotTest","only verified artifacts of the Gradle dependency store are used in place",
         "TrueReturn","return false","return true"),
    89: ("ClasspathSnapshot","ClasspathSnapshotTest","the byte and file limits stop the copy as it streams and leave no partial copy",
         "ConditionalBoundary","++files > limits.maxFiles","++files >= limits.maxFiles"),
    92: ("ClasspathSnapshot","ClasspathSnapshotTest","the byte and file limits stop the copy as it streams and leave no partial copy",
         "ConditionalBoundary","bytes > limits.maxBytes","bytes >= limits.maxBytes"),
    104: ("DiagnosticTail","DiagnosticTailTest","interrupted close releases the diagnostic stream and restores the interrupt",
          "RemoveUnitCall","Thread.currentThread().interrupt()","Unit"),
    148: ("FailureLog","FailureLogTest","assertion details are accepted up to the per-attempt byte limit",
          "ConditionalBoundary","bytes.size > DIAGNOSTIC_ATTEMPT_BYTES","bytes.size >= DIAGNOSTIC_ATTEMPT_BYTES"),
    105: ("FailureDetails", "FailureLogTest", "a full detail buffer skips the next throwable without reading its stack",
          "ReplaceArithmetic", "DIAGNOSTIC_ATTEMPT_BYTES - bytes", "DIAGNOSTIC_ATTEMPT_BYTES + bytes"),
    125: ("FailureLogKt", "FailureLogTest", foreign_details, "ReplaceLogical",
          "part.isNotEmpty() && part.first().isJavaIdentifierStart()", "(part.isNotEmpty() || part.first().isJavaIdentifierStart())"),
    135: ("FailureLog", "FailureLogTest", "a full failure log reserves space for its truncation marker", "ReplaceArithmetic",
          "contents.size() - TRUNCATED.size", "contents.size() + TRUNCATED.size"),
    141: ("FailureLog", "FailureLogTest", "a failure row that exactly fills its attempt budget is retained",
          "ConditionalBoundary", "row.size <= available", "row.size < available"),
    154: ("FailureLog", "FailureLogTest", foreign_details, "ConditionalBoundary",
          ".toIntOrNull() ?: 0) > 0", ".toIntOrNull() ?: 0) >= 0"),
    115: ("FailureDetails","FailureLogTest","marking the last failure ambiguous cannot push the file past its byte limit",
          "ConditionalBoundary","row.size <= DIAGNOSTIC_ATTEMPT_BYTES","row.size < DIAGNOSTIC_ATTEMPT_BYTES"),
    116: ("FailureDetails","FailureLogTest","per-attempt and per-task byte limits hold with parallel retries and multibyte IDs",
          "ReplaceArithmetic","bytes += row.size","bytes -= row.size"),
    117: ("FailureDetails","FailureLogTest","marking the last failure ambiguous cannot push the file past its byte limit",
          "ReplaceArithmetic","prefix.size + row.size","prefix.size - row.size"),
    118: ("FailureDetails","FailureLogTest","marking the last failure ambiguous cannot push the file past its byte limit",
          "ReplaceArithmetic","DIAGNOSTIC_ATTEMPT_BYTES - written","DIAGNOSTIC_ATTEMPT_BYTES + written"),
    120: ("FailureDetails","FailureLogTest","marking the last failure ambiguous cannot push the file past its byte limit",
          "ConditionalBoundary","prefix.size + row.size <= DIAGNOSTIC_ATTEMPT_BYTES","prefix.size + row.size < DIAGNOSTIC_ATTEMPT_BYTES"),
    124: ("FailureDetails","FailureLogTest","marking the last failure ambiguous cannot push the file past its byte limit",
          "ReplaceArithmetic","written += prefix.size + row.size","written -= prefix.size + row.size"),
    182: ("ForkedTests","ForkedTestsTest","a passing test JVM that changes the classpath invalidates its own result",
          "RemoveUnitCall","classes.checkUnchanged()","Unit"),
    230: ("ForkedTestsKt","ForkedTestsTest","the Java launcher can read argument files at the Windows path length boundary",
          "NegateComparison","path.length < 260","path.length >= 260"),
    231: ("ForkedTestsKt","ForkedTestsTest","the Java launcher can read argument files at the Windows path length boundary",
          "ConditionalBoundary","path.length < 260","path.length <= 260"),
    396: ("MainKt","MainTest","a failed direct baseline reports the Gradle test settings to check",
          "ZeroReturn","return 1","return 0"),
    247: ("GradleTestCommand", "GradleTestCommandTest", "whether the task timeout is cleared reaches the nested build through its properties",
          "RemoveUnitCall", "putAll(settings)", "Unit"),
    250: ("GradleTestCommand", "GradleTestCommandTest", gradle_launcher, "ReplaceLogical", " && ", " || "),
    251: ("GradleTestCommand", "GradleTestCommandTest", gradle_launcher, "NegateEquality",
          'it.extension == "jar"', 'it.extension != "jar"'),
    252: ("GradleTestCommand", "GradleTestCommandTest", gradle_launcher, "ReplaceLogical", " && ", " || "),
    253: ("JUnit4ClassFilesKt","JUnit4SelectionTest",junit4_selection,"FalseReturn",
          "classFile(internalName) ?: return true","classFile(internalName) ?: return false"),
    287: ("JUnit4ClassFilesKt","JUnit4SelectionTest",junit4_selection,"NegateEquality","5, 6 ->","5, !in 6..6 ->"),
    292: ("JUnit4ClassFilesKt","JUnit4SelectionTest",junit4_selection,"RemoveUnitCall",
          "input.skipFully(2 * input.readUnsignedShort())","2 * input.readUnsignedShort()"),
    293: ("JUnit4ClassFilesKt","JUnit4SelectionTest",junit4_selection,"RemoveUnitCall","skipMember(input)","Unit"),
    314: ("JUnit4ClassFilesKt","JUnit4SelectionTest",junit4_selection,"RemoveUnitCall","input.skipFully(6)","Unit"),
    315: ("JUnit4ClassFilesKt","JUnit4SelectionTest",junit4_selection,"RemoveUnitCall","input.skipFully(2)","Unit"),
    316: ("JUnit4ClassFilesKt","JUnit4SelectionTest",junit4_selection,"RemoveUnitCall","input.skipFully(input.readInt())","input.readInt()"),
    332: ("JUnit4ClassFilesKt","JUnit4SelectionTest",junit4_selection,"RemoveUnitCall","input.skipFully(4)","Unit"),
    791: ("TestRunMain","TestRunMainDiagnosticsTest","a helper class and an empty dynamic factory produce distinct discovery results",
          "NegateEquality","summary.testsFoundCount == 0L","summary.testsFoundCount != 0L"),
    792: ("TestRunMain","TestRunMainDiagnosticsTest","an engine failing before it registers tests reports its failure",
          "NegateEquality","summary.totalFailureCount == 0L","summary.totalFailureCount != 0L"),
    793: ("TestRunMain","TestRunMainDiagnosticsTest","an engine failing before it registers tests reports its failure",
          "ReplaceLogical","summary.testsFoundCount == 0L && summary.totalFailureCount == 0L",
          "(summary.testsFoundCount == 0L || summary.totalFailureCount == 0L)"),
    794: ("TestRunMain","TestRunMainDiagnosticsTest","a helper class and an empty dynamic factory produce distinct discovery results",
          "NegateEquality","summary.containersSkippedCount == 0L","summary.containersSkippedCount != 0L"),
    796: ("TestRunMain","TestRunMainDiagnosticsTest","a helper class and an empty dynamic factory produce distinct discovery results",
          "NegateEquality","summary.containersAbortedCount == 0L","summary.containersAbortedCount != 0L"),
    797: ("TestRunMain","TestRunMainDiagnosticsTest","an engine failing before it registers tests reports its failure",
          "ReplaceLogical",discovery_prefix,"(" + discovery_prefix.replace("&& summary.containersAbortedCount","|| summary.containersAbortedCount") + ")"),
    798: ("TestRunMain","TestRunMainDiagnosticsTest","a helper class and an empty dynamic factory produce distinct discovery results",
          "ReplaceLogical","summary.containersAbortedCount == 0L &&","summary.containersAbortedCount == 0L ||"),
    800: ("TestRunMain","TestRunMainDiagnosticsTest","a passing test JVM lets a short shutdown hook finish",
          "RemoveUnitCall","Thread.sleep(SHUTDOWN_LIMIT_MILLIS)","Unit"),
    807: ("TestRunMain","JUnit4SelectionTest",enclosed_test,"RemoveBooleanNegation","!Modifier.isStatic","Modifier.isStatic"),
    809: ("TestRunMain","JUnit4SelectionTest",enclosed_test,"FalseReturn"," = try {"," = (try {"),
    810: ("TestRunMain","JUnit4SelectionTest",tags_test,"TrueReturn","return false","return true"),
    811: ("TestRunMain","JUnit4SelectionTest",enclosed_test,"TrueReturn","?: return false","?: return true"),
    812: ("TestRunMain","JUnit4SelectionTest",enclosed_test,"NegateEquality","runner.name ==","runner.name !="),
    813: ("TestRunMain","JUnit4SelectionTest",enclosed_test,"TrueReturn",'return runner.name == "org.junit.experimental.runners.Enclosed"',
          'return (runner.name == "org.junit.experimental.runners.Enclosed").let { true }'),
    815: ("TestRunMain","JUnit4SelectionTest",tags_test,"NullReturn","options[name]?.split(',')","(options[name]?.split(',')).let { null as List<String>? }"),
}
parser = argparse.ArgumentParser()
parser.add_argument("--source",type=Path,default=Path.cwd())
parser.add_argument("--tests",type=Path)
parser.add_argument("--repository",type=Path)
parser.add_argument("--test-revision",default=test_revision)
parser.add_argument("--output",type=Path,default=Path("audit-output/strengthened-runner"))
parser.add_argument("--ids",type=int,nargs="+",default=[60,116,396])
opt = parser.parse_args()
test_revision=opt.test_revision
assert re.fullmatch(r"[0-9a-f]{40}",test_revision)
root = opt.source.resolve()
testroot = opt.tests.resolve() if opt.tests else Path(tempfile.mkdtemp(prefix="mutakt-runner-tests-",dir=os.environ.get("RUNNER_TEMP")))
out = opt.output.resolve()
out.mkdir(parents=True,exist_ok=True)
if not opt.tests:
    subprocess.run(["git","worktree","add","--detach",str(testroot),test_revision],cwd=root,check=True)
assert subprocess.check_output(["git","rev-parse","HEAD"],cwd=testroot,text=True).strip()==test_revision
subprocess.run(["git","diff","--quiet",REVISION,test_revision,"--",":(glob)**/src/main/**"],cwd=root,check=True)
test_snapshot=snapshot(testroot,revision=test_revision)
(out/"test-sources.json").write_text(json.dumps(test_snapshot,indent=2),encoding="utf-8")
env=dict(os.environ)
for key in ("_JAVA_OPTIONS","JAVA_TOOL_OPTIONS","JDK_JAVA_OPTIONS","MUTAKT_MUTANT"):
    env.pop(key,None)
def run(args,log,cwd=testroot,active="",timeout=420):
    with log.open("wb") as stream:
        return subprocess.run(list(map(str,args)),cwd=cwd,env=dict(env,MUTAKT_MUTANT=active),
                              stdout=stream,stderr=subprocess.STDOUT,timeout=timeout).returncode
wrapper=testroot/("gradlew.bat" if os.name=="nt" else "gradlew")
registry="-Dorg.gradle.daemon.registry.base="+str(out/"daemon")
env["GRADLE_OPTS"]=registry
opts=[registry,"--console=plain","--max-workers=2","--no-build-cache","-Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_11_X64"]
if os.name=="nt":
    opts.append("--offline")
assert run([wrapper,*opts,"-I",tools/"runner-oracle.init.gradle","-PrunnerOracleInputs="+str(out/"inputs.json"),
            ":runner:exportRunnerOracle"],out/"gradle.log")==0
cfg=json.loads((out/"inputs.json").read_text(encoding="utf-8"))
repository=(opt.repository or root/"build/repo").resolve()
def published(module):
    name="mutakt-"+module
    file,=[p for p in (repository/"io/github/na2te"/name/VERSION).glob("*.jar") if p.stem.split("-")[-1].isdigit()]
    assert hashlib.sha256(file.read_bytes()).hexdigest()==REVIEWED_JARS[module]
    return file
regular,runtime=published("runner"),published("runtime")
module=root/f"build/self-mutation/{VERSION}/modules/runner"
instrumented=module/"classes/kotlin/mutakt"
catalog=read_table(module/"mutakt/catalog/mutants.tsv")
reference={r["id"]:r for r in read_table(tools/"reference.tsv")}
java=Path(cfg["java"])
def cp(items): return os.pathsep.join(map(str,items))
def jar(group,artifact,version):
    stores=[Path(cfg["gradleHome"])/"caches/modules-2"]
    if os.getenv("GRADLE_RO_DEP_CACHE"): stores.append(Path(os.environ["GRADLE_RO_DEP_CACHE"]))
    return next(f for store in stores for f in (store/"files-2.1"/group/artifact/version).glob(f"*/{artifact}-{version}.jar"))
kotlin=[jar("org.jetbrains.kotlin",name,"2.4.21") for name in
        ("kotlin-stdlib","kotlin-compiler-embeddable","kotlin-build-tools-api","kotlin-daemon-embeddable","kotlin-script-runtime")]
kotlin += [jar("org.jetbrains","annotations","13.0"),jar("org.jetbrains.kotlin","kotlin-reflect","1.6.10"),
           jar("org.jetbrains.kotlinx","kotlinx-coroutines-core-jvm","1.8.0")]
driver=out/"driver"
driver.mkdir(exist_ok=True)
deps=[regular,runtime,*cfg["classpath"]]
assert run([java.with_name("javac.exe" if os.name=="nt" else "javac"),"--release","11","-cp",cp(deps),
            "-d",driver,tools/"RunnerOracle.java"],out/"javac.log")==0
for index in opt.ids:
    clazz,test,method,operator,old,new=specs[index]
    base_id=f":runner#{index}"
    row=reference[base_id]
    assert row["operator"]==operator
    match,=[r for r in catalog if r["operator"]==operator and r["line"]==row["line"] and r["column"]==row["column"]
            and Path(r["file"]).resolve()==(root/row["file"]).resolve()]
    active=match["id"]
    folder=out/str(index)
    hand=folder/"hand"
    hand.mkdir(parents=True,exist_ok=True)
    physical=root/row["file"]
    original=physical.read_text(encoding="utf-8")
    committed=subprocess.check_output(["git","show",REVISION+":"+row["file"]],cwd=root).decode("utf-8")
    assert original==committed
    lines=original.splitlines(keepends=True)
    line=int(row["line"])-1
    if "\n" in old:
        assert original.count(old)==1
        offset=sum(map(len,lines[:line]))+int(row["column"])-1-original.index(old)
        assert 0<=offset<len(old) and old[offset:offset+2]=="&&"
        assert new=="("+old[:offset]+"||"+old[offset+2:]+")"
        hand_source=original.replace(old,new)
    else:
        assert lines[line].count(old)==1
        lines[line]=lines[line].replace(old,new)
        if index==809:
            assert lines[line].startswith("private fun runsOnlyThroughEnclosingClass(")
            end=lines.index("} catch (e: LinkageError) {\n",line)+2
            assert lines[end-1:end+1]==["    false\n","}\n"]
            lines[end]="}).let { false }\n"
        hand_source="".join(lines)
    edit=hand/physical.name
    edit.write_text(hand_source,encoding="utf-8")
    assert run([java,"-Xmx384m","-cp",cp(kotlin),"org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-no-stdlib","-no-reflect",
                "-module-name","runner","-jvm-target","11","-classpath",cp(deps),"-Xfriend-paths="+str(regular),
                "-d",hand,edit],folder/"compile.log")==0
    results=[]
    test_class="dev.mutakt.runner."+test
    for stage,location,select in (("ordinary",regular,""),("before",instrumented,""),("active",instrumented,active),
            ("control",instrumented,""),("repeat1",instrumented,active),("repeat2",instrumented,active),
            ("after",instrumented,""),("source",hand,"")):
        log=folder/(stage+".log")
        # These tests launch the runner a second time. Relay the audited runner selection independently
        # of the sample test process's own empty mutation selection, exactly as in the original full suite.
        nested=["-Dmutakt.selfRunner=true"] if clazz=="TestRunMain" and location==instrumented else []
        code=run([java,"-Xmx256m","-XX:ActiveProcessorCount=2",*nested,"-Dmutakt.mutant="+select,"-cp",
                  cp([driver,location,*deps]),"RunnerOracle",test_class,method,"dev.mutakt.runner."+clazz,
                  *(["no-args"] if index==104 else [])],log,active=select,timeout=100)
        fields=dict(line.split("=",1) for line in log.read_text(encoding="utf-8").splitlines() if "=" in line)
        assert Path(fields["production"]).samefile(location) and fields["selection"]==select
        assert Path(fields["tests"]).samefile(testroot/"runner/build/classes/kotlin/test")
        if select or stage=="source":
            assert code==1 and fields["outcome"]=="0/1" and fields["exception"]=="org.opentest4j.AssertionFailedError",fields
            if index in (15,16): assert fields["actual"] == fields["expected"]+" and 0 more"
            if index==17: assert fields["expected"].endswith(" and 2 more") and fields["actual"]==fields["expected"].removesuffix("2 more")+"12 more"
            if index==59: assert "Expected dev.mutakt.runner.SnapshotException to be thrown, but nothing was thrown" in fields["message"]
            if index==60: assert "OWNER_EXECUTE" in fields["expected"] and "OWNER_EXECUTE" not in fields["actual"]
            if index==83:
                assert (fields["expected"],fields["actual"])==("true","false") and "not-a-digest" in fields["message"]
            if index in (89,92):
                expected_limit="more than 3 files" if index==89 else "more than 300 bytes"
                assert "Unexpected exception thrown" in fields["message"] and expected_limit in fields["message"]
            if index==104:
                assert (fields["expected"],fields["actual"])==("true","false") and "lost its caller's interrupt" in fields["message"]
            if index==148:
                assert (fields["expected"],fields["actual"])==("pkg.Problem,pkg.Problem,unknown","pkg.Problem,unknown,unknown")
            if index in (61,62): assert os.name=="nt" and "Expected dev.mutakt.runner.SnapshotException to be thrown, but nothing was thrown" in fields["message"]
            if index==116: assert 0<int(fields["expected"])<80 and fields["actual"]=="80" and "per-attempt limit" in fields["message"]
            if index in (105,125,135,141,154):
                expected = {
                    105: ("0", "1"), 125: ("unknown,unknown", "pkg.3Problem,pkg.Test:9"),
                    135: ("true", "false"), 141: ("65535,65536", "65535"),
                    154: ("unknown,unknown", "pkg.Problem,pkg.Test:0")
                }
                assert (fields["expected"], fields["actual"]) == expected[index], fields
                if index == 135:
                    assert "bytes=1048577" in fields["message"]
            if index in (115,120): assert (fields["expected"],fields["actual"])==("65536","39")
            if index in (117,118,124): assert int(fields["expected"])<128 and int(fields["actual"])>65536 and "ambiguity prefix" in fields["message"]
            if index==182: assert "Expected java.lang.IllegalStateException to be thrown, but nothing was thrown" in fields["message"]
            if index==247: assert (fields["expected"],fields["actual"])==(":test","null")
            if index in (253,287,292,293,314,315,316,332):
                before,changed=("true","false") if index==253 else ("false","true")
                assert (fields["expected"],fields["actual"])==(before,changed)
                assertion="named candidate that disappeared" if index==253 else "helper with annotated methods"
                assert assertion in fields["message"]
            if index in (250,252):
                assert "Expected java.util.NoSuchElementException to be thrown, but nothing was thrown" in fields["message"]
            if index==251:
                assert "Unexpected exception thrown" in fields["message"] and "NoSuchElementException" in fields["message"]
            if index in (230,231): assert os.name=="nt" and (fields["expected"],fields["actual"])==("0","1") and "260-character argument file" in fields["message"]
            if index==396: assert (fields["expected"],fields["actual"])==("1","0") and "tests fail without any mutant" in fields["message"]
            if index in (791,794,796,798):
                missing, empty = "NoTestsDiscovered", "Finished(succeeded=0, failed=0, failedTests=[])"
                assert (fields["expected"],fields["actual"]) == ((empty,missing) if index==798 else (missing,empty))
            if index in (792,793,797):
                assert (fields["expected"],fields["actual"])==("Finished(succeeded=0, failed=1, failedTests=[[engine:startup-failure]])","NoTestsDiscovered")
            if index==800:
                assert (fields["expected"],fields["actual"])==("finished","null")
            if index in (807,809,810,811,812,813,815):
                empty="NoTestsDiscovered"
                one="Finished(succeeded=1, failed=0, failedTests=[])"
                two="Finished(succeeded=2, failed=0, failedTests=[])"
                if index==815:
                    assert fields["expected"]==one and fields["actual"].startswith("Finished(succeeded=1, failed=2,")
                    assert all(name in fields["actual"] for name in ("slow()","untagged()"))
                else:
                    assert (fields["expected"],fields["actual"])=={807:(two,empty),809:(empty,one),810:(one,empty),
                        811:(two,one),812:(empty,one),813:(two,one)}[index]
        else:
            assert code==0 and fields["outcome"]=="1/0" and "exception" not in fields,fields
        raw_hash=hashlib.sha256(log.read_bytes()).hexdigest()
        results.append({"stage":stage,"exit":code,"rawSHA256":raw_hash,**{k:v for k,v in fields.items() if k!="message"}})
    assert len({(r["id"],r["expected"],r["actual"]) for r in results if r["exit"]})==1
    proof={"site":row,"activeID":active,"source":REVISION,"sourceSHA256":hashlib.sha256(committed.encode()).hexdigest(),
           "edit":{"original":old,"replacement":new,"sha256":hashlib.sha256(edit.read_bytes()).hexdigest()},
           "testRevision":test_revision,"testSourcesSHA256":test_snapshot["source_sha256"],
           "testClassSHA256":hashlib.sha256((Path(results[0]["tests"])/Path(*test_class.split(".")).with_suffix(".class")).read_bytes()).hexdigest(),
           "tests":method,"platform":platform.system(),"results":results}
    (folder/"comparison.json").write_text(json.dumps(proof,indent=2)+"\n",encoding="utf-8")
    print(base_id,results[-1]["expected"],results[-1]["actual"],flush=True)
