  const CLIS = [
    { id: 'agy', name: 'Antigravity CLI', short: 'Antigravity', icon: '/icons/agy.png' },
    { id: 'claude', name: 'Claude Code', short: 'Claude', icon: '/icons/claude.png' },
    { id: 'codex', name: 'OpenAI Codex', short: 'Codex', icon: '/icons/codex.png' },
  ];

  let activeTab = 'agent';
  let uiState = null;
  let lastEntriesSig = null;
  let lastSettingsSig = '';
  let lastProgramsSig = '';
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

  async function api(path, opts = {}) {
    const res = await fetch(path, {
      headers: { 'Content-Type': 'application/json' },
      ...opts,
    });
    return res.json();
  }
