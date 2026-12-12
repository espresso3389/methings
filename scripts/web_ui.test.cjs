// Run with Node 22+ and jsdom 26 after :app:bundleDebugWebUi.
const test = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { JSDOM, VirtualConsole } = require('jsdom');
const page = readFileSync('android/app/build/generated/assets/bundleDebugWebUi/www/index.html', 'utf8');
const tick = () => new Promise(resolve => setImmediate(resolve));

for (const lang of ['en', 'ja']) test(`bundled chat UI (${lang}) covers sessions, speech, source previews and timeline metadata`, async t => {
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
  const speech = [];
  const fileRequests = [];
  const sketch = '#include <Wire.h>\nvoid setup() { Serial.begin(9600); }\nvoid loop() {} // <img src=x>';
  let copied = '';
  let entries = [];
  const dom = new JSDOM(page, {
    url: 'http://127.0.0.1:33390/', runScripts: 'dangerously', virtualConsole: vc,
    beforeParse(w) {
      w.localStorage.setItem('methings_lang', lang);
      w.setInterval = (fn, ms) => { if (ms === 750) poll = fn; };
      w.matchMedia = () => ({ matches: false, addEventListener() {} });
      w.navigator.clipboard = { writeText: async text => { copied = text; } };
      w.confirm = () => confirmAction;
      w.alert = message => errors.push(message);
      w.fetch = async (url, opts = {}) => {
        if (url.startsWith('/files/')) {
          fileRequests.push(url);
          if (url.endsWith('.cpp') && fileRequests.length === 2) return new Response('', { status: 404 });
          return new Response(sketch, { headers: { 'Content-Type': 'application/octet-stream' } });
        }
        const body = JSON.parse(opts.body || '{}');
        let result = { ok: true };
        if (url === '/tool') {
          speech.push(body);
          const status = { foreground: true, microphone_granted: true, on_device_available: true, system_available: true };
          result.text = JSON.stringify(body.name === 'stt_status' ? status : body.name === 'tts_voices'
            ? { voices: [{ name: 'local', installed: true }, { name: 'online', installed: true, network_required: true }] }
            : { session_id: 'voice-one' });
        }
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
  assert.match(get('composerModel').title, /Codex/);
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
  await click('btnVoiceChat');
  assert.equal(get('speechLocal').checked, true);
  assert.equal(get('speechVoice').options.length, 2);
  get('speechLocal').click();
  assert.equal(get('speechVoice').options.length, 3);
  get('speechLocal').click();
  await click('speechStart');
  assert.equal(speech.at(-1).name, 'voice_chat');
  assert.equal(speech.at(-1).arguments.on_device, true);
  await click('btnAutoTts');
  state.status.running = true;
  entries = [{ role: 'ASSISTANT', id: 3, text: 'First. Sec' }];
  await poll();
  await tick();
  assert.equal(speech.at(-1).arguments.text, 'First.');
  entries[0].text += 'ond';
  await poll();
  state.status.running = false;
  await poll();
  await tick();
  assert.deepEqual(speech.filter(c => c.name === 'tts_speak').map(c => c.arguments.text), ['First.', 'Second']);
  state.status.voice_chat_active = true;
  entries.push({ role: 'ASSISTANT', id: 4, text: 'No duplicate playback.' });
  await poll();
  await tick();
  assert.equal(speech.filter(c => c.name === 'tts_speak').length, 2);

  entries = ['Blink.INO', 'helper.cpp', 'archive.zip'].map((filename, i) => ({
    role: 'TOOL', id: 10 + i,
    text: JSON.stringify({ file_card: true, filename, url: '/files/' + i + '_' + filename,
      mime_type: 'application/octet-stream', size_bytes: 512 }),
  }));
  await poll();
  const cards = get('chatList').querySelectorAll('.source-card');
  assert.equal(cards.length, 2);
  assert.equal(get('chatList').querySelectorAll('[download]').length, 1);
  assert.equal(get('chatList').querySelector('[download]').download, 'archive.zip');
  assert.equal(fileRequests.length, 0);
  cards[0].querySelector('.file-card-name').click();
  await tick();
  assert.deepEqual(fileRequests, ['/files/0_Blink.INO']);
  assert.equal(get('wsCodeBox').querySelectorAll('.ws-ln').length, 3);
  assert.equal(get('wsCodeBox').querySelector('.hl-bi').textContent, 'setup');
  assert.equal(get('wsCodeBox').querySelector('img'), null);
  assert.equal(get('wsBodyPreview').querySelector('[download]').download, 'Blink.INO');
  await click('btnWsCopyCode');
  assert.equal(copied, sketch);
  cards[1].click();
  await tick();
  await click('retrySource');
  assert.equal(get('wsBodyPreview').querySelector('[download]').download, 'helper.cpp');
  cards[0].click();
  assert.equal(fileRequests.length, 3);
  assert.equal(get('wsBodyPreview').querySelector('[download]').download, 'Blink.INO');
  await click('btnSlamClose');
  const before = new Date(2026, 11, 31, 23, 59).getTime();
  const after = before + 60000;
  entries = [
    { role: 'USER', id: 21, text: 'legacy' },
    { role: 'USER', id: 22, text: 'hello', created_at_ms: before },
    { role: 'TOOL', id: 23, text: 'first', created_at_ms: before, duration_ms: 75 },
    { role: 'TOOL', id: 24, text: 'second', created_at_ms: after },
    { role: 'TOOL', id: 25, text: 'third', created_at_ms: after, duration_ms: 65000 },
    { role: 'ASSISTANT', id: 26, text: 'done', created_at_ms: after },
    { ...entries[0], created_at_ms: after, duration_ms: 42 },
    { role: 'ERROR', id: 27, text: 'error', created_at_ms: after },
  ];
  await poll();
  const list = get('chatList');
  assert.equal(list.querySelectorAll('.chat-day').length, 2);
  assert.equal(list.querySelectorAll('.msg-row time').length, 3);
  assert.equal(list.querySelector('.msg-row time').dateTime, new Date(before).toISOString());
  assert.equal(list.querySelector('.timed-card .tool-duration').textContent, '42 ms');
  assert.equal(list.querySelector('.tool-card .tool-duration').textContent, '75 ms');
  assert.equal(list.querySelectorAll('.tool-group-body .tool-card').length, 2);
  assert.equal(list.querySelector('.tool-group .tool-duration').textContent, '1 min 5 s');
  list.querySelector('.tool-group > .tool-head').click();
  entries[3].duration_ms = 1250;
  await poll();
  assert.equal(list.querySelector('.tool-group.open .tool-group-body .tool-duration').textContent, '1.25 s');

  // Web browser voice chat mode (no Android bridge): must NOT call Android stt_status and must drive browser STT/TTS
  state.status.voice_chat_active = false;
  await poll();
  const savedBridge = w.MethingsBridge;
  w.MethingsBridge = undefined;
  const spokenWeb = [];
  let recogInstance = null;
  w.SpeechRecognition = class {
    start() { recogInstance = this; this.onstart?.(); }
    stop() { this.onend?.(); }
    abort() {}
  };
  w.SpeechSynthesisUtterance = class { constructor(t) { this.text = t; } };
  w.speechSynthesis = {
    getVoices: () => [{ name: 'Browser JA', lang: 'ja-JP' }, { name: 'Browser EN', lang: 'en-US' }],
    speak: (u) => { spokenWeb.push(u); u.onend?.(); },
    cancel: () => {},
  };
  const speechCountBeforeWeb = speech.length;
  await click('btnVoiceChat');
  assert.equal(speech.length, speechCountBeforeWeb);
  assert.equal(get('speechStart').disabled, false);
  await click('speechStart');
  assert.ok(recogInstance);
  assert.equal(get('btnVoiceChat').classList.contains('live'), true);
  recogInstance.onresult?.({ resultIndex: 0, results: [{ isFinal: true, 0: { transcript: 'web hello' } }] });
  recogInstance.onend?.();
  await tick();
  assert.equal(sent.at(-1).prompt, 'web hello');
  state.status.running = false;
  entries = [...entries, { role: 'ASSISTANT', id: 28, text: 'Web reply works.' }];
  await poll();
  assert.equal(spokenWeb.at(-1)?.text, 'Web reply works.');
  await click('btnVoiceChat');
  assert.equal(get('btnVoiceChat').classList.contains('live'), false);
  w.MethingsBridge = savedBridge;

  const links = [];
  let blockerOpens = 0;
  w.MethingsBridge = {
    openAutoBlockerSettings() { blockerOpens++; },
    openUrl(url) { links.push(url); },
  };
  state.adb = { enabled: false, ready: false };
  state.auto_blocker = { present: true, enabled: true };
  await poll();
  w.document.querySelector('[data-tab="settings"]').click();
  await tick();
  assert.equal(get('btnAdbToggle').previousElementSibling.querySelector('button'), get('btnAdbAutoBlocker'));
  await click('btnAdbAutoBlocker');
  await click('btnUpdateAutoBlocker');
  assert.equal(blockerOpens, 2);
  await click('btnWebsite');
  await click('btnGitHub');
  const urls = ['https://methings.org/', 'https://github.com/espresso3389/methings'];
  assert.deepEqual(links, urls);

  w.MethingsBridge = undefined;
  w.open = url => links.push(url);
  state.adb = { enabled: true, ready: true, paired: true };
  state.auto_blocker = { present: true, enabled: false, read_error: 'restricted' };
  await poll();
  assert.equal(get('btnAdbAutoBlocker'), null);
  assert.equal(get('btnUpdateAutoBlocker').disabled, true);
  assert.match(get('btnUpdateAutoBlocker').previousElementSibling.textContent, /If the update is blocked|更新がブロックされる場合/);
  await click('btnWebsite');
  await click('btnGitHub');
  assert.deepEqual(links, [...urls, ...urls]);
  state.auto_blocker = { present: false, enabled: false };
  await poll();
  assert.equal(get('btnUpdateAutoBlocker'), null);

  assert.deepEqual(errors, []);
});

test('E2EE remote mode throttles polling, skips unchanged /entries via entries_rev, and pauses when hidden', async t => {
  const state = {
    status: { active_session_id: 'one', running: false, entries_rev: 'one:1:1:5:0' },
    permissions: {},
    termux: { selected_cli: 'codex', authenticated_clis: ['codex'], selected_models: {}, base_ubuntu_ready: true, model_refresh: {} },
  };
  const fetched = [];
  const timeouts = [];
  let hidden = false;
  const dom = new JSDOM(page, {
    url: 'https://methings.org/', runScripts: 'dangerously',
    beforeParse(w) {
      w.__mtE2eeRemote = true;
      w.localStorage.setItem('methings_lang', 'en');
      w.matchMedia = () => ({ matches: false, addEventListener() {} });
      Object.defineProperty(w.document, 'hidden', { get: () => hidden, configurable: true });
      w.setInterval = () => { throw new Error('E2EE remote should not use fixed setInterval'); };
      w.setTimeout = (fn, ms) => {
        const id = timeouts.length + 1;
        timeouts.push({ id, fn, ms, cleared: false });
        return id;
      };
      w.clearTimeout = (id) => {
        const hit = timeouts.find(x => x.id === id);
        if (hit) hit.cleared = true;
      };
      w.fetch = async (url) => {
        fetched.push(url);
        if (url === '/ui/state') return { json: async () => structuredClone(state) };
        if (url.startsWith('/entries?')) return { json: async () => ({ session_id: 'one', entries: [{ role: 'USER', id: 1, text: 'hello' }] }) };
        return { json: async () => ({ ok: true }) };
      };
    },
  });
  t.after(() => dom.window.close());
  await tick();
  await tick();

  // Initial poll fetches /ui/state + /entries, and schedules idle 4000ms timer
  assert.ok(fetched.includes('/ui/state'));
  assert.equal(fetched.filter(u => u.startsWith('/entries?')).length, 1);
  assert.equal(timeouts.at(-1).ms, 4000);

  // Second poll with unchanged entries_rev skips /entries
  const nextTick = timeouts.at(-1).fn;
  fetched.length = 0;
  await nextTick();
  assert.deepEqual(fetched, ['/ui/state']);
  assert.equal(timeouts.at(-1).ms, 4000);

  // When running and entries_rev changes, fetches /entries and shortens delay to 1500ms
  state.status.running = true;
  state.status.entries_rev = 'one:2:2:12:0';
  fetched.length = 0;
  await timeouts.at(-1).fn();
  assert.deepEqual(fetched, ['/ui/state', '/entries?last=120']);
  assert.equal(timeouts.at(-1).ms, 1500);

  // Hiding tab clears pending timer and stops polling
  const pendingTimer = timeouts.at(-1);
  hidden = true;
  dom.window.document.dispatchEvent(new dom.window.Event('visibilitychange'));
  assert.equal(pendingTimer.cleared, true);

  // Becoming visible again triggers an immediate poll
  hidden = false;
  fetched.length = 0;
  dom.window.document.dispatchEvent(new dom.window.Event('visibilitychange'));
  await tick();
  await tick();
  assert.deepEqual(fetched, ['/ui/state']);
});
