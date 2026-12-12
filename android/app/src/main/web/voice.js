  /* Native phone speech and browser dictation */
  async function speechTool(name, args = {}) {
    const result = await api('/tool', { method: 'POST', body: JSON.stringify({ name, arguments: args }) });
    const data = JSON.parse(result.text);
    if (!result.ok) throw new Error(data.error || 'voice_error');
    return data;
  }

  function speechError(error) {
    const code = String(error?.message || '').split(': ').pop();
    const key = {
      microphone_permission_required: 'voice_missing', on_device_unavailable: 'voice_unavailable',
      foreground_required: 'voice_remote', agent_unavailable: 'agent_unavailable', session_changed: 'session_changed',
    }[code];
    return key ? tr(key) : `${tr('voice_failed')} (${code})`;
  }

  const speechLanguage = () => currentLang() === 'ja' ? 'ja-JP' : 'en-US';
  async function dictate(options) {
    if (voiceListening) return;
    nativeVoiceSession = draftId;
    voiceListening = true;
    $('btnVoiceMic').classList.add('voice-active');
    showVoiceBanner(tr('voice_wait'), false);
    try {
      const result = await speechTool('stt_listen', { ...options, chat_id: nativeVoiceSession });
      onDictation(result.text, '');
    } catch (err) { onDictation('', speechError(err)); }
  }

  $('btnVoiceChat').onclick = async () => {
    const sid = draftId;
    openModal(`
      <h3>${esc(tr('voice_chat'))}</h3>
      <p class="muted">${esc(tr('voice_info'))}</p>
      <label><input id="speechLocal" type="checkbox" checked> ${esc(tr('voice_local'))}</label>
      <div id="speechHint" class="muted" role="status"></div>
      <label>${esc(tr('voice_name'))}<select id="speechVoice" class="field"></select></label>
      <div class="btn-row">
        ${['rate','pitch'].map(k => `<label class="grow">${esc(tr('voice_' + k))}
          <input class="field" type="number" id="speech-${k}" min="0.5" max="2" step="0.1" value="1"></label>`).join('')}
        <label class="grow">${esc(tr('voice_duration'))}<input class="field" type="number" id="speechMinutes" min="1" max="10" value="3"></label>
      </div>
      <input id="speechPhrase" class="field" placeholder="${esc(tr('voice_phrase'))}">
      <div id="speechStatus" role="status" class="muted">${esc(tr('loading'))}</div>
      <div class="btn-row">
        <button class="btn outline grow" id="speechClose">${esc(tr('close'))}</button>
        <button class="btn outline grow" id="speechOnce" disabled>${esc(tr('voice_once'))}</button>
        <button class="btn primary grow" id="speechStart" disabled>${esc(tr('voice_start'))}</button>
      </div>`);
    const local = $('speechLocal'), select = $('speechVoice'), start = $('speechStart');
    const once = $('speechOnce'), status = $('speechStatus');
    const current = () => status.isConnected && $('modalWrap').classList.contains('open') && sid === draftId;
    $('speechClose').onclick = closeModal;
    try {
      const caps = await speechTool('stt_status');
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
      const { voices } = await speechTool('tts_voices', { language: speechLanguage() }).catch(() => ({ voices: [] }));
      if (!current()) return;
      const update = () => {
        const available = local.checked ? caps.on_device_available : caps.system_available;
        $('speechHint').textContent = local.checked ? '' : tr('voice_net');
        status.textContent = available ? '' : tr('voice_unavailable');
        once.disabled = start.disabled = !available;
        select.replaceChildren(new Option(tr('voice_default'), ''));
        voices.filter(v => v.installed && (!local.checked || !v.network_required))
          .forEach(v => select.add(new Option(v.name, v.name)));
      };
      local.onchange = update;
      update();
      const options = () => ({
        language: speechLanguage(), on_device: local.checked, voice: select.value,
        rate: Number($('speech-rate').value), pitch: Number($('speech-pitch').value),
        wake_phrase: $('speechPhrase').value.trim(),
      });
      once.onclick = () => {
        if (!current()) return closeModal();
        const args = options();
        closeModal();
        dictate(args);
      };
      start.onclick = async () => {
        if (!current()) return closeModal();
        start.disabled = once.disabled = local.disabled = true;
        status.textContent = tr('voice_wait');
        try {
          await speechTool('voice_chat', { ...options(), chat_id: sid, action: 'start', duration_sec: Number($('speechMinutes').value) * 60 });
          if (current()) closeModal();
          pollOnce();
        } catch (err) {
          status.textContent = speechError(err);
          start.disabled = once.disabled = local.disabled = false;
        }
      };
    } catch (err) { status.textContent = speechError(err); }
  };

  let autoTtsEnabled = false;
  let spokenEntry = null;
  let speechQueue = Promise.resolve();
  let speechGeneration = 0;
  let voiceRecog = null;
  let voiceListening = false;
  try { autoTtsEnabled = localStorage.getItem('methings_auto_tts') === '1'; } catch (_) {}
  function syncAutoTtsBtn() {
    $('btnAutoTts')?.classList.toggle('tts-on', autoTtsEnabled);
  }
  syncAutoTtsBtn();
  function streamAutoSpeech(entries, initial) {
    const last = entries.at(-1);
    const enabled = autoTtsEnabled && !initial && !uiState.status.voice_chat_active;
    const assistant = entries.findLast(e => e.role === 'ASSISTANT');
    if (!assistant) { spokenEntry = null; return; }
    const clean = (assistant.text || '')
      .replace(/```[\s\S]*?(?:```|$)|\[\[(?:MEDIA_ATTACHMENT|SETTINGS_CARD):[\s\S]*?(?:\]\]|$)/g, ' ')
      .replace(/[#*_`>|~]/g, ' ').slice(0, 600);
    if (!enabled) {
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
    if (!bridge() && window.speechSynthesis) {
      const utterance = new SpeechSynthesisUtterance(chunk);
      utterance.lang = speechLanguage();
      window.speechSynthesis.speak(utterance);
      return;
    }
    const generation = speechGeneration;
    speechQueue = speechQueue.then(() => {
      if (generation !== speechGeneration || !autoTtsEnabled || uiState.status.voice_chat_active) return;
      return speechTool('tts_speak', { text: chunk, language: speechLanguage(), enqueue: true });
    }).catch(err => showVoiceBanner(speechError(err), false, 4000));
  }
  $('btnAutoTts')?.addEventListener('click', () => {
    speechGeneration++;
    autoTtsEnabled = !autoTtsEnabled;
    try { localStorage.setItem('methings_auto_tts', autoTtsEnabled ? '1' : '0'); } catch (_) {}
    syncAutoTtsBtn();
    if (!autoTtsEnabled && !uiState?.status?.voice_chat_active && bridge()) speechTool('tts_stop').catch(() => {});
    if (!autoTtsEnabled && window.speechSynthesis) {
      try { window.speechSynthesis.cancel(); } catch (_) {}
    }
  });
  let voiceBannerHideTimer = null;
  function showVoiceBanner(msg, isListening = false, autoHideMs = 0) {
    const b = $('voiceBanner');
    const t = $('voiceBannerText');
    const s = $('btnVoiceStop');
    if (!b || !t) return;
    if (voiceBannerHideTimer) { clearTimeout(voiceBannerHideTimer); voiceBannerHideTimer = null; }
    t.textContent = msg;
    b.classList.toggle('info', !isListening);
    b.classList.add('visible');
    if (s) s.style.display = isListening ? '' : 'none';
    if (autoHideMs > 0) {
      voiceBannerHideTimer = setTimeout(() => b.classList.remove('visible'), autoHideMs);
    }
  }
  function hideVoiceBanner() {
    $('voiceBanner')?.classList.remove('visible');
  }
  $('btnVoiceStop')?.addEventListener('click', () => {
    if (voiceRecog) { try { voiceRecog.stop(); } catch (_) {} }
    hideVoiceBanner();
  });

  let nativeVoiceSession = '';
  function onDictation(text, err) {
    voiceListening = false;
    $('btnVoiceMic')?.classList.remove('voice-active');
    if (nativeVoiceSession !== draftId) { hideVoiceBanner(); return; }
    if (err) {
      showVoiceBanner(`🎤 ${err}`, false, 3500);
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
  };

  $('btnVoiceMic')?.addEventListener('click', () => {
    const langTag = speechLanguage();
    if (bridge()) {
      if (!uiState?.permissions?.microphone && bridge().requestMicrophonePermission) {
        bridge().requestMicrophonePermission();
        return;
      }
      dictate({ language: langTag, on_device: true });
      return;
    }
    const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
    if (!SR) {
      showVoiceBanner(currentLang() === 'ja'
        ? '🎤 このブラウザでは音声認識を利用できません（Chrome 推奨）'
        : '🎤 Speech recognition is not supported in this browser (use Chrome).', false, 4500);
      return;
    }
    if (voiceListening && voiceRecog) {
      try { voiceRecog.stop(); } catch (_) {}
      return;
    }
    voiceRecog = new SR();
    voiceRecog.lang = langTag;
    voiceRecog.interimResults = true;
    voiceRecog.continuous = false;
    const voiceSession = draftId;
    const baseText = chatInput.value ? chatInput.value + ' ' : '';
    let finalTranscript = '';
    voiceRecog.onstart = () => {
      voiceListening = true;
      $('btnVoiceMic')?.classList.add('voice-active');
      showVoiceBanner(currentLang() === 'ja'
        ? '🎤 聞いています… 話し終わると入力されます'
        : '🎤 Listening… Speak now (tap Stop to finish)', true);
    };
    voiceRecog.onresult = (ev) => {
      let interim = '';
      for (let i = ev.resultIndex; i < ev.results.length; i++) {
        const t = ev.results[i][0]?.transcript || '';
        if (ev.results[i].isFinal) finalTranscript += t;
        else interim += t;
      }
      if (voiceSession !== draftId) return;
      chatInput.value = (baseText + finalTranscript + interim).trimStart();
      chatInput.dispatchEvent(new Event('input'));
      chatInput.style.height = Math.min(chatInput.scrollHeight, 120) + 'px';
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
      showVoiceBanner(msg, false, 4000);
    };
    voiceRecog.onend = () => {
      voiceListening = false;
      $('btnVoiceMic')?.classList.remove('voice-active');
      if (finalTranscript.trim()) {
        hideVoiceBanner();
        if (autoTtsEnabled && voiceSession === draftId) sendPrompt();
      } else if ($('voiceBanner')?.classList.contains('visible') && !$('voiceBanner')?.classList.contains('info')) {
        hideVoiceBanner();
      }
    };
    try {
      voiceRecog.start();
    } catch (e) {
      showVoiceBanner(`🎤 ${e?.message || 'Could not start voice input'}`, false, 3500);
    }
  });
