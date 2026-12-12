#!/usr/bin/env python3
"""me — CLI bridge from Linux Terminal to me.things agent & MCP tools."""
import base64
import json
import mimetypes
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

VERSION = "1.0.0"
MAX_INLINE_JPEG_BYTES = 4 * 1024 * 1024
MAX_UPLOAD_BYTES = 25 * 1024 * 1024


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
    res = _api_json("POST", "/tool", {"name": "camera_capture", "arguments": {"camera": camera}}, timeout=30)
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


def print_help():
    print(f"""me {VERSION} — me.things Terminal CLI ({BASE_URL})

Usage:
  me chat [-w] [-f FILE] [MESSAGE...]   Send a message (or piped stdin) to the agent
  me send <FILE> [MESSAGE...] [-w]      Upload & send a file (image/audio/video/any) to agent
  me tool <NAME> [JSON | k=v ...]       Call any MCP tool directly (--raw, --save OUT.jpg)
  me tools [FILTER]                     List available MCP tools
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
