# Android USB tools

Antigravity, Claude Code and Codex share these MCP tools for inspecting and controlling USB host peripherals connected to the Android device. Android USB permission (and Android VPN consent for `usb_ecm_start`) is requested automatically when required.

## Discovery & Configuration

- `serial_list({})` lists connected USB devices with `device_id`, `device_name`, `vid`, `pid`, `product_name`, `manufacturer`, `driver`, `has_permission`, `configuration_count`, and `configurations` (each containing `index`, `id` (`bConfigurationValue`), `name`, `is_cdc_ecm`, `is_cdc_ncm`, `is_rndis`, and `interfaces`).
- `usb_set_configuration({"device_id":1002,"config_id":2,"prefer_cdc_ecm":true,"wait_after_ms":1500})` switches the active USB configuration of a multi-configuration USB device (for example, from Config 1 RNDIS to Config 2 CDC-ECM) via Android `UsbDeviceConnection.setConfiguration()`, then closes the handle so kernel class drivers (such as `cdc_ether`) can probe and bind. Returns `set_configuration_ok`, the selected configuration metadata, `new_interfaces`, and `network_interfaces_after`. Omit `device_id` to auto-select the first multi-configuration USB device; omit `config_id` with `prefer_cdc_ecm:true` to auto-select a CDC-ECM or CDC-NCM configuration.

## USB Ethernet (CDC-ECM Userspace VPN Bridge)

- `usb_ecm_start({"device_id":1002,"static_ip":"","prefix_len":24,"gateway_ip":"","dhcp_timeout_ms":4500,"mtu":1500})` starts a rootless userspace USB CDC-ECM driver bridged to an Android `VpnService` TUN interface. It switches/claims the CDC-ECM interfaces (detaching kernel `cdc_ether` if bound), sends `SET_ETHERNET_PACKET_FILTER`, negotiates IPv4 via DHCPv4 (or uses `static_ip` / `192.168.7.2/24` fallback), and routes **only the USB Ethernet subnet** through the TUN interface (never hijacking `0.0.0.0/0`, so Wi-Fi/internet and the remote relay remain unaffected). Once running, Chrome, WebView, Termux, Android Linux Terminal, and `me.things` can communicate with the USB device over standard IPv4 (HTTP, TCP, UDP, QUIC, WebTransport).
- `usb_ecm_status({})` returns the live state (`running`, `phase`, `local_ip`, `prefix_len`, `gateway_ip`, `subnet_route`, `host_mac`, `peer_mac`, `via_dhcp`, `mtu`, `rx_packets`, `tx_packets`, `rx_bytes`, `tx_bytes`, `last_error`).
- `usb_ecm_stop({})` stops the userspace USB CDC-ECM bridge, tears down the TUN interface, and releases the USB device.

## RP2040 / RP2350 PICOBOOT Flashing

- `usb_rp2_flash_uf2({"device_id":1002,"uf2_path":"/sdcard/Download/RPI_PICO.uf2","verify":true,"reboot":true})` flashes a `.uf2` firmware image directly to a Raspberry Pi RP2040 (`0x2e8a:0x0003`) or RP2350 (`0x2e8a:0x000f`) in BOOTSEL mode over the PICOBOOT USB vendor interface, bypassing Android `vold` USB Mass Storage mount rejections. Accepts `uf2_path` (an Android-readable path, `/files/<storedName>` uploaded via `POST /files/upload`, or `shared_files/<storedName>`) or `uf2_base64`. Automatically runs `IF_RESET`, `EXCLUSIVE_ACCESS`, `EXIT_XIP`, 4 KB sector `FLASH_ERASE`, 256-byte page-aligned `WRITE`, optional `ENTER_CMD_XIP` + `READ` byte-for-byte verification, and `REBOOT` / `REBOOT2`.
- `usb_rp2_reboot({"device_id":1002,"delay_ms":500})` reboots an RP2040 or RP2350 board out of BOOTSEL mode over PICOBOOT without flashing.

## USB-Serial & RFC2217 Bridge

- `serial_open({"device_id":1002,"baud_rate":115200,"dtr":false,"rts":false})` opens a USB-Serial connection (CP210x, CH34x/CH9102, FTDI, CDC-ACM).
- `serial_write({"data":"help","encoding":"utf8","append_newline":true})` writes UTF-8, hex, or base64 bytes to the open serial port.
- `serial_read({"timeout_ms":1000,"until":"\n","max_bytes":16384})` reads incoming or buffered bytes.
- `serial_set_signals({"dtr":false,"rts":false})` updates DTR/RTS modem control lines.
- `serial_reset({"mode":"normal"})` pulses DTR/RTS (`normal` or `bootloader`) for ESP32 and compatible Arduino boards.
- `serial_close({})` closes the active USB-Serial port and stops any running RFC2217 bridge.
- `usb_serial_bridge_start({"device_id":1002,"baud_rate":115200})` starts a local RFC2217 TCP-to-USB-Serial bridge (`rfc2217://127.0.0.1:<port>`) for `esptool.py`, `arduino-cli`, and `mpremote`. On Android Linux Terminal (AVF), the returned port is proxied into the VM automatically.
- `usb_serial_bridge_stop({})` stops the RFC2217 bridge.
