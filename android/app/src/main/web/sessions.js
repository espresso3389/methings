  /* Drawer & Docked Left Pane (Status + Navigation + Quick Tools + Sessions) */
  let sessionSearchTimer = null;
  let drawerRequest = 0;
  let lastDrawerInfoSig = '';
  let lastDrawerSessionId = '';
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

  function syncDrawerPanelIndicators(open) {
    const isOpen = !!open;
    document.body.classList.toggle('drawer-panel-open', isOpen);
    $('btnDrawer')?.classList.toggle('active', isOpen);
    const collapseBtn = $('btnDrawerCollapse');
    if (collapseBtn) {
      const label = tr(isOpen ? 'drawer_collapse_title' : 'drawer_expand_title');
      collapseBtn.title = label;
      collapseBtn.setAttribute('aria-label', label);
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
      }
    } else {
      ov.classList.remove('dock-open');
      document.body.classList.remove('sidebar-open');
      syncDrawerPanelIndicators(ov.classList.contains('open'));
    }
  }

  function setSidebarDockedOpen(open) {
    sidebarDockedOpen = !!open;
    try {
      prefStorage()?.setItem('methings_sidebar_open', sidebarDockedOpen ? '1' : '0');
    } catch (_) {}
    syncDrawerLayout(sidebarDockedOpen);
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

  async function changeSession(path, body, method) {
    try {
      await checkedApi(path, body, method);
      closeDrawerIfOverlay();
      lastEntriesSig = null;
      await pollOnce();
      if (isWideViewport() && sidebarDockedOpen) {
        renderDrawerSessions($('sessionSearchInput')?.value || '');
      }
      return true;
    } catch (err) {
      alert(failureText(err));
      return false;
    }
  }

  function sessionMenu(session) {
    const title = session.title || tr('new_chat_title');
    openModal(`
      <h3>${esc(tr('actions'))}</h3>
      <label>${esc(tr('rename'))}<input id="sessionTitle" class="field" maxlength="80" value="${esc(title)}"></label>
      <div class="btn-row">
        <button id="sessionDelete" class="btn outline" style="color:var(--red)">${esc(tr('delete'))}</button>
        <button id="sessionCancel" class="btn outline">${esc(tr('cancel'))}</button>
        <button id="sessionSave" class="btn primary grow">${esc(tr('save'))}</button>
      </div>`);
    $('sessionCancel').onclick = closeModal;
    $('sessionSave').onclick = async () => {
      const name = $('sessionTitle').value.trim();
      if (!name) return;
      try {
        await checkedApi('/sessions/rename', { id: session.id, title: name });
        closeModal();
        renderDrawerSessions();
      } catch (err) { alert(failureText(err)); }
    };
    $('sessionDelete').onclick = async () => {
      if (!confirmDelete(title)) return;
      if (await changeSession(`/sessions?id=${encodeURIComponent(session.id)}`, undefined, 'DELETE')) {
        forgetSession(session.id);
        closeModal();
      }
    };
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
          el.onclick = () => changeSession('/sessions/switch', { id: el.dataset.sid });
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
    const countEl = $('drawerSessionCount');
    if (countEl) {
      countEl.textContent = String(data.sessions.length);
      countEl.style.display = data.sessions.length ? 'inline-flex' : 'none';
    }
    let previous = '';
    list.innerHTML = data.sessions.map((session, i) => {
      const group = sessionGroup(session.updated_at_ms);
      const heading = group === previous ? '' : `<div class="section-label">${esc(tr(group))}</div>`;
      previous = group;
      const cli = CLIS.find(c => c.id === session.cli);
      const model = session.model || tr('default_model');
      return `${heading}<div class="sess-item ${session.active ? 'active' : ''}">
        <button class="sess-main" data-session="${i}">
          <span class="sess-info">
            <span class="sess-title">${esc(session.title === 'New Chat' ? tr('new_chat_title') : session.title)}</span>
            <small>${cli ? esc(cli.short + ' · ' + model) : esc(new Date(session.updated_at_ms).toLocaleDateString())}</small>
          </span>
        </button>
        <button class="icon-btn ghost sess-more" data-actions="${i}" aria-label="${esc(tr('actions'))}">…</button>
      </div>`;
    }).join('');
    list.querySelectorAll('[data-session]').forEach(b => b.onclick = () =>
      changeSession('/sessions/switch', { id: data.sessions[b.dataset.session].id }));
    list.querySelectorAll('[data-actions]').forEach(b => b.onclick = () => sessionMenu(data.sessions[b.dataset.actions]));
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

    const sig = JSON.stringify({
      dev: st.status.device_name || '',
      ver: st.status.app_version || '',
      running,
      agentReady,
      cli: effCliId,
      model,
      authed: authedList.includes(effCliId),
      bat: bat ? [bat.level_pct, bat.charging] : null,
      net: net ? [net.connected, net.transport, net.lan_ip] : null,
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

    const devNameEl = $('drawerDevName');
    if (devNameEl) devNameEl.textContent = (st.status.device_name || '').trim() || 'me.things';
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
      pill.style.display = running ? 'none' : 'inline-flex';
      pill.className = 'pill ' + (agentReady ? 'ok' : 'warn');
      pill.textContent = agentReady ? tr('ready_label') : tr('setup_needed');
    }
    if (stopBtn) stopBtn.style.display = running ? 'inline-flex' : 'none';

    const chips = [];
    const summaryParts = [];
    if (bat && typeof bat.level_pct === 'number' && bat.level_pct >= 0) {
      const cls = bat.charging ? 'ok' : (bat.level_pct <= 15 ? 'danger' : (bat.level_pct <= 25 ? 'warn' : 'ok'));
      const batText = `${bat.level_pct}%${bat.charging ? '+' : ''}`;
      chips.push(`<span class="drawer-chip ${cls}"><span class="drawer-chip-dot"></span>${esc(batText)}</span>`);
      const sumCls = cls === 'danger' ? 'drawer-sum-danger' : (cls === 'warn' ? 'drawer-sum-warn' : '');
      summaryParts.push(`<span${sumCls ? ` class="${sumCls}"` : ''}>${esc(batText)}</span>`);
    }
    if (net) {
      const netLabel = !net.connected
        ? tr('drawer_net_off')
        : (net.transport === 'wifi' ? tr('drawer_net_wifi')
          : net.transport === 'cellular' ? tr('drawer_net_cell')
          : net.transport === 'ethernet' ? tr('drawer_net_eth')
          : net.transport === 'vpn' ? tr('drawer_net_vpn')
          : tr('drawer_net_wifi'));
      const netCls = net.connected ? 'ok' : 'warn';
      const netTip = net.lan_ip ? ` title="${esc(net.lan_ip)}"` : '';
      chips.push(`<span class="drawer-chip ${netCls}"${netTip}><span class="drawer-chip-dot"></span>${esc(netLabel)}</span>`);
      if (!net.connected) {
        summaryParts.push(`<span class="drawer-sum-warn">${esc(netLabel)}</span>`);
      }
    }
    const linuxReady = !!(t.linux_ready || t.base_ubuntu_ready);
    const linuxLabel = t.backend === 'linux_terminal' ? 'AVF' : tr(linuxReady ? 'drawer_linux_ok' : 'drawer_linux_off');
    chips.push(`<button type="button" class="drawer-chip clickable ${linuxReady ? 'ok' : 'warn'}" data-drawer-chip-nav="settings"><span class="drawer-chip-dot"></span>${esc(linuxLabel)}</button>`);
    summaryParts.push(`<span${linuxReady ? '' : ' class="drawer-sum-warn"'}>${esc(linuxLabel)}</span>`);
    if (adb) {
      const adbOk = !!adb.ready;
      chips.push(`<button type="button" class="drawer-chip clickable ${adbOk ? 'ok' : ''}" data-drawer-chip-nav="settings"><span class="drawer-chip-dot"></span>${esc(tr(adbOk ? 'drawer_adb_ok' : 'drawer_adb_off'))}</button>`);
    }
    if (rl?.connected) {
      chips.push(`<button type="button" class="drawer-chip clickable info" data-drawer-chip-nav="settings"><span class="drawer-chip-dot"></span>${esc(tr('drawer_relay_ok'))}</button>`);
      summaryParts.push(`<span class="drawer-sum-cyan">${esc(tr('drawer_relay_ok'))}</span>`);
    } else if (rem?.enabled) {
      chips.push(`<button type="button" class="drawer-chip clickable info" data-drawer-chip-nav="settings"><span class="drawer-chip-dot"></span>${esc(tr('drawer_lan_ok'))}</button>`);
      summaryParts.push(`<span class="drawer-sum-cyan">${esc(tr('drawer_lan_ok'))}</span>`);
    }
    if (slam?.running) {
      chips.push(`<button type="button" class="drawer-chip clickable info" data-drawer-chip-tool="map"><span class="drawer-chip-dot"></span>SLAM</button>`);
      summaryParts.push(`<span class="drawer-sum-cyan">SLAM</span>`);
    }
    const summaryEl = $('drawerStatusSummary');
    if (summaryEl) {
      summaryEl.innerHTML = summaryParts.length
        ? summaryParts.join('<span class="drawer-sum-sep">·</span>')
        : esc((st.status.device_name || '').trim() || 'me.things');
    }
    const chipsWrap = $('drawerStatusChips');
    if (chipsWrap) {
      chipsWrap.innerHTML = chips.join('');
      chipsWrap.querySelectorAll('[data-drawer-chip-nav]').forEach((el) => {
        el.onclick = () => {
          switchTab(el.dataset.drawerChipNav);
          closeDrawerIfOverlay();
        };
      });
      chipsWrap.querySelectorAll('[data-drawer-chip-tool]').forEach((el) => {
        el.onclick = () => {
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
  $('btnDrawerStatusToggle')?.addEventListener('click', () => {
    const card = $('drawerStatusCard');
    const btn = $('btnDrawerStatusToggle');
    if (!card) return;
    const expanded = card.classList.toggle('expanded');
    if (btn) btn.setAttribute('aria-expanded', expanded ? 'true' : 'false');
  });
  $('btnDrawerStop')?.addEventListener('click', () => {
    api('/cancel', { method: 'POST' }).catch(() => {});
  });
  $('btnDrawerUpdates')?.addEventListener('click', () => {
    if (uiState) renderQuickUpdatesModal(uiState);
    closeDrawerIfOverlay();
  });
  $('btnDrawerAgent')?.addEventListener('click', () => {
    if (uiState && typeof isAgentReady === 'function' && isAgentReady(uiState)) {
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
      const tab = btn.dataset.drawerTab;
      if (tab === 'agent' && activeTab === 'agent' && !isDrawerVisible()) {
        openDrawer();
        return;
      }
      switchTab(tab);
      closeDrawerIfOverlay();
    });
  });
  document.querySelectorAll('[data-drawer-tool]').forEach((btn) => {
    btn.addEventListener('click', () => {
      if (activeTab !== 'agent') switchTab('agent');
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
    $(id).addEventListener('click', () => changeSession('/sessions/new'));
  }
  $('btnClearChat').addEventListener('click', () => {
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
