  /* Offline single-pass syntax highlighter (C/C++/Arduino .ino, JS/TS/JSON, Python, Kotlin, Shell) */
  function isMarkdownFile(filename) {
    return /\.(md|markdown|mdown|mkd)$/i.test(String(filename || ''));
  }

  function isSourceFile(filename, mime) {
    return /\.(ino|pde|arduino|c|cc|cpp|cxx|h|hh|hpp|hxx|s|asm|py|pyw|js|mjs|cjs|ts|tsx|jsx|kt|kts|java|dart|swift|rs|go|rb|php|lua|sh|bash|zsh|ps1|sql|html?|css|xml|svg|jsonl?|ya?ml|toml|ini|conf|txt|md|csv|tsv|log)$/i.test(filename)
      || /^(text\/|application\/(javascript|json|xml)(;|$))/.test(mime);
  }

  function guessCodeLang(filename) {
    const ext = String(filename || '').split('.').pop().toLowerCase();
    if (/^(ino|pde|c|cpp|cc|cxx|h|hpp|hh|hxx|arduino)$/.test(ext)) return 'cpp';
    if (/^(py|pyw)$/.test(ext)) return 'python';
    if (/^(sh|bash|zsh|yaml|yml|toml|conf|env)$/.test(ext)) return 'sh';
    return ext || 'js';
  }

  function highlightCode(raw, lang = 'js') {
    const src = String(raw || '');
    const l = String(lang || '').toLowerCase();
    const isCpp = /^(ino|c|cpp|cc|cxx|c\+\+|h|hpp|hh|arduino)$/.test(l);
    const isPyOrSh = /^(py|python|sh|bash|zsh|yaml|yml|toml)$/.test(l);
    const rx = isCpp
      ? /(\/\/[^\n]*|\/\*[\s\S]*?\*\/|^\s*#[ \t]*(?:include|define|undef|ifdef|ifndef|if|elif|else|endif|pragma|error|warning)\b[^\n]*|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|\b0x[0-9a-fA-F]+[uUlL]*\b|\b0b[01]+[uUlL]*\b|\b\d+(?:\.\d+)?[fFuUlL]*\b|\b(?:void|bool|char|byte|short|int|long|float|double|signed|unsigned|auto|const|constexpr|static|volatile|inline|extern|register|struct|union|enum|class|namespace|using|typedef|template|typename|public|private|protected|virtual|override|final|friend|operator|new|delete|this|nullptr|NULL|true|false|return|if|else|for|while|do|switch|case|default|break|continue|goto|try|catch|throw|sizeof|static_cast|reinterpret_cast|const_cast|uint8_t|uint16_t|uint32_t|uint64_t|int8_t|int16_t|int32_t|int64_t|size_t|String)\b|\b(?:setup|loop|Serial|Serial1|Serial2|Wire|SPI|M5|M5Unified|FastLED|WiFi|HIGH|LOW|INPUT|OUTPUT|INPUT_PULLUP|millis|micros|delay|delayMicroseconds|pinMode|digitalWrite|digitalRead|analogRead|analogWrite|constrain|map|min|max|abs|sin|cos|sqrt|printf|snprintf|memcpy|memset)\b|\b[A-Za-z_]\w*(?=\s*\())/gm
      : isPyOrSh
      ? /(#[^\n]*|"""[\s\S]*?"""|'''[\s\S]*?'''|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|\b\d+(?:\.\d+)?\b|\b(?:def|class|return|if|elif|else|for|while|in|not|and|or|is|import|from|as|try|except|finally|with|async|await|yield|pass|break|continue|True|False|None|lambda|raise|local|export|then|fi|done|do|case|esac)\b|\b[A-Za-z_$][\w$]*(?=\s*\())/g
      : /(\/\/[^\n]*|\/\*[\s\S]*?\*\/|`(?:\\.|[^`\\])*`|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|\b0x[0-9a-fA-F]+\b|\b\d+(?:\.\d+)?\b|\b(?:const|let|var|function|async|await|return|if|else|for|while|do|switch|case|default|break|continue|try|catch|finally|throw|new|class|extends|import|export|from|typeof|instanceof|in|of|true|false|null|undefined|this|val|fun|object|data|when|override|private|public|suspend)\b|\b(?:Math|JSON|Date|Object|Array|Promise|Map|Set|Number|String|Boolean|Error|RegExp|console|module|exports|require|tool|sleep|log|ask_ai)\b|\b[A-Za-z_$][\w$]*(?=\s*\())/g;

    let out = '';
    let last = 0;
    let m;
    while ((m = rx.exec(src)) !== null) {
      if (m.index > last) out += esc(src.slice(last, m.index));
      const tok = m[0];
      let cls = '';
      if (tok.startsWith('//') || tok.startsWith('/*') || (isPyOrSh && tok.startsWith('#'))) cls = 'hl-com';
      else if (isCpp && /^\s*#/.test(tok)) cls = 'hl-kw';
      else if (tok[0] === '"' || tok[0] === "'" || tok[0] === '`') cls = 'hl-str';
      else if (/^\d/.test(tok)) cls = 'hl-num';
      else if (isCpp && /^(setup|loop|Serial|Serial1|Serial2|Wire|SPI|M5|M5Unified|FastLED|WiFi|HIGH|LOW|INPUT|OUTPUT|INPUT_PULLUP|millis|micros|delay|delayMicroseconds|pinMode|digitalWrite|digitalRead|analogRead|analogWrite|constrain|map|min|max|abs|sin|cos|sqrt|printf|snprintf|memcpy|memset)$/.test(tok)) cls = 'hl-bi';
      else if (isCpp && /^(void|bool|char|byte|short|int|long|float|double|signed|unsigned|auto|const|constexpr|static|volatile|inline|extern|register|struct|union|enum|class|namespace|using|typedef|template|typename|public|private|protected|virtual|override|final|friend|operator|new|delete|this|nullptr|NULL|true|false|return|if|else|for|while|do|switch|case|default|break|continue|goto|try|catch|throw|sizeof|static_cast|reinterpret_cast|const_cast|uint8_t|uint16_t|uint32_t|uint64_t|int8_t|int16_t|int32_t|int64_t|size_t|String)$/.test(tok)) cls = 'hl-kw';
      else if (!isCpp && /^(Math|JSON|Date|Object|Array|Promise|Map|Set|Number|String|Boolean|Error|RegExp|console|module|exports|require|tool|sleep|log|ask_ai)$/.test(tok)) cls = 'hl-bi';
      else if (!isCpp && /^(const|let|var|function|async|await|return|if|else|for|while|do|switch|case|default|break|continue|try|catch|finally|throw|new|class|extends|import|export|from|typeof|instanceof|in|of|true|false|null|undefined|this|val|fun|object|data|when|override|private|public|suspend|def|elif|not|and|or|is|as|except|with|yield|pass|True|False|None|lambda|raise|local|then|fi|done|esac)$/.test(tok)) cls = 'hl-kw';
      else cls = 'hl-fn';
      out += `<span class="${cls}">${esc(tok)}</span>`;
      last = rx.lastIndex;
    }
    if (last < src.length) out += esc(src.slice(last));
    return out;
  }

  function highlightCodeWithLines(raw, lang = 'js') {
    const html = highlightCode(raw, lang);
    const lines = html.split('\n');
    let openTag = '';
    return lines.map((line, i) => {
      let cur = openTag + line;
      const opens = cur.match(/<span class="[^"]+">/g) || [];
      const closes = cur.match(/<\/span>/g) || [];
      if (opens.length > closes.length) {
        openTag = opens[opens.length - 1];
        cur += '</span>';
      } else {
        openTag = '';
      }
      return `<div class="ws-code-line"><span class="ws-ln">${i + 1}</span><span class="ws-lc">${cur || ' '}</span></div>`;
    }).join('');
  }

  function trimEscapedUrl(raw) {
    let url = String(raw || '');
    let trailing = '';
    while (url.length > 0) {
      const last = url[url.length - 1];
      if (last === ';') {
        if (/&(?:amp|lt|gt|quot|#39|#x27);$/i.test(url)) break;
        trailing = last + trailing;
        url = url.slice(0, -1);
      } else if ('.,:!?'.includes(last)) {
        trailing = last + trailing;
        url = url.slice(0, -1);
      } else if (last === ')' || last === ']' || last === '}') {
        const open = last === ')' ? '(' : (last === ']' ? '[' : '{');
        const opens = (url.match(new RegExp('\\' + open, 'g')) || []).length;
        const closes = (url.match(new RegExp('\\' + last, 'g')) || []).length;
        if (closes > opens) {
          trailing = last + trailing;
          url = url.slice(0, -1);
        } else {
          break;
        }
      } else {
        break;
      }
    }
    return { url, trailing };
  }

  function isPreviewablePublicUrl(raw) {
    try {
      const u = new URL(raw);
      if (u.protocol !== 'http:' && u.protocol !== 'https:') return false;
      const h = (u.hostname || '').toLowerCase();
      if (!h || h === 'localhost' || h.endsWith('.localhost') || h.endsWith('.local') || h.endsWith('.internal')) return false;
      if (/^(127\.|10\.|192\.168\.|169\.254\.|0\.|172\.(?:1[6-9]|2\d|3[01])\.)/.test(h)) return false;
      if (h === '::1' || h === '[::1]') return false;
      if ((h === 'methings.org' || h === 'www.methings.org') && (u.pathname.startsWith('/r/') || u.pathname === '/m/pair' || u.pathname.startsWith('/m/pair/'))) {
        return false;
      }
      return true;
    } catch (_) {
      return false;
    }
  }

  function extractPreviewUrls(raw, maxCount = 3) {
    let s = String(raw || '');
    if (!s || !/https?:\/\//i.test(s)) return [];
    // Strip fenced code blocks and inline code spans so URLs inside code never render OGP cards
    s = s.replace(/(?:```|''')([a-zA-Z0-9_-]*)\r?\n([\s\S]*?)(?:```|''')/g, ' ');
    s = s.replace(/`[^`]+`/g, ' ');
    const found = [];
    const seen = new Set();
    const add = (candidate) => {
      if (found.length >= maxCount) return;
      const { url } = trimEscapedUrl(candidate);
      if (!url || seen.has(url)) return;
      if (!isPreviewablePublicUrl(url)) return;
      seen.add(url);
      found.push(url);
    };
    const rx = /https?:\/\/[^\s<>"'\u0000\u3000-\u303F\uFF00-\uFFEF]+/gi;
    let m;
    while ((m = rx.exec(s)) !== null) {
      add(m[0]);
      if (found.length >= maxCount) break;
    }
    return found;
  }

  /* Simple, clean Markdown renderer */
  function renderMd(raw) {
    let text = String(raw || '');
    const codeBlocks = [];
    // Support both triple-backtick (```) and triple-single-quote (''') fenced code blocks
    text = text.replace(/(?:```|''')([a-zA-Z0-9_-]*)\r?\n([\s\S]*?)(?:```|''')/g, (_, lang, code) => {
      const idx = codeBlocks.length;
      if (String(lang).toLowerCase() === 'svg' && /<svg[\s>]/i.test(code)) {
        const safeSvg = code
          .replace(/<script[\s\S]*?<\/script>/gi, '')
          .replace(/\son[a-z]+\s*=\s*(['"])[\s\S]*?\1/gi, '');
        codeBlocks.push(`<div class="svg-card">${safeSvg}</div>`);
      } else if (String(lang).toLowerCase() === 'mermaid' && code.trim()) {
        const cleanMmd = code.replace(/\n$/, '').trim();
        codeBlocks.push(`<div class="mermaid-card" data-mermaid="${esc(cleanMmd)}"><pre><code>${esc(cleanMmd)}</code></pre></div>`);
      } else {
        codeBlocks.push(`<pre><code>${highlightCode(code.replace(/\n$/, ''), lang || 'js')}</code></pre>`);
      }
      return `\u0000CB${idx}\u0000`;
    });
    const lines = text.split('\n');
    let html = '';
    let inUl = false;
    let inOl = false;
    const closeLists = () => {
      if (inUl) { html += '</ul>'; inUl = false; }
      if (inOl) { html += '</ol>'; inOl = false; }
    };
    const inline = (s) => {
      const codeSpans = [];
      const linkSpans = [];
      const pushLink = (href, label) => {
        const idx = linkSpans.length;
        linkSpans.push(`<a class="chat-link" href="${href}" target="_blank" rel="noopener noreferrer">${label}</a>`);
        return `\u0000LK${idx}\u0000`;
      };
      const formatEmphasis = (v) => v
        .replace(/~~([^~]+)~~/g, '<del>$1</del>')
        .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
        .replace(/\*([^*]+)\*/g, '<em>$1</em>');
      let out = esc(s).replace(/`([^`]+)`/g, (_, code) => {
        const idx = codeSpans.length;
        codeSpans.push(`<code>${code}</code>`);
        return `\u0000IC${idx}\u0000`;
      });
      out = out
        .replace(/&lt;br\s*\/?&gt;/gi, '<br>')
        .replace(/\[([^\]]+)\]\((https?:\/\/[^)\s]+)\)/g, (_, label, href) => pushLink(href, formatEmphasis(label)))
        .replace(/&lt;(https?:\/\/[^\s<>]+)&gt;/g, (_, href) => {
          const { url, trailing } = trimEscapedUrl(href);
          return url ? pushLink(url, url) + trailing : `&lt;${href}&gt;`;
        })
        .replace(/https?:\/\/[^\s<>"'\u0000\u3000-\u303F\uFF00-\uFFEF]+/g, (rawUrl) => {
          const { url, trailing } = trimEscapedUrl(rawUrl);
          return url ? pushLink(url, url) + trailing : rawUrl;
        });
      out = formatEmphasis(out)
        .replace(/\u0000LK(\d+)\u0000/g, (_, i) => linkSpans[Number(i)])
        .replace(/\u0000IC(\d+)\u0000/g, (_, i) => codeSpans[Number(i)]);
      return out;
    };

    const splitTableRow = (row) => {
      let s = row.trim();
      if (s.startsWith('|')) s = s.slice(1);
      if (s.endsWith('|')) s = s.slice(0, -1);
      const cells = [];
      let cur = '';
      let inCode = false;
      for (let i = 0; i < s.length; i++) {
        const ch = s[i];
        if (ch === '\\' && s[i + 1] === '|') {
          cur += '|';
          i++;
        } else if (ch === '`') {
          inCode = !inCode;
          cur += ch;
        } else if (ch === '|' && !inCode) {
          cells.push(cur.trim());
          cur = '';
        } else {
          cur += ch;
        }
      }
      cells.push(cur.trim());
      return cells;
    };
    const isTableSep = (row) => {
      if (!row || !row.includes('|')) return false;
      const cells = splitTableRow(row);
      return cells.length >= 1 && cells.every((c) => /^:?-{1,}:?$/.test(c));
    };
    const cellAlign = (sep) => {
      if (/^:.*:$/.test(sep)) return 'center';
      if (/:$/.test(sep)) return 'right';
      return 'left';
    };

    for (let li = 0; li < lines.length; li++) {
      const line = lines[li];
      if (/^\u0000CB\d+\u0000$/.test(line.trim())) {
        closeLists();
        html += line.trim();
      } else if (line.includes('|') && li + 1 < lines.length && isTableSep(lines[li + 1])) {
        closeLists();
        const headers = splitTableRow(line);
        const aligns = splitTableRow(lines[li + 1]).map(cellAlign);
        li += 2;
        const rows = [];
        while (li < lines.length && lines[li].trim() !== '' && lines[li].includes('|')) {
          rows.push(splitTableRow(lines[li]));
          li++;
        }
        li--;
        const thead = headers.map((h, ci) => `<th style="text-align:${aligns[ci] || 'left'}">${inline(h)}</th>`).join('');
        const tbody = rows.map((r) => {
          const cols = headers.map((_, ci) => `<td style="text-align:${aligns[ci] || 'left'}">${inline(r[ci] ?? '')}</td>`).join('');
          return `<tr>${cols}</tr>`;
        }).join('');
        html += `<div class="md-table-wrap"><table><thead><tr>${thead}</tr></thead><tbody>${tbody}</tbody></table></div>`;
      } else if (/^---+$/.test(line.trim())) {
        closeLists();
        html += '<hr />';
      } else if (/^####\s+(.+)/.test(line)) {
        closeLists();
        html += `<h3>${inline(line.replace(/^####\s+/, ''))}</h3>`;
      } else if (/^###\s+(.+)/.test(line)) {
        closeLists();
        html += `<h3>${inline(line.replace(/^###\s+/, ''))}</h3>`;
      } else if (/^##\s+(.+)/.test(line)) {
        closeLists();
        html += `<h2>${inline(line.replace(/^##\s+/, ''))}</h2>`;
      } else if (/^#\s+(.+)/.test(line)) {
        closeLists();
        html += `<h1>${inline(line.replace(/^#\s+/, ''))}</h1>`;
      } else if (/^\s*[-*•]\s+(.+)/.test(line)) {
        if (inOl) { html += '</ol>'; inOl = false; }
        if (!inUl) { html += '<ul>'; inUl = true; }
        html += `<li>${inline(line.replace(/^\s*[-*•]\s+/, ''))}</li>`;
      } else if (/^\s*(\d+)\.\s+(.+)/.test(line)) {
        const m = line.match(/^\s*(\d+)\.\s+(.+)/);
        const num = parseInt(m[1], 10);
        if (inUl) { html += '</ul>'; inUl = false; }
        if (!inOl) {
          html += num > 1 ? `<ol start="${num}">` : '<ol>';
          inOl = true;
        }
        html += `<li>${inline(m[2])}</li>`;
      } else if (line.trim() === '') {
        // Keep loose lists open across blank lines when followed by the same list kind
        let next = li + 1;
        while (next < lines.length && lines[next].trim() === '') next++;
        const nextLine = next < lines.length ? lines[next] : '';
        const keepOl = inOl && /^\s*\d+\.\s+/.test(nextLine);
        const keepUl = inUl && /^\s*[-*•]\s+/.test(nextLine);
        if (!keepOl && !keepUl) closeLists();
      } else {
        closeLists();
        html += `<p>${inline(line)}</p>`;
      }
    }
    closeLists();
    return html.replace(/\u0000CB(\d+)\u0000/g, (_, i) => codeBlocks[Number(i)]);
  }
