// WhereverCode Agent — Android
//
// Gemini 独立引擎（Funk 令四腿各自独立、不共享判定）：
// 本文件物理复制一份判定构建代码（Spec / prelude /
// scriptSet），spec 只保留本家分支；改本家判定只改本
// 文件，不影响别家三腿，
// 别家的改动也不会串进本家。与 iOS 同名文件 GeminiSeatScripts
// 同构（同名对象、同判定）。拆分时与原 SiteSeatScripts
// 本家分支逐字等价，不改判定逻辑、选择器与字段。
// SiteSeatScripts.scriptSet("gemini") 仅作兼容分发入口，
// WebSeatScriptLibrary 直连本对象。

package wherevercode.agent.core.webseat

/** Gemini 独立引擎脚本集构建（见文件头）。 */
object GeminiSeatScripts {
    private data class Spec(
        val composer: List<String>,
        val send: List<String>,
        val stop: List<String>,
        val replies: String,
        val gemini: Boolean,
        val users: String = "",
        val rows: String = "",
        // Row body selector for wcRowText; provider-scoped so
        // Claude-only blocks never leak into other seats.
        val rowText: String = ".markdown, .prose",
        // Strict body extraction (Claude): only the configured
        // rowText containers count; missing/empty returns empty
        // instead of TreeWalker-sweeping the whole row, so
        // Thinking/tool text never becomes a candidate.
        val strictRowText: Boolean = false,
        val countReliable: Boolean = false,
        // GPT-only opt-ins (344): screen-off stop control may
        // be zero-size and the generating indicator may be the
        // only positive evidence while no assistant row exists.
        // Defaults keep every other seat behaviour-equivalent.
        val stopAnySize: Boolean = false,
        val generatingSr: Boolean = false,
        val structureEmptyPolls: Int = 20,
        // Doubao/Gemini opt-ins (346 screen-off): the send
        // button and composer may be zero-size with the
        // screen off, so wcSendBtn falls back to any-size
        // matches and confirm reads the any-size composer.
        // Defaults keep every other seat's pick unchanged.
        val sendAnySize: Boolean = false,
        val confirmAnyComposer: Boolean = false,
        // Provider-owned send picker override (355r): a
        // Spec may carry its own wcSendBtn JS (selector
        // list via __WC_SEND_SELS__); null keeps the shared
        // pick unchanged. Provider logic lives in its own
        // Spec entry, not in the shared script constructor.
        val sendBtnJs: String? = null,
        // 355 Doubao-only: a ProseMirror empty editor may
        // still carry placeholder / zero-width text, so
        // confirm emptiness is normalized before it is
        // trusted (see the confirm script below). Default
        // keeps every other seat's confirm text unchanged.
        val confirmNormalizedEmpty: Boolean = false,
        // Claude-only: strict body missing/empty falls back to
        // row visible text excluding thinking/tool/button nodes.
        val rowVisibleFallback: Boolean = false,
        // 354r opt-ins: net probe (fetch hook + rAF/interval
        // diagnostics) and no-progress watchdog default OFF
        // so non-opt-in seats keep pre-354 behaviour
        // (behaviour-equivalent, not byte-identical:
        // extract gains inert fields). GPT: probe +
        // watchdog. Gemini: probe only (StreamGenerate).
        // Probe removal/downgrade plan: this is a
        // diagnostic, not a feature. Once device logs
        // settle GPT EXTRACT / Gemini CONFIRM, flip
        // netProbe off per provider (Spec opt-in, no
        // engine change); if counters must stay, downgrade
        // to fetch counting only and drop the resident
        // rAF/interval. Device A/B (probe on/off) before
        // any claim the probe does not alter behaviour.
        val netProbe: Boolean = false,
        val stallPolls: Int = Int.MAX_VALUE,
        // 355 GPT-only risk circuit: an Unusual-activity
        // banner latches a 10-minute page-local breaker;
        // insert/send/enter refuse (no blind retry), the
        // residual draft is cleared before typing and on
        // trip, and confirm never treats that cleared
        // composer as sent evidence. Default OFF keeps
        // every other seat behaviour-equivalent.
        val riskCircuit: Boolean = false,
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
        netProbe = true,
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
            "const wcGeminiSendReady = el => { if (!el || el.disabled || el.readOnly || el.getAttribute('aria-disabled') === 'true' || el.getAttribute('aria-hidden') === 'true') return false; if (el.hasAttribute && el.hasAttribute('hidden')) return false; if (el.closest && el.closest('[hidden],[aria-hidden=\"true\"]')) return false; try { var n = el; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } } catch (e) {} return true; }; " +
            "const wcSendBtn = () => { const sels = __WC_SEND_SELS__; var fallback = null; for (var i = 0; i < sels.length; i++) { var els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { var el = els[j]; if (!wcGeminiSendReady(el)) continue; if (wcVis(el)) return el; if (!fallback) fallback = el; } } return fallback; };",
    )

