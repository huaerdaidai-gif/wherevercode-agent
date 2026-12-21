// WhereverCode Agent — iOS
//
// Claude 独立引擎（Funk 令四腿各自独立、不共享判定）：
// 上方 DM 行流常量与判定整体从 WebSeat.swift 搬来；
// 下方频道流 scriptSet 物理复制一份判定构建代码
// （Spec / jsList / scriptSet），spec 只保留 claude
// 分支。改 Claude 判定只改本文件，不影响别家三腿，
// 别家的改动也不会串进本家。与 Android 同名对象
// ClaudeSeatScripts（WebSeat.kt 内）同构（同名对象、
// 同判定）。拆分时与原定义及原 SiteSeatScripts 的
// claude 分支逐字等价，不改判定逻辑、选择器与字段。
// SiteSeatScripts.scriptSet(providerId: "claude")
// 仅作兼容分发入口转到下方频道流；WebSeatScriptLibrary
// 的 claude-web 路由仍组装上方 DM 行流常量，不变。

import Foundation

/// The claude.ai page contract, ported from the Mac claude-chat
/// bridge's verified driver (ask_webclaude.js, v2.2): composer is
/// `div[contenteditable="true"]`, message rows carry
/// `data-testid="assistant-message"`, reply text lives in the
/// `.standard-markdown` block of the NEW assistant row.
public enum ClaudeSeatScripts {
    /// Shared composer picker (346 screen-off, mirror of
    /// Android wcClaudePick): drop aria-disabled/inert/
    /// aria-hidden/display-none/visibility-hidden editors,
    /// then score geometry (offset or rect) 4 + ProseMirror 2
    /// + prompt/claude aria-label 1. A zero-size but usable
    /// editor still wins over none (screen-off degraded).
    // 357: rejection counts per reason (each editor
    // counted under every reason that rejects it);
    // usable semantics unchanged. Mirror Android.
    private static let pickJS = """
        const wcClaudePick = () => { const eds = Array.from(document.querySelectorAll('div[contenteditable="true"]')); \
        const rej = {ariaDisabled: 0, inert: 0, ariaHidden: 0, hidden: 0, inlineDisplay: 0, inlineVisibility: 0, computedDisplay: 0, computedVisibility: 0}; \
        const usable = eds.filter(e => { var bad = false; \
        if (e.getAttribute('aria-disabled') === 'true') { rej.ariaDisabled++; bad = true; } \
        var n = e; while (n) { if (n.hasAttribute && n.hasAttribute('inert')) { rej.inert++; bad = true; break; } n = n.parentElement; } \
        n = e; while (n) { if (n.getAttribute && n.getAttribute('aria-hidden') === 'true') { rej.ariaHidden++; bad = true; break; } n = n.parentElement; } \
        n = e; while (n) { if (n.hasAttribute && n.hasAttribute('hidden')) { rej.hidden++; bad = true; break; } n = n.parentElement; } \
        n = e; while (n) { if (n.style && n.style.display === 'none') { rej.inlineDisplay++; bad = true; break; } n = n.parentElement; } \
        n = e; while (n) { if (n.style && (n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) { rej.inlineVisibility++; bad = true; break; } n = n.parentElement; } \
        n = e; while (n) { var cs1 = null; try { cs1 = window.getComputedStyle ? window.getComputedStyle(n) : null; } catch (err) {} if (cs1 && cs1.display === 'none') { rej.computedDisplay++; bad = true; break; } n = n.parentElement; } \
        n = e; while (n) { var cs2 = null; try { cs2 = window.getComputedStyle ? window.getComputedStyle(n) : null; } catch (err) {} if (cs2 && (cs2.visibility === 'hidden' || cs2.visibility === 'collapse')) { rej.computedVisibility++; bad = true; break; } n = n.parentElement; } \
        return !bad; }); \
        const score = e => (e.classList && e.classList.contains('ProseMirror') ? 2 : 0) \
        + (/prompt|claude/i.test(e.getAttribute('aria-label') || '') ? 1 : 0); \
        let best = null, bestScore = -1; usable.forEach(e => { const sc = score(e); if (sc > bestScore) { best = e; bestScore = sc; } }); \
        return {ce: best, vis: usable.length, total: eds.length, usable: usable.length, rej: rej}; };
        """

    /// Page probe — same contract as Android: identity (href/path),
    /// composer presence + visibility, message count, the navigation
    /// stamp, and the page viewport size (a 0 viewport means the
    /// hosting view has no real size; see WebSeatHostView).
    public static let probe = """
        (() => { \(pickJS) const p = wcClaudePick(); const ce = p.ce; const vis = p.vis; \
        const msgs = document.querySelectorAll('[data-testid="assistant-message"], [data-testid="user-message"]').length; \
        const sendPresent = Array.from(document.querySelectorAll('button')).some(x => /发送消息|send message/i.test(x.getAttribute('aria-label') || '')); \
        const wcShown = e => { if (!e) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; }; \
        const loginForm = Array.from(document.querySelectorAll('input[type="password"]')).some(wcShown) || Array.from(document.querySelectorAll('input[type="email"]')).some(e => wcShown(e) && !!e.closest('form') && /log in|sign in|continue with/i.test((e.closest('form').innerText || '') + ' ' + (e.closest('form').action || ''))); \
        const challenge = Array.from(document.querySelectorAll('iframe[src*="challenges.cloudflare.com" i], iframe[src*="turnstile" i], iframe[src*="hcaptcha.com" i], iframe[src*="recaptcha" i]')).some(wcShown); \
        const limitRe = /hit your (usage )?limit|limit will reset|reached your [^.]{0,40}limit|out of (free )?messages|用量上限|额度已用完|已达[^。]{0,20}上限|使用上限/i; \
        const limitPage = /[/](settings[/]usage|upgrade)([/]|$)/.test(location.pathname || '') || Array.from(document.querySelectorAll('[role="alert"],[role="dialog"],[aria-live]')).some(e => wcShown(e) && limitRe.test(e.textContent || e.innerText || '')); \
        const composerEnabled = !!ce && ce.getAttribute('aria-disabled') !== 'true'; \
        return JSON.stringify({href: location.href, path: location.pathname, composer: !!ce, anyComposer: p.total > 0, visComposer: vis > 0, composerEnabled: composerEnabled, loginForm: loginForm, challenge: challenge, limitPage: limitPage, readyState: document.readyState || '', sendPresent: sendPresent, msgs: msgs, msgsKnown: true, tok: window.__wcNavTok || '', iw: window.innerWidth, ih: window.innerHeight, edsCount: p.total, usableCount: p.usable, rejAriaDisabled: p.rej.ariaDisabled, rejInert: p.rej.inert, rejAriaHidden: p.rej.ariaHidden, rejHidden: p.rej.hidden, rejInlineDisplay: p.rej.inlineDisplay, rejInlineVisibility: p.rej.inlineVisibility, rejComputedDisplay: p.rej.computedDisplay, rejComputedVisibility: p.rej.computedVisibility}); })()
        """

    public static let assistantCount = """
        document.querySelectorAll('[data-testid="assistant-message"]').length
        """

