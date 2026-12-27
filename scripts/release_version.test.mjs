import assert from 'node:assert/strict';
import { test } from 'node:test';
import { buildVersion } from './release_version.mjs';

const live = { versionName: '2.0.0-alpha290', versionCode: 290 };

test('alpha tag controls both version fields, even for skipped releases', () => {
  assert.deepEqual(buildVersion('v2.0.0-alpha291', live), { name: '2.0.0-alpha291', code: 291 });
  assert.equal(buildVersion('v2.0.0-alpha299', live).code, 299);
});

test('later release series advance the Android code independently', () => {
  for (const name of ['2.0.0-beta1', '2.0.0-rc.1', '2.0.0', '2.1.0-alpha1']) {
    assert.deepEqual(buildVersion('v' + name, live), { name, code: 291 });
  }
  assert.deepEqual(buildVersion('', live), { name: '0.0.0-dev', code: 290 });
});

test('reject invalid tags, code regressions and invalid manifest values', () => {
  for (const tag of ['v2.0.0-alpha290', 'v2.0.0-alpha289', 'v2.0.0-alpha2147483648',
                     '2.0.0', 'v2.0.0-x..y', 'v2.0.0\nOTHER=value']) {
    assert.throws(() => buildVersion(tag, live));
  }
  assert.throws(() => buildVersion('v2.0.0', { versionCode: 2100000000 }));
  assert.throws(() => buildVersion('v2.0.0', {}));
});

test('bootstrap tags count on their own, starting from nothing', () => {
  assert.deepEqual(buildVersion('bootstrap-v0.1.0', { versionCode: 0 }), { name: '0.1.0', code: 1 });
  assert.deepEqual(buildVersion('bootstrap-v2.0.0-alpha9', { versionName: '0.1.0', versionCode: 1 }),
    { name: '2.0.0-alpha9', code: 2 });
  assert.throws(() => buildVersion('bootstrap-v0.1.0', { versionName: '0.1.0', versionCode: 1 }));
  assert.throws(() => buildVersion('bootstrap-v0.1', { versionCode: 0 }));
  assert.throws(() => buildVersion('v2.0.0', { versionCode: 0 }));
});
