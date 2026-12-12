  /* Drawer (Sessions + Rename + Full-Text Search) */
  let sessionSearchTimer = null;
  let drawerRequest = 0;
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
      $('drawerOverlay').classList.remove('open');
      lastEntriesSig = null;
      await pollOnce();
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
    let previous = '';
    list.innerHTML = data.sessions.map((session, i) => {
      const group = sessionGroup(session.updated_at_ms);
      const heading = group === previous ? '' : `<div class="section-label">${esc(tr(group))}</div>`;
      previous = group;
      const cli = CLIS.find(c => c.id === session.cli);
      const model = session.model || tr('default_model');
      return `${heading}<div class="sess-item ${session.active ? 'active' : ''}">
        <button class="sess-main" data-session="${i}">
          ${cli ? `<img width="24" height="24" src="${cli.icon}" alt="">` : ''}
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
  async function openDrawer() {
    $('drawerOverlay').classList.add('open');
    if ($('sessionSearchInput')) $('sessionSearchInput').value = '';
    renderDrawerSessions('');
  }
  if ($('sessionSearchInput')) {
    $('sessionSearchInput').addEventListener('input', (e) => {
      clearTimeout(sessionSearchTimer);
      sessionSearchTimer = setTimeout(() => renderDrawerSessions(e.target.value), 250);
    });
  }
  $('btnDrawer').addEventListener('click', openDrawer);
  $('drawerOverlay').addEventListener('click', (e) => {
    if (e.target === $('drawerOverlay')) $('drawerOverlay').classList.remove('open');
  });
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
