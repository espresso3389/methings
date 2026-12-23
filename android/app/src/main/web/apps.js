  /* Interactive HTML App Host (Exclusive Single-Host Execution: Phone Fullscreen OR Remote Right-Pane) */
  var activeAppSig = '';
  var activeAppOwnedByMe = false;
  var activePeerAppContext = null; // null | { peerId, peerName, appId, host }
  var dismissedDesktopAppSig = '';
  var htmlAppAspectMode = 'phone'; // 'phone' (9:19.5) | 'fit'
  var appHintTimer = null;
  var appBrowserCloseTimer = null;
  var remoteAppClientId = '';

  function getAppHostId() {
    if (bridge()) return 'phone';
    if (!remoteAppClientId) {
      remoteAppClientId = 'web:' + Math.random().toString(36).slice(2, 10) + Date.now().toString(36).slice(-4);
    }
    return remoteAppClientId;
  }

  function buildHtmlAppSrcdoc(rawHtml, rewriteLocalToProxy = false, peerBasePrefix = '', appMeta = null) {
    const html = String(rawHtml || '');
    const rewriteFlag = rewriteLocalToProxy ? 'true' : 'false';
    const bpJson = JSON.stringify(String(peerBasePrefix || ''));
    const appPort = Number(appMeta?.port || 0);
    const appObjJson = JSON.stringify({
      id: String(appMeta?.id || ''),
      title: String(appMeta?.title || appMeta?.id || ''),
      port: appPort > 0 ? appPort : null,
      apiBase: appPort > 0 ? `${String(peerBasePrefix || '')}/proxy/${appPort}` : '',
    });
    const sdkScript = '<script>(function(){' +
      'var pf=window.parent&&window.parent.fetch?window.parent.fetch.bind(window.parent):window.fetch.bind(window);' +
      'var rw=' + rewriteFlag + ';' +
      'var bp=' + bpJson + ';' +
      'var isE2ee=!!(window.parent&&window.parent.__mtE2eeRemote);' +
      'var needsBlob=!!(isE2ee||bp);' +
      'function mapUrl(u){' +
      '  if(typeof u!=="string")return u;' +
      '  if(rw||bp){' +
      '    var m=u.match(/^https?:\\/\\/(?:127\\.0\\.0\\.1|localhost|10\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}):(\\d+)(\\/.*)?$/i);' +
      '    if(m){' +
      '      var p=parseInt(m[1],10);' +
      '      if(p===33390)return bp+(m[2]||"/");' +
      '      if(p>=1024&&p<=65535)return bp+"/proxy/"+p+(m[2]||"/");' +
      '    }' +
      '  }' +
      '  if(bp&&u.startsWith("/")&&!u.startsWith("//")&&!u.startsWith(bp+"/"))return bp+u;' +
      '  return u;' +
      '}' +
      'window.fetch=function(i,init){var s=typeof i==="string"?i:(i&&i.url?i.url:"");var mapped=mapUrl(s);return pf(mapped||i,init);};' +
      'if(needsBlob||rw){' +
      '  var blobRing=[];' +
      '  function trackBlob(u){blobRing.push(u);while(blobRing.length>12){try{URL.revokeObjectURL(blobRing.shift());}catch(_){}}}' +
      '  window.addEventListener("unload",function(){while(blobRing.length){try{URL.revokeObjectURL(blobRing.shift());}catch(_){}}});' +
      '  var imgDesc=Object.getOwnPropertyDescriptor(HTMLImageElement.prototype,"src");' +
      '  var origSetAttr=Element.prototype.setAttribute;' +
      '  function loadImgViaFetch(el,raw){' +
      '    var mapped=mapUrl(raw);' +
      '    if(!needsBlob){imgDesc.set.call(el,mapped);return;}' +
      '    var seq=(el.__mtImgSeq=(el.__mtImgSeq||0)+1);' +
      '    pf(mapped,{cache:"no-store"}).then(function(r){' +
      '      if(!r||!r.ok)throw new Error("http_"+(r?r.status:0));' +
      '      return r.blob();' +
      '    }).then(function(b){' +
      '      if(el.__mtImgSeq!==seq)return;' +
      '      var ou=URL.createObjectURL(b);' +
      '      trackBlob(ou);' +
      '      imgDesc.set.call(el,ou);' +
      '    }).catch(function(){' +
      '      if(el.__mtImgSeq!==seq)return;' +
      '      try{el.dispatchEvent(new Event("error"));}catch(_){}' +
      '    });' +
      '  }' +
      '  function isProxyableSrc(v){' +
      '    if(typeof v!=="string")return false;' +
      '    var s=v.trim();' +
      '    if(!s||/^(?:blob:|data:|javascript:|#)/i.test(s))return false;' +
      '    var m=mapUrl(s);' +
      '    if(m!==s)return true;' +
      '    return !!(needsBlob&&s.startsWith("/")&&!s.startsWith("//"));' +
      '  }' +
      '  if(imgDesc&&imgDesc.set){' +
      '    Object.defineProperty(HTMLImageElement.prototype,"src",{' +
      '      configurable:true,enumerable:true,' +
      '      get:function(){return imgDesc.get.call(this);},' +
      '      set:function(v){' +
      '        if(isProxyableSrc(v)){loadImgViaFetch(this,String(v));return;}' +
      '        this.__mtImgSeq=(this.__mtImgSeq||0)+1;' +
      '        imgDesc.set.call(this,v);' +
      '      }' +
      '    });' +
      '    HTMLImageElement.prototype.setAttribute=function(n,v){' +
      '      if(String(n).toLowerCase()==="src"&&isProxyableSrc(v)){this.src=String(v);return;}' +
      '      return origSetAttr.call(this,n,v);' +
      '    };' +
      '    var origRemAttr=Element.prototype.removeAttribute;' +
      '    HTMLImageElement.prototype.removeAttribute=function(n){' +
      '      if(String(n).toLowerCase()==="src"){this.__mtImgSeq=(this.__mtImgSeq||0)+1;}' +
      '      return origRemAttr.call(this,n);' +
      '    };' +
      '  }' +
      '  function scanImg(el){' +
      '    if(!el||el.tagName!=="IMG")return;' +
      '    var raw=el.getAttribute("src");' +
      '    if(isProxyableSrc(raw))loadImgViaFetch(el,raw);' +
      '  }' +
      '  if(typeof MutationObserver!=="undefined"&&document.documentElement){' +
      '    var imo=new MutationObserver(function(ms){ms.forEach(function(m){' +
      '      m.addedNodes&&m.addedNodes.forEach(function(n){if(n.nodeType!==1)return;if(n.tagName==="IMG")scanImg(n);n.querySelectorAll&&n.querySelectorAll("img[src]").forEach(scanImg);});' +
      '    });});' +
      '    imo.observe(document.documentElement,{childList:true,subtree:true});' +
      '  }' +
      '  document.addEventListener("DOMContentLoaded",function(){document.querySelectorAll("img[src]").forEach(scanImg);});' +
      '}' +
      'window.methings={' +
      '  app:' + appObjJson + ',' +
      '  tool:async function(name,args){' +
      '    var r=await pf(bp+"/tool",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({name:name,arguments:args||{}})});' +
      '    var j=await r.json();' +
      '    if(j&&typeof j.text==="string"){try{j.data=JSON.parse(j.text);}catch(_){}}' +
      '    return j;' +
      '  },' +
      '  state:async function(){var r=await pf(bp?(bp+"/peer/chat_state"):"/ui/state");return r.json();},' +
      '  chat:async function(prompt,opts){var p=Object.assign({prompt:String(prompt||"")},opts||{});var r=await pf(bp+"/chat",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify(p)});return r.json();},' +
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

  function hidePhoneOverlayLocally() {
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
    activeAppOwnedByMe = false;
  }

  async function fetchHtmlAppSrcdoc(appInfo, rewriteLocalToProxy = !bridge(), peerBasePrefix = '') {
    const resp = await fetch(appInfo.url + '?v=' + encodeURIComponent(String(appInfo.updated_at_ms || Date.now())));
    if (!resp.ok) return null;
    return buildHtmlAppSrcdoc(await resp.text(), rewriteLocalToProxy, peerBasePrefix, appInfo);
  }

  async function handleAppShowResponse(r, fallback = {}) {
    if (!r) return false;
    if (r.active_app) {
      await openHtmlAppOverlay(r.active_app, { force: true });
      return true;
    }
    if (r.needs_build) {
      const appId = r.id || fallback.id || '';
      const title = r.title || fallback.title || appId;
      const dir = r.dir || `~/apps/${appId}`;
      const ok = typeof uiConfirm === 'function'
        ? await uiConfirm(tr('android_app_needs_build_confirm', { title, dir }))
        : true;
      if (ok && typeof sendPrompt === 'function') {
        // The build has to run on the device that holds the source.
        if (fallback.peer !== undefined) await focusDevice(fallback.peer);
        await sendPrompt(tr('android_app_build_prompt', { id: appId, title, dir }));
      }
      return true;
    }
    if (r.launched_android || r.installing_android) {
      return true;
    }
    if (r.ok === false && r.error && typeof uiAlert === 'function') {
      await uiAlert(r.message || r.error);
      return true;
    }
    return false;
  }

  async function launchRemotePeerHtmlApp(peer, appId, appTitle = '') {
    if (!peer || !peer.id || !appId) return false;
    const base = `/peer/${encodeURIComponent(peer.id)}`;
    const appUrl = `${base}/apps/${encodeURIComponent(appId)}`;
    const claimHost = 'web:peer_' + Math.random().toString(36).slice(2, 10);
    // Ask peer to yield its own fullscreen overlay & auto-start packaged backend (best-effort)
    let shownApp = null;
    try {
      const r = await api(`${base}/ui/apps/show`, {
        method: 'POST',
        body: JSON.stringify({ id: appId, fullscreen: true, host: claimHost }),
      });
      if (r && (r.needs_build || r.launched_android || r.installing_android || (r.ok === false && r.kind === 'android'))) {
        await handleAppShowResponse(r, { id: appId, title: appTitle || appId, peer });
        return true;
      }
      shownApp = r?.active_app || null;
    } catch (_) {}
    const srcdoc = await fetchHtmlAppSrcdoc({
      id: appId,
      title: shownApp?.title || appTitle || appId,
      port: shownApp?.port || 0,
      url: appUrl,
      updated_at_ms: shownApp?.updated_at_ms || Date.now(),
    }, true, base);
    if (srcdoc == null) return false;

    const title = appTitle || appId;
    activePeerAppContext = { peerId: peer.id, peerName: peer.name || peer.handle || peer.id, appId, host: claimHost };

    if (bridge()) {
      const ov = $('appOverlay');
      const fr = $('appOverlayFrame');
      if (!ov || !fr) return false;
      activeAppSig = `peer:${peer.id}:${appId}:${Date.now()}`;
      activeAppOwnedByMe = true;
      fr.srcdoc = srcdoc;
      ov.style.display = 'block';
      try { bridge().setImmersiveFullscreen?.(true); } catch (_) {}
      if ($('appOverlayClose')) $('appOverlayClose').style.display = 'none';
      if ($('appOverlayTopSwipe')) $('appOverlayTopSwipe').style.display = 'none';
      showAppOverlayHint(tr('app_exit_hint_android'));
      return true;
    }

    if (typeof openWorkspaceTab === 'function') {
      const tabId = `htmlapp:peer:${peer.id}:${appId}`;
      const sig = `peer:${peer.id}:${appId}:${Date.now()}`;
      activeAppSig = sig;
      activeAppOwnedByMe = true;
      if (typeof wsTabs !== 'undefined') {
        for (const t of [...wsTabs]) {
          if (t.kind === 'htmlapp' && t.id !== tabId) closeWorkspaceTab(t.id, { fromServerSync: true });
        }
      }
      openWorkspaceTab({
        id: tabId,
        title: `🧩 ${peer.name || peer.id} · ${title}`,
        kind: 'htmlapp',
        mode: 'live',
        appId,
        appTitle: title,
        appUrl,
        peerBase: base,
        peerId: peer.id,
        appHost: claimHost,
        appSig: sig,
        updatedAtMs: Date.now(),
        srcdoc,
      });
      return true;
    }
    return false;
  }

  async function launchHtmlApp(appId, targetHost, fallbackMeta = null) {
    if (!appId) return null;
    const host = targetHost || getAppHostId();
    const r = await api('/ui/apps/show', {
      method: 'POST',
      body: JSON.stringify({ id: appId, fullscreen: true, host }),
    });
    await handleAppShowResponse(r, { ...(fallbackMeta || { id: appId }), peer: null });
    return r;
  }

  async function openHtmlAppOverlay(appInfo, opts = {}) {
    if (!appInfo || !appInfo.id || !appInfo.url) return;
    const myHost = getAppHostId();
    const appHost = String(appInfo.host || 'phone');
    const sig = `${appInfo.id}:${appInfo.updated_at_ms || 0}:${appInfo.show_seq || 0}:${appHost}`;
    if (opts.force) dismissedDesktopAppSig = '';

    // 1. On-device Android WebView: only run when host === 'phone'; yield immediately when PC claims host
    if (myHost === 'phone') {
      if (appHost !== 'phone') {
        hidePhoneOverlayLocally();
        activeAppSig = sig;
        return;
      }
      const ov = $('appOverlay');
      const fr = $('appOverlayFrame');
      if (!ov || !fr) return;
      if (sig === activeAppSig && ov.style.display === 'block') return;
      activeAppSig = sig;
      try {
        const srcdoc = await fetchHtmlAppSrcdoc(appInfo, false);
        if (srcdoc == null) return;
        fr.srcdoc = srcdoc;
        ov.style.display = 'block';
        activeAppOwnedByMe = true;
        try { bridge().setImmersiveFullscreen?.(true); } catch (_) {}
        if ($('appOverlayClose')) $('appOverlayClose').style.display = 'none';
        if ($('appOverlayTopSwipe')) $('appOverlayTopSwipe').style.display = 'none';
        showAppOverlayHint(tr('app_exit_hint_android'));
      } catch (_) {}
      return;
    }

    // 2. Remote browser: exclusive single-host execution in right-hand Workspace pane
    if (typeof openWorkspaceTab !== 'function') return;
    const tabId = `htmlapp:${appInfo.id}`;
    const existing = typeof wsTabs !== 'undefined' ? wsTabs.find((t) => t.id === tabId) : null;
    const ownedByMe = appHost === myHost;

    if (!ownedByMe) {
      activeAppOwnedByMe = false;
      if (!opts.force && sig === dismissedDesktopAppSig) return;
      if (sig === activeAppSig && existing && existing.mode === 'standby' && mapOpen) return;
      activeAppSig = sig;
      if (typeof wsTabs !== 'undefined') {
        for (const t of [...wsTabs]) {
          if (t.kind === 'htmlapp' && t.id !== tabId) closeWorkspaceTab(t.id, { fromServerSync: true });
        }
      }
      openWorkspaceTab({
        id: tabId,
        title: `🧩 ${appInfo.title || appInfo.id}`,
        kind: 'htmlapp',
        mode: 'standby',
        appId: appInfo.id,
        appTitle: appInfo.title || appInfo.id,
        appUrl: appInfo.url,
        appHost,
        appSig: sig,
        updatedAtMs: appInfo.updated_at_ms || 0,
        srcdoc: '',
      });
      return;
    }

    // Owned exclusively by THIS browser tab: mount live 60fps iframe in right pane
    if (sig === activeAppSig && existing && existing.mode === 'live' && mapOpen) return;
    activeAppSig = sig;
    try {
      const srcdoc = await fetchHtmlAppSrcdoc(appInfo, true);
      if (srcdoc == null) return;
      if (typeof wsTabs !== 'undefined') {
        for (const t of [...wsTabs]) {
          if (t.kind === 'htmlapp' && t.id !== tabId) closeWorkspaceTab(t.id, { fromServerSync: true });
        }
      }
      activeAppOwnedByMe = true;
      openWorkspaceTab({
        id: tabId,
        title: `🧩 ${appInfo.title || appInfo.id}`,
        kind: 'htmlapp',
        mode: 'live',
        appId: appInfo.id,
        appTitle: appInfo.title || appInfo.id,
        appUrl: appInfo.url,
        appHost,
        appSig: sig,
        updatedAtMs: appInfo.updated_at_ms || 0,
        srcdoc,
      });
    } catch (_) {}
  }

  function closeHtmlAppOverlay(notifyServer = true, hostGuard = '') {
    const peerCtx = activePeerAppContext;
    activePeerAppContext = null;
    hidePhoneOverlayLocally();
    if (typeof wsTabs !== 'undefined' && typeof closeWorkspaceTab === 'function') {
      for (const t of [...wsTabs]) {
        if (t.kind === 'htmlapp') closeWorkspaceTab(t.id, { fromServerSync: true });
      }
    }
    activeAppSig = '';
    activeAppOwnedByMe = false;
    if (!notifyServer) dismissedDesktopAppSig = '';
    if (notifyServer) {
      dismissedDesktopAppSig = '';
      if (peerCtx && peerCtx.peerId) {
        const pBase = `/peer/${encodeURIComponent(peerCtx.peerId)}`;
        const payload = peerCtx.host ? { host: peerCtx.host } : {};
        api(`${pBase}/ui/apps/hide`, { method: 'POST', body: JSON.stringify(payload) }).catch(() => {});
      } else {
        const payload = hostGuard ? { host: hostGuard } : {};
        api('/ui/apps/hide', { method: 'POST', body: JSON.stringify(payload) }).catch(() => {});
      }
    }
  }

  window.addEventListener('beforeunload', () => {
    if (!bridge() && activeAppOwnedByMe && remoteAppClientId) {
      activeAppOwnedByMe = false;
      try {
        api('/ui/apps/hide', {
          method: 'POST',
          body: JSON.stringify({ host: remoteAppClientId }),
          keepalive: true,
        }).catch(() => {});
      } catch (_) {}
    }
  });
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
