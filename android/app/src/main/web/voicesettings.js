  /* Settings card for speech input and output. The choices belong to this client: the phone's app or this browser. */

  // Rows of the phone's tinyasr models for a language. changed() runs whenever a model may have come or gone.
  function voiceModelList(box, language, alive, changed) {
    let timer = null;
    const mb = (b) => `${(Number(b || 0) / 1048576).toFixed(1)} MB`;
    const refresh = async () => {
      clearTimeout(timer);
      const data = await api('/ui/voice/models').catch(() => null);
      if (!alive() || !data) return;
      const lang = language().toLowerCase().split('-')[0];
      const busy = (p) => p.state === 'downloading' || p.state === 'extracting';
      const packs = (data.packs || []).filter(p => p.id === 'tinylid' || p.installed || busy(p)
        || (Array.isArray(p.languages) && p.languages.some(l => l.toLowerCase().startsWith(lang))));
      box.replaceChildren(...packs.map((p) => {
        const row = document.createElement('div');
        row.style.cssText = 'display:flex;align-items:center;justify-content:space-between;gap:8px';
        const size = p.installed ? `${tr('voice_model_installed')} · ${mb(p.size_bytes)}` : mb(p.approx_size_bytes);
        const percent = p.total_bytes > 0 ? Math.min(99, Math.round((p.bytes_downloaded / p.total_bytes) * 100)) : 0;
        const label = p.state === 'downloading' ? `${percent}%` : p.state === 'extracting' ? tr('voice_model_extracting')
          : tr(p.installed ? 'voice_model_delete' : 'voice_model_download');
        row.innerHTML = `<div style="min-width:0;flex:1"><div>${esc(p.label)}</div><div class="muted" style="font-size:11px">${esc(size)}</div></div>
          <button type="button" class="btn outline" style="padding:4px 8px;font-size:11px;flex-shrink:0" ${busy(p) ? 'disabled' : ''}>${esc(label)}</button>`;
        row.querySelector('button').onclick = async (ev) => {
          ev.currentTarget.disabled = true;
          await api(`/ui/voice/models/${p.installed ? 'delete' : 'download'}`, { method: 'POST', body: JSON.stringify({ pack_id: p.id }) }).catch(() => {});
          await changed();
          refresh();
        };
        return row;
      }));
      if (packs.some(busy)) timer = setTimeout(async () => { if (alive()) { await changed(); refresh(); } }, 900);
    };
    return refresh;
  }

  const speechSample = (lang) => lang.startsWith('ja') ? '音声会話の準備ができました。' : 'Voice chat is ready.';

  function voiceSettingsCardHtml() {
    return `
      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">${esc(tr('voice_card_sec'))}</div>
            <div class="card-title">${esc(tr('voice_card_title'))}</div>
          </div>
          <span class="pill info">${esc(tr(bridge() ? 'voice_card_phone' : 'voice_card_browser'))}</span>
        </div>
        <div data-voice-card></div>
      </div>`;
  }

  let voiceCardPhone = null; // { language, caps, voices, at } as last read from the phone
  const voiceCardSlots = () => [...document.querySelectorAll('[data-voice-card]')];

  async function readVoiceCardPhone() {
    const language = speechLanguage();
    const [caps, voices] = await Promise.all([
      speechTool('stt_status', { language }).catch(() => null),
      speechTool('tts_voices', { language }).catch(() => null),
    ]);
    if (language === speechLanguage()) voiceCardPhone = { language, caps, voices: voices?.voices || [], at: Date.now() };
  }

  function voiceCardStt() {
    if (!bridge()) {
      const tiny = webAsrOffered(), browser = !!getWebSpeechRecog();
      if (!tiny && !browser) return { hint: tr(window.isSecureContext === false ? 'voice_needs_https' : 'voice_browser_unsupported') };
      const useTiny = tiny && (voicePrefs.web_engine !== 'browser' || !browser);
      return {
        engines: [...(tiny ? [['', tr('web_asr_tiny')]] : []), ...(browser ? [['browser', tr('web_asr_browser')]] : [])],
        engine: useTiny ? '' : 'browser',
        hint: tr(!useTiny ? 'web_asr_browser_hint' : webAsrReady() ? 'web_asr_local' : 'web_asr_first'),
        browserModel: tiny && (webAsrReady() ? 'delete' : useTiny ? 'download' : ''),
      };
    }
    const caps = voiceCardPhone?.caps;
    if (!caps) return { hint: voiceCardPhone ? tr('voice_failed') : tr('loading') };
    if (!caps.microphone_granted) return { hint: tr('voice_missing'), allowMic: true };
    const local = voicePrefs.on_device;
    if (caps.tinyasr_ready) return { hint: tr('voice_engine_tinyasr') };
    if (local && !caps.on_device_available) return { hint: tr('voice_unavailable') };
    return { hint: tr(local ? 'voice_engine_android' : 'voice_net') };
  }

  function drawVoiceCard(slot) {
    const lang = speechLanguage(), phone = !!bridge(), stt = voiceCardStt();
    const voices = (phone
      ? (voiceCardPhone?.voices || []).filter(v => v.installed && (!voicePrefs.on_device || !v.network_required))
      : getBrowserVoices().map(v => ({ name: v.name, label: `${v.name} (${v.lang})` })));
    const option = (value, label, chosen) => `<option value="${esc(value)}" ${chosen ? 'selected' : ''}>${esc(label)}</option>`;
    const choices = voiceChoices(voices, lang);
    const chosenVoice = choices.some(([value]) => value === voicePrefs.voice) ? voicePrefs.voice : '';
    const noPitch = usesKome(chosenVoice, lang);
    const slider = (key, max, off = false) => `<label class="grow" style="font-size:12px${off ? ';opacity:.5' : ''}">${esc(tr(`voice_${key}`))} <output>${esc(voicePrefs[key])}</output>
      <input type="range" data-voice="${key}" min="0.5" max="${max}" step="0.1" value="${esc(voicePrefs[key])}" style="width:100%" ${off ? 'disabled' : ''}></label>`;
    const heading = (key) => `<div style="font-size:13px;font-weight:700;margin-top:4px">${esc(tr(key))}</div>`;
    slot.innerHTML = `<div style="display:flex;flex-direction:column;gap:10px">
      <label style="font-size:12px">${esc(tr('voice_lang'))}
        <select class="field" data-voice="language" style="margin-top:4px">${VOICE_LANG_OPTIONS.map(o => option(o.id, o.label, o.id === lang)).join('')}</select></label>
      ${heading('voice_card_stt')}
      ${stt.engines ? `<label style="font-size:12px">${esc(tr('web_asr_engine'))}
        <select class="field" data-voice="engine" style="margin-top:4px">${stt.engines.map(([id, label]) => option(id, label, id === stt.engine)).join('')}</select></label>` : ''}
      ${phone ? `<label style="font-size:12.5px"><input type="checkbox" data-voice="local" ${voicePrefs.on_device ? 'checked' : ''}> ${esc(tr('voice_local'))}</label>` : ''}
      <div class="muted" data-voice="hint" role="status" style="font-size:12px">${esc(stt.hint)}</div>
      ${stt.allowMic ? `<button type="button" class="btn cyan full" data-voice="allow">${esc(tr('voice_allow'))}</button>` : ''}
      ${stt.browserModel ? `<button type="button" class="btn outline full" data-voice="browserModel">${esc(tr(stt.browserModel === 'delete' ? 'web_asr_delete' : 'web_asr_get'))}</button>` : ''}
      ${phone ? `<div style="font-size:12px;color:var(--ink-secondary)">${esc(tr('voice_models_title'))}</div>
        <div data-voice="models" style="display:flex;flex-direction:column;gap:6px;font-size:12px"></div>` : ''}
      ${heading('voice_card_tts')}
      <label style="font-size:12.5px"><input type="checkbox" data-voice="auto" ${autoTtsEnabled ? 'checked' : ''}> ${esc(tr('voice_auto'))}</label>
      <label style="font-size:12px">${esc(tr('voice_name'))}
        <select class="field" data-voice="voice" style="margin-top:4px">${choices.map(([value, label]) => option(value, label, value === chosenVoice)).join('')}</select></label>
      <div class="btn-row">${slider('rate', 4)}${slider('pitch', 2, noPitch)}</div>
      ${noPitch ? `<div class="muted" style="font-size:12px">${esc(tr('voice_no_pitch'))}</div>` : ''}
      <button type="button" class="btn outline full" data-voice="test">🔊 ${esc(tr('voice_test'))}</button>
    </div>`;

    const get = (name) => slot.querySelector(`[data-voice="${name}"]`);
    const on = (name, event, run) => { const el = get(name); if (el) el[event] = () => run(el); };
    on('language', 'onchange', (el) => { saveVoicePrefs({ language: el.value, voice: '' }); syncVoiceCards(true); });
    on('engine', 'onchange', (el) => { saveVoicePrefs({ web_engine: el.value }); syncVoiceCards(); });
    on('local', 'onchange', (el) => { saveVoicePrefs({ on_device: el.checked }); syncVoiceCards(); });
    on('auto', 'onchange', () => { $('btnAutoTts').click(); syncVoiceCards(); });
    on('voice', 'onchange', (el) => { saveVoicePrefs({ voice: el.value }); el.blur(); syncVoiceCards(); });
    for (const key of ['rate', 'pitch']) {
      on(key, 'oninput', (el) => { el.parentNode.querySelector('output').textContent = el.value; });
      on(key, 'onchange', (el) => { saveVoicePrefs({ [key]: Number(el.value) || 1 }); el.blur(); });
    }
    on('allow', 'onclick', () => bridge()?.requestMicrophonePermission?.());
    on('browserModel', 'onclick', async (el) => {
      if (stt.browserModel === 'delete') {
        el.disabled = true;
        await deleteWebAsrModel().catch(() => {});
        syncVoiceCards();
        return;
      }
      // The download card lives in the chat.
      switchTab('agent');
      showWebAsrCard();
    });
    on('test', 'onclick', async () => {
      const text = speechSample(lang);
      if (!phone) {
        unlockWebSpeech();
        cancelWebSpeech();
        webSpeak(text);
        return;
      }
      await speechTool('tts_speak', { text, language: lang, voice: phoneVoice(), rate: voicePrefs.rate,
        pitch: voicePrefs.pitch, on_device: voicePrefs.on_device }).catch((e) => { if (get('hint')) get('hint').textContent = speechError(e); });
    });
    if (phone) {
      voiceModelList(get('models'), speechLanguage, () => !!get('models')?.isConnected, async () => {
        await readVoiceCardPhone();
        if (get('hint')) get('hint').textContent = voiceCardStt().hint;
      })();
    }
  }

  function syncVoiceCards(reload = false) {
    voiceCardSlots().forEach(drawVoiceCard);
    if (bridge() && (reload || voiceCardPhone?.language !== speechLanguage())) {
      readVoiceCardPhone().then(() => voiceCardSlots().forEach(drawVoiceCard));
    }
  }

  function bindVoiceCard(wrap) {
    const slot = wrap.querySelector('[data-voice-card]');
    if (!slot) return;
    drawVoiceCard(slot);
    if (bridge()) {
      // The chat redraws often, so a recent answer is used again.
      if (voiceCardPhone?.language === speechLanguage() && Date.now() - voiceCardPhone.at < 5000) return;
      readVoiceCardPhone().then(() => { if (slot.isConnected) drawVoiceCard(slot); });
    } else window.speechSynthesis?.addEventListener?.('voiceschanged', () => { if (slot.isConnected) drawVoiceCard(slot); }, { once: true });
  }

