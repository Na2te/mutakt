import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import { verifyExampleReport } from '../../scripts/example-report.mjs';

const fixture = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(fixture, '../..');
const { values, positionals } = parseArgs({ allowPositionals: true, options: {
  mode: { type: 'string', default: 'junit' }, samples: { type: 'string', default: '3' },
  rows: { type: 'string', default: '2000' }, 'label-length': { type: 'string', default: '0' },
  offline: { type: 'boolean', default: false },
} });
assert.equal(positionals.length, 4, 'Usage: node benchmarks/execution/run.mjs BASE_REPO BASE_VERSION CANDIDATE_REPO CANDIDATE_VERSION [--mode junit|gradle] [--samples N] [--rows N] [--label-length N] [--offline]');
const builds = ['baseline', 'candidate'].map((name, i) => ({
  name, repo: path.resolve(positionals[2 * i]), version: positionals[2 * i + 1],
}));
for (const build of builds) assert(fs.existsSync(build.repo), 'Missing local repository ' + build.repo);
assert(['junit', 'gradle'].includes(values.mode));
const rows = Number(values.rows), samples = Number(values.samples);
assert(Number.isSafeInteger(rows) && rows > 0 && Number.isSafeInteger(samples) && samples > 0);
const labelLength = Number(values['label-length']);
assert(Number.isSafeInteger(labelLength) && labelLength >= 0);
const parent = path.join(root, 'build/benchmarks/execution');
fs.mkdirSync(parent, { recursive: true });
const dir = fs.mkdtempSync(path.join(parent, values.mode + '-'));
const source = 'src/main/kotlin/Age.kt';
for (const build of builds) {
  const project = path.join(dir, build.name);
  fs.mkdirSync(path.dirname(path.join(project, source)), { recursive: true });
  for (const file of [source, 'settings.gradle.kts']) {
    fs.copyFileSync(path.join(root, 'examples/jvm', file), path.join(project, file));
  }
  fs.copyFileSync(path.join(fixture, 'build.gradle.kts'), path.join(project, 'build.gradle.kts'));
  fs.cpSync(path.join(fixture, 'src/test'), path.join(project, 'src/test'), { recursive: true });
}
const wrapper = path.join(root, 'gradle/wrapper/gradle-wrapper.jar');
const java = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', 'java') : 'java';
const read = file => fs.readFileSync(file, 'utf8').trimEnd();
const median = xs => {
  if (xs.includes(null)) return null;
  const sorted = [...xs].sort((a, b) => a - b);
  return (sorted[Math.floor((xs.length - 1) / 2)] + sorted[Math.floor(xs.length / 2)]) / 2;
};

function witnesses(folder, report) {
  const runs = new Map();
  for (const file of fs.readdirSync(folder)) {
    const [id, suite] = file.split('.');
    const record = path.join(folder, file);
    const [mutant, count] = fs.readFileSync(record, 'utf8').split('\n');
    const run = runs.get(id) ?? { mutant, suites: {}, end: 0 };
    assert.equal(run.mutant, mutant);
    if (suite === 'cpu') {
      run.cpu = Number(count);
      run.shutdown = fs.statSync(record).mtimeMs;
    } else {
      run.suites[suite] = Number(count);
      run.end = Math.max(run.end, fs.statSync(record).mtimeMs);
    }
    runs.set(id, run);
  }
  const counts = new Map();
  for (const run of runs.values()) {
    assert.deepEqual(run.suites, { matrix: rows, ordered: 3 });
    counts.set(run.mutant, (counts.get(run.mutant) ?? 0) + 1);
  }
  // One initial baseline, two bracketing controls and two isolated repeats for each initially failing mutant.
  const expected = new Map([['', 1 + 2 * report.filter(r => r[4] === 'KILLED').length]]);
  for (const row of report) expected.set(row[0], row[4] === 'KILLED' ? 3 : 1);
  assert.deepEqual(counts, expected, 'timing requires the same full-suite attempts (check verification retries and test selection)');
  for (const run of runs.values()) {
    if (run.shutdown === undefined) continue;
    assert(Number.isSafeInteger(run.cpu) && run.cpu >= -1, 'invalid test JVM CPU witness');
    assert(run.shutdown >= run.end, 'shutdown witness predates the final test witness');
  }
  const initial = [...runs.values()].sort((a, b) => a.end - b.end)[0];
  assert.equal(initial.mutant, '');
  const later = [...runs.values()].filter(run => run !== initial);
  const cpuPerMutant = later.every(run => run.cpu >= 0) ?
    Math.round(later.reduce((sum, run) => sum + run.cpu, 0) / report.length) : null;
  const postTestPerMutant = later.every(run => run.shutdown !== undefined) ?
    Math.round(later.reduce((sum, run) => sum + (run.shutdown - run.end), 0) / report.length) : null;
  return { firstBaselineEnd: initial.end, attempts: runs.size, cpuPerMutant, postTestPerMutant };
}

