/**
 * Cloudflare Worker + Workers KV (chunked) release host for me.things v2.
 *
 * Routes:
 *   GET  /                       -> Mobile-friendly download & release notes page
 *   GET  /install.ps1            -> Windows PowerShell ADB auto-installer
 *   GET  /install.sh             -> macOS / Linux ADB auto-installer
 *   GET  /latest.json            -> Update manifest for the Android in-app updater
 *   GET  /releases/<filename>    -> Streams chunked APK from Workers KV
 *   PUT  /admin/publish-chunk    -> Uploads a single binary chunk (?filename=...&index=0)
 *   POST /admin/publish-commit   -> Finalizes release metadata & updates latest.json
 */

import installPs1 from "./generated/install.ps1";
import installSh from "./generated/install.sh";

const LATEST_KEY = "latest.json";

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;

    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: corsHeaders() });
    }

    if (request.method === "GET" && path === "/") {
      return handleLandingPage(url, env);
    }

    if (request.method === "GET" && path === "/install.ps1") {
      return new Response(installPs1, {
        status: 200,
        headers: {
          "content-type": "text/plain; charset=utf-8",
          "cache-control": "no-cache",
          ...corsHeaders(),
        },
      });
    }

    if (request.method === "GET" && path === "/install.sh") {
      return new Response(installSh.replace(/\r\n/g, "\n"), {
        status: 200,
        headers: {
          "content-type": "text/x-shellscript; charset=utf-8",
          "cache-control": "no-cache",
          ...corsHeaders(),
        },
      });
    }

    if (request.method === "GET" && path === "/latest.json") {
      return handleLatestJson(env);
    }

    if (request.method === "GET" && path.startsWith("/releases/")) {
      const filename = path.slice("/releases/".length);
      return handleDownloadApk(filename, env);
    }

    if (request.method === "PUT" && path === "/admin/publish-chunk") {
      return handlePublishChunk(request, url, env);
    }

    if (request.method === "POST" && path === "/admin/publish-commit") {
      return handlePublishCommit(request, url, env);
    }

    return jsonResponse({ error: "not_found" }, 404);
  },
};

function requireAdminAuth(request, env) {
  const expectedToken = env.PUBLISH_TOKEN || "";
  if (!expectedToken) {
    return jsonResponse({ error: "publish_token_not_configured" }, 500);
  }
  const auth = request.headers.get("authorization") || "";
  if (auth !== `Bearer ${expectedToken}`) {
    return jsonResponse({ error: "unauthorized" }, 401);
  }
  return null;
}

async function handleLandingPage(url, env) {
  const manifest = await readLatestManifest(env);
  const html = renderLandingHtml(manifest, url.origin);
  return new Response(html, {
    status: 200,
    headers: {
      "content-type": "text/html; charset=utf-8",
      "cache-control": "no-cache",
    },
  });
}

async function handleLatestJson(env) {
  const manifest = await readLatestManifest(env);
  if (!manifest) {
    return jsonResponse({ error: "no_release_published" }, 404);
  }
  return jsonResponse(manifest, 200, { "cache-control": "no-cache" });
}

async function handleDownloadApk(filename, env) {
  if (!isValidApkFilename(filename)) {
    return jsonResponse({ error: "invalid_filename" }, 400);
  }

  const metaRaw = await env.RELEASES_KV.get(`meta:${filename}`);
  if (!metaRaw) {
    return jsonResponse({ error: "apk_not_found" }, 404);
  }
  const meta = JSON.parse(metaRaw);
  const chunkCount = Number(meta.chunkCount || 0);
  if (!Number.isInteger(chunkCount) || chunkCount <= 0) {
    return jsonResponse({ error: "corrupt_release_meta" }, 500);
  }

  const stream = new ReadableStream({
    async start(controller) {
      try {
        for (let i = 0; i < chunkCount; i++) {
          const chunk = await env.RELEASES_KV.get(`chunk:${filename}:${i}`, "arrayBuffer");
          if (!chunk) {
            controller.error(new Error(`Missing chunk ${i} for ${filename}`));
            return;
          }
          controller.enqueue(new Uint8Array(chunk));
        }
        controller.close();
      } catch (err) {
        controller.error(err);
      }
    },
  });

  const headers = new Headers(corsHeaders());
  headers.set("content-type", "application/vnd.android.package-archive");
  headers.set("content-disposition", `attachment; filename="${filename}"`);
  if (meta.sizeBytes) {
    headers.set("content-length", String(meta.sizeBytes));
  }
  if (meta.sha256) {
    headers.set("etag", `"${meta.sha256}"`);
  }
  return new Response(stream, { status: 200, headers });
}

