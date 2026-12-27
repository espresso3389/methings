import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { setTimeout as sleep } from 'node:timers/promises';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { appOf, apps, readLive } from './release_version.mjs';

const origin = 'https://methings.org';
const chunkSize = 10 * 1024 * 1024;
const digest = bytes => createHash('sha256').update(bytes).digest('hex');

export function readRelease(file, notes) {
  const script = fileURLToPath(new URL('./release_apk.sh', import.meta.url));
  const report = execFileSync('bash', [script, 'verify', file], {
    encoding: 'utf8',
    env: { ...process.env, METHINGS_PUBLISH_TOKEN: '' },
  });
  const match = report.match(/^package: name='([a-zA-Z0-9._]+)' versionCode='(\d+)' versionName='([a-zA-Z0-9._-]+)'/);
  const app = Object.values(apps).find(a => a.package === match?.[1]);
  if (!app || match[3].includes('..') || Number(match[2]) <= 0) throw Error('Invalid APK version');
  const bytes = readFileSync(file);
  const hash = digest(bytes);
  if (!report.split('\n').some(line => line.startsWith(hash + ' '))) {
    throw Error('APK changed after verification');
  }
  return { app, bytes, versionCode: Number(match[2]), versionName: match[3], notes: notes.trim() };
}

export async function publish(release, { token, preflight = false, request = fetch, wait = sleep }) {
  const { app = apps.app, bytes, versionCode, versionName, notes } = release;
  if (!preflight && !token) throw Error('Missing OTA token');
  if (!notes) throw Error('Release notes are required');
  const filename = app.file + versionName + '.apk';
  const chunkCount = Math.ceil(bytes.length / chunkSize);
  const sha256 = digest(bytes);
  const meta = { versionCode, versionName, filename, sha256, sizeBytes: bytes.length, chunkCount, notes };
  const apkPath = '/releases/' + filename;
  const send = (path, options = {}) => request(origin + path, {
    redirect: 'error', signal: AbortSignal.timeout(120_000), ...options,
  });
  async function json(path, options) {
    const response = await send(path, options);
    if (!response.ok) throw Error(path + ' HTTP ' + response.status);
    return response.json();
  }
  async function checkVersion() {
    const live = await readLive(app, url => send(url.slice(origin.length)));
    if (!Number.isSafeInteger(live.versionCode) || versionCode <= live.versionCode ||
        filename === live.filename || versionName === live.versionName) {
      throw Error('Refusing to replace or downgrade the live version');
    }
  }
  await checkVersion();
  const prior = await send(apkPath);
  if (prior.status !== 404) {
    await prior.body?.cancel();
    throw Error('Release filename unavailable, HTTP ' + prior.status);
  }
  if ((await prior.json()).error !== 'apk_not_found') throw Error('Unexpected release lookup response');
  console.log('OTA candidate', filename, 'code', versionCode, 'bytes', bytes.length, 'SHA-256', sha256);
  if (preflight) return;
  const auth = { authorization: 'Bearer ' + token };
  for (let index = 0; index < chunkCount; ++index) {
    const body = bytes.subarray(index * chunkSize, (index + 1) * chunkSize);
    const ack = await json('/admin/publish-chunk?filename=' + filename + '&index=' + index, {
      method: 'PUT', headers: { ...auth, 'content-type': 'application/octet-stream' }, body,
    });
    if (!ack.ok || ack.index !== index || ack.filename !== filename || ack.bytes !== body.length) {
      throw Error('Bad chunk acknowledgement at index ' + index);
    }
    console.log('Uploaded chunk', index + 1, 'of', chunkCount);
  }
  await checkVersion();
  const matches = m => m?.apkUrl === origin + apkPath &&
    Object.keys(meta).every(k => m[k] === meta[k]);
  console.log('Committing manifest. If interrupted, inspect', app.manifest, 'before retrying.');
  const ack = await json('/admin/publish-commit', {
    method: 'POST', headers: { ...auth, 'content-type': 'application/json' }, body: JSON.stringify(meta),
  });
  if (!ack.ok || !matches(ack.manifest)) throw Error('Unexpected publication response');
  // Allow KV replicas to converge without repeating a write.
  for (let attempt = 0; ; ++attempt) {
    try {
      if (!matches(await json(app.manifest))) throw Error('Live manifest differs');
      if (app !== apps.app && (await json(apps.app.manifest)).filename === filename) {
        throw Error('latest.json now offers the wrong app. Restore it at once.');
      }
      const response = await send(apkPath);
      if (!response.ok || digest(new Uint8Array(await response.arrayBuffer())) !== sha256) {
        throw Error('Downloaded APK differs');
      }
      console.log('Verified OTA', origin + apkPath, sha256);
      return meta;
    } catch (error) {
      if (attempt >= 12) throw error;
      await wait(10_000);
    }
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const [mode, file] = process.argv.slice(2);
  if (!['--preflight', '--publish'].includes(mode) || !file) {
    throw Error('Usage: node scripts/publish_release.mjs --preflight|--publish signed.apk');
  }
  const release = readRelease(file, process.env.RELEASE_NOTES || '');
  if (process.env.RELEASE_TAG !== release.app.tag + release.versionName ||
      appOf(process.env.RELEASE_TAG) !== release.app ||
      process.env.RELEASE_CODE !== String(release.versionCode)) {
    throw Error('Signed APK must match the release tag and expected versionCode');
  }
  await publish(release, { token: process.env.METHINGS_PUBLISH_TOKEN, preflight: mode === '--preflight' });
}
