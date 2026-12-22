// WhereverCode Agent — Android
//
// Gemini 独立引擎（Funk 令四腿各自独立、不共享判定）：
// 本文件物理复制一份判定构建代码（Spec / prelude /
// scriptSet），spec 只保留本家分支；改本家判定只改本
// 文件，不影响别家三腿，
// 别家的改动也不会串进本家。与 iOS 同名文件 GeminiSeatScripts
// 同构（同名对象、同判定）。358返修：Spec 只保留本家字段，他家恒假分支
// 已删，本家判定值不变；生成脚本行为等价，
// 不再声称逐字等价。
// SiteSeatScripts.scriptSet("gemini") 仅作兼容分发入口，
// WebSeatScriptLibrary 直连本对象。

package wherevercode.agent.core.webseat

/** Gemini 独立引擎脚本集构建（见文件头）。 */
object GeminiSeatScripts {
    // 358返修字段所有权：本 Spec 只声明本家真正
    // 使用的字段；他家字段与恒假分支/辅助逻辑已
    // 删除，本家字段值与判定不变（所有权断言见
    // WebSeatIndependentEnginesTest）。
    private data class Spec(
        val composer: List<String>,
        val send: List<String>,
        val stop: List<String>,
        val replies: String,
        val users: String = "",
        val rows: String = "",
        // Row body selector for wcRowText.
        val rowText: String = ".markdown, .prose",
        val countReliable: Boolean = false,
        // This leg's Quill/editor judgement switch.
        val gemini: Boolean,
        // Screen-off send button may be zero-size:
        // wcSendBtn falls back to any-size matches.
        val sendAnySize: Boolean = false,
        // Confirm reads the any-size composer too.
        val confirmAnyComposer: Boolean = false,
        // This leg's own wcSendBtn JS override
        // (selector list via __WC_SEND_SELS__).
        val sendBtnJs: String? = null,
    )


    private fun spec(): Spec = Spec(
        composer = listOf("rich-textarea .ql-editor", ".ql-editor[contenteditable=\"true\"]"),
        send = listOf("button[aria-label=\"Send message\"]", "button[aria-label*=\"发送消息\"]", "button[aria-label*=\"发送\"]", "button.send-button", "button[data-test-id=\"send-button\"]"),
        stop = listOf("button[aria-label*=\"Stop response\" i]", "button[aria-label*=\"停止生成\"]"),
        replies = "model-response message-content, model-response .model-response-text, .model-response-text",
        users = "user-query",
        rows = "model-response",
        rowText = "message-content, .model-response-text",
        gemini = true,
        countReliable = true,
        sendAnySize = true,
        confirmAnyComposer = true,
        // 355r Gemini-owned send picker (G1/G2): wcVis
        // does not exclude aria-disabled or hidden
        // states, so a visible aria-disabled/hidden send
        // button shadowed the any-size fallback and the
        // send click no-opped. This picker lives in the
        // Gemini Spec only: ready excludes disabled,
        // readOnly, aria-disabled, display:none,
        // visibility:hidden, hidden and aria-hidden
        // (element or ancestor); visible usable first,
        // then any-size usable (zero-size non-hidden
        // screen-off fallback kept); none usable returns
        // null (never force-click).
        sendBtnJs =
            "const wcGeminiSendReady = el => { if (!el || el.disabled || el.readOnly || el.getAttribute('aria-disabled') === 'true' || el.getAttribute('aria-hidden') === 'true') return false; if (el.hasAttribute && el.hasAttribute('hidden')) return false; if (el.closest && el.closest('[hidden],[aria-hidden=\"true\"]')) return false; try { var n = el; var sized = !!(el.offsetWidth > 0 || el.offsetHeight > 0); while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || (sized && (cs.visibility === 'hidden' || cs.visibility === 'collapse'))); } catch (err) { return false; } })())) return false; n = n.parentElement; } } catch (e) {} return true; }; " +
            "const wcSendBtn = () => { const sels = __WC_SEND_SELS__; var fallback = null; for (var i = 0; i < sels.length; i++) { var els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { var el = els[j]; if (!wcGeminiSendReady(el)) continue; if (wcVis(el)) return el; if (!fallback) fallback = el; } } return fallback; };",
    )

    private fun jsList(values: List<String>): String =
        values.joinToString(",", "[", "]") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" }

