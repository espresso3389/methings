  /* Fullscreen Interactive HTML App Overlay + window.methings SDK */
  let activeAppSig = '';
  async function openHtmlAppOverlay(appInfo) {
    if (!appInfo || !appInfo.id || !appInfo.url) return;
    const sig = `${appInfo.id}:${appInfo.updated_at_ms || 0}:${appInfo.show_seq || 0}`;
    const ov = $('appOverlay');
    const fr = $('appOverlayFrame');
    if (!ov || !fr) return;
    if (sig === activeAppSig && ov.style.display === 'block') return;
    activeAppSig = sig;
    try {
      const resp = await fetch(appInfo.url + '?v=' + encodeURIComponent(String(appInfo.updated_at_ms || Date.now())));
      if (!resp.ok) return;
      let html = await resp.text();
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
      html = headIdx !== -1
        ? (html.slice(0, headIdx + 6) + sdkScript + html.slice(headIdx + 6))
        : (sdkScript + html);
      fr.srcdoc = html;
      ov.style.display = 'block';
    } catch (_) {}
  }
  function closeHtmlAppOverlay(notifyServer = true) {
    const ov = $('appOverlay');
    const fr = $('appOverlayFrame');
    if (ov) ov.style.display = 'none';
    if (fr) fr.srcdoc = '';
    activeAppSig = '';
    if (notifyServer) {
      api('/ui/apps/hide', { method: 'POST', body: '{}' }).catch(() => {});
    }
  }
  window.__closeHtmlAppOverlay = closeHtmlAppOverlay;
  if ($('appOverlayClose')) {
    $('appOverlayClose').onclick = () => closeHtmlAppOverlay(true);
  }
