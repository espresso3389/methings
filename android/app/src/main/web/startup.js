  /* Draggable 2-Pane Split Resizer (PC / Tablet) */
  (() => {
    const resizer = $('paneResizer');
    if (!resizer) return;
    try {
      const saved = localStorage.getItem('methings_map_pane_w');
      if (saved) document.documentElement.style.setProperty('--map-pane-w', saved);
    } catch (_) {}

    let resizing = false;
    resizer.addEventListener('pointerdown', (e) => {
      if (e.pointerType === 'mouse' && e.button !== 0) return;
      resizing = true;
      resizer.setPointerCapture?.(e.pointerId);
      resizer.classList.add('dragging');
      document.body.style.userSelect = 'none';
    });
    resizer.addEventListener('pointermove', (e) => {
      if (!resizing) return;
      const pageEl = $('page-agent');
      const rect = pageEl ? pageEl.getBoundingClientRect() : { right: window.innerWidth, width: window.innerWidth };
      const minMap = 260;
      const maxMap = Math.max(minMap, (rect.width || window.innerWidth) - 320);
      const mapW = Math.round(Math.max(minMap, Math.min(maxMap, rect.right - e.clientX)));
      document.documentElement.style.setProperty('--map-pane-w', `${mapW}px`);
      if (slamMapData && mapOpen && activeWsTab === 'map') redrawMainSlam();
    });
    const endResize = () => {
      if (!resizing) return;
      resizing = false;
      resizer.classList.remove('dragging');
      document.body.style.userSelect = '';
      try {
        const cur = getComputedStyle(document.documentElement).getPropertyValue('--map-pane-w').trim();
        if (cur) localStorage.setItem('methings_map_pane_w', cur);
      } catch (_) {}
      if (slamMapData && mapOpen && activeWsTab === 'map') redrawMainSlam();
    };
    resizer.addEventListener('pointerup', endResize);
    resizer.addEventListener('pointercancel', endResize);
    resizer.addEventListener('dblclick', () => {
      document.documentElement.style.setProperty('--map-pane-w', '44%');
      try { localStorage.removeItem('methings_map_pane_w'); } catch (_) {}
      if (slamMapData && mapOpen && activeWsTab === 'map') redrawMainSlam();
    });
  })();

  window.addEventListener('resize', () => {
    if (slamMapData && mapOpen) {
      slamMapView = renderInteractiveSlamCanvas($('slamCanvas'), slamMapData, slamViewState);
    }
  });

  /* Auto-hide bottom nav when Android soft keyboard is open */
  (() => {
    let baseH = window.innerHeight;
    let lastOrient = window.innerWidth > window.innerHeight;
    const syncKb = () => {
      const orient = window.innerWidth > window.innerHeight;
      const curH = window.visualViewport ? window.visualViewport.height : window.innerHeight;
      if (orient !== lastOrient || curH > baseH) {
        lastOrient = orient;
        baseH = curH;
      }
      const isKb = (baseH - curH) > 120;
      document.body.classList.toggle('kb-open', isKb);
      if (isKb) {
        const list = $('chatList');
        if (list && (list.scrollHeight - list.scrollTop - list.clientHeight) < 260) {
          list.scrollTop = list.scrollHeight;
        }
      }
    };
    window.addEventListener('resize', syncKb);
    if (window.visualViewport) window.visualViewport.addEventListener('resize', syncKb);
    document.addEventListener('focusin', () => setTimeout(syncKb, 120));
    document.addEventListener('focusout', () => setTimeout(syncKb, 120));
  })();

  /* Text wraps anew when a pane opens or closes. Keep the end of the chat in view, or else what is at the top. */
  (() => {
    const list = $('chatList');
    if (!list || !window.ResizeObserver) return;
    let atEnd = true, el = null, part = 0, kept = -1;
    list.addEventListener('scroll', () => {
      if (Math.abs(list.scrollTop - kept) < 1) return; // Our own doing. Reading it back would drift.
      kept = -1;
      atEnd = (list.scrollHeight - list.scrollTop - list.clientHeight) < 110;
      const top = list.scrollTop + list.offsetTop;
      el = atEnd ? null : [...list.children].find((c) => c.offsetTop + c.offsetHeight > top);
      if (el) part = (top - el.offsetTop) / el.offsetHeight;
    }, { passive: true });
    new ResizeObserver(() => {
      if (!list.clientHeight) return;
      if (atEnd) list.scrollTop = list.scrollHeight;
      else if (el?.isConnected) list.scrollTop = el.offsetTop - list.offsetTop + part * el.offsetHeight;
      else return;
      kept = list.scrollTop;
    }).observe(list);
  })();

  /* Draggable Left Sidebar Resizer (PC / Wide Screen) */
  (() => {
    const resizer = $('leftPaneResizer');
    if (!resizer) return;
    try {
      const saved = prefStorage()?.getItem('methings_left_pane_w');
      if (saved) document.documentElement.style.setProperty('--left-pane-w', saved);
    } catch (_) {}

    let resizing = false;
    resizer.addEventListener('pointerdown', (e) => {
      if (e.pointerType === 'mouse' && e.button !== 0) return;
      resizing = true;
      resizer.setPointerCapture?.(e.pointerId);
      resizer.classList.add('dragging');
      document.body.style.userSelect = 'none';
    });
    resizer.addEventListener('pointermove', (e) => {
      if (!resizing) return;
      const minW = 240;
      const maxW = Math.min(440, Math.max(minW, window.innerWidth - 420));
      const leftW = Math.round(Math.max(minW, Math.min(maxW, e.clientX)));
      document.documentElement.style.setProperty('--left-pane-w', `${leftW}px`);
      if (slamMapData && mapOpen && activeWsTab === 'map') redrawMainSlam();
    });
    const endResize = () => {
      if (!resizing) return;
      resizing = false;
      resizer.classList.remove('dragging');
      document.body.style.userSelect = '';
      try {
        const cur = getComputedStyle(document.documentElement).getPropertyValue('--left-pane-w').trim();
        if (cur) prefStorage()?.setItem('methings_left_pane_w', cur);
      } catch (_) {}
      if (slamMapData && mapOpen && activeWsTab === 'map') redrawMainSlam();
    };
    resizer.addEventListener('pointerup', endResize);
    resizer.addEventListener('pointercancel', endResize);
    resizer.addEventListener('dblclick', () => {
      document.documentElement.style.setProperty('--left-pane-w', '296px');
      try { prefStorage()?.removeItem('methings_left_pane_w'); } catch (_) {}
      if (slamMapData && mapOpen && activeWsTab === 'map') redrawMainSlam();
    });
  })();

  applyStaticI18n();
  syncDrawerLayout(true);
  syncDrawerFooterControls();
  if (typeof syncDeviceToolsPopover === 'function') syncDeviceToolsPopover();
  api('/ui/termux/sync', { method: 'POST' }).catch(() => {});
  startPollLoop();
  for (const type of ['pointerdown', 'keydown']) {
    document.addEventListener(type, () => document.body.classList.add('panes-ready'), { capture: true, once: true });
  }
  try {
    const pendingPair = bridge()?.consumePendingPairUri?.();
    if (pendingPair) {
      setTimeout(() => { window.__onPeerQrScanned?.(pendingPair); }, 450);
    }
  } catch (_) {}
