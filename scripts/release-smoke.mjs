import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawnSync } from 'node:child_process';
import { verifyExampleReport } from './example-report.mjs';

const [command, destination, expectedKotlin] = process.argv.slice(2);
assert(destination, 'Usage: node scripts/release-smoke.mjs prepare|verify DIRECTORY [EXPECTED_KOTLIN]');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const target = path.resolve(destination);
if (command === 'prepare') {
  assert(!fs.existsSync(target), 'Use a new empty directory for the installation check');
  fs.mkdirSync(target, { recursive: true });
  for (const file of ['settings.gradle.kts', 'build.gradle.kts', 'gradle.properties', 'src']) {
    fs.cpSync(path.join(root, 'examples/jvm', file), path.join(target, file), { recursive: true });
  }
  for (const file of ['gradlew', 'gradlew.bat', 'gradle/wrapper']) {
    fs.cpSync(path.join(root, file), path.join(target, file), { recursive: true });
  }
  fs.chmodSync(path.join(target, 'gradlew'), 0o755);
  console.log(`Created independent example at ${target}`);
} else if (command === 'verify') {
  verifyExampleReport(fs.readFileSync(path.join(target, 'build/mutakt/report.tsv'), 'utf8'));
  if (expectedKotlin) {
    const rows = fs.readFileSync(path.join(target, 'build/mutakt/catalog/scope.tsv'), 'utf8').split(/\r?\n/);
    assert.deepEqual(rows.filter(row => row.startsWith('kotlin\t')), [`kotlin\t-\t-\t${expectedKotlin}\t-`]);
  }
  const jars = fs.readdirSync(path.join(target, 'build/libs')).filter(file => file.endsWith('.jar'));
  assert.equal(jars.length, 1);
  const javap = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'javap.exe' : 'javap') : 'javap';
  const result = spawnSync(javap, ['-c', '-classpath', path.join(target, 'build/libs', jars[0]), 'AgeKt'], { encoding: 'utf8' });
  assert.equal(result.status, 0, result.stderr);
  assert(!result.stdout.includes('MutantSwitch'), 'The ordinary JAR must not contain mutation calls');
  console.log('Installation check passed: KILLED/SURVIVED report and an ordinary unmutated JAR');
} else {
  throw new Error('Expected prepare or verify');
}