    private fun jsList(values: List<String>): String =
        values.joinToString(",", "[", "]") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" }

    private fun prelude(spec: Spec): String {
        // 346 screen-off opt-in only (Doubao/Gemini): visible
        // send button first, then any-size fallback skipping
        // disabled/readOnly/aria-disabled (no size/display
        // check; 343 Doubao device-proven shape). Loop vars
        // are var for Rhino. Non-opt-in seats keep the
        // previous wcPick/wcSendBtn behaviour.
        val wcPickJs = if (spec.sendAnySize) {
            "const wcPick = sels => { for (var i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { if (wcVis(els[j])) return els[j]; } } return null; };"
        } else {
            "const wcPick = sels => { for (let i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (let j = 0; j < els.length; j++) { if (wcVis(els[j])) return els[j]; } } return null; };"
        }
        // 355r: provider-owned picker override from the
        // Spec entry wins; otherwise the shared pick below
        // is unchanged for every seat.
        val wcSendBtnJs = spec.sendBtnJs
            ?.replace("__WC_SEND_SELS__", jsList(spec.send))
            ?: if (spec.sendAnySize) {
            "const wcSendBtn = () => { const vis = wcPick(${jsList(spec.send)}); if (vis) return vis; const sels = ${jsList(spec.send)}; for (var i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { const el = els[j]; if (!el.disabled && !el.readOnly && el.getAttribute('aria-disabled') !== 'true' && wcVis(el)) return el; } } return null; };"
        } else {
            "const wcSendBtn = () => wcPick(${jsList(spec.send)});"
        }
        // 354r: strong-stop grading is GPT-only; every
        // other seat's stopStrong mirrors wcStop exactly
        // (pre-354 semantics, incl. sized disabled stop).
        val wcStopStrongJs = if (spec.stallPolls != Int.MAX_VALUE) {
            "const wcStopStrong = () => ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(e => wcStopVis(e) && !e.disabled && e.getAttribute('aria-disabled') !== 'true'));"
        } else {
            "const wcStopStrong = wcStop;"
        }
        // 354r: fetch hook + rAF/interval probe only for
        // netProbe opt-in seats (GPT/Gemini); other seats'
        // scripts contain no __wcNet at all.
        val wcNetJs = if (spec.netProbe) {
            "const wcNet = (() => { if (window.__wcNet) return window.__wcNet; const n = {convStarted: 0, convHeaders: 0, convBytes: 0, convPrepareStarted: 0, convPrepareHeaders: 0, convPrepareBytes: 0, streamGenerate: 0, fetchTotal: 0, xhrOpenTotal: 0}; window.__wcNet = n; try { const of = window.fetch; if (of && !of.__wcWrapped) { const wf = function(input, init) { n.fetchTotal++; let u = ''; let m = 'GET'; try { u = typeof input === 'string' ? input : (input && input.url) || ''; m = ((init && init.method) || (input && input.method) || 'GET').toUpperCase(); } catch (e) {} const isPrepare = m === 'POST' && /\\/backend-api\\/conversation\\/prepare(\\?|$)/.test(u); const isConv = m === 'POST' && /\\/backend-api\\/conversation(\\?|$)/.test(u); const isStream = u.indexOf('StreamGenerate') >= 0; if (isConv) n.convStarted++; if (isPrepare) n.convPrepareStarted++; if (isStream) n.streamGenerate++; return of.apply(this, arguments); }; wf.__wcWrapped = true; window.fetch = wf; } } catch (e) {} try { const xo = XMLHttpRequest.prototype.open; if (xo && !xo.__wcWrapped) { const wo = function() { n.xhrOpenTotal++; return xo.apply(this, arguments); }; wo.__wcWrapped = true; XMLHttpRequest.prototype.open = wo; } } catch (e) {} return n; })(); " +
            "const wcNetDiag = () => ({convStarted: wcNet.convStarted, convHeaders: wcNet.convHeaders, convBytes: wcNet.convBytes, convPrepareStarted: wcNet.convPrepareStarted, convPrepareHeaders: wcNet.convPrepareHeaders, convPrepareBytes: wcNet.convPrepareBytes, streamGenerate: wcNet.streamGenerate, fetchTotal: wcNet.fetchTotal, xhrOpenTotal: wcNet.xhrOpenTotal, vis: document.visibilityState, hook: window.fetch && window.fetch.__wcWrapped ? 1 : 0, xhr: window.XMLHttpRequest && XMLHttpRequest.prototype.open && XMLHttpRequest.prototype.open.__wcWrapped ? 1 : 0, xhrNative: window.XMLHttpRequest && XMLHttpRequest.prototype.open && /\\[native code\\]/.test(String(XMLHttpRequest.prototype.open)) ? 1 : 0}); " +
            "const wcSample = cs => { const q = sel => { try { return sel ? document.querySelectorAll(sel).length : 0; } catch (e) { return -1; } }; const stops = []; ${jsList(spec.stop)}.forEach(sel => { try { document.querySelectorAll(sel).forEach(e => stops.push(e)); } catch (e) {} }); const a = wcAnchors(); return {primaryRows: q(wcRowsSel), fallbackRows: a.srAsst, turns: a.turns, markdown: a.mainMd, srAssistant: a.srAsst, generatingSr: wcGenerating() ? 1 : 0, stopCount: stops.length, stopDisabled: stops.filter(e => e.disabled || e.getAttribute('aria-disabled') === 'true').length, lastAssistantTextLength: cs && cs.length ? cs[cs.length - 1].length : 0, href: location.href}; };"
        } else {
            ""
        }
        // 355: risk-circuit helpers only for the opt-in
        // seat (GPT); other preludes gain no wcRisk* code.
        val wcRiskJs = if (spec.riskCircuit) {
            "const wcRiskRe = /(unusual activity|异常活动|活动异常)/i; const wcRiskHidden = node => { var n = node; while (n) { if (n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) return true; if (n.getAttribute && n.getAttribute('aria-hidden') === 'true') return true; if ((n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return true; n = n.parentElement; } return false; }; const wcRiskBanner = () => { try { return Array.from(document.querySelectorAll('[role=\"alert\"], [role=\"alertdialog\"], [role=\"dialog\"], [role=\"status\"], [aria-live=\"assertive\"], [data-testid*=\"toast\" i], [class*=\"toast\" i], [class*=\"banner\" i]')).some(el => { if (!el || wcRiskHidden(el)) return false; if (el.closest && el.closest('[data-message-author-role], [data-testid^=\"conversation-turn\"], form, [contenteditable]')) return false; const t = (el.textContent || el.innerText || '').trim(); return t.length > 0 && t.length <= 500 && wcRiskRe.test(t); }); } catch (e) { return false; } }; const wcRiskLatched = () => { try { const t = window.__wcRiskCircuitAt || 0; return t > 0 && (Date.now() - t) < 600000; } catch (e) { return false; } }; const wcRiskCheck = () => { const b = wcRiskBanner(); if (b) { try { window.__wcRiskCircuitAt = Date.now(); } catch (e) {} } return b || wcRiskLatched(); }; const wcDraftLen = ce => ce ? wcText(ce).replace(/[\\u200b\\u200c\\u200d\\ufeff\\u00a0]/g, '').trim().length : -1; const wcClearDraft = ce => { if (!ce) return false; if (wcDraftLen(ce) === 0) return true; try { ce.focus(); } catch (e) {} if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') { try { const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set; setter.call(ce, ''); } catch (e) { ce.value = ''; } } else { try { const sel = window.getSelection(); const range = document.createRange(); range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); } catch (e) {} try { document.execCommand('delete', false, null); } catch (e) {} if (wcDraftLen(ce) > 0) { try { ce.innerHTML = ''; } catch (e) {} } } try { ce.dispatchEvent(new InputEvent('input', {inputType: 'deleteContentBackward', bubbles: true})); } catch (e) {} try { ce.dispatchEvent(new Event('change', {bubbles: true})); } catch (e) {} return wcDraftLen(ce) === 0; };"
        } else {
            ""
        }
        return """
        const wcVis = e => { if (!e || e.disabled || e.readOnly) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        $wcPickJs
        const wcComposer = () => wcPick(${jsList(spec.composer)});
        const wcAnyComposer = () => { const sels = ${jsList(spec.composer)}; for (let i = 0; i < sels.length; i++) { const el = document.querySelector(sels[i]); if (el && !el.disabled && !el.readOnly && wcVis(el)) return el; } return null; };
        $wcSendBtnJs
        const wcNorm = s => (s || '').replace(/\r\n?/g, '\n').split('\n').map(x => x.trim()).filter(x => x.length).join('\n');
        const wcText = ce => wcNorm(ce.value !== undefined && ce.tagName !== 'DIV' ? ce.value : (ce.textContent || ce.innerText || ''));
        const wcRowsSel = ${jsList(listOf(spec.rows))}[0];
        /* 327: row-first extraction. Prefer the .markdown block;
           when absent/empty fall back to the row visible text,
           excluding buttons/toolbars/hidden/sr-only. Never body.
           Strict providers (Claude) never fall back: only the
           configured body containers count, missing/empty is
           empty, so Thinking/tool text cannot pollute replies.
           Block comment only: prelude newlines are flattened to
           spaces below, a line comment would comment out the
           whole script (327 SyntaxError, seat never healthy). */
        const wcRowTextSel = ${jsList(listOf(spec.rowText))}[0];
        const wcStrictRowText = ${spec.strictRowText};
        const wcRowVisibleFallback = ${spec.rowVisibleFallback};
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
            return wcRowVisibleFallback ? wcVisibleText(row) : '';
          }
          const md = wcRowTextSel ? row.querySelector(wcRowTextSel) : null;
          const mt = md ? (md.textContent || md.innerText || '').trim() : '';
          if (mt) return mt;
          return wcVisibleText(row);
        };
        const wcDiag = () => { const q = sel => { if (!sel) return 0; try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const btn = wcSendBtn(); return {composer: q(${jsList(spec.composer)}.join(',')), send: q(${jsList(spec.send)}.join(',')), send_disabled: !btn || !!btn.disabled || btn.getAttribute('aria-disabled') === 'true', stop: q(${jsList(spec.stop)}.join(',')), users: q(wcUsersSel), rows: q(wcRowsSel), replies: q(wcRepliesSel), rowText: q(wcRowTextSel), strict: wcStrictRowText, fallback: wcRowVisibleFallback, visibleLen: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? wcVisibleText(r).length : -1; } catch (e) { return -2; } })(), kids: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r && r.childNodes ? r.childNodes.length : -1; } catch (e) { return -2; } })(), rowTextLen: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? ((r.innerText || r.textContent || "").length) : -1; } catch (e) { return -2; } })(), role: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? wcRole(r) : ""; } catch (e) { return "err"; } })()}; };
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
            if (turn.querySelector(wcAsstMark)) return 'assistant'; const sr = turn.querySelector('.sr-only, .visually-hidden'); if (sr && /(ChatGPT|Claude|Gemini|Grok|assistant|\bAI\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i.test(sr.textContent || '')) return 'assistant';
          }
        } catch (e) {} return ''; };
        const wcSrAsst = /(ChatGPT|Claude|Gemini|Grok|assistant|\bAI\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i; const wcSrUser = /^\s*(You|你|您|あなた|Du|Vous|Tú|Tu)[^\n]{0,12}(said|说|says|sagte|dit|dijiste|disse|言|말)/i; const wcSrAnchors = () => Array.from(document.querySelectorAll('.sr-only, .visually-hidden')).map(el => { const t = (el.textContent || '').trim(); if (!t || t.length > 60) return null; const r = wcSrAsst.test(t) ? 'assistant' : wcSrUser.test(t) ? 'user' : ''; return r ? {el: el, role: r, text: ''} : null; }).filter(Boolean); const wcSrSegments = () => { const anchors = wcSrAnchors(); if (!anchors.length) return []; const mainEl = document.querySelector('main'); const root = (mainEl && anchors.every(x => mainEl.contains(x.el))) ? mainEl : document.body; const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT); let cur = null, n; while (n = w.nextNode()) { let p = n.parentElement; if (!p) continue; let a = anchors.find(x => x.el === p || x.el.contains(p)); if (a) { cur = a; continue; } if (!cur) continue; if (p.closest('form, nav, aside, header, footer, button, [role="button"], [role="toolbar"], [contenteditable], textarea, script, style, [hidden], [aria-hidden="true"], .sr-only, .visually-hidden')) continue; if ((p.style && (p.style.display === 'none' || p.style.visibility === 'hidden' || p.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(p); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) continue; let t = (n.nodeValue || '').trim(); if (/^(ChatGPT|Claude|AI).*(犯错|出错|make mistakes|can make mistakes)/i.test(t)) continue; if (t) cur.text += (cur.text ? '\n' : '') + t; } return anchors; }; let wcLevel = 'none'; const wcAnchors = () => { const q = sel => { try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const segs = wcSrSegments(); return {turns: q('[data-testid^="conversation-turn"]'), dataTurn: q('[data-turn]'), mainMd: q('main .markdown'), srOnly: q('.sr-only, .visually-hidden'), srAsst: segs.filter(x => x.role === 'assistant').length, srUser: segs.filter(x => x.role === 'user').length, segLens: segs.map(x => x.text.length)}; }; const wcCands = () => { wcLevel = 'none'; const out = []; const seen = new Set();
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
          /* Strict providers: an assistant row with no body
             container must not be rescued by sr segmentation
             sweeping Thinking/tool text. */
          if (!(wcStrictRowText && wcRowsSel && document.querySelector(wcRowsSel))) {
            wcSrSegments().filter(x => x.role === 'assistant').forEach(x => push(x.text));
          }
          if (out.length) wcLevel = 'sr';
          return out; };
        const wcStopVis = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        const wcStopAnySize = ${spec.stopAnySize};
        const wcGeneratingSr = ${spec.generatingSr};
        /* GPT opt-in: zero-size stop still counts when enabled
           and not display/visibility hidden; disabled, hidden
           and aria-hidden controls never count. */
        const wcStopAny = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true' || e.hasAttribute('hidden') || e.getAttribute('aria-hidden') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        /* GPT opt-in generating evidence: sr/live/status text
           only, short status strings, never reply candidates. */
        const wcGenerating = () => wcGeneratingSr && Array.from(document.querySelectorAll('.sr-only, .visually-hidden, [aria-live], [role="status"]')).some(el => { const t = (el.textContent || '').trim(); return t.length > 0 && t.length <= 80 && /(ChatGPT.*(正在回应|正在生成|思考中)|ChatGPT is (responding|generating|thinking))/i.test(t); });
        const wcStopBtn = () => ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAnySize ? wcStopAny : wcStopVis));
        const wcStop = () => wcStopBtn() || wcGenerating();
        $wcStopStrongJs
        $wcNetJs
        $wcRiskJs
        const wcUsers = () => { const sel = ${jsList(listOf(spec.users))}[0]; const n = sel ? document.querySelectorAll(sel).length : 0; if (n > 0) return n; const turns = new Set(); document.querySelectorAll('[data-turn="user"], [data-testid^="conversation-turn"]').forEach(t => { if (wcRole(t) === 'user') turns.add(t); }); if (turns.size > 0) return turns.size; return wcSrAnchors().filter(x => x.role === 'user').length; };
        const wcRows = () => { const n = wcRowsSel ? document.querySelectorAll(wcRowsSel).length : 0; if (n > 0) return n; const sr = wcSrAnchors().filter(x => x.role === 'assistant').length; return sr > 0 ? sr : wcCands().length; };
    """.trimIndent().replace("\n", " ")
    }

