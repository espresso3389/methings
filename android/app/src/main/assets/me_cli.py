#!/usr/bin/env python3
"""me — CLI bridge from Linux Terminal to me.things agent & MCP tools."""
import base64
import glob
import hashlib
import http.client
import json
import mimetypes
import os
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

VERSION = "1.1.0"
MAX_INLINE_JPEG_BYTES = 4 * 1024 * 1024
MAX_UPLOAD_BYTES = 25 * 1024 * 1024
MINI_SDK_DIR = os.path.expanduser("~/.methings/android-mini-sdk")
ANDROID_PLATFORM_URL = "https://dl.google.com/android/repository/platform-35_r02.zip"
R8_JAR_URL = "https://dl.google.com/dl/android/maven2/com/android/tools/r8/9.6.2/r8-9.6.2.jar"


SELF_DIR = os.path.expanduser("~/.methings/self-build")
SELF_SOURCE = os.path.expanduser("~/methings")
SELF_REPO = "https://github.com/espresso3389/methings.git"
# Google's own files, pinned so that nothing else can end up in an app that sees all of the user's data.
SELF_PLATFORM = ("https://dl.google.com/android/repository/platform-36_r02.zip",
                 "37607369a28c5b640b3a7998868d45898ebcb777565a0e85f9acf36f29631d2e")
SELF_BUILD_TOOLS = ("https://dl.google.com/android/repository/build-tools_r36_linux.zip",
                    "5d9ac77fb6ff43d9da518a337b4fcf8f9097113df531d99ccefe80ef7ce8250b")
SELF_MIN_DISK_GB = 5
SELF_MIN_MEMORY_MB = 2000
SELF_MAX_CACHE_MB = 400
SELF_SMALL_MEMORY_MB = 6000
SELF_SMALL_CACHE_MB = 250


