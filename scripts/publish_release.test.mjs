import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { publish, readRelease } from './publish_release.mjs';
import { apps } from './release_version.mjs';

// Exercise the real release routes with an in-memory KV. Stub only Worker-only imports.
const source = readFileSync(new URL('../cloudflare/update-worker/src/index.js', import.meta.url), 'utf8')
  .replace('import { DurableObject } from "cloudflare:workers";', 'class DurableObject {}')
  .replace(/^import (\w+) from "\.\/[^"]+";$/gm, 'const $1 = null;');
const { default: worker } = await import('data:text/javascript;base64,' + Buffer.from(source).toString('base64'));
const notes = 'Test "release"\n\u66f4\u65b0';
const example = { bytes: Buffer.from('example'), versionCode: 2, versionName: '2.0-test', notes };
const bootstrap = { ...example, app: apps.bootstrap, versionCode: 1, versionName: '0.1.0' };

function server() {
  const kv = new Map([['latest.json', JSON.stringify({ versionCode: 1 })]]);
  const env = {
    PUBLISH_TOKEN: 'test-only',
    RELEASES_KV: { get: key => kv.get(key), put: (key, value) => kv.set(key, value) },
  };
  const writes = [];
  async function request(url, options) {
    const req = new Request(url, options);
    assert.equal(req.redirect, 'error');
    if (req.method === 'GET') assert.equal(req.headers.has('authorization'), false);
    else writes.push(new URL(url).pathname);
    return worker.fetch(req, env);
  }
  return { kv, token: env.PUBLISH_TOKEN, request, writes, wait: async () => {} };
}

test('publish chunks, commit and verify the reconstructed APK with the Worker', async () => {
  const s = server();
  const release = process.env.OTA_TEST_APK
    ? readRelease(process.env.OTA_TEST_APK, notes)
    : { ...example, bytes: Buffer.alloc(10 * 1024 * 1024 + 1, 7) };
  const meta = await publish(release, s);
  if (!process.env.OTA_TEST_APK) assert.ok(meta.chunkCount >= 2);
  assert.equal(s.writes.length, meta.chunkCount + 1);
  assert.equal(s.writes.at(-1), '/admin/publish-commit');
  assert.equal(JSON.parse(s.kv.get((release.app ?? apps.app).manifest.slice(1))).notes, notes);
  await assert.rejects(publish(release, s), /replace or downgrade/);
  assert.equal(s.writes.length, meta.chunkCount + 1);
});

test('preflight, older versions, missing inputs and filename collisions never write', async () => {
  const s = server();
  await publish(example, { ...s, preflight: true, token: undefined });
  await assert.rejects(publish(example, { ...s, token: '' }), /token/);
  await assert.rejects(publish({ ...example, notes: '' }, s), /notes/);
  s.kv.set('latest.json', '{"versionCode":3}');
  await assert.rejects(publish(example, s), /downgrade/);
  s.kv.set('latest.json', '{"versionCode":1}');
  s.kv.set('meta:methings-v2-2.0-test.apk', '{"chunkCount":1}');
  s.kv.set('chunk:methings-v2-2.0-test.apk:0', example.bytes);
  await assert.rejects(publish(example, s), /filename unavailable/);
  assert.deepEqual(s.writes, []);
});

test('bad token, failed chunk and a concurrent release prevent commit', async () => {
  for (const failure of ['401', 'chunk', 'race']) {
    const s = server();
    await assert.rejects(publish(example, {
      ...s, token: failure === '401' ? 'wrong' : s.token,
      async request(url, options) {
        const response = await s.request(url, options);
        if (options.method === 'PUT') {
          if (failure === 'chunk') return Response.json({ ok: true, bytes: 0 });
          if (failure === 'race') s.kv.set('latest.json', '{"versionCode":3}');
        }
        return response;
      },
    }), /401|acknowledgement|downgrade/);
    assert.deepEqual(s.writes, ['/admin/publish-chunk']);
  }
});

test('download corruption fails verification without repeating publication', async () => {
  const s = server();
  await assert.rejects(publish(example, {
    ...s, request: (url, options) => s.writes.length && url.includes('/releases/')
      ? new Response('wrong bytes') : s.request(url, options),
  }), /Downloaded APK differs/);
  assert.deepEqual(s.writes, ['/admin/publish-chunk', '/admin/publish-commit']);
});

test('the bootstrap has its own manifest and never touches the me.things update', async () => {
  const s = server();
  const before = s.kv.get('latest.json');
  const page = async () => (await s.request('https://methings.org/', { redirect: 'error' })).text();
  assert.doesNotMatch(await page(), /methings-bootstrap-/);
  await publish(bootstrap, s);
  assert.equal(s.kv.get('latest.json'), before);
  assert.equal(JSON.parse(s.kv.get('bootstrap.json')).filename, 'methings-bootstrap-0.1.0.apk');
  assert.match(await page(), /releases\/methings-bootstrap-0\.1\.0\.apk/);
  await assert.rejects(publish(bootstrap, s), /replace or downgrade/);
  const first = s.kv.get('bootstrap.json');
  await publish(example, s);
  assert.equal(s.kv.get('bootstrap.json'), first);
  assert.equal(JSON.parse(s.kv.get('latest.json')).versionCode, 2);
});

test('a Worker without the bootstrap route is refused before any write', async () => {
  const s = server();
  await assert.rejects(publish(bootstrap, {
    ...s, request: (url, options) => url.endsWith('/bootstrap.json')
      ? Response.json({ error: 'not_found' }, { status: 404 }) : s.request(url, options),
  }), /Deploy the Worker/);
  assert.deepEqual(s.writes, []);
});
