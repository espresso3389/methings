  /* Composer, @Mention Popup & Attachments */
  function getMentions() {
    const list = [];
    const peers = Array.isArray(uiState?.peers?.peers) ? uiState.peers.peers : [];
    for (const p of peers) {
      const h = (p.handle || p.id || '').trim();
      if (!h) continue;
      const onlineMark = p.online === true ? ' 🟢' : '';
      list.push({
        handle: '@' + h,
        desc: `me.me · ${p.name || h}${onlineMark}`,
        icon: null,
        badge: 'me',
      });
    }
    list.push(
      { handle: '@dev', desc: tr('mention_dev'), icon: null, badge: '@' },
      { handle: '@agy', desc: 'Antigravity CLI', icon: '/icons/agy.png', badge: null },
      { handle: '@claude', desc: 'Claude Code', icon: '/icons/claude.png', badge: null },
      { handle: '@codex', desc: 'OpenAI Codex', icon: '/icons/codex.png', badge: null },
      { handle: '@all', desc: tr('mention_all'), icon: null, badge: '@' },
    );
    return list;
  }
  function canUseComposer(st) {
    if (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) return true;
    return isAgentReady(st) || Number(st?.peers?.peer_count || 0) > 0;
  }
  function startPeerMention(handle) {
    const clean = String(handle || '').replace(/^@+/, '').trim();
    if (!clean) return;
    if (typeof switchTab === 'function' && activeTab !== 'agent') {
      switchTab('agent');
    }
    const prefix = `@${clean} `;
    const cur = chatInput.value || '';
    if (!cur.toLowerCase().startsWith(prefix.toLowerCase())) {
      chatInput.value = cur.trim() ? `${prefix}${cur.trimStart()}` : prefix;
    }
    chatInput.dispatchEvent(new Event('input'));
    hideMentionPopup();
    chatInput.focus();
    try {
      const end = chatInput.value.length;
      chatInput.setSelectionRange(end, end);
    } catch (_) {}
  }
  const chatInput = $('chatInput');
  let draftId = '';
  let sending = false;
  const drafts = new Map();
  const draftKey = id => 'methings.draft.' + id;
  function writeDraft(id, value) {
    if (!id) return;
    if (value) drafts.set(id, value);
    else drafts.delete(id);
    try {
      if (value) sessionStorage.setItem(draftKey(id), value);
      else sessionStorage.removeItem(draftKey(id));
    } catch (_) { $('chatNotice').textContent = tr('save_failed'); }
  }
  function forgetSession(id) {
    writeDraft(id, '');
  }
  function switchDraft(id) {
    if (!id || id === draftId) return;
    if (draftId) {
      writeDraft(draftId, chatInput.value);
      if ($('customModelInput')) closeModal();
      $('btnClearAttach').click();
    }
    draftId = id;
    $('chatNotice').textContent = '';
    let value = drafts.get(id);
    try { value ??= sessionStorage.getItem(draftKey(id)); } catch (_) {}
    chatInput.value = value || '';
    chatInput.dispatchEvent(new Event('input'));
    hideMentionPopup();
  }

  const mentionPopup = $('mentionPopup');
  let mentionTriggerStart = -1;

  function hideMentionPopup() {
    mentionPopup.classList.remove('visible');
    mentionTriggerStart = -1;
  }

  function showMentionPopup(queryText) {
    const q = (queryText || '').toLowerCase();
    const matched = getMentions().filter((m) => m.handle.toLowerCase().includes(q) || m.desc.toLowerCase().includes(q));
    if (!matched.length) { hideMentionPopup(); return; }
    mentionPopup.innerHTML = matched.map((m) => `
      <div class="mention-opt" data-mh="${esc(m.handle)}">
        ${m.icon
          ? `<img src="${m.icon}" alt="" />`
          : `<span class="mention-opt-badge"${m.badge === 'me' ? ' style="background:rgba(34,211,238,0.18);color:var(--cyan);font-size:10px;font-weight:700"' : ''}>${esc(m.badge || '@')}</span>`}
        <span class="mention-opt-handle">${esc(m.handle)}</span>
        <span class="mention-opt-desc">${esc(m.desc)}</span>
      </div>
    `).join('');
    mentionPopup.classList.add('visible');
    mentionPopup.querySelectorAll('[data-mh]').forEach((el) => {
      el.onclick = () => {
        const handle = el.dataset.mh;
        const val = chatInput.value;
        const pos = chatInput.selectionStart ?? val.length;
        if (mentionTriggerStart >= 0) {
          const before = val.slice(0, mentionTriggerStart);
          const after = val.slice(pos);
          chatInput.value = `${before}${handle} ${after}`;
          const nextPos = before.length + handle.length + 1;
          chatInput.setSelectionRange(nextPos, nextPos);
        } else {
          const prefix = val.length && !val.endsWith(' ') ? ' ' : '';
          chatInput.value = `${val}${prefix}${handle} `;
        }
        hideMentionPopup();
        chatInput.dispatchEvent(new Event('input'));
        chatInput.focus();
      };
    });
  }

  const mdDraftPreview = $('mdDraftPreview');
  function updateMdDraftPreview() {
    if (!mdDraftPreview) return;
    const raw = chatInput.value || '';
    const hasMd = /(\*\*[^*\n]+\*\*|\*[^*\n]+\*|`[^`\n]+`|~~[^~\n]+~~|```|''')/.test(raw);
    if (!hasMd || !raw.trim()) {
      mdDraftPreview.classList.remove('visible');
      mdDraftPreview.innerHTML = '';
      return;
    }
    // Auto-close an unclosed ``` or ''' fence in the live preview only
    let previewSrc = raw;
    const btCount = (previewSrc.match(/```/g) || []).length;
    if (btCount % 2 === 1) previewSrc += '\n```';
    const sqCount = (previewSrc.match(/'''/g) || []).length;
    if (sqCount % 2 === 1) previewSrc += "\n'''";
    mdDraftPreview.innerHTML = `<div class="md-draft-label">Markdown Preview</div>${renderMd(previewSrc)}`;
    mdDraftPreview.classList.add('visible');
  }
  function wrapChatSelection(beforeTok, afterTok) {
    const start = chatInput.selectionStart ?? chatInput.value.length;
    const end = chatInput.selectionEnd ?? start;
    const val = chatInput.value;
    const sel = val.slice(start, end);
    const next = val.slice(0, start) + beforeTok + sel + afterTok + val.slice(end);
    chatInput.value = next;
    const cStart = start + beforeTok.length;
    const cEnd = cStart + sel.length;
    chatInput.setSelectionRange(cStart, cEnd);
    chatInput.dispatchEvent(new Event('input'));
  }

  function syncComposerHasDraft() {
    const hasText = !!(chatInput.value && chatInput.value.trim().length > 0);
    const hasAttach = !!$('attachPreview')?.classList.contains('visible');
    const hasQuote = !!$('quotePreview')?.classList.contains('visible');
    $('composerBox')?.classList.toggle('has-draft', hasText || hasAttach || hasQuote);
  }
  chatInput.addEventListener('input', () => {
    writeDraft(draftId, chatInput.value);
    syncComposerHasDraft();
    chatInput.style.height = 'auto';
    chatInput.style.height = Math.min(chatInput.scrollHeight, 140) + 'px';
    chatInput.style.overflowY = chatInput.scrollHeight > 140 ? 'auto' : 'hidden';
    updateMdDraftPreview();
    const pos = chatInput.selectionStart ?? chatInput.value.length;
    const before = chatInput.value.slice(0, pos);
    const m = before.match(/(^|\s)(@[a-zA-Z0-9_-]*)$/);
    if (m) {
      mentionTriggerStart = pos - m[2].length;
      showMentionPopup(m[2]);
    } else {
      hideMentionPopup();
    }
  });
  chatInput.addEventListener('keydown', (e) => {
    if (e.key === 'Escape' && mentionPopup.classList.contains('visible')) {
      e.preventDefault();
      hideMentionPopup();
      return;
    }
    if ((e.ctrlKey || e.metaKey) && !e.isComposing) {
      const k = e.key.toLowerCase();
      if (k === 'b') { e.preventDefault(); wrapChatSelection('**', '**'); return; }
      if (k === 'i') { e.preventDefault(); wrapChatSelection('*', '*'); return; }
      if (k === 'e') { e.preventDefault(); wrapChatSelection('`', '`'); return; }
      if (k === 'c' && e.shiftKey) { e.preventDefault(); wrapChatSelection('```\n', '\n```'); return; }
    }
    if ((e.ctrlKey || e.metaKey) && e.key === 'Enter' && !e.isComposing) {
      e.preventDefault();
      hideMentionPopup();
      sendPrompt();
    }
  });
  $('btnAttach').addEventListener('click', () => $('fileInput').click());
  $('btnMentionAt').addEventListener('click', () => {
    if (mentionPopup.classList.contains('visible')) {
      hideMentionPopup();
      return;
    }
    const pos = chatInput.selectionStart ?? chatInput.value.length;
    const val = chatInput.value;
    const needSpace = pos > 0 && !/\s/.test(val[pos - 1]);
    const ins = needSpace ? ' @' : '@';
    chatInput.value = val.slice(0, pos) + ins + val.slice(pos);
    const newPos = pos + ins.length;
    chatInput.setSelectionRange(newPos, newPos);
    mentionTriggerStart = newPos - 1;
    chatInput.dispatchEvent(new Event('input'));
    showMentionPopup('@');
    chatInput.focus();
  });
  function attachFile(file) {
    const id = draftId;
    if (!file) return;
    const MAX_BYTES = 25 * 1024 * 1024;
    if (file.size > MAX_BYTES) {
      alert(currentLang() === 'ja'
        ? `ファイルサイズが大きすぎます（上限 25 MB / 選択: ${(file.size / 1048576).toFixed(1)} MB）`
        : `File is too large (max 25 MB / selected: ${(file.size / 1048576).toFixed(1)} MB)`);
      return;
    }
    const mime = (file.type || '').toLowerCase();
    const fname = file.name || 'file';
    const isImage = mime.startsWith('image/') || /\.(png|jpe?g|webp|gif|bmp)$/i.test(fname);
    const isTextExt = /\.(txt|md|json|csv|py|js|ts|tsx|jsx|kt|java|html|htm|css|xml|yaml|yml|toml|sh|log|c|cpp|h|hpp|rs|go|sql)$/i.test(fname);
    const isAudio = mime.startsWith('audio/') || /\.(mp3|m4a|wav|ogg|opus|aac|flac)$/i.test(fname);
    const isVideo = mime.startsWith('video/') || /\.(mp4|m4v|webm|mov|mkv)$/i.test(fname);
    const attachAsBinary = () => {
      const kind = isAudio ? 'audio' : (isVideo ? 'video' : 'file');
      const icon = isAudio ? '🎵' : (isVideo ? '🎬' : '📎');
      const sz = file.size >= 1048576 ? `${(file.size / 1048576).toFixed(1)} MB` : `${Math.max(1, Math.round(file.size / 1024))} KB`;
      const label = `${icon} ${fname} (${sz})`;
      pendingAttachment = { name: fname, label, file, mime: mime || 'application/octet-stream', kind, size: file.size };
      $('attachName').textContent = label;
      $('attachPreview').classList.remove('uploading');
      $('attachPreview').classList.add('visible'); syncComposerHasDraft();
    };
    if (isImage) {
      const reader = new FileReader();
      reader.onload = () => {
        if (id !== draftId) return;
        const img = new Image();
        img.onload = () => {
          if (id !== draftId) return;
          const maxEdge = 1600;
          const scale = Math.min(1, maxEdge / Math.max(img.width, img.height));
          const canvas = document.createElement('canvas');
          canvas.width = Math.max(1, Math.round(img.width * scale));
          canvas.height = Math.max(1, Math.round(img.height * scale));
          canvas.getContext('2d').drawImage(img, 0, 0, canvas.width, canvas.height);
          const dataUrl = canvas.toDataURL('image/jpeg', 0.88);
          const b64 = dataUrl.split(',')[1] || '';
          const jpgName = fname.replace(/\.[^.]+$/, '') + '.jpg';
          pendingAttachment = { name: jpgName, image_base64: b64 };
          $('attachName').textContent = `🖼 ${jpgName} (${canvas.width}×${canvas.height})`;
          $('attachPreview').classList.add('visible'); syncComposerHasDraft();
        };
        img.onerror = () => {
          if (id !== draftId) return;
          attachAsBinary();
        };
        img.src = String(reader.result || '');
      };
      reader.readAsDataURL(file);
    } else if ((mime.startsWith('text/') || isTextExt) && file.size <= 128 * 1024) {
      const reader = new FileReader();
      reader.onload = () => {
        if (id !== draftId) return;
        pendingAttachment = { name: fname, text: String(reader.result || '').slice(0, 12000) };
        $('attachName').textContent = `📄 ${fname}`;
        $('attachPreview').classList.add('visible'); syncComposerHasDraft();
      };
      reader.readAsText(file);
    } else {
      attachAsBinary();
    }
  }
  $('fileInput').addEventListener('change', (e) => {
    const file = e.target.files?.[0];
    if (file) attachFile(file);
    e.target.value = '';
  });
  function hasDraggedFiles(e) {
    const dt = e.dataTransfer;
    if (!dt) return false;
    if (dt.types && Array.from(dt.types).includes('Files')) return true;
    return !!(dt.files && dt.files.length > 0);
  }
  const dropHost = $('page-agent') || $('composerBox');
  const composerBoxEl = $('composerBox');
  let dragDepth = 0;
  function clearDragHighlight() {
    dragDepth = 0;
    composerBoxEl?.classList.remove('drag-over');
  }
  if (dropHost && composerBoxEl) {
    dropHost.addEventListener('dragenter', (e) => {
      if (!hasDraggedFiles(e)) return;
      e.preventDefault();
      dragDepth++;
      composerBoxEl.classList.add('drag-over');
    });
    dropHost.addEventListener('dragover', (e) => {
      if (!hasDraggedFiles(e)) return;
      e.preventDefault();
      if (e.dataTransfer) e.dataTransfer.dropEffect = 'copy';
      composerBoxEl.classList.add('drag-over');
    });
    dropHost.addEventListener('dragleave', (e) => {
      if (dragDepth <= 0) return;
      dragDepth = Math.max(0, dragDepth - 1);
      if (dragDepth === 0) composerBoxEl.classList.remove('drag-over');
    });
    dropHost.addEventListener('drop', (e) => {
      if (!hasDraggedFiles(e)) return;
      e.preventDefault();
      clearDragHighlight();
      const files = e.dataTransfer?.files;
      if (!files || !files.length) return;
      attachFile(files[0]);
      if (files.length > 1) {
        $('chatNotice').textContent = tr('drop_single_note', { name: files[0].name || 'file' });
      }
      chatInput.focus();
    });
    window.addEventListener('dragend', clearDragHighlight);
  }
  chatInput.addEventListener('paste', (e) => {
    const files = e.clipboardData?.files;
    if (files && files.length > 0) {
      e.preventDefault();
      attachFile(files[0]);
    }
  });
  function formatUploadSize(bytes) {
    if (bytes >= 1048576) return `${(bytes / 1048576).toFixed(1)} MB`;
    return `${Math.round(bytes / 1024)} KB`;
  }
  function setAttachUploadUi(active, sentBytes = 0, totalBytes = 0, indeterminate = false) {
    const box = $('attachPreview');
    const pctEl = $('attachPct');
    const prog = $('attachProg');
    const fill = $('attachProgFill');
    if (!box) return;
    if (!active) {
      box.classList.remove('uploading');
      if (pctEl) pctEl.textContent = '';
      if (prog) prog.classList.remove('indeterminate');
      if (fill) fill.style.width = '0%';
      return;
    }
    box.classList.add('uploading');
    if (indeterminate || totalBytes <= 0) {
      if (pctEl) pctEl.textContent = totalBytes > 0 ? formatUploadSize(totalBytes) : '';
      if (prog) prog.classList.add('indeterminate');
      if (fill) fill.style.width = '';
      return;
    }
    const pct = Math.max(0, Math.min(100, Math.round((sentBytes / totalBytes) * 100)));
    if (pctEl) pctEl.textContent = `${formatUploadSize(sentBytes)} / ${formatUploadSize(totalBytes)} · ${pct}%`;
    if (prog) prog.classList.remove('indeterminate');
    if (fill) fill.style.width = `${Math.max(4, pct)}%`;
  }
  $('btnClearAttach').addEventListener('click', () => {
    pendingAttachment = null;
    setAttachUploadUi(false);
    $('attachPreview').classList.remove('visible'); syncComposerHasDraft();
  });

  // Portable Quote Chip (persists across chat & me.me device switches!)
  var pendingQuote = null;
  function renderQuotePreview() {
    const box = $('quotePreview');
    if (!box) return;
    const q = pendingQuote;
    if (!q) {
      box.classList.remove('visible', 'from-peer');
      if ($('quoteThumb')) { $('quoteThumb').style.display = 'none'; $('quoteThumb').src = ''; }
      return;
    }
    const curTargetPeerId = (typeof activeRemotePeer !== 'undefined' && activeRemotePeer) ? activeRemotePeer.id : '';
    const isCrossDevice = (q.peerId || '') !== curTargetPeerId;
    box.classList.add('visible');
    box.classList.toggle('from-peer', !!q.isRemote || isCrossDevice);
    const srcEl = $('quoteSource');
    if (srcEl) {
      const sessLbl = (!q.sessionTitle || q.sessionTitle === 'New Chat') ? tr('new_chat_title') : q.sessionTitle;
      srcEl.textContent = `${q.deviceName} · ${sessLbl}`;
    }
    const exEl = $('quoteExcerpt');
    if (exEl) {
      const snippet = (q.text || '').replace(/\s+/g, ' ').trim();
      exEl.textContent = snippet || (q.imageUrl ? tr('quote_image_label') : '');
    }
    const thumb = $('quoteThumb');
    if (thumb) {
      if (q.imageUrl) {
        thumb.src = q.imageUrl;
        thumb.style.display = 'block';
      } else {
        thumb.style.display = 'none';
        thumb.src = '';
      }
    }
    const ctxBtn = $('btnQuoteToggleCtx');
    if (ctxBtn) {
      const hasSur = (q.prevEntries?.length || 0) + (q.nextEntries?.length || 0) > 0;
      ctxBtn.style.display = hasSur ? 'inline-flex' : 'none';
      ctxBtn.classList.toggle('active', !!q.includeContext);
      ctxBtn.textContent = q.includeContext ? tr('quote_with_ctx') : tr('quote_only_this');
    }
  }
  function setPendingQuote(q) {
    pendingQuote = q || null;
    renderQuotePreview();
    if (typeof syncComposerHasDraft === 'function') syncComposerHasDraft();
    if (q) chatInput.focus();
  }
  $('btnClearQuote')?.addEventListener('click', () => setPendingQuote(null));
  $('btnQuoteToggleCtx')?.addEventListener('click', () => {
    if (!pendingQuote) return;
    pendingQuote.includeContext = !pendingQuote.includeContext;
    renderQuotePreview();
  });

  function buildQuotedPromptBlock(q, targetPeerId) {
    if (!q) return '';
    const clip = (s, max) => {
      const clean = String(s || '').trim();
      return clean.length > max ? (clean.slice(0, max) + '… [truncated]') : clean;
    };
    const isCrossDevice = (q.peerId || '') !== (targetPeerId || '');
    const items = [];
    if (q.includeContext && Array.isArray(q.prevEntries)) {
      for (const p of q.prevEntries) items.push({ ...p, isMain: false });
    }
    items.push({ id: q.entryId, role: q.role, sender: q.sender, text: q.text, isMain: true });
    if (q.includeContext && Array.isArray(q.nextEntries)) {
      for (const n of q.nextEntries) items.push({ ...n, isMain: false });
    }
    const perCap = q.includeContext ? 350 : 500;
    const headerParts = [];
    if (isCrossDevice) {
      const hPart = q.deviceHandle ? ` (@${q.deviceHandle})` : '';
      headerParts.push(`device: ${q.deviceName}${hPart}`);
    }
    if (q.sessionId) headerParts.push(`session_id: ${q.sessionId}`);
    if (q.entryId) headerParts.push(`entry_id: ${q.entryId}`);
    if (q.sessionTitle) headerParts.push(`title: "${String(q.sessionTitle).replace(/"/g, "'")}"`);
    const lines = [`[Quoted context | ${headerParts.join(' | ')}]`];
    for (const it of items) {
      const body = clip(it.text, perCap) || (it.isMain && q.imageUrl ? '(image attached)' : '');
      if (!body) continue;
      const prefix = it.isMain && q.includeContext ? '★ ' : '';
      lines.push(`> ${prefix}${it.sender || it.role}: ${body.replace(/\r?\n/g, '\n> ')}`);
    }
    if (q.sessionId) {
      if (isCrossDevice && q.deviceHandle) {
        lines.push(`(If you need more details from that chat, call peer_tool(peer="@${q.deviceHandle}", tool="session_read", arguments={"session_id":"${q.sessionId}","around_entry_id":${q.entryId || 0}}) or peer_chat.)`);
      } else if (!isCrossDevice) {
        lines.push(`(If you need more surrounding context from that chat, call session_read(session_id="${q.sessionId}", around_entry_id=${q.entryId || 0}).)`);
      }
    }
    return lines.join('\n');
  }

  async function fetchImageUrlAsBase64(url) {
    const resp = await fetch(url);
    if (!resp.ok) return '';
    const buf = new Uint8Array(await resp.arrayBuffer());
    let bin = '';
    for (let i = 0; i < buf.length; i += 8192) {
      bin += String.fromCharCode.apply(null, buf.subarray(i, i + 8192));
    }
    return btoa(bin);
  }

  async function sendPrompt(overrideText, opts = {}) {
    const rp = typeof activeRemotePeer !== 'undefined' ? activeRemotePeer : null;
    if (sending || (!rp && !draftId)) return;
    const base = rp ? `/peer/${encodeURIComponent(rp.id)}` : '';
    const sid = rp ? (remotePeerState?.active_session_id || rp.sessionId || '') : draftId;
    const draftKeyId = draftId;
    const cli = rp ? (remotePeerState?.selected_cli || '') : uiState.termux.selected_cli;
    const original = chatInput.value;
    const attachment = opts.retry ? null : pendingAttachment;
    const quote = (opts.retry || overrideText != null) ? null : pendingQuote;
    const isRunning = rp ? !!remotePeerState?.running : !!uiState.status.running;
    const text = (overrideText ?? original).trim();
    const captureNow = !!opts.captureNow;
    if (!text && !attachment && !quote && !captureNow) return;
    if (opts.retry && isRunning) return alert(tr('session_busy'));
    sending = true;
    $('btnSend').disabled = true;
    $('chatNotice').textContent = '';
    try {
      const quoteBlock = quote ? buildQuotedPromptBlock(quote, rp?.id || '') : '';
      const combinedPrompt = quoteBlock
        ? (text ? `${quoteBlock}\n\n${text}` : quoteBlock)
        : text;
      const payload = {
        prompt: combinedPrompt,
        sender: '@user',
        wait: false,
        interrupt: opts.interrupt ?? isRunning,
        capture_now: captureNow,
      };
      if (sid) payload.session_id = sid;
      if (cli) payload.selected_cli = cli;
      if (attachment?.image_base64) {
        payload.image_base64 = attachment.image_base64;
        payload.image_name = attachment.name;
      } else if (attachment?.text) {
        payload.prompt = `${combinedPrompt}\n\nAttached file \`${attachment.name}\`:\n\`\`\`\n${attachment.text}\n\`\`\``;
      } else if (attachment?.file) {
        const att = attachment;
        $('attachName').textContent = tr('uploading', { name: att.name });
        const rawBytes = new Uint8Array(await att.file.arrayBuffer());
        const mimeType = att.mime || 'application/octet-stream';
        const CHUNK_BYTES = 384 * 1024;
        let upJson = null;
        if ((window.__mtE2eeRemote || !!rp) && rawBytes.byteLength > CHUNK_BYTES) {
          const totalChunks = Math.ceil(rawBytes.byteLength / CHUNK_BYTES);
          const uploadId = `u${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 10)}`;
          setAttachUploadUi(true, 0, rawBytes.byteLength, false);
          for (let i = 0; i < totalChunks; i++) {
            const end = Math.min(rawBytes.byteLength, (i + 1) * CHUNK_BYTES);
            const slice = rawBytes.subarray(i * CHUNK_BYTES, end);
            const upUrl = `${base}/ui/upload?filename=${encodeURIComponent(att.name)}&mime=${encodeURIComponent(mimeType)}&upload_id=${encodeURIComponent(uploadId)}&chunk_index=${i}&total_chunks=${totalChunks}`;
            const upRes = await fetch(upUrl, {
              method: 'POST',
              headers: { 'Content-Type': mimeType },
              body: slice,
            });
            upJson = await upRes.json();
            if (!upJson.ok) throw new Error('upload');
            setAttachUploadUi(true, end, rawBytes.byteLength, false);
          }
        } else {
          setAttachUploadUi(true, 0, rawBytes.byteLength, true);
          const upUrl = `${base}/ui/upload?filename=${encodeURIComponent(att.name)}&mime=${encodeURIComponent(mimeType)}`;
          const upRes = await fetch(upUrl, {
            method: 'POST',
            headers: { 'Content-Type': mimeType },
            body: rawBytes,
          });
          upJson = await upRes.json();
          if (!upJson.ok) throw new Error('upload');
          setAttachUploadUi(true, rawBytes.byteLength, rawBytes.byteLength, false);
        }
        const meta = {
          url: upJson.url,
          filename: upJson.filename,
          mime_type: upJson.mime_type,
          size_bytes: upJson.size_bytes,
          kind: upJson.kind,
          local_path: upJson.local_path,
        };
        const marker = `[[MEDIA_ATTACHMENT:${JSON.stringify(meta)}]]`;
        payload.prompt = combinedPrompt ? `${combinedPrompt}\n\n${marker}` : marker;
      } else if (quote?.imageUrl) {
        try {
          const b64 = await fetchImageUrlAsBase64(quote.imageUrl);
          if (b64) {
            payload.image_base64 = b64;
            payload.image_name = `quote_${quote.entryId || 'img'}.jpg`;
          }
        } catch (_) {}
      }
      await checkedApi(`${base}/chat`, payload);
      if (quote && pendingQuote === quote) setPendingQuote(null);
      if (draftKeyId === draftId) {
        if ((overrideText == null || captureNow) && chatInput.value === original) {
          chatInput.value = '';
          chatInput.dispatchEvent(new Event('input'));
        }
        if (attachment && pendingAttachment === attachment) $('btnClearAttach').click();
      } else if (overrideText == null && drafts.get(draftKeyId) === original) {
        writeDraft(draftKeyId, '');
      }
      if (rp) lastRemoteEntriesRev = null;
      pollOnce();
    } catch (err) {
      setAttachUploadUi(false);
      if (attachment && pendingAttachment === attachment) $('attachName').textContent = attachment.label || attachment.name;
      const notice = $('chatNotice');
      notice.textContent = failureText(err) + ' ';
      if (draftKeyId === draftId && !captureNow && !opts.retry && overrideText == null) {
        const retry = document.createElement('button');
        retry.className = 'btn outline';
        retry.textContent = tr('retry_send');
        retry.onclick = () => sendPrompt();
        notice.append(retry);
      }
    } finally {
      sending = false;
      $('btnSend').disabled = !canUseComposer(uiState);
    }
  }
  $('btnSend').addEventListener('click', () => sendPrompt());
  $('btnStop').addEventListener('click', async () => {
    const base = (typeof activeRemotePeer !== 'undefined' && activeRemotePeer)
      ? `/peer/${encodeURIComponent(activeRemotePeer.id)}`
      : '';
    await api(`${base}/cancel`, { method: 'POST' });
    pollOnce();
  });
  $('btnSnapNow').addEventListener('click', () => {
    const typed = chatInput.value.trim();
    sendPrompt(typed || tr('snap_default_prompt'), { interrupt: true, captureNow: true });
  });