def _load_runner_env():
    env_map = {}
    path = os.path.expanduser("~/.methings/runner.env")
    try:
        with open(path, "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                k, v = line.split("=", 1)
                env_map[k.strip()] = v.strip().strip('"').strip("'")
    except OSError:
        pass
    return env_map


def _detect_base_url():
    explicit = os.environ.get("METHINGS_API", "").strip()
    if explicit:
        return explicit.rstrip("/")
    env_map = _load_runner_env()
    if env_map:
        port = env_map.get("METHINGS_PROXY_PORT", "33391")
        return f"http://127.0.0.1:{port}"
    return "http://127.0.0.1:33390"


BASE_URL = _detect_base_url()


def _request(method, path, body=None, content_type="application/json", timeout=30):
    url = BASE_URL + path
    headers = {"Accept": "application/json"}
    if body is not None:
        if isinstance(body, str):
            body = body.encode("utf-8")
        headers["Content-Type"] = content_type
    tok = os.environ.get("METHINGS_TOKEN", "").strip()
    if tok:
        headers["Authorization"] = f"Bearer {tok}"
    run_id = os.environ.get("METHINGS_RUN_ID", "").strip()
    if run_id:
        headers["X-Methings-Run-Id"] = run_id
    sess_id = os.environ.get("METHINGS_SESSION_ID", "").strip()
    if sess_id:
        headers["X-Methings-Session-Id"] = sess_id
    req = urllib.request.Request(url, data=body, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            try:
                return resp.status, json.loads(raw)
            except ValueError:
                return resp.status, {"raw": raw}
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, {"error": raw or str(e)}
    except Exception as e:
        sys.stderr.write(f"me: cannot reach me.things at {BASE_URL}: {e}\n")
        sys.exit(2)


def _api_json(method, path, payload=None, timeout=30):
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8") if payload is not None else None
    code, res = _request(method, path, body=data, timeout=timeout)
    if code >= 400:
        err = res.get("error") or res.get("message") or json.dumps(res, ensure_ascii=False)
        sys.stderr.write(f"me: HTTP {code}: {err}\n")
        sys.exit(1)
    return res


def _upload_file(file_path):
    if not os.path.isfile(file_path):
        sys.stderr.write(f"me: file not found: {file_path}\n")
        sys.exit(1)
    size = os.path.getsize(file_path)
    if size <= 0:
        sys.stderr.write(f"me: file is empty: {file_path}\n")
        sys.exit(1)
    if size > MAX_UPLOAD_BYTES:
        sys.stderr.write(f"me: file too large ({size} bytes; max {MAX_UPLOAD_BYTES})\n")
        sys.exit(1)
    name = os.path.basename(file_path)
    mime = mimetypes.guess_type(name)[0] or "application/octet-stream"
    with open(file_path, "rb") as f:
        raw = f.read()
    q = urllib.parse.urlencode({"filename": name, "mime": mime})
    code, res = _request("POST", f"/ui/upload?{q}", body=raw, content_type=mime, timeout=60)
    if code >= 400 or not res.get("ok"):
        sys.stderr.write(f"me: upload failed (HTTP {code}): {res.get('error') or res}\n")
        sys.exit(1)
    return res


def _build_chat_payload(text, files, wait=False, timeout_sec=90, interrupt=False,
                        trigger_cli=True, sender="@user"):
    prompt_parts = []
    if text:
        prompt_parts.append(text)
    payload = {
        "sender": sender,
        "wait": bool(wait),
        "timeout_ms": int(max(5, min(180, timeout_sec)) * 1000),
        "interrupt": bool(interrupt),
        "trigger_cli": bool(trigger_cli),
    }
    inline_used = False
    for fp in files:
        if not os.path.isfile(fp):
            sys.stderr.write(f"me: file not found: {fp}\n")
            sys.exit(1)
        ext = os.path.splitext(fp)[1].lower()
        size = os.path.getsize(fp)
        if not inline_used and ext in (".jpg", ".jpeg") and 0 < size <= MAX_INLINE_JPEG_BYTES:
            with open(fp, "rb") as f:
                payload["image_base64"] = base64.b64encode(f.read()).decode("ascii")
            payload["image_name"] = os.path.basename(fp)
            inline_used = True
        else:
            up = _upload_file(fp)
            meta = {
                "url": up.get("url"),
                "filename": up.get("filename"),
                "mime_type": up.get("mime_type"),
                "size_bytes": up.get("size_bytes"),
                "kind": up.get("kind"),
                "local_path": up.get("local_path"),
            }
            prompt_parts.append("[[MEDIA_ATTACHMENT:" + json.dumps(meta, ensure_ascii=False) + "]]")
    payload["prompt"] = "\n\n".join(p for p in prompt_parts if p)
    return payload


def _read_piped_stdin():
    if sys.stdin is not None and not sys.stdin.isatty():
        try:
            data = sys.stdin.read()
            return data.strip()
        except Exception:
            return ""
    return ""


def _parse_tool_args(arg_list):
    if not arg_list:
        return {}
    if len(arg_list) == 1:
        tok = arg_list[0].strip()
        if tok == "-":
            raw = sys.stdin.read().strip()
            return json.loads(raw) if raw else {}
        if tok.startswith("{"):
            return json.loads(tok)
    out = {}
    for item in arg_list:
        if "=" not in item:
            sys.stderr.write(f"me: invalid argument '{item}' (use JSON or key=value)\n")
            sys.exit(1)
        k, v = item.split("=", 1)
        k = k.strip()
        lv = v.lower()
        if lv == "true":
            val = True
        elif lv == "false":
            val = False
        elif lv == "null":
            val = None
        elif v.startswith("{") or v.startswith("["):
            try:
                val = json.loads(v)
            except ValueError:
                val = v
        else:
            try:
                val = int(v)
            except ValueError:
                try:
                    val = float(v)
                except ValueError:
                    val = v
        out[k] = val
    return out


def _print_tool_result(res, raw=False, save_image=None):
    if save_image and res.get("image_base64_jpeg"):
        with open(save_image, "wb") as f:
            f.write(base64.b64decode(res["image_base64_jpeg"]))
    if raw:
        print(json.dumps(res, ensure_ascii=False, indent=2))
        return
    txt = res.get("text", "")
    if txt:
        try:
            parsed = json.loads(txt)
            print(json.dumps(parsed, ensure_ascii=False, indent=2))
        except ValueError:
            print(txt)
    if save_image and res.get("image_base64_jpeg"):
        print(f"Saved image: {save_image}")
    if not res.get("ok", True):
        sys.exit(1)


def cmd_chat(args, default_files=None):
    files = list(default_files or [])
    wait = False
    timeout_sec = 90
    interrupt = False
    trigger_cli = True
    sender = "@user"
    as_json = False
    msg_parts = []

    i = 0
    while i < len(args):
        a = args[i]
        if a in ("-f", "--file") and i + 1 < len(args):
            files.append(args[i + 1])
            i += 2
        elif a in ("-w", "--wait"):
            wait = True
            i += 1
        elif a == "--timeout" and i + 1 < len(args):
            timeout_sec = int(args[i + 1])
            i += 2
        elif a == "--interrupt":
            interrupt = True
            i += 1
        elif a in ("--no-trigger", "--post-only"):
            trigger_cli = False
            i += 1
        elif a == "--sender" and i + 1 < len(args):
            sender = args[i + 1]
            i += 2
        elif a == "--json":
            as_json = True
            i += 1
        elif a == "--":
            msg_parts.extend(args[i + 1:])
            break
        else:
            msg_parts.append(a)
            i += 1

    text = " ".join(msg_parts).strip()
    piped = _read_piped_stdin()
    if piped:
        if text:
            text = f"{text}\n\n```\n{piped}\n```"
        else:
            text = piped

    if not text and not files:
        sys.stderr.write("Usage: me chat [-w] [-f FILE] [MESSAGE...]\n")
        sys.exit(1)

    payload = _build_chat_payload(
        text=text,
        files=files,
        wait=wait,
        timeout_sec=timeout_sec,
        interrupt=interrupt,
        trigger_cli=trigger_cli,
        sender=sender,
    )
    res = _api_json("POST", "/chat", payload, timeout=(timeout_sec + 15) if wait else 30)
    if as_json:
        print(json.dumps(res, ensure_ascii=False, indent=2))
        return
    if wait:
        reply = res.get("reply") or res.get("text") or ""
        if reply:
            print(reply)
        else:
            print(json.dumps(res, ensure_ascii=False, indent=2))
    else:
        attached = f" (+{len(files)} file{'s' if len(files) > 1 else ''})" if files else ""
        print(f"Sent to agent{attached}.")


def cmd_send(args):
    if not args:
        sys.stderr.write("Usage: me send <FILE> [MESSAGE...] [-w] [--no-trigger]\n")
        sys.exit(1)
    files = []
    rest = []
    i = 0
    while i < len(args):
        a = args[i]
        if a.startswith("-"):
            rest.append(a)
            if a in ("-f", "--file", "--timeout", "--sender") and i + 1 < len(args):
                rest.append(args[i + 1])
                i += 2
                continue
        elif not files and os.path.isfile(a):
            files.append(a)
        else:
            rest.append(a)
        i += 1
    if not files:
        sys.stderr.write(f"me: file not found: {args[0]}\n")
        sys.exit(1)
    cmd_chat(rest, default_files=files)


def cmd_tool(args):
    if not args:
        sys.stderr.write("Usage: me tool <NAME> [JSON | key=value ...] [--raw] [--save OUT.jpg]\n")
        sys.exit(1)
    raw = False
    save_image = None
    cleaned = []
    i = 0
    while i < len(args):
        a = args[i]
        if a == "--raw":
            raw = True
            i += 1
        elif a == "--save" and i + 1 < len(args):
            save_image = args[i + 1]
            i += 2
        else:
            cleaned.append(a)
            i += 1
    if not cleaned:
        sys.stderr.write("me: missing tool name\n")
        sys.exit(1)
    name = cleaned[0]
    targs = _parse_tool_args(cleaned[1:])
    res = _api_json("POST", "/tool", {"name": name, "arguments": targs}, timeout=60)
    _print_tool_result(res, raw=raw, save_image=save_image)


def cmd_tools(args):
    filt = args[0].lower() if args else ""
    res = _api_json("GET", "/tools")
    tools = res.get("tools") or []
    matched = []
    for t in tools:
        name = t.get("name", "")
        desc = (t.get("description") or "").replace("\n", " ").strip()
        if filt and filt not in name.lower() and filt not in desc.lower():
            continue
        matched.append((name, desc))
    width = max((len(n) for n, _ in matched), default=12)
    for name, desc in matched:
        short = (desc[:76] + "...") if len(desc) > 79 else desc
        print(f"{name.ljust(width)}  {short}")
    if not matched:
        print("(no matching tools)")


def cmd_status(_args):
    st = _api_json("GET", "/ui/state")
    s = st.get("status") or {}
    net = st.get("network") or {}
    adb = st.get("adb") or {}
    t = st.get("termux") or {}
    print(f"me.things  v{s.get('app_version', '?')} (code {s.get('app_version_code', '?')})")
    print(f"Agent:     {'RUNNING' if s.get('agent_running') else 'READY'} (CLI: {t.get('selected_cli', '?')})")
    print(f"Linux:     {t.get('backend', '?')} (ready={t.get('linux_ready')})")
    print(f"Network:   {net.get('transport', '?')}  LAN={net.get('lan_ip', '-')}")
    print(f"ADB:       ready={adb.get('ready')}  paired={adb.get('paired')}")
    print(f"API:       {BASE_URL}")


def cmd_state(_args):
    res = _api_json("POST", "/tool", {"name": "device_state", "arguments": {}})
    _print_tool_result(res)


def cmd_notify(args):
    title = "me.things Terminal"
    parts = []
    i = 0
    while i < len(args):
        if args[i] in ("-t", "--title") and i + 1 < len(args):
            title = args[i + 1]
            i += 2
        else:
            parts.append(args[i])
            i += 1
    msg = " ".join(parts).strip() or _read_piped_stdin()
    if not msg:
        sys.stderr.write("Usage: me notify [-t TITLE] <MESSAGE>\n")
        sys.exit(1)
    res = _api_json("POST", "/tool", {"name": "notify_user", "arguments": {"title": title, "message": msg}})
    _print_tool_result(res)


def cmd_clip(args):
    text = " ".join(args) if args else _read_piped_stdin()
    if text:
        res = _api_json("POST", "/tool", {"name": "clipboard_set", "arguments": {"text": text}})
        _print_tool_result(res)
    else:
        res = _api_json("POST", "/tool", {"name": "clipboard_get", "arguments": {}})
        txt = res.get("text", "")
        try:
            obj = json.loads(txt)
            if "text" in obj:
                print(obj["text"])
                return
        except ValueError:
            pass
        _print_tool_result(res)


def cmd_photo(args):
    out_path = None
    camera = "back"
    i = 0
    while i < len(args):
        if args[i] in ("-c", "--camera") and i + 1 < len(args):
            camera = args[i + 1]
            i += 2
        elif not out_path:
            out_path = args[i]
            i += 1
        else:
            i += 1
    if not out_path:
        out_path = f"/tmp/me_photo_{int(time.time())}.jpg"
    res = _api_json("POST", "/tool", {"name": "camera_capture", "arguments": {"lens": camera}}, timeout=30)
    _print_tool_result(res, save_image=out_path)


def cmd_entries(args):
    n = 10
    if args:
        try:
            n = max(1, min(100, int(args[0])))
        except ValueError:
            pass
    res = _api_json("GET", f"/entries?last={n}")
    for e in res.get("entries") or []:
        role = e.get("role", "")
        sender = e.get("sender") or role
        text = (e.get("text") or "").strip()
        if len(text) > 240:
            text = text[:237] + "..."
        img = " [img]" if e.get("has_image") else ""
        print(f"[{sender}]{img} {text}")


def _stream_apk_install(apk_path, launch=False, grant=True, note=""):
    if not os.path.isfile(apk_path):
        sys.stderr.write(f"me apk install: file not found: {apk_path}\n")
        sys.exit(1)
    size = os.path.getsize(apk_path)
    if size < 1024:
        sys.stderr.write(f"me apk install: APK too small ({size} bytes): {apk_path}\n")
        sys.exit(1)
    parsed = urllib.parse.urlparse(BASE_URL)
    host = parsed.hostname or "127.0.0.1"
    port = parsed.port or (443 if parsed.scheme == "https" else 80)
    q = urllib.parse.urlencode({
        "filename": os.path.basename(apk_path),
        "launch": "1" if launch else "0",
        "grant": "1" if grant else "0",
        "note": note[:300],
    })
    path = f"/termux/install_apk?{q}"
    headers = {
        "Content-Type": "application/vnd.android.package-archive",
        "Content-Length": str(size),
        "Accept": "application/json",
    }
    tok = os.environ.get("METHINGS_TOKEN", "").strip()
    if tok:
        headers["Authorization"] = f"Bearer {tok}"
    # Tells me.things which chat asks, so that the user's answer can go there.
    for name, var in (("X-Methings-Run-Id", "METHINGS_RUN_ID"), ("X-Methings-Session-Id", "METHINGS_SESSION_ID")):
        value = os.environ.get(var, "").strip()
        if value:
            headers[name] = value
    print(f"Streaming {os.path.basename(apk_path)} ({size / (1024 * 1024):.2f} MB) to me.things host...")
    conn = http.client.HTTPConnection(host, port, timeout=180)
    try:
        conn.putrequest("POST", path)
        for k, v in headers.items():
            conn.putheader(k, v)
        conn.endheaders()
        with open(apk_path, "rb") as f:
            while True:
                chunk = f.read(65536)
                if not chunk:
                    break
                conn.send(chunk)
        resp = conn.getresponse()
        raw = resp.read().decode("utf-8", errors="replace")
        try:
            data = json.loads(raw)
        except ValueError:
            data = {"raw": raw}
        if resp.status >= 400 or not data.get("ok"):
            err = data.get("message") or data.get("error") or raw
            sys.stderr.write(f"me apk install: failed (HTTP {resp.status}): {err}\n")
            sys.exit(1)
        pkg = data.get("package_name") or ""
        ver = data.get("version_name") or ""
        method = data.get("method") or ""
        msg = data.get("message") or "OK"
        print(f"OK [{method}] {pkg} {ver}: {msg}".strip())
        return data
    except Exception as e:
        sys.stderr.write(f"me apk install: error: {e}\n")
        sys.exit(1)
    finally:
        try:
            conn.close()
        except Exception:
            pass


def _download_file(url, dest_path, label=""):
    print(f"Downloading {label or os.path.basename(dest_path)}...")
    tmp_path = dest_path + ".part"
    req = urllib.request.Request(url, headers={"User-Agent": "me.things-cli/1.1"})
    with urllib.request.urlopen(req, timeout=180) as resp, open(tmp_path, "wb") as out:
        while True:
            chunk = resp.read(131072)
            if not chunk:
                break
            out.write(chunk)
    os.replace(tmp_path, dest_path)


def _apk_setup():
    os.makedirs(MINI_SDK_DIR, exist_ok=True)
    needed_bins = ["javac", "keytool", "aapt", "apksigner", "zipalign"]
    missing = [b for b in needed_bins if not shutil.which(b)]
    if missing:
        print(f"Installing missing native ARM64 build tools: {', '.join(missing)}")
        if shutil.which("apt-get"):
            prefix = [] if os.geteuid() == 0 else (["sudo"] if shutil.which("sudo") else [])
            subprocess.check_call(prefix + ["apt-get", "update", "-qq"])
            subprocess.check_call(
                prefix + ["apt-get", "install", "-y", "openjdk-21-jdk-headless", "aapt", "apksigner", "zipalign"]
            )
        elif shutil.which("pkg"):
            subprocess.check_call(["pkg", "install", "-y", "openjdk-21", "aapt", "apksigner"])
        else:
            sys.stderr.write(f"me apk setup: missing tools ({', '.join(missing)}) and neither apt-get nor pkg found.\n")
            sys.exit(1)
    android_jar = os.path.join(MINI_SDK_DIR, "android.jar")
    if not os.path.isfile(android_jar):
        plat_zip = os.path.join(MINI_SDK_DIR, "platform-35.zip")
        _download_file(ANDROID_PLATFORM_URL, plat_zip, "Android API 35 platform (android.jar)")
        try:
            with zipfile.ZipFile(plat_zip, "r") as zf:
                jar_entry = next((n for n in zf.namelist() if n.endswith("/android.jar") or n == "android.jar"), None)
                if not jar_entry:
                    raise RuntimeError("android.jar not found inside platform zip")
                with zf.open(jar_entry) as src, open(android_jar, "wb") as dst:
                    shutil.copyfileobj(src, dst)
        finally:
            try:
                os.remove(plat_zip)
            except OSError:
                pass
    r8_jar = os.path.join(MINI_SDK_DIR, "r8.jar")
    if not os.path.isfile(r8_jar):
        _download_file(R8_JAR_URL, r8_jar, "Google R8/D8 compiler (r8.jar)")
    ks = os.path.join(MINI_SDK_DIR, "debug.keystore")
    if not os.path.isfile(ks):
        print("Generating reusable debug.keystore...")
        subprocess.check_call([
            "keytool", "-genkeypair", "-v",
            "-keystore", ks,
            "-storepass", "android",
            "-alias", "androiddebugkey",
            "-keypass", "android",
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
            "-dname", "CN=me.things Debug,O=Android,C=US",
        ])
    print(f"Android Mini-SDK ready at {MINI_SDK_DIR}")
    print("  - android.jar (API 35), r8.jar (D8), aapt, javac, zipalign, apksigner, debug.keystore")


def _self_fail(message):
    sys.stderr.write(f"me apk self: {message}\n")
    sys.exit(1)


def _self_jdk():
    found = sorted(glob.glob("/usr/lib/jvm/java-21-openjdk*/bin/javac"))
    return os.path.dirname(os.path.dirname(found[0])) if found else None


def _self_fetch(source, label):
    """Downloads a pinned file and returns its path. The caller removes it."""
    url, sha256 = source
    path = os.path.join(SELF_DIR, os.path.basename(url))
    _download_file(url, path, label)
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            digest.update(chunk)
    if digest.hexdigest() != sha256:
        os.remove(path)
        _self_fail(f"{url} is not the expected file. Stopped.")
    return path


def _self_unzip(path, top, dest):
    """Unpacks the folder [top] of a zip as [dest]. An interrupted run leaves nothing that looks complete."""
    tmp = dest + ".part"
    shutil.rmtree(tmp, ignore_errors=True)
    with zipfile.ZipFile(path) as zf:
        zf.extractall(tmp)
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    os.rename(os.path.join(tmp, top), dest)
    shutil.rmtree(tmp)
    os.remove(path)


def _self_x86_root(root):
    """The x86-64 libraries aapt2 needs, from the distribution's signed archive.

    apt works on folders of its own here, so the packages of this Linux do not change.
    """
    apt = os.path.join(SELF_DIR, "apt")
    shutil.rmtree(apt, ignore_errors=True)
    for d in ("lists", "cache"):
        os.makedirs(os.path.join(apt, d))
    open(os.path.join(apt, "status"), "w").close()
    cmd = ["apt-get", "-qq"]
    for o in ("APT::Architecture=amd64", "APT::Architectures=amd64", f"Dir::State::Lists={apt}/lists", f"Dir::Cache={apt}/cache",
              f"Dir::State::status={apt}/status", "Acquire::Languages=none", "APT::Sandbox::User=root"):
        cmd += ["-o", o]
    subprocess.check_call(cmd + ["update"])
    subprocess.check_call(cmd + ["download", "libc6", "libgcc-s1"], cwd=apt)
    tmp = root + ".part"
    shutil.rmtree(tmp, ignore_errors=True)
    os.makedirs(os.path.join(tmp, "lib64"))
    for deb in glob.glob(os.path.join(apt, "*.deb")):
        subprocess.check_call(["dpkg", "-x", deb, tmp])
    loader = os.path.join(tmp, "lib64", "ld-linux-x86-64.so.2")
    if not os.path.lexists(loader):
        os.symlink("../usr/lib/x86_64-linux-gnu/ld-linux-x86-64.so.2", loader)
    os.rename(tmp, root)
    shutil.rmtree(apt)


def _self_trim_cache(limit=SELF_MAX_CACHE_MB):
    """Keeps the page cache of a Linux virtual machine small while this command runs.

    To Android the cache is memory the machine uses. It grows with every file that is read or written, and on a phone
    with 8 GB Android then kills the whole Linux. A machine with page reporting gives freed memory back.
    """
    if not os.path.exists("/sys/module/page_reporting/parameters/page_reporting_order"):
        return
    drop = ([] if os.geteuid() == 0 else ["sudo", "-n"]) + ["sh", "-c", "echo 1 > /proc/sys/vm/drop_caches"]

    def loop():
        while True:
            info = _self_meminfo()
            if info.get("Cached", 0) - info.get("Shmem", 0) > limit:
                done = subprocess.run(drop, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                if done.returncode != 0:
                    return  # Not a machine of our own, for example PRoot. There Android manages the cache.
            time.sleep(2)

    threading.Thread(target=loop, daemon=True).start()


def _self_setup():
    """Everything a full build of me.things needs on this phone. Finished steps are skipped, so it can be run again."""
    sys.stdout.reconfigure(line_buffering=True)
    if os.uname().machine not in ("aarch64", "arm64"):
        _self_fail("this setup is for ARM64 only")
    if not shutil.which("apt-get"):
        _self_fail("needs the Ubuntu or Debian environment of me.things")
    _self_trim_cache()
    os.makedirs(SELF_DIR, exist_ok=True)
    sdk = os.path.join(SELF_DIR, "sdk")
    tools = os.path.join(sdk, "build-tools", "36.0.0")
    if not os.path.isdir(tools) and shutil.disk_usage(SELF_DIR).free < SELF_MIN_DISK_GB << 30:
        _self_fail(f"needs {SELF_MIN_DISK_GB} GB of free storage")
    packages = [p for p, there in (("openjdk-21-jdk-headless", _self_jdk()), ("git", shutil.which("git")),
                                   ("qemu-user", shutil.which("qemu-x86_64"))) if not there]
    if packages:
        print(f"[1/5] Installing {', '.join(packages)}...")
        env = dict(os.environ, DEBIAN_FRONTEND="noninteractive")
        prefix = [] if os.geteuid() == 0 else ["sudo", "-E"]
        subprocess.check_call(prefix + ["apt-get", "update", "-qq"], env=env)
        subprocess.check_call(prefix + ["apt-get", "install", "-y", "-qq", "--no-install-recommends"] + packages, env=env, stdout=subprocess.DEVNULL)
    platform = os.path.join(sdk, "platforms", "android-36")
    if not os.path.isdir(platform):
        _self_unzip(_self_fetch(SELF_PLATFORM, "[2/5] Android 16 platform"), "android-36", platform)
    if not os.path.isdir(tools):
        _self_unzip(_self_fetch(SELF_BUILD_TOOLS, "[3/5] Android build tools"), "android-16", tools)
    root = os.path.join(SELF_DIR, "x86")
    if not os.path.isdir(root):
        print("[4/5] Fetching the libraries for Google's aapt2...")
        _self_x86_root(root)
    # Google builds aapt2 for x86-64 only, and the one in the distribution cannot read this platform.
    real = os.path.join(tools, "aapt2")
    os.chmod(real, 0o755)
    wrapper = os.path.join(SELF_DIR, "aapt2")
    with open(wrapper, "w", encoding="utf-8") as f:
        f.write(f"""#!/bin/sh
exec qemu-x86_64 -L '{root}' -E LD_LIBRARY_PATH='{tools}/lib64' '{real}' "$@"
""")
    os.chmod(wrapper, 0o755)
    if subprocess.run([wrapper, "version"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode != 0:
        _self_fail("aapt2 does not run here")
    if not os.path.isdir(SELF_SOURCE):
        print(f"[5/5] Fetching the source code into {SELF_SOURCE}...")
        subprocess.check_call(["git", "clone", "-q", "--filter=blob:none", SELF_REPO, SELF_SOURCE])
    print(f"Ready. Source: {SELF_SOURCE}\nBuild me.things with: me apk self build\n"
          "Build the bootstrap with: me apk self build --bootstrap")


def _self_meminfo():
    """/proc/meminfo in MB."""
    info = {}
    with open("/proc/meminfo", encoding="ascii") as f:
        for line in f:
            key, value = line.split(":")
            info[key] = int(value.split()[0]) // 1024
    return info


def _self_memory():
    """Free memory and free swap in MB. Swap is None if there is none."""
    info = _self_meminfo()
    return info.get("MemAvailable", 0), info.get("SwapFree", 0) if info.get("SwapTotal") else None


def _self_small_memory():
    """True where a build has to be careful: the Linux Terminal of a phone with 8 GB of RAM has less than 4 GB."""
    try:
        with open("/proc/meminfo", encoding="ascii") as f:
            return int(f.readline().split()[1]) // 1024 < SELF_SMALL_MEMORY_MB
    except (OSError, ValueError, IndexError):
        return False


def _self_repair_cache():
    """Removes half-written entries from Gradle's cache. If Linux stops during a build, they fail every later build."""
    removed = 0
    for entry in glob.glob(os.path.expanduser("~/.gradle/caches/*/transforms/*")):
        if not re.fullmatch(r"[0-9a-f]{32}", os.path.basename(entry)) or os.path.islink(entry):
            continue
        try:
            broken = os.path.getsize(os.path.join(entry, "metadata.bin")) == 0
        except FileNotFoundError:
            broken = True
        except OSError:
            continue
        if broken:
            shutil.rmtree(entry, ignore_errors=True)
            removed += 1
    if removed:
        print(f"Removed {removed} half-written entries from Gradle's cache. Gradle makes them again.", flush=True)


def _self_steps(module, test, small):
    """The Gradle runs of a build, as lists of tasks.

    Where memory is short the app is built in several runs. Gradle keeps what a step used until it ends, so in one run
    the last steps need the most. At about 2.8 GB of shared memory Android starts to reclaim the virtual machine's
    memory, and Linux then hangs until the phone is restarted.
    """
    last = [f":{module}:assembleDebug"]
    tests = [f":{module}:testDebugUnitTest"] if test else []
    if module != "app" or not small:
        return [last + tests]
    steps = [[":app:compileDebugKotlin"], [":app:dexBuilderDebug", ":app:mergeDebugGlobalSynthetics"], [":app:mergeExtDexDebug"], last]
    return steps + ([tests] if tests else [])


def _self_run(cmd, cwd, env, log_path):
    """Runs a build and stops it before Android has to kill me.things for memory. Returns its exit code."""
    started = time.time()
    low = ticks = 0
    with open(log_path, "ab") as log:
        proc = subprocess.Popen(cmd, cwd=cwd, env=env, stdin=subprocess.DEVNULL, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
        try:
            while True:
                try:
                    return proc.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    pass
                free, swap = _self_memory()
                low = low + 1 if free < 500 or (swap is not None and swap < 500) else 0
                if low >= 4:
                    _self_fail("stopped, because the phone ran out of memory. Close other apps and try again")
                ticks += 1
                if ticks % 15 == 0:
                    print(f"  {int(time.time() - started)} s, {free} MB free", flush=True)
        finally:
            if proc.poll() is None:
                os.killpg(proc.pid, signal.SIGTERM)
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    os.killpg(proc.pid, signal.SIGKILL)
                    proc.wait()


def _self_build(args):
    source, name, module, test = SELF_SOURCE, time.strftime("self-%Y%m%d-%H%M"), "app", False
    words = iter(args)
    for a in words:
        if a == "--name":
            name = next(words, "")
        elif a == "--test":
            test = True
        elif a == "--bootstrap":
            module = "bootstrap"
        elif a.startswith("-"):
            _self_fail(f"unknown option {a}")
        else:
            source = os.path.abspath(a)
    if not re.fullmatch(r"[A-Za-z0-9._-]{1,40}", name):
        _self_fail("--name takes letters, digits, dot, dash and underscore")
    project = os.path.join(source, "android")
    if not os.path.isfile(os.path.join(project, "gradlew")):
        _self_fail(f"no me.things source at {source}. Run: me apk self setup")
    wrapper, jdk = os.path.join(SELF_DIR, "aapt2"), _self_jdk()
    if not os.path.isfile(wrapper) or not jdk:
        _self_fail("not set up yet. Run: me apk self setup")
    free, _ = _self_memory()
    if free < SELF_MIN_MEMORY_MB:
        _self_fail(f"only {free} MB of memory is free, and a build needs {SELF_MIN_MEMORY_MB}. Close other apps and try again")
    env = dict(os.environ, JAVA_HOME=jdk, ANDROID_HOME=os.path.join(SELF_DIR, "sdk"))
    env.pop("ANDROID_SDK_ROOT", None)
    log_path = os.path.join(SELF_DIR, "build.log")
    if module == "app":
        # The bootstrap raises the version code when it signs the app, so the number here does not matter.
        version = ["-PmethingsVersionCode=290", f"-PmethingsVersionName={name}"]
    else:
        version = [f"-PmethingsBootstrapVersionName={name}"]
    small = _self_small_memory()
    if small:
        workers, jvm = 1, "-Xmx1200m -XX:MaxMetaspaceSize=512m -XX:ReservedCodeCacheSize=128m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=20"
    else:
        workers, jvm = 2, "-Xmx2048m -XX:MaxMetaspaceSize=768m"
    options = [*version, "--no-daemon", "--no-parallel", f"--max-workers={workers}",
               "--no-watch-fs", "--console=plain", "-Pkotlin.compiler.execution.strategy=in-process",
               f"-Pandroid.aapt2FromMavenOverride={wrapper}",
               f"-Dorg.gradle.jvmargs={jvm} -XX:+UseSerialGC -Dfile.encoding=UTF-8"]
    what = "me.things" if module == "app" else "the bootstrap"
    print(f"Building {what} {name} from {source}. The first build downloads about 1 GB. Log: {log_path}", flush=True)
    _self_repair_cache()
    _self_trim_cache(SELF_MAX_CACHE_MB if not small else SELF_SMALL_CACHE_MB)
    started = time.time()
    open(log_path, "wb").close()
    steps = _self_steps(module, test, small)
    for number, tasks in enumerate(steps, 1):
        if len(steps) > 1:
            print(f"Step {number} of {len(steps)}", flush=True)
            if number > 1:
                time.sleep(5)  # Linux gives the memory of the last step back to Android a few seconds later.
        code = _self_run(["nice", "-n", "10", "bash", "gradlew", *tasks, *options], project, env, log_path)
        if code == 0:
            continue
        with open(log_path, encoding="utf-8", errors="replace") as f:
            lines = f.read().splitlines()
        errors = [x for x in lines if x.startswith("e: ") or "error:" in x or x.endswith("FAILED")]
        sys.stderr.write("\n".join((errors or lines)[-30:]) + "\n")
        _self_fail(f"the build failed. Log: {log_path}")
    apk = os.path.join(project, module, "build", "outputs", "apk", "debug", f"{module}-debug.apk")
    print(f"Built in {int(time.time() - started)} s: {apk}")
    if module == "app":
        print(f'Hand it to the user with: me apk install {apk} --note "<what changed>"')
    else:
        print(f"Install it with: me apk install {apk} --launch")
        print("Keep ~/.gradle/methings/debug.keystore. Only a build signed with it can update this bootstrap.")


def _apk_init(args):
    if not args:
        sys.stderr.write("Usage: me apk init <dir> [package] [app_name]\n")
        sys.exit(1)
    proj_dir = os.path.abspath(args[0])
    slug = re.sub(r"[^a-z0-9]", "", os.path.basename(proj_dir).lower()) or "miniapp"
    pkg = args[1] if len(args) >= 2 else f"com.methings.mini.{slug}"
    app_name = args[2] if len(args) >= 3 else os.path.basename(proj_dir)
    if not re.match(r"^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$", pkg):
        sys.stderr.write(f"me apk init: invalid package name: {pkg}\n")
        sys.exit(1)
    src_dir = os.path.join(proj_dir, "src", *pkg.split("."))
    res_dir = os.path.join(proj_dir, "res", "values")
    os.makedirs(src_dir, exist_ok=True)
    os.makedirs(res_dir, exist_ok=True)
    manifest_path = os.path.join(proj_dir, "AndroidManifest.xml")
    if not os.path.exists(manifest_path):
        with open(manifest_path, "w", encoding="utf-8") as f:
            f.write(f'''<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="{pkg}"
    android:versionCode="1"
    android:versionName="1.0">
    <uses-sdk android:minSdkVersion="30" android:targetSdkVersion="35" />
    <application android:label="@string/app_name">
        <activity
            android:name=".MainActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
    </application>
</manifest>
''')
    strings_path = os.path.join(res_dir, "strings.xml")
    if not os.path.exists(strings_path):
        with open(strings_path, "w", encoding="utf-8") as f:
            f.write(f'''<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="app_name">{app_name}</string>
</resources>
''')
    act_path = os.path.join(src_dir, "MainActivity.java")
    if not os.path.exists(act_path):
        with open(act_path, "w", encoding="utf-8") as f:
            f.write(f'''package {pkg};

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {{
    @Override
    protected void onCreate(Bundle savedInstanceState) {{
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#0F1117"));
        TextView tv = new TextView(this);
        tv.setText("{app_name}");
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(24f);
        root.addView(tv);
        setContentView(root);
    }}
}}
''')
    print(f"Initialized mini Android project at {proj_dir} ({pkg})")
    print(f"Build & install: me apk build {proj_dir} --install --launch")


def _apk_build(args):
    proj_dir = "."
    do_install = False
    do_launch = False
    for a in args:
        if a == "--install":
            do_install = True
        elif a == "--launch":
            do_launch = True
        elif not a.startswith("-"):
            proj_dir = a
    proj_dir = os.path.abspath(proj_dir)
    manifest = os.path.join(proj_dir, "AndroidManifest.xml")
    if not os.path.isfile(manifest):
        sys.stderr.write(f"me apk build: AndroidManifest.xml not found in {proj_dir}\n")
        sys.exit(1)
    android_jar = os.path.join(MINI_SDK_DIR, "android.jar")
    r8_jar = os.path.join(MINI_SDK_DIR, "r8.jar")
    ks = os.path.join(MINI_SDK_DIR, "debug.keystore")
    if not (os.path.isfile(android_jar) and os.path.isfile(r8_jar) and os.path.isfile(ks)):
        print("Android Mini-SDK not yet configured; running 'me apk setup'...")
        _apk_setup()

    build_dir = os.path.join(proj_dir, "build")
    gen_dir = os.path.join(build_dir, "gen")
    obj_dir = os.path.join(build_dir, "obj")
    dex_dir = os.path.join(build_dir, "dex")
    if os.path.isdir(build_dir):
        shutil.rmtree(build_dir)
    for d in (gen_dir, obj_dir, dex_dir):
        os.makedirs(d, exist_ok=True)

    res_dir = os.path.join(proj_dir, "res")
    unaligned = os.path.join(build_dir, "unaligned.apk")
    aligned = os.path.join(build_dir, "aligned.apk")
    signed = os.path.join(build_dir, "app-debug.apk")

    aapt_cmd = ["aapt", "package", "-f", "-m", "-J", gen_dir, "-M", manifest, "-I", android_jar, "-F", unaligned]
    if os.path.isdir(res_dir):
        aapt_cmd.extend(["-S", res_dir])
    assets_dir = os.path.join(proj_dir, "assets")
    if os.path.isdir(assets_dir):
        aapt_cmd.extend(["-A", assets_dir])
    print("[1/5] Packaging resources (aapt)...")
    subprocess.check_call(aapt_cmd)

    java_files = []
    for root_d in (os.path.join(proj_dir, "src"), gen_dir):
        if os.path.isdir(root_d):
            for dp, _, fns in os.walk(root_d):
                for fn in fns:
                    if fn.endswith(".java"):
                        java_files.append(os.path.join(dp, fn))
    if not java_files:
        sys.stderr.write(f"me apk build: no .java sources found under {proj_dir}/src\n")
        sys.exit(1)
    print(f"[2/5] Compiling {len(java_files)} Java source(s) (javac)...")
    subprocess.check_call([
        "javac", "--release", "11", "-classpath", android_jar, "-d", obj_dir
    ] + java_files)

    class_files = []
    for dp, _, fns in os.walk(obj_dir):
        for fn in fns:
            if fn.endswith(".class"):
                class_files.append(os.path.join(dp, fn))
    print(f"[3/5] Converting {len(class_files)} class file(s) to DEX (D8)...")
    subprocess.check_call([
        "java", "-Xmx512m", "-cp", r8_jar, "com.android.tools.r8.D8",
        "--min-api", "30", "--lib", android_jar, "--output", dex_dir
    ] + class_files)

    print("[4/5] Assembling & aligning APK...")
    with zipfile.ZipFile(unaligned, "a", compression=zipfile.ZIP_DEFLATED) as zf:
        for dex_path in sorted(glob.glob(os.path.join(dex_dir, "*.dex"))):
            zf.write(dex_path, os.path.basename(dex_path))
    if shutil.which("zipalign"):
        subprocess.check_call(["zipalign", "-f", "-p", "4", unaligned, aligned])
    else:
        shutil.copy2(unaligned, aligned)

    print("[5/5] Signing APK (apksigner)...")
    subprocess.check_call([
        "apksigner", "sign",
        "--ks", ks,
        "--ks-pass", "pass:android",
        "--key-pass", "pass:android",
        "--ks-key-alias", "androiddebugkey",
        "--out", signed,
        aligned,
    ])
    print(f"Built signed APK: {signed} ({os.path.getsize(signed) / 1024:.1f} KiB)")
    if do_install:
        _stream_apk_install(signed, launch=do_launch, grant=True)


def _apk_actions(args):
    if not shutil.which("gh"):
        sys.stderr.write("me apk actions: 'gh' CLI not found. Install & sign in via me.things GitHub Settings.\n")
        sys.exit(1)
    repo = "espresso3389/methings"
    workflow = "branch-test-apk.yml"
    branch = ""
    run_id = ""
    trigger = False
    do_install = False
    i = 0
    while i < len(args):
        if args[i] in ("-b", "--branch") and i + 1 < len(args):
            branch = args[i + 1]
            i += 2
        elif args[i] in ("-r", "--run") and i + 1 < len(args):
            run_id = args[i + 1]
            i += 2
        elif args[i] == "--repo" and i + 1 < len(args):
            repo = args[i + 1]
            i += 2
        elif args[i] == "--trigger":
            trigger = True
            i += 1
        elif args[i] == "--install":
            do_install = True
            i += 1
        else:
            i += 1
    if not branch and not run_id:
        try:
            branch = subprocess.check_output(["git", "rev-parse", "--abbrev-ref", "HEAD"], text=True).strip()
        except Exception:
            branch = ""
    if trigger:
        ref = branch or "main"
        print(f"Triggering {workflow} on {repo}@{ref}...")
        subprocess.check_call(["gh", "workflow", "run", workflow, "--repo", repo, "--ref", ref])
        time.sleep(4)
    if not run_id:
        list_cmd = ["gh", "run", "list", "--repo", repo, "--workflow", workflow, "--limit", "1", "--json", "databaseId,headBranch,status"]
        if branch:
            list_cmd.extend(["--branch", branch])
        out = subprocess.check_output(list_cmd, text=True)
        runs = json.loads(out or "[]")
        if not runs:
            sys.stderr.write(f"me apk actions: no workflow runs found for {workflow} (branch={branch or 'any'}).\n")
            sys.exit(1)
        run_id = str(runs[0]["databaseId"])
    print(f"Watching GitHub Actions run {run_id} ({repo})...")
    subprocess.check_call(["gh", "run", "watch", run_id, "--repo", repo, "--exit-status"])
    out_dir = os.path.join(tempfile.gettempdir(), f"methings-test-apk-{run_id}")
    if os.path.isdir(out_dir):
        shutil.rmtree(out_dir)
    os.makedirs(out_dir, exist_ok=True)
    print(f"Downloading artifact 'methings-test-apk' to {out_dir}...")
    subprocess.check_call(["gh", "run", "download", run_id, "--repo", repo, "-n", "methings-test-apk", "-D", out_dir])
    apks = sorted(glob.glob(os.path.join(out_dir, "*.apk")))
    if not apks:
        sys.stderr.write(f"me apk actions: no APK found in {out_dir}\n")
        sys.exit(1)
    apk_path = apks[0]
    info_path = os.path.join(out_dir, "build-info.json")
    if os.path.isfile(info_path):
        with open(info_path, "r", encoding="utf-8") as f:
            print(f.read().strip())
    print(f"Downloaded test APK: {apk_path}")
    if do_install:
        _stream_apk_install(apk_path, launch=False, grant=True)


def cmd_apk(args):
    if not args or args[0] in ("-h", "--help", "help"):
        print("""me apk — On-device Mini-SDK & GitHub Actions APK helper

Subcommands:
  me apk install <FILE.apk> [--launch] [--no-grant] [--note TEXT]
      Stream any APK from Linux VM to Android host and install via Wireless ADB
      (supports Agent-Surviving self-update for me.things test APKs too).
      A me.things installed by the bootstrap hands its own builds to it. The
      user decides there; --note tells them what changed.
  me apk setup
      Install lightweight ARM64 Android Mini-SDK (~500 MB: OpenJDK 21, aapt, D8,
      android.jar API 35, zipalign, apksigner, debug.keystore).
  me apk self setup
      Prepare this phone to build me.things itself (JDK 21, Android SDK 36,
      source code in ~/methings). Uses about 3 GB with the first build. Can be run again.
  me apk self build [SOURCE_DIR] [--bootstrap] [--name VERSION] [--test]
      Build me.things (3 to 10 minutes, about 2 GB of free memory). --test also
      runs the unit tests. Only a me.things installed by the bootstrap can take the result.
      --bootstrap builds the bootstrap instead, which any me.things can install.
  me apk init <DIR> [PACKAGE] [APP_NAME]
      Scaffold a minimal Gradle-less Android app project.
  me apk build <DIR> [--install] [--launch]
      Compile, DEX, align & sign a mini Android app in seconds.
  me apk actions [--branch NAME] [--run ID] [--trigger] [--install]
      Watch branch-test-apk.yml on GitHub Actions, download test APK artifact,
      and optionally install on a clean test device. Branch debug keys cannot update production.""")
        return
    sub = args[0]
    rest = args[1:]
    if sub == "install":
        if not rest:
            sys.stderr.write("Usage: me apk install <FILE.apk> [--launch] [--no-grant] [--note TEXT]\n")
            sys.exit(1)
        apk_path = None
        launch = False
        grant = True
        note = ""
        words = iter(rest)
        for a in words:
            if a == "--note":
                note = next(words, "")
            elif a == "--launch":
                launch = True
            elif a == "--no-grant":
                grant = False
            elif not a.startswith("-") and not apk_path:
                apk_path = a
        if not apk_path:
            sys.stderr.write("Usage: me apk install <FILE.apk> [--launch] [--no-grant] [--note TEXT]\n")
            sys.exit(1)
        _stream_apk_install(apk_path, launch=launch, grant=grant, note=note)
    elif sub == "setup":
        _apk_setup()
    elif sub == "self":
        if rest[:1] == ["setup"] and len(rest) == 1:
            _self_setup()
        elif rest[:1] == ["build"]:
            _self_build(rest[1:])
        else:
            _self_fail("use: me apk self setup | me apk self build [SOURCE_DIR] [--bootstrap] [--name VERSION] [--test]")
    elif sub == "init":
        _apk_init(rest)
    elif sub == "build":
        _apk_build(rest)
    elif sub == "actions":
        _apk_actions(rest)
    else:
        sys.stderr.write(f"me apk: unknown subcommand '{sub}'. Run 'me apk --help'.\n")
        sys.exit(1)


def print_help():
    print(f"""me {VERSION} — me.things Terminal CLI ({BASE_URL})

Usage:
  me chat [-w] [-f FILE] [MESSAGE...]   Send a message (or piped stdin) to the agent
  me send <FILE> [MESSAGE...] [-w]      Upload & send a file (image/audio/video/any) to agent
  me tool <NAME> [JSON | k=v ...]       Call any MCP tool directly (--raw, --save OUT.jpg)
  me tools [FILTER]                     List available MCP tools
  me apk <setup|init|build|install|actions|self>  Build/fetch & install Android APKs on this phone
  me status                             Show me.things app, CLI, network & ADB status
  me state                              Show Android device state (battery/screen/volume/media)
  me notify [-t TITLE] <MESSAGE>        Send an Android notification
  me clip [TEXT]                        Get or set Android clipboard (supports stdin pipe)
  me photo [OUT.jpg] [-c back|front]    Capture a photo from device camera
  me entries [N]                        Show last N chat entries (default 10)

Examples:
  me chat "What's the current battery level?" -w
  git diff | me chat "Summarize these changes" -w
  me send chart.png "Analyze this graph"
  me send firmware.bin "Flash this to the connected AtomS3"
  me tool device_volume_set stream=music level=40
  me apk init /tmp/clock com.methings.clock "Desk Clock" && me apk build /tmp/clock --install --launch
  me apk actions --branch exp/my-test --install
  me notify -t "Build" "Compilation finished!"
  echo "hello" | me clip""")


def main():
    args = sys.argv[1:]
    if not args or args[0] in ("-h", "--help", "help"):
        print_help()
        return
    cmd = args[0]
    rest = args[1:]
    if cmd in ("chat", "say", "ask"):
        cmd_chat(rest)
    elif cmd in ("send", "file", "upload", "attach"):
        cmd_send(rest)
    elif cmd in ("tool", "mcp"):
        cmd_tool(rest)
    elif cmd == "tools":
        cmd_tools(rest)
    elif cmd == "apk":
        cmd_apk(rest)
    elif cmd == "status":
        cmd_status(rest)
    elif cmd == "state":
        cmd_state(rest)
    elif cmd == "notify":
        cmd_notify(rest)
    elif cmd in ("clip", "clipboard"):
        cmd_clip(rest)
    elif cmd == "photo":
        cmd_photo(rest)
    elif cmd in ("entries", "log"):
        cmd_entries(rest)
    elif cmd in ("-v", "--version", "version"):
        print(f"me {VERSION}")
    else:
        sys.stderr.write(f"me: unknown command '{cmd}'. Run 'me help' for usage.\n")
        sys.exit(1)


if __name__ == "__main__":
    main()
