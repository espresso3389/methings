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
import ogpPng from "./assets/ogp.png";
import iconAgy from "./assets/icons/agy.png";
import iconClaude from "./assets/icons/claude.png";
import iconCodex from "./assets/icons/codex.png";
import iconApp from "./assets/icons/app-icon-192.png";
import shotAgent from "./assets/screenshots/agent.jpg";
import shotSettings from "./assets/screenshots/settings.jpg";

const ICONS = {
  "/icons/agy.png": iconAgy,
  "/icons/claude.png": iconClaude,
  "/icons/codex.png": iconCodex,
  "/icons/app-icon-192.png": iconApp,
};

const SCREENSHOTS = {
  "/screenshots/agent.jpg": shotAgent,
  "/screenshots/settings.jpg": shotSettings,
};

const FAVICON_SVG = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 32 32"><defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0%" stop-color="#06b6d4"/><stop offset="100%" stop-color="#2563eb"/></linearGradient></defs><rect width="32" height="32" rx="8" fill="#070a10"/><rect x="1.5" y="1.5" width="29" height="29" rx="7" fill="url(#g)" fill-opacity="0.22" stroke="#22d3ee" stroke-opacity="0.55" stroke-width="1.5"/><rect x="7" y="7" width="18" height="18" rx="4.5" fill="none" stroke="#22d3ee" stroke-width="2"/><circle cx="13" cy="14" r="1.5" fill="#22d3ee"/><circle cx="19" cy="14" r="1.5" fill="#22d3ee"/><path d="M12.5 19.5c1.8 1.2 5.2 1.2 7 0" fill="none" stroke="#22d3ee" stroke-width="2" stroke-linecap="round"/></svg>`;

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

    if ((request.method === "GET" || request.method === "HEAD") && path === "/ogp.png") {
      return new Response(request.method === "HEAD" ? null : ogpPng, {
        status: 200,
        headers: {
          "content-type": "image/png",
          "cache-control": "public, max-age=86400",
          ...corsHeaders(),
        },
      });
    }

    if ((request.method === "GET" || request.method === "HEAD") && ICONS[path]) {
      return new Response(request.method === "HEAD" ? null : ICONS[path], {
        status: 200,
        headers: {
          "content-type": "image/png",
          "cache-control": "public, max-age=604800",
          ...corsHeaders(),
        },
      });
    }

    if ((request.method === "GET" || request.method === "HEAD") && SCREENSHOTS[path]) {
      return new Response(request.method === "HEAD" ? null : SCREENSHOTS[path], {
        status: 200,
        headers: {
          "content-type": "image/jpeg",
          "cache-control": "public, max-age=604800",
          ...corsHeaders(),
        },
      });
    }

    if ((request.method === "GET" || request.method === "HEAD") && path === "/favicon.svg") {
      return new Response(request.method === "HEAD" ? null : FAVICON_SVG, {
        status: 200,
        headers: {
          "content-type": "image/svg+xml; charset=utf-8",
          "cache-control": "public, max-age=86400",
        },
      });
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

    if (path.startsWith("/r/")) {
      return handleRelayRoute(request, url, env);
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
  const repoUrl = "https://github.com/espresso3389/methings";
  const githubSvg = `<svg width="16" height="16" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M12 .5C5.65.5.5 5.65.5 12c0 5.08 3.29 9.39 7.86 10.91.58.11.79-.25.79-.56 0-.28-.01-1.02-.02-2-3.2.7-3.88-1.54-3.88-1.54-.52-1.33-1.28-1.69-1.28-1.69-1.05-.72.08-.7.08-.7 1.16.08 1.77 1.19 1.77 1.19 1.03 1.76 2.7 1.25 3.36.96.1-.75.4-1.25.73-1.54-2.55-.29-5.24-1.28-5.24-5.69 0-1.26.45-2.28 1.19-3.09-.12-.29-.52-1.46.11-3.05 0 0 .97-.31 3.18 1.18a11.1 11.1 0 0 1 5.79 0c2.21-1.49 3.18-1.18 3.18-1.18.63 1.59.23 2.76.11 3.05.74.81 1.19 1.83 1.19 3.09 0 4.42-2.69 5.39-5.25 5.68.41.36.78 1.06.78 2.14 0 1.55-.01 2.8-.01 3.18 0 .31.21.68.8.56A11.51 11.51 0 0 0 23.5 12C23.5 5.65 18.35.5 12 .5Z"/></svg>`;
  const dlSvg = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg>`;

  const verText = manifest ? `v${escapeHtml(manifest.versionName)}` : "v2";
  const sizeText = manifest ? `${(manifest.sizeBytes / 1024 / 1024).toFixed(2)} MB` : "";
  const pubDate = manifest ? escapeHtml(String(manifest.publishedAt || "").replace("T", " ").replace(/\.\d+Z$/, " UTC")) : "";

  const releaseSection = manifest
    ? `
      <div class="hero-actions">
        <a class="btn primary" href="${escapeHtml(manifest.apkUrl)}">${dlSvg}<span>Download APK (${verText} · ${sizeText})</span></a>
        <a class="btn ghost" href="${repoUrl}" target="_blank" rel="noopener">${githubSvg}<span>View on GitHub</span></a>
      </div>
      <div class="release-strip">
        <span class="pill-live"><span class="dot"></span>${verText} <span class="dim">(code ${manifest.versionCode})</span></span>
        <span class="dim">Published ${pubDate}</span>
      </div>
      ${manifest.notes ? `<div class="release-note"><span class="note-tag">What's New</span><span>${escapeHtml(manifest.notes)}</span></div>` : ""}
      <div class="hash-row">
        <span class="dim">SHA-256</span>
        <code id="apkSha">${escapeHtml(manifest.sha256)}</code>
        <button class="mini-copy" type="button" onclick="copyText('apkSha', this)">Copy</button>
      </div>
    `
    : `
      <div class="hero-actions">
        <a class="btn ghost" href="${repoUrl}" target="_blank" rel="noopener">${githubSvg}<span>View on GitHub</span></a>
      </div>
      <p class="dim">No release has been published yet.</p>
    `;

  return `<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1" />
  <title>me.things v2 — Autonomous Android AI Agent</title>
  <meta name="description" content="Turn an Android phone into the brain of an autonomous AI robot with zero PC required. Built-in Wireless ADB Easy Setup, ARCore 6-DoF SLAM, USB-Serial/MicroPython/ESP32 flashing, QuickJS + AICore, and unified LAN/Tailscale Remote Web UI." />
  <meta name="theme-color" content="#070a10" />
  <link rel="canonical" href="${escapeHtml(origin)}/" />
  <link rel="icon" type="image/png" sizes="192x192" href="/icons/app-icon-192.png" />
  <link rel="apple-touch-icon" href="/icons/app-icon-192.png" />
  <meta property="og:type" content="website" />
  <meta property="og:site_name" content="me.things" />
  <meta property="og:title" content="me.things v2 — Turn your phone into an autonomous AI robot brain" />
  <meta property="og:description" content="Run Antigravity, Claude Code &amp; Codex (+ on-device AICore) on Android 14+ with Zero-PC Easy Setup, Built-in Wireless ADB, ARCore 6-DoF SLAM, ESP32 flashing, and LAN &amp; Tailscale Remote Web UI." />
  <meta property="og:url" content="${escapeHtml(origin)}/" />
  <meta property="og:image" content="${escapeHtml(origin)}/ogp.png" />
  <meta property="og:image:type" content="image/png" />
  <meta property="og:image:width" content="1200" />
  <meta property="og:image:height" content="630" />
  <meta property="og:image:alt" content="me.things v2 — Antigravity, Claude Code, Codex &amp; AICore on Android" />
  <meta name="twitter:card" content="summary_large_image" />
  <meta name="twitter:title" content="me.things v2 — Turn your phone into an autonomous AI robot brain" />
  <meta name="twitter:description" content="Run Antigravity, Claude Code &amp; Codex (+ on-device AICore) on Android 14+ with Zero-PC Easy Setup, Built-in Wireless ADB, ARCore 6-DoF SLAM, ESP32 flashing, and LAN &amp; Tailscale Remote UI." />
  <meta name="twitter:image" content="${escapeHtml(origin)}/ogp.png" />
  <style>
    :root {
      --bg: #070a10;
      --surface: rgba(15, 21, 33, 0.78);
      --surface-solid: #0f1521;
      --border: rgba(148, 163, 184, 0.16);
      --border-hi: rgba(34, 211, 238, 0.38);
      --text: #eef2f8;
      --muted: #94a3b8;
      --dim: #64748b;
      --cyan: #22d3ee;
      --blue: #3b82f6;
      --emerald: #34d399;
      --amber: #f59e0b;
      --mono: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
    }
    * { box-sizing: border-box; }
    html, body { margin: 0; padding: 0; background: var(--bg); color: var(--text); font-family: system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; -webkit-font-smoothing: antialiased; }
    body {
      background-image:
        radial-gradient(ellipse 80% 50% at 50% -10%, rgba(34, 211, 238, 0.16), transparent 60%),
        radial-gradient(ellipse 60% 40% at 90% 20%, rgba(59, 130, 246, 0.12), transparent 55%),
        linear-gradient(rgba(148, 163, 184, 0.04) 1px, transparent 1px),
        linear-gradient(90deg, rgba(148, 163, 184, 0.04) 1px, transparent 1px);
      background-size: 100% 100%, 100% 100%, 36px 36px, 36px 36px;
      min-height: 100vh;
    }
    a { color: inherit; }
    .wrap { max-width: 860px; margin: 0 auto; padding: 20px 20px 64px; }

    /* Top Nav */
    .nav { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 8px 0 32px; }
    .brand { display: inline-flex; align-items: center; gap: 10px; text-decoration: none; font-weight: 700; font-size: 1.05rem; letter-spacing: -0.02em; }
    .brand-icon {
      width: 32px; height: 32px; border-radius: 9px;
      background: linear-gradient(135deg, rgba(34,211,238,0.22), rgba(59,130,246,0.28));
      border: 1px solid var(--border-hi);
      display: grid; place-items: center; color: var(--cyan);
      box-shadow: 0 0 20px rgba(34, 211, 238, 0.18);
    }
    .ver-chip { font-size: 0.72rem; font-family: var(--mono); color: var(--cyan); background: rgba(34,211,238,0.12); border: 1px solid rgba(34,211,238,0.28); padding: 2px 7px; border-radius: 999px; }
    .nav-links { display: inline-flex; align-items: center; gap: 8px; }
    .nav-link {
      display: inline-flex; align-items: center; gap: 6px; text-decoration: none;
      font-size: 0.84rem; font-weight: 600; color: #cbd5e1;
      padding: 7px 12px; border-radius: 9px; border: 1px solid var(--border);
      background: rgba(15, 21, 33, 0.6); transition: border-color .15s, color .15s, background .15s;
    }
    .nav-link:hover { border-color: var(--border-hi); color: #fff; background: rgba(34,211,238,0.08); }

    /* Hero */
    .hero { text-align: center; padding: 12px 0 28px; }
    .eyebrow {
      display: inline-flex; align-items: center; gap: 8px;
      font-size: 0.78rem; font-family: var(--mono); color: var(--cyan);
      background: rgba(34, 211, 238, 0.08); border: 1px solid rgba(34, 211, 238, 0.24);
      padding: 5px 12px; border-radius: 999px; margin-bottom: 18px;
    }
    h1 {
      margin: 0 0 14px; font-size: clamp(2rem, 5.5vw, 3.1rem); line-height: 1.12; letter-spacing: -0.035em;
      background: linear-gradient(135deg, #ffffff 10%, #a5f3fc 60%, #60a5fa 100%);
      -webkit-background-clip: text; background-clip: text; color: transparent;
    }
    .sub { max-width: 600px; margin: 0 auto 20px; color: var(--muted); font-size: 1rem; line-height: 1.65; }
    .harness-strip { display: flex; flex-wrap: wrap; justify-content: center; gap: 8px; margin: 0 auto 22px; max-width: 680px; }
    .h-badge {
      display: inline-flex; align-items: center; gap: 7px;
      padding: 6px 12px; border-radius: 11px;
      background: rgba(15, 21, 33, 0.88); border: 1px solid rgba(34, 211, 238, 0.30);
      font-size: 0.84rem; font-weight: 650; color: #f1f5f9;
      backdrop-filter: blur(8px);
    }
    .h-badge img { width: 18px; height: 18px; border-radius: 4px; object-fit: contain; display: block; }
    .h-badge.bonus { border-color: rgba(167, 139, 250, 0.42); background: rgba(139, 92, 246, 0.13); color: #ede9fe; }
    .h-badge .btag { font-family: var(--mono); font-size: 0.66rem; text-transform: uppercase; letter-spacing: 0.05em; color: #c4b5fd; background: rgba(139, 92, 246, 0.25); padding: 1px 6px; border-radius: 5px; }
    .hero-actions { display: flex; flex-wrap: wrap; justify-content: center; gap: 10px; margin-bottom: 18px; }
    .btn {
      display: inline-flex; align-items: center; justify-content: center; gap: 8px;
      text-decoration: none; font-weight: 650; font-size: 0.92rem;
      padding: 12px 20px; border-radius: 12px; transition: transform .12s, box-shadow .15s, border-color .15s;
    }
    .btn:active { transform: translateY(1px); }
    .btn.primary {
      background: linear-gradient(135deg, #06b6d4, #2563eb); color: #fff;
      box-shadow: 0 8px 28px rgba(6, 182, 212, 0.30), inset 0 1px 0 rgba(255,255,255,0.22);
    }
    .btn.primary:hover { box-shadow: 0 10px 34px rgba(34, 211, 238, 0.42), inset 0 1px 0 rgba(255,255,255,0.3); }
    .btn.ghost { background: var(--surface); border: 1px solid var(--border); color: var(--text); backdrop-filter: blur(10px); }
    .btn.ghost:hover { border-color: var(--border-hi); background: rgba(34, 211, 238, 0.08); }

    .release-strip { display: inline-flex; flex-wrap: wrap; align-items: center; justify-content: center; gap: 10px; font-size: 0.82rem; margin-bottom: 10px; }
    .pill-live { display: inline-flex; align-items: center; gap: 6px; font-family: var(--mono); color: #e2e8f0; background: rgba(52,211,153,0.10); border: 1px solid rgba(52,211,153,0.28); padding: 3px 10px; border-radius: 999px; }
    .dot { width: 7px; height: 7px; border-radius: 50%; background: var(--emerald); box-shadow: 0 0 8px var(--emerald); }
    .dim { color: var(--dim); }
    .release-note {
      max-width: 660px; margin: 10px auto 0; padding: 10px 14px; border-radius: 10px;
      background: rgba(15, 21, 33, 0.75); border: 1px solid var(--border);
      font-size: 0.85rem; color: #cbd5e1; display: flex; flex-wrap: wrap; align-items: center; justify-content: center; gap: 8px;
    }
    .note-tag { font-family: var(--mono); font-size: 0.72rem; text-transform: uppercase; letter-spacing: 0.05em; color: var(--cyan); background: rgba(34,211,238,0.12); padding: 2px 7px; border-radius: 6px; }
    .hash-row {
      margin: 10px auto 0; max-width: 660px; display: inline-flex; flex-wrap: wrap; align-items: center; justify-content: center; gap: 8px;
      font-size: 0.74rem; font-family: var(--mono); color: var(--dim);
    }
    .hash-row code { background: rgba(15,21,33,0.85); border: 1px solid var(--border); padding: 3px 8px; border-radius: 6px; color: #94a3b8; word-break: break-all; }
    .mini-copy { background: transparent; color: var(--cyan); border: 1px solid rgba(34,211,238,0.3); border-radius: 6px; padding: 2px 8px; font-size: 0.72rem; cursor: pointer; }
    .mini-copy:hover { background: rgba(34,211,238,0.12); }

    /* Interactive Phone Showcase */
    .showcase {
      position: relative;
      margin: 6px 0 28px;
      padding: 28px 20px 26px;
      border-radius: 22px;
      background:
        radial-gradient(ellipse 60% 55% at 28% 50%, rgba(34, 211, 238, 0.13), transparent 70%),
        radial-gradient(ellipse 60% 55% at 72% 50%, rgba(59, 130, 246, 0.14), transparent 70%),
        rgba(11, 16, 26, 0.72);
      border: 1px solid var(--border);
      backdrop-filter: blur(12px);
      overflow: hidden;
    }
    .showcase-head { text-align: center; margin-bottom: 22px; }
    .showcase-head h2 { margin: 2px 0 6px; font-size: 1.25rem; letter-spacing: -0.02em; }
    .showcase-head p { margin: 0; color: var(--muted); font-size: 0.88rem; }
    .phones {
      display: grid;
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 24px;
      align-items: start;
      justify-items: center;
    }
    .phone-col {
      display: flex;
      flex-direction: column;
      align-items: center;
      width: 100%;
      max-width: 292px;
    }
    .phone-frame {
      position: relative;
      width: 100%;
      padding: 10px;
      border-radius: 34px;
      background: linear-gradient(155deg, #273244 0%, #0d121d 48%, #1e293b 100%);
      border: 1px solid rgba(148, 163, 184, 0.28);
      box-shadow:
        0 24px 60px rgba(0, 0, 0, 0.62),
        0 0 0 1px rgba(255, 255, 255, 0.05) inset;
    }
    .phone-punch {
      position: absolute;
      top: 17px;
      left: 50%;
      transform: translateX(-50%);
      width: 10px;
      height: 10px;
      border-radius: 50%;
      background: #020408;
      border: 1px solid rgba(255, 255, 255, 0.08);
      z-index: 3;
      pointer-events: none;
    }
    .phone-screen {
      position: relative;
      width: 100%;
      height: 550px;
      border-radius: 25px;
      overflow: hidden;
      background: #0b0e14;
      cursor: zoom-in;
    }
    .phone-screen.scrollable {
      overflow-y: auto;
      cursor: ns-resize;
      scrollbar-width: thin;
      scrollbar-color: rgba(34, 211, 238, 0.45) transparent;
    }
    .phone-screen.scrollable::-webkit-scrollbar { width: 5px; }
    .phone-screen.scrollable::-webkit-scrollbar-thumb { background: rgba(34, 211, 238, 0.42); border-radius: 99px; }
    .phone-screen img {
      width: 100%;
      height: auto;
      display: block;
    }
    .scroll-hint {
      position: absolute;
      bottom: 12px;
      left: 50%;
      transform: translateX(-50%);
      z-index: 4;
      pointer-events: none;
      font-family: var(--mono);
      font-size: 0.7rem;
      font-weight: 600;
      color: #e0f2fe;
      background: rgba(7, 10, 16, 0.84);
      border: 1px solid rgba(34, 211, 238, 0.42);
      padding: 4px 11px;
      border-radius: 999px;
      box-shadow: 0 6px 18px rgba(0, 0, 0, 0.5);
      transition: opacity .25s ease;
    }
    .phone-cap {
      margin-top: 14px;
      text-align: center;
    }
    .phone-cap strong { display: block; font-size: 0.94rem; color: #f8fafc; margin-bottom: 3px; }
    .phone-cap span { font-size: 0.8rem; color: var(--muted); line-height: 1.45; display: block; }

    /* Lightbox */
    .lb {
      position: fixed;
      inset: 0;
      z-index: 90;
      background: rgba(4, 6, 11, 0.9);
      backdrop-filter: blur(8px);
      display: none;
      align-items: center;
      justify-content: center;
      padding: 20px;
      cursor: zoom-out;
    }
    .lb.open { display: flex; }
    .lb-inner {
      max-height: 92vh;
      max-width: 92vw;
      overflow-y: auto;
      border-radius: 16px;
      border: 1px solid var(--border-hi);
      box-shadow: 0 24px 70px rgba(0, 0, 0, 0.7);
    }
    .lb-inner img { display: block; max-width: 440px; width: 100%; height: auto; }

    /* Glass Cards */
    .card {
      background: var(--surface); border: 1px solid var(--border); border-radius: 16px;
      padding: 22px; margin-bottom: 18px; backdrop-filter: blur(12px);
      box-shadow: 0 12px 36px rgba(0, 0, 0, 0.28);
    }
    .card-hi { border-color: var(--border-hi); box-shadow: 0 14px 40px rgba(6, 182, 212, 0.12); }
    .sec-kicker { font-family: var(--mono); font-size: 0.72rem; text-transform: uppercase; letter-spacing: 0.08em; color: var(--cyan); margin-bottom: 4px; }
    .card h2, .card h3 { margin: 0 0 8px; font-size: 1.15rem; letter-spacing: -0.015em; }
    .meta { color: var(--muted); font-size: 0.88rem; line-height: 1.6; margin: 0 0 14px; }

    /* Terminal Tabs */
    .term-shell { background: #05080f; border: 1px solid rgba(148,163,184,0.2); border-radius: 12px; overflow: hidden; margin-bottom: 14px; }
    .term-bar { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 8px 12px; background: rgba(30, 41, 59, 0.55); border-bottom: 1px solid var(--border); }
    .term-dots { display: inline-flex; gap: 6px; }
    .term-dots i { width: 10px; height: 10px; border-radius: 50%; display: block; background: #334155; }
    .term-dots i:nth-child(1) { background: #ef4444; opacity: 0.75; }
    .term-dots i:nth-child(2) { background: #f59e0b; opacity: 0.75; }
    .term-dots i:nth-child(3) { background: #10b981; opacity: 0.75; }
    .os-tabs { display: inline-flex; gap: 4px; background: rgba(7, 10, 16, 0.7); padding: 3px; border-radius: 8px; }
    .os-tab {
      background: transparent; border: none; color: var(--muted); font-size: 0.78rem; font-weight: 600;
      padding: 5px 11px; border-radius: 6px; cursor: pointer; transition: all .15s;
    }
    .os-tab.active { background: rgba(34, 211, 238, 0.16); color: var(--cyan); }
    .term-body { display: flex; align-items: center; gap: 10px; padding: 14px 14px; }
    .term-prompt { color: var(--emerald); font-family: var(--mono); font-size: 0.9rem; user-select: none; }
    .term-code { flex: 1; margin: 0; font-family: var(--mono); font-size: 0.88rem; color: #f8fafc; overflow-x: auto; white-space: pre; }
    .copy-btn {
      background: rgba(34, 211, 238, 0.14); color: var(--cyan); border: 1px solid rgba(34, 211, 238, 0.35);
      border-radius: 8px; padding: 7px 14px; font-size: 0.8rem; font-weight: 650; cursor: pointer; flex-shrink: 0;
    }
    .copy-btn:hover { background: rgba(34, 211, 238, 0.24); }

    .steps { color: #cbd5e1; font-size: 0.88rem; line-height: 1.65; padding-left: 20px; margin: 8px 0 0; }
    .steps li { margin-bottom: 6px; }
    code { font-family: var(--mono); background: rgba(7, 10, 16, 0.85); border: 1px solid rgba(148,163,184,0.14); padding: 2px 6px; border-radius: 5px; font-size: 0.83em; color: #a5f3fc; }

    /* Features Grid */
    .feat-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 14px; margin-bottom: 18px; }
    .feat { background: var(--surface); border: 1px solid var(--border); border-radius: 14px; padding: 18px; }
    .feat-icon { font-size: 1.25rem; margin-bottom: 8px; display: inline-block; }
    .feat h3 { margin: 0 0 6px; font-size: 0.96rem; color: #f1f5f9; }
    .feat p { margin: 0; font-size: 0.83rem; color: var(--muted); line-height: 1.55; }

    /* Two-column utility row */
    .util-row { display: grid; grid-template-columns: 1fr; gap: 14px; }
    .url-bar { display: flex; align-items: center; gap: 8px; background: #05080f; border: 1px solid var(--border); border-radius: 10px; padding: 10px 12px; }
    .url-bar code { flex: 1; border: none; background: transparent; padding: 0; font-size: 0.88rem; color: #e2e8f0; }

    details.trouble { background: var(--surface); border: 1px solid var(--border); border-radius: 14px; padding: 14px 18px; }
    details.trouble summary { cursor: pointer; font-weight: 650; font-size: 0.92rem; color: #e2e8f0; list-style: none; display: flex; align-items: center; justify-content: space-between; }
    details.trouble summary::-webkit-details-marker { display: none; }
    details.trouble summary::after { content: "+"; font-family: var(--mono); color: var(--cyan); font-size: 1.1rem; }
    details.trouble[open] summary::after { content: "−"; }
    details.trouble[open] summary { margin-bottom: 10px; }

    /* Footer */
    .footer {
      margin-top: 32px; padding-top: 20px; border-top: 1px solid var(--border);
      display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px;
      font-size: 0.82rem; color: var(--dim);
    }
    .footer-links { display: inline-flex; gap: 16px; align-items: center; }
    .footer a { text-decoration: none; color: var(--muted); display: inline-flex; align-items: center; gap: 5px; }
    .footer a:hover { color: var(--cyan); }

    @media (max-width: 640px) {
      .phones { grid-template-columns: 1fr; }
      .phone-screen { height: 520px; }
      .feat-grid { grid-template-columns: 1fr; }
      .term-body { flex-wrap: wrap; }
      .copy-btn { width: 100%; }
    }
  </style>
</head>
<body>
  <div class="wrap">
    <nav class="nav">
      <a class="brand" href="/">
        <span class="brand-icon" style="overflow:hidden;padding:0;background:#0b0e14">
          <img src="/icons/app-icon-192.png" alt="me.things" style="width:100%;height:100%;object-fit:cover;display:block" />
        </span>
        <span>me.things</span>
        <span class="ver-chip">${verText}</span>
      </a>
      <div class="nav-links">
        <a class="nav-link" href="/latest.json">latest.json</a>
        <a class="nav-link" href="${repoUrl}" target="_blank" rel="noopener">${githubSvg}<span>GitHub</span></a>
      </div>
    </nav>

    <header class="hero">
      <div class="eyebrow">Android 14+ · 16KB Aligned · Zero-PC Autonomous AI Agent</div>
      <h1>Turn your phone into an autonomous AI robot brain.</h1>
      <p class="sub">
        Built-in Wireless ADB Easy Setup, ARCore 6-DoF SLAM, USB-Serial &amp; on-device ESP32/M5Stack flashing, QuickJS + Android AICore, and unified LAN / Tailscale Remote Web UI — all in one Android app.
      </p>
      <div class="harness-strip" aria-label="Supported AI Harnesses">
        <span class="h-badge"><img src="/icons/agy.png" alt="" />Antigravity</span>
        <span class="h-badge"><img src="/icons/claude.png" alt="" />Claude Code</span>
        <span class="h-badge"><img src="/icons/codex.png" alt="" />Codex</span>
        <span class="h-badge bonus">
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M12 2L14.6 9.4L22 12L14.6 14.6L12 22L9.4 14.6L2 12L9.4 9.4L12 2Z" fill="url(#gemNav)"/><defs><linearGradient id="gemNav" x1="2" y1="2" x2="22" y2="22"><stop stop-color="#38bdf8"/><stop offset="1" stop-color="#a78bfa"/></linearGradient></defs></svg>
          AICore <span class="btag">Bonus</span>
        </span>
      </div>
      ${releaseSection}
    </header>

    <section class="showcase" aria-label="On-device Screenshots">
      <div class="showcase-head">
        <div class="sec-kicker">Running Live on Pixel 9a</div>
        <h2>See me.things v2 in Action</h2>
        <p>Real unedited screenshots — real-time hardware &amp; sensor inspection on the left, full Zero-PC Control Center on the right (scroll inside!).</p>
      </div>
      <div class="phones">
        <div class="phone-col">
          <div class="phone-frame">
            <div class="phone-punch"></div>
            <div class="phone-screen" onclick="openLb('/screenshots/agent.jpg')" title="Click to enlarge">
              <img src="/screenshots/agent.jpg" alt="me.things v2 Agent Chat inspecting USB hardware and Android sensors" loading="lazy" />
            </div>
          </div>
          <div class="phone-cap">
            <strong>Live AI Agent Chat</strong>
            <span>Antigravity inspecting USB-C ESP32 hardware &amp; live sensors via local MCP with Markdown tables.</span>
          </div>
        </div>
        <div class="phone-col">
          <div class="phone-frame">
            <div class="phone-punch"></div>
            <div class="phone-screen scrollable" id="settingsPhone" onscroll="hideScrollHint()" title="Scroll inside to explore all settings">
              <img src="/screenshots/settings.jpg" alt="me.things v2 Settings: Remote Web UI, Built-in Wireless ADB, Linux Terminal AVF, Harnesses, Permissions, OTA" loading="lazy" />
              <div class="scroll-hint" id="scrollHint">Scroll inside ↕</div>
            </div>
          </div>
          <div class="phone-cap">
            <strong>Zero-PC Control Center</strong>
            <span>LAN &amp; Tailscale, Built-in Wireless ADB, Linux Terminal / Termux, CLI Harnesses, Permissions &amp; Self-OTA.</span>
          </div>
        </div>
      </div>
    </section>

    <section class="card card-hi">
      <div class="sec-kicker">Quick Start · Zero-PC Recommended</div>
      <h2>4-Step In-App Easy Setup (No PC or Shizuku Needed)</h2>
      <p class="meta">Download and install the APK directly on your Android 14+ phone, open <b>me.things v2</b>, and tap <b>Easy Setup</b> on the Agent screen:</p>
      <ol class="steps">
        <li><b>Built-in Wireless ADB:</b> Pair once with Android Wireless Debugging via notification inline-reply (standalone SPAKE2 + TLS 1.3 — no PC, no Shizuku).</li>
        <li><b>Environment &amp; AI Harnesses:</b> Pick <b>Termux (Ubuntu)</b> or <b>Android Linux Terminal (AVF)</b> (shown automatically on AVF-capable devices) and select one or more harnesses (<b>Antigravity CLI</b>, <b>Claude Code</b>, <b>OpenAI Codex</b>).</li>
        <li><b>Auto-Install &amp; Permissions:</b> Automatically grants all Android permissions, Accessibility, Notification access, battery whitelist, Phantom Process Killer fix, installs Termux + Ubuntu (or connects Linux Terminal), and installs your selected CLIs.</li>
        <li><b>Sign In &amp; Go:</b> Sign in to at least one AI harness right inside the wizard and start controlling your phone or robot immediately.</li>
      </ol>
    </section>

    <section class="feat-grid">
      <div class="feat">
        <span class="feat-icon">⚡</span>
        <h3>Built-in Wireless ADB &amp; Self-OTA</h3>
        <p>Standalone on-device <code>uid=2000</code> Wireless ADB (no Shizuku) powers 1-tap Zero-PC setup and SHA-256 verified silent self-updates with automatic app relaunch.</p>
      </div>
      <div class="feat">
        <span class="feat-icon">🗺️</span>
        <h3>ARCore 6-DoF SLAM &amp; Submaps</h3>
        <p>Real-time 2D occupancy grids, geo-tagged photo keyframes, correlative scan matching, and deferred SE(2) submap merging.</p>
      </div>
      <div class="feat">
        <span class="feat-icon">🔌</span>
        <h3>USB-Serial, MicroPython &amp; ESP32 Flashing</h3>
        <p>Direct M5Stack / ESP32 serial, 20Hz PID driving, MicroPython REPL, plus a loopback RFC2217 bridge to compile &amp; flash Arduino C++ firmware right from the phone.</p>
      </div>
      <div class="feat">
        <span class="feat-icon">🌐</span>
        <h3>Unified LAN &amp; Tailscale Remote UI</h3>
        <p>Two-pane EN/JA dashboard with QR pairing, live interactive SLAM map, file browser, code viewer, and userspace Tailscale HTTPS (no VPN slot consumed).</p>
      </div>
      <div class="feat">
        <span class="feat-icon">🐧</span>
        <h3>Termux (Ubuntu) &amp; Linux Terminal (AVF)</h3>
        <p>Run Antigravity CLI, Claude Code, or OpenAI Codex in Termux Ubuntu or Android Linux Terminal, wired automatically to the phone's local MCP server.</p>
      </div>
      <div class="feat">
        <span class="feat-icon">🧠</span>
        <h3>QuickJS Runtime &amp; Android AICore</h3>
        <p>On-device ES2023+ autonomous scripts with native Bitmap CV, parallel vision callbacks, and optional offline Gemini Nano inference via Android AICore.</p>
      </div>
    </section>

    <section class="util-row">
      <details class="trouble">
        <summary>Optional: One-Command Auto-Installer via ADB from a PC (Windows / macOS / Linux)</summary>
        <p class="meta" style="margin-top:4px">Prefer provisioning from a PC (or bypassing Play Protect browser sideload warnings)? Enable <b>USB Debugging</b> or <b>Wireless Debugging</b>, connect your phone, and run:</p>
        <div class="term-shell">
          <div class="term-bar">
            <span class="term-dots"><i></i><i></i><i></i></span>
            <div class="os-tabs" role="tablist">
              <button class="os-tab active" type="button" data-os="win" onclick="switchOs('win')">Windows (PowerShell)</button>
              <button class="os-tab" type="button" data-os="unix" onclick="switchOs('unix')">macOS / Linux</button>
            </div>
          </div>
          <div class="term-body">
            <span class="term-prompt" id="termPrompt">PS&gt;</span>
            <pre class="term-code" id="installCmd">irm ${escapeHtml(origin)}/install.ps1 | iex</pre>
            <button class="copy-btn" type="button" onclick="copyText('installCmd', this)">Copy</button>
          </div>
        </div>
        <ol class="steps">
          <li>Downloads, verifies (SHA-256), and installs the latest <b>me.things v2</b> APK and official GitHub <b>Termux (arm64)</b> (no Shizuku needed).</li>
          <li>Grants restricted settings, Accessibility, Notification access, Camera/Location permissions, battery whitelist, and disables Android's Phantom Process Killer.</li>
          <li>Configures <code>allow-external-apps=true</code> in Termux, builds <b>Ubuntu arm64</b>, and pre-installs <b>Tailscale</b> binaries.</li>
        </ol>
        <p class="meta" style="margin:10px 0 0;font-size:0.8rem">Multiple devices? Pick one interactively or pass <code>$env:ADB_SERIAL="&lt;id&gt;"</code> (PowerShell) / <code>bash -s -- &lt;id&gt;</code> (macOS/Linux).</p>
        ${manifest ? `<p class="meta" style="margin:6px 0 0;font-size:0.8rem">Manual APK-only install: <code>adb install -r -g methings-v2-${escapeHtml(manifest.versionName)}.apk</code></p>` : ""}
      </details>

      <details class="trouble">
        <summary>Blocked by Play Protect or Restricted Settings?</summary>
        <ol class="steps">
          <li>If an install warning appears, tap <b>More details</b> &rarr; <b>Install anyway</b>.</li>
          <li>If Android Advanced Protection / Play Protect blocks sideloading, check <b>Google Play Store &rarr; Profile &rarr; Play Protect &rarr; Settings</b>, or use the optional <b>One-Command Auto-Installer via ADB from a PC</b> above.</li>
          <li>If Accessibility or Notification access is greyed out after installing, pairing <b>Built-in Wireless ADB</b> in Easy Setup grants them automatically — or open <b>Android Settings &rarr; Apps &rarr; me.things v2 &rarr; &#8942; &rarr; Allow restricted settings</b>.</li>
        </ol>
      </details>
    </section>

    <footer class="footer">
      <span>me.things v2 &middot; Built for Autonomous Edge AI</span>
      <div class="footer-links">
        <a href="${repoUrl}" target="_blank" rel="noopener">${githubSvg}<span>espresso3389/methings</span></a>
        <a href="/latest.json">latest.json</a>
        <a href="/install.ps1">install.ps1</a>
        <a href="/install.sh">install.sh</a>
      </div>
    </footer>
  </div>

  <div class="lb" id="lb" onclick="closeLb()">
    <div class="lb-inner"><img id="lbImg" alt="Screenshot preview" /></div>
  </div>

  <script>
    function openLb(src) {
      document.getElementById('lbImg').src = src;
      document.getElementById('lb').classList.add('open');
    }
    function closeLb() {
      document.getElementById('lb').classList.remove('open');
    }
    function hideScrollHint() {
      const h = document.getElementById('scrollHint');
      if (h) h.style.opacity = '0';
    }
    const CMDS = {
      win: { prompt: 'PS>', cmd: 'irm ${escapeHtml(origin)}/install.ps1 | iex' },
      unix: { prompt: '$', cmd: 'curl -fsSL ${escapeHtml(origin)}/install.sh | bash' }
    };
    function switchOs(os) {
      const cfg = CMDS[os] || CMDS.win;
      document.getElementById('termPrompt').textContent = cfg.prompt;
      document.getElementById('installCmd').textContent = cfg.cmd;
      document.querySelectorAll('.os-tab').forEach((b) => {
        b.classList.toggle('active', b.dataset.os === os);
      });
    }
    if (/Mac|Linux/i.test(navigator.platform || navigator.userAgent) && !/Win/i.test(navigator.platform || '')) {
      switchOs('unix');
    }
    function copyText(id, btn) {
      const el = document.getElementById(id);
      if (!el || !navigator.clipboard) return;
      navigator.clipboard.writeText(el.textContent.trim()).then(() => {
        const orig = btn.textContent;
        btn.textContent = '✓ Copied';
        setTimeout(() => { btn.textContent = orig; }, 1500);
      }).catch(() => {});
    }
  </script>
</body>
</html>`;
}

// ============================================================================
// Android Native Remote Relay / Rescue Bridge (Cloudflare Durable Objects)
// ============================================================================

async function handleRelayRoute(request, url, env) {
  if (!env.RELAY_DO) {
    return jsonResponse({ error: "relay_not_configured" }, 503);
  }
  // /r/<sid> or /r/<sid>/...
  const rest = url.pathname.slice(3); // after "/r/"
  const slashIdx = rest.indexOf("/");
  const sid = (slashIdx === -1 ? rest : rest.slice(0, slashIdx)).trim();
  if (!sid || !/^[a-zA-Z0-9_-]{8,48}$/.test(sid)) {
    return jsonResponse({ error: "invalid_session_id" }, 400);
  }
  const id = env.RELAY_DO.idFromName(sid);
  const stub = env.RELAY_DO.get(id);
  return stub.fetch(request);
}

function bytesToBase64(bytes) {
  let bin = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    bin += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(bin);
}

function base64ToBytes(b64) {
  if (!b64) return new Uint8Array(0);
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

function parseCookieValue(cookieHeader, name) {
  if (!cookieHeader) return "";
  const parts = cookieHeader.split(";");
  for (const p of parts) {
    const idx = p.indexOf("=");
    if (idx === -1) continue;
    if (p.slice(0, idx).trim() === name) {
      return decodeURIComponent(p.slice(idx + 1).trim());
    }
  }
  return "";
}

export class RelaySession {
  constructor(state, env) {
    this.state = state;
    this.env = env;
    this.deviceWs = null;
    this.deviceKey = "";
    this.clientKey = "";
    this.reqSeq = 0;
    this.pending = new Map();
  }

  async fetch(request) {
    const url = new URL(request.url);
    const rest = url.pathname.slice(3); // after "/r/"
    const slashIdx = rest.indexOf("/");
    const sid = slashIdx === -1 ? rest : rest.slice(0, slashIdx);
    const subPath = slashIdx === -1 ? "/" : (rest.slice(slashIdx) || "/");

    // 1) Device WebSocket uplink: GET /r/<sid>/ws?dk=...&ck=...
    if (subPath === "/ws" && (request.headers.get("upgrade") || "").toLowerCase() === "websocket") {
      const dk = (url.searchParams.get("dk") || "").trim();
      const ck = (url.searchParams.get("ck") || "").trim();
      if (dk.length < 16 || ck.length < 16) {
        return jsonResponse({ error: "missing_keys" }, 400);
      }
      if (this.deviceWs && this.deviceKey && this.deviceKey !== dk) {
        return jsonResponse({ error: "session_in_use" }, 409);
      }
      if (this.deviceWs) {
        try { this.deviceWs.close(1000, "replaced"); } catch (_) {}
      }
      const pair = new WebSocketPair();
      const client = pair[0];
      const server = pair[1];
      server.accept();
      this.deviceWs = server;
      this.deviceKey = dk;
      this.clientKey = ck;

      server.addEventListener("message", (ev) => {
        try {
          const msg = JSON.parse(typeof ev.data === "string" ? ev.data : "");
          if (msg.type === "ping") {
            server.send(JSON.stringify({ type: "pong", ts: Date.now() }));
            return;
          }
          if (msg.type === "http_res" && msg.id && this.pending.has(msg.id)) {
            const p = this.pending.get(msg.id);
            this.pending.delete(msg.id);
            clearTimeout(p.timer);
            p.resolve(msg);
          }
        } catch (_) {}
      });

      const cleanup = () => {
        if (this.deviceWs === server) {
          this.deviceWs = null;
        }
        for (const [id, p] of this.pending.entries()) {
          clearTimeout(p.timer);
          p.reject(new Error("device_disconnected"));
          this.pending.delete(id);
        }
      };
      server.addEventListener("close", cleanup);
      server.addEventListener("error", cleanup);

      return new Response(null, { status: 101, webSocket: client });
    }

    // 2) Client HTTP request proxied over WebSocket to Android localhost:33390
    if (!this.deviceWs || !this.clientKey) {
      return jsonResponse({ error: "device_offline", message: "Device relay is not connected or has expired." }, 503);
    }

    const qKey = (url.searchParams.get("k") || "").trim();
    const hKey = (request.headers.get("x-relay-key") || "").trim();
    const cKey = parseCookieValue(request.headers.get("cookie") || "", "mt_relay_k");
    const providedKey = qKey || hKey || cKey;
    if (!providedKey || providedKey !== this.clientKey) {
      return jsonResponse({ error: "unauthorized_relay_key" }, 401);
    }

    // Ensure /r/<sid> without trailing slash redirects to /r/<sid>/ so relative paths work cleanly
    if (slashIdx === -1 && request.method === "GET") {
      const redir = new URL(request.url);
      redir.pathname = `/r/${sid}/`;
      return Response.redirect(redir.toString(), 302);
    }

    // Strip relay's own `k` param before forwarding query to local server
    const fwdParams = new URLSearchParams(url.searchParams);
    fwdParams.delete("k");
    const fwdQuery = fwdParams.toString();

    const fwdHeaders = {};
    for (const [k, v] of request.headers.entries()) {
      const lk = k.toLowerCase();
      if (["host", "cf-connecting-ip", "cf-ipcountry", "cf-ray", "cf-visitor", "x-forwarded-proto", "x-real-ip", "x-relay-key", "accept-encoding"].includes(lk)) {
        continue;
      }
      fwdHeaders[lk] = v;
    }

    let bodyB64 = "";
    if (request.method !== "GET" && request.method !== "HEAD") {
      const buf = new Uint8Array(await request.arrayBuffer());
      if (buf.length > 8 * 1024 * 1024) {
        return jsonResponse({ error: "payload_too_large" }, 413);
      }
      if (buf.length > 0) bodyB64 = bytesToBase64(buf);
    }

    const reqId = `r${++this.reqSeq}_${Date.now()}`;
    const resMsg = await new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(reqId);
        reject(new Error("relay_timeout"));
      }, 60_000);
      this.pending.set(reqId, { resolve, reject, timer });
      try {
        this.deviceWs.send(JSON.stringify({
          type: "http_req",
          id: reqId,
          method: request.method,
          path: subPath,
          query: fwdQuery,
          headers: fwdHeaders,
          body_b64: bodyB64,
        }));
      } catch (e) {
        clearTimeout(timer);
        this.pending.delete(reqId);
        reject(e);
      }
    }).catch((err) => ({
      status: 502,
      headers: { "content-type": "application/json; charset=utf-8" },
      body_b64: bytesToBase64(new TextEncoder().encode(JSON.stringify({ error: err.message || "relay_error" }))),
    }));

    const outHeaders = new Headers();
    const rawHeaders = resMsg.headers || {};
    for (const [k, v] of Object.entries(rawHeaders)) {
      const lk = k.toLowerCase();
      if (lk === "content-length" || lk === "transfer-encoding" || lk === "connection") continue;
      if (lk === "set-cookie") {
        const list = Array.isArray(v) ? v : [v];
        for (const sc of list) {
          outHeaders.append("set-cookie", String(sc).replace(/Path=\//i, `Path=/r/${sid}/`));
        }
      } else {
        outHeaders.set(k, String(v));
      }
    }
    if (qKey && qKey === this.clientKey) {
      outHeaders.append("set-cookie", `mt_relay_k=${encodeURIComponent(this.clientKey)}; Path=/r/${sid}/; HttpOnly; Secure; SameSite=Lax`);
    }
    outHeaders.set("cache-control", "no-store");

    let bodyBytes = base64ToBytes(resMsg.body_b64 || "");
    const ct = (outHeaders.get("content-type") || "").toLowerCase();
    if (ct.includes("text/html") && bodyBytes.length > 0) {
      const prefix = `/r/${sid}`;
      const patchScript = `<script>(function(){var P=${JSON.stringify(prefix)};function rw(u){if(typeof u==='string'&&u.startsWith('/')&&!u.startsWith('//')&&!u.startsWith(P+'/')){return P+u;}return u;}var of=window.fetch;window.fetch=function(i,init){if(typeof i==='string')i=rw(i);else if(i&&i.url){try{var nu=new URL(i.url);if(nu.origin===location.origin&&nu.pathname.startsWith('/')&&!nu.pathname.startsWith(P+'/')){i=new Request(P+nu.pathname+nu.search,i);}}catch(_){}}return of.call(this,i,init);};if(window.EventSource){var OE=window.EventSource;window.EventSource=function(u,c){return new OE(rw(u),c);};window.EventSource.prototype=OE.prototype;}var mo=new MutationObserver(function(ms){ms.forEach(function(m){m.addedNodes&&m.addedNodes.forEach(function(n){if(n.nodeType!==1)return;if(n.tagName==='IMG'&&n.getAttribute('src'))n.setAttribute('src',rw(n.getAttribute('src')));n.querySelectorAll&&n.querySelectorAll('img[src^="/"]').forEach(function(im){im.setAttribute('src',rw(im.getAttribute('src')));});});});});mo.observe(document.documentElement,{childList:true,subtree:true});})();</script>`;
      let html = new TextDecoder().decode(bodyBytes);
      const headIdx = html.indexOf("<head>");
      if (headIdx !== -1) {
        html = html.slice(0, headIdx + 6) + patchScript + html.slice(headIdx + 6);
      } else {
        html = patchScript + html;
      }
      bodyBytes = new TextEncoder().encode(html);
    }

    return new Response(request.method === "HEAD" ? null : bodyBytes, {
      status: Number(resMsg.status || 200),
      headers: outHeaders,
    });
  }
}