    public static let userCount = """
        document.querySelectorAll('[data-testid="user-message"]').length
        """

    /// Navigation stamp: evaluated on the OLD document before a
    /// load; the new document does not carry it, so the probe can
    /// tell "still looking at the old page" apart from "arrived".
    public static func navToken(stamp: String) -> String {
        WebSeatNavToken.script(stamp: stamp)
    }

    /// Capability probe: the composer must actually take focus,
    /// otherwise typing later is guaranteed to fail — judge it
    /// here, during verification, not after "sending".
    public static let focusProbe = """
        (() => { \(pickJS) const p = wcClaudePick(); const ce = p.ce; \
        if (!ce) return JSON.stringify({ok: false, err: 'no-usable-ce', vis: p.vis, total: p.total, usable: p.usable, hasFocus: document.hasFocus()}); \
        ce.focus(); \
        const stuck = document.activeElement === ce || ce.contains(document.activeElement); \
        return JSON.stringify({ok: stuck || !document.hasFocus(), stuck: stuck, hasFocus: document.hasFocus(), vis: p.vis, total: p.total, usable: p.usable}); })()
        """

    /// Send confirmation: path moved / user rows grew / composer
    /// cleared — any one of the three means the question left.
    public static let confirm = """
        (() => { const ce = document.querySelector('div[contenteditable="true"]'); \
        const txt = ce ? (ce.textContent || ce.innerText || '').trim() : ''; \
        const users = document.querySelectorAll('[data-testid="user-message"]').length; \
        return JSON.stringify({path: location.pathname, users: users, composerEmpty: txt.length === 0}); })()
        """

    /// Failure health dump: where the page is, its viewport, how
    /// many editors it has, and the start of its visible text.
    public static let health = """
        (() => { try { return JSON.stringify({href: location.href, title: document.title, \
        vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, \
        eds: document.querySelectorAll('div[contenteditable="true"]').length, \
        body: (document.body ? document.body.textContent : '').slice(0, 200)}); } \
        catch (e) { return JSON.stringify({err: '' + e}); } })()
        """

    /// Type the question: pick the VISIBLE composer (the page can
    /// hold several contenteditables), focus it and put the
    /// selection at the end — without a selection insertText
    /// returns false (the old iOS/Android code only focused, the
    /// top fast-failure suspect). Fall back to a paste event
    /// (ProseMirror handles it), then read the text back and
    /// report honestly instead of pretending it landed.
    /// The insert script as data: the question goes where
    /// __WC_QUESTION_JSON__ sits (a JSON string literal). This is
    /// the shape driver script packages override.
    public static let insertTemplate = """
        (() => { \(pickJS) const ce = wcClaudePick().ce; \
        if (!ce) return JSON.stringify({ok: false, err: 'no-ce'}); \
        ce.focus(); \
        const sel = window.getSelection(); const range = document.createRange(); \
        range.selectNodeContents(ce); range.collapse(false); \
        sel.removeAllRanges(); sel.addRange(range); \
        let ok = false; try { ok = document.execCommand('insertText', false, __WC_QUESTION_JSON__); } catch (e) { ok = false; } \
        let got = (ce.textContent || ce.innerText || ''); \
        if (!ok || got.trim().length === 0) { \
        try { const dt = new DataTransfer(); dt.setData('text/plain', __WC_QUESTION_JSON__); \
        ce.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})); } catch (e) {} \
        got = (ce.textContent || ce.innerText || ''); } \
        const sendBtn = Array.from(document.querySelectorAll('button')).find(x => /发送消息|send message/i.test(x.getAttribute('aria-label') || '')); return JSON.stringify({ok: got.trim().length > 0, typed: got.length, composer_len: got.trim().length, send_disabled: !sendBtn || !!sendBtn.disabled}); })()
        """

    public static func insert(question: String) -> String {
        insertTemplate.replacingOccurrences(
            of: "__WC_QUESTION_JSON__", with: jsonStringLiteral(question))
    }

    public static let send = """
        (() => { const b = Array.from(document.querySelectorAll('button'))\
        .find(x => /发送消息|send message/i.test(x.getAttribute('aria-label') || '')); \
        if (b && !b.disabled) { b.click(); return 'clicked'; } return 'no-send-btn'; })()
        """

    public static let sendByEnter = """
        (() => { const ce = document.querySelector('div[contenteditable="true"]'); \
        if (!ce) return 'no-ce'; ce.focus(); \
        ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); \
        return 'enter'; })()
        """

    /// Read the LAST assistant row: returns the row count and the
    /// last row's body text. Locating the reply by index breaks
    /// while a fresh-conversation navigation is still settling
    /// (row counts flicker); the engine instead compares the last
    /// row's text against a pre-send snapshot.
    public static let extractLast = """
        (() => { const stop = Array.from(document.querySelectorAll('button'))\
        .some(x => /stop|停止/i.test(x.getAttribute('aria-label') || '')); \
        const asst = document.querySelectorAll('[data-testid="assistant-message"]'); \
        const users = document.querySelectorAll('[data-testid="user-message"]').length; \
        const mdCount = document.querySelectorAll('[data-testid="assistant-message"] [class*="standard-markdown"], [data-testid="assistant-message"] .prose').length; \
        let last = ''; let level = 'none'; \
        if (asst.length > 0) { const row = asst[asst.length - 1]; \
        const md = row.querySelector('[class*="standard-markdown"]') || row.querySelector('.prose'); \
        last = ((md ? (md.textContent || md.innerText || '') : '') || '').trim(); if (last) level = 'markdown'; \
        if (!last) { const parts = []; const walk = (node, skip) => { var kids = node.childNodes || []; for (var i = 0; i < kids.length; i++) { var c = kids[i]; if (c.nodeType === 3) { var t = (c.nodeValue || '').trim(); if (!skip && t) parts.push(t); continue; } if (c.nodeType !== 1) continue; var tag = (c.tagName || '').toLowerCase(); var cls = (typeof c.className === 'string') ? c.className : ''; var dt = c.getAttribute ? (c.getAttribute('data-testid') || '') : ''; var s2 = skip || tag === 'button' || tag === 'model-thoughts' || tag === 'script' || tag === 'style' || (c.getAttribute && (c.getAttribute('role') === 'button' || c.getAttribute('role') === 'toolbar' || c.getAttribute('aria-hidden') === 'true')) || (c.hasAttribute && c.hasAttribute('hidden')) || cls.indexOf('sr-only') >= 0 || cls.indexOf('visually-hidden') >= 0 || cls.indexOf('thinking') >= 0 || cls.indexOf('thought') >= 0 || cls.indexOf('tool-use') >= 0 || cls.indexOf('tool_use') >= 0 || dt.indexOf('thinking') >= 0 || dt.indexOf('thought') >= 0 || dt.indexOf('tool') >= 0 || (c.style && (c.style.display === 'none' || c.style.visibility === 'hidden' || c.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(c); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })()); walk(c, s2); } }; walk(row, false); \
        last = parts.join('\\n').trim(); if (last) level = 'row-visible'; } } \
        return JSON.stringify({stop: stop, count: asst.length, users: users, text: last, level: level, diag: {rows: asst.length, users: users, rowText: mdCount}, href: location.href}); })()
        """

