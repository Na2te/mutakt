"""Collect coverage only in the Gradle daemons that load mutakt by its published coordinates."""
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from xml.etree import ElementTree

root = Path.cwd()
here = Path(__file__).resolve().parent
number = int(os.environ['SHARD'])
all_tests = os.environ.get('PHASE') == 'consumer-suites'
expected = None if all_tests else [2, 7][number]
patterns = [] if all_tests else [["PublishedPluginTest.a project taking mutakt by id and version*",
                                  "EnvironmentValueTest.an eagerly realized mutate task*"], ["TestValueInputsTest"]][number]
if all_tests and number == 8:
    patterns = ["AndroidMutationTest"]
out = root / 'audit-output' / ('published-suites' if all_tests else 'published-coverage') / str(number)
data = out / 'observations'
data.mkdir(exist_ok=True, parents=True)
wrapper = root / ('gradlew.bat' if os.name == 'nt' else 'gradlew')
options = [str(wrapper), '--console=plain', '--no-build-cache', '--max-workers=2',
           '-Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64,JAVA_HOME_11_X64']
subprocess.run([*options, '-I', 'gradle/self-coverage.init.gradle', 'selfCoverageAgent'], check=True)
agent = (root / 'build/self-coverage/agent/jacocoagent.jar').resolve(strict=True)
private_home = Path(tempfile.mkdtemp(prefix='published-coverage-', dir=root / 'build'))
init = private_home / 'init.d'
init.mkdir()
if all_tests:
    shutil.copy2(here / 'published-coverage-flow.init.gradle', private_home / 'mutakt-published-flow.gradle')
    (init / 'self-coverage.gradle').write_text(
        "if (org.gradle.util.GradleVersion.current() >= org.gradle.util.GradleVersion.version('8.3') " +
        "&& System.getProperty('mutakt.audit.coverage.directory') != null) " +
        "apply from: new File(gradle.gradleUserHomeDir, 'mutakt-published-flow.gradle')\n", encoding='utf-8')
else:
    shutil.copy2(here / 'published-coverage-flow.init.gradle', init / 'self-coverage.gradle')
args = ['-Xmx512m', '-XX:MaxMetaspaceSize=384m',
        f'"-javaagent:{agent.as_posix()}=includes=dev.mutakt.gradle.*,output=none,dumponexit=false,sessionid=mutakt-published-daemon"',
        f'"-Dmutakt.audit.coverage.directory={data.as_posix()}"']
if all_tests:
    args.append('-Dmutakt.audit.coverage.installedOnly=true')
(private_home / 'gradle.properties').write_text('org.gradle.jvmargs=' + ' '.join(args) + '\n', encoding='utf-8')
command = [*options, '-I', str(here / 'published-coverage-test.init.gradle'), '-PmutaktAuditTestKitHome='+str(private_home),
           ':gradle-plugin:test','--rerun']
if all_tests:
    command.append('-PandroidTests=true' if number==8 else f'-PmutaktCiTestShard={number+1}/8')
for pattern in patterns:
    command.extend(['--tests', 'dev.mutakt.gradle.' + pattern])
with (out / 'gradle.log').open('w', encoding='utf-8') as log:
    p = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, encoding='utf-8', errors='replace')
    for line in p.stdout:
        log.write(line)
        print(line, end='', flush=True)
    code = p.wait()
tests, classes, duplicates = {}, set(), Counter()
for path in (root / 'gradle-plugin/build/test-results/test').glob('TEST-*.xml'):
    shutil.copy2(path, out / path.name)
    suite = ElementTree.parse(path).getroot()
    cases = suite.findall('testcase')
    assert len(cases) == int(suite.get('tests'))
    for case in cases:
        name = case.get('classname')+'|'+case.get('name')
        classes.add(case.get('classname').split('$')[0])
        duplicates[name] += 1
        if all_tests and duplicates[name] > 1:
            name += " [XML occurrence " + str(duplicates[name]) + "]"
        assert name not in tests
        tests[name] = ('failed' if case.find('failure') is not None or case.find('error') is not None else
                       'skipped' if case.find('skipped') is not None else 'passed')
receipts = []
for path in sorted(data.glob('*.json')):
    row = json.loads(path.read_text(encoding='utf-8'))
    assert row['session'] == 'mutakt-published-daemon' and Path(row['source']).suffix == '.jar'
    blob = (data / row['exec']).read_bytes()
    assert 0 < row['bytes'] == len(blob)
    loaded_sha = row['loadedJarSHA256']
    if Path(row['source']).is_file():
        assert loaded_sha == hashlib.sha256(Path(row['source']).read_bytes()).hexdigest()
    receipts.append({**row,'sha256':hashlib.sha256(blob).hexdigest(),'loadedJarSHA256':loaded_sha})
published = root / 'build/repo/io/github/na2te/mutakt-gradle-plugin/0.2.2-SNAPSHOT'
[jar] = [p for p in published.glob('*.jar') if p.stem.split('-')[-1].isdigit()]
pin = json.loads((root/'audit-output/build.json').read_text(encoding='utf-8'))['production_sha256']['gradle-plugin']
assert hashlib.sha256(jar.read_bytes()).hexdigest() == pin
excluded = []
if all_tests:
    sources = (root/'gradle-plugin/src/test/kotlin/dev/mutakt/gradle').glob('*Test.kt')
    expected_classes = set()
    for file in sources:
        value = 0
        for ch in 'dev/mutakt/gradle/' + file.stem:
            value = (31 * value + ord(ch)) & 0xffffffff
        if (file.stem=='AndroidMutationTest' and number==8) or (file.stem!='AndroidMutationTest' and value%8==number):
            expected_classes.add('dev.mutakt.gradle.' + file.stem)
    assert expected_classes and expected_classes <= classes, sorted(expected_classes - classes)
    good_tests = bool(tests) and 'passed' in tests.values() and set(tests.values()) <= {'passed','skipped'}
    excluded = [r for r in receipts if r['loadedJarSHA256']!=pin]
    receipts = [r for r in receipts if r['loadedJarSHA256']==pin]
else:
    good_tests = len(tests)==expected and set(tests.values())=={'passed'}
assert all(r['loadedJarSHA256'] == pin for r in receipts)
assert code == 0 and good_tests, (code, Counter(tests.values()))
assert all_tests or receipts, 'no installed plugin observation'
record = {'exit':code, 'tests':tests,'publishedSHA256':pin,'daemonObservations':receipts}
if all_tests:
    record.update(scope='complete-original-suite',shard=number,expectedClasses=sorted(expected_classes),
                  excludedArchiveObservations=excluded)
(out/'result.json').write_text(json.dumps(record,indent=2)+'\n',encoding='utf-8')
print('Verified', len(tests), 'existing tests,', len(receipts), 'coverage samples from installed Gradle plugins.', flush=True)
