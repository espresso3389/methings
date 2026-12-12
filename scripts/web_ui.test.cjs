// Run with Node 22+ and jsdom 26 after :app:bundleDebugWebUi.
const test = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { JSDOM, VirtualConsole } = require('jsdom');
const page = readFileSync('android/app/build/generated/assets/bundleDebugWebUi/www/index.html', 'utf8');
const tick = () => new Promise(resolve => setImmediate(resolve));

for (const lang of ['en', 'ja']) test(`bundled chat UI (${lang}) keeps drafts separate and waits for model completion`, async t => {
  const state = {
    status: { active_session_id: 'one' }, permissions: {},
    termux: { selected_cli: 'codex', authenticated_clis: ['codex'], selected_models: {},
      base_ubuntu_ready: true, model_refresh: {} },
  };
  const sessions = ['one', 'two'].map(id => ({
    id, title: id, cli: 'codex', model: 'custom', updated_at_ms: Date.now(),
  }));
  const errors = [];
  const vc = new VirtualConsole();
  vc.on('jsdomError', e => errors.push(e.message));
  let poll, confirmAction = false, reject = true;
  const sent = [];
  let entries = [];
  const dom = new JSDOM(page, {
    url: 'http://127.0.0.1:33390/', runScripts: 'dangerously', virtualConsole: vc,
    beforeParse(w) {
      w.localStorage.setItem('methings_lang', lang);
      w.setInterval = (fn, ms) => { if (ms === 750) poll = fn; };
      w.matchMedia = () => ({ matches: false, addEventListener() {} });
      w.confirm = () => confirmAction;
      w.alert = message => errors.push(message);
      w.fetch = async (url, opts = {}) => {
        const body = JSON.parse(opts.body || '{}');
        let result = { ok: true };
        if (url === '/ui/state') result = structuredClone(state);
        if (url.startsWith('/entries?')) result = { session_id: state.status.active_session_id, entries };
        if (url === '/sessions') result = { sessions };
        if (url === '/sessions/switch') state.status.active_session_id = body.id;
        if (url.startsWith('/sessions?id=')) sessions.pop();
        if (url === '/ui/cli/refresh_models') result.requests = { codex: 'req' };
        if (url === '/ui/cli/select') state.termux.selected_models[body.cli] = body.model;
        if (url === '/chat') {
          sent.push(body);
          if (reject) result = { ok: false, error: 'agent_unavailable' };
        }
        return { json: async () => result };
      };
    },
  });
  t.after(() => dom.window.close());
  const w = dom.window;
  const get = id => w.document.getElementById(id);
  const click = async id => { get(id).click(); await tick(); };
  const choose = async index => {
    await click('btnDrawer');
    w.document.querySelector(`[data-session="${index}"]`).click();
    await tick();
  };
  await tick();
  assert.deepEqual(errors, []);
  assert.match(get('composerModel').textContent, /Codex/);
  assert.equal(w.document.documentElement.lang, lang);
  assert.ok(get('chatList').textContent.trim());
  get('chatInput').value = 'draft one';
  get('chatInput').dispatchEvent(new w.Event('input'));
  await choose(1);
  assert.equal(get('chatInput').value, '');
  await choose(0);
  assert.equal(get('chatInput').value, 'draft one');
  await click('btnAgentPicker');
  assert.equal(get('btnRefreshModels').disabled, true);
  get('customModelInput').value = 'draft-model';
  state.termux.model_refresh.codex = 'req:ok';
  state.termux.available_codex_models = [{ id: 'test', label: 'Test' }];
  await poll();
  assert.ok(w.document.querySelector('[data-pick-model="test"]'));
  assert.equal(get('customModelInput').value, 'draft-model');
  await click('btnSaveModel');
  await click('btnClosePicker');
  assert.match(get('composerModel').textContent, /draft-model/);
  await click('composerModel');
  await click('btnRefreshModels');
  state.termux.model_refresh.codex = 'req:error';
  await poll();
  assert.equal(get('btnRefreshModels').disabled, false);
  assert.ok(get('modelStatus').textContent);
  assert.ok(w.document.querySelector('[data-pick-model="test"]'));
  await click('btnRefreshModels');
  await click('btnClosePicker');
  state.termux.model_refresh.codex = 'req:ok';
  await poll();
  assert.equal(get('modalWrap').classList.contains('open'), false);
  await click('btnSend');
  assert.equal(get('chatInput').value, 'draft one');
  reject = false;
  get('chatNotice').querySelector('button').click();
  await tick();
  assert.equal(get('chatInput').value, '');
  assert.equal(sent[1].session_id, 'one');
  entries = [
    { role: 'USER', id: 1, text: 'retry this' },
    { role: 'ERROR', id: 2, text: 'example error' },
  ];
  await poll();
  await click('retryTurn');
  assert.equal(sent.length, 2);
  confirmAction = true;
  await click('retryTurn');
  assert.equal(sent[2].prompt, 'retry this');
  confirmAction = false;
  await click('btnDrawer');
  w.document.querySelector('[data-actions="1"]').click();
  assert.equal(get('sessionDelete').textContent, lang === 'ja' ? '削除' : 'Delete');
  await click('sessionDelete');
  assert.equal(sessions.length, 2);
  confirmAction = true;
  await click('sessionDelete');
  assert.equal(sessions.length, 1);
  assert.deepEqual(errors, []);
});
