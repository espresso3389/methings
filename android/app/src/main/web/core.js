  const CLIS = [
    { id: 'agy', name: 'Antigravity CLI', short: 'Antigravity', icon: '/icons/agy.png' },
    { id: 'claude', name: 'Claude Code', short: 'Claude', icon: '/icons/claude.png' },
    { id: 'codex', name: 'OpenAI Codex', short: 'Codex', icon: '/icons/codex.png' },
  ];

  let activeTab = 'agent';
  let uiState = null;
  let lastEntriesSig = null;
  let lastSettingsSig = '';
  let pendingAttachment = null;
  let slamExpanded = true;
  let lastSlamMapFetch = 0;
  let runStartedAt = 0;

  const $ = (id) => document.getElementById(id);
  const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
  const bridge = () => window.MethingsBridge || null;

  function prefStorage() {
    try {
      if (window.parent && window.parent !== window && window.parent.localStorage) {
        return window.parent.localStorage;
      }
    } catch (_) {}
    try { return window.localStorage; } catch (_) { return null; }
  }
  function loadLocalUiPrefs() {
    const def = { theme: 'dark', lang: 'auto', accent: 'cyan', font_scale: 1.0, custom_css: '' };
    try {
      const st = prefStorage();
      const raw = st ? st.getItem('methings_ui_prefs_v1') : null;
      const parsed = raw ? JSON.parse(raw) : {};
      const savedLang = st ? st.getItem('methings_lang') : null;
      return {
        theme: parsed.theme || def.theme,
        lang: parsed.lang || savedLang || def.lang,
        accent: parsed.accent || def.accent,
        font_scale: Number(parsed.font_scale || def.font_scale),
        custom_css: parsed.custom_css || '',
      };
    } catch (_) {
      return def;
    }
  }
  function saveLocalUiPrefs(p) {
    try {
      const st = prefStorage();
      if (!st) return;
      st.setItem('methings_ui_prefs_v1', JSON.stringify({
        theme: p.theme || 'dark',
        lang: p.lang || 'auto',
        accent: p.accent || 'cyan',
        font_scale: Number(p.font_scale || 1.0),
      }));
      if (p.lang) st.setItem('methings_lang', p.lang);
    } catch (_) {}
  }

  const UI_SVG_PATHS = {
    layers: '<polygon points="12 2 2 7 12 12 22 7 12 2"/><polyline points="2 17 12 22 22 17"/><polyline points="2 12 12 17 22 12"/>',
    monitor: '<rect x="2" y="3" width="20" height="14" rx="2"/><line x1="8" y1="21" x2="16" y2="21"/><line x1="12" y1="17" x2="12" y2="21"/>',
    folder: '<path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z"/>',
    file: '<path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/>',
    terminal: '<polyline points="4 17 10 11 4 5"/><line x1="12" y1="19" x2="20" y2="19"/>',
    bolt: '<polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2"/>',
    play: '<polygon points="6 4 20 12 6 20 6 4"/>',
    pause: '<rect x="6" y="4" width="4" height="16"/><rect x="14" y="4" width="4" height="16"/>',
    code: '<polyline points="16 18 22 12 16 6"/><polyline points="8 6 2 12 8 18"/>',
    link: '<path d="M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71"/><path d="M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71"/>',
    send: '<line x1="22" y1="2" x2="11" y2="13"/><polygon points="22 2 15 22 11 13 2 9 22 2"/>',
    download: '<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/>',
    trash: '<polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/><path d="M10 11v6"/><path d="M14 11v6"/><path d="M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2"/>',
    eye: '<path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z"/><circle cx="12" cy="12" r="3"/>',
    bot: '<rect x="3" y="11" width="18" height="10" rx="2"/><circle cx="12" cy="5" r="2"/><path d="M12 7v4"/><line x1="8" y1="16" x2="8.01" y2="16"/><line x1="16" y1="16" x2="16.01" y2="16"/>',
    refresh: '<path d="M21 12a9 9 0 0 0-9-9 9.75 9.75 0 0 0-6.74 2.74L3 8"/><path d="M3 3v5h5"/><path d="M3 12a9 9 0 0 0 9 9 9.75 9.75 0 0 0 6.74-2.74L21 16"/><path d="M16 16h5v5"/>',
  };
  function uiIco(name, size = 14, cls = '') {
    const body = UI_SVG_PATHS[name] || UI_SVG_PATHS.file;
    return `<svg class="ui-ico ${cls}" width="${size}" height="${size}" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${body}</svg>`;
  }

  async function api(path, opts = {}) {
    const res = await fetch(path, {
      headers: { 'Content-Type': 'application/json' },
      ...opts,
    });
    return res.json();
  }
