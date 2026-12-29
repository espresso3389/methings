  /* Guided Easy Setup Wizard (in-place from Chat & Settings Auto-Setup) */
  let wizOpen = false;
  let wizStep = 1; // 1: ADB, 2: Select env+CLIs, 3: Auto-install & perms, 4: Sign in
  let wizSelectedClis = new Set(['agy']);
  let wizShowTerm = false;
  let wizStartedInstall = false;
  let wizLastAvfProbeAt = 0;
  let wizAutoResumedAvf = false;
  let lastWizSig = '';

  document.addEventListener('visibilitychange', () => {
    if (!document.hidden && wizOpen && wizStep === 3 && uiState && uiState.termux && uiState.termux.backend === 'linux_terminal' && !uiState.termux.linux_terminal_ready) {
      wizLastAvfProbeAt = Date.now();
      api('/ui/linux/avf_probe', { method: 'POST' }).then(() => pollOnce()).catch(() => {});
    }
  });

  let connectingAdb = false;
  async function connectAdbFromUi(probeOnly = false) {
    if (connectingAdb) return { ok: false, error: tr('processing') };
    connectingAdb = true;
    try {
      const r = await api('/ui/adb/connect', { method: 'POST', body: JSON.stringify({ probe_only: probeOnly }) });
      const adb = r.status;
      const ab = uiState?.auto_blocker;
      const b = bridge();
      if (!r.ok && ab?.present && adb?.enabled && adb.paired && adb.wifi_connected && !adb.ready
          && (r.wireless_debugging_unavailable || ab.enabled || ab.blocking_adb)
          && b?.openAutoBlockerForAdb && !document.hidden && !uiState.adb?.ready
          && (await uiConfirm(tr('ab_adb_confirm')))) {
        b.openAutoBlockerForAdb();
      }
      return r;
    } finally {
      connectingAdb = false;
    }
  }

  function blockedInstall(ota) {
    return ota?.phase === 'error' && /INSTALL_FAILED_USER_RESTRICTED|INSTALL_FAILED_BLOCKED|STATUS_FAILURE_BLOCKED|auto[ _-]?blocker|自動ブロッカー/i.test(ota.error || '');
  }

  let installStartedAtPoll = null;
  async function installAppFromUi() {
    const ab = uiState?.auto_blocker;
    if (bridge() && ab?.present && (ab.enabled || ab.blocking_unknown_apps)) {
      if (await uiConfirm(tr('ab_update_confirm'))) openAutoBlockerUi();
      return;
    }
    const r = await api('/ui/app_update/install', { method: 'POST', body: '{}' });
    if (bridge() && ab?.present && r.ok && r.installing && !r.already_running) installStartedAtPoll = pollSequence;
  }

  function checkInstallBlocker(st) {
    if (installStartedAtPoll === null || appliedPoll <= installStartedAtPoll || st.app_update?.busy) return;
    installStartedAtPoll = null;
    if (blockedInstall(st.app_update) && !document.hidden) {
      uiConfirm(tr('ab_update_confirm')).then((ok) => { if (ok) openAutoBlockerUi(); });
    }
  }

  function autoBlockerControl(ab, action, id, deviceOnly = '') {
    if (!ab.present) return '';
    const adb = action === 'adb';
    const blocked = ab.enabled || (adb ? ab.blocking_adb : ab.blocking_unknown_apps);
    const hint = blocked ? tr(adb ? 'ab_adb_warn' : 'ab_update_warn')
      : ab.read_error ? tr(adb ? 'ab_adb_hint' : 'ab_update_hint') : '';
    return `
      <div style="margin-bottom:8px">
        ${hint ? `<p class="muted" style="font-size:12px;${blocked ? 'color:var(--amber)' : ''}">${esc(hint)}</p>` : ''}
        <button class="btn ${blocked ? 'amber' : 'outline'} full" style="padding:7px 12px;font-size:12px" id="${id}" ${deviceOnly ? 'disabled' : ''}>${esc(tr('ab_open_btn'))}${deviceOnly ? ` (${esc(deviceOnly)})` : ''}</button>
      </div>`;
  }

  function openAutoBlockerUi() {
    const b = bridge();
    if (b && typeof b.openAutoBlockerSettings === 'function') {
      b.openAutoBlockerSettings();
      api('/ui/device/open_auto_blocker', { method: 'POST', body: JSON.stringify({ watch_only: true }) }).catch(() => {});
    } else {
      api('/ui/device/open_auto_blocker', { method: 'POST', body: JSON.stringify({}) }).catch(() => {});
    }
  }

  function openSetupWizard() {
    wizOpen = true;
    wizStartedInstall = false;
    wizAutoResumedAvf = false;
    lastWizSig = '';
    const st = uiState;
    if (st) {
      const t = st.termux || {};
      const adb = st.adb || {};
      const inst = t.installed_clis || [];
      if (inst.length > 0) {
        wizSelectedClis = new Set(inst);
      } else {
        wizSelectedClis = new Set(['agy']);
      }
      if (adb.auto_setup_running) {
        wizStep = 3;
        wizStartedInstall = true;
      } else if (!adb.ready) {
        wizStep = 1;
      } else {
        wizStep = 2;
      }
    } else {
      wizStep = 1;
    }
    $('setupWizardWrap').classList.add('open');
    if (uiState) renderSetupWizard(uiState, true);
  }

  function closeSetupWizard() {
    wizOpen = false;
    $('setupWizardWrap').classList.remove('open');
    lastSettingsSig = '';
    pollOnce();
  }

  function renderSetupWizard(st, force = false) {
    if (!wizOpen || !st) return;
    if (!force && document.activeElement && document.activeElement.id === 'wizAuthCodeInput') return;

    const adb = st.adb || {};
    const t = st.termux || {};
    const ab = st.auto_blocker || { present: false, enabled: false };
    const inst = new Set(t.installed_clis || []);
    const auth = new Set(t.authenticated_clis || []);
    const isAvf = t.backend === 'linux_terminal';
    const hasAvf = !!(t.linux_terminal_installed || isAvf);

    // Auto-advance Step 1 -> Step 2 once Wireless ADB is connected
    if (wizStep === 1 && adb.ready) {
      wizStep = 2;
      force = true;
    }
    // Auto-advance Step 3 -> Step 4 once auto-setup completes without error
    if (wizStep === 3 && wizStartedInstall && !adb.auto_setup_running && adb.auto_setup_done && !adb.auto_setup_error) {
      wizStep = 4;
      wizStartedInstall = false;
      wizAutoResumedAvf = false;
      force = true;
    }
    // Step 3 Linux Terminal auto-probe & auto-resume once connected
    if (wizStep === 3 && isAvf && !adb.auto_setup_running && !adb.auto_setup_done && !adb.auto_setup_error) {
      if (!t.linux_terminal_ready) {
        if (Date.now() - wizLastAvfProbeAt > 2500) {
          wizLastAvfProbeAt = Date.now();
          api('/ui/linux/avf_probe', { method: 'POST' }).catch(() => {});
        }
      } else if (!wizAutoResumedAvf && wizSelectedClis.size > 0) {
        wizAutoResumedAvf = true;
        wizStartedInstall = true;
        api('/ui/adb/auto_setup', { method: 'POST', body: JSON.stringify({ clis: Array.from(wizSelectedClis) }) }).catch(() => {});
      }
    }

    const sig = JSON.stringify([
      wizStep,
      Array.from(wizSelectedClis).sort(),
      wizShowTerm,
      adb.paired,
      adb.ready,
      adb.last_error,
      adb.auto_setup_running,
      adb.auto_setup_done,
      adb.auto_setup_progress,
      adb.auto_setup_label,
      adb.auto_setup_error,
      (adb.auto_setup_logs || []).length,
      t.backend,
      t.linux_terminal_installed,
      t.linux_terminal_ready,
      t.installed_clis,
      t.authenticated_clis,
      t.authenticating_cli,
      t.pending_auth_url,
      t.auth_code_submitted,
      t.status_text,
      ab.present,
      ab.enabled,
      ab.blocking_adb,
      !!ab.read_error,
      currentLang(),
    ]);
    if (!force && sig === lastWizSig) return;
    lastWizSig = sig;

    const stepperHtml = `
      <div class="wiz-steps">
        <div class="wiz-step ${wizStep === 1 ? 'active' : (wizStep > 1 ? 'done' : '')}">${esc(tr('wiz_step_adb'))}</div>
        <div class="wiz-step ${wizStep === 2 ? 'active' : (wizStep > 2 ? 'done' : '')}">${esc(tr('wiz_step_select'))}</div>
        <div class="wiz-step ${wizStep === 3 ? 'active' : (wizStep > 3 ? 'done' : '')}">${esc(tr('wiz_step_install'))}</div>
        <div class="wiz-step ${wizStep === 4 ? 'active' : ''}">${esc(tr('wiz_step_signin'))}</div>
      </div>
    `;

    let bodyHtml = '';
    if (wizStep === 1) {
      bodyHtml = `
        <div class="card-title" style="font-size:16px">${esc(tr('wiz_adb_title'))}</div>
        ${!adb.paired || ab.enabled || ab.blocking_adb
          ? autoBlockerControl(ab, 'adb', 'wizBtnAutoBlocker') : ''}
        ${adb.last_error ? `<p class="muted" style="color:var(--amber)">${esc(adb.last_error)}</p>` : ''}
        ${!adb.paired ? `
          <p class="muted">${esc(tr('wiz_adb_desc'))}${uiState?.status?.self_signed ? ' ' + esc(tr('wiz_adb_own')) : ''}</p>
          <p class="muted" style="font-size:12px">${esc(tr('adb_pair_desc'))}</p>
          <button class="btn cyan full" id="wizBtnOpenDev">${esc(tr('adb_open_dev_btn'))}</button>
        ` : `
          <p class="muted">${esc(tr('wiz_adb_paired_desc'))}</p>
          <div class="btn-row">
            <button class="btn emerald grow" id="wizBtnConnect">${esc(tr('adb_connect_btn'))}</button>
            <button class="btn outline" id="wizBtnOpenDev">${esc(tr('adb_open_dev_btn'))}</button>
          </div>
        `}
      `;
    } else if (wizStep === 2) {
      const selCount = wizSelectedClis.size;
      bodyHtml = `
        <div class="card-title" style="font-size:16px">${esc(tr('wiz_select_title'))}</div>
        ${hasAvf ? `
          <div>
            <div class="section-label" style="margin-bottom:6px">${esc(tr('wiz_env_label'))}</div>
            <div class="btn-row">
              <button class="btn ${!isAvf ? 'cyan' : 'outline'} grow" style="padding:7px 8px;font-size:12px" data-wiz-backend="termux">${esc(tr('backend_termux'))}</button>
              <button class="btn ${isAvf ? 'cyan' : 'outline'} grow" style="padding:7px 8px;font-size:12px" data-wiz-backend="linux_terminal">${esc(tr('backend_avf'))}</button>
            </div>
          </div>
        ` : ''}
        <div style="display:flex;flex-direction:column;gap:8px">
          <div class="section-label">${esc(tr('wiz_cli_label'))}</div>
          ${CLIS.map((c) => {
            const checked = wizSelectedClis.has(c.id);
            const isInst = inst.has(c.id);
            const isAuth = auth.has(c.id);
            return `
              <label class="wiz-check-row ${checked ? 'checked' : ''}" data-wiz-cli="${c.id}">
                <input type="checkbox" ${checked ? 'checked' : ''} data-wiz-cli-cb="${c.id}" />
                <img src="${c.icon}" alt="" />
                <span style="flex:1;font-size:14px;font-weight:600">${esc(c.name)}</span>
                ${isAuth
                  ? `<span class="pill ok">${esc(tr('wiz_signed_badge'))}</span>`
                  : isInst
                  ? `<span class="pill info">${esc(tr('wiz_installed_badge'))}</span>`
                  : ''}
              </label>
            `;
          }).join('')}
        </div>
        ${selCount === 0 ? `<p class="muted" style="color:var(--amber)">${esc(tr('wiz_cli_min_hint'))}</p>` : ''}
        <button class="btn emerald full" id="wizBtnStartInstall" ${selCount === 0 ? 'disabled' : ''}>${esc(tr('wiz_start_install'))}</button>
      `;
    } else if (wizStep === 3) {
      const prog = Math.max(adb.auto_setup_progress || 0, adb.auto_setup_running ? 6 : 0);
      const logs = Array.isArray(adb.auto_setup_logs) ? adb.auto_setup_logs.slice() : [];
      if (t.status_text && (!logs.length || !logs[logs.length - 1].includes(t.status_text))) {
        logs.push(t.status_text);
      }
      const needAvfManual = isAvf && !t.linux_terminal_ready && !adb.auto_setup_running;
      bodyHtml = `
        <div class="card-title" style="font-size:16px">${esc(tr('wiz_install_title'))}</div>
        <p class="muted">${esc(tr('wiz_install_desc'))}</p>
        <div class="card-header" style="margin-bottom:-4px">
          <span class="muted" style="color:var(--cyan)">${esc(adb.auto_setup_label || t.running_job_label || tr('processing'))}</span>
          <strong style="color:var(--green)">${prog}%</strong>
        </div>
        <div class="progress-bar"><div class="progress-fill" style="width:${prog}%"></div></div>
        ${adb.auto_setup_error ? `<p class="muted" style="color:var(--red)">${esc(adb.auto_setup_error)}</p>` : ''}
        ${needAvfManual ? `
          <p class="muted">${esc(tr('avf_setup_desc'))}</p>
          <div class="terminal" style="user-select:all">${esc(t.avf_setup_cmd || '')}</div>
          <div class="btn-row">
            <button class="btn cyan grow" id="wizBtnAvfOpen">${esc(tr('avf_copy_open'))}</button>
            <button class="btn outline" id="wizBtnAvfProbe">${esc(tr('avf_check_conn'))}</button>
          </div>
        ` : ''}
        <button type="button" class="wiz-term-head ${wizShowTerm ? 'open' : ''}" id="wizToggleTerm">
          <span>${esc(tr('wiz_show_term'))}</span>
          <svg class="wiz-chev" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><polyline points="9 18 15 12 9 6"/></svg>
        </button>
        ${wizShowTerm ? `<div class="terminal" id="wizTermLog" style="max-height:190px;overflow-y:auto">${esc(logs.join('\n') || 'Starting...')}</div>` : ''}
        ${(!adb.auto_setup_running && !adb.auto_setup_done) ? `
          <div class="btn-row">
            <button class="btn outline" id="wizBtnBack2">${esc(tr('wiz_back'))}</button>
            <button class="btn emerald grow" id="wizBtnRetryInstall">${esc(adb.auto_setup_error ? tr('wiz_retry') : tr('wiz_avf_continue'))}</button>
          </div>
        ` : ''}
      `;
    } else if (wizStep === 4) {
      const targetIds = Array.from(new Set([...Array.from(wizSelectedClis), ...Array.from(inst)]));
      const targetClis = CLIS.filter((c) => targetIds.includes(c.id));
      const canFinish = auth.size > 0;
      bodyHtml = `
        <div class="card-title" style="font-size:16px">${esc(tr('wiz_signin_title'))}</div>
        <p class="muted">${esc(tr('wiz_signin_desc'))}</p>
        ${targetClis.map((c) => {
          const isAuth = auth.has(c.id);
          const isAuthing = t.authenticating_cli === c.id;
          const authSubmitted = isAuthing && !!t.auth_code_submitted;
          const authHasUrl = isAuthing && !!t.pending_auth_url;
          return `
            <div class="wiz-cli-card ${isAuth ? 'signed' : ''}">
              <div class="card-header" style="margin:0">
                <div style="display:flex;align-items:center;gap:8px">
                  <img src="${c.icon}" alt="" style="width:24px;height:24px;border-radius:6px" />
                  <strong style="font-size:14px">${esc(c.name)}</strong>
                </div>
                <span class="pill ${isAuth ? 'ok' : (isAuthing ? 'info' : 'warn')}">${esc(isAuth ? tr('wiz_signed_badge') : (isAuthing ? tr('signing_in') : tr('not_signed_in')))}</span>
              </div>
              ${isAuthing ? (authSubmitted ? `
                <p class="muted" style="color:var(--green);margin:0">${esc(tr('auth_verifying_desc'))}</p>
                <div class="progress-bar indeterminate"><div class="progress-fill"></div></div>
              ` : !authHasUrl ? `
                <p class="muted" style="color:var(--cyan);margin:0">${esc(tr('auth_preparing_desc'))}</p>
                <div class="progress-bar indeterminate"><div class="progress-fill"></div></div>
                <button class="btn outline full" style="padding:6px 10px;font-size:12px" id="wizBtnCancelAuth">${esc(tr('cancel'))}</button>
              ` : `
                <p class="muted" style="margin:0;font-size:12px">${esc(tr('auth_waiting_desc'))}</p>
                <input type="text" id="wizAuthCodeInput" placeholder="${esc(tr('auth_code_ph'))}" autocomplete="off" autocapitalize="off" spellcheck="false" style="width:100%;padding:9px 11px;border-radius:9px;background:#090a0f;border:1px solid var(--border-hi);color:var(--ink);font-family:var(--font-mono);font-size:13px" />
                <div class="btn-row">
                  <button class="btn emerald grow" id="wizBtnSubmitCode" data-auth-cli="${c.id}">${esc(tr('auth_submit_code'))}</button>
                  <button class="btn outline" id="wizBtnCancelAuth">${esc(tr('cancel'))}</button>
                </div>
                <a class="btn outline full" style="padding:7px 10px;font-size:12px;text-decoration:none" href="${esc(t.pending_auth_url)}" target="_blank">${esc(tr('auth_reopen_browser'))}</a>
              `) : !isAuth ? `
                <button class="btn cyan full" style="padding:8px 12px" data-wiz-signin="${c.id}">${esc(tr('sign_in'))}</button>
              ` : ''}
            </div>
          `;
        }).join('')}
        ${!canFinish ? `<p class="muted" style="color:var(--amber);font-size:12px">${esc(tr('wiz_need_one_signin'))}</p>` : ''}
        <button class="btn emerald full" id="wizBtnFinish" ${canFinish ? '' : 'disabled'}>${esc(tr('wiz_finish_btn'))}</button>
      `;
    }

    const box = $('setupWizardBox');
    box.innerHTML = `
      <div class="wiz-head">
        <div class="card-title" style="font-size:17px">${esc(tr('wiz_title'))}</div>
        <button class="icon-btn ghost" id="wizBtnClose" title="${esc(tr('close'))}">✕</button>
      </div>
      ${stepperHtml}
      ${bodyHtml}
    `;

    if ($('wizTermLog')) $('wizTermLog').scrollTop = $('wizTermLog').scrollHeight;

    $('wizBtnClose').onclick = closeSetupWizard;
    if ($('wizBtnAutoBlocker')) $('wizBtnAutoBlocker').onclick = () => openAutoBlockerUi();
    if ($('wizBtnOpenDev')) $('wizBtnOpenDev').onclick = () => api('/ui/adb/open_settings', { method: 'POST' });
    if ($('wizBtnConnect')) $('wizBtnConnect').onclick = async () => {
      $('wizBtnConnect').disabled = true;
      $('wizBtnConnect').textContent = tr('running_dots');
      await connectAdbFromUi();
      lastWizSig = '';
      pollOnce();
    };
    box.querySelectorAll('[data-wiz-backend]').forEach((b) => {
      b.onclick = async () => {
        await api('/ui/linux/backend', { method: 'POST', body: JSON.stringify({ backend: b.dataset.wizBackend }) });
        lastWizSig = '';
        pollOnce();
      };
    });
    box.querySelectorAll('[data-wiz-cli-cb]').forEach((cb) => {
      cb.onchange = () => {
        const id = cb.dataset.wizCliCb;
        if (cb.checked) wizSelectedClis.add(id);
        else wizSelectedClis.delete(id);
        renderSetupWizard(uiState, true);
      };
    });
    const startWizInstall = async () => {
      if (wizSelectedClis.size === 0) return;
      wizStep = 3;
      wizStartedInstall = true;
      lastWizSig = '';
      await api('/ui/adb/auto_setup', { method: 'POST', body: JSON.stringify({ clis: Array.from(wizSelectedClis) }) });
      pollOnce();
    };
    if ($('wizBtnStartInstall')) $('wizBtnStartInstall').onclick = startWizInstall;
    if ($('wizBtnRetryInstall')) $('wizBtnRetryInstall').onclick = () => { wizAutoResumedAvf = false; startWizInstall(); };
    if ($('wizBtnBack2')) $('wizBtnBack2').onclick = () => { wizStep = 2; wizStartedInstall = false; wizAutoResumedAvf = false; renderSetupWizard(uiState, true); };
    if ($('wizToggleTerm')) $('wizToggleTerm').onclick = () => { wizShowTerm = !wizShowTerm; renderSetupWizard(uiState, true); };
    if ($('wizBtnAvfOpen')) $('wizBtnAvfOpen').onclick = async () => {
      navigator.clipboard?.writeText(t.avf_setup_cmd || '').catch(() => {});
      await api('/ui/linux/avf_open_terminal', { method: 'POST' });
    };
    if ($('wizBtnAvfProbe')) $('wizBtnAvfProbe').onclick = async () => {
      $('wizBtnAvfProbe').disabled = true;
      await api('/ui/linux/avf_probe', { method: 'POST' });
      lastWizSig = '';
      pollOnce();
    };
    box.querySelectorAll('[data-wiz-signin]').forEach((btn) => {
      btn.onclick = () => {
        const cid = btn.dataset.wizSignin;
        const cname = CLIS.find((x) => x.id === cid)?.name || cid;
        openCliSignInModal(cid, cname, auth.has(cid));
      };
    });
    if ($('wizBtnSubmitCode')) $('wizBtnSubmitCode').onclick = async () => {
      const inp = $('wizAuthCodeInput');
      const code = inp ? inp.value.trim() : '';
      if (!code) return;
      const cid = $('wizBtnSubmitCode').dataset.authCli;
      if (inp) inp.blur();
      $('wizBtnSubmitCode').disabled = true;
      if (uiState && uiState.termux) {
        uiState.termux.auth_code_submitted = true;
        renderSetupWizard(uiState, true);
      }
      await api('/ui/cli/submit_code', { method: 'POST', body: JSON.stringify({ cli: cid, code }) });
      lastWizSig = '';
      pollOnce();
    };
    if ($('wizBtnCancelAuth')) $('wizBtnCancelAuth').onclick = async () => {
      await api('/ui/cli/cancel_auth', { method: 'POST' });
      lastWizSig = '';
      pollOnce();
    };
    if ($('wizBtnFinish')) $('wizBtnFinish').onclick = () => {
      closeSetupWizard();
      switchTab('agent');
    };
  }
