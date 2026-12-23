  /* Updates: the dialog behind the top bar badge, plus the rows shared with Settings and a peer's Settings */
  const UPD_ICO_REFRESH = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M21 12a9 9 0 0 0-9-9 9.75 9.75 0 0 0-6.74 2.74L3 8"/><path d="M3 3v5h5"/><path d="M3 12a9 9 0 0 0 9 9 9.75 9.75 0 0 0 6.74-2.74L21 16"/><path d="M16 16h5v5"/></svg>';
  const UPD_ICO_CLOSE = '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true"><path d="M6 6l12 12M18 6L6 18"/></svg>';
  let quickUpdatesSig = '';

  function shortVersion(v) {
    return String(v || '').replace(/^v/, '').replace(/^2\.0\.0-/, '');
  }

  function versionChangeHtml(current, latest) {
    const cur = shortVersion(current);
    const lat = shortVersion(latest);
    if (!lat || lat === cur) return `<span class="upd-ver">${esc(cur)}</span>`;
    return `<span class="upd-ver">${esc(cur)}</span><span class="upd-arrow" aria-hidden="true">→</span><span class="upd-ver new">${esc(lat)}</span>`;
  }

  /**
   * One thing that can be updated: icon, name, one line of detail and one action.
   * `percent` draws a bar: a number is measured progress, null means it is busy without a known amount.
   */
  function updateRowHtml({ icon = '', name, detailHtml = '', actionHtml = '', percent, tone = '', extraHtml = '' }) {
    const bar = percent === undefined ? '' : `
      <div class="progress-bar ${percent === null ? 'indeterminate' : ''}"><div class="progress-fill ${tone}" style="${percent === null ? '' : `width:${Math.max(3, Math.min(100, percent))}%`}"></div></div>`;
    return `
      <div class="upd-row">
        ${icon ? `<img class="upd-icon" src="${esc(icon)}" alt="" />` : '<span class="upd-icon app" aria-hidden="true">me.</span>'}
        <div class="upd-main">
          <div class="upd-name">${esc(name)}</div>
          <div class="upd-detail ${tone}">${detailHtml}</div>
        </div>
        <div class="upd-act">${actionHtml}</div>
        ${bar}
        ${extraHtml}
      </div>`;
  }

  function appUpdateText(au) {
    switch (au.phase) {
      case 'checking': return tr('ota_msg_checking');
      case 'downloading': {
        const total = Number(au.total_bytes || 0);
        const mb = (n) => (Number(n || 0) / 1048576).toFixed(0);
        return tr('ota_msg_dl') + (total > 0 ? ` ${mb(au.downloaded_bytes)} / ${mb(total)} MB` : '');
      }
      case 'verifying': return tr('ota_msg_verify');
      case 'waiting_blockers': return tr('ota_msg_waiting_blockers');
      case 'installing': return tr(au.method === 'android_installer_ui' ? 'ota_msg_install_ui' : 'ota_msg_install_adb');
      case 'restarting': return tr('ota_msg_restart');
      default: return tr('processing');
    }
  }

  /** The me.things app itself. `ids` names the buttons, because this row is on screen in several places. */
  function appUpdateRowHtml(au, { current, latest, hasUpdate, notes = '', sizeBytes = 0, error = '', ids, installAttrs = '', installLabel = '', idleHtml = '' }) {
    const waiting = au.phase === 'waiting_blockers';
    const blockers = Array.isArray(au.blockers) ? au.blockers : [];
    const target = au.busy ? (au.target_version || latest) : (hasUpdate ? latest : '');
    let extra = '';
    if (waiting) {
      extra = `
        <div class="upd-note warn">
          ${blockers.map((b) => `<div><strong>${esc(b.label || b.id || '')}</strong>${b.detail ? ` <span class="muted">(${esc(b.detail)})</span>` : ''}</div>`).join('')}
          <div class="muted">${esc(tr('ota_waiting_hint'))}</div>
          <button type="button" class="btn amber full" id="${ids.force}">${esc(tr('ota_force_interrupt_btn'))}</button>
        </div>`;
    } else if (!au.busy && error) {
      extra = `<div class="upd-note err">${esc(error)}</div>`;
    } else if (!au.busy && hasUpdate && notes) {
      extra = `
        <details class="upd-notes">
          <summary>${esc(tr('ota_notes_label'))}${sizeBytes > 0 ? ` · ${(sizeBytes / 1048576).toFixed(0)} MB` : ''}</summary>
          <div>${esc(notes)}</div>
        </details>`;
    }
    const downloading = au.phase === 'downloading';
    return updateRowHtml({
      name: 'me.things',
      detailHtml: au.busy ? esc(appUpdateText(au)) : versionChangeHtml(current, target),
      actionHtml: au.busy
        ? `${downloading ? `<span class="upd-pct">${Number(au.percent || 0)}%</span>` : ''}<button type="button" class="upd-text-btn" id="${ids.cancel}">${esc(tr('ota_btn_reset'))}</button>`
        : hasUpdate
        ? `<button type="button" class="btn cyan upd-btn" id="${ids.install}" ${installAttrs}>${esc(installLabel || tr('update_btn'))}</button>`
        : idleHtml,
      percent: !au.busy ? undefined : (downloading ? Number(au.percent || 0) : (waiting ? 100 : null)),
      tone: waiting ? 'warn' : (au.busy ? 'busy' : ''),
      extraHtml: extra,
    });
  }

  function autoUpdateRowHtml(on, adbReady, id) {
    return `
      <div class="upd-row">
        <div class="upd-main">
          <div class="upd-name sub">${esc(tr('ota_auto_label'))}</div>
          <div class="upd-detail">${esc(tr(on ? (adbReady ? 'ota_auto_on_sub' : 'ota_auto_need_adb_sub') : 'ota_auto_off_sub'))}</div>
        </div>
        <button type="button" class="mt-switch ${on ? 'on' : ''}" id="${id}" role="switch" aria-checked="${on ? 'true' : 'false'}" aria-label="${esc(tr('ota_auto_label'))}"></button>
      </div>`;
  }

  /** Step labels come from the device in Japanese, so other languages get a general description. */
  function cliJobText(t) {
    if (currentLang() === 'ja' && t.running_job_label) return t.running_job_label;
    const updating = (t.installed_clis || []).includes(t.installing_cli) || !!t.cli_versions?.[t.installing_cli];
    if (updating && Number(t.job_progress || 0) < 50) return tr('ota_msg_checking');
    return tr(updating ? 'upd_cli_updating' : 'upd_cli_installing');
  }

  function renderQuickUpdatesModal(st) {
    if (!st) return;
    const au = st.app_update || {};
    const t = st.termux || {};
    const cliUpdates = Object.entries(t.cli_updates || {}).filter(([, u]) => u && u.has_update);
    const installing = t.installing_cli || '';
    const queue = Array.isArray(t.updating_queue) ? t.updating_queue : [];
    const cliBusy = !!(installing || t.checking_cli);
    const checking = !!t.checking_updates || au.phase === 'checking';
    const appError = au.phase === 'error' ? (au.error || '') : '';

    // Redrawing on every poll would close the release notes and drop focus and scroll position.
    const sig = JSON.stringify([au, t.cli_updates, t.cli_versions, installing, t.checking_cli, checking, queue, t.job_progress, t.running_job_label, st.status?.app_version, currentLang()]);
    if (quickUpdatesModalOpen && sig === quickUpdatesSig && $('qUpdClose')) return;
    quickUpdatesSig = sig;

    const rows = [];
    if (au.has_update || au.busy || appError) {
      rows.push(appUpdateRowHtml(au, {
        current: st.status?.app_version || '',
        latest: au.latest_version || '',
        hasUpdate: !!au.has_update,
        notes: au.notes || '',
        error: appError,
        ids: { install: 'qUpdAppBtn', cancel: 'qUpdCancelWait', force: 'qUpdForceInterrupt' },
      }));
    }
    const ids = [...new Set([...(installing ? [installing] : []), ...cliUpdates.map(([id]) => id)])];
    for (const id of ids) {
      const meta = CLIS.find((c) => c.id === id) || { name: id, icon: '' };
      const u = t.cli_updates?.[id];
      const now = installing === id;
      const queued = !now && queue.includes(id);
      rows.push(updateRowHtml({
        icon: meta.icon,
        name: meta.name,
        detailHtml: now ? esc(cliJobText(t)) : versionChangeHtml(u?.current || t.cli_versions?.[id], u?.latest),
        actionHtml: now
          ? `<button type="button" class="upd-text-btn" id="qUpdCancelCli">${esc(tr('cancel'))}</button>`
          : queued
          ? `<span class="upd-state">${esc(tr('upd_queued'))}</span>`
          : `<button type="button" class="btn cyan upd-btn" data-qupd-cli="${esc(id)}" ${cliBusy ? 'disabled' : ''}>${esc(tr('update_btn'))}</button>`,
        percent: now ? Number(t.job_progress || 0) : undefined,
        tone: now ? 'busy' : '',
      }));
    }

    $('modalBox').innerHTML = `
      <div class="upd-head">
        <h3>${esc(tr('updates_modal_title'))}</h3>
        <button type="button" class="refresh-circle-btn ${checking ? 'spinning' : ''}" id="qUpdCheckNow" title="${esc(tr('updates_check_now'))}" aria-label="${esc(tr('updates_check_now'))}" ${checking || cliBusy || au.busy ? 'disabled' : ''}>${UPD_ICO_REFRESH}</button>
        <button type="button" class="refresh-circle-btn" id="qUpdClose" title="${esc(tr('close'))}" aria-label="${esc(tr('close'))}">${UPD_ICO_CLOSE}</button>
      </div>
      ${rows.length ? `<div class="upd-list">${rows.join('')}</div>` : `<div class="upd-empty">${esc(tr(checking ? 'ota_msg_checking' : 'updates_all_latest'))}</div>`}
      ${cliUpdates.length >= 2 && !cliBusy ? `<button type="button" class="btn outline full" id="qUpdAllClis">${esc(tr('updates_all_clis', { n: cliUpdates.length }))}</button>` : ''}
    `;
    $('modalWrap').classList.add('open');
    quickUpdatesModalOpen = true;

    const post = (id, path, body = {}) => $(id)?.addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      await api(path, { method: 'POST', body: JSON.stringify(body) }).catch(() => {});
      quickUpdatesSig = '';
      pollOnce();
    });
    $('qUpdClose').onclick = () => closeModal();
    $('qUpdAppBtn')?.addEventListener('click', async () => {
      await installAppFromUi().catch(() => {});
      pollOnce();
    });
    post('qUpdForceInterrupt', '/ui/app_update/force_install');
    post('qUpdCancelWait', '/ui/app_update/reset');
    post('qUpdCancelCli', '/ui/cli/cancel_job');
    post('qUpdAllClis', '/ui/cli/update', { all: true });
    $('qUpdCheckNow').addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      ev.currentTarget.classList.add('spinning');
      await Promise.all(['/ui/app_update/check', '/ui/cli/check_updates']
        .map((path) => api(path, { method: 'POST', body: '{}' }).catch(() => {})));
      quickUpdatesSig = '';
      pollOnce();
    });
    $('modalBox').querySelectorAll('[data-qupd-cli]').forEach((b) => {
      b.onclick = async () => {
        b.disabled = true;
        await api('/ui/cli/update', { method: 'POST', body: JSON.stringify({ cli: b.dataset.qupdCli }) }).catch(() => {});
        quickUpdatesSig = '';
        pollOnce();
      };
    });
  }
