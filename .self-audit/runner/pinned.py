"""Materialize the 912 runner gate decisions in the runner actually loaded by every test process."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
PRODUCT = "5238f379d370294c51aec6992ceaa1aa3ac2aae2febd26df7a7ab43ac0c2f05e"
VERSION = "0.2.2-SNAPSHOT"
COUNT = 912
MAIN = "dev/mutakt/runner/ProcessTreeMain"
BINDING = "META-INF/mutakt-runner-audit-path"


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def source_digest(path):
    return hashlib.sha256(path.read_bytes().replace(b"\r\n",b"\n")).hexdigest()


def contents(archive):
    names = archive.namelist()
    assert len(names) == len(set(names)) and BINDING in names
    entries = {n: hashlib.sha256(archive.read(n)).hexdigest() for n in sorted(names) if n != BINDING}
    return hashlib.sha256(json.dumps(entries,sort_keys=True).encode()).hexdigest()


class Artifacts:
    def __init__(self, workspace, repo, tools_dir):
        self.classes = workspace / "build/self-mutation" / VERSION / "modules/runner/classes/kotlin/mutakt"
        self.catalog = self.classes.parents[2] / "mutakt/catalog/mutants.tsv"
        package = repo / "io/github/na2te/mutakt-runner" / VERSION
        [self.product] = [p for p in package.glob("*.jar") if not p.name.endswith(("-javadoc.jar","-sources.jar"))]
        assert digest(self.product) == PRODUCT and self.catalog.is_file()
        self.input_classes = {p.relative_to(self.classes).as_posix():digest(p) for p in sorted(self.classes.rglob("*.class"))}
        assert MAIN+".class" in self.input_classes
        self.input_digest = hashlib.sha256(json.dumps(self.input_classes, sort_keys=True).encode()).hexdigest()
        self.tools = tools_dir
        self.tools.mkdir(parents=True,exist_ok=True)
        cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home()/".gradle")) / "wrapper/dists/gradle-9.8.2-bin"
        dist, = cache.glob("*/gradle-9.8.2/lib")
        deps = [next(dist.glob(pattern)) for pattern in ("asm-[0-9]*.jar", "asm-tree-*.jar")]
        self.cp = os.pathsep.join(map(str,[self.tools,*deps]))
        subprocess.run(["javac","-encoding","UTF-8","-d",self.tools,"-cp",self.cp,HERE.parent/"gradle-plugin/FreezeGeneratedGates.java"],check=True)
        subprocess.run(["javac","--release","11","-d",self.tools,HERE/"RunnerGateObservation.java"],check=True)

        self.templates = {}

    def template(self, selection):
        if selection in self.templates:
            return self.templates[selection]
        number = str(int(selection.removeprefix(":runner#"))) if selection else "off"
        assert not selection or selection == ":runner#"+number and 0 <= int(number) < COUNT
        jar = self.tools / ("runner-"+number+".jar")
        probe = self.tools/"dev/mutakt/selfaudit/RunnerGateObservation.class"
        args = ["java","-cp",self.cp,"FreezeGeneratedGates",str(self.product),str(self.classes),str(self.catalog),number,
                str(jar),str(self.tools),str(probe),":runner"]
        proc = subprocess.run(args,capture_output=True,text=True,check=True)
        assert proc.stdout.startswith(f"selection={number} ids={COUNT} gateCalls="), proc.stdout
        with ZipFile(jar) as archive:
            signature = contents(archive)
        self.templates[selection] = jar, signature, proc.stdout.strip()
        return self.templates[selection]

    def build(self, folder, selection):
        folder.mkdir(parents=True,exist_ok=True)
        hits = folder / "runner-gate-hits"
        hits.mkdir()
        jar = folder / "runner-fixed.jar"
        template, signature, summary = self.template(selection)
        probe = self.tools/"dev/mutakt/selfaudit/RunnerGateObservation.class"
        with ZipFile(template) as before, ZipFile(jar,"w") as after:
            for entry in before.infolist():
                value = str(hits.resolve()).encode() if entry.filename==BINDING else before.read(entry)
                after.writestr(entry,value)
        bound = {"selection":selection,"runnerSHA256":PRODUCT,"frozenSHA256":digest(jar),"inputClassesSHA256":self.input_digest,
                 "catalogSHA256":digest(self.catalog),"probeSHA256":digest(probe),"observationsDirectory":str(hits.resolve()),
                 "freezerSourceSHA256":source_digest(HERE.parent/"gradle-plugin/FreezeGeneratedGates.java"),
                 "probeSourceSHA256":source_digest(HERE/"RunnerGateObservation.java"),"contentSHA256":signature,"summary":summary}
        (folder/"runner-fixed.json").write_text(json.dumps(bound,indent=2)+"\n",encoding="utf-8")


def evidence(folder, selection, require_supervisor=False, reference=None):
    manifest = folder / "runner-fixed.json"
    jar = folder / "runner-fixed.jar"
    data = json.loads(manifest.read_text(encoding="utf-8"))
    assert data["selection"] == selection and data["runnerSHA256"] == PRODUCT and data["frozenSHA256"] == digest(jar)
    index = int(selection.split("#")[1]) if selection else -1
    number = str(index) if selection else "off"
    assert data["summary"].startswith(f"selection={number} ids={COUNT} gateCalls=")
    assert data["freezerSourceSHA256"] == source_digest(HERE.parent/"gradle-plugin/FreezeGeneratedGates.java")
    assert data["probeSourceSHA256"] == source_digest(HERE/"RunnerGateObservation.java")
    with ZipFile(jar) as archive:
        assert hashlib.sha256(archive.read("dev/mutakt/selfaudit/RunnerGateObservation.class")).hexdigest() == data["probeSHA256"]
        assert MAIN+".class" in archive.namelist()
        assert archive.read(BINDING).decode() == data["observationsDirectory"] and contents(archive) == data["contentSHA256"]
    if reference is not None:
        _, signature, summary = reference.template(selection)
        assert signature == data["contentSHA256"] and summary == data["summary"] and reference.input_digest == data["inputClassesSHA256"]
    logs = {}
    reached = False
    supervisors = 0
    for file in sorted((folder/"runner-gate-hits").glob("*.tsv")):
        rows = [line.split("\t") for line in file.read_text(encoding="utf-8").splitlines()]
        assert rows and all(len(r)==5 and int(r[1])==index and file.name.startswith(r[2]+"-") for r in rows)
        events = {r[0] for r in rows}
        assert all(e=="hit" or e.startswith("start:dev/mutakt/runner/") for e in events)
        assert selection or "hit" not in events
        reached |= "hit" in events
        supervisors += int("start:"+MAIN in events)
        logs[file.name] = digest(file)
    if require_supervisor:
        assert supervisors>0, "The full runner suite supplied no supervisor JVM witness"
    return {"manifestSHA256":digest(manifest),"frozenSHA256":data["frozenSHA256"],
            "inputClassesSHA256":data["inputClassesSHA256"],"hit":reached,"supervisors":supervisors,"processReceipts":logs}
