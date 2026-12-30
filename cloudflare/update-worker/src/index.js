/**
 * Cloudflare Worker + Workers KV (chunked) release host for me.things v2.
 *
 * Routes:
 *   GET  /                            -> Mobile-friendly download & release notes page
 *   GET  /architecture.svg            -> System architecture SVG diagram
 *   GET  /install.ps1                 -> Windows PowerShell ADB auto-installer
 *   GET  /install.sh                  -> macOS / Linux ADB auto-installer
 *   GET  /latest.json                 -> Update manifest for the Android in-app updater
 *   GET  /bootstrap.json              -> Manifest of the separately released bootstrap app
 *   GET  /releases/<filename>         -> Streams chunked APK from Workers KV
 *   GET  /.well-known/assetlinks.json -> Verified Android App Links for me.me QR pairing
 *   GET  /m/pair                      -> me.me QR App Link fallback page
 *   *    /r/<sid>/*                   -> Zero-Knowledge E2EE Remote Relay (DO Hibernation)
 *   POST /r/<sid>/notify/token        -> Mint HMAC-signed mt1 push-wakeup token (deviceKey auth)
 *   POST /webhook/github              -> Verified GitHub webhook -> Signal-only wakeup to DO
 *   GET  /e2ee-agent.md, /llms.txt    -> Agent-readable E2EE protocol & project overview
 *   PUT  /admin/publish-chunk         -> Uploads a single binary chunk (?filename=...&index=0)
 *   POST /admin/publish-commit        -> Finalizes release metadata & updates latest.json, or
 *                                    bootstrap.json for methings-bootstrap-*.apk
 */

import { DurableObject } from "cloudflare:workers";
import installPs1 from "./generated/install.ps1";
import installSh from "./generated/install.sh";
import architectureSvg from "./generated/architecture.svg";
import ogpPng from "./assets/ogp.png";
import iconAgy from "./assets/icons/agy.png";
import iconClaude from "./assets/icons/claude.png";
import iconCodex from "./assets/icons/codex.png";
import iconApp from "./assets/icons/app-icon-192.png";
import shotAgent from "./assets/screenshots/agent.jpg";
import shotSettings from "./assets/screenshots/settings.jpg";
import shotDesktop from "./assets/screenshots/desktop_remote.jpg";

const ICONS = {
  "/icons/agy.png": iconAgy,
  "/icons/claude.png": iconClaude,
  "/icons/codex.png": iconCodex,
  "/icons/app-icon-192.png": iconApp,
};

const SCREENSHOTS = {
  "/screenshots/agent.jpg": shotAgent,
  "/screenshots/settings.jpg": shotSettings,
  "/screenshots/desktop_remote.jpg": shotDesktop,
};

const FAVICON_SVG = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 32 32"><defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0%" stop-color="#06b6d4"/><stop offset="100%" stop-color="#2563eb"/></linearGradient></defs><rect width="32" height="32" rx="8" fill="#070a10"/><rect x="1.5" y="1.5" width="29" height="29" rx="7" fill="url(#g)" fill-opacity="0.22" stroke="#22d3ee" stroke-opacity="0.55" stroke-width="1.5"/><rect x="7" y="7" width="18" height="18" rx="4.5" fill="none" stroke="#22d3ee" stroke-width="2"/><circle cx="13" cy="14" r="1.5" fill="#22d3ee"/><circle cx="19" cy="14" r="1.5" fill="#22d3ee"/><path d="M12.5 19.5c1.8 1.2 5.2 1.2 7 0" fill="none" stroke="#22d3ee" stroke-width="2" stroke-linecap="round"/></svg>`;

const LATEST_KEY = "latest.json";
const BOOTSTRAP_KEY = "bootstrap.json";
const BOOTSTRAP_PREFIX = "methings-bootstrap-";
const CANONICAL_HOST = "methings.org";
const CANONICAL_ORIGIN = `https://${CANONICAL_HOST}`;

const ROBOTS_TXT = `User-agent: *
Allow: /
Disallow: /r/
Disallow: /m/
Disallow: /admin/
Disallow: /webhook/
Sitemap: ${CANONICAL_ORIGIN}/sitemap.xml
`;