    private fun prelude(spec: Spec, netProbe: Boolean): String {
        // 346 screen-off: visible-first pick, loop
        // vars are var for Rhino; send picker is this
        // leg's own Spec override (355r).
        val wcPickJs = if (spec.sendAnySize) {
            "const wcPick = sels => { for (var i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { if (wcVis(els[j])) return els[j]; } } return null; };"
        } else {
            "const wcPick = sels => { for (let i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (let j = 0; j < els.length; j++) { if (wcVis(els[j])) return els[j]; } } return null; };"
        }
        val wcSendBtnJs = spec.sendBtnJs
            ?.replace("__WC_SEND_SELS__", jsList(spec.send))
            ?: "const wcSendBtn = () => wcPick(${jsList(spec.send)});"
        // stopStrong mirrors wcStop exactly.
        val wcStopStrongJs =
            "const wcStopStrong = wcStop;"
        // 354r: fetch hook + rAF/interval diagnostic
        // probe, only when this leg's netProbe toggle
        // is on (scriptSet parameter, default on);
        // off = no __wcNet in the script at all.
        val wcNetJs = if (netProbe) {
            "const wcNet = (() => { if (window.__wcNet) return window.__wcNet; const n = {convStarted: 0, convHeaders: 0, convBytes: 0, convPrepareStarted: 0, convPrepareHeaders: 0, convPrepareBytes: 0, streamGenerate: 0, fetchTotal: 0, xhrOpenTotal: 0}; window.__wcNet = n; try { const of = window.fetch; if (of && !of.__wcWrapped) { const wf = function(input, init) { n.fetchTotal++; let u = ''; let m = 'GET'; try { u = typeof input === 'string' ? input : (input && input.url) || ''; m = ((init && init.method) || (input && input.method) || 'GET').toUpperCase(); } catch (e) {} const isPrepare = m === 'POST' && /\\/backend-api\\/conversation\\/prepare(\\?|$)/.test(u); const isConv = m === 'POST' && /\\/backend-api\\/conversation(\\?|$)/.test(u); const isStream = u.indexOf('StreamGenerate') >= 0; if (isConv) n.convStarted++; if (isPrepare) n.convPrepareStarted++; if (isStream) n.streamGenerate++; return of.apply(this, arguments); }; wf.__wcWrapped = true; window.fetch = wf; } } catch (e) {} try { const xo = XMLHttpRequest.prototype.open; if (xo && !xo.__wcWrapped) { const wo = function() { n.xhrOpenTotal++; return xo.apply(this, arguments); }; wo.__wcWrapped = true; XMLHttpRequest.prototype.open = wo; } } catch (e) {} return n; })(); " +
            "const wcNetDiag = () => ({convStarted: wcNet.convStarted, convHeaders: wcNet.convHeaders, convBytes: wcNet.convBytes, convPrepareStarted: wcNet.convPrepareStarted, convPrepareHeaders: wcNet.convPrepareHeaders, convPrepareBytes: wcNet.convPrepareBytes, streamGenerate: wcNet.streamGenerate, fetchTotal: wcNet.fetchTotal, xhrOpenTotal: wcNet.xhrOpenTotal, vis: document.visibilityState, hook: window.fetch && window.fetch.__wcWrapped ? 1 : 0, xhr: window.XMLHttpRequest && XMLHttpRequest.prototype.open && XMLHttpRequest.prototype.open.__wcWrapped ? 1 : 0, xhrNative: window.XMLHttpRequest && XMLHttpRequest.prototype.open && /\\[native code\\]/.test(String(XMLHttpRequest.prototype.open)) ? 1 : 0}); " +
            "const wcSample = cs => { const q = sel => { try { return sel ? document.querySelectorAll(sel).length : 0; } catch (e) { return -1; } }; const stops = []; ${jsList(spec.stop)}.forEach(sel => { try { document.querySelectorAll(sel).forEach(e => stops.push(e)); } catch (e) {} }); const a = wcAnchors(); return {primaryRows: q(wcRowsSel), fallbackRows: a.srAsst, turns: a.turns, markdown: a.mainMd, srAssistant: a.srAsst, generatingSr: wcGenerating() ? 1 : 0, stopCount: stops.length, stopDisabled: stops.filter(e => e.disabled || e.getAttribute('aria-disabled') === 'true').length, lastAssistantTextLength: cs && cs.length ? cs[cs.length - 1].length : 0, href: location.href}; };"
        } else {
            ""
        }
        return """
        const wcVis = e => { if (!e || e.disabled || e.readOnly) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        const wcExplicitHidden = e => { var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse'))) return true; n = n.parentElement; } return false; };
        $wcPickJs
        const wcComposer = () => { const v = wcPick(${jsList(spec.composer)}); if (v) return v; const sels = ${jsList(spec.composer)}; for (var ci = 0; ci < sels.length; ci++) { const els = document.querySelectorAll(sels[ci]); for (var cj = 0; cj < els.length; cj++) { const el = els[cj]; if (el && !el.disabled && !el.readOnly && el.getAttribute('aria-disabled') !== 'true' && !wcExplicitHidden(el)) return el; } } return null; };
        const wcAnyComposer = () => wcComposer();
        $wcSendBtnJs
        const wcNorm = s => (s || '').replace(/\r\n?/g, '\n').split('\n').map(x => x.trim()).filter(x => x.length).join('\n');
        const wcText = ce => wcNorm(ce.value !== undefined && ce.tagName !== 'DIV' ? ce.value : (ce.textContent || ce.innerText || ''));
        const wcRowsSel = ${jsList(listOf(spec.rows))}[0];
        /* 327: row-first extraction. Prefer the body
           container; never body. Block comment only:
           prelude newlines are flattened to spaces
           below, a line comment would comment out
           the whole script. */
        const wcRowTextSel = ${jsList(listOf(spec.rowText))}[0];
        const wcVisibleText = row => {
          const parts = [];
          const walk = (node, skip) => {
            var kids = node.childNodes || [];
            for (var i = 0; i < kids.length; i++) {
              var c = kids[i];
              if (c.nodeType === 3) {
                var t = (c.nodeValue || '').trim();
                if (!skip && t) parts.push(t);
                continue;
              }
              if (c.nodeType !== 1) continue;
              var tag = (c.tagName || '').toLowerCase();
              var cls = (typeof c.className === 'string') ? c.className : '';
              var dt = c.getAttribute ? (c.getAttribute('data-testid') || '') : '';
              var s2 = skip || tag === 'button' || tag === 'model-thoughts' || tag === 'script' || tag === 'style' || (c.getAttribute && (c.getAttribute('role') === 'button' || c.getAttribute('role') === 'toolbar' || c.getAttribute('aria-hidden') === 'true')) || (c.hasAttribute && c.hasAttribute('hidden')) || cls.indexOf('sr-only') >= 0 || cls.indexOf('visually-hidden') >= 0 || cls.indexOf('thinking') >= 0 || cls.indexOf('thought') >= 0 || cls.indexOf('tool-use') >= 0 || cls.indexOf('tool_use') >= 0 || dt.indexOf('thinking') >= 0 || dt.indexOf('thought') >= 0 || dt.indexOf('tool') >= 0 || (c.style && (c.style.display === 'none' || c.style.visibility === 'hidden' || c.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(c); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })());
              walk(c, s2);
            }
          };
          walk(row, false);
          return parts.join('\n').trim();
        };
        const wcRowText = row => {
          const md = wcRowTextSel ? row.querySelector(wcRowTextSel) : null;
          const mt = md ? (md.textContent || md.innerText || '').trim() : '';
          if (mt) return mt;
          return wcVisibleText(row);
        };
        const wcDiag = () => { const q = sel => { if (!sel) return 0; try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const btn = wcSendBtn(); return {composer: q(${jsList(spec.composer)}.join(',')), send: q(${jsList(spec.send)}.join(',')), send_disabled: !btn || !!btn.disabled || btn.getAttribute('aria-disabled') === 'true', stop: q(${jsList(spec.stop)}.join(',')), users: q(wcUsersSel), rows: q(wcRowsSel), replies: q(wcRepliesSel), rowText: q(wcRowTextSel), strict: false, fallback: false, visibleLen: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? wcVisibleText(r).length : -1; } catch (e) { return -2; } })(), kids: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r && r.childNodes ? r.childNodes.length : -1; } catch (e) { return -2; } })(), rowTextLen: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? ((r.innerText || r.textContent || "").length) : -1; } catch (e) { return -2; } })(), role: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? wcRole(r) : ""; } catch (e) { return "err"; } })()}; };
        /* 330: rows=0 on device (assistant row selector dead,
           reply visible in page). Fall back in order: row
           selector, spec.replies, conversation-turn wrappers,
           main .markdown. User turns excluded; never body. */
        const wcRepliesSel = ${jsList(listOf(spec.replies))}[0];
        const wcUsersSel = ${jsList(listOf(spec.users))}[0];
        /* 330r2: every fallback level passes role attribution.
           Positively-user content (role attrs, users selector,
           user bubble, user turn) is never a candidate; the
           last main .markdown level requires a confirmable
           assistant container, else zero candidates rather
           than mistaking the user message for the reply. */
        const wcUserMark = (wcRowsSel ? '[data-message-author-' + 'role="user"], ' : '') + '[data-turn="user"], [data-role="user"], [data-testid="user' + '-message"], [class*="user' + '-message" i]';
        const wcAsstMark = (wcRowsSel ? '[data-message-author-' + 'role="assistant"], ' : '') + '[data-turn="assistant"], [data-role="assistant"], [data-testid="assistant' + '-message"]';
        const wcRole = el => { try {
          let n = el;
          while (n && n !== document.body) {
            if (n.matches && n.matches(wcUserMark)) return 'user';
            if (wcUsersSel && n.matches && n.matches(wcUsersSel)) return 'user';
            if (n.matches && n.matches(wcAsstMark)) return 'assistant';
            if (wcRowsSel && n.matches && n.matches(wcRowsSel)) return 'assistant';
            n = n.parentElement;
          }
          const turn = el.closest ? el.closest('[data-testid^="conversation-turn"], [data-turn]') : null;
          if (turn) {
            if (turn.querySelector(wcUserMark)) return 'user';
            if (wcUsersSel && turn.querySelector(wcUsersSel)) return 'user';
            if (turn.querySelector(wcAsstMark)) return 'assistant'; const sr = turn.querySelector('.sr-only, .visually-hidden'); if (sr && /(Gemini|assistant|\bAI\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i.test(sr.textContent || '')) return 'assistant';
          }
        } catch (e) {} return ''; };
        const wcSrAsst = /(Gemini|assistant|\bAI\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i; const wcSrUser = /^\s*(You|你|您|あなた|Du|Vous|Tú|Tu)[^\n]{0,12}(said|说|says|sagte|dit|dijiste|disse|言|말)/i; const wcSrAnchors = () => Array.from(document.querySelectorAll('.sr-only, .visually-hidden')).map(el => { const t = (el.textContent || '').trim(); if (!t || t.length > 60) return null; const r = wcSrAsst.test(t) ? 'assistant' : wcSrUser.test(t) ? 'user' : ''; return r ? {el: el, role: r, text: ''} : null; }).filter(Boolean); const wcSrSegments = () => { const anchors = wcSrAnchors(); if (!anchors.length) return []; const mainEl = document.querySelector('main'); const root = (mainEl && anchors.every(x => mainEl.contains(x.el))) ? mainEl : document.body; const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT); let cur = null, n; while (n = w.nextNode()) { let p = n.parentElement; if (!p) continue; let a = anchors.find(x => x.el === p || x.el.contains(p)); if (a) { cur = a; continue; } if (!cur) continue; if (p.closest('form, nav, aside, header, footer, button, [role="button"], [role="toolbar"], [contenteditable], textarea, script, style, [hidden], [aria-hidden="true"], .sr-only, .visually-hidden')) continue; if ((p.style && (p.style.display === 'none' || p.style.visibility === 'hidden' || p.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(p); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) continue; let t = (n.nodeValue || '').trim(); if (/^(AI).*(犯错|出错|make mistakes|can make mistakes)/i.test(t)) continue; if (t) cur.text += (cur.text ? '\n' : '') + t; } return anchors; }; let wcLevel = 'none'; const wcTick = () => { const r = window.__wcTick || (window.__wcTick = {count: 0, last: 0, on: 0}); if (!r.on && typeof requestAnimationFrame === 'function') { r.on = 1; requestAnimationFrame(() => { r.count++; r.last = Date.now(); r.on = 0; }); } return r; }; const wcAnchors = () => { const tk = wcTick();  const q = sel => { try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const segs = wcSrSegments(); return {turns: q('[data-testid^="conversation-turn"]'), dataTurn: q('[data-turn]'), mainMd: q('main .markdown'), srOnly: q('.sr-only, .visually-hidden'), srAsst: segs.filter(x => x.role === 'assistant').length, srUser: segs.filter(x => x.role === 'user').length, segLens: segs.map(x => x.text.length), mainKids: q('main > *'), articles: q('article'), modelRows: q('model-response'), userRows: q('user-query'), bodyKids: q('body > *'), probe362: 2, raf_count: tk.count, raf_age_ms: tk.last ? Date.now() - tk.last : -1}; }; const wcCands = () => { wcLevel = 'none'; const out = []; const seen = new Set();
          const push = t => { t = (t || '').trim(); if (t && !seen.has(t)) { seen.add(t); out.push(t); } };
          const grab = (sel, needAsst) => { try { document.querySelectorAll(sel).forEach(el => { const r = wcRole(el); if (r === 'user') return; if (needAsst && r !== 'assistant') return; push(wcRowText(el)); }); } catch (e) {} };
          if (wcRowsSel) { grab(wcRowsSel, true); if (out.length) { wcLevel = 'rows'; return out; } }
          grab(wcRepliesSel, !!wcRowsSel);
          if (out.length) { wcLevel = 'replies'; return out; }
          /* turn/main/sr levels stay reachable for no-rows providers, each still needs positive assistant evidence, zero candidates stays none. */
          const turnSels = ['[data-turn="assistant"]', '[data-testid^="conversation-turn"]'];
          for (let ti = 0; ti < turnSels.length; ti++) { const sel = turnSels[ti];
            try { document.querySelectorAll(sel).forEach(turn => {
              if (wcRole(turn) !== 'assistant') return;
              if (sel.indexOf('conversation-turn') >= 0 && !turn.querySelector('.markdown')) return;
              push(wcRowText(turn));
            }); } catch (e) {}
            if (out.length) { wcLevel = 'turn'; return out; }
          }
          grab('main .markdown.prose, main .markdown', true);
          if (out.length) { wcLevel = 'main'; return out; }
          wcSrSegments().filter(x => x.role === 'assistant').forEach(x => push(x.text));
          if (out.length) wcLevel = 'sr';
          return out; };
        const wcStopVis = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        /* Zero-size stop still counts when enabled
           and not display/visibility hidden; disabled, hidden
           and aria-hidden controls never count. */
        const wcStopAny = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true' || e.hasAttribute('hidden') || e.getAttribute('aria-hidden') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        const wcGenerating = () => false;
        const wcStopBtn = () => ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopVis));
        const wcStop = () => wcStopBtn() || wcGenerating();
        $wcStopStrongJs
        $wcNetJs
        const wcUsers = () => { const sel = ${jsList(listOf(spec.users))}[0]; const n = sel ? document.querySelectorAll(sel).length : 0; if (n > 0) return n; const turns = new Set(); document.querySelectorAll('[data-turn="user"], [data-testid^="conversation-turn"]').forEach(t => { if (wcRole(t) === 'user') turns.add(t); }); if (turns.size > 0) return turns.size; return wcSrAnchors().filter(x => x.role === 'user').length; };
        const wcRows = () => { const n = wcRowsSel ? document.querySelectorAll(wcRowsSel).length : 0; if (n > 0) return n; const sr = wcSrAnchors().filter(x => x.role === 'assistant').length; return sr > 0 ? sr : wcCands().length; };
    """.trimIndent().replace("\n", " ")
    }