    fun scriptSet(
        // 354 B4 test hook: probe-retirement shape.
        netProbeOverride: Boolean? = null,
    ): WebSeatScriptSet {
        val baseSpec = spec()
        val spec = if (netProbeOverride == null) baseSpec
            else baseSpec.copy(netProbe = netProbeOverride)
        val pre = prelude(spec)
        // 355 GPT-only snippets; empty for every other seat.
        val riskProbeField = if (spec.riskCircuit) "risk: wcRiskCheck(), " else ""
        val riskInsertJs = if (spec.riskCircuit) "if (wcRiskCheck()) { const cleared = wcClearDraft(ce); return JSON.stringify({ok: false, err: 'risk-circuit', risk: true, exact: false, editorOk: false, sendReady: false, typed: 0, composer_len: wcText(ce).length, send_disabled: true, draft_cleared: cleared, diag: wcDiag()}); } if (!exact() && wcDraftLen(ce) > 0 && !wcClearDraft(ce)) { return JSON.stringify({ok: false, err: 'draft-clear-failed', risk: false, exact: false, editorOk: false, sendReady: false, typed: 0, composer_len: wcText(ce).length, send_disabled: true, draft_cleared: false, diag: wcDiag()}); }" else ""
        val riskInsertField = if (spec.riskCircuit) "risk: false, " else ""
        val riskConfirmJs = if (spec.riskCircuit) "const wcRiskNow = wcRiskCheck();" else ""
        val riskConfirmObj = if (spec.riskCircuit) ", {risk: wcRiskNow}" else ""
        val riskExtractField = if (spec.riskCircuit) "risk: wcRiskCheck(), " else ""
        val probe = "(() => { $pre const ce = wcAnyComposer(); const sendPresent = ${jsList(spec.send)}.some(sel => !!document.querySelector(sel)); return JSON.stringify({href: location.href, path: location.pathname, composer: !!ce, visComposer: wcVis(ce), sendPresent: sendPresent, msgs: wcCands().length, msgsKnown: ${spec.countReliable}, tok: window.__wcNavTok || '', ${riskProbeField}iw: window.innerWidth, ih: window.innerHeight}); })()"
        val focus = "(() => { $pre const ce = wcComposer(); if (!ce) return JSON.stringify({ok: false, err: 'no-composer'}); ce.focus(); return JSON.stringify({ok: document.activeElement === ce || ce.contains(document.activeElement)}); })()"
        // Gemini-only Quill lookup (351 screen-off): the
        // instance may hang on .ql-container or another
        // ancestor/subtree node, not ce/rich-textarea; the
        // narrow lookup left DOM text the model never saw,
        // so send stayed missing/disabled (350 tries=10).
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
                "return out; } catch (e) { return {btn_total: -1}; } }; "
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
            const q = __WC_QUESTION_JSON__; ce.focus();
            $geminiInsert
            /* 357 device: multiline q lands as <p> per line;
               textContent concatenates blocks with no newline
               (typed 965 vs composer_len 962, diff = 3 breaks),
               so exact compares whitespace-stripped text. */
            const wcFoldWs = t => wcNorm(t).replace(/\s+/g, '');
            const exact = () => wcFoldWs(wcText(ce)) === wcFoldWs(q);
            const selectAll = () => { const sel = window.getSelection(); const range = document.createRange();
              range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); };
            $riskInsertJs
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
            return JSON.stringify({ok: ok, exact: exact(), editorOk: editorOk, sendReady: sendReady, typed: q.length, composer_len: wcText(ce).length, send_disabled: !sendReady, quill_reachable: quillReachable, quill_len: quillLen, actual: wcText(ce).length, ${riskInsertField}geminiDiag: ${if (spec.gemini) "wcGeminiBtnDiag()" else "null"}, diag: wcDiag()});
          })()""".replace("\n", " ")
        // Gemini-only send (346 screen-off): the draft may sit
        // in a zero-size composer with Quill's model out of
        // sync, so the click alone never submits. Re-sync
        // Quill from the DOM draft, focus, fire input/change,
        // then the same send-button click as every seat.
        // Non-Gemini send keeps the previous click text.
        val send = if (spec.gemini) {
            "(() => { $pre $geminiQuillJs const ce = wcComposer() || wcAnyComposer(); " +
                "var diag = {quill_reachable_before: false, quill_reachable_after: false, set_text_called: false, set_text_ok: false}; " +
                "if (ce) { const host = ce.closest ? ce.closest('rich-textarea') : null; " +
                "const draft = wcText(ce); diag = wcGeminiResync(ce); " +
                "ce.focus(); " +
                "try { ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: draft, bubbles: true})); } catch (e) {} " +
                "if (host) { try { host.dispatchEvent(new Event('input', {bubbles: true})); host.dispatchEvent(new Event('change', {bubbles: true})); } catch (e) {} } } " +
                "const b = wcSendBtn(); var r = 'no-send-btn'; " +
                "if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); r = 'clicked'; } " +
                "Object.assign(diag, wcGeminiBtnDiag()); diag.r = r; return JSON.stringify(diag); })()"
        } else if (spec.riskCircuit) {
            // 355 GPT: risk banner/latch -> clear draft, no
            // click, explicit refusal (engine retries then
            // re-refuse; never a blind send).
            "(() => { $pre if (wcRiskCheck()) { const wcRiskCe = wcComposer() || wcAnyComposer(); if (wcRiskCe) wcClearDraft(wcRiskCe); return 'risk-circuit'; } const b = wcSendBtn(); if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); return 'clicked'; } return 'no-send-btn'; })()"
        } else {
            "(() => { $pre const b = wcSendBtn(); if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); return 'clicked'; } return 'no-send-btn'; })()"
        }
        // Gemini-only enter (346): any-size composer plus the
        // full keydown/keypress/keyup sequence with legacy
        // keyCode/which pinned to 13 (Quill/Angular handlers
        // key off different fields). Non-Gemini enter keeps
        // the previous single-keydown text.
        val enter = if (spec.gemini) {
            "(() => { $pre $geminiQuillJs const ce = wcComposer() || wcAnyComposer(); " +
                "if (!ce) return JSON.stringify(Object.assign({r: 'no-composer', quill_reachable_before: false, quill_reachable_after: false, set_text_called: false, set_text_ok: false}, wcGeminiBtnDiag())); " +
                "const diag = wcGeminiResync(ce); ce.focus(); " +
                "['keydown', 'keypress', 'keyup'].forEach(function (t) { " +
                "var ev = new KeyboardEvent(t, {key: 'Enter', code: 'Enter', bubbles: true, cancelable: true}); " +
                "try { Object.defineProperty(ev, 'keyCode', {value: 13}); } catch (e) {} " +
                "try { Object.defineProperty(ev, 'which', {value: 13}); } catch (e) {} " +
                "ce.dispatchEvent(ev); }); Object.assign(diag, wcGeminiBtnDiag()); diag.r = 'enter'; return JSON.stringify(diag); })()"
        } else if (spec.riskCircuit) {
            // 355 GPT: Enter fallback is also circuit-broken.
            "(() => { $pre if (wcRiskCheck()) { const wcRiskCe = wcComposer() || wcAnyComposer(); if (wcRiskCe) wcClearDraft(wcRiskCe); return 'risk-circuit'; } const ce = wcComposer(); if (!ce) return 'no-composer'; ce.focus(); ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); return 'enter'; })()"
        } else {
            "(() => { $pre const ce = wcComposer(); if (!ce) return 'no-composer'; ce.focus(); ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); return 'enter'; })()"
        }
        // confirmAnyComposer opt-in (Doubao/Gemini): a
        // zero-size composer still proves present/empty.
        // Non-opt-in confirm keeps wcComposer() only.
        val confirmCe = if (spec.confirmAnyComposer) {
            "wcComposer() || wcAnyComposer()"
        } else {
            "wcComposer()"
        }
        // 352 Gemini-only confirm evidence: normalized-empty
        // (ql-blank OR zero-width/nbsp-stripped text empty),
        // prompt-carrying user-query node (strong signal;
        // the question placeholder is substituted by
        // WebSeatScriptSet.confirmFor, absent in driver
        // packages -> userMatch stays false), and generating
        // (stop control at any size, screen-off geometry).
        // Non-Gemini confirm text is unchanged.
        val geminiConfirmJs = if (spec.gemini) {
            "const wcStripZw = s => (s || '').replace(/[\\u200b\\u200c\\u200d\\ufeff\\u00a0]/g, ''); " +
                "const wcEmptyNorm = !!ce && (ce.classList.contains('ql-blank') && wcStripZw(wcText(ce)).trim().length === 0); " +
                "const wcPrompt = wcStripZw(wcNorm(__WC_QUESTION_JSON__)); " +
                "const wcUserNodes = Array.from(document.querySelectorAll('user-query')); " +
                "const wcUserMatch = wcPrompt.length > 0 && wcUserNodes.slice(__WC_BEFORE_USERS__).some(n => wcStripZw(wcNorm(n.textContent || n.innerText || '')).indexOf(wcPrompt.slice(0, 120)) >= 0); " +
                "const wcGeneratingNow = ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAny)); " +
                "const wcGeminiConfirm = {composerEmpty: wcEmptyNorm, qlBlank: !!ce && ce.classList.contains('ql-blank'), composerLenNorm: ce ? wcStripZw(wcText(ce)).trim().length : -1, userMatch: wcUserMatch, generating: wcGeneratingNow, " +
                // 354 B4: probe retired (netProbe=false) must
                // not ReferenceError on wcNet; zero fields keep
                // confirm fail-closed (uncertain, no resend).
                (if (spec.netProbe) "streamGenerate: wcNet.streamGenerate, hook: wcNetDiag().hook, xhr: wcNetDiag().xhr, xhrNative: wcNetDiag().xhrNative, fetchTotal: wcNet.fetchTotal, xhrOpenTotal: wcNet.xhrOpenTotal}; "
                 else "streamGenerate: 0, hook: 0, xhr: 0, xhrNative: 0, fetchTotal: 0, xhrOpenTotal: 0}; ")
        } else {
            "const wcGeminiConfirm = {}; "
        }
        // 355 Doubao-only confirm evidence: normalized
        // emptiness (zero-width/nbsp stripped, placeholder
        // text equal to the placeholder attribute counts
        // as empty; any other draft text stays non-empty,
        // fail-closed) plus any-size generating for
        // diagnostics. Non-opt-in confirm text unchanged.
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
        val confirmEmptyJs = when {
            spec.gemini -> "wcGeminiConfirm.composerEmpty"
            spec.confirmNormalizedEmpty ->
                "wcDoubaoConfirm.composerEmpty"
            spec.riskCircuit ->
                "!!ce && wcText(ce).length === 0 && !wcRiskNow"
            else -> "!!ce && wcText(ce).length === 0"
        }
        val confirm = if (spec.confirmNormalizedEmpty) {
            "(() => { $pre const ce = $confirmCe; $doubaoConfirmJs return JSON.stringify(Object.assign({path: location.pathname, blocks: wcCands().length, users: wcUsers(), rows: wcRows(), composerPresent: !!ce, composerEmpty: $confirmEmptyJs, diag: wcDiag()}, wcDoubaoConfirm)); })()"
        } else {
            "(() => { $pre const ce = $confirmCe; $geminiConfirmJs $riskConfirmJs return JSON.stringify(Object.assign({path: location.pathname, blocks: wcCands().length, users: wcUsers(), rows: wcRows(), composerPresent: !!ce, composerEmpty: $confirmEmptyJs, diag: wcDiag()}, wcGeminiConfirm$riskConfirmObj)); })()"
        }
        val extractNetJs = if (spec.netProbe) {
            "net: wcNetDiag(), sample: wcSample(wcCs), "
        } else {
            ""
        }
        val extract = "(() => { $pre const wcCs = wcCands(); return JSON.stringify({stop: wcStop(), stopStrong: wcStopStrong(), stopBtn: wcStopBtn(), generatingSr: wcGenerating(), $extractNetJs" +
            "${riskExtractField}emptyPolls: ${spec.structureEmptyPolls}, stallPolls: ${spec.stallPolls}, candidates: wcCs, users: wcUsers(), rows: wcRows(), level: wcLevel, anchors: wcAnchors(), diag: wcDiag(), path: location.pathname, href: location.href}); })()"
        val health = "(() => { try { $pre return JSON.stringify({href: location.href, title: document.title, vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, eds: wcComposer() ? 1 : 0, body: (document.body ? document.body.textContent : '').slice(0, 200)}); } catch (e) { return JSON.stringify({err: '' + e}); } })()"
        return WebSeatScriptSet(probe, focus, insert, send, enter, confirm, extract, health)
    }
}
