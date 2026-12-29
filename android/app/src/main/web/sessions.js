  /* Drawer & Docked Left Pane (Status + Navigation + Quick Tools + Local & me.me Remote Sessions) */
  var activeRemotePeer = null; // null | { id, name, handle, scope, via, online, sessionId }
  var remotePeerState = null;
  var lastRemoteEntriesRev = null;
  var remotePeerSessionsCache = {}; // { [peerId]: { sessions, loading, error, fetchedAt } }
  var collapsedDeviceGroups = {}; // { local?: boolean, [peerId]?: boolean }
  var lastDrawerPeersSig = '';
  let sessionSearchTimer = null;
  let drawerRequest = 0;
  let lastDrawerInfoSig = '';
  let lastDrawerSessionId = '';
  let lastRunningSessionsSig = '';
  let activeSessionMeta = null;
  let cachedLocalSessions = [];

  /* Opening a chat. The screen changes on tap: a chat seen before is drawn from memory, others get a placeholder
     until the device answers. chatEpoch lets polls that started for the previous chat be recognized and dropped. */
  var openingChat = null; // null | { peerId, sessionId }
  var chatEpoch = 0;
  const OPEN_CHAT_ENTRIES = 120;
  const recentChatEntries = new Map();
  let openChatQueue = Promise.resolve();

  function chatKey(peerId, sessionId) {
    return peerId ? `peer:${peerId}:${sessionId}` : sessionId;
  }

  function rememberChatEntries(key, entries) {
    recentChatEntries.delete(key);
    recentChatEntries.set(key, entries);
    if (recentChatEntries.size > 12) recentChatEntries.delete(recentChatEntries.keys().next().value);
  }

  function setChatLoading(on) {
    $('chatLoadingBar')?.classList.toggle('visible', on);
    $('chatList')?.setAttribute('aria-busy', on ? 'true' : 'false');
  }

  function showChatSkeleton() {
    $('chatList').innerHTML = `
      <div class="chat-skeleton" role="status" aria-label="${esc(tr('chat_opening'))}">
        <span class="sk me"></span><span class="sk"></span><span class="sk short"></span><span class="sk me short"></span><span class="sk"></span>
      </div>`;
  }

  function stopOpeningChat() {
    chatEpoch++;
    openingChat = null;
    setChatLoading(false);
  }

  /** Opens a chat on this device or on a peer. An empty sessionId creates a new one. Quick successive taps end on the last one. */
  function openChat(path, sessionId, peerId = '') {
    const opening = { peerId, sessionId };
    chatEpoch++;
    openingChat = opening;
    lastEntriesSig = null;
    setChatLoading(true);
    if (sessionId) {
      $('thinkingBar').classList.remove('visible');
      $('btnStop').classList.remove('visible');
      const known = recentChatEntries.get(chatKey(peerId, sessionId));
      if (known) {
        renderChatEntries(known, { opened: true });
      } else {
        // Local chats usually answer sooner than this, so the placeholder does not flash.
        setTimeout(() => { if (openingChat === opening) showChatSkeleton(); }, 120);
      }
    }
    const run = openChatQueue.then(async () => {
      if (openingChat !== opening) return;
      let res;
      try {
        res = await checkedApi((peerId ? peerApiPrefix(peerId) : '') + path,
          { ...(sessionId ? { id: sessionId } : {}), entries_last: OPEN_CHAT_ENTRIES });
      } catch (err) {
        if (openingChat !== opening) return;
        stopOpeningChat();
        lastEntriesSig = null;
        throw err;
      }
      if (openingChat !== opening) return;
      await showOpenedChat(res, sessionId, peerId);
    });
    openChatQueue = run.catch(() => {});
    return run;
  }

  async function showOpenedChat(res, wantedId, peerId) {
    const sid = res.session_id || wantedId;
    const agent = res.selected_cli ? { selected_cli: res.selected_cli } : null;
    if (!Array.isArray(res.entries)) {
      // A peer with an older version only confirms the switch.
      chatEpoch++;
      openingChat = null;
      if (peerId && activeRemotePeer && sid) activeRemotePeer.sessionId = sid;
      lastEntriesSig = null;
      try { await pollOnce(); } finally { if (!openingChat) setChatLoading(false); }
      return;
    }
    stopOpeningChat();
    if (peerId) {
      activeRemotePeer.sessionId = sid;
      lastRemoteEntriesRev = res.entries_rev || null;
      switchDraft(chatKey(peerId, sid));
    } else if (uiState) {
      uiState.status = { ...uiState.status, active_session_id: sid, active_session_title: res.title || '', running: !!res.running, status_text: '' };
      if (agent) {
        uiState.termux = { ...uiState.termux, ...agent,
          selected_models: { ...uiState.termux?.selected_models, [res.selected_cli]: res.selected_model || '' } };
      }
      lastFetchedEntriesRev = res.entries_rev || null;
      lastCachedLocalEntries = res.entries;
      lastCachedLocalSessionId = sid;
      switchDraft(sid);
    }
    syncActiveChatTitle({ ...(activeSessionMeta?.id === sid ? activeSessionMeta : {}), id: sid, title: res.title });
    renderChatEntries(res.entries, { opened: true });
    pollOnce();
  }

  function peerApiPrefix(peerId) {
    const id = peerId || activeRemotePeer?.id || '';
    return id ? `/peer/${encodeURIComponent(id)}` : '';
  }

  function peerUrl(path, peerId) {
    const s = String(path || '');
    const id = peerId || activeRemotePeer?.id || '';
    if (!id || !s.startsWith('/') || s.startsWith('//') || s.startsWith('/peer/')) return s;
    return `/peer/${encodeURIComponent(id)}${s}`;
  }

  function syncRemoteChromeUi() {
    const isRemote = !!activeRemotePeer;
    const strip = $('mainTopStrip');
    const pill = $('remotePeerPill');
    const compBox = $('composerBox');
    const backChatBtn = $('btnBackToChat');
    const titleBtn = $('chatTitleBtn');
    const pageLbl = $('pageTitleLabel');
    if (strip) strip.classList.toggle('is-remote', isRemote);
    if (pill) {
      if (isRemote) {
        const pname = activeRemotePeer.name || activeRemotePeer.handle || activeRemotePeer.id;
        pill.innerHTML = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="5" y="2" width="14" height="20" rx="2"/><line x1="12" y1="18" x2="12.01" y2="18"/></svg><span>${esc(pname)}</span>`;
      } else {
        pill.innerHTML = '';
      }
    }
    const isChatTab = activeTab === 'agent';
    if (backChatBtn) backChatBtn.classList.toggle('visible', !isChatTab);
    if (titleBtn) {
      titleBtn.style.display = isChatTab ? '' : 'none';
      titleBtn.style.visibility = isChatTab ? 'visible' : 'hidden';
    }
    if (pageLbl) {
      pageLbl.classList.toggle('visible', !isChatTab);
      if (!isChatTab) {
        const keyMap = { brain: 'drawer_nav_brain', settings: 'drawer_nav_settings' };
        pageLbl.textContent = tr(keyMap[activeTab] || 'drawer_nav_agent');
      }
    }
    if (compBox) compBox.classList.toggle('is-remote', !!activeRemotePeer);
    const ci = $('chatInput');
    if (ci && activeRemotePeer) {
      const wantPh = tr('peer_chat_ph', { name: activeRemotePeer.name, handle: activeRemotePeer.handle || activeRemotePeer.id });
      ci.disabled = false;
      if (ci.placeholder !== wantPh) ci.placeholder = wantPh;
    }
    if (uiState) {
      lastDrawerInfoSig = '';
      syncDrawerInfo(uiState);
    }
    const topUpd = $('btnTopUpdate');
    if (topUpd && isRemote) topUpd.style.display = 'none';
    if (typeof syncDeviceToolsPopover === 'function') syncDeviceToolsPopover();
    if (typeof renderQuotePreview === 'function') renderQuotePreview();
  }

  async function fetchPeerSessions(peerId, force = false) {
    if (!peerId) return;
    const prev = remotePeerSessionsCache[peerId] || { sessions: [], loading: false, error: '', fetchedAt: 0 };
    if (prev.loading) return;
    if (!force && prev.fetchedAt && Date.now() - prev.fetchedAt < 20000) return;
    remotePeerSessionsCache[peerId] = { ...prev, loading: true, error: '' };
    if (isDrawerVisible() && !$('sessionSearchInput')?.value?.trim()) {
      renderSidebarFromCache();
    }
    try {
      const data = await api(`/peer/${encodeURIComponent(peerId)}/sessions`);
      if (!Array.isArray(data?.sessions)) throw new Error(data?.error || 'invalid_sessions');
      remotePeerSessionsCache[peerId] = {
        sessions: data.sessions,
        loading: false,
        error: '',
        fetchedAt: Date.now(),
      };
    } catch (err) {
      remotePeerSessionsCache[peerId] = {
        sessions: prev.sessions || [],
        loading: false,
        error: err?.message || 'unreachable',
        fetchedAt: Date.now(),
      };
    }
    if (isDrawerVisible() && !$('sessionSearchInput')?.value?.trim()) {
      renderSidebarFromCache();
    }
  }

  async function enterRemotePeerChat(peer, sessionId = '', opts = {}) {
    if (!peer || !peer.id) return;
    const prevPeerId = activeRemotePeer?.id || '';
    activeRemotePeer = {
      id: peer.id,
      name: peer.name || peer.handle || peer.id,
      handle: peer.handle || peer.id,
      scope: peer.scope || 'safe',
      via: peer.via || (peer.lan_available ? 'lan' : 'relay'),
      online: peer.online !== false,
      sessionId: sessionId || '',
    };
    if (typeof switchTab === 'function' && activeTab !== 'agent') {
      switchTab('agent');
    }
    if (!opts.keepDrawerOpen) closeDrawerIfOverlay();
    remotePeerState = null;
    lastEntriesSig = null;
    lastRemoteEntriesRev = null;
    if (typeof lastBrainSig !== 'undefined') lastBrainSig = '';
    if (typeof remoteDeviceSettings !== 'undefined') remoteDeviceSettings = null;
    if (typeof lastRemoteSettingsSig !== 'undefined') lastRemoteSettingsSig = '';
    if (prevPeerId !== peer.id && typeof resetWorkspaceToolsForDeviceSwitch === 'function') {
      resetWorkspaceToolsForDeviceSwitch();
    }
    syncRemoteChromeUi();
    const cachedList = remotePeerSessionsCache[peer.id]?.sessions || [];
    const targetSess = sessionId ? cachedList.find((s) => s.id === sessionId) : cachedList.find((s) => s.active) || cachedList[0];
    if (targetSess) {
      syncActiveChatTitle(targetSess);
      switchDraft(`peer:${peer.id}:${targetSess.id}`);
    } else if (sessionId) {
      switchDraft(`peer:${peer.id}:${sessionId}`);
    } else {
      switchDraft(`peer:${peer.id}`);
    }
    if (isDrawerVisible() && !$('sessionSearchInput')?.value?.trim()) {
      renderSidebarFromCache();
    }
    const entered = activeRemotePeer;
    try {
      if (opts.createNew) await openChat('/sessions/new', '', peer.id);
      else if (sessionId) await openChat('/sessions/switch', sessionId, peer.id);
      else {
        setChatLoading(true);
        try { await pollOnce(); } finally { if (!openingChat) setChatLoading(false); }
      }
      fetchPeerSessions(peer.id, true);
    } catch (err) {
      if (activeRemotePeer !== entered) return;
      if (!recentChatEntries.has(chatKey(peer.id, sessionId))) $('chatList').innerHTML = '';
      $('chatNotice').textContent = tr('peer_unreachable_err', { name: entered.name });
    }
  }

  function exitRemotePeerChat(opts = {}) {
    if (!activeRemotePeer) return;
    stopOpeningChat();
    activeRemotePeer = null;
    remotePeerState = null;
    lastEntriesSig = null;
    lastFetchedEntriesRev = null;
    lastRemoteEntriesRev = null;
    if (typeof lastBrainSig !== 'undefined') lastBrainSig = '';
    if (typeof remoteDeviceSettings !== 'undefined') remoteDeviceSettings = null;
    if (typeof lastRemoteSettingsSig !== 'undefined') lastRemoteSettingsSig = '';
    if (typeof resetWorkspaceToolsForDeviceSwitch === 'function') {
      resetWorkspaceToolsForDeviceSwitch();
    }
    $('chatNotice').textContent = '';
    syncRemoteChromeUi();
    if (uiState?.status?.active_session_id) {
      switchDraft(uiState.status.active_session_id);
    }
    refreshActiveSessionMeta();
    if (!opts.skipPoll && activeTab === 'agent' && lastCachedLocalEntries && lastCachedLocalSessionId === uiState?.status?.active_session_id) {
      renderChatEntries(lastCachedLocalEntries, { opened: true });
    }
    if (activeTab === 'brain' && typeof loadBrain === 'function') loadBrain(true);
    else if (activeTab === 'settings' && uiState && typeof renderSettings === 'function') renderSettings(uiState, true);
    if (isDrawerVisible() && !$('sessionSearchInput')?.value?.trim()) {
      renderSidebarFromCache();
    }
    if (!opts.skipPoll) pollOnce();
  }

  // Makes a device (null = this one) the target of the chat and the device tools.
  async function focusDevice(peer) {
    if ((activeRemotePeer?.id || '') === (peer?.id || '')) return;
    if (peer) await enterRemotePeerChat(peer, '', { keepDrawerOpen: true });
    else exitRemotePeerChat();
  }

  const WIDE_SIDEBAR_MQ = '(min-width: 960px)';
  let sidebarDockedOpen = (() => {
    try {
      const st = prefStorage();
      const v = st ? st.getItem('methings_sidebar_open') : null;
      return v === null ? true : v !== '0';
    } catch (_) {
      return true;
    }
  })();

  function isWideViewport() {
    try {
      return !!(window.matchMedia && window.matchMedia(WIDE_SIDEBAR_MQ).matches);
    } catch (_) {
      return false;
    }
  }

  function isDrawerVisible() {
    if (isWideViewport()) return sidebarDockedOpen;
    return !!$('drawerOverlay')?.classList.contains('open');
  }

  function syncActiveChatTitle(session) {
    if (session) activeSessionMeta = session;
    const titleEl = $('chatTitleText');
    const btn = $('chatTitleBtn');
    if (!titleEl) return;
    const raw = activeSessionMeta?.title;
    const label = (!raw || raw === 'New Chat') ? tr('new_chat_title') : raw;
    titleEl.textContent = label;
    if (btn) btn.style.visibility = activeTab === 'agent' ? 'visible' : 'hidden';
    syncRemoteChromeUi();
  }

  async function refreshActiveSessionMeta() {
    try {
      const data = await api('/sessions');
      if (!Array.isArray(data?.sessions)) return;
      const activeId = uiState?.status?.active_session_id;
      const found = data.sessions.find((s) => s.active || (activeId && s.id === activeId)) || data.sessions[0] || null;
      if (found) syncActiveChatTitle(found);
      const countEl = $('drawerSessionCount');
      if (countEl) {
        countEl.textContent = String(data.sessions.length);
        countEl.style.display = data.sessions.length ? 'inline-flex' : 'none';
      }
    } catch (_) {}
  }

  function closeStatusPopover() {
    const card = $('drawerStatusCard');
    const btn = $('btnDrawerStatusToggle');
    card?.classList.remove('expanded');
    btn?.setAttribute('aria-expanded', 'false');
  }

  function closeDeviceToolsPopover() {
    const pop = $('deviceToolsPopover');
    const btn = $('btnDeviceTools');
    pop?.classList.remove('expanded');
    btn?.setAttribute('aria-expanded', 'false');
  }

  function isDeviceActionAllowedForActivePeer(scopeReq) {
    if (!activeRemotePeer || scopeReq === 'any') return true;
    const sc = activeRemotePeer.scope || 'safe';
    if (sc === 'full') return true;
    if (sc === 'safe') return scopeReq === 'safe';
    return false;
  }

  // This controls the phone in the user's hand, even while a remote peer is open.
  function syncKeepScreenOn() {
    const row = $('keepScreenOnRow');
    const sw = $('btnKeepScreenOn');
    const b = bridge();
    if (!row || !sw) return;
    row.hidden = !b?.setKeepScreenOn;
    if (row.hidden) return;
    const on = !!b.isKeepScreenOn();
    sw.classList.toggle('on', on);
    sw.setAttribute('aria-checked', String(on));
  }

  function syncDeviceToolsPopover() {
    syncKeepScreenOn();
    const pop = $('deviceToolsPopover');
    const btn = $('btnDeviceTools');
    const isRemote = !!activeRemotePeer;
    const devName = isRemote
      ? (activeRemotePeer.name || activeRemotePeer.handle || activeRemotePeer.id)
      : ((uiState?.status?.device_name || '').trim() || 'me.things');
    const scope = isRemote ? (activeRemotePeer.scope || 'safe') : 'local';
    // Mirroring your own phone screen inside the Android app has no value;
    // show Screen only when viewing from a browser (!bridge()) or operating a remote peer.
    const hideLocalAndroidScreen = !!bridge() && !isRemote;

    if (pop) {
      pop.classList.toggle('is-remote', isRemote);
      const nameEl = $('dtpDevName');
      if (nameEl) nameEl.textContent = devName;
      const scopeEl = $('dtpScopePill');
      if (scopeEl) {
        if (!isRemote) {
          scopeEl.className = 'pill ok';
          scopeEl.textContent = tr('tools_scope_local');
        } else if (scope === 'full') {
          scopeEl.className = 'pill warn';
          scopeEl.textContent = 'Full';
        } else if (scope === 'safe') {
          scopeEl.className = 'pill info';
          scopeEl.textContent = 'Safe';
        } else {
          scopeEl.className = 'pill';
          scopeEl.textContent = 'Chat Only';
        }
      }
      const hintEl = $('dtpScopeHint');
      if (hintEl) {
        if (!isRemote) hintEl.textContent = tr('tools_hint_local');
        else if (scope === 'full') hintEl.textContent = tr('tools_hint_remote_full', { name: devName });
        else if (scope === 'safe') hintEl.textContent = tr('tools_hint_remote_safe', { name: devName });
        else hintEl.textContent = tr('tools_hint_remote_chat', { name: devName });
      }
      pop.querySelectorAll('[data-scope-req]').forEach((tile) => {
        const req = tile.dataset.scopeReq || 'full';
        const allowed = isDeviceActionAllowedForActivePeer(req);
        tile.disabled = !allowed;
        if (tile.dataset.drawerTool === 'screen') {
          tile.classList.toggle('hidden', hideLocalAndroidScreen);
        }
      });
    }
    document.querySelectorAll('#toolsMenuPopup [data-open-tool="screen"]').forEach((el) => {
      el.style.display = hideLocalAndroidScreen ? 'none' : '';
    });
    if (btn) {
      const hasActiveTool = (typeof mapOpen !== 'undefined' && mapOpen) || activeTab !== 'agent';
      btn.classList.toggle('active', hasActiveTool);
    }
  }

  function syncDrawerPanelIndicators(open) {
    const isOpen = !!open;
    document.body.classList.toggle('drawer-panel-open', isOpen);
    const btn = $('btnDrawer');
    if (btn) {
      btn.classList.toggle('active', isOpen);
      const label = tr(isOpen ? 'drawer_collapse_title' : 'drawer_expand_title');
      btn.title = label;
      btn.setAttribute('aria-label', label);
    }
  }

  function closeDrawerIfOverlay() {
    if (!isWideViewport()) {
      $('drawerOverlay')?.classList.remove('open');
      syncDrawerPanelIndicators(false);
    }
  }

  function syncDrawerLayout(refreshIfOpen = false) {
    const ov = $('drawerOverlay');
    if (!ov) return;
    if (isWideViewport()) {
      ov.classList.remove('open');
      ov.classList.toggle('dock-open', sidebarDockedOpen);
      document.body.classList.toggle('sidebar-open', sidebarDockedOpen);
      syncDrawerPanelIndicators(sidebarDockedOpen);
      if (refreshIfOpen && sidebarDockedOpen) {
        renderDrawerSessions($('sessionSearchInput')?.value || '');
      } else if (refreshIfOpen) {
        refreshActiveSessionMeta();
      }
    } else {
      ov.classList.remove('dock-open');
      document.body.classList.remove('sidebar-open');
      syncDrawerPanelIndicators(ov.classList.contains('open'));
      if (refreshIfOpen && !ov.classList.contains('open')) {
        refreshActiveSessionMeta();
      }
    }
  }

  function setSidebarDockedOpen(open) {
    const hadFocus = [$('btnDrawer'), $('btnDrawerCollapse')].includes(document.activeElement);
    sidebarDockedOpen = !!open;
    try {
      prefStorage()?.setItem('methings_sidebar_open', sidebarDockedOpen ? '1' : '0');
    } catch (_) {}
    syncDrawerLayout(sidebarDockedOpen);
    // The button that was used is gone now; keep the keyboard at the one that undoes it.
    if (hadFocus) $(sidebarDockedOpen ? 'btnDrawerCollapse' : 'btnDrawer')?.focus({ preventScroll: true });
    if (slamMapData && mapOpen && activeWsTab === 'map' && typeof redrawMainSlam === 'function') redrawMainSlam();
  }

  function sessionGroup(time, now = new Date()) {
    const start = new Date(now.getFullYear(), now.getMonth(), now.getDate());
    if (time >= start) return 'today';
    start.setDate(start.getDate() - 1);
    if (time >= start) return 'yesterday';
    start.setDate(start.getDate() - 6);
    return time >= start ? 'week' : 'earlier';
  }

  async function openLocalChat(sessionId, title = '') {
    const wasRemote = !!activeRemotePeer;
    if (wasRemote) exitRemotePeerChat({ skipPoll: true });
    if (activeTab !== 'agent') switchTab('agent');
    closeDrawerIfOverlay();
    const previousId = uiState?.status?.active_session_id || '';
    if (sessionId && sessionId === previousId && !openingChat && !wasRemote) return true;
    if (sessionId) {
      const known = (cachedLocalSessions || []).find((s) => s.id === sessionId);
      syncActiveChatTitle(known || { id: sessionId, title });
      switchDraft(sessionId);
      cachedLocalSessions = (cachedLocalSessions || []).map((s) => ({ ...s, active: s.id === sessionId }));
      if (isDrawerVisible() && !$('sessionSearchInput')?.value?.trim()) renderSidebarFromCache();
    }
    try {
      await openChat(sessionId ? '/sessions/switch' : '/sessions/new', sessionId);
      return true;
    } catch (err) {
      if (!activeRemotePeer && previousId) {
        switchDraft(previousId);
        if (recentChatEntries.has(previousId)) renderChatEntries(recentChatEntries.get(previousId), { opened: true });
      }
      if (isDrawerVisible()) renderDrawerSessions($('sessionSearchInput')?.value || '');
      else refreshActiveSessionMeta();
      pollOnce();
      await uiAlert(failureText(err));
      return false;
    }
  }

  async function changeSession(path, body, method, opts = {}) {
    try {
      if (activeRemotePeer && !opts.remotePeerId) {
        exitRemotePeerChat({ skipPoll: true });
      }
      if (!opts.keepTab && typeof switchTab === 'function' && activeTab !== 'agent') {
        switchTab('agent');
      }
      const prefix = opts.remotePeerId ? `/peer/${encodeURIComponent(opts.remotePeerId)}` : '';
      await checkedApi(prefix + path, body, method);
      if (!opts.keepDrawerOpen) closeDrawerIfOverlay();
      lastEntriesSig = null;
      lastRemoteEntriesRev = null;
      await pollOnce();
      if (opts.remotePeerId) {
        await fetchPeerSessions(opts.remotePeerId, true);
      } else if (isDrawerVisible()) {
        renderDrawerSessions($('sessionSearchInput')?.value || '');
      }
      return true;
    } catch (err) {
      await uiAlert(failureText(err));
      return false;
    }
  }

  const SVG_ACT_COPY = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><rect x="9" y="9" width="13" height="13" rx="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/></svg>`;
  const SVG_ACT_HANDOFF = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><line x1="22" y1="2" x2="11" y2="13"/><polygon points="22 2 15 22 11 13 2 9 22 2"/></svg>`;
  const SVG_ACT_EDIT = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M12 20h9"/><path d="M16.5 3.5a2.121 2.121 0 0 1 3 3L7 19l-4 1 1-4L16.5 3.5z"/></svg>`;
  const SVG_ACT_DEL = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/><path d="M10 11v6"/><path d="M14 11v6"/></svg>`;

  function buildExtendedMentionRef(session, peer = null) {
    const rawH = peer
      ? (peer.handle || peer.id || '').trim()
      : (uiState?.peers?.local_handle || 'local').trim();
    const cleanH = rawH.replace(/^@+/, '') || 'local';
    return `@${cleanH}#${session.id}`;
  }

  function copyExtendedMention(session, peer = null) {
    const ref = buildExtendedMentionRef(session, peer);
    try {
      if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
        navigator.clipboard.writeText(ref).catch(() => {});
      }
    } catch (_) {}
    const notice = $('chatNotice');
    if (notice) {
      notice.textContent = tr('session_copied_mention', { ref });
      setTimeout(() => { if (notice.textContent === tr('session_copied_mention', { ref })) notice.textContent = ''; }, 2400);
    }
    return ref;
  }

  function summonSessionInComposer(session, peer = null) {
    const rawH = peer
      ? (peer.handle || peer.id || '').trim()
      : (uiState?.peers?.local_handle || 'local').trim();
    const title = (!session.title || session.title === 'New Chat') ? tr('new_chat_title') : session.title;
    if (typeof addPendingSummon === 'function') {
      addPendingSummon({
        handle: rawH,
        peerId: peer ? peer.id : '',
        sessionId: session.id,
        sessionTitle: title,
        writeMode: 'readonly',
      });
    }
    if (typeof switchTab === 'function' && activeTab !== 'agent') switchTab('agent');
    closeDrawerIfOverlay();
    $('chatInput')?.focus();
  }

  async function deleteSessionDirectly(session, peer = null) {
    const title = (!session.title || session.title === 'New Chat') ? tr('new_chat_title') : session.title;
    if (!(await confirmDelete(title))) return false;
    const ok = await changeSession(`/sessions?id=${encodeURIComponent(session.id)}`, undefined, 'DELETE', {
      keepDrawerOpen: true,
      keepTab: true,
      remotePeerId: peer?.id || '',
    });
    if (ok) {
      forgetSession(peer ? `peer:${peer.id}:${session.id}` : session.id);
    }
    return ok;
  }

  function attachLongPress(el, onLongPress) {
    if (!el) return;
    let timer = null;
    let fired = false;
    el.addEventListener('touchstart', () => {
      fired = false;
      clearTimeout(timer);
      timer = setTimeout(() => {
        fired = true;
        onLongPress();
      }, 480);
    }, { passive: true });
    const cancel = () => { clearTimeout(timer); };
    el.addEventListener('touchmove', cancel, { passive: true });
    el.addEventListener('touchend', (ev) => {
      clearTimeout(timer);
      if (fired) {
        ev.preventDefault();
        fired = false;
      }
    });
    el.addEventListener('touchcancel', cancel);
    el.addEventListener('contextmenu', (ev) => {
      if (window.matchMedia && window.matchMedia('(pointer: coarse)').matches) {
        ev.preventDefault();
        onLongPress();
      }
    });
  }

  async function openSessionHandoffModal(session, sourcePeer = null) {
    const title = (!session.title || session.title === 'New Chat') ? tr('new_chat_title') : session.title;
    const allPeers = Array.isArray(uiState?.peers?.peers) ? uiState.peers.peers : [];
    const localDevName = (uiState?.status?.device_name || uiState?.peers?.local_device_name || '').trim();
    const localTargetLabel = localDevName ? `${tr('peer_local_this_device')} (${localDevName})` : tr('peer_local_this_device');
    const sourceLabel = sourcePeer
      ? `${sourcePeer.name || sourcePeer.handle || sourcePeer.id} (@${sourcePeer.handle || sourcePeer.id})`
      : localTargetLabel;

    const targets = [];
    if (sourcePeer) {
      targets.push({ id: '__local__', label: localTargetLabel, online: true, peer: null });
      for (const p of allPeers) {
        if (p.id === sourcePeer.id) continue;
        const lbl = `${p.name || p.handle || p.id}${p.online === true ? '' : ` (${tr('peer_offline')})`}`;
        targets.push({ id: p.id, label: lbl, online: p.online === true, peer: p });
      }
    } else {
      const sorted = [...allPeers].sort((a, b) => Number(b.online === true) - Number(a.online === true));
      for (const p of sorted) {
        const lbl = `${p.name || p.handle || p.id}${p.online === true ? '' : ` (${tr('peer_offline')})`}`;
        targets.push({ id: p.id, label: lbl, online: p.online === true, peer: p });
      }
    }

    if (!targets.length) {
      openModal(`
        <h3>${esc(tr('session_handoff_title'))}</h3>
        <p class="muted" style="font-size:13px;line-height:1.5">${esc(tr('session_handoff_no_peers'))}</p>
        <div class="btn-row"><button type="button" id="handoffClose" class="btn primary grow">${esc(tr('close'))}</button></div>
      `);
      $('handoffClose').onclick = closeModal;
      return;
    }

    const optsHtml = targets.map((t, idx) =>
      `<option value="${esc(t.id)}" ${idx === 0 ? 'selected' : ''}>${esc(t.label)}</option>`
    ).join('');

    openModal(`
      <h3>${esc(tr('session_handoff_title'))}</h3>
      <p class="muted" style="font-size:12px;line-height:1.45;margin:0 0 10px">${esc(tr('session_handoff_desc'))}</p>
      <div class="handoff-modal-meta">
        <div><strong>${esc(tr('session_handoff_from'))}:</strong> ${esc(sourceLabel)}</div>
        <div style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${esc(title)}</div>
        <div id="handoffPreviewMeta" class="muted" style="font-size:11px">${esc(tr('session_handoff_loading'))}</div>
      </div>
      <label>${esc(tr('session_handoff_target'))}
        <select id="handoffTargetSel" class="field">${optsHtml}</select>
      </label>
      <div style="font-size:12px;color:var(--ink-secondary);margin-top:8px">${esc(tr('session_handoff_mode'))}</div>
      <div class="handoff-mode-opts">
        <label class="handoff-mode-opt"><input type="radio" name="handoffMode" value="structured" checked><span>${esc(tr('session_handoff_mode_fast'))}</span></label>
        <label class="handoff-mode-opt"><input type="radio" name="handoffMode" value="ai"><span>${esc(tr('session_handoff_mode_ai'))}</span></label>
      </div>
      <div id="handoffArtWrap" style="display:none">
        <div style="font-size:12px;color:var(--ink-secondary);margin-top:4px">${esc(tr('session_handoff_artifacts'))}</div>
        <div id="handoffArtList" class="handoff-art-list"></div>
      </div>
      <label>${esc(tr('session_handoff_prompt'))}
        <textarea id="handoffInitPrompt" class="field" rows="2" placeholder="${esc(tr('session_handoff_prompt_ph'))}"></textarea>
      </label>
      <div id="handoffErr" class="ota-err-box" style="display:none;margin:6px 0"></div>
      <div class="btn-row" style="margin-top:10px">
        <button type="button" id="handoffCancel" class="btn outline">${esc(tr('cancel'))}</button>
        <button type="button" id="handoffSubmit" class="btn cyan grow">${uiIco('send', 13)}<span>${esc(tr('session_handoff_submit'))}</span></button>
      </div>
    `);

    $('handoffCancel').onclick = closeModal;
    let detectedArtifacts = [];
    const previewPrefix = sourcePeer ? `/peer/${encodeURIComponent(sourcePeer.id)}` : '';
    api(`${previewPrefix}/ui/sessions/handoff_preview?session_id=${encodeURIComponent(session.id)}`)
      .then((pv) => {
        const metaEl = $('handoffPreviewMeta');
        if (!metaEl) return;
        if (!pv || pv.ok === false) {
          metaEl.textContent = '';
          return;
        }
        const be = pv.source_backend ? ` · ${pv.source_backend}` : '';
        metaEl.textContent = `${pv.source_device_name || ''}${be}${pv.entry_count ? ` · ${pv.entry_count} entries` : ''}`;
        detectedArtifacts = Array.isArray(pv.artifacts) ? pv.artifacts : [];
        const wrap = $('handoffArtWrap');
        const listEl = $('handoffArtList');
        if (wrap && listEl && detectedArtifacts.length) {
          wrap.style.display = '';
          listEl.innerHTML = detectedArtifacts.map((a, idx) => `
            <label class="handoff-art-row">
              <input type="checkbox" data-handoff-art="${idx}" ${idx < 5 ? 'checked' : ''}>
              <span class="handoff-art-kind">${esc(a.kind || 'file')}</span>
              <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${esc(a.title || a.name || a.id || '')}</span>
            </label>
          `).join('');
        }
      })
      .catch(() => {
        const metaEl = $('handoffPreviewMeta');
        if (metaEl) metaEl.textContent = '';
      });

    $('handoffSubmit').onclick = async () => {
      const targetId = $('handoffTargetSel')?.value || '';
      if (!targetId) return;
      const modeEl = document.querySelector('input[name="handoffMode"]:checked');
      const aiSummary = modeEl?.value === 'ai';
      const initialPrompt = ($('handoffInitPrompt')?.value || '').trim();
      const selectedArts = [];
      document.querySelectorAll('[data-handoff-art]').forEach((cb) => {
        if (cb.checked) {
          const item = detectedArtifacts[Number(cb.dataset.handoffArt)];
          if (item) selectedArts.push(item);
        }
      });
      const submitBtn = $('handoffSubmit');
      const errEl = $('handoffErr');
      if (errEl) { errEl.style.display = 'none'; errEl.textContent = ''; }
      if (submitBtn) {
        submitBtn.disabled = true;
        submitBtn.innerHTML = `<span>${esc(tr('session_handoff_sending'))}</span>`;
      }
      try {
        const res = await checkedApi('/ui/sessions/handoff', {
          source_peer_id: sourcePeer ? sourcePeer.id : '',
          target_peer_id: targetId,
          session_id: session.id,
          ai_summary: aiSummary,
          include_artifacts: selectedArts,
          initial_prompt: initialPrompt,
          switch_to: true,
        });
        if (targetId === '__local__') {
          closeModal();
          if (activeRemotePeer) exitRemotePeerChat({ skipPoll: true });
          if (typeof switchTab === 'function' && activeTab !== 'agent') switchTab('agent');
          closeDrawerIfOverlay();
          lastEntriesSig = null;
          await pollOnce();
          if (isDrawerVisible()) renderDrawerSessions($('sessionSearchInput')?.value || '');
          const notice = $('chatNotice');
          if (notice) {
            const msg = tr('session_handoff_done_local');
            notice.textContent = msg;
            setTimeout(() => { if (notice.textContent === msg) notice.textContent = ''; }, 3200);
          }
          return;
        }
        const targetObj = targets.find((t) => t.id === targetId);
        const peerObj = targetObj?.peer || allPeers.find((p) => p.id === targetId);
        const peerName = peerObj?.name || peerObj?.handle || targetId;
        fetchPeerSessions(targetId, true);
        openModal(`
          <h3>${esc(tr('session_handoff_title'))}</h3>
          <p style="font-size:13px;line-height:1.5;margin:0 0 12px">${esc(tr('session_handoff_done_peer', { name: peerName }))}</p>
          <div class="btn-row">
            <button type="button" id="handoffDoneClose" class="btn outline">${esc(tr('close'))}</button>
            ${peerObj ? `<button type="button" id="handoffDoneOpen" class="btn cyan grow">${esc(tr('session_handoff_open_peer', { name: peerName }))}</button>` : ''}
          </div>
        `);
        $('handoffDoneClose').onclick = closeModal;
        if ($('handoffDoneOpen') && peerObj) {
          $('handoffDoneOpen').onclick = () => {
            closeModal();
            collapsedDeviceGroups[peerObj.id] = false;
            enterRemotePeerChat(peerObj, res.new_session_id || '');
          };
        }
      } catch (err) {
        if (errEl) {
          errEl.textContent = failureText(err);
          errEl.style.display = '';
        }
        if (submitBtn) {
          submitBtn.disabled = false;
          submitBtn.innerHTML = `${uiIco('send', 13)}<span>${esc(tr('session_handoff_submit'))}</span>`;
        }
      }
    };
  }

  function sessionMenu(session, peer = null) {
    const title = session.title || tr('new_chat_title');
    const canDelete = !peer || peer.scope === 'full';
    const prefix = peer ? `/peer/${encodeURIComponent(peer.id)}` : '';
    const refStr = buildExtendedMentionRef(session, peer);
    const handoffLbl = peer ? tr('session_handoff_pull_btn') : tr('session_handoff_btn');
    openModal(`
      <h3>${esc(tr('actions'))}</h3>
      <div class="btn-row" style="margin-bottom:8px">
        <button type="button" id="sessionCopyRef" class="btn outline grow" title="${esc(refStr)}">${esc(tr('session_copy_mention'))}</button>
        <button type="button" id="sessionSummonBtn" class="btn outline grow">${esc(tr('session_summon_btn'))}</button>
      </div>
      <div class="btn-row" style="margin-bottom:10px">
        <button type="button" id="sessionHandoffBtn" class="btn outline grow ico-send">${uiIco('send', 13)}<span>${esc(handoffLbl)}</span></button>
      </div>
      <div class="muted" style="font-family:var(--font-mono);font-size:11px;margin-bottom:10px;word-break:break-all">${esc(refStr)}</div>
      <label>${esc(tr('rename'))}<input id="sessionTitle" class="field" maxlength="80" value="${esc(title)}"></label>
      <div class="btn-row">
        ${canDelete ? `<button id="sessionDelete" class="btn outline" style="color:var(--red)">${esc(tr('delete'))}</button>` : ''}
        <button id="sessionCancel" class="btn outline">${esc(tr('cancel'))}</button>
        <button id="sessionSave" class="btn primary grow">${esc(tr('save'))}</button>
      </div>`);
    $('sessionCopyRef').onclick = () => { copyExtendedMention(session, peer); closeModal(); };
    $('sessionSummonBtn').onclick = () => { closeModal(); summonSessionInComposer(session, peer); };
    $('sessionHandoffBtn').onclick = () => { closeModal(); openSessionHandoffModal(session, peer); };
    $('sessionCancel').onclick = closeModal;
    $('sessionSave').onclick = async () => {
      const name = $('sessionTitle').value.trim();
      if (!name) return;
      try {
        await checkedApi(`${prefix}/sessions/rename`, { id: session.id, title: name });
        closeModal();
        if (peer) {
          await fetchPeerSessions(peer.id, true);
          if (activeRemotePeer?.id === peer.id) {
            syncActiveChatTitle({ ...session, title: name });
          }
        } else {
          renderDrawerSessions($('sessionSearchInput')?.value || '');
        }
      } catch (err) { await uiAlert(failureText(err)); }
    };
    if ($('sessionDelete')) {
      $('sessionDelete').onclick = async () => {
        if (await deleteSessionDirectly(session, peer)) {
          closeModal();
        }
      };
    }
  }

  function renderLocalSessionsHtml(sessions) {
    let previous = '';
    const runningIds = Array.isArray(uiState?.status?.running_session_ids) ? uiState.status.running_session_ids : [];
    const runningSet = new Set(runningIds);
    const hasPeers = Array.isArray(uiState?.peers?.peers) && uiState.peers.peers.length > 0;
    return sessions.map((session, i) => {
      const group = sessionGroup(session.updated_at_ms);
      const heading = group === previous ? '' : `<div class="section-label">${esc(tr(group))}</div>`;
      previous = group;
      const cli = CLIS.find(c => c.id === session.cli);
      const model = session.model || tr('default_model');
      const isActive = !activeRemotePeer && !!session.active;
      const isSessRunning = !!session.running || runningSet.has(session.id) || (isActive && !!uiState?.status?.running && !runningIds.length);
      return `${heading}<div class="sess-item ${isActive ? 'active' : ''} ${isSessRunning ? 'running' : ''}" data-local-row="${i}" data-session-id="${esc(session.id)}">
        <button class="sess-main" data-session="${i}">
          <span class="sess-info">
            <span class="sess-title sess-title-row">${isSessRunning ? `<span class="sess-run-dot" title="${esc(tr('running_dots'))}" aria-label="${esc(tr('running_dots'))}"></span>` : ''}<span class="sess-title-text">${esc(session.title === 'New Chat' ? tr('new_chat_title') : session.title)}</span></span>
            <small>${cli ? esc(cli.short + ' · ' + model) : esc(new Date(session.updated_at_ms).toLocaleDateString())}</small>
          </span>
        </button>
        <div class="drawer-item-actions">
          ${hasPeers ? `<button type="button" class="mono-act-btn" data-handoff-local="${i}" title="${esc(tr('session_handoff_btn'))}" aria-label="${esc(tr('session_handoff_btn'))}">${SVG_ACT_HANDOFF}</button>` : ''}
          <button type="button" class="mono-act-btn" data-copy-local="${i}" title="${esc(tr('session_copy_mention'))}" aria-label="${esc(tr('session_copy_mention'))}">${SVG_ACT_COPY}</button>
          <button type="button" class="mono-act-btn" data-actions="${i}" title="${esc(tr('rename'))}" aria-label="${esc(tr('actions'))}">${SVG_ACT_EDIT}</button>
          <button type="button" class="mono-act-btn danger" data-del-local="${i}" title="${esc(tr('delete'))}" aria-label="${esc(tr('delete'))}">${SVG_ACT_DEL}</button>
        </div>
      </div>`;
    }).join('');
  }

  function syncRunningSessionIndicators(st) {
    if (!st || !st.status) return;
    const runningIds = Array.isArray(st.status.running_session_ids) ? st.status.running_session_ids : [];
    const activeSid = st.status.active_session_id || '';
    const sig = JSON.stringify([runningIds, !!st.status.running, activeSid]);
    if (sig === lastRunningSessionsSig) return;
    lastRunningSessionsSig = sig;
    const runningSet = new Set(runningIds);
    if (Array.isArray(cachedLocalSessions) && cachedLocalSessions.length) {
      cachedLocalSessions = cachedLocalSessions.map((s) => ({
        ...s,
        active: activeSid ? s.id === activeSid : !!s.active,
        running: runningSet.has(s.id) || (!runningIds.length && !!st.status.running && s.id === activeSid),
      }));
      if (isDrawerVisible() && !$('sessionSearchInput')?.value?.trim()) {
        renderSidebarFromCache();
      }
    }
  }

  function bindLocalSessionActions(list, localSessions) {
    list.querySelectorAll('[data-session]').forEach((b) => {
      const s = localSessions[Number(b.dataset.session)];
      b.onclick = () => openLocalChat(s.id, s.title);
      attachLongPress(b, () => sessionMenu(s, null));
    });
    list.querySelectorAll('[data-handoff-local]').forEach((b) => {
      b.onclick = (ev) => {
        ev.stopPropagation();
        openSessionHandoffModal(localSessions[Number(b.dataset.handoffLocal)], null);
      };
    });
    list.querySelectorAll('[data-copy-local]').forEach((b) => {
      b.onclick = (ev) => {
        ev.stopPropagation();
        copyExtendedMention(localSessions[Number(b.dataset.copyLocal)], null);
      };
    });
    list.querySelectorAll('[data-actions]').forEach((b) => {
      b.onclick = (ev) => {
        ev.stopPropagation();
        sessionMenu(localSessions[Number(b.dataset.actions)], null);
      };
    });
    list.querySelectorAll('[data-del-local]').forEach((b) => {
      b.onclick = (ev) => {
        ev.stopPropagation();
        deleteSessionDirectly(localSessions[Number(b.dataset.delLocal)], null);
      };
    });
  }

  function renderSidebarFromCache() {
    const list = $('sessionsList');
    if (!list) return;
    const localSessions = cachedLocalSessions || [];
    const peers = Array.isArray(uiState?.peers?.peers) ? uiState.peers.peers : [];
    const localDevName = (uiState?.status?.device_name || uiState?.peers?.local_device_name || '').trim();
    const localTitle = localDevName ? `${tr('peer_local_this_device')} (${localDevName})` : tr('peer_local_this_device');

    if (!peers.length) {
      list.innerHTML = renderLocalSessionsHtml(localSessions);
      bindLocalSessionActions(list, localSessions);
      return;
    }

    const localCollapsed = !!collapsedDeviceGroups.local;
    let html = `
      <div class="dev-group ${localCollapsed ? 'collapsed' : ''}" data-dev-group="local">
        <div class="dev-head" data-dev-toggle="local">
          <span class="dev-chev">▾</span>
          <span class="dev-dot local"></span>
          <span class="dev-name">${esc(localTitle)}</span>
          <button type="button" class="dev-add" data-dev-new="local" title="${esc(tr('new_chat_title'))}">＋</button>
        </div>
        <div class="dev-items">
          ${renderLocalSessionsHtml(localSessions)}
        </div>
      </div>
      <div class="sb-peer-divider">${esc(tr('peer_remote_devices'))}</div>
    `;

    for (const p of peers) {
      const online = p.online === true;
      const isCollapsed = collapsedDeviceGroups[p.id] !== undefined ? !!collapsedDeviceGroups[p.id] : !online;
      const cache = remotePeerSessionsCache[p.id] || { sessions: [], loading: false, error: '', fetchedAt: 0 };
      const viaBadge = online
        ? `<span class="dev-badge ${p.via === 'lan' || p.lan_available ? 'lan' : ''}">${p.via === 'lan' || p.lan_available ? 'LAN' : 'Mesh'}</span>`
        : `<span class="dev-badge">${esc(tr('peer_offline'))}</span>`;
      const peerSessions = cache.sessions || [];
      let itemsHtml = '';
      if (cache.loading && !peerSessions.length) {
        itemsHtml = `<div class="dev-empty">${esc(tr('peer_loading_chats'))}</div>`;
      } else if (peerSessions.length) {
        itemsHtml = peerSessions.map((s, si) => {
          const isCur = activeRemotePeer?.id === p.id && (
            (activeRemotePeer.sessionId && activeRemotePeer.sessionId === s.id) ||
            (!activeRemotePeer.sessionId && s.active)
          );
          const peerRunningIds = Array.isArray(remotePeerState?.running_session_ids) ? remotePeerState.running_session_ids : [];
          const isPeerRunning = !!s.running || (activeRemotePeer?.id === p.id && (
            peerRunningIds.includes(s.id) || (!!remotePeerState?.running && remotePeerState?.active_session_id === s.id)
          ));
          const cli = CLIS.find(c => c.id === s.cli);
          const subText = cli ? `${cli.short}${s.model ? ' · ' + s.model : ''}` : (s.updated_at_ms ? new Date(s.updated_at_ms).toLocaleDateString() : '');
          const canDel = p.scope === 'full';
          return `<div class="sess-item remote ${isCur ? 'active' : ''}">
            <button class="sess-main" data-peer-id="${esc(p.id)}" data-peer-sidx="${si}">
              <span class="sess-info">
                <span class="sess-title" style="display:flex;align-items:center;gap:6px">${isPeerRunning ? '<span class="sess-run-dot"></span>' : ''}<span style="overflow:hidden;text-overflow:ellipsis">${esc(!s.title || s.title === 'New Chat' ? tr('new_chat_title') : s.title)}</span></span>
                ${subText ? `<small>${esc(subText)}</small>` : ''}
              </span>
            </button>
            <div class="drawer-item-actions">
              <button type="button" class="mono-act-btn" data-peer-handoff-id="${esc(p.id)}" data-peer-handoff-sidx="${si}" title="${esc(tr('session_handoff_pull_btn'))}" aria-label="${esc(tr('session_handoff_pull_btn'))}">${SVG_ACT_HANDOFF}</button>
              <button type="button" class="mono-act-btn" data-peer-copy-id="${esc(p.id)}" data-peer-copy-sidx="${si}" title="${esc(tr('session_copy_mention'))}" aria-label="${esc(tr('session_copy_mention'))}">${SVG_ACT_COPY}</button>
              <button type="button" class="mono-act-btn" data-peer-act-id="${esc(p.id)}" data-peer-act-sidx="${si}" title="${esc(tr('rename'))}" aria-label="${esc(tr('actions'))}">${SVG_ACT_EDIT}</button>
              ${canDel ? `<button type="button" class="mono-act-btn danger" data-peer-del-id="${esc(p.id)}" data-peer-del-sidx="${si}" title="${esc(tr('delete'))}" aria-label="${esc(tr('delete'))}">${SVG_ACT_DEL}</button>` : ''}
            </div>
          </div>`;
        }).join('');
      } else if (cache.error || !online) {
        itemsHtml = `<div class="dev-empty">${esc(tr('peer_offline_tap'))}</div>`;
      } else {
        itemsHtml = `<div class="dev-empty">${esc(tr('peer_no_chats'))}</div>`;
      }

      html += `
        <div class="dev-group ${isCollapsed ? 'collapsed' : ''}" data-dev-group="${esc(p.id)}">
          <div class="dev-head" data-dev-toggle="${esc(p.id)}">
            <span class="dev-chev">▾</span>
            <span class="dev-dot ${online ? 'online' : 'offline'}"></span>
            <span class="dev-name">${esc(p.name || p.handle || p.id)}</span>
            ${viaBadge}
            ${online ? `<button type="button" class="dev-add" data-dev-new="${esc(p.id)}" title="${esc(tr('peer_new_chat_title', { name: p.name || p.handle || p.id }))}">＋</button>` : ''}
          </div>
          <div class="dev-items">${itemsHtml}</div>
        </div>
      `;
    }

    list.innerHTML = html;

    list.querySelectorAll('[data-dev-toggle]').forEach((h) => {
      h.onclick = (ev) => {
        if (ev.target.closest('[data-dev-new]')) return;
        const gid = h.dataset.devToggle;
        const p = peers.find((x) => x.id === gid);
        const curCollapsed = collapsedDeviceGroups[gid] !== undefined
          ? !!collapsedDeviceGroups[gid]
          : (gid !== 'local' && p && p.online !== true);
        collapsedDeviceGroups[gid] = !curCollapsed;
        renderSidebarFromCache();
        if (!collapsedDeviceGroups[gid] && gid !== 'local') {
          fetchPeerSessions(gid, true);
        }
      };
    });
    list.querySelectorAll('[data-dev-new]').forEach((b) => {
      b.onclick = (ev) => {
        ev.stopPropagation();
        const gid = b.dataset.devNew;
        if (gid === 'local') {
          collapsedDeviceGroups.local = false;
          openLocalChat('');
          return;
        }
        const p = peers.find((x) => x.id === gid);
        if (p) {
          collapsedDeviceGroups[p.id] = false;
          enterRemotePeerChat(p, '', { createNew: true });
        }
      };
    });
    bindLocalSessionActions(list, localSessions);
    list.querySelectorAll('[data-peer-id]').forEach((b) => {
      const p = peers.find((x) => x.id === b.dataset.peerId);
      const s = remotePeerSessionsCache[b.dataset.peerId]?.sessions?.[Number(b.dataset.peerSidx)];
      b.onclick = () => { if (p && s) enterRemotePeerChat(p, s.id); };
      if (p && s) attachLongPress(b, () => sessionMenu(s, p));
    });
    list.querySelectorAll('[data-peer-handoff-id]').forEach((b) => {
      b.onclick = (ev) => {
        ev.stopPropagation();
        const p = peers.find((x) => x.id === b.dataset.peerHandoffId);
        const s = remotePeerSessionsCache[b.dataset.peerHandoffId]?.sessions?.[Number(b.dataset.peerHandoffSidx)];
        if (p && s) openSessionHandoffModal(s, p);
      };
    });
    list.querySelectorAll('[data-peer-copy-id]').forEach((b) => {
      b.onclick = (ev) => {
        ev.stopPropagation();
        const p = peers.find((x) => x.id === b.dataset.peerCopyId);
        const s = remotePeerSessionsCache[b.dataset.peerCopyId]?.sessions?.[Number(b.dataset.peerCopySidx)];
        if (p && s) copyExtendedMention(s, p);
      };
    });
    list.querySelectorAll('[data-peer-act-id]').forEach((b) => {
      b.onclick = (ev) => {
        ev.stopPropagation();
        const p = peers.find((x) => x.id === b.dataset.peerActId);
        const s = remotePeerSessionsCache[b.dataset.peerActId]?.sessions?.[Number(b.dataset.peerActSidx)];
        if (p && s) sessionMenu(s, p);
      };
    });
    list.querySelectorAll('[data-peer-del-id]').forEach((b) => {
      b.onclick = (ev) => {
        ev.stopPropagation();
        const p = peers.find((x) => x.id === b.dataset.peerDelId);
        const s = remotePeerSessionsCache[b.dataset.peerDelId]?.sessions?.[Number(b.dataset.peerDelSidx)];
        if (p && s) deleteSessionDirectly(s, p);
      };
    });
  }

  async function renderDrawerSessions(searchQuery = '') {
    const request = ++drawerRequest;
    const list = $('sessionsList');
    if (!list) return;
    const q = searchQuery.trim();
    if (q) {
      list.innerHTML = `<p class="muted" style="font-size:12px">${esc(tr('searching'))}</p>`;
      try {
        const res = await api(`/sessions/search?q=${encodeURIComponent(q)}`);
        if (request !== drawerRequest) return;
        const hits = res.results || [];
        if (!hits.length) {
          list.innerHTML = `<p class="muted" style="font-size:12px">${esc(tr('no_results', { q }))}</p>`;
          return;
        }
        list.innerHTML = hits.map((h) => `
          <div class="search-hit" data-sid="${esc(h.session_id)}">
            <div style="display:flex;justify-content:space-between;gap:6px;font-size:11px">
              <strong style="color:var(--cyan);overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${esc(h.session_title || 'Chat')}</strong>
              <span class="muted">${esc(h.sender || h.role)}</span>
            </div>
            <div style="font-size:12px;color:var(--ink);line-height:1.4">${esc(h.snippet || '')}</div>
          </div>
        `).join('');
        list.querySelectorAll('.search-hit').forEach((el) => {
          el.onclick = () => openLocalChat(el.dataset.sid, el.querySelector('strong')?.textContent || '');
        });
      } catch (err) {
        if (request !== drawerRequest) return;
        list.innerHTML = `<p class="muted" style="color:var(--red)">${esc(err.message || err)}</p>`;
      }
      return;
    }
    let data;
    try {
      data = await api('/sessions');
      if (!Array.isArray(data.sessions)) throw new Error();
    } catch (err) {
      if (request === drawerRequest) list.textContent = failureText(err);
      return;
    }
    if (request !== drawerRequest) return;
    cachedLocalSessions = data.sessions;
    const countEl = $('drawerSessionCount');
    if (countEl) {
      countEl.textContent = String(data.sessions.length);
      countEl.style.display = data.sessions.length ? 'inline-flex' : 'none';
    }
    if (!activeRemotePeer) {
      const activeId = uiState?.status?.active_session_id;
      const activeSess = data.sessions.find((s) => s.active || (activeId && s.id === activeId)) || data.sessions[0] || null;
      if (activeSess) syncActiveChatTitle(activeSess);
    }
    renderSidebarFromCache();

    // Lazily load session lists for online expanded me.me peers
    const peers = Array.isArray(uiState?.peers?.peers) ? uiState.peers.peers : [];
    for (const p of peers) {
      const online = p.online === true;
      const isCollapsed = collapsedDeviceGroups[p.id] !== undefined ? !!collapsedDeviceGroups[p.id] : !online;
      if (online && !isCollapsed) {
        fetchPeerSessions(p.id, false);
      }
    }
  }
  function syncDrawerFooterControls() {
    const resolved = resolveTheme(uiPrefsState.theme);
    const sunIco = $('drawerThemeSun');
    const moonIco = $('drawerThemeMoon');
    if (sunIco && moonIco) {
      sunIco.classList.toggle('hidden', resolved !== 'light');
      moonIco.classList.toggle('hidden', resolved === 'light');
    }
    const langBtn = $('btnDrawerLang');
    if (langBtn) {
      langBtn.textContent = currentLang() === 'ja' ? 'JA' : 'EN';
    }
    const voiceBtn = $('btnDrawerVoice');
    const mainVoice = $('btnVoiceChat');
    if (voiceBtn && mainVoice) {
      voiceBtn.classList.toggle('live', mainVoice.classList.contains('live'));
    }
  }

  function syncDrawerInfo(st) {
    if (!st || !st.status) return;
    syncDrawerFooterControls();

    // When actively connected to a remote me.me peer, switch the right-side status cluster
    // and floating status popover to show THAT remote device's status in the exact same style!
    const rp = (typeof activeRemotePeer !== 'undefined' && activeRemotePeer)
      ? activeRemotePeer
      : null;
    if (rp) {
      const rs = remotePeerState || {};
      const rRunning = !!rs.running;
      const rReady = rs.ok ? !!rs.agent_ready : true;
      const rBatPct = typeof rs.battery_pct === 'number' ? rs.battery_pct : null;
      const rCharging = !!rs.charging;
      const rNetConn = typeof rs.network_connected === 'boolean' ? rs.network_connected : null;
      const rNetTr = rs.network_transport || '';
      const rLinux = typeof rs.linux_ready === 'boolean' ? rs.linux_ready : null;
      const rAdb = typeof rs.adb_ready === 'boolean' ? rs.adb_ready : null;
      const rCliObj = CLIS.find((c) => c.id === rs.selected_cli);
      const rCliStr = rCliObj ? (rCliObj.short + (rs.selected_model ? ' · ' + rs.selected_model : '')) : (rs.selected_cli || '');
      const viaLbl = rp.via === 'lan' ? 'LAN' : 'Mesh';
      const scopeLbl = rp.scope === 'full' ? 'Full' : (rp.scope === 'chat_only' ? 'Chat' : 'Safe');
      const rSig = JSON.stringify(['remote', rp.id, rp.name, rp.handle, viaLbl, scopeLbl, rRunning, rReady, rs.status_text, rs.app_version, rBatPct, rCharging, rNetConn, rNetTr, rLinux, rs.backend, rAdb, rCliStr, currentLang()]);
      if (rSig === lastDrawerInfoSig) return;
      lastDrawerInfoSig = rSig;
      const toolsBadge = $('deviceToolsBadge');
      if (toolsBadge) toolsBadge.classList.remove('visible');
      const dBadge = $('drawerSettingsBadge');
      if (dBadge) dBadge.classList.remove('visible');

      const devNameEl = $('drawerDevName');
      if (devNameEl) devNameEl.textContent = rp.name || rp.handle || rp.id;
      const devVerEl = $('drawerDevVer');
      if (devVerEl) {
        const verParts = [];
        if (rp.handle) verParts.push('@' + rp.handle);
        if (rs.app_version) verParts.push('v' + rs.app_version);
        devVerEl.textContent = verParts.join(' · ');
      }
      const dot = $('drawerStatusDot');
      if (dot) {
        dot.classList.toggle('busy', rRunning);
        dot.style.background = (!rRunning && !rReady) ? 'var(--amber)' : '';
      }
      const pill = $('drawerStatePill');
      if (pill) {
        pill.style.display = 'inline-flex';
        pill.className = 'pill ' + (rRunning ? 'info' : (rReady ? 'ok' : 'warn'));
        pill.textContent = rRunning ? (rs.status_text || tr('running_dots')) : (rReady ? tr('ready_label') : tr('setup_needed'));
      }
      const stopBtn = $('btnDrawerStop');
      if (stopBtn) stopBtn.style.display = rRunning ? 'inline-flex' : 'none';
      const topUpd = $('btnTopUpdate');
      if (topUpd) topUpd.style.display = 'none';
      const updBar = $('btnDrawerUpdates');
      if (updBar) updBar.style.display = 'none';

      const chips = [];
      const icons = [];
      const makeRow = (cls, label, val) =>
        `<div class="drawer-chip ${cls}"><span class="drawer-chip-left"><span class="drawer-chip-dot"></span><span>${esc(label)}</span></span><span class="drawer-chip-val">${esc(val)}</span></div>`;

      chips.push(makeRow('info', tr('peer_row_link'), `${viaLbl} · ${scopeLbl}`));

      if (rBatPct !== null && rBatPct >= 0) {
        const cls = rCharging ? 'ok' : (rBatPct <= 15 ? 'danger' : (rBatPct <= 25 ? 'warn' : 'ok'));
        const batShort = `${rBatPct}%${rCharging ? '+' : ''}`;
        const batVal = rCharging ? `${rBatPct}% ${tr('drawer_charging')}` : `${rBatPct}%`;
        chips.push(makeRow(cls, tr('drawer_row_battery'), batVal));
        icons.push(`<span class="st-ico ${cls}" title="${esc((rp.name || '') + ' ' + batVal)}"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><rect x="1" y="6" width="18" height="12" rx="2"/><line x1="23" y1="13" x2="23" y2="11"/>${rCharging ? '<polyline points="11 9 8 12 12 12 9 15"/>' : ''}</svg><span class="st-pct">${esc(batShort)}</span></span>`);
      }
      if (rNetConn !== null) {
        const netLabel = !rNetConn
          ? tr('drawer_net_off')
          : (rNetTr === 'cellular' ? tr('drawer_net_cell')
            : rNetTr === 'ethernet' ? tr('drawer_net_eth')
            : rNetTr === 'vpn' ? tr('drawer_net_vpn')
            : tr('drawer_net_wifi'));
        const netCls = rNetConn ? 'ok' : 'warn';
        chips.push(makeRow(netCls, tr('drawer_row_network'), netLabel));
        icons.unshift(`<span class="st-ico ${netCls}" title="${esc(netLabel)}">${rNetConn
          ? '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M5 12.55a11 11 0 0 1 14.08 0"/><path d="M1.42 9a16 16 0 0 1 21.16 0"/><path d="M8.53 16.11a6 6 0 0 1 6.95 0"/><line x1="12" y1="20" x2="12.01" y2="20"/></svg>'
          : '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><line x1="1" y1="1" x2="23" y2="23"/><path d="M16.72 11.06A10.94 10.94 0 0 1 19 12.55"/><path d="M5 12.55a10.94 10.94 0 0 1 5.17-2.39"/><line x1="12" y1="20" x2="12.01" y2="20"/></svg>'
        }</span>`);
      }
      if (rAdb !== null) {
        const adbVal = rAdb ? tr('drawer_state_connected') : tr('drawer_state_off');
        chips.push(makeRow(rAdb ? 'ok' : 'dim', tr('drawer_row_adb'), adbVal));
        icons.unshift(`<span class="st-ico ${rAdb ? 'ok' : 'dim'}" title="ADB: ${esc(adbVal)}"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71"/><path d="M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71"/></svg></span>`);
      }
      if (rLinux !== null) {
        const lVal = rs.backend === 'linux_terminal' ? 'AVF' : tr(rLinux ? 'drawer_state_on' : 'drawer_state_off');
        chips.push(makeRow(rLinux ? 'ok' : 'warn', tr('drawer_row_linux'), lVal));
        icons.unshift(`<span class="st-ico ${rLinux ? 'ok' : 'warn'}" title="Linux: ${esc(lVal)}"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><polyline points="4 17 10 11 4 5"/><line x1="12" y1="19" x2="20" y2="19"/></svg></span>`);
      }
      icons.unshift(`<span class="st-ico ${rp.via === 'lan' ? 'ok' : 'cyan'}" title="${esc(viaLbl)}"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"/><line x1="2" y1="12" x2="22" y2="12"/><path d="M12 2a15.3 15.3 0 0 1 4 10 15.3 15.3 0 0 1-4 10 15.3 15.3 0 0 1-4-10 15.3 15.3 0 0 1 4-10z"/></svg></span>`);

      const summaryEl = $('drawerStatusSummary');
      if (summaryEl) summaryEl.innerHTML = icons.join('');
      const chipsWrap = $('drawerStatusChips');
      if (chipsWrap) chipsWrap.innerHTML = chips.join('');

      const rAgIcon = $('drawerAgentIcon');
      const rAgName = $('drawerAgentName');
      const rAgModel = $('drawerAgentModel');
      const rAuthed = Array.isArray(rs.authenticated_clis) ? rs.authenticated_clis : (rs.selected_cli ? [rs.selected_cli] : []);
      const rCliObjSafe = rCliObj || CLIS[0];
      const rModStr = rs.selected_model || rs.selected_models?.[rCliObjSafe.id] || tr('default_model');
      if (rAgIcon) rAgIcon.src = rCliObjSafe.icon;
      if (rAgName) rAgName.textContent = rReady ? rCliObjSafe.short : tr('setup_needed');
      if (rAgModel) {
        rAgModel.textContent = rReady
          ? (rModStr + (rAuthed.includes(rCliObjSafe.id) ? '' : ' · ' + tr('not_signed_in_pill')))
          : tr('drawer_setup_action');
      }
      return;
    }

    const t = st.termux || {};
    const p = st.permissions || {};
    const bat = st.battery || null;
    const net = st.network || null;
    const adb = st.adb || null;
    const rl = st.relay || null;
    const rem = st.remote || null;
    const slam = st.slam || null;
    const running = !!st.status.running;
    const agentReady = typeof isAgentReady === 'function' ? isAgentReady(st) : false;
    const authedList = t.authenticated_clis || [];
    const effCliId = t.selected_cli;
    const cliObj = CLIS.find((c) => c.id === effCliId) || CLIS[0];
    const model = t.selected_models?.[effCliId] || tr('default_model');
    const cliUpdCount = Object.values(t.cli_updates || {}).filter((u) => u && u.has_update).length;
    const appHasUpd = !!(typeof appUpdateInfo !== 'undefined' && appUpdateInfo && appUpdateInfo.has_update);
    const totalUpd = cliUpdCount + (appHasUpd ? 1 : 0);
    const missing = [p.accessibility, p.notifications, p.camera, p.location, p.battery, p.post_notifications, p.overlay, (t.base_ubuntu_ready && authedList.length > 0)].filter(x => !x).length;

    const isWeb = !bridge();
    const sig = JSON.stringify({
      isWeb,
      dev: st.status.device_name || '',
      ver: st.status.app_version || '',
      running,
      agentReady,
      cli: effCliId,
      model,
      authed: authedList.includes(effCliId),
      bat: isWeb && bat ? [bat.level_pct, bat.charging] : null,
      net: isWeb && net ? [net.connected, net.transport, net.lan_ip] : null,
      linux: [t.backend, !!(t.linux_ready || t.base_ubuntu_ready)],
      adb: adb ? [!!adb.ready, !!adb.enabled] : null,
      rl: rl ? !!rl.connected : false,
      rem: rem ? !!rem.enabled : false,
      slam: slam ? !!slam.running : false,
      totalUpd,
      missing,
      lang: currentLang(),
    });
    if (sig === lastDrawerInfoSig) return;
    lastDrawerInfoSig = sig;

    const devNameStr = (st.status.device_name || '').trim();
    const devNameEl = $('drawerDevName');
    if (devNameEl) devNameEl.textContent = devNameStr || 'me.things';
    const brandDevEl = $('drawerBrandDev');
    if (brandDevEl) brandDevEl.textContent = devNameStr;
    const devVerEl = $('drawerDevVer');
    if (devVerEl) devVerEl.textContent = st.status.app_version ? `v${st.status.app_version}` : '';
    const dot = $('drawerStatusDot');
    if (dot) {
      dot.classList.toggle('busy', running);
      dot.style.background = (!running && !agentReady) ? 'var(--amber)' : '';
    }
    const pill = $('drawerStatePill');
    const stopBtn = $('btnDrawerStop');
    if (pill) {
      pill.style.display = 'inline-flex';
      pill.className = 'pill ' + (running ? 'info' : (agentReady ? 'ok' : 'warn'));
      pill.textContent = running ? (st.status.status_text || tr('running_dots')) : (agentReady ? tr('ready_label') : tr('setup_needed'));
    }
    if (stopBtn) stopBtn.style.display = running ? 'inline-flex' : 'none';

    const chips = [];
    const icons = [];
    const makeRow = (tag, cls, attrs, label, val) =>
      `<${tag}${tag === 'button' ? ' type="button"' : ''} class="drawer-chip ${cls}"${attrs}><span class="drawer-chip-left"><span class="drawer-chip-dot"></span><span>${esc(label)}</span></span><span class="drawer-chip-val">${esc(val)}</span></${tag}>`;

    if (isWeb && bat && typeof bat.level_pct === 'number' && bat.level_pct >= 0) {
      const cls = bat.charging ? 'ok' : (bat.level_pct <= 15 ? 'danger' : (bat.level_pct <= 25 ? 'warn' : 'ok'));
      const batShort = `${bat.level_pct}%${bat.charging ? '+' : ''}`;
      const batVal = bat.charging ? `${bat.level_pct}% ${tr('drawer_charging')}` : `${bat.level_pct}%`;
      chips.push(makeRow('div', cls, '', tr('drawer_row_battery'), batVal));
      icons.push(`<span class="st-ico ${cls}" title="${esc(batVal)}"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><rect x="1" y="6" width="18" height="12" rx="2"/><line x1="23" y1="13" x2="23" y2="11"/>${bat.charging ? '<polyline points="11 9 8 12 12 12 9 15"/>' : ''}</svg><span class="st-pct">${esc(batShort)}</span></span>`);
    }
    if (isWeb && net) {
      const netLabel = !net.connected
        ? tr('drawer_net_off')
        : (net.transport === 'wifi' ? tr('drawer_net_wifi')
          : net.transport === 'cellular' ? tr('drawer_net_cell')
          : net.transport === 'ethernet' ? tr('drawer_net_eth')
          : net.transport === 'vpn' ? tr('drawer_net_vpn')
          : tr('drawer_net_wifi'));
      const netCls = net.connected ? 'ok' : 'warn';
      const netTip = net.lan_ip ? `${netLabel} (${net.lan_ip})` : netLabel;
      chips.push(makeRow('div', netCls, ` title="${esc(netTip)}"`, tr('drawer_row_network'), netLabel));
      icons.unshift(`<span class="st-ico ${netCls}" title="${esc(netTip)}">${net.connected
        ? '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M5 12.55a11 11 0 0 1 14.08 0"/><path d="M1.42 9a16 16 0 0 1 21.16 0"/><path d="M8.53 16.11a6 6 0 0 1 6.95 0"/><line x1="12" y1="20" x2="12.01" y2="20"/></svg>'
        : '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><line x1="1" y1="1" x2="23" y2="23"/><path d="M16.72 11.06A10.94 10.94 0 0 1 19 12.55"/><path d="M5 12.55a10.94 10.94 0 0 1 5.17-2.39"/><line x1="12" y1="20" x2="12.01" y2="20"/></svg>'
      }</span>`);
    }
    const linuxReady = !!(t.linux_ready || t.base_ubuntu_ready);
    const linuxVal = t.backend === 'linux_terminal' ? 'AVF' : tr(linuxReady ? 'drawer_state_on' : 'drawer_state_off');
    const linuxTitle = t.backend === 'linux_terminal' ? 'AVF' : tr(linuxReady ? 'drawer_linux_ok' : 'drawer_linux_off');
    chips.push(makeRow('button', `clickable ${linuxReady ? 'ok' : 'warn'}`, ' data-drawer-chip-nav="settings"', tr('drawer_row_linux'), linuxVal));
    if (adb) {
      const adbOk = !!adb.ready;
      const adbTitle = tr(adbOk ? 'drawer_adb_ok' : 'drawer_adb_off');
      const adbVal = adbOk ? tr('drawer_state_connected') : tr('drawer_adb_off').replace(/^ADB\s*/i, '') || tr('drawer_state_off');
      chips.push(makeRow('button', `clickable ${adbOk ? 'ok' : 'dim'}`, ' data-drawer-chip-nav="settings"', tr('drawer_row_adb'), adbVal));
      icons.unshift(`<span class="st-ico ${adbOk ? 'ok' : 'dim'}" title="${esc(adbTitle)}"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71"/><path d="M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71"/></svg></span>`);
    }
    icons.unshift(`<span class="st-ico ${linuxReady ? 'ok' : 'warn'}" title="${esc(linuxTitle)}"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><polyline points="4 17 10 11 4 5"/><line x1="12" y1="19" x2="20" y2="19"/></svg></span>`);
    if (rl?.connected) {
      const lbl = tr('drawer_relay_ok');
      chips.push(makeRow('button', 'clickable info', ' data-drawer-chip-nav="settings"', tr('drawer_row_remote'), lbl));
      icons.unshift(`<span class="st-ico cyan" title="${esc(lbl)}"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"/><line x1="2" y1="12" x2="22" y2="12"/><path d="M12 2a15.3 15.3 0 0 1 4 10 15.3 15.3 0 0 1-4 10 15.3 15.3 0 0 1-4-10 15.3 15.3 0 0 1 4-10z"/></svg></span>`);
    } else if (rem?.enabled) {
      const lbl = tr('drawer_lan_ok');
      chips.push(makeRow('button', 'clickable info', ' data-drawer-chip-nav="settings"', tr('drawer_row_remote'), lbl));
      icons.unshift(`<span class="st-ico cyan" title="${esc(lbl)}"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"/><line x1="2" y1="12" x2="22" y2="12"/><path d="M12 2a15.3 15.3 0 0 1 4 10 15.3 15.3 0 0 1-4 10 15.3 15.3 0 0 1-4-10 15.3 15.3 0 0 1 4-10z"/></svg></span>`);
    }
    if (slam?.running) {
      chips.push(makeRow('button', 'clickable info', ' data-drawer-chip-tool="map"', tr('drawer_row_slam'), tr('drawer_state_on')));
      icons.unshift(`<span class="st-ico cyan" title="SLAM"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><polygon points="1 6 1 22 8 18 16 22 23 18 23 2 16 6 8 2 1 6"/></svg></span>`);
    }
    const summaryEl = $('drawerStatusSummary');
    if (summaryEl) {
      summaryEl.innerHTML = icons.join('');
    }
    const chipsWrap = $('drawerStatusChips');
    if (chipsWrap) {
      chipsWrap.innerHTML = chips.join('');
      chipsWrap.querySelectorAll('[data-drawer-chip-nav]').forEach((el) => {
        el.onclick = () => {
          closeStatusPopover();
          switchTab(el.dataset.drawerChipNav);
          closeDrawerIfOverlay();
        };
      });
      chipsWrap.querySelectorAll('[data-drawer-chip-tool]').forEach((el) => {
        el.onclick = () => {
          closeStatusPopover();
          if (activeTab !== 'agent') switchTab('agent');
          openToolTab(el.dataset.drawerChipTool);
          closeDrawerIfOverlay();
        };
      });
    }

    const updBar = $('btnDrawerUpdates');
    const updText = $('drawerUpdatesText');
    if (updBar && updText) {
      updBar.classList.toggle('visible', totalUpd > 0);
      if (totalUpd > 0) updText.textContent = '⬆ ' + tr('drawer_updates_avail', { n: totalUpd });
    }

    const agIcon = $('drawerAgentIcon');
    const agName = $('drawerAgentName');
    const agModel = $('drawerAgentModel');
    if (agIcon) agIcon.src = cliObj.icon;
    if (agName) agName.textContent = agentReady ? cliObj.short : tr('setup_needed');
    if (agModel) {
      agModel.textContent = agentReady
        ? (model + (authedList.includes(effCliId) ? '' : ' · ' + tr('not_signed_in_pill')))
        : tr('drawer_setup_action');
    }

    const dBadge = $('drawerSettingsBadge');
    if (dBadge) {
      dBadge.textContent = String(missing);
      dBadge.classList.toggle('visible', missing > 0);
    }
    const toolsBadge = $('deviceToolsBadge');
    if (toolsBadge) {
      toolsBadge.textContent = String(missing);
      toolsBadge.classList.toggle('visible', missing > 0);
    }
    syncDeviceToolsPopover();
  }

  async function openDrawer() {
    if (isWideViewport()) {
      setSidebarDockedOpen(!sidebarDockedOpen);
      return;
    }
    const ov = $('drawerOverlay');
    const willOpen = !ov.classList.contains('open');
    ov.classList.toggle('open', willOpen);
    syncDrawerPanelIndicators(willOpen);
    if (willOpen) {
      if ($('sessionSearchInput')) $('sessionSearchInput').value = '';
      renderDrawerSessions('');
      if (uiState) syncDrawerInfo(uiState);
    }
  }
  if ($('sessionSearchInput')) {
    $('sessionSearchInput').addEventListener('input', (e) => {
      clearTimeout(sessionSearchTimer);
      sessionSearchTimer = setTimeout(() => renderDrawerSessions(e.target.value), 250);
    });
  }
  $('btnDrawer').addEventListener('click', openDrawer);
  $('drawerOverlay').addEventListener('click', (e) => {
    if (!isWideViewport() && e.target === $('drawerOverlay')) {
      closeDrawerIfOverlay();
    }
  });
  $('btnDrawerCollapse')?.addEventListener('click', openDrawer);
  $('chatTitleBtn')?.addEventListener('click', () => {
    if (activeSessionMeta) sessionMenu(activeSessionMeta, activeRemotePeer || null);
  });
  $('btnExitRemoteChat')?.addEventListener('click', () => exitRemotePeerChat());
  $('btnDeviceTools')?.addEventListener('click', (e) => {
    e.stopPropagation();
    const pop = $('deviceToolsPopover');
    const btn = $('btnDeviceTools');
    if (!pop) return;
    closeStatusPopover();
    syncDeviceToolsPopover();
    const expanded = pop.classList.toggle('expanded');
    if (btn) btn.setAttribute('aria-expanded', expanded ? 'true' : 'false');
  });
  $('keepScreenOnRow')?.addEventListener('click', () => {
    const b = bridge();
    if (!b?.setKeepScreenOn) return;
    b.setKeepScreenOn(!b.isKeepScreenOn());
    syncKeepScreenOn();
  });
  $('btnDrawerStatusToggle')?.addEventListener('click', (e) => {
    e.stopPropagation();
    const card = $('drawerStatusCard');
    const btn = $('btnDrawerStatusToggle');
    if (!card) return;
    closeDeviceToolsPopover();
    const expanded = card.classList.toggle('expanded');
    if (btn) btn.setAttribute('aria-expanded', expanded ? 'true' : 'false');
  });
  document.addEventListener('click', (e) => {
    const card = $('drawerStatusCard');
    const btn = $('btnDrawerStatusToggle');
    if (card && card.classList.contains('expanded') && !card.contains(e.target) && !btn?.contains(e.target)) {
      closeStatusPopover();
    }
    const tpop = $('deviceToolsPopover');
    const tbtn = $('btnDeviceTools');
    if (tpop && tpop.classList.contains('expanded') && !tpop.contains(e.target) && !tbtn?.contains(e.target)) {
      closeDeviceToolsPopover();
    }
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') {
      closeStatusPopover();
      closeDeviceToolsPopover();
    }
  });
  $('btnDrawerStop')?.addEventListener('click', () => {
    const rp = (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) ? activeRemotePeer : null;
    const base = rp ? `/peer/${encodeURIComponent(rp.id)}` : '';
    const sid = rp ? (remotePeerState?.active_session_id || rp.sessionId || '') : (uiState?.status?.active_session_id || '');
    api(`${base}/cancel`, { method: 'POST', body: JSON.stringify(sid ? { session_id: sid } : {}) }).catch(() => {});
  });
  $('btnDrawerUpdates')?.addEventListener('click', () => {
    closeStatusPopover();
    if (uiState) renderQuickUpdatesModal(uiState);
    closeDrawerIfOverlay();
  });
  $('btnDrawerAgent')?.addEventListener('click', () => {
    if (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) {
      if (remotePeerState) openAgentPicker();
    } else if (uiState && typeof isAgentReady === 'function' && isAgentReady(uiState)) {
      openAgentPicker();
    } else if (typeof openSetupWizard === 'function') {
      openSetupWizard();
    } else {
      switchTab('settings');
    }
    closeDrawerIfOverlay();
  });
  document.querySelectorAll('[data-drawer-tab]').forEach((btn) => {
    btn.addEventListener('click', () => {
      if (btn.disabled) return;
      const tab = btn.dataset.drawerTab;
      closeDeviceToolsPopover();
      switchTab(tab);
      closeDrawerIfOverlay();
    });
  });
  document.querySelectorAll('[data-drawer-tool]').forEach((btn) => {
    btn.addEventListener('click', () => {
      if (btn.disabled) return;
      closeDeviceToolsPopover();
      if (activeTab !== 'agent') switchTab('agent');
      if (btn.dataset.drawerTool === 'js_scripts') activeCreationsSubTab = 'apps';
      openToolTab(btn.dataset.drawerTool);
      closeDrawerIfOverlay();
    });
  });
  $('btnDrawerTheme')?.addEventListener('click', () => {
    const next = resolveTheme(uiPrefsState.theme) === 'light' ? 'dark' : 'light';
    saveUiPrefs({ theme: next });
    syncDrawerFooterControls();
  });
  $('btnDrawerLang')?.addEventListener('click', () => {
    const next = currentLang() === 'ja' ? 'en' : 'ja';
    setLangPref(next, true);
    lastDrawerInfoSig = '';
    if (uiState) syncDrawerInfo(uiState);
    else syncDrawerFooterControls();
    syncDrawerLayout(false);
    syncActiveChatTitle();
  });
  $('btnDrawerVoice')?.addEventListener('click', () => {
    $('btnVoiceChat')?.click();
    closeDrawerIfOverlay();
  });
  try {
    window.matchMedia?.(WIDE_SIDEBAR_MQ)?.addEventListener?.('change', () => {
      syncDrawerLayout(true);
      if (slamMapData && mapOpen && activeWsTab === 'map' && typeof redrawMainSlam === 'function') redrawMainSlam();
    });
  } catch (_) {}
  for (const id of ['btnDrawerNew', 'btnNewChat']) {
    $(id)?.addEventListener('click', () => openLocalChat(''));
  }
  $('btnClearChat')?.addEventListener('click', () => {
    openModal(`
      <h3>${esc(tr('clear_chat_h3'))}</h3>
      <p class="muted">${esc(tr('clear_chat_desc'))}</p>
      <div class="btn-row">
        <button class="btn outline grow" onclick="window._closeModal()">${esc(tr('cancel'))}</button>
        <button class="btn amber grow" id="confirmClearBtn">${esc(tr('clear'))}</button>
      </div>
    `);
    const session_id = draftId;
    $('confirmClearBtn').onclick = async () => {
      closeModal();
      await changeSession('/chat/clear', { session_id });
    };
  });
  window._closeModal = closeModal;