    fun scriptSet(
        // 354 B4 test hook: probe-retirement shape.
        netProbeOverride: Boolean? = null,
    ): WebSeatScriptSet {
        val spec = spec()
        // netProbe is this leg's diagnostic toggle,
        // not a Spec field: default ON for this
        // leg, overridable via netProbeOverride
        // (354 B4 probe-retirement shape).
        val netProbe = netProbeOverride ?: true
        val pre = prelude(spec, netProbe)
        val probe = "(() => { $pre const ce = wcAnyComposer(); const sendPresent = ${jsList(spec.send)}.some(sel => !!document.querySelector(sel)); return JSON.stringify({href: location.href, path: location.pathname, composer: !!ce, visComposer: wcVis(ce), sendPresent: sendPresent, msgs: wcCands().length, msgsKnown: ${spec.countReliable}, tok: window.__wcNavTok || '', iw: window.innerWidth, ih: window.innerHeight}); })()"
        val focus = "(() => { $pre const ce = wcComposer(); if (!ce) return JSON.stringify({ok: false, err: 'no-composer'}); ce.focus(); return JSON.stringify({ok: document.activeElement === ce || ce.contains(document.activeElement)}); })()"
        // Quill lookup (351 screen-off): the
        // instance may hang on .ql-container or another
        // ancestor/subtree node, not ce/rich-textarea; the
        // narrow lookup left DOM text the model never saw,
        // so send stayed missing/disabled (350 tries=10).
        // 361 transfer latch (mirror iOS, JS text
        // identical both ends): arm at insert/send,
        // MutationObserver + poll scans latch real
        // transfer transitions; confirm maps strong
        // evidence to userMatch/users. See JS header.
        val geminiTransferJs = """
/* 361 Gemini transfer latch. 360 device: provider
   truly received and replied, yet SEND tries=10,
   CONFIRM users=0, composer residual, stream delta
   0 -- the user row is not a user-query node at
   poll time (plain main line, virtualised away, or
   a transient the 300/500ms polls missed), so the
   old confirm (user-query slice match only) could
   never pass and escalation risked double-send.
   Arm at insert (baseline before typing) and keep
   the same latch at send (arm there if insert arm
   was lost); a MutationObserver plus every send /
   confirm / extract poll scan latch real transfer
   transitions: new user-query or main prompt line
   carrying this prompt (element identity or count
   growth over the arm baseline, composer / model-
   response / nav / header excluded), new
   model-response, path change, composer emptied
   after holding this draft. Flags latch only after
   submit fired, so history loading during insert
   cannot credit this ask. Strong evidence (mapped
   to userMatch + users>beforeUsers in confirm,
   the only consumer-confirmed shape): new prompt
   line itself, or model growth / path change
   combined with composer-emptied and prompt
   positively present outside the composer (model
   growth alone, composer-empty alone, path alone
   and an old prompt line alone never confirm).
   Matching folds all whitespace: multiline prompts
   render as block elements whose textContent has
   no newline between blocks (357), so the old
   newline-sensitive match could miss them too.
   Loop-body bindings are var: Rhino const in a
   for body does not rebind per iteration. */
const wcGeminiFold = s => (s || '').split('').filter(ch => [8203, 8204, 8205, 65279, 160].indexOf(ch.charCodeAt(0)) < 0).join('').replace(/\s+/g, '');
const wcGeminiKeyOf = s => wcGeminiFold(s).slice(0, 120);
const wcGeminiExcluded = el => { try { return !!(el.closest && el.closest('rich-textarea, .ql-editor, [contenteditable], textarea, input, nav, aside, header, footer, button, [role="button"], [role="toolbar"], script, style, model-thoughts, .sr-only, .visually-hidden, [hidden], [aria-hidden="true"]')); } catch (e) { return true; } };
const wcGeminiMainPromptEls = (key, promptLen) => {
  const out = [];
  if (!key) return out;
  try {
    const main = document.querySelector('main') || document.body;
    if (!main || !main.querySelectorAll) return out;
    const els = Array.from(main.querySelectorAll('*'));
    const hits = [];
    for (var i = 0; i < els.length; i++) {
      var el = els[i];
      var tag = (el.tagName || '').toLowerCase();
      if (tag === 'user-query' || tag === 'model-response') continue;
      if (el.closest && el.closest('user-query, model-response')) continue;
      if (wcGeminiExcluded(el)) continue;
      var t = wcGeminiFold(el.textContent || el.innerText || '');
      if (!t || t.length < key.length) continue;
      if (t.length > promptLen + 240) continue;
      if (t.indexOf(key) < 0) continue;
      hits.push({el: el, text: t});
    }
    for (var a = 0; a < hits.length; a++) {
      var containsOther = false;
      for (var b = 0; b < hits.length; b++) {
        if (a !== b && hits[a].el.contains && hits[a].el.contains(hits[b].el)) { containsOther = true; break; }
      }
      if (!containsOther) out.push(hits[a]);
    }
  } catch (e) {}
  return out;
};
const wcGeminiUserEls = key => { try { return Array.from(document.querySelectorAll('user-query')).map(el => ({el: el, text: wcGeminiFold(el.textContent || el.innerText || '')})).filter(x => !!key && x.text.indexOf(key) >= 0); } catch (e) { return []; } };
const wcGeminiModelEls = () => { try { return Array.from(document.querySelectorAll('model-response')); } catch (e) { return []; } };
const wcGeminiUserCount = () => { try { return document.querySelectorAll('user-query').length; } catch (e) { return 0; } };
const wcGeminiIsNewHit = (hit, base) => { for (var i = 0; i < base.length; i++) { if (base[i].el === hit.el) return base[i].text !== hit.text; } return true; };
const wcGeminiTransferStrong = latch => {
  if (!latch || !latch.submitted) return 0;
  if (latch.sawUser || latch.sawMain) return 1;
  if (latch.sawModel && latch.sawEmpty && latch.promptPresent) return 1;
  if (latch.sawModel && latch.sawEmpty && latch.sawPath) return 1;
  if (latch.sawPath && latch.sawEmpty && latch.promptPresent) return 1;
  if (latch.sawModel && latch.sawEmpty && wcGeminiUserCount() > latch.users0) return 1;
  return 0;
};
const wcGeminiTransferScan = (latch, fromObserver) => {
  if (!latch) return latch;
  try {
    const ce = wcComposer() || wcAnyComposer();
    if (ce) {
      const draft = wcGeminiFold(wcText(ce));
      if (draft && draft.indexOf(latch.key) >= 0) latch.draftSeen = 1;
      if (latch.submitted && latch.draftSeen && !draft) latch.sawEmpty = 1;
    }
    if (!latch.submitted) return latch;
    if (typeof location !== 'undefined' && location.pathname && latch.path0 && location.pathname !== latch.path0) latch.sawPath = 1;
    const users = wcGeminiUserEls(latch.key);
    if (users.some(h => wcGeminiIsNewHit(h, latch.baseUsers))) latch.sawUser = 1;
    if (wcGeminiUserCount() > latch.users0 && users.length > latch.baseUsers.length) latch.sawUser = 1;
    const now = Date.now();
    if (!fromObserver || now - latch.lastMainScan >= 250) {
      latch.lastMainScan = now;
      const main = wcGeminiMainPromptEls(latch.key, latch.promptLen);
      latch.mainNow = main.length;
      if (main.some(h => wcGeminiIsNewHit(h, latch.baseMain))) latch.sawMain = 1;
      if (main.length > latch.main0) latch.sawMain = 1;
      latch.promptPresent = (users.length > 0 || main.length > 0) ? 1 : 0;
    } else if (users.length > 0) {
      latch.promptPresent = 1;
    }
    const models = wcGeminiModelEls();
    latch.rowsNow = models.length;
    if (models.length > latch.rows0) latch.sawModel = 1;
    if (models.some(el => latch.baseModels.indexOf(el) < 0)) latch.sawModel = 1;
    if (wcGeminiTransferStrong(latch) && latch.observer) { try { latch.observer.disconnect(); } catch (e) {} latch.observer = null; }
  } catch (e) {}
  return latch;
};
const wcGeminiTransferAdded = (latch, n) => {
  try {
    const tag = (n.tagName || '').toLowerCase();
    const checkUser = el => { const t = wcGeminiFold(el.textContent || el.innerText || ''); if (t.indexOf(latch.key) >= 0 && wcGeminiIsNewHit({el: el, text: t}, latch.baseUsers)) { latch.sawUser = 1; latch.promptPresent = 1; } };
    if (tag === 'user-query') checkUser(n);
    if (n.querySelectorAll) Array.from(n.querySelectorAll('user-query')).forEach(checkUser);
    const models = tag === 'model-response' ? [n] : (n.querySelectorAll ? Array.from(n.querySelectorAll('model-response')) : []);
    if (models.some(el => latch.baseModels.indexOf(el) < 0)) latch.sawModel = 1;
    /* Main prompt transient: a detached bare p/span
       leaf is indistinguishable from a composer
       paragraph, so only a container root or a
       descendant of the added root counts here;
       a persisting line is caught by the state
       scan regardless. */
    const cand = (tag === 'p' || tag === 'span') ? [] : [n];
    if (n.querySelectorAll) Array.from(n.querySelectorAll('*')).forEach(el => cand.push(el));
    for (var i = 0; i < cand.length; i++) {
      var el = cand[i];
      var t2 = (el.tagName || '').toLowerCase();
      if (t2 === 'user-query' || t2 === 'model-response') continue;
      if (el.closest && el.closest('user-query, model-response')) continue;
      if (wcGeminiExcluded(el)) continue;
      if (el.classList && el.classList.contains('ql-editor')) continue;
      var t = wcGeminiFold(el.textContent || el.innerText || '');
      if (t && t.length >= latch.key.length && t.length <= latch.promptLen + 240 && t.indexOf(latch.key) >= 0 && wcGeminiIsNewHit({el: el, text: t}, latch.baseMain)) { latch.sawMain = 1; latch.promptPresent = 1; break; }
    }
  } catch (e) {}
};
const wcGeminiTransferObserve = latch => {
  try {
    if (typeof MutationObserver === 'undefined') return;
    const root = document.body || document.documentElement;
    if (!root) return;
    const obs = new MutationObserver(records => {
      try {
        if (window.__wcGeminiTransfer !== latch) { obs.disconnect(); return; }
        if (latch.submitted && records) {
          for (var i = 0; i < records.length; i++) {
            const added = records[i].addedNodes || [];
            for (var j = 0; j < added.length; j++) {
              const n = added[j];
              if (!n || (n.nodeType !== undefined && n.nodeType !== 1)) continue;
              wcGeminiTransferAdded(latch, n);
            }
          }
        }
        wcGeminiTransferScan(latch, true);
      } catch (e) {}
    });
    obs.observe(root, {childList: true, subtree: true, characterData: true});
    latch.observer = obs;
  } catch (e) {}
};
const wcGeminiTransferArm = (prompt, from, submitted) => {
  const key = wcGeminiKeyOf(prompt);
  if (!key) return null;
  const old = window.__wcGeminiTransfer || null;
  if (old && old.key === key && from !== 'insert') {
    if (submitted) old.submitted = 1;
    try { const ce0 = wcComposer() || wcAnyComposer(); if (ce0 && wcGeminiFold(wcText(ce0)).indexOf(key) >= 0) old.draftSeen = 1; } catch (e) {}
    return old;
  }
  if (old && old.observer) { try { old.observer.disconnect(); } catch (e) {} }
  const promptLen = wcGeminiFold(prompt).length;
  const baseMain = wcGeminiMainPromptEls(key, promptLen);
  const latch = {key: key, promptLen: promptLen, at: Date.now(), from: from, submitted: submitted ? 1 : 0, path0: (typeof location !== 'undefined' && location.pathname) || '', users0: wcGeminiUserCount(), rows0: wcGeminiModelEls().length, baseUsers: wcGeminiUserEls(key), baseMain: baseMain, baseModels: wcGeminiModelEls(), main0: baseMain.length, mainNow: baseMain.length, rowsNow: 0, draftSeen: 0, promptPresent: 0, sawUser: 0, sawMain: 0, sawModel: 0, sawPath: 0, sawEmpty: 0, observer: null, lastMainScan: 0};
  latch.rowsNow = latch.rows0;
  try { const ce = wcComposer() || wcAnyComposer(); if (ce && wcGeminiFold(wcText(ce)).indexOf(key) >= 0) latch.draftSeen = 1; } catch (e) {}
  window.__wcGeminiTransfer = latch;
  wcGeminiTransferObserve(latch);
  return latch;
};
const wcGeminiMainAfterPrompt = latch => {
  try {
    if (!latch || !latch.submitted) return '';
    const main = document.querySelector('main') || document.body;
    if (!main || !main.querySelectorAll) return '';
    const promptEls = wcGeminiMainPromptEls(latch.key, latch.promptLen).filter(h => wcGeminiIsNewHit(h, latch.baseMain));
    const userEls = wcGeminiUserEls(latch.key).filter(h => wcGeminiIsNewHit(h, latch.baseUsers));
    const anchor = promptEls.length ? promptEls[promptEls.length - 1].el : (userEls.length ? userEls[userEls.length - 1].el : null);
    if (!anchor) return '';
    const els = Array.from(main.querySelectorAll('*'));
    const ai = els.indexOf(anchor);
    if (ai < 0) return '';
    const lines = [];
    const seen = [];
    for (var i = ai + 1; i < els.length; i++) {
      var el = els[i];
      var tag = (el.tagName || '').toLowerCase();
      if (tag === 'user-query') break;
      if (el.closest && el.closest('user-query')) continue;
      if (wcGeminiExcluded(el)) continue;
      var kids = el.children ? Array.from(el.children) : [];
      if (kids.some(k => wcGeminiFold(k.textContent || k.innerText || '').length > 0)) continue;
      var t = wcNorm(el.textContent || el.innerText || '');
      if (!t) continue;
      var f = wcGeminiFold(t);
      if (f.indexOf(latch.key) >= 0 && f.length <= latch.promptLen + 240) continue;
      if (/can make mistakes/i.test(t)) continue;
      if (seen.indexOf(t) >= 0) continue;
      seen.push(t);
      lines.push(t);
      if (lines.join('\n').length > 20000) break;
    }
    return lines.join('\n').trim();
  } catch (e) { return ''; }
};
"""
        // 359 submit machine (mirror iOS, JS text
        // identical both ends): button first, else
        // editor Enter, evidence-verified escalation
        // across the consumer send polls, draft latch
        // against double-send. See JS header comment.
        val geminiSubmitJs = """
/* 359 Gemini submit machine. Screen-off evidence
   (357): rAF callbacks frozen, mic button never
   toggles to a send button, so the send button may
   not exist in the DOM at all; 356: a clicked send
   button still may not submit. Neither path may
   depend on rAF or on the button being rendered.
   Order: usable send button first (full pointer
   sequence + click), else Enter on the editor
   (never click the mic button). Firing is not
   proof: the consumer polls send up to 10 times,
   so later polls verify evidence (composer
   present and emptied -- a missing composer is
   never evidence -- new user-query,
   StreamGenerate count
   grew, stop control appeared) and only escalate
   when there is none and the draft is intact:
   editor Enter, then host rich-textarea Enter
   with beforeinput insertParagraph, then form
   submit if a form ancestor exists. A page latch
   keyed by the draft makes every stage fire at
   most once across send/sendEnter polls, so the
   fallback can never double-send the same draft;
   insert clears the latch for the next ask, and
   a finished latch older than 5s may re-fire for
   a confirm-resend. Before firing, a non-
   destructive Quill insert/delete cycle forces a
   synchronous text-change so the host component
   state syncs even when the model already equals
   the draft (resync alone is then a no-op); event
   dispatch runs handlers synchronously in this
   call stack, unlike the rAF-driven mic/send
   toggle. Empty draft or already generating
   never fires. Stage codes: 0 blocked, 1 button
   clicked awaiting evidence, 2 editor Enter
   awaiting evidence, 3 escalation awaiting
   evidence, 4 form submit awaiting evidence,
   8 attempts exhausted, unconfirmed;
   9 evidence seen only. */
const wcGeminiStopSels = __WC_STOP_SELS__;
const wcGeminiGenerating = () => wcGeminiStopSels.some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAny));
const wcGeminiStream = () => { try { return (typeof wcNet !== 'undefined' && wcNet) ? wcNet.streamGenerate : -1; } catch (e) { return -1; } };
const wcGeminiUsers = () => { try { return document.querySelectorAll('user-query').length; } catch (e) { return 0; } };
const wcGeminiDraft = ce => wcText(ce).split('').filter(ch => [8203, 8204, 8205, 65279, 160].indexOf(ch.charCodeAt(0)) < 0).join('').trim();
const wcGeminiForceSync = (ce, draft) => {
  var diag = wcGeminiResync(ce);
  diag.force_sync = 0;
  try {
    const quill = wcFindQuill(ce);
    if (quill && typeof quill.getLength === 'function' && typeof quill.insertText === 'function' && typeof quill.deleteText === 'function') {
      const len = quill.getLength();
      if (len > 1) {
        quill.insertText(len - 1, ' ', 'user');
        quill.deleteText(len - 1, 1, 'user');
        diag.force_sync = 1;
        if (typeof quill.setSelection === 'function') quill.setSelection(len - 1, 0, 'user');
        if (typeof quill.focus === 'function') quill.focus();
      }
    }
  } catch (e) {}
  return diag;
};
const wcGeminiKey = (target, type) => {
  var ev = null;
  try { ev = new KeyboardEvent(type, {key: 'Enter', code: 'Enter', bubbles: true, cancelable: true}); } catch (e) { ev = null; }
  if (!ev) { ev = new Event(type, {bubbles: true, cancelable: true}); ev.key = 'Enter'; ev.code = 'Enter'; }
  try { Object.defineProperty(ev, 'keyCode', {value: 13}); } catch (e) {}
  try { Object.defineProperty(ev, 'which', {value: 13}); } catch (e) {}
  target.dispatchEvent(ev);
};
const wcGeminiEnterOn = target => { ['keydown', 'keypress', 'keyup'].forEach(t => wcGeminiKey(target, t)); };
const wcGeminiPointer = (b, type) => {
  var ev = null;
  try { if (typeof PointerEvent !== 'undefined') ev = new PointerEvent(type, {bubbles: true, cancelable: true, button: 0, pointerId: 1, pointerType: 'mouse', isPrimary: true}); } catch (e) { ev = null; }
  if (!ev) { try { ev = new MouseEvent(type, {bubbles: true, cancelable: true, button: 0}); } catch (e) { ev = new Event(type, {bubbles: true, cancelable: true}); } }
  b.dispatchEvent(ev);
};
const wcGeminiClickBtn = b => {
  wcGeminiPointer(b, 'pointerdown');
  wcGeminiPointer(b, 'mousedown');
  wcGeminiPointer(b, 'pointerup');
  wcGeminiPointer(b, 'mouseup');
  b.click();
};
const wcGeminiInputEvents = (ce, host, draft, includeCe) => {
  if (includeCe) { try { ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: draft, bubbles: true})); } catch (e) {} }
  if (host) {
    try { host.dispatchEvent(new Event('input', {bubbles: true})); } catch (e) {}
    try { host.dispatchEvent(new Event('change', {bubbles: true})); } catch (e) {}
  }
};
const wcGeminiEvidence = (ce, latch) => {
  if (ce && !wcGeminiDraft(ce)) return 1;
  if (wcGeminiUsers() > latch.users0) return 1;
  const s = wcGeminiStream();
  if (s >= 0 && latch.stream0 >= 0 && s > latch.stream0) return 1;
  /* 361: transfer already latched (new prompt line /
     model+empty combo) or composer emptied
     transiently after holding this draft: evidence,
     never escalate into a double-send. Stage
     semantics unchanged. */
  try { const t = window.__wcGeminiTransfer; if (t && t.key === wcGeminiKeyOf(latch.draft)) { wcGeminiTransferScan(t, false); if (wcGeminiTransferStrong(t) || t.sawEmpty) return 1; } } catch (e) {}
  if (wcGeminiGenerating()) return 1;
  return 0;
};
const wcGeminiSubmitRun = mode => {
  const ce = wcComposer() || wcAnyComposer();
  var diag = {quill_reachable_before: false, quill_reachable_after: false, set_text_called: false, set_text_ok: false, force_sync: 0, alt_fired: 0, submit_stage: 0, submit_evidence: 0};
  const finish = r => { Object.assign(diag, wcGeminiBtnDiag()); diag.r = r; return diag; };
  if (!ce) {
    var latch0 = window.__wcGeminiSubmit || null;
    if (latch0 && latch0.stage === 8 && Date.now() - latch0.at > 5000) latch0 = null;
    if (latch0) {
      if (latch0.stage === 9 || wcGeminiEvidence(null, latch0)) {
        latch0.stage = 9; window.__wcGeminiSubmit = latch0;
        diag.submit_stage = 9; diag.submit_evidence = 1;
        return finish(mode === 'enter' ? 'enter' : 'clicked');
      }
      latch0.stage = 8; latch0.at = Date.now(); window.__wcGeminiSubmit = latch0;
      diag.submit_stage = 8; diag.submit_evidence = 0;
    }
    return finish(mode === 'enter' ? 'no-composer' : 'no-send-btn');
  }
  const host = ce.closest ? ce.closest('rich-textarea') : null;
  const draft = wcGeminiDraft(ce);
  var latch = window.__wcGeminiSubmit || null;
  if (latch && draft && latch.draft !== draft) latch = null;
  if (latch && latch.stage === 8 && Date.now() - latch.at > 5000) latch = null;
  if (!draft) {
    if (latch) {
      latch.stage = 9; window.__wcGeminiSubmit = latch;
      diag.submit_stage = 9; diag.submit_evidence = 1;
      return finish(mode === 'enter' ? 'enter' : 'clicked');
    }
    return finish('no-send-btn');
  }
  if (latch) {
    diag.submit_stage = latch.stage;
    if (wcGeminiEvidence(ce, latch)) {
      latch.stage = 9; window.__wcGeminiSubmit = latch;
      diag.submit_stage = 9; diag.submit_evidence = 1;
      return finish(mode === 'enter' ? 'enter' : 'clicked');
    }
    if (latch.stage === 9) { diag.submit_stage = 9; diag.submit_evidence = 1; return finish(mode === 'enter' ? 'enter' : 'clicked'); }
    if (latch.stage === 8) { diag.submit_stage = 8; return finish('no-send-btn'); }
    latch.polls += 1;
    if (latch.polls <= latch.wait) { window.__wcGeminiSubmit = latch; return finish('no-send-btn'); }
    if (latch.stage === 1 || latch.stage === 2) {
      try { ce.focus(); } catch (e) {}
      Object.assign(diag, wcGeminiForceSync(ce, draft));
      wcGeminiInputEvents(ce, host, draft, true);
      const lateBtn = latch.stage === 2 ? wcSendBtn() : null;
      if (lateBtn && !lateBtn.disabled && lateBtn.getAttribute('aria-disabled') !== 'true') {
        wcGeminiClickBtn(lateBtn);
      } else {
        if (host) {
          try { host.dispatchEvent(new InputEvent('beforeinput', {inputType: 'insertParagraph', bubbles: true, cancelable: true})); } catch (e) {}
          wcGeminiEnterOn(host);
        } else {
          wcGeminiEnterOn(ce);
        }
        diag.alt_fired = 1;
      }
      latch.stage = 3; latch.polls = 0; latch.wait = 2;
      diag.submit_stage = 3; window.__wcGeminiSubmit = latch;
      return finish('no-send-btn');
    }
    if (latch.stage === 3) {
      const form = ce.closest ? ce.closest('form') : null;
      if (form && !latch.formTried) {
        latch.formTried = 1; diag.alt_fired = 1;
        var submitted = 0;
        try { if (typeof form.requestSubmit === 'function') { form.requestSubmit(); submitted = 1; } } catch (e) {}
        if (!submitted) { try { form.dispatchEvent(new Event('submit', {bubbles: true, cancelable: true})); submitted = 1; } catch (e) {} }
        latch.stage = 4; latch.polls = 0; latch.wait = 1;
        diag.submit_stage = 4; window.__wcGeminiSubmit = latch;
        return finish('no-send-btn');
      }
      latch.stage = 8; latch.at = Date.now(); diag.submit_stage = 8; window.__wcGeminiSubmit = latch;
      return finish('no-send-btn');
    }
    latch.stage = 8; latch.at = Date.now(); diag.submit_stage = 8; window.__wcGeminiSubmit = latch;
    return finish('no-send-btn');
  }
  if (wcGeminiGenerating()) return finish('no-send-btn');
  try { ce.focus(); } catch (e) {}
  Object.assign(diag, wcGeminiForceSync(ce, draft));
  wcGeminiTransferArm(draft, 'send', 1);
  latch = {draft: draft, stage: 0, polls: 0, wait: 3, at: Date.now(), users0: wcGeminiUsers(), stream0: wcGeminiStream(), formTried: 0};
  if (mode === 'enter') {
    wcGeminiInputEvents(ce, host, draft, false);
    wcGeminiEnterOn(ce);
    latch.stage = 2; latch.wait = 3;
    diag.alt_fired = 1; diag.submit_stage = 2; window.__wcGeminiSubmit = latch;
    return finish('enter');
  }
  wcGeminiInputEvents(ce, host, draft, true);
  const b = wcSendBtn();
  if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') {
    wcGeminiClickBtn(b);
    latch.stage = 1; latch.wait = 7;
    diag.submit_stage = 1; window.__wcGeminiSubmit = latch;
    return finish('no-send-btn');
  }
  wcGeminiEnterOn(ce);
  latch.stage = 2; latch.wait = 3;
  diag.alt_fired = 1; diag.submit_stage = 2; window.__wcGeminiSubmit = latch;
  return finish('no-send-btn');
};
""".replace("__WC_STOP_SELS__", jsList(spec.stop))
        val geminiQuillJs = if (spec.gemini) {
            "const wcFindQuill = ce => { try { var n = ce; " +
                "while (n) { if (n.__quill) return n.__quill; " +
                "n = n.parentElement; } " +
                "var host = ce.closest ? ce.closest('rich-textarea') : null; " +
                "if (host) { var all = host.querySelectorAll('*'); " +
                "for (var i = 0; i < all.length; i++) " +
                "if (all[i].__quill) return all[i].__quill; } " +
                "} catch (e) {} return null; }; " +
                "const wcGeminiResync = ce => { const draft = wcText(ce); " +
                "const diag = {quill_reachable_before: false, " +
                "quill_reachable_after: false, set_text_called: false, " +
                "set_text_ok: false}; if (!draft) return diag; " +
                "const quill = wcFindQuill(ce); " +
                "diag.quill_reachable_before = !!quill; " +
                "if (quill && typeof quill.setText === 'function' && " +
                "(typeof quill.getText !== 'function' || " +
                "wcNorm(quill.getText()) !== draft)) { " +
                "diag.set_text_called = true; " +
                "try { quill.setText(draft + '\\n', 'user'); " +
                "diag.set_text_ok = true; } catch (e) {} } " +
                "diag.quill_reachable_after = !!wcFindQuill(ce); " +
                "return diag; }; " +
                // 357 Gemini-only diag: button inventory
                // (counts by state/label class/hidden chain),
                // visibilityState code and page-level
                // one-shot rAF liveness: kicked latch allows
                // only the first schedule per page, even
                // after its callback completes (357r B1;
                // never recursive, 354 removed the loop).
                // Snapshot reads the previous kick's
                // pending/count/kicked before any kick.
                "const wcGeminiBtnDiag = () => { try { " +
                "const btns = Array.from(document.querySelectorAll('button')); " +
                "const chain = (e, pred) => { var n = e; while (n) { if (pred(n)) return true; n = n.parentElement; } return false; }; " +
                "const cnt = f => btns.filter(f).length; " +
                "const label = e => (e.getAttribute && e.getAttribute('aria-label')) || ''; " +
                "const raf = window.__wcRaf || {count: 0, pending: 0, last: 0, kicked: 0}; " +
                "const out = {btn_total: btns.length, " +
                "role_btn_total: document.querySelectorAll('[role=\"button\"]').length, " +
                "btn_enabled: cnt(e => !e.disabled && e.getAttribute('aria-disabled') !== 'true'), " +
                "btn_disabled: cnt(e => !!e.disabled), " +
                "btn_aria_disabled: cnt(e => e.getAttribute('aria-disabled') === 'true'), " +
                "btn_send_label: cnt(e => /send|发送/i.test(label(e))), " +
                "btn_mic_label: cnt(e => /mic|microphone|语音|麦克风/i.test(label(e))), " +
                "btn_hidden: cnt(e => chain(e, n => !!(n.hasAttribute && n.hasAttribute('hidden')))), " +
                "btn_aria_hidden: cnt(e => chain(e, n => !!(n.getAttribute && n.getAttribute('aria-hidden') === 'true'))), " +
                "btn_inert: cnt(e => chain(e, n => !!(n.hasAttribute && n.hasAttribute('inert')))), " +
                "btn_inline_hidden: cnt(e => chain(e, n => !!(n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')))), " +
                "btn_computed_hidden: cnt(e => chain(e, n => { try { var cs = window.getComputedStyle ? window.getComputedStyle(n) : null; return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })), " +
                "btn_submit: cnt(e => ((e.getAttribute('type') || '').toLowerCase() === 'submit')), " +
                "visibility_state: document.visibilityState === 'visible' ? 1 : document.visibilityState === 'hidden' ? 2 : document.visibilityState === 'prerender' ? 3 : 0, " +
                "doc_hidden: document.hidden ? 1 : 0, " +
                "doc_focus: document.hasFocus && document.hasFocus() ? 1 : 0, " +
                "raf_count: raf.count || 0, raf_pending: raf.pending ? 1 : 0, raf_kicked: raf.kicked ? 1 : 0, " +
                "raf_age_ms: raf.last ? Math.max(0, Math.round(Date.now() - raf.last)) : -1}; " +
                "if (!raf.kicked && !raf.pending && typeof requestAnimationFrame === 'function') { raf.kicked = 1; raf.pending = 1; window.__wcRaf = raf; try { requestAnimationFrame(() => { raf.count = (raf.count || 0) + 1; raf.pending = 0; raf.last = Date.now(); }); } catch (e) { raf.pending = 0; } } " +
                "return out; } catch (e) { return {btn_total: -1}; } }; " + geminiTransferJs + geminiSubmitJs
        } else {
            ""
        }
        val geminiState = if (spec.gemini) """
            const host = ce.closest('rich-textarea');
            const quill = wcFindQuill(ce);
            const quillOk = !quill || typeof quill.getText !== 'function' || wcNorm(quill.getText()).replace(/\s+/g, '') === wcNorm(q).replace(/\s+/g, '');
            const editorOk = !ce.classList.contains('ql-blank') && quillOk;
            const quillReachable = !!quill;
            const quillLen = quill && typeof quill.getText === 'function' ? wcNorm(quill.getText()).length : -1;
        """ else "const editorOk = true; const quillReachable = false; const quillLen = -1;"
        val geminiInsert = if (spec.gemini) """
            /* 334 device: DOM text exact but Quill model blank
               (editorOk/sendReady false, draft never sends).
               Drive Quill itself first so its model, ql-blank
               class and the send button all agree. */
            try { const host0 = ce.closest('rich-textarea');
              const quill0 = wcFindQuill(ce);
              if (quill0 && typeof quill0.setText === 'function') {
                quill0.setText(q + '\n', 'user');
                if (typeof quill0.setSelection === 'function') quill0.setSelection(q.length, 0, 'user');
                ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true}));
                if (host0) { host0.dispatchEvent(new Event('input', {bubbles: true})); host0.dispatchEvent(new Event('change', {bubbles: true})); }
              } } catch (e) {}
        """ else ""
        val insert = """(() => { $pre $geminiQuillJs const ce = wcComposer();
            if (!ce) return JSON.stringify({ok: false, err: 'no-composer'});
            const q = __WC_QUESTION_JSON__; window.__wcGeminiSubmit = null; ce.focus(); wcGeminiTransferArm(q, 'insert', 0);
            $geminiInsert
            /* 357 device: multiline q lands as <p> per line;
               textContent concatenates blocks with no newline
               (typed 965 vs composer_len 962, diff = 3 breaks),
               so exact compares whitespace-stripped text. */
            const wcFoldWs = t => wcNorm(t).replace(/\s+/g, '');
            const exact = () => wcFoldWs(wcText(ce)) === wcFoldWs(q);
            const selectAll = () => { const sel = window.getSelection(); const range = document.createRange();
              range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); };
            if (exact()) {
              /* Quill-first insert already landed; do not let the
                 generic fallbacks re-type over it. */
            } else if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') {
              const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set;
              setter.call(ce, q); ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true}));
            } else {
              selectAll();
              try { document.execCommand('insertText', false, q); } catch (e) {}
              if (!exact()) { try { const dt = new DataTransfer(); dt.setData('text/plain', q);
                selectAll(); ce.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})); } catch (e) {} }
              if (!exact()) { try { selectAll();
                ce.dispatchEvent(new InputEvent('beforeinput', {inputType: 'insertText', data: q, bubbles: true, cancelable: true})); } catch (e) {} }
              if (!exact()) { const esc = q.split('\n').map(line => '<p>' +
                line.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;') + '</p>').join('');
                ce.innerHTML = esc;
                ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true})); }
            }
            $geminiState
            const btn = wcSendBtn();
            const sendReady = !!btn && !btn.disabled && btn.getAttribute('aria-disabled') !== 'true';
            const ok = exact() && editorOk;
            return JSON.stringify({ok: ok, exact: exact(), editorOk: editorOk, sendReady: sendReady, typed: q.length, composer_len: wcText(ce).length, send_disabled: !sendReady, quill_reachable: quillReachable, quill_len: quillLen, actual: wcText(ce).length, geminiDiag: wcGeminiBtnDiag(), diag: wcDiag()});
          })()""".replace("\n", " ")
        // Send/enter (359): submit machine above.
        // Button first, else editor Enter; later
        // send polls verify evidence and escalate
        // only with none (356 clicked-not-submitted,
        // 357 mic-only no send button). r stays in
        // the consumer vocabulary (clicked /
        // no-send-btn / no-composer / enter).
        val send =
            "(() => { $pre $geminiQuillJs return JSON.stringify(wcGeminiSubmitRun('send')); })()"
        val enter =
            "(() => { $pre $geminiQuillJs return JSON.stringify(wcGeminiSubmitRun('enter')); })()"
        // confirmAnyComposer: a zero-size composer
        // still proves present/empty.
        val confirmCe = if (spec.confirmAnyComposer) {
            "wcComposer() || wcAnyComposer()"
        } else {
            "wcComposer()"
        }
        // 352 confirm evidence: normalized-empty,
        // prompt-carrying user-query node, generating
        // (stop control at any size).
        // 361 confirm: strong evidence is the old
        // user-query slice match (whitespace-folded)
        // or transfer-latch strong evidence; either
        // maps userMatch=true and users raised to
        // beforeUsers+1 when the raw count lags
        // (user-query dead/virtualised), so the
        // consumer shape userMatch && users>before
        // stays consistent. Raw counts stay in diag.
        val geminiConfirmJs = if (spec.gemini) {
            "const wcStripZw = s => (s || '').replace(/[\\u200b\\u200c\\u200d\\ufeff\\u00a0]/g, ''); " +
                "const wcEmptyNorm = !!ce && (ce.classList.contains('ql-blank') && wcStripZw(wcText(ce)).trim().length === 0); " +
                "const wcPromptRaw = __WC_QUESTION_JSON__; " +
                "const wcKey = wcGeminiKeyOf(wcPromptRaw); " +
                "var wcLatch = window.__wcGeminiTransfer || null; " +
                "if (!wcLatch || wcLatch.key !== wcKey) wcLatch = wcGeminiTransferArm(wcPromptRaw, 'confirm', 1); else if (window.__wcGeminiSubmit) wcLatch.submitted = 1; " +
                "wcGeminiTransferScan(wcLatch, false); " +
                "const wcUserNodes = Array.from(document.querySelectorAll('user-query')); " +
                "const wcSliceMatch = wcKey.length > 0 && wcUserNodes.slice(__WC_BEFORE_USERS__).some(n => wcGeminiFold(n.textContent || n.innerText || '').indexOf(wcKey) >= 0); " +
                "const wcTransferStrong = wcGeminiTransferStrong(wcLatch); " +
                "const wcStrong = wcSliceMatch || wcTransferStrong === 1; " +
                "const wcUsersRaw = wcUsers(); " +
                "const wcUsersOut = wcStrong && wcUsersRaw <= __WC_BEFORE_USERS__ ? __WC_BEFORE_USERS__ + 1 : wcUsersRaw; " +
                "const wcGeneratingNow = ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAny)); " +
                "const wcGeminiConfirm = {composerEmpty: wcEmptyNorm, qlBlank: !!ce && ce.classList.contains('ql-blank'), composerLenNorm: ce ? wcStripZw(wcText(ce)).trim().length : -1, userMatch: wcStrong, users: wcUsersOut, generating: wcGeneratingNow, transferStrong: wcTransferStrong, sawUser: wcLatch ? wcLatch.sawUser : 0, sawMain: wcLatch ? wcLatch.sawMain : 0, sawModel: wcLatch ? wcLatch.sawModel : 0, sawPath: wcLatch ? wcLatch.sawPath : 0, sawEmpty: wcLatch ? wcLatch.sawEmpty : 0, " +
                // 354 B4: probe retired (netProbe off) must
                // not ReferenceError on wcNet; zero fields keep
                // confirm fail-closed (uncertain, no resend).
                (if (netProbe) "streamGenerate: wcNet.streamGenerate, hook: wcNetDiag().hook, xhr: wcNetDiag().xhr, xhrNative: wcNetDiag().xhrNative, fetchTotal: wcNet.fetchTotal, xhrOpenTotal: wcNet.xhrOpenTotal}; "
                 else "streamGenerate: 0, hook: 0, xhr: 0, xhrNative: 0, fetchTotal: 0, xhrOpenTotal: 0}; ")
        } else {
            "const wcGeminiConfirm = {}; "
        }
        val confirmEmptyJs = "wcGeminiConfirm.composerEmpty"
        val confirm =
            "(() => { $pre $geminiTransferJs const ce = $confirmCe; $geminiConfirmJs return JSON.stringify(Object.assign({path: location.pathname, blocks: wcCands().length, users: wcUsers(), rows: wcRows(), composerPresent: !!ce, composerEmpty: $confirmEmptyJs, diag: wcDiag()}, wcGeminiConfirm)); })()"
        val extractNetJs = if (netProbe) {
            "net: wcNetDiag(), sample: wcSample(wcCs), "
        } else {
            ""
        }
        // 361 extract: when the reply renders as plain
        // main lines after the new prompt line (no
        // model-response candidate), append that text
        // as a candidate; sawModel with a lagging raw
        // row count maps rows to baseline+1 so the
        // picker sees the new row. Existing levels
        // and candidates are untouched.
        val extract = "(() => { $pre $geminiTransferJs const wcCs = wcCands(); const wcLatchE = window.__wcGeminiTransfer || null; wcGeminiTransferScan(wcLatchE, false); const wcAfter = wcLatchE ? wcGeminiMainAfterPrompt(wcLatchE) : ''; var wcRowsOut = wcRows(); if (wcAfter && !wcCs.some(c => c && (c.indexOf(wcAfter) >= 0 || wcAfter.indexOf(c) >= 0))) { wcCs.push(wcAfter); if (wcLevel === 'none') wcLevel = 'main-after-prompt'; } if (wcLatchE && wcLatchE.sawModel && wcRowsOut <= wcLatchE.rows0) wcRowsOut = wcLatchE.rows0 + 1; return JSON.stringify({stop: wcStop(), stopStrong: wcStopStrong(), stopBtn: wcStopBtn(), generatingSr: wcGenerating(), $extractNetJs" +
            "emptyPolls: 20, stallPolls: 2147483647, candidates: wcCs, users: wcUsers(), rows: wcRowsOut, level: wcLevel, anchors: wcAnchors(), diag: wcDiag(), path: location.pathname, href: location.href}); })()"
        val health = "(() => { try { $pre return JSON.stringify({href: location.href, title: document.title, vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, eds: wcComposer() ? 1 : 0, body: (document.body ? document.body.textContent : '').slice(0, 200)}); } catch (e) { return JSON.stringify({err: '' + e}); } })()"
        return WebSeatScriptSet(probe, focus, insert, send, enter, confirm, extract, health)
    }
}
