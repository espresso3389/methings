/**
 * Cloudflare Worker + R2 release host for me.things v2.
 *
 * Routes:
 *   GET  /                     -> Mobile-friendly download & release notes page
 *   GET  /latest.json          -> Update manifest for the Android in-app updater
 *   GET  /releases/<filename>  -> Streams APK from R2
 *   PUT  /admin/publish        -> Authenticated APK + latest.json upload (Bearer PUBLISH_TOKEN)
 */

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

    if (request.method === "GET" && path === "/latest.json") {
      return handleLatestJson(env);
    }

    if (request.method === "GET" && path.startsWith("/releases/")) {
      const filename = path.slice("/releases/".length);
      return handleDownloadApk(filename, request, env);
    }

    if (request.method === "PUT" && path === "/admin/publish") {
      return handlePublish(request, url, env);
    }

    return jsonResponse({ error: "not_found" }, 404);
  },
};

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

async function handleDownloadApk(filename, request, env) {
  if (!filename || filename.includes("/") || filename.includes("..") || !filename.endsWith(".apk")) {
    return jsonResponse({ error: "invalid_filename" }, 400);
  }
  const obj = await env.RELEASES_BUCKET.get(`releases/${filename}`, {
    range: request.headers,
  });
  if (!obj) {
    return jsonResponse({ error: "apk_not_found" }, 404);
  }

  const headers = new Headers(corsHeaders());
  obj.writeHttpMetadata(headers);
  headers.set("content-type", "application/vnd.android.package-archive");
  headers.set("content-disposition", `attachment; filename="${filename}"`);
  headers.set("etag", obj.httpEtag);
  if (obj.size != null) {
    headers.set("content-length", String(obj.size));
  }
  return new Response(obj.body, { status: 200, headers });
}

async function handlePublish(request, url, env) {
  const expectedToken = env.PUBLISH_TOKEN || "";
  if (!expectedToken) {
    return jsonResponse({ error: "publish_token_not_configured" }, 500);
  }
  const auth = request.headers.get("authorization") || "";
  if (auth !== `Bearer ${expectedToken}`) {
    return jsonResponse({ error: "unauthorized" }, 401);
  }

  const versionCode = Number(url.searchParams.get("versionCode") || "0");
  const versionName = (url.searchParams.get("versionName") || "").trim();
  const notes = (url.searchParams.get("notes") || "").trim();
  const filenameParam = (url.searchParams.get("filename") || "").trim();

  if (!Number.isInteger(versionCode) || versionCode <= 0 || !versionName) {
    return jsonResponse({ error: "versionCode (positive int) and versionName are required" }, 400);
  }

  const safeName = (filenameParam || `methings-v2-${versionName.replace(/[^a-zA-Z0-9._-]/g, "_")}.apk`);
  if (!safeName.endsWith(".apk") || safeName.includes("/") || safeName.includes("..")) {
    return jsonResponse({ error: "invalid_filename" }, 400);
  }

  const apkBuffer = await request.arrayBuffer();
  if (apkBuffer.byteLength < 1024) {
    return jsonResponse({ error: "apk_too_small" }, 400);
  }

  const digest = await crypto.subtle.digest("SHA-256", apkBuffer);
  const sha256 = [...new Uint8Array(digest)]
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");

  const r2Key = `releases/${safeName}`;
  await env.RELEASES_BUCKET.put(r2Key, apkBuffer, {
    httpMetadata: { contentType: "application/vnd.android.package-archive" },
    customMetadata: { versionCode: String(versionCode), versionName, sha256 },
  });

  const manifest = {
    versionCode,
    versionName,
    filename: safeName,
    apkUrl: `${url.origin}/releases/${safeName}`,
    sha256,
    sizeBytes: apkBuffer.byteLength,
    notes,
    publishedAt: new Date().toISOString(),
  };

  await env.RELEASES_BUCKET.put(LATEST_KEY, JSON.stringify(manifest, null, 2), {
    httpMetadata: { contentType: "application/json; charset=utf-8" },
  });

  return jsonResponse({ ok: true, manifest }, 200);
}

async function readLatestManifest(env) {
  const obj = await env.RELEASES_BUCKET.get(LATEST_KEY);
  if (!obj) return null;
  return JSON.parse(await obj.text());
}

function corsHeaders() {
  return {
    "access-control-allow-origin": "*",
    "access-control-allow-methods": "GET, PUT, OPTIONS",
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
        <h3>In-App Update URL</h3>
        <p class="meta">Set this URL in <b>Settings &rarr; Update Server URL</b> inside me.things v2:</p>
        <pre class="notes">${escapeHtml(origin)}</pre>
      </div>
      <div class="card">
        <h3>「未確認のデベロッパー」や Play プロテクトで止められた場合</h3>
        <ol class="steps">
          <li>インストール警告が出たら <b>「詳細」</b>（または「詳細を表示」）をタップし、<b>「インストールする」</b> を選択してください。</li>
          <li>Android のデベロッパー確認／高度な保護機能でブロックされる場合は、<b>Google Play ストア &rarr; 右上アイコン &rarr; Play プロテクト &rarr; 右上⚙</b> から保護設定を確認するか、PC から <code>adb install -r</code>（または <code>.\scripts\adb_setup.ps1</code>）でインストールしてください。</li>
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
  </style>
</head>
<body>
  <div class="wrap">
    <h1>me.things v2</h1>
    <p class="sub">Autonomous Android Agent + M5Stack USB-Serial / MicroPython</p>
    ${body}
  </div>
</body>
</html>`;
}
