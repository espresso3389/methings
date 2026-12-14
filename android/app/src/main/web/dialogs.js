  /* Modal helpers */
  let quickUpdatesModalOpen = false;
  let onModalCloseCb = null;
  function openModal(html, onClose = null) {
    quickUpdatesModalOpen = false;
    onModalCloseCb = typeof onClose === 'function' ? onClose : null;
    $('modalBox').innerHTML = html;
    $('modalWrap').classList.add('open');
  }
  function closeModal(skipCallback = false) {
    quickUpdatesModalOpen = false;
    $('modalWrap').classList.remove('open');
    const cb = onModalCloseCb;
    onModalCloseCb = null;
    if (!skipCallback && cb) {
      try { cb(); } catch (_) {}
    }
  }
  $('modalWrap').addEventListener('click', (e) => {
    if (e.target === $('modalWrap')) closeModal();
  });

  function renderQuickUpdatesModal(st) {
    if (!st) return;
    const au = st.app_update || {};
    const t = st.termux || {};
    const curVer = st.status?.app_version || '';
    const appHasUpdate = !!au.has_update;
    const appBusy = !!au.busy;
    const appErr = au.phase === 'error' && au.error ? au.error : '';
    const cliUpdates = Object.entries(t.cli_updates || {}).filter(([, u]) => u && u.has_update);
    const installingCli = t.installing_cli || '';
    const anyCliBusy = !!(installingCli || t.checking_cli);
    const cliMeta = (id) => (typeof CLIS !== 'undefined' && CLIS.find((c) => c.id === id)) || { id, name: id, short: id };

    let rowsHtml = '';
    if (appHasUpdate || appBusy || appErr) {
      const targetV = au.target_version || au.latest_version || '';
      const isWaiting = au.phase === 'waiting_blockers';
      const blockers = Array.isArray(au.blockers) ? au.blockers : [];
      rowsHtml += `
        <div style="padding:12px;border-radius:12px;border:1px solid var(--border);background:var(--bg-raised);display:flex;flex-direction:column;gap:8px">
          <div style="display:flex;align-items:center;justify-content:space-between;gap:10px">
            <div style="min-width:0">
              <div style="font-weight:700;font-size:13.5px">me.things App</div>
              <div class="muted" style="font-size:12px">v${esc(curVer)}${targetV ? ` → v${esc(targetV)}` : ''}</div>
            </div>
            ${isWaiting
              ? `<span class="pill warn">${esc(tr('ota_pill_waiting'))}</span>`
              : appBusy
              ? `<strong style="color:var(--cyan);font-size:12.5px">${Number(au.percent || 0)}%</strong>`
              : `<button class="btn emerald" style="padding:6px 12px;font-size:12px" id="qUpdAppBtn">${esc(tr('update_now_btn'))}</button>`}
          </div>
          ${au.notes && !appBusy ? `<div class="muted" style="font-size:11.5px;line-height:1.4">${esc(au.notes)}</div>` : ''}
          ${isWaiting ? `
            <div style="font-size:11.5px;color:var(--amber);font-weight:600">${esc(tr('ota_msg_waiting_blockers'))}</div>
            <div style="padding:8px 10px;border-radius:8px;background:rgba(245,158,11,0.1);border:1px solid rgba(245,158,11,0.35);display:flex;flex-direction:column;gap:3px">
              ${blockers.map((b) => `<div style="font-size:12px">• <strong>${esc(b.label || b.id || '')}</strong>${b.detail ? ` <span class="muted" style="font-size:11px">(${esc(b.detail)})</span>` : ''}</div>`).join('')}
              <div class="muted" style="font-size:11px;line-height:1.4;margin-top:2px">${esc(tr('ota_waiting_hint'))}</div>
            </div>
            <div class="btn-row">
              <button class="btn outline" style="font-size:11.5px;padding:6px 10px" id="qUpdCancelWait">${esc(tr('ota_btn_reset'))}</button>
              <button class="btn amber grow" style="font-size:11.5px;padding:6px 10px" id="qUpdForceInterrupt">${esc(tr('ota_force_interrupt_btn'))}</button>
            </div>
          ` : appBusy ? `
            <div class="muted" style="font-size:11.5px;color:var(--cyan)">${esc(au.detail || au.phase || tr('processing'))}</div>
            <div class="progress-bar"><div class="progress-fill" style="width:${Number(au.percent || 0)}%"></div></div>
          ` : ''}
          ${appErr ? `<div style="font-size:11.5px;color:var(--red)">${esc(appErr)}</div>` : ''}
        </div>
      `;
    }

    const cliIdsToShow = Array.from(new Set([
      ...cliUpdates.map(([id]) => id),
      ...(installingCli ? [installingCli] : []),
    ]));
    for (const id of cliIdsToShow) {
      const m = cliMeta(id);
      const u = t.cli_updates?.[id];
      const isNow = installingCli === id;
      const verText = u ? `v${u.current} → v${u.latest}` : (t.cli_versions?.[id] ? `v${t.cli_versions[id]}` : '');
      rowsHtml += `
        <div style="padding:12px;border-radius:12px;border:1px solid var(--border);background:var(--bg-raised);display:flex;flex-direction:column;gap:8px">
          <div style="display:flex;align-items:center;justify-content:space-between;gap:10px">
            <div style="min-width:0">
              <div style="font-weight:700;font-size:13.5px">${esc(m.name)}</div>
              <div class="muted" style="font-size:12px;${isNow ? 'color:var(--cyan)' : ''}">${esc(isNow ? (t.running_job_label || tr('processing')) : verText)}</div>
            </div>
            ${isNow
              ? `<strong style="color:var(--green);font-size:12.5px">${Number(t.job_progress || 0)}%</strong>`
              : `<button class="btn cyan" style="padding:6px 12px;font-size:12px" data-qupd-cli="${esc(id)}" ${anyCliBusy ? 'disabled' : ''}>${esc(tr('update_title'))}</button>`}
          </div>
          ${isNow ? `
            <div class="progress-bar"><div class="progress-fill" style="width:${Number(t.job_progress || 0)}%"></div></div>
            <button class="btn outline full" style="font-size:11.5px;padding:5px 10px" id="qUpdCancelCli">${esc(tr('cancel'))}</button>
          ` : ''}
        </div>
      `;
    }

    if (!rowsHtml) {
      rowsHtml = `<div style="padding:16px;text-align:center;color:var(--green);font-weight:600;font-size:13px">✓ ${esc(tr('updates_all_latest'))}</div>`;
    }

    const html = `
      <div style="display:flex;flex-direction:column;gap:12px">
        <div style="display:flex;align-items:center;justify-content:space-between;gap:8px">
          <h3 style="margin:0;font-size:15.5px">${esc(tr('updates_modal_title'))}</h3>
          <button class="btn outline" style="padding:5px 10px;font-size:11.5px" id="qUpdCheckNow">${esc(tr('updates_check_now'))}</button>
        </div>
        <div style="display:flex;flex-direction:column;gap:8px;max-height:55vh;overflow-y:auto">${rowsHtml}</div>
        <div class="btn-row" style="margin-top:2px">
          ${cliUpdates.length >= 2 && !anyCliBusy ? `<button class="btn cyan grow" id="qUpdAllClis">${esc(tr('updates_all_clis', { n: cliUpdates.length }))}</button>` : ''}
          <button class="btn outline grow" id="qUpdClose">${esc(tr('close'))}</button>
        </div>
      </div>
    `;
    $('modalBox').innerHTML = html;
    $('modalWrap').classList.add('open');
    quickUpdatesModalOpen = true;

    $('qUpdClose')?.addEventListener('click', closeModal);
    $('qUpdAppBtn')?.addEventListener('click', async () => {
      await installAppFromUi().catch(() => {});
      pollOnce();
    });
    $('qUpdForceInterrupt')?.addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      await api('/ui/app_update/force_install', { method: 'POST', body: '{}' }).catch(() => {});
      pollOnce();
    });
    $('qUpdCancelWait')?.addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      await api('/ui/app_update/reset', { method: 'POST', body: '{}' }).catch(() => {});
      pollOnce();
    });
    $('qUpdCheckNow')?.addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      await Promise.all([
        api('/ui/app_update/check', { method: 'POST', body: '{}' }).catch(() => {}),
        api('/ui/cli/check_updates', { method: 'POST', body: '{}' }).catch(() => {}),
      ]);
      pollOnce();
    });
    $('qUpdCancelCli')?.addEventListener('click', async () => {
      await api('/ui/cli/cancel_job', { method: 'POST', body: '{}' }).catch(() => {});
      pollOnce();
    });
    $('qUpdAllClis')?.addEventListener('click', async () => {
      await api('/ui/cli/update', { method: 'POST', body: JSON.stringify({ all: true }) }).catch(() => {});
      pollOnce();
    });
    $('modalBox').querySelectorAll('[data-qupd-cli]').forEach((b) => {
      b.addEventListener('click', async () => {
        await api('/ui/cli/update', { method: 'POST', body: JSON.stringify({ cli: b.dataset.qupdCli }) }).catch(() => {});
        pollOnce();
      });
    });
  }

  function syncTopUpdateUi(st) {
    const btn = $('btnTopUpdate');
    if (!btn || !st) return;
    const au = st.app_update || {};
    const t = st.termux || {};
    const appHasUpdate = !!au.has_update;
    const appBusy = !!au.busy;
    const cliUpdates = Object.entries(t.cli_updates || {}).filter(([, u]) => u && u.has_update);
    const cliBusy = !!t.installing_cli;
    const count = (appHasUpdate ? 1 : 0) + cliUpdates.length;
    const busy = appBusy || cliBusy;
    const visible = count > 0 || busy;

    btn.style.display = visible ? '' : 'none';
    btn.classList.toggle('updating', busy);
    const dot = $('topUpdateCount');
    if (dot) dot.textContent = busy ? '…' : String(count);

    const parts = [];
    if (appHasUpdate) parts.push(`me.things v${au.latest_version || ''}`);
    for (const [id, u] of cliUpdates) parts.push(`${id} v${u.latest || ''}`);
    btn.title = busy
      ? tr('updates_in_progress')
      : (parts.length ? `${tr('updates_available_tip')}: ${parts.join(', ')}` : tr('updates_modal_title'));

    if (quickUpdatesModalOpen && $('modalWrap')?.classList.contains('open')) {
      renderQuickUpdatesModal(st);
    }
  }

  $('btnTopUpdate')?.addEventListener('click', () => {
    if (uiState) renderQuickUpdatesModal(uiState);
  });

  function showLightbox(src) {
    $('lightboxImg').src = src;
    $('lightbox').classList.add('open');
  }
  $('lightbox').addEventListener('click', () => $('lightbox').classList.remove('open'));

  /* Tabs (Wide >= 860px docks Programs/USB/Settings into Right Workspace Pane; Narrow < 860px uses full page) */
  const WIDE_RIGHT_PANE_MQ = '(min-width: 860px)';
  function isWideRightPane() {
    try {
      if (window.matchMedia) return !!window.matchMedia(WIDE_RIGHT_PANE_MQ).matches;
    } catch (_) {}
    return window.innerWidth >= 860;
  }

  function activateDevicePageData(tab) {
    if (tab === 'programs') loadPrograms(true);
    if (tab === 'usb') renderUsb();
    if (tab === 'brain' && typeof loadBrain === 'function') loadBrain(true);
    if (tab === 'settings') {
      if (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) {
        if (typeof loadRemoteDeviceSettings === 'function') loadRemoteDeviceSettings(true);
      } else {
        api('/ui/termux/sync', { method: 'POST' }).catch(() => {});
        if (uiState) renderSettings(uiState, true);
      }
    }
  }

  function switchTab(tab) {
    if (typeof closeDeviceToolsPopover === 'function') closeDeviceToolsPopover();
    if (typeof closeStatusPopover === 'function') closeStatusPopover();
    const isDevicePage = tab === 'programs' || tab === 'usb' || tab === 'brain' || tab === 'settings';
    if (isDevicePage && isWideRightPane() && typeof openToolTab === 'function') {
      activeTab = 'agent';
      document.querySelectorAll('.page').forEach((p) => p.classList.remove('active'));
      $('page-agent')?.classList.add('active');
      document.querySelectorAll('.nav-item').forEach((n) => n.classList.toggle('active', n.dataset.tab === tab));
      const topAct = $('chatTopActions');
      if (topAct) topAct.style.display = 'flex';
      if (typeof mountPageContent === 'function') mountPageContent(tab, true);
      openToolTab(tab);
      if (typeof syncRemoteChromeUi === 'function') syncRemoteChromeUi();
      if (typeof syncWsHeaderButtons === 'function') syncWsHeaderButtons();
      activateDevicePageData(tab);
      return;
    }
    if (isDevicePage && typeof mountPageContent === 'function') {
      mountPageContent(tab, false);
    }
    activeTab = tab;
    document.querySelectorAll('.page').forEach((p) => p.classList.remove('active'));
    $('page-' + tab).classList.add('active');
    document.querySelectorAll('.nav-item').forEach((n) => n.classList.toggle('active', n.dataset.tab === tab));
    document.querySelectorAll('.drawer-nav-btn').forEach((n) => n.classList.toggle('active', n.dataset.drawerTab === tab));
    const topAct = $('chatTopActions');
    if (topAct) topAct.style.display = tab === 'agent' ? 'flex' : 'none';
    if (typeof syncRemoteChromeUi === 'function') syncRemoteChromeUi();
    if (typeof syncWsHeaderButtons === 'function') syncWsHeaderButtons();
    if (isDevicePage) activateDevicePageData(tab);
  }
  try {
    window.matchMedia?.(WIDE_RIGHT_PANE_MQ)?.addEventListener?.('change', () => {
      if (isWideRightPane()) {
        if (activeTab === 'programs' || activeTab === 'usb' || activeTab === 'brain' || activeTab === 'settings') {
          switchTab(activeTab);
        }
      } else if (typeof mapOpen !== 'undefined' && mapOpen && typeof activeWsTab !== 'undefined') {
        if (activeWsTab === 'programs' || activeWsTab === 'usb' || activeWsTab === 'brain' || activeWsTab === 'settings') {
          const target = activeWsTab;
          if (typeof closeWorkspaceTab === 'function') closeWorkspaceTab(target);
          switchTab(target);
        }
      }
    });
  } catch (_) {}
  document.querySelectorAll('.nav-item').forEach((btn) => {
    btn.addEventListener('click', () => switchTab(btn.dataset.tab));
  });

  /* Custom In-App System Dialogs (replaces browser alert / confirm / prompt) */
  let sysDialogQueue = Promise.resolve();
  function openSysDialog({ kind = 'alert', title = '', message = '', defaultValue = '', placeholder = '', okText = '', cancelText = '', danger = false }) {
    const run = () => new Promise((resolve) => {
      const wrap = $('sysDialogWrap');
      const box = $('sysDialogBox');
      if (!wrap || !box) {
        resolve(kind === 'prompt' ? null : (kind === 'confirm' ? false : undefined));
        return;
      }
      const okLabel = okText || (kind === 'alert' ? 'OK' : (danger ? tr('delete') : 'OK'));
      const cancelLabel = cancelText || tr('cancel');
      const okCls = danger ? 'btn danger grow' : 'btn primary grow';
      const titleHtml = title ? `<h3 class="sys-dialog-title">${esc(title)}</h3>` : '';
      const msgHtml = `<p class="sys-dialog-msg">${esc(String(message ?? ''))}</p>`;
      const inputHtml = kind === 'prompt'
        ? `<input class="field" id="sysDlgInput" value="${esc(String(defaultValue ?? ''))}" placeholder="${esc(String(placeholder ?? ''))}" autocomplete="off" />`
        : '';
      const btnsHtml = kind === 'alert'
        ? `<div class="btn-row"><button type="button" class="btn primary grow" id="sysDlgOk">${esc(okLabel)}</button></div>`
        : `<div class="btn-row">
            <button type="button" class="btn outline grow" id="sysDlgCancel">${esc(cancelLabel)}</button>
            <button type="button" class="${okCls}" id="sysDlgOk">${esc(okLabel)}</button>
          </div>`;

      box.innerHTML = `${titleHtml}${msgHtml}${inputHtml}${btnsHtml}`;
      wrap.classList.add('open');

      let settled = false;
      const finish = (val) => {
        if (settled) return;
        settled = true;
        wrap.classList.remove('open');
        box.innerHTML = '';
        wrap.removeEventListener('click', onBackdrop);
        document.removeEventListener('keydown', onKeyDown, true);
        resolve(val);
      };
      const cancelVal = kind === 'prompt' ? null : (kind === 'confirm' ? false : undefined);
      const confirmVal = () => (kind === 'prompt' ? ($('sysDlgInput')?.value ?? '') : (kind === 'confirm' ? true : undefined));

      const onBackdrop = (ev) => {
        if (ev.target === wrap) finish(cancelVal);
      };
      const onKeyDown = (ev) => {
        if (!wrap.classList.contains('open')) return;
        if (ev.key === 'Escape') {
          ev.preventDefault();
          ev.stopPropagation();
          finish(cancelVal);
        } else if (ev.key === 'Enter' && !ev.isComposing) {
          ev.preventDefault();
          ev.stopPropagation();
          finish(confirmVal());
        }
      };

      wrap.addEventListener('click', onBackdrop);
      document.addEventListener('keydown', onKeyDown, true);
      $('sysDlgOk')?.addEventListener('click', () => finish(confirmVal()));
      $('sysDlgCancel')?.addEventListener('click', () => finish(cancelVal));

      const inp = $('sysDlgInput');
      if (inp) {
        inp.focus();
        try { inp.select(); } catch (_) {}
      } else {
        $('sysDlgOk')?.focus();
      }
    });
    const next = sysDialogQueue.then(run, run);
    sysDialogQueue = next.then(() => {}, () => {});
    return next;
  }

  function uiAlert(message, opts = {}) {
    return openSysDialog({ ...opts, kind: 'alert', message });
  }
  function uiConfirm(message, opts = {}) {
    return openSysDialog({ ...opts, kind: 'confirm', message });
  }
  function uiPrompt(message, defaultValue = '', opts = {}) {
    return openSysDialog({ ...opts, kind: 'prompt', message, defaultValue });
  }

  function confirmDelete(name) {
    return uiConfirm(tr('remove_item', { name }), { danger: true, okText: tr('delete') });
  }

  function failureText(err) {
    const key = err?.message;
    return tr(['session_busy', 'session_changed', 'agent_unavailable'].includes(key) ? key : 'request_failed');
  }

  async function checkedApi(path, body, method = 'POST') {
    const result = await api(path, { method, body: JSON.stringify(body) });
    if (!result.ok) throw new Error(result.error);
    return result;
  }
