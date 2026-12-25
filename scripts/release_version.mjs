import { appendFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

export function buildVersion(tag, live) {
  if (!Number.isSafeInteger(live?.versionCode) || live.versionCode < 1) {
    throw Error('Invalid live versionCode');
  }
  if (!tag) return { name: '0.0.0-dev', code: live.versionCode };
  if (!/^v\d+\.\d+\.\d+(?:-[a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)*)?$/.test(tag)) {
    throw Error('Invalid version tag');
  }
  const name = tag.slice(1);
  // Preserve the published alpha series, including skipped numbers.
  const alpha = /^2\.0\.0-alpha(\d+)$/.exec(name);
  const code = alpha ? Number(alpha[1]) : live.versionCode + 1;
  if (!Number.isSafeInteger(code) || code > 2100000000 ||
      code <= live.versionCode || name === live.versionName) {
    throw Error('Expected a new version with a higher Android versionCode');
  }
  return { name, code };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const response = await fetch('https://methings.org/latest.json', {
    redirect: 'error', signal: AbortSignal.timeout(30000),
  });
  if (!response.ok) throw Error('Cannot read live version: HTTP ' + response.status);
  const { name, code } = buildVersion(process.env.VERSION_TAG, await response.json());
  console.log('Building', name, 'with versionCode', code);
  appendFileSync(process.env.GITHUB_ENV,
    'ORG_GRADLE_PROJECT_methingsVersionName=' + name + '\n' +
    'ORG_GRADLE_PROJECT_methingsVersionCode=' + code + '\n');
  appendFileSync(process.env.GITHUB_OUTPUT, 'code=' + code + '\n');
}
