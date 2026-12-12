  /* Modal helpers */
  function openModal(html) {
    $('modalBox').innerHTML = html;
    $('modalWrap').classList.add('open');
  }
  function closeModal() {
    $('modalWrap').classList.remove('open');
  }
  $('modalWrap').addEventListener('click', (e) => {
    if (e.target === $('modalWrap')) closeModal();
  });

  function showLightbox(src) {
    $('lightboxImg').src = src;
    $('lightbox').classList.add('open');
  }
  $('lightbox').addEventListener('click', () => $('lightbox').classList.remove('open'));

  /* Tabs */
  function switchTab(tab) {
    activeTab = tab;
    document.querySelectorAll('.page').forEach((p) => p.classList.remove('active'));
    $('page-' + tab).classList.add('active');
    document.querySelectorAll('.nav-item').forEach((n) => n.classList.toggle('active', n.dataset.tab === tab));
    $('chatTopActions').style.display = tab === 'agent' ? 'flex' : 'none';
    if (tab === 'programs') loadPrograms(true);
    if (tab === 'usb') renderUsb();
    if (tab === 'settings') {
      api('/ui/termux/sync', { method: 'POST' }).catch(() => {});
      if (uiState) renderSettings(uiState, true);
    }
  }
  document.querySelectorAll('.nav-item').forEach((btn) => {
    btn.addEventListener('click', () => switchTab(btn.dataset.tab));
  });

  function confirmDelete(name) {
    return confirm(tr('remove_item', { name }));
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