const taskTimes = { baseline: [], candidate: [] };
const measurements = { baseline: [], candidate: [] };
const cpuMeasurements = { baseline: [], candidate: [] };
const postTestMeasurements = { baseline: [], candidate: [] };
let fullExecution;
console.log('Consumer and Gradle logs:', dir);
function run(build, round) {
  const label = build.name + '-' + round;
  const project = path.join(dir, build.name);
  const witness = path.join(dir, label);
  fs.mkdirSync(witness);
  const log = fs.openSync(path.join(dir, label + '.log'), 'w');
  console.log('Running', label, 'in', values.mode, 'mode');
  const args = ['-classpath', wrapper, 'org.gradle.wrapper.GradleWrapperMain', 'mutate', '--rerun',
    '-Pmutakt=true', '-PmutaktRepository=' + build.repo, '-PmutaktVersion=' + build.version,
    '-PbenchRows=' + rows, '-PbenchLabelLength=' + labelLength, '-PbenchMode=' + values.mode, '-PbenchWitness=' + witness,
    '--max-workers=1', '--no-build-cache', '--console=plain'];
  if (values.offline) args.push('--offline');
  const processResult = spawnSync(java, args, { cwd: project, stdio: ['ignore', log, log] });
  fs.closeSync(log);
  if (processResult.status !== 0) throw Error(processResult.error?.message ?? read(path.join(dir, label + '.log')).slice(-4000));
  const output = path.join(project, 'build/mutakt');
  for (const file of ['report.tsv', 'run-metadata.tsv']) {
    fs.copyFileSync(path.join(output, file), path.join(dir, label + '.' + file));
  }
  const reportText = read(path.join(output, 'report.tsv'));
  verifyExampleReport(reportText);
  const report = reportText.split(/\r?\n/).map(line => {
    const cols = line.split('\t');
    const relative = path.relative(project, path.resolve(project, cols[2])).split(path.sep).join('/');
    assert.equal(relative, source, 'every row must name the instrumented source in this consumer');
    return [cols[0], cols[1], relative, ...cols.slice(3, 6), ...cols.slice(6).sort()];
  });
  const metadata = Object.fromEntries(read(path.join(output, 'run-metadata.tsv')).split(/\r?\n/).slice(1).map(line => line.split('\t')));
  assert.equal(metadata.score, '50%');
  assert.equal(metadata.execution_mode, values.mode);
  assert.deepEqual(metadata.test_classes.split(',').sort(), ['AgeRowsTest', 'OrderedTest']);
  for (const row of report) {
    assert.equal(row.length - 6, row[4] === 'KILLED' ? rows : 0, 'expected one distinct failure ID per failing age row');
    assert.equal(new Set(row.slice(6)).size, row.length - 6);
  }
  const result = { report, metadata: Object.fromEntries(['test_classes', 'test_class_count', 'score', 'verdicts',
    'catalog_mutants', 'unjudged_mutants', 'unresolved', 'effective_parallel_runs'].map(key => [key, metadata[key]])) };
  fullExecution ??= result;
  assert.deepEqual(result, fullExecution, 'complete verdicts, failure identities or selection changed');
  const { attempts, firstBaselineEnd, cpuPerMutant, postTestPerMutant } = witnesses(witness, report);
  const [start, end] = read(path.join(project, 'build/benchmark-timing.txt')).split(/\r?\n/).map(Number);
  const perMutant = Math.round((end - firstBaselineEnd) / report.length);
  assert(perMutant > 0 && firstBaselineEnd >= start);
  console.log(`${label}: task ${end - start} ms, ${perMutant} ms/judged mutant after baseline, ` +
    `test JVM CPU ${cpuPerMutant ?? 'unavailable'} ms/judged mutant, ` +
    `after last test in each JVM ${postTestPerMutant ?? 'unavailable'} ms/judged mutant, ${attempts} full-suite attempts`);
  if (round !== 0) {
    taskTimes[build.name].push(end - start);
    measurements[build.name].push(perMutant);
    cpuMeasurements[build.name].push(cpuPerMutant);
    postTestMeasurements[build.name].push(postTestPerMutant);
  }
}
const medians = times => Object.fromEntries(Object.entries(times).map(([k, xs]) => [k, median(xs)]));
// Persist only complete pairs. A later retry can reject a round after its first member was already measured.
// Round zero warms each build. Alternate measured order to spread host load and cache effects.
for (let round = 0; round <= samples; round++) {
  for (const build of round % 2 === 0 ? builds : [...builds].reverse()) run(build, round);
  if (round === 0) continue;
  const summary = {
    mode: values.mode, rows, labelLength, samples: round, requestedSamples: samples,
    taskMs: taskTimes, medianTaskMs: medians(taskTimes),
    msPerMutant: measurements, testJvmCpuMsPerMutant: cpuMeasurements, testJvmPostTestMsPerMutant: postTestMeasurements,
    versions: Object.fromEntries(builds.map(build => [build.name, build.version])),
    medianMsPerMutant: medians(measurements), medianTestJvmCpuMsPerMutant: medians(cpuMeasurements),
    medianTestJvmPostTestMsPerMutant: medians(postTestMeasurements),
  };
  const json = JSON.stringify(summary, null, 2);
  fs.writeFileSync(path.join(dir, 'measurements.json'), json + '\n');
  if (round === samples) console.log(json);
}