    /// Logged-in heuristic on the /new page: a composer is present
    /// and we were not bounced to a login URL.
    public static func probeLooksLoggedIn(href: String, composer: Bool) -> Bool {
        composer && !href.contains("/login") && !href.contains("auth")
    }

    private static func jsonStringLiteral(_ value: String) -> String {
        let data = try! JSONSerialization.data(withJSONObject: [value], options: [])
        let text = String(data: data, encoding: .utf8) ?? "[\"\"]"
        return String(text.dropFirst().dropLast())
    }

    /// Claude 独立引擎的频道流脚本集（见文件头）：物理
    /// 复制的判定构建代码，spec 只保留 claude 分支；
    /// 与上方 DM 行流常量并存、互不等价，频道流的
    /// candidates/level/sr 判定以本集为准（mirror
    /// Android ClaudeSeatScripts.scriptSet）。
    private struct Spec {
        let composer: [String]
        let send: [String]
        let stop: [String]
        let replies: String
        /// User/assistant row selectors for the confirm/extract
        /// row counts; empty when the site has no stable row
        /// marker (confirm/extract then report 0 and the native
        /// side falls back to block counts).
        var users: String = ""
        var rows: String = ""
        /// Row body selector for wcRowText; provider-scoped so
        /// Claude-only blocks never leak into other seats.
        var rowText: String = ".markdown, .prose"
        /// Strict body extraction (Claude): only the configured
        /// rowText containers count; missing/empty returns empty
        /// instead of TreeWalker-sweeping the whole row, so
        /// Thinking/tool text never becomes a candidate.
        var strictRowText: Bool = false
        var countReliable: Bool = false
        let gemini: Bool
        // GPT-only opt-ins (344, mirror of Android): defaults
        // keep every other seat's stop/structure behaviour.
        var stopAnySize: Bool = false
        var generatingSr: Bool = false
        var structureEmptyPolls: Int = 20
        // Doubao/Gemini screen-off opt-ins (346, mirror of
        // Android): send button / confirm composer may be
        // zero-size while the screen is off.
        var sendAnySize: Bool = false
        var confirmAnyComposer: Bool = false
        // Provider-owned send picker override (355r,
        // mirror Android): a Spec may carry its own
        // wcSendBtn JS (selector list via
        // __WC_SEND_SELS__); nil keeps the shared pick
        // unchanged. Provider logic lives in its own Spec
        // entry, not in the shared script constructor.
        var sendBtnJs: String? = nil
        // 355 Doubao-only (mirror Android): ProseMirror
        // empty editor may carry placeholder / zero-width
        // text; confirm emptiness is normalized first.
        var confirmNormalizedEmpty: Bool = false
        var rowVisibleFallback: Bool = false
        // 354r opt-ins (mirror Android): net probe and
        // watchdog default OFF; GPT probe+watchdog,
        // Gemini probe only.
        var netProbe: Bool = false
        var stallPolls: Int = Int.max
        // 355 GPT-only risk circuit (mirror Android):
        // Unusual-activity banner latches a 10-minute
        // page-local breaker; insert/send/enter refuse
        // (no blind retry), residual draft cleared before
        // typing and on trip, confirm never treats that
        // cleared composer as sent evidence. Default OFF.
        var riskCircuit: Bool = false
    }

        // Claude channel spec (332, mirror of Android): same
        // frozen extract contract as GPT (rows|replies|turn|
        // main|sr|none + anchors counts). The dedicated Claude
        // row flow (ClaudeSeatScripts, DM verified) is unchanged;
        // this spec only gives the site flow Claude selectors +
        // sr segmentation instead of the generic heuristic.
    private static func spec() -> Spec {
            return Spec(
                composer: ["div[contenteditable=\"true\"]"],
                send: ["button[aria-label*=\"发送消息\"]", "button[aria-label*=\"Send message\" i]"],
                stop: ["button[aria-label*=\"Stop\" i]", "button[aria-label*=\"停止\"]"],
                replies: "[data-testid=\"assistant-message\"] [class*=\"standard-markdown\"], [data-testid=\"assistant-message\"] .prose",
                users: "[data-testid=\"user-message\"]",
                rows: "[data-testid=\"assistant-message\"]",
                rowText: "[class*=\"standard-markdown\"], .markdown, .prose",
                strictRowText: true,
                countReliable: true,
                gemini: false,
                rowVisibleFallback: true)
    }

    private static func jsList(_ values: [String]) -> String {
        "[" + values.map {
            "\"" + $0.replacingOccurrences(of: "\\", with: "\\\\")
                .replacingOccurrences(of: "\"", with: "\\\"") + "\""
        }.joined(separator: ",") + "]"
    }

