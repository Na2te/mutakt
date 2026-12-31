import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { verifyExampleReport } from './example-report.mjs';

// Run one independent consumer build. Reuse the published artifacts without changing the checkout's wrapper.
const [repository, version, kotlin, gradle, agp, mode, ...rest] = process.argv.slice(2);
assert(repository && version && /^\d+\.\d+\.\d+$/.test(kotlin) && /^\d+\.\d+(?:\.\d+)?$/.test(gradle) &&
  (!agp || /^\d+\.\d+\.\d+$/.test(agp)) && (!mode || mode === '--full') && !rest.length,
  'Usage: node scripts/verify-compatibility.mjs LOCAL_REPOSITORY|central VERSION KOTLIN GRADLE [AGP [--full]]');
const root = fileURLToPath(new URL('../', import.meta.url));
const repo = repository === 'central' ? undefined : path.resolve(repository);
if (repo) {
  const pom = path.join(repo, 'io/github/na2te/mutakt-gradle-plugin', version);
  assert(fs.existsSync(pom), `Missing locally published plugin version in ${repo}`);
}
const quick = Boolean(agp && !mode);
const base = path.join(root, 'build', 'compatibility');
fs.mkdirSync(base, { recursive: true });
const dir = fs.mkdtempSync(path.join(base, [kotlin, gradle, agp || 'jvm', ''].join('-')));
console.log(`Checking Kotlin ${kotlin}, Gradle ${gradle}, ${agp ? 'AGP ' + agp : 'JVM'} in ${dir}`);
const file = name => path.join(dir, name);
const read = name => fs.readFileSync(file(name), 'utf8');
const tool = name => process.env.JAVA_HOME
  ? path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? name + '.exe' : name) : name;
function run(command, args) {
  const result = spawnSync(command, args, { cwd: dir, stdio: 'inherit', windowsHide: true });
  if (result.error) throw result.error;
  assert.equal(result.status, 0, `${command} failed in ${dir}`);
}

const smoke = path.join(root, 'scripts', 'release-smoke.mjs');
if (agp) {
  for (const name of ['settings.gradle.kts', 'build.gradle.kts', 'src']) {
    fs.cpSync(path.join(root, 'examples', 'android', name), file(name), { recursive: true });
  }
  fs.cpSync(path.join(root, 'gradle/wrapper'), file('gradle/wrapper'), { recursive: true });
  if (quick) {
    fs.copyFileSync(path.join(root, 'scripts/compatibility/CompatibilityTest.kt'),
      file('src/test/kotlin/example/mutakt/CompatibilityTest.kt'));
  }
} else {
  // The smoke test creates its own directory and includes the wrapper.
  run(process.execPath, [smoke, 'prepare', file('jvm')]);
}

const project = agp ? dir : file('jvm');
const wrapper = path.join(project, 'gradle/wrapper');
const properties = path.join(wrapper, 'gradle-wrapper.properties');
const original = fs.readFileSync(properties, 'utf8');
if (!original.includes(`/gradle-${gradle}-bin.zip`)) {
  const response = await fetch('https://services.gradle.org/versions/all', { signal: AbortSignal.timeout(30000) });
  assert(response.ok, `Gradle release index returned ${response.status}`);
  const release = (await response.json()).find(v => v.final && !v.broken && v.version === gradle);
  assert(release && /^[a-f0-9]{64}$/.test(release.checksum), `No stable Gradle ${gradle} checksum`);
  fs.writeFileSync(properties, original
    .replace(/gradle-[\d.]+-bin\.zip/, `gradle-${gradle}-bin.zip`)
    .replace(/distributionSha256Sum=\w+/, `distributionSha256Sum=${release.checksum}`)
    .replace(/networkTimeout=\d+/, 'networkTimeout=60000'));
}

run(tool('java'), [
  '-classpath', path.join(wrapper, 'gradle-wrapper.jar'), 'org.gradle.wrapper.GradleWrapperMain', '-p', project,
  ...(agp ? [quick ? 'testDebugUnitTest' : 'mutateDebug', 'bundleDebugAar', `-PagpVersion=${agp}`] : ['mutate', 'jar']),
  '-Pmutakt=true', ...(repo ? [`-PmutaktRepository=${pathToFileURL(repo).href}`] : []),
  `-PmutaktVersion=${version}`, `-PkotlinVersion=${kotlin}`,
  '-Porg.gradle.java.installations.fromEnv=JAVA_HOME_17_X64', '--configuration-cache', '--no-daemon', '--max-workers=2',
  '-Pkotlin.compiler.execution.strategy=in-process', '-Dorg.gradle.jvmargs=-Xmx768m -XX:MaxMetaspaceSize=768m -XX:ActiveProcessorCount=4',
]);

if (!agp) {
  run(process.execPath, [smoke, 'verify', project, kotlin]);
} else {
  const output = 'build/mutakt/debug/';
  const scope = read(output + 'catalog/scope.tsv').split(/\r?\n/);
  assert.deepEqual(scope.filter(row => row.startsWith('kotlin\t')), [`kotlin\t-\t-\t${kotlin}\t-`]);
  const catalog = read(output + 'catalog/mutants.tsv').trim().split(/\r?\n/).slice(1);
  assert.deepEqual(catalog.map(row => row.split('\t').slice(0, 2)), [
    ['::debug#0', 'NegateComparison'], ['::debug#1', 'ConditionalBoundary'],
    ['::debug#2', 'TrueReturn'], ['::debug#3', 'FalseReturn'],
  ]);
  if (quick) {
    for (const test of ['AgeTest', 'CompatibilityTest']) {
      const xml = read(`build/test-results/testDebugUnitTest/TEST-example.mutakt.${test}.xml`);
      for (const attr of ['tests="1"', 'skipped="0"', 'errors="0"', 'failures="0"']) assert(xml.includes(attr), test);
    }
  } else {
    verifyExampleReport(read(output + 'report.tsv'));
  }
  const age = 'example/mutakt/AgeKt.class';
  const hasSwitch = name => fs.readFileSync(file(name)).includes('dev/mutakt/runtime/MutantSwitch');
  run(tool('jar'), ['xf', 'build/outputs/aar/mutakt-android-example-debug.aar', 'classes.jar']);
  run(tool('jar'), ['xf', 'classes.jar', age]);
  assert(!hasSwitch(age), 'Ordinary AAR contains a mutation gate');
  assert(hasSwitch(output + 'classes/' + age), 'Missing mutation gate');
  console.log(`Android ${quick ? 'direct mutation checks' : 'mutation report'} and AAR isolation passed`);
}
