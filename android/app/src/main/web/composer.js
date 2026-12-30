  /* Composer, 2-Step @Mention Picker (Keyboard + Recent Extended Mentions), Summon Chips & Attachments */
  const RECENT_SUMMONS_KEY = 'methings.recent_summons.v1';
  var pendingSummons = []; // [{ handle, peerId, sessionId, sessionTitle, writeMode: 'readonly'|'append' }]
  let mentionPopupStep = 'devices'; // 'devices' | 'sessions'
  let mentionSelectedDevice = null; // { handle, peerId, name, isLocal }
  let mentionFocusIdx = 0;
  let mentionFlatItems = []; // [{ kind: 'recent'|'device'|'cli'|'session', ... }]

  const SVG_PHONE = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><rect x="5" y="2" width="14" height="20" rx="2"/><line x1="12" y1="18" x2="12.01" y2="18"/></svg>`;
  const SVG_ALL = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="2"/><path d="M16.24 7.76a6 6 0 0 1 0 8.49m-8.48-.01a6 6 0 0 1 0-8.49m11.31-2.82a10 10 0 0 1 0 14.14m-14.14 0a10 10 0 0 1 0-14.14"/></svg>`;
  const SVG_CHAT = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z"/></svg>`;
  const SVG_CLOCK = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="9"/><polyline points="12 7 12 12 15 14"/></svg>`;
  const SVG_CHEV_R = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polyline points="9 18 15 12 9 6"/></svg>`;
  const SVG_CHEV_L = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polyline points="15 18 9 12 15 6"/></svg>`;

  function loadRecentSummons() {
    try {
      const raw = localStorage.getItem(RECENT_SUMMONS_KEY);
      const arr = raw ? JSON.parse(raw) : [];
      return Array.isArray(arr) ? arr.filter((x) => x && x.handle && x.sessionId).slice(0, 8) : [];
    } catch (_) { return []; }
  }
  function saveRecentSummon(item) {
    if (!item || !item.handle || !item.sessionId) return;
    const clean = {
      handle: String(item.handle).replace(/^@+/, '').trim(),
      peerId: item.peerId || '',
      sessionId: String(item.sessionId).trim(),
      sessionTitle: String(item.sessionTitle || '').trim(),
      writeMode: item.writeMode === 'append' ? 'append' : 'readonly',
      usedAt: Date.now(),
    };
    const key = `${clean.handle.toLowerCase()}#${clean.sessionId}`;
    const list = loadRecentSummons().filter((x) => `${x.handle.toLowerCase()}#${x.sessionId}` !== key);
    list.unshift(clean);
    try { localStorage.setItem(RECENT_SUMMONS_KEY, JSON.stringify(list.slice(0, 8))); } catch (_) {}
  }

  function resolveSessionTitleByRef(handle, sessionId) {
    const cleanH = String(handle || '').replace(/^@+/, '').toLowerCase();
    const localH = String(uiState?.peers?.local_handle || '').toLowerCase();
    if (localH && cleanH === localH) {
      const hit = (cachedLocalSessions || []).find((s) => s.id === sessionId);
      if (hit) return { peerId: '', sessionTitle: hit.title === 'New Chat' ? tr('new_chat_title') : (hit.title || sessionId) };
    }
    const peers = Array.isArray(uiState?.peers?.peers) ? uiState.peers.peers : [];
    const peer = peers.find((p) => (p.handle || p.id || '').toLowerCase() === cleanH);
    if (peer) {
      const list = remotePeerSessionsCache?.[peer.id]?.sessions || [];
      const hit = list.find((s) => s.id === sessionId);
      return { peerId: peer.id, sessionTitle: hit ? (hit.title === 'New Chat' ? tr('new_chat_title') : (hit.title || sessionId)) : '' };
    }
    const rec = loadRecentSummons().find((r) => r.handle.toLowerCase() === cleanH && r.sessionId === sessionId);
    if (rec) return { peerId: rec.peerId || '', sessionTitle: rec.sessionTitle || '' };
    return { peerId: '', sessionTitle: '' };
  }

  function addPendingSummon(item) {
    if (!item || !item.handle) return;
    const cleanHandle = String(item.handle).replace(/^@+/, '').trim();
    const sid = String(item.sessionId || '').trim();
    const resolved = (!item.sessionTitle && sid) ? resolveSessionTitleByRef(cleanHandle, sid) : null;
    const next = {
      handle: cleanHandle,
      peerId: item.peerId || resolved?.peerId || '',
      sessionId: sid,
      sessionTitle: (item.sessionTitle || resolved?.sessionTitle || '').trim(),
      writeMode: item.writeMode === 'append' ? 'append' : 'readonly',
    };
    const key = `${next.handle.toLowerCase()}#${next.sessionId}`;
    const idx = pendingSummons.findIndex((x) => `${x.handle.toLowerCase()}#${x.sessionId}` === key);
    if (idx >= 0) pendingSummons[idx] = next;
    else pendingSummons.push(next);
    renderSummonChips();
    syncComposerHasDraft();
  }

  function clearPendingSummons() {
    pendingSummons = [];
    renderSummonChips();
    syncComposerHasDraft();
  }

  function renderSummonChips() {
    const bar = $('summonChipsBar');
    if (!bar) return;
    if (!pendingSummons.length) {
      bar.classList.remove('visible');
      bar.innerHTML = '';
      return;
    }
    bar.innerHTML = pendingSummons.map((s, i) => {
      const lbl = s.sessionTitle ? `@${s.handle} · ${s.sessionTitle}` : (s.sessionId ? `@${s.handle}#${s.sessionId}` : `@${s.handle}`);
      const isApp = s.writeMode === 'append';
      const modeBtn = s.sessionId
        ? `<button type="button" class="summon-mode-btn ${isApp ? 'append' : ''}" data-summon-mode="${i}" title="${esc(tr('summon_mode_title'))}">${esc(tr(isApp ? 'summon_mode_append' : 'summon_mode_readonly'))}</button>`
        : '';
      return `
        <span class="summon-chip" data-summon-idx="${i}">
          ${SVG_PHONE}
          <span class="summon-chip-lbl" title="${esc(lbl)}">${esc(lbl)}</span>
          ${modeBtn}
          <button type="button" class="summon-chip-x" data-summon-del="${i}" aria-label="Remove">✕</button>
        </span>
      `;
    }).join('');
    bar.classList.add('visible');
    bar.querySelectorAll('[data-summon-mode]').forEach((b) => {
      b.onclick = (ev) => {
        ev.stopPropagation();
        const idx = Number(b.dataset.summonMode);
        if (pendingSummons[idx]) {
          pendingSummons[idx].writeMode = pendingSummons[idx].writeMode === 'append' ? 'readonly' : 'append';
          renderSummonChips();
        }
      };
    });
    bar.querySelectorAll('[data-summon-del]').forEach((b) => {
      b.onclick = (ev) => {
        ev.stopPropagation();
        const idx = Number(b.dataset.summonDel);
        if (idx >= 0 && idx < pendingSummons.length) {
          pendingSummons.splice(idx, 1);
          renderSummonChips();
          syncComposerHasDraft();
        }
      };
    });
  }

  function getMentions() {
    const list = [];
    const peers = Array.isArray(uiState?.peers?.peers) ? uiState.peers.peers : [];
    const onlinePeers = peers.filter((p) => p.online === true);
    if (peers.length > 0) {
      const targetPeers = onlinePeers.length > 0 ? onlinePeers : peers;
      list.push({
        kind: 'all',
        handle: '@all',
        rawHandle: 'all',
        peers: targetPeers,
        desc: onlinePeers.length > 0
          ? tr('mention_all_online', { n: onlinePeers.length })
          : tr('mention_all_paired', { n: peers.length }),
        icon: null,
        badge: null,
      });
    }
    const localHandle = (uiState?.peers?.local_handle || '').trim();
    const localName = (uiState?.status?.device_name || uiState?.peers?.local_device_name || tr('mention_self_label')).trim();
    if (localHandle) {
      list.push({
        kind: 'device',
        handle: '@' + localHandle,
        rawHandle: localHandle,
        peerId: '',
        name: localName,
        isLocal: true,
        desc: `${tr('mention_self_label')} · ${localName}`,
        icon: null,
        badge: 'me',
      });
    }
    for (const p of peers) {
      const h = (p.handle || p.id || '').trim();
      if (!h) continue;
      const onlineMark = p.online === true ? ' · online' : '';
      list.push({
        kind: 'device',
        handle: '@' + h,
        rawHandle: h,
        peerId: p.id,
        name: p.name || h,
        isLocal: false,
        desc: `me.me · ${p.name || h}${onlineMark}`,
        icon: null,
        badge: 'me',
      });
    }
    return list;
  }
  function canUseComposer(st) {
    if (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) return true;
    return isAgentReady(st) || Number(st?.peers?.peer_count || 0) > 0;
  }
  function startPeerMention(handle) {
    const clean = String(handle || '').replace(/^@+/, '').trim();
    if (!clean) return;
    if (typeof switchTab === 'function' && activeTab !== 'agent') {
      switchTab('agent');
    }
    const prefix = `@${clean} `;
    const cur = chatInput.value || '';
    if (!cur.toLowerCase().startsWith(prefix.toLowerCase())) {
      chatInput.value = cur.trim() ? `${prefix}${cur.trimStart()}` : prefix;
    }
    chatInput.dispatchEvent(new Event('input'));
    hideMentionPopup();
    chatInput.focus();
    try {
      const end = chatInput.value.length;
      chatInput.setSelectionRange(end, end);
    } catch (_) {}
  }
  const chatInput = $('chatInput');
  let draftId = '';
  let sending = false;
  const drafts = new Map();
  const draftKey = id => 'methings.draft.' + id;
  // Session storage ends with the WebView, which Android can destroy at any time.
  // Remote browsers may be shared, so their drafts stay in the tab.
  const draftStorage = () => bridge() ? localStorage : sessionStorage;
  function writeDraft(id, value) {
    if (!id) return;
    if (value) drafts.set(id, value);
    else drafts.delete(id);
    try {
      if (value) draftStorage().setItem(draftKey(id), value);
      else draftStorage().removeItem(draftKey(id));
    } catch (_) { $('chatNotice').textContent = tr('save_failed'); }
  }
  function forgetSession(id) {
    recentChatEntries.delete(id);
    writeDraft(id, '');
  }
  function switchDraft(id) {
    if (!id || id === draftId) return;
    if (draftId) {
      writeDraft(draftId, chatInput.value);
      if ($('customModelInput')) closeModal();
      $('btnClearAttach').click();
    }
    draftId = id;
    $('chatNotice').textContent = '';
    let value = drafts.get(id);
    try { value ??= draftStorage().getItem(draftKey(id)); } catch (_) {}
    chatInput.value = value || '';
    chatInput.dispatchEvent(new Event('input'));
    hideMentionPopup();
  }

  const mentionPopup = $('mentionPopup');
  let mentionTriggerStart = -1;

  function hideMentionPopup() {
    mentionPopup.classList.remove('visible');
    mentionTriggerStart = -1;
    mentionPopupStep = 'devices';
    mentionSelectedDevice = null;
    mentionFocusIdx = 0;
    mentionFlatItems = [];
  }

  function removeActiveMentionToken() {
    const val = chatInput.value;
    const pos = chatInput.selectionStart ?? val.length;
    if (mentionTriggerStart >= 0 && mentionTriggerStart <= pos) {
      const before = val.slice(0, mentionTriggerStart);
      const after = val.slice(pos);
      chatInput.value = `${before}${after}`;
      chatInput.setSelectionRange(before.length, before.length);
      chatInput.dispatchEvent(new Event('input'));
    }
  }

  function applyMentionSelection(item) {
    if (!item) return;
    if (item.kind === 'all') {
      removeActiveMentionToken();
      const targetPeers = Array.isArray(item.peers) ? item.peers : [];
      for (const p of targetPeers) {
        const h = (p.handle || p.id || '').trim();
        if (!h) continue;
        addPendingSummon({
          handle: h,
          peerId: p.id || '',
          sessionId: '',
          sessionTitle: '',
          writeMode: 'readonly',
        });
      }
      hideMentionPopup();
      chatInput.focus();
      return;
    }
    if (item.kind === 'recent' || item.kind === 'session') {
      removeActiveMentionToken();
      addPendingSummon({
        handle: item.rawHandle,
        peerId: item.peerId || '',
        sessionId: item.sessionId,
        sessionTitle: item.sessionTitle || '',
        writeMode: item.writeMode || 'readonly',
      });
      hideMentionPopup();
      chatInput.focus();
      return;
    }
    const handle = item.handle;
    const val = chatInput.value;
    const pos = chatInput.selectionStart ?? val.length;
    if (mentionTriggerStart >= 0) {
      const before = val.slice(0, mentionTriggerStart);
      const after = val.slice(pos);
      chatInput.value = `${before}${handle} ${after}`;
      const nextPos = before.length + handle.length + 1;
      chatInput.setSelectionRange(nextPos, nextPos);
    } else {
      const prefix = val.length && !val.endsWith(' ') ? ' ' : '';
      chatInput.value = `${val}${prefix}${handle} `;
    }
    hideMentionPopup();
    chatInput.dispatchEvent(new Event('input'));
    chatInput.focus();
  }

  function syncMentionFocusDom() {
    const opts = mentionPopup.querySelectorAll('[data-midx]');
    opts.forEach((el) => {
      const on = Number(el.dataset.midx) === mentionFocusIdx;
      el.classList.toggle('focused', on);
      if (on && typeof el.scrollIntoView === 'function') {
        el.scrollIntoView({ block: 'nearest' });
      }
    });
  }

  async function openMentionSessionStep(dev, filterQuery = '') {
    if (!dev) return;
    mentionPopupStep = 'sessions';
    mentionSelectedDevice = dev;
    mentionFocusIdx = 0;
    const renderSessionsStep = (sessions, loading = false) => {
      if (mentionPopupStep !== 'sessions' || mentionSelectedDevice?.rawHandle !== dev.rawHandle) return;
      const fq = (filterQuery || '').toLowerCase();
      const filtered = (sessions || []).filter((s) => {
        const title = (!s.title || s.title === 'New Chat') ? tr('new_chat_title') : s.title;
        return !fq || title.toLowerCase().includes(fq) || String(s.id || '').toLowerCase().includes(fq);
      }).slice(0, 14);
      mentionFlatItems = filtered.map((s) => ({
        kind: 'session',
        rawHandle: dev.rawHandle,
        peerId: dev.peerId || '',
        sessionId: s.id,
        sessionTitle: (!s.title || s.title === 'New Chat') ? tr('new_chat_title') : s.title,
        updatedAt: s.updated_at_ms || 0,
      }));
      if (mentionFocusIdx >= mentionFlatItems.length) mentionFocusIdx = 0;
      const rowsHtml = loading && !mentionFlatItems.length
        ? `<div class="muted" style="padding:10px;font-size:12px">${esc(tr('mention_loading_chats'))}</div>`
        : !mentionFlatItems.length
        ? `<div class="muted" style="padding:10px;font-size:12px">${esc(tr('mention_no_chats'))}</div>`
        : mentionFlatItems.map((it, idx) => `
            <div class="mention-opt ${idx === mentionFocusIdx ? 'focused' : ''}" data-midx="${idx}">
              <span class="mention-opt-ico">${SVG_CHAT}</span>
              <span class="mention-opt-handle" style="font-weight:600;color:var(--ink)">${esc(it.sessionTitle)}</span>
              <span class="mention-opt-desc" style="font-family:var(--font-mono);font-size:10.5px">#${esc(it.sessionId)}</span>
            </div>
          `).join('');
      mentionPopup.innerHTML = `
        <div class="mention-step-head">
          <button type="button" class="mention-step-back" id="btnMentionStepBack">${SVG_CHEV_L}<span>@${esc(dev.rawHandle)}</span></button>
          <span class="muted" style="font-weight:500">${esc(tr('mention_pick_chat'))}</span>
        </div>
        ${rowsHtml}
      `;
      mentionPopup.classList.add('visible');
      $('btnMentionStepBack')?.addEventListener('click', (ev) => {
        ev.stopPropagation();
        mentionPopupStep = 'devices';
        mentionSelectedDevice = null;
        showMentionPopup('@');
        chatInput.focus();
      });
      mentionPopup.querySelectorAll('[data-midx]').forEach((el) => {
        el.onmouseenter = () => { mentionFocusIdx = Number(el.dataset.midx); syncMentionFocusDom(); };
        el.onclick = () => applyMentionSelection(mentionFlatItems[Number(el.dataset.midx)]);
      });
    };

    if (dev.isLocal) {
      if (cachedLocalSessions && cachedLocalSessions.length) {
        renderSessionsStep(cachedLocalSessions, false);
      } else {
        renderSessionsStep([], true);
        try {
          const data = await api('/sessions');
          if (Array.isArray(data?.sessions)) cachedLocalSessions = data.sessions;
        } catch (_) {}
        renderSessionsStep(cachedLocalSessions || [], false);
      }
      return;
    }
    const cached = remotePeerSessionsCache?.[dev.peerId]?.sessions || [];
    renderSessionsStep(cached, !cached.length);
    if (dev.peerId && typeof fetchPeerSessions === 'function') {
      await fetchPeerSessions(dev.peerId, !cached.length);
      renderSessionsStep(remotePeerSessionsCache?.[dev.peerId]?.sessions || [], false);
    }
  }

  function showMentionPopup(queryText) {
    const raw = String(queryText || '');
    // Direct step-2 shortcut: "@handle/filter" or "@handle#filter"
    const subMatch = raw.match(/^@([a-zA-Z0-9_-]+)[/#](.*)$/);
    if (subMatch) {
      const hLow = subMatch[1].toLowerCase();
      const dev = getMentions().find((m) => m.kind === 'device' && m.rawHandle.toLowerCase() === hLow);
      if (dev) {
        openMentionSessionStep(dev, subMatch[2] || '');
        return;
      }
    }
    mentionPopupStep = 'devices';
    mentionSelectedDevice = null;
    const qClean = raw.replace(/^@/, '').toLowerCase();
    const qFull = raw.toLowerCase();
    const recentAll = loadRecentSummons();
    const recentMatched = recentAll.filter((r) =>
      !qClean ||
      r.handle.toLowerCase().includes(qClean) ||
      (r.sessionTitle || '').toLowerCase().includes(qClean) ||
      r.sessionId.toLowerCase().includes(qClean)
    ).slice(0, 4);
    const baseMatched = getMentions().filter((m) =>
      !qClean || m.handle.toLowerCase().includes(qFull) || m.desc.toLowerCase().includes(qClean)
    );

    mentionFlatItems = [];
    let html = '';
    if (recentMatched.length) {
      html += `<div class="mention-sec-lbl">${esc(tr('mention_recent_sec'))}</div>`;
      for (const r of recentMatched) {
        const idx = mentionFlatItems.length;
        mentionFlatItems.push({
          kind: 'recent',
          rawHandle: r.handle,
          peerId: r.peerId || '',
          sessionId: r.sessionId,
          sessionTitle: r.sessionTitle || r.sessionId,
          writeMode: r.writeMode || 'readonly',
        });
        html += `
          <div class="mention-opt" data-midx="${idx}" data-mrecent="${esc(r.handle)}#${esc(r.sessionId)}">
            <span class="mention-opt-ico">${SVG_CLOCK}</span>
            <span class="mention-opt-handle">@${esc(r.handle)}</span>
            <span class="mention-opt-desc">${esc(r.sessionTitle || '#' + r.sessionId)}</span>
          </div>
        `;
      }
    }
    if (baseMatched.length) {
      if (recentMatched.length) html += `<div class="mention-sec-lbl">${esc(tr('mention_devices_sec'))}</div>`;
      for (const m of baseMatched) {
        const idx = mentionFlatItems.length;
        mentionFlatItems.push(m);
        const icoHtml = m.icon
          ? `<img src="${m.icon}" alt="" />`
          : (m.kind === 'device'
            ? `<span class="mention-opt-ico">${SVG_PHONE}</span>`
            : m.kind === 'all'
            ? `<span class="mention-opt-ico">${SVG_ALL}</span>`
            : `<span class="mention-opt-badge">${esc(m.badge || '@')}</span>`);
        const subBtn = m.kind === 'device'
          ? `<button type="button" class="mention-opt-sub" data-msub="${idx}"><span>${esc(tr('mention_pick_chat'))}</span>${SVG_CHEV_R}</button>`
          : '';
        html += `
          <div class="mention-opt" data-midx="${idx}" data-mh="${esc(m.handle)}">
            ${icoHtml}
            <span class="mention-opt-handle">${esc(m.handle)}</span>
            <span class="mention-opt-desc">${esc(m.desc)}</span>
            ${subBtn}
          </div>
        `;
      }
    }
    if (!mentionFlatItems.length) { hideMentionPopup(); return; }
    if (mentionFocusIdx >= mentionFlatItems.length || mentionFocusIdx < 0) mentionFocusIdx = 0;
    mentionPopup.innerHTML = html;
    mentionPopup.classList.add('visible');
    syncMentionFocusDom();
    mentionPopup.querySelectorAll('[data-midx]').forEach((el) => {
      el.onmouseenter = () => { mentionFocusIdx = Number(el.dataset.midx); syncMentionFocusDom(); };
      el.onclick = (ev) => {
        const sub = ev.target.closest('[data-msub]');
        if (sub) {
          ev.stopPropagation();
          openMentionSessionStep(mentionFlatItems[Number(sub.dataset.msub)], '');
          chatInput.focus();
          return;
        }
        applyMentionSelection(mentionFlatItems[Number(el.dataset.midx)]);
      };
    });
  }

  const mdDraftPreview = $('mdDraftPreview');
  function updateMdDraftPreview() {
    if (!mdDraftPreview) return;
    const raw = chatInput.value || '';
    const hasMd = /(\*\*[^*\n]+\*\*|\*[^*\n]+\*|`[^`\n]+`|~~[^~\n]+~~|```|''')/.test(raw);
    if (!hasMd || !raw.trim()) {
      mdDraftPreview.classList.remove('visible');
      mdDraftPreview.innerHTML = '';
      return;
    }
    // Auto-close an unclosed ``` or ''' fence in the live preview only
    let previewSrc = raw;
    const btCount = (previewSrc.match(/```/g) || []).length;
    if (btCount % 2 === 1) previewSrc += '\n```';
    const sqCount = (previewSrc.match(/'''/g) || []).length;
    if (sqCount % 2 === 1) previewSrc += "\n'''";
    mdDraftPreview.innerHTML = `<div class="md-draft-label">Markdown Preview</div>${renderMd(previewSrc)}`;
    mdDraftPreview.classList.add('visible');
  }
  function wrapChatSelection(beforeTok, afterTok) {
    const start = chatInput.selectionStart ?? chatInput.value.length;
    const end = chatInput.selectionEnd ?? start;
    const val = chatInput.value;
    const sel = val.slice(start, end);
    const next = val.slice(0, start) + beforeTok + sel + afterTok + val.slice(end);
    chatInput.value = next;
    const cStart = start + beforeTok.length;
    const cEnd = cStart + sel.length;
    chatInput.setSelectionRange(cStart, cEnd);
    chatInput.dispatchEvent(new Event('input'));
  }

  function syncComposerHasDraft() {
    const hasText = !!(chatInput.value && chatInput.value.trim().length > 0);
    const hasAttach = !!$('attachPreview')?.classList.contains('visible');
    const hasQuote = !!$('quotePreview')?.classList.contains('visible');
    const hasSummons = pendingSummons.length > 0;
    $('composerBox')?.classList.toggle('has-draft', hasText || hasAttach || hasQuote || hasSummons);
  }
  chatInput.addEventListener('paste', (e) => {
    const clip = e.clipboardData?.getData('text') || '';
    const re = /@([a-zA-Z0-9][a-zA-Z0-9_-]{0,23})#([a-zA-Z0-9_-]{3,48})/g;
    const matches = [...clip.matchAll(re)];
    if (!matches.length) return;
    e.preventDefault();
    for (const m of matches) {
      addPendingSummon({ handle: m[1], sessionId: m[2] });
    }
    const rest = clip.replace(re, '').replace(/[ \t]{2,}/g, ' ').trim();
    if (rest) {
      const start = chatInput.selectionStart ?? chatInput.value.length;
      const end = chatInput.selectionEnd ?? start;
      const val = chatInput.value;
      chatInput.value = val.slice(0, start) + rest + val.slice(end);
      chatInput.setSelectionRange(start + rest.length, start + rest.length);
      chatInput.dispatchEvent(new Event('input'));
    }
  });
  chatInput.addEventListener('input', () => {
    writeDraft(draftId, chatInput.value);
    syncComposerHasDraft();
    chatInput.style.height = 'auto';
    chatInput.style.height = Math.min(chatInput.scrollHeight, 140) + 'px';
    chatInput.style.overflowY = chatInput.scrollHeight > 140 ? 'auto' : 'hidden';
    updateMdDraftPreview();
    const pos = chatInput.selectionStart ?? chatInput.value.length;
    const before = chatInput.value.slice(0, pos);
    const m = before.match(/(^|\s)(@[a-zA-Z0-9_/#-]*)$/);
    if (m) {
      mentionTriggerStart = pos - m[2].length;
      mentionFocusIdx = 0;
      showMentionPopup(m[2]);
    } else {
      hideMentionPopup();
    }
  });
  chatInput.addEventListener('keydown', (e) => {
    if (mentionPopup.classList.contains('visible') && !e.isComposing) {
      if (e.key === 'Escape') {
        e.preventDefault();
        hideMentionPopup();
        return;
      }
      if (e.key === 'ArrowDown' && mentionFlatItems.length) {
        e.preventDefault();
        mentionFocusIdx = (mentionFocusIdx + 1) % mentionFlatItems.length;
        syncMentionFocusDom();
        return;
      }
      if (e.key === 'ArrowUp' && mentionFlatItems.length) {
        e.preventDefault();
        mentionFocusIdx = (mentionFocusIdx - 1 + mentionFlatItems.length) % mentionFlatItems.length;
        syncMentionFocusDom();
        return;
      }
      if (e.key === 'ArrowRight' && mentionPopupStep === 'devices') {
        const cur = mentionFlatItems[mentionFocusIdx];
        if (cur && cur.kind === 'device') {
          e.preventDefault();
          openMentionSessionStep(cur, '');
          return;
        }
      }
      if (e.key === 'ArrowLeft' && mentionPopupStep === 'sessions') {
        e.preventDefault();
        mentionPopupStep = 'devices';
        mentionSelectedDevice = null;
        showMentionPopup('@');
        return;
      }
      if ((e.key === 'Enter' || e.key === 'Tab') && mentionFlatItems.length) {
        e.preventDefault();
        applyMentionSelection(mentionFlatItems[mentionFocusIdx]);
        return;
      }
    }
    if ((e.ctrlKey || e.metaKey) && !e.isComposing) {
      const k = e.key.toLowerCase();
      if (k === 'b') { e.preventDefault(); wrapChatSelection('**', '**'); return; }
      if (k === 'i') { e.preventDefault(); wrapChatSelection('*', '*'); return; }
      if (k === 'e') { e.preventDefault(); wrapChatSelection('`', '`'); return; }
      if (k === 'c' && e.shiftKey) { e.preventDefault(); wrapChatSelection('```\n', '\n```'); return; }
    }
    if ((e.ctrlKey || e.metaKey) && e.key === 'Enter' && !e.isComposing) {
      e.preventDefault();
      hideMentionPopup();
      sendPrompt();
    }
  });
  $('btnAttach').addEventListener('click', () => $('fileInput').click());
  $('btnMentionAt').addEventListener('click', () => {
    if (mentionPopup.classList.contains('visible')) {
      hideMentionPopup();
      return;
    }
    const pos = chatInput.selectionStart ?? chatInput.value.length;
    const val = chatInput.value;
    const needSpace = pos > 0 && !/\s/.test(val[pos - 1]);
    const ins = needSpace ? ' @' : '@';
    chatInput.value = val.slice(0, pos) + ins + val.slice(pos);
    const newPos = pos + ins.length;
    chatInput.setSelectionRange(newPos, newPos);
    mentionTriggerStart = newPos - 1;
    chatInput.dispatchEvent(new Event('input'));
    showMentionPopup('@');
    chatInput.focus();
  });
  function attachFile(file) {
    const id = draftId;
    if (!file) return;
    const MAX_BYTES = 25 * 1024 * 1024;
    if (file.size > MAX_BYTES) {
      uiAlert(currentLang() === 'ja'
        ? `ファイルサイズが大きすぎます（上限 25 MB / 選択: ${(file.size / 1048576).toFixed(1)} MB）`
        : `File is too large (max 25 MB / selected: ${(file.size / 1048576).toFixed(1)} MB)`);
      return;
    }
    const mime = (file.type || '').toLowerCase();
    const fname = file.name || 'file';
    const isImage = mime.startsWith('image/') || /\.(png|jpe?g|webp|gif|bmp)$/i.test(fname);
    const isTextExt = /\.(txt|md|json|csv|py|js|ts|tsx|jsx|kt|java|html|htm|css|xml|yaml|yml|toml|sh|log|c|cpp|h|hpp|rs|go|sql)$/i.test(fname);
    const isAudio = mime.startsWith('audio/') || /\.(mp3|m4a|wav|ogg|opus|aac|flac)$/i.test(fname);
    const isVideo = mime.startsWith('video/') || /\.(mp4|m4v|webm|mov|mkv)$/i.test(fname);
    const attachAsBinary = () => {
      const kind = isAudio ? 'audio' : (isVideo ? 'video' : 'file');
      const icon = isAudio ? '🎵' : (isVideo ? '🎬' : '📎');
      const sz = file.size >= 1048576 ? `${(file.size / 1048576).toFixed(1)} MB` : `${Math.max(1, Math.round(file.size / 1024))} KB`;
      const label = `${icon} ${fname} (${sz})`;
      pendingAttachment = { name: fname, label, file, mime: mime || 'application/octet-stream', kind, size: file.size };
      $('attachName').textContent = label;
      $('attachPreview').classList.remove('uploading');
      $('attachPreview').classList.add('visible'); syncComposerHasDraft();
    };
    if (isImage) {
      const reader = new FileReader();
      reader.onload = () => {
        if (id !== draftId) return;
        const img = new Image();
        img.onload = () => {
          if (id !== draftId) return;
          const maxEdge = 1600;
          const scale = Math.min(1, maxEdge / Math.max(img.width, img.height));
          const canvas = document.createElement('canvas');
          canvas.width = Math.max(1, Math.round(img.width * scale));
          canvas.height = Math.max(1, Math.round(img.height * scale));
          canvas.getContext('2d').drawImage(img, 0, 0, canvas.width, canvas.height);
          const dataUrl = canvas.toDataURL('image/jpeg', 0.88);
          const b64 = dataUrl.split(',')[1] || '';
          const jpgName = fname.replace(/\.[^.]+$/, '') + '.jpg';
          pendingAttachment = { name: jpgName, image_base64: b64 };
          $('attachName').textContent = `🖼 ${jpgName} (${canvas.width}×${canvas.height})`;
          $('attachPreview').classList.add('visible'); syncComposerHasDraft();
        };
        img.onerror = () => {
          if (id !== draftId) return;
          attachAsBinary();
        };
        img.src = String(reader.result || '');
      };
      reader.readAsDataURL(file);
    } else if ((mime.startsWith('text/') || isTextExt) && file.size <= 128 * 1024) {
      const reader = new FileReader();
      reader.onload = () => {
        if (id !== draftId) return;
        pendingAttachment = { name: fname, text: String(reader.result || '').slice(0, 12000) };
        $('attachName').textContent = `📄 ${fname}`;
        $('attachPreview').classList.add('visible'); syncComposerHasDraft();
      };
      reader.readAsText(file);
    } else {
      attachAsBinary();
    }
  }
  $('fileInput').addEventListener('change', (e) => {
    const file = e.target.files?.[0];
    if (file) attachFile(file);
    e.target.value = '';
  });
  function hasDraggedFiles(e) {
    const dt = e.dataTransfer;
    if (!dt) return false;
    if (dt.types && Array.from(dt.types).includes('Files')) return true;
    return !!(dt.files && dt.files.length > 0);
  }
  const dropHost = $('page-agent') || $('composerBox');
  const composerBoxEl = $('composerBox');
  let dragDepth = 0;
  function clearDragHighlight() {
    dragDepth = 0;
    composerBoxEl?.classList.remove('drag-over');
  }
  if (dropHost && composerBoxEl) {
    dropHost.addEventListener('dragenter', (e) => {
      if (!hasDraggedFiles(e)) return;
      e.preventDefault();
      dragDepth++;
      composerBoxEl.classList.add('drag-over');
    });
    dropHost.addEventListener('dragover', (e) => {
      if (!hasDraggedFiles(e)) return;
      e.preventDefault();
      if (e.dataTransfer) e.dataTransfer.dropEffect = 'copy';
      composerBoxEl.classList.add('drag-over');
    });
    dropHost.addEventListener('dragleave', (e) => {
      if (dragDepth <= 0) return;
      dragDepth = Math.max(0, dragDepth - 1);
      if (dragDepth === 0) composerBoxEl.classList.remove('drag-over');
    });
    dropHost.addEventListener('drop', (e) => {
      if (!hasDraggedFiles(e)) return;
      e.preventDefault();
      clearDragHighlight();
      const files = e.dataTransfer?.files;
      if (!files || !files.length) return;
      attachFile(files[0]);
      if (files.length > 1) {
        $('chatNotice').textContent = tr('drop_single_note', { name: files[0].name || 'file' });
      }
      chatInput.focus();
    });
    window.addEventListener('dragend', clearDragHighlight);
  }
  chatInput.addEventListener('paste', (e) => {
    const files = e.clipboardData?.files;
    if (files && files.length > 0) {
      e.preventDefault();
      attachFile(files[0]);
    }
  });
  function formatUploadSize(bytes) {
    if (bytes >= 1048576) return `${(bytes / 1048576).toFixed(1)} MB`;
    return `${Math.round(bytes / 1024)} KB`;
  }
  function setAttachUploadUi(active, sentBytes = 0, totalBytes = 0, indeterminate = false) {
    const box = $('attachPreview');
    const pctEl = $('attachPct');
    const prog = $('attachProg');
    const fill = $('attachProgFill');
    if (!box) return;
    if (!active) {
      box.classList.remove('uploading');
      if (pctEl) pctEl.textContent = '';
      if (prog) prog.classList.remove('indeterminate');
      if (fill) fill.style.width = '0%';
      return;
    }
    box.classList.add('uploading');
    if (indeterminate || totalBytes <= 0) {
      if (pctEl) pctEl.textContent = totalBytes > 0 ? formatUploadSize(totalBytes) : '';
      if (prog) prog.classList.add('indeterminate');
      if (fill) fill.style.width = '';
      return;
    }
    const pct = Math.max(0, Math.min(100, Math.round((sentBytes / totalBytes) * 100)));
    if (pctEl) pctEl.textContent = `${formatUploadSize(sentBytes)} / ${formatUploadSize(totalBytes)} · ${pct}%`;
    if (prog) prog.classList.remove('indeterminate');
    if (fill) fill.style.width = `${Math.max(4, pct)}%`;
  }
  $('btnClearAttach').addEventListener('click', () => {
    pendingAttachment = null;
    setAttachUploadUi(false);
    $('attachPreview').classList.remove('visible'); syncComposerHasDraft();
  });

  // Portable Quote Chip (persists across chat & me.me device switches!)
  var pendingQuote = null;
  function renderQuotePreview() {
    const box = $('quotePreview');
    if (!box) return;
    const q = pendingQuote;
    if (!q) {
      box.classList.remove('visible', 'from-peer');
      if ($('quoteThumb')) { $('quoteThumb').style.display = 'none'; $('quoteThumb').src = ''; }
      return;
    }
    const curTargetPeerId = (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) ? activeRemotePeer.id : '';
    const isCrossDevice = (q.peerId || '') !== curTargetPeerId;
    box.classList.add('visible');
    box.classList.toggle('from-peer', !!q.isRemote || isCrossDevice);
    const srcEl = $('quoteSource');
    if (srcEl) {
      const sessLbl = (!q.sessionTitle || q.sessionTitle === 'New Chat') ? tr('new_chat_title') : q.sessionTitle;
      srcEl.textContent = `${q.deviceName} · ${sessLbl}`;
    }
    const exEl = $('quoteExcerpt');
    if (exEl) {
      const snippet = (q.text || '').replace(/\s+/g, ' ').trim();
      exEl.textContent = snippet || (q.imageUrl ? tr('quote_image_label') : '');
    }
    const thumb = $('quoteThumb');
    if (thumb) {
      if (q.imageUrl) {
        thumb.src = q.imageUrl;
        thumb.style.display = 'block';
      } else {
        thumb.style.display = 'none';
        thumb.src = '';
      }
    }
    const ctxBtn = $('btnQuoteToggleCtx');
    if (ctxBtn) {
      const hasSur = (q.prevEntries?.length || 0) + (q.nextEntries?.length || 0) > 0;
      ctxBtn.style.display = hasSur ? 'inline-flex' : 'none';
      ctxBtn.classList.toggle('active', !!q.includeContext);
      ctxBtn.textContent = q.includeContext ? tr('quote_with_ctx') : tr('quote_only_this');
    }
  }
  function setPendingQuote(q) {
    pendingQuote = q || null;
    renderQuotePreview();
    if (typeof syncComposerHasDraft === 'function') syncComposerHasDraft();
    if (q) chatInput.focus();
  }
  $('btnClearQuote')?.addEventListener('click', () => setPendingQuote(null));
  $('btnQuoteToggleCtx')?.addEventListener('click', () => {
    if (!pendingQuote) return;
    pendingQuote.includeContext = !pendingQuote.includeContext;
    renderQuotePreview();
  });

  function buildQuotedPromptBlock(q, targetPeerId) {
    if (!q) return '';
    const clip = (s, max) => {
      const clean = String(s || '').trim();
      return clean.length > max ? (clean.slice(0, max) + '… [truncated]') : clean;
    };
    const isCrossDevice = (q.peerId || '') !== (targetPeerId || '');
    const items = [];
    if (q.includeContext && Array.isArray(q.prevEntries)) {
      for (const p of q.prevEntries) items.push({ ...p, isMain: false });
    }
    items.push({ id: q.entryId, role: q.role, sender: q.sender, text: q.text, isMain: true });
    if (q.includeContext && Array.isArray(q.nextEntries)) {
      for (const n of q.nextEntries) items.push({ ...n, isMain: false });
    }
    const perCap = q.includeContext ? 350 : 500;
    const headerParts = [];
    if (isCrossDevice) {
      const hPart = q.deviceHandle ? ` (@${q.deviceHandle})` : '';
      headerParts.push(`device: ${q.deviceName}${hPart}`);
    }
    if (q.sessionId) headerParts.push(`session_id: ${q.sessionId}`);
    if (q.entryId) headerParts.push(`entry_id: ${q.entryId}`);
    if (q.sessionTitle) headerParts.push(`title: "${String(q.sessionTitle).replace(/"/g, "'")}"`);
    const lines = [`[Quoted context | ${headerParts.join(' | ')}]`];
    for (const it of items) {
      const body = clip(it.text, perCap) || (it.isMain && q.imageUrl ? '(image attached)' : '');
      if (!body) continue;
      const prefix = it.isMain && q.includeContext ? '★ ' : '';
      lines.push(`> ${prefix}${it.sender || it.role}: ${body.replace(/\r?\n/g, '\n> ')}`);
    }
    if (q.sessionId) {
      if (isCrossDevice && q.deviceHandle) {
        lines.push(`(If you need more details from that chat, call peer_tool(peer="@${q.deviceHandle}", tool="session_read", arguments={"session_id":"${q.sessionId}","around_entry_id":${q.entryId || 0}}) or peer_chat.)`);
      } else if (!isCrossDevice) {
        lines.push(`(If you need more surrounding context from that chat, call session_read(session_id="${q.sessionId}", around_entry_id=${q.entryId || 0}).)`);
      }
    }
    return lines.join('\n');
  }

  async function fetchImageUrlAsBase64(url) {
    const resp = await fetch(url);
    if (!resp.ok) return '';
    const buf = new Uint8Array(await resp.arrayBuffer());
    let bin = '';
    for (let i = 0; i < buf.length; i += 8192) {
      bin += String.fromCharCode.apply(null, buf.subarray(i, i + 8192));
    }
    return btoa(bin);
  }

  async function sendPrompt(overrideText, opts = {}) {
    if (openingChat) {
      const target = draftId;
      await openChatQueue;
      if (openingChat || draftId !== target) return;
    }
    const rp = typeof activeRemotePeer !== 'undefined' ? activeRemotePeer : null;
    if (sending || (!rp && !draftId)) return;
    const base = rp ? `/peer/${encodeURIComponent(rp.id)}` : '';
    const sid = rp ? (remotePeerState?.active_session_id || rp.sessionId || '') : draftId;
    const draftKeyId = draftId;
    const cli = rp ? (remotePeerState?.selected_cli || '') : uiState.termux.selected_cli;
    const original = chatInput.value;
    const attachment = opts.retry ? null : pendingAttachment;
    const quote = (opts.retry || overrideText != null) ? null : pendingQuote;
    const summons = (opts.retry || overrideText != null) ? [] : pendingSummons.slice();
    const isRunning = rp ? !!remotePeerState?.running : !!uiState.status.running;
    const text = (overrideText ?? original).trim();
    const captureNow = !!opts.captureNow;
    if (!text && !attachment && !quote && !summons.length && !captureNow) return;
    if (opts.retry && isRunning) return uiAlert(tr('session_busy'));
    sending = true;
    $('btnSend').disabled = true;
    $('chatNotice').textContent = '';
    try {
      const quoteBlock = quote ? buildQuotedPromptBlock(quote, rp?.id || '') : '';
      const combinedPrompt = quoteBlock
        ? (text ? `${quoteBlock}\n\n${text}` : quoteBlock)
        : text;
      const payload = {
        prompt: combinedPrompt,
        sender: '@user',
        wait: false,
        interrupt: opts.interrupt ?? isRunning,
        capture_now: captureNow,
      };
      if (summons.length) {
        payload.summons = summons.map((s) => ({
          handle: s.handle,
          peer_id: s.peerId || '',
          session_id: s.sessionId || '',
          session_title: s.sessionTitle || '',
          write_mode: s.writeMode === 'append' ? 'append' : 'readonly',
        }));
      }
      if (sid) payload.session_id = sid;
      if (cli) payload.selected_cli = cli;
      if (attachment?.image_base64) {
        payload.image_base64 = attachment.image_base64;
        payload.image_name = attachment.name;
      } else if (attachment?.text) {
        payload.prompt = `${combinedPrompt}\n\nAttached file \`${attachment.name}\`:\n\`\`\`\n${attachment.text}\n\`\`\``;
      } else if (attachment?.file) {
        const att = attachment;
        $('attachName').textContent = tr('uploading', { name: att.name });
        const rawBytes = new Uint8Array(await att.file.arrayBuffer());
        const mimeType = att.mime || 'application/octet-stream';
        const CHUNK_BYTES = 384 * 1024;
        let upJson = null;
        if ((window.__mtE2eeRemote || !!rp) && rawBytes.byteLength > CHUNK_BYTES) {
          const totalChunks = Math.ceil(rawBytes.byteLength / CHUNK_BYTES);
          const uploadId = `u${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 10)}`;
          setAttachUploadUi(true, 0, rawBytes.byteLength, false);
          for (let i = 0; i < totalChunks; i++) {
            const end = Math.min(rawBytes.byteLength, (i + 1) * CHUNK_BYTES);
            const slice = rawBytes.subarray(i * CHUNK_BYTES, end);
            const upUrl = `${base}/ui/upload?filename=${encodeURIComponent(att.name)}&mime=${encodeURIComponent(mimeType)}&source=composer&upload_id=${encodeURIComponent(uploadId)}&chunk_index=${i}&total_chunks=${totalChunks}`;
            const upRes = await fetch(upUrl, {
              method: 'POST',
              headers: { 'Content-Type': mimeType },
              body: slice,
            });
            upJson = await upRes.json();
            if (!upJson.ok) throw new Error('upload');
            setAttachUploadUi(true, end, rawBytes.byteLength, false);
          }
        } else {
          setAttachUploadUi(true, 0, rawBytes.byteLength, true);
          const upUrl = `${base}/ui/upload?filename=${encodeURIComponent(att.name)}&mime=${encodeURIComponent(mimeType)}&source=composer`;
          const upRes = await fetch(upUrl, {
            method: 'POST',
            headers: { 'Content-Type': mimeType },
            body: rawBytes,
          });
          upJson = await upRes.json();
          if (!upJson.ok) throw new Error('upload');
          setAttachUploadUi(true, rawBytes.byteLength, rawBytes.byteLength, false);
        }
        const meta = {
          url: upJson.url,
          filename: upJson.filename,
          mime_type: upJson.mime_type,
          size_bytes: upJson.size_bytes,
          kind: upJson.kind,
          local_path: upJson.local_path,
        };
        const marker = `[[MEDIA_ATTACHMENT:${JSON.stringify(meta)}]]`;
        payload.prompt = combinedPrompt ? `${combinedPrompt}\n\n${marker}` : marker;
      } else if (quote?.imageUrl) {
        try {
          const b64 = await fetchImageUrlAsBase64(quote.imageUrl);
          if (b64) {
            payload.image_base64 = b64;
            payload.image_name = `quote_${quote.entryId || 'img'}.jpg`;
          }
        } catch (_) {}
      }
      await checkedApi(`${base}/chat`, payload);
      if (summons.length) {
        for (const s of summons) saveRecentSummon(s);
        clearPendingSummons();
      }
      if (quote && pendingQuote === quote) setPendingQuote(null);
      if (draftKeyId === draftId) {
        if ((overrideText == null || captureNow) && chatInput.value === original) {
          chatInput.value = '';
          chatInput.dispatchEvent(new Event('input'));
        }
        if (attachment && pendingAttachment === attachment) $('btnClearAttach').click();
      } else if (overrideText == null && drafts.get(draftKeyId) === original) {
        writeDraft(draftKeyId, '');
      }
      if (rp) lastRemoteEntriesRev = null;
      pollOnce();
    } catch (err) {
      setAttachUploadUi(false);
      if (attachment && pendingAttachment === attachment) $('attachName').textContent = attachment.label || attachment.name;
      const notice = $('chatNotice');
      notice.textContent = failureText(err) + ' ';
      if (draftKeyId === draftId && !captureNow && !opts.retry && overrideText == null) {
        const retry = document.createElement('button');
        retry.className = 'btn outline';
        retry.textContent = tr('retry_send');
        retry.onclick = () => sendPrompt();
        notice.append(retry);
      }
    } finally {
      sending = false;
      $('btnSend').disabled = !canUseComposer(uiState);
    }
  }
  $('btnSend').addEventListener('click', () => sendPrompt());
  $('btnStop').addEventListener('click', async () => {
    const rp = (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) ? activeRemotePeer : null;
    const base = rp ? `/peer/${encodeURIComponent(rp.id)}` : '';
    const sid = rp ? (remotePeerState?.active_session_id || rp.sessionId || '') : (uiState?.status?.active_session_id || draftId || '');
    await api(`${base}/cancel`, { method: 'POST', body: JSON.stringify(sid ? { session_id: sid } : {}) });
    pollOnce();
  });
  $('btnSnapNow').addEventListener('click', () => {
    const typed = chatInput.value.trim();
    sendPrompt(typed || tr('snap_default_prompt'), { interrupt: true, captureNow: true });
  });
