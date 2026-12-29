  /* Offline speech recognition in remote browsers: tinyasr (WebAssembly) behind the Web Speech recognizer interface.
     www/tinyasr*.wasm are web/tinyasr*.wasm of github.com/dkaraush/tinyasr at the commit below (Apache-2.0). */
  const WEB_ASR_MODEL_BASE = 'https://raw.githubusercontent.com/dkaraush/tinyasr/c2e03f26442ab2e4b9e14c3919a85eede2f86d84/models/';
  const WEB_ASR_CACHE = 'methings-tinyasr-c2e03f26';
  const WEB_ASR_READY_KEY = 'methings_web_asr_ready';
  const WEB_ASR_VAD = { file: 'silero_vad.onnx.gz', size: 1936861, sha256: '4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13' };
  const WEB_ASR_PACKS = {
    ja: { file: 'ja.tzf.gz', size: 38764152, sha256: 'a45ae9ceefd835f445129186d305162ee40a2c7603b2c8bd762e4a51cbb303d7' },
    en: { file: 'en-es-it-pt.tzf.gz', size: 32201841, sha256: '7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20' },
  };
  const WEB_ASR_NO_SPEECH_MS = 10000;
  const WEB_ASR_MAX_MS = 60000;

  const webAsrLang = (tag = speechLanguage()) => String(tag).toLowerCase().split('-')[0];
  const webAsrSupported = () => !bridge() && !!window.isSecureContext && !!navigator.mediaDevices?.getUserMedia
    && ['WebAssembly', 'Worker', 'AudioWorkletNode', 'DecompressionStream', 'caches'].every(k => k in window)
    && !!window.crypto?.subtle;
  const webAsrOffered = () => webAsrSupported() && !!WEB_ASR_PACKS[webAsrLang()];
  function webAsrReadyFiles() {
    try {
      const list = JSON.parse(localStorage.getItem(WEB_ASR_READY_KEY) || '[]');
      return Array.isArray(list) ? list : [];
    } catch (_) { return []; }
  }
  function setWebAsrReady(file, ready) {
    const list = webAsrReadyFiles().filter(f => f !== file);
    if (ready) list.push(file);
    try { localStorage.setItem(WEB_ASR_READY_KEY, JSON.stringify(list)); } catch (_) {}
  }
  const webAsrReady = () => webAsrOffered() && webAsrReadyFiles().includes(WEB_ASR_PACKS[webAsrLang()].file);

  // The recognizer to use now, or null when there is none or a model has to be downloaded first.
  function webSpeechRecognizer() {
    if (voicePrefs.web_engine !== 'browser' && webAsrOffered()) return webAsrReady() ? TinyAsrRecognition : null;
    return getWebSpeechRecog();
  }

  // Runs start() with a recognizer, or shows why it cannot run yet.
  function withWebSpeech(start) {
    if (webSpeechRecognizer()) start();
    else if (webAsrOffered()) showWebAsrCard();
    else showVoiceBanner(`🎤 ${tr(window.isSecureContext === false ? 'voice_needs_https' : 'voice_browser_unsupported')}`, 'info', 6000);
  }

  async function downloadWebAsrFile(item, onBytes, signal) {
    const cache = await caches.open(WEB_ASR_CACHE);
    const url = WEB_ASR_MODEL_BASE + item.file;
    if (await cache.match(url)) { onBytes(item.size); return; }
    const res = await fetch(url, { signal, credentials: 'omit', referrerPolicy: 'no-referrer' });
    if (!res.ok || !res.body) throw new Error(`HTTP ${res.status}`);
    const data = new Uint8Array(item.size);
    const reader = res.body.getReader();
    let n = 0;
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      if (n + value.length > item.size) throw new Error('model_mismatch');
      data.set(value, n);
      n += value.length;
      onBytes(n);
    }
    const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', data));
    if ([...digest].map(b => b.toString(16).padStart(2, '0')).join('') !== item.sha256) throw new Error('model_mismatch');
    await cache.put(url, new Response(data));
  }

  async function webAsrModel(item) {
    const res = await (await caches.open(WEB_ASR_CACHE)).match(WEB_ASR_MODEL_BASE + item.file);
    if (!res) throw new Error('model_missing');
    return new Response(res.body.pipeThrough(new DecompressionStream('gzip'))).arrayBuffer();
  }

  async function deleteWebAsrModel() {
    const pack = WEB_ASR_PACKS[webAsrLang()];
    setWebAsrReady(pack.file, false);
    closeWebAsrEngine();
    await (await caches.open(WEB_ASR_CACHE)).delete(WEB_ASR_MODEL_BASE + pack.file);
  }

  let webAsrDownload = null;
  function hideWebAsrCard() {
    webAsrDownload?.abort();
    webAsrDownload = null;
    $('webAsrCard').hidden = true;
  }
  function showWebAsrCard(error = '') {
    if (webAsrDownload) return;
    const card = $('webAsrCard');
    const pack = WEB_ASR_PACKS[webAsrLang()];
    const total = pack.size + WEB_ASR_VAD.size;
    card.innerHTML = `<div class="device-card-head">
        <span class="device-card-ico">${micIco}</span>
        <div class="device-card-title">${esc(tr('web_asr_title'))}</div>
      </div>
      <div class="device-card-text" id="webAsrText" aria-live="polite">${esc(error || tr('web_asr_text', { size: Math.round(total / 1e6) }))}</div>
      <div class="device-card-chips"><span class="safe">${esc(tr('web_asr_local'))}</span></div>
      <progress id="webAsrProgress" max="${total}" value="0" style="width:100%" hidden></progress>
      <div class="btn-row device-card-actions">
        <button type="button" class="btn outline grow" id="webAsrCancel">${esc(tr('cancel'))}</button>
        ${getWebSpeechRecog() ? `<button type="button" class="btn outline grow" id="webAsrBrowser">${esc(tr('web_asr_browser'))}</button>` : ''}
        <button type="button" class="btn primary grow" id="webAsrGet">${esc(tr('voice_model_download'))}</button>
      </div>`;
    card.hidden = false;
    $('webAsrCancel').onclick = hideWebAsrCard;
    if ($('webAsrBrowser')) $('webAsrBrowser').onclick = () => {
      saveVoicePrefs({ web_engine: 'browser' });
      hideWebAsrCard();
      startBrowserDictationOnce();
    };
    $('webAsrGet').onclick = async () => {
      const job = webAsrDownload = new AbortController();
      $('webAsrGet').style.display = 'none';
      if ($('webAsrBrowser')) $('webAsrBrowser').style.display = 'none';
      const bar = $('webAsrProgress');
      bar.hidden = false;
      const show = (n) => {
        bar.value = n;
        const text = $('webAsrText');
        if (text && webAsrDownload === job) text.textContent = tr('web_asr_downloading', { percent: Math.floor(n / total * 100) });
      };
      show(0);
      try {
        await downloadWebAsrFile(WEB_ASR_VAD, show, job.signal);
        await downloadWebAsrFile(pack, n => show(WEB_ASR_VAD.size + n), job.signal);
        if (webAsrDownload !== job) return;
        setWebAsrReady(pack.file, true);
        hideWebAsrCard();
        // Not started by itself: the user may be away by now.
        showVoiceBanner(`🎤 ${tr('web_asr_done')}`, 'info', 6000);
      } catch (e) {
        if (webAsrDownload !== job) return;
        webAsrDownload = null;
        showWebAsrCard(`${tr('web_asr_failed')} (${e?.message || e})`);
      }
    };
  }

  // Worker: owns the module and one model; turns 16 kHz audio into tinyasr's events.
  function webAsrWorkerMain() {
    let x = null, model = 0, session = 0, id = 0;
    const mem = () => new Uint8Array(x.memory.buffer);
    const str = (p) => {
      if (!p) return '';
      const m = mem();
      let e = p;
      while (m[e]) e++;
      return new TextDecoder().decode(m.slice(p, e));
    };
    const put = (b) => { const p = x.tinyasr_alloc(b.length); mem().set(b, p); return [p, b.length]; };
    const free = ([p, n]) => x.tinyasr_dealloc(p, n);
    const withError = (make) => {
      const err = put(new Uint8Array(512));
      const p = make(err[0], 512), text = str(err[0]);
      free(err);
      if (!p) throw new Error(text || 'tinyasr_error');
      return p;
    };
    const end = () => { if (session) x.tinyasr_session_free(session); session = 0; };
    self.onmessage = ({ data: m }) => {
      try {
        if (m.type === 'init') {
          const env = { now: () => performance.now() / 1000 };
          x = new WebAssembly.Instance(new WebAssembly.Module(m.wasm), { env }).exports;
          const a = put(new Uint8Array(m.model)), v = put(new Uint8Array(m.vad));
          model = withError((e, n) => x.tinyasr_load(a[0], a[1], v[0], v[1], e, n));
          free(a);
          free(v);
          self.postMessage({ type: 'ready' });
        } else if (m.type === 'start') {
          end();
          id = m.id;
          const lang = put(new TextEncoder().encode(m.lang + '\0'));
          session = withError((e, n) => x.tinyasr_session_new(model, lang[0], x.tinyasr_clock(), 1, m.lowCpu ? 1 : 0, e, n));
          free(lang);
        } else if (m.id !== id || !session) {
          return;
        } else if (m.type === 'audio') {
          const bytes = put(new Uint8Array(m.pcm.buffer, m.pcm.byteOffset, m.pcm.byteLength));
          const events = JSON.parse(str(x.tinyasr_session_push(session, bytes[0], m.pcm.length)) || '[]');
          free(bytes);
          if (events.length) self.postMessage({ type: 'events', id, events });
        } else if (m.type === 'finish') {
          const events = JSON.parse(str(x.tinyasr_session_finish(session)) || '[]');
          end();
          self.postMessage({ type: 'finished', id, events });
        } else if (m.type === 'cancel') {
          end();
        }
      } catch (e) {
        self.postMessage({ type: 'error', id: m.id || 0, error: String(e?.message || e) });
      }
    };
  }

  // Microphone audio at the device's rate, averaged down to 16 kHz in 40 ms pieces.
  function webAsrMicMain() {
    registerProcessor('methings-mic', class extends AudioWorkletProcessor {
      constructor() { super(); this.step = sampleRate / 16000; this.t = 0; this.p = 0; this.q = 0; this.out = []; }
      process(inputs) {
        const c = inputs[0][0];
        if (!c) return true;
        const n = c.length, y = new Float32Array(n);
        for (let j = 0; j < n; j++) {
          const a = j ? c[j - 1] : this.p, d = j + 1 < n ? c[j + 1] : c[j];
          y[j] = this.step >= 2 ? (a + c[j] + d) / 3 : c[j];
        }
        let t = this.t;
        while (t < n - 1) {
          const k = Math.floor(t), a = k < 0 ? this.q : y[k];
          this.out.push(a + (y[k + 1] - a) * (t - k));
          t += this.step;
        }
        this.t = t - n;
        this.p = c[n - 1];
        this.q = y[n - 1];
        if (this.out.length >= 640) {
          const o = Float32Array.from(this.out);
          this.out = [];
          this.port.postMessage(o, [o.buffer]);
        }
        return true;
      }
    });
  }

  const scriptUrl = (fn) => URL.createObjectURL(new Blob([`(${fn})()`], { type: 'text/javascript' }));

  async function webAsrModule() {
    const load = async (path) => {
      const r = await fetch(path);
      if (!r.ok) throw new Error(`HTTP ${r.status}`);
      return r.arrayBuffer();
    };
    // Relaxed SIMD is faster; browsers without it reject that build.
    const relaxed = await load('/tinyasr-relaxed.wasm');
    return WebAssembly.validate(relaxed) ? relaxed : load('/tinyasr.wasm');
  }

  let webAsrEngine = null; // { file, worker, ready, client }
  function closeWebAsrEngine() {
    webAsrEngine?.worker?.terminate();
    webAsrEngine = null;
  }
  function openWebAsrEngine(pack) {
    if (webAsrEngine?.file === pack.file) return webAsrEngine;
    closeWebAsrEngine();
    const engine = webAsrEngine = { file: pack.file, worker: null, client: null };
    engine.ready = (async () => {
      const [wasm, model, vad] = await Promise.all([
        webAsrModule(),
        webAsrModel(pack), webAsrModel(WEB_ASR_VAD),
      ]);
      if (webAsrEngine !== engine) throw new Error('aborted');
      const url = scriptUrl(webAsrWorkerMain);
      const worker = engine.worker = new Worker(url);
      await new Promise((resolve, reject) => {
        const fail = (e) => {
          reject(e);
          if (webAsrEngine === engine) closeWebAsrEngine();
          engine.client?.fail(e);
        };
        worker.onerror = (e) => fail(new Error(e.message || 'worker_error'));
        worker.onmessage = ({ data }) => {
          if (data.type === 'ready') resolve();
          else if (data.type === 'error') fail(new Error(data.error));
          else engine.client?.receive(data);
        };
        worker.postMessage({ type: 'init', wasm, model, vad }, [wasm, model, vad]);
      });
      URL.revokeObjectURL(url);
    })();
    engine.ready.catch((e) => {
      if (webAsrEngine === engine) closeWebAsrEngine();
      if (e.message === 'model_missing') setWebAsrReady(pack.file, false);
    });
    return engine;
  }

  // One context for the page: made in a tap, it can listen again later without one (hands-free turns).
  let webAsrAudio = null;
  function webAsrAudioContext() {
    if (!webAsrAudio || webAsrAudio.ctx.state === 'closed') {
      const ctx = new (window.AudioContext || window.webkitAudioContext)();
      const url = scriptUrl(webAsrMicMain);
      webAsrAudio = { ctx, module: ctx.audioWorklet.addModule(url).finally(() => URL.revokeObjectURL(url)) };
      webAsrAudio.module.catch(() => { webAsrAudio = null; });
    }
    if (webAsrAudio.ctx.state !== 'running') webAsrAudio.ctx.resume().catch(() => {});
    return webAsrAudio;
  }

  const joinAsrWords = (words) => words.reduce((s, w) =>
    s + (s && w.text && !w.join && !/\s$/.test(s) && !w.text.startsWith('\n') ? ' ' : '') + w.text, '')
    .replace(/([。？！])\.(?=\s|$)/g, '$1').trim(); // the Japanese model may end with both

  let webAsrTurn = 0;
  class TinyAsrRecognition {
    constructor() {
      this.lang = '';
      this.id = ++webAsrTurn;
      this.phase = 'new'; // new | listening | finishing | ended
      this.committed = [];
      this.open = [];
      this.queue = [];
      this.timers = [];
    }

    start() {
      if (this.phase !== 'new') throw new Error('invalid_state');
      this.phase = 'listening';
      this.run(webAsrAudioContext()).catch(e => this.fail(e));
    }

    async run(audio) {
      const lang = webAsrLang(this.lang);
      const engine = this.engine = openWebAsrEngine(WEB_ASR_PACKS[lang]);
      engine.ready.catch(() => {}); // awaited below, after the microphone
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      this.stream = stream;
      if (this.phase === 'ended') return this.closeMic();
      await audio.module;
      if (this.phase === 'ended') return this.closeMic();
      this.source = audio.ctx.createMediaStreamSource(stream);
      this.node = new AudioWorkletNode(audio.ctx, 'methings-mic', { numberOfOutputs: 0 });
      this.node.port.onmessage = ({ data }) => this.push(data);
      this.source.connect(this.node);
      this.onstart?.({});
      // Speech during the model's first load waits in the queue.
      await engine.ready;
      if (this.phase === 'ended') return;
      engine.client = this;
      engine.worker.postMessage({ type: 'start', id: this.id, lang, lowCpu: !!window.matchMedia?.('(pointer: coarse)').matches });
      this.live = true;
      this.queue.splice(0).forEach(pcm => this.push(pcm));
      if (this.phase === 'finishing') this.post('finish');
      else {
        this.timers.push(setTimeout(() => { if (!this.text()) this.fail(new Error('no-speech')); }, WEB_ASR_NO_SPEECH_MS));
        this.timers.push(setTimeout(() => this.stop(), WEB_ASR_MAX_MS));
      }
    }

    post(type, extra = {}, transfer = []) {
      this.engine.worker?.postMessage({ type, id: this.id, ...extra }, transfer);
    }

    push(pcm) {
      if (this.live) this.post('audio', { pcm }, [pcm.buffer]);
      else if (this.phase === 'listening') this.queue.push(pcm);
    }

    text() { return joinAsrWords([...this.committed, ...this.open]); }

    receive({ type, id, events }) {
      if (id !== this.id || this.phase === 'ended') return;
      let done = type === 'finished';
      for (const ev of events) {
        if (ev.type === 'commit') {
          this.committed.push(...ev.words);
          this.open = [];
          // A commit follows the pause that ends an utterance.
          if (ev.words.length) done = true;
        } else if (ev.type === 'partial') {
          this.open = [...(ev.open || []), ...(ev.tail || [])];
        }
      }
      const transcript = this.text();
      if (transcript) this.onresult?.({ resultIndex: 0, results: [Object.assign([{ transcript }], { isFinal: done })] });
      if (done) this.end();
    }

    stop() {
      if (this.phase !== 'listening') return;
      if (!this.stream) return this.end();
      this.phase = 'finishing';
      this.closeMic();
      if (this.live) this.post('finish');
    }

    abort() { this.fail(new Error('aborted')); }

    fail(e) {
      if (this.phase === 'ended' || this.phase === 'new') return;
      const denied = e?.name === 'NotAllowedError' || e?.name === 'SecurityError';
      this.onerror?.({ error: denied ? 'not-allowed' : e?.message || 'tinyasr_error' });
      this.end();
    }

    closeMic() {
      this.source?.disconnect();
      if (this.node) this.node.port.onmessage = null;
      this.stream?.getTracks().forEach(t => t.stop());
    }

    end() {
      if (this.phase === 'ended') return;
      this.phase = 'ended';
      this.timers.forEach(clearTimeout);
      this.queue = [];
      this.closeMic();
      if (this.live) this.post('cancel');
      if (this.engine?.client === this) this.engine.client = null;
      setTimeout(() => this.onend?.({})); // after the caller's own cleanup, as browsers do
    }
  }

