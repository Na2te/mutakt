"""Compare the generated lock mutation with a one-token edit compiled by ordinary Kotlin."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess

parser=argparse.ArgumentParser()
parser.add_argument("workspace",type=Path)
parser.add_argument("output",type=Path)
opt=parser.parse_args()
root=opt.workspace.resolve()
out=opt.output.resolve()
cfg=json.loads((out/"inputs.json").read_text(encoding="utf-8"))
cache=Path(cfg["gradleHome"])/"caches/modules-2/files-2.1"
java=Path(cfg["java"])
driver=out/"worker"
driver.mkdir(exist_ok=True)

def jar(group,name,version):
    files=list((cache/group/name/version).glob(f"*/{name}-{version}.jar"))
    if not files and os.getenv("GRADLE_RO_DEP_CACHE"):
        files=list((Path(os.environ["GRADLE_RO_DEP_CACHE"])/"modules-2/files-2.1"/group/name/version).glob(f"*/{name}-{version}.jar"))
    [path]=files
    return path

def cp(items):
    return os.pathsep.join(map(str,items))

stdlib=jar("org.jetbrains.kotlin","kotlin-stdlib","2.4.21")
compiler=[stdlib,jar("org.jetbrains","annotations","13.0"),jar("org.jetbrains.kotlin","kotlin-reflect","1.6.10"),
          jar("org.jetbrains.kotlinx","kotlinx-coroutines-core-jvm","1.8.0")]
compiler += [jar("org.jetbrains.kotlin",m,"2.4.21") for m in
             ("kotlin-compiler-embeddable","kotlin-build-tools-api","kotlin-script-runtime","kotlin-daemon-embeddable")]
source=root/"gradle-plugin/src/main/kotlin/dev/mutakt/gradle/MutateFileLock.kt"
original=source.read_text(encoding="utf-8")
old="while (read.hasRemaining() && reader.read"
assert original.count(old)==1
for name,contents in (("original",original),("hand",original.replace(old,old.replace(" && "," || ")))):
    folder=out/name
    folder.mkdir(exist_ok=True)
    physical=folder/source.name
    physical.write_text(contents,encoding="utf-8")
    with (folder/"compile.log").open("wb") as log:
        subprocess.run([str(java),"-Xmx256m","-XX:ActiveProcessorCount=2","-cp",cp(compiler),
                        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler","-no-stdlib","-no-reflect","-language-version","2.0",
                        "-api-version","2.0","-Xjdk-release=17","-classpath",str(stdlib),"-d",str(folder),str(physical)],
                       stdout=log,stderr=subprocess.STDOUT,check=True)
generated=next(Path(p) for p in cfg["classpath"] if p.replace("\\","/").endswith("/gradle-plugin/classes/kotlin/mutakt"))
runtime,=[p for p in cfg["runner"] if Path(p).name.startswith("mutakt-runtime-")]
code=driver/"LockRead.java"
code.write_text('''import dev.mutakt.gradle.MutateFileLock;
import dev.mutakt.runtime.MutantSwitch;
import java.io.File;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
class LockRead {
    public static void main(String[] args) throws Exception {
        System.out.println("selection=" + MutantSwitch.getActiveMutant());
        System.out.println("class=" + Path.of(MutateFileLock.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath());
        var result = new AtomicReference<String>("running");
        var tested = new Thread(() -> {
            try (var lock = MutateFileLock.Companion.acquire(new File(args[0]))) {
                result.set(lock == null ? "refused" : "acquired");
            } catch (Throwable t) { result.set(t.getClass().getName()); }
        });
        tested.setDaemon(true);
        long first = 0;
        long last = 0;
        tested.start();
        long deadline = System.nanoTime() + 4_000_000_000L;
        while(tested.isAlive() && System.nanoTime() < deadline) {
            for(var frame : tested.getStackTrace()) {
                if(frame.getClassName().equals("dev.mutakt.gradle.MutateFileLock$Companion") && frame.getMethodName().equals("openNameCheck")) {
                    last = System.nanoTime();
                    if(first == 0) first = last;
                    break;
                }
            }
            tested.join(20);
        }
        System.out.println("result=" + result.get());
        System.out.println("sameMethodMillis=" + (last - first)/1_000_000);
    }
}''',encoding="utf-8")
with (driver/"compile.log").open("wb") as log:
    javac=java.with_name("javac.exe" if os.name=="nt" else "javac")
    subprocess.run([str(javac),"--release","17","-cp",cp([out/"original",stdlib,runtime]),"-d",str(driver),str(code)],
                   stdout=log,stderr=subprocess.STDOUT,check=True)
records=[]
for mode,classes,selected in (("original",out/"original",""),("offBefore",generated,""),("active",generated,":gradle-plugin#332"),
                             ("offControl",generated,""),("repeat1",generated,":gradle-plugin#332"),("repeat2",generated,":gradle-plugin#332"),
                             ("offAfter",generated,""),("hand1",out/"hand",""),("hand2",out/"hand","")):
    cmd=[str(java),"-Xmx128m","-XX:ActiveProcessorCount=2","-Dmutakt.mutant="+selected,"-cp",cp([driver,classes,stdlib,runtime]),
         "LockRead",str(driver/(mode+".lock"))]
    observed=subprocess.check_output(cmd,text=True,encoding="utf-8",env=dict(os.environ,MUTAKT_MUTANT=selected),timeout=30)
    (driver/(mode+".txt")).write_text(observed,encoding="utf-8")
    values=dict(row.split("=",1) for row in observed.splitlines())
    assert values["selection"]==selected and Path(values["class"]).samefile(classes)
    if selected or mode.startswith("hand"):
        assert values["result"]=="running" and int(values["sameMethodMillis"])>=3000
    else:
        assert values["result"]=="acquired"
    records.append({"mode":mode,**values})
proof={"sourceSha256":hashlib.sha256(source.read_bytes()).hexdigest(),"results":records}
(out/"hand-comparison.json").write_text(json.dumps(proof,indent=2)+"\n",encoding="utf-8")
print("Original and inactive acquired the file. All three activations and both separately compiled edits remained in openNameCheck.")
