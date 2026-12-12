  /* USB / M5 Tab */
  let usbOutput = tr('usb_init_out');
  async function renderUsb() {
    const wrap = $('usbContent');
    const isOpen = !!uiState?.status?.usb_open;
    const count = uiState?.status?.usb_devices || 0;
    wrap.innerHTML = `
      <div class="card">
        <div class="card-header">
          <div>
            <div class="section-label">USB Serial / M5Stack</div>
            <div class="card-title">${esc(tr('usb_title'))}</div>
          </div>
          <span class="pill ${isOpen ? 'ok' : 'warn'}">${isOpen ? 'OPEN' : esc(tr('detected_n', { n: count }))}</span>
        </div>
        <div class="btn-row">
          <button class="btn outline grow" id="uScan">${esc(tr('scan'))}</button>
          <button class="btn ${isOpen ? 'amber' : 'emerald'} grow" id="uToggle">${isOpen ? esc(tr('disconnect')) : esc(tr('connect_115200'))}</button>
        </div>
        <div class="btn-row" style="margin-top:8px">
          <button class="btn outline grow" id="uSwitchEcm">Switch CDC-ECM</button>
        </div>
      </div>
      <div class="card">
        <div class="section-label">MicroPython REPL</div>
        <textarea class="field" id="mpyCode" rows="3" style="font-family:var(--font-mono);font-size:12.5px">import sys; print(sys.implementation)</textarea>
        <button class="btn cyan full" id="uRunMpy">${esc(tr('run_mpy'))}</button>
        <div class="terminal" id="usbTerm">${esc(usbOutput)}</div>
      </div>
    `;
    $('uScan').onclick = async () => {
      const r = await api('/tool', { method: 'POST', body: JSON.stringify({ name: 'serial_list', arguments: {} }) });
      usbOutput = r.text || JSON.stringify(r);
      $('usbTerm').textContent = usbOutput;
    };
    $('uSwitchEcm').onclick = async () => {
      $('usbTerm').textContent = 'Switching USB configuration to CDC-ECM...';
      const r = await api('/tool', { method: 'POST', body: JSON.stringify({ name: 'usb_set_configuration', arguments: { prefer_cdc_ecm: true } }) });
      usbOutput = r.text || JSON.stringify(r);
      $('usbTerm').textContent = usbOutput;
    };
    $('uToggle').onclick = async () => {
      const name = isOpen ? 'serial_close' : 'serial_open';
      const r = await api('/tool', { method: 'POST', body: JSON.stringify({ name, arguments: isOpen ? {} : { baud_rate: 115200 } }) });
      usbOutput = r.text || JSON.stringify(r);
      pollOnce();
      renderUsb();
    };
    $('uRunMpy').onclick = async () => {
      const code = $('mpyCode').value;
      const r = await api('/tool', { method: 'POST', body: JSON.stringify({ name: 'mpy_exec', arguments: { code } }) });
      usbOutput = r.text || JSON.stringify(r);
      $('usbTerm').textContent = usbOutput;
    };
  }