    public static func scriptSet(
        // 354 B4 test hook: probe-retirement shape.
        netProbeOverride: Bool? = nil
    ) -> WebSeatScriptSet {
        var spec = spec()
        if let netProbeOverride {
            spec.netProbe = netProbeOverride
        }
        // 355r: provider-owned picker override from the
        // Spec entry wins; otherwise the shared pick below
        // is unchanged for every seat.
        let sendBtnLine = spec.sendBtnJs?
            .replacingOccurrences(
                of: "__WC_SEND_SELS__",
                with: jsList(spec.send))
            ?? (spec.sendAnySize
            ? "const wcSendBtn = () => { const v = wcPick(\(jsList(spec.send))); if (v) return v; const sels = \(jsList(spec.send)); for (var i = 0; i < sels.length; i++) { var els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { var el = els[j]; if (!el.disabled && !el.readOnly && el.getAttribute('aria-disabled') !== 'true' && wcVis(el)) return el; } } return null; };"
            : "const wcSendBtn = () => wcPick(\(jsList(spec.send)));")
        // 354r mirror Android: strong-stop grading GPT-only,
        // net probe GPT/Gemini only; other seats keep
        // pre-354 behaviour (behaviour-equivalent, not
        // byte-identical). Probe removal/downgrade plan:
        // diagnostic only -- once device logs settle
        // GPT/Gemini, flip Spec netProbe off per provider;
        // or downgrade to fetch counting without resident
        // rAF/interval. Probe on/off A/B on device first.
        let stopStrongLine = spec.stallPolls != Int.max
            ? "const wcStopStrong = () => \(jsList(spec.stop)).some(sel => Array.from(document.querySelectorAll(sel)).some(e => wcShown(e) && !e.disabled && e.getAttribute('aria-disabled') !== 'true'));"
            : "const wcStopStrong = wcStop;"
        let netLine = spec.netProbe
            ? "const wcNet = (() => { if (window.__wcNet) return window.__wcNet; const n = {convStarted: 0, convHeaders: 0, convBytes: 0, convPrepareStarted: 0, convPrepareHeaders: 0, convPrepareBytes: 0, streamGenerate: 0, fetchTotal: 0, xhrOpenTotal: 0}; window.__wcNet = n; try { const of = window.fetch; if (of && !of.__wcWrapped) { const wf = function(input, init) { n.fetchTotal++; let u = ''; let m = 'GET'; try { u = typeof input === 'string' ? input : (input && input.url) || ''; m = ((init && init.method) || (input && input.method) || 'GET').toUpperCase(); } catch (e) {} const isPrepare = m === 'POST' && /\\/backend-api\\/conversation\\/prepare(\\?|$)/.test(u); const isConv = m === 'POST' && /\\/backend-api\\/conversation(\\?|$)/.test(u); const isStream = u.indexOf('StreamGenerate') >= 0; if (isConv) n.convStarted++; if (isPrepare) n.convPrepareStarted++; if (isStream) n.streamGenerate++; return of.apply(this, arguments); }; wf.__wcWrapped = true; window.fetch = wf; } } catch (e) {} try { const xo = XMLHttpRequest.prototype.open; if (xo && !xo.__wcWrapped) { const wo = function() { n.xhrOpenTotal++; return xo.apply(this, arguments); }; wo.__wcWrapped = true; XMLHttpRequest.prototype.open = wo; } } catch (e) {} return n; })(); "
                + "const wcNetDiag = () => ({convStarted: wcNet.convStarted, convHeaders: wcNet.convHeaders, convBytes: wcNet.convBytes, convPrepareStarted: wcNet.convPrepareStarted, convPrepareHeaders: wcNet.convPrepareHeaders, convPrepareBytes: wcNet.convPrepareBytes, streamGenerate: wcNet.streamGenerate, fetchTotal: wcNet.fetchTotal, xhrOpenTotal: wcNet.xhrOpenTotal, vis: document.visibilityState, hook: window.fetch && window.fetch.__wcWrapped ? 1 : 0, xhr: window.XMLHttpRequest && XMLHttpRequest.prototype.open && XMLHttpRequest.prototype.open.__wcWrapped ? 1 : 0, xhrNative: window.XMLHttpRequest && XMLHttpRequest.prototype.open && /\\[native code\\]/.test(String(XMLHttpRequest.prototype.open)) ? 1 : 0}); "
                + "const wcSample = cs => { const q = sel => { try { return sel ? document.querySelectorAll(sel).length : 0; } catch (e) { return -1; } }; const stops = []; \(jsList(spec.stop)).forEach(sel => { try { document.querySelectorAll(sel).forEach(e => stops.push(e)); } catch (e) {} }); const a = wcAnchors(); return {primaryRows: q(wcRowsSel), fallbackRows: a.srAsst, turns: a.turns, markdown: a.mainMd, srAssistant: a.srAsst, generatingSr: wcGenerating() ? 1 : 0, stopCount: stops.length, stopDisabled: stops.filter(e => e.disabled || e.getAttribute('aria-disabled') === 'true').length, lastAssistantTextLength: cs && cs.length ? cs[cs.length - 1].length : 0, href: location.href}; };"
            : ""
        let extractNetJs = spec.netProbe
            ? "net: wcNetDiag(), sample: wcSample(wcCs), " : ""
        // 355 GPT-only snippets; empty for every other seat.
        let riskLine = spec.riskCircuit
            ? "const wcRiskRe = /(unusual activity|异常活动|活动异常)/i; const wcRiskHidden = node => { var n = node; while (n) { if (n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) return true; if (n.getAttribute && n.getAttribute('aria-hidden') === 'true') return true; if ((n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return true; n = n.parentElement; } return false; }; const wcRiskBanner = () => { try { return Array.from(document.querySelectorAll('[role=\"alert\"], [role=\"alertdialog\"], [role=\"dialog\"], [role=\"status\"], [aria-live=\"assertive\"], [data-testid*=\"toast\" i], [class*=\"toast\" i], [class*=\"banner\" i]')).some(el => { if (!el || wcRiskHidden(el)) return false; if (el.closest && el.closest('[data-message-author-role], [data-testid^=\"conversation-turn\"], form, [contenteditable]')) return false; const t = (el.textContent || el.innerText || '').trim(); return t.length > 0 && t.length <= 500 && wcRiskRe.test(t); }); } catch (e) { return false; } }; const wcRiskLatched = () => { try { const t = window.__wcRiskCircuitAt || 0; return t > 0 && (Date.now() - t) < 600000; } catch (e) { return false; } }; const wcRiskCheck = () => { const b = wcRiskBanner(); if (b) { try { window.__wcRiskCircuitAt = Date.now(); } catch (e) {} } return b || wcRiskLatched(); }; const wcDraftLen = ce => ce ? wcText(ce).replace(/[\\u200b\\u200c\\u200d\\ufeff\\u00a0]/g, '').trim().length : -1; const wcClearDraft = ce => { if (!ce) return false; if (wcDraftLen(ce) === 0) return true; try { ce.focus(); } catch (e) {} if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') { try { const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set; setter.call(ce, ''); } catch (e) { ce.value = ''; } } else { try { const sel = window.getSelection(); const range = document.createRange(); range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); } catch (e) {} try { document.execCommand('delete', false, null); } catch (e) {} if (wcDraftLen(ce) > 0) { try { ce.innerHTML = ''; } catch (e) {} } } try { ce.dispatchEvent(new InputEvent('input', {inputType: 'deleteContentBackward', bubbles: true})); } catch (e) {} try { ce.dispatchEvent(new Event('change', {bubbles: true})); } catch (e) {} return wcDraftLen(ce) === 0; };" : ""
        let riskProbeField = spec.riskCircuit
            ? "risk: wcRiskCheck(), " : ""
        let riskInsertJs = spec.riskCircuit
            ? "if (wcRiskCheck()) { const cleared = wcClearDraft(ce); return JSON.stringify({ok: false, err: 'risk-circuit', risk: true, exact: false, editorOk: false, sendReady: false, typed: 0, composer_len: wcText(ce).length, send_disabled: true, draft_cleared: cleared, diag: wcDiag()}); } if (!exact() && wcDraftLen(ce) > 0 && !wcClearDraft(ce)) { return JSON.stringify({ok: false, err: 'draft-clear-failed', risk: false, exact: false, editorOk: false, sendReady: false, typed: 0, composer_len: wcText(ce).length, send_disabled: true, draft_cleared: false, diag: wcDiag()}); }" : ""
        let riskInsertField = spec.riskCircuit
            ? "risk: false, " : ""
        let riskConfirmJs = spec.riskCircuit
            ? "const wcRiskNow = wcRiskCheck();" : ""
        let riskConfirmObj = spec.riskCircuit
            ? ", {risk: wcRiskNow}" : ""
        let riskExtractField = spec.riskCircuit
            ? "risk: wcRiskCheck(), " : ""
        let pre = """
        const wcVis = e => { if (!e || e.disabled || e.readOnly) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; }; \
        const wcPick = sels => { for (let i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (let j = 0; j < els.length; j++) { if (wcVis(els[j])) return els[j]; } } return null; }; \
        const wcComposer = () => wcPick(\(jsList(spec.composer))); \
        const wcAnyComposer = () => { const sels = \(jsList(spec.composer)); for (let i = 0; i < sels.length; i++) { const el = document.querySelector(sels[i]); if (el && !el.disabled && !el.readOnly && wcVis(el)) return el; } return null; }; \
        \(sendBtnLine) \
        const wcNorm = s => (s || '').replace(/\\r\\n?/g, '\\n').split('\\n').map(x => x.trim()).filter(x => x.length).join('\\n'); \
        const wcText = ce => wcNorm(ce.value !== undefined && ce.tagName !== 'DIV' ? ce.value : (ce.textContent || ce.innerText || '')); \
        const wcUsersSel = \(jsList([spec.users]))[0]; \
        const wcRowsSel = \(jsList([spec.rows]))[0]; \
        const wcRowTextSel = \(jsList([spec.rowText]))[0]; \
        const wcStrictRowText = \(spec.strictRowText); \
        const wcRowVisibleFallback = \(spec.rowVisibleFallback); \
        const wcVisibleText = row => { const parts = []; const walk = (node, skip) => { var kids = node.childNodes || []; for (var i = 0; i < kids.length; i++) { var c = kids[i]; if (c.nodeType === 3) { var t = (c.nodeValue || '').trim(); if (!skip && t) parts.push(t); continue; } if (c.nodeType !== 1) continue; var tag = (c.tagName || '').toLowerCase(); var cls = (typeof c.className === 'string') ? c.className : ''; var dt = c.getAttribute ? (c.getAttribute('data-testid') || '') : ''; var s2 = skip || tag === 'button' || tag === 'model-thoughts' || tag === 'script' || tag === 'style' || (c.getAttribute && (c.getAttribute('role') === 'button' || c.getAttribute('role') === 'toolbar' || c.getAttribute('aria-hidden') === 'true')) || (c.hasAttribute && c.hasAttribute('hidden')) || cls.indexOf('sr-only') >= 0 || cls.indexOf('visually-hidden') >= 0 || cls.indexOf('thinking') >= 0 || cls.indexOf('thought') >= 0 || cls.indexOf('tool-use') >= 0 || cls.indexOf('tool_use') >= 0 || dt.indexOf('thinking') >= 0 || dt.indexOf('thought') >= 0 || dt.indexOf('tool') >= 0 || (c.style && (c.style.display === 'none' || c.style.visibility === 'hidden' || c.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(c); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })()); walk(c, s2); } }; walk(row, false); return parts.join('\\n').trim(); }; \
        const wcRowText = row => { if (wcStrictRowText) { const boxes = []; if (wcRowTextSel && row.matches && row.matches(wcRowTextSel)) boxes.push(row); if (wcRowTextSel) row.querySelectorAll(wcRowTextSel).forEach(el => { if (!boxes.some(b => b.contains(el))) boxes.push(el); }); const strict = boxes.map(el => (el.textContent || el.innerText || '').trim()).filter(t => t).join('\\n').trim(); if (strict) return strict; return wcRowVisibleFallback ? wcVisibleText(row) : ''; } const md = wcRowTextSel ? row.querySelector(wcRowTextSel) : null; const mt = md ? (md.textContent || md.innerText || '').trim() : ''; if (mt) return mt; return wcVisibleText(row); }; \
        const wcDiag = () => { const q = sel => { if (!sel) return 0; try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const btn = wcSendBtn(); return {composer: q(\(jsList(spec.composer)).join(',')), send: q(\(jsList(spec.send)).join(',')), send_disabled: !btn || !!btn.disabled || btn.getAttribute('aria-disabled') === 'true', stop: q(\(jsList(spec.stop)).join(',')), users: q(wcUsersSel), rows: q(wcRowsSel), replies: q(wcRepliesSel), rowText: q(wcRowTextSel), strict: wcStrictRowText, fallback: wcRowVisibleFallback, visibleLen: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? wcVisibleText(r).length : -1; } catch (e) { return -2; } })(), kids: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r && r.childNodes ? r.childNodes.length : -1; } catch (e) { return -2; } })(), rowTextLen: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? ((r.innerText || r.textContent || "").length) : -1; } catch (e) { return -2; } })(), role: (() => { try { const r = wcRowsSel ? document.querySelector(wcRowsSel) : null; return r ? wcRole(r) : ""; } catch (e) { return "err"; } })()}; }; \
        const wcRepliesSel = \(jsList([spec.replies]))[0]; \
        const wcUserMark = (wcRowsSel ? '[data-message-author-' + 'role="user"], ' : '') + '[data-turn="user"], [data-role="user"], [data-testid="user' + '-message"], [class*="user' + '-message" i]'; \
        const wcAsstMark = (wcRowsSel ? '[data-message-author-' + 'role="assistant"], ' : '') + '[data-turn="assistant"], [data-role="assistant"], [data-testid="assistant' + '-message"]'; \
        const wcRole = el => { try { let n = el; while (n && n !== document.body) { if (n.matches && n.matches(wcUserMark)) return 'user'; if (wcUsersSel && n.matches && n.matches(wcUsersSel)) return 'user'; if (n.matches && n.matches(wcAsstMark)) return 'assistant'; if (wcRowsSel && n.matches && n.matches(wcRowsSel)) return 'assistant'; n = n.parentElement; } const turn = el.closest ? el.closest('[data-testid^="conversation-turn"], [data-turn]') : null; if (turn) { if (turn.querySelector(wcUserMark)) return 'user'; if (wcUsersSel && turn.querySelector(wcUsersSel)) return 'user'; if (turn.querySelector(wcAsstMark)) return 'assistant'; const sr = turn.querySelector('.sr-only, .visually-hidden'); if (sr && /(ChatGPT|Claude|Gemini|Grok|assistant|\\bAI\\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i.test(sr.textContent || '')) return 'assistant'; } } catch (e) {} return ''; }; \
        const wcSrAsst = /(ChatGPT|Claude|Gemini|Grok|assistant|\\bAI\\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i; const wcSrUser = /^\\s*(You|你|您|あなた|Du|Vous|Tú|Tu)[^\\n]{0,12}(said|说|says|sagte|dit|dijiste|disse|言|말)/i; const wcSrAnchors = () => Array.from(document.querySelectorAll('.sr-only, .visually-hidden')).map(el => { const t = (el.textContent || '').trim(); if (!t || t.length > 60) return null; const r = wcSrAsst.test(t) ? 'assistant' : wcSrUser.test(t) ? 'user' : ''; return r ? {el: el, role: r, text: ''} : null; }).filter(Boolean); const wcSrSegments = () => { const anchors = wcSrAnchors(); if (!anchors.length) return []; const mainEl = document.querySelector('main'); const root = (mainEl && anchors.every(x => mainEl.contains(x.el))) ? mainEl : document.body; const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT); let cur = null, n; while (n = w.nextNode()) { let p = n.parentElement; if (!p) continue; let a = anchors.find(x => x.el === p || x.el.contains(p)); if (a) { cur = a; continue; } if (!cur) continue; if (p.closest('form, nav, aside, header, footer, button, [role="button"], [role="toolbar"], [contenteditable], textarea, script, style, [hidden], [aria-hidden="true"], .sr-only, .visually-hidden')) continue; if ((p.style && (p.style.display === 'none' || p.style.visibility === 'hidden' || p.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(p); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) continue; let t = (n.nodeValue || '').trim(); if (/^(ChatGPT|Claude|AI).*(犯错|出错|make mistakes|can make mistakes)/i.test(t)) continue; if (t) cur.text += (cur.text ? '\\n' : '') + t; } return anchors; }; let wcLevel = 'none'; const wcAnchors = () => { const q = sel => { try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const segs = wcSrSegments(); return {turns: q('[data-testid^="conversation-turn"]'), dataTurn: q('[data-turn]'), mainMd: q('main .markdown'), srOnly: q('.sr-only, .visually-hidden'), srAsst: segs.filter(x => x.role === 'assistant').length, srUser: segs.filter(x => x.role === 'user').length, segLens: segs.map(x => x.text.length)}; }; const wcCands = () => { wcLevel = 'none'; const out = []; const seen = new Set(); const push = t => { t = (t || '').trim(); if (t && !seen.has(t)) { seen.add(t); out.push(t); } }; const grab = (sel, needAsst) => { try { document.querySelectorAll(sel).forEach(el => { const r = wcRole(el); if (r === 'user') return; if (needAsst && r !== 'assistant') return; push(wcRowText(el)); }); } catch (e) {} }; if (wcRowsSel) { grab(wcRowsSel, true); if (out.length) { wcLevel = 'rows'; return out; } } grab(wcRepliesSel, !!wcRowsSel); if (out.length) { wcLevel = 'replies'; return out; } /* turn/main/sr levels stay reachable for no-rows providers, each still needs positive assistant evidence, zero candidates stays none. */ const turnSels = ['[data-turn="assistant"]', '[data-testid^="conversation-turn"]']; for (let ti = 0; ti < turnSels.length; ti++) { const sel = turnSels[ti]; try { document.querySelectorAll(sel).forEach(turn => { if (wcRole(turn) !== 'assistant') return; if (sel.indexOf('conversation-turn') >= 0 && !turn.querySelector('.markdown')) return; push(wcRowText(turn)); }); } catch (e) {} if (out.length) { wcLevel = 'turn'; return out; } } grab('main .markdown.prose, main .markdown', true); if (out.length) { wcLevel = 'main'; return out; } if (!(wcStrictRowText && wcRowsSel && document.querySelector(wcRowsSel))) { wcSrSegments().filter(x => x.role === 'assistant').forEach(x => push(x.text)); } if (out.length) wcLevel = 'sr'; return out; }; \
        const wcUsers = () => { const n = wcUsersSel ? document.querySelectorAll(wcUsersSel).length : 0; if (n > 0) return n; const turns = new Set(); document.querySelectorAll('[data-turn="user"], [data-testid^="conversation-turn"]').forEach(t => { if (wcRole(t) === 'user') turns.add(t); }); if (turns.size > 0) return turns.size; return wcSrAnchors().filter(x => x.role === 'user').length; }; \
        const wcRows = () => { const n = wcRowsSel ? document.querySelectorAll(wcRowsSel).length : 0; if (n > 0) return n; const sr = wcSrAnchors().filter(x => x.role === 'assistant').length; return sr > 0 ? sr : wcCands().length; }; \
        const wcShown = e => { if (!e) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; }; \
        const wcStopAnySize = \(spec.stopAnySize); \
        const wcGeneratingSr = \(spec.generatingSr); \
        const wcStopAny = e => { if (!e || e.disabled || e.getAttribute('aria-disabled') === 'true' || e.hasAttribute('hidden') || e.getAttribute('aria-hidden') === 'true') return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; }; \
        const wcGenerating = () => wcGeneratingSr && Array.from(document.querySelectorAll('.sr-only, .visually-hidden, [aria-live], [role="status"]')).some(el => { const t = (el.textContent || '').trim(); return t.length > 0 && t.length <= 80 && /(ChatGPT.*(正在回应|正在生成|思考中)|ChatGPT is (responding|generating|thinking))/i.test(t); }); \
        const wcStopBtn = () => \(jsList(spec.stop)).some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAnySize ? wcStopAny : wcShown)); \
        const wcStop = () => wcStopBtn() || wcGenerating(); \
        \(stopStrongLine) \
        \(netLine) \(riskLine)
        """
        // Gemini-only Quill lookup (351, mirror Android):
        // instance may hang on .ql-container/ancestor/subtree.
        // 357 Gemini-only diag (mirror Android): button
        // inventory counts, visibilityState code, page-level
        // one-shot rAF liveness (kicked latch: only the
        // first schedule per page, even after its callback
        // completes; snapshot then kick, never recursive).
        let geminiBtnDiagJs = "const wcGeminiBtnDiag = () => { try { "
            + "const btns = Array.from(document.querySelectorAll('button')); "
            + "const chain = (e, pred) => { var n = e; while (n) { if (pred(n)) return true; n = n.parentElement; } return false; }; "
            + "const cnt = f => btns.filter(f).length; "
            + "const label = e => (e.getAttribute && e.getAttribute('aria-label')) || ''; "
            + "const raf = window.__wcRaf || {count: 0, pending: 0, last: 0, kicked: 0}; "
            + "const out = {btn_total: btns.length, "
            + "role_btn_total: document.querySelectorAll('[role=\"button\"]').length, "
            + "btn_enabled: cnt(e => !e.disabled && e.getAttribute('aria-disabled') !== 'true'), "
            + "btn_disabled: cnt(e => !!e.disabled), "
            + "btn_aria_disabled: cnt(e => e.getAttribute('aria-disabled') === 'true'), "
            + "btn_send_label: cnt(e => /send|发送/i.test(label(e))), "
            + "btn_mic_label: cnt(e => /mic|microphone|语音|麦克风/i.test(label(e))), "
            + "btn_hidden: cnt(e => chain(e, n => !!(n.hasAttribute && n.hasAttribute('hidden')))), "
            + "btn_aria_hidden: cnt(e => chain(e, n => !!(n.getAttribute && n.getAttribute('aria-hidden') === 'true'))), "
            + "btn_inert: cnt(e => chain(e, n => !!(n.hasAttribute && n.hasAttribute('inert')))), "
            + "btn_inline_hidden: cnt(e => chain(e, n => !!(n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')))), "
            + "btn_computed_hidden: cnt(e => chain(e, n => { try { var cs = window.getComputedStyle ? window.getComputedStyle(n) : null; return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })), "
            + "btn_submit: cnt(e => ((e.getAttribute('type') || '').toLowerCase() === 'submit')), "
            + "visibility_state: document.visibilityState === 'visible' ? 1 : document.visibilityState === 'hidden' ? 2 : document.visibilityState === 'prerender' ? 3 : 0, "
            + "doc_hidden: document.hidden ? 1 : 0, "
            + "doc_focus: document.hasFocus && document.hasFocus() ? 1 : 0, "
            + "raf_count: raf.count || 0, raf_pending: raf.pending ? 1 : 0, raf_kicked: raf.kicked ? 1 : 0, "
            + "raf_age_ms: raf.last ? Math.max(0, Math.round(Date.now() - raf.last)) : -1}; "
            + "if (!raf.kicked && !raf.pending && typeof requestAnimationFrame === 'function') { raf.kicked = 1; raf.pending = 1; window.__wcRaf = raf; try { requestAnimationFrame(() => { raf.count = (raf.count || 0) + 1; raf.pending = 0; raf.last = Date.now(); }); } catch (e) { raf.pending = 0; } } "
            + "return out; } catch (e) { return {btn_total: -1}; } }; "
        let geminiQuillJs = spec.gemini
            ? "const wcFindQuill = ce => { try { var n = ce; while (n) { if (n.__quill) return n.__quill; n = n.parentElement; } var host = ce.closest ? ce.closest('rich-textarea') : null; if (host) { var all = host.querySelectorAll('*'); for (var i = 0; i < all.length; i++) if (all[i].__quill) return all[i].__quill; } } catch (e) {} return null; }; const wcGeminiResync = ce => { const draft = wcText(ce); const diag = {quill_reachable_before: false, quill_reachable_after: false, set_text_called: false, set_text_ok: false}; if (!draft) return diag; const quill = wcFindQuill(ce); diag.quill_reachable_before = !!quill; if (quill && typeof quill.setText === 'function' && (typeof quill.getText !== 'function' || wcNorm(quill.getText()) !== draft)) { diag.set_text_called = true; try { quill.setText(draft + '\\n', 'user'); diag.set_text_ok = true; } catch (e) {} } diag.quill_reachable_after = !!wcFindQuill(ce); return diag; }; " + geminiBtnDiagJs
            : ""
        let geminiState = spec.gemini ? """
        const host = ce.closest('rich-textarea'); \
        const quill = wcFindQuill(ce); \
        const quillReachable = !!quill; const quillLen = quill && typeof quill.getText === 'function' ? wcNorm(quill.getText()).length : -1; \
        const quillOk = !quill || typeof quill.getText !== 'function' || wcNorm(quill.getText()).replace(/\\s+/g, '') === wcNorm(q).replace(/\\s+/g, ''); \
        const editorOk = !ce.classList.contains('ql-blank') && quillOk;
        """ : "const editorOk = true; const quillReachable = false; const quillLen = -1;"
        let geminiInsert = spec.gemini ? """
        try { const host0 = ce.closest('rich-textarea'); const quill0 = wcFindQuill(ce); if (quill0 && typeof quill0.setText === 'function') { quill0.setText(q + '\\n', 'user'); if (typeof quill0.setSelection === 'function') quill0.setSelection(q.length, 0, 'user'); ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true})); if (host0) { host0.dispatchEvent(new Event('input', {bubbles: true})); host0.dispatchEvent(new Event('change', {bubbles: true})); } } } catch (e) {}
        """ : ""
        let confirmCe = spec.confirmAnyComposer
            ? "wcComposer() || wcAnyComposer()" : "wcComposer()"
        // 352 Gemini-only confirm evidence (mirror Android):
        // normalized-empty (ql-blank or zero-width-stripped),
        // prompt-carrying user-query node (placeholder via
        // WebSeatScriptSet.confirmFor), generating at any
        // size. Non-Gemini confirm text unchanged.
        let geminiConfirmJs = spec.gemini
            ? "const wcStripZw = s => (s || '').replace(/[\\u200b\\u200c\\u200d\\ufeff\\u00a0]/g, ''); "
                + "const wcEmptyNorm = !!ce && (ce.classList.contains('ql-blank') && wcStripZw(wcText(ce)).trim().length === 0); "
                + "const wcPrompt = wcStripZw(wcNorm(__WC_QUESTION_JSON__)); "
                + "const wcUserNodes = Array.from(document.querySelectorAll('user-query')); "
                + "const wcUserMatch = wcPrompt.length > 0 && wcUserNodes.slice(__WC_BEFORE_USERS__).some(n => wcStripZw(wcNorm(n.textContent || n.innerText || '')).indexOf(wcPrompt.slice(0, 120)) >= 0); "
                + "const wcGeneratingNow = \(jsList(spec.stop)).some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAny)); "
                + "const wcGeminiConfirm = {composerEmpty: wcEmptyNorm, qlBlank: !!ce && ce.classList.contains('ql-blank'), composerLenNorm: ce ? wcStripZw(wcText(ce)).trim().length : -1, userMatch: wcUserMatch, generating: wcGeneratingNow, "
                // 354 B4: probe retired (netProbe=false) must
                // not ReferenceError on wcNet; zero fields keep
                // confirm fail-closed (uncertain, no resend).
                + (spec.netProbe
                    ? "streamGenerate: wcNet.streamGenerate, hook: wcNetDiag().hook, xhr: wcNetDiag().xhr, xhrNative: wcNetDiag().xhrNative, fetchTotal: wcNet.fetchTotal, xhrOpenTotal: wcNet.xhrOpenTotal}; "
                    : "streamGenerate: 0, hook: 0, xhr: 0, xhrNative: 0, fetchTotal: 0, xhrOpenTotal: 0}; ")
            : "const wcGeminiConfirm = {}; "
        // 355 Doubao-only confirm evidence (mirror
        // Android): normalized emptiness plus any-size
        // generating; other seats' confirm text unchanged.
        let doubaoConfirmJs = spec.confirmNormalizedEmpty
            ? "const wcStripZw = s => (s || '').replace(/[\\u200b\\u200c\\u200d\\ufeff\\u00a0]/g, ''); "
                + "const wcPlaceholder = ce ? (ce.getAttribute('data-placeholder') || ce.getAttribute('aria-placeholder') || ce.getAttribute('placeholder') || '') : ''; "
                + "const wcComposerNorm = ce ? wcStripZw(wcText(ce)).trim() : ''; "
                + "const wcPlaceholderNorm = wcStripZw(wcNorm(wcPlaceholder)).trim(); "
                + "const wcEmptyNorm = !!ce && (wcComposerNorm.length === 0 || (wcPlaceholderNorm.length > 0 && wcComposerNorm === wcPlaceholderNorm)); "
                + "const wcGeneratingNow = \(jsList(spec.stop)).some(sel => Array.from(document.querySelectorAll(sel)).some(wcStopAny)); "
                + "const wcDoubaoConfirm = {composerEmpty: wcEmptyNorm, composerLenNorm: ce ? wcComposerNorm.length : -1, generating: wcGeneratingNow}; "
            : ""
        let confirmEmptyJs = spec.gemini
            ? "wcGeminiConfirm.composerEmpty"
            : spec.confirmNormalizedEmpty
                ? "wcDoubaoConfirm.composerEmpty"
                : (spec.riskCircuit
                    ? "!!ce && wcText(ce).length === 0 && !wcRiskNow"
                    : "!!ce && wcText(ce).length === 0")
        let confirmScript = spec.confirmNormalizedEmpty
            ? "(() => { \(pre) const ce = \(confirmCe); \(doubaoConfirmJs) return JSON.stringify(Object.assign({path: location.pathname, blocks: wcCands().length, users: wcUsers(), rows: wcRows(), composerEmpty: \(confirmEmptyJs), composerPresent: !!ce, diag: wcDiag()}, wcDoubaoConfirm)); })()"
            : "(() => { \(pre) const ce = \(confirmCe); \(geminiConfirmJs) \(riskConfirmJs) return JSON.stringify(Object.assign({path: location.pathname, blocks: wcCands().length, users: wcUsers(), composerEmpty: \(confirmEmptyJs), composerPresent: !!ce, diag: wcDiag()}, wcGeminiConfirm\(riskConfirmObj))); })()"
        // Gemini-only send/enter (346): any-size composer,
        // Quill model resync from a non-empty draft, host
        // change event; Enter as keydown/keypress/keyup.
        // Every other seat keeps the original scripts.
        let sendScript = spec.gemini
            ? "(() => { \(pre) \(geminiQuillJs) const ce = wcComposer() || wcAnyComposer(); var diag = {quill_reachable_before: false, quill_reachable_after: false, set_text_called: false, set_text_ok: false}; if (ce) { const draft = wcText(ce); const host = ce.closest ? ce.closest('rich-textarea') : null; diag = wcGeminiResync(ce); ce.focus(); ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: draft, bubbles: true})); if (host) { host.dispatchEvent(new Event('input', {bubbles: true})); host.dispatchEvent(new Event('change', {bubbles: true})); } } const b = wcSendBtn(); var r = 'no-send-btn'; if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); r = 'clicked'; } Object.assign(diag, wcGeminiBtnDiag()); diag.r = r; return JSON.stringify(diag); })()"
            : (spec.riskCircuit
                ? "(() => { \(pre) if (wcRiskCheck()) { const wcRiskCe = wcComposer() || wcAnyComposer(); if (wcRiskCe) wcClearDraft(wcRiskCe); return 'risk-circuit'; } const b = wcSendBtn(); if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); return 'clicked'; } return 'no-send-btn'; })()"
                : "(() => { \(pre) const b = wcSendBtn(); if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); return 'clicked'; } return 'no-send-btn'; })()")
        let sendEnterScript = spec.gemini
            ? "(() => { \(pre) \(geminiQuillJs) const ce = wcComposer() || wcAnyComposer(); if (!ce) return JSON.stringify(Object.assign({r: 'no-composer', quill_reachable_before: false, quill_reachable_after: false, set_text_called: false, set_text_ok: false}, wcGeminiBtnDiag())); const diag = wcGeminiResync(ce); ce.focus(); ['keydown', 'keypress', 'keyup'].forEach(function (type) { const ev = new KeyboardEvent(type, {key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true}); try { Object.defineProperty(ev, 'keyCode', {value: 13}); Object.defineProperty(ev, 'which', {value: 13}); } catch (e) {} ce.dispatchEvent(ev); }); Object.assign(diag, wcGeminiBtnDiag()); diag.r = 'enter'; return JSON.stringify(diag); })()"
            : (spec.riskCircuit
                ? "(() => { \(pre) if (wcRiskCheck()) { const wcRiskCe = wcComposer() || wcAnyComposer(); if (wcRiskCe) wcClearDraft(wcRiskCe); return 'risk-circuit'; } const ce = wcComposer(); if (!ce) return 'no-composer'; ce.focus(); ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); return 'enter'; })()"
                : "(() => { \(pre) const ce = wcComposer(); if (!ce) return 'no-composer'; ce.focus(); ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); return 'enter'; })()")
        return WebSeatScriptSet(
            probe: "(() => { \(pre) const ce = wcAnyComposer(); const sendPresent = \(jsList(spec.send)).some(sel => !!document.querySelector(sel)); return JSON.stringify({href: location.href, path: location.pathname, composer: !!ce, visComposer: wcVis(ce), sendPresent: sendPresent, msgs: wcCands().length, msgsKnown: \(spec.countReliable), tok: window.__wcNavTok || '', \(riskProbeField)iw: window.innerWidth, ih: window.innerHeight}); })()",
            focusProbe: "(() => { \(pre) const ce = wcComposer(); if (!ce) return JSON.stringify({ok: false, err: 'no-composer'}); ce.focus(); return JSON.stringify({ok: document.activeElement === ce || ce.contains(document.activeElement)}); })()",
            insertTemplate: """
            (() => { \(pre) \(geminiQuillJs) const ce = wcComposer(); \
            if (!ce) return JSON.stringify({ok: false, err: 'no-composer'}); \
            const q = __WC_QUESTION_JSON__; ce.focus(); \
            const wcFoldWs = t => wcNorm(t).replace(/\\s+/g, ''); \
            const exact = () => wcFoldWs(wcText(ce)) === wcFoldWs(q); \
            \(geminiInsert) \
            const selectAll = () => { const sel = window.getSelection(); const range = document.createRange(); range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); }; \
            \(riskInsertJs) \
            if (exact()) { } else if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') { \
            const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set; \
            setter.call(ce, q); ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true})); \
            } else { selectAll(); \
            try { document.execCommand('insertText', false, q); } catch (e) {} \
            if (!exact()) { try { const dt = new DataTransfer(); dt.setData('text/plain', q); selectAll(); ce.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})); } catch (e) {} } \
            if (!exact()) { try { selectAll(); ce.dispatchEvent(new InputEvent('beforeinput', {inputType: 'insertText', data: q, bubbles: true, cancelable: true})); } catch (e) {} } \
            if (!exact()) { ce.innerHTML = q.split('\\n').map(line => '<p>' + line.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;') + '</p>').join(''); ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true})); } } \
            \(geminiState) \
            const btn = wcSendBtn(); \
            const sendReady = !!btn && !btn.disabled && btn.getAttribute('aria-disabled') !== 'true'; \
            const ok = exact() && editorOk; \
            return JSON.stringify({ok: ok, exact: exact(), editorOk: editorOk, sendReady: sendReady, typed: q.length, composer_len: wcText(ce).length, send_disabled: !sendReady, quill_reachable: quillReachable, quill_len: quillLen, actual: wcText(ce).length, \(riskInsertField)geminiDiag: \(spec.gemini ? "wcGeminiBtnDiag()" : "null"), diag: wcDiag()}); })()
            """,
            send: sendScript,
            sendEnter: sendEnterScript,
            confirm: confirmScript,
            extract: "(() => { \(pre) const wcCs = wcCands(); return JSON.stringify({stop: wcStop(), stopStrong: wcStopStrong(), stopBtn: wcStopBtn(), generatingSr: wcGenerating(), \(extractNetJs)\(riskExtractField)emptyPolls: \(spec.structureEmptyPolls), stallPolls: \(min(spec.stallPolls, 2147483647)), candidates: wcCs, rows: wcRows(), users: wcUsers(), level: wcLevel, anchors: wcAnchors(), diag: wcDiag(), path: location.pathname, href: location.href}); })()",
            health: "(() => { try { \(pre) return JSON.stringify({href: location.href, title: document.title, vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, eds: wcComposer() ? 1 : 0, body: (document.body ? document.body.textContent : '').slice(0, 200)}); } catch (e) { return JSON.stringify({err: '' + e}); } })()")
    }
}
