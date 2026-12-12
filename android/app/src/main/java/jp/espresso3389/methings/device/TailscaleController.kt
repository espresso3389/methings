package jp.espresso3389.methings.device

import android.content.Context
import android.content.Intent
import android.net.Uri
import jp.espresso3389.methings.service.TermuxBootstrapManager
import org.json.JSONObject

/**
 * Manages an isolated, userspace-networking Tailscale daemon inside Termux (`~/.methings/tailscale/`)
 * scoped ONLY to exposing me.things' local HTTP server (`127.0.0.1:33390`) via `tailscale serve`.
 *
 * - Zero Android VPN slot consumed (other apps' traffic is untouched).
 * - Zero root required (`--tun=userspace-networking`).
 * - Defense-in-depth: DebugBridgeServer still enforces me.things token/cookie auth on proxied requests.
 */
class TailscaleController(
    private val context: Context,
    private val termux: TermuxBootstrapManager,
) {
    private val lock = Any()
    private var installed: Boolean = false
    private var running: Boolean = false
    private var busy: Boolean = false
    private var backendState: String = "Stopped"
    private var dnsName: String = ""
    private var tailscaleIp: String = ""
    private var serveUrl: String = ""
    private var authUrl: String = ""
    private var lastOpenedAuthUrl: String = ""
    private var statusText: String = ""
    private var errorText: String = ""

    fun getStatusJson(accessToken: String? = null): JSONObject = synchronized(lock) {
        val fullUrl = if (serveUrl.isNotBlank() && !accessToken.isNullOrBlank()) {
            val base = serveUrl.trimEnd('/')
            "$base/?token=$accessToken"
        } else {
            serveUrl
        }
        JSONObject().apply {
            put("installed", installed)
            put("running", running)
            put("busy", busy)
            put("backend_state", backendState)
            put("dns_name", dnsName)
            put("tailscale_ip", tailscaleIp)
            put("serve_url", serveUrl)
            put("url", fullUrl)
            put("auth_url", authUrl)
            put("status_text", statusText)
            put("error", errorText)
            put("online", running && backendState == "Running" && serveUrl.isNotBlank())
        }
    }

    fun getServeUrlWithToken(accessToken: String): String? = synchronized(lock) {
        if (serveUrl.isBlank()) null else "${serveUrl.trimEnd('/')}/?token=$accessToken"
    }

    fun onReport(json: JSONObject) {
        var urlToOpen: String? = null
        synchronized(lock) {
            val isRefresh = json.optBoolean("is_refresh", false)
            if (json.has("installed")) installed = json.optBoolean("installed", installed)
            if (json.has("running")) running = json.optBoolean("running", running)
            if (json.has("busy")) {
                val nextBusy = json.optBoolean("busy", busy)
                // Never let a passive refreshStatus() clobber an active login/install job!
                if (!isRefresh || !busy || json.optString("backend_state") == "Running") {
                    busy = nextBusy
                }
            }
            if (json.has("backend_state")) backendState = json.optString("backend_state", backendState)
            if (json.has("dns_name")) dnsName = json.optString("dns_name", dnsName)
            if (json.has("tailscale_ip")) tailscaleIp = json.optString("tailscale_ip", tailscaleIp)
            if (json.has("serve_url")) serveUrl = json.optString("serve_url", serveUrl)
            if (json.has("status_text") && (!isRefresh || !busy)) {
                statusText = json.optString("status_text", statusText)
            }
            if (json.has("error") && (!isRefresh || !busy)) {
                errorText = json.optString("error", "")
            }
            if (json.has("auth_url")) {
                val u = json.optString("auth_url", "").trim()
                if (u.isNotBlank() || !isRefresh) {
                    authUrl = u
                }
                if (u.startsWith("https://") && u != lastOpenedAuthUrl && !isRefresh) {
                    lastOpenedAuthUrl = u
                    urlToOpen = u
                }
            }
        }
        urlToOpen?.let { openInBrowser(it) }
    }

    private fun openInBrowser(url: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun refreshStatus(): Result<Unit> {
        val script = """
            TS_DIR="${'$'}HOME/.methings/tailscale"
            TS_BIN="${'$'}TS_DIR/tailscale"
            TSD_BIN="${'$'}TS_DIR/tailscaled"
            SOCK="${'$'}TS_DIR/tailscaled.sock"
            REPORT="http://127.0.0.1:33390/ui/tailscale/report"
            if [ ! -x "${'$'}TS_BIN" ] || [ ! -x "${'$'}TSD_BIN" ]; then
              curl -sS -X POST "${'$'}REPORT" -H 'Content-Type: application/json' -d '{"is_refresh":true,"installed":false,"running":false,"busy":false,"backend_state":"NotInstalled","serve_url":"","error":""}' >/dev/null 2>&1
              exit 0
            fi
            ALIVE=0
            if [ -S "${'$'}SOCK" ]; then
              ST_PROBE=$("${'$'}TS_BIN" --socket="${'$'}SOCK" status --json 2>/dev/null || true)
              if echo "${'$'}ST_PROBE" | grep -q '"BackendState"'; then ALIVE=1; fi
            fi
            if [ "${'$'}ALIVE" = "0" ]; then
              LOG_TAIL=$(tail -n 3 "${'$'}TS_DIR/tailscaled.log" 2>/dev/null | tr '\n' ' ' | sed 's/"/\\"/g' | cut -c1-220 || true)
              curl -sS -X POST "${'$'}REPORT" -H 'Content-Type: application/json' -d "{\"is_refresh\":true,\"installed\":true,\"running\":false,\"busy\":false,\"backend_state\":\"Stopped\",\"serve_url\":\"\",\"error\":\"${'$'}LOG_TAIL\"}" >/dev/null 2>&1
              exit 0
            fi
            ST_JSON="${'$'}ST_PROBE"
            STATE=$(echo "${'$'}ST_JSON" | python3 -c "import sys,json; print(json.load(sys.stdin).get('BackendState','Stopped'))")
            SV_JSON=$("${'$'}TS_BIN" --socket="${'$'}SOCK" serve status --json 2>/dev/null || echo '{}')
            if [ "${'$'}STATE" = "Running" ] && ! echo "${'$'}SV_JSON" | grep -qE '33390|33394'; then
              "${'$'}TS_BIN" --socket="${'$'}SOCK" serve --bg http://127.0.0.1:33390 >/dev/null 2>&1 || \
              "${'$'}TS_BIN" --socket="${'$'}SOCK" serve --bg --http=80 http://127.0.0.1:33390 >/dev/null 2>&1 || true
              SV_JSON=$("${'$'}TS_BIN" --socket="${'$'}SOCK" serve status --json 2>/dev/null || echo '{}')
            fi
            python3 - "${'$'}ST_JSON" "${'$'}SV_JSON" "${'$'}REPORT" <<'PY'
            import json, sys, urllib.request
            st = json.loads(sys.argv[1] or '{}')
            sv = json.loads(sys.argv[2] or '{}')
            state = st.get('BackendState') or 'Stopped'
            self_node = st.get('Self') or {}
            dns = (self_node.get('DNSName') or '').rstrip('.')
            ips = st.get('TailscaleIPs') or self_node.get('TailscaleIPs') or []
            ip = ips[0] if ips else ''
            serve_url = ''
            web = sv.get('Web') or {}
            for hostport in web.keys():
                if hostport.endswith(':443'):
                    serve_url = 'https://' + hostport[:-4] + '/'
                    break
                elif hostport.endswith(':80'):
                    serve_url = 'http://' + hostport[:-3] + '/'
            payload = {
                'is_refresh': True,
                'installed': True,
                'running': True,
                'busy': False,
                'backend_state': state,
                'dns_name': dns,
                'tailscale_ip': ip,
                'serve_url': serve_url,
                'auth_url': st.get('AuthURL') or '',
                'status_text': 'オンライン' if (state == 'Running' and serve_url) else state,
                'error': '',
            }
            req = urllib.request.Request(sys.argv[3], data=json.dumps(payload).encode(), headers={'Content-Type': 'application/json'})
            urllib.request.urlopen(req, timeout=5)
            PY
        """.trimIndent()
        return termux.runTermuxBash(script, "tailscale_status", background = true)
    }

    fun installAndStart(): Result<Unit> {
        synchronized(lock) {
            busy = true
            errorText = ""
            statusText = "Tailscale (arm64) をダウンロード中..."
        }
        val script = """
            set -e
            TS_DIR="${'$'}HOME/.methings/tailscale"
            TS_BIN="${'$'}TS_DIR/tailscale"
            TSD_BIN="${'$'}TS_DIR/tailscaled"
            SOCK="${'$'}TS_DIR/tailscaled.sock"
            PIDF="${'$'}TS_DIR/tailscaled.pid"
            REPORT="http://127.0.0.1:33390/ui/tailscale/report"
            mkdir -p "${'$'}TS_DIR/state"
            post_status() { curl -sS -X POST "${'$'}REPORT" -H 'Content-Type: application/json' -d "${'$'}1" >/dev/null 2>&1 || true; }
            trap 'ERR_TAIL=$(tail -n 3 "${'$'}TS_DIR/install.log" 2>/dev/null | tr "\n" " " | sed "s/\"/\\\\\"/g" | cut -c1-200 || true); post_status "{\"busy\":false,\"error\":\"導入失敗: ${'$'}ERR_TAIL\"}"' ERR

            if [ ! -x "${'$'}TSD_BIN" ] || [ ! -x "${'$'}TS_BIN" ]; then
              post_status '{"busy":true,"status_text":"Tailscale 最新版 (arm64) をダウンロード中...","error":""}'
              TB=$(curl -fsSL "https://pkgs.tailscale.com/stable/?mode=json" | python3 -c "import sys,json; print(json.load(sys.stdin)['Tarballs']['arm64'])")
              curl -fsSL "https://pkgs.tailscale.com/stable/${'$'}TB" -o "${'$'}TS_DIR/ts.tgz" 2>"${'$'}TS_DIR/install.log"
              tar -xzf "${'$'}TS_DIR/ts.tgz" -C "${'$'}TS_DIR" --strip-components=1 2>>"${'$'}TS_DIR/install.log"
              rm -f "${'$'}TS_DIR/ts.tgz"
              chmod +x "${'$'}TSD_BIN" "${'$'}TS_BIN"
            fi

            post_status '{"installed":true,"busy":true,"status_text":"tailscaled (userspace) を起動中...","error":""}'
            ALIVE=0
            if [ -S "${'$'}SOCK" ]; then
              ST_PROBE=$("${'$'}TS_BIN" --socket="${'$'}SOCK" status --json 2>/dev/null || true)
              if echo "${'$'}ST_PROBE" | grep -q '"BackendState"'; then ALIVE=1; fi
            fi
            if [ "${'$'}ALIVE" = "0" ]; then
              killall tailscaled 2>/dev/null || true
              [ -f "${'$'}PIDF" ] && kill "$(cat "${'$'}PIDF")" 2>/dev/null || true
              rm -f "${'$'}SOCK" "${'$'}PIDF"
              setsid proot-distro login ubuntu --shared-tmp --bind "${'$'}TS_DIR:/ts" -- \
                /ts/tailscaled \
                --tun=userspace-networking \
                --statedir=/ts/state \
                --socket=/ts/tailscaled.sock \
                --no-logs-no-support \
                >"${'$'}TS_DIR/tailscaled.log" 2>&1 </dev/null &
              echo ${'$'}! > "${'$'}PIDF"
            fi
            for i in $(seq 1 30); do
              [ -S "${'$'}SOCK" ] && break
              sleep 0.3
            done
            if [ ! -S "${'$'}SOCK" ]; then
              LOG_TAIL=$(tail -n 3 "${'$'}TS_DIR/tailscaled.log" 2>/dev/null | tr '\n' ' ' | sed 's/"/\\"/g' | cut -c1-200 || true)
              post_status "{\"installed\":true,\"running\":false,\"busy\":false,\"error\":\"起動失敗: ${'$'}LOG_TAIL\"}"
              exit 1
            fi

            ST_JSON=$("${'$'}TS_BIN" --socket="${'$'}SOCK" status --json 2>/dev/null || echo '{}')
            STATE=$(echo "${'$'}ST_JSON" | python3 -c "import sys,json; print(json.load(sys.stdin).get('BackendState','NeedsLogin'))")
            if [ "${'$'}STATE" = "Running" ]; then
              "${'$'}TS_BIN" --socket="${'$'}SOCK" serve --bg http://127.0.0.1:33390 >/dev/null 2>&1 || \
              "${'$'}TS_BIN" --socket="${'$'}SOCK" serve --bg --http=80 http://127.0.0.1:33390 >/dev/null 2>&1 || true
            fi
            SV_JSON=$("${'$'}TS_BIN" --socket="${'$'}SOCK" serve status --json 2>/dev/null || echo '{}')
            python3 - "${'$'}ST_JSON" "${'$'}SV_JSON" "${'$'}REPORT" <<'PY'
            import json, sys, urllib.request
            st = json.loads(sys.argv[1] or '{}')
            sv = json.loads(sys.argv[2] or '{}')
            state = st.get('BackendState') or 'NeedsLogin'
            self_node = st.get('Self') or {}
            dns = (self_node.get('DNSName') or '').rstrip('.')
            ips = st.get('TailscaleIPs') or self_node.get('TailscaleIPs') or []
            ip = ips[0] if ips else ''
            serve_url = ''
            for hostport in (sv.get('Web') or {}).keys():
                if hostport.endswith(':443'):
                    serve_url = 'https://' + hostport[:-4] + '/'
                    break
                elif hostport.endswith(':80'):
                    serve_url = 'http://' + hostport[:-3] + '/'
            payload = {
                'installed': True,
                'running': True,
                'busy': False,
                'backend_state': state,
                'dns_name': dns,
                'tailscale_ip': ip,
                'serve_url': serve_url,
                'status_text': 'オンライン' if (state == 'Running' and serve_url) else 'サインイン待ち',
                'error': '',
            }
            req = urllib.request.Request(sys.argv[3], data=json.dumps(payload).encode(), headers={'Content-Type': 'application/json'})
            urllib.request.urlopen(req, timeout=5)
            PY
        """.trimIndent()
        return termux.runTermuxBash(script, "tailscale_install", background = true)
    }

    fun login(): Result<Unit> {
        synchronized(lock) {
            busy = true
            errorText = ""
            authUrl = ""
            lastOpenedAuthUrl = ""
            statusText = "認証 URL を取得中..."
        }
        val script = """
            TS_DIR="${'$'}HOME/.methings/tailscale"
            TS_BIN="${'$'}TS_DIR/tailscale"
            TSD_BIN="${'$'}TS_DIR/tailscaled"
            SOCK="${'$'}TS_DIR/tailscaled.sock"
            PIDF="${'$'}TS_DIR/tailscaled.pid"
            LOGIN_PIDF="${'$'}TS_DIR/login.pid"
            REPORT="http://127.0.0.1:33390/ui/tailscale/report"
            post_status() { curl -sS -X POST "${'$'}REPORT" -H 'Content-Type: application/json' -d "${'$'}1" >/dev/null 2>&1 || true; }

            [ -f "${'$'}LOGIN_PIDF" ] && kill "$(cat "${'$'}LOGIN_PIDF")" 2>/dev/null || true
            echo ${'$'}${'$'} > "${'$'}LOGIN_PIDF"

            ALIVE=0
            if [ -S "${'$'}SOCK" ]; then
              ST_PROBE=$("${'$'}TS_BIN" --socket="${'$'}SOCK" status --json 2>/dev/null || true)
              if echo "${'$'}ST_PROBE" | grep -q '"BackendState"'; then ALIVE=1; fi
            fi
            if [ "${'$'}ALIVE" = "0" ]; then
              killall tailscaled 2>/dev/null || true
              [ -f "${'$'}PIDF" ] && kill "$(cat "${'$'}PIDF")" 2>/dev/null || true
              rm -f "${'$'}SOCK" "${'$'}PIDF"
              setsid proot-distro login ubuntu --shared-tmp --bind "${'$'}TS_DIR:/ts" -- \
                /ts/tailscaled \
                --tun=userspace-networking \
                --statedir=/ts/state \
                --socket=/ts/tailscaled.sock \
                --no-logs-no-support \
                >"${'$'}TS_DIR/tailscaled.log" 2>&1 </dev/null &
              echo ${'$'}! > "${'$'}PIDF"
              for i in $(seq 1 30); do [ -S "${'$'}SOCK" ] && break; sleep 0.3; done
            fi

            rm -f "${'$'}TS_DIR/up.log"
            "${'$'}TS_BIN" --socket="${'$'}SOCK" up --hostname=methings --reset >"${'$'}TS_DIR/up.log" 2>&1 &
            UP_PID=${'$'}!

            SENT_URL=""
            for i in $(seq 1 180); do
              ST_JSON=$("${'$'}TS_BIN" --socket="${'$'}SOCK" status --json 2>/dev/null || echo '{}')
              STATE=$(echo "${'$'}ST_JSON" | python3 -c "import sys,json; print(json.load(sys.stdin).get('BackendState',''))")
              AURL=$(echo "${'$'}ST_JSON" | python3 -c "import sys,json; print(json.load(sys.stdin).get('AuthURL',''))")
              if [ -z "${'$'}AURL" ] && [ -f "${'$'}TS_DIR/up.log" ]; then
                AURL=$(grep -oE 'https://login\.tailscale\.com/[^[:space:]]+' "${'$'}TS_DIR/up.log" | head -n1 || true)
              fi
              if [ -n "${'$'}AURL" ] && [ "${'$'}AURL" != "${'$'}SENT_URL" ]; then
                SENT_URL="${'$'}AURL"
                post_status "{\"installed\":true,\"running\":true,\"busy\":true,\"backend_state\":\"NeedsLogin\",\"auth_url\":\"${'$'}AURL\",\"status_text\":\"ブラウザでサインインを完了してください...\",\"error\":\"\"}"
              fi
              if [ "${'$'}STATE" = "Running" ]; then
                post_status '{"installed":true,"running":true,"busy":true,"backend_state":"Running","status_text":"me.things (33390) を公開設定中...","error":""}'
                "${'$'}TS_BIN" --socket="${'$'}SOCK" serve --bg http://127.0.0.1:33390 >/dev/null 2>&1 || \
                "${'$'}TS_BIN" --socket="${'$'}SOCK" serve --bg --http=80 http://127.0.0.1:33390 >/dev/null 2>&1 || true
                SV_JSON=$("${'$'}TS_BIN" --socket="${'$'}SOCK" serve status --json 2>/dev/null || echo '{}')
                python3 - "${'$'}ST_JSON" "${'$'}SV_JSON" "${'$'}REPORT" <<'PY'
            import json, sys, urllib.request
            st = json.loads(sys.argv[1] or '{}')
            sv = json.loads(sys.argv[2] or '{}')
            self_node = st.get('Self') or {}
            dns = (self_node.get('DNSName') or '').rstrip('.')
            ips = st.get('TailscaleIPs') or self_node.get('TailscaleIPs') or []
            ip = ips[0] if ips else ''
            serve_url = ''
            for hostport in (sv.get('Web') or {}).keys():
                if hostport.endswith(':443'):
                    serve_url = 'https://' + hostport[:-4] + '/'
                    break
                elif hostport.endswith(':80'):
                    serve_url = 'http://' + hostport[:-3] + '/'
            if not serve_url and dns:
                serve_url = 'https://' + dns + '/'
            payload = {
                'installed': True,
                'running': True,
                'busy': False,
                'backend_state': 'Running',
                'dns_name': dns,
                'tailscale_ip': ip,
                'serve_url': serve_url,
                'auth_url': '',
                'status_text': 'オンライン',
                'error': '',
            }
            req = urllib.request.Request(sys.argv[3], data=json.dumps(payload).encode(), headers={'Content-Type': 'application/json'})
            urllib.request.urlopen(req, timeout=5)
            PY
                exit 0
              fi
              sleep 1
            done
            kill "${'$'}UP_PID" >/dev/null 2>&1 || true
            post_status '{"busy":false,"error":"サインインがタイムアウトしました。再度お試しください。"}'
        """.trimIndent()
        return termux.runTermuxBash(script, "tailscale_login", background = true)
    }

    fun stop(logout: Boolean = false): Result<Unit> {
        synchronized(lock) {
            busy = true
            statusText = if (logout) "ログアウト中..." else "停止中..."
            errorText = ""
        }
        val logoutCmd = if (logout) "\"\$TS_BIN\" --socket=\"\$SOCK\" logout >/dev/null 2>&1 || true" else ""
        val script = """
            TS_DIR="${'$'}HOME/.methings/tailscale"
            TS_BIN="${'$'}TS_DIR/tailscale"
            SOCK="${'$'}TS_DIR/tailscaled.sock"
            REPORT="http://127.0.0.1:33390/ui/tailscale/report"
            if [ -S "${'$'}SOCK" ]; then
              "${'$'}TS_BIN" --socket="${'$'}SOCK" serve reset >/dev/null 2>&1 || true
              $logoutCmd
            fi
            PIDF="${'$'}TS_DIR/tailscaled.pid"
            LOGIN_PIDF="${'$'}TS_DIR/login.pid"
            [ -f "${'$'}LOGIN_PIDF" ] && kill "$(cat "${'$'}LOGIN_PIDF")" 2>/dev/null || true
            [ -f "${'$'}PIDF" ] && kill "$(cat "${'$'}PIDF")" 2>/dev/null || true
            killall tailscaled 2>/dev/null || true
            rm -f "${'$'}SOCK" "${'$'}PIDF" "${'$'}LOGIN_PIDF"
            curl -sS -X POST "${'$'}REPORT" -H 'Content-Type: application/json' -d '{"installed":true,"running":false,"busy":false,"backend_state":"Stopped","serve_url":"","auth_url":"","status_text":"停止中","error":""}' >/dev/null 2>&1 || true
        """.trimIndent()
        return termux.runTermuxBash(script, "tailscale_stop", background = true)
    }
}
