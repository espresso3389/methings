  /* Unified Voice Chat, STT & TTS (Web Browser + Android Native) */
  const VOICE_PREFS_KEY = 'methings_voice_prefs';
  const defaultVoicePrefs = () => ({
    language: '',
    on_device: true,
    voice: '',
    rate: 1.0,
    pitch: 1.0,
    duration: 3,
    wake_phrase: '',
    web_engine: '', // remote browsers: '' = tinyasr when possible, or 'browser'
  });
  let voicePrefs = defaultVoicePrefs();
  try {
    const saved = JSON.parse(localStorage.getItem(VOICE_PREFS_KEY) || '{}');
    if (saved && typeof saved === 'object') voicePrefs = { ...voicePrefs, ...saved };
  } catch (_) {}
  function saveVoicePrefs(patch) {
    voicePrefs = { ...voicePrefs, ...patch };
    try { localStorage.setItem(VOICE_PREFS_KEY, JSON.stringify(voicePrefs)); } catch (_) {}
  }

  async function speechTool(name, args = {}) {
    const result = await api('/tool', { method: 'POST', body: JSON.stringify({ name, arguments: args }) });
    const data = JSON.parse(result.text);
    if (!result.ok) throw new Error(data.error || 'voice_error');
    return data;
  }

  function speechError(error) {
    const code = String(error?.message || '').split(': ').pop();
    const key = {
      microphone_permission_required: 'voice_missing',
      on_device_unavailable: 'voice_unavailable',
      foreground_required: 'voice_remote',
      agent_unavailable: 'agent_unavailable',
      session_changed: 'session_changed',
    }[code];
    return key ? tr(key) : `${tr('voice_failed')} (${code})`;
  }

  const speechLanguage = () => {
    if (voicePrefs.language) return voicePrefs.language;
    const navLang = String(navigator?.language || '').toLowerCase();
    if (navLang.startsWith('ja') || currentLang() === 'ja') return 'ja-JP';
    return 'en-US';
  };
  const VOICE_LANG_OPTIONS = [
    { id: 'ja-JP', label: '日本語 (ja-JP)' },
    { id: 'en-US', label: 'English (en-US)' },
  ];
  const getWebSpeechRecog = () => window.SpeechRecognition || window.webkitSpeechRecognition || null;

  let autoTtsEnabled = false;
  let spokenEntry = null;
  let speechQueue = Promise.resolve();
  let speechGeneration = 0;
  let voiceRecog = null;
  let voiceListening = false;
  let webVoiceChatActive = false;
  let webVoicePhase = 'idle'; // 'idle' | 'listening' | 'thinking' | 'speaking'
  let webVoiceSession = '';
  let pendingWebUtterances = 0;
  let webResumeTimer = null;
  let nativeVoiceSession = '';
  let voiceBannerHideTimer = null;

  try { autoTtsEnabled = localStorage.getItem('methings_auto_tts') === '1'; } catch (_) {}
  function syncAutoTtsBtn() {
    $('btnAutoTts')?.classList.toggle('tts-on', autoTtsEnabled || webVoiceChatActive);
  }
  syncAutoTtsBtn();

  function getBrowserVoices() {
    if (!window.speechSynthesis || typeof window.speechSynthesis.getVoices !== 'function') return [];
    const list = window.speechSynthesis.getVoices() || [];
    const langPrefix = speechLanguage().slice(0, 2).toLowerCase();
    const matching = list.filter(v => String(v.lang || '').toLowerCase().startsWith(langPrefix));
    return matching.length ? matching : list;
  }

  function buildWebUtterance(text, opts = {}) {
    const Utter = window.SpeechSynthesisUtterance;
    const u = new Utter(text);
    u.lang = speechLanguage();
    const rate = Number(opts.rate ?? voicePrefs.rate);
    const pitch = Number(opts.pitch ?? voicePrefs.pitch);
    if (Number.isFinite(rate) && rate >= 0.5 && rate <= 4.0) u.rate = rate;
    if (Number.isFinite(pitch) && pitch >= 0.5 && pitch <= 2.0) u.pitch = pitch;
    const wantedName = opts.voice ?? voicePrefs.voice;
    if (wantedName) {
      const found = (window.speechSynthesis?.getVoices?.() || []).find(v => v.name === wantedName);
      if (found) u.voice = found;
    }
    return u;
  }

  function showVoiceBanner(msg, mode = 'listening', autoHideMs = 0) {
    const b = $('voiceBanner');
    const t = $('voiceBannerText');
    const dot = $('voiceBannerDot');
    const stopBtn = $('btnVoiceStop');
    const intrBtn = $('btnVoiceInterrupt');
    if (!b || !t) return;
    if (voiceBannerHideTimer) { clearTimeout(voiceBannerHideTimer); voiceBannerHideTimer = null; }
    // Back-compat: allow boolean second arg (true -> 'listening', false -> 'info')
    const kind = mode === true ? 'listening' : mode === false ? 'info' : mode;
    t.textContent = msg;
    b.classList.remove('info', 'thinking', 'speaking');
    if (kind === 'info' || kind === 'thinking' || kind === 'speaking') b.classList.add(kind);
    b.classList.add('visible');
    if (dot) dot.style.display = (kind === 'info') ? 'none' : '';
    if (stopBtn) stopBtn.style.display = (kind === 'info') ? 'none' : '';
    if (intrBtn) intrBtn.style.display = (kind === 'speaking' && webVoiceChatActive) ? '' : 'none';
    if (autoHideMs > 0) {
      voiceBannerHideTimer = setTimeout(() => b.classList.remove('visible'), autoHideMs);
    }
  }

  function hideVoiceBanner() {
    if (voiceBannerHideTimer) { clearTimeout(voiceBannerHideTimer); voiceBannerHideTimer = null; }
    $('voiceBanner')?.classList.remove('visible', 'info', 'thinking', 'speaking');
  }

  function syncVoiceUi(st) {
    const nativeLive = !!(st && st.status && st.status.voice_chat_active);
    const live = nativeLive || webVoiceChatActive;
    const btn = $('btnVoiceChat');
    if (btn) {
      btn.disabled = false;
      btn.classList.toggle('live', live);
      btn.title = live ? tr('voice_end') : tr('voice_chat');
    }
    if ($('btnVoiceMic')) $('btnVoiceMic').disabled = live;
    syncAutoTtsBtn();
    // Sessions requested by an agent show their state in the voice card instead.
    if (nativeLive && !st.status.voice_request) {
      const nState = st.status.voice_chat_state || 'listening';
      const nPartial = (st.status.voice_chat_partial || '').trim();
      if (nState === 'speaking') showVoiceBanner(`🔊 ${tr('voice_speaking')}`, 'speaking');
      else if (nState === 'thinking' || nState === 'waiting') showVoiceBanner(`⏳ ${tr('voice_thinking')}`, 'thinking');
      else showVoiceBanner(`🎙 ${nPartial || tr('voice_listening')}`, 'listening');
    } else if (voiceListening && st?.status?.voice_chat_mode === 'stt_listen') {
      const partial = (st.status.voice_chat_partial || '').trim();
      if (partial) showVoiceBanner(`🎤 ${partial}`, 'listening');
    } else if (!webVoiceChatActive && !voiceListening && $('voiceBanner')?.classList.contains('visible') && !$('voiceBanner')?.classList.contains('info')) {
      hideVoiceBanner();
    }
    if (webVoiceChatActive) {
      if (webVoiceSession && draftId && webVoiceSession !== draftId) {
        stopWebVoiceChat();
        return;
      }
      const running = !!(st && st.status && st.status.running);
      if (webVoicePhase === 'thinking' && !running && pendingWebUtterances === 0) {
        scheduleWebListenResume(450);
      }
    }
  }

  function scheduleWebListenResume(delayMs = 400) {
    if (webResumeTimer) clearTimeout(webResumeTimer);
    webResumeTimer = setTimeout(() => {
      webResumeTimer = null;
      if (!webVoiceChatActive) return;
      if (uiState?.status?.running || pendingWebUtterances > 0) return;
      listenWebTurn();
    }, delayMs);
  }

  function stopWebVoiceChat(silent = false) {
    webVoiceChatActive = false;
    webVoicePhase = 'idle';
    pendingWebUtterances = 0;
    if (webResumeTimer) { clearTimeout(webResumeTimer); webResumeTimer = null; }
    if (voiceRecog) {
      const r = voiceRecog;
      voiceRecog = null;
      try { r.abort ? r.abort() : r.stop(); } catch (_) {}
    }
    voiceListening = false;
    $('btnVoiceMic')?.classList.remove('voice-active');
    if (window.speechSynthesis) {
      try { window.speechSynthesis.cancel(); } catch (_) {}
    }
    if (!silent) hideVoiceBanner();
    syncVoiceUi(uiState);
  }

  function interruptWebSpeech() {
    if (!webVoiceChatActive) return;
    pendingWebUtterances = 0;
    if (window.speechSynthesis) {
      try { window.speechSynthesis.cancel(); } catch (_) {}
    }
    if (!uiState?.status?.running) {
      listenWebTurn();
    } else {
      webVoicePhase = 'thinking';
      showVoiceBanner(`⏳ ${tr('voice_thinking')}`, 'thinking');
    }
  }

  function listenWebTurn() {
    if (!webVoiceChatActive) return;
    const SR = webSpeechRecognizer();
    if (!SR) {
      stopWebVoiceChat(true);
      showVoiceBanner(`🎤 ${tr('voice_browser_unsupported')}`, 'info', 4500);
      return;
    }
    if (voiceRecog) {
      try { voiceRecog.abort ? voiceRecog.abort() : voiceRecog.stop(); } catch (_) {}
      voiceRecog = null;
    }
    const recog = new SR();
    voiceRecog = recog;
    recog.lang = speechLanguage();
    recog.interimResults = true;
    recog.continuous = false;
    const turnSession = draftId;
    let finalTranscript = '';
    let hadError = false;

    recog.onstart = () => {
      if (!webVoiceChatActive || voiceRecog !== recog) return;
      voiceListening = true;
      webVoicePhase = 'listening';
      showVoiceBanner(`🎙 ${tr('voice_listening')}`, 'listening');
    };
    recog.onresult = (ev) => {
      if (!webVoiceChatActive || voiceRecog !== recog) return;
      let interim = '';
      for (let i = ev.resultIndex; i < ev.results.length; i++) {
        const txt = ev.results[i][0]?.transcript || '';
        if (ev.results[i].isFinal) finalTranscript += txt;
        else interim += txt;
      }
      const preview = (finalTranscript + interim).trim();
      if (preview) showVoiceBanner(`🎙 ${preview}`, 'listening');
    };
    recog.onerror = (ev) => {
      if (voiceRecog !== recog) return;
      voiceListening = false;
      const code = ev?.error || 'error';
      if (code === 'aborted') return;
      if (code === 'no-speech') {
        if (webVoiceChatActive) scheduleWebListenResume(350);
        return;
      }
      hadError = true;
      const msg = (code === 'not-allowed' || code === 'service-not-allowed')
        ? (currentLang() === 'ja' ? 'マイク権限が拒否されています（ブラウザ設定で許可してください）' : 'Microphone permission denied.')
        : `${tr('voice_failed')} (${code})`;
      stopWebVoiceChat(true);
      showVoiceBanner(`🎤 ${msg}`, 'info', 4500);
    };
    recog.onend = () => {
      if (voiceRecog !== recog) return;
      voiceRecog = null;
      voiceListening = false;
      if (!webVoiceChatActive || hadError) return;
      const spoken = finalTranscript.trim();
      if (spoken && turnSession === draftId) {
        webVoicePhase = 'thinking';
        showVoiceBanner(`⏳ ${tr('voice_thinking')}`, 'thinking');
        chatInput.value = spoken;
        chatInput.dispatchEvent(new Event('input'));
        sendPrompt();
      } else if (webVoicePhase === 'listening') {
        scheduleWebListenResume(350);
      }
    };
    try {
      recog.start();
    } catch (e) {
      stopWebVoiceChat(true);
      showVoiceBanner(`🎤 ${e?.message || tr('voice_failed')}`, 'info', 4000);
    }
  }

  function startWebVoiceChat() {
    const SR = webSpeechRecognizer();
    if (!SR) {
      showVoiceBanner(`🎤 ${tr('voice_browser_unsupported')}`, 'info', 4500);
      return;
    }
    stopWebVoiceChat(true);
    // Unlock browser TTS inside user gesture so subsequent streaming replies play without autoplay blocks
    if (window.speechSynthesis) {
      try { window.speechSynthesis.cancel(); } catch (_) {}
    }
    webVoiceSession = draftId;
    webVoiceChatActive = true;
    webVoicePhase = 'listening';
    // Skip speaking historical entries before this session starts
    const entries = uiState?.entries || [];
    const lastAssistant = entries.findLast?.(e => e.role === 'ASSISTANT');
    spokenEntry = lastAssistant ? { id: lastAssistant.id, offset: (lastAssistant.text || '').length } : null;
    syncVoiceUi(uiState);
    listenWebTurn();
  }

  async function dictate(options) {
    if (voiceListening) return;
    nativeVoiceSession = draftId;
    voiceListening = true;
    $('btnVoiceMic')?.classList.add('voice-active');
    showVoiceBanner(`🎤 ${tr('voice_listening')}`, 'listening');
    try {
      const result = await speechTool('stt_listen', { ...options, chat_id: nativeVoiceSession, ui_initiated: true });
      onDictation(result.text, '');
    } catch (err) { onDictation('', speechError(err)); }
  }

  function startBrowserDictationOnce() {
    const SR = webSpeechRecognizer();
    if (!SR) {
      showVoiceBanner(`🎤 ${tr('voice_browser_unsupported')}`, 'info', 4500);
      return;
    }
    if (voiceRecog && (voiceListening || (voiceRecog instanceof TinyAsrRecognition && voiceRecog.phase !== 'ended'))) {
      try { voiceRecog.stop(); } catch (_) {}
      return;
    }
    voiceRecog = new SR();
    voiceRecog.lang = speechLanguage();
    voiceRecog.interimResults = true;
    voiceRecog.continuous = false;
    const voiceSession = draftId;
    let finalTranscript = '';
    voiceRecog.onstart = () => {
      voiceListening = true;
      $('btnVoiceMic')?.classList.add('voice-active');
      showVoiceBanner(`🎤 ${tr('voice_listening')}`, 'listening');
    };
    voiceRecog.onresult = (ev) => {
      let interim = '';
      for (let i = ev.resultIndex; i < ev.results.length; i++) {
        const t = ev.results[i][0]?.transcript || '';
        if (ev.results[i].isFinal) finalTranscript += t;
        else interim += t;
      }
      // Only the final text goes to the composer: partial text is rewritten many times.
      const preview = (finalTranscript + interim).trim();
      if (voiceListening && preview) showVoiceBanner(`🎤 ${preview}`, 'listening');
    };
    voiceRecog.onerror = (ev) => {
      voiceListening = false;
      $('btnVoiceMic')?.classList.remove('voice-active');
      const code = ev?.error || 'error';
      const msg = code === 'not-allowed'
        ? (currentLang() === 'ja' ? '🎤 マイク権限が拒否されています（ブラウザ設定で許可してください）' : '🎤 Microphone permission denied.')
        : code === 'no-speech'
        ? (currentLang() === 'ja' ? '🎤 音声が検出されませんでした' : '🎤 No speech detected.')
        : `🎤 Voice error: ${code}`;
      showVoiceBanner(msg, 'info', 4000);
    };
    voiceRecog.onend = () => {
      voiceListening = false;
      $('btnVoiceMic')?.classList.remove('voice-active');
      const spoken = finalTranscript.trim();
      if (spoken) {
        hideVoiceBanner();
        if (voiceSession !== draftId) return;
        chatInput.value = (chatInput.value ? chatInput.value + ' ' : '') + spoken;
        chatInput.dispatchEvent(new Event('input'));
        chatInput.style.height = Math.min(chatInput.scrollHeight, 120) + 'px';
        if (autoTtsEnabled) sendPrompt();
      } else if ($('voiceBanner')?.classList.contains('visible') && !$('voiceBanner')?.classList.contains('info')) {
        hideVoiceBanner();
      }
    };
    try {
      voiceRecog.start();
    } catch (e) {
      showVoiceBanner(`🎤 ${e?.message || tr('voice_failed')}`, 'info', 3500);
    }
  }

  /* Voice Chat Button: 1-tap stop when active, sleek modal when idle */
  $('btnVoiceChat').onclick = async () => {
    if (webVoiceChatActive) {
      stopWebVoiceChat();
      return;
    }
    if (uiState?.status?.voice_chat_active) {
      await api('/ui/voice/stop', { method: 'POST' }).catch(() => {});
      hideVoiceBanner();
      pollOnce();
      return;
    }
    const sid = draftId;
    const useWebVoice = !bridge() && (!!getWebSpeechRecog() || webAsrOffered());
    const curLang = speechLanguage();
    const langOptionsHtml = VOICE_LANG_OPTIONS.map(o => `<option value="${o.id}" ${curLang === o.id ? 'selected' : ''}>${esc(o.label)}</option>`).join('');

    if (useWebVoice) {
      const hasSR = true;
      openModal(`
        <h3>🎙 ${esc(tr('voice_chat'))}</h3>
        <p class="muted" style="font-size:12.5px;line-height:1.5">${esc(tr('voice_web_info'))}</p>
        <label style="font-size:12px;color:var(--ink-secondary)">${esc(tr('voice_lang'))}
          <select id="speechLang" class="field" style="margin-top:4px">${langOptionsHtml}</select>
        </label>
        <label style="font-size:12px;color:var(--ink-secondary)">${esc(tr('web_asr_engine'))}
          <select id="speechEngine" class="field" style="margin-top:4px"></select>
        </label>
        <div style="display:flex;align-items:center;gap:8px;font-size:11.5px">
          <span id="speechEngineHint" class="muted grow" role="status"></span>
          <button class="btn outline" id="speechModelDelete" style="padding:4px 8px;font-size:11px" type="button">${esc(tr('voice_model_delete'))}</button>
        </div>
        <details class="voice-details">
          <summary>⚙ ${esc(tr('voice_settings'))}</summary>
          <div style="display:flex;flex-direction:column;gap:8px">
            <div style="display:flex;gap:6px;align-items:end">
              <label class="grow">${esc(tr('voice_name'))}<select id="speechVoice" class="field"></select></label>
              <button class="btn outline" id="speechTest" style="padding:7px 10px;font-size:12px;flex-shrink:0" type="button">🔊 ${esc(tr('voice_test'))}</button>
            </div>
            <div class="btn-row">
              <label class="grow">${esc(tr('voice_rate'))}
                <input class="field" type="number" id="speech-rate" min="0.5" max="4" step="0.1" value="${esc(voicePrefs.rate)}"></label>
              <label class="grow">${esc(tr('voice_pitch'))}
                <input class="field" type="number" id="speech-pitch" min="0.5" max="2" step="0.1" value="${esc(voicePrefs.pitch)}"></label>
            </div>
          </div>
        </details>
        <div class="btn-row">
          <button class="btn outline" id="speechClose">${esc(tr('close'))}</button>
          <button class="btn outline" id="speechOnce" ${hasSR ? '' : 'disabled'}>${esc(tr('voice_once'))}</button>
          <button class="btn primary grow" id="speechStart" ${hasSR ? '' : 'disabled'}>${esc(tr('voice_start'))}</button>
        </div>
      `);
      const langSel = $('speechLang');
      const select = $('speechVoice');
      const fillWebVoices = () => {
        if (!select || !select.isConnected) return;
        const voices = getBrowserVoices();
        select.replaceChildren(new Option(tr('voice_default'), ''));
        voices.forEach(v => select.add(new Option(`${v.name} (${v.lang})`, v.name)));
        if (voicePrefs.voice && voices.some(v => v.name === voicePrefs.voice)) {
          select.value = voicePrefs.voice;
        }
      };
      const engineSel = $('speechEngine');
      const syncEngine = () => {
        engineSel.replaceChildren();
        if (webAsrOffered()) engineSel.add(new Option(tr('web_asr_tiny'), ''));
        if (getWebSpeechRecog()) engineSel.add(new Option(tr('web_asr_browser'), 'browser'));
        engineSel.value = webAsrOffered() && voicePrefs.web_engine !== 'browser' ? '' : 'browser';
        if (engineSel.selectedIndex < 0) engineSel.selectedIndex = 0;
        const tiny = webAsrOffered() && engineSel.value === '';
        $('speechEngineHint').textContent = tr(!tiny ? 'web_asr_browser_hint' : webAsrReady() ? 'web_asr_local' : 'web_asr_first');
        $('speechModelDelete').style.display = webAsrReady() ? '' : 'none';
      };
      engineSel.onchange = () => { saveVoicePrefs({ web_engine: engineSel.value }); syncEngine(); };
      $('speechModelDelete').onclick = () => deleteWebAsrModel().catch(() => {}).finally(() => { if (engineSel.isConnected) syncEngine(); });
      syncEngine();
      langSel.onchange = () => {
        saveVoicePrefs({ language: langSel.value, voice: '' });
        syncEngine();
        fillWebVoices();
      };
      fillWebVoices();
      if (window.speechSynthesis && typeof window.speechSynthesis.addEventListener === 'function') {
        const onVoices = () => fillWebVoices();
        window.speechSynthesis.addEventListener('voiceschanged', onVoices, { once: true });
      }
      const readPrefs = () => ({
        language: langSel.value,
        voice: select.value,
        rate: Number($('speech-rate').value) || 1.0,
        pitch: Number($('speech-pitch').value) || 1.0,
      });
      $('speechClose').onclick = closeModal;
      $('speechTest').onclick = () => {
        if (!window.speechSynthesis || !window.SpeechSynthesisUtterance) return;
        const p = readPrefs();
        saveVoicePrefs(p);
        const sample = p.language.startsWith('ja') ? '音声会話の準備ができました。' : 'Voice chat is ready.';
        try {
          window.speechSynthesis.cancel();
          window.speechSynthesis.speak(buildWebUtterance(sample, p));
        } catch (_) {}
      };
      $('speechOnce').onclick = () => {
        saveVoicePrefs(readPrefs());
        closeModal();
        withWebSpeech(startBrowserDictationOnce);
      };
      $('speechStart').onclick = () => {
        saveVoicePrefs(readPrefs());
        closeModal();
        withWebSpeech(startWebVoiceChat);
      };
      return;
    }

    /* Android Native WebView Voice Chat Modal */
    openModal(`
      <h3>🎙 ${esc(tr('voice_chat'))}</h3>
      <p class="muted" style="font-size:12.5px;line-height:1.5">${esc(tr('voice_info'))}</p>
      <label style="font-size:12px;color:var(--ink-secondary)">${esc(tr('voice_lang'))}
        <select id="speechLang" class="field" style="margin-top:4px">${langOptionsHtml}</select>
      </label>
      <div id="speechStatus" role="status" class="muted">${esc(tr('loading'))}</div>
      <details class="voice-details">
        <summary>⚙ ${esc(tr('voice_settings'))}</summary>
        <div style="display:flex;flex-direction:column;gap:8px">
          <label><input id="speechLocal" type="checkbox" ${voicePrefs.on_device ? 'checked' : ''}> ${esc(tr('voice_local'))}</label>
          <div id="speechHint" class="muted" role="status" style="font-size:11.5px"></div>
          <label>${esc(tr('voice_name'))}<select id="speechVoice" class="field"></select></label>
          <div class="btn-row">
            ${['rate', 'pitch'].map(k => `<label class="grow">${esc(tr('voice_' + k))}
              <input class="field" type="number" id="speech-${k}" min="0.5" max="${k === 'rate' ? 4 : 2}" step="0.1" value="${esc(voicePrefs[k])}"></label>`).join('')}
            <label class="grow">${esc(tr('voice_duration'))}<input class="field" type="number" id="speechMinutes" min="1" max="10" value="${esc(voicePrefs.duration)}"></label>
          </div>
          <input id="speechPhrase" class="field" value="${esc(voicePrefs.wake_phrase)}" placeholder="${esc(tr('voice_phrase'))}">
          <div style="margin-top:4px;padding-top:8px;border-top:1px solid var(--border)">
            <div style="font-size:12px;color:var(--ink-secondary);margin-bottom:6px">${esc(tr('voice_models_title'))}</div>
            <div id="tinyAsrModels" style="display:flex;flex-direction:column;gap:6px;font-size:12px"></div>
          </div>
        </div>
      </details>
      <div class="btn-row">
        <button class="btn outline" id="speechClose">${esc(tr('close'))}</button>
        <button class="btn outline" id="speechOnce" disabled>${esc(tr('voice_once'))}</button>
        <button class="btn primary grow" id="speechStart" disabled>${esc(tr('voice_start'))}</button>
      </div>`);
    const langSel = $('speechLang');
    const local = $('speechLocal'), select = $('speechVoice'), start = $('speechStart');
    const once = $('speechOnce'), status = $('speechStatus');
    const modelsBox = $('tinyAsrModels');
    const current = () => status.isConnected && $('modalWrap').classList.contains('open') && sid === draftId;
    let modelPollTimer = null;
    const clearModelPoll = () => { if (modelPollTimer) { clearTimeout(modelPollTimer); modelPollTimer = null; } };
    $('speechClose').onclick = () => { clearModelPoll(); closeModal(); };
    try {
      let caps = await speechTool('stt_status', { language: speechLanguage() });
      if (!current()) return;
      if (!caps.foreground) { status.textContent = tr('voice_remote'); return; }
      if (!caps.microphone_granted) {
        status.textContent = tr('voice_missing');
        if (bridge()?.requestMicrophonePermission) {
          start.disabled = false;
          start.textContent = tr('voice_allow');
          start.onclick = () => { closeModal(); bridge().requestMicrophonePermission(); };
        }
        return;
      }
      let voices = (await speechTool('tts_voices', { language: speechLanguage() }).catch(() => ({ voices: [] }))).voices || [];
      if (!current()) return;
      const update = () => {
        const available = local.checked ? caps.on_device_available : (caps.system_available || caps.tinyasr_ready);
        $('speechHint').textContent = !local.checked
          ? tr('voice_net')
          : (caps.tinyasr_ready ? tr('voice_engine_tinyasr') : '');
        status.textContent = available ? '' : tr('voice_unavailable');
        once.disabled = start.disabled = !available;
        select.replaceChildren(new Option(tr('voice_default'), ''));
        voices.filter(v => v.installed && (!local.checked || !v.network_required))
          .forEach(v => select.add(new Option(v.name, v.name)));
        if (voicePrefs.voice && [...select.options].some(o => o.value === voicePrefs.voice)) {
          select.value = voicePrefs.voice;
        }
      };
      const fmtMb = (b) => `${(Number(b || 0) / (1024 * 1024)).toFixed(1)} MB`;
      const refreshModels = async () => {
        if (!current() || !modelsBox) { clearModelPoll(); return; }
        const data = await api('/ui/voice/models').catch(() => null);
        if (!current() || !data) return;
        const langBase = (langSel.value || speechLanguage()).toLowerCase().split('-')[0];
        const packs = (data.packs || []).filter(p =>
          p.id === 'tinylid' || p.installed || p.state === 'downloading' || p.state === 'extracting' ||
          (Array.isArray(p.languages) && p.languages.some(l => l.toLowerCase().startsWith(langBase)))
        );
        modelsBox.replaceChildren();
        let anyActive = false;
        for (const p of packs) {
          const row = document.createElement('div');
          row.style.cssText = 'display:flex;align-items:center;justify-content:space-between;gap:8px';
          const info = document.createElement('div');
          info.style.cssText = 'min-width:0;flex:1';
          const sizeLabel = p.installed ? `${tr('voice_model_installed')} · ${fmtMb(p.size_bytes)}` : fmtMb(p.approx_size_bytes);
          info.innerHTML = `<div>${esc(p.label)}</div><div class="muted" style="font-size:11px">${esc(sizeLabel)}</div>`;
          row.appendChild(info);
          const btn = document.createElement('button');
          btn.type = 'button';
          btn.className = 'btn outline';
          btn.style.cssText = 'padding:4px 8px;font-size:11px;flex-shrink:0';
          if (p.state === 'downloading') {
            anyActive = true;
            const pct = p.total_bytes > 0 ? Math.min(99, Math.round((p.bytes_downloaded / p.total_bytes) * 100)) : 0;
            btn.textContent = `${pct}%`;
            btn.disabled = true;
          } else if (p.state === 'extracting') {
            anyActive = true;
            btn.textContent = tr('voice_model_extracting');
            btn.disabled = true;
          } else if (p.installed) {
            btn.textContent = tr('voice_model_delete');
            btn.onclick = async () => {
              btn.disabled = true;
              await api('/ui/voice/models/delete', { method: 'POST', body: JSON.stringify({ pack_id: p.id }) }).catch(() => {});
              caps = await speechTool('stt_status', { language: langSel.value || speechLanguage() }).catch(() => caps);
              if (current()) { update(); refreshModels(); }
            };
          } else {
            btn.textContent = tr('voice_model_download');
            btn.onclick = async () => {
              btn.disabled = true;
              await api('/ui/voice/models/download', { method: 'POST', body: JSON.stringify({ pack_id: p.id }) }).catch(() => {});
              refreshModels();
            };
          }
          row.appendChild(btn);
          modelsBox.appendChild(row);
        }
        clearModelPoll();
        if (anyActive) {
          modelPollTimer = setTimeout(async () => {
            caps = await speechTool('stt_status', { language: langSel.value || speechLanguage() }).catch(() => caps);
            if (current()) { update(); refreshModels(); }
          }, 900);
        }
      };
      langSel.onchange = async () => {
        saveVoicePrefs({ language: langSel.value, voice: '' });
        caps = await speechTool('stt_status', { language: speechLanguage() }).catch(() => caps);
        voices = (await speechTool('tts_voices', { language: speechLanguage() }).catch(() => ({ voices: [] }))).voices || [];
        if (current()) { update(); refreshModels(); }
      };
      local.onchange = update;
      update();
      refreshModels();
      const options = () => {
        const opts = {
          language: langSel.value || speechLanguage(),
          on_device: local.checked,
          voice: select.value,
          rate: Number($('speech-rate').value) || 1.0,
          pitch: Number($('speech-pitch').value) || 1.0,
          wake_phrase: $('speechPhrase').value.trim(),
        };
        saveVoicePrefs({ ...opts, duration: Number($('speechMinutes').value) || 3 });
        return opts;
      };
      once.onclick = () => {
        if (!current()) return closeModal();
        const args = options();
        closeModal();
        dictate(args);
      };
      start.onclick = async () => {
        if (!current()) return closeModal();
        start.disabled = once.disabled = local.disabled = true;
        status.textContent = tr('voice_listening');
        try {
          await speechTool('voice_chat', { ...options(), chat_id: sid, action: 'start', duration_sec: Number($('speechMinutes').value) * 60, ui_initiated: true });
          if (current()) closeModal();
          pollOnce();
        } catch (err) {
          status.textContent = speechError(err);
          start.disabled = once.disabled = local.disabled = false;
        }
      };
    } catch (err) { status.textContent = speechError(err); }
  };

  function streamAutoSpeech(entries, initial) {
    const last = entries.at(-1);
    const shouldSpeak = (autoTtsEnabled || webVoiceChatActive) && !initial && !uiState.status.voice_chat_active;
    const assistant = entries.findLast(e => e.role === 'ASSISTANT');
    if (!assistant) { spokenEntry = null; return; }
    const clean = (assistant.text || '')
      .replace(/```[\s\S]*?(?:```|$)|\[\[(?:MEDIA_ATTACHMENT|SETTINGS_CARD):[\s\S]*?(?:\]\]|$)/g, ' ')
      .replace(/[#*_`>|~]/g, ' ').slice(0, 600);
    if (!shouldSpeak) {
      spokenEntry = { id: assistant.id, offset: clean.length };
      return;
    }
    if (spokenEntry?.id !== assistant.id) spokenEntry = { id: assistant.id, offset: 0 };
    const final = last !== assistant || !uiState.status.running || clean.length >= 600;
    let end = clean.length;
    if (!final) {
      const breaks = [...clean.matchAll(/[。！？!?\n]|\.(?=\s)/g)];
      end = (breaks.at(-1)?.index ?? -1) + 1;
    }
    if (end <= spokenEntry.offset) return;
    const chunk = clean.slice(spokenEntry.offset, end).trim();
    spokenEntry.offset = end;
    if (!chunk) return;

    if (!bridge() && window.speechSynthesis && window.SpeechSynthesisUtterance) {
      const utterance = buildWebUtterance(chunk);
      if (webVoiceChatActive) {
        pendingWebUtterances++;
        webVoicePhase = 'speaking';
        showVoiceBanner(`🔊 ${tr('voice_speaking')}`, 'speaking');
        const onDone = () => {
          pendingWebUtterances = Math.max(0, pendingWebUtterances - 1);
          if (webVoiceChatActive && pendingWebUtterances === 0 && !uiState?.status?.running) {
            scheduleWebListenResume(400);
          }
        };
        utterance.onend = onDone;
        utterance.onerror = onDone;
      }
      window.speechSynthesis.speak(utterance);
      return;
    }
    const generation = speechGeneration;
    speechQueue = speechQueue.then(() => {
      if (generation !== speechGeneration || !autoTtsEnabled || uiState.status.voice_chat_active) return;
      return speechTool('tts_speak', {
        text: chunk,
        language: speechLanguage(),
        voice: voicePrefs.voice || undefined,
        rate: voicePrefs.rate,
        pitch: voicePrefs.pitch,
        enqueue: true,
      });
    }).catch(err => showVoiceBanner(speechError(err), 'info', 4000));
  }

  $('btnAutoTts')?.addEventListener('click', () => {
    speechGeneration++;
    autoTtsEnabled = !autoTtsEnabled;
    try { localStorage.setItem('methings_auto_tts', autoTtsEnabled ? '1' : '0'); } catch (_) {}
    syncAutoTtsBtn();
    if (!autoTtsEnabled && !uiState?.status?.voice_chat_active && bridge()) speechTool('tts_stop').catch(() => {});
    if (!autoTtsEnabled && !webVoiceChatActive && window.speechSynthesis) {
      try { window.speechSynthesis.cancel(); } catch (_) {}
    }
  });

  $('btnVoiceInterrupt')?.addEventListener('click', () => {
    interruptWebSpeech();
  });

  $('btnVoiceStop')?.addEventListener('click', () => {
    if (webVoiceChatActive) {
      stopWebVoiceChat();
      return;
    }
    if (uiState?.status?.voice_chat_active || voiceListening) {
      api('/ui/voice/stop', { method: 'POST' }).catch(() => {});
    }
    if (voiceRecog) { try { voiceRecog.stop(); } catch (_) {} }
    hideVoiceBanner();
  });

  function onDictation(text, err) {
    voiceListening = false;
    $('btnVoiceMic')?.classList.remove('voice-active');
    if (nativeVoiceSession !== draftId) { hideVoiceBanner(); return; }
    if (err) {
      showVoiceBanner(`🎤 ${err}`, 'info', 3500);
      return;
    }
    hideVoiceBanner();
    const spoken = String(text || '').trim();
    if (!spoken) return;
    chatInput.value = (chatInput.value ? chatInput.value + ' ' : '') + spoken;
    chatInput.dispatchEvent(new Event('input'));
    chatInput.style.height = Math.min(chatInput.scrollHeight, 120) + 'px';
    if (autoTtsEnabled) sendPrompt();
    else chatInput.focus();
  }

  $('btnVoiceMic')?.addEventListener('click', () => {
    const langTag = speechLanguage();
    if (bridge()) {
      if (!uiState?.permissions?.microphone && bridge().requestMicrophonePermission) {
        bridge().requestMicrophonePermission();
        return;
      }
      dictate({ language: langTag, on_device: voicePrefs.on_device });
      return;
    }
    withWebSpeech(startBrowserDictationOnce);
  });
