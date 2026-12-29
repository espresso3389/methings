  /* Speech output of this client: which voice is used, and kome-mio inside a remote browser (kome-tts as WebAssembly). */

  const KOME_VOICE = 'kome-mio';
  const SYSTEM_VOICE = 'system';
  let webKomeEngine = null; // { ready: Promise, ask(message) }
  let webKomeFailed = false;
  let webKomeCtx = null;
  let webSpeechRun = 0; // raised by every cancel
  let webSpeechTail = Promise.resolve();
  let webKomeNext = 0; // time in webKomeCtx when the next sentence may start
  const webKomeSources = new Set();

  const systemSpeech = () => !!(window.speechSynthesis && window.SpeechSynthesisUtterance);
  const webKomeOffered = () => !webKomeFailed && typeof Worker === 'function' && typeof WebAssembly === 'object'
    && !!(window.AudioContext || window.webkitAudioContext);

  function komeOffered(lang = speechLanguage()) {
    if (!lang.toLowerCase().startsWith('ja')) return false;
    if (!bridge()) return webKomeOffered();
    const known = voiceCardPhone?.language === lang ? voiceCardPhone.voices : [];
    return !known.length || known.some(v => v.name === KOME_VOICE);
  }

  // '' is the default: kome-mio for Japanese, otherwise the system's own choice.
  function usesKome(voice = voicePrefs.voice, lang = speechLanguage()) {
    if (!komeOffered(lang)) return false;
    if (!voice || voice === KOME_VOICE) return true;
    if (voice === SYSTEM_VOICE || bridge()) return false;
    // A voice that this browser no longer has.
    const have = window.speechSynthesis?.getVoices?.() || [];
    return have.length > 0 && !have.some(v => v.name === voice);
  }

  // The voice to ask the phone for.
  const phoneVoice = (voice = voicePrefs.voice, lang = speechLanguage()) =>
    usesKome(voice, lang) ? undefined : (voice && voice !== KOME_VOICE ? voice : SYSTEM_VOICE);

  // [value, label] pairs. voices: [{ name, label? }]
  function voiceChoices(voices, lang = speechLanguage()) {
    const others = voices.filter(v => v.name !== KOME_VOICE).map(v => [v.name, v.label || v.name]);
    return komeOffered(lang)
      ? [['', tr('voice_kome')], [SYSTEM_VOICE, tr('voice_system')], ...others]
      : [['', tr('voice_system')], ...others];
  }

  function fillVoiceSelect(select, voices, lang) {
    const choices = voiceChoices(voices, lang);
    select.replaceChildren(...choices.map(([value, label]) => new Option(label, value)));
    select.value = choices.some(([value]) => value === voicePrefs.voice) ? voicePrefs.voice : '';
  }

  function webKomeWorkerMain() {
    let x = null;
    const put = (bytes) => {
      const p = x.kome_alloc(bytes.length);
      new Uint8Array(x.memory.buffer).set(bytes, p);
      return [p, bytes.length];
    };
    const text = (s) => put(new TextEncoder().encode(s));
    const out = () => x.memory.buffer.slice(x.kome_out(), x.kome_out() + x.kome_out_len());
    self.onmessage = async ({ data: m }) => {
      try {
        let result = null;
        if (m.wasm) {
          x = (await WebAssembly.instantiate(m.wasm, {})).instance.exports;
          if (!x.kome_init(...m.data.flatMap(d => put(new Uint8Array(d))))) throw new Error('kome_init');
        } else if (m.split !== undefined) {
          if (!x.kome_split(...text(m.split))) throw new Error('kome_split');
          result = JSON.parse(new TextDecoder().decode(out()));
        } else {
          // A sentence without anything to say has no sound.
          result = x.kome_speak(...text(m.speak), m.speed) ? out() : new ArrayBuffer(0);
        }
        self.postMessage({ id: m.id, result }, result instanceof ArrayBuffer ? [result] : []);
      } catch (e) { self.postMessage({ id: m.id, error: String(e?.message || e) }); }
    };
  }

  function loadWebKome() {
    if (webKomeEngine) return webKomeEngine;
    const waiting = new Map();
    let worker = null, count = 0;
    const engine = webKomeEngine = {
      ask: (message, transfer = []) => new Promise((resolve, reject) => {
        const id = ++count;
        waiting.set(id, { resolve, reject });
        worker.postMessage({ ...message, id }, transfer);
      }),
    };
    engine.ready = (async () => {
      const files = await Promise.all(['/kome-tts.wasm', '/kome/voice.lzma', '/kome/mame-yomi.lzma', '/kome/words.lzma'].map(async (path) => {
        const r = await fetch(path);
        if (!r.ok) throw new Error(`HTTP ${r.status}`);
        return r.arrayBuffer();
      }));
      const url = scriptUrl(webKomeWorkerMain);
      worker = new Worker(url);
      worker.onmessage = ({ data }) => {
        const w = waiting.get(data.id);
        waiting.delete(data.id);
        if (data.error) w?.reject(new Error(data.error)); else w?.resolve(data.result);
      };
      worker.onerror = (e) => {
        waiting.forEach(w => w.reject(new Error(e.message || 'worker_error')));
        waiting.clear();
      };
      try { await engine.ask({ wasm: files[0], data: files.slice(1) }, files); } finally { URL.revokeObjectURL(url); }
    })();
    engine.close = () => { worker?.terminate(); if (webKomeEngine === engine) webKomeEngine = null; };
    engine.ready.catch(() => {
      engine.close();
      if (!webKomeFailed) { webKomeFailed = true; syncVoiceCards(); }
    });
    return engine;
  }

  // Browsers only let sound start from a tap, so call this inside one.
  function unlockWebSpeech(voice, lang) {
    if (bridge() || !usesKome(voice, lang)) return;
    try {
      webKomeCtx ||= new (window.AudioContext || window.webkitAudioContext)();
      if (webKomeCtx.state !== 'running') webKomeCtx.resume().catch(() => {});
    } catch (_) { webKomeFailed = true; return; }
    loadWebKome().ready.catch(() => {});
  }

  async function speakWebKome(text, rate, run) {
    const live = () => run === webSpeechRun;
    const engine = loadWebKome();
    await engine.ready;
    if (!live()) return;
    const ctx = webKomeCtx;
    if (ctx && ctx.state !== 'running') {
      await Promise.race([ctx.resume().catch(() => {}), new Promise(r => setTimeout(r, 500))]);
    }
    // Without a tap there is no sound; speaking everything later would only surprise.
    if (!ctx || ctx.state !== 'running') return;
    let last = null;
    // After a crash the next text starts a new engine.
    const ask = (message) => engine.ask(message).catch((e) => { engine.close(); throw e; });
    for (const sentence of await ask({ split: text })) {
      if (!live()) return;
      const pcm = new Int16Array(await ask({ speak: sentence, speed: rate }));
      if (!live()) return;
      if (!pcm.length) continue;
      const buffer = ctx.createBuffer(1, pcm.length, 24000);
      const samples = buffer.getChannelData(0);
      for (let i = 0; i < pcm.length; i++) samples[i] = pcm[i] / 32768;
      const source = ctx.createBufferSource();
      source.buffer = buffer;
      source.connect(ctx.destination);
      const at = Math.max(ctx.currentTime + 0.03, webKomeNext);
      webKomeNext = at + buffer.duration + 0.2;
      webKomeSources.add(source);
      last = new Promise((resolve) => { source.onended = () => { webKomeSources.delete(source); resolve(); }; });
      source.start(at);
    }
    await last;
  }

  function speakWebSystem(text, opts) {
    if (!systemSpeech()) return Promise.resolve();
    return new Promise((resolve) => {
      const utterance = buildWebUtterance(text, opts);
      utterance.onend = utterance.onerror = resolve;
      window.speechSynthesis.speak(utterance);
    });
  }

  const webSpeechOffered = () => usesKome() || systemSpeech();

  // Speaks after what is already queued. Resolves when the sound has ended or was cancelled.
  function webSpeak(text, opts = {}) {
    const lang = opts.language || speechLanguage();
    if (!usesKome(opts.voice ?? voicePrefs.voice, lang)) return speakWebSystem(text, opts);
    const run = webSpeechRun;
    const rate = Math.min(4, Math.max(0.5, Number(opts.rate ?? voicePrefs.rate) || 1));
    const spoken = webSpeechTail.then(async () => {
      if (run !== webSpeechRun) return;
      try {
        if (webKomeFailed) throw new Error('kome_unavailable');
        await speakWebKome(text, rate, run);
      } catch (_) {
        if (run === webSpeechRun) await speakWebSystem(text, { ...opts, voice: SYSTEM_VOICE });
      }
    });
    webSpeechTail = spoken;
    return spoken;
  }

  function cancelWebSpeech() {
    webSpeechRun++;
    webSpeechTail = Promise.resolve();
    webKomeNext = 0;
    webKomeSources.forEach((s) => { try { s.stop(); } catch (_) {} });
    try { window.speechSynthesis?.cancel(); } catch (_) {}
  }

  // Automatic reading may start long after the page was opened, so the first tap prepares it.
  document.addEventListener('click', () => { if (autoTtsEnabled) unlockWebSpeech(); }, { capture: true });
