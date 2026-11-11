import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';

const [repository, version, mode] = process.argv.slice(2);
assert(repository && version, 'Usage: node scripts/verify-release.mjs REPOSITORY VERSION [--unsigned]');
assert(!version.endsWith('-SNAPSHOT'), 'Release versions cannot be snapshots');
const coordinates = [
  ...['runtime', 'compiler-plugin', 'runner', 'gradle-plugin'].map(name => ['io.github.na2te', `mutakt-${name}`]),
  ['io.github.na2te.mutakt', 'io.github.na2te.mutakt.gradle.plugin'],
];
for (const [group, artifact] of coordinates) {
  const dir = path.join(repository, ...group.split('.'), artifact, version);
  const stem = `${artifact}-${version}`;
  const pom = fs.readFileSync(path.join(dir, `${stem}.pom`), 'utf8');
  for (const tag of ['name', 'description', 'url', 'licenses', 'developers', 'scm']) {
    assert(new RegExp(`<${tag}>[\\s\\S]+?</${tag}>`).test(pom), `${artifact}: missing ${tag}`);
  }
  assert(pom.includes(`<version>${version}</version>`), `${artifact}: incorrect version`);
  assert(!pom.includes('-SNAPSHOT'), `${artifact}: snapshot dependency`);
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
  }
  console.log(`Verified ${group}:${artifact}:${version}`);
}
