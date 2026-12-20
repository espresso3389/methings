  /* Settings & Setup Tab (modular independent card components) */
  let adbTestOutput = '';
  let adbShowPairForm = false;
  let aiCoreTestOutput = '';
  let appUpdateInfo = null;
  let appUpdateAutoChecked = false;
  let peerNoticeText = '';
  let peerNoticeIsErr = false;
  let peerInviteModalActive = false;
  let activeApprovalReqId = '';
  let activeOutgoingPairId = '';
  let selectedApprovalScope = 'safe';

  function renderPeerApprovalModal(pend) {
    const scopes = [
      { id: 'chat_only', label: tr('meme_scope_chat'), hint: tr('meme_scope_chat_hint') },
      { id: 'safe', label: tr('meme_scope_safe'), hint: tr('meme_scope_safe_hint') },
      { id: 'full', label: tr('meme_scope_full'), hint: tr('meme_scope_full_hint') },
    ];
    selectedApprovalScope = scopes.some((s) => s.id === pend.default_scope) ? pend.default_scope : 'safe';
    const curHint = () => (scopes.find((s) => s.id === selectedApprovalScope) || scopes[1]).hint;
    const modelLine = pend.model && pend.model !== pend.name ? `<div class="muted" style="font-size:11.5px;margin-top:2px">${esc(pend.model)}</div>` : '';
    openModal(`
      <h3>${esc(tr('meme_approve_title'))}</h3>
      <p class="muted" style="font-size:12px;margin:0 0 10px 0">${esc(tr('meme_approve_desc'))}</p>
      <div style="padding:10px 12px;border-radius:10px;background:var(--surface);border:1px solid var(--border);margin-bottom:10px">
        <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap">
          <strong style="font-size:14px">${esc(pend.name || 'Device')}</strong>
          ${pend.handle ? `<span style="font-family:var(--font-mono);font-size:11.5px;color:var(--cyan)">@${esc(pend.handle)}</span>` : ''}
        </div>
        ${modelLine}
      </div>
      <div style="padding:12px;border-radius:10px;background:rgba(34,211,238,0.08);border:1px solid rgba(34,211,238,0.4);text-align:center;margin-bottom:12px">
        <div class="muted" style="font-size:11px;margin-bottom:4px">${esc(tr('meme_sas_label'))}</div>
        <div id="peerApprovalSas" style="font-family:var(--font-mono);font-size:28px;font-weight:800;letter-spacing:0.14em;color:var(--cyan);line-height:1.2">${esc(pend.sas_code || '')}</div>
        <div id="peerApprovalRem" class="muted" style="font-size:11px;margin-top:4px">${esc(tr('meme_remaining_sec', { sec: Number(pend.remaining_sec || 60) }))}</div>
      </div>
      <div class="muted" style="font-size:11.5px;margin-bottom:5px">${esc(tr('meme_initial_scope_label'))}</div>
      <div class="seg-toggle" style="margin-bottom:6px" id="peerApproveScopeRow" role="radiogroup">
        ${scopes.map((sc) => `<button type="button" class="seg-toggle-btn ${selectedApprovalScope === sc.id ? 'active' : ''}" data-approve-scope="${sc.id}" aria-pressed="${selectedApprovalScope === sc.id ? 'true' : 'false'}">${esc(sc.label)}</button>`).join('')}
      </div>
      <div id="peerApproveScopeHint" class="muted" style="font-size:11px;margin-bottom:12px;line-height:1.4">${esc(curHint())}</div>
      <div class="btn-row">
        <button class="btn outline grow" style="color:var(--red);border-color:rgba(239,68,68,0.45)" id="btnPeerReject">${esc(tr('meme_reject_btn'))}</button>
        <button class="btn emerald grow" id="btnPeerApprove">${esc(tr('meme_approve_btn'))}</button>
      </div>
    `);
    $('peerApproveScopeRow')?.querySelectorAll('[data-approve-scope]').forEach((b) => {
      b.onclick = () => {
        selectedApprovalScope = b.dataset.approveScope || 'safe';
        $('peerApproveScopeRow')?.querySelectorAll('[data-approve-scope]').forEach((x) => {
          const on = x.dataset.approveScope === selectedApprovalScope;
          x.classList.toggle('active', on);
          x.setAttribute('aria-pressed', on ? 'true' : 'false');
        });
        if ($('peerApproveScopeHint')) $('peerApproveScopeHint').textContent = curHint();
      };
    });
    $('btnPeerApprove').onclick = async () => {
      $('btnPeerApprove').disabled = true;
      if ($('btnPeerReject')) $('btnPeerReject').disabled = true;
      try {
        const res = await api('/ui/peers/approve', {
          method: 'POST',
          body: JSON.stringify({ request_id: pend.request_id, scope: selectedApprovalScope }),
        });
        activeApprovalReqId = '';
        closeModal(true);
        if (res && res.ok) {
          peerNoticeIsErr = false;
          peerNoticeText = tr('meme_paired_ok', { name: res.peer?.name || pend.name || 'Device' });
        } else {
          peerNoticeIsErr = true;
          peerNoticeText = res?.error || 'Approval failed';
        }
      } catch (e) {
        activeApprovalReqId = '';
        closeModal(true);
        peerNoticeIsErr = true;
        peerNoticeText = e.message || 'Approval failed';
      }
      lastSettingsSig = '';
      pollOnce();
    };
    $('btnPeerReject').onclick = async () => {
      $('btnPeerReject').disabled = true;
      if ($('btnPeerApprove')) $('btnPeerApprove').disabled = true;
      await api('/ui/peers/reject', {
        method: 'POST',
        body: JSON.stringify({ request_id: pend.request_id }),
      }).catch(() => {});
      activeApprovalReqId = '';
      closeModal(true);
      lastSettingsSig = '';
      pollOnce();
    };
  }

  function renderOutgoingPairingModal(out) {
    openModal(`
      <h3>${esc(tr('meme_waiting_title'))}</h3>
      <p class="muted" style="font-size:12px;margin:0 0 10px 0">${esc(tr('meme_waiting_desc'))}</p>
      <div style="padding:10px 12px;border-radius:10px;background:var(--surface);border:1px solid var(--border);margin-bottom:10px">
        <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap">
          <strong style="font-size:14px">${esc(out.name || 'Device')}</strong>
          ${out.handle ? `<span style="font-family:var(--font-mono);font-size:11.5px;color:var(--cyan)">@${esc(out.handle)}</span>` : ''}
        </div>
      </div>
      <div style="padding:12px;border-radius:10px;background:rgba(34,211,238,0.08);border:1px solid rgba(34,211,238,0.4);text-align:center;margin-bottom:10px">
        <div class="muted" style="font-size:11px;margin-bottom:4px">${esc(tr('meme_sas_label'))}</div>
        <div id="peerOutgoingSas" style="font-family:var(--font-mono);font-size:28px;font-weight:800;letter-spacing:0.14em;color:var(--cyan);line-height:1.2">${esc(out.sas_code || '')}</div>
        <div id="peerOutgoingRem" class="muted" style="font-size:11px;margin-top:4px">${esc(tr('meme_remaining_sec', { sec: Number(out.remaining_sec || 60) }))}</div>
      </div>
      <div class="progress-bar indeterminate" style="margin-bottom:12px"><div class="progress-fill" style="background:var(--cyan)"></div></div>
      <div class="btn-row">
        <button class="btn outline grow" id="btnPeerCancelOutgoing">${esc(tr('cancel'))}</button>
      </div>
    `, () => {
      if (activeOutgoingPairId) {
        activeOutgoingPairId = '';
        api('/ui/peers/pair/cancel', { method: 'POST', body: '{}' }).catch(() => {});
      }
    });
    $('btnPeerCancelOutgoing').onclick = () => {
      closeModal();
    };
  }

  function syncPeerPairingModals(st) {
    const pm = st?.peers;
    if (!pm) return;
    const pend = pm.pending_approval || null;
    if (pend && pend.request_id) {
      peerInviteModalActive = false;
      if (activeApprovalReqId !== pend.request_id) {
        activeApprovalReqId = pend.request_id;
        renderPeerApprovalModal(pend);
      } else if ($('peerApprovalRem')) {
        $('peerApprovalRem').textContent = tr('meme_remaining_sec', { sec: Number(pend.remaining_sec || 0) });
      }
      return;
    } else if (activeApprovalReqId) {
      activeApprovalReqId = '';
      closeModal(true);
    }

    const out = pm.outgoing_pairing || null;
    if (out && out.status === 'pending' && out.id) {
      if (activeOutgoingPairId !== out.id) {
        activeOutgoingPairId = out.id;
        renderOutgoingPairingModal(out);
      } else if ($('peerOutgoingRem')) {
        $('peerOutgoingRem').textContent = tr('meme_remaining_sec', { sec: Number(out.remaining_sec || 0) });
      }
      return;
    }
    if (out && out.status && out.status !== 'pending' && out.status !== 'approved') {
      if (activeOutgoingPairId === out.id || activeOutgoingPairId) {
        activeOutgoingPairId = '';
        closeModal(true);
      }
      peerNoticeIsErr = true;
      peerNoticeText = out.status === 'rejected' ? tr('meme_rejected') : (out.error || tr('meme_rejected'));
      lastSettingsSig = '';
      if (activeTab === 'settings') renderSettings(st, true);
      return;
    }
    if (activeOutgoingPairId) {
      activeOutgoingPairId = '';
      closeModal(true);
      if (pm.just_paired_name) {
        peerNoticeIsErr = false;
        peerNoticeText = tr('meme_paired_ok', { name: pm.just_paired_name });
        lastSettingsSig = '';
        if (activeTab === 'settings') renderSettings(st, true);
      }
    }
    if (peerInviteModalActive && pm.just_paired_name) {
      peerInviteModalActive = false;
      peerNoticeIsErr = false;
      peerNoticeText = tr('meme_paired_ok', { name: pm.just_paired_name });
      closeModal(true);
    }
  }

  async function submitPeerPairUri(uri, customName = '') {
    if (!uri) return;
    peerNoticeIsErr = false;
    peerNoticeText = tr('meme_pairing');
    lastSettingsSig = '';
    if (uiState) renderSettings(uiState, true);
    try {
      const res = await api('/ui/peers/pair', {
        method: 'POST',
        body: JSON.stringify({ uri, name: customName || '' }),
      });
      if (res && res.ok) {
        if (res.pending) {
          peerNoticeIsErr = false;
          peerNoticeText = '';
          activeOutgoingPairId = res.request_id || 'pending';
          renderOutgoingPairingModal({
            id: activeOutgoingPairId,
            name: res.remote_name || 'Device',
            handle: res.remote_handle || '',
            sas_code: res.sas_code || '',
            remaining_sec: 60,
          });
        } else {
          peerNoticeIsErr = false;
          peerNoticeText = tr('meme_paired_ok', { name: res.peer?.name || 'Device' });
        }
      } else {
        peerNoticeIsErr = true;
        peerNoticeText = res?.error || 'Pairing failed';
      }
    } catch (e) {
      peerNoticeIsErr = true;
      peerNoticeText = e.message || 'Pairing failed';
    }
    lastSettingsSig = '';
    pollOnce();
  }
  window.__onPeerQrScanned = (uri) => {
    if (!uri) return;
    if (typeof switchTab === 'function' && activeTab !== 'settings') {
      switchTab('settings');
    }
    submitPeerPairUri(uri);
  };

  function renderSettingsCardComponent(cardId, st) {
    if (!st) return '';
    const cards = buildSettingsCards(st);
    const raw = cards[cardId] || '';
    if (!raw) return '';
    // Scope all element IDs to data-sc so the same card can render in both Settings and Chat without ID collisions
    return raw.replace(/\bid="([^"]+)"/g, 'data-sc="$1"');
  }

  var remoteDeviceSettings = null;
  var lastRemoteSettingsSig = '';
  var remoteOtaCheckInfo = null;
  var remoteAdbTestOut = '';
  let remoteSettingsFetchInFlight = false;
  var storageHealthInfo = null;
  var storageHealthLoading = false;
  var storageHealthAutoLoaded = false;
  var storageCleanBusy = false;
  var storageCleanNotice = '';
  var storageCleanErr = '';

  async function loadRemoteDeviceSettings(force = false) {
    const rp = (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) ? activeRemotePeer : null;
    if (!rp) return;
    const wrap = $('settingsContent');
    if (!wrap) return;
    if (rp.scope !== 'full') {
      const sig = `denied:${rp.id}:${rp.scope}:${currentLang()}`;
      if (!force && sig === lastRemoteSettingsSig) return;
      lastRemoteSettingsSig = sig;
      wrap.innerHTML = `
        <div class="card">
          <div class="card-title">${esc(tr('remote_settings_title', { name: rp.name }))}</div>
          <p class="muted" style="margin-top:6px">${esc(tr('remote_settings_need_full', { name: rp.name }))}</p>
        </div>
      `;
      return;
    }
    if (remoteSettingsFetchInFlight && !force) return;
    remoteSettingsFetchInFlight = true;
    const base = `/peer/${encodeURIComponent(rp.id)}`;
    if (force && (!remoteDeviceSettings || remoteDeviceSettings._peerId !== rp.id)) {
      remoteOtaCheckInfo = null;
      remoteAdbTestOut = '';
      wrap.innerHTML = `<div class="card"><p class="muted">${esc(tr('loading'))}</p></div>`;
    }
    try {
      const data = await api(`${base}/peer/device_settings`);
      if (activeRemotePeer?.id !== rp.id) return;
      if (!data || !data.ok) throw new Error(data?.error || 'unreachable');
      data._peerId = rp.id;
      remoteDeviceSettings = data;
      renderRemoteDeviceSettings(rp, data, force);
    } catch (e) {
      if (activeRemotePeer?.id !== rp.id) return;
      const errSig = `err:${rp.id}:${e?.message || ''}:${currentLang()}`;
      if (force || errSig !== lastRemoteSettingsSig) {
        lastRemoteSettingsSig = errSig;
        wrap.innerHTML = `
          <div class="card">
            <div class="card-title">${esc(tr('remote_settings_title', { name: rp.name }))}</div>
            <p class="muted" style="color:var(--amber);margin-top:6px">${esc(tr('peer_unreachable_err', { name: rp.name }))}</p>
          </div>
        `;
      }
    } finally {
      remoteSettingsFetchInFlight = false;
    }
  }

  function renderRemoteDeviceSettings(rp, data, force = false) {
    const wrap = $('settingsContent');
    if (!wrap || !data) return;
    const otaInfo = (remoteOtaCheckInfo && remoteOtaCheckInfo._peerId === rp.id) ? remoteOtaCheckInfo : null;
    const sig = JSON.stringify({ id: rp.id, data, otaInfo, adbOut: remoteAdbTestOut, lang: currentLang() });
    if (!force && sig === lastRemoteSettingsSig) return;
    if (!force && document.activeElement && ['remoteDevNameInput', 'remoteHandleInput'].includes(document.activeElement.id)) return;
    lastRemoteSettingsSig = sig;

    const base = `/peer/${encodeURIComponent(rp.id)}`;
    const t = data.termux || {};
    const perms = data.permissions || {};
    const adb = data.adb || {};
    const ota = data.app_update || {};
    const curVer = data.app_version || '';
    const otaBusy = !!ota.busy;
    const otaWaiting = ota.phase === 'waiting_blockers';
    const otaHasUpd = !!(otaInfo?.has_update || ota.has_update);
    const otaLatestVer = otaInfo?.latest_version || ota.target_version || ota.latest_version || '';
    const otaNotes = otaInfo?.notes || ota.notes || '';
    const otaErr = (ota.phase === 'error' && ota.error) ? ota.error : (otaInfo && otaInfo.ok === false ? (otaInfo.error || '') : '');
    const blockers = Array.isArray(ota.blockers) ? ota.blockers : [];

    const authed = new Set(Array.isArray(t.authenticated_clis) ? t.authenticated_clis : []);
    const installed = new Set(Array.isArray(t.installed_clis) ? t.installed_clis : []);
    const cliUpdates = t.cli_updates || {};
    const cliVersions = t.cli_versions || {};
    const health = t.health_results || {};
    const anyCliBusy = !!(t.installing_cli || t.checking_cli || t.checking_updates);
    const curBackend = t.backend === 'linux_terminal' ? 'linux_terminal' : 'termux';

    const permItems = [
      ['Camera', perms.camera],
      ['Accessibility', perms.accessibility],
      ['Notifications', perms.notifications],
      ['Battery', perms.battery],
      ['Location', perms.location],
      ['Overlay', perms.overlay],
      ['Mic', perms.microphone],
      ['Bluetooth', perms.bluetooth],
    ];

    const refreshSvg = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 12a9 9 0 0 0-9-9 9.75 9.75 0 0 0-6.74 2.74L3 8"/><path d="M3 3v5h5"/><path d="M3 12a9 9 0 0 0 9 9 9.75 9.75 0 0 0 6.74-2.74L21 16"/><path d="M16 16h5v5"/></svg>`;

    wrap.innerHTML = `
      <!-- Card 1: Remote App OTA Update -->
      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">APP OTA UPDATE</div>
            <div class="card-title">${esc(tr('ota_card_title'))}</div>
          </div>
          <div style="display:inline-flex;align-items:center;gap:6px">
            <span class="pill ${otaWaiting ? 'warn' : (otaBusy ? 'info' : (otaHasUpd ? 'warn' : 'ok'))}">
              ${esc(otaWaiting ? tr('ota_pill_waiting') : otaBusy ? tr('ota_pill_dl', { pct: Number(ota.percent || 0) }) : (otaHasUpd ? tr('ota_pill_avail') : tr('ota_pill_latest')))}
            </span>
            <button type="button" class="refresh-circle-btn" id="btnRemoteOtaCheck" title="${esc(tr('check_updates'))}" aria-label="${esc(tr('check_updates'))}" ${otaBusy ? 'disabled' : ''}>${refreshSvg}</button>
          </div>
        </div>
        <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;padding:9px 11px;border-radius:10px;background:var(--surface);border:1px solid var(--border);margin-bottom:10px">
          <div>
            <div class="muted" style="font-size:11px">${esc(tr('ota_cap_cur_only'))}</div>
            <div style="font-family:var(--font-mono);font-weight:700;font-size:13px;color:var(--green)">v${esc(curVer)}${otaHasUpd && otaLatestVer ? ` <span style="color:var(--amber)">→ v${esc(otaLatestVer)}</span>` : ''}</div>
          </div>
          ${otaHasUpd && !otaBusy
            ? `<button type="button" class="btn emerald" id="btnRemoteOtaInstall" style="padding:6px 12px;font-size:12px" ${!adb.ready ? 'disabled' : ''}>${esc(tr('ota_btn_update_adb', { ver: 'v' + otaLatestVer }))}</button>`
            : (!otaBusy ? `<span style="font-size:12px;color:var(--green);font-weight:600">${esc(tr('ota_latest_mark'))}</span>` : '')}
        </div>
        ${otaNotes && otaHasUpd && !otaBusy ? `<div class="muted" style="font-size:11.5px;line-height:1.45;margin-bottom:8px">${esc(otaNotes)}</div>` : ''}
        ${!adb.ready && otaHasUpd ? `<div class="muted" style="font-size:11.5px;color:var(--amber);margin-bottom:8px">${esc(tr('remote_settings_ota_need_adb', { name: rp.name }))}</div>` : ''}
        ${otaWaiting ? `
          <div style="padding:9px 11px;border-radius:9px;background:rgba(245,158,11,0.1);border:1px solid rgba(245,158,11,0.35);margin-bottom:8px">
            <div style="font-size:12px;font-weight:700;color:var(--amber);margin-bottom:4px">${esc(tr('ota_msg_waiting_blockers'))}</div>
            ${blockers.map((b) => `<div style="font-size:11.5px">• <strong>${esc(b.label || b.id || '')}</strong>${b.detail ? ` <span class="muted">(${esc(b.detail)})</span>` : ''}</div>`).join('')}
            <div class="btn-row" style="margin-top:8px">
              <button type="button" class="btn outline" id="btnRemoteOtaReset" style="font-size:11.5px;padding:5px 10px">${esc(tr('ota_btn_reset'))}</button>
              <button type="button" class="btn amber grow" id="btnRemoteOtaForce" style="font-size:11.5px;padding:5px 10px">${esc(tr('ota_force_interrupt_btn'))}</button>
            </div>
          </div>
        ` : otaBusy ? `
          <div style="margin-bottom:6px;display:flex;justify-content:space-between;font-size:11.5px">
            <span style="color:var(--cyan)">${esc(ota.detail || ota.phase || tr('processing'))}</span>
            <strong>${Number(ota.percent || 0)}%</strong>
          </div>
          <div class="progress-bar"><div class="progress-fill" style="width:${Number(ota.percent || 0)}%"></div></div>
        ` : ''}
        ${otaErr ? `<div class="ota-err-box">${esc(otaErr)}</div>` : ''}
        <div class="peer-self-row" style="margin-top:8px">
          <div style="min-width:0">
            <div style="font-size:12px;font-weight:600">${esc(tr('ota_auto_label'))}</div>
            <div class="muted" style="font-size:11px;margin-top:1px">${esc(ota.auto_update_enabled !== false ? (adb.ready ? tr('ota_auto_on_sub') : tr('ota_auto_need_adb_sub')) : tr('ota_auto_off_sub'))}</div>
          </div>
          <button type="button" class="mt-switch ${ota.auto_update_enabled !== false ? 'on' : ''}" id="btnRemoteOtaAutoToggle" role="switch" aria-checked="${ota.auto_update_enabled !== false ? 'true' : 'false'}" aria-label="${esc(tr('ota_auto_label'))}"></button>
        </div>
      </div>

      <!-- Card 2: External CLI Harness & Linux Backend -->
      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">EXTERNAL CLI HARNESS</div>
            <div class="card-title">${esc(tr('remote_settings_cli_title'))}</div>
          </div>
          <div style="display:inline-flex;align-items:center;gap:6px">
            <button type="button" class="btn outline" id="btnRemoteTermuxSync" style="padding:4px 9px;font-size:11px">${esc(tr('remote_settings_sync_btn'))}</button>
            <button type="button" class="refresh-circle-btn ${t.checking_updates ? 'spinning' : ''}" id="btnRemoteCliCheck" title="${esc(tr('check_updates'))}" aria-label="${esc(tr('check_updates'))}" ${anyCliBusy ? 'disabled' : ''}>${refreshSvg}</button>
          </div>
        </div>
        <div class="seg-toggle" role="radiogroup" style="margin-bottom:10px">
          <button type="button" class="seg-toggle-btn ${curBackend === 'termux' ? 'active' : ''}" data-rbackend="termux" aria-pressed="${curBackend === 'termux' ? 'true' : 'false'}">Termux${t.base_ubuntu_ready ? ' ✓' : ''}</button>
          <button type="button" class="seg-toggle-btn ${curBackend === 'linux_terminal' ? 'active' : ''}" data-rbackend="linux_terminal" aria-pressed="${curBackend === 'linux_terminal' ? 'true' : 'false'}">Linux Terminal${t.linux_terminal_ready ? ' ✓' : ''}</button>
        </div>
        ${anyCliBusy ? `
          <div style="margin-bottom:10px;padding:8px 10px;border-radius:9px;background:var(--surface);border:1px solid var(--border)">
            <div style="display:flex;justify-content:space-between;align-items:center;font-size:11.5px;margin-bottom:5px">
              <span style="color:var(--cyan)">${esc(t.running_job_label || tr('processing'))}</span>
              <button type="button" class="btn outline" id="btnRemoteCliCancel" style="padding:2px 8px;font-size:11px">${esc(tr('cancel'))}</button>
            </div>
            <div class="progress-bar ${Number(t.job_progress || 0) <= 0 ? 'indeterminate' : ''}"><div class="progress-fill" style="width:${Number(t.job_progress || 0)}%"></div></div>
          </div>
        ` : ''}
        <div style="display:flex;flex-direction:column;gap:8px">
          ${(typeof CLIS !== 'undefined' ? CLIS : []).map((c) => {
            const isInst = installed.has(c.id);
            const isAuth = authed.has(c.id);
            const ver = cliVersions[c.id] || '';
            const upd = cliUpdates[c.id];
            const hasUpd = !!(upd && upd.has_update);
            const h = health[c.id];
            return `
              <div class="cli-item ${isAuth ? 'ready' : ''}">
                <div class="cli-top">
                  <img class="cli-icon" src="${esc(c.icon)}" alt="" />
                  <div class="cli-info">
                    <div class="cli-name-row">
                      <span class="cli-name">${esc(c.name)}</span>
                      ${ver ? `<span class="cli-ver">v${esc(ver)}</span>` : ''}
                      ${hasUpd ? `<span class="pill warn" style="font-size:10px">→ v${esc(upd.latest)}</span>` : ''}
                    </div>
                    <div class="cli-sub">
                      ${isAuth ? '✓ Signed in' : (isInst ? 'Installed (not signed in)' : 'Not installed')}
                      ${h ? ` · <span style="color:${h.ok ? 'var(--green)' : 'var(--red)'}">${esc(h.message || (h.ok ? 'OK' : 'Failed'))}</span>` : ''}
                    </div>
                  </div>
                  <div style="display:inline-flex;gap:5px;flex-shrink:0">
                    ${!isInst
                      ? `<button type="button" class="btn primary" data-rcli-inst="${esc(c.id)}" style="padding:5px 10px;font-size:11.5px" ${anyCliBusy ? 'disabled' : ''}>Install</button>`
                      : `${hasUpd ? `<button type="button" class="btn cyan" data-rcli-upd="${esc(c.id)}" style="padding:5px 10px;font-size:11.5px" ${anyCliBusy ? 'disabled' : ''}>${esc(tr('update_title'))}</button>` : ''}
                         <button type="button" class="btn outline" data-rcli-test="${esc(c.id)}" style="padding:5px 9px;font-size:11.5px" ${anyCliBusy ? 'disabled' : ''}>${esc(tr('remote_settings_cli_test'))}</button>`}
                  </div>
                </div>
              </div>
            `;
          }).join('')}
        </div>
      </div>

      <!-- Card 3: Wireless ADB Maintenance -->
      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">WIRELESS ADB</div>
            <div class="card-title">${esc(tr('remote_settings_adb_title'))}</div>
          </div>
          <span class="pill ${adb.ready ? 'ok' : (adb.paired ? 'warn' : 'info')}">${esc(adb.ready ? tr('drawer_state_connected') : (adb.paired ? 'Paired' : tr('drawer_state_off')))}</span>
        </div>
        ${adb.last_error ? `<div class="muted" style="font-size:11.5px;color:var(--amber);margin-bottom:8px">${esc(adb.last_error)}</div>` : ''}
        <div class="btn-row">
          <button type="button" class="btn outline grow" id="btnRemoteAdbReconnect">${esc(tr('remote_settings_adb_reconnect'))}</button>
          <button type="button" class="btn outline grow" id="btnRemoteAdbTest">${esc(tr('remote_settings_adb_test'))}</button>
        </div>
        ${remoteAdbTestOut ? `<div class="terminal" style="margin-top:8px">${esc(remoteAdbTestOut)}</div>` : ''}
      </div>

      <!-- Card 4: Device Identity & Permissions -->
      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">DEVICE</div>
            <div class="card-title">${esc(tr('remote_settings_dev_title'))}</div>
          </div>
          <span class="pill info">${esc(data.model || '')}</span>
        </div>
        <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px;margin-bottom:8px">
          <div>
            <div class="muted" style="font-size:11px;margin-bottom:3px">${esc(tr('remote_settings_dev_name_label'))}</div>
            <input class="field" id="remoteDevNameInput" value="${esc(data.device_name || rp.name || '')}" style="margin:0" />
          </div>
          <div>
            <div class="muted" style="font-size:11px;margin-bottom:3px">${esc(tr('remote_settings_handle_label'))}</div>
            <input class="field" id="remoteHandleInput" value="${esc(data.handle || '')}" style="margin:0;font-family:var(--font-mono)" />
          </div>
        </div>
        <button type="button" class="btn primary full" id="btnRemoteIdentitySave" style="margin-bottom:10px">${esc(tr('save'))}</button>
        <div style="display:flex;flex-wrap:wrap;gap:6px">
          ${permItems.map(([lbl, ok]) => `<span class="pill ${ok ? 'ok' : 'warn'}">${esc(lbl)}: ${esc(ok ? tr('remote_settings_perm_ok') : tr('remote_settings_perm_off'))}</span>`).join('')}
        </div>
      </div>

      <!-- Card 5: Protected Local-Only Notice -->
      <div class="card" style="border-style:dashed;opacity:0.85">
        <div class="card-title" style="font-size:13px">🔒 ${esc(tr('remote_settings_local_only_title'))}</div>
        <p class="muted" style="margin:6px 0 0 0;font-size:12px;line-height:1.5">${esc(tr('remote_settings_local_only_desc', { name: rp.name }))}</p>
      </div>
    `;

    $('btnRemoteOtaCheck')?.addEventListener('click', async (ev) => {
      const btn = ev.currentTarget;
      btn.disabled = true;
      btn.classList.add('spinning');
      try {
        const r = await api(`${base}/ui/app_update/check`, { method: 'POST', body: '{}' });
        if (r) remoteOtaCheckInfo = { ...r, _peerId: rp.id };
      } catch (e) {
        remoteOtaCheckInfo = { ok: false, error: e?.message || 'Check failed', _peerId: rp.id };
      }
      loadRemoteDeviceSettings(true);
    });
    $('btnRemoteOtaInstall')?.addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      await api(`${base}/ui/app_update/install`, { method: 'POST', body: '{}' }).catch(() => {});
      loadRemoteDeviceSettings(true);
    });
    $('btnRemoteOtaForce')?.addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      await api(`${base}/ui/app_update/force_install`, { method: 'POST', body: '{}' }).catch(() => {});
      loadRemoteDeviceSettings(true);
    });
    $('btnRemoteOtaReset')?.addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      await api(`${base}/ui/app_update/reset`, { method: 'POST', body: '{}' }).catch(() => {});
      loadRemoteDeviceSettings(true);
    });
    $('btnRemoteOtaAutoToggle')?.addEventListener('click', async (ev) => {
      const curOn = ota.auto_update_enabled !== false;
      ev.currentTarget.disabled = true;
      await api(`${base}/ui/app_update/auto`, { method: 'POST', body: JSON.stringify({ enabled: !curOn }) }).catch(() => {});
      loadRemoteDeviceSettings(true);
    });
    $('btnRemoteTermuxSync')?.addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      await api(`${base}/ui/termux/sync`, { method: 'POST', body: '{}' }).catch(() => {});
      loadRemoteDeviceSettings(true);
    });
    $('btnRemoteCliCheck')?.addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      await api(`${base}/ui/cli/check_updates`, { method: 'POST', body: '{}' }).catch(() => {});
      loadRemoteDeviceSettings(true);
    });
    $('btnRemoteCliCancel')?.addEventListener('click', async () => {
      await api(`${base}/ui/cli/cancel_job`, { method: 'POST', body: '{}' }).catch(() => {});
      loadRemoteDeviceSettings(true);
    });
    wrap.querySelectorAll('[data-rbackend]').forEach((b) => {
      b.onclick = async () => {
        await api(`${base}/ui/linux/backend`, { method: 'POST', body: JSON.stringify({ backend: b.dataset.rbackend }) }).catch(() => {});
        loadRemoteDeviceSettings(true);
        pollOnce();
      };
    });
    wrap.querySelectorAll('[data-rcli-inst]').forEach((b) => {
      b.onclick = async () => {
        b.disabled = true;
        await api(`${base}/ui/cli/install`, { method: 'POST', body: JSON.stringify({ cli: b.dataset.rcliInst }) }).catch(() => {});
        loadRemoteDeviceSettings(true);
      };
    });
    wrap.querySelectorAll('[data-rcli-upd]').forEach((b) => {
      b.onclick = async () => {
        b.disabled = true;
        await api(`${base}/ui/cli/update`, { method: 'POST', body: JSON.stringify({ cli: b.dataset.rcliUpd }) }).catch(() => {});
        loadRemoteDeviceSettings(true);
      };
    });
    wrap.querySelectorAll('[data-rcli-test]').forEach((b) => {
      b.onclick = async () => {
        b.disabled = true;
        await api(`${base}/ui/cli/health`, { method: 'POST', body: JSON.stringify({ cli: b.dataset.rcliTest }) }).catch(() => {});
        loadRemoteDeviceSettings(true);
      };
    });
    $('btnRemoteAdbReconnect')?.addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      const r = await api(`${base}/ui/adb/connect`, { method: 'POST', body: '{}' }).catch((e) => ({ ok: false, error: e?.message }));
      remoteAdbTestOut = r?.ok ? 'ADB reconnected.' : (r?.error || JSON.stringify(r));
      loadRemoteDeviceSettings(true);
    });
    $('btnRemoteAdbTest')?.addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      const r = await api(`${base}/ui/adb/test`, { method: 'POST', body: '{}' }).catch((e) => ({ ok: false, error: e?.message }));
      remoteAdbTestOut = r?.output || r?.error || JSON.stringify(r);
      loadRemoteDeviceSettings(true);
    });
    $('btnRemoteIdentitySave')?.addEventListener('click', async (ev) => {
      const device_name = ($('remoteDevNameInput')?.value || '').trim();
      const handle = ($('remoteHandleInput')?.value || '').trim().replace(/^@+/, '');
      if (!device_name && !handle) return;
      ev.currentTarget.disabled = true;
      const body = {};
      if (device_name) body.device_name = device_name;
      if (handle) body.handle = handle;
      await api(`${base}/ui/prefs`, { method: 'POST', body: JSON.stringify(body) }).catch(() => {});
      loadRemoteDeviceSettings(true);
      pollOnce();
    });
  }

  function renderSettings(st, force = false) {
    if (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) {
      loadRemoteDeviceSettings(force);
      return;
    }
    const r = st.remote || { enabled: false, port: 33390, lan_ip: '', token: '', url: '' };
    const rl = st.relay || { enabled: false, connected: false, url: '', remaining_sec: 0, req_count: 0, status_text: '', error: '' };
    const pm = st.peers || { local_device_name: '', standby_enabled: true, mesh_connected: false, mesh_error: '', peer_count: 0, peers: [], active_invite: null, just_paired_name: '' };
    if (peerInviteModalActive && pm.just_paired_name) {
      peerInviteModalActive = false;
      peerNoticeIsErr = false;
      peerNoticeText = tr('meme_paired_ok', { name: pm.just_paired_name });
      closeModal();
    }
    const adb = st.adb || { paired: false, connected: false, enabled: true, ready: false, discovered_pairing_port: 0, last_error: null };
    const ac = st.aicore || { status: 'UNAVAILABLE', available: false, downloadable: false, downloading: false };
    const ab = st.auto_blocker || { present: false, enabled: false };
    const ota = st.app_update || { phase: 'idle', busy: false, target_version: '', downloaded_bytes: 0, total_bytes: 0, percent: 0, detail: '', method: '', error: '' };
    const up = uiPrefsState;
    const rlSig = { enabled: rl.enabled, connected: rl.connected, url: rl.url, unlimited: !!rl.unlimited, remMin: Math.ceil((rl.remaining_sec || 0) / 60), error: rl.error, status_text: rl.status_text };
    const pmSig = { standby: !!pm.standby_enabled, lan: pm.lan_direct_enabled !== false, lanPort: pm.lan_port || 0, lanDisc: pm.lan_discovered_count || 0, conn: !!pm.mesh_connected, err: pm.mesh_error || '', dev: pm.local_device_name || '', h: pm.local_handle || '', list: pm.peers || [], inv: pm.active_invite?.kid || '', jp: pm.just_paired_name || '', n: peerNoticeText, ne: peerNoticeIsErr };
    const sig = JSON.stringify({ t: st.termux, p: st.permissions, r, rl: rlSig, pm: pmSig, rttl: relayTtlPref, adb, adbPair: adbShowPairForm, adbOut: adbTestOutput, ac, ab, ota, up, acOut: aiCoreTestOutput, upd: appUpdateInfo, sh: storageHealthInfo?.checked_at_ms || 0, shl: storageHealthLoading, shb: storageCleanBusy, shn: storageCleanNotice, she: storageCleanErr, v: st.status.app_version, lang: langPref, cl: currentLang() });
    if (!force && sig === lastSettingsSig) return;
    if (!force && document.activeElement && (
      ['authCodeInput', 'adbPairPort', 'adbPairCode', 'ghDefaultRepo', 'ghGitName', 'ghGitEmail'].includes(document.activeElement.id) ||
      ['authCodeInput', 'adbPairPort', 'adbPairCode', 'ghDefaultRepo', 'ghGitName', 'ghGitEmail'].includes(document.activeElement.dataset?.sc)
    )) return;
    lastSettingsSig = sig;

    const wrap = $('settingsContent');
    const cards = buildSettingsCards(st);
    wrap.innerHTML = [
      cards.appearance,
      cards.remote,
      cards.peers,
      cards.adb,
      cards.cli,
      cards.github,
      cards.aicore,
      cards.permissions,
      cards.storage,
      cards.ota,
    ].join('\n');
    bindSettingsContainer(wrap, st);
  }

  let lastOpenedRemoteAuthUrl = '';
  function buildSettingsCards(st) {
    const r = st.remote || { enabled: false, port: 33390, lan_ip: '', token: '', url: '' };
    const rl = st.relay || { enabled: false, connected: false, url: '', remaining_sec: 0, req_count: 0, status_text: '', error: '' };
    const pm = st.peers || { local_device_name: st.status?.device_name || 'Android', standby_enabled: true, mesh_connected: false, mesh_error: '', peer_count: 0, peers: [], active_invite: null, just_paired_name: '' };
    const adb = st.adb || { paired: false, connected: false, enabled: true, ready: false, discovered_pairing_port: 0, last_error: null };
    const ac = st.aicore || { status: 'UNAVAILABLE', available: false, downloadable: false, downloading: false };
    const ab = st.auto_blocker || { present: false, enabled: false };
    const ota = st.app_update || { phase: 'idle', busy: false, target_version: '', downloaded_bytes: 0, total_bytes: 0, percent: 0, detail: '', method: '', error: '' };
    const up = uiPrefsState;
    const t = st.termux;
    const p = st.permissions;
    const inst = new Set(t.installed_clis || []);
    const auth = new Set(t.authenticated_clis || []);
    const anyBusy = !!(t.installing_cli || t.checking_cli);
    const updates = Object.entries(t.cli_updates || {}).filter(([, u]) => u.has_update);
    const refreshSvg = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M21 12a9 9 0 0 0-9-9 9.75 9.75 0 0 0-6.74 2.74L3 8"/><path d="M3 3v5h5"/><path d="M3 12a9 9 0 0 0 9 9 9.75 9.75 0 0 0 6.74-2.74L21 16"/><path d="M16 16h5v5"/></svg>';
    const upgradeSvg = '<svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round" style="flex-shrink:0" aria-hidden="true"><circle cx="12" cy="12" r="10"/><path d="m16 12-4-4-4 4"/><path d="M12 16V8"/></svg>';

    const isAvf = t.backend === 'linux_terminal';
    const hasAvf = !!(t.linux_terminal_installed || isAvf);
    const backendSwitcherHtml = hasAvf ? `
      <div class="seg-toggle" style="margin-bottom:8px" role="radiogroup">
        <button type="button" class="seg-toggle-btn ${!isAvf ? 'active' : ''}" data-set-backend="termux" aria-pressed="${!isAvf ? 'true' : 'false'}">${esc(tr('backend_termux'))}</button>
        <button type="button" class="seg-toggle-btn ${isAvf ? 'active' : ''}" data-set-backend="linux_terminal" aria-pressed="${isAvf ? 'true' : 'false'}">${esc(tr('backend_avf'))}</button>
      </div>
    ` : '';

    let harnessHtml = '';
    if (isAvf && !t.linux_terminal_installed) {
      harnessHtml = `<p class="muted">${esc(tr('avf_not_inst'))}</p>`;
    } else if (isAvf && !t.linux_terminal_ready) {
      if (t.avf_configured) {
        harnessHtml = `
          <p class="muted" style="color:var(--amber)">${esc(tr('avf_sleeping_desc'))}</p>
          <div class="btn-row">
            <button class="btn cyan grow" id="btnAvfCopyOpen">${esc(tr('avf_wake_open'))}</button>
            <button class="btn outline" id="btnAvfProbe">${esc(tr('avf_check_conn'))}</button>
          </div>
          <details style="margin-top:8px">
            <summary class="muted" style="cursor:pointer;font-size:12px">${esc(tr('avf_show_setup_cmd'))}</summary>
            <div class="terminal" style="user-select:all;margin-top:6px">${esc(t.avf_setup_cmd || '')}</div>
          </details>
        `;
      } else {
        harnessHtml = `
          <p class="muted">${esc(tr('avf_setup_desc'))}</p>
          <div class="terminal" style="user-select:all">${esc(t.avf_setup_cmd || '')}</div>
          <button class="btn cyan full" id="btnAvfCopyOpen">${esc(tr('avf_copy_open'))}</button>
          <button class="btn outline full" id="btnAvfProbe">${esc(tr('avf_check_conn'))}</button>
        `;
      }
    } else if (!isAvf && t.stage === 'NEED_TERMUX') {
      harnessHtml = `
        <p class="muted">${esc(tr('termux_need_apk'))}</p>
        ${t.download_progress != null ? `<div class="progress-bar"><div class="progress-fill" style="width:${t.download_progress}%"></div></div>` : ''}
        <button class="btn cyan full" id="tDlApk">${esc(tr('termux_dl_apk'))}</button>
      `;
    } else if (!isAvf && t.stage === 'NEED_RUN_COMMAND_PERMISSION') {
      harnessHtml = `
        <p class="muted">${esc(tr('termux_need_perm'))}</p>
        <button class="btn cyan full" id="tGrantRun">${esc(tr('termux_grant_perm'))}</button>
      `;
    } else if (!isAvf && t.stage === 'NEED_EXTERNAL_APPS') {
      harnessHtml = `
        <p class="muted">${esc(tr('termux_ext_desc'))}</p>
        <div class="terminal">${esc(t.enable_cmd)}</div>
        <button class="btn cyan full" id="tCopyOpen">${esc(tr('termux_copy_open'))}</button>
        <button class="btn outline full" id="tMarkExt">${esc(tr('termux_already_set'))}</button>
      `;
    } else if (!isAvf && t.stage === 'NEED_BASE_UBUNTU') {
      harnessHtml = `
        <p class="muted">${esc(tr('termux_base_desc'))}</p>
        <button class="btn emerald full" id="tInstallBase">${esc(tr('termux_install_base'))}</button>
      `;
    } else if (!isAvf && t.stage === 'BOOTSTRAPPING') {
      harnessHtml = `
        <div class="card-header"><span class="muted" style="color:var(--cyan)">${esc(t.running_job_label || tr('processing'))}</span><strong style="color:var(--green)">${t.job_progress}%</strong></div>
        <div class="progress-bar"><div class="progress-fill" style="width:${t.job_progress}%"></div></div>
        <button class="btn outline full" id="tCancelJob">${esc(tr('cancel'))}</button>
      `;
    } else {
      const avfBanner = isAvf ? `<p class="muted" style="color:var(--green);margin-bottom:6px">${esc(tr('avf_connected', { info: t.linux_terminal_info || 'debian' }))}</p>` : '';
      const errBanner = t.error_text ? `
        <div class="cli-item" style="border-color:rgba(239,68,68,0.5);background:rgba(239,68,68,0.08);margin-bottom:8px">
          <div style="font-size:12px;color:var(--red);line-height:1.45;word-break:break-word">⚠ ${esc(t.error_text)}</div>
        </div>
      ` : '';
      const updateBanner = updates.length >= 2 ? `
        <div class="cli-item" style="border-color:rgba(245,158,11,0.5);background:var(--amber-soft)">
          <div class="card-header">
            <strong style="color:var(--amber);font-size:13px">${esc(tr('cli_updates_avail', { n: updates.length }))}</strong>
            <button class="btn amber" style="padding:5px 10px;font-size:12px" id="tUpdAll" ${anyBusy ? 'disabled' : ''}>${upgradeSvg} ${esc(tr('update_all'))}</button>
          </div>
        </div>
      ` : '';

      harnessHtml = `
        ${avfBanner}
        ${errBanner}
        ${updateBanner}
        ${CLIS.map((c) => {
          const isInst = inst.has(c.id);
          const isAuth = auth.has(c.id);
          const isInstNow = t.installing_cli === c.id;
          const isChkNow = t.checking_cli === c.id;
          const isAuthNow = t.authenticating_cli === c.id;
          const ver = (t.cli_versions && t.cli_versions[c.id]) || (t.cli_updates?.[c.id]?.current) || '';
          const upd = t.cli_updates?.[c.id];
          const hlth = t.health_results?.[c.id];
          let sub = '';
          let subColor = 'var(--ink-secondary)';
          if (isInstNow) { sub = t.running_job_label || tr('processing'); subColor = 'var(--cyan)'; }
          else if (isAuthNow) {
            sub = t.auth_code_submitted
              ? tr('auth_verifying_title')
              : (t.pending_auth_url ? tr('auth_waiting_title') : tr('auth_preparing_title'));
            subColor = 'var(--cyan)';
          }
          else if (isChkNow) { sub = tr('checking_mcp'); subColor = 'var(--cyan)'; }
          else if (hlth) { sub = hlth.message; subColor = hlth.ok ? 'var(--green)' : 'var(--amber)'; }
          else if (upd?.has_update) { sub = tr('update_avail_sub', { cur: upd.current, lat: upd.latest }); subColor = 'var(--amber)'; }
          else if (isAuth) { sub = tr('mcp_ok'); subColor = 'var(--green)'; }
          else if (isInst) { sub = tr('signin_required'); subColor = 'var(--amber)'; }
          else { sub = tr('not_installed'); }

          return `
            <div class="cli-item ${isAuth ? 'ready' : ''}">
              <div class="cli-top">
                <img class="cli-icon" src="${c.icon}" alt="${c.name}" />
                <div class="cli-info">
                  <div class="cli-name-row">
                    <span class="cli-name">${c.name}</span>
                    ${isInst && ver ? `<span class="cli-ver">v${esc(ver)}</span>` : ''}
                  </div>
                  <div class="cli-sub" style="color:${subColor}">${esc(sub)}</div>
                </div>
                ${isInstNow
                  ? `<strong style="color:var(--green);font-size:13px">${t.job_progress}%</strong>`
                  : !isInst
                  ? `<button class="btn cyan" style="padding:6px 12px;font-size:12px" data-inst="${c.id}" ${anyBusy ? 'disabled' : ''}>${esc(tr('install_btn'))}</button>`
                  : `<span class="pill ${isAuth ? 'ok' : 'warn'}">${isAuth ? esc(tr('ready_pill')) : esc(tr('not_signed_in_pill'))}</span>`}
              </div>
              ${isInst && !isInstNow && !isAuthNow ? `
                <div class="btn-row">
                  ${!isAuth
                    ? `<button class="btn cyan grow" data-signin="${c.id}" ${anyBusy ? 'disabled' : ''}>${esc(tr('sign_in'))}</button>`
                    : `<button class="btn emerald grow" data-health="${c.id}" ${anyBusy ? 'disabled' : ''}>${isChkNow ? esc(tr('checking')) : esc(tr('test_conn'))}</button>`}
                  ${upd?.has_update ? `
                    <button class="btn amber" style="padding:7px 11px;font-size:12px;white-space:nowrap" data-upd-ask="${c.id}" ${anyBusy ? 'disabled' : ''}>${upgradeSvg} ${esc(upd.latest ? tr('cli_update_ver_btn', { ver: upd.latest }) : tr('update_btn'))}</button>
                  ` : ''}
                  ${isAuth ? `
                    <button class="icon-btn" data-signin="${c.id}" title="${esc(tr('re_signin_title'))}" ${anyBusy ? 'disabled' : ''}>
                      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2"><path d="M21 2l-2 2m-7.61 7.61a5.5 5.5 0 1 1-7.778 7.778 5.5 5.5 0 0 1 7.777-7.777zm0 0L15.5 7.5m0 0l3 3L22 7l-3-3m-3.5 3.5L19 4"/></svg>
                    </button>
                    <button class="icon-btn amber" data-signout="${c.id}" title="${esc(tr('sign_out_title'))}" ${anyBusy ? 'disabled' : ''}>
                      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4"/><polyline points="16 17 21 12 16 7"/><line x1="21" y1="12" x2="9" y2="12"/></svg>
                    </button>` : ''}
                </div>
              ` : ''}
              ${isInstNow ? `
                <div class="progress-bar"><div class="progress-fill" style="width:${t.job_progress}%"></div></div>
                <button class="btn outline full" style="margin-top:6px;font-size:12px;padding:6px 10px" id="tCancelJob">${esc(tr('cancel'))}</button>
              ` : ''}
              ${isAuthNow ? (
                t.auth_code_submitted ? `
                  <div style="margin-top:6px;padding:12px;border-radius:10px;background:rgba(16,185,129,0.08);border:1px solid rgba(16,185,129,0.35);display:flex;flex-direction:column;gap:8px">
                    <div style="display:flex;align-items:center;gap:8px;font-size:12.5px;color:var(--green);font-weight:700">
                      <span class="dot running" style="flex-shrink:0"></span>
                      <span>${esc(tr('auth_verifying_title'))}</span>
                    </div>
                    <div class="muted" style="font-size:12px">${esc(tr('auth_verifying_desc'))}</div>
                    <div class="progress-bar indeterminate"><div class="progress-fill"></div></div>
                    <button class="btn outline full" style="font-size:12px;padding:6px 10px" id="btnCancelAuth">${esc(tr('cancel'))}</button>
                  </div>
                ` : !t.pending_auth_url ? `
                  <div style="margin-top:6px;padding:12px;border-radius:10px;background:rgba(56,189,248,0.08);border:1px solid rgba(56,189,248,0.35);display:flex;flex-direction:column;gap:8px">
                    <div style="display:flex;align-items:center;gap:8px;font-size:12.5px;color:var(--cyan);font-weight:700">
                      <span class="dot running" style="flex-shrink:0"></span>
                      <span>${esc(tr('auth_preparing_title'))}</span>
                    </div>
                    <div class="muted" style="font-size:12px">${esc(tr('auth_preparing_desc'))}</div>
                    <div class="progress-bar indeterminate"><div class="progress-fill" style="background:var(--cyan)"></div></div>
                    <button class="btn outline full" style="font-size:12px;padding:6px 10px" id="btnCancelAuth">${esc(tr('cancel'))}</button>
                  </div>
                ` : (t.pending_device_code ? `
                  <div style="margin-top:6px;padding:12px;border-radius:10px;background:rgba(56,189,248,0.08);border:1px solid rgba(56,189,248,0.35);display:flex;flex-direction:column;gap:10px">
                    <div style="display:flex;align-items:center;justify-content:space-between;gap:12px;padding:10px 14px;border-radius:10px;background:var(--bg-raised);border:1px solid rgba(34,211,238,0.45)">
                      <div style="display:flex;flex-direction:column;gap:2px;min-width:0">
                        <div style="font-size:11px;font-weight:600;color:var(--ink-muted);line-height:1.2">Device Code</div>
                        <div style="font-family:var(--font-mono);font-size:20px;font-weight:800;letter-spacing:0.1em;color:var(--cyan);line-height:1.25;user-select:all">${esc(t.pending_device_code)}</div>
                      </div>
                      <button class="btn cyan" style="padding:7px 14px;font-size:12px;flex-shrink:0" id="btnCopyDeviceCode" data-dcode="${esc(t.pending_device_code)}">Copy</button>
                    </div>
                    <div class="muted" style="font-size:12px">${currentLang() === 'ja' ? '「サインインページを開く」を押すとコードが自動コピーされ、ブラウザが開きます。' : 'Click Open Sign-In Page to copy the code and open the sign-in tab.'}</div>
                    <div class="btn-row">
                      <button class="btn emerald grow" style="font-size:12.5px;padding:8px 12px" id="btnReopenAuthUrl">${currentLang() === 'ja' ? 'サインインページを開く ↗' : 'Open Sign-In Page ↗'}</button>
                      <button class="btn outline" id="btnCancelAuth">${esc(tr('cancel'))}</button>
                    </div>
                  </div>
                ` : (!bridge() && lastOpenedRemoteAuthUrl !== t.pending_auth_url) ? `
                  <div style="margin-top:6px;padding:12px;border-radius:10px;background:rgba(56,189,248,0.08);border:1px solid rgba(56,189,248,0.35);display:flex;flex-direction:column;gap:10px">
                    <div class="muted" style="font-size:12px;line-height:1.5">${currentLang() === 'ja' ? '準備ができました。下のボタンからサインインしてください。<br>※ 認証後に「このサイトにアクセスできません」と表示されても正常です。そのままアドレスバーの URL をコピーしてここに戻ってきてください。' : 'Ready. Click below to sign in.<br>Note: Seeing "This site can\'t be reached" after approving is normal — just copy the URL from the address bar and paste it back here.'}</div>
                    <div class="btn-row">
                      <button class="btn emerald grow" style="font-size:12.5px;padding:8px 12px" id="btnReopenAuthUrl">${currentLang() === 'ja' ? 'サインインページを開く ↗' : 'Open Sign-In Page ↗'}</button>
                      <button class="btn outline" id="btnCancelAuth">${esc(tr('cancel'))}</button>
                    </div>
                  </div>
                ` : `
                  <div style="margin-top:6px;padding:12px;border-radius:10px;background:rgba(56,189,248,0.08);border:1px solid rgba(56,189,248,0.35);display:flex;flex-direction:column;gap:8px">
                    <div class="muted" style="font-size:12px">${!bridge()
                      ? (currentLang() === 'ja' ? '認証後に表示されたコード、またはリダイレクト先の http://localhost:... URL を貼り付けて送信してください（接続拒否画面で OK です）。' : 'Paste the auth code OR the redirected http://localhost:... URL below (the connection-refused page is expected).')
                      : esc(tr('auth_waiting_desc'))}</div>
                    <input class="field" id="authCodeInput" placeholder="${!bridge() ? (currentLang() === 'ja' ? '認証コード または http://localhost:... URL' : 'Auth code or http://localhost:... URL') : esc(tr('auth_code_ph'))}" autocomplete="off" autocorrect="off" autocapitalize="off" spellcheck="false" />
                    <div class="btn-row">
                      <button class="btn emerald grow" id="btnSubmitAuthCode" data-auth-cli="${c.id}">${esc(tr('auth_submit_code'))}</button>
                      <button class="btn outline" id="btnCancelAuth">${esc(tr('cancel'))}</button>
                    </div>
                    <button class="btn outline full" style="font-size:11.5px;padding:5px 10px" id="btnReopenAuthUrl">${esc(tr('auth_reopen_browser'))} ↗</button>
                  </div>
                `)
              ) : ''}
            </div>
          `;
        }).join('')}
      `;
    }

    const permItems = [
      { key: 'accessibility', label: tr('perm_a11y'), ok: p.accessibility, fn: 'openAccessibilitySettings' },
      { key: 'notifications', label: tr('perm_notif'), ok: p.notifications, fn: 'openNotificationListenerSettings' },
      { key: 'camera', label: tr('perm_camera'), ok: p.camera, fn: 'requestCameraPermission' },
      { key: 'microphone', label: currentLang() === 'ja' ? 'マイク（音声録音）' : 'Microphone (Audio)', ok: p.microphone, fn: 'requestMicrophonePermission' },
      { key: 'bluetooth', label: currentLang() === 'ja' ? 'Bluetooth / BLE' : 'Bluetooth / BLE', ok: p.bluetooth, fn: 'requestBluetoothPermission' },
      { key: 'media_images', label: currentLang() === 'ja' ? '写真・スクリーンショット' : 'Photos & Screenshots', ok: p.media_images, fn: 'requestMediaImagesPermission' },
      { key: 'location', label: tr('perm_loc'), ok: p.location, fn: 'requestLocationPermission' },
      { key: 'battery', label: tr('perm_battery'), ok: p.battery, fn: 'requestIgnoreBatteryOptimizations' },
      { key: 'post_notifications', label: tr('perm_post_notif'), ok: p.post_notifications, fn: 'requestPostNotificationsPermission' },
      { key: 'overlay', label: tr('perm_overlay'), ok: p.overlay, fn: 'openOverlaySettings' },
    ];

    const accents = [
      { id: 'cyan', color: '#22d3ee' },
      { id: 'emerald', color: '#10b981' },
      { id: 'violet', color: '#8b5cf6' },
      { id: 'amber', color: '#f59e0b' },
      { id: 'rose', color: '#f43f5e' },
    ];
    const langCardHtml = `
      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">${esc(tr('ui_appearance_sec'))}</div>
            <div class="card-title">${esc(tr('ui_appearance_title'))}</div>
          </div>
          <span class="pill info">${esc((up.theme || 'dark').toUpperCase())} · ${currentLang().toUpperCase()}</span>
        </div>
        <div class="muted" style="font-size:11.5px;margin-bottom:4px">${esc(tr('ui_theme_label'))}</div>
        <div class="btn-row" style="margin-bottom:10px">
          <button class="btn ${(up.theme || 'dark') === 'dark' ? 'cyan' : 'outline'} grow" data-set-theme="dark">🌙 ${esc(tr('ui_theme_dark'))}</button>
          <button class="btn ${up.theme === 'light' ? 'cyan' : 'outline'} grow" data-set-theme="light">☀️ ${esc(tr('ui_theme_light'))}</button>
          <button class="btn ${up.theme === 'auto' ? 'cyan' : 'outline'} grow" data-set-theme="auto">🌗 ${esc(tr('ui_theme_auto'))}</button>
        </div>
        <div style="display:flex;justify-content:space-between;align-items:center;gap:12px;flex-wrap:wrap;margin-bottom:10px">
          <div>
            <div class="muted" style="font-size:11.5px;margin-bottom:2px">${esc(tr('ui_accent_label'))}</div>
            <div class="accent-row">
              ${accents.map((a) => `<button class="accent-dot ${(up.accent || 'cyan') === a.id ? 'active' : ''}" style="background:${a.color}" data-set-accent="${a.id}" title="${a.id}"></button>`).join('')}
            </div>
          </div>
          <div style="flex:1;min-width:160px">
            <div class="muted" style="font-size:11.5px;margin-bottom:4px">${esc(tr('ui_font_label'))}</div>
            <div class="btn-row">
              <button class="btn ${Number(up.font_scale || 1) < 0.96 ? 'cyan' : 'outline'} grow" style="padding:5px 8px;font-size:11.5px" data-set-fscale="0.9">${esc(tr('ui_font_sm'))}</button>
              <button class="btn ${Number(up.font_scale || 1) >= 0.96 && Number(up.font_scale || 1) <= 1.06 ? 'cyan' : 'outline'} grow" style="padding:5px 8px;font-size:11.5px" data-set-fscale="1.0">${esc(tr('ui_font_md'))}</button>
              <button class="btn ${Number(up.font_scale || 1) > 1.06 ? 'cyan' : 'outline'} grow" style="padding:5px 8px;font-size:11.5px" data-set-fscale="1.12">${esc(tr('ui_font_lg'))}</button>
            </div>
          </div>
        </div>
        <div class="muted" style="font-size:11.5px;margin-bottom:4px">${esc(tr('lang_title'))}</div>
        <div class="btn-row" style="margin-bottom:10px">
          <button class="btn ${langPref === 'auto' ? 'cyan' : 'outline'} grow" data-set-lang="auto">${esc(tr('lang_auto'))}</button>
          <button class="btn ${langPref === 'en' ? 'cyan' : 'outline'} grow" data-set-lang="en">English</button>
          <button class="btn ${langPref === 'ja' ? 'cyan' : 'outline'} grow" data-set-lang="ja">日本語</button>
        </div>
        <div class="muted" style="font-size:11.5px;margin-bottom:4px">${currentLang() === 'ja' ? 'デバイス名（ブラウザタイトル・ヘッダーに表示）' : 'Device Name (shown in browser title & header)'}</div>
        <div class="btn-row">
          <input class="field" id="inpDeviceName" value="${esc(st.ui_prefs?.device_name || st.status?.device_name || '')}" placeholder="${esc(st.ui_prefs?.default_device_name || 'Android')}" style="flex:1;padding:6px 10px;font-size:12.5px" />
          <button class="btn cyan" style="padding:6px 12px;font-size:12px" id="btnSaveDeviceName">${esc(tr('save'))}</button>
        </div>
        ${up.custom_css ? `
          <div class="btn-row" style="margin-top:10px;align-items:center">
            <span class="muted" style="flex:1;margin:0;font-size:11.5px;color:var(--amber)">✨ ${esc(tr('ui_custom_css_active'))}</span>
            <button class="btn outline" style="padding:5px 10px;font-size:11.5px" id="btnClearCustomCss">${esc(tr('ui_custom_css_clear'))}</button>
          </div>
        ` : ''}
      </div>
    `;

    const isRemote = !bridge();
    const devOnlyLbl = currentLang() === 'ja' ? '端末側で操作' : 'Device only';
    const remotePermNote = currentLang() === 'ja'
      ? '※ Android の設定画面や確認ダイアログを開く操作は、リモートからは実行できません（端末側で操作してください）。'
      : 'Actions that open Android Settings or system dialogs can only be performed directly on the device.';
    const remoteOtaNote = currentLang() === 'ja'
      ? '※ Wireless ADB が未接続のため、更新には Android 端末側でのインストール確認が必要です（リモートからは実行不可）。'
      : 'Wireless ADB is not connected; installing updates requires on-device confirmation and is disabled from remote.';

    const rlPillClass = rl.connected ? 'ok' : (rl.enabled ? 'info' : 'warn');
    const rlUnlimited = !!rl.unlimited;
    const rlRemMin = Math.max(1, Math.ceil((rl.remaining_sec || 0) / 60));
    const rlRemLabel = rlUnlimited
      ? (currentLang() === 'ja' ? '無制限' : 'No limit')
      : tr('relay_rem_min', { min: rlRemMin });
    const rlPillText = rl.connected
      ? `ON · ${rlRemLabel}`
      : rl.enabled
      ? tr('processing')
      : 'OFF';
    const ttlChoices = [
      { v: 30, label: currentLang() === 'ja' ? '30分' : '30m' },
      { v: 120, label: currentLang() === 'ja' ? '2時間' : '2h' },
      { v: 480, label: currentLang() === 'ja' ? '8時間' : '8h' },
      { v: 0, label: currentLang() === 'ja' ? '無制限' : '∞' },
    ];

    const remoteCardHtml = `
      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">Remote Web UI &amp; Rescue (Relay · LAN)</div>
            <div class="card-title">${esc(tr('remote_title'))}</div>
          </div>
          <span class="pill ${(r.enabled || rl.connected) ? 'ok' : (rl.enabled ? 'info' : 'warn')}">${rl.connected ? 'RELAY ON' : (r.enabled ? 'LAN ON' : esc(tr('local_only')))}</span>
        </div>

        <div class="remote-sub">
          <div class="remote-sub-head">
            <span class="remote-sub-title">${esc(tr('remote_relay_sub'))}</span>
            <span class="pill ${rlPillClass}">${esc(rlPillText)}</span>
          </div>
          ${rl.error ? `<p class="muted" style="color:var(--red);margin-bottom:6px">${esc(rl.error)}</p>` : ''}
          ${rl.enabled ? `
            ${rl.connected && rl.url ? `
              <div class="url-box" style="margin-bottom:6px">${esc(rl.url)}</div>
              <div class="btn-row">
                <button class="btn cyan grow" style="padding:7px 10px;font-size:12px" id="btnCopyRelayUrl">${esc(tr('copy_url'))}</button>
                <button class="icon-btn" id="btnShowRelayQr" title="${esc(tr('show_qr'))}">
                  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="3" width="7" height="7"/><rect x="14" y="3" width="7" height="7"/><rect x="3" y="14" width="7" height="7"/><path d="M14 14h3v3h-3zM20 14v3h-3M14 20h7"/></svg>
                </button>
                <button class="btn outline" style="padding:7px 10px;font-size:12px" id="btnRelayStop">${esc(tr('stop'))}</button>
              </div>
              <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap;margin-top:6px">
                <span class="muted" style="font-size:11px;margin:0">${esc(rlRemLabel)} · ${esc(tr('relay_reqs', { n: rl.req_count || 0 }))}</span>
                ${(rlUnlimited || isRemote) ? '' : `
                  <div style="display:flex;gap:5px">
                    <button class="btn outline" style="padding:3px 8px;font-size:11px" id="btnRelayExtend">+1h</button>
                    <button class="btn outline" style="padding:3px 8px;font-size:11px" id="btnRelayUnlimited">${currentLang() === 'ja' ? '無制限にする' : 'No limit'}</button>
                  </div>
                `}
              </div>
            ` : `
              <p class="muted" style="color:var(--cyan);margin-bottom:6px">${esc(rl.status_text || tr('relay_connecting'))}</p>
              <div class="progress-bar indeterminate" style="margin-bottom:8px"><div class="progress-fill" style="background:var(--cyan)"></div></div>
              <button class="btn outline full" style="padding:7px 10px;font-size:12px" id="btnRelayStop">${esc(tr('stop'))}</button>
            `}
          ` : `
            <p class="muted" style="margin:0 0 8px 0;font-size:12px">${esc(tr('relay_desc'))}</p>
            <div class="btn-row" style="align-items:center;gap:6px;flex-wrap:wrap">
              <div style="display:flex;gap:4px;flex:1;min-width:170px">
                ${ttlChoices.map(c => `<button type="button" class="btn ${relayTtlPref === c.v ? 'cyan' : 'outline'}" data-relay-ttl="${c.v}" style="padding:5px 8px;font-size:11.5px;flex:1" ${isRemote ? 'disabled' : ''}>${esc(c.label)}</button>`).join('')}
              </div>
              <button class="btn cyan" style="padding:7px 12px;font-size:12px;flex-shrink:0" id="btnRelayStart" ${isRemote ? `disabled title="${esc(devOnlyLbl)}"` : ''}>${esc(tr('relay_start_btn'))}${isRemote ? ` (${esc(devOnlyLbl)})` : ''}</button>
            </div>
          `}
        </div>

        <div class="remote-sub">
          <div class="remote-sub-head">
            <span class="remote-sub-title">${esc(tr('remote_lan_sub'))}</span>
            <span class="pill ${r.enabled ? 'ok' : 'warn'}">${r.enabled ? 'ON' : 'OFF'}</span>
          </div>
          ${r.enabled ? (r.lan_ip ? `
            <div class="url-box" id="remoteUrlText" style="margin-bottom:6px">${esc(r.url)}</div>
            <div class="btn-row">
              <button class="btn cyan grow" style="padding:7px 10px;font-size:12px" id="btnCopyRemoteUrl">${esc(tr('copy_url'))}</button>
              <button class="icon-btn" id="btnShowLanQr" title="${esc(tr('show_qr'))}">
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="3" width="7" height="7"/><rect x="14" y="3" width="7" height="7"/><rect x="3" y="14" width="7" height="7"/><path d="M14 14h3v3h-3zM20 14v3h-3M14 20h7"/></svg>
              </button>
              <button class="icon-btn" id="btnRotateToken" title="${esc(tr('rotate_token_title'))}">
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><polyline points="23 4 23 10 17 10"/><path d="M20.49 15a9 9 0 1 1-2.12-9.36L23 10"/></svg>
              </button>
              <button class="btn outline" style="padding:7px 10px;font-size:12px" id="btnToggleRemote">${esc(tr('stop'))}</button>
            </div>
          ` : `
            <p class="muted" style="color:var(--amber);margin-bottom:6px">${esc(tr('remote_no_ip'))}</p>
            <button class="btn outline full" style="padding:7px 10px;font-size:12px" id="btnToggleRemote">${esc(tr('remote_turn_off'))}</button>
          `) : `
            <div class="btn-row" style="align-items:center">
              <span class="muted" style="flex:1;margin:0;font-size:12px">${esc(tr('remote_off_desc'))}</span>
              <button class="btn emerald" style="padding:7px 12px;font-size:12px;flex-shrink:0" id="btnToggleRemote">${esc(tr('remote_turn_on'))}</button>
            </div>
          `}
        </div>
      </div>
    `;

    const adbPillClass = adb.ready ? 'ok' : (adb.paired ? 'info' : 'warn');
    const adbPillText = adb.ready
      ? tr('adb_connected')
      : !adb.enabled
      ? 'OFF'
      : adb.paired
      ? tr('adb_paired')
      : tr('adb_not_paired');
    const showPair = !adb.paired || adbShowPairForm;

    const allPermsOk = !!(p.accessibility && p.notifications && p.camera && p.location && p.battery && p.post_notifications && p.overlay);
    const needsAutoSetup = !allPermsOk || (isAvf ? false : (!t.termux_installed || !t.external_apps_ready || !t.base_ubuntu_ready));
    const adbBlocker = !adb.paired || ab.enabled || ab.blocking_adb
      ? autoBlockerControl(ab, 'adb', 'btnAdbAutoBlocker', isRemote ? devOnlyLbl : '') : '';
    const adbCardHtml = `
      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">Step 1 · Built-in Wireless ADB (Zero-PC Setup)</div>
            <div class="card-title">${esc(tr('adb_title'))}</div>
          </div>
          <span class="pill ${adbPillClass}">${esc(adbPillText)}</span>
        </div>
        ${adb.last_error ? `<p class="muted" style="color:var(--amber)">${esc(adb.last_error)}</p>` : ''}
        ${adb.auto_setup_error ? `<p class="muted" style="color:var(--red)">${esc(adb.auto_setup_error)}</p>` : ''}
        ${adb.auto_setup_running ? `
          <div class="card-header"><span class="muted" style="color:var(--cyan)">${esc(adb.auto_setup_label || tr('processing'))}</span><strong style="color:var(--green)">${adb.auto_setup_progress || 0}%</strong></div>
          <div class="progress-bar"><div class="progress-fill" style="width:${adb.auto_setup_progress || 10}%"></div></div>
        ` : !adb.enabled ? `
          <p class="muted">${esc(tr('adb_disabled_desc'))}</p>
          <button class="btn emerald full" id="btnAdbToggle">${esc(tr('adb_turn_on'))}</button>
        ` : adb.ready ? `
          <p class="muted">${esc(tr('adb_ready_desc'))}</p>
          ${needsAutoSetup
            ? `<button class="btn emerald full" id="btnAdbAutoSetup">${esc(tr('adb_auto_setup_btn'))}</button>`
            : `<button class="btn outline full" style="font-size:12px" id="btnAdbAutoSetup">${esc(tr('adb_auto_setup_rerun'))}</button>`}
          <div class="btn-row">
            <button class="btn cyan grow" id="btnAdbTest">${esc(tr('test_conn'))}</button>
            <button class="btn outline" id="btnAdbDisconnect">${esc(tr('adb_disconnect_btn'))}</button>
            <button class="btn outline" id="btnAdbToggle">${esc(tr('adb_turn_off'))}</button>
          </div>
        ` : !adb.paired ? `
          <p class="muted">${esc(tr('adb_pair_desc'))}</p>
          ${adbBlocker}
          <button class="btn cyan full" id="btnAdbOpenDev" ${isRemote ? `disabled title="${esc(devOnlyLbl)}"` : ''}>${esc(tr('adb_open_dev_btn'))}${isRemote ? ` (${esc(devOnlyLbl)})` : ''}</button>
        ` : `
          <p class="muted">${esc(tr('adb_connect_desc'))}</p>
          ${adbBlocker}
          <div class="btn-row">
            <button class="btn emerald grow" id="btnAdbConnect">${esc(tr('adb_connect_btn'))}</button>
            <button class="btn outline" id="btnAdbOpenDev" ${isRemote ? `disabled title="${esc(devOnlyLbl)}"` : ''}>${esc(tr('adb_open_dev_btn'))}${isRemote ? ` (${esc(devOnlyLbl)})` : ''}</button>
          </div>
        `}
        ${adbTestOutput ? `<div class="terminal" id="adbTestTerm">${esc(adbTestOutput)}</div>` : ''}
      </div>
    `;

    const acPillClass = ac.available ? 'ok' : (ac.downloadable || ac.downloading ? 'info' : 'warn');
    const acDlMb = ac.downloaded_bytes ? `${(ac.downloaded_bytes / 1048576).toFixed(1)} MB` : '';
    const acTotMb = ac.total_download_bytes ? ` / ${(ac.total_download_bytes / 1048576).toFixed(1)} MB` : '';
    const aiCoreCardHtml = `
      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">${esc(tr('aicore_sec'))}</div>
            <div class="card-title">${esc(tr('aicore_title'))}</div>
          </div>
          <span class="pill ${acPillClass}">${esc(ac.status || 'UNAVAILABLE')}</span>
        </div>
        ${ac.error ? `<p class="muted" style="color:var(--amber)">${esc(ac.error)}</p>` : ''}
        ${ac.available ? `
          <p class="muted">${esc(tr('aicore_avail_desc'))}</p>
          <div class="btn-row">
            <button class="btn cyan grow" id="btnAcTest">${esc(tr('aicore_test_btn'))}</button>
            <button class="btn outline" id="btnAcRefresh">${esc(tr('aicore_recheck_btn'))}</button>
          </div>
          ${aiCoreTestOutput ? `<div class="terminal" id="acTestTerm">${esc(aiCoreTestOutput)}</div>` : ''}
        ` : ac.downloading ? `
          <p class="muted" style="color:var(--cyan)">${esc(tr('aicore_dling_desc'))} ${acDlMb}${acTotMb}</p>
        ` : ac.downloadable ? `
          <p class="muted">${esc(tr('aicore_dl_desc'))}</p>
          <div class="btn-row">
            <button class="btn cyan grow" id="btnAcDownload">${esc(tr('aicore_dl_btn'))}</button>
            <button class="btn outline" id="btnAcRefresh">${esc(tr('aicore_recheck_btn'))}</button>
          </div>
        ` : `
          <p class="muted">${esc(tr('aicore_unavail_desc'))}</p>
          <button class="btn outline full" id="btnAcRefresh">${esc(tr('aicore_recheck_btn'))}</button>
        `}
      </div>
    `;

    const cliCardHtml = `
      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">External CLI Harness</div>
            <div class="card-title">${esc(tr('cli_card_title'))}</div>
          </div>
          <div class="card-head-right">
            ${updates.length ? `<span class="pill warn">${esc(tr('ota_pill_avail'))} (${updates.length})</span>` : ''}
            ${t.stage === 'READY' ? `<button type="button" class="refresh-circle-btn ${t.checking_updates ? 'spinning' : ''}" id="tCheckUpd" title="${esc(tr('check_updates'))}" aria-label="${esc(tr('check_updates'))}" ${anyBusy || t.checking_updates ? 'disabled' : ''}>${refreshSvg}</button>` : ''}
          </div>
        </div>
        ${backendSwitcherHtml}
        ${harnessHtml}
      </div>
    `;

    const githubCardHtml = (() => {
      const gh = t.github || {};
      const linuxOk = !!(t.linux_ready || t.stage === 'READY');
      const ghInst = !!gh.installed;
      const ghAuth = !!gh.authenticated;
      const ghInstBusy = !!gh.installing;
      const ghAuthBusy = !!gh.authenticating;
      const pillCls = ghAuth ? 'ok' : (ghInstBusy || ghAuthBusy ? 'info' : (ghInst ? 'warn' : ''));
      const pillTxt = ghAuth
        ? (gh.username ? `@${gh.username}` : tr('ready_pill'))
        : ghInstBusy
        ? tr('processing')
        : ghAuthBusy
        ? tr('signing_in')
        : ghInst
        ? tr('not_signed_in_pill')
        : tr('not_installed');
      const verTag = ghInst && gh.version ? `<span class="muted" style="font-family:var(--font-mono);font-size:11px">v${esc(gh.version)}</span>` : '';
      let bodyHtml = '';
      if (!linuxOk) {
        bodyHtml = `<p class="muted" style="font-size:12px;margin:0">${esc(tr('gh_need_linux'))}</p>`;
      } else if (ghInstBusy) {
        bodyHtml = `
          <p class="muted" style="color:var(--cyan);font-size:12px;margin:0 0 8px 0">${esc(gh.status_text || tr('gh_installing'))}</p>
          <div class="progress-bar indeterminate"><div class="progress-fill" style="background:var(--cyan)"></div></div>
        `;
      } else if (!ghInst) {
        bodyHtml = `
          <button type="button" class="btn primary full" id="btnGhInstall">${esc(tr('gh_install_btn'))}</button>
        `;
      } else if (ghAuthBusy) {
        const code = gh.device_code || '';
        const authUrl = gh.auth_url || 'https://github.com/login/device';
        bodyHtml = `
          ${code ? `
            <p class="muted" style="font-size:12px;margin:0 0 8px 0">${esc(tr('gh_code_hint'))}</p>
            <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;padding:10px 12px;border-radius:10px;border:1px solid var(--border-strong);background:var(--surface);margin-bottom:8px">
              <span style="font-family:var(--font-mono);font-size:18px;font-weight:700;letter-spacing:0.12em;color:var(--cyan)" id="ghDeviceCodeText">${esc(code)}</span>
              <button type="button" class="btn outline" style="padding:5px 10px;font-size:11.5px" id="btnGhCopyCode">${esc(tr('gh_copy_code'))}</button>
            </div>
            <div class="btn-row">
              <button type="button" class="btn cyan grow" id="btnGhOpenAuthUrl" data-gh-url="${esc(authUrl)}">${esc(tr('gh_open_device_url'))}</button>
              <button type="button" class="btn outline" id="btnGhCancelAuth">${esc(tr('cancel'))}</button>
            </div>
          ` : `
            <p class="muted" style="color:var(--cyan);font-size:12px;margin:0 0 8px 0">${esc(gh.status_text || tr('gh_signing_in'))}</p>
            <div class="progress-bar indeterminate" style="margin-bottom:8px"><div class="progress-fill" style="background:var(--cyan)"></div></div>
            <button type="button" class="btn outline full" id="btnGhCancelAuth">${esc(tr('cancel'))}</button>
          `}
        `;
      } else {
        bodyHtml = `
          ${ghAuth ? `
            <div style="display:flex;flex-direction:column;gap:8px">
              <label style="font-size:11.5px;color:var(--ink-secondary)">${esc(tr('gh_repo_label'))}
                <input class="field" id="ghDefaultRepo" value="${esc(gh.default_repo ?? 'espresso3389/methings')}" placeholder="owner/repo" style="font-family:var(--font-mono);margin-top:4px;font-size:12.5px" />
              </label>
              <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px">
                <label style="font-size:11.5px;color:var(--ink-secondary)">${esc(tr('gh_git_name_label'))}
                  <input class="field" id="ghGitName" value="${esc(gh.git_name || '')}" placeholder="Your Name" style="margin-top:4px;font-size:12.5px" />
                </label>
                <label style="font-size:11.5px;color:var(--ink-secondary)">${esc(tr('gh_git_email_label'))}
                  <input class="field" id="ghGitEmail" value="${esc(gh.git_email || '')}" placeholder="you@example.com" style="margin-top:4px;font-size:12.5px" />
                </label>
              </div>
              <div class="btn-row">
                <button type="button" class="btn primary grow" id="btnGhSaveConfig" style="padding:7px 12px;font-size:12px">${esc(tr('save'))}</button>
                <button type="button" class="btn outline" id="btnGhSignOut" style="padding:7px 12px;font-size:12px;color:var(--red)">${esc(tr('sign_out_title'))}</button>
              </div>
            </div>
          ` : `
            <button type="button" class="btn emerald full" id="btnGhSignIn">${esc(tr('gh_signin_btn'))}</button>
          `}
        `;
      }
      const tracked = Array.isArray(gh.tracked_issues) ? gh.tracked_issues : [];
      const autoReactOn = !!gh.auto_react_owner;
      const extSvg = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6"/><polyline points="15 3 21 3 21 9"/><line x1="10" y1="14" x2="21" y2="3"/></svg>';
      const xSvg = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/></svg>';
      const trackedHtml = (tracked.length > 0 || ghAuth) ? `
        <div class="gh-tracked-box">
          <div class="peer-self-row" style="margin-bottom:4px">
            <div style="min-width:0">
              <div style="font-size:12px;font-weight:600">${esc(tr('gh_auto_react_label'))}</div>
              <div class="muted" style="font-size:11px;margin-top:1px">${esc(autoReactOn ? tr('gh_auto_react_on_sub') : tr('gh_auto_react_off_sub'))}</div>
            </div>
            <button type="button" class="mt-switch ${autoReactOn ? 'on' : ''}" id="btnGhAutoReactToggle" role="switch" aria-checked="${autoReactOn ? 'true' : 'false'}" aria-label="${esc(tr('gh_auto_react_label'))}"></button>
          </div>
          <div class="gh-tracked-head">
            <span style="font-size:11.5px;font-weight:700;color:var(--ink-secondary)">${esc(tr('gh_tracked_title', { count: tracked.length }))}</span>
            ${tracked.length > 0 ? `<button type="button" class="btn outline" id="btnGhCheckIssues" style="padding:4px 9px;font-size:11px">${esc(tr('gh_check_now_btn'))}</button>` : ''}
          </div>
          <div id="ghCheckStatus" class="muted" style="font-size:11px;display:none"></div>
          ${tracked.length === 0 ? `<div class="muted" style="font-size:11.5px">${esc(tr('gh_tracked_empty'))}</div>` : `
            <div class="gh-tracked-list">
              ${tracked.map((it) => `
                <div class="gh-tracked-row">
                  <span class="gh-tracked-dot ${it.state === 'closed' ? 'closed' : ''}"></span>
                  <div class="gh-tracked-info">
                    <div class="gh-tracked-ref">${esc(it.repo)}#${esc(it.number)}</div>
                    ${it.title ? `<div class="gh-tracked-title">${esc(it.title)}</div>` : ''}
                  </div>
                  <button type="button" class="gh-tracked-icon-btn" data-gh-open-issue="${esc(it.url || `https://github.com/${it.repo}/issues/${it.number}`)}" title="${esc(tr('gh_notify_open'))}" aria-label="${esc(tr('gh_notify_open'))}">${extSvg}</button>
                  <button type="button" class="gh-tracked-icon-btn danger" data-gh-untrack-repo="${esc(it.repo)}" data-gh-untrack-num="${esc(it.number)}" title="${esc(tr('gh_untrack_title'))}" aria-label="${esc(tr('gh_untrack_title'))}">${xSvg}</button>
                </div>
              `).join('')}
            </div>
          `}
        </div>
      ` : '';
      return `
        <div class="card">
          <div class="card-header">
            <div>
              <div class="section-label">GitHub CLI &amp; Issues</div>
              <div class="card-title" style="display:flex;align-items:center;gap:6px">${esc(tr('gh_card_title'))} ${verTag}</div>
            </div>
            <div class="card-head-right">
              <span class="pill ${pillCls}">${esc(pillTxt)}</span>
              ${linuxOk && !ghInstBusy && !ghAuthBusy ? `<button type="button" class="refresh-circle-btn" id="btnGhRefresh" title="${esc(tr('refresh'))}" aria-label="${esc(tr('refresh'))}">${refreshSvg}</button>` : ''}
            </div>
          </div>
          <p class="muted" style="margin:0 0 10px 0;font-size:12px;line-height:1.45">${esc(tr('gh_desc'))}</p>
          ${gh.error_text ? `<p class="muted" style="color:var(--red);font-size:12px;margin:0 0 8px 0">${esc(gh.error_text)}</p>` : ''}
          ${!gh.error_text && gh.status_text && !ghInstBusy && !ghAuthBusy ? `<p class="muted" style="color:var(--green);font-size:11.5px;margin:0 0 8px 0">${esc(gh.status_text)}</p>` : ''}
          ${bodyHtml}
          ${trackedHtml}
        </div>
      `;
    })();

    const permsCardHtml = `
      <div class="card">
        <div class="section-label">Android Permissions</div>
        ${isRemote ? `<p class="muted" style="font-size:11.5px;margin:0 0 8px 0">${esc(remotePermNote)}</p>` : ''}
        ${permItems.map((it) => `
          <div class="perm-row ${it.ok ? 'ok' : ''}">
            <span style="font-size:13px">${esc(it.label)}</span>
            ${it.ok
              ? '<span class="pill ok">OK</span>'
              : isRemote
              ? `<button class="btn outline" style="padding:5px 10px;font-size:11.5px" disabled title="${esc(devOnlyLbl)}">${esc(devOnlyLbl)}</button>`
              : `<button class="btn outline" style="padding:5px 10px;font-size:12px" data-bridge="${it.fn}">${esc(tr('grant'))}</button>`}
          </div>
        `).join('')}
      </div>
    `;

    const otaCardHtml = (() => {
        const curVer = st.status.app_version || '2.0';
        const phase = ota.phase || 'idle';
        const otaBusy = !!ota.busy;
        const isWaitingBlockers = phase === 'waiting_blockers';
        const blockers = Array.isArray(ota.blockers) ? ota.blockers : [];
        const hasUpd = !!(appUpdateInfo && appUpdateInfo.ok && appUpdateInfo.has_update);
        const targetVer = (ota.target_version || (appUpdateInfo && appUpdateInfo.latest_version) || '').trim();
        const shortTarget = targetVer.replace(/^2\.0\.0-/, '') || targetVer;
        const showDiff = (hasUpd || otaBusy) && !!targetVer && targetVer !== curVer;
        const sizeBytes = ota.total_bytes || (appUpdateInfo && appUpdateInfo.size_bytes) || 0;
        const sizeMb = sizeBytes > 0 ? `${(sizeBytes / 1048576).toFixed(1)} MB` : '';
        const dlMb = ota.downloaded_bytes > 0 ? `${(ota.downloaded_bytes / 1048576).toFixed(1)}` : '0.0';
        const totMb = sizeBytes > 0 ? `${(sizeBytes / 1048576).toFixed(1)} MB` : '';
        const pct = Math.max(0, Math.min(100, Number(ota.percent || 0)));

        let pillText = `v${curVer}`;
        let pillCls = 'info';
        if (phase === 'checking') { pillText = tr('ota_pill_checking'); pillCls = 'info'; }
        else if (phase === 'downloading') { pillText = tr('ota_pill_dl', { pct }); pillCls = 'info'; }
        else if (phase === 'verifying') { pillText = tr('ota_pill_verify'); pillCls = 'info'; }
        else if (isWaitingBlockers) { pillText = tr('ota_pill_waiting'); pillCls = 'warn'; }
        else if (phase === 'installing') { pillText = tr('ota_pill_install'); pillCls = 'warn'; }
        else if (phase === 'restarting') { pillText = tr('ota_pill_restart'); pillCls = 'ok'; }
        else if (phase === 'error') { pillText = tr('ota_pill_err'); pillCls = 'warn'; }
        else if (hasUpd) { pillText = tr('ota_pill_avail'); pillCls = 'info'; }
        else if (appUpdateInfo && appUpdateInfo.ok) { pillText = tr('ota_pill_latest'); pillCls = 'ok'; }

        let progHtml = '';
        if (otaBusy) {
          const s1Cls = phase === 'checking' || phase === 'downloading' ? 'active' : 'done';
          const s2Cls = phase === 'verifying' ? 'active' : (isWaitingBlockers || phase === 'installing' || phase === 'restarting' ? 'done' : '');
          const s3Cls = (isWaitingBlockers || phase === 'installing') ? 'active amber' : (phase === 'restarting' ? 'done' : '');
          const s4Cls = phase === 'restarting' ? 'active' : '';
          const s1Txt = s1Cls === 'done' ? tr('ota_step1_done') : (s1Cls === 'active' ? tr('ota_step1_act') : tr('ota_step1_idle'));
          const s2Txt = s2Cls === 'done' ? tr('ota_step2_done') : (s2Cls === 'active' ? tr('ota_step2_act') : tr('ota_step2_idle'));
          const s3Txt = s3Cls === 'done' ? tr('ota_step3_done') : (s3Cls.startsWith('active') ? tr('ota_step3_act') : tr('ota_step3_idle'));
          const s4Txt = s4Cls === 'active' ? tr('ota_step4_act') : tr('ota_step4_idle');
          let metaTxt = tr('ota_msg_checking');
          let metaNum = ota.detail || '';
          let barPct = 10;
          let barStyle = '';
          if (phase === 'downloading') {
            metaTxt = tr('ota_msg_dl');
            metaNum = totMb ? `${dlMb} / ${totMb} (${pct}%)` : `${pct}%`;
            barPct = Math.max(4, pct);
          } else if (phase === 'verifying') {
            metaTxt = tr('ota_msg_verify');
            metaNum = 'SHA-256';
            barPct = 100;
          } else if (isWaitingBlockers) {
            metaTxt = tr('ota_msg_waiting_blockers');
            metaNum = blockers.length ? `${blockers.length}` : '';
            barPct = 100;
            barStyle = 'background:linear-gradient(90deg,#d97706,#fbbf24)';
          } else if (phase === 'installing') {
            metaTxt = ota.method === 'local_adb' ? tr('ota_msg_install_adb') : tr('ota_msg_install_ui');
            metaNum = ota.detail || 'pm install -r';
            barPct = 82;
            barStyle = 'background:linear-gradient(90deg,#d97706,#fbbf24)';
          } else if (phase === 'restarting') {
            metaTxt = tr('ota_msg_restart');
            metaNum = '100%';
            barPct = 100;
            barStyle = 'background:linear-gradient(90deg,#059669,#34d399)';
          }
          const blockersListHtml = isWaitingBlockers ? `
            <div class="ota-blockers-box" style="margin-top:8px;padding:8px 10px;border-radius:8px;background:rgba(245,158,11,0.1);border:1px solid rgba(245,158,11,0.35);display:flex;flex-direction:column;gap:4px">
              ${blockers.map((b) => `<div style="font-size:12px;color:var(--ink)">• <strong>${esc(b.label || b.id || '')}</strong>${b.detail ? ` <span class="muted" style="font-size:11px">(${esc(b.detail)})</span>` : ''}</div>`).join('')}
              <div class="muted" style="font-size:11px;line-height:1.4;margin-top:2px">${esc(tr('ota_waiting_hint'))}</div>
            </div>
          ` : '';
          progHtml = `
            <div class="ota-prog-box">
              <div class="ota-steps">
                <div class="ota-step ${s1Cls}">${esc(s1Txt)}</div>
                <div class="ota-step ${s2Cls}">${esc(s2Txt)}</div>
                <div class="ota-step ${s3Cls}">${esc(s3Txt)}</div>
                <div class="ota-step ${s4Cls}">${esc(s4Txt)}</div>
              </div>
              <div class="ota-meta">
                <span class="ota-meta-text">${esc(metaTxt)}</span>
                <span class="ota-meta-num" style="${(isWaitingBlockers || phase === 'installing') ? 'color:var(--amber)' : (phase === 'restarting' ? 'color:var(--green)' : '')}">${esc(metaNum)}</span>
              </div>
              <div class="progress-bar" style="margin:0"><div class="progress-fill" style="width:${barPct}%;${barStyle}"></div></div>
              ${blockersListHtml}
            </div>
          `;
        }

        const errMsg = phase === 'error' && ota.error
          ? ota.error
          : (appUpdateInfo && appUpdateInfo.ok === false ? (appUpdateInfo.error || 'Update check failed') : '');

        const isUiInstaller = phase === 'installing' && ota.method === 'android_installer_ui';
        let installBtnCls = hasUpd ? (adb.ready ? 'cyan' : 'emerald') : 'outline';
        let installBtnTxt = hasUpd
          ? (adb.ready ? tr('ota_btn_update_adb', { ver: shortTarget }) : tr('ota_btn_update_ui', { ver: shortTarget }))
          : (appUpdateInfo && appUpdateInfo.ok ? tr('upd_up_to_date_btn') : (adb.ready ? tr('app_ota_shizuku_btn') : tr('app_ota_install_btn')));
        if (isUiInstaller) { installBtnCls = 'cyan'; installBtnTxt = tr('ota_btn_reopen_installer'); }
        else if (phase === 'checking') { installBtnCls = 'outline'; installBtnTxt = tr('checking'); }
        else if (phase === 'downloading') { installBtnCls = 'outline'; installBtnTxt = tr('ota_btn_dl', { pct }); }
        else if (phase === 'verifying') { installBtnCls = 'outline'; installBtnTxt = tr('ota_btn_verify'); }
        else if (phase === 'installing') { installBtnCls = 'outline'; installBtnTxt = tr('ota_btn_install'); }
        else if (phase === 'restarting') { installBtnCls = 'outline'; installBtnTxt = tr('ota_btn_restart'); }

        const showActionRow = otaBusy || hasUpd || isUiInstaller || isWaitingBlockers;
        const autoUpdOn = ota.auto_update_enabled !== false;
        const autoUpdSub = autoUpdOn
          ? (adb.ready ? tr('ota_auto_on_sub') : tr('ota_auto_need_adb_sub'))
          : tr('ota_auto_off_sub');
        return `
          <div class="card">
            <div class="card-header">
              <div>
                <div class="section-label">App OTA Update</div>
                <div class="card-title">${esc(tr('ota_card_title'))}</div>
              </div>
              <div class="card-head-right">
                <span class="pill ${pillCls}">${esc(pillText)}</span>
                ${otaBusy ? '' : `<button type="button" class="refresh-circle-btn" id="btnAppUpdCheck" title="${esc(tr('check_updates'))}" aria-label="${esc(tr('check_updates'))}">${refreshSvg}</button>`}
              </div>
            </div>
            <div class="ota-ver-card ${showDiff ? 'has-upd' : ''}">
              ${showDiff ? `
                <div class="ota-ver-row">
                  <div class="ota-ver-box">
                    <span class="ota-ver-cap">${esc(tr('ota_cap_cur'))}</span>
                    <span class="ota-ver-cur">v${esc(curVer)}</span>
                  </div>
                  <span class="ota-ver-arrow">→</span>
                  <div class="ota-ver-box">
                    <span class="ota-ver-cap">${esc(tr('ota_cap_new'))}</span>
                    <span class="ota-ver-new">v${esc(targetVer)}</span>
                  </div>
                </div>
                ${!otaBusy && appUpdateInfo && (appUpdateInfo.notes || sizeMb) ? `
                  <div class="ota-ver-notes">
                    <div class="ota-ver-notes-head">
                      <span>${esc(tr('ota_notes_label'))}</span>
                      ${sizeMb ? `<span class="ota-ver-size">${esc(sizeMb)}</span>` : ''}
                    </div>
                    ${appUpdateInfo.notes ? esc(appUpdateInfo.notes) : esc(adb.ready ? tr('app_ota_shizuku') : tr('app_ota_manual'))}
                  </div>
                ` : ''}
              ` : `
                <div class="ota-ver-row">
                  <div class="ota-ver-box">
                    <span class="ota-ver-cap">${esc(tr('ota_cap_cur_only'))}</span>
                    <span class="ota-ver-new ok">v${esc(curVer)}</span>
                  </div>
                </div>
              `}
            </div>
            ${progHtml}
            ${ab.enabled || ab.blocking_unknown_apps || blockedInstall(ota) || isUiInstaller || (hasUpd && !adb.ready && ab.read_error)
              ? autoBlockerControl(ab, 'update', 'btnUpdateAutoBlocker', isRemote ? devOnlyLbl : '') : ''}
            ${isRemote && !adb.ready && hasUpd ? `<p class="muted" style="font-size:11.5px;color:var(--amber);margin:0 0 8px 0">${esc(remoteOtaNote)}</p>` : ''}
            ${errMsg ? `<div id="appUpdStatus" class="ota-err-box">${esc(errMsg)}</div>` : `<div id="appUpdStatus" style="display:none"></div>`}
            ${showActionRow ? `
              <div class="btn-row" style="margin-bottom:${otaBusy ? '0' : '8px'}">
                ${otaBusy ? `<button class="btn outline grow" id="btnAppUpdReset">${esc(tr('ota_btn_reset'))}</button>` : ''}
                ${isWaitingBlockers
                  ? `<button class="btn amber grow" id="btnAppUpdForceInterrupt">${esc(tr('ota_force_interrupt_btn'))}</button>`
                  : isUiInstaller
                  ? `<button class="btn cyan grow" id="btnAppUpdReopen" ${isRemote ? `disabled title="${esc(devOnlyLbl)}"` : ''}>${esc(installBtnTxt)}${isRemote ? ` (${esc(devOnlyLbl)})` : ''}</button>`
                  : `<button class="btn ${installBtnCls} grow" id="btnAppUpdInstall" ${(!hasUpd || otaBusy || (isRemote && !adb.ready)) ? 'disabled' : ''}>${hasUpd && !otaBusy ? `${upgradeSvg} ` : ''}${esc(installBtnTxt)}${(isRemote && !adb.ready && hasUpd) ? ` (${esc(devOnlyLbl)})` : ''}</button>`}
              </div>
            ` : ''}
            ${otaBusy ? '' : `
              <div class="peer-self-row" style="margin:6px 0 8px 0">
                <div style="min-width:0">
                  <div style="font-size:12px;font-weight:600">${esc(tr('ota_auto_label'))}</div>
                  <div class="muted" style="font-size:11px;margin-top:1px">${esc(autoUpdSub)}</div>
                </div>
                <button type="button" class="mt-switch ${autoUpdOn ? 'on' : ''}" id="btnAppAutoUpdateToggle" role="switch" aria-checked="${autoUpdOn ? 'true' : 'false'}" aria-label="${esc(tr('ota_auto_label'))}"></button>
              </div>
              <div class="btn-row" style="flex-wrap:wrap">
                <button class="icon-btn" id="btnWebsite" title="${esc(tr('website_btn'))}" aria-label="${esc(tr('website_btn'))}">
                  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><circle cx="12" cy="12" r="10"/><ellipse cx="12" cy="12" rx="4.5" ry="10"/><path d="M2 12h20"/></svg>
                </button>
                <button class="icon-btn" id="btnGitHub" title="GitHub" aria-label="GitHub">
                  <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M12 1a11 11 0 0 0-3.48 21.44c.55.1.75-.24.75-.53v-2.05c-3.06.66-3.7-1.3-3.7-1.3-.5-1.27-1.22-1.61-1.22-1.61-1-.68.08-.67.08-.67 1.1.08 1.68 1.13 1.68 1.13.98 1.68 2.57 1.2 3.2.92.1-.71.38-1.2.7-1.48-2.44-.28-5.01-1.22-5.01-5.44 0-1.2.43-2.18 1.13-2.95-.11-.28-.49-1.4.11-2.91 0 0 .92-.3 3.03 1.13a10.5 10.5 0 0 1 5.51 0c2.1-1.43 3.02-1.13 3.02-1.13.6 1.51.22 2.63.11 2.91.71.77 1.13 1.75 1.13 2.95 0 4.23-2.57 5.16-5.02 5.43.4.35.75 1.02.75 2.06v3.01c0 .29.2.64.76.53A11 11 0 0 0 12 1Z"/></svg>
                </button>
                <button class="btn outline" ${isRemote ? `disabled title="${esc(devOnlyLbl)}"` : 'data-bridge="openInstallPermission"'}>${esc(tr('unknown_apps_btn'))}${isRemote ? ` (${esc(devOnlyLbl)})` : ''}</button>
              </div>
            `}
          </div>
        `;
    })();

    const peersCardHtml = (() => {
      const list = Array.isArray(pm.peers) ? pm.peers : [];
      const standbyOn = pm.standby_enabled !== false;
      const lanDirectOn = pm.lan_direct_enabled !== false;
      let pillCls = 'info';
      let pillTxt = tr('meme_no_devices');
      if (!standbyOn) {
        pillCls = 'warn';
        pillTxt = tr('meme_standby_off');
      } else if (list.length > 0) {
        if (pm.mesh_connected) {
          pillCls = 'ok';
          pillTxt = tr('meme_devices_count', { n: list.length });
        } else {
          pillCls = 'info';
          pillTxt = tr('meme_connecting');
        }
      }
      const scopes = [
        { id: 'chat_only', label: tr('meme_scope_chat') },
        { id: 'safe', label: tr('meme_scope_safe') },
        { id: 'full', label: tr('meme_scope_full') },
      ];
      const editSvg = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 20h9"/><path d="M16.5 3.5a2.12 2.12 0 1 1 3 3L7 19l-4 1 1-4Z"/></svg>';
      const trashSvg = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/><path d="M10 11v6"/><path d="M14 11v6"/><path d="M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2"/></svg>';
      return `
        <div class="card">
          <div class="card-header">
            <div>
              <div class="section-label">me.me · Device Mesh (E2EE)</div>
              <div class="card-title">${esc(tr('meme_title'))}</div>
            </div>
            <span class="pill ${pillCls}">${esc(pillTxt)}</span>
          </div>
          <p class="muted" style="margin:0 0 8px 0;font-size:12px">${esc(tr('meme_desc'))}</p>
          <div class="peer-self-box">
            <div class="peer-self-row">
              <span style="display:inline-flex;align-items:center;gap:6px;flex-wrap:wrap;font-size:12px;color:var(--ink-secondary)">
                <span>${esc(tr('meme_this_device'))}: <strong style="color:var(--ink)">${esc(pm.local_device_name || st.status?.device_name || 'Android')}</strong></span>
                ${pm.local_handle ? `<span style="font-family:var(--font-mono);font-size:11px;padding:1px 6px;border-radius:999px;background:rgba(34,211,238,0.14);color:var(--cyan)">@${esc(pm.local_handle)}</span>` : ''}
              </span>
              <button type="button" class="peer-act-btn" style="width:28px;height:28px" id="btnPeerEditSelf" title="${esc(tr('meme_edit_self_title'))}" aria-label="${esc(tr('meme_edit_self_title'))}">${editSvg}</button>
            </div>
            <div class="peer-self-row">
              <div style="min-width:0">
                <div style="font-size:12px;font-weight:600">${esc(tr('meme_recv_label'))}</div>
                <div class="muted" style="font-size:11px;margin-top:1px">${esc(standbyOn ? tr('meme_recv_on_sub') : tr('meme_recv_off_sub'))}</div>
              </div>
              <button type="button" class="mt-switch ${standbyOn ? 'on' : ''}" id="btnPeerStandbyToggle" role="switch" aria-checked="${standbyOn ? 'true' : 'false'}" aria-label="${esc(tr('meme_recv_label'))}"></button>
            </div>
            <div class="peer-self-row">
              <div style="min-width:0">
                <div style="font-size:12px;font-weight:600">${esc(tr('meme_lan_label'))}</div>
                <div class="muted" style="font-size:11px;margin-top:1px">${esc(lanDirectOn ? tr('meme_lan_on_sub') : tr('meme_lan_off_sub'))}</div>
              </div>
              <button type="button" class="mt-switch ${lanDirectOn ? 'on' : ''}" id="btnPeerLanDirectToggle" role="switch" aria-checked="${lanDirectOn ? 'true' : 'false'}" aria-label="${esc(tr('meme_lan_label'))}"></button>
            </div>
            <div class="peer-self-qr-row">
              <button class="btn emerald full" style="padding:8px 12px;font-size:12.5px" id="btnPeerShowInvite"><svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="3" y="3" width="7" height="7"/><rect x="14" y="3" width="7" height="7"/><rect x="3" y="14" width="7" height="7"/><path d="M14 14h3v3h-3zM20 14v3h-3M14 20h7"/></svg> ${esc(tr('meme_show_qr'))}</button>
            </div>
          </div>
          ${pm.mesh_error ? `<div class="ota-err-box" style="margin-bottom:8px">${esc(pm.mesh_error)}</div>` : ''}
          ${peerNoticeText ? `<div style="margin-bottom:8px;padding:7px 10px;border-radius:8px;font-size:12px;${peerNoticeIsErr ? 'background:rgba(239,68,68,0.12);border:1px solid rgba(239,68,68,0.35);color:var(--red)' : 'background:rgba(16,185,129,0.12);border:1px solid rgba(16,185,129,0.35);color:var(--green)'}">${esc(peerNoticeText)}</div>` : ''}
          ${list.length ? `
            <div style="display:flex;flex-direction:column;gap:8px">
              ${list.map((peer) => {
                const dotColor = peer.online === true ? 'var(--green)' : (peer.online === false ? 'var(--red)' : 'var(--ink-muted)');
                const metaParts = [];
                if (peer.model && peer.model !== peer.name) metaParts.push(peer.model);
                if (typeof peer.battery_pct === 'number') metaParts.push(`🔋 ${peer.battery_pct}%`);
                if (peer.app_version) metaParts.push(`v${peer.app_version}`);
                const activeScope = peer.scope || 'safe';
                return `
                  <div class="peer-item" data-peer-card="${esc(peer.id)}" style="padding:10px;border-radius:11px;background:var(--surface);border:1px solid var(--border);display:flex;flex-direction:column;gap:9px">
                    <div style="display:flex;align-items:center;justify-content:space-between;gap:8px">
                      <div style="min-width:0;flex:1">
                        <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap">
                          <span style="width:8px;height:8px;border-radius:50%;background:${dotColor};flex-shrink:0"></span>
                          <strong style="font-size:13px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${esc(peer.name)}</strong>
                          <span style="font-family:var(--font-mono);font-size:11px;color:var(--cyan);flex-shrink:0">@${esc(peer.handle || peer.id)}</span>
                          ${(peer.lan_available || peer.via === 'lan') ? `<span style="font-family:var(--font-mono);font-size:10px;font-weight:700;padding:1px 6px;border-radius:999px;background:rgba(16,185,129,0.14);color:var(--green);flex-shrink:0">${esc(tr('meme_lan_badge'))}</span>` : ''}
                        </div>
                        ${metaParts.length ? `<div class="muted" style="font-size:11px;margin-top:2px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${esc(metaParts.join(' · '))}</div>` : ''}
                      </div>
                      <div style="display:flex;align-items:center;gap:6px;flex-shrink:0">
                        <button type="button" class="peer-act-btn" data-peer-rename="${esc(peer.id)}" data-peer-name="${esc(peer.name)}" data-peer-handle="${esc(peer.handle || '')}" title="${esc(tr('meme_rename_btn'))}" aria-label="${esc(tr('meme_rename_btn'))}">${editSvg}</button>
                        <button type="button" class="peer-act-btn danger" data-peer-remove="${esc(peer.id)}" data-peer-name="${esc(peer.name)}" title="${esc(tr('meme_remove_btn'))}" aria-label="${esc(tr('meme_remove_btn'))}">${trashSvg}</button>
                      </div>
                    </div>
                    <div class="seg-toggle" role="radiogroup">
                      ${scopes.map((sc) => `<button type="button" class="seg-toggle-btn ${activeScope === sc.id ? 'active' : ''}" data-peer-scope="${esc(peer.id)}" data-scope-val="${sc.id}" aria-pressed="${activeScope === sc.id ? 'true' : 'false'}">${esc(sc.label)}</button>`).join('')}
                    </div>
                  </div>
                `;
              }).join('')}
            </div>
          ` : ''}
        </div>
      `;
    })();

    const fmtStorageBytes = (b) => {
      const n = Number(b || 0);
      if (n >= 1073741824) return `${(n / 1073741824).toFixed(1)} GB`;
      if (n >= 1048576) return `${(n / 1048576).toFixed(1)} MB`;
      if (n >= 1024) return `${Math.round(n / 1024)} KB`;
      return `${Math.max(0, Math.round(n))} B`;
    };

    const storageCardHtml = (() => {
      const sh = storageHealthInfo;
      const stKey = !sh ? 'loading' : (sh.status || 'healthy');
      const pillCls = stKey === 'critical' ? 'danger' : (stKey === 'warning' ? 'warn' : (stKey === 'healthy' ? 'ok' : 'info'));
      const pillTxt = stKey === 'critical'
        ? tr('storage_status_critical')
        : stKey === 'warning'
        ? tr('storage_status_warning')
        : stKey === 'healthy'
        ? tr('storage_status_healthy')
        : tr('storage_loading');

      const renderDiskMeter = (label, fsObj, offlineMsg = '') => {
        if (!fsObj || !fsObj.total_bytes) {
          return offlineMsg ? `<div class="storage-meter"><div class="storage-meter-head"><span class="storage-meter-label">${esc(label)}</span><span class="storage-meter-meta">${esc(offlineMsg)}</span></div></div>` : '';
        }
        const pct = Math.max(0, Math.min(100, Number(fsObj.used_pct || 0)));
        const usedBytes = fsObj.used_bytes != null ? fsObj.used_bytes : Math.max(0, Number(fsObj.total_bytes || 0) - Number(fsObj.free_bytes || 0));
        const barStyle = pct >= 95 ? 'background:var(--red)' : (pct >= 90 ? 'background:var(--amber)' : 'background:var(--cyan)');
        return `
          <div class="storage-meter">
            <div class="storage-meter-head">
              <span class="storage-meter-label">${esc(label)}</span>
              <span class="storage-meter-meta">${esc(tr('storage_used_of', { used: fmtStorageBytes(usedBytes), total: fmtStorageBytes(fsObj.total_bytes), pct: pct.toFixed(1) }))}</span>
            </div>
            <div class="progress-bar" style="margin:0"><div class="progress-fill" style="width:${pct}%;${barStyle}"></div></div>
          </div>
        `;
      };

      const alerts = Array.isArray(sh?.alerts) ? sh.alerts : [];
      const alertsHtml = alerts.map((a) => `
        <div class="storage-alert ${a.level === 'critical' ? 'critical' : ''}">${esc(a.detail || a.code || '')}</div>
      `).join('');

      const io = sh?.io_monitor || {};
      const writers = Array.isArray(io.top_writers) ? io.top_writers : [];
      const ioHtml = sh ? `
        <div class="storage-io-box">
          <div class="storage-io-head">
            <span>${esc(tr('storage_io_title'))}</span>
            ${io.burst_alert
              ? `<span class="pill danger" style="font-size:10px">${esc(tr('storage_io_burst'))}</span>`
              : `<span style="font-family:var(--font-mono);font-size:11px">${esc(io.total_5m_bytes > 0 ? tr('storage_io_total', { amt: fmtStorageBytes(io.total_5m_bytes) }) : tr('storage_io_none'))}</span>`}
          </div>
          ${writers.slice(0, 4).map((w) => `
            <div class="storage-io-row">
              <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${esc(w.app_id ? `${w.name} (${w.app_id})` : (w.name || `pid ${w.pid}`))}</span>
              <span style="${w.write_5m_bytes >= 52428800 ? 'color:var(--amber);font-weight:700' : 'color:var(--ink-muted)'}">${esc(fmtStorageBytes(w.write_5m_bytes))} / 5m</span>
            </div>
          `).join('')}
        </div>
      ` : '';

      const cats = Array.isArray(sh?.categories) ? sh.categories : [];
      const safeBytes = Number(sh?.reclaimable_safe_bytes || 0);
      const deepBytes = Number(sh?.reclaimable_deep_bytes || 0);
      const catsHtml = cats.map((c) => {
        const lbl = tr(`storage_cat_${c.id}`);
        const tierCls = c.tier === 'safe' ? 'safe' : 'deep';
        return `
          <label class="storage-cat-row">
            <input type="checkbox" data-storage-cat="${esc(c.id)}" ${c.bytes <= 0 ? 'disabled' : ''}>
            <span class="storage-cat-tier ${tierCls}">${esc(c.tier || 'safe')}</span>
            <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${esc(lbl)}</span>
            <span class="storage-cat-size">${esc(fmtStorageBytes(c.bytes))}</span>
          </label>
        `;
      }).join('');

      return `
        <div class="card" id="storageHealthCard">
          <div class="card-header">
            <div>
              <div class="section-label">Storage &amp; Flash Guard</div>
              <div class="card-title">${esc(tr('storage_card_title'))}</div>
            </div>
            <div class="card-head-right">
              <span class="pill ${pillCls}">${esc(pillTxt)}</span>
              <button type="button" class="refresh-circle-btn ${storageHealthLoading ? 'spinning' : ''}" id="btnStorageRefresh" title="${esc(tr('refresh'))}" aria-label="${esc(tr('refresh'))}" ${storageHealthLoading || storageCleanBusy ? 'disabled' : ''}>${refreshSvg}</button>
            </div>
          </div>
          ${alertsHtml}
          ${sh ? `
            ${renderDiskMeter(tr('storage_android_disk'), sh.android)}
            ${renderDiskMeter(tr('storage_linux_disk'), sh.linux?.available ? sh.linux : null, tr('storage_linux_offline'))}
            ${ioHtml}
            ${storageCleanNotice ? `<div class="muted" style="color:var(--green);font-size:12px;margin-bottom:8px">${esc(storageCleanNotice)}</div>` : ''}
            ${storageCleanErr ? `<div class="ota-err-box" style="margin-bottom:8px">${esc(storageCleanErr)}</div>` : ''}
            <div class="btn-row" style="margin-bottom:8px">
              <button type="button" class="btn cyan grow" id="btnStorageSafeClean" ${storageCleanBusy || safeBytes <= 0 ? 'disabled' : ''}>${esc(storageCleanBusy ? tr('storage_cleaning') : tr('storage_safe_btn', { size: fmtStorageBytes(safeBytes) }))}</button>
            </div>
            <details style="margin-bottom:8px">
              <summary class="muted" style="cursor:pointer;font-size:12px">${esc(tr('storage_deep_summary', { size: fmtStorageBytes(deepBytes) }))}</summary>
              <div class="storage-cat-list">${catsHtml}</div>
              <button type="button" class="btn outline full" id="btnStorageDeepClean" ${storageCleanBusy ? 'disabled' : ''}>${esc(storageCleanBusy ? tr('storage_cleaning') : tr('storage_deep_btn'))}</button>
            </details>
            <div class="muted" style="font-size:11px;line-height:1.45">${esc(tr('storage_protected_note'))}</div>
          ` : `<p class="muted" style="font-size:12px;margin:0">${esc(tr('storage_loading'))}</p>`}
        </div>
      `;
    })();

    return {
      appearance: langCardHtml,
      remote: remoteCardHtml,
      peers: peersCardHtml,
      adb: adbCardHtml,
      cli: cliCardHtml,
      github: githubCardHtml,
      aicore: aiCoreCardHtml,
      permissions: permsCardHtml,
      storage: storageCardHtml,
      ota: otaCardHtml,
    };
  }

  function bindSettingsContainer(wrap, st) {
    if (!wrap || !st) return;
    const q = (id) => wrap.querySelector(`[data-sc="${id}"]`) || wrap.querySelector(`#${id}`);
    const r = st.remote || { enabled: false, port: 33390, lan_ip: '', token: '', url: '' };
    const rl = st.relay || { enabled: false, connected: false, url: '', remaining_sec: 0, req_count: 0, status_text: '', error: '' };
    const adb = st.adb || { paired: false, connected: false, enabled: true, ready: false, discovered_pairing_port: 0, last_error: null };
    const t = st.termux || {};
    const auth = new Set(t.authenticated_clis || []);
    const refreshViews = () => { lastSettingsSig = ''; lastEntriesSig = null; pollOnce(); };

    wrap.querySelectorAll('[data-set-lang]').forEach((b) => {
      b.onclick = () => setLangPref(b.dataset.setLang);
    });
    wrap.querySelectorAll('[data-set-theme]').forEach((b) => {
      b.onclick = () => saveUiPrefs({ theme: b.dataset.setTheme });
    });
    wrap.querySelectorAll('[data-set-accent]').forEach((b) => {
      b.onclick = () => saveUiPrefs({ accent: b.dataset.setAccent });
    });
    wrap.querySelectorAll('[data-set-fscale]').forEach((b) => {
      b.onclick = () => saveUiPrefs({ font_scale: parseFloat(b.dataset.setFscale) });
    });
    if (q('btnClearCustomCss')) q('btnClearCustomCss').onclick = () => saveUiPrefs({ custom_css: '' });

    const showQrModal = (title, url, qrSrc) => {
      openModal(`
        <h3>${esc(title)}</h3>
        <div class="qr-box">
          <img class="qr-img" style="width:220px;height:220px" src="${qrSrc}" alt="QR Code" />
          <div class="url-box">${esc(url)}</div>
        </div>
        <div class="btn-row">
          <button class="btn cyan grow" id="btnModalCopyUrl">${esc(tr('copy_url'))}</button>
          <button class="btn outline" onclick="window._closeModal()">${esc(tr('close'))}</button>
        </div>
      `);
      $('btnModalCopyUrl').onclick = () => {
        navigator.clipboard?.writeText(url).catch(() => {});
        $('btnModalCopyUrl').textContent = tr('copied_url');
        setTimeout(() => { if ($('btnModalCopyUrl')) $('btnModalCopyUrl').textContent = tr('copy_url'); }, 1500);
      };
    };

    // Bind App OTA Update actions
    const runAppUpdateCheck = async (showSpinner = true) => {
      const btn = q('btnAppUpdCheck');
      const box = q('appUpdStatus');
      if (showSpinner && btn) { btn.disabled = true; btn.classList.add('spinning'); }
      try {
        const res = await api('/ui/app_update/check', { method: 'POST' });
        appUpdateInfo = res;
        if (!res.ok) {
          if (box) box.textContent = tr('upd_check_err', { err: res.error || 'unknown' });
        } else {
          lastSettingsSig = ''; lastEntriesSig = null;
          if (uiState) renderSettings(uiState, true);
        }
      } catch (e) {
        if (box) box.textContent = tr('upd_check_fail', { err: e.message });
      } finally {
        const curBtn = q('btnAppUpdCheck');
        if (showSpinner && curBtn) {
          curBtn.disabled = false;
          curBtn.classList.remove('spinning');
        }
      }
    };
    if (!appUpdateAutoChecked) {
      appUpdateAutoChecked = true;
      runAppUpdateCheck(false);
    }

    // Bind Storage & I/O Health actions
    const runStorageInspect = async () => {
      if (storageHealthLoading) return;
      storageHealthLoading = true;
      storageCleanErr = '';
      if (uiState) renderSettings(uiState, true);
      try {
        const res = await api('/ui/storage/health');
        if (res && res.ok) storageHealthInfo = res;
      } catch (e) {
        storageCleanErr = e?.message || 'Storage inspect failed';
      } finally {
        storageHealthLoading = false;
        lastSettingsSig = '';
        if (uiState) renderSettings(uiState, true);
      }
    };
    if (!storageHealthAutoLoaded && q('storageHealthCard')) {
      storageHealthAutoLoaded = true;
      runStorageInspect();
    }
    if (q('btnStorageRefresh')) q('btnStorageRefresh').onclick = () => runStorageInspect();
    const runStorageClean = async (mode, categories = []) => {
      if (storageCleanBusy) return;
      storageCleanBusy = true;
      storageCleanNotice = '';
      storageCleanErr = '';
      if (uiState) renderSettings(uiState, true);
      try {
        const res = await checkedApi('/ui/storage/clean', { mode, categories, max_age_days: 14, run_fstrim: true });
        if (res.health && res.health.ok) storageHealthInfo = res.health;
        const freedBytes = Number(res.freed_bytes || 0);
        const fmtSz = freedBytes >= 1073741824
          ? `${(freedBytes / 1073741824).toFixed(1)} GB`
          : freedBytes >= 1048576
          ? `${(freedBytes / 1048576).toFixed(1)} MB`
          : `${Math.round(freedBytes / 1024)} KB`;
        storageCleanNotice = res.fstrim_ok ? tr('storage_cleaned_trim', { size: fmtSz }) : tr('storage_cleaned_msg', { size: fmtSz });
      } catch (e) {
        storageCleanErr = failureText(e);
      } finally {
        storageCleanBusy = false;
        lastSettingsSig = '';
        if (uiState) renderSettings(uiState, true);
      }
    };
    if (q('btnStorageSafeClean')) q('btnStorageSafeClean').onclick = () => runStorageClean('safe', []);
    if (q('btnStorageDeepClean')) q('btnStorageDeepClean').onclick = () => {
      const picked = [];
      wrap.querySelectorAll('[data-storage-cat]').forEach((cb) => {
        if (cb.checked) picked.push(cb.dataset.storageCat);
      });
      if (!picked.length) {
        storageCleanErr = tr('storage_deep_none');
        lastSettingsSig = '';
        if (uiState) renderSettings(uiState, true);
        return;
      }
      runStorageClean('selected', picked);
    };
    if (q('btnAppUpdCheck')) q('btnAppUpdCheck').onclick = () => runAppUpdateCheck(true);
    if (q('btnAppAutoUpdateToggle')) q('btnAppAutoUpdateToggle').onclick = async () => {
      const curOn = (st.app_update?.auto_update_enabled !== false);
      q('btnAppAutoUpdateToggle').disabled = true;
      await api('/ui/app_update/auto', { method: 'POST', body: JSON.stringify({ enabled: !curOn }) }).catch(() => {});
      refreshViews();
    };
    if (q('btnAppUpdReset')) q('btnAppUpdReset').onclick = async () => {
      q('btnAppUpdReset').disabled = true;
      await api('/ui/app_update/reset', { method: 'POST' }).catch(() => {});
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnAppUpdForceInterrupt')) q('btnAppUpdForceInterrupt').onclick = async () => {
      q('btnAppUpdForceInterrupt').disabled = true;
      await api('/ui/app_update/force_install', { method: 'POST', body: '{}' }).catch(() => {});
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnAppUpdReopen')) q('btnAppUpdReopen').onclick = async () => {
      q('btnAppUpdReopen').disabled = true;
      await api('/ui/app_update/reopen_installer', { method: 'POST' }).catch(() => {});
      setTimeout(() => { if (q('btnAppUpdReopen')) q('btnAppUpdReopen').disabled = false; }, 1000);
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnAppUpdInstall')) q('btnAppUpdInstall').onclick = async () => {
      const btn = q('btnAppUpdInstall');
      if (btn) { btn.disabled = true; btn.textContent = tr('checking'); }
      try {
        await installAppFromUi();
      } catch (e) {
        if (q('appUpdStatus')) {
          q('appUpdStatus').style.display = 'block';
          q('appUpdStatus').className = 'ota-err-box';
          q('appUpdStatus').textContent = tr('upd_fail', { err: e.message });
        }
      }
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };

    // Bind Remote Access actions
    if (q('btnSaveDeviceName')) q('btnSaveDeviceName').onclick = async () => {
      const val = (q('inpDeviceName')?.value || '').trim();
      await api('/ui/prefs', { method: 'POST', body: JSON.stringify({ device_name: val }) });
      lastSettingsSig = '';
      pollOnce();
    };
    if (q('btnCopyDeviceCode')) q('btnCopyDeviceCode').onclick = () => {
      const code = q('btnCopyDeviceCode').dataset.dcode || '';
      navigator.clipboard?.writeText(code).catch(() => {});
      q('btnCopyDeviceCode').textContent = '✓ Copied';
      setTimeout(() => { if (q('btnCopyDeviceCode')) q('btnCopyDeviceCode').textContent = 'Copy'; }, 1400);
    };
    if (q('btnShowLanQr')) q('btnShowLanQr').onclick = () => {
      showQrModal(tr('lan_qr_title'), r.url, `/ui/remote_qr.svg?t=${encodeURIComponent(r.token || '')}`);
    };
    if (q('btnShowRelayQr')) q('btnShowRelayQr').onclick = () => {
      showQrModal(tr('relay_qr_title'), rl.url, `/ui/remote_qr.svg?target=relay&t=${encodeURIComponent(rl.session_id || '')}`);
    };
    if (q('btnCopyRelayUrl')) q('btnCopyRelayUrl').onclick = () => {
      if (rl.url) {
        navigator.clipboard?.writeText(rl.url).catch(() => {});
        const btn = q('btnCopyRelayUrl');
        btn.textContent = tr('copied_url');
        setTimeout(() => { if (q('btnCopyRelayUrl')) q('btnCopyRelayUrl').textContent = tr('copy_url'); }, 1500);
      }
    };
    wrap.querySelectorAll('[data-relay-ttl]').forEach((b) => {
      b.onclick = () => {
        relayTtlPref = Number(b.dataset.relayTtl || 0);
        try { localStorage.setItem('methings_relay_ttl', String(relayTtlPref)); } catch (_) {}
        lastSettingsSig = ''; lastEntriesSig = null;
        if (uiState) renderSettings(uiState, true);
      };
    });
    if (q('btnRelayStart')) q('btnRelayStart').onclick = async () => {
      q('btnRelayStart').disabled = true;
      await api('/ui/relay/start', { method: 'POST', body: JSON.stringify({ ttl_minutes: relayTtlPref }) });
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnRelayExtend')) q('btnRelayExtend').onclick = async () => {
      q('btnRelayExtend').disabled = true;
      await api('/ui/relay/extend', { method: 'POST', body: JSON.stringify({ add_minutes: 60 }) });
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnRelayUnlimited')) q('btnRelayUnlimited').onclick = async () => {
      q('btnRelayUnlimited').disabled = true;
      await api('/ui/relay/extend', { method: 'POST', body: JSON.stringify({ unlimited: true }) });
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnRelayStop')) q('btnRelayStop').onclick = async () => {
      q('btnRelayStop').disabled = true;
      await api('/ui/relay/stop', { method: 'POST' });
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnToggleRemote')) q('btnToggleRemote').onclick = async () => {
      q('btnToggleRemote').disabled = true;
      await api('/ui/remote/config', { method: 'POST', body: JSON.stringify({ enabled: !r.enabled }) });
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnRotateToken')) q('btnRotateToken').onclick = () => {
      openModal(`
        <h3>${esc(tr('rot_tok_h3'))}</h3>
        <p class="muted">${esc(tr('rot_tok_desc'))}</p>
        <div class="btn-row">
          <button class="btn outline grow" onclick="window._closeModal()">${esc(tr('cancel'))}</button>
          <button class="btn amber grow" id="cfRotTok">${esc(tr('rot_tok_btn'))}</button>
        </div>
      `);
      $('cfRotTok').onclick = async () => {
        closeModal();
        await api('/ui/remote/config', { method: 'POST', body: JSON.stringify({ rotate_token: true }) });
        lastSettingsSig = ''; lastEntriesSig = null;
        pollOnce();
      };
    };
    if (q('btnCopyRemoteUrl')) q('btnCopyRemoteUrl').onclick = () => {
      if (r.url) {
        navigator.clipboard?.writeText(r.url).catch(() => {});
        const btn = q('btnCopyRemoteUrl');
        btn.textContent = tr('copied_url');
        setTimeout(() => { if (q('btnCopyRemoteUrl')) q('btnCopyRemoteUrl').textContent = tr('copy_url'); }, 1500);
      }
    };

    // Bind me.me (Peer Mesh) actions
    if (q('btnPeerEditSelf')) q('btnPeerEditSelf').onclick = () => {
      const curName = st.peers?.local_device_name || st.status?.device_name || '';
      const curHandle = st.peers?.local_handle || '';
      openModal(`
        <h3>${esc(tr('meme_edit_self_title'))}</h3>
        <div class="muted" style="font-size:11.5px;margin-bottom:4px">${esc(tr('meme_name_label'))}</div>
        <input class="field" id="inpSelfDevName" value="${esc(curName)}" placeholder="${esc(tr('meme_rename_ph'))}" />
        <div class="muted" style="font-size:11.5px;margin:8px 0 4px 0">${esc(tr('meme_handle_label'))}</div>
        <input class="field" id="inpSelfHandle" value="${esc(curHandle)}" placeholder="${esc(tr('meme_handle_ph'))}" autocomplete="off" autocapitalize="off" spellcheck="false" />
        <div class="btn-row">
          <button class="btn outline grow" onclick="window._closeModal()">${esc(tr('cancel'))}</button>
          <button class="btn cyan grow" id="btnSelfIdentitySave">${esc(tr('save'))}</button>
        </div>
      `);
      $('btnSelfIdentitySave').onclick = async () => {
        const device_name = ($('inpSelfDevName')?.value || '').trim();
        const handle = ($('inpSelfHandle')?.value || '').trim();
        closeModal();
        try {
          const res = await api('/ui/peers/identity', {
            method: 'POST',
            body: JSON.stringify({ device_name, handle }),
          });
          if (res && res.ok === false) {
            peerNoticeIsErr = true;
            peerNoticeText = res.error || 'Invalid handle';
          } else {
            peerNoticeIsErr = false;
            peerNoticeText = '';
          }
        } catch (e) {
          peerNoticeIsErr = true;
          peerNoticeText = e.message || 'Failed to update identity';
        }
        refreshViews();
      };
    };
    if (q('btnPeerStandbyToggle')) q('btnPeerStandbyToggle').onclick = async () => {
      const curOn = st.peers?.standby_enabled !== false;
      q('btnPeerStandbyToggle').disabled = true;
      await api('/ui/peers/standby', { method: 'POST', body: JSON.stringify({ enabled: !curOn }) }).catch(() => {});
      refreshViews();
    };
    if (q('btnPeerLanDirectToggle')) q('btnPeerLanDirectToggle').onclick = async () => {
      const curOn = st.peers?.lan_direct_enabled !== false;
      q('btnPeerLanDirectToggle').disabled = true;
      await api('/ui/peers/lan_direct', { method: 'POST', body: JSON.stringify({ enabled: !curOn }) }).catch(() => {});
      refreshViews();
    };
    if (q('btnPeerShowInvite')) q('btnPeerShowInvite').onclick = async () => {
      q('btnPeerShowInvite').disabled = true;
      try {
        const stPeers = await api('/ui/peers/invite', { method: 'POST', body: '{}' });
        const inv = stPeers?.active_invite;
        if (!inv || !inv.uri) {
          peerNoticeIsErr = true;
          peerNoticeText = 'Could not create invite QR';
          refreshViews();
          return;
        }
        peerInviteModalActive = true;
        openModal(`
          <h3>${esc(tr('meme_invite_title'))}</h3>
          <p class="muted" style="font-size:12px;margin:0 0 8px 0">${esc(tr('meme_invite_desc'))}</p>
          <div class="qr-box">
            <img class="qr-img" style="width:230px;height:230px" src="/ui/remote_qr.svg?target=peer_invite&kid=${encodeURIComponent(inv.kid)}" alt="me.me QR" />
          </div>
          <div class="btn-row">
            <button class="btn outline grow" id="btnClosePeerInvite">${esc(tr('close'))}</button>
          </div>
        `, () => {
          if (peerInviteModalActive) {
            peerInviteModalActive = false;
            api('/ui/peers/invite/cancel', { method: 'POST', body: '{}' }).catch(() => {});
          }
        });
        $('btnClosePeerInvite').onclick = () => {
          closeModal();
        };
      } finally {
        if (q('btnPeerShowInvite')) q('btnPeerShowInvite').disabled = false;
      }
      refreshViews();
    };
    wrap.querySelectorAll('[data-peer-rename]').forEach((b) => {
      b.onclick = () => {
        const pid = b.dataset.peerRename;
        const curName = b.dataset.peerName || '';
        const curHandle = b.dataset.peerHandle || '';
        openModal(`
          <h3>${esc(tr('meme_rename_title'))}</h3>
          <div class="muted" style="font-size:11.5px;margin-bottom:4px">${esc(tr('meme_name_label'))}</div>
          <input class="field" id="inpPeerRename" value="${esc(curName)}" placeholder="${esc(tr('meme_rename_ph'))}" />
          <div class="muted" style="font-size:11.5px;margin:8px 0 4px 0">${esc(tr('meme_handle_label'))}</div>
          <input class="field" id="inpPeerHandle" value="${esc(curHandle)}" placeholder="${esc(tr('meme_handle_ph'))}" autocomplete="off" autocapitalize="off" spellcheck="false" />
          <div class="btn-row">
            <button class="btn outline grow" onclick="window._closeModal()">${esc(tr('cancel'))}</button>
            <button class="btn cyan grow" id="btnPeerRenameSave">${esc(tr('save'))}</button>
          </div>
        `);
        $('btnPeerRenameSave').onclick = async () => {
          const nextName = ($('inpPeerRename')?.value || '').trim();
          const nextHandle = ($('inpPeerHandle')?.value || '').trim();
          if (!nextName) return;
          closeModal();
          try {
            const res = await api('/ui/peers/rename', {
              method: 'POST',
              body: JSON.stringify({ id: pid, name: nextName, handle: nextHandle }),
            });
            if (res && res.ok === false) {
              peerNoticeIsErr = true;
              peerNoticeText = res.error || 'Rename failed';
            } else {
              peerNoticeIsErr = false;
              peerNoticeText = '';
            }
          } catch (e) {
            peerNoticeIsErr = true;
            peerNoticeText = e.message || 'Rename failed';
          }
          refreshViews();
        };
      };
    });
    wrap.querySelectorAll('[data-peer-remove]').forEach((b) => {
      b.onclick = async () => {
        const pid = b.dataset.peerRemove;
        const pname = b.dataset.peerName || pid;
        if (!(await uiConfirm(tr('meme_remove_confirm', { name: pname }), { danger: true, okText: tr('delete') }))) return;
        b.disabled = true;
        await api('/ui/peers/remove', { method: 'POST', body: JSON.stringify({ id: pid }) }).catch(() => {});
        peerNoticeText = '';
        refreshViews();
      };
    });
    wrap.querySelectorAll('[data-peer-scope]').forEach((b) => {
      b.onclick = async () => {
        const pid = b.dataset.peerScope;
        const sc = b.dataset.scopeVal;
        b.disabled = true;
        await api('/ui/peers/scope', { method: 'POST', body: JSON.stringify({ id: pid, scope: sc }) }).catch(() => {});
        refreshViews();
      };
    });

    // Bind Built-in Wireless ADB actions
    for (const id of ['btnAdbAutoBlocker', 'btnUpdateAutoBlocker']) {
      if (q(id)) q(id).onclick = openAutoBlockerUi;
    }
    if (q('btnAdbAutoSetup')) q('btnAdbAutoSetup').onclick = () => openSetupWizard();
    if (q('btnAdbOpenDev')) q('btnAdbOpenDev').onclick = () => api('/ui/adb/open_settings', { method: 'POST' });
    if (q('btnAdbShowPair')) q('btnAdbShowPair').onclick = async () => {
      adbShowPairForm = true;
      await api('/ui/adb/discovery', { method: 'POST', body: JSON.stringify({ start: true }) });
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnAdbCancelPair')) q('btnAdbCancelPair').onclick = () => {
      adbShowPairForm = false;
      api('/ui/adb/discovery', { method: 'POST', body: JSON.stringify({ start: false }) });
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnAdbPair')) q('btnAdbPair').onclick = async () => {
      const port = parseInt((q('adbPairPort')?.value || '').trim(), 10) || 0;
      const code = (q('adbPairCode')?.value || '').trim();
      q('adbPairPort')?.blur();
      q('adbPairCode')?.blur();
      q('btnAdbPair').disabled = true;
      q('btnAdbPair').textContent = tr('running_dots');
      const r = await api('/ui/adb/pair', { method: 'POST', body: JSON.stringify({ port, code }) });
      adbTestOutput = r.ok ? (r.message || 'Paired!') : (`ERROR: ${r.error || JSON.stringify(r)}`);
      if (r.ok) adbShowPairForm = false;
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnAdbConnect')) q('btnAdbConnect').onclick = async () => {
      q('btnAdbConnect').disabled = true;
      q('btnAdbConnect').textContent = tr('running_dots');
      const r = await connectAdbFromUi();
      adbTestOutput = r.ok ? (r.message || 'Connected!') : (`ERROR: ${r.error || JSON.stringify(r)}`);
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnAdbDisconnect')) q('btnAdbDisconnect').onclick = async () => {
      await api('/ui/adb/disconnect', { method: 'POST' });
      adbTestOutput = '';
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnAdbToggle')) q('btnAdbToggle').onclick = async () => {
      const status = await api('/ui/adb/config', { method: 'POST', body: JSON.stringify({ enabled: !adb.enabled }) });
      if (bridge() && !adb.enabled && st.auto_blocker?.present && status.enabled && status.paired && status.wifi_connected && !status.ready) {
        await connectAdbFromUi(true);
      }
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnAdbTest')) q('btnAdbTest').onclick = async () => {
      q('btnAdbTest').disabled = true;
      q('btnAdbTest').textContent = tr('running_dots');
      const r = await api('/ui/adb/test', { method: 'POST' });
      adbTestOutput = r.ok ? (r.stdout || 'OK').trim() : (`ERROR: ${r.error || r.stderr || JSON.stringify(r)}`);
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };

    if (q('btnAcRefresh')) q('btnAcRefresh').onclick = async () => {
      q('btnAcRefresh').disabled = true;
      await api('/ui/aicore/status', { method: 'POST' });
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnAcDownload')) q('btnAcDownload').onclick = async () => {
      q('btnAcDownload').disabled = true;
      await api('/ui/aicore/download', { method: 'POST' });
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnAcTest')) q('btnAcTest').onclick = async () => {
      q('btnAcTest').disabled = true;
      q('btnAcTest').textContent = tr('running_dots');
      const res = await api('/ui/aicore/test', { method: 'POST', body: JSON.stringify({}) });
      aiCoreTestOutput = res.ok ? `[${res.duration_ms}ms] ${res.text}` : (`ERROR: ${res.error || JSON.stringify(res)}`);
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };

    // Bind GitHub CLI (gh) actions
    if (q('btnGhRefresh')) q('btnGhRefresh').onclick = async () => {
      q('btnGhRefresh').disabled = true;
      q('btnGhRefresh').classList.add('spinning');
      await api('/ui/github/refresh', { method: 'POST', body: '{}' }).catch(() => {});
      setTimeout(() => { lastSettingsSig = ''; lastEntriesSig = null; pollOnce(); }, 900);
    };
    if (q('btnGhInstall')) q('btnGhInstall').onclick = async () => {
      q('btnGhInstall').disabled = true;
      await api('/ui/github/install', { method: 'POST', body: '{}' }).catch(() => {});
      refreshViews();
    };
    if (q('btnGhSignIn')) q('btnGhSignIn').onclick = async () => {
      q('btnGhSignIn').disabled = true;
      await api('/ui/github/auth', { method: 'POST', body: JSON.stringify({ remote: !bridge() }) }).catch(() => {});
      refreshViews();
    };
    if (q('btnGhCancelAuth')) q('btnGhCancelAuth').onclick = async () => {
      await api('/ui/github/cancel_auth', { method: 'POST', body: '{}' }).catch(() => {});
      refreshViews();
    };
    if (q('btnGhCopyCode')) q('btnGhCopyCode').onclick = () => {
      const code = q('ghDeviceCodeText')?.textContent?.trim() || t.github?.device_code || '';
      if (code) navigator.clipboard?.writeText(code).catch(() => {});
      const b = q('btnGhCopyCode');
      if (b) {
        b.textContent = tr('gh_copied_code');
        setTimeout(() => { if (b.isConnected) b.textContent = tr('gh_copy_code'); }, 1500);
      }
    };
    if (q('btnGhOpenAuthUrl')) q('btnGhOpenAuthUrl').onclick = () => {
      const code = q('ghDeviceCodeText')?.textContent?.trim() || t.github?.device_code || '';
      if (code) navigator.clipboard?.writeText(code).catch(() => {});
      const url = q('btnGhOpenAuthUrl').dataset.ghUrl || 'https://github.com/login/device';
      if (bridge()?.openUrl) bridge().openUrl(url);
      else window.open(url, '_blank');
    };
    if (q('btnGhSaveConfig')) q('btnGhSaveConfig').onclick = async () => {
      const btn = q('btnGhSaveConfig');
      btn.disabled = true;
      await api('/ui/github/config', {
        method: 'POST',
        body: JSON.stringify({
          default_repo: q('ghDefaultRepo')?.value || '',
          git_name: q('ghGitName')?.value || '',
          git_email: q('ghGitEmail')?.value || '',
        }),
      }).catch(() => {});
      q('ghDefaultRepo')?.blur();
      q('ghGitName')?.blur();
      q('ghGitEmail')?.blur();
      refreshViews();
    };
    if (q('btnGhSignOut')) q('btnGhSignOut').onclick = async () => {
      if (!(await uiConfirm(tr('gh_signout_confirm'), { danger: true, okText: tr('sign_out_title') }))) return;
      await api('/ui/github/signout', { method: 'POST', body: '{}' }).catch(() => {});
      refreshViews();
    };
    if (q('btnGhAutoReactToggle')) q('btnGhAutoReactToggle').onclick = async () => {
      const curOn = !!t.github?.auto_react_owner;
      q('btnGhAutoReactToggle').disabled = true;
      await api('/ui/github/auto_react', { method: 'POST', body: JSON.stringify({ enabled: !curOn }) }).catch(() => {});
      refreshViews();
    };
    if (q('btnGhCheckIssues')) q('btnGhCheckIssues').onclick = async () => {
      const btn = q('btnGhCheckIssues');
      const statusEl = q('ghCheckStatus');
      btn.disabled = true;
      try {
        const r = await api('/ui/github/issues/check', { method: 'POST', body: '{}' });
        const cnt = Number(r?.count || 0);
        if (statusEl) {
          statusEl.style.display = 'block';
          statusEl.textContent = cnt > 0 ? tr('gh_check_done_some', { count: cnt }) : tr('gh_check_done_none');
        }
      } catch (_) {}
      btn.disabled = false;
      setTimeout(() => { lastSettingsSig = ''; lastEntriesSig = null; pollOnce(); }, 700);
    };
    wrap.querySelectorAll('[data-gh-open-issue]').forEach((b) => {
      b.onclick = () => {
        const u = b.dataset.ghOpenIssue;
        if (!u) return;
        if (bridge()?.openUrl) bridge().openUrl(u);
        else window.open(u, '_blank');
      };
    });
    wrap.querySelectorAll('[data-gh-untrack-repo]').forEach((b) => {
      b.onclick = async () => {
        const repo = b.dataset.ghUntrackRepo;
        const number = Number(b.dataset.ghUntrackNum || 0);
        if (!repo || !number) return;
        b.disabled = true;
        await api('/ui/github/issues/untrack', { method: 'POST', body: JSON.stringify({ repo, number }) }).catch(() => {});
        refreshViews();
      };
    });

    // Bind Settings actions
    wrap.querySelectorAll('[data-set-backend]').forEach((b) => {
      b.onclick = async () => {
        await api('/ui/linux/backend', { method: 'POST', body: JSON.stringify({ backend: b.dataset.setBackend }) });
        lastSettingsSig = ''; lastEntriesSig = null;
        pollOnce();
      };
    });
    if (q('btnAvfCopyOpen')) q('btnAvfCopyOpen').onclick = async () => {
      navigator.clipboard?.writeText(t.avf_setup_cmd || '').catch(() => {});
      await api('/ui/linux/avf_open_terminal', { method: 'POST' });
    };
    if (q('btnAvfProbe')) q('btnAvfProbe').onclick = async () => {
      q('btnAvfProbe').disabled = true;
      q('btnAvfProbe').textContent = tr('checking');
      await api('/ui/linux/avf_probe', { method: 'POST' });
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnSubmitAuthCode')) q('btnSubmitAuthCode').onclick = async () => {
      const inp = q('authCodeInput');
      const code = inp ? inp.value.trim() : '';
      if (!code) return;
      const cid = q('btnSubmitAuthCode').dataset.authCli;
      if (inp) inp.blur();
      q('btnSubmitAuthCode').disabled = true;
      q('btnSubmitAuthCode').textContent = tr('auth_verifying_title');
      if (uiState && uiState.termux) {
        uiState.termux.auth_code_submitted = true;
        renderSettings(uiState, true);
      }
      await api('/ui/cli/submit_code', { method: 'POST', body: JSON.stringify({ cli: cid, code }) });
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnCancelAuth')) q('btnCancelAuth').onclick = async () => {
      await api('/ui/cli/cancel_auth', { method: 'POST' });
      lastSettingsSig = ''; lastEntriesSig = null;
      pollOnce();
    };
    if (q('btnReopenAuthUrl')) q('btnReopenAuthUrl').onclick = () => {
      if (t.pending_device_code) {
        navigator.clipboard?.writeText(t.pending_device_code).catch(() => {});
      }
      if (t.pending_auth_url) {
        lastOpenedRemoteAuthUrl = t.pending_auth_url;
        if (bridge()?.openUrl) bridge().openUrl(t.pending_auth_url);
        else window.open(t.pending_auth_url, '_blank', 'noopener,noreferrer');
        lastSettingsSig = '';
        if (uiState) renderSettings(uiState, true);
      }
    };
    if (q('tDlApk')) q('tDlApk').onclick = () => api('/ui/termux/download_apk', { method: 'POST' });
    if (q('tGrantRun')) q('tGrantRun').onclick = () => bridge()?.requestRunCommandPermission();
    if (q('tCopyOpen')) q('tCopyOpen').onclick = () => {
      navigator.clipboard?.writeText(t.enable_cmd).catch(() => {});
      bridge()?.copyAndOpenTermux(t.enable_cmd);
    };
    if (q('tMarkExt')) q('tMarkExt').onclick = () => api('/ui/termux/mark_external_apps', { method: 'POST' });
    if (q('tInstallBase')) q('tInstallBase').onclick = () => api('/ui/termux/install_base', { method: 'POST' });
    if (q('tCancelJob')) q('tCancelJob').onclick = () => api('/ui/cli/cancel_job', { method: 'POST' });
    if (q('tCheckUpd')) q('tCheckUpd').onclick = async () => {
      const btn = q('tCheckUpd');
      if (btn) { btn.disabled = true; btn.classList.add('spinning'); }
      await api('/ui/cli/check_updates', { method: 'POST' }).catch(() => {});
      pollOnce();
    };
    if (q('tUpdAll')) q('tUpdAll').onclick = () => api('/ui/cli/update', { method: 'POST', body: JSON.stringify({ all: true }) });
    for (const [id, url] of [['btnWebsite', 'https://methings.org/'], ['btnGitHub', 'https://github.com/espresso3389/methings']]) {
      if (q(id)) q(id).onclick = () => {
        if (bridge()?.openUrl) bridge().openUrl(url);
        else window.open(url, '_blank', 'noopener,noreferrer');
      };
    }

    wrap.querySelectorAll('[data-bridge]').forEach((b) => {
      b.onclick = () => bridge()?.[b.dataset.bridge]?.();
    });
    wrap.querySelectorAll('[data-inst]').forEach((b) => {
      b.onclick = () => api('/ui/cli/install', { method: 'POST', body: JSON.stringify({ cli: b.dataset.inst }) });
    });
    wrap.querySelectorAll('[data-health]').forEach((b) => {
      b.onclick = () => api('/ui/cli/health', { method: 'POST', body: JSON.stringify({ cli: b.dataset.health }) });
    });
    wrap.querySelectorAll('[data-upd]').forEach((b) => {
      b.onclick = () => api('/ui/cli/update', { method: 'POST', body: JSON.stringify({ cli: b.dataset.upd }) });
    });
    wrap.querySelectorAll('[data-upd-ask]').forEach((b) => {
      b.onclick = () => {
        const cid = b.dataset.updAsk;
        const cname = CLIS.find(x => x.id === cid)?.name || cid;
        const ver = t.cli_versions?.[cid];
        openModal(`
          <h3>${esc(tr('cli_upd_h3', { name: cname }))}</h3>
          <p class="muted">${esc(tr('cli_upd_desc', { ver: ver ? tr('cli_cur_ver', { ver }) : '' }))}</p>
          <div class="btn-row">
            <button class="btn outline grow" onclick="window._closeModal()">${esc(tr('cancel'))}</button>
            <button class="btn cyan grow" id="cfUpd">${esc(tr('update_btn'))}</button>
          </div>
        `);
        $('cfUpd').onclick = () => { closeModal(); api('/ui/cli/update', { method: 'POST', body: JSON.stringify({ cli: cid }) }); };
      };
    });
    wrap.querySelectorAll('[data-signout]').forEach((b) => {
      b.onclick = () => {
        const cid = b.dataset.signout;
        const cname = CLIS.find(x => x.id === cid)?.name || cid;
        openModal(`
          <h3>${esc(tr('cli_signout_h3', { name: cname }))}</h3>
          <p class="muted">${esc(tr('cli_signout_desc'))}</p>
          <div class="btn-row">
            <button class="btn outline grow" onclick="window._closeModal()">${esc(tr('cancel'))}</button>
            <button class="btn amber grow" id="cfOut">${esc(tr('sign_out'))}</button>
          </div>
        `);
        $('cfOut').onclick = () => { closeModal(); api('/ui/cli/signout', { method: 'POST', body: JSON.stringify({ cli: cid }) }); };
      };
    });
    wrap.querySelectorAll('[data-signin]').forEach((b) => {
      b.onclick = () => {
        const cid = b.dataset.signin;
        const cname = CLIS.find(x => x.id === cid)?.name || cid;
        openCliSignInModal(cid, cname, auth.has(cid));
      };
    });
  }

  function openCliSignInModal(cid, cname, isRe) {
    const isRemote = !bridge();
    openModal(`
      <h3>${esc(tr(isRe ? 'cli_resignin_h3' : 'cli_signin_h3', { name: cname }))}</h3>
      <p class="muted">${esc(tr(isRe ? 'cli_resignin_desc' : 'cli_signin_desc'))}</p>
      ${isRemote ? `<p class="muted" style="font-size:11.5px;color:var(--cyan)">💻 ${currentLang() === 'ja' ? 'PCブラウザモード：認証URLをこのブラウザで開けます（Codex は Device Code、Antigravity / Claude は認証コード貼り付け方式）' : 'PC Browser mode: opens sign-in URL in this browser (Device Code for Codex, code paste for Antigravity & Claude).'}</p>` : ''}
      <button class="btn cyan full" id="siOauth">${esc(tr('oauth_btn'))}</button>
      <button class="btn outline full" id="siKeyMode">${esc(tr('apikey_btn'))}</button>
      <div id="siKeyWrap" style="display:none;flex-direction:column;gap:8px">
        <input class="field" id="siKeyVal" placeholder="${esc(tr('apikey_ph'))}" />
        <button class="btn emerald full" id="siKeySave">${esc(tr('apikey_save'))}</button>
      </div>
      <button class="btn outline full" onclick="window._closeModal()">${esc(tr('cancel'))}</button>
    `);
    $('siOauth').onclick = () => {
      closeModal();
      api('/ui/cli/signin', { method: 'POST', body: JSON.stringify({ cli: cid, mode: 'oauth', remote: isRemote }) });
      lastWizSig = '';
      lastSettingsSig = '';
      pollOnce();
    };
    $('siKeyMode').onclick = () => { $('siKeyWrap').style.display = 'flex'; };
    $('siKeySave').onclick = () => {
      const k = $('siKeyVal').value.trim();
      if (!k) return;
      closeModal();
      api('/ui/cli/signin', { method: 'POST', body: JSON.stringify({ cli: cid, mode: 'apikey', api_key: k }) });
      lastWizSig = '';
      lastSettingsSig = '';
      pollOnce();
    };
  }

  let mermaidLoadPromise = null;
  let mermaidRenderSeq = 0;
  function ensureMermaidLoaded() {
    if (window.mermaid) return Promise.resolve(window.mermaid);
    if (mermaidLoadPromise) return mermaidLoadPromise;
    mermaidLoadPromise = (async () => {
      // Load via fetch + Blob URL so it works both locally and over E2EE Remote Relay
      const resp = await fetch('/mermaid.min.js');
      if (!resp.ok) throw new Error('mermaid.min.js HTTP ' + resp.status);
      const code = await resp.text();
      const blobUrl = URL.createObjectURL(new Blob([code], { type: 'application/javascript' }));
      await new Promise((resolve, reject) => {
        const s = document.createElement('script');
        s.src = blobUrl;
        s.onload = () => { URL.revokeObjectURL(blobUrl); resolve(); };
        s.onerror = (e) => { URL.revokeObjectURL(blobUrl); reject(e); };
        document.head.appendChild(s);
      });
      return window.mermaid;
    })().catch((e) => {
      mermaidLoadPromise = null;
      throw e;
    });
    return mermaidLoadPromise;
  }

  async function renderMermaidCards(root) {
    if (!root) return;
    const cards = Array.from(root.querySelectorAll('.mermaid-card[data-mermaid]'));
    if (!cards.length) return;
    try {
      const m = await ensureMermaidLoaded();
      const isLight = document.body.dataset.theme === 'light';
      m.initialize({
        startOnLoad: false,
        theme: isLight ? 'default' : 'dark',
        securityLevel: 'strict',
        fontFamily: '-apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "Noto Sans JP", sans-serif',
      });
      for (const el of cards) {
        if (!el.isConnected) continue;
        const src = el.dataset.mermaid || '';
        if (!src || el.dataset.mermaidRendered === (isLight ? 'light' : 'dark')) continue;
        try {
          const rid = 'mmd_' + (++mermaidRenderSeq);
          const { svg } = await m.render(rid, src);
          if (!el.isConnected) continue;
          el.innerHTML = svg;
          el.dataset.mermaidRendered = isLight ? 'light' : 'dark';
        } catch (_) {
          // Keep original code block fallback on syntax error
        }
      }
    } catch (_) {}
  }
