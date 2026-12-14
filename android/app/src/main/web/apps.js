  /* Interactive HTML App Host (On-Device Immersive Fullscreen + Remote Phone Screen Mirror) */
  var activeAppSig = '';
  var dismissedDesktopAppSig = '';
  var appHintTimer = null;
  var appBrowserCloseTimer = null;
  var appMirrorLive = true;
  var appMirrorTimer = null;
  var appMirrorBusy = false;
  var appMirrorGen = 0;

  function buildHtmlAppSrcdoc(rawHtml) {
    const html = String(rawHtml || '');
    const sdkScript = '<script>(function(){' +
      'var pf=window.parent&&window.parent.fetch?window.parent.fetch.bind(window.parent):window.fetch.bind(window);' +
      'window.fetch=function(i,init){var s=typeof i==="string"?i:(i&&i.url?i.url:"");return pf(s||i,init);};' +
      'window.methings={' +
      '  tool:async function(name,args){' +
      '    var r=await pf("/tool",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({name:name,arguments:args||{}})});' +
      '    var j=await r.json();' +
      '    if(j&&typeof j.text==="string"){try{j.data=JSON.parse(j.text);}catch(_){}}' +
      '    return j;' +
      '  },' +
      '  state:async function(){var r=await pf("/ui/state");return r.json();},' +
      '  chat:async function(prompt,opts){var p=Object.assign({prompt:String(prompt||"")},opts||{});var r=await pf("/chat",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify(p)});return r.json();},' +
      '  close:function(){try{window.parent.__closeHtmlAppOverlay&&window.parent.__closeHtmlAppOverlay(true);}catch(_){}}' +
      '};' +
      '})();<' + '/script>';
    const headIdx = html.toLowerCase().indexOf('<head>');
    return headIdx !== -1
      ? (html.slice(0, headIdx + 6) + sdkScript + html.slice(headIdx + 6))
      : (sdkScript + html);
  }

  function showAppOverlayHint(text) {
    const el = $('appOverlayHint');
    if (!el) return;
    el.textContent = text;
    el.classList.add('visible');
    if (appHintTimer) clearTimeout(appHintTimer);
    appHintTimer = setTimeout(() => {
      el.classList.remove('visible');
      appHintTimer = null;
    }, 2600);
  }

  function revealBrowserOverlayClose() {
    const btn = $('appOverlayClose');
    if (!btn || bridge()) return;
    btn.style.display = 'inline-flex';
    if (appBrowserCloseTimer) clearTimeout(appBrowserCloseTimer);
    appBrowserCloseTimer = setTimeout(() => {
      if (btn) btn.style.display = 'none';
      appBrowserCloseTimer = null;
    }, 4500);
  }

  function isAppMirrorVisible() {
    if (typeof mapOpen === 'undefined' || !mapOpen) return false;
    if (typeof document !== 'undefined' && document.hidden) return false;
    if (typeof wsTabs === 'undefined' || typeof activeWsTab === 'undefined') return false;
    const cur = wsTabs.find((t) => t.id === activeWsTab);
    return !!(cur && cur.kind === 'htmlapp');
  }

  function stopAppMirrorLoop() {
    appMirrorGen++;
    if (appMirrorTimer) {
      clearTimeout(appMirrorTimer);
      appMirrorTimer = null;
    }
    const btn = $('btnWsAppMirrorSnap');
    if (btn) {
      btn.disabled = false;
      btn.classList.remove('spinning');
    }
  }

  async function captureAppMirrorFrame(manual = false) {
    if (appMirrorBusy) return;
    const gen = appMirrorGen;
    const img = $('wsAppMirrorImg');
    const hint = $('wsAppMirrorHint');
    const meta = $('wsAppMirrorMeta');
    const snapBtn = $('btnWsAppMirrorSnap');
    if (!img) return;
    appMirrorBusy = true;
    if (manual && snapBtn) {
      snapBtn.disabled = true;
      snapBtn.classList.add('spinning');
    }
    if (hint && img.style.display === 'none') {
      hint.style.display = '';
      hint.textContent = tr('app_mirror_capturing');
    }
    try {
      const r = await api('/tool', { method: 'POST', body: JSON.stringify({ name: 'screen_capture', arguments: {} }) });
      if (gen !== appMirrorGen) return;
      const curImg = $('wsAppMirrorImg');
      const curHint = $('wsAppMirrorHint');
      const curMeta = $('wsAppMirrorMeta');
      if (!curImg) return;
      if (r && r.image_base64_jpeg) {
        curImg.src = `data:image/jpeg;base64,${r.image_base64_jpeg}`;
        curImg.style.display = 'block';
        if (curHint) curHint.style.display = 'none';
        if (curMeta) {
          const d = new Date();
          const hh = String(d.getHours()).padStart(2, '0');
          const mm = String(d.getMinutes()).padStart(2, '0');
          const ss = String(d.getSeconds()).padStart(2, '0');
          curMeta.textContent = `${hh}:${mm}:${ss}`;
        }
      } else if (curHint) {
        curHint.style.display = '';
        curHint.textContent = r?.text || tr('app_mirror_no_perm');
      }
    } catch (e) {
      if (gen === appMirrorGen) {
        const curHint = $('wsAppMirrorHint');
        if (curHint && $('wsAppMirrorImg')?.style.display === 'none') {
          curHint.style.display = '';
          curHint.textContent = e?.message || tr('app_mirror_no_perm');
        }
      }
    } finally {
      appMirrorBusy = false;
      const curSnap = $('btnWsAppMirrorSnap');
      if (curSnap) {
        curSnap.disabled = false;
        curSnap.classList.remove('spinning');
      }
    }
  }

  function startAppMirrorLoop(initialDelayMs = 0) {
    stopAppMirrorLoop();
    const myGen = appMirrorGen;
    const tick = async () => {
      if (myGen !== appMirrorGen || !isAppMirrorVisible()) return;
      await captureAppMirrorFrame(false);
      if (myGen === appMirrorGen && appMirrorLive && isAppMirrorVisible()) {
        appMirrorTimer = setTimeout(tick, 1500);
      }
    };
    if (initialDelayMs > 0) {
      appMirrorTimer = setTimeout(tick, initialDelayMs);
    } else {
      tick();
    }
  }

  document.addEventListener('visibilitychange', () => {
    if (document.hidden) {
      if (appMirrorTimer) {
        clearTimeout(appMirrorTimer);
        appMirrorTimer = null;
      }
    } else if (appMirrorLive && isAppMirrorVisible()) {
      startAppMirrorLoop(0);
    }
  });

  async function fetchHtmlAppSrcdoc(appInfo) {
    const resp = await fetch(appInfo.url + '?v=' + encodeURIComponent(String(appInfo.updated_at_ms || Date.now())));
    if (!resp.ok) return null;
    return buildHtmlAppSrcdoc(await resp.text());
  }

  async function openHtmlAppOverlay(appInfo, opts = {}) {
    if (!appInfo || !appInfo.id || !appInfo.url) return;
    const sig = `${appInfo.id}:${appInfo.updated_at_ms || 0}:${appInfo.show_seq || 0}`;
    if (opts.force) dismissedDesktopAppSig = '';

    const isNativeAndroid = !!bridge();
    // Remote browsers NEVER execute a duplicate HTML app iframe (prevents USB-Serial / BLE / audio
    // contention and relay request storms). Instead they mirror and remotely tap the phone's screen.
    if (!isNativeAndroid && typeof openWorkspaceTab === 'function') {
      if (!opts.force && sig === dismissedDesktopAppSig) return;
      const tabId = `htmlapp:${appInfo.id}`;
      const existing = typeof wsTabs !== 'undefined' ? wsTabs.find((t) => t.id === tabId) : null;
      if (sig === activeAppSig && existing && mapOpen) return;
      activeAppSig = sig;
      if (typeof wsTabs !== 'undefined') {
        for (const t of [...wsTabs]) {
          if (t.kind === 'htmlapp' && t.id !== tabId) closeWorkspaceTab(t.id, { fromServerSync: true });
        }
      }
      openWorkspaceTab({
        id: tabId,
        title: `📱 ${appInfo.title || appInfo.id}`,
        kind: 'htmlapp',
        appId: appInfo.id,
        appTitle: appInfo.title || appInfo.id,
        appUrl: appInfo.url,
        appSig: sig,
        updatedAtMs: appInfo.updated_at_ms || 0,
        initialDelayMs: opts.force ? 400 : 0,
      });
      return;
    }

    // On-device Android WebView: true immersive edge-to-edge fullscreen without permanent X clutter
    const ov = $('appOverlay');
    const fr = $('appOverlayFrame');
    if (!ov || !fr) return;
    if (sig === activeAppSig && ov.style.display === 'block') return;
    activeAppSig = sig;
    try {
      const srcdoc = await fetchHtmlAppSrcdoc(appInfo);
      if (srcdoc == null) return;
      fr.srcdoc = srcdoc;
      ov.style.display = 'block';
      if (isNativeAndroid) {
        try { bridge().setImmersiveFullscreen?.(true); } catch (_) {}
        if ($('appOverlayClose')) $('appOverlayClose').style.display = 'none';
        if ($('appOverlayTopSwipe')) $('appOverlayTopSwipe').style.display = 'none';
        showAppOverlayHint(tr('app_exit_hint_android'));
      } else {
        if ($('appOverlayClose')) $('appOverlayClose').style.display = 'none';
        if ($('appOverlayTopSwipe')) $('appOverlayTopSwipe').style.display = 'flex';
        showAppOverlayHint(tr('app_exit_hint_browser'));
      }
    } catch (_) {}
  }

  function closeHtmlAppOverlay(notifyServer = true) {
    stopAppMirrorLoop();
    const ov = $('appOverlay');
    const fr = $('appOverlayFrame');
    const wasFullscreenOpen = !!(ov && ov.style.display === 'block');
    if (ov) ov.style.display = 'none';
    if (fr) fr.srcdoc = '';
    if ($('appOverlayClose')) $('appOverlayClose').style.display = 'none';
    if ($('appOverlayTopSwipe')) $('appOverlayTopSwipe').style.display = 'none';
    if ($('appOverlayHint')) $('appOverlayHint').classList.remove('visible');
    if (wasFullscreenOpen && bridge()?.setImmersiveFullscreen) {
      try { bridge().setImmersiveFullscreen(false); } catch (_) {}
    }
    if (typeof wsTabs !== 'undefined' && typeof closeWorkspaceTab === 'function') {
      for (const t of [...wsTabs]) {
        if (t.kind === 'htmlapp') closeWorkspaceTab(t.id, { fromServerSync: true });
      }
    }
    activeAppSig = '';
    if (!notifyServer) dismissedDesktopAppSig = '';
    if (notifyServer) {
      dismissedDesktopAppSig = '';
      api('/ui/apps/hide', { method: 'POST', body: '{}' }).catch(() => {});
    }
  }
  window.__closeHtmlAppOverlay = closeHtmlAppOverlay;
  if ($('appOverlayClose')) {
    $('appOverlayClose').onclick = () => closeHtmlAppOverlay(true);
  }
  // Mobile-browser fallback: swipe down from top edge (or tap top pill) reveals Close button
  if ($('appOverlayTopSwipe')) {
    let swipeStartY = null;
    $('appOverlayTopSwipe').addEventListener('touchstart', (ev) => {
      swipeStartY = ev.touches?.[0]?.clientY ?? null;
    }, { passive: true });
    $('appOverlayTopSwipe').addEventListener('touchmove', (ev) => {
      if (swipeStartY == null) return;
      const y = ev.touches?.[0]?.clientY ?? swipeStartY;
      if (y - swipeStartY >= 28) {
        swipeStartY = null;
        revealBrowserOverlayClose();
      }
    }, { passive: true });
    $('appOverlayTopSwipe').addEventListener('click', () => revealBrowserOverlayClose());
  }