async function handlePublishChunk(request, url, env) {
  const authErr = requireAdminAuth(request, env);
  if (authErr) return authErr;

  const filename = (url.searchParams.get("filename") || "").trim();
  const index = Number(url.searchParams.get("index"));
  if (!isValidApkFilename(filename) || !Number.isInteger(index) || index < 0 || index > 500) {
    return jsonResponse({ error: "invalid_filename_or_index" }, 400);
  }

  const buf = await request.arrayBuffer();
  if (buf.byteLength === 0) {
    return jsonResponse({ error: "empty_chunk" }, 400);
  }

  await env.RELEASES_KV.put(`chunk:${filename}:${index}`, buf);
  return jsonResponse({ ok: true, filename, index, bytes: buf.byteLength }, 200);
}

async function handlePublishCommit(request, url, env) {
  const authErr = requireAdminAuth(request, env);
  if (authErr) return authErr;

  const body = await request.json();
  const versionCode = Number(body.versionCode || 0);
  const versionName = String(body.versionName || "").trim();
  const filename = String(body.filename || "").trim();
  const sha256 = String(body.sha256 || "").trim().toLowerCase();
  const sizeBytes = Number(body.sizeBytes || 0);
  const chunkCount = Number(body.chunkCount || 0);
  const notes = String(body.notes || "").trim();

  if (!Number.isInteger(versionCode) || versionCode <= 0 || !versionName) {
    return jsonResponse({ error: "versionCode and versionName are required" }, 400);
  }
  if (!isValidApkFilename(filename) || !Number.isInteger(chunkCount) || chunkCount <= 0) {
    return jsonResponse({ error: "invalid_filename_or_chunkCount" }, 400);
  }

  const manifest = {
    versionCode,
    versionName,
    filename,
    apkUrl: `${url.origin}/releases/${filename}`,
    sha256,
    sizeBytes,
    chunkCount,
    notes,
    publishedAt: new Date().toISOString(),
  };

  await env.RELEASES_KV.put(`meta:${filename}`, JSON.stringify(manifest));
  await env.RELEASES_KV.put(LATEST_KEY, JSON.stringify(manifest, null, 2));

  return jsonResponse({ ok: true, manifest }, 200);
}

async function readLatestManifest(env) {
  const raw = await env.RELEASES_KV.get(LATEST_KEY);
  if (!raw) return null;
  return JSON.parse(raw);
}

function isValidApkFilename(filename) {
  return Boolean(
    filename &&
      filename.endsWith(".apk") &&
      !filename.includes("/") &&
      !filename.includes("..") &&
      /^[a-zA-Z0-9._-]+$/.test(filename)
  );
}

function corsHeaders() {
  return {
    "access-control-allow-origin": "*",
    "access-control-allow-methods": "GET, PUT, POST, OPTIONS",
    "access-control-allow-headers": "authorization, content-type",
  };
}

function jsonResponse(data, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(data, null, 2), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      ...corsHeaders(),
      ...extraHeaders,
    },
  });
}

