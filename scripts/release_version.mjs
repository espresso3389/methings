import { appendFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

const origin = 'https://methings.org';

// Each app has its own tags, file names and live manifest.
export const apps = {
  app: { package: 'jp.espresso3389.methings.v2', tag: 'v', file: 'methings-v2-', manifest: '/latest.json', property: 'methings' },
  bootstrap: { package: 'org.methings.bootstrap', tag: 'bootstrap-v', file: 'methings-bootstrap-', manifest: '/bootstrap.json', property: 'methingsBootstrap' },
};
export const appOf = tag => tag?.startsWith(apps.bootstrap.tag) ? apps.bootstrap : apps.app;

export async function readLive(app, send) {
  const response = await send(origin + app.manifest);
  if (app === apps.bootstrap && response.status === 404) {
    // An older Worker would publish the bootstrap as the me.things update.
    if ((await response.json()).error !== 'no_bootstrap_published') {
      throw Error('Deploy the Worker with /bootstrap.json before releasing the bootstrap');
    }
    return { versionCode: 0 };
  }
  if (!response.ok) throw Error('Cannot read live version: HTTP ' + response.status);
  return response.json();
}

export function buildVersion(tag, live) {
  const app = appOf(tag);
  if (!Number.isSafeInteger(live?.versionCode) || live.versionCode < (app === apps.bootstrap ? 0 : 1)) {
    throw Error('Invalid live versionCode');
  }
  if (!tag) return { name: '0.0.0-dev', code: live.versionCode };
  if (!/^(?:bootstrap-)?v\d+\.\d+\.\d+(?:-[a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)*)?$/.test(tag)) {
    throw Error('Invalid version tag');
  }
  const name = tag.slice(app.tag.length);
  // Preserve the published alpha series, including skipped numbers.
  const alpha = app === apps.app && /^2\.0\.0-alpha(\d+)$/.exec(name);
  const code = alpha ? Number(alpha[1]) : live.versionCode + 1;
  if (!Number.isSafeInteger(code) || code > 2100000000 ||
      code <= live.versionCode || name === live.versionName) {
    throw Error('Expected a new version with a higher Android versionCode');
  }
  return { name, code };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const app = appOf(process.env.VERSION_TAG);
  const live = await readLive(app, url => fetch(url, { redirect: 'error', signal: AbortSignal.timeout(30000) }));
  const { name, code } = buildVersion(process.env.VERSION_TAG, live);
  console.log('Building', app.package, name, 'with versionCode', code);
  appendFileSync(process.env.GITHUB_ENV,
    'ORG_GRADLE_PROJECT_' + app.property + 'VersionName=' + name + '\n' +
    'ORG_GRADLE_PROJECT_' + app.property + 'VersionCode=' + code + '\n');
  appendFileSync(process.env.GITHUB_OUTPUT, 'code=' + code + '\n');
}
