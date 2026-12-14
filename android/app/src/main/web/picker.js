  /* Agent & Model Picker Modal (Unified for Local & Remote me.me Peers) */
  let observeModels = null;
  function openAgentPicker() {
    const rp = (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) ? activeRemotePeer : null;
    const isRemote = !!rp;
    if (!isRemote && !uiState) return;
    if (isRemote && !remotePeerState) return;
    observeModels = null;
    const apiBase = isRemote ? `/peer/${encodeURIComponent(rp.id)}` : '';
    const sid = isRemote
      ? (remotePeerState?.active_session_id || rp.sessionId || '')
      : uiState.status.active_session_id;
    const srcTermux = isRemote
      ? {
          selected_cli: remotePeerState.selected_cli || 'agy',
          selected_models: remotePeerState.selected_models
            ? { ...remotePeerState.selected_models }
            : (remotePeerState.selected_cli ? { [remotePeerState.selected_cli]: remotePeerState.selected_model || '' } : {}),
          authenticated_clis: Array.isArray(remotePeerState.authenticated_clis)
            ? remotePeerState.authenticated_clis
            : (remotePeerState.selected_cli ? [remotePeerState.selected_cli] : []),
          available_agy_models: remotePeerState.available_agy_models || [],
          available_codex_models: remotePeerState.available_codex_models || [],
          model_refresh: remotePeerState.model_refresh || {},
        }
      : { ...uiState.termux, selected_models: { ...uiState.termux.selected_models } };
    const t = srcTermux;
    let saving = false;
    let notice = '';
    function current(button) {
      if (!button.isConnected || !$('modalWrap').classList.contains('open')) return false;
      if (isRemote) {
        return activeRemotePeer?.id === rp.id &&
          (!sid || !remotePeerState?.active_session_id || remotePeerState.active_session_id === sid);
      }
      return !(typeof activeRemotePeer !== 'undefined' && activeRemotePeer) &&
        uiState?.status?.active_session_id === sid;
    }
    async function refresh(button) {
      const cli = selCli;
      const status = $('modelStatus');
      button.disabled = true;
      status.textContent = tr('refreshing');
      const fail = () => {
        if (!current(button)) return;
        button.disabled = false;
        status.textContent = tr('refresh_failed');
      };
      try {
        const reply = await checkedApi(`${apiBase}/ui/cli/refresh_models`, { cli });
        const id = reply.requests[cli];
        if (!current(button)) return;
        if (!id) return fail();
        const deadline = Date.now() + 30000;
        observeModels = state => {
          if (!current(button)) { observeModels = null; return; }
          const result = state?.model_refresh?.[cli];
          if (result === id + ':ok') {
            observeModels = null;
            const input = $('customModelInput');
            const value = input.value;
            const editing = document.activeElement === input;
            t[`available_${cli}_models`] = state[`available_${cli}_models`];
            notice = tr('refreshed');
            renderPicker();
            $('customModelInput').value = value;
            if (editing) $('customModelInput').focus();
          } else if (result === id + ':error' || Date.now() >= deadline) {
            observeModels = null;
            fail();
          }
        };
        const observer = observeModels;
        setTimeout(() => {
          if (observeModels === observer) { observeModels = null; fail(); }
        }, 30000);
      } catch (_) { fail(); }
    }
    const authed = new Set(t.authenticated_clis || []);
    let selCli = t.selected_cli || 'agy';
    const renderPicker = () => {
      const curModel = (t.selected_models && t.selected_models[selCli]) || '';
      const models = selCli === 'agy'
        ? [{ id: '', label: tr('default_cli_model') }, ...((t.available_agy_models && t.available_agy_models.length) ? t.available_agy_models : [
            { id: 'gemini-4-neon-high', label: 'Gemini 4 Neon (High)' },
            { id: 'gemini-4-neon-medium', label: 'Gemini 4 Neon (Medium)' },
            { id: 'gemini-4-carbon-medium', label: 'Gemini 4 Carbon (Medium)' },
            { id: 'claude-opus-5-5-medium', label: 'Claude Opus 5.5 (Medium)' },
            { id: 'claude-sonnet-5-5-medium', label: 'Claude Sonnet 5.5 (Medium)' },
          ])]
        : selCli === 'claude'
        ? [
            { id: '', label: tr('default_cli_model') },
            { id: 'opus', label: tr('claude_opus') },
            { id: 'sonnet', label: tr('claude_sonnet') },
            { id: 'haiku', label: tr('claude_haiku') },
          ]
        : [
            { id: '', label: tr('default_cli_model') },
            ...((t.available_codex_models && t.available_codex_models.length) ? t.available_codex_models : [
              { id: 'gpt-5.4', label: 'GPT-5.4' },
              { id: 'gpt-5.3-codex', label: 'GPT-5.3 Codex' },
              { id: 'gpt-5-mini', label: tr('gpt5_mini') },
            ]),
          ];

      const cliLabel = CLIS.find(x => x.id === selCli)?.name || selCli;
      const modalTitle = isRemote ? `${tr('agent_model_h3')} (${rp.name})` : tr('agent_model_h3');
      openModal(`
        <h3>${esc(modalTitle)}</h3>
        <div class="section-label">${esc(tr('agent_label'))}</div>
        ${CLIS.map((c) => {
          const ok = authed.has(c.id);
          const m = (t.selected_models && t.selected_models[c.id]) || tr('default_model');
          return `
            <div class="picker-item ${selCli === c.id ? 'selected' : ''} ${ok ? '' : 'disabled'}" data-pick-cli="${c.id}">
              <img class="cli-icon" style="width:24px;height:24px" src="${c.icon}" />
              <div class="cli-info">
                <div class="cli-name">${c.name}</div>
                <div class="cli-sub">${ok ? esc(m) : esc(tr('not_signed_in_settings'))}</div>
              </div>
              ${selCli === c.id ? '<span style="color:var(--cyan)">✓</span>' : ''}
            </div>
          `;
        }).join('')}
        <div class="section-label" style="margin-top:4px;display:flex;align-items:center;justify-content:space-between">
          <span>${esc(tr('model_label', { cli: cliLabel }))}</span>
          ${(selCli === 'codex' || selCli === 'agy') ? `<button class="btn outline" id="btnRefreshModels" style="padding:2px 8px;font-size:11px;font-weight:600">↻ ${currentLang() === 'ja' ? '最新取得' : 'Refresh'}</button>` : ''}
        </div>
        <div class="picker-model-list">
          ${models.map((m) => `
            <div class="picker-item ${curModel === m.id ? 'selected' : ''}" data-pick-model="${esc(m.id)}">
              <div class="cli-info">
                <div class="cli-name" style="font-size:13px">${esc(m.label)}</div>
                ${m.id && m.id !== m.label ? `<div class="cli-ver">${esc(m.id)}</div>` : ''}
              </div>
              ${curModel === m.id ? '<span style="color:var(--cyan)">✓</span>' : ''}
            </div>
          `).join('')}
        </div>
        <div class="muted" role="status" id="modelStatus" style="font-size:11.5px;min-height:0">${esc(notice)}</div>
        <div style="display:flex;gap:6px;align-items:center">
          <input class="field" style="flex:1;min-width:0" id="customModelInput" value="${esc(curModel)}" placeholder="${esc(tr('custom_model_ph'))}" />
          <button class="btn primary" style="flex-shrink:0;padding:8px 14px" id="btnSaveModel">${esc(tr('save'))}</button>
        </div>
        <div class="btn-row">
          <button class="btn outline full" id="btnClosePicker">${esc(tr('close'))}</button>
        </div>
      `);

      const input = $('customModelInput');
      const save = async (cli, model, close = false) => {
        if (saving || !current(input)) return;
        saving = true;
        observeModels = null;
        try {
          await checkedApi(`${apiBase}/ui/cli/select`, { cli, model, session_id: sid });
          if (!current(input)) return;
          selCli = cli;
          if (model !== undefined) t.selected_models[cli] = model;
          if (isRemote && remotePeerState) {
            remotePeerState.selected_cli = cli;
            if (model !== undefined) {
              remotePeerState.selected_model = model;
              remotePeerState.selected_models = { ...(remotePeerState.selected_models || {}), [cli]: model };
            }
          }
          notice = model === undefined ? '' : tr('saved_model');
          if (close) {
            closeModal();
            $('chatNotice').textContent = notice;
          } else {
            renderPicker();
            if (model === undefined) loadMissing();
          }
          pollOnce();
        } catch (err) {
          if (current(input)) {
            $('modelStatus').textContent = failureText(err);
            if ($('btnRefreshModels')) $('btnRefreshModels').disabled = false;
          }
        } finally { saving = false; }
      };
      $('modalBox').querySelectorAll('[data-pick-cli]').forEach(el => {
        el.onclick = () => save(el.dataset.pickCli);
      });
      const button = $('btnRefreshModels');
      if (button) button.onclick = () => refresh(button);
      $('modalBox').querySelectorAll('[data-pick-model]').forEach(el => {
        el.onclick = () => save(selCli, el.dataset.pickModel);
      });
      $('btnSaveModel').onclick = () => save(selCli, input.value.trim());
      $('btnClosePicker').onclick = () => {
        if (input.value.trim() === curModel) closeModal();
        else save(selCli, input.value.trim(), true);
      };
    };
    function loadMissing() {
      const button = $('btnRefreshModels');
      if (button && !t[`available_${selCli}_models`]?.length) refresh(button);
    }
    renderPicker();
    loadMissing();
  }
  $('btnAgentPicker').addEventListener('click', openAgentPicker);
