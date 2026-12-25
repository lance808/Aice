/* Aice Markdown 渲染：把回答与正文的纯文本转成受控 HTML。
   先整体转义再按块级/行内规则拼接，只输出白名单标签，避免正文里的 HTML 直接执行。 */
(function () {
  'use strict';

  const ESCAPE_MAP = { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' };
  const PLACE = '\u0000'; // 行内代码占位符边界，正文里不会出现该字符

  function esc(value) {
    return String(value == null ? '' : value).replace(/[&<>"']/g, (c) => ESCAPE_MAP[c]);
  }

  function stash(list, html) {
    list.push(html);
    return PLACE + (list.length - 1) + PLACE;
  }

  function unstash(text, list) {
    return text.replace(/\u0000(\d+)\u0000/g, (match, index) => list[Number(index)] || '');
  }

  function safeURL(url) {
    const value = String(url == null ? '' : url).trim();
    return /^(https?:\/\/|mailto:)/i.test(value) ? value : ''; // 只放行外链与邮件，javascript: 等协议原样降级为文字
  }

  /* ---------------- 行内规则 ---------------- */
  function inline(rawText, ctx) {
    const stashed = [];
    let text = String(rawText == null ? '' : rawText);
    text = text.replace(/(`+)([\s\S]*?)\1/g, (match, ticks, body) => stash(stashed, `<code>${esc(body.replace(/^ | $/g, ''))}</code>`)); // 行内代码先摘出，强调与引用编号不进入代码
    text = esc(text);
    text = text.replace(/\\(\||\*|_|`|\[|\])/g, '$1'); // 反斜杠转义只还原 Markdown 语法字符
    text = text.replace(/!\[([^\]\n]*)\]\(((?:[^()\s]|\([^()]*\))+)\)/g, (match, alt, url) => {
      const safe = safeURL(url);
      return safe ? `<img src="${safe}" alt="${alt}" loading="lazy" />` : match;
    });
    text = text.replace(/\[([^\[\]\n]*)\]\(((?:[^()\s]|\([^()]*\))+)\)/g, (match, label, url) => {
      const safe = safeURL(url);
      return safe ? `<a href="${safe}" target="_blank" rel="noreferrer noopener">${label}</a>` : match; // 不认识的协议保留原文，不生成可点链接
    });
    text = text.replace(/\*\*([^\n]+?)\*\*/g, '<strong>$1</strong>');
    text = text.replace(/__([^\n_]+?)__/g, '<strong>$1</strong>');
    text = text.replace(/~~([^\n]+?)~~/g, '<del>$1</del>');
    text = text.replace(/(^|[^*])\*([^*\n]+?)\*(?!\*)/g, '$1<em>$2</em>');
    text = text.replace(/(^|[^\w_])_([^_\n]+?)_(?![\w_])/g, '$1<em>$2</em>');
    if (ctx && ctx.citations && ctx.citations.size) {
      text = text.replace(/\[(\d{1,3})\]/g, (match, num) => (ctx.citations.has(Number(num)) ? `<button type="button" class="cite" data-cite-num="${num}">${num}</button>` : match)); // 只有真实引用编号才变成可点角标
    }
    return unstash(text, stashed);
  }

  /* ---------------- 块级规则 ---------------- */
  function listMarker(line) {
    const match = String(line).match(/^(\s*)([-*+]|\d{1,9}[.)])\s+(.*)$/);
    if (!match) return null;
    return { indent: match[1].replace(/\t/g, '    ').length, ordered: /\d/.test(match[2]), text: match[3] };
  }

  function isFence(line) {
    return /^\s{0,3}(`{3,}|~{3,})/.test(String(line));
  }

  function isDivider(line) {
    return /^\s{0,3}([-*_])(\s*\1){2,}\s*$/.test(String(line));
  }

  function splitRow(line) {
    let body = String(line).replace(/\\\|/g, '\u0001').trim();
    if (body.startsWith('|')) body = body.slice(1);
    if (body.endsWith('|')) body = body.slice(0, -1);
    return body.split('|').map((cell) => cell.replace(/\u0001/g, '|').trim());
  }

  function isTableDivider(line) {
    const value = String(line == null ? '' : line).trim();
    if (!value.includes('-') || !value.includes('|')) return false; // 单列 --- 属于分隔线而不是表格
    const cells = splitRow(value);
    return cells.length > 0 && cells.every((cell) => /^:?-+:?$/.test(cell.replace(/\s/g, '')));
  }

  function alignOf(cell) {
    const value = String(cell).trim();
    if (value.startsWith(':') && value.endsWith(':')) return 'center';
    if (value.endsWith(':')) return 'right';
    if (value.startsWith(':')) return 'left';
    return '';
  }

  function isBlockStart(lines, index) {
    const line = lines[index];
    if (isFence(line) || isDivider(line)) return true;
    if (/^\s{0,3}#{1,6}\s+/.test(line)) return true;
    if (/^\s{0,3}>\s?/.test(line)) return true;
    if (listMarker(line)) return true;
    if (String(line).includes('|') && index + 1 < lines.length && isTableDivider(lines[index + 1])) return true;
    return false;
  }

  function renderCode(code, lang) {
    const label = lang ? esc(lang) : 'text';
    const raw = esc(code).replace(/\n/g, '&#10;');
    return `<div class="code-card"><div class="code-head"><span class="code-lang">${label}</span><button type="button" class="code-copy" data-copy-text="${raw}" title="复制代码">复制</button></div><pre><code>${esc(code)}</code></pre></div>`;
  }

  function renderTable(header, aligns, rows, ctx) {
    const cell = (tag, text, index) => {
      const align = aligns[index] || '';
      return `<${tag}${align ? ` style="text-align:${align}"` : ''}>${inline(text, ctx)}</${tag}>`;
    };
    const head = header.map((text, index) => cell('th', text, index)).join('');
    const body = rows.map((row) => `<tr>${header.map((text, index) => cell('td', row[index] || '', index)).join('')}</tr>`).join('');
    return `<div class="md-table"><table><thead><tr>${head}</tr></thead>${body ? `<tbody>${body}</tbody>` : ''}</table></div>`;
  }

  function buildList(items, ctx) {
    let pos = 0;
    const walk = (indent) => {
      const head = items[pos];
      const tag = head.ordered ? 'ol' : 'ul';
      let html = `<${tag}>`;
      while (pos < items.length) {
        const item = items[pos];
        if (item.indent < indent) break;
        if (item.indent > indent) { html += walk(item.indent); continue; }
        if (item.ordered !== head.ordered) break;
        pos += 1;
        let body = inline(item.text, ctx).replace(/\n/g, '<br>');
        if (pos < items.length && items[pos].indent > indent) body += walk(items[pos].indent);
        html += `<li>${body}</li>`;
      }
      return html + `</${tag}>`;
    };
    let html = '';
    while (pos < items.length) html += walk(items[pos].indent);
    return html;
  }

  function renderList(lines, start, ctx, out) {
    const items = [];
    let i = start;
    while (i < lines.length) {
      const line = lines[i];
      if (!line.trim()) {
        if (lines[i + 1] && listMarker(lines[i + 1])) { i += 1; continue; } // 松散列表的空行
        break;
      }
      const marker = listMarker(line);
      if (marker) {
        items.push({ indent: marker.indent, ordered: marker.ordered, text: marker.text });
        i += 1;
        continue;
      }
      const last = items[items.length - 1];
      const indent = line.match(/^\s*/)[0].replace(/\t/g, '    ').length;
      if (last && indent >= last.indent + 2) { last.text += '\n' + line.trim(); i += 1; continue; } // 列表项的补充行
      break;
    }
    if (items.length) out.push(buildList(items, ctx));
    return i;
  }

  function renderBlocks(lines, ctx) {
    const out = [];
    let i = 0;
    while (i < lines.length) {
      const line = lines[i];
      if (!line.trim()) { i += 1; continue; }

      const fence = line.match(/^\s{0,3}(`{3,}|~{3,})\s*([^\s`]*)/);
      if (fence) {
        const marker = fence[1][0];
        const size = fence[1].length;
        const body = [];
        i += 1;
        while (i < lines.length) {
          const closing = lines[i].match(/^\s{0,3}(`{3,}|~{3,})\s*$/);
          if (closing && closing[1][0] === marker && closing[1].length >= size) { i += 1; break; }
          body.push(lines[i]);
          i += 1;
        }
        out.push(renderCode(body.join('\n'), fence[2])); // 未闭合的围栏按剩余内容整体渲染，流式中间态不会露出反引号
        continue;
      }

      const heading = line.match(/^\s{0,3}(#{1,6})\s+(.+?)\s*#*\s*$/);
      if (heading) {
        const level = heading[1].length;
        out.push(`<h${level}>${inline(heading[2], ctx)}</h${level}>`);
        i += 1;
        continue;
      }

      if (isDivider(line)) { out.push('<hr />'); i += 1; continue; }

      if (/^\s{0,3}>\s?/.test(line)) {
        const body = [];
        while (i < lines.length && /^\s{0,3}>\s?/.test(lines[i])) {
          body.push(lines[i].replace(/^\s{0,3}>\s?/, ''));
          i += 1;
        }
        out.push(`<blockquote>${renderBlocks(body, ctx)}</blockquote>`);
        continue;
      }

      if (String(line).includes('|') && i + 1 < lines.length && isTableDivider(lines[i + 1])) {
        const header = splitRow(line);
        const aligns = splitRow(lines[i + 1]).map(alignOf);
        i += 2;
        const rows = [];
        while (i < lines.length && lines[i].trim() && String(lines[i]).includes('|')) {
          rows.push(splitRow(lines[i]));
          i += 1;
        }
        out.push(renderTable(header, aligns, rows, ctx));
        continue;
      }

      if (listMarker(line)) { i = renderList(lines, i, ctx, out); continue; }

      const para = [];
      while (i < lines.length && lines[i].trim() && !isBlockStart(lines, i)) { para.push(lines[i].trim()); i += 1; }
      if (!para.length) { i += 1; continue; } // 防御：未知块不再停留
      out.push(`<p>${inline(para.join('\n'), ctx).replace(/\n/g, '<br>')}</p>`);
    }
    return out.join('');
  }

  function render(source, options) {
    const opts = options || {};
    const citations = new Set();
    (Array.isArray(opts.citations) ? opts.citations : []).forEach((item) => {
      const num = Number(item && typeof item === 'object' ? item.number : item);
      if (Number.isInteger(num) && num > 0) citations.add(num); // 只接受真实引用编号
    });
    const text = String(source == null ? '' : source).replace(/\r\n?/g, '\n');
    if (!text.trim()) return '';
    return renderBlocks(text.split('\n'), { citations });
  }

  window.AiceMarkdown = { render, escape: esc };
})();
