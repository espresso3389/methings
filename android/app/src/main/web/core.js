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
    fileText: '<path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/><line x1="16" y1="13" x2="8" y2="13"/><line x1="16" y1="17" x2="8" y2="17"/>',
    archive: '<path d="M21 8a2 2 0 0 0-1-1.73l-7-4a2 2 0 0 0-2 0l-7 4A2 2 0 0 0 3 8v8a2 2 0 0 0 1 1.73l7 4a2 2 0 0 0 2 0l7-4A2 2 0 0 0 21 16Z"/><path d="m3.3 7 8.7 5 8.7-5"/><path d="M12 22V12"/>',
    archiveZip: '<path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/><path d="M10 11h1m-1 3h1m-1 3h1m1-7h1m-1 3h1m-1 3h1"/>',
    apk: '<rect x="5" y="9" width="14" height="10" rx="2"/><path d="M8 9V7a4 4 0 0 1 8 0v2"/><line x1="9" y1="4" x2="10.5" y2="6"/><line x1="15" y1="4" x2="13.5" y2="6"/>',
    image: '<rect x="3" y="3" width="18" height="18" rx="2" ry="2"/><circle cx="8.5" cy="8.5" r="1.5"/><polyline points="21 15 16 10 5 21"/>',
    music: '<path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/>',
    video: '<rect x="2" y="4" width="20" height="16" rx="2"/><polygon points="10 9 15 12 10 15 10 9"/>',
    terminal: '<polyline points="4 17 10 11 4 5"/><line x1="12" y1="19" x2="20" y2="19"/>',
    bolt: '<polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2"/>',
    play: '<polygon points="6 4 20 12 6 20 6 4"/>',
    pause: '<rect x="6" y="4" width="4" height="16"/><rect x="14" y="4" width="4" height="16"/>',
    code: '<polyline points="16 18 22 12 16 6"/><polyline points="8 6 2 12 8 18"/>',
    link: '<path d="M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71"/><path d="M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71"/>',
    send: '<line x1="22" y1="2" x2="11" y2="13"/><polygon points="22 2 15 22 11 13 2 9 22 2"/>',
    share: '<path d="M4 12v8a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-8"/><polyline points="16 6 12 2 8 6"/><line x1="12" y1="2" x2="12" y2="15"/>',
    download: '<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/>',
    upload: '<path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="17 8 12 3 7 8"/><line x1="12" y1="3" x2="12" y2="15"/>',
    trash: '<polyline points="3 6 5 6 21 6"/><path d="M19 6l-1 14a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2L5 6"/><path d="M10 11v6"/><path d="M14 11v6"/><path d="M9 6V4a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v2"/>',
    eye: '<path d="M1 12s4-8 11-8 11 8 11 8-4 8-11 8-11-8-11-8z"/><circle cx="12" cy="12" r="3"/>',
    maximize: '<polyline points="15 3 21 3 21 9"/><polyline points="9 21 3 21 3 15"/><line x1="21" y1="3" x2="14" y2="10"/><line x1="3" y1="21" x2="10" y2="14"/>',
    more: '<circle cx="12" cy="12" r="1.2"/><circle cx="19" cy="12" r="1.2"/><circle cx="5" cy="12" r="1.2"/>',
    chevronDown: '<polyline points="6 9 12 15 18 9"/>',
    bot: '<rect x="3" y="11" width="18" height="10" rx="2"/><circle cx="12" cy="5" r="2"/><path d="M12 7v4"/><line x1="8" y1="16" x2="8.01" y2="16"/><line x1="16" y1="16" x2="16.01" y2="16"/>',
    refresh: '<path d="M21 12a9 9 0 0 0-9-9 9.75 9.75 0 0 0-6.74 2.74L3 8"/><path d="M3 3v5h5"/><path d="M3 12a9 9 0 0 0 9 9 9.75 9.75 0 0 0 6.74-2.74L21 16"/><path d="M16 16h5v5"/>',
  };
  function uiIco(name, size = 14, cls = '') {
    const body = UI_SVG_PATHS[name] || UI_SVG_PATHS.file;
    return `<svg class="ui-ico ${cls}" width="${size}" height="${size}" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${body}</svg>`;
  }

  function getFileFormatInfo(filename, mime = '', kindHint = '') {
    const fn = String(filename || '').trim();
    const lower = fn.toLowerCase();
    const m = String(mime || '').toLowerCase();
    const compounds = [
      { suf: '.mtapp.zip', icon: 'layers', shortExt: 'APP', fullExt: '.mtapp.zip' },
      { suf: '.trigger.json', icon: 'bolt', shortExt: 'JSON', fullExt: '.trigger.json' },
      { suf: '.tar.gz', icon: 'archiveZip', shortExt: 'TGZ', fullExt: '.tar.gz' },
      { suf: '.tar.bz2', icon: 'archiveZip', shortExt: 'TBZ', fullExt: '.tar.bz2' },
      { suf: '.tar.xz', icon: 'archiveZip', shortExt: 'TXZ', fullExt: '.tar.xz' },
      { suf: '.tar.zst', icon: 'archiveZip', shortExt: 'TZST', fullExt: '.tar.zst' },
    ];
    for (const c of compounds) {
      if (lower.endsWith(c.suf)) return c;
    }
    const dot = lower.lastIndexOf('.');
    const rawExt = (dot > 0 && dot < lower.length - 1) ? lower.slice(dot + 1) : '';
    const cleanExt = rawExt.replace(/[^a-z0-9]/g, '');
    const fullExt = cleanExt ? `.${cleanExt}` : '';
    const shortFromExt = (fallback) => {
      if (!cleanExt) return fallback;
      if (cleanExt === 'jpeg') return 'JPG';
      if (cleanExt === 'markdown') return 'MD';
      if (cleanExt === 'yaml') return 'YML';
      if (cleanExt === 'javascript') return 'JS';
      if (cleanExt === 'python') return 'PY';
      return cleanExt.slice(0, 4).toUpperCase();
    };
    if (cleanExt === 'apk') return { icon: 'apk', shortExt: 'APK', fullExt: '.apk' };
    if (/^(zip|tgz|tbz2?|txz|gz|bz2|xz|7z|rar|tar|zst)$/.test(cleanExt) || /zip|gzip|tar|compressed|archive/.test(m)) {
      return { icon: 'archiveZip', shortExt: shortFromExt('ZIP'), fullExt: fullExt || '.zip' };
    }
    if (kindHint === 'image' || m.startsWith('image/') || /^(jpe?g|png|webp|gif|bmp|avif|svg|heic|ico)$/.test(cleanExt)) {
      return { icon: 'image', shortExt: shortFromExt('IMG'), fullExt: fullExt || '.img' };
    }
    if (kindHint === 'audio' || m.startsWith('audio/') || /^(mp3|m4a|wav|ogg|opus|aac|flac)$/.test(cleanExt)) {
      return { icon: 'music', shortExt: shortFromExt('AUD'), fullExt: fullExt || '.audio' };
    }
    if (kindHint === 'video' || m.startsWith('video/') || /^(mp4|m4v|webm|mov|mkv|avi)$/.test(cleanExt)) {
      return { icon: 'video', shortExt: shortFromExt('VID'), fullExt: fullExt || '.mp4' };
    }
    if (/^(js|mjs|cjs|ts|tsx|jsx|py|kt|kts|java|c|cpp|h|hpp|ino|rs|go|sh|bash|zsh|json|html?|css|xml|ya?ml|toml|sql|md|markdown)$/.test(cleanExt)) {
      return { icon: 'code', shortExt: shortFromExt('CODE'), fullExt };
    }
    if (/^(pdf|txt|log|csv|tsv|rtf|docx?|xlsx?|pptx?)$/.test(cleanExt) || m.startsWith('text/') || m === 'application/pdf') {
      return { icon: 'fileText', shortExt: shortFromExt('TXT'), fullExt: fullExt || '.txt' };
    }
    return { icon: 'file', shortExt: shortFromExt('FILE'), fullExt };
  }

  function renderFileTypeBadge(filename, mime = '', kindHint = '') {
    const info = getFileFormatInfo(filename, mime, kindHint);
    return `<span class="ftype-ico" title="${esc(info.fullExt || info.shortExt)}">${uiIco(info.icon, 16)}<span class="ftype-ext">${esc(info.shortExt)}</span></span>`;
  }

  function renderFileExtPill(filename, mime = '', kindHint = '') {
    const info = getFileFormatInfo(filename, mime, kindHint);
    return info.fullExt ? `<span class="ext-pill">${esc(info.fullExt)}</span>` : '';
  }

  function hasNativeShare() {
    const b = bridge();
    return !!(b && typeof b.shareUrl === 'function');
  }

  function shareArtifactUrl(url, filename = '', mimeType = '') {
    if (!url) return;
    if (hasNativeShare()) {
      try { bridge().shareUrl(String(url), String(filename || ''), String(mimeType || '')); return; } catch (_) {}
    }
    saveArtifactUrl(url, filename, mimeType);
  }

  async function saveArtifactUrl(url, filename = '', mimeType = '') {
    if (!url) return;
    const b = bridge();
    if (b && typeof b.saveUrl === 'function') {
      try { b.saveUrl(String(url), String(filename || ''), String(mimeType || '')); return; } catch (_) {}
    }
    try {
      const resp = await fetch(url);
      if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
      const blob = await resp.blob();
      const cd = resp.headers?.get?.('content-disposition') || '';
      const m = cd.match(/filename="?([^";]+)"?/i);
      const outName = filename || (m && m[1]) || 'download';
      const objUrl = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = objUrl;
      a.download = outName;
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(objUrl), 4000);
    } catch (_) {
      const a = document.createElement('a');
      a.href = url;
      if (filename) a.download = filename;
      document.body.appendChild(a);
      a.click();
      a.remove();
    }
  }

  let _cardMenuEl = null;
  let _cardMenuAnchor = null;
  let _cardMenuBound = false;

  function closeCardMenu() {
    if (_cardMenuEl) {
      _cardMenuEl.remove();
      _cardMenuEl = null;
    }
    if (_cardMenuAnchor) {
      _cardMenuAnchor.classList.remove('open');
      _cardMenuAnchor.setAttribute('aria-expanded', 'false');
      _cardMenuAnchor = null;
    }
  }

  function openCardMenu(anchorEl, items) {
    if (!anchorEl) return;
    if (_cardMenuAnchor === anchorEl && _cardMenuEl) {
      closeCardMenu();
      return;
    }
    closeCardMenu();
    const list = (items || []).filter(Boolean);
    if (!list.length) return;
    const menu = document.createElement('div');
    menu.className = 'card-popover-menu';
    menu.setAttribute('role', 'menu');
    list.forEach((it) => {
      if (it.sep) {
        const sep = document.createElement('div');
        sep.className = 'card-popover-sep';
        menu.appendChild(sep);
        return;
      }
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'card-popover-item' + (it.danger ? ' danger' : '');
      btn.setAttribute('role', 'menuitem');
      if (it.id) btn.dataset.menuAction = it.id;
      btn.innerHTML = `${it.icon ? uiIco(it.icon, 14) : ''}<span>${esc(it.label)}</span>${it.hint ? `<span class="hint">${esc(it.hint)}</span>` : ''}`;
      btn.onclick = (ev) => {
        ev.stopPropagation();
        closeCardMenu();
        if (typeof it.onClick === 'function') it.onClick();
      };
      menu.appendChild(btn);
    });
    document.body.appendChild(menu);
    _cardMenuEl = menu;
    _cardMenuAnchor = anchorEl;
    anchorEl.classList.add('open');
    anchorEl.setAttribute('aria-expanded', 'true');

    const rect = anchorEl.getBoundingClientRect ? anchorEl.getBoundingClientRect() : { right: 200, bottom: 100, top: 70 };
    const vw = window.innerWidth || 1024;
    const vh = window.innerHeight || 768;
    const mw = menu.offsetWidth || 212;
    const mh = menu.offsetHeight || 180;
    let left = Math.max(8, Math.min(vw - mw - 8, (rect.right || 220) - mw));
    let top = (rect.bottom || 80) + 6;
    if (top + mh > vh - 8 && (rect.top || 0) - mh - 6 > 8) {
      top = rect.top - mh - 6;
    }
    menu.style.left = `${Math.round(left)}px`;
    menu.style.top = `${Math.round(Math.max(8, top))}px`;

    if (!_cardMenuBound) {
      _cardMenuBound = true;
      document.addEventListener('click', (ev) => {
        if (!_cardMenuEl) return;
        if (_cardMenuEl.contains(ev.target) || (_cardMenuAnchor && _cardMenuAnchor.contains(ev.target))) return;
        closeCardMenu();
      });
      document.addEventListener('keydown', (ev) => {
        if (ev.key === 'Escape' && _cardMenuEl) closeCardMenu();
      });
      window.addEventListener('resize', closeCardMenu);
      window.addEventListener('scroll', closeCardMenu, true);
    }
  }

  async function api(path, opts = {}) {
    const res = await fetch(path, {
      headers: { 'Content-Type': 'application/json' },
      ...opts,
    });
    return res.json();
  }
