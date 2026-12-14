  /* Programs, Event Triggers & HTML Apps Tab */
  async function loadPrograms(force = false) {
    const rp = (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) ? activeRemotePeer : null;
    const wrap = $('programsContent');
    if (rp && rp.scope !== 'full') {
      const sig = `denied:${rp.id}:${rp.scope}:${currentLang()}`;
      if (!force && sig === lastProgramsSig) return;
      lastProgramsSig = sig;
      wrap.innerHTML = `
        <div class="card">
          <div class="card-title">${esc(tr('drawer_nav_programs'))} — ${esc(rp.name)}</div>
          <p class="muted" style="margin-top:6px">${esc(tr('remote_settings_need_full', { name: rp.name }))}</p>
        </div>
      `;
      return;
    }
    const base = typeof peerApiPrefix === 'function' ? peerApiPrefix() : '';
    const [data, trgData, appData] = await Promise.all([
      api(`${base}/programs`).catch(() => ({ programs: [] })),
      api(`${base}/ui/triggers`).catch(() => ({ triggers: [] })),
      api(`${base}/ui/apps`).catch(() => ({ apps: [] })),
    ]);
    if ((typeof peerApiPrefix === 'function' ? peerApiPrefix() : '') !== base) return;
    const progs = data.programs || [];
    const triggers = trgData.triggers || [];
    const apps = appData.apps || [];
    const sig = JSON.stringify({ base, progs, triggers, apps, lang: currentLang() });
    if (!force && sig === lastProgramsSig) return;
    lastProgramsSig = sig;
    wrap.innerHTML = `
      <div class="card-header">
        <div>
          <div class="section-label">${esc(tr('prog_header'))}</div>
          <div class="card-title">${esc(tr('prog_title'))}</div>
        </div>
        <button class="btn primary" style="padding:7px 12px;font-size:12px" id="btnAddProg">${esc(tr('add_btn'))}</button>
      </div>
      ${progs.map((p) => `
        <div class="card">
          <div class="card-header">
            <div>
              <div class="card-title">${esc(p.name)}</div>
              <div class="muted">${p.trigger === 'periodic' ? esc(tr('prog_periodic', { sec: p.interval_sec })) : esc(tr('prog_manual'))}${p.last_run_at ? esc(tr('prog_last', { at: p.last_run_at })) : ''}</div>
            </div>
            <span class="pill ${p.is_running ? 'info' : (p.enabled ? 'ok' : 'warn')}">${p.is_running ? esc(tr('running')) : (p.trigger === 'periodic' ? (p.enabled ? 'ON' : 'OFF') : esc(tr('idle')))}</span>
          </div>
          <div class="muted">${esc(p.prompt)}</div>
          ${p.last_output ? `<div class="terminal">${esc(p.last_output)}</div>` : ''}
          <div class="btn-row">
            ${p.is_running
              ? `<button class="btn amber grow" data-pstop="${esc(p.id)}">${esc(tr('stop'))}</button>`
              : `<button class="btn emerald grow" data-prun="${esc(p.id)}">${esc(tr('run_now'))}</button>`}
            ${p.trigger === 'periodic' ? `<button class="btn outline" data-ptog="${esc(p.id)}" data-pen="${!p.enabled}">${p.enabled ? esc(tr('auto_off')) : esc(tr('auto_on'))}</button>` : ''}
            <button class="icon-btn" style="color:var(--red)" data-name="${esc(p.name)}" data-pdel="${esc(p.id)}" title="${esc(tr('delete'))}"><svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" style="pointer-events:none"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/><path d="M10 11v6"/><path d="M14 11v6"/><path d="M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2"/></svg></button>
          </div>
        </div>
      `).join('') || `<p class="muted" style="font-size:12.5px">${esc(tr('prog_none'))}</p>`}

      <div class="card-header" style="margin-top:16px">
        <div>
          <div class="section-label">${esc(tr('event_header'))}</div>
          <div class="card-title">⚡ Event Triggers (${triggers.length})</div>
        </div>
        <button class="btn cyan" style="padding:7px 12px;font-size:12px" id="btnAddTrigger">${esc(tr('add_btn'))}</button>
      </div>
      ${triggers.map((t) => `
        <div class="card">
          <div class="card-header">
            <div>
              <div class="card-title">${esc(t.name)}</div>
              <div class="muted" style="font-family:var(--font-mono);font-size:11.5px">${esc(t.event)} → ${esc(t.action_type)} · ${esc(tr('event_count', { n: t.fire_count || 0 }))}</div>
            </div>
            <span class="pill ${t.enabled ? 'ok' : 'warn'}">${t.enabled ? 'ON' : 'OFF'}</span>
          </div>
          ${t.action_payload ? `<div class="muted" style="font-size:12px">${esc(t.action_payload)}</div>` : ''}
          <div class="btn-row">
            <button class="btn outline grow" data-ttog="${esc(t.id)}" data-ten="${!t.enabled}">${esc(tr(t.enabled ? 'event_off' : 'event_on'))}</button>
            <button class="icon-btn" style="color:var(--red)" data-name="${esc(t.name)}" data-tdel="${esc(t.id)}" title="${esc(tr('delete'))}"><svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" style="pointer-events:none"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/><path d="M10 11v6"/><path d="M14 11v6"/><path d="M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2"/></svg></button>
          </div>
        </div>
      `).join('') || `<p class="muted" style="font-size:12.5px">${esc(tr('event_empty'))}</p>`}

      <div class="card-header" style="margin-top:16px">
        <div>
          <div class="section-label">${esc(tr('app_header'))}</div>
          <div class="card-title">🎨 Interactive HTML Apps (${apps.length})</div>
        </div>
      </div>
      ${apps.map((a) => `
        <div class="card">
          <div class="card-header">
            <div>
              <div class="card-title">${esc(a.title || a.id)}</div>
              <div class="muted" style="font-family:var(--font-mono);font-size:11px">/apps/${esc(a.id)} · ${Math.round((a.bytes || 0) / 102.4) / 10} KB</div>
            </div>
          </div>
          <div class="btn-row">
            <button class="btn cyan grow" data-ashow="${esc(a.id)}">▶ ${esc(tr('app_launch'))}</button>
            <button class="btn outline" data-asrc="${esc(a.id)}">&lt;/&gt; ${esc(tr('app_view_source'))}</button>
            <button class="icon-btn" style="color:var(--red)" data-name="${esc(a.title || a.id)}" data-adel="${esc(a.id)}" title="${esc(tr('delete'))}"><svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" style="pointer-events:none"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/><path d="M10 11v6"/><path d="M14 11v6"/><path d="M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2"/></svg></button>
          </div>
        </div>
      `).join('') || `<p class="muted" style="font-size:12.5px">${esc(tr('app_empty'))}</p>`}
    `;

    $('btnAddTrigger').onclick = () => {
      openModal(`
        <h3>${esc(tr('add_event'))}</h3>
        <input class="field" id="ntName" placeholder="${esc(tr('event_name'))}" />
        <select class="field" id="ntEvent">
          <option value="notification">notification</option>
          <option value="battery_low">battery_low</option>
          <option value="power_connected">power_connected</option>
          <option value="power_disconnected">power_disconnected</option>
          <option value="wifi_connected">wifi_connected</option>
          <option value="wifi_disconnected">wifi_disconnected</option>
          <option value="usb_attached">usb_attached</option>
          <option value="usb_detached">usb_detached</option>
        </select>
        <div class="btn-row">
          <select class="field" id="ntAction">
            <option value="prompt">${esc(tr('event_prompt'))}</option>
            <option value="notify">${esc(tr('event_notify'))}</option>
          </select>
          <input class="field" id="ntThresh" type="number" value="20" style="width:90px" title="${esc(tr('event_battery'))}" />
        </div>
        <textarea class="field" id="ntPayload" rows="3" placeholder="${esc(tr('event_body'))}"></textarea>
        <div class="btn-row">
          <button class="btn outline grow" onclick="window._closeModal()">${esc(tr('cancel'))}</button>
          <button class="btn cyan grow" id="ntSave">${esc(tr('save'))}</button>
        </div>
      `);
      $('ntSave').onclick = async () => {
        const name = $('ntName').value.trim() || 'Trigger';
        const payload = $('ntPayload').value.trim();
        await api(`${base}/ui/triggers`, {
          method: 'POST',
          body: JSON.stringify({
            name,
            event: $('ntEvent').value,
            action_type: $('ntAction').value,
            threshold_pct: Number($('ntThresh').value) || 20,
            action_payload: payload,
            enabled: true,
          }),
        });
        closeModal();
        loadPrograms(true);
      };
    };
    wrap.querySelectorAll('[data-ttog]').forEach((b) => b.onclick = async () => {
      await api(`${base}/ui/triggers/toggle`, { method: 'POST', body: JSON.stringify({ id: b.dataset.ttog, enabled: b.dataset.ten === 'true' }) });
      loadPrograms(true);
    });
    wrap.querySelectorAll('[data-tdel]').forEach((b) => b.onclick = async () => {
      if (!(await confirmDelete(b.dataset.name))) return;
      await api(`${base}/ui/triggers?id=${encodeURIComponent(b.dataset.tdel)}`, { method: 'DELETE' });
      loadPrograms(true);
    });
    wrap.querySelectorAll('[data-ashow]').forEach((b) => b.onclick = async () => {
      const appId = b.dataset.ashow;
      const appItem = apps.find((a) => a.id === appId);
      if (base && typeof launchRemotePeerHtmlApp === 'function') {
        if (typeof switchTab === 'function') switchTab('agent');
        await launchRemotePeerHtmlApp(appId, appItem?.title || appId, base);
      } else if (typeof launchHtmlApp === 'function') {
        if (!bridge() && typeof switchTab === 'function') switchTab('agent');
        await launchHtmlApp(appId);
      } else {
        await api(`${base}/ui/apps/show`, { method: 'POST', body: JSON.stringify({ id: appId, fullscreen: true }) });
      }
      pollOnce();
    });
    wrap.querySelectorAll('[data-asrc]').forEach((b) => b.onclick = () => {
      const appId = b.dataset.asrc;
      if (!appId) return;
      if (typeof switchTab === 'function') switchTab('agent');
      if (typeof openSharedSource === 'function') openSharedSource(`${base}/apps/${encodeURIComponent(appId)}`, `${appId}.html`);
    });
    wrap.querySelectorAll('[data-adel]').forEach((b) => b.onclick = async () => {
      if (!(await confirmDelete(b.dataset.name))) return;
      await api(`${base}/ui/apps?id=${encodeURIComponent(b.dataset.adel)}`, { method: 'DELETE' });
      loadPrograms(true);
    });

    $('btnAddProg').onclick = () => {
      openModal(`
        <h3>${esc(tr('prog_create_h3'))}</h3>
        <input class="field" id="npName" placeholder="${esc(tr('prog_name_ph'))}" />
        <textarea class="field" id="npPrompt" rows="4" placeholder="${esc(tr('prog_prompt_ph'))}"></textarea>
        <div class="btn-row">
          <select class="field" id="npTrig">
            <option value="manual">${esc(tr('prog_opt_manual'))}</option>
            <option value="periodic">${esc(tr('prog_opt_periodic'))}</option>
          </select>
          <input class="field" id="npInt" type="number" value="60" style="width:100px" placeholder="${esc(tr('sec_ph'))}" />
        </div>
        <div class="btn-row">
          <button class="btn outline grow" onclick="window._closeModal()">${esc(tr('cancel'))}</button>
          <button class="btn primary grow" id="npSave">${esc(tr('save'))}</button>
        </div>
      `);
      $('npSave').onclick = async () => {
        const name = $('npName').value.trim();
        const prompt = $('npPrompt').value.trim();
        if (!name || !prompt) return;
        await api(`${base}/programs`, {
          method: 'POST',
          body: JSON.stringify({
            name,
            prompt,
            trigger: $('npTrig').value,
            interval_sec: Number($('npInt').value) || 60,
            enabled: false,
          }),
        });
        closeModal();
        loadPrograms(true);
      };
    };
    wrap.querySelectorAll('[data-prun]').forEach((b) => b.onclick = async () => { await api(`${base}/programs/run`, { method: 'POST', body: JSON.stringify({ id: b.dataset.prun }) }); loadPrograms(true); });
    wrap.querySelectorAll('[data-pstop]').forEach((b) => b.onclick = async () => { if (!(await uiConfirm(tr('stop_confirm'), { danger: true, okText: tr('stop') }))) return; await api(`${base}/programs/stop`, { method: 'POST', body: JSON.stringify({ id: b.dataset.pstop }) }); loadPrograms(true); });
    wrap.querySelectorAll('[data-ptog]').forEach((b) => b.onclick = async () => { await api(`${base}/programs/toggle`, { method: 'POST', body: JSON.stringify({ id: b.dataset.ptog, enabled: b.dataset.pen === 'true' }) }); loadPrograms(true); });
    wrap.querySelectorAll('[data-pdel]').forEach((b) => b.onclick = async () => {
      if (!(await confirmDelete(b.dataset.name))) return;
      await api(`${base}/programs?id=${encodeURIComponent(b.dataset.pdel)}`, { method: 'DELETE' });
      loadPrograms(true);
    });
  }
