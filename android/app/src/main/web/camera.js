  function camToolUrl() {
    return `${typeof peerApiPrefix === 'function' ? peerApiPrefix() : ''}/tool`;
  }
  function resetCamAndScreenForDeviceSwitch() {
    stopCamLoop();
    stopScrLoop();
    wsCamAuto = false;
    wsScrAuto = false;
    if ($('btnCamAuto')) {
      $('btnCamAuto').textContent = '▶ Start Live';
      $('btnCamAuto').classList.remove('amber');
      $('btnCamAuto').classList.add('cyan');
    }
    if ($('btnScrAuto')) {
      $('btnScrAuto').textContent = '▶ Start Live';
      $('btnScrAuto').classList.remove('amber');
      $('btnScrAuto').classList.add('cyan');
    }
    if ($('wsCamImg')) { $('wsCamImg').src = ''; $('wsCamImg').style.display = 'none'; }
    if ($('wsCamHint')) { $('wsCamHint').style.display = ''; $('wsCamHint').textContent = ''; }
    if ($('wsScrImg')) { $('wsScrImg').src = ''; $('wsScrImg').style.display = 'none'; }
    if ($('wsScrHint')) { $('wsScrHint').style.display = ''; $('wsScrHint').textContent = ''; }
  }
  /* Camera Live / Snap */
  function stopCamLoop() {
    if (wsCamTimer) { clearTimeout(wsCamTimer); wsCamTimer = null; }
  }
  async function captureCamFrame() {
    if (wsCamBusy) return;
    wsCamBusy = true;
    const reqBase = camToolUrl();
    const hint = $('wsCamHint');
    const img = $('wsCamImg');
    if (hint && img && img.style.display === 'none') hint.textContent = 'Capturing...';
    try {
      const r = await api(reqBase, { method: 'POST', body: JSON.stringify({ name: 'camera_capture', arguments: { lens: wsLiveCamera, max_edge: 960 } }) });
      if (camToolUrl() !== reqBase) return;
      if (r && r.image_base64_jpeg) {
        img.src = `data:image/jpeg;base64,${r.image_base64_jpeg}`;
        img.style.display = 'block';
        if (hint) hint.style.display = 'none';
      } else if (hint) {
        hint.style.display = '';
        hint.textContent = r?.text || 'Camera unavailable';
      }
    } catch (e) {
      if (hint) { hint.style.display = ''; hint.textContent = e?.message || 'Capture failed'; }
    } finally {
      wsCamBusy = false;
    }
  }
  function startCamLoop() {
    stopCamLoop();
    const tick = async () => {
      if (!wsCamAuto || !mapOpen || activeWsTab !== 'camera') return;
      await captureCamFrame();
      if (wsCamAuto && mapOpen && activeWsTab === 'camera') wsCamTimer = setTimeout(tick, 2200);
    };
    tick();
  }
  $('btnLiveCamFlip')?.addEventListener('click', () => {
    wsLiveCamera = wsLiveCamera === 'back' ? 'front' : 'back';
    $('btnLiveCamFlip').textContent = wsLiveCamera === 'back' ? '🔄 Camera: Back' : '🔄 Camera: Front';
    captureCamFrame();
  });
  $('btnCamSnap')?.addEventListener('click', captureCamFrame);
  $('btnCamAuto')?.addEventListener('click', () => {
    wsCamAuto = !wsCamAuto;
    $('btnCamAuto').textContent = wsCamAuto ? '⏹ Stop Live' : '▶ Start Live';
    $('btnCamAuto').classList.toggle('amber', wsCamAuto);
    $('btnCamAuto').classList.toggle('cyan', !wsCamAuto);
    if (wsCamAuto) startCamLoop();
    else stopCamLoop();
  });

  /* Android Screen Remote Control */
  function stopScrLoop() {
    if (wsScrTimer) { clearTimeout(wsScrTimer); wsScrTimer = null; }
  }
  async function captureScrFrame() {
    if (wsScrBusy) return;
    wsScrBusy = true;
    const reqBase = camToolUrl();
    const hint = $('wsScrHint');
    const img = $('wsScrImg');
    if (hint && img && img.style.display === 'none') hint.textContent = 'Capturing screen...';
    try {
      const r = await api(reqBase, { method: 'POST', body: JSON.stringify({ name: 'screen_capture', arguments: {} }) });
      if (camToolUrl() !== reqBase) return;
      if (r && r.image_base64_jpeg) {
        img.src = `data:image/jpeg;base64,${r.image_base64_jpeg}`;
        img.style.display = 'block';
        if (hint) hint.style.display = 'none';
      } else if (hint) {
        hint.style.display = '';
        hint.textContent = r?.text || 'Screen capture unavailable (check Accessibility permission)';
      }
    } catch (e) {
      if (hint) { hint.style.display = ''; hint.textContent = e?.message || 'Capture failed'; }
    } finally {
      wsScrBusy = false;
    }
  }
  function startScrLoop() {
    stopScrLoop();
    const tick = async () => {
      if (!wsScrAuto || !mapOpen || activeWsTab !== 'screen') return;
      await captureScrFrame();
      if (wsScrAuto && mapOpen && activeWsTab === 'screen') wsScrTimer = setTimeout(tick, 2200);
    };
    tick();
  }
  $('btnScrSnap')?.addEventListener('click', captureScrFrame);
  $('btnScrAuto')?.addEventListener('click', () => {
    wsScrAuto = !wsScrAuto;
    $('btnScrAuto').textContent = wsScrAuto ? '⏹ Stop Live' : '▶ Start Live';
    $('btnScrAuto').classList.toggle('amber', wsScrAuto);
    $('btnScrAuto').classList.toggle('cyan', !wsScrAuto);
    if (wsScrAuto) startScrLoop();
    else stopScrLoop();
  });
  $('btnLiveScrBack')?.addEventListener('click', async () => {
    await api(camToolUrl(), { method: 'POST', body: JSON.stringify({ name: 'screen_back', arguments: {} }) });
    setTimeout(captureScrFrame, 450);
  });
  $('btnLiveScrHome')?.addEventListener('click', async () => {
    await api(camToolUrl(), { method: 'POST', body: JSON.stringify({ name: 'screen_home', arguments: {} }) });
    setTimeout(captureScrFrame, 450);
  });
  (() => {
    const img = $('wsScrImg');
    const stage = $('wsScrStage');
    if (!img || !stage) return;
    let downPt = null;
    img.addEventListener('pointerdown', (ev) => {
      const rect = img.getBoundingClientRect();
      if (rect.width < 10 || rect.height < 10) return;
      downPt = {
        x: (ev.clientX - rect.left) / rect.width,
        y: (ev.clientY - rect.top) / rect.height,
        cx: ev.clientX,
        cy: ev.clientY,
      };
    });
    img.addEventListener('pointerup', async (ev) => {
      if (!downPt) return;
      const rect = img.getBoundingClientRect();
      const srect = stage.getBoundingClientRect();
      const upX = Math.max(0, Math.min(1, (ev.clientX - rect.left) / rect.width));
      const upY = Math.max(0, Math.min(1, (ev.clientY - rect.top) / rect.height));
      const dist = Math.hypot(ev.clientX - downPt.cx, ev.clientY - downPt.cy);
      const dot = document.createElement('div');
      dot.className = 'ws-live-tap-dot';
      dot.style.left = `${ev.clientX - srect.left}px`;
      dot.style.top = `${ev.clientY - srect.top}px`;
      stage.appendChild(dot);
      setTimeout(() => dot.remove(), 500);
      const natW = img.naturalWidth || 1080;
      const natH = img.naturalHeight || 2400;
      const startPt = downPt;
      downPt = null;
      if (dist > 36) {
        await api(camToolUrl(), {
          method: 'POST',
          body: JSON.stringify({
            name: 'screen_swipe',
            arguments: {
              x1: Math.round(startPt.x * natW), y1: Math.round(startPt.y * natH),
              x2: Math.round(upX * natW), y2: Math.round(upY * natH), duration_ms: 280,
            },
          }),
        });
      } else {
        await api(camToolUrl(), {
          method: 'POST',
          body: JSON.stringify({
            name: 'screen_tap',
            arguments: { x: Math.round(upX * natW), y: Math.round(upY * natH) },
          }),
        });
      }
      setTimeout(captureScrFrame, 450);
    });
  })();

  function setMapOpen(next) {
    mapOpen = !!next && wsTabs.length > 0;
    $('page-agent').classList.toggle('map-open', mapOpen);
    syncWsHeaderButtons();
    try { localStorage.setItem('methings_map_open', mapOpen ? '1' : '0'); } catch (_) {}
    if (mapOpen) {
      renderWsTabs();
      renderWsActiveBody();
    } else {
      xtermPollGen++;
      stopCamLoop();
      stopScrLoop();
      if (typeof stopStandbyMirrorLoop === 'function') stopStandbyMirrorLoop();
      for (let i = wsTabs.length - 1; i >= 0; i--) {
        const t = wsTabs[i];
        if (!t || t.kind !== 'htmlapp') continue;
        if (t.mode === 'live' && t.peerBase) {
          wsTabs.splice(i, 1);
          activePeerAppContext = null;
          activeAppSig = '';
          activeAppOwnedByMe = false;
          if ($('wsBodyPreview')) {
            $('wsBodyPreview').innerHTML = '';
            $('wsBodyPreview').classList.remove('active');
          }
          api(`${t.peerBase}/ui/apps/hide`, { method: 'POST', body: JSON.stringify({ host: t.appHost }) }).catch(() => {});
        } else if (t.mode === 'live' && typeof getAppHostId === 'function' && t.appHost === getAppHostId()) {
          wsTabs.splice(i, 1);
          activeAppSig = '';
          activeAppOwnedByMe = false;
          if ($('wsBodyPreview')) {
            $('wsBodyPreview').innerHTML = '';
            $('wsBodyPreview').classList.remove('active');
          }
          api('/ui/apps/hide', { method: 'POST', body: JSON.stringify({ host: t.appHost }) }).catch(() => {});
        } else if (t.appSig) {
          dismissedDesktopAppSig = t.appSig;
        }
      }
      if (window.innerWidth < 900) {
        wsTabs.length = 0;
        activeWsTab = '';
        const prev = $('wsBodyPreview');
        if (prev) {
          prev.innerHTML = '';
          prev.classList.remove('active');
        }
        renderWsTabs();
      }
    }
  }

  /* Unified SLAM Map controls (Overlay on Mobile, Docked Pane on Desktop) */
  const redrawMainSlam = () => { slamMapView = renderInteractiveSlamCanvas($('slamCanvas'), slamMapData, slamViewState); };
  attachSlamGestures($('slamCanvas'), slamViewState, redrawMainSlam, (ev) => handleSlamCanvasTap($('slamCanvas'), slamMapView, ev));
  $('btnSlamClose').addEventListener('click', () => setMapOpen(false));
  $('btnSlamZoomIn').addEventListener('click', (e) => { e.stopPropagation(); slamViewState.zoom = Math.min(6.0, slamViewState.zoom * 1.3); redrawMainSlam(); });
  $('btnSlamZoomOut').addEventListener('click', (e) => { e.stopPropagation(); slamViewState.zoom = Math.max(0.4, slamViewState.zoom / 1.3); redrawMainSlam(); });
  $('btnSlamResetView').addEventListener('click', (e) => { e.stopPropagation(); slamViewState.zoom = 1.0; slamViewState.panX = 0; slamViewState.panY = 0; redrawMainSlam(); });
  $('btnSlamResetMap').addEventListener('click', (e) => {
    e.stopPropagation();
    openModal(`
      <h3>${esc(tr('reset_map_h3'))}</h3>
      <p class="muted">${esc(tr('reset_map_desc'))}</p>
      <div class="btn-row">
        <button class="btn outline grow" onclick="window._closeModal()">${esc(tr('cancel'))}</button>
        <button class="btn amber grow" id="cfResetMap">${esc(tr('reset_map_confirm'))}</button>
      </div>
    `);
    $('cfResetMap').onclick = async () => {
      closeModal();
      await api(camToolUrl(), { method: 'POST', body: JSON.stringify({ name: 'slam_reset', arguments: {} }) });
      slamViewState.zoom = 1.0; slamViewState.panX = 0; slamViewState.panY = 0;
      fetchAndDrawSlamMap();
    };
  });
  setMapOpen(mapOpen);

  function isAgentReady(st) {
    if (!st) return false;
    const t = st.termux || {};
    const envReady = t.backend === 'linux_terminal' ? !!t.linux_terminal_ready : !!t.base_ubuntu_ready;
    const hasCli = !!(envReady && (t.authenticated_clis || []).length > 0);
    return hasCli || !!st.has_builtin_llm;
  }

  function parseActionBadge(e) {
    if (!e || e.role !== 'TOOL' || !e.text) return null;
    if (!e.text.includes('"action_badge"')) return null;
    try {
      const j = JSON.parse(e.text);
      if (j && j.action_badge && j.target) return j;
    } catch (_) {}
    return null;
  }

  function parseFileCard(e) {
    if (!e || e.role !== 'TOOL' || !e.text) return null;
    if (!e.text.includes('"file_card"')) return null;
    try {
      const j = JSON.parse(e.text);
      if (j && j.file_card && j.url && j.filename) return j;
    } catch (_) {}
    return null;
  }
  function parseAppCard(e) {
    if (!e || e.role !== 'TOOL' || !e.text) return null;
    if (!e.text.includes('"app_card"')) return null;
    try {
      const j = JSON.parse(e.text);
      if (j && j.app_card && j.id) return j;
    } catch (_) {}
    return null;
  }

  function parseHandoffCard(e) {
    if (!e || e.role !== 'TOOL' || !e.text) return null;
    if (!e.text.includes('"handoff_card"')) return null;
    try {
      const j = JSON.parse(e.text);
      if (j && j.handoff_card && j.summary) return j;
    } catch (_) {}
    return null;
  }

  function parseSettingsCard(e) {
    if (!e || e.role !== 'TOOL' || !e.text) return null;
    if (!e.text.includes('"settings_card"')) return null;
    try {
      const j = JSON.parse(e.text);
      if (j && j.settings_card && j.card) return j;
    } catch (_) {}
    return null;
  }

  function parseGitHubNotify(e) {
    if (!e || e.role !== 'TOOL' || !e.text) return null;
    const m = String(e.text).match(/\[\[GITHUB_NOTIFY:(\{[^\n]+\})\]\]/);
    if (!m) return null;
    try {
      const j = JSON.parse(m[1]);
      if (j && j.repo && j.number) return j;
    } catch (_) {}
    return null;
  }

  function getActionBadgeMeta(target, st) {
    const p = st?.permissions || {};
    const r = st?.remote || {};
    const rl = st?.relay || {};
    const adb = st?.adb || {};
    const ac = st?.aicore || {};
    switch (target) {
      case 'accessibility':
        return { icon: '👆', label: tr('perm_a11y'), enabled: !!p.accessibility, btn: tr('act_open_perm'), bridgeFn: 'openAccessibilitySettings' };
      case 'notifications':
        return { icon: '🔔', label: tr('perm_notif'), enabled: !!p.notifications, btn: tr('act_open_perm'), bridgeFn: 'openNotificationListenerSettings' };
      case 'camera':
        return { icon: '📷', label: tr('perm_camera'), enabled: !!p.camera, btn: tr('act_open_perm'), bridgeFn: 'requestCameraPermission' };
      case 'microphone':
        return { icon: '🎙️', label: currentLang() === 'ja' ? 'マイク（音声録音）' : 'Microphone (Audio)', enabled: !!p.microphone, btn: tr('act_open_perm'), bridgeFn: 'requestMicrophonePermission' };
      case 'bluetooth':
        return { icon: '📡', label: currentLang() === 'ja' ? 'Bluetooth / BLE' : 'Bluetooth / BLE', enabled: !!p.bluetooth, btn: tr('act_open_perm'), bridgeFn: 'requestBluetoothPermission' };
      case 'media_images':
        return { icon: '🖼️', label: currentLang() === 'ja' ? '写真・スクリーンショット' : 'Photos & Screenshots', enabled: !!p.media_images, btn: tr('act_open_perm'), bridgeFn: 'requestMediaImagesPermission' };
      case 'location':
        return { icon: '📍', label: tr('perm_loc'), enabled: !!p.location, btn: tr('act_open_perm'), bridgeFn: 'requestLocationPermission' };
      case 'battery':
        return { icon: '🔋', label: tr('perm_battery'), enabled: !!p.battery, btn: tr('act_open_perm'), bridgeFn: 'requestIgnoreBatteryOptimizations' };
      case 'post_notifications':
        return { icon: '💬', label: tr('perm_post_notif'), enabled: !!p.post_notifications, btn: tr('act_open_perm'), bridgeFn: 'requestPostNotificationsPermission' };
      case 'overlay':
        return { icon: '🪟', label: tr('perm_overlay'), enabled: !!p.overlay, btn: tr('act_open_perm'), bridgeFn: 'openOverlaySettings' };
      case 'install_packages':
        return { icon: '📦', label: 'Install Unknown Apps', enabled: false, btn: tr('act_open_perm'), bridgeFn: 'openInstallPermissionSettings' };
      case 'remote_lan':
        return { icon: '🌐', label: tr('remote_lan_sub'), enabled: !!r.enabled, btn: tr('remote_turn_on'), url: r.enabled ? r.url : '' };
      case 'remote_relay':
        return { icon: '📡', label: tr('remote_relay_sub'), enabled: !!rl.connected, busy: !!rl.enabled && !rl.connected, btn: tr('relay_start_btn'), url: rl.connected ? rl.url : '' };
      case 'wireless_adb':
        return { icon: '⚡', label: tr('adb_title'), enabled: !!adb.ready, btn: adb.paired ? tr('adb_connect_btn') : tr('adb_open_dev_btn') };
      case 'aicore':
        return { icon: '✨', label: tr('aicore_title'), enabled: !!ac.available, busy: !!ac.downloading, btn: tr('aicore_dl_btn') };
      case 'auto_blocker': {
        const ab = st?.auto_blocker || {};
        return { icon: '🛡️', label: tr('ab_title'), enabled: !ab.enabled, btn: tr('ab_open_btn') };
      }
      case 'easy_setup':
        return { icon: '🚀', label: tr('easy_setup_btn'), enabled: isAgentReady(st), btn: tr('easy_setup_btn') };
      default:
        return { icon: '⚙️', label: target, enabled: false, btn: tr('act_enable_now') };
    }
  }
