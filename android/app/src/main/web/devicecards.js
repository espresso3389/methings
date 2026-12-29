
  /* Requests from the device, shown as cards in the chat (never as native dialogs) */
  let voiceCardSig = '';
  let voiceCardAnswered = '';
  let batteryHintAnswered = false;

  const micIco = '<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 1a3 3 0 0 0-3 3v8a3 3 0 0 0 6 0V4a3 3 0 0 0-3-3z"/><path d="M19 10v2a7 7 0 0 1-14 0v-2"/><line x1="12" y1="19" x2="12" y2="23"/></svg>';

  function voiceCardHtml(req) {
    if (req.phase !== 'consent') {
      const state = req.state === 'speaking' ? 'voice_speaking'
        : ['thinking', 'waiting'].includes(req.state) ? 'voice_thinking' : 'voice_listening';
      return `<div class="device-card-head">
          <span class="device-card-ico live">${micIco}</span>
          <div class="device-card-title">${esc(tr(state))}${req.wake_phrase && state === 'voice_listening' ? ` ${esc(req.wake_phrase)}` : ''}</div>
          <button type="button" class="btn outline" id="voiceCardStop">${esc(tr('stop'))}</button>
        </div>
        <div class="device-card-text" id="voiceCardPartial" aria-live="polite"></div>`;
    }
    const purpose = req.mode === 'voice_chat' ? tr('voice_ask_chat', { cli: req.cli }) : tr('voice_ask_text');
    const actions = bridge()
      ? `<button type="button" class="btn outline grow" id="voiceCardDeny">${esc(tr('voice_ask_deny'))}</button>
         <button type="button" class="btn primary grow" id="voiceCardAllow">${esc(tr('voice_ask_allow'))}</button>`
      : `<span class="muted grow">${esc(tr('voice_wait'))}</span>
         <button type="button" class="btn outline" id="voiceCardStop">${esc(tr('cancel'))}</button>`;
    return `<div class="device-card-head">
        <span class="device-card-ico">${micIco}</span>
        <div class="device-card-title">${esc(tr('voice_ask_title'))}</div>
      </div>
      <div class="device-card-text">${esc(purpose)}</div>
      <div class="device-card-chips">
        <span class="${req.on_device ? 'safe' : 'warn'}">${esc(tr(req.on_device ? 'voice_ask_local' : 'voice_net'))}</span>
        <span>${esc(req.language)}</span>
        <span>${esc(tr('voice_ask_limit', { seconds: req.seconds }))}</span>
      </div>
      <div class="btn-row device-card-actions">${actions}</div>
      <div class="device-card-timer" style="animation-duration:${Math.max(0, Number(req.expires_in_ms) || 0)}ms"></div>`;
  }

  function answerVoiceCard(id, allow) {
    voiceCardAnswered = id;
    bridge()?.answerVoiceConsent(id, allow);
    $('voiceCard')?.querySelectorAll('button').forEach(b => { b.disabled = true; });
    setTimeout(pollOnce, 120);
  }

  function syncVoiceCard(st) {
    const req = st?.status?.voice_request;
    const card = $('voiceCard');
    if (!card) return;
    if (!req || (req.phase === 'consent' && req.id === voiceCardAnswered && bridge())) {
      card.hidden = true;
      voiceCardSig = '';
      return;
    }
    // Other pages and full-screen apps cover the chat, so the card floats above them.
    const covered = activeTab !== 'agent' || $('appOverlay')?.style.display === 'block';
    card.classList.toggle('floating', covered);
    const home = covered ? document.body : $('deviceCards');
    if (card.parentNode !== home) home.appendChild(card);
    // Rebuild only when something other than the live text or the clock changes, so taps are not lost.
    const sig = JSON.stringify([currentLang(), !!bridge(), { ...req, partial: '', expires_in_ms: 0 }]);
    if (sig !== voiceCardSig) {
      voiceCardSig = sig;
      card.innerHTML = voiceCardHtml(req);
      if ($('voiceCardAllow')) $('voiceCardAllow').onclick = () => answerVoiceCard(req.id, true);
      if ($('voiceCardDeny')) $('voiceCardDeny').onclick = () => answerVoiceCard(req.id, false);
      if ($('voiceCardStop')) $('voiceCardStop').onclick = async () => {
        $('voiceCardStop').disabled = true;
        await api('/ui/voice/stop', { method: 'POST' }).catch(() => {});
        pollOnce();
      };
    }
    if ($('voiceCardPartial')) $('voiceCardPartial').textContent = req.partial || '';
    card.hidden = false;
  }

  function syncBatteryCard(st) {
    const card = $('batteryCard');
    if (!card) return;
    const wanted = !!st?.battery_hint && !!bridge()?.answerBatteryHint && !batteryHintAnswered;
    if (wanted && card.hidden) {
      card.innerHTML = `<div class="device-card-title">${esc(tr('battery_hint_title'))}</div>
        <div class="device-card-text">${esc(tr('battery_hint_text'))}</div>
        <div class="btn-row device-card-actions">
          <button type="button" class="btn outline grow" id="batteryHintNo">${esc(tr('battery_hint_no'))}</button>
          <button type="button" class="btn primary grow" id="batteryHintYes">${esc(tr('battery_hint_yes'))}</button>
        </div>`;
      const answer = (yes) => {
        batteryHintAnswered = true;
        card.hidden = true;
        bridge().answerBatteryHint(yes);
      };
      $('batteryHintNo').onclick = () => answer(false);
      $('batteryHintYes').onclick = () => answer(true);
    }
    card.hidden = !wanted;
  }

  function syncDeviceCards(st) {
    syncVoiceCard(st);
    syncBatteryCard(st);
  }
