  /* Voice Mode: Browser STT + Auto-TTS */
  let autoTtsEnabled = false;
  let lastSpokenEntryId = null;
  let voiceRecog = null;
  let voiceListening = false;
  try { autoTtsEnabled = localStorage.getItem('methings_auto_tts') === '1'; } catch (_) {}
  function syncAutoTtsBtn() {
    $('btnAutoTts')?.classList.toggle('tts-on', autoTtsEnabled);
  }
  syncAutoTtsBtn();
  function speakReplyText(rawText) {
    const clean = String(rawText || '')
      .replace(/```[\s\S]*?```/g, ' ')
      .replace(/\[\[MEDIA_ATTACHMENT:[\s\S]*?\]\]/g, ' ')
      .replace(/\[\[SETTINGS_CARD:[\s\S]*?\]\]/g, ' ')
      .replace(/[#*_`>|~]/g, ' ')
      .replace(/\s+/g, ' ')
      .trim()
      .slice(0, 600);
    if (!clean) return;
    if (window.speechSynthesis) {
      try {
        window.speechSynthesis.cancel();
        const u = new SpeechSynthesisUtterance(clean);
        u.lang = currentLang() === 'ja' ? 'ja-JP' : 'en-US';
        window.speechSynthesis.speak(u);
        return;
      } catch (_) {}
    }
    api('/tool', { method: 'POST', body: JSON.stringify({ name: 'tts_speak', arguments: { text: clean } }) }).catch(() => {});
  }
  $('btnAutoTts')?.addEventListener('click', () => {
    autoTtsEnabled = !autoTtsEnabled;
    try { localStorage.setItem('methings_auto_tts', autoTtsEnabled ? '1' : '0'); } catch (_) {}
    syncAutoTtsBtn();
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
  window.__onNativeVoiceResult = function (text, err) {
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
    const langTag = currentLang() === 'ja' ? 'ja-JP' : 'en-US';
    // Inside Android app WebView: use native RecognizerIntent!
    if (bridge()?.startVoiceInput) {
      voiceListening = true;
      $('btnVoiceMic')?.classList.add('voice-active');
      showVoiceBanner(currentLang() === 'ja' ? '🎤 Android 音声認識を起動中...' : '🎤 Opening Android voice input...', true);
      try {
        nativeVoiceSession = draftId;
        bridge().startVoiceInput(langTag);
      } catch (e) {
        voiceListening = false;
        $('btnVoiceMic')?.classList.remove('voice-active');
        showVoiceBanner(`🎤 ${e?.message || 'Voice input failed'}`, false, 3500);
      }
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
