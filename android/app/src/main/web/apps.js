  /* Interactive HTML App Host (Desktop Right-Pane Preview + Mobile Immersive Fullscreen) */
  let activeAppSig = '';
  let dismissedDesktopAppSig = '';
  let htmlAppAspectMode = 'phone'; // 'phone' (9:19.5) | 'fit'
  let appHintTimer = null;
  let appBrowserCloseTimer = null;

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

  async function fetchHtmlAppSrcdoc(appInfo) {
    const resp = await fetch(appInfo.url + '?v=' + encodeURIComponent(String(appInfo.updated_at_ms || Date.now())));
    if (!resp.ok) return null;
    return buildHtmlAppSrcdoc(await resp.text());
  }

  async function openHtmlAppOverlay(appInfo, opts = {}) {
    if (!appInfo || !appInfo.id || !appInfo.url) return;
    const sig = `${appInfo.id}:${appInfo.updated_at_ms || 0}:${appInfo.show_seq || 0}`;
    if (opts.force) dismissedDesktopAppSig = '';

    // Desktop / wide viewport: open inside right-hand Workspace Preview Pane instead of hijacking full screen
    const useRightPane = ((typeof isWideViewport === 'function' && isWideViewport()) || window.innerWidth >= 900);
    if (useRightPane && typeof openWorkspaceTab === 'function') {
      if (!opts.force && sig === dismissedDesktopAppSig) return;
      const tabId = `htmlapp:${appInfo.id}`;
      const existing = typeof wsTabs !== 'undefined' ? wsTabs.find((t) => t.id === tabId) : null;
      if (sig === activeAppSig && existing && mapOpen) return;
      activeAppSig = sig;
      try {
        const srcdoc = await fetchHtmlAppSrcdoc(appInfo);
        if (srcdoc == null) return;
        // Close any stale htmlapp tabs for a different app id
        if (typeof wsTabs !== 'undefined') {
          for (const t of [...wsTabs]) {
            if (t.kind === 'htmlapp' && t.id !== tabId) closeWorkspaceTab(t.id);
          }
        }
        openWorkspaceTab({
          id: tabId,
          title: `🧩 ${appInfo.title || appInfo.id}`,
          kind: 'htmlapp',
          appId: appInfo.id,
          appTitle: appInfo.title || appInfo.id,
          appUrl: appInfo.url,
          appSig: sig,
          updatedAtMs: appInfo.updated_at_ms || 0,
          srcdoc,
        });
      } catch (_) {}
      return;
    }

    // Mobile / Android WebView: true immersive edge-to-edge fullscreen without permanent X clutter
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
      const isNativeAndroid = !!bridge();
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
