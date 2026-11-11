import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';

const [bundle, version] = process.argv.slice(2);
assert(bundle && /^[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9][A-Za-z0-9.-]*)?$/.test(version ?? '') && !version.endsWith('-SNAPSHOT'),
  'Usage: node scripts/publish-central.mjs SIGNED_BUNDLE RELEASE_VERSION');
const { CENTRAL_USERNAME: username, CENTRAL_PASSWORD: password } = process.env;
assert(username && password, 'CENTRAL_USERNAME and CENTRAL_PASSWORD must contain a Central Portal user token');
const authorization = `Bearer ${Buffer.from(`${username}:${password}`).toString('base64')}`;
const endpoint = 'https://central.sonatype.com/api/v1/publisher/';
async function request(route, body) {
  const response = await fetch(endpoint + route, {
    method: 'POST', headers: { Authorization: authorization }, body, signal: AbortSignal.timeout(60_000),
  });
  assert(response.ok, `Central request failed with HTTP ${response.status}`);
  return response;
}
async function waitFor(id, target) {
  const deadline = Date.now() + 15 * 60_000;
  let previous;
  while (Date.now() < deadline) {
    const status = await (await request(`status?id=${encodeURIComponent(id)}`)).json();
    if (status.deploymentState !== previous) console.log(`Central deployment ${id}: ${status.deploymentState}`);
    previous = status.deploymentState;
    if (status.deploymentState === 'FAILED') throw new Error(`Central validation failed: ${JSON.stringify(status.errors)}`);
    if (status.deploymentState === target) return;
    await new Promise(resolve => setTimeout(resolve, 10_000));
  }
  throw new Error(`Deployment ${id} did not reach ${target} in 15 minutes. Inspect it in Central before retrying.`);
}
const form = new FormData();
form.append('bundle', new Blob([fs.readFileSync(bundle)], { type: 'application/octet-stream' }), path.basename(bundle));
const id = (await (await request(`upload?publishingType=USER_MANAGED&name=${encodeURIComponent(`mutakt-${version}`)}`, form)).text()).trim();
assert(/^[a-f0-9-]{36}$/i.test(id), 'Central returned an invalid deployment ID');
fs.writeFileSync(path.join(path.dirname(bundle), 'deployment.json'), JSON.stringify({ id, version }, null, 2) + '\n');
console.log(`Uploaded deployment ${id}`);
await waitFor(id, 'VALIDATED');
await request(`deployment/${id}`);
await waitFor(id, 'PUBLISHED');

// Check public availability before the independent installation test; the CDN can lag publication.
const publicPom = `https://repo.maven.apache.org/maven2/io/github/na2te/mutakt-gradle-plugin/${version}/mutakt-gradle-plugin-${version}.pom`;
const deadline = Date.now() + 10 * 60_000;
while (true) {
  const response = await fetch(publicPom, { signal: AbortSignal.timeout(30_000) });
  if (response.ok) break;
  assert(Date.now() < deadline, `Published ${version}, but it is not yet available from the public Maven Central endpoint`);
  await new Promise(resolve => setTimeout(resolve, 15_000));
}
console.log(`mutakt ${version} is available from Maven Central`);
