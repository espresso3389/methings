package jp.espresso3389.methings.device

import jp.espresso3389.methings.service.LinuxBackend
import jp.espresso3389.methings.service.TermuxBootstrapManager
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Manages a zero-account Cloudflare Quick Tunnel (`cloudflared tunnel --protocol http2 --url http://127.0.0.1:33390`)
 * inside the active Linux backend (Termux Ubuntu or Android Linux Terminal AVF).
 *
 * - No Cloudflare account, login, or Android VPN slot required.
 * - Uses HTTP/2 keep-alive + lightweight auto-restart fallback if the process exits unexpectedly.
 * - Defense-in-depth: DebugBridgeServer still enforces me.things token/cookie auth on proxied requests.
 */
class CloudflareTunnelController(
    private val termux: TermuxBootstrapManager,
) {
    private val lock = Any()
    private var installed: Boolean = false
    private var running: Boolean = false
    private var busy: Boolean = false
    private var tunnelUrl: String = ""
    private var statusText: String = ""
    private var errorText: String = ""
    private val keepAliveExec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "cf-avf-keepalive").apply { isDaemon = true }
    }
    private var keepAliveTask: ScheduledFuture<*>? = null

    private fun updateKeepAliveLocked() {
        val shouldRun = running || busy
        if (shouldRun && keepAliveTask == null) {
            keepAliveTask = keepAliveExec.scheduleWithFixedDelay({
                runCatching {
                    if (termux.status.value.backend == LinuxBackend.LINUX_TERMINAL) {
                        val wasReady = termux.status.value.linuxTerminalReady
                        val ok = termux.probeLinuxTerminal()
                        if (ok && !wasReady) {
                            refreshStatus()
                        }
                    }
                }
            }, 15L, 15L, TimeUnit.SECONDS)
        } else if (!shouldRun && keepAliveTask != null) {
            keepAliveTask?.cancel(false)
            keepAliveTask = null
        }
    }

    fun getStatusJson(accessToken: String? = null): JSONObject = synchronized(lock) {
        val fullUrl = if (tunnelUrl.isNotBlank() && !accessToken.isNullOrBlank()) {
            val base = tunnelUrl.trimEnd('/')
            "$base/?token=$accessToken"
        } else {
            tunnelUrl
        }
        JSONObject().apply {
            put("installed", installed)
            put("running", running)
            put("busy", busy)
            put("tunnel_url", tunnelUrl)
            put("url", fullUrl)
            put("status_text", statusText)
            put("error", errorText)
            put("online", running && tunnelUrl.isNotBlank())
        }
    }

    fun getTunnelUrlWithToken(accessToken: String): String? = synchronized(lock) {
        if (tunnelUrl.isBlank()) null else "${tunnelUrl.trimEnd('/')}/?token=$accessToken"
    }

    fun onReport(json: JSONObject) {
        synchronized(lock) {
            val isRefresh = json.optBoolean("is_refresh", false)
            if (json.has("installed")) installed = json.optBoolean("installed", installed)
            if (json.has("running")) running = json.optBoolean("running", running)
            if (json.has("busy")) {
                val nextBusy = json.optBoolean("busy", busy)
                if (!isRefresh || !busy || json.optString("tunnel_url").isNotBlank()) {
                    busy = nextBusy
                }
            }
            if (json.has("tunnel_url")) {
                val u = json.optString("tunnel_url", "").trim()
                if (u.isNotBlank() || !isRefresh) {
                    tunnelUrl = u
                }
            }
            if (json.has("status_text") && (!isRefresh || !busy)) {
                statusText = json.optString("status_text", statusText)
            }
            if (json.has("error") && (!isRefresh || !busy)) {
                errorText = json.optString("error", "")
            }
            updateKeepAliveLocked()
        }
    }

    fun refreshStatus(): Result<Unit> {
        val script = """
            CF_DIR="${'$'}HOME/.methings/cloudflared"
            CF_BIN="${'$'}CF_DIR/cloudflared"
            PIDF="${'$'}CF_DIR/cloudflared.pid"
            SUP_PIDF="${'$'}CF_DIR/supervisor.pid"
            URLF="${'$'}CF_DIR/url.txt"
            REPORT="http://127.0.0.1:33390/ui/cloudflare/report"
            if [ ! -x "${'$'}CF_BIN" ]; then
              curl -sS -X POST "${'$'}REPORT" -H 'Content-Type: application/json' -d '{"is_refresh":true,"installed":false,"running":false,"busy":false,"tunnel_url":"","status_text":"Not installed","error":""}' >/dev/null 2>&1 || true
              exit 0
            fi
            ALIVE=0
            if [ -f "${'$'}PIDF" ] && kill -0 "$(cat "${'$'}PIDF" 2>/dev/null)" 2>/dev/null; then ALIVE=1; fi
            if [ -f "${'$'}SUP_PIDF" ] && kill -0 "$(cat "${'$'}SUP_PIDF" 2>/dev/null)" 2>/dev/null; then ALIVE=1; fi
            if [ "${'$'}ALIVE" = "0" ]; then
              curl -sS -X POST "${'$'}REPORT" -H 'Content-Type: application/json' -d '{"is_refresh":true,"installed":true,"running":false,"busy":false,"tunnel_url":"","status_text":"Stopped","error":""}' >/dev/null 2>&1 || true
              exit 0
            fi
            CUR_URL=$(cat "${'$'}URLF" 2>/dev/null | tr -d '\r\n' || true)
            python3 - "${'$'}CUR_URL" "${'$'}REPORT" <<'PY'
            import json, sys, urllib.request
            u = sys.argv[1].strip()
            payload = {
                'is_refresh': True,
                'installed': True,
                'running': True,
                'busy': False if u else True,
                'tunnel_url': u,
                'status_text': 'ONLINE' if u else 'Connecting...',
                'error': '',
            }
            req = urllib.request.Request(sys.argv[2], data=json.dumps(payload).encode(), headers={'Content-Type': 'application/json'})
            urllib.request.urlopen(req, timeout=5)
            PY
        """.trimIndent()
        return termux.runLinuxBash(script, "cloudflare_status", "methings_cf_status.log", background = true)
    }

    fun startQuickTunnel(): Result<Unit> {
        synchronized(lock) {
            busy = true
            errorText = ""
            tunnelUrl = ""
            statusText = "Starting Cloudflare Quick Tunnel..."
            updateKeepAliveLocked()
        }
        val script = """
            set -e
            CF_DIR="${'$'}HOME/.methings/cloudflared"
            CF_BIN="${'$'}CF_DIR/cloudflared"
            SUP="${'$'}CF_DIR/supervisor.sh"
            PIDF="${'$'}CF_DIR/cloudflared.pid"
            SUP_PIDF="${'$'}CF_DIR/supervisor.pid"
            STOPF="${'$'}CF_DIR/stop.flag"
            URLF="${'$'}CF_DIR/url.txt"
            LOGF="${'$'}CF_DIR/cloudflared.log"
            REPORT="http://127.0.0.1:33390/ui/cloudflare/report"
            mkdir -p "${'$'}CF_DIR"
            post_status() { curl -sS -X POST "${'$'}REPORT" -H 'Content-Type: application/json' -d "${'$'}1" >/dev/null 2>&1 || true; }
            trap 'ERR_TAIL=$(tail -n 3 "${'$'}LOGF" 2>/dev/null | tr "\n" " " | sed "s/\"/\\\\\"/g" | cut -c1-200 || true); post_status "{\"busy\":false,\"running\":false,\"error\":\"Cloudflare Tunnel error: ${'$'}ERR_TAIL\"}"' ERR

            # 1) Download official arm64 cloudflared binary if not present
            if [ ! -x "${'$'}CF_BIN" ]; then
              post_status '{"busy":true,"installed":false,"status_text":"Downloading cloudflared (arm64)...","error":""}'
              curl -fsSL -L "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-arm64" -o "${'$'}CF_BIN.tmp" 2>"${'$'}LOGF"
              chmod +x "${'$'}CF_BIN.tmp"
              mv -f "${'$'}CF_BIN.tmp" "${'$'}CF_BIN"
            fi

            # 2) Stop any previous instance cleanly
            touch "${'$'}STOPF"
            if [ -f "${'$'}SUP_PIDF" ]; then kill "$(cat "${'$'}SUP_PIDF" 2>/dev/null)" 2>/dev/null || true; fi
            if [ -f "${'$'}PIDF" ]; then kill "$(cat "${'$'}PIDF" 2>/dev/null)" 2>/dev/null || true; fi
            sleep 0.5
            rm -f "${'$'}STOPF" "${'$'}URLF" "${'$'}LOGF" "${'$'}PIDF" "${'$'}SUP_PIDF"

            post_status '{"busy":true,"installed":true,"status_text":"Opening Quick Tunnel (HTTP/2)...","error":""}'

            # 3) Write lightweight supervisor (HTTP/2 keep-alive + auto-restart fallback after long VM freeze)
            cat > "${'$'}SUP" <<'EOF_SUP'
            #!/usr/bin/env bash
            CF_DIR="${'$'}HOME/.methings/cloudflared"
            CF_BIN="${'$'}CF_DIR/cloudflared"
            PIDF="${'$'}CF_DIR/cloudflared.pid"
            STOPF="${'$'}CF_DIR/stop.flag"
            URLF="${'$'}CF_DIR/url.txt"
            LOGF="${'$'}CF_DIR/cloudflared.log"
            REPORT="http://127.0.0.1:33390/ui/cloudflare/report"
            while [ ! -f "${'$'}STOPF" ]; do
              rm -f "${'$'}URLF"
              : > "${'$'}LOGF"
              "${'$'}CF_BIN" tunnel --no-autoupdate --protocol http2 --url http://127.0.0.1:33390 >>"${'$'}LOGF" 2>&1 &
              CPID=${'$'}!
              echo "${'$'}CPID" > "${'$'}PIDF"
              REPORTED=0
              for _ in $(seq 1 40); do
                if [ -f "${'$'}STOPF" ] || ! kill -0 "${'$'}CPID" 2>/dev/null; then break; fi
                U=$(grep -oE 'https://[a-zA-Z0-9-]+\.trycloudflare\.com' "${'$'}LOGF" 2>/dev/null | head -n 1 || true)
                if [ -n "${'$'}U" ]; then
                  echo "${'$'}U" > "${'$'}URLF"
                  curl -sS -X POST "${'$'}REPORT" -H 'Content-Type: application/json' -d "{\"installed\":true,\"running\":true,\"busy\":false,\"tunnel_url\":\"${'$'}U\",\"status_text\":\"ONLINE\",\"error\":\"\"}" >/dev/null 2>&1 || true
                  REPORTED=1
                  break
                fi
                sleep 0.5
              done
              wait "${'$'}CPID" 2>/dev/null || true
              rm -f "${'$'}PIDF"
              if [ -f "${'$'}STOPF" ]; then break; fi
              sleep 3
            done
            EOF_SUP
            sed -i 's/^            //' "${'$'}SUP" 2>/dev/null || true
            chmod +x "${'$'}SUP"

            nohup bash "${'$'}SUP" </dev/null >/dev/null 2>&1 &
            echo ${'$'}! > "${'$'}SUP_PIDF"

            # 4) Disable ERR trap before polling for URL so transient missing file never triggers false error
            trap - ERR
            set +e
            for _ in $(seq 1 50); do
              if [ -f "${'$'}URLF" ]; then
                U=$(tr -d '\r\n' < "${'$'}URLF" 2>/dev/null || true)
                if [ -n "${'$'}U" ]; then
                  post_status "{\"installed\":true,\"running\":true,\"busy\":false,\"tunnel_url\":\"${'$'}U\",\"status_text\":\"ONLINE\",\"error\":\"\"}"
                  exit 0
                fi
              fi
              sleep 0.5
            done
            ERR_TAIL=$(tail -n 4 "${'$'}LOGF" 2>/dev/null | tr '\n' ' ' | sed 's/"/\\"/g' | cut -c1-200 || true)
            post_status "{\"installed\":true,\"running\":false,\"busy\":false,\"tunnel_url\":\"\",\"error\":\"Timed out waiting for trycloudflare URL: ${'$'}ERR_TAIL\"}"
        """.trimIndent()
        return termux.runLinuxBash(script, "cloudflare_start", "methings_cf_start.log", background = true)
    }

    fun stop(): Result<Unit> {
        synchronized(lock) {
            busy = false
            running = false
            tunnelUrl = ""
            statusText = "Stopped"
            errorText = ""
            updateKeepAliveLocked()
        }
        val script = """
            CF_DIR="${'$'}HOME/.methings/cloudflared"
            PIDF="${'$'}CF_DIR/cloudflared.pid"
            SUP_PIDF="${'$'}CF_DIR/supervisor.pid"
            STOPF="${'$'}CF_DIR/stop.flag"
            URLF="${'$'}CF_DIR/url.txt"
            REPORT="http://127.0.0.1:33390/ui/cloudflare/report"
            mkdir -p "${'$'}CF_DIR"
            touch "${'$'}STOPF"
            if [ -f "${'$'}SUP_PIDF" ]; then kill "$(cat "${'$'}SUP_PIDF" 2>/dev/null)" 2>/dev/null || true; fi
            if [ -f "${'$'}PIDF" ]; then kill "$(cat "${'$'}PIDF" 2>/dev/null)" 2>/dev/null || true; fi
            pkill -f "cloudflared tunnel" 2>/dev/null || true
            rm -f "${'$'}PIDF" "${'$'}SUP_PIDF" "${'$'}URLF"
            INST=false
            if [ -x "${'$'}CF_DIR/cloudflared" ]; then INST=true; fi
            curl -sS -X POST "${'$'}REPORT" -H 'Content-Type: application/json' -d "{\"installed\":${'$'}INST,\"running\":false,\"busy\":false,\"tunnel_url\":\"\",\"status_text\":\"Stopped\",\"error\":\"\"}" >/dev/null 2>&1 || true
        """.trimIndent()
        return termux.runLinuxBash(script, "cloudflare_stop", "methings_cf_stop.log", background = true)
    }
}
