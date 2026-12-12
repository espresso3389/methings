# Android USB tools

Antigravity, Claude Code and Codex share these MCP tools for inspecting and controlling USB host peripherals connected to the Android device. Android USB permission is requested automatically when required.

## Discovery & Configuration

- `serial_list({})` lists connected USB devices with `device_id`, `device_name`, `vid`, `pid`, `product_name`, `manufacturer`, `driver`, `has_permission`, `configuration_count`, and `configurations` (each containing `index`, `id` (`bConfigurationValue`), `name`, `is_cdc_ecm`, `is_cdc_ncm`, `is_rndis`, and `interfaces`).
- `usb_set_configuration({"device_id":1002,"config_id":2,"prefer_cdc_ecm":true,"wait_after_ms":1500})` switches the active USB configuration of a multi-configuration USB device (for example, from Config 1 RNDIS to Config 2 CDC-ECM) via Android `UsbDeviceConnection.setConfiguration()`, then closes the handle so kernel class drivers (such as `cdc_ether`) can probe and bind. Returns `set_configuration_ok`, the selected configuration metadata, `new_interfaces`, and `network_interfaces_after`. Omit `device_id` to auto-select the first multi-configuration USB device; omit `config_id` with `prefer_cdc_ecm:true` to auto-select a CDC-ECM or CDC-NCM configuration.

## USB-Serial & RFC2217 Bridge

- `serial_open({"device_id":1002,"baud_rate":115200,"dtr":false,"rts":false})` opens a USB-Serial connection (CP210x, CH34x/CH9102, FTDI, CDC-ACM).
- `serial_write({"data":"help","encoding":"utf8","append_newline":true})` writes UTF-8, hex, or base64 bytes to the open serial port.
- `serial_read({"timeout_ms":1000,"until":"\n","max_bytes":16384})` reads incoming or buffered bytes.
- `serial_set_signals({"dtr":false,"rts":false})` updates DTR/RTS modem control lines.
- `serial_reset({"mode":"normal"})` pulses DTR/RTS (`normal` or `bootloader`) for ESP32 / M5Stack boards.
- `serial_close({})` closes the active USB-Serial port and stops any running RFC2217 bridge.
- `usb_serial_bridge_start({"device_id":1002,"baud_rate":115200})` starts a local RFC2217 TCP-to-USB-Serial bridge (`rfc2217://127.0.0.1:<port>`) for `esptool.py`, `arduino-cli`, and `mpremote`. On Android Linux Terminal (AVF), the returned port is proxied into the VM automatically.
- `usb_serial_bridge_stop({})` stops the RFC2217 bridge.