function escapeHtml(str) {
  return String(str || "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function renderLandingHtml(manifest, origin) {
  const body = manifest
    ? `
      <div class="card">
        <div class="badge">v${escapeHtml(manifest.versionName)} (code ${manifest.versionCode})</div>
        <p class="meta">Published: ${escapeHtml(manifest.publishedAt)} &middot; ${(manifest.sizeBytes / 1024 / 1024).toFixed(2)} MB</p>
        ${manifest.notes ? `<pre class="notes">${escapeHtml(manifest.notes)}</pre>` : ""}
        <a class="btn" href="${escapeHtml(manifest.apkUrl)}">Download APK</a>
        <p class="hash">SHA-256: <code>${escapeHtml(manifest.sha256)}</code></p>
      </div>
      <div class="card">
        <h3>PC (ADB) からワンコマンド自動インストール（おすすめ）</h3>
        <p class="meta">Android の「開発者向けオプション」で <b>USB デバッグ</b>（またはワイヤレス デバッグ）を ON にして PC と接続し、以下を実行してください。</p>
        <div class="cmd-label">Windows (PowerShell)</div>
        <div class="cmd-row">
          <pre class="notes cmd-code" id="cmdWin">irm ${escapeHtml(origin)}/install.ps1 | iex</pre>
          <button class="copy-btn" type="button" onclick="copyCmd('cmdWin', this)">コピー</button>
        </div>
        <div class="cmd-label">macOS / Linux</div>
        <div class="cmd-row">
          <pre class="notes cmd-code" id="cmdUnix">curl -fsSL ${escapeHtml(origin)}/install.sh | bash</pre>
          <button class="copy-btn" type="button" onclick="copyCmd('cmdUnix', this)">コピー</button>
        </div>
        <ol class="steps">
          <li><code>methings.org</code> の最新 <b>me.things v2</b> APK と GitHub 公式 <b>Termux (arm64)</b> を自動ダウンロード＆インストールします。</li>
          <li>制限付き設定・ユーザー補助・通知アクセス・カメラ／位置情報・バッテリー最適化除外・Phantom Process Killer 解除をすべて自動で設定します。</li>
          <li>Termux の <code>allow-external-apps=true</code> を設定し、<code>me.things v2</code> を自動起動します。</li>
          <li>初回導入後にアプリの設定画面で <b>Shizuku</b> を有効にすると、次回からは PC（ADB）不要で端末単体から 1 タップ自己更新＆自動再起動できます。</li>
        </ol>
        <p class="meta" style="margin-top:10px">※ APK のみ手動で入れる場合: <code>adb install -r -g methings-v2-${escapeHtml(manifest.versionName)}.apk</code></p>
      </div>
      <div class="card">
        <h3>In-App Update URL</h3>
        <p class="meta">Set this URL in <b>Settings &rarr; Update Server URL</b> inside me.things v2:</p>
        <pre class="notes">${escapeHtml(origin)}</pre>
      </div>
      <div class="card">
        <h3>「未確認のデベロッパー」や Play プロテクトで止められた場合</h3>
        <ol class="steps">
          <li>インストール警告が出たら <b>「詳細」</b>（または「詳細を表示」）をタップし、<b>「インストールする」</b> を選択してください。</li>
          <li>Android のデベロッパー確認／高度な保護機能でブロックされる場合は、<b>Google Play ストア &rarr; 右上アイコン &rarr; Play プロテクト &rarr; 右上⚙</b> から保護設定を確認するか、PC から <code>adb install -r</code>（または <code>.\\scripts\\adb_setup.ps1</code>）でインストールしてください。</li>
          <li>インストール後にユーザー補助・通知アクセスが「制限付き設定」でブロックされる場合は、<b>設定 &rarr; アプリ &rarr; me.things v2 &rarr; 制限付き設定を許可</b> を有効にしてください。</li>
        </ol>
      </div>
    `
    : `<div class="card"><p>No release has been published yet.</p></div>`;

  return `<!doctype html>
<html lang="ja">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>me.things v2 Releases</title>
  <style>
    body { font-family: system-ui, -apple-system, sans-serif; background: #111318; color: #e8ecf1; margin: 0; padding: 24px; }
    .wrap { max-width: 640px; margin: 0 auto; }
    h1 { margin: 0 0 8px; font-size: 1.6rem; }
    .sub { color: #9aa4b2; margin: 0 0 24px; }
    .card { background: #1a1f29; border: 1px solid #2b3240; border-radius: 14px; padding: 20px; margin-bottom: 16px; }
    .badge { display: inline-block; background: #263959; color: #9ec5ff; padding: 4px 10px; border-radius: 999px; font-weight: 600; font-size: 0.9rem; }
    .meta { color: #9aa4b2; font-size: 0.88rem; }
    .notes { background: #111318; padding: 12px; border-radius: 8px; white-space: pre-wrap; font-size: 0.86rem; overflow-x: auto; }
    .btn { display: inline-block; background: #4f8cff; color: #fff; text-decoration: none; font-weight: 600; padding: 12px 20px; border-radius: 10px; margin-top: 8px; }
    .hash { color: #7e8896; font-size: 0.78rem; word-break: break-all; margin-top: 12px; }
    .steps { color: #c9d2df; font-size: 0.88rem; line-height: 1.6; padding-left: 20px; margin: 8px 0 0; }
    .steps li { margin-bottom: 6px; }
    code { background: #111318; padding: 2px 5px; border-radius: 4px; font-size: 0.84em; }
    .cmd-label { font-size: 0.82rem; font-weight: 600; color: #9ec5ff; margin: 12px 0 4px; }
    .cmd-row { display: flex; gap: 8px; align-items: stretch; }
    .cmd-code { flex: 1; margin: 0; white-space: pre; overflow-x: auto; }
    .copy-btn { background: #263959; color: #e8ecf1; border: 1px solid #3a527c; border-radius: 8px; padding: 0 12px; font-size: 0.8rem; font-weight: 600; cursor: pointer; flex-shrink: 0; }
    .copy-btn:hover { background: #334d78; }
  </style>
</head>
<body>
  <div class="wrap">
    <h1>me.things v2</h1>
    <p class="sub">Autonomous Android Agent + M5Stack USB-Serial / MicroPython</p>
    ${body}
  </div>
  <script>
    function copyCmd(id, btn) {
      const el = document.getElementById(id);
      if (!el || !navigator.clipboard) return;
      navigator.clipboard.writeText(el.textContent.trim()).then(() => {
        const orig = btn.textContent;
        btn.textContent = '✓ コピー済';
        setTimeout(() => { btn.textContent = orig; }, 1500);
      }).catch(() => {});
    }
  </script>
</body>
</html>`;
}
