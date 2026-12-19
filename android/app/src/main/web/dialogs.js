  /* Modal helpers */
  let quickUpdatesModalOpen = false;
  let onModalCloseCb = null;
  function openModal(html, onClose = null) {
    quickUpdatesModalOpen = false;
    onModalCloseCb = typeof onClose === 'function' ? onClose : null;
    $('modalBox').innerHTML = html;
    $('modalWrap').classList.add('open');
  }
  function closeModal(skipCallback = false) {
    quickUpdatesModalOpen = false;
    $('modalWrap').classList.remove('open');
    const cb = onModalCloseCb;
    onModalCloseCb = null;
    if (!skipCallback && cb) {
      try { cb(); } catch (_) {}
    }
  }
  $('modalWrap').addEventListener('click', (e) => {
    if (e.target === $('modalWrap')) closeModal();
  });

  function renderQuickUpdatesModal(st) {
    if (!st) return;
    const au = st.app_update || {};
    const t = st.termux || {};
    const curVer = st.status?.app_version || '';
    const appHasUpdate = !!au.has_update;
    const appBusy = !!au.busy;
    const appErr = au.phase === 'error' && au.error ? au.error : '';
    const cliUpdates = Object.entries(t.cli_updates || {}).filter(([, u]) => u && u.has_update);
    const installingCli = t.installing_cli || '';
    const anyCliBusy = !!(installingCli || t.checking_cli);
    const cliMeta = (id) => (typeof CLIS !== 'undefined' && CLIS.find((c) => c.id === id)) || { id, name: id, short: id };

    let rowsHtml = '';
    if (appHasUpdate || appBusy || appErr) {
      const targetV = au.target_version || au.latest_version || '';
      const isWaiting = au.phase === 'waiting_blockers';
      const blockers = Array.isArray(au.blockers) ? au.blockers : [];
      rowsHtml += `
        <div style="padding:12px;border-radius:12px;border:1px solid var(--border);background:var(--bg-raised);display:flex;flex-direction:column;gap:8px">
          <div style="display:flex;align-items:center;justify-content:space-between;gap:10px">
            <div style="min-width:0">
              <div style="font-weight:700;font-size:13.5px">me.things App</div>
              <div class="muted" style="font-size:12px">v${esc(curVer)}${targetV ? ` → v${esc(targetV)}` : ''}</div>
            </div>
            ${isWaiting
              ? `<span class="pill warn">${esc(tr('ota_pill_waiting'))}</span>`
              : appBusy
              ? `<strong style="color:var(--cyan);font-size:12.5px">${Number(au.percent || 0)}%</strong>`
              : `<button class="btn emerald" style="padding:6px 12px;font-size:12px" id="qUpdAppBtn">${esc(tr('update_now_btn'))}</button>`}
          </div>
          ${au.notes && !appBusy ? `<div class="muted" style="font-size:11.5px;line-height:1.4">${esc(au.notes)}</div>` : ''}
          ${isWaiting ? `
            <div style="font-size:11.5px;color:var(--amber);font-weight:600">${esc(tr('ota_msg_waiting_blockers'))}</div>
            <div style="padding:8px 10px;border-radius:8px;background:rgba(245,158,11,0.1);border:1px solid rgba(245,158,11,0.35);display:flex;flex-direction:column;gap:3px">
              ${blockers.map((b) => `<div style="font-size:12px">• <strong>${esc(b.label || b.id || '')}</strong>${b.detail ? ` <span class="muted" style="font-size:11px">(${esc(b.detail)})</span>` : ''}</div>`).join('')}
              <div class="muted" style="font-size:11px;line-height:1.4;margin-top:2px">${esc(tr('ota_waiting_hint'))}</div>
            </div>
            <div class="btn-row">
              <button class="btn outline" style="font-size:11.5px;padding:6px 10px" id="qUpdCancelWait">${esc(tr('ota_btn_reset'))}</button>
              <button class="btn amber grow" style="font-size:11.5px;padding:6px 10px" id="qUpdForceInterrupt">${esc(tr('ota_force_interrupt_btn'))}</button>
            </div>
          ` : appBusy ? `
            <div class="muted" style="font-size:11.5px;color:var(--cyan)">${esc(au.detail || au.phase || tr('processing'))}</div>
            <div class="progress-bar"><div class="progress-fill" style="width:${Number(au.percent || 0)}%"></div></div>
          ` : ''}
          ${appErr ? `<div style="font-size:11.5px;color:var(--red)">${esc(appErr)}</div>` : ''}
        </div>
      `;
    }

    const cliIdsToShow = Array.from(new Set([
      ...cliUpdates.map(([id]) => id),
      ...(installingCli ? [installingCli] : []),
    ]));
    for (const id of cliIdsToShow) {
      const m = cliMeta(id);
      const u = t.cli_updates?.[id];
      const isNow = installingCli === id;
      const verText = u ? `v${u.current} → v${u.latest}` : (t.cli_versions?.[id] ? `v${t.cli_versions[id]}` : '');
      rowsHtml += `
        <div style="padding:12px;border-radius:12px;border:1px solid var(--border);background:var(--bg-raised);display:flex;flex-direction:column;gap:8px">
          <div style="display:flex;align-items:center;justify-content:space-between;gap:10px">
            <div style="min-width:0">
              <div style="font-weight:700;font-size:13.5px">${esc(m.name)}</div>
              <div class="muted" style="font-size:12px;${isNow ? 'color:var(--cyan)' : ''}">${esc(isNow ? (t.running_job_label || tr('processing')) : verText)}</div>
            </div>
            ${isNow
              ? `<strong style="color:var(--green);font-size:12.5px">${Number(t.job_progress || 0)}%</strong>`
              : `<button class="btn cyan" style="padding:6px 12px;font-size:12px" data-qupd-cli="${esc(id)}" ${anyCliBusy ? 'disabled' : ''}>${esc(tr('update_title'))}</button>`}
          </div>
          ${isNow ? `
            <div class="progress-bar"><div class="progress-fill" style="width:${Number(t.job_progress || 0)}%"></div></div>
            <button class="btn outline full" style="font-size:11.5px;padding:5px 10px" id="qUpdCancelCli">${esc(tr('cancel'))}</button>
          ` : ''}
        </div>
      `;
    }

    if (!rowsHtml) {
      rowsHtml = `<div style="padding:16px;text-align:center;color:var(--green);font-weight:600;font-size:13px">✓ ${esc(tr('updates_all_latest'))}</div>`;
    }

    const html = `
      <div style="display:flex;flex-direction:column;gap:12px">
        <div style="display:flex;align-items:center;justify-content:space-between;gap:8px">
          <h3 style="margin:0;font-size:15.5px">${esc(tr('updates_modal_title'))}</h3>
          <button class="btn outline" style="padding:5px 10px;font-size:11.5px" id="qUpdCheckNow">${esc(tr('updates_check_now'))}</button>
        </div>
        <div style="display:flex;flex-direction:column;gap:8px;max-height:55vh;overflow-y:auto">${rowsHtml}</div>
        <div class="btn-row" style="margin-top:2px">
          ${cliUpdates.length >= 2 && !anyCliBusy ? `<button class="btn cyan grow" id="qUpdAllClis">${esc(tr('updates_all_clis', { n: cliUpdates.length }))}</button>` : ''}
          <button class="btn outline grow" id="qUpdClose">${esc(tr('close'))}</button>
        </div>
      </div>
    `;
    $('modalBox').innerHTML = html;
    $('modalWrap').classList.add('open');
    quickUpdatesModalOpen = true;

    $('qUpdClose')?.addEventListener('click', closeModal);
    $('qUpdAppBtn')?.addEventListener('click', async () => {
      await installAppFromUi().catch(() => {});
      pollOnce();
    });
    $('qUpdForceInterrupt')?.addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      await api('/ui/app_update/force_install', { method: 'POST', body: '{}' }).catch(() => {});
      pollOnce();
    });
    $('qUpdCancelWait')?.addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      await api('/ui/app_update/reset', { method: 'POST', body: '{}' }).catch(() => {});
      pollOnce();
    });
    $('qUpdCheckNow')?.addEventListener('click', async (ev) => {
      ev.currentTarget.disabled = true;
      await Promise.all([
        api('/ui/app_update/check', { method: 'POST', body: '{}' }).catch(() => {}),
        api('/ui/cli/check_updates', { method: 'POST', body: '{}' }).catch(() => {}),
      ]);
      pollOnce();
    });
    $('qUpdCancelCli')?.addEventListener('click', async () => {
      await api('/ui/cli/cancel_job', { method: 'POST', body: '{}' }).catch(() => {});
      pollOnce();
    });
    $('qUpdAllClis')?.addEventListener('click', async () => {
      await api('/ui/cli/update', { method: 'POST', body: JSON.stringify({ all: true }) }).catch(() => {});
      pollOnce();
    });
    $('modalBox').querySelectorAll('[data-qupd-cli]').forEach((b) => {
      b.addEventListener('click', async () => {
        await api('/ui/cli/update', { method: 'POST', body: JSON.stringify({ cli: b.dataset.qupdCli }) }).catch(() => {});
        pollOnce();
      });
    });
  }

  function syncTopUpdateUi(st) {
    const btn = $('btnTopUpdate');
    if (!btn || !st) return;
    const au = st.app_update || {};
    const t = st.termux || {};
    const appHasUpdate = !!au.has_update;
    const appBusy = !!au.busy;
    const cliUpdates = Object.entries(t.cli_updates || {}).filter(([, u]) => u && u.has_update);
    const cliBusy = !!t.installing_cli;
    const count = (appHasUpdate ? 1 : 0) + cliUpdates.length;
    const busy = appBusy || cliBusy;
    const visible = count > 0 || busy;

    btn.style.display = visible ? '' : 'none';
    btn.classList.toggle('updating', busy);
    const dot = $('topUpdateCount');
    if (dot) dot.textContent = busy ? '…' : String(count);

    const parts = [];
    if (appHasUpdate) parts.push(`me.things v${au.latest_version || ''}`);
    for (const [id, u] of cliUpdates) parts.push(`${id} v${u.latest || ''}`);
    btn.title = busy
      ? tr('updates_in_progress')
      : (parts.length ? `${tr('updates_available_tip')}: ${parts.join(', ')}` : tr('updates_modal_title'));

    if (quickUpdatesModalOpen && $('modalWrap')?.classList.contains('open')) {
      renderQuickUpdatesModal(st);
    }
  }

  $('btnTopUpdate')?.addEventListener('click', () => {
    if (uiState) renderQuickUpdatesModal(uiState);
  });

  function attachImagePanZoom(stageEl, imgEl, opts = {}) {
    if (!stageEl || !imgEl) return { reset() {}, zoomBy() {}, getState: () => ({ scale: 1, tx: 0, ty: 0 }) };
    const MIN_SCALE = 1;
    const MAX_SCALE = 16;
    let scale = 1;
    let tx = 0;
    let ty = 0;
    let didMove = false;
    let dragging = false;
    let dragPtrId = null;
    let dragStartX = 0;
    let dragStartY = 0;
    let dragBaseTx = 0;
    let dragBaseTy = 0;
    let touchMode = '';
    let pinchStartDist = 0;
    let pinchStartScale = 1;
    let lastMidX = 0;
    let lastMidY = 0;
    let touchPanStartX = 0;
    let touchPanStartY = 0;
    let touchPanBaseTx = 0;
    let touchPanBaseTy = 0;
    let lastTapTime = 0;
    let lastTapX = 0;
    let lastTapY = 0;

    function getBaseImageSize() {
      const sr = stageEl.getBoundingClientRect();
      const sw = sr.width || stageEl.clientWidth || 1;
      const sh = sr.height || stageEl.clientHeight || 1;
      const cs = typeof window.getComputedStyle === 'function' ? window.getComputedStyle(stageEl) : null;
      const padX = cs ? (parseFloat(cs.paddingLeft) || 0) + (parseFloat(cs.paddingRight) || 0) : 0;
      const padY = cs ? (parseFloat(cs.paddingTop) || 0) + (parseFloat(cs.paddingBottom) || 0) : 0;
      const availW = Math.max(1, sw - padX);
      const availH = Math.max(1, sh - padY);
      const nw = imgEl.naturalWidth || availW;
      const nh = imgEl.naturalHeight || availH;
      const fit = Math.min(availW / nw, availH / nh);
      return { sw, sh, bw: nw * fit, bh: nh * fit, nw, nh };
    }

    function clamp() {
      scale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, scale));
      if (scale <= 1.001) {
        scale = 1;
        tx = 0;
        ty = 0;
        return;
      }
      const { sw, sh, bw, bh } = getBaseImageSize();
      const maxX = Math.max(0, (bw * scale - sw) / 2);
      const maxY = Math.max(0, (bh * scale - sh) / 2);
      tx = Math.max(-maxX, Math.min(maxX, tx));
      ty = Math.max(-maxY, Math.min(maxY, ty));
    }

    function apply() {
      if (scale <= 1.001) {
        imgEl.style.width = '';
        imgEl.style.height = '';
        imgEl.style.maxWidth = '';
        imgEl.style.maxHeight = '';
        imgEl.style.transform = '';
      } else {
        const { bw, bh } = getBaseImageSize();
        imgEl.style.width = `${(bw * scale).toFixed(1)}px`;
        imgEl.style.height = `${(bh * scale).toFixed(1)}px`;
        imgEl.style.maxWidth = 'none';
        imgEl.style.maxHeight = 'none';
        imgEl.style.transform = tx === 0 && ty === 0 ? '' : `translate3d(${tx.toFixed(1)}px, ${ty.toFixed(1)}px, 0)`;
      }
      stageEl.classList.toggle('zoomed', scale > 1.01);
      if (opts.pctEl) opts.pctEl.textContent = `${Math.round(scale * 100)}%`;
      if (typeof opts.onChange === 'function') opts.onChange({ scale, tx, ty });
    }

    function zoomAt(nextScale, clientX, clientY) {
      const clamped = Math.max(MIN_SCALE, Math.min(MAX_SCALE, nextScale));
      const sr = stageEl.getBoundingClientRect();
      const cx = sr.left + sr.width / 2;
      const cy = sr.top + sr.height / 2;
      const ox = (typeof clientX === 'number' ? clientX : cx) - cx;
      const oy = (typeof clientY === 'number' ? clientY : cy) - cy;
      const k = clamped / (scale || 1);
      tx = ox - (ox - tx) * k;
      ty = oy - (oy - ty) * k;
      scale = clamped;
      clamp();
      apply();
    }

    function reset() {
      scale = 1;
      tx = 0;
      ty = 0;
      didMove = false;
      dragging = false;
      stageEl.classList.remove('dragging');
      apply();
    }

    function toggleSmartZoom(clientX, clientY) {
      if (scale > 1.05) {
        reset();
        return;
      }
      const { sh, bh, nw, nh } = getBaseImageSize();
      const isPanorama = nw > 0 && nh > 0 && (nw / nh) > 2.2 && bh > 0 && sh > bh;
      const target = isPanorama ? Math.min(10, Math.max(2.5, sh / bh)) : 2.5;
      zoomAt(target, clientX, clientY);
    }

    function isHudTarget(target) {
      return !!(target && target.closest && target.closest('.img-zoom-hud, .lightbox-top, button, a'));
    }

    stageEl.addEventListener('wheel', (e) => {
      if (isHudTarget(e.target)) return;
      e.preventDefault();
      if (!e.ctrlKey && scale > 1.01 && Math.abs(e.deltaX) > Math.abs(e.deltaY)) {
        tx -= e.deltaX;
        ty -= e.deltaY;
        clamp();
        apply();
        return;
      }
      const factor = Math.exp(-e.deltaY * 0.0025);
      zoomAt(scale * factor, e.clientX, e.clientY);
    }, { passive: false });

    stageEl.addEventListener('pointerdown', (e) => {
      if (e.pointerType === 'touch' || e.button !== 0 || isHudTarget(e.target)) return;
      didMove = false;
      if (scale <= 1.01) return;
      dragging = true;
      dragPtrId = e.pointerId;
      dragStartX = e.clientX;
      dragStartY = e.clientY;
      dragBaseTx = tx;
      dragBaseTy = ty;
      stageEl.classList.add('dragging');
      try { stageEl.setPointerCapture(e.pointerId); } catch (_) {}
    });

    stageEl.addEventListener('pointermove', (e) => {
      if (!dragging || e.pointerId !== dragPtrId) return;
      const dx = e.clientX - dragStartX;
      const dy = e.clientY - dragStartY;
      if (Math.hypot(dx, dy) > 4) didMove = true;
      tx = dragBaseTx + dx;
      ty = dragBaseTy + dy;
      clamp();
      apply();
    });

    const endPtrDrag = (e) => {
      if (!dragging || e.pointerId !== dragPtrId) return;
      dragging = false;
      dragPtrId = null;
      stageEl.classList.remove('dragging');
      try { stageEl.releasePointerCapture(e.pointerId); } catch (_) {}
    };
    stageEl.addEventListener('pointerup', endPtrDrag);
    stageEl.addEventListener('pointercancel', endPtrDrag);

    stageEl.addEventListener('dblclick', (e) => {
      if (isHudTarget(e.target)) return;
      e.preventDefault();
      toggleSmartZoom(e.clientX, e.clientY);
    });

    stageEl.addEventListener('touchstart', (e) => {
      if (isHudTarget(e.target)) return;
      didMove = false;
      if (e.touches.length === 2) {
        e.preventDefault();
        touchMode = 'pinch';
        const t0 = e.touches[0], t1 = e.touches[1];
        pinchStartDist = Math.hypot(t1.clientX - t0.clientX, t1.clientY - t0.clientY) || 1;
        pinchStartScale = scale;
        lastMidX = (t0.clientX + t1.clientX) / 2;
        lastMidY = (t0.clientY + t1.clientY) / 2;
      } else if (e.touches.length === 1) {
        const t = e.touches[0];
        touchMode = 'pan';
        touchPanStartX = t.clientX;
        touchPanStartY = t.clientY;
        touchPanBaseTx = tx;
        touchPanBaseTy = ty;
      }
    }, { passive: false });

    stageEl.addEventListener('touchmove', (e) => {
      if (isHudTarget(e.target)) return;
      if (e.touches.length === 2) {
        e.preventDefault();
        didMove = true;
        const t0 = e.touches[0], t1 = e.touches[1];
        const dist = Math.hypot(t1.clientX - t0.clientX, t1.clientY - t0.clientY) || 1;
        const midX = (t0.clientX + t1.clientX) / 2;
        const midY = (t0.clientY + t1.clientY) / 2;
        if (touchMode !== 'pinch') {
          touchMode = 'pinch';
          pinchStartDist = dist;
          pinchStartScale = scale;
        } else {
          tx += midX - lastMidX;
          ty += midY - lastMidY;
          zoomAt(pinchStartScale * (dist / pinchStartDist), midX, midY);
        }
        lastMidX = midX;
        lastMidY = midY;
      } else if (e.touches.length === 1 && touchMode === 'pan' && scale > 1.01) {
        e.preventDefault();
        const t = e.touches[0];
        const dx = t.clientX - touchPanStartX;
        const dy = t.clientY - touchPanStartY;
        if (Math.hypot(dx, dy) > 4) didMove = true;
        tx = touchPanBaseTx + dx;
        ty = touchPanBaseTy + dy;
        clamp();
        apply();
      }
    }, { passive: false });

    stageEl.addEventListener('touchend', (e) => {
      if (isHudTarget(e.target)) return;
      if (e.touches.length === 1) {
        const t = e.touches[0];
        touchMode = 'pan';
        touchPanStartX = t.clientX;
        touchPanStartY = t.clientY;
        touchPanBaseTx = tx;
        touchPanBaseTy = ty;
        return;
      }
      if (e.touches.length === 0) {
        const wasSingleTap = touchMode === 'pan' && !didMove && e.changedTouches.length === 1;
        touchMode = '';
        if (wasSingleTap) {
          const t = e.changedTouches[0];
          const now = Date.now();
          if (now - lastTapTime < 300 && Math.hypot(t.clientX - lastTapX, t.clientY - lastTapY) < 30) {
            e.preventDefault();
            lastTapTime = 0;
            toggleSmartZoom(t.clientX, t.clientY);
          } else {
            lastTapTime = now;
            lastTapX = t.clientX;
            lastTapY = t.clientY;
          }
        }
      }
    }, { passive: false });

    stageEl.addEventListener('touchcancel', () => {
      touchMode = '';
    });

    imgEl.addEventListener('load', () => {
      clamp();
      apply();
    });

    return {
      reset,
      zoomBy: (mult) => zoomAt(scale * mult),
      setScale: (s) => zoomAt(s),
      wasDragged: () => didMove,
      getState: () => ({ scale, tx, ty }),
    };
  }

  let lightboxPanZoom = null;
  let lightboxMeta = null;
  function ensureLightboxPanZoom() {
    if (!lightboxPanZoom && $('lightbox') && $('lightboxImg')) {
      lightboxPanZoom = attachImagePanZoom($('lightbox'), $('lightboxImg'), { pctEl: $('lbZoomReset') });
    }
    return lightboxPanZoom;
  }

  function showLightbox(src, opts = {}) {
    const lb = $('lightbox');
    const img = $('lightboxImg');
    if (!lb || !img) return;
    const pz = ensureLightboxPanZoom();
    img.src = src;
    const dlUrl = opts.downloadUrl || src || '';
    const dlName = opts.downloadName || opts.title || 'image.jpg';
    const rawUrl = opts.rawUrl || (dlUrl.startsWith('/files/') ? dlUrl : '');
    lightboxMeta = { url: dlUrl, rawUrl, name: dlName };
    if ($('lightboxTitle')) $('lightboxTitle').textContent = opts.title || '';
    const primaryBtn = $('lbPrimaryAct');
    const moreBtn = $('lbMoreBtn');
    const useShare = typeof hasNativeShare === 'function' && hasNativeShare();
    if (primaryBtn) {
      if (dlUrl) {
        primaryBtn.style.display = 'inline-flex';
        primaryBtn.innerHTML = useShare
          ? `${uiIco('share', 13)}<span>${esc(tr('action_share'))}</span>`
          : `${uiIco('download', 13)}<span>${esc(tr('file_download'))}</span>`;
      } else {
        primaryBtn.style.display = 'none';
      }
    }
    if (moreBtn) {
      if (dlUrl) {
        moreBtn.style.display = 'inline-flex';
        moreBtn.innerHTML = uiIco('more', 16);
        moreBtn.title = tr('action_more');
      } else {
        moreBtn.style.display = 'none';
      }
    }
    lb.classList.add('open');
    pz?.reset();
  }
  function closeLightbox() {
    if (typeof closeCardMenu === 'function') closeCardMenu();
    $('lightbox')?.classList.remove('open');
    lightboxPanZoom?.reset();
  }
  $('lbPrimaryAct')?.addEventListener('click', (e) => {
    e.stopPropagation();
    if (!lightboxMeta?.url) return;
    if (typeof hasNativeShare === 'function' && hasNativeShare()) {
      shareArtifactUrl(lightboxMeta.url, lightboxMeta.name, 'image/*');
    } else if (typeof saveArtifactUrl === 'function') {
      saveArtifactUrl(lightboxMeta.url, lightboxMeta.name, 'image/*');
    }
  });
  $('lbMoreBtn')?.addEventListener('click', (e) => {
    e.stopPropagation();
    if (!lightboxMeta?.url || typeof openCardMenu !== 'function') return;
    const items = [];
    if (lightboxMeta.rawUrl && lightboxMeta.rawUrl.startsWith('/files/') && typeof openCreationTransferModal === 'function') {
      items.push({
        id: 'send_peer',
        icon: 'send',
        label: tr('action_send_peer_dots'),
        hint: 'me.me',
        onClick: () => {
          closeLightbox();
          openCreationTransferModal({ kind: 'file', path: lightboxMeta.rawUrl, name: lightboxMeta.name, title: lightboxMeta.name });
        },
      });
    }
    if (typeof hasNativeShare === 'function' && hasNativeShare()) {
      items.push({
        id: 'share',
        icon: 'share',
        label: tr('action_share_dots'),
        hint: 'Android',
        onClick: () => shareArtifactUrl(lightboxMeta.url, lightboxMeta.name, 'image/*'),
      });
    }
    items.push({
      id: 'save',
      icon: 'download',
      label: tr('action_save_device'),
      onClick: () => saveArtifactUrl(lightboxMeta.url, lightboxMeta.name, 'image/*'),
    });
    openCardMenu($('lbMoreBtn'), items);
  });
  $('lightboxClose')?.addEventListener('click', (e) => { e.stopPropagation(); closeLightbox(); });
  $('lbZoomIn')?.addEventListener('click', (e) => { e.stopPropagation(); ensureLightboxPanZoom()?.zoomBy(1.5); });
  $('lbZoomOut')?.addEventListener('click', (e) => { e.stopPropagation(); ensureLightboxPanZoom()?.zoomBy(1 / 1.5); });
  $('lbZoomReset')?.addEventListener('click', (e) => { e.stopPropagation(); ensureLightboxPanZoom()?.reset(); });
  $('lightbox')?.addEventListener('click', (e) => {
    if (e.target !== $('lightbox')) return;
    if (lightboxPanZoom?.wasDragged()) return;
    closeLightbox();
  });
  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && $('lightbox')?.classList.contains('open')) closeLightbox();
  });

  /* Tabs (Wide >= 860px docks Brain/Settings into Right Workspace Pane; Narrow < 860px uses full page) */
  const WIDE_RIGHT_PANE_MQ = '(min-width: 860px)';
  function isWideRightPane() {
    try {
      if (window.matchMedia) return !!window.matchMedia(WIDE_RIGHT_PANE_MQ).matches;
    } catch (_) {}
    return window.innerWidth >= 860;
  }

  function activateDevicePageData(tab) {
    if (tab === 'brain' && typeof loadBrain === 'function') loadBrain(true);
    if (tab === 'settings') {
      if (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) {
        if (typeof loadRemoteDeviceSettings === 'function') loadRemoteDeviceSettings(true);
      } else {
        api('/ui/termux/sync', { method: 'POST' }).catch(() => {});
        if (uiState) renderSettings(uiState, true);
      }
    }
  }

  function switchTab(tab) {
    if (typeof closeDeviceToolsPopover === 'function') closeDeviceToolsPopover();
    if (typeof closeStatusPopover === 'function') closeStatusPopover();
    const isDevicePage = tab === 'brain' || tab === 'settings';
    if (isDevicePage && isWideRightPane() && typeof openToolTab === 'function') {
      activeTab = 'agent';
      document.querySelectorAll('.page').forEach((p) => p.classList.remove('active'));
      $('page-agent')?.classList.add('active');
      document.querySelectorAll('.nav-item').forEach((n) => n.classList.toggle('active', n.dataset.tab === tab));
      const topAct = $('chatTopActions');
      if (topAct) topAct.style.display = 'flex';
      if (typeof mountPageContent === 'function') mountPageContent(tab, true);
      openToolTab(tab);
      if (typeof syncRemoteChromeUi === 'function') syncRemoteChromeUi();
      if (typeof syncWsHeaderButtons === 'function') syncWsHeaderButtons();
      activateDevicePageData(tab);
      return;
    }
    if (isDevicePage && typeof mountPageContent === 'function') {
      mountPageContent(tab, false);
    }
    activeTab = tab;
    document.querySelectorAll('.page').forEach((p) => p.classList.remove('active'));
    $('page-' + tab).classList.add('active');
    document.querySelectorAll('.nav-item').forEach((n) => n.classList.toggle('active', n.dataset.tab === tab));
    document.querySelectorAll('.drawer-nav-btn').forEach((n) => n.classList.toggle('active', n.dataset.drawerTab === tab));
    const topAct = $('chatTopActions');
    if (topAct) topAct.style.display = tab === 'agent' ? 'flex' : 'none';
    if (typeof syncRemoteChromeUi === 'function') syncRemoteChromeUi();
    if (typeof syncWsHeaderButtons === 'function') syncWsHeaderButtons();
    if (isDevicePage) activateDevicePageData(tab);
  }
  try {
    window.matchMedia?.(WIDE_RIGHT_PANE_MQ)?.addEventListener?.('change', () => {
      if (isWideRightPane()) {
        if (activeTab === 'brain' || activeTab === 'settings') {
          switchTab(activeTab);
        }
      } else if (typeof mapOpen !== 'undefined' && mapOpen && typeof activeWsTab !== 'undefined') {
        if (activeWsTab === 'brain' || activeWsTab === 'settings') {
          const target = activeWsTab;
          if (typeof closeWorkspaceTab === 'function') closeWorkspaceTab(target);
          switchTab(target);
        }
      }
    });
  } catch (_) {}
  document.querySelectorAll('.nav-item').forEach((btn) => {
    btn.addEventListener('click', () => switchTab(btn.dataset.tab));
  });

  /* Custom In-App System Dialogs (replaces browser alert / confirm / prompt) */
  let sysDialogQueue = Promise.resolve();
  function openSysDialog({ kind = 'alert', title = '', message = '', defaultValue = '', placeholder = '', okText = '', cancelText = '', danger = false }) {
    const run = () => new Promise((resolve) => {
      const wrap = $('sysDialogWrap');
      const box = $('sysDialogBox');
      if (!wrap || !box) {
        resolve(kind === 'prompt' ? null : (kind === 'confirm' ? false : undefined));
        return;
      }
      const okLabel = okText || (kind === 'alert' ? 'OK' : (danger ? tr('delete') : 'OK'));
      const cancelLabel = cancelText || tr('cancel');
      const okCls = danger ? 'btn danger grow' : 'btn primary grow';
      const titleHtml = title ? `<h3 class="sys-dialog-title">${esc(title)}</h3>` : '';
      const msgHtml = `<p class="sys-dialog-msg">${esc(String(message ?? ''))}</p>`;
      const inputHtml = kind === 'prompt'
        ? `<input class="field" id="sysDlgInput" value="${esc(String(defaultValue ?? ''))}" placeholder="${esc(String(placeholder ?? ''))}" autocomplete="off" />`
        : '';
      const btnsHtml = kind === 'alert'
        ? `<div class="btn-row"><button type="button" class="btn primary grow" id="sysDlgOk">${esc(okLabel)}</button></div>`
        : `<div class="btn-row">
            <button type="button" class="btn outline grow" id="sysDlgCancel">${esc(cancelLabel)}</button>
            <button type="button" class="${okCls}" id="sysDlgOk">${esc(okLabel)}</button>
          </div>`;

      box.innerHTML = `${titleHtml}${msgHtml}${inputHtml}${btnsHtml}`;
      wrap.classList.add('open');

      let settled = false;
      const finish = (val) => {
        if (settled) return;
        settled = true;
        wrap.classList.remove('open');
        box.innerHTML = '';
        wrap.removeEventListener('click', onBackdrop);
        document.removeEventListener('keydown', onKeyDown, true);
        resolve(val);
      };
      const cancelVal = kind === 'prompt' ? null : (kind === 'confirm' ? false : undefined);
      const confirmVal = () => (kind === 'prompt' ? ($('sysDlgInput')?.value ?? '') : (kind === 'confirm' ? true : undefined));

      const onBackdrop = (ev) => {
        if (ev.target === wrap) finish(cancelVal);
      };
      const onKeyDown = (ev) => {
        if (!wrap.classList.contains('open')) return;
        if (ev.key === 'Escape') {
          ev.preventDefault();
          ev.stopPropagation();
          finish(cancelVal);
        } else if (ev.key === 'Enter' && !ev.isComposing) {
          ev.preventDefault();
          ev.stopPropagation();
          finish(confirmVal());
        }
      };

      wrap.addEventListener('click', onBackdrop);
      document.addEventListener('keydown', onKeyDown, true);
      $('sysDlgOk')?.addEventListener('click', () => finish(confirmVal()));
      $('sysDlgCancel')?.addEventListener('click', () => finish(cancelVal));

      const inp = $('sysDlgInput');
      if (inp) {
        inp.focus();
        try { inp.select(); } catch (_) {}
      } else {
        $('sysDlgOk')?.focus();
      }
    });
    const next = sysDialogQueue.then(run, run);
    sysDialogQueue = next.then(() => {}, () => {});
    return next;
  }

  function uiAlert(message, opts = {}) {
    return openSysDialog({ ...opts, kind: 'alert', message });
  }
  function uiConfirm(message, opts = {}) {
    return openSysDialog({ ...opts, kind: 'confirm', message });
  }
  function uiPrompt(message, defaultValue = '', opts = {}) {
    return openSysDialog({ ...opts, kind: 'prompt', message, defaultValue });
  }

  function confirmDelete(name) {
    return uiConfirm(tr('remove_item', { name }), { danger: true, okText: tr('delete') });
  }

  function failureText(err) {
    const key = err?.message;
    return tr(['session_busy', 'session_changed', 'agent_unavailable', 'max_concurrent_sessions'].includes(key) ? key : 'request_failed');
  }

  async function checkedApi(path, body, method = 'POST') {
    const result = await api(path, { method, body: JSON.stringify(body) });
    if (!result.ok) throw new Error(result.error);
    return result;
  }
