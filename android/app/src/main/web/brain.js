  /* Device System Prompt & Persistent Long-Term Memory (Local & Remote Full Peers) */
  var lastBrainSig = '';
  let brainFetchInFlight = false;

  async function loadBrain(force = false) {
    const wrap = $('brainContent');
    if (!wrap) return;
    const rp = (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) ? activeRemotePeer : null;
    if (rp && rp.scope !== 'full') {
      const sig = `denied:${rp.id}:${rp.scope}:${currentLang()}`;
      if (!force && sig === lastBrainSig) return;
      lastBrainSig = sig;
      wrap.innerHTML = `
        <div class="card">
          <div class="card-title">${esc(tr('drawer_nav_brain'))} — ${esc(rp.name)}</div>
          <p class="muted" style="margin-top:6px">${esc(tr('remote_settings_need_full', { name: rp.name }))}</p>
        </div>
      `;
      return;
    }
    if (brainFetchInFlight && !force) return;
    brainFetchInFlight = true;
    const base = typeof peerApiPrefix === 'function' ? peerApiPrefix() : '';
    try {
      const data = await api(`${base}/ui/brain`);
      if ((typeof peerApiPrefix === 'function' ? peerApiPrefix() : '') !== base) return;
      if (!data || !data.ok) throw new Error(data?.error || 'unreachable');
      const sig = JSON.stringify({ base, data, lang: currentLang() });
      if (!force && sig === lastBrainSig) return;
      if (!force && document.activeElement && document.activeElement.id === 'brainPromptInput') return;
      lastBrainSig = sig;
      renderBrain(wrap, base, data);
    } catch (e) {
      if ((typeof peerApiPrefix === 'function' ? peerApiPrefix() : '') !== base) return;
      const errSig = `err:${base}:${e?.message || ''}:${currentLang()}`;
      if (force || errSig !== lastBrainSig) {
        lastBrainSig = errSig;
        wrap.innerHTML = `
          <div class="card">
            <div class="card-title">${esc(tr('drawer_nav_brain'))}</div>
            <p class="muted" style="color:var(--amber);margin-top:6px">${esc(e?.message || tr('request_failed'))}</p>
          </div>
        `;
      }
    } finally {
      brainFetchInFlight = false;
    }
  }

  function renderBrain(wrap, base, data) {
    const promptVal = data.system_prompt || '';
    const memories = Array.isArray(data.memories) ? data.memories : [];
    const devLabel = data.device_name || (activeRemotePeer?.name || 'me.things');
    const editSvg = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" style="pointer-events:none"><path d="M12 20h9"/><path d="M16.5 3.5a2.121 2.121 0 1 1 3 3L7 19l-4 1 1-4L16.5 3.5z"/></svg>`;
    const trashSvg = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" style="pointer-events:none"><polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/><path d="M10 11v6"/><path d="M14 11v6"/><path d="M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2"/></svg>`;

    wrap.innerHTML = `
      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">DEVICE PERSONA &amp; ROLE</div>
            <div class="card-title">${esc(tr('brain_prompt_title'))}</div>
          </div>
          <span class="pill info">${esc(devLabel)}</span>
        </div>
        <p class="muted" style="margin:0 0 8px 0;font-size:12px;line-height:1.5">${esc(tr('brain_prompt_desc'))}</p>
        <textarea class="field" id="brainPromptInput" rows="5" maxlength="8000" placeholder="${esc(tr('brain_prompt_ph'))}" style="font-size:12.5px;line-height:1.5;margin-bottom:8px">${esc(promptVal)}</textarea>
        <div style="display:flex;align-items:center;justify-content:space-between;gap:8px">
          <span class="muted" id="brainPromptStatus" style="font-size:11.5px">${promptVal.length} / 8000</span>
          <button type="button" class="btn primary" id="btnBrainPromptSave" style="padding:7px 14px;font-size:12px">${esc(tr('save'))}</button>
        </div>
      </div>

      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">PERSISTENT MEMORY</div>
            <div class="card-title">${esc(tr('brain_mem_title', { n: memories.length }))}</div>
          </div>
          <div style="display:inline-flex;gap:6px">
            ${memories.length ? `<button type="button" class="btn outline" id="btnBrainMemClear" style="padding:5px 9px;font-size:11.5px;color:var(--red)">${esc(tr('clear'))}</button>` : ''}
            <button type="button" class="btn primary" id="btnBrainMemAdd" style="padding:5px 11px;font-size:11.5px">${esc(tr('add_btn'))}</button>
          </div>
        </div>
        <p class="muted" style="margin:0 0 10px 0;font-size:12px;line-height:1.45">${esc(tr('brain_mem_desc'))}</p>
        ${memories.length ? `
          <div class="brain-mem-list">
            ${memories.map((m, idx) => `
              <div class="brain-mem-item">
                <div class="brain-mem-body">
                  <div class="brain-mem-key">${esc(m.key)}</div>
                  <div class="brain-mem-val">${esc(m.value)}</div>
                </div>
                <div class="brain-mem-actions">
                  <button type="button" class="mono-act-btn" data-mem-edit="${idx}" title="${esc(tr('brain_mem_edit'))}" aria-label="${esc(tr('brain_mem_edit'))}">${editSvg}</button>
                  <button type="button" class="mono-act-btn danger" data-mem-del="${esc(m.key)}" title="${esc(tr('delete'))}" aria-label="${esc(tr('delete'))}">${trashSvg}</button>
                </div>
              </div>
            `).join('')}
          </div>
        ` : `<p class="muted" style="font-size:12px;margin:4px 0 0 0">${esc(tr('brain_mem_empty'))}</p>`}
      </div>
    `;

    const promptInput = $('brainPromptInput');
    const promptStatus = $('brainPromptStatus');
    promptInput?.addEventListener('input', () => {
      if (promptStatus) promptStatus.textContent = `${promptInput.value.length} / 8000`;
    });
    $('btnBrainPromptSave')?.addEventListener('click', async (ev) => {
      const btn = ev.currentTarget;
      btn.disabled = true;
      try {
        const res = await api(`${base}/ui/brain/prompt`, {
          method: 'POST',
          body: JSON.stringify({ system_prompt: promptInput?.value || '' }),
        });
        if (promptStatus) promptStatus.textContent = res?.ok ? tr('file_saved') : tr('request_failed');
        lastBrainSig = '';
        setTimeout(() => loadBrain(false), 400);
      } catch (_) {
        if (promptStatus) promptStatus.textContent = tr('request_failed');
      } finally {
        btn.disabled = false;
      }
    });

    const openMemoryModal = (initKey = '', initVal = '') => {
      openModal(`
        <h3>${esc(initKey ? tr('brain_mem_edit') : tr('brain_mem_add_h3'))}</h3>
        <label style="font-size:11.5px;color:var(--ink-secondary)">${esc(tr('brain_mem_key_lbl'))}
          <input class="field" id="bmKey" value="${esc(initKey)}" placeholder="e.g. role, location, owner_pref" style="font-family:var(--font-mono);margin-top:4px" ${initKey ? 'readonly' : ''} />
        </label>
        <label style="font-size:11.5px;color:var(--ink-secondary)">${esc(tr('brain_mem_val_lbl'))}
          <textarea class="field" id="bmVal" rows="4" placeholder="${esc(tr('brain_mem_val_ph'))}" style="margin-top:4px">${esc(initVal)}</textarea>
        </label>
        <div class="btn-row">
          <button type="button" class="btn outline grow" onclick="window._closeModal()">${esc(tr('cancel'))}</button>
          <button type="button" class="btn primary grow" id="bmSave">${esc(tr('save'))}</button>
        </div>
      `);
      $('bmSave').onclick = async () => {
        const key = ($('bmKey')?.value || '').trim();
        const value = ($('bmVal')?.value || '').trim();
        if (!key) return;
        await api(`${base}/ui/brain/memory`, {
          method: 'POST',
          body: JSON.stringify({ key, value }),
        });
        closeModal();
        loadBrain(true);
      };
    };

    $('btnBrainMemAdd')?.addEventListener('click', () => openMemoryModal('', ''));
    $('btnBrainMemClear')?.addEventListener('click', async () => {
      if (!(await uiConfirm(tr('brain_mem_clear_confirm'), { danger: true, okText: tr('clear') }))) return;
      await api(`${base}/ui/brain/memory/clear`, { method: 'POST', body: '{}' });
      loadBrain(true);
    });
    wrap.querySelectorAll('[data-mem-edit]').forEach((b) => {
      b.onclick = () => {
        const m = memories[Number(b.dataset.memEdit)];
        if (m) openMemoryModal(m.key, m.value);
      };
    });
    wrap.querySelectorAll('[data-mem-del]').forEach((b) => {
      b.onclick = async () => {
        const key = b.dataset.memDel;
        if (!key || !(await confirmDelete(key))) return;
        await api(`${base}/ui/brain/memory?key=${encodeURIComponent(key)}`, { method: 'DELETE' });
        loadBrain(true);
      };
    });
  }
