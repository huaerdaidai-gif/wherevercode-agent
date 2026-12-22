// WhereverCode Agent — Android
//
// 豆包 独立引擎（Funk 令四腿各自独立、不共享判定）：
// 本文件物理复制一份判定构建代码（Spec / prelude /
// scriptSet），spec 只保留本家分支；改本家判定只改本
// 文件，不影响别家三腿，
// 别家的改动也不会串进本家。与 iOS 同名文件 DoubaoSeatScripts
// 同构（同名对象、同判定）。358返修：Spec 只保留本家字段，他家恒假分支
// 已删，本家判定值不变；生成脚本行为等价，
// 不再声称逐字等价。
// SiteSeatScripts.scriptSet("doubao") 仅作兼容分发入口，
// WebSeatScriptLibrary 直连本对象。

package wherevercode.agent.core.webseat

/** 豆包 独立引擎脚本集构建（见文件头）。 */
object DoubaoSeatScripts {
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
        // Strict body extraction: only the configured
        // rowText containers count; missing/empty does
        // not TreeWalker-sweep the whole row.
        val strictRowText: Boolean = false,
        val countReliable: Boolean = false,
        // Screen-off stop control may be zero-size.
        val stopAnySize: Boolean = false,
        // Structure-empty extract verdict wait (polls).
        val structureEmptyPolls: Int = 20,
        // Screen-off send button may be zero-size:
        // wcSendBtn falls back to any-size matches.
        val sendAnySize: Boolean = false,
        // Confirm reads the any-size composer too.
        val confirmAnyComposer: Boolean = false,
        // ProseMirror empty editor may carry
        // placeholder / zero-width text; confirm
        // emptiness is normalized before trusted.
        val confirmNormalizedEmpty: Boolean = false,
    )


    // f9143f50 + B3 (4bf3312d): known Doubao structure
    // union_message > receive_message > message_content >
    // message_text_content (flow-markdown-body). Strict
    // rowText (muse1 mechanism): only message_text_content
    // inside the receive row counts. No send_message
    // users guess (no desensitised real-DOM evidence);
    // users falls back to data-turn/SR counting only.
    // replies/stop fallback selectors kept as-is.
    private fun spec(): Spec = Spec(
        composer = listOf(".ProseMirror[contenteditable=\"true\"]", "div.ProseMirror", "textarea[placeholder*=\"发消息\"]", "div[contenteditable=\"true\"][aria-label*=\"发消息\"]"),
        send = listOf("button.bg-dbx-fill-highlight", "button[aria-label*=\"发送\"]", "button[data-testid*=\"send\" i]"),
        stop = listOf("button[aria-label*=\"停止生成\"]", "button[aria-label*=\"停止\"]", "[role=\"button\"][aria-label*=\"停止\"]", "button[data-testid*=\"stop\" i]"),
        replies = "[data-testid=\"receive_message\"] [data-testid=\"message_text_content\"]",
        countReliable = true,
        rows = "[data-testid=\"receive_message\"]",
        rowText = "[data-testid=\"message_text_content\"]",
        strictRowText = true,
        sendAnySize = true,
        confirmAnyComposer = true,
        // 355: screen-off zero-size stop still proves
        // generating (shields the extract empty streak
        // and the settled verdict); strict body text
        // may lag thinking, so the structure verdict
        // waits 75 polls instead of the shared 20.
        stopAnySize = true,
        structureEmptyPolls = 75,
        confirmNormalizedEmpty = true,
    )

    private fun jsList(values: List<String>): String =
        values.joinToString(",", "[", "]") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" }

    private fun prelude(spec: Spec, netProbe: Boolean): String {
        // 346 screen-off: visible send button first,
        // then any-size fallback skipping disabled/
        // readOnly/aria-disabled. Loop vars are var
        // for Rhino.
        val wcPickJs = if (spec.sendAnySize) {
            "const wcPick = sels => { for (var i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { if (wcVis(els[j])) return els[j]; } } return null; };"
        } else {
            "const wcPick = sels => { for (let i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (let j = 0; j < els.length; j++) { if (wcVis(els[j])) return els[j]; } } return null; };"
        }
        val wcSendBtnJs = if (spec.sendAnySize) {
            "const wcSendBtn = () => { const vis = wcPick(${jsList(spec.send)}); if (vis) return vis; const sels = ${jsList(spec.send)}; for (var i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { const el = els[j]; if (!el.disabled && !el.readOnly && el.getAttribute('aria-disabled') !== 'true' && !wcExplicitHidden(el) && !(typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(el); return !!cs && cs.display === 'none'; } catch (e) { return false; } })())) return el; } } return null; };"
        } else {
            "const wcSendBtn = () => wcPick(${jsList(spec.send)});"
        }
        // stopStrong mirrors wcStop exactly.
        val wcStopStrongJs =
            "const wcStopStrong = wcStop;"
        // 354r: fetch hook + rAF/interval diagnostic
        // probe, only when this leg's netProbe toggle
        // is on (scriptSet parameter, default off);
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
        const wcComposer = () => { const v = wcPick(${jsList(spec.composer)}); if (v) return v; const sels = ${jsList(spec.composer)}; for (var i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { const el = els[j]; if (el && !el.disabled && !el.readOnly && el.getAttribute('aria-disabled') !== 'true' && !wcExplicitHidden(el)) return el; } } return null; };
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
        const wcStrictRowText = ${spec.strictRowText};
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
          if (wcStrictRowText) {
            const boxes = [];
            if (wcRowTextSel && row.matches && row.matches(wcRowTextSel)) boxes.push(row);
            if (wcRowTextSel) row.querySelectorAll(wcRowTextSel).forEach(el => {
              if (!boxes.some(b => b.contains(el))) boxes.push(el);
            });
            const strict = boxes.map(el => (el.textContent || el.innerText || '').trim())
              .filter(t => t).join('\n').trim();
            if (strict) return strict;
            return '';
          }
          const md = wcRowTextSel ? row.querySelector(wcRowTextSel) : null;
          const mt = md ? (md.textContent || md.innerText || '').trim() : '';
          if (mt) return mt;
          return wcVisibleText(row);
        };
        const wcDiag = () => { const q = sel => { if (!sel) return 0; try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const btn = wcSendBtn(); return {composer: q(${jsList(spec.composer)}.join(',')), send: q(${jsList(spec.send)}.join(',')), send_disabled: !btn || !!btn.disabled || btn.getAttribute('aria-disabled') === 'true', stop: q(${jsList(spec.stop)}.join(',')), users: q(wcUsersSel), rows: q(wcRowsSel), replies: q(wcRepliesSel), rowText: q(wcRowTextSel), strict: wcStrictRowText, fallback: false, visibleLen: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? wcVisibleText(r).length : -1; } catch (e) { return -2; } })(), kids: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r && r.childNodes ? r.childNodes.length : -1; } catch (e) { return -2; } })(), rowTextLen: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? ((r.innerText || r.textContent || "").length) : -1; } catch (e) { return -2; } })(), role: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? wcRole(r) : ""; } catch (e) { return "err"; } })()}; };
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
            if (turn.querySelector(wcAsstMark)) return 'assistant'; const sr = turn.querySelector('.sr-only, .visually-hidden'); if (sr && /(assistant|\bAI\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i.test(sr.textContent || '')) return 'assistant';
          }
        } catch (e) {} return ''; };
        const wcSrAsst = /(assistant|\bAI\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i; const wcSrUser = /^\s*(You|你|您|あなた|Du|Vous|Tú|Tu)[^\n]{0,12}(said|说|says|sagte|dit|dijiste|disse|言|말)/i; const wcSrAnchors = () => Array.from(document.querySelectorAll('.sr-only, .visually-hidden')).map(el => { const t = (el.textContent || '').trim(); if (!t || t.length > 60) return null; const r = wcSrAsst.test(t) ? 'assistant' : wcSrUser.test(t) ? 'user' : ''; return r ? {el: el, role: r, text: ''} : null; }).filter(Boolean); const wcSrSegments = () => { const anchors = wcSrAnchors(); if (!anchors.length) return []; const mainEl = document.querySelector('main'); const root = (mainEl && anchors.every(x => mainEl.contains(x.el))) ? mainEl : document.body; const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT); let cur = null, n; while (n = w.nextNode()) { let p = n.parentElement; if (!p) continue; let a = anchors.find(x => x.el === p || x.el.contains(p)); if (a) { cur = a; continue; } if (!cur) continue; if (p.closest('form, nav, aside, header, footer, button, [role="button"], [role="toolbar"], [contenteditable], textarea, script, style, [hidden], [aria-hidden="true"], .sr-only, .visually-hidden')) continue; if ((p.style && (p.style.display === 'none' || p.style.visibility === 'hidden' || p.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(p); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) continue; let t = (n.nodeValue || '').trim(); if (/^(AI).*(犯错|出错|make mistakes|can make mistakes)/i.test(t)) continue; if (t) cur.text += (cur.text ? '\n' : '') + t; } return anchors; }; let wcLevel = 'none'; const wcAnchors = () => { const q = sel => { try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const segs = wcSrSegments(); return {turns: q('[data-testid^="conversation-turn"]'), dataTurn: q('[data-turn]'), mainMd: q('main .markdown'), srOnly: q('.sr-only, .visually-hidden'), srAsst: segs.filter(x => x.role === 'assistant').length, srUser: segs.filter(x => x.role === 'user').length, segLens: segs.map(x => x.text.length), mainKids: (()=>{try{return document.querySelector('main')?document.querySelector('main').children.length:-1}catch(e){return -2}})(), articles: q('article'), msgRows: q('[class*=message],[data-testid*=message]'), recvRows: q('[data-testid=receive_message]'), sendRows: q('[data-testid=send_message]'), modelRows: q('model-response,[class*=model-response]'), userRows: q('user-query,[class*=user-query]'), bodyKids: document.body?document.body.children.length:-1, probe362: 1}; }; const wcCands = () => { wcLevel = 'none'; const out = []; const seen = new Set();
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
          /* Strict: an assistant row with no body
             container must not be rescued by sr
             segmentation sweeping Thinking/tool text. */
          if (!(wcStrictRowText && wcRowsSel && document.querySelector(wcRowsSel))) {
            wcSrSegments().filter(x => x.role === 'assistant').forEach(x => push(x.text));
          }
          if (out.length) wcLevel = 'sr';
          return out; };
        const wcStopVis = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        const wcStopAnySize = ${spec.stopAnySize};
        /* Zero-size stop still counts when enabled
           and not display/visibility hidden; disabled, hidden
           and aria-hidden controls never count. */
        const wcStopAny = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true' || e.hasAttribute('hidden') || e.getAttribute('aria-hidden') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        const wcGenerating = () => false;
        const wcStopBtn = () => ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAnySize ? wcStopAny : wcStopVis));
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
        // not a Spec field: default OFF for this
        // leg, overridable via netProbeOverride
        // (354 B4 probe-retirement shape).
        val netProbe = netProbeOverride ?: false
        val pre = prelude(spec, netProbe)

        // 359 confirm latch (mirror iOS): TYPE exact
        // arms a baseline (rows/blocks/users/stop) on
        // window; SEND marks clicked and installs a
        // MutationObserver latch; CONFIRM accepts only
        // transition evidence after the click (composer
        // cleared / generating newly present / new
        // receive row / latched transition), never a
        // stale draft, an old assistant row, or an
        // originally-empty composer. Screen-off DOM
        // lag (355/357 confirm_unproven, users=0 while
        // the bright page already held the reply) means
        // any one transition may be the only signal
        // inside the shared 12-poll window; the latch
        // also survives composer element replacement
        // between polls. No arm (raw confirm probe)
        // keeps the pre-359 normalized-empty reading.
        val armJs = """
        const wcDbStopNow = () => ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAny));
        const wcDbRowsNow = () => { try { return wcRowsSel ? document.querySelectorAll(wcRowsSel).length : 0; } catch (e) { return 0; } };
        const wcDbEmptyNow = () => { const ce = wcComposer() || wcAnyComposer(); if (!ce) return false; const strip = t => (t || '').replace(/[\u200b\u200c\u200d\ufeff\u00a0]/g, '').trim(); const cur = strip(wcText(ce)); if (!cur) return true; const ph = strip(ce.getAttribute('data-placeholder') || ce.getAttribute('aria-placeholder') || ce.getAttribute('placeholder') || ''); return !!ph && cur === ph; };
        const wcDbArm = () => { try { return window.__wcDbArm || null; } catch (e) { return null; } };
        const wcDbLatchCheck = () => { const a = wcDbArm(); if (!a || !a.typed || !a.clicked || a.latch) return; try { if (wcDbRowsNow() > a.rows0) a.latch = 'row-added'; else if (wcUsers() > (a.users0 || 0)) a.latch = 'user-added'; else if (wcCands().length > (a.blocks0 || 0)) a.latch = 'block-added'; else if (!a.stop0 && wcDbStopNow()) a.latch = 'generating'; else if (wcDbEmptyNow()) a.latch = 'composer-cleared'; if (a.latch && a.obs) { try { a.obs.disconnect(); } catch (e) {} a.obs = null; } } catch (e) {} };
        const wcDbObserve = () => { const a = wcDbArm(); if (!a || a.obs) return; try { if (typeof MutationObserver === 'undefined' || !document.body) return; const obs = new MutationObserver(() => wcDbLatchCheck()); obs.observe(document.body, {childList: true, subtree: true, characterData: true}); a.obs = obs; } catch (e) {} };
        const wcDbMarkClicked = () => { const a = wcDbArm(); if (!a || !a.typed) return; try { if (!a.clicked) { a.rows0 = wcDbRowsNow(); a.blocks0 = wcCands().length; a.users0 = wcUsers(); a.stop0 = wcDbStopNow() ? 1 : 0; } } catch (e) {} a.clicked = 1; wcDbObserve(); };
        """.trimIndent().replace("\n", " ")
        val probe = "(() => { $pre const ce = wcAnyComposer(); const sendPresent = ${jsList(spec.send)}.some(sel => !!document.querySelector(sel)); return JSON.stringify({href: location.href, path: location.pathname, composer: !!ce, visComposer: wcVis(ce), sendPresent: sendPresent, msgs: wcCands().length, msgsKnown: ${spec.countReliable}, tok: window.__wcNavTok || '', iw: window.innerWidth, ih: window.innerHeight}); })()"
        val focus = "(() => { $pre const ce = wcComposer(); if (!ce) return JSON.stringify({ok: false, err: 'no-composer'}); ce.focus(); return JSON.stringify({ok: document.activeElement === ce || ce.contains(document.activeElement)}); })()"
        val editorStateJs =
            "const editorOk = true; const quillReachable = false; const quillLen = -1;"
        val insert = """(() => { $pre $armJs const ce = wcComposer();
            if (!ce) return JSON.stringify({ok: false, err: 'no-composer'});
            const q = __WC_QUESTION_JSON__; ce.focus();
            /* 357 device: multiline q lands as <p> per line;
               textContent concatenates blocks with no newline
               (typed 965 vs composer_len 962, diff = 3 breaks),
               so exact compares whitespace-stripped text. */
            const wcFoldWs = t => wcNorm(t).replace(/\s+/g, '');
            const exact = () => wcFoldWs(wcText(ce)) === wcFoldWs(q);
            const selectAll = () => { const sel = window.getSelection(); const range = document.createRange();
              range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); };
            if (exact()) {
              /* Insert already landed; do not let the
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
            try { if (exact() && wcFoldWs(q).length > 0) { const wcDbOld = wcDbArm(); if (wcDbOld && wcDbOld.obs) { try { wcDbOld.obs.disconnect(); } catch (e) {} } window.__wcDbArm = {typed: 1, qLen: wcFoldWs(q).length, rows0: wcDbRowsNow(), blocks0: wcCands().length, users0: wcUsers(), stop0: wcDbStopNow() ? 1 : 0, clicked: 0, latch: '', obs: null, at: Date.now()}; } } catch (e) {}
            $editorStateJs
            const btn = wcSendBtn();
            const sendReady = !!btn && !btn.disabled && btn.getAttribute('aria-disabled') !== 'true';
            const ok = exact() && editorOk;
            return JSON.stringify({ok: ok, exact: exact(), editorOk: editorOk, sendReady: sendReady, typed: q.length, composer_len: wcText(ce).length, send_disabled: !sendReady, quill_reachable: quillReachable, quill_len: quillLen, actual: wcText(ce).length, diag: wcDiag()});
          })()""".replace("\n", " ")
        val send =
            "(() => { $pre $armJs const b = wcSendBtn(); if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { wcDbMarkClicked(); try { ['pointerdown','mousedown','pointerup','mouseup'].forEach(t => { try { b.dispatchEvent(new MouseEvent(t, {bubbles: true, cancelable: true})); } catch (e) {} }); b.click(); } catch (e) { const a = wcDbArm(); if (a) a.clicked = 0; return 'no-send-btn'; } return 'clicked'; } return 'no-send-btn'; })()"
        val enter =
            "(() => { $pre $armJs const ce = wcComposer(); if (!ce) return 'no-composer'; ce.focus(); wcDbMarkClicked(); ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); return 'enter'; })()"
        // confirmAnyComposer: a zero-size composer
        // still proves present/empty.
        val confirmCe = if (spec.confirmAnyComposer) {
            "wcComposer() || wcAnyComposer()"
        } else {
            "wcComposer()"
        }
        // 355 confirm evidence: normalized emptiness
        // plus any-size generating for diagnostics.
        val doubaoConfirmJs = if (spec.confirmNormalizedEmpty) {
            "const wcStripZw = s => (s || '').replace(/[\\u200b\\u200c\\u200d\\ufeff\\u00a0]/g, ''); " +
                "const wcPlaceholder = ce ? (ce.getAttribute('data-placeholder') || ce.getAttribute('aria-placeholder') || ce.getAttribute('placeholder') || '') : ''; " +
                "const wcComposerNorm = ce ? wcStripZw(wcText(ce)).trim() : ''; " +
                "const wcPlaceholderNorm = wcStripZw(wcNorm(wcPlaceholder)).trim(); " +
                "const wcEmptyNorm = !!ce && (wcComposerNorm.length === 0 || (wcPlaceholderNorm.length > 0 && wcComposerNorm === wcPlaceholderNorm)); " +
                "const wcGeneratingNow = ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAny)); " +
                "const wcDoubaoConfirm = {composerEmpty: wcEmptyNorm, composerLenNorm: ce ? wcComposerNorm.length : -1, generating: wcGeneratingNow}; "
        } else {
            ""
        }
        // 359: confirm reads the arm latch. Evidence
        // kinds map onto the shared confirmOk fields
        // only when the composer still reads non-empty
        // (stale draft): a new receive row counts as
        // the new block whose text lags; newly-present
        // generating / a latched clear counts as the
        // accepted user message whose row lags
        // (users=0 on device). composerEmpty itself
        // stays truthful, except a fresh arm that was
        // never typed or never clicked reports false
        // so an originally-empty composer cannot
        // confirm. sentEvidence/evidenceKind carry
        // the explicit verdict for diagnostics.
        val confirmEvidenceJs =
            "const wcDbA = wcDbArm(); " +
                "const wcDbFresh = !!wcDbA && (Date.now() - (wcDbA.at || 0) < 240000); " +
                "const wcDbRows = wcDbRowsNow(); " +
                "const wcDbBlocks = wcCands().length; " +
                "const wcDbUsers = wcUsers(); " +
                "let wcDbKind = ''; " +
                "if (wcDbFresh && wcDbA.typed && wcDbA.clicked) { " +
                "if (wcDbA.latch) wcDbKind = wcDbA.latch; " +
                "else if (wcDbRows > wcDbA.rows0) wcDbKind = 'row-added'; " +
                "else if (wcDbUsers > (wcDbA.users0 || 0)) wcDbKind = 'user-added'; " +
                "else if (wcDbBlocks > (wcDbA.blocks0 || 0)) wcDbKind = 'block-added'; " +
                "else if (!wcDbA.stop0 && wcGeneratingNow) wcDbKind = 'generating'; " +
                "else if (wcEmptyNorm) wcDbKind = 'composer-cleared'; } " +
                "const wcDbEvidence = !!wcDbKind; " +
                "const wcDbComposerEmpty = wcEmptyNorm && !(wcDbFresh && (!wcDbA.typed || !wcDbA.clicked)); " +
                "let wcDbBlocksOut = wcDbBlocks; " +
                "let wcDbUsersOut = wcDbUsers; " +
                "if (wcDbEvidence && !wcDbComposerEmpty) { " +
                "if (wcDbKind === 'row-added') wcDbBlocksOut = Math.max(wcDbBlocks, wcDbA.blocks0 + 1); " +
                "else wcDbUsersOut = Math.max(wcDbUsers, wcDbA.users0 + 1); } "
        val confirm =
            "(() => { $pre $armJs const ce = $confirmCe; $doubaoConfirmJs $confirmEvidenceJs return JSON.stringify(Object.assign({path: location.pathname, blocks: wcDbBlocksOut, users: wcDbUsersOut, rows: wcRows(), composerPresent: !!ce, composerEmpty: wcDbComposerEmpty, diag: wcDiag()}, wcDoubaoConfirm, {composerEmpty: wcDbComposerEmpty, sentEvidence: wcDbEvidence, evidenceKind: wcDbKind, armClicked: wcDbFresh && wcDbA.clicked ? 1 : 0, rowsBefore: wcDbFresh ? wcDbA.rows0 : -1, rowsNow: wcDbRows, blocksBefore: wcDbFresh ? wcDbA.blocks0 : -1, generatingBefore: wcDbFresh ? wcDbA.stop0 : -1})); })()"
        val extractNetJs = if (netProbe) {
            "net: wcNetDiag(), sample: wcSample(wcCs), "
        } else {
            ""
        }
        val extract = "(() => { $pre const wcCs = wcCands(); return JSON.stringify({stop: wcStop(), stopStrong: wcStopStrong(), stopBtn: wcStopBtn(), generatingSr: wcGenerating(), $extractNetJs" +
            "emptyPolls: ${spec.structureEmptyPolls}, stallPolls: 2147483647, candidates: wcCs, users: wcUsers(), rows: wcRows(), level: wcLevel, anchors: wcAnchors(), diag: wcDiag(), path: location.pathname, href: location.href}); })()"
        val health = "(() => { try { $pre return JSON.stringify({href: location.href, title: document.title, vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, eds: wcComposer() ? 1 : 0, body: (document.body ? document.body.textContent : '').slice(0, 200)}); } catch (e) { return JSON.stringify({err: '' + e}); } })()"
        return WebSeatScriptSet(probe, focus, insert, send, enter, confirm, extract, health)
    }
}
