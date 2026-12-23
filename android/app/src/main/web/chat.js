  /* Chat rendering */
  const actionBadgeErrors = {};
  function toolDuration(ms) {
    if (!Number.isFinite(ms) || ms < 0) return '';
    if (ms < 1000) return ms + ' ms';
    if (ms < 60000) return (Math.floor(ms / 10) / 100) + ' s';
    return Math.floor(ms / 60000) + ' min ' + Math.floor((ms % 60000) / 1000) + ' s';
  }

  const ogpCache = new Map();
  const ogpInFlight = new Map();

  function renderOgpCardHtml(ogp, fallbackUrl) {
    if (!ogp || !ogp.ok || !ogp.title) return '';
    const href = ogp.url || fallbackUrl;
    const site = ogp.site_name || ogp.host || '';
    const desc = ogp.description || '';
    const img = ogp.image || '';
    const globeSvg = '<svg class="ogp-site-ico" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"/><line x1="2" y1="12" x2="22" y2="12"/><path d="M12 2a15.3 15.3 0 0 1 4 10 15.3 15.3 0 0 1-4 10 15.3 15.3 0 0 1-4-10 15.3 15.3 0 0 1 4-10z"/></svg>';
    return `
      <a class="ogp-card" href="${esc(href)}" data-ogp-url="${esc(href)}" target="_blank" rel="noopener noreferrer">
        <div class="ogp-body">
          ${site ? `<div class="ogp-site">${globeSvg}<span>${esc(site)}</span></div>` : ''}
          <div class="ogp-title">${esc(ogp.title)}</div>
          ${desc ? `<div class="ogp-desc">${esc(desc)}</div>` : ''}
        </div>
        ${img ? `<img class="ogp-thumb" src="${esc(img)}" alt="" loading="lazy" referrerpolicy="no-referrer" onerror="this.remove()" />` : ''}
      </a>
    `;
  }

  function renderOgpListHtml(urls) {
    if (!Array.isArray(urls) || !urls.length) return '';
    const initial = urls.map((u) => renderOgpCardHtml(ogpCache.get(u), u)).filter(Boolean).join('');
    return `<div class="ogp-list${initial ? ' has-cards' : ''}" data-ogp-urls="${esc(JSON.stringify(urls))}">${initial}</div>`;
  }

  function bindChatExternalLinks(root) {
    if (!root) return;
    root.querySelectorAll('a.chat-link[href], a.ogp-card[href]').forEach((a) => {
      if (a.dataset.linkBound) return;
      a.dataset.linkBound = '1';
      a.addEventListener('click', (ev) => {
        const href = a.getAttribute('href');
        if (!href) return;
        const b = bridge();
        if (b && typeof b.openUrl === 'function') {
          ev.preventDefault();
          b.openUrl(href);
        }
      });
    });
  }

  function hydrateOgpCards(root) {
    if (!root) return;
    const lists = Array.from(root.querySelectorAll('.ogp-list[data-ogp-urls]'));
    if (!lists.length) return;
    const missing = new Set();
    for (const el of lists) {
      let urls = [];
      try { urls = JSON.parse(el.dataset.ogpUrls || '[]'); } catch (_) {}
      for (const u of urls) {
        if (!ogpCache.has(u) && !ogpInFlight.has(u)) missing.add(u);
      }
    }
    const refreshContainers = () => {
      for (const el of root.querySelectorAll('.ogp-list[data-ogp-urls]')) {
        let urls = [];
        try { urls = JSON.parse(el.dataset.ogpUrls || '[]'); } catch (_) {}
        const html = urls.map((u) => renderOgpCardHtml(ogpCache.get(u), u)).filter(Boolean).join('');
        if (el.innerHTML !== html) {
          el.innerHTML = html;
          el.classList.toggle('has-cards', !!html);
          bindChatExternalLinks(el);
        }
      }
    };
    for (const u of missing) {
      const p = api(`/ui/ogp?url=${encodeURIComponent(u)}`)
        .then((res) => {
          ogpCache.set(u, res && typeof res === 'object' ? res : { ok: false, url: u });
        })
        .catch(() => {
          ogpCache.set(u, { ok: false, url: u });
        })
        .finally(() => {
          ogpInFlight.delete(u);
          if (root.isConnected) refreshContainers();
        });
      ogpInFlight.set(u, p);
    }
  }

  function renderChatEntries(entries, { opened = false } = {}) {
    const isRemoteChat = !!activeRemotePeer;
    const peerKey = isRemoteChat ? `peer:${activeRemotePeer.id}` : 'local';
    const sid = openingChat ? openingChat.sessionId : isRemoteChat
      ? (remotePeerState?.active_session_id || activeRemotePeer.sessionId || '')
      : (uiState?.status?.active_session_id || '');
    if (sid) rememberChatEntries(chatKey(activeRemotePeer?.id || '', sid), entries);
    const curRunning = openingChat ? false : isRemoteChat ? !!remotePeerState?.running : !!uiState?.status?.running;
    const ready = isRemoteChat ? (remotePeerState ? !!remotePeerState.agent_ready : true) : isAgentReady(uiState);
    const hasActionBadges = entries.some((e) => !!parseActionBadge(e));
    const hasSettingsCards = entries.some((e) => !!parseSettingsCard(e));
    const capSig = (hasActionBadges || hasSettingsCards) && uiState ? JSON.stringify([
      uiState.permissions,
      uiState.remote?.enabled, uiState.remote?.url,
      uiState.relay?.enabled, uiState.relay?.connected, uiState.relay?.url, uiState.relay?.error, uiState.relay?.unlimited,
      uiState.adb?.ready, uiState.adb?.paired, uiState.adb?.last_error,
      uiState.aicore?.available, uiState.aicore?.downloading, uiState.aicore?.error,
      uiState.auto_blocker?.enabled,
      hasSettingsCards ? uiState.termux : null,
      hasSettingsCards ? uiState.peers : null,
      hasSettingsCards ? uiState.app_update : null,
      hasSettingsCards ? uiState.ui_prefs : null,
      hasSettingsCards ? appUpdateInfo : null,
      hasSettingsCards ? (typeof storageHealthInfo !== 'undefined' ? storageHealthInfo?.checked_at_ms : null) : null,
      hasSettingsCards ? adbTestOutput : null,
      hasSettingsCards ? aiCoreTestOutput : null,
      actionBadgeErrors,
    ]) : '';
    const sig = peerKey + '::' + String(curRunning) + sid + '::' + (ready ? '1' : '0') + '::' + currentLang() + '::' + (document.body.dataset.theme || 'dark') + '::' + capSig + '::' + entries.map((e) => `${e.id}:${(e.text || '').length}:${e.has_image}:${e.created_at_ms}:${e.duration_ms}`).join('|');
    if (sig === lastEntriesSig) return;
    const isInitialLoad = lastEntriesSig === null;
    lastEntriesSig = sig;
    streamAutoSpeech(entries, isInitialLoad || opened);

    const list = $('chatList');
    const lastUser = entries.findLast(e => e.role === 'USER');
    const retryable = lastUser && lastUser.text && !lastUser.has_image &&
      (!lastUser.sender || lastUser.sender === '@user') && !lastUser.text.includes('[[MEDIA_ATTACHMENT:');
    const nearBottom = isInitialLoad && opened || (list.scrollHeight - list.scrollTop - list.clientHeight) < 110;

    if (!entries.length) {
      if (!ready) {
        list.innerHTML = `
          <div class="empty-hero">
            <span class="pill warn" style="margin-bottom:4px">${esc(tr('setup_needed'))}</span>
            <h2>${esc(tr('setup_gate_title'))}</h2>
            <p>${esc(tr('setup_gate_desc'))}</p>
            <div class="btn-row" style="margin-top:8px;justify-content:center;width:100%;max-width:340px">
              <button class="btn emerald grow" id="btnEasySetup">${esc(tr('easy_setup_btn'))}</button>
              <button class="btn outline" id="btnGoSetup">${esc(tr('open_settings_btn'))}</button>
            </div>
          </div>
        `;
        if ($('btnEasySetup')) $('btnEasySetup').onclick = () => openSetupWizard();
        if ($('btnGoSetup')) $('btnGoSetup').onclick = () => switchTab('settings');
        return;
      }
      list.innerHTML = `
        <div class="empty-hero">
          <h2>me.things</h2>
          <p>${esc(tr('welcome_desc'))}</p>
          <div class="quick-chips">
            <button class="chip" data-qp="${esc(tr('qp_look_prompt'))}">${esc(tr('qp_look_label'))}</button>
            <button class="chip" data-qp="${esc(tr('qp_usb_prompt'))}">${esc(tr('qp_usb_label'))}</button>
            <button class="chip" data-qp="${esc(tr('qp_explore_prompt'))}">${esc(tr('qp_explore_label'))}</button>
          </div>
        </div>
      `;
      list.querySelectorAll('[data-qp]').forEach((b) => {
        b.onclick = () => sendPrompt(b.dataset.qp);
      });
      return;
    }

    const locale = currentLang() === 'ja' ? 'ja-JP' : 'en-US';
    const dayLabel = new Intl.DateTimeFormat(locale, { dateStyle: 'full' });
    const shortStamp = new Intl.DateTimeFormat(locale, {
      month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
    });
    const fullStamp = new Intl.DateTimeFormat(locale, { dateStyle: 'medium', timeStyle: 'medium' });
    const dateOf = e => Number.isFinite(e.created_at_ms) && e.created_at_ms > 0 && e.created_at_ms <= 8.64e15
      ? new Date(e.created_at_ms) : null;
    function entryMeta(e, latest = false, quoteIdx = -1) {
      const date = dateOf(e);
      const duration = toolDuration(e.duration_ms);
      const time = date ? `<time datetime="${date.toISOString()}" title="${esc(fullStamp.format(date))}">${esc(shortStamp.format(date))}</time>` : '';
      const elapsed = duration ? `<span class="tool-duration" title="${esc(tr('tool_duration'))}">${duration}</span>` : '';
      const metaSpan = (date || duration)
        ? `<span class="entry-meta">${latest ? esc(tr('latest_tool')) : ''}${time}${elapsed}</span>`
        : '';
      if (quoteIdx >= 0) {
        const qBtn = `<button type="button" class="msg-quote-btn" data-quote-idx="${quoteIdx}" title="${esc(tr('quote_msg_title'))}" aria-label="${esc(tr('quote_msg_title'))}"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><path d="M3 21c3 0 7-1 7-8V5c0-1.25-.756-2.017-2-2H4c-1.25 0-2 .75-2 1.972V11c0 1.25.75 2 2 2 1 0 1 0 1 1v1c0 1-1 2-2 2s-1 .008-1 1.031V20c0 1 0 1 1 1z"/><path d="M15 21c3 0 7-1 7-8V5c0-1.25-.757-2.017-2-2h-4c-1.25 0-2 .75-2 1.972V11c0 1.25.75 2 2 2h.75c0 2.25.25 4-2.75 4v3c0 1 0 1 1 1z"/></svg></button>`;
        return `<div class="msg-meta-row">${metaSpan}${qBtn}</div>`;
      }
      return metaSpan;
    }

    // Group consecutive non-image TOOL entries into one clean collapsible group,
    // and consecutive image/file/app TOOL cards into a horizontal flow container!
    const isFlowCardTool = (e) =>
      e.role === 'TOOL' && (!!e.has_image || !!parseFileCard(e) || !!parseAppCard(e));
    const blocks = [];
    let previousDay = '';
    for (const e of entries) {
      const date = dateOf(e);
      if (date && date.toDateString() !== previousDay) {
        previousDay = date.toDateString();
        blocks.push({ type: 'day', label: dayLabel.format(date) });
      }
      if (e.role === 'TOOL' && !e.has_image && !parseActionBadge(e) && !parseFileCard(e) && !parseSettingsCard(e) && !parseAppCard(e) && !parseHandoffCard(e) && !parseGitHubNotify(e)) {
        const last = blocks[blocks.length - 1];
        if (last && last.type === 'tool_group') {
          last.items.push(e);
        } else {
          blocks.push({ type: 'tool_group', items: [e] });
        }
      } else if (isFlowCardTool(e)) {
        const last = blocks[blocks.length - 1];
        if (last && last.type === 'card_flow') {
          last.items.push(e);
        } else {
          blocks.push({ type: 'card_flow', items: [e] });
        }
      } else {
        blocks.push({ type: 'single', entry: e });
      }
    }

    const renderSlamBadge = (e) => {
      if (typeof e.slam_x !== 'number' || typeof e.slam_y !== 'number') return '';
      const x = e.slam_x.toFixed(2);
      const y = e.slam_y.toFixed(2);
      const yaw = typeof e.slam_yaw === 'number' ? `${Math.round(e.slam_yaw)}°` : '--';
      const kf = e.slam_keyframe_id ? ` #${esc(e.slam_keyframe_id)}` : '';
      return `
        <div class="photo-slam-bar">
          <span>📍 (${x}m, ${y}m) · ${yaw}${kf}</span>
          <button class="photo-return-btn" data-ret-x="${x}" data-ret-y="${y}" data-ret-yaw="${typeof e.slam_yaw === 'number' ? e.slam_yaw.toFixed(1) : ''}" data-ret-kf="${esc(e.slam_keyframe_id || '')}">${esc(tr('return_there'))}</button>
        </div>
      `;
    };

    const renderActionBadge = (e, act) => {
      const m = getActionBadgeMeta(act.target, uiState);
      const isRemote = !bridge();
      const needsDeviceUi = isRemote && (!!m.bridgeFn || (act.target === 'wireless_adb' && !uiState?.adb?.paired));
      const devOnlyLbl = currentLang() === 'ja' ? '端末側で操作' : 'Device only';
      const pillClass = m.enabled ? 'ok' : (m.busy ? 'info' : 'warn');
      const pillText = m.enabled ? `✓ ${tr('act_enabled')}` : (m.busy ? tr('processing') : tr('act_off'));
      const errText = !m.enabled ? (
        actionBadgeErrors[act.target]
        || (act.target === 'wireless_adb' && uiState?.adb?.last_error)
        || (act.target === 'remote_relay' && uiState?.relay?.error)
        || (act.target === 'aicore' && uiState?.aicore?.error)
        || ''
      ) : '';
      return `
        <div class="action-badge-card ${m.enabled ? 'done' : ''}">
          <div class="action-badge-top">
            <span class="action-badge-title"><span>${m.icon}</span><span>${esc(m.label)}</span></span>
            <span class="pill ${pillClass}">${esc(pillText)}</span>
          </div>
          ${act.reason ? `<div class="action-badge-reason">${esc(act.reason)}</div>` : ''}
          ${errText ? `<div class="ota-err-box" style="margin:2px 0 0">${esc(errText)}</div>` : ''}
          ${m.enabled ? (m.url ? `
            <div class="btn-row">
              <button class="btn cyan grow" style="padding:7px 10px;font-size:12px" data-act-copy="${esc(m.url)}">${esc(tr('copy_url'))}</button>
            </div>
          ` : '') : m.busy ? `
            <div class="progress-bar indeterminate"><div class="progress-fill" style="background:var(--cyan)"></div></div>
          ` : needsDeviceUi ? `
            <button class="btn outline full" style="padding:8px 12px;font-size:12.5px" disabled title="${esc(devOnlyLbl)}">${esc(m.btn)} (${esc(devOnlyLbl)})</button>
          ` : `
            <button class="btn cyan full" style="padding:8px 12px;font-size:12.5px" data-act-target="${esc(act.target)}">${esc(m.btn)}</button>
          `}
        </div>
      `;
    };

    function renderMediaAttachmentCard(fc) {
      const sizeBytes = Number(fc.size_bytes || 0);
      const sz = sizeBytes >= 1048576
        ? `${(sizeBytes / 1048576).toFixed(1)} MB`
        : `${Math.max(1, Math.round(sizeBytes / 1024))} KB`;
      const mime = String(fc.mime_type || '').toLowerCase();
      const fname = String(fc.filename || 'file');
      const rawUrl = String(fc.url || '');
      const resolvedUrl = typeof peerUrl === 'function' ? peerUrl(rawUrl) : rawUrl;
      const kind = fc.kind || (
        mime.startsWith('image/') || /\.(jpe?g|png|webp|gif|bmp|avif|svg)$/i.test(fname) ? 'image'
        : mime.startsWith('audio/') || /\.(mp3|m4a|wav|ogg|opus|aac|flac)$/i.test(fname) ? 'audio'
        : mime.startsWith('video/') || /\.(mp4|m4v|webm|mov|mkv)$/i.test(fname) ? 'video'
        : 'file'
      );
      const useShare = typeof hasNativeShare === 'function' && hasNativeShare();
      const renderFileHeadActions = (primaryStyle) => {
        const primaryBtn = useShare
          ? `<button type="button" class="btn ${primaryStyle} card-act-sm" data-file-share="${esc(resolvedUrl)}" data-file-name="${esc(fname)}" data-file-mime="${esc(mime)}">${uiIco('share', 12)}<span>${esc(tr('action_share'))}</span></button>`
          : `<a class="btn ${primaryStyle} card-act-sm" href="${esc(resolvedUrl)}" download="${esc(fname)}" data-file-save="${esc(resolvedUrl)}" data-file-name="${esc(fname)}" data-file-mime="${esc(mime)}">${uiIco('download', 12)}<span>${esc(tr('file_download'))}</span></a>`;
        const moreBtn = `<button type="button" class="icon-btn ghost card-more-btn" data-file-menu="${esc(resolvedUrl)}" data-file-raw-url="${esc(rawUrl)}" data-file-name="${esc(fname)}" data-file-mime="${esc(mime)}" data-file-kind="${esc(kind)}" title="${esc(tr('action_more'))}" aria-haspopup="menu" aria-expanded="false">${uiIco('more', 15)}</button>`;
        return `<div class="card-head-actions">${primaryBtn}${moreBtn}</div>`;
      };

      const badge = typeof renderFileTypeBadge === 'function' ? renderFileTypeBadge(fname, mime, kind) : `<span class="creation-ico-box">${uiIco('file', 16)}</span>`;
      const extPill = typeof renderFileExtPill === 'function' ? renderFileExtPill(fname, mime, kind) : '';
      const metaHtml = `${extPill}<span>${esc(sz)}${fc.caption ? ` · ${esc(fc.caption)}` : ''}</span>`;

      if (kind === 'image') {
        return `
          <div class="media-card image-media-card" data-media-url="${esc(resolvedUrl)}">
            <div class="media-card-head">
              ${badge}
              <div class="file-card-info">
                <div class="file-card-name">${esc(fname)}</div>
                <div class="file-card-meta">${metaHtml}</div>
              </div>
              ${renderFileHeadActions('outline')}
            </div>
            <img class="media-card-img" src="${esc(resolvedUrl)}" data-lb="${esc(resolvedUrl)}" data-lb-title="${esc(fname)}" data-lb-download="${esc(resolvedUrl)}" data-lb-raw-url="${esc(rawUrl)}" data-lb-filename="${esc(fname)}" alt="${esc(fname)}" loading="lazy" />
          </div>
        `;
      }
      if (kind === 'audio') {
        return `
          <div class="media-card" data-media-url="${esc(resolvedUrl)}">
            <div class="media-card-head">
              ${badge}
              <div class="file-card-info">
                <div class="file-card-name">${esc(fname)}</div>
                <div class="file-card-meta">${metaHtml}</div>
              </div>
              ${renderFileHeadActions('outline')}
            </div>
            <audio controls preload="metadata" src="${esc(resolvedUrl)}"></audio>
          </div>
        `;
      }
      if (kind === 'video') {
        return `
          <div class="media-card" data-media-url="${esc(resolvedUrl)}">
            <div class="media-card-head">
              ${badge}
              <div class="file-card-info">
                <div class="file-card-name">${esc(fname)}</div>
                <div class="file-card-meta">${metaHtml}</div>
              </div>
              ${renderFileHeadActions('outline')}
            </div>
            <video controls playsinline preload="metadata" src="${esc(resolvedUrl)}"></video>
          </div>
        `;
      }
      if (/^\/files\/[a-zA-Z0-9_.-]+$/.test(rawUrl) && isSourceFile(fname, mime)) {
        return `
          <div class="file-card source-card" data-source-url="${esc(resolvedUrl)}" data-source-name="${esc(fname)}" role="button" tabindex="0">
            ${badge}
            <span class="file-card-info">
              <span class="file-card-name">${esc(fname)}</span>
              <span class="file-card-meta">${metaHtml}</span>
            </span>
            <div class="card-head-actions">
              <span class="source-action">${esc(tr('preview_file'))} ›</span>
              <button type="button" class="icon-btn ghost card-more-btn" data-file-menu="${esc(resolvedUrl)}" data-file-raw-url="${esc(rawUrl)}" data-file-name="${esc(fname)}" data-file-mime="${esc(mime)}" data-file-kind="file" title="${esc(tr('action_more'))}" aria-haspopup="menu" aria-expanded="false">${uiIco('more', 15)}</button>
            </div>
          </div>
        `;
      }
      return `
        <div class="file-card">
          ${badge}
          <div class="file-card-info">
            <div class="file-card-name">${esc(fname)}</div>
            <div class="file-card-meta">${metaHtml}</div>
          </div>
          ${renderFileHeadActions('cyan')}
        </div>
      `;
    }

    function splitMediaMarkers(rawText) {
      let clean = String(rawText || '');
      const cards = [];
      clean = clean.replace(/\[\[MEDIA_ATTACHMENT:(\{[^\n]+\})\]\]/g, (_, jStr) => {
        try {
          const obj = JSON.parse(jStr);
          if (obj && obj.url && obj.filename) cards.push(obj);
        } catch (_) {}
        return '';
      }).trim();
      return { clean, cards };
    }

    const renderSingleTool = (e) => {
      const card = html => `<div class="timed-card">${html}${entryMeta(e)}</div>`;
      const act = parseActionBadge(e);
      if (act) return card(renderActionBadge(e, act));
      const gn = parseGitHubNotify(e);
      if (gn) {
        const trust = gn.latest_author_trust === 'owner' ? 'owner' : (gn.latest_author_trust === 'self' ? 'self' : 'external');
        const trustLabel = trust === 'owner' ? tr('gh_trust_owner') : (trust === 'self' ? tr('gh_trust_self') : tr('gh_trust_external'));
        const openUrl = gn.latest_comment_url || gn.url || `https://github.com/${gn.repo}/issues/${gn.number}`;
        const summaryParts = [];
        if (gn.new_comment_count > 0) {
          summaryParts.push(tr('gh_notify_new_comments', { author: gn.latest_author || 'unknown', count: gn.new_comment_count }));
        }
        if (gn.state_changed) {
          summaryParts.push(tr('gh_notify_state_changed', { state: String(gn.state || '').toUpperCase() }));
        }
        const bellSvg = '<svg class="gh-notify-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M18 8A6 6 0 0 0 6 8c0 7-3 9-3 9h18s-3-2-3-9"/><path d="M13.73 21a2 2 0 0 1-3.46 0"/></svg>';
        const askPrompt = currentLang() === 'ja'
          ? `GitHub Issue ${gn.repo}#${gn.number} (${openUrl}) に届いた最新コメントを確認して、内容の要約と必要な対応案を教えてください。`
          : `Please review the latest update on GitHub Issue ${gn.repo}#${gn.number} (${openUrl}) and suggest next steps.`;
        return card(`
          <div class="gh-notify-card trust-${trust}" data-gh-notify="${esc(gn.repo)}#${esc(gn.number)}">
            <div class="gh-notify-head">
              <div class="gh-notify-title-wrap">
                ${bellSvg}
                <span class="gh-notify-repo">${esc(gn.repo)}#${esc(gn.number)}</span>
              </div>
              <div class="gh-notify-badges">
                <span class="gh-notify-trust ${trust}">${esc(trustLabel)}</span>
                <span class="pill ${gn.state === 'closed' ? '' : 'ok'}">${esc(String(gn.state || 'open').toUpperCase())}</span>
              </div>
            </div>
            ${gn.title ? `<div class="gh-notify-issue-title">${esc(gn.title)}</div>` : ''}
            ${summaryParts.length ? `<div class="gh-notify-meta">${esc(summaryParts.join(' · '))}</div>` : ''}
            ${gn.latest_body_excerpt ? `<div class="gh-notify-excerpt">${esc(gn.latest_body_excerpt)}</div>` : ''}
            <div class="gh-notify-readonly">${esc(gn.auto_reacted ? tr('gh_notify_auto_reacted') : tr('gh_notify_readonly'))}</div>
            <div class="gh-notify-actions">
              ${gn.auto_reacted ? '' : `<button type="button" class="btn outline" data-gh-ask="${esc(askPrompt)}">${esc(tr('gh_notify_ask_ai'))}</button>`}
              <button type="button" class="btn cyan" data-gh-open="${esc(openUrl)}">${esc(tr('gh_notify_open'))}</button>
            </div>
          </div>
        `);
      }
      const sc = parseSettingsCard(e);
      if (sc && uiState) {
        const cardHtml = renderSettingsCardComponent(sc.card, uiState);
        if (cardHtml) {
          return card(`
            <div class="inline-settings-card" data-inline-card="${esc(sc.card)}">
              ${sc.reason ? `<div class="inline-settings-note">${esc(sc.reason)}</div>` : ''}
              ${cardHtml}
            </div>
          `);
        }
      }
      const hc = parseHandoffCard(e);
      if (hc) {
        const srcHandle = String(hc.source_handle || 'peer').replace(/^@+/, '');
        const srcDev = hc.source_device_name || `@${srcHandle}`;
        const srcBe = hc.source_backend || '';
        const dstDev = hc.target_device_name || '';
        const dstBe = hc.target_backend || '';
        const routeText = `${srcDev}${srcBe ? ` (${srcBe})` : ''} -> ${dstDev}${dstBe ? ` (${dstBe})` : ''}`;
        const xfer = Array.isArray(hc.transferred_items) ? hc.transferred_items.filter(Boolean) : [];
        const xferHtml = xfer.length
          ? `<div class="handoff-card-items"><span class="muted" style="font-size:11px">${esc(tr('handoff_card_transferred'))}:</span>${xfer.map((it) => `<span class="handoff-card-chip">${esc(it)}</span>`).join('')}</div>`
          : '';
        return card(`
          <div class="handoff-card" data-handoff-source="${esc(srcHandle)}">
            <div class="handoff-card-head">
              <span class="creation-ico-box">${uiIco('send', 15)}</span>
              <div class="handoff-card-title-wrap">
                <div class="handoff-card-title">${esc(tr('handoff_card_badge', { handle: srcHandle }))}</div>
                <div class="handoff-card-route" title="${esc(routeText)}">${esc(routeText)}</div>
              </div>
            </div>
            ${hc.source_title ? `<div class="handoff-card-orig">${esc(tr('handoff_card_orig', { title: hc.source_title }))}</div>` : ''}
            ${xferHtml}
            <details class="handoff-card-details" open>
              <summary><span>${esc(tr('handoff_card_summary'))}</span>${uiIco('chevronDown', 13)}</summary>
              <div class="handoff-card-summary-body">${esc(hc.summary || '')}</div>
            </details>
            <div class="handoff-card-guardrail">${esc(tr('handoff_card_guardrail', { handle: srcHandle }))}</div>
          </div>
        `);
      }
      const fc = parseFileCard(e);
      if (fc) {
        return card(renderMediaAttachmentCard(fc));
      }
      const ac = parseAppCard(e);
      if (ac) {
        const isAndroid = ac.kind === 'android' || !!(ac.android && ac.android.package_name);
        const openLbl = currentLang() === 'ja' ? '開く' : 'Open';
        const srcLbl = tr('app_view_source');
        const pkgName = ac.package_name || ac.android?.package_name || '';
        const entrySrc = ac.entry_source || ac.android?.entry_source || '';
        const hasApk = !!ac.has_apk;
        const icoName = isAndroid ? 'apk' : (ac.packaged ? 'layers' : 'monitor');
        const sz = ac.size_bytes ? `${Math.max(1, Math.round(ac.size_bytes / 1024))} KB` : 'HTML App';
        const metaText = isAndroid
          ? `${pkgName || ac.id}${ac.version ? ` · v${ac.version}` : ''}`
          : `${ac.id} · ${sz}`;
        const pills = isAndroid
          ? `<span class="pill info" style="font-size:10px;flex-shrink:0">Android</span>${typeof ac.installed === 'boolean' ? `<span class="pill ${ac.installed ? 'ok' : ''}" style="font-size:10px;flex-shrink:0">${esc(tr(ac.installed ? 'app_android_installed' : 'app_android_not_installed'))}</span>` : ''}`
          : '';
        return card(`
          <div class="file-card app-card" data-app-kind="${esc(isAndroid ? 'android' : 'web')}" data-app-dir="${esc(ac.dir || '')}" data-app-entry-source="${esc(entrySrc)}" data-app-has-apk="${hasApk ? '1' : '0'}" data-app-pkg="${esc(pkgName)}" data-app-packaged="${(ac.packaged || isAndroid) ? '1' : '0'}">
            <div class="app-card-head">
              <span class="creation-ico-box">${uiIco(icoName, 16)}</span>
              <div class="file-card-info">
                <div class="file-card-name">${esc(ac.title || ac.id)}</div>
                <div class="file-card-meta">${esc(metaText)}</div>
              </div>
              ${pills}
              <button type="button" class="icon-btn ghost card-more-btn" data-app-menu="${esc(ac.id)}" data-app-title="${esc(ac.title || ac.id)}" title="${esc(tr('action_more'))}" aria-haspopup="menu" aria-expanded="false">${uiIco('more', 15)}</button>
            </div>
            <div class="app-card-actions">
              <button type="button" class="btn outline" data-view-app-src="${esc(ac.id)}" data-view-app-title="${esc(ac.title || ac.id)}">${uiIco('code', 13)}<span>${esc(srcLbl)}</span></button>
              <button type="button" class="btn cyan ico-run" data-launch-app="${esc(ac.id)}">${uiIco('play', 13)}<span>${esc(openLbl)}</span></button>
            </div>
          </div>
        `);
      }
      const entryImgSrc = typeof peerUrl === 'function' ? peerUrl(`/entry/image?id=${e.id}`) : `/entry/image?id=${e.id}`;
      const imgHtml = e.has_image ? `<img class="tool-img" src="${esc(entryImgSrc)}" data-lb="${esc(entryImgSrc)}" />${renderSlamBadge(e)}` : '';
      return `
        <div class="tool-card ${e.has_image ? 'has-img' : ''}" data-tool-id="${esc(e.id)}">
          <div class="tool-head" onclick="this.parentElement.classList.toggle('open')">
            <div class="tool-head-left">
              <span class="tool-name">${esc(e.title || 'Tool')}</span>
            </div>
            ${entryMeta(e)}<span class="tool-more" title="${esc(tr('details'))}">${uiIco('chevronDown', 14)}</span>
          </div>
          <div class="tool-body">${esc(e.text || '')}</div>
          ${imgHtml}
        </div>
      `;
    };

    const preservedMedia = new Map();
    list.querySelectorAll('.media-card[data-media-url]').forEach((mc) => {
      const k = mc.dataset.mediaUrl;
      if (k && !preservedMedia.has(k)) preservedMedia.set(k, mc);
    });

    const expanded = new Set(Array.from(list.querySelectorAll('[data-tool-id].open'), el => el.dataset.toolId));
    list.innerHTML = blocks.map((b) => {
      if (b.type === 'day') return `<div class="chat-day" role="separator">${esc(b.label)}</div>`;
      if (b.type === 'card_flow') {
        return `<div class="card-flow">${b.items.map(renderSingleTool).join('')}</div>`;
      }
      if (b.type === 'tool_group') {
        if (b.items.length === 1) return renderSingleTool(b.items[0]);
        const latestTitle = b.items[b.items.length - 1].title || 'Tool';
        return `
          <div class="tool-group" data-tool-id="group-${esc(b.items[0].id)}">
            <div class="tool-head" onclick="this.parentElement.classList.toggle('open')">
              <div class="tool-head-left">
                <span class="tool-name">${esc(tr('tool_exec_group', { n: b.items.length, title: latestTitle }))}</span>
              </div>
              ${entryMeta(b.items.at(-1), true)}<span class="tool-more" title="${esc(tr('expand'))}">${uiIco('chevronDown', 14)}</span>
            </div>
            <div class="tool-group-body">
              ${b.items.map(renderSingleTool).join('')}
            </div>
          </div>
        `;
      }
      const e = b.entry;
      const entryIdx = entries.indexOf(e);
      if (e.role === 'USER') {
        const uImgSrc = typeof peerUrl === 'function' ? peerUrl(`/entry/image?id=${e.id}`) : `/entry/image?id=${e.id}`;
        const imgHtml = e.has_image ? `<div class="img-card"><img class="msg-img" src="${esc(uImgSrc)}" data-lb="${esc(uImgSrc)}" />${renderSlamBadge(e)}</div>` : '';
        let rawUserTxt = String(e.text || '');
        let summonChipsHtml = '';
        const sm = rawUserTxt.match(/^\[\[SUMMON_CHIPS:(\[[^\n]*\])\]\]\n?/);
        if (sm) {
          rawUserTxt = rawUserTxt.slice(sm[0].length);
          try {
            const arr = JSON.parse(sm[1]);
            if (Array.isArray(arr) && arr.length) {
              const phoneIco = `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><rect x="5" y="2" width="14" height="20" rx="2"/><line x1="12" y1="18" x2="12.01" y2="18"/></svg>`;
              summonChipsHtml = `<div class="msg-summon-chips">${arr.map((s) => {
                const lbl = s.session_title ? `@${s.handle} · ${s.session_title}` : (s.session_id ? `@${s.handle}#${s.session_id}` : `@${s.handle}`);
                const wm = s.write_mode === 'append' ? ` · ${tr('summon_mode_append')}` : '';
                return `<span class="msg-summon-chip">${phoneIco}<span>${esc(lbl + wm)}</span></span>`;
              }).join('')}</div>`;
            }
          } catch (_) {}
        }
        const { clean, cards } = splitMediaMarkers(rawUserTxt);
        const mediaHtml = cards.map(renderMediaAttachmentCard).join('');
        const attachFlow = (imgHtml || mediaHtml) ? `<div class="card-flow">${imgHtml}${mediaHtml}</div>` : '';
        const ogpHtml = clean && typeof extractPreviewUrls === 'function' ? renderOgpListHtml(extractPreviewUrls(clean)) : '';
        const isExt = e.sender && e.sender !== '@user';
        if (isExt) {
          return `<div class="msg-row assistant"><span class="sender-tag ext">${esc(e.sender)}</span>${attachFlow}${summonChipsHtml}${clean ? `<div class="bubble-ext md">${renderMd(clean)}</div>` : ''}${ogpHtml}${entryMeta(e, false, entryIdx)}</div>`;
        }
        return `<div class="msg-row user">${attachFlow}${summonChipsHtml}${clean ? `<div class="bubble-user md">${renderMd(clean)}</div>` : ''}${ogpHtml}${entryMeta(e, false, entryIdx)}</div>`;
      }
      if (e.role === 'ASSISTANT') {
        const tag = e.sender ? `<span class="sender-tag ai">${esc(e.sender)}</span>` : '';
        const aImgSrc = typeof peerUrl === 'function' ? peerUrl(`/entry/image?id=${e.id}`) : `/entry/image?id=${e.id}`;
        const { clean, cards } = splitMediaMarkers(e.text || '');
        const imgHtml = e.has_image ? `<div class="img-card"><img class="msg-img" src="${esc(aImgSrc)}" data-lb="${esc(aImgSrc)}" /></div>` : '';
        const mediaHtml = cards.map(renderMediaAttachmentCard).join('');
        const attachFlow = (imgHtml || mediaHtml) ? `<div class="card-flow">${imgHtml}${mediaHtml}</div>` : '';
        const bodyHtml = clean ? `<div class="bubble-assistant md">${renderMd(clean)}</div>` : '';
        const ogpHtml = clean && typeof extractPreviewUrls === 'function' ? renderOgpListHtml(extractPreviewUrls(clean)) : '';
        return `<div class="msg-row assistant">${tag}${attachFlow}${bodyHtml}${ogpHtml}${entryMeta(e, false, entryIdx)}</div>`;
      }
      if (e.role === 'ERROR') {
        return `<div class="msg-row error"><div class="bubble-error">${e.title ? `<strong>${esc(e.title)}</strong>\n` : ''}${esc(e.text)}
          ${retryable && e === entries.at(-1) && !/^(Cancelled|停止しました)/.test(e.text)
            ? `<button class="btn outline" id="retryTurn">${esc(tr('retry_send'))}</button>` : ''}</div>${entryMeta(e)}</div>`;
      }
      return renderSingleTool(e);
    }).join('');

    list.querySelectorAll('[data-tool-id]').forEach(el => {
      if (expanded.has(el.dataset.toolId)) el.classList.add('open');
    });
    list.querySelectorAll('[data-quote-idx]').forEach((btn) => {
      btn.onclick = (ev) => {
        ev.stopPropagation();
        const idx = Number(btn.dataset.quoteIdx);
        if (!Number.isFinite(idx) || idx < 0 || idx >= entries.length) return;
        const target = entries[idx];
        const prev = [];
        for (let i = idx - 1; i >= 0 && prev.length < 1; i--) {
          if (entries[i].role === 'USER' || entries[i].role === 'ASSISTANT') prev.unshift(entries[i]);
        }
        const next = [];
        for (let i = idx + 1; i < entries.length && next.length < 1; i++) {
          if (entries[i].role === 'USER' || entries[i].role === 'ASSISTANT') next.push(entries[i]);
        }
        const cleanEntryText = (en) => String(en?.text || '').replace(/\[\[MEDIA_ATTACHMENT:\{[^\n]+\}\]\]/g, '').trim();
        const isRem = !!activeRemotePeer;
        const devName = isRem
          ? (activeRemotePeer.name || activeRemotePeer.handle || activeRemotePeer.id)
          : ((uiState?.status?.device_name || uiState?.peers?.local_device_name || 'This device').trim());
        const devHandle = isRem
          ? (activeRemotePeer.handle || activeRemotePeer.id)
          : ((uiState?.peers?.local_handle || '').trim());
        const sessTitle = isRem
          ? (remotePeerState?.active_session_title || activeSessionMeta?.title || tr('new_chat_title'))
          : (activeSessionMeta?.title || uiState?.status?.active_session_title || tr('new_chat_title'));
        const imgUrl = target.has_image
          ? (typeof peerUrl === 'function' ? peerUrl(`/entry/image?id=${target.id}`) : `/entry/image?id=${target.id}`)
          : '';
        if (typeof setPendingQuote === 'function') {
          setPendingQuote({
            deviceName: devName,
            deviceHandle: devHandle,
            isRemote: isRem,
            peerId: isRem ? activeRemotePeer.id : '',
            sessionId: sid,
            sessionTitle: sessTitle,
            entryId: target.id,
            role: target.role,
            sender: target.sender || (target.role === 'USER' ? '@user' : 'Assistant'),
            text: cleanEntryText(target),
            imageUrl: imgUrl,
            prevEntries: prev.map((x) => ({ id: x.id, role: x.role, sender: x.sender || x.role, text: cleanEntryText(x) })),
            nextEntries: next.map((x) => ({ id: x.id, role: x.role, sender: x.sender || x.role, text: cleanEntryText(x) })),
            includeContext: false,
          });
        }
      };
    });
    list.querySelectorAll('[data-source-url]').forEach(card => {
      card.onclick = () => openSharedSource(card.dataset.sourceUrl, card.dataset.sourceName);
    });

    if ($('retryTurn')) $('retryTurn').onclick = async () => {
      if (sid !== draftId) return;
      const handle = lastUser.text.trim().match(/(?:^|\s)@(claude|codex|agy)\b/i);
      const agent = handle ? handle[1] : uiState.termux.selected_cli;
      if (await uiConfirm(tr('retry_confirm', { agent }))) sendPrompt(lastUser.text, { retry: true });
    };

    if (preservedMedia.size) {
      list.querySelectorAll('.media-card[data-media-url]').forEach((mc) => {
        const old = preservedMedia.get(mc.dataset.mediaUrl);
        if (old) {
          preservedMedia.delete(mc.dataset.mediaUrl);
          mc.replaceWith(old);
        }
      });
    }

    list.querySelectorAll('[data-lb]').forEach((img) => {
      img.onclick = () => {
        const src = img.dataset.lb;
        const customTitle = img.dataset.lbTitle || '';
        const dlUrl = img.dataset.lbDownload || src;
        const rawUrl = img.dataset.lbRawUrl || '';
        const dlName = img.dataset.lbFilename || '';
        const m = src.match(/id=([^&]+)/);
        const tagId = m ? m[1].slice(-4) : 'img';
        const title = customTitle || tr('image_tab_title', { id: tagId });
        if (typeof isWideRightPane === 'function' && !isWideRightPane() && typeof showLightbox === 'function') {
          showLightbox(src, { title, downloadUrl: dlUrl, rawUrl, downloadName: dlName || title });
          return;
        }
        openWorkspaceTab({
          id: `img_${src}`,
          title,
          kind: 'image',
          url: src,
          rawUrl,
          subtitle: customTitle || src,
          downloadUrl: dlUrl,
          downloadName: dlName || `${tagId}.jpg`,
        });
      };
    });
    list.querySelectorAll('[data-ret-x]').forEach((btn) => {
      btn.onclick = (ev) => {
        ev.stopPropagation();
        const x = btn.dataset.retX;
        const y = btn.dataset.retY;
        const yaw = btn.dataset.retYaw;
        const kf = btn.dataset.retKf;
        const kfLabel = kf ? ` (#${kf})` : '';
        const yawLabel = yaw ? `, yaw=${yaw}°` : '';
        sendPrompt(tr('return_photo_prompt', { kf: kfLabel, x, y, yaw: yawLabel }), { interrupt: true });
      };
    });
    const readAppCardFallback = (el, appId, fallbackTitle) => {
      const cardEl = el?.closest?.('.app-card');
      const d = cardEl?.dataset || {};
      const kind = d.appKind === 'android' ? 'android' : 'web';
      return {
        id: appId,
        title: fallbackTitle || cardEl?.querySelector?.('.file-card-name')?.textContent?.trim() || appId,
        kind,
        packaged: d.appPackaged === '1' || kind === 'android',
        dir: d.appDir || `~/apps/${appId}`,
        entry_source: d.appEntrySource || '',
        has_apk: d.appHasApk === '1',
        package_name: d.appPkg || '',
        has_backend: false,
        backend_running: false,
        requirements: {},
      };
    };
    const fetchAppMetaForCard = async (appId, fallbackTitle, el = null) => {
      const fb = readAppCardFallback(el, appId, fallbackTitle);
      const base = typeof peerApiPrefix === 'function' ? peerApiPrefix() : '';
      try {
        const res = await api(`${base}/ui/apps`);
        const found = (res?.apps || []).find((a) => a.id === appId);
        if (found) return { ...fb, ...found };
      } catch (_) {}
      return fb;
    };
    list.querySelectorAll('[data-view-app-src]').forEach((btn) => {
      btn.onclick = async () => {
        const appId = btn.dataset.viewAppSrc;
        if (!appId) return;
        const fb = readAppCardFallback(btn, appId, btn.dataset.viewAppTitle || appId);
        if (fb.kind === 'android') {
          const meta = await fetchAppMetaForCard(appId, fb.title, btn);
          if (typeof openAndroidAppSource === 'function') {
            await openAndroidAppSource(meta);
          }
          return;
        }
        if (typeof openSharedSource !== 'function') return;
        const appUrl = typeof peerUrl === 'function' ? peerUrl(`/apps/${encodeURIComponent(appId)}`) : `/apps/${encodeURIComponent(appId)}`;
        openSharedSource(appUrl, `${appId}.html`);
      };
    });
    list.querySelectorAll('[data-file-share]').forEach((btn) => {
      btn.onclick = (ev) => {
        ev.stopPropagation();
        if (typeof shareArtifactUrl === 'function') {
          shareArtifactUrl(btn.dataset.fileShare, btn.dataset.fileName || '', btn.dataset.fileMime || '');
        }
      };
    });
    list.querySelectorAll('[data-file-menu]').forEach((btn) => {
      btn.onclick = (ev) => {
        ev.stopPropagation();
        if (typeof openCardMenu !== 'function') return;
        const resolvedUrl = btn.dataset.fileMenu || '';
        const rawUrl = btn.dataset.fileRawUrl || '';
        const fname = btn.dataset.fileName || 'file';
        const mime = btn.dataset.fileMime || '';
        const fkind = btn.dataset.fileKind || 'file';
        const items = [];
        if (rawUrl.startsWith('/files/') && typeof openCreationTransferModal === 'function') {
          items.push({
            id: 'send_peer',
            icon: 'send',
            label: tr('action_send_peer_dots'),
            hint: 'me.me',
            onClick: () => openCreationTransferModal({ kind: 'file', path: rawUrl, name: fname, title: fname }),
          });
        }
        if (typeof hasNativeShare === 'function' && hasNativeShare()) {
          items.push({
            id: 'share',
            icon: 'share',
            label: tr('action_share_dots'),
            hint: 'Android',
            onClick: () => shareArtifactUrl(resolvedUrl, fname, mime),
          });
        }
        items.push({
          id: 'save',
          icon: 'download',
          label: tr('action_save_device'),
          onClick: () => saveArtifactUrl(resolvedUrl, fname, mime),
        });
        if (fkind === 'image' && typeof showLightbox === 'function') {
          items.push({ sep: true });
          items.push({
            id: 'expand',
            icon: 'maximize',
            label: tr('action_expand'),
            onClick: () => showLightbox(resolvedUrl, { title: fname, downloadUrl: resolvedUrl, rawUrl, downloadName: fname }),
          });
        }
        openCardMenu(btn, items);
      };
    });
    list.querySelectorAll('[data-app-menu]').forEach((btn) => {
      btn.onclick = async (ev) => {
        ev.stopPropagation();
        if (typeof openCardMenu !== 'function') return;
        const appId = btn.dataset.appMenu;
        const fallbackTitle = btn.dataset.appTitle || appId;
        const meta = await fetchAppMetaForCard(appId, fallbackTitle, btn);
        const base = typeof peerApiPrefix === 'function' ? peerApiPrefix() : '';
        if (typeof buildAppOverflowMenuItems === 'function') {
          openCardMenu(btn, buildAppOverflowMenuItems(meta, { base, inChat: true }));
          return;
        }
        openCardMenu(btn, []);
      };
    });
    list.querySelectorAll('[data-launch-app]').forEach((btn) => {
      btn.onclick = async () => {
        const appId = btn.dataset.launchApp;
        if (!appId) return;
        const appTitle = btn.closest('.app-card')?.querySelector('.file-card-name')?.textContent?.trim() || appId;
        btn.disabled = true;
        try {
          if (activeRemotePeer && typeof launchRemotePeerHtmlApp === 'function') {
            await launchRemotePeerHtmlApp(activeRemotePeer, appId, appTitle);
          } else if (typeof launchHtmlApp === 'function') {
            await launchHtmlApp(appId, undefined, { id: appId, title: appTitle });
          } else {
            const r = await api('/ui/apps/show', { method: 'POST', body: JSON.stringify({ id: appId, fullscreen: true, host: getAppHostId() }) });
            if (r && r.active_app) openHtmlAppOverlay(r.active_app, { force: true });
          }
        } catch (_) {}
        btn.disabled = false;
      };
    });
    list.querySelectorAll('[data-act-copy]').forEach((btn) => {
      btn.onclick = () => {
        const u = btn.dataset.actCopy;
        if (u) {
          navigator.clipboard?.writeText(u).catch(() => {});
          btn.textContent = tr('copied_url');
          setTimeout(() => { btn.textContent = tr('copy_url'); }, 1500);
        }
      };
    });
    list.querySelectorAll('[data-act-target]').forEach((btn) => {
      btn.onclick = async () => {
        const target = btn.dataset.actTarget;
        const m = getActionBadgeMeta(target, uiState);
        if (m.bridgeFn) {
          const b = bridge();
          if (b && typeof b[m.bridgeFn] === 'function') {
            b[m.bridgeFn]();
          } else {
            await uiAlert(tr('act_need_app_bridge'));
          }
          return;
        }
        btn.disabled = true;
        btn.textContent = tr('running_dots');
        delete actionBadgeErrors[target];
        try {
          let res = null;
          if (target === 'remote_lan') {
            res = await api('/ui/remote/config', { method: 'POST', body: JSON.stringify({ enabled: true }) });
          } else if (target === 'remote_relay') {
            res = await api('/ui/relay/start', { method: 'POST', body: JSON.stringify({ ttl_minutes: 30 }) });
          } else if (target === 'wireless_adb') {
            if (uiState?.adb?.paired) res = await connectAdbFromUi();
            else res = await api('/ui/adb/open_settings', { method: 'POST' });
          } else if (target === 'aicore') {
            res = await api('/ui/aicore/download', { method: 'POST' });
          } else if (target === 'auto_blocker') {
            openAutoBlockerUi();
          } else if (target === 'easy_setup') {
            openSetupWizard();
          }
          if (res && res.ok === false && res.error) {
            actionBadgeErrors[target] = res.error;
          }
        } catch (err) {
          actionBadgeErrors[target] = err?.message || String(err);
        }
        lastEntriesSig = null;
        pollOnce();
      };
    });
    list.querySelectorAll('[data-gh-open]').forEach((btn) => {
      btn.onclick = () => {
        const u = btn.dataset.ghOpen;
        if (!u) return;
        if (bridge()?.openUrl) bridge().openUrl(u);
        else window.open(u, '_blank');
      };
    });
    list.querySelectorAll('[data-gh-ask]').forEach((btn) => {
      btn.onclick = () => {
        const prompt = btn.dataset.ghAsk || '';
        const inp = $('chatInput');
        if (!inp || !prompt) return;
        inp.value = prompt;
        inp.dispatchEvent(new Event('input', { bubbles: true }));
        inp.focus();
      };
    });
    if (uiState) {
      list.querySelectorAll('[data-inline-card]').forEach((cardEl) => {
        bindSettingsContainer(cardEl, uiState);
      });
    }
    bindChatExternalLinks(list);
    hydrateOgpCards(list);
    renderMermaidCards(list);
    if (nearBottom) {
      list.scrollTop = list.scrollHeight;
    }
  }
