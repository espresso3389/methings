  /* Interactive Roborock + Photo-Pin Floorplan Renderer */
  let slamMapData = null;
  const slamViewState = { zoom: 1.0, panX: 0, panY: 0 };
  let slamMapView = null;

  function renderInteractiveSlamCanvas(canvas, data, viewState = { zoom: 1.0, panX: 0, panY: 0 }) {
    if (!canvas || !data) return null;
    const zoomFactor = viewState.zoom || 1.0;
    const panX = viewState.panX || 0;
    const panY = viewState.panY || 0;
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const rect = canvas.getBoundingClientRect();
    const cssW = Math.max(240, Math.round(rect.width || 340));
    const cssH = Math.max(180, Math.round(rect.height || 220));
    if (canvas.width !== Math.round(cssW * dpr) || canvas.height !== Math.round(cssH * dpr)) {
      canvas.width = Math.round(cssW * dpr);
      canvas.height = Math.round(cssH * dpr);
    }
    const ctx = canvas.getContext('2d');
    if (!ctx) return null;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

    // Background
    ctx.fillStyle = '#090d16';
    ctx.fillRect(0, 0, cssW, cssH);

    const cs = data.cell_size_m || 0.12;
    const pose = data.pose || { x: 0, y: 0, yaw_deg: 0 };
    const free = data.free || [];
    const visited = data.visited || [];
    const obstacles = data.obstacles || [];
    const trail = data.trail || [];
    const landmarks = data.landmarks || [];
    const lostMarkers = data.lost_markers || [];
    const photos = data.photos || [];
    const submapActive = !!data.submap_active;
    const submapId = data.submap_id || 'sub';

    // Compute world bounding box
    let minX = pose.x - 1.2, maxX = pose.x + 1.2, minY = pose.y - 1.2, maxY = pose.y + 1.2;
    const expandCell = (arr) => {
      for (let i = 0; i < arr.length; i++) {
        const wx = arr[i][0] * cs, wy = arr[i][1] * cs;
        if (wx < minX) minX = wx; if (wx > maxX) maxX = wx;
        if (wy < minY) minY = wy; if (wy > maxY) maxY = wy;
      }
    };
    expandCell(free); expandCell(visited); expandCell(obstacles);
    for (const p of photos) {
      if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x;
      if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y;
    }
    for (const lm of landmarks) {
      if (lm.x < minX) minX = lm.x; if (lm.x > maxX) maxX = lm.x;
      if (lm.y < minY) minY = lm.y; if (lm.y > maxY) maxY = lm.y;
    }
    for (const m of lostMarkers) {
      if (m.x < minX) minX = m.x; if (m.x > maxX) maxX = m.x;
      if (m.y < minY) minY = m.y; if (m.y > maxY) maxY = m.y;
    }
    const padM = 0.5;
    minX -= padM; maxX += padM; minY -= padM; maxY += padM;
    const spanX = Math.max(2.0, maxX - minX);
    const spanY = Math.max(2.0, maxY - minY);
    const baseScale = Math.min((cssW - 24) / spanX, (cssH - 24) / spanY);
    const scale = baseScale * zoomFactor;
    const cxWorld = (minX + maxX) * 0.5;
    const cyWorld = (minY + maxY) * 0.5;
    const toPx = (wx, wy) => [
      cssW * 0.5 + panX + (wx - cxWorld) * scale,
      cssH * 0.5 + panY - (wy - cyWorld) * scale,
    ];
    const fromPx = (px, py) => [
      cxWorld + (px - cssW * 0.5 - panX) / scale,
      cyWorld - (py - cssH * 0.5 - panY) / scale,
    ];

    // 1m metric grid
    ctx.strokeStyle = 'rgba(148, 163, 184, 0.10)';
    ctx.lineWidth = 1;
    const gx0 = Math.floor(minX - 2), gx1 = Math.ceil(maxX + 2);
    const gy0 = Math.floor(minY - 2), gy1 = Math.ceil(maxY + 2);
    for (let x = gx0; x <= gx1; x++) {
      const [px] = toPx(x, 0);
      ctx.beginPath(); ctx.moveTo(px, 0); ctx.lineTo(px, cssH); ctx.stroke();
    }
    for (let y = gy0; y <= gy1; y++) {
      const [, py] = toPx(0, y);
      ctx.beginPath(); ctx.moveTo(0, py); ctx.lineTo(cssW, py); ctx.stroke();
    }

    // Connected floor tiles (Roborock-style seamless fill)
    const tilePx = Math.max(2.5, cs * scale + 0.9);
    const drawCells = (arr, color, inset = 0) => {
      ctx.fillStyle = color;
      const sz = Math.max(2, tilePx - inset * 2);
      const half = sz * 0.5;
      for (let i = 0; i < arr.length; i++) {
        const [px, py] = toPx(arr[i][0] * cs, arr[i][1] * cs);
        ctx.fillRect(px - half, py - half, sz, sz);
      }
    };
    drawCells(free, '#162338', 0);
    drawCells(visited, '#1e3c4c', 0);
    // Crisp solid walls & furniture
    drawCells(obstacles, 'rgba(248, 113, 113, 0.28)', -1.2);
    drawCells(obstacles, '#f87171', 0.4);

    // Jump-filtered smooth trail (breaks lines on > 0.55m jumps so no spaghetti!)
    if (trail.length >= 2) {
      ctx.lineWidth = 2.0;
      ctx.lineCap = 'round';
      for (let i = 1; i < trail.length; i++) {
        const [x0, y0] = trail[i - 1], [x1, y1] = trail[i];
        if (Math.hypot(x1 - x0, y1 - y0) > 0.55) continue;
        const alpha = 0.18 + 0.72 * (i / trail.length);
        ctx.strokeStyle = `rgba(56, 189, 248, ${alpha.toFixed(2)})`;
        const [p0x, p0y] = toPx(x0, y0);
        const [p1x, p1y] = toPx(x1, y1);
        ctx.beginPath(); ctx.moveTo(p0x, p0y); ctx.lineTo(p1x, p1y); ctx.stroke();
      }
    }

    // Active goal ring
    if (data.goal) {
      const [gx, gy] = toPx(data.goal.x, data.goal.y);
      ctx.strokeStyle = '#fbbf24';
      ctx.lineWidth = 2.2;
      ctx.beginPath(); ctx.arc(gx, gy, 8, 0, Math.PI * 2); ctx.stroke();
    }

    // Photo keyframe pins (clickable cyan camera cones + dots)
    const photoPins = [];
    for (const p of photos) {
      const [px, py] = toPx(p.x, p.y);
      const rad = (p.yaw_deg || 0) * Math.PI / 180;
      const fx = Math.sin(rad), fy = -Math.cos(rad);
      ctx.fillStyle = p.tag ? 'rgba(52, 211, 153, 0.22)' : 'rgba(34, 211, 238, 0.16)';
      ctx.beginPath();
      ctx.moveTo(px, py);
      ctx.arc(px, py, 16, Math.atan2(fy, fx) - 0.42, Math.atan2(fy, fx) + 0.42);
      ctx.closePath();
      ctx.fill();
      ctx.fillStyle = p.tag ? '#34d399' : '#22d3ee';
      ctx.beginPath(); ctx.arc(px, py, p.tag ? 4.8 : 3.6, 0, Math.PI * 2); ctx.fill();
      ctx.strokeStyle = '#090d16'; ctx.lineWidth = 1.2; ctx.stroke();
      if (p.tag) {
        ctx.font = 'bold 10px sans-serif';
        const tw = ctx.measureText(p.tag).width;
        ctx.fillStyle = 'rgba(6, 78, 59, 0.88)';
        ctx.fillRect(px + 6, py - 14, tw + 8, 15);
        ctx.fillStyle = '#a7f3d0';
        ctx.fillText(p.tag, px + 10, py - 3);
      }
      photoPins.push({ px, py, photo: p });
    }

    // Landmark pills
    const lmPins = [];
    for (const lm of landmarks) {
      const [lx, ly] = toPx(lm.x, lm.y);
      ctx.fillStyle = '#10b981';
      ctx.beginPath(); ctx.arc(lx, ly, 5, 0, Math.PI * 2); ctx.fill();
      ctx.font = 'bold 11px sans-serif';
      const tw = ctx.measureText(lm.label).width;
      ctx.fillStyle = 'rgba(16, 185, 129, 0.92)';
      ctx.fillRect(lx - tw * 0.5 - 5, ly - 22, tw + 10, 16);
      ctx.fillStyle = '#052e16';
      ctx.fillText(lm.label, lx - tw * 0.5, ly - 10);
      lmPins.push({ px: lx, py: ly, lm });
    }

    // Lost / Tipped warning markers (amber triangles)
    const lostPins = [];
    for (const m of lostMarkers) {
      const [lx, ly] = toPx(m.x, m.y);
      ctx.fillStyle = '#f59e0b';
      ctx.beginPath();
      ctx.moveTo(lx, ly - 8);
      ctx.lineTo(lx - 7, ly + 5);
      ctx.lineTo(lx + 7, ly + 5);
      ctx.closePath();
      ctx.fill();
      ctx.strokeStyle = '#090d16'; ctx.lineWidth = 1.2; ctx.stroke();
      const lbl = m.reason === 'tipped_over' ? tr('map_tip') : tr('map_lost');
      ctx.font = 'bold 10px sans-serif';
      const tw = ctx.measureText(lbl).width;
      ctx.fillStyle = 'rgba(120, 53, 15, 0.92)';
      ctx.fillRect(lx - tw * 0.5 - 4, ly - 23, tw + 8, 14);
      ctx.fillStyle = '#fef3c7';
      ctx.fillText(lbl, lx - tw * 0.5, ly - 13);
      lostPins.push({ px: lx, py: ly, marker: m });
    }

    // Robot avatar + 60 deg live camera FOV cone
    const [rx, ry] = toPx(pose.x, pose.y);
    const rRad = (pose.yaw_deg || 0) * Math.PI / 180;
    const rAng = Math.atan2(-Math.cos(rRad), Math.sin(rRad));
    ctx.fillStyle = 'rgba(129, 140, 248, 0.22)';
    ctx.beginPath();
    ctx.moveTo(rx, ry);
    ctx.arc(rx, ry, 28, rAng - 0.52, rAng + 0.52);
    ctx.closePath();
    ctx.fill();
    ctx.save();
    ctx.translate(rx, ry);
    ctx.rotate(rRad);
    ctx.fillStyle = '#ffffff';
    ctx.beginPath();
    ctx.moveTo(0, -10); ctx.lineTo(7, 7); ctx.lineTo(0, 4); ctx.lineTo(-7, 7); ctx.closePath();
    ctx.fill();
    ctx.restore();

    // Scale bar (1.0m) + N compass
    const barPx = Math.max(24, Math.min(100, scale));
    const barLabel = barPx >= scale * 0.95 ? '1.0m' : `${(barPx / scale).toFixed(1)}m`;
    ctx.strokeStyle = 'rgba(226, 232, 240, 0.75)';
    ctx.lineWidth = 2;
    ctx.beginPath();
    ctx.moveTo(10, cssH - 12); ctx.lineTo(10 + barPx, cssH - 12);
    ctx.moveTo(10, cssH - 16); ctx.lineTo(10, cssH - 8);
    ctx.moveTo(10 + barPx, cssH - 16); ctx.lineTo(10 + barPx, cssH - 8);
    ctx.stroke();
    ctx.fillStyle = 'rgba(226, 232, 240, 0.85)';
    ctx.font = '10px monospace';
    ctx.fillText(barLabel, 14 + barPx, cssH - 9);
    ctx.fillText('N ↑', 10, 15);

    if (submapActive) {
      const badge = tr('submap_badge', { id: submapId });
      ctx.font = 'bold 11px monospace';
      const tw = ctx.measureText(badge).width;
      const bw = tw + 16, bh = 22, bx = Math.max(46, cssW - bw - 10), by = 8;
      ctx.fillStyle = 'rgba(245, 158, 11, 0.22)';
      ctx.strokeStyle = 'rgba(245, 158, 11, 0.85)';
      ctx.lineWidth = 1.2;
      ctx.beginPath();
      ctx.roundRect ? ctx.roundRect(bx, by, bw, bh, 6) : ctx.rect(bx, by, bw, bh);
      ctx.fill(); ctx.stroke();
      ctx.fillStyle = '#fde68a';
      ctx.fillText(badge, bx + 8, by + 15);
    }

    return { fromPx, photoPins, lmPins, lostPins };
  }

  function handleSlamCanvasTap(canvas, view, ev) {
    if (!view) return;
    const rect = canvas.getBoundingClientRect();
    const x = ev.clientX - rect.left;
    const y = ev.clientY - rect.top;

    // 1. Hit-test photo pins first (22px radius)
    let bestPin = null, bestD = 22;
    for (const item of view.photoPins) {
      const d = Math.hypot(item.px - x, item.py - y);
      if (d < bestD) { bestD = d; bestPin = item; }
    }
    if (bestPin) {
      const p = bestPin.photo;
      const title = p.tag ? `📷 ${p.tag} (#${p.id})` : `📷 #${p.id}`;
      openWorkspaceTab({
        id: `pin_${p.id}`,
        title,
        kind: 'image',
        url: typeof peerUrl === 'function' ? peerUrl(p.url || '') : (p.url || ''),
        subtitle: tr('pin_sub', { x: p.x, y: p.y, yaw: p.yaw_deg }),
        goPrompt: tr('pin_go_prompt', { id: p.id, x: p.x, y: p.y, yaw: p.yaw_deg }),
      });
      return;
    }

    // 2. Hit-test landmarks
    for (const item of view.lmPins) {
      if (Math.hypot(item.px - x, item.py - y) < 24) {
        const lm = item.lm;
        openModal(`
          <h3>🟢 ${esc(lm.label)}</h3>
          <div class="muted" style="font-family:var(--font-mono)">📍 (${lm.x}m, ${lm.y}m) · ${lm.yaw_deg}°</div>
          <div class="btn-row">
            <button class="btn outline grow" onclick="window._closeModal()">${esc(tr('close'))}</button>
            <button class="btn cyan grow" id="btnMapGoLm">${esc(tr('go_here'))}</button>
          </div>
        `);
        $('btnMapGoLm').onclick = () => {
          closeModal();
          sendPrompt(tr('go_lm_prompt', { label: lm.label, x: lm.x, y: lm.y }), { interrupt: true });
        };
        return;
      }
    }

    // 3. Empty floor tap -> offer "Go here"
    const [wx, wy] = view.fromPx(x, y);
    const rx = wx.toFixed(2), ry = wy.toFixed(2);
    openModal(`
      <h3>${esc(tr('map_point_h3'))}</h3>
      <div class="muted" style="font-family:var(--font-mono)">${esc(tr('coords_label', { x: rx, y: ry }))}</div>
      <div class="btn-row">
        <button class="btn outline grow" onclick="window._closeModal()">${esc(tr('cancel'))}</button>
        <button class="btn cyan grow" id="btnMapGoPt">${esc(tr('move_here'))}</button>
      </div>
    `);
    $('btnMapGoPt').onclick = () => {
      closeModal();
      sendPrompt(tr('move_pt_prompt', { x: rx, y: ry }), { interrupt: true });
    };
  }

  function attachSlamGestures(canvas, state, onRedraw, onTap) {
    const pointers = new Map();
    let downX = 0, downY = 0;
    let moved = false;
    let wasPinch = false;
    let lastPinchDist = 0;
    let lastPinchMidX = 0, lastPinchMidY = 0;

    const zoomAround = (newZoom, ax, ay) => {
      const rect = canvas.getBoundingClientRect();
      const clamped = Math.max(0.4, Math.min(6.0, newZoom));
      const ratio = clamped / state.zoom;
      const ox = ax - rect.width * 0.5;
      const oy = ay - rect.height * 0.5;
      state.panX = ox - (ox - state.panX) * ratio;
      state.panY = oy - (oy - state.panY) * ratio;
      state.zoom = clamped;
    };

    canvas.addEventListener('pointerdown', (e) => {
      if (e.pointerType === 'mouse' && e.button !== 0) return;
      canvas.setPointerCapture?.(e.pointerId);
      pointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
      if (pointers.size === 1) {
        downX = e.clientX;
        downY = e.clientY;
        moved = false;
        wasPinch = false;
        canvas.style.cursor = 'grabbing';
      } else if (pointers.size === 2) {
        wasPinch = true;
        moved = true;
        const pts = [...pointers.values()];
        lastPinchDist = Math.hypot(pts[1].x - pts[0].x, pts[1].y - pts[0].y) || 1;
        lastPinchMidX = (pts[0].x + pts[1].x) * 0.5;
        lastPinchMidY = (pts[0].y + pts[1].y) * 0.5;
      }
    });

    canvas.addEventListener('pointermove', (e) => {
      const prev = pointers.get(e.pointerId);
      if (!prev) return;
      const dx = e.clientX - prev.x;
      const dy = e.clientY - prev.y;
      pointers.set(e.pointerId, { x: e.clientX, y: e.clientY });

      if (pointers.size === 1 && !wasPinch) {
        if (!moved && Math.hypot(e.clientX - downX, e.clientY - downY) > 6) {
          moved = true;
        }
        if (moved) {
          state.panX += dx;
          state.panY += dy;
          onRedraw();
        }
      } else if (pointers.size === 2) {
        const pts = [...pointers.values()];
        const dist = Math.hypot(pts[1].x - pts[0].x, pts[1].y - pts[0].y) || 1;
        const midX = (pts[0].x + pts[1].x) * 0.5;
        const midY = (pts[0].y + pts[1].y) * 0.5;
        const rect = canvas.getBoundingClientRect();
        state.panX += midX - lastPinchMidX;
        state.panY += midY - lastPinchMidY;
        zoomAround(state.zoom * (dist / lastPinchDist), midX - rect.left, midY - rect.top);
        lastPinchDist = dist;
        lastPinchMidX = midX;
        lastPinchMidY = midY;
        onRedraw();
      }
    });

    const endPointer = (e) => {
      const had = pointers.has(e.pointerId);
      pointers.delete(e.pointerId);
      if (pointers.size === 0) {
        canvas.style.cursor = 'grab';
        if (had && !moved && !wasPinch && e.type === 'pointerup') {
          onTap(e);
        }
      } else if (pointers.size === 1) {
        // Prevent jump when lifting 1 finger from a pinch
        wasPinch = true;
      }
    };
    canvas.addEventListener('pointerup', endPointer);
    canvas.addEventListener('pointercancel', endPointer);

    canvas.addEventListener('wheel', (e) => {
      e.preventDefault();
      const rect = canvas.getBoundingClientRect();
      const factor = Math.exp(-e.deltaY * 0.0018);
      zoomAround(state.zoom * factor, e.clientX - rect.left, e.clientY - rect.top);
      onRedraw();
    }, { passive: false });
  }

  async function fetchAndDrawSlamMap() {
    const base = typeof peerApiPrefix === 'function' ? peerApiPrefix() : '';
    try {
      const data = await api(`${base}/ui/slam_map.json`);
      if ((typeof peerApiPrefix === 'function' ? peerApiPrefix() : '') !== base) return;
      slamMapData = data;
      $('slamPhotoCount').textContent = tr('photo_count', { n: (data.photos || []).length });
      slamMapView = renderInteractiveSlamCanvas($('slamCanvas'), data, slamViewState);
    } catch (_) {}
  }

  let mapOpen = (() => {
    try {
      const saved = localStorage.getItem('methings_map_open');
      if (saved === '1') return true;
      if (saved === '0') return false;
    } catch (_) {}
    return window.innerWidth >= 860;
  })();
