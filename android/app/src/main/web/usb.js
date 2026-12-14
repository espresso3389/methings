  /* USB Hardware Tab */
  let usbOutput = tr('usb_init_out');
  var lastUsbStatusSig = '';
  async function renderUsb() {
    const wrap = $('usbContent');
    if (!wrap) return;
    const rp = (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) ? activeRemotePeer : null;
    if (rp && rp.scope !== 'full') {
      wrap.innerHTML = `
        <div class="card">
          <div class="card-title">${esc(tr('drawer_nav_usb'))} — ${esc(rp.name)}</div>
          <p class="muted" style="margin-top:6px">${esc(tr('remote_settings_need_full', { name: rp.name }))}</p>
        </div>
      `;
      return;
    }
    const base = typeof peerApiPrefix === 'function' ? peerApiPrefix() : '';
    const src = rp ? (remotePeerState || {}) : (uiState?.status || {});
    const isOpen = !!src.usb_open;
    const count = src.usb_devices || 0;
    const ecm = src.usb_ecm || {};
    const ecmRunning = !!ecm.running;
    const ecmSummary = ecmRunning
      ? `${ecm.local_ip || ''} -> ${ecm.gateway_ip || ''} (${ecm.subnet_route || ''}, rx ${ecm.rx_packets || 0} / tx ${ecm.tx_packets || 0})`
      : (ecm.last_error ? `Error: ${ecm.last_error}` : 'Stopped (subnet-only VPN TUN bridge for CDC-ECM devices)');
    wrap.innerHTML = `
      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">USB Serial (Arduino / MicroPython / MCU)</div>
            <div class="card-title">${esc(tr('usb_title'))}</div>
          </div>
          <span class="pill ${isOpen ? 'ok' : 'warn'}">${isOpen ? 'OPEN' : esc(tr('detected_n', { n: count }))}</span>
        </div>
        <div class="btn-row">
          <button class="btn outline grow" id="uScan">${esc(tr('scan'))}</button>
          <button class="btn ${isOpen ? 'amber' : 'emerald'} grow" id="uToggle">${isOpen ? esc(tr('disconnect')) : esc(tr('connect_115200'))}</button>
        </div>
      </div>
      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">USB Ethernet (CDC-ECM)</div>
            <div class="card-title" style="font-size:13.5px">${esc(ecmSummary)}</div>
          </div>
          <span class="pill ${ecmRunning ? 'ok' : 'warn'}">${ecmRunning ? 'VPN UP' : 'OFF'}</span>
        </div>
        <div class="btn-row">
          <button class="btn ${ecmRunning ? 'amber' : 'emerald'} grow" id="uEcmToggle">${ecmRunning ? 'Stop USB Ethernet' : 'Start USB Ethernet (VPN)'}</button>
          <button class="btn outline" id="uSwitchEcm">Config 2 Only</button>
        </div>
      </div>
      <div class="card">
        <div class="section-label">MicroPython REPL</div>
        <textarea class="field" id="mpyCode" rows="3" style="font-family:var(--font-mono);font-size:12.5px">import sys; print(sys.implementation)</textarea>
        <button class="btn cyan full" id="uRunMpy">${esc(tr('run_mpy'))}</button>
        <div class="terminal" id="usbTerm">${esc(usbOutput)}</div>
      </div>
    `;
    const toolUrl = `${base}/tool`;
    $('uScan').onclick = async () => {
      const r = await api(toolUrl, { method: 'POST', body: JSON.stringify({ name: 'serial_list', arguments: {} }) });
      usbOutput = r.text || JSON.stringify(r);
      $('usbTerm').textContent = usbOutput;
    };
    $('uEcmToggle').onclick = async () => {
      const name = ecmRunning ? 'usb_ecm_stop' : 'usb_ecm_start';
      $('usbTerm').textContent = ecmRunning ? 'Stopping USB Ethernet bridge...' : 'Starting USB Ethernet (CDC-ECM) VPN bridge...';
      const r = await api(toolUrl, { method: 'POST', body: JSON.stringify({ name, arguments: {} }) });
      usbOutput = r.text || JSON.stringify(r);
      $('usbTerm').textContent = usbOutput;
      pollOnce();
    };
    $('uSwitchEcm').onclick = async () => {
      $('usbTerm').textContent = 'Switching USB configuration to CDC-ECM...';
      const r = await api(toolUrl, { method: 'POST', body: JSON.stringify({ name: 'usb_set_configuration', arguments: { prefer_cdc_ecm: true } }) });
      usbOutput = r.text || JSON.stringify(r);
      $('usbTerm').textContent = usbOutput;
    };
    $('uToggle').onclick = async () => {
      const name = isOpen ? 'serial_close' : 'serial_open';
      const r = await api(toolUrl, { method: 'POST', body: JSON.stringify({ name, arguments: isOpen ? {} : { baud_rate: 115200 } }) });
      usbOutput = r.text || JSON.stringify(r);
      pollOnce();
      renderUsb();
    };
    $('uRunMpy').onclick = async () => {
      const code = $('mpyCode').value;
      const r = await api(toolUrl, { method: 'POST', body: JSON.stringify({ name: 'mpy_exec', arguments: { code } }) });
      usbOutput = r.text || JSON.stringify(r);
      $('usbTerm').textContent = usbOutput;
    };
  }
