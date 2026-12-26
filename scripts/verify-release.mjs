import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import os from 'node:os';
import { spawnSync } from 'node:child_process';

const [repository, version, mode] = process.argv.slice(2);
assert(repository && version, 'Usage: node scripts/verify-release.mjs REPOSITORY VERSION [--unsigned]');
assert(!version.endsWith('-SNAPSHOT'), 'Release versions cannot be snapshots');
const coordinates = [
  ...['runtime', 'compiler-plugin', 'compiler-plugin-kotlin-2.5.0', 'runner', 'gradle-plugin']
    .map(name => ['io.github.na2te', `mutakt-${name}`]),
  ['io.github.na2te.mutakt', 'io.github.na2te.mutakt.gradle.plugin'],
];
const listed = new Set(fs.readFileSync(new URL('../release-files.txt', import.meta.url), 'utf8')
  .split(/\r?\n/).map(line => line.trim()).filter(line => line && !line.startsWith('#')));
function jarEntries(file) {
  const jar = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'jar.exe' : 'jar') : 'jar';
  const result = spawnSync(jar, ['tf', file], { encoding: 'utf8' });
  assert.equal(result.status, 0, result.error?.message ?? result.stderr);
  return new Set(result.stdout.trim().split(/\r?\n/));
}

for (const [group, artifact] of coordinates) {
  const dir = path.join(repository, ...group.split('.'), artifact, version);
  const stem = `${artifact}-${version}`;
  const pom = fs.readFileSync(path.join(dir, `${stem}.pom`), 'utf8');
  for (const tag of ['name', 'description', 'url', 'licenses', 'developers', 'scm']) {
    assert(new RegExp(`<${tag}>[\\s\\S]+?</${tag}>`).test(pom), `${artifact}: missing ${tag}`);
  }
  assert(pom.includes(`<version>${version}</version>`), `${artifact}: incorrect version`);
  assert(!pom.includes('-SNAPSHOT'), `${artifact}: snapshot dependency`);
  if (artifact.startsWith('mutakt-compiler-plugin')) {
    assert(!pom.includes('<artifactId>kotlin-compiler'), `${artifact}: compiler must be compile-only`);
    const entries = jarEntries(path.join(dir, `${stem}.jar`));
    for (const service of ['CommandLineProcessor', 'CompilerPluginRegistrar']) {
      assert(entries.has(`META-INF/services/org.jetbrains.kotlin.compiler.plugin.${service}`), `${artifact}: missing ${service}`);
    }
    const sources = jarEntries(path.join(dir, `${stem}-sources.jar`));
    for (const name of ['CompilerBackend', 'MutationTransformer']) {
      assert(sources.has(`dev/mutakt/compiler/${name}.kt`), `${artifact}: missing source for ${name}`);
    }
  }
  const required = [`${stem}.pom`];
  if (!artifact.endsWith('.gradle.plugin')) required.push(...['', '-sources', '-javadoc'].map(suffix => `${stem}${suffix}.jar`));
  else assert(pom.includes('<artifactId>mutakt-gradle-plugin</artifactId>'), 'Plugin marker must point to the implementation');
  for (const file of required) {
    const bytes = fs.readFileSync(path.join(dir, file));
    assert(bytes.length > 0, `${file} is empty`);
    for (const algorithm of ['md5', 'sha1']) {
      assert.equal(fs.readFileSync(path.join(dir, `${file}.${algorithm}`), 'utf8').trim(),
        crypto.createHash(algorithm).update(bytes).digest('hex'), `${file}: wrong ${algorithm}`);
    }
    if (mode !== '--unsigned') assert(fs.readFileSync(path.join(dir, `${file}.asc`), 'utf8').includes('BEGIN PGP SIGNATURE'), `${file}: missing signature`);
    if (file.endsWith('-javadoc.jar')) {
      const entries = jarEntries(path.join(dir, file));
      for (const name of ['README.md', 'README.ko.md', 'ANDROID.md', 'RELEASING.md', 'RELEASE_NOTES.md', 'LICENSE', 'docs/ARCHITECTURE.ko.md',
        'keys/mutakt-release.asc', 'examples/jvm/build.gradle.kts', 'examples/android/build.gradle.kts', ...listed]) {
        assert(entries.has(name), `${file}: missing public documentation/example ${name}`);
      }
      const unlisted = [...entries].filter(name => /^(docs|examples|keys)\//.test(name) && !name.endsWith('/') && !listed.has(name));
      assert.deepEqual(unlisted, [], `${file}: files not listed in release-files.txt must not be published`);
      assert(![...entries].some(name => /(^|\/)(build|\.gradle|\.kotlin)\//.test(name) || name.endsWith('/local.properties')),
        `${file}: generated local files must not be published`);
    }
  }
  console.log(`Verified ${group}:${artifact}:${version}`);
}

if (mode !== '--unsigned') {
  const publicKey = fs.readFileSync(new URL('../keys/mutakt-release.asc', import.meta.url), 'utf8');
  assert(publicKey.startsWith('-----BEGIN PGP PUBLIC KEY BLOCK-----'), 'Expected the committed public release key');
  const encoded = publicKey.split(/\r?\n/).filter(line => line && !line.startsWith('-----') && !line.startsWith('=') && !line.includes(':')).join('');
  const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'mutakt-verify-'));
  const keyring = path.join(directory, 'release-key.gpg');
  try {
    fs.writeFileSync(keyring, Buffer.from(encoded, 'base64'));
    let count = 0;
    for (const [group, artifact] of coordinates) {
      const dir = path.join(repository, ...group.split('.'), artifact, version);
      for (const name of fs.readdirSync(dir).filter(name => name.endsWith('.asc'))) {
        const signature = path.resolve(dir, name);
        const result = spawnSync(process.env.GPGV ?? 'gpgv', ['--homedir', directory, '--keyring', 'release-key.gpg', signature, signature.slice(0, -4)], { encoding: 'utf8' });
        assert.equal(result.status, 0, `${name}: signature verification failed: ${result.error?.message ?? result.stderr}`);
        count++;
      }
    }
    console.log(`Verified ${count} signatures against the committed release key`);
  } finally {
    fs.unlinkSync(keyring);
    fs.rmdirSync(directory);
  }
}
