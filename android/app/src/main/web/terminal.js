  /* Interactive Linux Terminal (xterm.js over HTTP long-poll; works offline + E2EE Relay) */

  function ensureXtermLoaded() {
    if (window.Terminal && window.FitAddon) return Promise.resolve();
    if (xtermAssetsPromise) return xtermAssetsPromise;
    xtermAssetsPromise = (async () => {
      const [cssResp, jsResp, fitResp] = await Promise.all([
        fetch('/xterm.css'),
        fetch('/xterm.min.js'),
        fetch('/xterm-addon-fit.min.js'),
      ]);
      if (!cssResp.ok || !jsResp.ok || !fitResp.ok) throw new Error('Failed to load xterm assets');
      const cssTxt = await cssResp.text();
      if (!document.getElementById('mtXtermCss')) {
        const st = document.createElement('style');
        st.id = 'mtXtermCss';
        st.textContent = cssTxt;
        document.head.appendChild(st);
      }
      const loadScriptBlob = async (resp) => {
        const code = await resp.text();
        const url = URL.createObjectURL(new Blob([code], { type: 'application/javascript' }));
        await new Promise((resolve, reject) => {
          const s = document.createElement('script');
          s.src = url;
          s.onload = () => { URL.revokeObjectURL(url); resolve(); };
          s.onerror = (e) => { URL.revokeObjectURL(url); reject(e); };
          document.head.appendChild(s);
        });
      };
      await loadScriptBlob(jsResp);
      await loadScriptBlob(fitResp);
    })().catch((err) => { xtermAssetsPromise = null; throw err; });
    return xtermAssetsPromise;
  }

  function strToB64(str) {
    const bytes = new TextEncoder().encode(str);
    let bin = '';
    for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
    return btoa(bin);
  }
  function b64ToUint8(b64) {
    const bin = atob(b64);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }

  function setTermPill(text, cls) {
    const el = $('termStatusPill');
    if (!el) return;
    el.textContent = text;
    el.className = 'pill ' + cls;
  }

  var xtermPeerBase = '';

  function termApiBase() {
    return typeof peerApiPrefix === 'function' ? peerApiPrefix() : '';
  }

  function resetTerminalForDeviceSwitch() {
    xtermPollGen++;
    const oldSid = xtermSid;
    const oldBase = xtermPeerBase;
    xtermSid = '';
    xtermCursor = 0;
    xtermPeerBase = '';
    if (oldSid) {
      api(`${oldBase}/ui/term/close`, { method: 'POST', body: JSON.stringify({ id: oldSid }) }).catch(() => {});
    }
    if (xtermInst) {
      try { xtermInst.reset(); } catch (_) {}
    }
    setTermPill('Disconnected', 'warn');
  }

  async function termSendInput(str) {
    if (!xtermSid || !str) return;
    try {
      await api(`${xtermPeerBase}/ui/term/input`, {
        method: 'POST',
        body: JSON.stringify({ id: xtermSid, data_b64: strToB64(str) }),
      });
    } catch (_) {}
  }

  async function termSyncResize() {
    if (!xtermInst || !xtermFit || !mapOpen || activeWsTab !== 'terminal') return;
    const mount = $('termMount');
    if (!mount || mount.clientWidth < 40 || mount.clientHeight < 40) return;
    try {
      xtermFit.fit();
      if (xtermSid) {
        await api(`${xtermPeerBase}/ui/term/resize`, {
          method: 'POST',
          body: JSON.stringify({ id: xtermSid, cols: xtermInst.cols, rows: xtermInst.rows }),
        });
      }
    } catch (_) {}
  }

  async function termStartPollLoop(sid, base) {
    const myGen = ++xtermPollGen;
    let missCount = 0;
    while (xtermPollGen === myGen && xtermSid === sid && xtermPeerBase === base && mapOpen && activeWsTab === 'terminal') {
      try {
        const r = await api(`${base}/ui/term/poll?id=${encodeURIComponent(sid)}&cursor=${xtermCursor}&wait_ms=400`);
        if (xtermPollGen !== myGen || xtermSid !== sid || xtermPeerBase !== base) break;
        if (r && r.ok) {
          missCount = 0;
          if (typeof r.cursor === 'number') xtermCursor = r.cursor;
          if (r.data_b64 && xtermInst) {
            xtermInst.write(b64ToUint8(r.data_b64));
          }
          if (r.alive === false) {
            setTermPill('Exited', 'warn');
            xtermInst?.write('\r\n\x1b[33m[Session exited. Click ↻ to reconnect]\x1b[0m\r\n');
            xtermSid = '';
            break;
          }
        } else if (r && (r.error === 'not_found' || r.error === 'session_not_found')) {
          xtermSid = '';
          xtermCursor = 0;
          setTermPill('Reconnecting...', 'info');
          xtermInst?.write('\r\n\x1b[33m[Session expired. Reconnecting...]\x1b[0m\r\n');
          termConnect(false);
          break;
        } else {
          missCount++;
          await new Promise((res) => setTimeout(res, Math.min(2000, 400 + missCount * 200)));
        }
      } catch (_) {
        if (xtermPollGen !== myGen) break;
        missCount++;
        await new Promise((res) => setTimeout(res, Math.min(2000, 500 + missCount * 200)));
      }
    }
  }

  async function termConnect(forceNew = false) {
    if (xtermConnectPromise) {
      if (!forceNew) return xtermConnectPromise;
      try { await xtermConnectPromise; } catch (_) {}
    }
    const run = (async () => {
      setTermPill('Connecting...', 'info');
      try {
        await ensureXtermLoaded();
        const mount = $('termMount');
        if (!mount) return;
        if (!xtermInst) {
          const FitCtor = (window.FitAddon && window.FitAddon.FitAddon) || window.FitAddon;
          xtermInst = new window.Terminal({
            cursorBlink: true,
            fontSize: window.innerWidth < 600 ? 12 : 13.5,
            fontFamily: 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace',
            theme: {
              background: '#0a0e17',
              foreground: '#e5e7eb',
              cursor: '#22d3ee',
              selectionBackground: 'rgba(34,211,238,0.28)',
            },
            scrollback: 2000,
          });
          xtermFit = new FitCtor();
          xtermInst.loadAddon(xtermFit);
          mount.innerHTML = '';
          xtermInst.open(mount);
          xtermInst.onData((data) => { termSendInput(data); });
          if (typeof ResizeObserver !== 'undefined') {
            xtermResizeObs = new ResizeObserver(() => { termSyncResize(); });
            xtermResizeObs.observe(mount);
          }
        }
        try { xtermFit.fit(); } catch (_) {}
        const targetBase = termApiBase();
        if ((forceNew || (xtermSid && xtermPeerBase !== targetBase)) && xtermSid) {
          xtermPollGen++;
          await api(`${xtermPeerBase}/ui/term/close`, { method: 'POST', body: JSON.stringify({ id: xtermSid }) }).catch(() => {});
          xtermSid = '';
          xtermCursor = 0;
          xtermPeerBase = '';
          xtermInst.reset();
        }
        if (!xtermSid) {
          const cols = Math.max(40, Number(xtermInst.cols) || 80);
          const rows = Math.max(12, Number(xtermInst.rows) || 24);
          const r = await api(`${targetBase}/ui/term/open`, {
            method: 'POST',
            body: JSON.stringify({ cols, rows }),
          });
          if (termApiBase() !== targetBase) return;
          if (!r || !r.ok || !r.id) {
            setTermPill('Error', 'warn');
            xtermInst.write(`\r\n\x1b[31mFailed to open Linux PTY: ${r?.error || 'Linux Terminal VM not running'}\x1b[0m\r\n`);
            return;
          }
          xtermSid = r.id;
          xtermPeerBase = targetBase;
          xtermCursor = Number(r.cursor || 0);
        }
        setTermPill(targetBase && activeRemotePeer ? `Connected (${activeRemotePeer.name})` : 'Connected', 'ok');
        xtermInst.focus();
        requestAnimationFrame(() => termSyncResize());
        setTimeout(() => termSyncResize(), 150);
        setTimeout(() => termSyncResize(), 450);
        termStartPollLoop(xtermSid, xtermPeerBase);
      } catch (e) {
        setTermPill('Error', 'warn');
        if (xtermInst) xtermInst.write(`\r\n\x1b[31mError: ${e?.message || e}\x1b[0m\r\n`);
      }
    })();
    xtermConnectPromise = run;
    try {
      await run;
    } finally {
      if (xtermConnectPromise === run) xtermConnectPromise = null;
    }
  }

  if ($('btnTermReconnect')) $('btnTermReconnect').onclick = () => termConnect(true);
  if ($('termQuickBar')) {
    $('termQuickBar').querySelectorAll('[data-tkey]').forEach((b) => {
      b.onclick = () => {
        const raw = b.dataset.tkey
          .replace(/\\x1b/g, '\x1b')
          .replace(/\\x03/g, '\x03')
          .replace(/\\x04/g, '\x04')
          .replace(/\\t/g, '\t')
          .replace(/\\r/g, '\r');
        termSendInput(raw);
        xtermInst?.focus();
      };
    });
  }