const SITEMAP_XML = `<?xml version="1.0" encoding="UTF-8"?>
<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
  <url>
    <loc>${CANONICAL_ORIGIN}/</loc>
  </url>
</urlset>
`;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;

    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: corsHeaders() });
    }

    // Canonical host + HTTPS redirect (prevents www.methings.org / http:// duplicate indexing)
    if (
      url.hostname === `www.${CANONICAL_HOST}` ||
      (url.hostname === CANONICAL_HOST && url.protocol === "http:")
    ) {
      const status = (request.method === "GET" || request.method === "HEAD") ? 301 : 308;
      return Response.redirect(`${CANONICAL_ORIGIN}${path}${url.search}`, status);
    }

    if ((request.method === "GET" || request.method === "HEAD") && path === "/robots.txt") {
      return new Response(request.method === "HEAD" ? null : ROBOTS_TXT, {
        status: 200,
        headers: {
          "content-type": "text/plain; charset=utf-8",
          "cache-control": "public, max-age=86400",
        },
      });
    }

    if ((request.method === "GET" || request.method === "HEAD") && path === "/sitemap.xml") {
      return new Response(request.method === "HEAD" ? null : SITEMAP_XML, {
        status: 200,
        headers: {
          "content-type": "application/xml; charset=utf-8",
          "cache-control": "public, max-age=86400",
        },
      });
    }

    if ((request.method === "GET" || request.method === "HEAD") && path === "/") {
      return handleLandingPage(request, url, env);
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

    if ((request.method === "GET" || request.method === "HEAD") && path === "/architecture.svg") {
      return new Response(request.method === "HEAD" ? null : architectureSvg, {
        status: 200,
        headers: {
          "content-type": "image/svg+xml; charset=utf-8",
          "cache-control": "public, max-age=86400",
          ...corsHeaders(),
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

    if (request.method === "GET" && path === "/e2ee-agent.md") {
      return new Response(renderE2eeAgentGuideMd(url.origin, "<sid>"), {
        status: 200,
        headers: {
          "content-type": "text/markdown; charset=utf-8",
          "cache-control": "public, max-age=300",
          ...corsHeaders(),
        },
      });
    }

    if (request.method === "GET" && path === "/llms.txt") {
      return new Response(renderLlmsTxt(url.origin), {
        status: 200,
        headers: {
          "content-type": "text/markdown; charset=utf-8",
          "cache-control": "public, max-age=300",
          ...corsHeaders(),
        },
      });
    }

    if (request.method === "GET" && path === "/latest.json") {
      return handleLatestJson(env);
    }

    if (request.method === "GET" && path === "/bootstrap.json") {
      const manifest = await readManifest(env, BOOTSTRAP_KEY);
      // The publisher relies on this error to tell an empty slot from a Worker without this route.
      return manifest
        ? jsonResponse(manifest, 200, { "cache-control": "no-cache" })
        : jsonResponse({ error: "no_bootstrap_published" }, 404);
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

    if (request.method === "POST" && path === "/webhook/github") {
      return handleGitHubWebhook(request, env);
    }

    if (path.startsWith("/r/")) {
      return handleRelayRoute(request, url, env);
    }

    if ((request.method === "GET" || request.method === "HEAD") && path === "/.well-known/assetlinks.json") {
      const assetLinks = [
        {
          relation: ["delegate_permission/common.handle_all_urls"],
          target: {
            namespace: "android_app",
            package_name: "jp.espresso3389.methings.v2",
            sha256_cert_fingerprints: [
              "15:4C:02:4B:13:74:C2:DA:55:B3:DF:A4:FD:7D:57:B9:A0:5A:44:ED:46:97:7B:4C:0B:B1:04:71:E0:CD:62:4F",
            ],
          },
        },
      ];
      return new Response(request.method === "HEAD" ? null : JSON.stringify(assetLinks, null, 2), {
        status: 200,
        headers: {
          "content-type": "application/json; charset=utf-8",
          "cache-control": "public, max-age=300",
          ...corsHeaders(),
        },
      });
    }

    if ((request.method === "GET" || request.method === "HEAD") && (path === "/m/pair" || path === "/m/pair/")) {
      return new Response(request.method === "HEAD" ? null : renderPeerPairHandoffHtml(url.origin), {
        status: 200,
        headers: {
          "content-type": "text/html; charset=utf-8",
          "cache-control": "no-store",
          "referrer-policy": "no-referrer",
          "x-robots-tag": "noindex, nofollow",
        },
      });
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

async function handleLandingPage(request, url, env) {
  const [manifest, bootstrap] = await Promise.all([
    readManifest(env, LATEST_KEY),
    readManifest(env, BOOTSTRAP_KEY),
  ]);
  const html = renderLandingHtml(manifest, CANONICAL_ORIGIN, bootstrap);
  return new Response(request.method === "HEAD" ? null : html, {
    status: 200,
    headers: {
      "content-type": "text/html; charset=utf-8",
      "cache-control": "no-cache",
    },
  });
}

async function handleLatestJson(env) {
  const manifest = await readManifest(env, LATEST_KEY);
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
  // The in-app updater reads latest.json, so another app must never land there.
  const key = filename.startsWith(BOOTSTRAP_PREFIX) ? BOOTSTRAP_KEY : LATEST_KEY;
  await env.RELEASES_KV.put(key, JSON.stringify(manifest, null, 2));

  return jsonResponse({ ok: true, manifest }, 200);
}

async function readManifest(env, key) {
  const raw = await env.RELEASES_KV.get(key);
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

function renderLandingHtml(manifest, origin, bootstrap = null) {
  const repoUrl = "https://github.com/espresso3389/methings";
  const githubSvg = `<svg width="16" height="16" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M12 .5C5.65.5.5 5.65.5 12c0 5.08 3.29 9.39 7.86 10.91.58.11.79-.25.79-.56 0-.28-.01-1.02-.02-2-3.2.7-3.88-1.54-3.88-1.54-.52-1.33-1.28-1.69-1.28-1.69-1.05-.72.08-.7.08-.7 1.16.08 1.77 1.19 1.77 1.19 1.03 1.76 2.7 1.25 3.36.96.1-.75.4-1.25.73-1.54-2.55-.29-5.24-1.28-5.24-5.69 0-1.26.45-2.28 1.19-3.09-.12-.29-.52-1.46.11-3.05 0 0 .97-.31 3.18 1.18a11.1 11.1 0 0 1 5.79 0c2.21-1.49 3.18-1.18 3.18-1.18.63 1.59.23 2.76.11 3.05.74.81 1.19 1.83 1.19 3.09 0 4.42-2.69 5.39-5.25 5.68.41.36.78 1.06.78 2.14 0 1.55-.01 2.8-.01 3.18 0 .31.21.68.8.56A11.51 11.51 0 0 0 23.5 12C23.5 5.65 18.35.5 12 .5Z"/></svg>`;
  const dlSvg = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="7 10 12 15 17 10"/><line x1="12" y1="15" x2="12" y2="3"/></svg>`;

  const verText = manifest ? `v${escapeHtml(manifest.versionName)}` : "v2";
  const sizeText = manifest ? `${(manifest.sizeBytes / 1024 / 1024).toFixed(2)} MB` : "";
  const pubDate = manifest ? escapeHtml(String(manifest.publishedAt || "").replace("T", " ").replace(/\.\d+Z$/, " UTC")) : "";

  const featSvg = (paths) => `<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${paths}</svg>`;
  const lockTinySvg = `<svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="11" width="18" height="11" rx="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/></svg>`;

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
  <title>me.things v2 — From methinks to me.things | Autonomous Android AI Agent</title>
  <meta name="description" content="Coined from methinks: an Android 14+ autonomous AI agent &amp; robot brain that doesn't just think — it acts on your real-world things. Zero-Knowledge E2EE remote access, me.me meme-like device mesh &amp; session handoff, multi-session concurrency, portable HTML &amp; Android app packages, 150+ MCP tools, and ARCore SLAM." />
  <meta name="theme-color" content="#070a10" />
  <link rel="canonical" href="${escapeHtml(origin)}/" />
  <link rel="icon" type="image/png" sizes="192x192" href="/icons/app-icon-192.png" />
  <link rel="apple-touch-icon" href="/icons/app-icon-192.png" />
  <meta property="og:type" content="website" />
  <meta property="og:site_name" content="me.things" />
  <meta property="og:title" content="me.things v2 — An AI that doesn't just think, it acts on your things" />
  <meta property="og:description" content="Coined from methinks. Run Antigravity, Claude Code &amp; Codex on Android 14+ with 150+ hardware tools, Zero-Knowledge E2EE Remote Access, and me.me meme-like multi-device mesh &amp; session handoff." />
  <meta property="og:url" content="${escapeHtml(origin)}/" />
  <meta property="og:image" content="${escapeHtml(origin)}/ogp.png" />
  <meta property="og:image:type" content="image/png" />
  <meta property="og:image:width" content="1200" />
  <meta property="og:image:height" content="630" />
  <meta property="og:image:alt" content="me.things v2 — Antigravity, Claude Code, Codex &amp; AICore on Android" />
  <meta name="twitter:card" content="summary_large_image" />
  <meta name="twitter:title" content="me.things v2 — An AI that doesn't just think, it acts on your things" />
  <meta name="twitter:description" content="Coined from methinks. Run Antigravity, Claude Code &amp; Codex on Android 14+ with 150+ hardware tools, Zero-Knowledge E2EE Remote Access, and me.me multi-device mesh &amp; session handoff." />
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
      display: inline-flex; align-items: center; gap: 7px;
      font-size: 0.78rem; font-family: var(--mono); color: var(--cyan);
      background: rgba(34, 211, 238, 0.08); border: 1px solid rgba(34, 211, 238, 0.24);
      padding: 5px 13px; border-radius: 999px; margin-bottom: 18px;
    }
    .eyebrow-dim { color: var(--muted); text-decoration: line-through; text-decoration-color: rgba(148, 163, 184, 0.5); }
    .eyebrow-arr { color: var(--dim); }
    .eyebrow-sep { color: var(--dim); margin: 0 2px; }
    h1 {
      margin: 0 auto 14px; max-width: 760px; font-size: clamp(2rem, 5.4vw, 3.15rem); line-height: 1.12; letter-spacing: -0.035em;
      background: linear-gradient(135deg, #ffffff 10%, #a5f3fc 60%, #60a5fa 100%);
      -webkit-background-clip: text; background-clip: text; color: transparent;
    }
    .sub { max-width: 630px; margin: 0 auto 22px; color: var(--muted); font-size: 1rem; line-height: 1.68; }

    /* Philosophy / Name Origin Strip */
    .philo-grid {
      display: grid;
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 14px;
      margin: 4px 0 26px;
    }
    .philo-card {
      position: relative;
      overflow: hidden;
      background: var(--surface);
      border: 1px solid var(--border);
      border-radius: 16px;
      padding: 20px 22px 18px;
      backdrop-filter: blur(12px);
      transition: border-color .18s ease, transform .18s ease, box-shadow .18s ease;
    }
    .philo-card:hover {
      border-color: var(--border-hi);
      transform: translateY(-1px);
      box-shadow: 0 14px 36px rgba(6, 182, 212, 0.11);
    }
    .philo-card.things {
      background:
        radial-gradient(ellipse 80% 70% at 0% 0%, rgba(34, 211, 238, 0.11), transparent 65%),
        var(--surface);
    }
    .philo-card.meme {
      background:
        radial-gradient(ellipse 80% 70% at 100% 0%, rgba(52, 211, 153, 0.10), transparent 65%),
        var(--surface);
    }
    .philo-word {
      display: inline-flex;
      align-items: center;
      gap: 7px;
      font-family: var(--mono);
      font-size: 0.74rem;
      letter-spacing: 0.02em;
      padding: 3px 9px;
      border-radius: 999px;
      background: rgba(7, 10, 16, 0.72);
      border: 1px solid rgba(148, 163, 184, 0.2);
      color: var(--muted);
      margin-bottom: 11px;
    }
    .philo-word strong { color: var(--cyan); font-weight: 700; }
    .philo-card.meme .philo-word strong { color: var(--emerald); }
    .philo-card h2 {
      margin: 0 0 8px;
      font-size: 1.06rem;
      letter-spacing: -0.02em;
      color: #f8fafc;
      line-height: 1.3;
    }
    .philo-card p {
      margin: 0 0 12px;
      font-size: 0.84rem;
      color: var(--muted);
      line-height: 1.62;
    }
    .philo-card em { color: #e2e8f0; font-style: italic; }
    .philo-pills {
      display: flex;
      flex-wrap: wrap;
      gap: 6px;
    }
    .philo-pill {
      font-family: var(--mono);
      font-size: 0.69rem;
      color: #cbd5e1;
      background: rgba(15, 23, 42, 0.75);
      border: 1px solid rgba(148, 163, 184, 0.18);
      padding: 2px 8px;
      border-radius: 999px;
    }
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
    .lb-inner img { display: block; max-width: min(1080px, 90vw); max-height: 88vh; width: auto; height: auto; }
    .lb-inner.mobile-shot img { max-width: 440px; max-height: none; width: 100%; }

    /* Desktop Browser Frame inside Showcase */
    .desktop-shot {
      margin: 0 auto 28px;
      border-radius: 16px;
      overflow: hidden;
      border: 1px solid rgba(148, 163, 184, 0.28);
      background: #0d121d;
      box-shadow: 0 24px 60px rgba(0, 0, 0, 0.58), 0 0 0 1px rgba(255, 255, 255, 0.05) inset;
    }
    .desktop-bar {
      display: flex;
      align-items: center;
      gap: 10px;
      padding: 9px 14px;
      background: linear-gradient(180deg, #1b2434 0%, #121826 100%);
      border-bottom: 1px solid rgba(148, 163, 184, 0.18);
    }
    .desktop-url {
      flex: 1;
      max-width: 420px;
      margin: 0 auto;
      padding: 4px 12px;
      border-radius: 999px;
      background: rgba(7, 10, 16, 0.72);
      border: 1px solid rgba(52, 211, 153, 0.3);
      font-family: var(--mono);
      font-size: 0.72rem;
      color: #a7f3d0;
      text-align: center;
      white-space: nowrap;
      overflow: hidden;
      text-overflow: ellipsis;
    }
    .desktop-viewport {
      cursor: zoom-in;
      background: #0b0e14;
    }
    .desktop-viewport img {
      width: 100%;
      height: auto;
      display: block;
    }
    .desktop-cap {
      margin: 12px 0 26px;
      text-align: center;
    }
    .desktop-cap strong { display: block; font-size: 0.96rem; color: #f8fafc; margin-bottom: 3px; }
    .desktop-cap span { font-size: 0.82rem; color: var(--muted); line-height: 1.5; display: block; }

    /* Compact CLI snippet */
    .cli-pre {
      margin: 0;
      padding: 14px 16px;
      font-family: var(--mono);
      font-size: 0.8rem;
      line-height: 1.65;
      color: #e2e8f0;
      overflow-x: auto;
      white-space: pre;
    }
    .cli-pre .c-dim { color: #64748b; }
    .cli-pre .c-cmd { color: #22d3ee; font-weight: 650; }
    .cli-pre .c-str { color: #86efac; }

    /* Glass Cards */
    .card {
      background: var(--surface); border: 1px solid var(--border); border-radius: 16px;
      padding: 22px; margin-bottom: 18px; backdrop-filter: blur(12px);
      box-shadow: 0 12px 36px rgba(0, 0, 0, 0.28);
    }
    .card-hi { border-color: var(--border-hi); box-shadow: 0 14px 40px rgba(6, 182, 212, 0.12); }
    .sec-kicker { font-family: var(--mono); font-size: 0.72rem; text-transform: uppercase; letter-spacing: 0.08em; color: var(--cyan); margin-bottom: 4px; }
    .card h2, .card h3 { margin: 0 0 8px; font-size: 1.15rem; letter-spacing: -0.015em; }
    .arch-wrap {
      margin-top: 12px; border-radius: 14px; overflow: hidden;
      border: 1px solid rgba(56, 189, 248, 0.22);
      background: #070b14; cursor: zoom-in;
      transition: border-color .16s ease, box-shadow .16s ease;
    }
    .arch-wrap:hover { border-color: rgba(34, 211, 238, 0.5); box-shadow: 0 12px 32px rgba(6, 182, 212, 0.14); }
    .arch-wrap img { display: block; width: 100%; height: auto; }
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
    .feat {
      background: var(--surface); border: 1px solid var(--border); border-radius: 14px; padding: 18px;
      transition: border-color .16s ease, transform .16s ease;
    }
    .feat:hover { border-color: rgba(34, 211, 238, 0.32); transform: translateY(-1px); }
    .feat-ico {
      width: 34px; height: 34px; border-radius: 9px; margin-bottom: 11px;
      display: inline-flex; align-items: center; justify-content: center;
      color: #cbd5e1;
      background: rgba(15, 23, 42, 0.85);
      border: 1px solid rgba(148, 163, 184, 0.2);
      transition: color .16s ease, border-color .16s ease, background .16s ease, transform .16s ease;
    }
    .feat:hover .feat-ico {
      color: var(--cyan);
      border-color: rgba(34, 211, 238, 0.42);
      background: rgba(34, 211, 238, 0.10);
      transform: scale(1.04);
    }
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
      .nav-hide-sm { display: none; }
      .philo-grid { grid-template-columns: 1fr; }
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
        <a class="nav-link nav-hide-sm" href="#philosophy">Philosophy</a>
        <a class="nav-link nav-hide-sm" href="#meme">me.me</a>
        <a class="nav-link nav-hide-sm" href="#architecture">Stack</a>
        <a class="nav-link" href="${repoUrl}" target="_blank" rel="noopener">${githubSvg}<span>GitHub</span></a>
      </div>
    </nav>

    <header class="hero">
      <div class="eyebrow"><span class="eyebrow-dim">methinks</span><span class="eyebrow-arr">&rarr;</span><span>me.things</span><span class="eyebrow-sep">&middot;</span><span>Android 14+</span></div>
      <h1>An AI that doesn't just think &mdash; it acts on your things.</h1>
      <p class="sub">
        Turn any Android 14+ phone into a self-contained autonomous agent &amp; robot brain. Run Antigravity, Claude Code, or Codex locally with 150+ hardware &amp; OS tools, operate it over zero-knowledge E2EE from any browser, and let apps, memory, and live sessions propagate across your phones via <code>me.me</code>.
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

    <section class="philo-grid" id="philosophy" aria-label="Name origin and design philosophy">
      <article class="philo-card things">
        <div class="philo-word"><span>methinks</span><span>&rarr;</span><strong>me.things</strong></div>
        <h2>From thinking to real-world things.</h2>
        <p>Coined from archaic <em>methinks</em>, turning <em>thinks</em> into <em>things</em>. Rather than stopping at chat advice in the cloud, your agent lives under your own sovereignty (<code>me.</code>) and acts directly on cameras, sensors, USB-C hardware, robots, local Linux, and the apps it builds.</p>
        <div class="philo-pills">
          <span class="philo-pill">Outcome First</span>
          <span class="philo-pill">Personal Sovereignty</span>
          <span class="philo-pill">150+ Device Tools</span>
        </div>
      </article>
      <article class="philo-card meme">
        <div class="philo-word"><span>meme</span><span>&times;</span><strong>me.me</strong></div>
        <h2>Ideas that propagate like genes.</h2>
        <p>Born from <em>meme</em> &mdash; layered with <em>me to me</em>. Apps (<code>.mtapp.zip</code> &amp; native APKs), files, device memory, and live chat sessions propagate organically across your own phones over a private E2EE mesh, adapting cleanly to each device's hardware.</p>
        <div class="philo-pills">
          <span class="philo-pill">Zero-Knowledge Mesh</span>
          <span class="philo-pill">Session Handoff</span>
          <span class="philo-pill">Portable Apps</span>
        </div>
      </article>
    </section>

    <section class="showcase" aria-label="On-device and Remote Screenshots">
      <div class="showcase-head">
        <div class="sec-kicker">Running Live on Android 14–17 (Pixel)</div>
        <h2>See me.things v2 in Action</h2>
        <p>Access and control your Android phone from any desktop browser over end-to-end encryption, or use it directly on-device.</p>
      </div>

      <div class="desktop-shot">
        <div class="desktop-bar">
          <span class="term-dots"><i></i><i></i><i></i></span>
          <div class="desktop-url" style="display:inline-flex;align-items:center;justify-content:center;gap:6px">${lockTinySvg}<span>E2EE &middot; methings.org/r/&bull;&bull;&bull;&bull;&bull;&bull;</span></div>
          <span style="width:42px"></span>
        </div>
        <div class="desktop-viewport" onclick="openLb('/screenshots/desktop_remote.jpg', false)" title="Click to enlarge">
          <img src="/screenshots/desktop_remote.jpg" alt="me.things v2 End-to-End Encrypted Remote Web UI on desktop showing live device status, Android sensors, me.me paired devices, and Linux terminal" loading="lazy" />
        </div>
      </div>
      <div class="desktop-cap">
        <strong>End-to-End Encrypted Remote Access from Any Browser</strong>
        <span>Real unedited desktop browser view — inspect live device status, Android sensors, storage health, paired <code>me.me</code> devices, and your phone's built-in Linux terminal remotely with zero server-side visibility.</span>
      </div>

      <div class="phones">
        <div class="phone-col">
          <div class="phone-frame">
            <div class="phone-punch"></div>
            <div class="phone-screen" onclick="openLb('/screenshots/agent.jpg', true)" title="Click to enlarge">
              <img src="/screenshots/agent.jpg" alt="me.things v2 Agent Chat inspecting live device status, Android sensors, and storage health" loading="lazy" />
            </div>
          </div>
          <div class="phone-cap">
            <strong>On-Device AI Agent Chat</strong>
            <span>Antigravity inspecting live device status, Android sensors &amp; storage health directly on-device via local MCP tools.</span>
          </div>
        </div>
        <div class="phone-col">
          <div class="phone-frame">
            <div class="phone-punch"></div>
            <div class="phone-screen scrollable" id="settingsPhone" onscroll="hideScrollHint()" title="Scroll inside to explore all settings">
              <img src="/screenshots/settings.jpg" alt="me.things v2 Settings: Offline Speech, E2EE Remote Web UI, me.me Device Mesh, Built-in Wireless ADB, Linux Terminal AVF, Harnesses, GitHub CLI" loading="lazy" />
              <div class="scroll-hint" id="scrollHint">Scroll inside ↕</div>
            </div>
          </div>
          <div class="phone-cap">
            <strong>On-Device Control Center</strong>
            <span>Offline Speech (<code>tinyasr</code> / <code>kome-tts</code>), E2EE Remote Relay &amp; LAN, <code>me.me</code> Device Mesh, Built-in Wireless ADB, Linux Terminal / Termux, CLI Harnesses &amp; GitHub CLI.</span>
          </div>
        </div>
      </div>
    </section>

    <section class="card card-hi">
      <div class="sec-kicker">Quick Start</div>
      <h2>4-Step In-App Easy Setup</h2>
      <p class="meta">Download and install the APK directly on your Android 14+ phone, open <b>me.things v2</b>, and tap <b>Easy Setup</b> on the Agent screen:</p>
      <ol class="steps">
        <li><b>Built-in Wireless ADB:</b> Pair once with Android Wireless Debugging via notification inline-reply (standalone on-device SPAKE2 + TLS 1.3).</li>
        <li><b>Environment &amp; AI Harnesses:</b> Pick <b>Termux (Ubuntu)</b> or <b>Android Linux Terminal (AVF)</b> (shown automatically on AVF-capable devices) and select one or more harnesses (<b>Antigravity CLI</b>, <b>Claude Code</b>, <b>OpenAI Codex</b>).</li>
        <li><b>Auto-Install &amp; Permissions:</b> Automatically grants Android permissions (Camera, Mic, Location, Bluetooth, Photos, Accessibility, Notification access, battery whitelist, Phantom Process Killer fix), automates Linux Terminal (AVF) bootstrap or installs Termux + Ubuntu, and installs your selected CLIs.</li>
        <li><b>Sign In &amp; Go:</b> Sign in to at least one AI harness (OAuth, Device Code, or API key — right on your phone or from a PC browser) and start controlling your phone or robot immediately.</li>
      </ol>
    </section>

    <section class="feat-grid">
      <div class="feat">
        <span class="feat-ico">${featSvg('<rect x="3" y="11" width="18" height="11" rx="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/>')}</span>
        <h3>Zero-Knowledge E2EE Remote Web UI</h3>
        <p>Access and control your phone from any PC or tablet browser over end-to-end encryption &mdash; the relay server never sees your keys or data. Supports 25 MB uploads, custom device names, flexible session lifetimes, and LAN QR access.</p>
      </div>
      <div class="feat">
        <span class="feat-ico">${featSvg('<circle cx="18" cy="5" r="3"/><circle cx="6" cy="12" r="3"/><circle cx="18" cy="19" r="3"/><line x1="8.59" y1="13.51" x2="15.42" y2="17.49"/><line x1="15.41" y1="6.51" x2="8.59" y2="10.49"/>')}</span>
        <h3><code>me.me</code> Device Mesh &amp; Session Handoff</h3>
        <p>Pair phones via QR + 6-digit SAS code. Operate paired chats, tools, Brain &amp; Settings from one sidebar, summon <code>@handle#session_id</code> or <code>@all</code>, carry portable quote chips, and hand off live sessions (with summaries &amp; artifacts) cleanly across devices.</p>
      </div>
      <div class="feat">
        <span class="feat-ico">${featSvg('<polygon points="12 2 2 7 12 12 22 7 12 2"/><polyline points="2 17 12 22 22 17"/><polyline points="2 12 12 17 22 12"/>')}</span>
        <h3>Multi-Session &amp; Portable App Packages</h3>
        <p>Run up to 3 independent agent sessions concurrently with per-session workspaces and hardware locks. Build, inspect, share, and propagate both HTML web apps and native Android apps uniformly as clean <code>.mtapp.zip</code> source packages or installable APKs.</p>
      </div>
      <div class="feat">
        <span class="feat-ico">${featSvg('<polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2"/>')}</span>
        <h3>Agent-Surviving OTA &amp; On-Demand Linux Wake</h3>
        <p>Standalone on-device Wireless ADB powers silent self-updates that revive even while locked, and automatically wakes sleeping Termux / AVF Linux sessions on demand when new work arrives &mdash; while active hardware tasks safely defer updates.</p>
      </div>
      <div class="feat">
        <span class="feat-ico">${featSvg('<circle cx="18" cy="18" r="3"/><circle cx="6" cy="6" r="3"/><path d="M6 21V9a9 9 0 0 0 9 9"/>')}</span>
        <h3>GitHub CLI (<code>gh</code>) &amp; Signed Issue Notifications</h3>
        <p>1-tap <code>gh</code> install and Device Flow sign-in via in-task Chrome Custom Tabs. Agents file issues with HMAC-signed <code>mt1</code> push-wakeup tokens and track updates via hybrid ETag polling + push, keeping external comments strictly read-only and prompt-injection safe.</p>
      </div>
      <div class="feat">
        <span class="feat-ico">${featSvg('<path d="M12 22v-5"/><path d="M9 8V2"/><path d="M15 8V2"/><path d="M18 8v5a4 4 0 0 1-4 4h-4a4 4 0 0 1-4-4V8Z"/>')}</span>
        <h3>Arduino, MicroPython, RP2040 &amp; USB Ethernet</h3>
        <p>USB-Serial (<code>CP210x</code>, <code>CH34x</code>, <code>FTDI</code>, <code>CDC-ACM</code>), MicroPython Raw REPL, isolated RFC2217 bridge for Arduino / ESP32 flashing, native <b>RP2040 / RP2350 PICOBOOT UF2</b> flashing, plus a rootless userspace USB Ethernet (CDC-ECM) VPN bridge.</p>
      </div>
      <div class="feat">
        <span class="feat-ico">${featSvg('<rect x="5" y="2" width="14" height="20" rx="2"/><line x1="12" y1="18" x2="12.01" y2="18"/>')}</span>
        <h3>150+ MCP Tools, Video/Audio &amp; Triggers</h3>
        <p>Photo &amp; MP4 video capture (<code>camera_record_video</code>), mic recording, screen/volume/ringer/media control, clipboard, BLE GATT scan/connect/read/write, Accessibility gestures, <code>peer_*</code> &amp; <code>github_issue_*</code> tools, and persistent event triggers.</p>
      </div>
      <div class="feat">
        <span class="feat-ico">${featSvg('<path d="M12 1a3 3 0 0 0-3 3v8a3 3 0 0 0 6 0V4a3 3 0 0 0-3-3z"/><path d="M19 10v2a7 7 0 0 1-14 0v-2"/><line x1="12" y1="19" x2="12" y2="23"/><line x1="8" y1="23" x2="16" y2="23"/>')}</span>
        <h3>Hands-Free Voice &amp; Rich Multimodal Chat</h3>
        <p>Talk hands-free from PC browsers or natively on Android (<code>ja-JP</code>/<code>en-US</code>, up to 4&times; TTS speed), with a 2-step <code>@</code> mention picker, auto-linked URLs with SSRF-safe OGP cards, touch pinch-zoom image lightbox, and unified Share/Save artifact cards.</p>
      </div>
      <div class="feat">
        <span class="feat-ico">${featSvg('<polygon points="1 6 1 22 8 18 16 22 23 18 23 2 16 6 8 2 1 6"/><line x1="8" y1="2" x2="8" y2="18"/><line x1="16" y1="6" x2="16" y2="22"/>')}</span>
        <h3>ARCore 6-DoF SLAM &amp; Submaps</h3>
        <p>Real-time 2D occupancy grids, geo-tagged photo keyframes, correlative scan matching, and deferred SE(2) submap merging for autonomous spatial awareness.</p>
      </div>
      <div class="feat">
        <span class="feat-ico">${featSvg('<polyline points="4 17 10 11 4 5"/><line x1="12" y1="19" x2="20" y2="19"/>')}</span>
        <h3>Linux Terminal (AVF), Termux, <code>me</code> CLI &amp; APK Builds</h3>
        <p>Run Antigravity CLI, Claude Code, or OpenAI Codex with the built-in <code>me</code> CLI &mdash; build mini Android APKs on-device in seconds (<code>me apk build</code>) or download branch builds from GitHub Actions for a clean test device (<code>me apk actions</code>) &mdash; plus QuickJS CV and offline AICore.</p>
      </div>
    </section>

    <section class="card card-hi" id="meme">
      <div class="sec-kicker">Propagate Like a Meme &middot; Same-LAN Direct + E2EE Relay</div>
      <h2><code>me.me</code> &mdash; Let Apps, Memory &amp; Sessions Propagate Across Your Phones</h2>
      <p class="meta">Inspired by <em>meme</em> &mdash; ideas that replicate and adapt from host to host &mdash; <b><code>me.me</code></b> links your Android phones into a zero-knowledge peer mesh so skills, creations, and conversations travel naturally between devices.</p>
      <ol class="steps">
        <li><b>Stock-Camera QR + 6-Digit SAS Approval:</b> Tap <b>Show Pairing QR</b> on one phone and scan it with the other phone's stock Camera app (verified Android App Links). Both screens show an identical 6-digit verification code; closing the QR immediately revokes the one-time invite.</li>
        <li><b>Per-Device Scopes &amp; Live Receive Switch:</b> Choose <code>Chat only</code>, <code>Safe</code> (default &mdash; camera, sensors, chat &amp; read-only tools), or <code>Full</code> at approval time or anytime via a unified toggle, and pause incoming calls or revoke keys in one tap.</li>
        <li><b>Same-LAN Direct + Automatic Relay Fallback:</b> Discovers paired phones on the same Wi-Fi via mDNS/NSD for low-latency local E2EE HTTP (zero relay quota), falling back seamlessly to the Zero-Knowledge E2EE Relay anywhere else.</li>
        <li><b>Remote Chat, <code>@handle#session_id</code> &amp; Portable Quotes:</b> Click any paired phone's session in the sidebar to chat or operate its tools remotely, broadcast to all peers via <code>@all</code>, or quote any message across chats and devices with a compact quote chip.</li>
        <li><b>Cross-Device Session Handoff &amp; Portable App Propagation:</b> Hand off a live session from one phone to another (Push or Pull) with an instant structured digest or AI summary, explicit device-boundary context, and optional co-transfer of session files and <code>.mtapp.zip</code> web or native Android apps &mdash; ready to adapt to the new phone's hardware.</li>
      </ol>
    </section>

    <section class="card">
      <div class="sec-kicker">Terminal-to-Agent Bridge · Auto-Installed</div>
      <h2>Built-in <code>me</code> CLI inside Linux Terminal</h2>
      <p class="meta">Talk to your on-device AI agent, attach files, or invoke Android MCP tools directly from shell scripts and pipes — automatically installed to <code>~/.local/bin/me</code>.</p>
      <div class="term-shell" style="margin-bottom:0">
        <div class="term-bar">
          <span class="term-dots"><i></i><i></i><i></i></span>
          <span class="dim" style="font-family:var(--mono);font-size:0.74rem">droid@debian:~</span>
        </div>
        <pre class="cli-pre"><span class="c-dim"># Pipe diffs or logs straight to the agent and wait for the answer</span>
git diff | <span class="c-cmd">me chat</span> <span class="c-str">"Summarize these changes"</span> -w

<span class="c-dim"># Send images, audio, firmware binaries, or any file (up to 25 MB)</span>
<span class="c-cmd">me send</span> chart.png <span class="c-str">"Analyze this graph"</span>
<span class="c-cmd">me send</span> firmware.bin <span class="c-str">"Flash this to the connected AtomS3"</span>

<span class="c-dim"># Build standalone mini Android APKs on-device (~5s) or offload full builds to Actions</span>
<span class="c-cmd">me apk</span> init /tmp/clock com.methings.clock <span class="c-str">"Desk Clock"</span>
<span class="c-cmd">me apk</span> build /tmp/clock --install --launch      <span class="c-dim"># on-device ARM64 Mini-SDK</span>
<span class="c-cmd">me apk</span> actions --branch exp/feature --install   <span class="c-dim"># GitHub Actions test APK self-install</span>

<span class="c-dim"># Invoke Android MCP tools &amp; shortcuts right from bash</span>
<span class="c-cmd">me state</span>                                        <span class="c-dim"># battery, screen, volume, media</span>
<span class="c-cmd">me tool</span> device_volume_set stream=music level=40 <span class="c-dim"># call any MCP tool</span>
<span class="c-cmd">me notify</span> -t <span class="c-str">"Build"</span> <span class="c-str">"Compilation finished!"</span>    <span class="c-dim"># Android notification</span>
echo <span class="c-str">"hello"</span> | <span class="c-cmd">me clip</span>                          <span class="c-dim"># sync Android clipboard</span></pre>
      </div>
    </section>

    <section class="card" id="architecture">
      <div class="sec-kicker">Self-Contained On-Device Stack</div>
      <h2>System Architecture</h2>
      <p class="meta">Runs completely self-contained on an unrooted Android 14+ phone, coordinating Built-in Wireless ADB, Android Linux Terminal (AVF) or Termux Ubuntu, Zero-Knowledge E2EE Remote Relay &amp; <code>me.me</code> Same-LAN Direct Mesh, and USB-C OTG hardware. Click the diagram to zoom.</p>
      <div class="arch-wrap" onclick="openLb('/architecture.svg', false)" title="Click to enlarge">
        <img src="/architecture.svg" alt="me.things v2 System Architecture" loading="lazy" />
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
          <li>Downloads, verifies (SHA-256), and installs the latest <b>me.things v2</b> APK and official GitHub <b>Termux (arm64)</b>.</li>
          <li>Grants restricted settings, Accessibility, Notification access, Camera/Location permissions, battery whitelist, and disables Android's Phantom Process Killer.</li>
          <li>Configures <code>allow-external-apps=true</code> in Termux and builds <b>Ubuntu arm64</b> ready for Antigravity, Claude Code &amp; Codex.</li>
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
      <details class="trouble">
        <summary>Experimental: a me.things that changes itself</summary>
        <p class="meta">Tell your agent what you would like to be different about me.things, and it edits the source code, builds a new version on the phone, and moves into it. A small companion app, the <b>bootstrap</b>, signs each version with a key that never leaves your phone, and restores the last working one if an update fails to start.</p>
        <p class="meta">This is an experiment for people who enjoy taking their tools apart.${bootstrap ? "" : " You build the bootstrap yourself, on the phone or on a computer."} For everyday use, we recommend the official app above.</p>
        <p class="meta">${bootstrap ? `<a href="${escapeHtml(bootstrap.apkUrl)}">Download the bootstrap ${escapeHtml(bootstrap.versionName)}</a> &middot; ` : ""}<a href="${repoUrl}/blob/main/docs/BOOTSTRAP.md#build-and-install-it-yourself" target="_blank" rel="noopener">Get started with your own me.things</a></p>
      </details>
    </section>

    <footer class="footer">
      <span>me.things v2 &middot; From <em>methinks</em> to <em>me.things</em> &middot; Personal Edge AI</span>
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
    function openLb(src, isMobile) {
      const inner = document.querySelector('#lb .lb-inner');
      if (inner) inner.classList.toggle('mobile-shot', !!isMobile);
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
// Android Native Zero-Knowledge E2EE Remote Relay (Cloudflare Durable Objects)
// - Worker NEVER sees decryption keys, app tokens, or plaintext payloads.
// - Key & token live strictly in the URL #fragment (never sent over HTTP).
// - Worker only serves a static E2EE bootstrap loader (GET /r/<sid>/) and
//   forwards opaque AES-256-GCM envelopes (POST /r/<sid>/e2ee <-> WebSocket).
// ============================================================================

async function handleRelayRoute(request, url, env) {
  if (!env.RELAY_DO) {
    return jsonResponse({ error: "relay_not_configured" }, 503);
  }
  const rest = url.pathname.slice(3); // after "/r/"
  const slashIdx = rest.indexOf("/");
  const sid = (slashIdx === -1 ? rest : rest.slice(0, slashIdx)).trim();
  if (!sid || !/^[a-zA-Z0-9_-]{8,48}$/.test(sid)) {
    return jsonResponse({ error: "invalid_session_id" }, 400);
  }
  // Redirect /r/<sid> -> /r/<sid>/ (browsers preserve #fragment across 302)
  if (slashIdx === -1 && request.method === "GET") {
    return Response.redirect(`${url.origin}/r/${sid}/`, 302);
  }
  const subPath = slashIdx === -1 ? "/" : (rest.slice(slashIdx) || "/");
  // Internal-only DO endpoint must never be directly reachable from public clients
  if (subPath === "/__notify_wakeup") {
    return jsonResponse({ error: "not_found" }, 404);
  }
  // Agent-readable E2EE protocol & device API guide (no Durable Object hit)
  if (request.method === "GET" && subPath === "/agent.md") {
    return new Response(renderE2eeAgentGuideMd(url.origin, sid), {
      status: 200,
      headers: {
        "content-type": "text/markdown; charset=utf-8",
        "cache-control": "no-store",
        "referrer-policy": "no-referrer",
        "x-robots-tag": "noindex, nofollow",
        ...corsHeaders(),
      },
    });
  }
  // Static E2EE browser loader (no Durable Object hit needed)
  if (request.method === "GET" && subPath === "/") {
    const accept = (request.headers.get("accept") || "").toLowerCase();
    if ((accept.includes("text/markdown") || accept.includes("text/plain")) && !accept.includes("text/html")) {
      return new Response(renderE2eeAgentGuideMd(url.origin, sid), {
        status: 200,
        headers: {
          "content-type": "text/markdown; charset=utf-8",
          "cache-control": "no-store",
          "referrer-policy": "no-referrer",
          "x-robots-tag": "noindex, nofollow",
          ...corsHeaders(),
        },
      });
    }
    return new Response(renderE2eeLoaderHtml(sid, url.origin), {
      status: 200,
      headers: {
        "content-type": "text/html; charset=utf-8",
        "cache-control": "no-store",
        "referrer-policy": "no-referrer",
        "x-robots-tag": "noindex, nofollow",
      },
    });
  }
  try {
    const id = env.RELAY_DO.idFromName(sid);
    const stub = env.RELAY_DO.get(id);
    return await stub.fetch(request);
  } catch (err) {
    const msg = String(err && err.message ? err.message : err);
    const isQuota = /exceeded|limit|quota|free tier/i.test(msg);
    return jsonResponse(
      {
        error: isQuota ? "relay_quota_exceeded" : "relay_unavailable",
        message: isQuota
          ? "Cloudflare Durable Objects daily quota exceeded. Resets at 00:00 UTC."
          : msg,
      },
      503
    );
  }
}

function renderLlmsTxt(origin) {
  return `# me.things

> Coined from *methinks* (*thinks* -> *things*): an Android 14+ agentic device environment that goes beyond thinking to act directly on real-world things under personal sovereignty, with 150+ local HTTP/MCP APIs, Linux Terminal (AVF) & Termux, multi-session concurrency, portable HTML & native Android app packages (\`.mtapp.zip\` / APK), hardware tools (camera, USB-Serial, Arduino/ESP32/RP2040 UF2, USB Ethernet, BLE, sensors, voice, ARCore SLAM, UI automation), \`me.me\` (from *meme*) multi-device E2EE mesh & cross-device session handoff, and Zero-Knowledge E2EE Remote Relay.

- [E2EE Remote Relay Agent Guide](${origin}/e2ee-agent.md): How AI agents and CLI scripts decrypt and call device APIs through a \`${origin}/r/<sid>/#k=...&t=...\` E2EE relay URL.
- [Homepage](${origin}/): Overview, architecture, and Android APK download.
- [GitHub Repository](https://github.com/espresso3389/methings): Source code and API documentation (\`user/docs/api/\`).
`;
}

function renderE2eeAgentGuideMd(origin, sid) {
  const safeSid = sid || "<sid>";
  const endpoint = `${origin}/r/${safeSid}/e2ee`;
  return `# me.things Zero-Knowledge E2EE Remote Relay — Agent Guide

You have been given a **me.things E2EE Remote Relay URL** for a live Android device running **me.things**:

\`${origin}/r/${safeSid}/#k=<base64url_32bytes>&t=<appToken>\`

The relay server (\`${origin}\`) is **zero-knowledge**: it never sees the decryption key (\`k\`), app token (\`t\`), or plaintext payloads because \`#fragment\` is never sent over HTTP. Every request and response is encrypted end-to-end with **AES-256-GCM** between you and the Android device.

---

## 1. Protocol Specification

- **Session ID (\`sid\`)**: path segment after \`/r/\` (for this URL: \`${safeSid}\`).
- **Key (\`k\`)**: \`k\` query param inside URL \`#fragment\`, base64url-decoded (add \`=\` padding if needed) -> **32 bytes** (AES-256-GCM).
- **App Token (\`t\`)**: \`t\` query param inside URL \`#fragment\` -> include as \`"authorization": "Bearer <t>"\` inside the encrypted request \`headers\`.
- **AAD**: UTF-8 bytes of \`sid\` (\`"${safeSid}"\`).
- **Cipher**: AES-256-GCM, 12-byte random IV, 128-bit (16-byte) auth tag appended to ciphertext.
- **HTTP Transport**: \`POST ${endpoint}\` with \`Content-Type: application/json\`, body \`{"iv":"<b64>","ct":"<b64>"}\`.
- **Plaintext Request JSON**:
  \`\`\`json
  {"method":"GET","path":"/agent/info","query":"","headers":{"authorization":"Bearer <t>"},"body_b64":""}
  \`\`\`
- **Plaintext Response JSON** (decrypted from response \`{"iv":"<b64>","ct":"<b64>"}\`):
  \`\`\`json
  {"status":200,"headers":{"content-type":"application/json"},"body_b64":"<b64>"}
  \`\`\`

---

## 2. Minimal Zero-Dependency Node.js 18+ Client

\`\`\`js
import crypto from "node:crypto";

export async function e2eeCall(relayUrl, method, pathAndQuery, bodyObj = null) {
  const u = new URL(relayUrl);
  const sid = u.pathname.split("/").filter(Boolean)[1];
  const hp = new URLSearchParams(u.hash.replace(/^#/, ""));
  const key = Buffer.from(hp.get("k"), "base64url");
  const token = hp.get("t") || "";
  const [path, query = ""] = pathAndQuery.split("?");

  const headers = token ? { authorization: "Bearer " + token } : {};
  let body_b64 = "";
  if (bodyObj !== null && method !== "GET" && method !== "HEAD") {
    headers["content-type"] = "application/json";
    body_b64 = Buffer.from(typeof bodyObj === "string" ? bodyObj : JSON.stringify(bodyObj)).toString("base64");
  }

  const iv = crypto.randomBytes(12);
  const cipher = crypto.createCipheriv("aes-256-gcm", key, iv);
  cipher.setAAD(Buffer.from(sid, "utf8"));
  const plain = Buffer.from(JSON.stringify({ method, path, query, headers, body_b64 }), "utf8");
  const ct = Buffer.concat([cipher.update(plain), cipher.final(), cipher.getAuthTag()]);

  const res = await fetch(\`\${u.origin}/r/\${sid}/e2ee\`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ iv: iv.toString("base64"), ct: ct.toString("base64") }),
  });
  const env = await res.json();
  if (!res.ok || env.error) throw new Error(env.error || \`HTTP \${res.status}\`);

  const rIv = Buffer.from(env.iv, "base64");
  const rCt = Buffer.from(env.ct, "base64");
  const decipher = crypto.createDecipheriv("aes-256-gcm", key, rIv);
  decipher.setAAD(Buffer.from(sid, "utf8"));
  decipher.setAuthTag(rCt.subarray(rCt.length - 16));
  const pt = Buffer.concat([decipher.update(rCt.subarray(0, rCt.length - 16)), decipher.final()]);
  const out = JSON.parse(pt.toString("utf8"));
  const text = Buffer.from(out.body_b64 || "", "base64").toString("utf8");
  return { status: out.status, headers: out.headers, text, json: () => JSON.parse(text) };
}
\`\`\`

## 3. Minimal Python Client (\`cryptography\`)

\`\`\`python
import base64, json, os, urllib.parse, urllib.request
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

def e2ee_call(relay_url: str, method: str, path_and_query: str, body=None):
    u = urllib.parse.urlparse(relay_url)
    sid = [p for p in u.path.split("/") if p][1]
    hp = urllib.parse.parse_qs(u.fragment)
    k = hp["k"][0]
    key = base64.urlsafe_b64decode(k + "=" * (-len(k) % 4))
    token = hp.get("t", [""])[0]
    path, _, query = path_and_query.partition("?")
    headers = {"authorization": f"Bearer {token}"} if token else {}
    body_b64 = ""
    if body is not None and method not in ("GET", "HEAD"):
        headers["content-type"] = "application/json"
        raw = body.encode() if isinstance(body, str) else json.dumps(body).encode()
        body_b64 = base64.b64encode(raw).decode()
    aes = AESGCM(key)
    iv = os.urandom(12)
    ct = aes.encrypt(iv, json.dumps({"method": method, "path": path, "query": query, "headers": headers, "body_b64": body_b64}).encode(), sid.encode())
    req = urllib.request.Request(f"{u.scheme}://{u.netloc}/r/{sid}/e2ee", data=json.dumps({"iv": base64.b64encode(iv).decode(), "ct": base64.b64encode(ct).decode()}).encode(), headers={"content-type": "application/json"})
    env = json.loads(urllib.request.urlopen(req, timeout=60).read())
    pt = aes.decrypt(base64.b64decode(env["iv"]), base64.b64decode(env["ct"]), sid.encode())
    out = json.loads(pt)
    return out["status"], base64.b64decode(out.get("body_b64", "")).decode("utf-8", "replace")
\`\`\`

## 4. Browser Agent Shortcut

If you have the relay URL open in a browser, the top window exposes \`window.__mtE2eeFetch(path, init)\` (and inside \`#appFrame\`, \`fetch(path, init)\` is already hooked for relative paths like \`/agent/info\`).

---

## 5. First Steps & Device APIs (Inside E2EE)

Start by discovering the device and its available tools:

1. \`GET /agent/info\` — Self-describing overview: device name, status, granted permissions, endpoints, and list of registered \`tool_names\`.
2. \`GET /tools\` — Full list of native device tools with descriptions and JSON parameter schemas.
3. \`POST /tool\` — Invoke any native device tool directly:
   \`{"name": "<tool_name>", "arguments": {...}}\`
4. \`GET /status\` — Live device, agent, and USB status.
5. \`GET /entries?last=50\` — Read recent chat history.
6. \`POST /chat\` — Send a prompt to the on-device agent:
   \`{"prompt": "Check battery and take a photo", "wait": true}\`
7. \`POST /mcp\` — Standard MCP JSON-RPC 2.0 endpoint (\`tools/list\`, \`tools/call\`).

Note: Respect rate limits and avoid tight polling loops over the relay.
`;
}

function renderE2eeLoaderHtml(sid, origin = "https://methings.org") {
  return `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,viewport-fit=cover" />
<meta name="robots" content="noindex, nofollow" />
<meta name="referrer" content="no-referrer" />
<meta name="description" content="me.things Zero-Knowledge E2EE Remote Relay. AI agents &amp; CLI clients: read ${origin}/r/${sid}/agent.md or ${origin}/e2ee-agent.md for the AES-256-GCM protocol and device APIs (GET /agent/info, GET /tools, POST /tool, POST /chat, POST /mcp)." />
<link rel="alternate" type="text/markdown" href="/r/${sid}/agent.md" title="me.things E2EE Agent Guide" />
<title>me.things E2EE Remote</title>
<style>
  html,body{margin:0;padding:0;width:100%;height:100%;background:#0b0e14;color:#e2e8f0;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;overflow:hidden}
  #boot{position:fixed;inset:0;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:12px;padding:24px;text-align:center}
  .badge{font-size:11px;font-weight:700;letter-spacing:.08em;color:#22d3ee;background:rgba(34,211,238,.12);border:1px solid rgba(34,211,238,.35);padding:4px 10px;border-radius:999px;text-transform:uppercase}
  .msg{font-size:14px;color:#94a3b8;max-width:420px;line-height:1.5}
  .err{color:#fca5a5}
  #appFrame{position:fixed;inset:0;width:100%;height:100%;border:0;display:none;background:#0b0e14}
</style>
</head>
<body>
<noscript>
  <main style="padding:24px;max-width:720px;margin:0 auto;font-family:monospace;white-space:pre-wrap">
me.things Zero-Knowledge E2EE Remote Relay (session: ${sid})
- Full AI Agent &amp; CLI guide (Markdown): ${origin}/r/${sid}/agent.md (or ${origin}/e2ee-agent.md)
- Protocol: AES-256-GCM (key = base64url #k, AAD = UTF-8("${sid}"), 12B IV, 16B tag) -> POST ${origin}/r/${sid}/e2ee {"iv","ct"}
- Plaintext request: {"method":"GET","path":"/agent/info","query":"","headers":{"authorization":"Bearer <t>"},"body_b64":""}
- Start with: GET /agent/info, GET /tools, POST /tool, POST /chat, POST /mcp
  </main>
</noscript>
<div id="boot">
  <span class="badge">Zero-Knowledge E2EE · AES-256-GCM</span>
  <div id="bootMsg" class="msg">Connecting encrypted channel to device...</div>
</div>
<iframe id="appFrame" allow="microphone; camera; autoplay; clipboard-read; clipboard-write" sandbox="allow-scripts allow-same-origin allow-forms allow-modals allow-popups allow-popups-to-escape-sandbox allow-downloads"></iframe>
<script>
(async function () {
  const SID = ${JSON.stringify(sid)};
  const ENDPOINT = '/r/' + encodeURIComponent(SID) + '/e2ee';
  const WS_ENDPOINT = (location.protocol === 'https:' ? 'wss:' : 'ws:') + '//' + location.host + '/r/' + encodeURIComponent(SID) + '/client-ws';
  const boot = document.getElementById('boot');
  const bootMsg = document.getElementById('bootMsg');
  const frame = document.getElementById('appFrame');

  function fail(msg) {
    boot.style.display = 'flex';
    frame.style.display = 'none';
    bootMsg.className = 'msg err';
    bootMsg.textContent = msg;
  }

  function b64UrlToBytes(s) {
    const pad = '='.repeat((4 - (s.length % 4)) % 4);
    const b64 = (s + pad).replace(/-/g, '+').replace(/_/g, '/');
    const bin = atob(b64);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }
  function b64ToBytes(b64) {
    if (!b64) return new Uint8Array(0);
    const bin = atob(b64);
    const out = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }
  function bytesToB64(bytes) {
    let bin = '';
    const chunk = 0x8000;
    for (let i = 0; i < bytes.length; i += chunk) {
      bin += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
    }
    return btoa(bin);
  }

  const hash = (location.hash || '').replace(/^#/, '');
  const hp = new URLSearchParams(hash);
  const keyStr = (hp.get('k') || '').trim();
  const appToken = (hp.get('t') || '').trim();
  if (!keyStr) {
    return fail('Missing E2EE key in URL #fragment. Copy the full URL from me.things Settings.');
  }
  if (!window.crypto || !window.crypto.subtle) {
    return fail('Web Crypto API requires HTTPS.');
  }

  let cryptoKey;
  const aad = new TextEncoder().encode(SID);
  try {
    const rawKey = b64UrlToBytes(keyStr);
    if (rawKey.length !== 32) throw new Error('Invalid key length');
    cryptoKey = await crypto.subtle.importKey('raw', rawKey, { name: 'AES-GCM' }, false, ['encrypt', 'decrypt']);
  } catch (e) {
    return fail('Invalid E2EE key: ' + e.message);
  }

  async function encryptObj(obj) {
    const iv = crypto.getRandomValues(new Uint8Array(12));
    const pt = new TextEncoder().encode(JSON.stringify(obj));
    const ctBuf = await crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData: aad }, cryptoKey, pt);
    return { iv: bytesToB64(iv), ct: bytesToB64(new Uint8Array(ctBuf)) };
  }
  async function decryptObj(env) {
    const iv = b64ToBytes(env.iv);
    const ct = b64ToBytes(env.ct);
    const ptBuf = await crypto.subtle.decrypt({ name: 'AES-GCM', iv, additionalData: aad }, cryptoKey, ct);
    return JSON.parse(new TextDecoder().decode(ptBuf));
  }

  // Persistent browser<->Worker WebSocket multiplex (20:1 DO request reduction vs HTTP POST)
  let clientWs = null;
  let wsConnecting = null;
  let wsSeq = 0;
  let wsBackoffMs = 2000;
  let wsReconnectTimer = null;
  const wsPending = new Map();

  function failAllWsPending(errMsg) {
    for (const [cid, p] of wsPending.entries()) {
      clearTimeout(p.timer);
      wsPending.delete(cid);
      p.reject(new Error(errMsg));
    }
  }

  function scheduleWsReconnect() {
    if (wsReconnectTimer || document.hidden) return;
    const delay = wsBackoffMs;
    wsBackoffMs = Math.min(wsBackoffMs * 2, 30000);
    wsReconnectTimer = setTimeout(() => {
      wsReconnectTimer = null;
      if (!document.hidden) ensureClientWs().catch(() => {});
    }, delay);
  }

  function ensureClientWs() {
    if (clientWs && clientWs.readyState === WebSocket.OPEN) {
      return Promise.resolve(clientWs);
    }
    if (wsConnecting) return wsConnecting;
    wsConnecting = new Promise((resolve, reject) => {
      let settled = false;
      let ws;
      try {
        ws = new WebSocket(WS_ENDPOINT);
      } catch (e) {
        wsConnecting = null;
        return reject(e);
      }
      clientWs = ws;
      const openTimer = setTimeout(() => {
        if (!settled) {
          settled = true;
          wsConnecting = null;
          try { ws.close(); } catch (_) {}
          reject(new Error('ws_connect_timeout'));
        }
      }, 6000);

      ws.addEventListener('open', () => {
        clearTimeout(openTimer);
        wsBackoffMs = 2000;
        if (!settled) {
          settled = true;
          wsConnecting = null;
          resolve(ws);
        }
      });

      ws.addEventListener('message', (ev) => {
        let msg;
        try { msg = JSON.parse(typeof ev.data === 'string' ? ev.data : ''); } catch (_) { return; }
        if (!msg || !msg.cid) return;
        const p = wsPending.get(msg.cid);
        if (!p) return;
        wsPending.delete(msg.cid);
        clearTimeout(p.timer);
        if (msg.type === 'e2ee_err') {
          p.reject(new Error(msg.error || ('Relay error ' + (msg.status || 503))));
        } else {
          p.resolve(msg);
        }
      });

      const onDown = () => {
        clearTimeout(openTimer);
        if (clientWs === ws) clientWs = null;
        if (!settled) {
          settled = true;
          wsConnecting = null;
          reject(new Error('ws_closed'));
        }
        failAllWsPending('ws_disconnected');
        scheduleWsReconnect();
      };
      ws.addEventListener('close', onDown);
      ws.addEventListener('error', onDown);
    });
    return wsConnecting;
  }

  document.addEventListener('visibilitychange', () => {
    if (!document.hidden && (!clientWs || clientWs.readyState !== WebSocket.OPEN)) {
      if (wsReconnectTimer) { clearTimeout(wsReconnectTimer); wsReconnectTimer = null; }
      wsBackoffMs = 2000;
      ensureClientWs().catch(() => {});
    }
  });

  async function sendEnvelopeViaWs(envReq) {
    const ws = await ensureClientWs();
    if (!ws || ws.readyState !== WebSocket.OPEN) {
      throw new Error('ws_not_open');
    }
    const cid = 'c' + (++wsSeq);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        wsPending.delete(cid);
        reject(new Error('relay_timeout'));
      }, 60000);
      wsPending.set(cid, { resolve, reject, timer });
      try {
        ws.send(JSON.stringify({ type: 'e2ee_req', cid, iv: envReq.iv, ct: envReq.ct }));
      } catch (e) {
        clearTimeout(timer);
        wsPending.delete(cid);
        reject(e);
      }
    });
  }

  async function e2eeRawRequest(input, init) {
    let method = (init && init.method) ? String(init.method).toUpperCase() : 'GET';
    let urlStr = typeof input === 'string' ? input : (input && input.url ? input.url : '/');
    const u = new URL(urlStr, 'http://local.methings');
    const headers = {};
    if (init && init.headers) {
      if (typeof init.headers.forEach === 'function' && typeof init.headers.get === 'function') {
        init.headers.forEach((v, k) => { headers[k.toLowerCase()] = v; });
      } else if (Array.isArray(init.headers)) {
        init.headers.forEach(([k, v]) => { headers[String(k).toLowerCase()] = String(v); });
      } else {
        Object.keys(init.headers).forEach((k) => { headers[k.toLowerCase()] = String(init.headers[k]); });
      }
    }
    if (appToken && !headers['authorization']) {
      headers['authorization'] = 'Bearer ' + appToken;
    }
    let bodyB64 = '';
    if (init && init.body != null && method !== 'GET' && method !== 'HEAD') {
      const bodyTag = Object.prototype.toString.call(init.body);
      if (typeof init.body === 'string') {
        bodyB64 = bytesToB64(new TextEncoder().encode(init.body));
      } else if (bodyTag === '[object ArrayBuffer]') {
        bodyB64 = bytesToB64(new Uint8Array(init.body));
      } else if (ArrayBuffer.isView(init.body)) {
        bodyB64 = bytesToB64(new Uint8Array(init.body.buffer, init.body.byteOffset, init.body.byteLength));
      } else if (typeof init.body.arrayBuffer === 'function') {
        bodyB64 = bytesToB64(new Uint8Array(await init.body.arrayBuffer()));
      } else {
        bodyB64 = bytesToB64(new TextEncoder().encode(String(init.body)));
      }
    }
    const envReq = await encryptObj({
      method,
      path: u.pathname || '/',
      query: (u.search || '').replace(/^\\?/, ''),
      headers,
      body_b64: bodyB64,
    });
    try {
      const envRes = await sendEnvelopeViaWs(envReq);
      return decryptObj(envRes);
    } catch (wsErr) {
      const m = String(wsErr && wsErr.message || '');
      if (m === 'device_offline' || m === 'device_disconnected' || m === 'relay_quota_exceeded' || m === 'e2ee_decrypt_failed') {
        throw wsErr;
      }
    }
    const resp = await fetch(ENDPOINT, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify(envReq),
    });
    if (!resp.ok) {
      let errText = 'Relay HTTP ' + resp.status;
      try { const j = await resp.json(); if (j && j.error) errText = j.error; } catch (_) {}
      throw new Error(errText);
    }
    const envRes = await resp.json();
    if (envRes.error) throw new Error(envRes.error);
    return decryptObj(envRes);
  }

  window.__mtE2eeFetch = async function (input, init) {
    const res = await e2eeRawRequest(input, init);
    const bytes = b64ToBytes(res.body_b64 || '');
    const h = new Headers();
    const rh = res.headers || {};
    Object.keys(rh).forEach((k) => {
      const lk = k.toLowerCase();
      if (lk === 'set-cookie' || lk === 'content-length' || lk === 'transfer-encoding') return;
      const v = rh[k];
      if (Array.isArray(v)) v.forEach((x) => h.append(k, String(x)));
      else h.set(k, String(v));
    });
    return new Response(bytes, { status: Number(res.status || 200), headers: h });
  };

  const blobCache = new Map();
  window.__mtE2eeLoadMedia = async function (el, origSrc) {
    if (!origSrc || !origSrc.startsWith('/') || origSrc.startsWith('//')) return;
    if (el.dataset.e2eeLoaded === origSrc && (el.src || '').startsWith('blob:')) return;
    el.dataset.e2eeLoaded = origSrc;
    try {
      const isStatic = origSrc.startsWith('/icons/') || origSrc.startsWith('/files/') || origSrc.startsWith('/attachments/') || origSrc.startsWith('/entry/image');
      if (isStatic && blobCache.has(origSrc)) {
        el.src = blobCache.get(origSrc);
        if (el.tagName === 'AUDIO' || el.tagName === 'VIDEO') { try { el.load(); } catch (_) {} }
        return;
      }
      const r = await window.__mtE2eeFetch(origSrc);
      if (!r.ok) return;
      const blob = await r.blob();
      const objUrl = URL.createObjectURL(blob);
      if (isStatic) blobCache.set(origSrc, objUrl);
      el.src = objUrl;
      if (el.tagName === 'AUDIO' || el.tagName === 'VIDEO') { try { el.load(); } catch (_) {} }
    } catch (_) {}
  };
  window.__mtE2eeLoadImg = window.__mtE2eeLoadMedia;
  window.__mtE2eeOpenFile = async function (href, filename, isDownload) {
    try {
      let objUrl = blobCache.get(href);
      if (!objUrl) {
        const r = await window.__mtE2eeFetch(href);
        if (!r.ok) return;
        const blob = await r.blob();
        objUrl = URL.createObjectURL(blob);
        blobCache.set(href, objUrl);
      }
      if (isDownload) {
        const a = document.createElement('a');
        a.href = objUrl;
        a.download = filename || href.split('/').pop() || 'download';
        document.body.appendChild(a);
        a.click();
        a.remove();
      } else {
        window.open(objUrl, '_blank', 'noopener');
      }
    } catch (_) {}
  };

  try {
    const rootRes = await e2eeRawRequest('/', { method: 'GET' });
    let html = new TextDecoder().decode(b64ToBytes(rootRes.body_b64 || ''));
    const hookScript = '<script>(function(){' +
      'window.__mtE2eeRemote=true;' +
      'if(window.parent&&(window.parent.SpeechRecognition||window.parent.webkitSpeechRecognition)){' +
      '  window.SpeechRecognition=window.parent.SpeechRecognition||window.parent.webkitSpeechRecognition;' +
      '  window.webkitSpeechRecognition=window.SpeechRecognition;' +
      '}' +
      'if(window.parent&&window.parent.speechSynthesis){' +
      '  try{Object.defineProperty(window,"speechSynthesis",{get:function(){return window.parent.speechSynthesis;},configurable:true});}catch(_){}' +
      '}' +
      'if(window.parent&&window.parent.SpeechSynthesisUtterance){' +
      '  window.SpeechSynthesisUtterance=window.parent.SpeechSynthesisUtterance;' +
      '}' +
      'var origFetch=window.fetch;' +
      'window.fetch=function(i,init){' +
      '  var s=typeof i==="string"?i:(i&&i.url?i.url:"");' +
      '  if(s.startsWith("/")&&!s.startsWith("//"))return window.parent.__mtE2eeFetch(s,init);' +
      '  return origFetch.call(this,i,init);' +
      '};' +
      'function patchMedia(el){var s=el.getAttribute("src");if(s&&s.startsWith("/")&&!s.startsWith("//")){window.parent.__mtE2eeLoadMedia(el,s);}}' +
      'var SEL="img[src],audio[src],video[src]";' +
      'var TAGS={IMG:1,AUDIO:1,VIDEO:1};' +
      'var mo=new MutationObserver(function(ms){ms.forEach(function(m){' +
      '  if(m.type==="attributes"&&TAGS[m.target.tagName])patchMedia(m.target);' +
      '  m.addedNodes&&m.addedNodes.forEach(function(n){if(n.nodeType!==1)return;if(TAGS[n.tagName])patchMedia(n);n.querySelectorAll&&n.querySelectorAll(SEL).forEach(patchMedia);});' +
      '});});' +
      'mo.observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:["src"]});' +
      'document.addEventListener("DOMContentLoaded",function(){document.querySelectorAll(SEL).forEach(patchMedia);});' +
      'document.addEventListener("click",function(e){' +
      '  var a=e.target&&e.target.closest?e.target.closest("a[href]"):null;' +
      '  if(!a)return;' +
      '  var h=a.getAttribute("href")||"";' +
      '  if(h.startsWith("/files/")||h.startsWith("/attachments/")||h.startsWith("/ui/linux/fs/download")||h.startsWith("/ui/creations/export")){' +
      '    e.preventDefault();' +
      '    window.parent.__mtE2eeOpenFile(h,a.getAttribute("download")||"",a.hasAttribute("download"));' +
      '  }' +
      '},true);' +
      '})();<\\/script>';
    const headIdx = html.indexOf('<head>');
    html = headIdx !== -1 ? (html.slice(0, headIdx + 6) + hookScript + html.slice(headIdx + 6)) : (hookScript + html);
    frame.srcdoc = html;
    boot.style.display = 'none';
    frame.style.display = 'block';
  } catch (e) {
    fail('Could not establish E2EE session: ' + (e.message || e));
  }
})();
</script>
</body>
</html>`;
}

function renderPeerPairHandoffHtml(origin) {
  return `<!doctype html>
<html lang="ja">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<meta name="referrer" content="no-referrer" />
<title>me.me — Pair Device | me.things</title>
<style>
  *{box-sizing:border-box}
  body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;padding:20px;background:#0b0e14;color:#e2e8f0;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif}
  .card{width:min(420px,100%);background:#131926;border:1px solid rgba(148,163,184,0.22);border-radius:18px;padding:24px 20px;display:flex;flex-direction:column;gap:14px;text-align:center;box-shadow:0 14px 40px rgba(0,0,0,0.4)}
  .badge{display:inline-flex;align-self:center;padding:4px 10px;border-radius:999px;font-size:11px;font-weight:700;letter-spacing:.04em;color:#22d3ee;background:rgba(34,211,238,0.12);border:1px solid rgba(34,211,238,0.3)}
  h1{margin:0;font-size:20px;line-height:1.3}
  p{margin:0;font-size:13px;line-height:1.6;color:#94a3b8}
  .dev{font-size:15px;font-weight:700;color:#f8fafc;padding:10px 12px;border-radius:12px;background:#0b101b;border:1px solid rgba(148,163,184,0.18)}
  .btn{display:flex;align-items:center;justify-content:center;width:100%;padding:12px 16px;border-radius:12px;border:1px solid transparent;font:inherit;font-size:14px;font-weight:700;text-decoration:none;cursor:pointer}
  .btn.primary{background:#22d3ee;color:#04131d}
  .btn.outline{background:transparent;border-color:rgba(148,163,184,0.35);color:#e2e8f0}
  .err{color:#fca5a5;font-size:12.5px}
</style>
</head>
<body>
<div class="card">
  <span class="badge">me.me · Zero-Knowledge E2EE Pairing</span>
  <h1 id="title">me.things でペアリング</h1>
  <div class="dev" id="devBox" style="display:none"></div>
  <p id="desc">暗号鍵はブラウザ内（URL の # 以降）のみで処理され、サーバーへは送信されません。</p>
  <a id="btnOpenApp" class="btn primary" href="#">me.things アプリで開く</a>
  <button id="btnCopy" class="btn outline" type="button">招待リンクをコピー</button>
  <a class="btn outline" href="${origin}/">me.things を入手 / 公式サイト</a>
  <div id="errBox" class="err" style="display:none"></div>
</div>
<script>
(function () {
  const hash = (location.hash || '').replace(/^#/, '');
  const query = (location.search || '').replace(/^\\?/, '');
  const rawParams = hash || query;
  const sp = new URLSearchParams(rawParams);
  const sid = sp.get('sid') || '';
  const kid = sp.get('kid') || '';
  const k = sp.get('k') || '';
  const devName = sp.get('name') || '';
  const devModel = sp.get('model') || '';
  const devBox = document.getElementById('devBox');
  const btnOpen = document.getElementById('btnOpenApp');
  const btnCopy = document.getElementById('btnCopy');
  const errBox = document.getElementById('errBox');

  if (!sid || !kid || !k) {
    errBox.style.display = 'block';
    errBox.textContent = 'ペアリング情報が不足しています。相手の端末で QR コードを再表示してください。';
    btnOpen.style.display = 'none';
    return;
  }
  if (devName) {
    devBox.style.display = 'block';
    devBox.textContent = devModel && devModel !== devName ? (devName + ' (' + devModel + ')') : devName;
  }
  const intentUrl = 'intent://methings.org/m/pair?' + rawParams + '#Intent;scheme=https;package=jp.espresso3389.methings.v2;end';
  const isAndroid = /Android/i.test(navigator.userAgent || '');
  btnOpen.href = isAndroid ? intentUrl : location.href;
  btnCopy.addEventListener('click', function () {
    navigator.clipboard && navigator.clipboard.writeText(location.href).catch(function () {});
    btnCopy.textContent = '✓ コピーしました';
    setTimeout(function () { btnCopy.textContent = '招待リンクをコピー'; }, 1600);
  });
  if (isAndroid) {
    setTimeout(function () {
      try { location.href = intentUrl; } catch (_) {}
    }, 150);
  }
})();
</script>
</body>
</html>`;
}

export class RelaySession extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.reqSeq = 0;
    this.pending = new Map();
    this.lastWakeups = new Map();
    // Auto-respond to exact JSON pings without waking the hibernated Durable Object.
    this.ctx.setWebSocketAutoResponse(
      new WebSocketRequestResponsePair('{"type":"ping"}', '{"type":"pong"}')
    );
  }

  getDeviceSocket() {
    const sockets = this.ctx.getWebSockets("device");
    return sockets.length > 0 ? sockets[sockets.length - 1] : null;
  }

  cleanupSocket(ws) {
    const att = ws.deserializeAttachment();
    if (att && att.role === "device") {
      for (const [id, p] of this.pending.entries()) {
        if (p.deviceWs !== ws) continue;
        clearTimeout(p.timer);
        if (p.clientWs) {
          try {
            p.clientWs.send(JSON.stringify({ type: "e2ee_err", cid: p.cid, status: 503, error: "device_disconnected" }));
          } catch (_) {}
        } else if (p.reject) {
          p.reject(new Error("device_disconnected"));
        }
        this.pending.delete(id);
      }
      return;
    }
    if (att && att.role === "client") {
      for (const [id, p] of this.pending.entries()) {
        if (p.clientWs === ws) {
          clearTimeout(p.timer);
          this.pending.delete(id);
        }
      }
    }
  }

  async fetch(request) {
    const url = new URL(request.url);
    const rest = url.pathname.slice(3); // after "/r/"
    const slashIdx = rest.indexOf("/");
    const subPath = slashIdx === -1 ? "/" : (rest.slice(slashIdx) || "/");

    // 1) Device WebSocket uplink (Hibernation API): GET /r/<sid>/ws?dk=...
    if (subPath === "/ws" && (request.headers.get("upgrade") || "").toLowerCase() === "websocket") {
      const dk = (url.searchParams.get("dk") || "").trim();
      if (dk.length < 16) {
        return jsonResponse({ error: "missing_device_key" }, 400);
      }
      const existingDevices = this.ctx.getWebSockets("device");
      for (const existing of existingDevices) {
        const att = existing.deserializeAttachment();
        if (att && att.dk && att.dk !== dk) {
          return jsonResponse({ error: "session_in_use" }, 409);
        }
      }
      for (const existing of existingDevices) {
        this.cleanupSocket(existing);
        try { existing.close(1000, "replaced"); } catch (_) {}
      }

      const pair = new WebSocketPair();
      const client = pair[0];
      const server = pair[1];
      this.ctx.acceptWebSocket(server, ["device"]);
      server.serializeAttachment({ role: "device", dk });
      await this.ctx.storage.put("owner_dk", dk);

      return new Response(null, { status: 101, webSocket: client });
    }

    // 1b) Mint HMAC-signed mt1 push-wakeup token: POST /r/<sid>/notify/token?dk=...
    if (request.method === "POST" && subPath === "/notify/token") {
      if (!this.env.NOTIFY_SIGNING_SECRET || !this.env.RELEASES_KV) {
        return jsonResponse({ error: "notify_signing_not_configured" }, 503);
      }
      const dk = (url.searchParams.get("dk") || "").trim();
      if (dk.length < 16) {
        return jsonResponse({ error: "missing_device_key" }, 400);
      }
      const activeAtt = this.getDeviceSocket()?.deserializeAttachment();
      const storedDk = activeAtt?.dk || (await this.ctx.storage.get("owner_dk"));
      if (storedDk && !timingSafeEqualStr(String(storedDk), dk)) {
        return jsonResponse({ error: "invalid_device_key" }, 403);
      }
      if (!storedDk) {
        await this.ctx.storage.put("owner_dk", dk);
      }
      let bodyObj = {};
      try {
        bodyObj = JSON.parse(await request.text() || "{}");
      } catch (_) {
        return jsonResponse({ error: "invalid_json" }, 400);
      }
      const gh = String(bodyObj.gh || "").trim().slice(0, 64);
      const h = String(bodyObj.h || "").trim().replace(/^@+/, "").slice(0, 48);
      const s = String(bodyObj.s || "").trim().slice(0, 64);
      if (!gh || !/^[a-zA-Z0-9-]{1,39}$/.test(gh)) {
        return jsonResponse({ error: "invalid_github_user" }, 400);
      }
      const sid = (slashIdx === -1 ? rest : rest.slice(0, slashIdx)).trim();
      let topic = await this.ctx.storage.get("notify_topic");
      if (!topic || typeof topic !== "string") {
        const rnd = new Uint8Array(18);
        crypto.getRandomValues(rnd);
        topic = bytesToBase64Url(rnd);
        await this.ctx.storage.put("notify_topic", topic);
      }
      const ttlSec = 90 * 24 * 3600;
      await this.env.RELEASES_KV.put(`notify_topic:${topic}`, sid, { expirationTtl: ttlSec });
      const payload = {
        t: topic,
        gh,
        h,
        s,
        exp: Math.floor(Date.now() / 1000) + ttlSec,
      };
      const token = await signNotifyToken(payload, this.env.NOTIFY_SIGNING_SECRET);
      return jsonResponse({ ok: true, token, expires_in_sec: ttlSec }, 200);
    }

    // 1c) Internal Signal-Only GitHub wakeup dispatch from verified POST /webhook/github
    if (request.method === "POST" && subPath === "/__notify_wakeup") {
      const secret = this.env.NOTIFY_SIGNING_SECRET || "";
      const hdr = request.headers.get("x-methings-internal-wakeup") || "";
      if (!secret || !timingSafeEqualStr(hdr, secret)) {
        return jsonResponse({ error: "forbidden" }, 403);
      }
      let wakeObj = {};
      try {
        wakeObj = JSON.parse(await request.text() || "{}");
      } catch (_) {
        return jsonResponse({ error: "invalid_json" }, 400);
      }
      const repo = String(wakeObj.repo || "").trim();
      const issue = Number(wakeObj.issue || 0);
      const sessionId = String(wakeObj.session_id || "").trim();
      if (!repo || !Number.isInteger(issue) || issue <= 0) {
        return jsonResponse({ error: "invalid_wakeup" }, 400);
      }
      const key = `${repo.toLowerCase()}#${issue}`;
      const now = Date.now();
      const prev = this.lastWakeups.get(key) || 0;
      if (now - prev < 10_000) {
        return jsonResponse({ ok: true, delivered: false, debounced: true }, 200);
      }
      const deviceWs = this.getDeviceSocket();
      if (!deviceWs) {
        return jsonResponse({ ok: true, delivered: false, offline: true }, 200);
      }
      this.lastWakeups.set(key, now);
      try {
        deviceWs.send(JSON.stringify({
          type: "github_wakeup",
          repo,
          issue,
          session_id: sessionId,
        }));
        return jsonResponse({ ok: true, delivered: true }, 200);
      } catch (e) {
        return jsonResponse({ ok: false, delivered: false, error: String(e?.message || e) }, 502);
      }
    }

    // 2) Browser WebSocket multiplex (Hibernation API): GET /r/<sid>/client-ws
    if (subPath === "/client-ws" && (request.headers.get("upgrade") || "").toLowerCase() === "websocket") {
      if (this.ctx.getWebSockets("client").length >= 16) {
        return jsonResponse({ error: "too_many_clients" }, 429);
      }
      const pair = new WebSocketPair();
      const client = pair[0];
      const server = pair[1];
      this.ctx.acceptWebSocket(server, ["client"]);
      server.serializeAttachment({ role: "client" });

      return new Response(null, { status: 101, webSocket: client });
    }

    // 3) Opaque E2EE envelope relay (HTTP fallback): POST /r/<sid>/e2ee
    if (request.method === "POST" && subPath === "/e2ee") {
      const deviceWs = this.getDeviceSocket();
      if (!deviceWs) {
        return jsonResponse({ error: "device_offline", message: "Device relay is not connected or has expired." }, 503);
      }
      let envBody;
      try {
        const raw = await request.text();
        if (raw.length > 12 * 1024 * 1024) {
          return jsonResponse({ error: "payload_too_large" }, 413);
        }
        envBody = JSON.parse(raw);
      } catch (_) {
        return jsonResponse({ error: "invalid_json" }, 400);
      }
      if (!envBody || typeof envBody.iv !== "string" || typeof envBody.ct !== "string") {
        return jsonResponse({ error: "invalid_e2ee_envelope" }, 400);
      }

      const reqId = `e${++this.reqSeq}_${Date.now()}`;
      try {
        const resMsg = await new Promise((resolve, reject) => {
          const timer = setTimeout(() => {
            this.pending.delete(reqId);
            reject(new Error("relay_timeout"));
          }, 60_000);
          this.pending.set(reqId, { resolve, reject, timer, deviceWs });
          try {
            const reqPayload = {
              type: "e2ee_req",
              id: reqId,
              iv: envBody.iv,
              ct: envBody.ct,
            };
            if (typeof envBody.kid === "string" && envBody.kid.length > 0 && envBody.kid.length <= 64) {
              reqPayload.kid = envBody.kid;
            }
            deviceWs.send(JSON.stringify(reqPayload));
          } catch (e) {
            clearTimeout(timer);
            this.pending.delete(reqId);
            reject(e);
          }
        });
        if (resMsg.type === "e2ee_err") {
          return jsonResponse({ error: resMsg.error || "e2ee_auth_failed" }, Number(resMsg.status || 403));
        }
        return jsonResponse({ iv: resMsg.iv, ct: resMsg.ct }, 200);
      } catch (err) {
        return jsonResponse({ error: err.message || "relay_error" }, 502);
      }
    }

    return jsonResponse({ error: "e2ee_only_endpoint" }, 404);
  }

  async webSocketMessage(ws, message) {
    const raw = typeof message === "string" ? message : "";
    if (!raw) return;

    const att = ws.deserializeAttachment();
    if (!att) return;

    if (att.role === "device") {
      try {
        const msg = JSON.parse(raw);
        if (msg.type === "ping") {
          ws.send(JSON.stringify({ type: "pong", ts: Date.now() }));
          return;
        }
        if ((msg.type === "e2ee_res" || msg.type === "e2ee_err") && msg.id && this.pending.has(msg.id)) {
          const p = this.pending.get(msg.id);
          this.pending.delete(msg.id);
          clearTimeout(p.timer);
          if (p.clientWs) {
            try {
              p.clientWs.send(JSON.stringify(
                msg.type === "e2ee_err"
                  ? { type: "e2ee_err", cid: p.cid, status: Number(msg.status || 403), error: msg.error || "e2ee_auth_failed" }
                  : { type: "e2ee_res", cid: p.cid, iv: msg.iv, ct: msg.ct }
              ));
            } catch (_) {}
          } else if (p.resolve) {
            p.resolve(msg);
          }
        }
      } catch (_) {}
      return;
    }

    if (att.role === "client") {
      if (raw.length > 12 * 1024 * 1024) {
        try { ws.send(JSON.stringify({ type: "e2ee_err", cid: "", status: 413, error: "payload_too_large" })); } catch (_) {}
        return;
      }
      let msg;
      try { msg = JSON.parse(raw); } catch (_) { return; }
      if (!msg || typeof msg !== "object") return;
      if (msg.type === "ping") {
        try { ws.send(JSON.stringify({ type: "pong", ts: Date.now() })); } catch (_) {}
        return;
      }
      if (msg.type !== "e2ee_req") return;
      const cid = typeof msg.cid === "string" ? msg.cid : "";
      if (!cid || typeof msg.iv !== "string" || typeof msg.ct !== "string") {
        try { ws.send(JSON.stringify({ type: "e2ee_err", cid, status: 400, error: "invalid_e2ee_envelope" })); } catch (_) {}
        return;
      }
      const deviceWs = this.getDeviceSocket();
      if (!deviceWs) {
        try { ws.send(JSON.stringify({ type: "e2ee_err", cid, status: 503, error: "device_offline" })); } catch (_) {}
        return;
      }
      const reqId = `c${++this.reqSeq}_${Date.now()}`;
      const timer = setTimeout(() => {
        this.pending.delete(reqId);
        try { ws.send(JSON.stringify({ type: "e2ee_err", cid, status: 504, error: "relay_timeout" })); } catch (_) {}
      }, 60_000);
      this.pending.set(reqId, { clientWs: ws, deviceWs, cid, timer });
      try {
        const reqPayload = {
          type: "e2ee_req",
          id: reqId,
          iv: msg.iv,
          ct: msg.ct,
        };
        if (typeof msg.kid === "string" && msg.kid.length > 0 && msg.kid.length <= 64) {
          reqPayload.kid = msg.kid;
        }
        deviceWs.send(JSON.stringify(reqPayload));
      } catch (e) {
        clearTimeout(timer);
        this.pending.delete(reqId);
        try { ws.send(JSON.stringify({ type: "e2ee_err", cid, status: 502, error: (e && e.message) || "relay_error" })); } catch (_) {}
      }
    }
  }

  async webSocketClose(ws, code, reason) {
    this.cleanupSocket(ws);
    try {
      const safeCode = code === 1000 || (code >= 3000 && code <= 4999) ? code : 1000;
      ws.close(safeCode, reason || "");
    } catch (_) {}
  }

  async webSocketError(ws) {
    this.cleanupSocket(ws);
    try { ws.close(1011, "websocket_error"); } catch (_) {}
  }
}

function bytesToBase64Url(bytes) {
  let bin = "";
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function base64UrlToBytes(b64u) {
  const pad = b64u.length % 4 === 0 ? "" : "=".repeat(4 - (b64u.length % 4));
  const b64 = b64u.replace(/-/g, "+").replace(/_/g, "/") + pad;
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

function bytesToHex(bytes) {
  let out = "";
  for (let i = 0; i < bytes.length; i++) {
    out += bytes[i].toString(16).padStart(2, "0");
  }
  return out;
}

function timingSafeEqualBytes(a, b) {
  if (!(a instanceof Uint8Array) || !(b instanceof Uint8Array) || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
  return diff === 0;
}

function timingSafeEqualStr(a, b) {
  const enc = new TextEncoder();
  return timingSafeEqualBytes(enc.encode(String(a || "")), enc.encode(String(b || "")));
}

async function hmacSha256(secret, dataBytes) {
  const enc = new TextEncoder();
  const key = await crypto.subtle.importKey(
    "raw",
    enc.encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sig = await crypto.subtle.sign("HMAC", key, dataBytes);
  return new Uint8Array(sig);
}

async function signNotifyToken(payloadObj, secret) {
  const enc = new TextEncoder();
  const payloadB64 = bytesToBase64Url(enc.encode(JSON.stringify(payloadObj)));
  const sigInput = enc.encode(`mt1.${payloadB64}`);
  const sigBytes = await hmacSha256(secret, sigInput);
  return `mt1.${payloadB64}.${bytesToBase64Url(sigBytes)}`;
}

async function verifyNotifyToken(token, secret) {
  if (typeof token !== "string") return null;
  const parts = token.trim().split(".");
  if (parts.length !== 3 || parts[0] !== "mt1") return null;
  const [, payloadB64, sigB64] = parts;
  if (!payloadB64 || !sigB64) return null;
  try {
    const enc = new TextEncoder();
    const expectedSig = await hmacSha256(secret, enc.encode(`mt1.${payloadB64}`));
    const actualSig = base64UrlToBytes(sigB64);
    if (!timingSafeEqualBytes(expectedSig, actualSig)) return null;
    const jsonText = new TextDecoder().decode(base64UrlToBytes(payloadB64));
    const obj = JSON.parse(jsonText);
    if (!obj || typeof obj !== "object") return null;
    const nowSec = Math.floor(Date.now() / 1000);
    if (typeof obj.exp !== "number" || obj.exp <= nowSec) return null;
    if (typeof obj.t !== "string" || !obj.t || typeof obj.gh !== "string" || !obj.gh) return null;
    return obj;
  } catch (_) {
    return null;
  }
}

async function handleGitHubWebhook(request, env) {
  const webhookSecret = env.GITHUB_WEBHOOK_SECRET || "";
  const signingSecret = env.NOTIFY_SIGNING_SECRET || "";
  if (!webhookSecret || !signingSecret || !env.RELEASES_KV || !env.RELAY_DO) {
    return jsonResponse({ error: "webhook_not_configured" }, 503);
  }
  const sigHeader = (request.headers.get("x-hub-signature-256") || "").trim();
  if (!sigHeader.startsWith("sha256=")) {
    return jsonResponse({ error: "missing_signature" }, 401);
  }
  const rawBuf = await request.arrayBuffer();
  if (rawBuf.byteLength > 2 * 1024 * 1024) {
    return jsonResponse({ error: "payload_too_large" }, 413);
  }
  const computedHex = bytesToHex(await hmacSha256(webhookSecret, new Uint8Array(rawBuf)));
  if (!timingSafeEqualStr(`sha256=${computedHex}`, sigHeader.toLowerCase())) {
    return jsonResponse({ error: "invalid_signature" }, 401);
  }

  const event = (request.headers.get("x-github-event") || "").trim().toLowerCase();
  if (event === "ping") {
    return jsonResponse({ ok: true, pong: true }, 200);
  }
  let payload;
  try {
    payload = JSON.parse(new TextDecoder().decode(rawBuf));
  } catch (_) {
    return jsonResponse({ error: "invalid_json" }, 400);
  }

  const action = String(payload?.action || "").toLowerCase();
  const isCommentCreated = event === "issue_comment" && action === "created";
  const isIssueStateChange = event === "issues" && (action === "closed" || action === "reopened");
  if (!isCommentCreated && !isIssueStateChange) {
    return jsonResponse({ ok: true, ignored: "unsupported_event" }, 200);
  }

  const issue = payload?.issue;
  const repo = String(payload?.repository?.full_name || "").trim();
  const issueNum = Number(issue?.number || 0);
  const issueBody = String(issue?.body || "");
  if (!repo || !Number.isInteger(issueNum) || issueNum <= 0 || !issueBody) {
    return jsonResponse({ ok: true, ignored: "missing_issue_fields" }, 200);
  }

  const match = issueBody.match(/<!--\s*methings-notify:\s*(mt1\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+)\s*-->/);
  if (!match) {
    return jsonResponse({ ok: true, ignored: "no_notify_token" }, 200);
  }
  const tokenData = await verifyNotifyToken(match[1], signingSecret);
  if (!tokenData) {
    return jsonResponse({ ok: true, ignored: "invalid_or_expired_token" }, 200);
  }

  // Anti-replay check: issue author MUST match the GitHub user bound into the signed token
  const issueAuthor = String(issue?.user?.login || "").trim().toLowerCase();
  if (!issueAuthor || issueAuthor !== String(tokenData.gh).trim().toLowerCase()) {
    return jsonResponse({ ok: true, ignored: "author_mismatch" }, 200);
  }

  // Note: Do NOT drop comments where commentAuthor === issueAuthor here; the human owner often
  // replies from GitHub Web under the same login as the phone's `gh` CLI. The device inspects the
  // comment's `methings-origin` marker after pulling from GitHub API and ignores its own agent actions.

  const sid = await env.RELEASES_KV.get(`notify_topic:${tokenData.t}`);
  if (!sid) {
    return jsonResponse({ ok: true, ignored: "unknown_topic" }, 200);
  }

  try {
    const id = env.RELAY_DO.idFromName(sid);
    const stub = env.RELAY_DO.get(id);
    const wakeRes = await stub.fetch(`https://relay.internal/r/${sid}/__notify_wakeup`, {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "x-methings-internal-wakeup": signingSecret,
      },
      body: JSON.stringify({
        repo,
        issue: issueNum,
        session_id: String(tokenData.s || ""),
      }),
    });
    const wakeJson = await wakeRes.json().catch(() => ({ ok: wakeRes.ok }));
    return jsonResponse({ ok: true, wakeup: wakeJson }, 200);
  } catch (e) {
    return jsonResponse({ ok: false, error: String(e?.message || e) }, 502);
  }
}
