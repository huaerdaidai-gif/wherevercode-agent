// WhereverCode Agent — Android
//
// GPT（ChatGPT） 独立引擎（Funk 令四腿各自独立、不共享判定）：
// 本文件物理复制一份判定构建代码（Spec / prelude /
// scriptSet），spec 只保留本家分支；改本家判定只改本
// 文件，不影响别家三腿，
// 别家的改动也不会串进本家。与 iOS 同名文件 GptSeatScripts
// 同构（同名对象、同判定）。358返修：Spec 只保留本家字段，他家恒假分支
// 已删，本家判定值不变；生成脚本行为等价，
// 不再声称逐字等价。
// SiteSeatScripts.scriptSet("gpt") 仅作兼容分发入口，
// WebSeatScriptLibrary 直连本对象。
// 359 GPT 腿：健康门 composer 改 DOM 判定（启用且无
// 显式隐藏标记；祖先 computed 异常只降 visComposer
// 诊断、不再误杀健康门，356r 的 send/stop computed
// 排除不变）；可见登录表单/风控仍关门。EXTRACT 候选
// 去 computed 误杀，显式隐藏 assistant 行仍排除。

package wherevercode.agent.core.webseat

/** GPT（ChatGPT） 独立引擎脚本集构建（见文件头）。 */
object GptSeatScripts {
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
        // Screen-off stop control may be zero-size.
        val stopAnySize: Boolean = false,
        // Generating sr/live text is positive evidence
        // while no assistant row exists yet.
        val generatingSr: Boolean = false,
        // Structure-empty extract verdict wait (polls).
        val structureEmptyPolls: Int = 20,
        // No-progress watchdog poll budget.
        val stallPolls: Int = Int.MAX_VALUE,
        // Risk circuit: an Unusual-activity banner
        // latches a 10-minute page-local breaker;
        // insert/send/enter refuse (no blind retry),
        // residual draft cleared, confirm never treats
        // that cleared composer as sent evidence.
        val riskCircuit: Boolean = false,
    )


    private fun spec(): Spec = Spec(
        composer = listOf("#prompt-textarea", "[data-testid=\"prompt-textarea\"]", "div[contenteditable=\"true\"]#prompt-textarea", "form div[contenteditable=\"true\"]"),
        send = listOf("button[data-testid=\"send-button\"]", "#composer-submit-button", "button[aria-label*=\"Send prompt\" i]", "button[aria-label*=\"Send\" i]", "button[aria-label*=\"发送\"]"),
        stop = listOf("button[data-testid=\"stop-button\"]", "button[aria-label*=\"Stop generating\" i]", "button[aria-label*=\"停止生成\"]"),
        replies = "[data-message-author-role=\"assistant\"] .markdown",
        countReliable = true,
        stopAnySize = true,
        generatingSr = true,
        structureEmptyPolls = 150,
        stallPolls = 90,
        riskCircuit = true,
        users = "[data-message-author-role=\"user\"]",
        rows = "[data-message-author-role=\"assistant\"]",
    )

    private fun jsList(values: List<String>): String =
        values.joinToString(",", "[", "]") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" }

    private fun prelude(spec: Spec, netProbe: Boolean): String {
        // Visible-first composer/send pick.
        val wcPickJs =
            "const wcPick = sels => { for (let i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (let j = 0; j < els.length; j++) { if (wcVis(els[j])) return els[j]; } } return null; };"
        val wcSendBtnJs =
            "const wcSendBtn = () => wcPick(${jsList(spec.send)});"
        // 354r: strong-stop grading for this leg.
        val wcStopStrongJs = if (spec.stallPolls != Int.MAX_VALUE) {
            "const wcStopStrong = () => ${jsList(spec.stop)}.some(sel => Array.from(document.querySelectorAll(sel)).some(e => wcStopVis(e) && !e.disabled && e.getAttribute('aria-disabled') !== 'true'));"
        } else {
            "const wcStopStrong = wcStop;"
        }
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
        // 355: risk-circuit helpers for this leg.
        val wcRiskJs = if (spec.riskCircuit) {
            "const wcRiskRe = /(unusual activity|异常活动|活动异常)/i; const wcRiskHidden = node => { var n = node; while (n) { if (n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) return true; if (n.getAttribute && n.getAttribute('aria-hidden') === 'true') return true; if ((n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return true; n = n.parentElement; } return false; }; const wcRiskBanner = () => { try { return Array.from(document.querySelectorAll('[role=\"alert\"], [role=\"alertdialog\"], [role=\"dialog\"], [role=\"status\"], [aria-live=\"assertive\"], [data-testid*=\"toast\" i], [class*=\"toast\" i], [class*=\"banner\" i]')).some(el => { if (!el || wcRiskHidden(el)) return false; if (el.closest && el.closest('[data-message-author-role], [data-testid^=\"conversation-turn\"], form, [contenteditable]')) return false; const t = (el.textContent || el.innerText || '').trim(); return t.length > 0 && t.length <= 500 && wcRiskRe.test(t); }); } catch (e) { return false; } }; const wcRiskLatched = () => { try { const t = window.__wcRiskCircuitAt || 0; return t > 0 && (Date.now() - t) < 600000; } catch (e) { return false; } }; const wcRiskCheck = () => { const b = wcRiskBanner(); if (b) { try { window.__wcRiskCircuitAt = Date.now(); } catch (e) {} } return b || wcRiskLatched(); }; const wcDraftLen = ce => ce ? wcText(ce).replace(/[\\u200b\\u200c\\u200d\\ufeff\\u00a0]/g, '').trim().length : -1; const wcClearDraft = ce => { if (!ce) return false; if (wcDraftLen(ce) === 0) return true; try { ce.focus(); } catch (e) {} if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') { try { const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set; setter.call(ce, ''); } catch (e) { ce.value = ''; } } else { try { const sel = window.getSelection(); const range = document.createRange(); range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); } catch (e) {} try { document.execCommand('delete', false, null); } catch (e) {} if (wcDraftLen(ce) > 0) { try { ce.innerHTML = ''; } catch (e) {} } } try { ce.dispatchEvent(new InputEvent('input', {inputType: 'deleteContentBackward', bubbles: true})); } catch (e) {} try { ce.dispatchEvent(new Event('change', {bubbles: true})); } catch (e) {} return wcDraftLen(ce) === 0; };"
        } else {
            ""
        }
        return """
        const wcVis = e => { if (!e || e.disabled || e.readOnly) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        /* 359: explicit hidden marks only (hidden/inert/
           aria-hidden/inline display/visibility on self or
           ancestor). Computed style and geometry are NOT
           explicit: screen-off ancestor computed anomalies
           must not false-kill the health gate or an
           assistant row that exists in the DOM; wcVis keeps
           the computed judgement for visComposer/send/stop. */
        const wcExplicitHidden = e => { var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse'))) return true; n = n.parentElement; } return false; };
        /* Screen-off fallback: pick a composer that is enabled and has no
           explicit hidden mark even when computed style is anomalous; the
           health gate still uses the same explicit-hidden rule. */
        const wcCssDisplayNone = e => { var n = e; while (n) { if (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && cs.display === 'none'; } catch (err) { return false; } })()) return true; n = n.parentElement; } return false; }; const wcComposerExplicit = () => { const sels = ${jsList(spec.composer)}; for (var i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { const el = els[j]; if (el && !el.disabled && !el.readOnly && el.getAttribute('aria-disabled') !== 'true' && !wcExplicitHidden(el) && !wcCssDisplayNone(el)) return el; } } return null; };
        $wcPickJs
        const wcComposer = () => wcPick(${jsList(spec.composer)}) || wcComposerExplicit();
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
              var s2 = skip || tag === 'button' || tag === 'model-thoughts' || tag === 'script' || tag === 'style' || (c.getAttribute && (c.getAttribute('role') === 'button' || c.getAttribute('role') === 'toolbar' || c.getAttribute('aria-hidden') === 'true')) || (c.hasAttribute && (c.hasAttribute('hidden') || c.hasAttribute('inert'))) || cls.indexOf('sr-only') >= 0 || cls.indexOf('visually-hidden') >= 0 || cls.indexOf('thinking') >= 0 || cls.indexOf('thought') >= 0 || cls.indexOf('tool-use') >= 0 || cls.indexOf('tool_use') >= 0 || dt.indexOf('thinking') >= 0 || dt.indexOf('thought') >= 0 || dt.indexOf('tool') >= 0 || (c.style && (c.style.display === 'none' || c.style.visibility === 'hidden' || c.style.visibility === 'collapse'));
              walk(c, s2);
            }
          };
          walk(row, false);
          return parts.join('\n').trim();
        };
        const wcRowText = row => {
          const md = wcRowTextSel ? row.querySelector(wcRowTextSel) : null;
          const mt = md && !wcExplicitHidden(md) ? (md.textContent || md.innerText || '').trim() : '';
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
            if (turn.querySelector(wcAsstMark)) return 'assistant'; const sr = turn.querySelector('.sr-only, .visually-hidden'); if (sr && /(ChatGPT|assistant|\bAI\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i.test(sr.textContent || '')) return 'assistant';
          }
        } catch (e) {} return ''; };
        const wcSrAsst = /(ChatGPT|assistant|\bAI\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i; const wcSrUser = /^\s*(You|你|您|あなた|Du|Vous|Tú|Tu)[^\n]{0,12}(said|说|says|sagte|dit|dijiste|disse|言|말)/i; const wcSrAnchors = () => Array.from(document.querySelectorAll('.sr-only, .visually-hidden')).map(el => { const t = (el.textContent || '').trim(); if (!t || t.length > 60) return null; const r = wcSrAsst.test(t) ? 'assistant' : wcSrUser.test(t) ? 'user' : ''; return r ? {el: el, role: r, text: ''} : null; }).filter(Boolean); const wcSrSegments = () => { const anchors = wcSrAnchors(); if (!anchors.length) return []; const mainEl = document.querySelector('main'); const root = (mainEl && anchors.every(x => mainEl.contains(x.el))) ? mainEl : document.body; const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT); let cur = null, n; while (n = w.nextNode()) { let p = n.parentElement; if (!p) continue; let a = anchors.find(x => x.el === p || x.el.contains(p)); if (a) { cur = a; continue; } if (!cur) continue; if (p.closest('form, nav, aside, header, footer, button, [role="button"], [role="toolbar"], [contenteditable], textarea, script, style, [hidden], [aria-hidden="true"], .sr-only, .visually-hidden')) continue; if (p.style && (p.style.display === 'none' || p.style.visibility === 'hidden' || p.style.visibility === 'collapse')) continue; let t = (n.nodeValue || '').trim(); if (/^(ChatGPT|AI).*(犯错|出错|make mistakes|can make mistakes)/i.test(t)) continue; if (t) cur.text += (cur.text ? '\n' : '') + t; } return anchors; }; let wcLevel = 'none'; const wcAnchors = () => { const q = sel => { try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const segs = wcSrSegments(); return {turns: q('[data-testid^="conversation-turn"]'), dataTurn: q('[data-turn]'), mainMd: q('main .markdown'), srOnly: q('.sr-only, .visually-hidden'), srAsst: segs.filter(x => x.role === 'assistant').length, srUser: segs.filter(x => x.role === 'user').length, segLens: segs.map(x => x.text.length)}; }; const wcCands = () => { wcLevel = 'none'; const out = []; const seen = new Set();
          const push = t => { t = (t || '').trim(); if (t && !seen.has(t)) { seen.add(t); out.push(t); } };
          const grab = (sel, needAsst) => { try { document.querySelectorAll(sel).forEach(el => { if (wcExplicitHidden(el)) return; const r = wcRole(el); if (r === 'user') return; if (needAsst && r !== 'assistant') return; push(wcRowText(el)); }); } catch (e) {} };
          if (wcRowsSel) { grab(wcRowsSel, true); if (out.length) { wcLevel = 'rows'; return out; } }
          grab(wcRepliesSel, !!wcRowsSel);
          if (out.length) { wcLevel = 'replies'; return out; }
          /* turn/main/sr levels stay reachable for no-rows providers, each still needs positive assistant evidence, zero candidates stays none. */
          const turnSels = ['[data-turn="assistant"]', '[data-testid^="conversation-turn"]'];
          for (let ti = 0; ti < turnSels.length; ti++) { const sel = turnSels[ti];
            try { document.querySelectorAll(sel).forEach(turn => {
              if (wcExplicitHidden(turn)) return;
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
        const wcStopAnySize = ${spec.stopAnySize};
        const wcGeneratingSr = ${spec.generatingSr};
        /* Zero-size stop still counts when enabled
           and not display/visibility hidden; disabled, hidden
           and aria-hidden controls never count. */
        const wcStopAny = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true' || e.hasAttribute('hidden') || e.getAttribute('aria-hidden') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; };
        /* Generating evidence: sr/live/status text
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
        val spec = spec()
        // netProbe is this leg's diagnostic toggle,
        // not a Spec field: default ON for this
        // leg, overridable via netProbeOverride
        // (354 B4 probe-retirement shape).
        val netProbe = netProbeOverride ?: true
        val pre = prelude(spec, netProbe)
        // 355 risk-circuit snippets for this leg.
        // 355 risk-circuit snippets for this leg.
        val riskNowJs = if (spec.riskCircuit) {
            "const wcRiskNow = wcRiskCheck();"
        } else {
            "const wcRiskNow = false;"
        }
        val riskInsertJs = if (spec.riskCircuit) "if (wcRiskCheck()) { const cleared = wcClearDraft(ce); return JSON.stringify({ok: false, err: 'risk-circuit', risk: true, exact: false, editorOk: false, sendReady: false, typed: 0, composer_len: wcText(ce).length, send_disabled: true, draft_cleared: cleared, diag: wcDiag()}); } if (!exact() && wcDraftLen(ce) > 0 && !wcClearDraft(ce)) { return JSON.stringify({ok: false, err: 'draft-clear-failed', risk: false, exact: false, editorOk: false, sendReady: false, typed: 0, composer_len: wcText(ce).length, send_disabled: true, draft_cleared: false, diag: wcDiag()}); }" else ""
        val riskInsertField = if (spec.riskCircuit) "risk: false, " else ""
        val riskConfirmJs = if (spec.riskCircuit) "const wcRiskNow = wcRiskCheck();" else ""
        val riskConfirmObj = if (spec.riskCircuit) ", {risk: wcRiskNow}" else ""
        val riskExtractField = if (spec.riskCircuit) "risk: wcRiskCheck(), " else ""
        // 359 health gate: composer is DOM evidence
        // (enabled, no explicit hidden mark), matching
        // WebSeatHealthPolicy (visibleComposer is a
        // diagnostic, never the gate). A visible login
        // form or the risk circuit still closes the
        // gate; anyComposer/composerEnabled/loginForm
        // are emitted so HEALTH distinguishes DOM-absent
        // from computed-rejected from strong-negative.
        val probe = "(() => { $pre const ce = wcAnyComposer(); const wcCeAll = []; const wcCeSeen = new Set(); ${jsList(spec.composer)}.forEach(sel => { try { document.querySelectorAll(sel).forEach(el => { if (!wcCeSeen.has(el)) { wcCeSeen.add(el); wcCeAll.push(el); } }); } catch (e) {} }); const wcCeDom = wcCeAll.filter(el => !el.disabled && !el.readOnly && el.getAttribute('aria-disabled') !== 'true' && !wcExplicitHidden(el) && !wcCssDisplayNone(el)); const wcGptRej = {gptCeTotal: wcCeAll.length, gptCeDom: wcCeDom.length, gptRejDisabled: wcCeAll.filter(el => !!el.disabled).length, gptRejReadOnly: wcCeAll.filter(el => !!el.readOnly).length, gptRejAriaDisabled: wcCeAll.filter(el => el.getAttribute('aria-disabled') === 'true').length, gptRejExplicitHidden: wcCeAll.filter(el => wcExplicitHidden(el)).length, gptRejCssHidden: wcCeAll.filter(el => wcCssDisplayNone(el)).length}; const wcLoginForm = Array.from(document.querySelectorAll('input[type=\"password\"]')).some(wcVis) || Array.from(document.querySelectorAll('input[type=\"email\"]')).some(e => wcVis(e) && !!e.closest('form') && /log in|sign in|continue with|登录/i.test(((e.closest('form').innerText || e.closest('form').textContent || '') + ' ' + (e.closest('form').action || '')))); $riskNowJs const sendPresent = ${jsList(spec.send)}.some(sel => !!document.querySelector(sel)); return JSON.stringify({href: location.href, path: location.pathname, composer: wcCeDom.length > 0 && !wcLoginForm && !wcRiskNow, anyComposer: wcCeAll.length > 0, visComposer: wcCeAll.some(wcVis), composerEnabled: wcCeDom.length > 0, loginForm: wcLoginForm, sendPresent: sendPresent, msgs: wcCands().length, msgsKnown: ${spec.countReliable}, tok: window.__wcNavTok || '', risk: wcRiskNow, gptCeTotal: wcGptRej.gptCeTotal, gptCeDom: wcGptRej.gptCeDom, gptRejDisabled: wcGptRej.gptRejDisabled, gptRejReadOnly: wcGptRej.gptRejReadOnly, gptRejAriaDisabled: wcGptRej.gptRejAriaDisabled, gptRejExplicitHidden: wcGptRej.gptRejExplicitHidden, gptRejCssHidden: wcGptRej.gptRejCssHidden, iw: window.innerWidth, ih: window.innerHeight}); })()"
        val focus = "(() => { $pre const ce = wcComposer(); if (!ce) return JSON.stringify({ok: false, err: 'no-composer'}); ce.focus(); return JSON.stringify({ok: document.activeElement === ce || ce.contains(document.activeElement)}); })()"
        val editorStateJs =
            "const editorOk = true; const quillReachable = false; const quillLen = -1;"
        val insert = """(() => { $pre const ce = wcComposer();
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
            $riskInsertJs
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
            $editorStateJs
            const btn = wcSendBtn();
            const sendReady = !!btn && !btn.disabled && btn.getAttribute('aria-disabled') !== 'true';
            const ok = exact() && editorOk;
            return JSON.stringify({ok: ok, exact: exact(), editorOk: editorOk, sendReady: sendReady, typed: q.length, composer_len: wcText(ce).length, send_disabled: !sendReady, quill_reachable: quillReachable, quill_len: quillLen, actual: wcText(ce).length, ${riskInsertField}diag: wcDiag()});
          })()""".replace("\n", " ")
        // Send: risk banner/latch -> clear draft,
        // no click, explicit refusal.
        val send =
            // 355 GPT: risk banner/latch -> clear draft, no
            // click, explicit refusal (engine retries then
            // re-refuse; never a blind send).
            "(() => { $pre if (wcRiskCheck()) { const wcRiskCe = wcComposer() || wcAnyComposer(); if (wcRiskCe) wcClearDraft(wcRiskCe); return 'risk-circuit'; } const b = wcSendBtn(); if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); return 'clicked'; } return 'no-send-btn'; })()"
        // Enter fallback is also circuit-broken.
        val enter =
            // 355 GPT: Enter fallback is also circuit-broken.
            "(() => { $pre if (wcRiskCheck()) { const wcRiskCe = wcComposer() || wcAnyComposer(); if (wcRiskCe) wcClearDraft(wcRiskCe); return 'risk-circuit'; } const ce = wcComposer(); if (!ce) return 'no-composer'; ce.focus(); ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); return 'enter'; })()"
        val confirmCe = "wcComposer()"
        val confirmEmptyJs =
            "!!ce && wcText(ce).length === 0 && !wcRiskNow"
        val confirm =
            "(() => { $pre const ce = $confirmCe; $riskConfirmJs return JSON.stringify(Object.assign({path: location.pathname, blocks: wcCands().length, users: wcUsers(), rows: wcRows(), composerPresent: !!ce, composerEmpty: $confirmEmptyJs, diag: wcDiag()}$riskConfirmObj)); })()"
        val extractNetJs = if (netProbe) {
            "net: wcNetDiag(), sample: wcSample(wcCs), "
        } else {
            ""
        }
        val extract = "(() => { $pre const wcCs = wcCands(); return JSON.stringify({stop: wcStop(), stopStrong: wcStopStrong(), stopBtn: wcStopBtn(), generatingSr: wcGenerating(), $extractNetJs" +
            "${riskExtractField}emptyPolls: ${spec.structureEmptyPolls}, stallPolls: ${spec.stallPolls}, candidates: wcCs, users: wcUsers(), rows: wcRows(), level: wcLevel, anchors: wcAnchors(), diag: wcDiag(), path: location.pathname, href: location.href}); })()"
        val health = "(() => { try { $pre return JSON.stringify({href: location.href, title: document.title, vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, eds: document.querySelectorAll(${jsList(spec.composer)}.join(',')).length, body: (document.body ? document.body.textContent : '').slice(0, 200)}); } catch (e) { return JSON.stringify({err: '' + e}); } })()"
        return WebSeatScriptSet(probe, focus, insert, send, enter, confirm, extract, health)
    }
}
