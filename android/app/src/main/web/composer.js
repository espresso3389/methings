  /* Composer, @Mention Popup & Attachments */
  const MENTIONS = [
    { handle: '@dev', desc: tr('mention_dev'), icon: null },
    { handle: '@agy', desc: 'Antigravity CLI', icon: '/icons/agy.png' },
    { handle: '@claude', desc: 'Claude Code', icon: '/icons/claude.png' },
    { handle: '@codex', desc: 'OpenAI Codex', icon: '/icons/codex.png' },
    { handle: '@all', desc: tr('mention_all'), icon: null },
  ];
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
    const matched = MENTIONS.filter((m) => m.handle.toLowerCase().includes(q) || m.desc.toLowerCase().includes(q));
    if (!matched.length) { hideMentionPopup(); return; }
    mentionPopup.innerHTML = matched.map((m) => `
      <div class="mention-opt" data-mh="${m.handle}">
        ${m.icon ? `<img src="${m.icon}" alt="" />` : `<span class="mention-opt-badge">@</span>`}
        <span class="mention-opt-handle">${m.handle}</span>
        <span class="mention-opt-desc">${m.desc}</span>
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
    $('composerBox')?.classList.toggle('has-draft', hasText || hasAttach);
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
  $('fileInput').addEventListener('change', (e) => {
    const id = draftId;
    const file = e.target.files?.[0];
    if (!file) return;
    const MAX_BYTES = 25 * 1024 * 1024;
    if (file.size > MAX_BYTES) {
      alert(currentLang() === 'ja'
        ? `ファイルサイズが大きすぎます（上限 25 MB / 選択: ${(file.size / 1048576).toFixed(1)} MB）`
        : `File is too large (max 25 MB / selected: ${(file.size / 1048576).toFixed(1)} MB)`);
      e.target.value = '';
      return;
    }
    const mime = (file.type || '').toLowerCase();
    const fname = file.name || 'file';
    const isTextExt = /\.(txt|md|json|csv|py|js|ts|tsx|jsx|kt|java|html|htm|css|xml|yaml|yml|toml|sh|log|c|cpp|h|hpp|rs|go|sql)$/i.test(fname);
    const isAudio = mime.startsWith('audio/') || /\.(mp3|m4a|wav|ogg|opus|aac|flac)$/i.test(fname);
    const isVideo = mime.startsWith('video/') || /\.(mp4|m4v|webm|mov|mkv)$/i.test(fname);
    if (mime.startsWith('image/')) {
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
      const kind = isAudio ? 'audio' : (isVideo ? 'video' : 'file');
      const icon = isAudio ? '🎵' : (isVideo ? '🎬' : '📎');
      const sz = file.size >= 1048576 ? `${(file.size / 1048576).toFixed(1)} MB` : `${Math.max(1, Math.round(file.size / 1024))} KB`;
      pendingAttachment = { name: fname, file, mime: mime || 'application/octet-stream', kind, size: file.size };
      $('attachName').textContent = `${icon} ${fname} (${sz})`;
      $('attachPreview').classList.add('visible'); syncComposerHasDraft();
    }
    e.target.value = '';
  });
  $('btnClearAttach').addEventListener('click', () => {
    pendingAttachment = null;
    $('attachPreview').classList.remove('visible'); syncComposerHasDraft();
  });

  async function sendPrompt(overrideText, opts = {}) {
    if (sending || !draftId) return;
    const sid = draftId;
    const cli = uiState.termux.selected_cli;
    const original = chatInput.value;
    const attachment = opts.retry ? null : pendingAttachment;
    const isRunning = !!uiState.status.running;
    const text = (overrideText ?? original).trim();
    const captureNow = !!opts.captureNow;
    if (!text && !attachment && !captureNow) return;
    if (opts.retry && isRunning) return alert(tr('session_busy'));
    sending = true;
    $('btnSend').disabled = true;
    $('chatNotice').textContent = '';
    try {
      const payload = {
        session_id: sid,
        selected_cli: cli,
        prompt: text,
        sender: '@user',
        wait: false,
        interrupt: opts.interrupt ?? isRunning,
        capture_now: captureNow,
      };
      if (attachment?.image_base64) {
        payload.image_base64 = attachment.image_base64;
        payload.image_name = attachment.name;
      } else if (attachment?.text) {
        payload.prompt = `${text}\n\nAttached file \`${attachment.name}\`:\n\`\`\`\n${attachment.text}\n\`\`\``;
      } else if (attachment?.file) {
        const att = attachment;
        $('attachName').textContent = tr('uploading', { name: att.name });
        const upUrl = `/ui/upload?filename=${encodeURIComponent(att.name)}&mime=${encodeURIComponent(att.mime || 'application/octet-stream')}`;
        const upRes = await fetch(upUrl, {
          method: 'POST',
          headers: { 'Content-Type': att.mime || 'application/octet-stream' },
          body: att.file,
        });
        const upJson = await upRes.json();
        if (!upJson.ok) throw new Error('upload');
        const meta = {
          url: upJson.url,
          filename: upJson.filename,
          mime_type: upJson.mime_type,
          size_bytes: upJson.size_bytes,
          kind: upJson.kind,
          local_path: upJson.local_path,
        };
        const marker = `[[MEDIA_ATTACHMENT:${JSON.stringify(meta)}]]`;
        payload.prompt = text ? `${text}\n\n${marker}` : marker;
      }
      await checkedApi('/chat', payload);
      if (sid === draftId) {
        if ((overrideText == null || captureNow) && chatInput.value === original) {
          chatInput.value = '';
          chatInput.dispatchEvent(new Event('input'));
        }
        if (attachment && pendingAttachment === attachment) $('btnClearAttach').click();
      } else if (overrideText == null && drafts.get(sid) === original) {
        writeDraft(sid, '');
      }
      pollOnce();
    } catch (err) {
      if (attachment && pendingAttachment === attachment) $('attachName').textContent = attachment.name;
      const notice = $('chatNotice');
      notice.textContent = failureText(err) + ' ';
      if (sid === draftId && !captureNow && !opts.retry && overrideText == null) {
        const retry = document.createElement('button');
        retry.className = 'btn outline';
        retry.textContent = tr('retry_send');
        retry.onclick = () => sendPrompt();
        notice.append(retry);
      }
    } finally {
      sending = false;
      $('btnSend').disabled = !isAgentReady(uiState);
    }
  }
  $('btnSend').addEventListener('click', () => sendPrompt());
  $('btnStop').addEventListener('click', async () => {
    await api('/cancel', { method: 'POST' });
    pollOnce();
  });
  $('btnSnapNow').addEventListener('click', () => {
    const typed = chatInput.value.trim();
    sendPrompt(typed || tr('snap_default_prompt'), { interrupt: true, captureNow: true });
  });
