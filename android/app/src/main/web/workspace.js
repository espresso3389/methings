  /* General-Purpose Tabbed Workspace Pane (Map / Files / Terminal / Image & Code Previews) */
  let xtermAssetsPromise = null;
  let xtermInst = null;
  let xtermFit = null;
  let xtermSid = '';
  let xtermCursor = 0;
  let xtermPollGen = 0;
  let xtermConnectPromise = null;
  let xtermResizeObs = null;

  const TOOL_DEFS = {
    terminal:      { id: 'terminal',      title: '>_ Terminal',        bodyId: 'wsBodyTerm' },
    linux_files:   { id: 'linux_files',   title: '📁 Linux Files',     bodyId: 'wsBodyLinuxFiles' },
    js_scripts:    { id: 'js_scripts',    title: 'Apps & Scripts',     bodyId: 'wsBodyJsScripts', labelKey: 'creations_tab_title' },
    port_launcher: { id: 'port_launcher', title: '🌐 Web Preview',     bodyId: 'wsBodyPortLauncher' },
    camera:        { id: 'camera',        title: '📷 Camera',          bodyId: 'wsBodyCamera' },
    screen:        { id: 'screen',        title: '📱 Screen',          bodyId: 'wsBodyScreen' },
    map:           { id: 'map',           title: '🗺 Map',             bodyId: 'wsBodyMap' },
    brain:         { id: 'brain',         title: 'Memory & Prompt', bodyId: 'wsBodyBrain',    pageId: 'page-brain',    contentId: 'brainContent',    labelKey: 'drawer_nav_brain' },
    settings:      { id: 'settings',      title: 'Settings',        bodyId: 'wsBodySettings', pageId: 'page-settings', contentId: 'settingsContent', labelKey: 'drawer_nav_settings' },
  };
  const DEVICE_PAGE_IDS = ['brain', 'settings'];

  function mountPageContent(tabId, intoRightPane) {
    const def = TOOL_DEFS[tabId];
    if (!def || !def.contentId) return;
    const contentEl = $(def.contentId);
    const target = intoRightPane ? $(def.bodyId) : $(def.pageId);
    if (contentEl && target && contentEl.parentNode !== target) {
      target.appendChild(contentEl);
    }
  }

  function isDevicePageActive(tabId) {
    return activeTab === tabId || (mapOpen && activeWsTab === tabId);
  }
  const wsTabs = [];
  let activeWsTab = '';
  let wsLinuxCurPath = '';
  let wsLinuxParentPath = '';
  let wsLiveCamera = 'back';
  let wsCamAuto = false;
  let wsCamTimer = null;
  let wsCamBusy = false;
  let wsScrAuto = false;
  let wsScrTimer = null;
  let wsScrBusy = false;
  let wsStandbyMirrorTimer = null;
  let wsStandbyMirrorGen = 0;

  function stopStandbyMirrorLoop() {
    wsStandbyMirrorGen++;
    if (wsStandbyMirrorTimer) {
      clearTimeout(wsStandbyMirrorTimer);
      wsStandbyMirrorTimer = null;
    }
  }

  function startStandbyMirrorLoop(tabId, peerBase = '') {
    stopStandbyMirrorLoop();
    const myGen = wsStandbyMirrorGen;
    const toolUrl = `${peerBase || (typeof peerApiPrefix === 'function' ? peerApiPrefix() : '')}/tool`;
    const tick = async () => {
      if (myGen !== wsStandbyMirrorGen || !mapOpen || activeWsTab !== tabId) return;
      if (document.hidden) {
        wsStandbyMirrorTimer = setTimeout(tick, 2200);
        return;
      }
      let nextDelay = 2200;
      try {
        const r = await api(toolUrl, {
          method: 'POST',
          body: JSON.stringify({ name: 'screen_capture', arguments: { max_edge: 720 } }),
        });
        if (myGen !== wsStandbyMirrorGen || !mapOpen || activeWsTab !== tabId) return;
        const img = $('wsAppMirrorImg');
        const fb = $('wsAppMirrorFallback');
        const badge = $('wsAppMirrorBadge');
        if (r && r.image_base64_jpeg && img) {
          img.src = `data:image/jpeg;base64,${r.image_base64_jpeg}`;
          img.style.display = 'block';
          if (fb) fb.style.display = 'none';
          if (badge) badge.classList.add('live');
        } else {
          nextDelay = 5000;
          if (badge) badge.classList.remove('live');
          const msg = $('wsAppMirrorStatus');
          if (msg && r?.text) msg.textContent = r.text;
        }
      } catch (_) {
        nextDelay = 5000;
        const badge = $('wsAppMirrorBadge');
        if (badge) badge.classList.remove('live');
      }
      if (myGen === wsStandbyMirrorGen && mapOpen && activeWsTab === tabId) {
        wsStandbyMirrorTimer = setTimeout(tick, nextDelay);
      }
    };
    tick();
  }

  function wsApiBase() {
    return typeof peerApiPrefix === 'function' ? peerApiPrefix() : '';
  }

  function syncWsHeaderButtons() {
    $('btnToolsMenu')?.classList.toggle('active', mapOpen);
    document.querySelectorAll('[data-drawer-tool]').forEach((btn) => {
      const id = btn.dataset.drawerTool;
      const isOpen = mapOpen && wsTabs.some((t) => t.id === id);
      btn.classList.toggle('active', isOpen);
    });
    document.querySelectorAll('.drawer-nav-btn[data-drawer-tab]').forEach((btn) => {
      const id = btn.dataset.drawerTab;
      const isOpen = activeTab === id || (mapOpen && wsTabs.some((t) => t.id === id));
      btn.classList.toggle('active', isOpen);
    });
    if (typeof syncDeviceToolsPopover === 'function') syncDeviceToolsPopover();
  }

  function closeToolsMenu() {
    $('toolsMenuPopup')?.classList.remove('open');
  }

  function openToolTab(toolId) {
    closeToolsMenu();
    const def = TOOL_DEFS[toolId];
    if (!def) return;
    if (toolId === 'screen' && !!bridge() && !(typeof activeRemotePeer !== 'undefined' && activeRemotePeer)) return;
    const reqScope = toolId === 'js_scripts' ? 'any' : (toolId === 'camera' || toolId === 'screen' || toolId === 'map') ? 'safe' : 'full';
    if (typeof isDeviceActionAllowedForActivePeer === 'function' && !isDeviceActionAllowedForActivePeer(reqScope)) return;
    if (def.contentId) mountPageContent(toolId, true);
    const rp = (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) ? activeRemotePeer : null;
    const baseTitle = def.labelKey ? `${def.icon || ''} ${tr(def.labelKey)}`.trim() : def.title;
    const title = rp && toolId !== 'js_scripts' ? `${baseTitle} (${rp.name})` : baseTitle;
    openWorkspaceTab({ id: def.id, title, toolId: def.id });
  }

  function resetWorkspaceToolsForDeviceSwitch() {
    stopStandbyMirrorLoop();
    if (typeof resetTerminalForDeviceSwitch === 'function') resetTerminalForDeviceSwitch();
    if (typeof resetCamAndScreenForDeviceSwitch === 'function') resetCamAndScreenForDeviceSwitch();
    wsLinuxCurPath = '';
    wsLinuxParentPath = '';
    if (typeof slamMapData !== 'undefined') slamMapData = null;
    if (wsTabs.length) {
      setMapOpen(false);
      wsTabs.length = 0;
      activeWsTab = '';
      if ($('wsBodyPreview')) {
        $('wsBodyPreview').innerHTML = '';
        $('wsBodyPreview').classList.remove('active');
      }
      renderWsTabs();
    }
    syncWsHeaderButtons();
  }

  $('btnToolsMenu')?.addEventListener('click', (ev) => {
    ev.stopPropagation();
    $('toolsMenuPopup')?.classList.toggle('open');
  });
  $('btnWsAddTool')?.addEventListener('click', (ev) => {
    ev.stopPropagation();
    $('toolsMenuPopup')?.classList.toggle('open');
  });
  $('toolsMenuPopup')?.querySelectorAll('[data-open-tool]').forEach((btn) => {
    btn.addEventListener('click', () => openToolTab(btn.dataset.openTool));
  });
  document.addEventListener('click', (ev) => {
    const m = $('toolsMenuPopup');
    if (m && m.classList.contains('open') && !m.contains(ev.target) && ev.target !== $('btnToolsMenu') && ev.target !== $('btnWsAddTool')) {
      m.classList.remove('open');
    }
  });

  function renderWsTabs() {
    const bar = $('wsTabs');
    if (!bar) return;
    bar.innerHTML = wsTabs.map((t) => `
      <div class="ws-tab ${t.id === activeWsTab ? 'active' : ''}" data-wst="${esc(t.id)}">
        <span class="ws-tab-x" data-wsx="${esc(t.id)}">✕</span>
        <span>${esc(t.title)}</span>
      </div>
    `).join('');
    bar.querySelectorAll('[data-wst]').forEach((el) => {
      el.onclick = (ev) => {
        if (ev.target.dataset.wsx) {
          ev.stopPropagation();
          closeWorkspaceTab(ev.target.dataset.wsx);
          return;
        }
        selectWorkspaceTab(el.dataset.wst);
      };
    });
  }

  function renderWsActiveBody() {
    Object.values(TOOL_DEFS).forEach((d) => {
      const el = $(d.bodyId);
      if (el) el.classList.toggle('active', activeWsTab === d.id);
    });
    syncWsHeaderButtons();
    if (activeWsTab !== 'terminal' || !mapOpen) xtermPollGen++;
    if (activeWsTab !== 'camera' || !mapOpen) stopCamLoop();
    if (activeWsTab !== 'screen' || !mapOpen) stopScrLoop();
    stopStandbyMirrorLoop();

    const prev = $('wsBodyPreview');
    const tab = wsTabs.find((t) => t.id === activeWsTab);
    if (!tab || tab.toolId) {
      prev.classList.remove('active');
      if (activeWsTab === 'map') {
        requestAnimationFrame(() => fetchAndDrawSlamMap());
      } else if (activeWsTab === 'linux_files') {
        loadLinuxFiles();
      } else if (activeWsTab === 'js_scripts') {
        loadJsScripts();
      } else if (activeWsTab === 'terminal' && mapOpen) {
        termConnect(false);
      } else if (activeWsTab === 'camera' && mapOpen) {
        if (wsCamAuto) startCamLoop();
        else if ($('wsCamImg')?.style.display === 'none') captureCamFrame();
      } else if (activeWsTab === 'screen' && mapOpen) {
        if (wsScrAuto) startScrLoop();
        else if ($('wsScrImg')?.style.display === 'none') captureScrFrame();
      } else if (activeWsTab === 'brain' && mapOpen) {
        mountPageContent('brain', true);
        if (typeof loadBrain === 'function') loadBrain(false);
      } else if (activeWsTab === 'settings' && mapOpen) {
        mountPageContent('settings', true);
        if (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) {
          if (typeof loadRemoteDeviceSettings === 'function') loadRemoteDeviceSettings(false);
        } else if (uiState && typeof renderSettings === 'function') {
          renderSettings(uiState, false);
        }
      }
      return;
    }
    prev.classList.add('active');
    if (tab.kind === 'image') {
      const imgFileName = tab.downloadName || tab.title || 'image.jpg';
      const imgDlUrl = tab.downloadUrl || tab.url || '';
      const imgRawUrl = tab.rawUrl || (imgDlUrl.startsWith('/files/') ? imgDlUrl : '');
      const useShare = typeof hasNativeShare === 'function' && hasNativeShare();
      const badge = typeof renderFileTypeBadge === 'function' ? renderFileTypeBadge(imgFileName, 'image/jpeg', 'image') : '';
      const extPill = typeof renderFileExtPill === 'function' ? renderFileExtPill(imgFileName, 'image/jpeg', 'image') : '';
      const primaryActHtml = imgDlUrl ? (
        useShare
          ? `<button type="button" class="btn outline card-act-sm" id="wsImgPrimaryAct">${uiIco('share', 12)}<span>${esc(tr('action_share'))}</span></button>`
          : `<a class="btn outline card-act-sm" id="wsImgPrimaryAct" href="${esc(imgDlUrl)}" download="${esc(imgFileName)}">${uiIco('download', 12)}<span>${esc(tr('file_download'))}</span></a>`
      ) : '';
      const moreBtnHtml = imgDlUrl
        ? `<button type="button" class="icon-btn ghost card-more-btn" id="wsImgMoreBtn" title="${esc(tr('action_more'))}" aria-haspopup="menu" aria-expanded="false">${uiIco('more', 15)}</button>`
        : '';
      prev.innerHTML = `
        <div class="ws-img-bar">
          ${badge}
          <div class="file-card-info">
            <div class="file-card-name">${esc(tab.title || imgFileName)}</div>
            <div class="file-card-meta">${extPill}${tab.subtitle && tab.subtitle !== tab.title ? `<span>${esc(tab.subtitle)}</span>` : ''}</div>
          </div>
          <div class="card-head-actions">${primaryActHtml}${moreBtnHtml}</div>
        </div>
        <div class="ws-img-stage" id="wsImgStage">
          ${tab.url ? `<img id="wsImgView" src="${esc(tab.url)}" alt="${esc(tab.title)}" />` : `<p class="muted">${esc(tr('no_image'))}</p>`}
          ${tab.url ? `
            <div class="img-zoom-hud">
              <button type="button" id="wsImgZoomOut" title="Zoom out">−</button>
              <button type="button" class="zoom-pct" id="wsImgZoomReset" title="Reset zoom">100%</button>
              <button type="button" id="wsImgZoomIn" title="Zoom in">+</button>
              <button type="button" id="wsImgFullscreen" title="Fullscreen">⛶</button>
            </div>
          ` : ''}
        </div>
        ${tab.goPrompt ? `<div class="btn-row"><button class="btn cyan grow" id="btnWsGoPin">${esc(tr('go_here'))}</button></div>` : ''}
      `;
      if (useShare && $('wsImgPrimaryAct')) {
        $('wsImgPrimaryAct').onclick = () => shareArtifactUrl(imgDlUrl, imgFileName, 'image/*');
      }
      if ($('wsImgMoreBtn')) {
        $('wsImgMoreBtn').onclick = (ev) => {
          ev.stopPropagation();
          if (typeof openCardMenu !== 'function') return;
          const items = [];
          if (imgRawUrl.startsWith('/files/') && typeof openCreationTransferModal === 'function') {
            items.push({
              id: 'send_peer',
              icon: 'send',
              label: tr('action_send_peer_dots'),
              hint: 'me.me',
              onClick: () => openCreationTransferModal({ kind: 'file', path: imgRawUrl, name: imgFileName, title: imgFileName }),
            });
          }
          if (useShare) {
            items.push({
              id: 'share',
              icon: 'share',
              label: tr('action_share_dots'),
              hint: 'Android',
              onClick: () => shareArtifactUrl(imgDlUrl, imgFileName, 'image/*'),
            });
          }
          items.push({
            id: 'save',
            icon: 'download',
            label: tr('action_save_device'),
            onClick: () => saveArtifactUrl(imgDlUrl, imgFileName, 'image/*'),
          });
          if (tab.url && typeof showLightbox === 'function') {
            items.push({ sep: true });
            items.push({
              id: 'expand',
              icon: 'maximize',
              label: tr('action_expand'),
              onClick: () => showLightbox(tab.url, { title: tab.title, downloadUrl: imgDlUrl, rawUrl: imgRawUrl, downloadName: imgFileName }),
            });
          }
          openCardMenu($('wsImgMoreBtn'), items);
        };
      }
      if (tab.url && $('wsImgStage') && $('wsImgView') && typeof attachImagePanZoom === 'function') {
        const pz = attachImagePanZoom($('wsImgStage'), $('wsImgView'), { pctEl: $('wsImgZoomReset') });
        if ($('wsImgZoomIn')) $('wsImgZoomIn').onclick = () => pz.zoomBy(1.5);
        if ($('wsImgZoomOut')) $('wsImgZoomOut').onclick = () => pz.zoomBy(1 / 1.5);
        if ($('wsImgZoomReset')) $('wsImgZoomReset').onclick = () => pz.reset();
        if ($('wsImgFullscreen')) $('wsImgFullscreen').onclick = () => {
          if (typeof showLightbox === 'function') {
            showLightbox(tab.url, { title: tab.title, downloadUrl: imgDlUrl, rawUrl: imgRawUrl, downloadName: imgFileName });
          }
        };
      }
      if ($('btnWsGoPin')) $('btnWsGoPin').onclick = () => {
        sendPrompt(tab.goPrompt, { interrupt: true });
      };
    } else if (tab.kind === 'linux_edit') {
      const lang = tab.lang || guessCodeLang(tab.name || tab.path);
      const isMd = typeof isMarkdownFile === 'function' && isMarkdownFile(tab.name || tab.path);
      const isEditing = !!tab.editing;
      const mdMode = isMd ? (tab.viewMode === 'source' ? 'source' : 'preview') : 'source';
      prev.innerHTML = `
        <div class="card-header" style="gap:6px;flex-wrap:wrap">
          <span class="muted" style="font-family:var(--font-mono);font-size:11.5px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;flex:1">${esc(tab.path || tab.title)}</span>
          <div style="display:inline-flex;gap:4px;flex-shrink:0;flex-wrap:wrap">
            <div class="ws-seg">
              ${isMd
                ? `<button type="button" class="${!isEditing && mdMode === 'preview' ? 'active' : ''}" id="btnWsLinuxPreview">👁 ${esc(tr('md_preview'))}</button>
                   <button type="button" class="${!isEditing && mdMode === 'source' ? 'active' : ''}" id="btnWsLinuxView">&lt;/&gt; ${esc(tr('md_source'))}</button>`
                : `<button type="button" class="${!isEditing ? 'active' : ''}" id="btnWsLinuxView">👁 View</button>`}
              <button type="button" class="${isEditing ? 'active' : ''}" id="btnWsLinuxEdit">✎ Edit</button>
            </div>
            ${isEditing ? `<button class="btn emerald" style="padding:4px 10px;font-size:11.5px" id="btnWsLinuxSave">💾 ${esc(tr('save'))}</button>` : ''}
            <a class="btn outline" style="padding:4px 9px;font-size:11.5px;text-decoration:none;display:inline-flex;align-items:center;gap:4px" href="${esc(tab.peerBase || '')}/ui/linux/fs/download?path=${encodeURIComponent(tab.path || '')}" download="${esc(tab.name || 'file')}">${uiIco('download', 12)}<span>${esc(tr('file_download'))}</span></a>
            <button class="btn outline" style="padding:4px 9px;font-size:11.5px" id="btnWsLinuxAsk">💬 Ask Agent</button>
          </div>
        </div>
        ${isEditing
          ? `<textarea class="ws-edit-area" id="wsLinuxEditor" spellcheck="false"></textarea>`
          : (isMd && mdMode === 'preview')
            ? `<div class="ws-md-preview md" id="wsMdPreviewBox">${renderMd(tab.content || '')}</div>`
            : `<div class="ws-code" id="wsCodeBox">${highlightCodeWithLines(tab.content || '', lang)}</div>`}
      `;
      if (!isEditing && isMd && mdMode === 'preview' && typeof renderMermaidCards === 'function') {
        renderMermaidCards($('wsMdPreviewBox'));
      }
      if ($('btnWsLinuxPreview')) $('btnWsLinuxPreview').onclick = () => {
        const ed = $('wsLinuxEditor');
        if (ed) tab.content = ed.value;
        tab.editing = false;
        tab.viewMode = 'preview';
        renderWsActiveBody();
      };
      $('btnWsLinuxView').onclick = () => {
        const ed = $('wsLinuxEditor');
        if (ed) tab.content = ed.value;
        tab.editing = false;
        if (isMd) tab.viewMode = 'source';
        renderWsActiveBody();
      };
      $('btnWsLinuxEdit').onclick = () => {
        tab.editing = true;
        renderWsActiveBody();
      };
      if (isEditing) {
        const ed = $('wsLinuxEditor');
        ed.value = tab.content || '';
        const doSave = async () => {
          const btn = $('btnWsLinuxSave');
          if (btn) btn.textContent = 'Saving...';
          try {
            const r = await api(`${tab.peerBase || ''}/ui/linux/fs/write`, {
              method: 'POST',
              body: JSON.stringify({ path: tab.path, content: ed.value }),
            });
            tab.content = ed.value;
            if (btn) btn.textContent = r.ok ? tr('file_saved') : tr('request_failed');
            setTimeout(() => { if ($('btnWsLinuxSave')) $('btnWsLinuxSave').textContent = '💾 ' + tr('save'); }, 1400);
          } catch (_) {
            if (btn) btn.textContent = 'Error';
          }
        };
        $('btnWsLinuxSave').onclick = doSave;
        ed.addEventListener('keydown', (ev) => {
          if ((ev.ctrlKey || ev.metaKey) && ev.key.toLowerCase() === 's') {
            ev.preventDefault();
            doSave();
          } else if (ev.key === 'Tab') {
            ev.preventDefault();
            const s = ed.selectionStart, e = ed.selectionEnd;
            ed.value = ed.value.slice(0, s) + '  ' + ed.value.slice(e);
            ed.selectionStart = ed.selectionEnd = s + 2;
          }
        });
      }
      $('btnWsLinuxAsk').onclick = () => {
        chatInput.value = (chatInput.value ? chatInput.value + ' ' : '') + `\`${tab.path}\` `;
        chatInput.dispatchEvent(new Event('input'));
        chatInput.focus();
      };
    } else if (tab.kind === 'htmlapp') {
      if (tab.mode === 'live') {
        const aspect = htmlAppAspectMode === 'fit' ? 'fit' : 'phone';
        prev.innerHTML = `
          <div class="ws-app-bar">
            <div class="seg-toggle" role="radiogroup" style="min-width:155px">
              <button type="button" class="seg-toggle-btn ${aspect === 'phone' ? 'active' : ''}" data-app-aspect="phone" aria-pressed="${aspect === 'phone' ? 'true' : 'false'}">${esc(tr('app_aspect_phone'))}</button>
              <button type="button" class="seg-toggle-btn ${aspect === 'fit' ? 'active' : ''}" data-app-aspect="fit" aria-pressed="${aspect === 'fit' ? 'true' : 'false'}">${esc(tr('app_aspect_fit'))}</button>
            </div>
            <div style="display:inline-flex;align-items:center;gap:6px;flex-wrap:wrap">
              <button type="button" class="refresh-circle-btn" id="btnWsAppReload" title="${esc(tr('refresh'))}" aria-label="${esc(tr('refresh'))}">
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M21 12a9 9 0 0 0-9-9 9.75 9.75 0 0 0-6.74 2.74L3 8"/><path d="M3 3v5h5"/><path d="M3 12a9 9 0 0 0 9 9 9.75 9.75 0 0 0 6.74-2.74L21 16"/><path d="M16 16h5v5"/></svg>
              </button>
              <button type="button" class="btn outline" style="padding:5px 9px;font-size:11.5px" id="btnWsAppSource">&lt;/&gt; ${esc(tr('app_view_source'))}</button>
              <button type="button" class="btn outline" style="padding:5px 9px;font-size:11.5px" id="btnWsAppSendToPhone">📱 ${esc(tr('app_send_to_phone'))}</button>
              <button type="button" class="btn outline" style="padding:5px 9px;font-size:11.5px;color:var(--red);border-color:rgba(239,68,68,0.4)" id="btnWsAppStopPhone">${esc(tr('app_stop'))}</button>
            </div>
          </div>
          <div class="ws-app-stage ${aspect}">
            <iframe id="wsHtmlAppFrame" class="ws-app-frame ${aspect}" allow="autoplay; microphone; camera"></iframe>
          </div>
        `;
        const fr = $('wsHtmlAppFrame');
        if (fr) fr.srcdoc = tab.srcdoc || '';
        prev.querySelectorAll('[data-app-aspect]').forEach((b) => {
          b.onclick = () => {
            htmlAppAspectMode = b.dataset.appAspect === 'fit' ? 'fit' : 'phone';
            renderWsActiveBody();
          };
        });
        if ($('btnWsAppReload')) $('btnWsAppReload').onclick = async () => {
          const btn = $('btnWsAppReload');
          if (btn) { btn.disabled = true; btn.classList.add('spinning'); }
          try {
            const fresh = await fetchHtmlAppSrcdoc({ url: tab.appUrl, updated_at_ms: Date.now() }, true, tab.peerBase || '');
            if (fresh != null) {
              tab.srcdoc = fresh;
              if ($('wsHtmlAppFrame')) $('wsHtmlAppFrame').srcdoc = fresh;
            }
          } catch (_) {
          } finally {
            if ($('btnWsAppReload')) {
              $('btnWsAppReload').disabled = false;
              $('btnWsAppReload').classList.remove('spinning');
            }
          }
        };
        if ($('btnWsAppSource')) $('btnWsAppSource').onclick = () => {
          if (tab.appUrl && typeof openSharedSource === 'function') {
            openSharedSource(tab.appUrl, `${tab.appId || 'app'}.html`);
          }
        };
        if ($('btnWsAppSendToPhone')) $('btnWsAppSendToPhone').onclick = async () => {
          if (tab.peerBase) {
            try {
              await api(`${tab.peerBase}/ui/apps/show`, {
                method: 'POST',
                body: JSON.stringify({ id: tab.appId, fullscreen: true, host: 'phone' }),
              });
            } catch (_) {}
            closeHtmlAppOverlay(false);
          } else {
            launchHtmlApp(tab.appId, 'phone');
          }
        };
        if ($('btnWsAppStopPhone')) $('btnWsAppStopPhone').onclick = () => {
          closeHtmlAppOverlay(true);
        };
      } else {
        const isPhoneHost = !tab.appHost || tab.appHost === 'phone';
        const hostLabel = isPhoneHost ? tr('app_running_on_phone') : tr('app_running_on_other_browser');
        if (isPhoneHost) {
          prev.innerHTML = `
            <div class="ws-app-standby is-mirror" id="wsAppStandby">
              <div class="ws-app-mirror-badge" id="wsAppMirrorBadge">
                <span class="mirror-dot"></span>
                <span>${esc(tr('app_mirror_live'))}</span>
              </div>
              <img id="wsAppMirrorImg" class="ws-app-mirror-img" alt="${esc(tab.appTitle || tab.appId)}" style="display:none" />
              <div class="ws-app-mirror-fallback" id="wsAppMirrorFallback">
                <div class="ws-app-standby-icon">📱</div>
                <span id="wsAppMirrorStatus">${esc(tr('app_mirror_loading'))}</span>
              </div>
              <div class="ws-app-floating-bar" id="wsAppFloatingBar">
                <div class="ws-app-floating-head">
                  <span class="ws-app-floating-title">${esc(tab.appTitle || tab.appId)}</span>
                  <span class="pill ok" style="flex-shrink:0">${esc(hostLabel)}</span>
                </div>
                <p class="ws-app-floating-note">${esc(tr('app_exclusive_note'))}</p>
                <div class="ws-app-floating-actions">
                  <button type="button" class="btn cyan" id="btnWsAppTakeover">▶ ${esc(tr('app_takeover_here'))}</button>
                  <button type="button" class="btn outline" id="btnWsAppSource">&lt;/&gt; ${esc(tr('app_view_source'))}</button>
                  <button type="button" class="btn outline" style="color:#fca5a5;border-color:rgba(248,113,113,0.45)" id="btnWsAppStopPhone">${esc(tr('app_stop_on_phone'))}</button>
                </div>
              </div>
            </div>
          `;
        } else {
          prev.innerHTML = `
            <div class="ws-app-standby" id="wsAppStandby">
              <div class="ws-app-standby-icon">🖥️</div>
              <div class="ws-app-standby-title">${esc(tab.appTitle || tab.appId)}</div>
              <span class="pill ok">${esc(hostLabel)}</span>
              <p class="muted ws-app-standby-desc">${esc(tr('app_exclusive_note'))}</p>
              <div class="ws-app-standby-actions">
                <button type="button" class="btn cyan" id="btnWsAppTakeover">▶ ${esc(tr('app_takeover_here'))}</button>
                <button type="button" class="btn outline" id="btnWsAppSource">&lt;/&gt; ${esc(tr('app_view_source'))}</button>
                <button type="button" class="btn outline" style="color:var(--red);border-color:rgba(239,68,68,0.4)" id="btnWsAppStopPhone">${esc(tr('app_stop'))}</button>
              </div>
            </div>
          `;
        }
        if ($('btnWsAppTakeover')) $('btnWsAppTakeover').onclick = async () => {
          stopStandbyMirrorLoop();
          const btn = $('btnWsAppTakeover');
          if (btn) btn.disabled = true;
          try { await launchHtmlApp(tab.appId, getAppHostId()); } catch (_) {}
          if (btn) btn.disabled = false;
        };
        if ($('btnWsAppSource')) $('btnWsAppSource').onclick = () => {
          if (tab.appUrl && typeof openSharedSource === 'function') {
            openSharedSource(tab.appUrl, `${tab.appId || 'app'}.html`);
          }
        };
        if ($('btnWsAppStopPhone')) $('btnWsAppStopPhone').onclick = () => {
          stopStandbyMirrorLoop();
          closeHtmlAppOverlay(true);
        };
        if (isPhoneHost && mapOpen) {
          startStandbyMirrorLoop(tab.id, tab.peerBase || '');
        }
      }
    } else if (tab.kind === 'port_preview') {
      const pBase = tab.peerBase || '';
      const baseSrc = `${pBase}/proxy/${tab.port}${tab.subPath || '/'}`;
      prev.innerHTML = `
        <div style="display:flex;gap:6px;align-items:center">
          <span class="pill info" style="font-size:11px;flex-shrink:0">:${tab.port}</span>
          <input class="field" id="wsPortPathInput" value="${esc(tab.subPath || '/')}" style="padding:5px 8px;font-size:12px;font-family:var(--font-mono);flex:1" />
          <button class="btn outline" style="padding:4px 9px;font-size:11.5px" id="btnWsPortReload">↻ Reload</button>
          <a class="btn outline" style="padding:4px 9px;font-size:11.5px;text-decoration:none" href="${esc(baseSrc)}" target="_blank">↗ New Tab</a>
        </div>
        <iframe id="wsPortFrame" src="${esc(baseSrc)}" style="flex:1;min-height:0;width:100%;border:1px solid var(--border);border-radius:10px;background:#fff"></iframe>
      `;
      const reloadPort = () => {
        let sp = ($('wsPortPathInput')?.value || '/').trim();
        if (!sp.startsWith('/')) sp = '/' + sp;
        tab.subPath = sp;
        const fr = $('wsPortFrame');
        if (fr) fr.src = `${pBase}/proxy/${tab.port}${sp}`;
      };
      $('btnWsPortReload').onclick = reloadPort;
      $('wsPortPathInput').addEventListener('keydown', (ev) => { if (ev.key === 'Enter') reloadPort(); });
    } else {
      const content = tab.content || '';
      const ready = !tab.loading && !tab.loadError;
      const isMd = typeof isMarkdownFile === 'function' && isMarkdownFile(tab.title || tab.subtitle);
      const mdMode = isMd ? (tab.viewMode === 'source' ? 'source' : 'preview') : 'source';
      // Avoid building thousands of highlighted DOM nodes for large generated files.
      const plain = content.length > 256 * 1024 || (content.match(/\n/g) || []).length > 4000;
      prev.innerHTML = `
        <div class="card-header" style="gap:6px">
          <span class="file-card-name" title="${esc(tab.subtitle || tab.title)}" style="flex:1;min-width:0">${esc(tab.subtitle || tab.title)}</span>
          ${ready && isMd ? `<div class="ws-seg">
            <button type="button" class="${mdMode === 'preview' ? 'active' : ''}" id="btnWsCodeMdPreview">👁 ${esc(tr('md_preview'))}</button>
            <button type="button" class="${mdMode === 'source' ? 'active' : ''}" id="btnWsCodeMdSource">&lt;/&gt; ${esc(tr('md_source'))}</button>
          </div>` : ''}
          ${ready ? `<button class="btn outline" style="padding:4px 9px;font-size:11.5px" id="btnWsCopyCode">${esc(tr('copy'))}</button>` : ''}
          ${tab.sourceUrl ? `<a class="source-download" href="${esc(tab.sourceUrl)}" download="${esc(tab.title)}" title="${esc(tr('file_download'))}" aria-label="${esc(tr('file_download'))}">
            <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true"><path d="M12 3v12m-5-5 5 5 5-5M4 16v5h16v-5"/></svg>
          </a>` : ''}
        </div>
        ${tab.loading ? `<p role="status" class="muted">${esc(tr('loading'))}</p>`
          : tab.loadError ? `<p role="alert" class="muted">${esc(tr('file_read_failed'))}</p>
            <button class="btn outline" id="retrySource">${esc(tr('retry_file'))}</button>`
          : (isMd && mdMode === 'preview') ? `<div class="ws-md-preview md" id="wsMdPreviewBox">${renderMd(content)}</div>`
          : plain ? '<pre class="ws-code" id="wsCodeBox"></pre>'
          : `<div class="ws-code" id="wsCodeBox">${highlightCodeWithLines(content, tab.lang || 'js')}</div>`}
      `;
      if (ready && isMd && mdMode === 'preview' && typeof renderMermaidCards === 'function') {
        renderMermaidCards($('wsMdPreviewBox'));
      }
      if ($('btnWsCodeMdPreview')) $('btnWsCodeMdPreview').onclick = () => {
        tab.viewMode = 'preview';
        renderWsActiveBody();
      };
      if ($('btnWsCodeMdSource')) $('btnWsCodeMdSource').onclick = () => {
        tab.viewMode = 'source';
        renderWsActiveBody();
      };
      if (ready && plain && !(isMd && mdMode === 'preview')) $('wsCodeBox').textContent = content;
      if ($('retrySource')) $('retrySource').onclick = () => openSharedSource(tab.sourceUrl, tab.title);
      const copy = $('btnWsCopyCode');
      if (copy) copy.onclick = async () => {
        try {
          await navigator.clipboard.writeText(content);
          copy.textContent = tr('copied');
        } catch (_) { copy.textContent = tr('copy_failed'); }
        setTimeout(() => { copy.textContent = tr('copy'); }, 1400);
      };
    }
  }

  async function openSharedSource(url, filename) {
    const id = `source:${url}`;
    const existing = wsTabs.find(tab => tab.id === id);
    if (existing && !existing.loadError) {
      openWorkspaceTab(existing);
      return;
    }
    openWorkspaceTab({ id, title: filename, kind: 'code', sourceUrl: url,
      lang: guessCodeLang(filename), loading: true, loadError: false });
    const tab = wsTabs.find(t => t.id === id);
    try {
      const response = await fetch(url);
      if (!response.ok) throw new Error('file_unavailable');
      const text = await response.text();
      if (text.includes('\0')) throw new Error('binary_file');
      tab.content = text;
    } catch (_) {
      tab.loadError = true;
    } finally {
      tab.loading = false;
      if (mapOpen && activeWsTab === id && wsTabs.includes(tab)) renderWsActiveBody();
    }
  }

  function selectWorkspaceTab(id) {
    activeWsTab = id;
    renderWsTabs();
    renderWsActiveBody();
  }

  function openWorkspaceTab(tabDef) {
    const isMobile = window.innerWidth < 900;
    const existing = wsTabs.find((t) => t.id === tabDef.id);
    if (existing) {
      Object.assign(existing, tabDef);
    } else {
      wsTabs.push(tabDef);
      const maxTabs = isMobile ? 3 : 8;
      if (wsTabs.length > maxTabs) {
        wsTabs.shift();
      }
    }
    activeWsTab = tabDef.id;
    if (!mapOpen) {
      setMapOpen(true);
    } else {
      renderWsTabs();
      renderWsActiveBody();
    }
  }

  function closeWorkspaceTab(id, opts = {}) {
    const idx = wsTabs.findIndex((t) => t.id === id);
    if (idx < 0) return;
    const removed = wsTabs[idx];
    if (removed && removed.kind === 'htmlapp' && !opts.fromServerSync) {
      if (removed.mode === 'live' && removed.peerBase) {
        activePeerAppContext = null;
        activeAppSig = '';
        activeAppOwnedByMe = false;
        api(`${removed.peerBase}/ui/apps/hide`, { method: 'POST', body: JSON.stringify({ host: removed.appHost }) }).catch(() => {});
      } else if (removed.mode === 'live' && typeof getAppHostId === 'function' && removed.appHost === getAppHostId()) {
        activeAppSig = '';
        activeAppOwnedByMe = false;
        api('/ui/apps/hide', { method: 'POST', body: JSON.stringify({ host: removed.appHost }) }).catch(() => {});
      } else if (removed.appSig) {
        dismissedDesktopAppSig = removed.appSig;
      }
    }
    wsTabs.splice(idx, 1);
    if (!wsTabs.length) {
      stopStandbyMirrorLoop();
      activeWsTab = '';
      if ($('wsBodyPreview')) {
        $('wsBodyPreview').classList.remove('active');
        $('wsBodyPreview').innerHTML = '';
      }
      setMapOpen(false);
      return;
    }
    if (activeWsTab === id) {
      activeWsTab = wsTabs[Math.max(0, idx - 1)]?.id || wsTabs[0].id;
    }
    renderWsTabs();
    renderWsActiveBody();
  }

  async function loadLinuxFiles() {
    const list = $('wsLinuxFilesList');
    if (!list) return;
    const base = wsApiBase();
    list.innerHTML = `<p class="muted">${esc(tr('loading'))}</p>`;
    try {
      const res = await api(`${base}/ui/linux/fs/list?path=${encodeURIComponent(wsLinuxCurPath || '')}`);
      if (wsApiBase() !== base) return;
      if (!res || !res.ok) {
        list.innerHTML = `<p class="muted" style="color:var(--amber)">${esc(res?.error || 'Linux VM unavailable')}</p>`;
        return;
      }
      wsLinuxCurPath = res.path || '';
      wsLinuxParentPath = res.parent || '/';
      if ($('wsLinuxPathBar')) $('wsLinuxPathBar').textContent = wsLinuxCurPath;
      const entries = res.entries || [];
      if (!entries.length) {
        list.innerHTML = `<p class="muted">(empty directory)</p>`;
        return;
      }
      list.innerHTML = entries.map((e) => `
        <div class="ws-file-item" data-lpath="${esc(e.path)}" data-ldir="${e.is_dir ? '1' : '0'}" data-lname="${esc(e.name)}">
          <div style="min-width:0;flex:1">
            <div style="font-family:var(--font-mono);font-size:12.5px;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">${e.is_dir ? '📁' : '📄'} ${esc(e.name)}</div>
          </div>
          <div style="display:inline-flex;gap:4px;align-items:center;flex-shrink:0">
            ${e.is_dir ? '' : `<span class="pill info" style="font-size:10px">${e.size >= 1024 ? (Math.round(e.size / 102.4) / 10) + ' KB' : e.size + ' B'}</span>`}
            <button type="button" class="icon-btn ghost ico-send" style="width:24px;height:24px" data-lsend="${esc(e.path)}" data-lsend-dir="${e.is_dir ? '1' : '0'}" title="${esc(tr('creations_send_peer'))}">${uiIco('send', 13)}</button>
            <button type="button" class="icon-btn ghost ico-dl" style="width:24px;height:24px" data-ldl="${esc(e.path)}" data-ldl-dir="${e.is_dir ? '1' : '0'}" title="${esc(e.is_dir ? tr('creations_download_zip') : tr('creations_download'))}">${uiIco('download', 13)}</button>
            <button type="button" class="icon-btn ghost ico-del" style="width:24px;height:24px" data-ldel="${esc(e.path)}" title="${esc(tr('delete'))}">${uiIco('trash', 13)}</button>
          </div>
        </div>
      `).join('');
      list.querySelectorAll('[data-lpath]').forEach((el) => {
        el.onclick = async (ev) => {
          const lsendBtn = ev.target.closest('[data-lsend]');
          if (lsendBtn) {
            ev.stopPropagation();
            const lp = lsendBtn.dataset.lsend;
            const ln = lp.split('/').filter(Boolean).pop() || lp;
            openCreationTransferModal({ kind: 'linux', path: lp, title: ln, isDir: lsendBtn.dataset.lsendDir === '1' });
            return;
          }
          const ldlBtn = ev.target.closest('[data-ldl]');
          if (ldlBtn) {
            ev.stopPropagation();
            const lp = ldlBtn.dataset.ldl;
            const ln = lp.split('/').filter(Boolean).pop() || 'file';
            const isDir = ldlBtn.dataset.ldlDir === '1';
            downloadCreation('linux', { path: lp, bundle: isDir ? '1' : '0' }, isDir ? `${ln}.zip` : ln);
            return;
          }
          const ldelBtn = ev.target.closest('[data-ldel]');
          if (ldelBtn) {
            ev.stopPropagation();
            if (!(await confirmDelete(ldelBtn.dataset.ldel))) return;
            await api(`${base}/ui/linux/fs/delete`, { method: 'POST', body: JSON.stringify({ path: ldelBtn.dataset.ldel }) });
            loadLinuxFiles();
            return;
          }
          const p = el.dataset.lpath;
          const name = el.dataset.lname || p.split('/').pop();
          if (el.dataset.ldir === '1') {
            wsLinuxCurPath = p;
            loadLinuxFiles();
            return;
          }
          const r = await api(`${base}/ui/linux/fs/read?path=${encodeURIComponent(p)}`);
          if (!r || !r.ok) {
            await uiAlert(r?.error || tr('file_read_failed'));
            return;
          }
          if (r.binary) {
            if ((r.mime || '').startsWith('image/')) {
              openWorkspaceTab({
                id: `lf_${base}_${p}`,
                title: `🖼 ${name}`,
                subtitle: p,
                kind: 'image',
                url: `data:${r.mime};base64,${r.data_b64}`,
                downloadUrl: `${base}/ui/linux/fs/download?path=${encodeURIComponent(p)}`,
                downloadName: name,
              });
            } else {
              window.open(`${base}/ui/linux/fs/download?path=${encodeURIComponent(p)}`, '_blank');
            }
          } else {
            openWorkspaceTab({
              id: `lf_${base}_${p}`,
              title: `📝 ${name}`,
              name,
              path: p,
              peerBase: base,
              kind: 'linux_edit',
              content: r.content || '',
            });
          }
        };
      });
    } catch (err) {
      list.innerHTML = `<p class="muted" style="color:var(--red)">${esc(err.message || err)}</p>`;
    }
  }

  async function openLinuxDirInWorkspace(dirPath, peer) {
    if (peer !== undefined) await focusDevice(peer);
    wsLinuxCurPath = String(dirPath || '').trim() || '~';
    openToolTab('linux_files');
  }

  async function openAndroidAppSource(appMeta, peer) {
    if (!appMeta || !appMeta.id) return;
    const base = peer === undefined ? wsApiBase() : (peer ? peerApiPrefix(peer.id) : '');
    const appDir = String(appMeta.dir || `~/apps/${appMeta.id}`).replace(/\/+$/, '');
    const entryRel = String(appMeta.entry_source || appMeta.android?.entry_source || '').trim();
    if (entryRel) {
      const fullPath = (entryRel.startsWith('/') || entryRel.startsWith('~'))
        ? entryRel
        : `${appDir}/${entryRel.replace(/^\/+/, '')}`;
      try {
        const r = await api(`${base}/ui/linux/fs/read?path=${encodeURIComponent(fullPath)}`);
        if (r && r.ok && !r.binary) {
          const name = r.name || fullPath.split('/').pop() || entryRel;
          openWorkspaceTab({
            id: `lf_${base}_${r.path || fullPath}`,
            title: `📝 ${name}`,
            name,
            path: r.path || fullPath,
            peerBase: base,
            kind: 'linux_edit',
            content: r.content || '',
          });
          return;
        }
      } catch (_) {}
    }
    await openLinuxDirInWorkspace(appDir, peer);
  }

  function buildAppOverflowMenuItems(a, opts = {}) {
    const appId = a.id;
    const title = a.title || appId;
    const isAndroid = a.kind === 'android' || !!(a.android && a.android.package_name);
    const isPkg = !!a.packaged || isAndroid;
    const hasApk = !!a.has_apk;
    const base = opts.base != null ? opts.base : wsApiBase();
    const reqs = a.requirements || {};
    const hasReqs = !!((reqs.pip && reqs.pip.length) || (reqs.apt && reqs.apt.length) || (reqs.npm && reqs.npm.length));
    const exportSrcUrl = `${base}/ui/creations/export?${new URLSearchParams({ kind: 'app', id: appId }).toString()}`;
    const exportApkUrl = `${base}/ui/creations/export?${new URLSearchParams({ kind: 'app', id: appId, format: 'apk' }).toString()}`;
    const items = [];

    if (typeof openCreationTransferModal === 'function') {
      items.push({
        id: 'send_peer',
        icon: 'send',
        label: tr('action_send_peer_dots'),
        hint: 'me.me',
        onClick: () => openCreationTransferModal({
          kind: 'app',
          id: appId,
          title,
          packaged: isPkg,
          has_requirements: isAndroid ? true : hasReqs,
          sourcePeer: opts.peer,
        }),
      });
    }

    if (isAndroid) {
      if (typeof hasNativeShare === 'function' && hasNativeShare()) {
        items.push({
          id: 'share',
          icon: 'share',
          label: tr('action_share_source_dots'),
          hint: 'Android',
          onClick: () => shareArtifactUrl(exportSrcUrl, `${appId}.mtapp.zip`, 'application/zip'),
        });
      }
      items.push({
        id: 'save',
        icon: 'download',
        label: tr('action_save_source'),
        hint: '.mtapp.zip',
        onClick: () => downloadCreation('app', { id: appId }, `${appId}.mtapp.zip`, base),
      });
      if (hasApk) {
        if (typeof hasNativeShare === 'function' && hasNativeShare()) {
          items.push({
            id: 'share_apk',
            icon: 'share',
            label: tr('action_share_apk_dots'),
            hint: 'Android',
            onClick: () => shareArtifactUrl(exportApkUrl, `${appId}.apk`, 'application/vnd.android.package-archive'),
          });
        }
        items.push({
          id: 'save_apk',
          icon: 'download',
          label: tr('action_save_apk'),
          hint: '.apk',
          onClick: () => downloadCreation('app', { id: appId, format: 'apk' }, `${appId}.apk`, base),
        });
      }
      items.push({ sep: true });
      items.push({
        id: 'open_linux_files',
        icon: 'folder',
        label: tr('action_open_linux_files'),
        hint: `~/apps/${appId}`,
        onClick: () => openLinuxDirInWorkspace(a.dir || `~/apps/${appId}`, opts.peer),
      });
    } else {
      const dlName = isPkg ? `${appId}.mtapp.zip` : `${appId}.html`;
      const dlMime = isPkg ? 'application/zip' : 'text/html';
      if (typeof hasNativeShare === 'function' && hasNativeShare()) {
        items.push({
          id: 'share',
          icon: 'share',
          label: tr('action_share_dots'),
          hint: 'Android',
          onClick: () => shareArtifactUrl(exportSrcUrl, dlName, dlMime),
        });
      }
      items.push({
        id: 'save',
        icon: 'download',
        label: tr('action_save_device'),
        hint: isPkg ? '.mtapp.zip' : '.html',
        onClick: () => downloadCreation('app', { id: appId }, dlName, base),
      });
      if (a.has_backend) {
        items.push({ sep: true });
        items.push({
          id: 'logs',
          icon: 'terminal',
          label: tr('action_view_logs'),
          onClick: async () => {
            const r = await api(`${base}/ui/apps/logs?id=${encodeURIComponent(appId)}&lines=120`);
            if (typeof openWorkspaceTab === 'function') {
              openWorkspaceTab({
                id: `applog_${base}_${appId}`,
                title: `${appId} logs`,
                subtitle: `~/apps/${appId}/.app.log`,
                kind: 'code',
                content: r?.logs || '(no logs yet)',
              });
            }
          },
        });
        if (a.backend_running) {
          items.push({
            id: 'stop',
            icon: 'pause',
            label: tr('action_stop_backend'),
            onClick: async () => {
              await api(`${base}/ui/apps/stop`, { method: 'POST', body: JSON.stringify({ id: appId }) });
              if (typeof opts.onAfterStop === 'function') opts.onAfterStop();
            },
          });
        }
      }
    }

    if (opts.inChat) {
      if (!isAndroid && !a.has_backend) items.push({ sep: true });
      items.push({
        id: 'manage_hub',
        icon: 'layers',
        label: tr('action_manage_hub'),
        onClick: () => {
          activeCreationsSubTab = 'apps';
          openToolTab('js_scripts');
        },
      });
    }

    if (typeof opts.onDelete === 'function') {
      items.push({ sep: true });
      items.push({
        id: 'delete',
        icon: 'trash',
        label: tr('delete'),
        danger: true,
        onClick: opts.onDelete,
      });
    }
    return items;
  }

  /* Unified Apps & Scripts Hub (Managed App Packages + HTML Apps, QuickJS, Event Triggers) */
  let activeCreationsSubTab = 'apps';
  let creationsCache = { js: [], triggers: [] };

  /* Apps of every paired device on one page. Lists are remembered so that apps on offline devices can still be found. */
  const APPS_CACHE_KEY = 'methings_apps_cache_v1';
  const APPS_CACHE_FIELDS = ['id', 'title', 'kind', 'version', 'description', 'packaged', 'port', 'has_backend',
    'updated_at_ms', 'size_bytes', 'package_name', 'dir', 'entry_source', 'has_apk'];
  let appsByDevice = {}; // { [deviceId]: { apps, loading, error, packagesOk, fetchedAt } }
  let appsHubQuery = '';
  let appsHubDevice = ''; // '' = all devices
  let appsHubOnlineSig = '';

  try {
    for (const [id, c] of Object.entries(JSON.parse(prefStorage()?.getItem(APPS_CACHE_KEY) || '{}'))) {
      if (Array.isArray(c?.apps)) appsByDevice[id] = { apps: c.apps, loading: false, error: '', packagesOk: true, fetchedAt: Number(c.at) || 0 };
    }
  } catch (_) {}

  function saveAppsCache() {
    const out = {};
    for (const d of hubDevices()) {
      const c = appsByDevice[d.id];
      // This device is always reachable, and its id is not unique across phones sharing a browser.
      if (!d.peer || !c?.apps?.length) continue;
      out[d.id] = { at: c.fetchedAt, apps: c.apps.slice(0, 200).map((a) => Object.fromEntries(APPS_CACHE_FIELDS.filter((k) => a[k] != null).map((k) => [k, a[k]]))) };
    }
    try { prefStorage()?.setItem(APPS_CACHE_KEY, JSON.stringify(out)); } catch (_) {}
  }

  function hubDevices() {
    const localName = (uiState?.status?.device_name || uiState?.peers?.local_device_name || '').trim() || tr('peer_local_this_device');
    const peers = Array.isArray(uiState?.peers?.peers) ? uiState.peers.peers : [];
    return [
      { id: 'local', name: localName, base: '', peer: null, online: true },
      ...peers.map((p) => ({
        id: p.id,
        name: p.name || p.handle || p.id,
        base: `/peer/${encodeURIComponent(p.id)}`,
        peer: p,
        online: p.online === true,
      })),
    ];
  }

  // The device that imports go to: the selected one, otherwise the one being chatted with.
  function hubImportDevice(devices = hubDevices()) {
    return devices.find((d) => d.id === (appsHubDevice || activeRemotePeer?.id || 'local')) || devices[0];
  }

  function hubVisibleApps(devices) {
    const words = appsHubQuery.toLowerCase().split(/\s+/).filter(Boolean);
    const rows = [];
    for (const dev of devices) {
      if (appsHubDevice && dev.id !== appsHubDevice) continue;
      const c = appsByDevice[dev.id];
      for (const app of c?.apps || []) {
        const text = [app.title, app.id, app.description, app.package_name, dev.name].join(' ').toLowerCase();
        if (words.every((w) => text.includes(w))) rows.push({ app, dev, stale: !dev.online || !!c.error });
      }
    }
    // Newest first, with copies of one app on several devices kept together.
    const newest = {};
    for (const { app } of rows) newest[app.id] = Math.max(newest[app.id] || 0, Number(app.updated_at_ms) || 0);
    return rows.sort((x, y) => (newest[y.app.id] - newest[x.app.id]) || x.app.id.localeCompare(y.app.id));
  }

  function renderAppsHubFilter() {
    const devices = hubDevices();
    if (appsHubDevice && !devices.some((d) => d.id === appsHubDevice)) appsHubDevice = '';
    const count = (d) => appsByDevice[d.id]?.apps?.length || 0;
    const total = devices.reduce((n, d) => n + count(d), 0);
    $('ctCntApps').textContent = String(total);
    $('appsHubFilter').hidden = activeCreationsSubTab !== 'apps';
    const importBtn = $('btnImportAppPkg');
    importBtn.style.display = activeCreationsSubTab === 'apps' ? '' : 'none';
    importBtn.title = tr('creations_import_pkg') + (devices.length > 1 ? ` → ${hubImportDevice(devices).name}` : '');
    const chips = $('appsHubDevices');
    chips.hidden = devices.length < 2;
    const incomplete = (d) => !!appsByDevice[d.id]?.error || appsByDevice[d.id]?.packagesOk === false;
    const chip = (id, name, n, dot) => `<button type="button" class="apps-dev-chip ${appsHubDevice === id ? 'active' : ''}" data-apps-dev="${esc(id)}" aria-pressed="${appsHubDevice === id}">${dot}<span>${esc(name)}</span><span class="ct-cnt">${n}</span></button>`;
    chips.innerHTML = chip('', tr('apps_all_devices'), total, '')
      + devices.map((d) => chip(d.id, d.name, count(d), `<span class="dev-dot ${!d.online ? 'offline' : (incomplete(d) ? 'warn' : 'online')}"></span>`)).join('');
    chips.querySelectorAll('[data-apps-dev]').forEach((b) => {
      b.onclick = () => { appsHubDevice = b.dataset.appsDev; renderCreationsTab(); };
    });
  }

  function hubDeviceNotesHtml(devices) {
    return devices.map((d) => {
      if (appsHubDevice && d.id !== appsHubDevice) return '';
      const c = appsByDevice[d.id];
      if (!c || c.loading) return d.online ? '' : hubNote(d, tr('apps_note_offline'));
      const when = c.fetchedAt ? new Date(c.fetchedAt).toLocaleString([], { dateStyle: 'short', timeStyle: 'short' }) : '';
      if (c.error === 'peer_scope_denied') return hubNote(d, tr('apps_note_scope'));
      if (!d.online || c.error) return hubNote(d, when ? tr('apps_note_cached', { when }) : tr('apps_note_offline'));
      if (!c.packagesOk) return hubNote(d, tr('apps_note_linux_asleep'), true);
      return '';
    }).join('');
  }

  function hubNote(d, text, wake = false) {
    return `<div class="apps-dev-note"><span><b>${esc(d.name)}</b> ${esc(text)}</span>${wake ? `<button type="button" class="btn outline" data-apps-wake="${esc(d.id)}">${esc(tr('apps_wake_btn'))}</button>` : ''}</div>`;
  }

  function bindHubDeviceNotes(list) {
    list.querySelectorAll('[data-apps-wake]').forEach((b) => {
      b.onclick = () => {
        const d = hubDevices().find((x) => x.id === b.dataset.appsWake);
        if (d) loadDeviceApps(d, { wake: true });
      };
    });
  }

  async function loadDeviceApps(dev, { wake = !dev.peer } = {}) {
    const prev = appsByDevice[dev.id] || { apps: [], packagesOk: true, fetchedAt: 0 };
    const entry = { ...prev, loading: true, error: '' };
    appsByDevice[dev.id] = entry;
    if (activeCreationsSubTab === 'apps') renderCreationsTab();
    let next;
    try {
      const res = await api(`${dev.base}/ui/apps${wake ? '' : '?wake=0'}`);
      if (!Array.isArray(res?.apps)) throw new Error(res?.error || 'invalid_apps');
      const packagesOk = res.packages_ok !== false;
      const ids = new Set(res.apps.map((a) => a.id));
      // While Linux sleeps only standalone apps are listed; keep the packages seen before.
      const kept = packagesOk ? [] : prev.apps.filter((a) => a.packaged && !ids.has(a.id)).map((a) => ({ ...a, backend_running: false }));
      next = { apps: [...res.apps, ...kept], error: '', packagesOk, fetchedAt: (kept.length && prev.fetchedAt) || Date.now() };
    } catch (e) {
      const error = e?.message || 'unreachable';
      next = { ...prev, apps: error === 'peer_scope_denied' ? [] : prev.apps, error };
    }
    // A newer request for the same device replaced this one.
    if (appsByDevice[dev.id] !== entry) return;
    appsByDevice[dev.id] = { ...next, loading: false };
    if (dev.peer) saveAppsCache();
    if (activeCreationsSubTab === 'apps') renderCreationsTab();
  }

  // Called when a paired device appears, disappears or changes its connection.
  function syncAppsHubDevices() {
    if (!mapOpen || activeWsTab !== 'js_scripts') return;
    const online = hubDevices().filter((d) => d.peer && d.online);
    const sig = online.map((d) => d.id).join();
    if (sig !== appsHubOnlineSig) {
      const before = appsHubOnlineSig.split(',');
      appsHubOnlineSig = sig;
      online.filter((d) => !before.includes(d.id)).forEach((d) => loadDeviceApps(d));
    }
    if (activeCreationsSubTab === 'apps') renderCreationsTab();
  }

  function creationExportUrl(kind, params = {}, base = wsApiBase()) {
    const qs = new URLSearchParams({ kind, ...params }).toString();
    return `${base}/ui/creations/export?${qs}`;
  }

  async function downloadCreation(kind, params = {}, fallbackName = 'export.bin', base = wsApiBase()) {
    const url = creationExportUrl(kind, params, base);
    const b = bridge();
    if (b && typeof b.saveUrl === 'function') {
      try { b.saveUrl(url, fallbackName, ''); return; } catch (_) {}
    }
    try {
      const resp = await fetch(url);
      if (!resp.ok) {
        let msg = `HTTP ${resp.status}`;
        try { const j = await resp.json(); if (j?.error) msg = j.error; } catch (_) {}
        await uiAlert(msg);
        return;
      }
      const blob = await resp.blob();
      const cd = resp.headers?.get?.('Content-Disposition') || '';
      const m = cd.match(/filename="?([^";]+)"?/i);
      const fname = (m && m[1]) || fallbackName;
      const objUrl = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = objUrl;
      a.download = fname;
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(() => { try { URL.revokeObjectURL(objUrl); } catch (_) {} }, 5000);
    } catch (e) {
      await uiAlert(e?.message || tr('request_failed'));
    }
  }

  async function showTransferResult(res, label, target) {
    const name = label + (res?.port > 0 ? ` (:${res.port})` : '');
    if (res.mode === 'handoff' && res.chat_dispatched === false) {
      await uiAlert(tr(res.session_title ? 'xfer_done_handoff_held' : 'xfer_done_handoff_busy', {
        name,
        target,
        error: res.chat_error || 'busy',
        chat: res.session_title || '',
      }));
    } else if (res.mode === 'handoff' && res.session_title) {
      await uiAlert(tr('xfer_done_handoff_chat', { name, target, chat: res.session_title }));
    } else {
      await uiAlert(tr(res.mode === 'install' ? 'xfer_done_install' : 'xfer_done_handoff', { name, target }));
    }
  }

  function peerBuildTrustText(trust, officialVersion = '') {
    const key = {
      checking: 'pupd_trust_checking',
      official: 'pupd_trust_official',
      prefer_official: 'pupd_trust_prefer_official',
      unlisted: 'pupd_trust_unlisted',
      offline: 'pupd_trust_offline',
    }[trust];
    return key ? tr(key, { ver: officialVersion }) : '';
  }
  const peerBuildNeedsConfirm = (trust) => trust === 'unlisted' || trust === 'offline';

  // Asks before a transfer between different versions which device to update, if any.
  function renderVersionMismatch({ ver, target, payload, label, send }) {
    const older = ver.relation === 'older';
    const warn = !older && peerBuildNeedsConfirm(ver.trust);
    const desc = !ver.can_update
      ? tr(older ? 'pupd_older_manual' : 'pupd_newer_manual', { target: target.name })
      : tr(older ? 'pupd_older_desc' : 'pupd_newer_desc', { target: target.name });
    openModal(`
      <h3>${esc(tr('pupd_mismatch_title'))}</h3>
      <div style="display:grid;grid-template-columns:1fr auto;gap:4px 12px;font-size:12.5px;margin-bottom:10px">
        <span>${esc(tr('xfer_this_device'))}</span><span style="font-family:var(--font-mono)">v${esc(ver.local_version)}</span>
        <span>${esc(target.name)}</span><span style="font-family:var(--font-mono)">v${esc(ver.peer_version)}</span>
      </div>
      <p class="muted" style="font-size:12.5px;line-height:1.5;margin:0 0 12px 0">${esc(desc)}</p>
      ${!older && ver.can_update ? `<p style="font-size:12px;line-height:1.5;margin:0 0 12px 0;color:var(${warn ? '--amber' : '--ink-muted'})">${esc(peerBuildTrustText(ver.trust))}</p>` : ''}
      <div style="display:flex;flex-direction:column;gap:8px">
        ${ver.can_update ? `<button type="button" class="btn ${warn ? 'amber' : 'emerald'} full" id="btnPupdUpdate">${esc(tr(older ? 'pupd_update_peer_btn' : 'pupd_update_self_btn', { target: target.name }))}</button>` : ''}
        <button type="button" class="btn outline full" id="btnPupdSendNow">${esc(tr('pupd_send_anyway_btn'))}</button>
        <button type="button" class="btn outline full" id="btnPupdCancel">${esc(tr('cancel'))}</button>
      </div>
    `);
    const buttons = () => ['btnPupdUpdate', 'btnPupdSendNow'].map((id) => $(id)).filter(Boolean);
    const run = async (btn, action) => {
      buttons().forEach((b) => { b.disabled = true; });
      const text = btn.textContent;
      btn.textContent = tr('processing');
      try {
        await action();
      } catch (e) {
        btn.textContent = text;
        buttons().forEach((b) => { b.disabled = false; });
        await uiAlert(peerUpdateErrorText(e?.message));
      }
    };
    $('btnPupdCancel').onclick = () => closeModal();
    $('btnPupdSendNow').onclick = (e) => run(e.currentTarget, send);
    if ($('btnPupdUpdate')) $('btnPupdUpdate').onclick = (e) => run(e.currentTarget, async () => {
      if (older) {
        const res = await checkedApi('/ui/peers/update_send', { ...payload, title: label });
        trackPeerUpdateSend(res.send);
      } else {
        await checkedApi('/ui/app_update/from_peer', { peer_id: target.id, allow_unverified: warn });
        closeModal();
        await pollOnce();
        if (uiState) renderQuickUpdatesModal(uiState);
      }
    });
  }

  function peerUpdateErrorText(code) {
    const known = {
      peer_unreachable: 'pupd_err_unreachable',
      update_in_progress: 'pupd_err_busy',
      offer_pending: 'pupd_err_busy',
      offer_declined: 'pupd_err_declined',
      offer_cancelled: 'pupd_err_cancelled',
      offer_expired: 'pupd_err_expired',
      peer_update_failed: 'pupd_err_failed',
      peer_update_timeout: 'pupd_err_failed',
    }[code];
    return known ? tr(known) : (code || tr('request_failed'));
  }

  // The transfer runs in the app itself, so closing this dialog does not stop it.
  let trackedPeerSendId = '';
  function trackPeerUpdateSend(send) {
    trackedPeerSendId = send.id;
    openModal(`
      <h3>${esc(tr('pupd_progress_title', { target: send.peer_name }))}</h3>
      <div class="muted" style="font-size:12px;font-family:var(--font-mono);margin-bottom:10px">${esc(send.title)}</div>
      <div id="pupdPhase" style="font-size:13px;line-height:1.5;margin-bottom:8px"></div>
      <div class="progress-bar" id="pupdBar" style="margin-bottom:10px"><div class="progress-fill" id="pupdFill"></div></div>
      <p class="muted" style="font-size:11.5px;line-height:1.5;margin:0 0 12px 0">${esc(tr('pupd_progress_hint'))}</p>
      <div class="btn-row">
        <button type="button" class="btn outline grow" id="btnPupdStop">${esc(tr('pupd_stop_btn'))}</button>
        <button type="button" class="btn cyan grow" id="btnPupdHide">${esc(tr('close'))}</button>
      </div>
    `, () => { trackedPeerSendId = ''; });
    $('btnPupdHide').onclick = () => closeModal();
    $('btnPupdStop').onclick = async (e) => {
      e.currentTarget.disabled = true;
      await api('/ui/peers/update_send/cancel', { method: 'POST', body: JSON.stringify({ id: send.id }) }).catch(() => {});
      closeModal();
    };
    renderPeerUpdateSend(send);
  }

  function renderPeerUpdateSend(send) {
    if (!$('pupdPhase')) return;
    const phaseKey = {
      offering: 'pupd_phase_offering',
      waiting_approval: 'pupd_phase_waiting',
      updating: 'pupd_phase_updating',
      restarting: 'pupd_phase_restarting',
      sending: 'pupd_phase_sending',
    }[send.phase];
    if (phaseKey) $('pupdPhase').textContent = tr(phaseKey, { target: send.peer_name });
    const measured = send.phase === 'updating';
    $('pupdBar').classList.toggle('indeterminate', !measured);
    $('pupdFill').style.width = measured ? `${Number(send.percent || 0)}%` : '';
    $('btnPupdStop').style.display = send.phase === 'sending' ? 'none' : '';
  }

  let shownPeerOfferId = '';
  let shownPeerOfferTrust = '';
  function renderPeerOffer(offer) {
    const trust = offer.trust || 'checking';
    const warn = peerBuildNeedsConfirm(trust);
    openModal(`
      <h3>${esc(tr('pupd_offer_title'))}</h3>
      <p style="font-size:13px;line-height:1.5;margin:0 0 10px 0">${esc(tr('pupd_offer_desc', { name: offer.peer_name }))}</p>
      <div style="display:grid;grid-template-columns:1fr auto;gap:4px 12px;font-size:12.5px;margin-bottom:10px">
        <span>${esc(tr('pupd_current_ver'))}</span><span style="font-family:var(--font-mono)">v${esc(uiState?.status?.app_version || '')}</span>
        <span>${esc(tr('pupd_new_ver'))}</span><span style="font-family:var(--font-mono)">v${esc((trust === 'prefer_official' && offer.official_version) || offer.version_name)}</span>
        <span>${esc(tr('pupd_size'))}</span><span style="font-family:var(--font-mono)">${Math.round(Number(offer.size_bytes || 0) / 1048576)} MB</span>
      </div>
      <p id="pupdOfferTrust" style="font-size:12px;line-height:1.5;margin:0 0 12px 0;color:var(${warn ? '--amber' : '--ink-muted'})">${esc(peerBuildTrustText(trust, offer.official_version))}</p>
      <p class="muted" style="font-size:11.5px;line-height:1.5;margin:0 0 12px 0">${esc(tr('pupd_offer_restart'))}</p>
      <div class="btn-row">
        <button type="button" class="btn outline grow" id="btnPupdDecline">${esc(tr('pupd_decline_btn'))}</button>
        <button type="button" class="btn ${warn ? 'amber' : 'emerald'} grow" id="btnPupdAccept" ${trust === 'checking' ? 'disabled' : ''}>${esc(tr(warn ? 'pupd_accept_unverified_btn' : 'pupd_accept_btn'))}</button>
      </div>
    `);
    $('btnPupdDecline').onclick = async () => {
      closeModal();
      await api('/ui/app_update/peer_offer/decline', { method: 'POST', body: JSON.stringify({ id: offer.id }) }).catch(() => {});
    };
    $('btnPupdAccept').onclick = async () => {
      const ab = uiState?.auto_blocker;
      if (bridge() && ab?.present && (ab.enabled || ab.blocking_unknown_apps)) {
        if (await uiConfirm(tr('ab_update_confirm'))) openAutoBlockerUi();
        return;
      }
      $('btnPupdAccept').disabled = true;
      try {
        await checkedApi('/ui/app_update/peer_offer/accept', { id: offer.id, allow_unverified: warn });
        closeModal();
        await pollOnce();
        if (uiState) renderQuickUpdatesModal(uiState);
      } catch (e) {
        closeModal();
        await uiAlert(peerUpdateErrorText(e?.message));
      }
    };
  }

  function syncPeerUpdate(st) {
    const offer = st?.peer_update?.incoming || null;
    if (offer) {
      const isNew = shownPeerOfferId !== offer.id;
      // Closing the dialog is not an answer, but it must not pop up again on every poll.
      if (isNew || (shownPeerOfferTrust !== offer.trust && $('pupdOfferTrust'))) {
        shownPeerOfferId = offer.id;
        shownPeerOfferTrust = offer.trust;
        renderPeerOffer(offer);
      }
    } else if (shownPeerOfferId) {
      shownPeerOfferId = '';
      if ($('pupdOfferTrust')) closeModal();
    }

    const send = st?.peer_update?.outgoing || null;
    if (!trackedPeerSendId || !send || send.id !== trackedPeerSendId) return;
    if (send.busy) {
      renderPeerUpdateSend(send);
      return;
    }
    closeModal();
    if (send.phase === 'done') showTransferResult(send.result || {}, send.title, send.peer_name);
    else if (send.phase === 'error') uiAlert(peerUpdateErrorText(send.error));
  }

  function openCreationTransferModal(item) {
    const box = $('modalBox');
    if (!box) return;
    const srcPeer = item.sourcePeer !== undefined ? item.sourcePeer : activeRemotePeer;
    const peers = (uiState?.peers?.peers || []).filter((p) => !srcPeer || p.id !== srcPeer.id);
    const targets = [];
    if (srcPeer) {
      targets.push({
        id: '__local__',
        name: uiState?.peers?.local_device_name || uiState?.status?.device_name || tr('xfer_this_device'),
        handle: uiState?.peers?.local_handle || 'local',
        scope: 'full',
        online: true,
        isLocal: true,
      });
    }
    peers.forEach((p) => targets.push(p));

    const isPackagedApp = item.kind === 'app' && !!item.packaged;
    const hasReqs = !!item.has_requirements;
    let selectedTargetId = targets[0]?.id || '';
    let selectedMode = (item.kind === 'linux' || hasReqs) ? 'handoff' : 'install';

    const renderModal = () => {
      const selTarget = targets.find((t) => t.id === selectedTargetId) || null;
      const canInstall = item.kind === 'file'
        ? !!selTarget
        : (item.kind !== 'linux' && selTarget && (selTarget.isLocal || selTarget.scope === 'full'));
      if (!canInstall) selectedMode = 'handoff';
      const installLabel = item.kind === 'file' ? tr('xfer_mode_file_direct') : tr('xfer_mode_install');
      box.innerHTML = `
        <div class="card-header">
          <span class="card-title" style="display:inline-flex;align-items:center;gap:6px">${uiIco('send', 15)}<span>${esc(tr('xfer_title'))}</span></span>
          <button type="button" class="icon-btn ghost" id="btnCloseXfer">✕</button>
        </div>
        <div class="muted" style="font-size:12px;font-family:var(--font-mono)">${esc(item.title || item.name || item.id || item.path)}</div>
        ${targets.length === 0 ? `<p class="muted" style="font-size:12.5px;line-height:1.5">${esc(tr('xfer_no_peers'))}</p>` : `
          <div style="font-size:11.5px;font-weight:700;color:var(--ink-muted)">${esc(tr('xfer_target_lbl'))}</div>
          <div class="xfer-peer-list">
            ${targets.map((t) => `
              <button type="button" class="xfer-peer-opt ${t.id === selectedTargetId ? 'selected' : ''}" data-xfer-peer="${esc(t.id)}">
                <span class="dot ${t.online === false ? 'err' : 'ok'}"></span>
                <span style="flex:1;min-width:0">
                  <div style="font-size:13px;font-weight:700">${esc(t.name)}${t.isLocal ? ` <span class="pill info" style="font-size:10px">${esc(tr('xfer_this_device'))}</span>` : ''}</div>
                  <div class="muted" style="font-size:11px;font-family:var(--font-mono)">@${esc(t.handle || t.id)} · ${esc(t.scope || 'safe')}</div>
                </span>
              </button>
            `).join('')}
          </div>
          <div style="font-size:11.5px;font-weight:700;color:var(--ink-muted)">${esc(tr('xfer_mode_lbl'))}</div>
          <div style="display:flex;flex-direction:column;gap:6px">
            ${canInstall ? `
              <label style="display:flex;align-items:center;gap:8px;font-size:12px;cursor:pointer">
                <input type="radio" name="xferMode" value="install" ${selectedMode === 'install' ? 'checked' : ''} />
                ${uiIco('bolt', 14)}
                <span>${esc(installLabel)}</span>
              </label>
            ` : ''}
            <label style="display:flex;align-items:center;gap:8px;font-size:12px;cursor:pointer">
              <input type="radio" name="xferMode" value="handoff" ${selectedMode === 'handoff' ? 'checked' : ''} />
              ${uiIco('bot', 14)}
              <span>${esc(tr('xfer_mode_handoff'))}</span>
            </label>
          </div>
          ${isPackagedApp ? `<div class="muted" style="font-size:11.5px;line-height:1.45">${esc(tr('xfer_mode_pkg_note'))}</div>` : ''}
          ${selectedMode === 'handoff' ? `
            <div style="font-size:11.5px;font-weight:700;color:var(--ink-muted)">${esc(tr('xfer_note_lbl'))}</div>
            <input class="field" id="xferNoteInput" placeholder="${esc(tr('xfer_note_ph'))}" style="font-size:12px" />
          ` : ''}
          <div class="btn-row" style="justify-content:flex-end;margin-top:4px">
            <button type="button" class="btn outline" id="btnCancelXfer">${esc(tr('cancel'))}</button>
            <button type="button" class="btn cyan ico-send" id="btnConfirmXfer">${uiIco('send', 13)}<span>${esc(tr('xfer_send_btn'))}</span></button>
          </div>
        `}
      `;
      const closeM = () => $('modalWrap').classList.remove('open');
      $('btnCloseXfer')?.addEventListener('click', closeM);
      $('btnCancelXfer')?.addEventListener('click', closeM);
      box.querySelectorAll('[data-xfer-peer]').forEach((b) => {
        b.onclick = () => { selectedTargetId = b.dataset.xferPeer; renderModal(); };
      });
      box.querySelectorAll('input[name="xferMode"]').forEach((r) => {
        r.onchange = () => { selectedMode = r.value; renderModal(); };
      });
      if ($('btnConfirmXfer')) $('btnConfirmXfer').onclick = async () => {
        const btn = $('btnConfirmXfer');
        const note = ($('xferNoteInput')?.value || '').trim();
        const label = item.title || item.name || item.id || item.path;
        const target = { id: selectedTargetId, name: selTarget?.name || selectedTargetId };
        const payload = {
          peer_id: selectedTargetId,
          source_peer_id: srcPeer ? srcPeer.id : '',
          kind: item.kind,
          id: item.id || '',
          name: item.name || '',
          path: item.path || '',
          title: item.title || item.name || item.id || '',
          mode: selectedMode,
          note,
        };
        btn.disabled = true;
        btn.textContent = tr('xfer_sending');
        const send = async () => {
          const res = await checkedApi('/ui/creations/transfer', payload);
          closeM();
          await showTransferResult(res, label, target.name);
          if (mapOpen && activeWsTab === 'js_scripts') loadJsScripts();
        };
        try {
          // A plain file works with any version.
          const needsCheck = target.id !== '__local__' && !(item.kind === 'file' && selectedMode === 'install');
          const ver = needsCheck ? await api('/ui/peers/version_check', { method: 'POST', body: JSON.stringify({ id: target.id }) }).catch(() => null) : null;
          if (ver?.relation === 'older' || ver?.relation === 'newer') {
            renderVersionMismatch({ ver, target, payload, label, send });
          } else {
            await send();
          }
        } catch (e) {
          btn.disabled = false;
          btn.innerHTML = `${uiIco('send', 13)}<span>${esc(tr('xfer_send_btn'))}</span>`;
          await uiAlert(e?.message || tr('request_failed'));
        }
      };
    };
    $('modalWrap').classList.add('open');
    renderModal();
  }

  function renderCreationsTab() {
    const list = $('wsJsScriptsList');
    if (!list) return;
    const base = wsApiBase();
    if (!['apps', 'js', 'triggers'].includes(activeCreationsSubTab)) activeCreationsSubTab = 'apps';
    document.querySelectorAll('#creationsSubTabs [data-ctab]').forEach((b) => {
      b.classList.toggle('active', b.dataset.ctab === activeCreationsSubTab);
      b.disabled = b.dataset.ctab !== 'apps' && !isDeviceActionAllowedForActivePeer('full');
    });
    renderAppsHubFilter();
    if ($('ctCntJs')) $('ctCntJs').textContent = String(creationsCache.js.length);
    if ($('ctCntTriggers')) $('ctCntTriggers').textContent = String(creationsCache.triggers.length);

    if (activeCreationsSubTab === 'apps') {
      const devices = hubDevices();
      const rows = hubVisibleApps(devices);
      const notes = hubDeviceNotesHtml(devices);
      const multi = devices.length > 1;
      const loading = devices.some((d) => appsByDevice[d.id]?.loading);
      if (!rows.length) {
        const msg = loading ? tr('loading') : (appsHubQuery ? tr('no_results', { q: appsHubQuery }) : tr('app_empty'));
        list.innerHTML = `<p class="muted" style="font-size:12.5px;line-height:1.5">${esc(msg)}</p>${notes}`;
        bindHubDeviceNotes(list);
        return;
      }
      list.innerHTML = rows.map(({ app: a, dev, stale }, i) => {
        const isAndroid = a.kind === 'android' || !!(a.android && a.android.package_name);
        const isPkg = !!a.packaged || isAndroid;
        const hasBackend = !!a.has_backend;
        const running = !!a.backend_running;
        const port = Number(a.port || 0);
        const pkgName = a.package_name || a.android?.package_name || '';
        const sz = `${Math.max(1, Math.round((a.size_bytes || 0) / 1024))} KB`;
        const metaLine = isAndroid
          ? `${pkgName || a.id}${a.version ? ` · v${a.version}` : ''}`
          : (isPkg
            ? `${a.id}${a.version ? ` · v${a.version}` : ''}${port > 0 ? ` · :${port}` : ''}`
            : `${a.id}.html · ${sz}`);
        const statusPill = isAndroid
          ? `<span class="pill info" style="font-size:10px;flex-shrink:0">Android</span>${typeof a.installed === 'boolean' ? `<span class="pill ${a.installed ? 'ok' : ''}" style="font-size:10px;flex-shrink:0">${esc(tr(a.installed ? 'app_android_installed' : 'app_android_not_installed'))}</span>` : ''}`
          : (hasBackend
            ? `<span class="pill ${running ? 'ok' : ''}" style="font-size:10px;flex-shrink:0">${running ? `● ${esc(tr('creations_pkg_running'))}` : `○ ${esc(tr('creations_pkg_stopped'))}`}</span>`
            : (isPkg ? `<span class="pill info" style="font-size:10px;flex-shrink:0">pkg</span>` : ''));
        const icoName = isAndroid ? 'apk' : (isPkg ? 'layers' : 'monitor');
        return `
          <div class="creation-card ${stale ? 'stale' : ''}" data-capp-row="${i}" data-capp-dev="${esc(dev.id)}" data-capp="${esc(a.id)}" data-capp-kind="${esc(isAndroid ? 'android' : 'web')}">
            <div class="creation-card-head">
              <span class="creation-ico-box">${uiIco(icoName, 16)}</span>
              <div class="creation-card-info">
                <div class="creation-card-title">${esc(a.title || a.id)}</div>
                <div class="creation-card-meta">${multi ? `<b class="creation-card-dev">${esc(dev.name)}${dev.online ? '' : ` (${esc(tr('peer_offline'))})`}</b> · ` : ''}${esc(metaLine)}</div>
              </div>
              ${statusPill}
              <button type="button" class="icon-btn ghost card-more-btn" data-capp-menu="${esc(a.id)}" ${dev.online ? '' : 'disabled'} title="${esc(tr('action_more'))}" aria-haspopup="menu" aria-expanded="false">${uiIco('more', 15)}</button>
            </div>
            ${a.description ? `<div class="muted" style="font-size:11.5px;line-height:1.4">${esc(a.description)}</div>` : ''}
            <div class="creation-card-actions">
              <button type="button" class="btn outline" data-capp-src="${esc(a.id)}" ${dev.online ? '' : 'disabled'}>${uiIco('code', 13)}<span>${esc(tr('app_view_source'))}</span></button>
              <button type="button" class="btn cyan ico-run" data-capp-run="${esc(a.id)}" ${dev.online ? '' : 'disabled'}>${uiIco('play', 13)}<span>${esc(tr(isAndroid && dev.peer ? 'apps_open_on_device' : 'app_launch'))}</span></button>
            </div>
          </div>
        `;
      }).join('') + notes;
      bindHubDeviceNotes(list);
      const rowOf = (el) => rows[Number(el.closest('[data-capp-row]').dataset.cappRow)];
      list.querySelectorAll('[data-capp-run]').forEach((b) => {
        b.onclick = async () => {
          const { app: a, dev } = rowOf(b);
          let r = null;
          if (dev.peer) {
            const shown = await launchRemotePeerHtmlApp(dev.peer, a.id, a.title || a.id).catch(() => false);
            if (!shown) await uiAlert(tr('peer_unreachable_err', { name: dev.name }));
          } else {
            r = await launchHtmlApp(a.id, getAppHostId(), a);
          }
          if ((a.has_backend && !a.backend_running) || r?.installing_android) setTimeout(() => loadDeviceApps(dev), 600);
        };
      });
      list.querySelectorAll('[data-capp-src]').forEach((b) => {
        b.onclick = () => {
          const { app: a, dev } = rowOf(b);
          const isAndroid = a.kind === 'android' || !!(a.android && a.android.package_name);
          if (isAndroid) {
            openAndroidAppSource(a, dev.peer);
          } else if (typeof openSharedSource === 'function') {
            openSharedSource(`${dev.base}/apps/${encodeURIComponent(a.id)}`, `${a.id}.html`);
          }
        };
      });
      list.querySelectorAll('[data-capp-menu]').forEach((b) => {
        b.onclick = (ev) => {
          ev.stopPropagation();
          const { app: a, dev } = rowOf(b);
          const items = buildAppOverflowMenuItems(a, {
            base: dev.base,
            peer: dev.peer,
            onAfterStop: () => loadDeviceApps(dev),
            onDelete: async () => {
              if (!(await confirmDelete(multi ? `${a.title || a.id} (${dev.name})` : a.id))) return;
              await api(`${dev.base}/ui/apps?id=${encodeURIComponent(a.id)}`, { method: 'DELETE' });
              loadDeviceApps(dev);
            },
          });
          openCardMenu(b, items);
        };
      });
      return;
    }

    if (activeCreationsSubTab === 'js') {
      const mods = creationsCache.js;
      if (!mods.length) {
        list.innerHTML = `<p class="muted" style="font-size:12.5px">${esc(tr('no_js_files'))}</p>`;
        return;
      }
      list.innerHTML = mods.map((m) => `
        <div class="creation-card">
          <div class="creation-card-head">
            <span class="creation-ico-box">${uiIco('code', 16)}</span>
            <div class="creation-card-info">
              <div class="creation-card-title">${esc(m.name)}.js</div>
              <div class="creation-card-meta">js_lib/${esc(m.name)}.js · ${Math.round((m.bytes || 0) / 102.4) / 10} KB</div>
            </div>
            <button type="button" class="icon-btn ghost card-more-btn" data-cjs-menu="${esc(m.name)}" title="${esc(tr('action_more'))}" aria-haspopup="menu" aria-expanded="false">${uiIco('more', 15)}</button>
          </div>
          <div class="creation-card-actions">
            <button type="button" class="btn outline" data-cjs-view="${esc(m.name)}">${uiIco('code', 13)}<span>${esc(tr('app_view_source'))}</span></button>
            <button type="button" class="btn cyan ico-send" data-cjs-send="${esc(m.name)}">${uiIco('send', 12)}<span>${esc(tr('creations_send_peer'))}</span></button>
          </div>
        </div>
      `).join('');
      list.querySelectorAll('[data-cjs-view]').forEach((b) => {
        b.onclick = async () => {
          const name = b.dataset.cjsView;
          const res = await api(`${base}/tool`, { method: 'POST', body: JSON.stringify({ name: 'script_lib_read', arguments: { name } }) });
          const d = JSON.parse(res.text || '{}');
          openWorkspaceTab({ id: `file_${base}_${name}`, title: `${name}.js`, subtitle: `js_lib/${name}.js`, kind: 'code', content: d.code || res.text || '' });
        };
      });
      list.querySelectorAll('[data-cjs-send]').forEach((b) => {
        b.onclick = () => openCreationTransferModal({ kind: 'js', name: b.dataset.cjsSend, title: `${b.dataset.cjsSend}.js` });
      });
      list.querySelectorAll('[data-cjs-menu]').forEach((b) => {
        b.onclick = (ev) => {
          ev.stopPropagation();
          const name = b.dataset.cjsMenu;
          if (!name || typeof openCardMenu !== 'function') return;
          const items = [];
          if (typeof hasNativeShare === 'function' && hasNativeShare()) {
            items.push({
              id: 'share',
              icon: 'share',
              label: tr('action_share_dots'),
              hint: 'Android',
              onClick: () => shareArtifactUrl(creationExportUrl('js', { name }), `${name}.js`, 'application/javascript'),
            });
          }
          items.push({
            id: 'save',
            icon: 'download',
            label: tr('action_save_device'),
            hint: '.js',
            onClick: () => downloadCreation('js', { name }, `${name}.js`),
          });
          items.push({ sep: true });
          items.push({
            id: 'delete',
            icon: 'trash',
            label: tr('delete'),
            danger: true,
            onClick: async () => {
              if (!(await confirmDelete(`${name}.js`))) return;
              await api(`${base}/ui/js_lib?name=${encodeURIComponent(name)}`, { method: 'DELETE' });
              loadJsScripts();
            },
          });
          openCardMenu(b, items);
        };
      });
      return;
    }

    // Triggers tab
    const trigs = creationsCache.triggers;
    const scheduleText = (tg) => {
      const when = (ms) => new Date(ms).toLocaleString([], { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' });
      const repeat = tg.days ? `${tg.days} ${tg.at}` : tg.every_minutes ? tr('trigger_every', { n: tg.every_minutes }) : '';
      const next = tg.enabled && tg.next_ms ? tr('trigger_next', { time: when(tg.next_ms) }) : repeat ? '' : when(tg.at_ms);
      return [repeat, next].filter(Boolean).join(' · ');
    };
    if (!trigs.length) {
      list.innerHTML = `<p class="muted" style="font-size:12.5px;line-height:1.5">${esc(tr('event_empty'))}</p>`;
      return;
    }
    list.innerHTML = trigs.map((tg) => `
      <div class="creation-card">
        <div class="creation-card-head">
          <span class="creation-ico-box">${uiIco('bolt', 16)}</span>
          <div class="creation-card-info">
            <div class="creation-card-title">${esc(tg.name || tg.id)}</div>
            <div class="creation-card-meta">${esc(tg.event === 'time' ? scheduleText(tg) : tg.event)} → ${esc(tg.action_type)}${tg.fire_count ? ` · fired ${tg.fire_count}×` : ''}</div>
          </div>
          <span class="pill ${tg.enabled ? 'ok' : ''}" style="font-size:10px">${tg.enabled ? 'ON' : 'OFF'}</span>
          <button type="button" class="icon-btn ghost card-more-btn" data-ctrg-menu="${esc(tg.id)}" title="${esc(tr('action_more'))}" aria-haspopup="menu" aria-expanded="false">${uiIco('more', 15)}</button>
        </div>
        ${tg.action_payload ? `<div class="muted" style="font-size:11.5px;line-height:1.4">${esc(tg.action_payload)}</div>` : ''}
        <div class="creation-card-actions">
          <button type="button" class="btn outline" data-ctrg-toggle="${esc(tg.id)}" data-ctrg-next="${tg.enabled ? '0' : '1'}">${uiIco(tg.enabled ? 'pause' : 'play', 12)}<span>${tg.enabled ? 'OFF' : 'ON'}</span></button>
          <button type="button" class="btn cyan ico-send" data-ctrg-send="${esc(tg.id)}">${uiIco('send', 12)}<span>${esc(tr('creations_send_peer'))}</span></button>
        </div>
      </div>
    `).join('');
    list.querySelectorAll('[data-ctrg-toggle]').forEach((b) => {
      b.onclick = async () => {
        await api(`${base}/ui/triggers/toggle`, { method: 'POST', body: JSON.stringify({ id: b.dataset.ctrgToggle, enabled: b.dataset.ctrgNext === '1' }) });
        loadJsScripts();
      };
    });
    list.querySelectorAll('[data-ctrg-send]').forEach((b) => {
      b.onclick = () => {
        const tg = trigs.find((x) => x.id === b.dataset.ctrgSend);
        if (tg) openCreationTransferModal({ kind: 'trigger', id: tg.id, title: tg.name || tg.id });
      };
    });
    list.querySelectorAll('[data-ctrg-menu]').forEach((b) => {
      b.onclick = (ev) => {
        ev.stopPropagation();
        const tg = trigs.find((x) => x.id === b.dataset.ctrgMenu);
        if (!tg || typeof openCardMenu !== 'function') return;
        const items = [];
        if (typeof hasNativeShare === 'function' && hasNativeShare()) {
          items.push({
            id: 'share',
            icon: 'share',
            label: tr('action_share_dots'),
            hint: 'Android',
            onClick: () => shareArtifactUrl(creationExportUrl('trigger', { id: tg.id }), `${tg.id}.trigger.json`, 'application/json'),
          });
        }
        items.push({
          id: 'save',
          icon: 'download',
          label: tr('action_save_device'),
          hint: '.json',
          onClick: () => downloadCreation('trigger', { id: tg.id }, `${tg.id}.trigger.json`),
        });
        items.push({ sep: true });
        items.push({
          id: 'delete',
          icon: 'trash',
          label: tr('delete'),
          danger: true,
          onClick: async () => {
            if (!(await confirmDelete(tg.id))) return;
            await api(`${base}/ui/triggers?id=${encodeURIComponent(tg.id)}`, { method: 'DELETE' });
            loadJsScripts();
          },
        });
        openCardMenu(b, items);
      };
    });
  }

  document.querySelectorAll('#creationsSubTabs [data-ctab]').forEach((btn) => {
    btn.addEventListener('click', () => {
      activeCreationsSubTab = btn.dataset.ctab || 'apps';
      renderCreationsTab();
    });
  });

  async function loadJsScripts({ includeOffline = false } = {}) {
    const refBtn = $('btnRefreshJsScripts');
    refBtn.classList.add('spinning');
    const base = wsApiBase();
    const devices = hubDevices();
    appsHubOnlineSig = devices.filter((d) => d.peer && d.online).map((d) => d.id).join();
    // Scripts and triggers belong to the device being chatted with, unlike the apps.
    const loadScripts = async () => {
      if (!isDeviceActionAllowedForActivePeer('full')) {
        creationsCache = { js: [], triggers: [] };
        activeCreationsSubTab = 'apps';
        renderCreationsTab();
        return;
      }
      const [jsRes, trgRes] = await Promise.all([
        api(`${base}/tool`, { method: 'POST', body: JSON.stringify({ name: 'script_lib_list', arguments: {} }) }).catch(() => ({ text: '{}' })),
        api(`${base}/ui/triggers`).catch(() => ({ triggers: [] })),
      ]);
      if (wsApiBase() !== base) return;
      let jsMods = [];
      try { jsMods = JSON.parse(jsRes?.text || '{}').modules || []; } catch (_) {}
      creationsCache = {
        js: Array.isArray(jsMods) ? jsMods : [],
        triggers: Array.isArray(trgRes?.triggers) ? trgRes.triggers : [],
      };
      renderCreationsTab();
    };
    try {
      await Promise.all([
        loadScripts(),
        ...devices.filter((d) => d.online || includeOffline).map((d) => loadDeviceApps(d)),
      ]);
    } finally {
      refBtn.classList.remove('spinning');
    }
  }

  $('appsHubSearch').addEventListener('input', (ev) => {
    appsHubQuery = ev.target.value.trim();
    renderCreationsTab();
  });
  $('btnRefreshLinuxFiles')?.addEventListener('click', loadLinuxFiles);
  $('btnRefreshJsScripts')?.addEventListener('click', () => loadJsScripts({ includeOffline: true }));
  $('btnImportAppPkg')?.addEventListener('click', () => $('wsAppImportInput')?.click());
  $('wsAppImportInput')?.addEventListener('change', async (ev) => {
    const f = ev.target.files?.[0];
    ev.target.value = '';
    if (!f) return;
    if (f.size > 20 * 1024 * 1024) {
      await uiAlert(tr('file_limit'));
      return;
    }
    try {
      const b64 = await new Promise((resolve, reject) => {
        const rd = new FileReader();
        rd.onload = () => resolve(String(rd.result || '').split(',')[1] || '');
        rd.onerror = reject;
        rd.readAsDataURL(f);
      });
      const r = await api(`${hubImportDevice().base}/ui/apps/import`, {
        method: 'POST',
        body: JSON.stringify({ zip_b64: b64, filename: f.name }),
      });
      if (!r?.ok) {
        await uiAlert(r?.error || tr('creations_import_failed'));
        return;
      }
      activeCreationsSubTab = 'apps';
      await loadJsScripts();
    } catch (e) {
      await uiAlert(e?.message || tr('creations_import_failed'));
    }
  });
  $('btnWsLinuxUp')?.addEventListener('click', () => { if (wsLinuxParentPath) { wsLinuxCurPath = wsLinuxParentPath; loadLinuxFiles(); } });
  $('btnWsLinuxHome')?.addEventListener('click', () => { wsLinuxCurPath = ''; loadLinuxFiles(); });
  $('btnWsLinuxNew')?.addEventListener('click', async () => {
    const fn = await uiPrompt(tr('file_name'), 'script.py');
    if (!fn || !fn.trim()) return;
    const pBase = wsApiBase();
    const base = (wsLinuxCurPath || '~').replace(/\/+$/, '');
    const full = `${base}/${fn.trim()}`;
    await api(`${pBase}/ui/linux/fs/write`, { method: 'POST', body: JSON.stringify({ path: full, content: '' }) });
    loadLinuxFiles();
    openWorkspaceTab({ id: `lf_${pBase}_${full}`, title: `📝 ${fn.trim()}`, name: fn.trim(), path: full, peerBase: pBase, kind: 'linux_edit', content: '', editing: true });
  });
  $('btnWsLinuxUpload')?.addEventListener('click', () => $('wsLinuxUploadInput')?.click());
  $('wsLinuxUploadInput')?.addEventListener('change', async (ev) => {
    const f = ev.target.files?.[0];
    ev.target.value = '';
    if (!f) return;
    if (f.size > 10 * 1024 * 1024) { await uiAlert(tr('file_limit')); return; }
    const b64 = await new Promise((resolve, reject) => {
      const rd = new FileReader();
      rd.onload = () => resolve(String(rd.result || '').split(',')[1] || '');
      rd.onerror = reject;
      rd.readAsDataURL(f);
    });
    const pBase = wsApiBase();
    const base = (wsLinuxCurPath || '~').replace(/\/+$/, '');
    const full = `${base}/${f.name}`;
    const r = await api(`${pBase}/ui/linux/fs/write`, { method: 'POST', body: JSON.stringify({ path: full, data_b64: b64 }) });
    if (!r?.ok) await uiAlert(r?.error || tr('upload_failed'));
    loadLinuxFiles();
  });
  const openPortPreviewTab = (portVal) => {
    const port = parseInt(String(portVal || '').trim(), 10);
    if (!port || port < 1024 || port > 65535) { uiAlert(tr('port_range')); return; }
    const pBase = wsApiBase();
    const rp = (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) ? activeRemotePeer : null;
    openWorkspaceTab({
      id: `port_${pBase}_${port}`,
      title: rp ? `🌐 :${port} (${rp.name})` : `🌐 :${port}`,
      kind: 'port_preview',
      port,
      peerBase: pBase,
      subPath: '/',
    });
  };
  $('btnOpenPortPreview')?.addEventListener('click', () => openPortPreviewTab($('wsPortNumberInput')?.value));
  $('wsPortNumberInput')?.addEventListener('keydown', (ev) => { if (ev.key === 'Enter') openPortPreviewTab(ev.target.value); });
  document.querySelectorAll('[data-port-preset]').forEach((b) => {
    b.addEventListener('click', () => {
      if ($('wsPortNumberInput')) $('wsPortNumberInput').value = b.dataset.portPreset;
      openPortPreviewTab(b.dataset.portPreset);
    });
  });
