// WhereverCode Agent — iOS
//
// Claude 独立引擎（Funk 令四腿各自独立、不共享判定）：
// 上方 DM 行流常量与判定整体从 WebSeat.swift 搬来；
// 下方频道流 scriptSet 物理复制一份判定构建代码
// （Spec / jsList / scriptSet），spec 只保留 claude
// 分支。改 Claude 判定只改本文件，不影响别家三腿，
// 别家的改动也不会串进本家。与 Android 同名对象
// ClaudeSeatScripts（WebSeat.kt 内）同构（同名对象、
// 同判定）。358返修：Spec 只保留本家字段，他家恒假分支
// 已删，本家判定值不变；生成脚本行为等价，
// 不再声称逐字等价。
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
    // 359: screen-off degraded tier (mirror Android
    // PICK_JS): tier 1 strict usable unchanged; tier 2
    // only when tier 1 empty + document hidden/unfocused
    // + no hard mark (aria-disabled/inert/aria-hidden/
    // hidden/inline) + rejection is computed display/
    // visibility on an ancestor only (self computed
    // display:none, or self visibility with no hidden
    // ancestor, still rejects) + strong identity
    // (ProseMirror + prompt/claude label) + no hard-shown
    // login form / limit notice. Bright documents never
    // take tier 2; truly hidden editors stay dead.
    private static let pickJS = """
        const wcClaudeDocHidden = () => document.visibilityState === 'hidden' || document.hidden === true || !!(document.hasFocus && !document.hasFocus()); const wcClaudeHardShown = e => { if (!e) return false; var n = e; while \
        (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hi\
        dden' || n.style.visibility === 'collapse'))) return false; n = n.parentElement; } return true; }; const wcClaudeBlocked = () => { try { const login = Array.from(document.querySelectorAll('input[type="password"]')).some(\
        wcClaudeHardShown) || Array.from(document.querySelectorAll('input[type="email"]')).some(e => wcClaudeHardShown(e) && e.closest && !!e.closest('form') && /log in|sign in|continue with/i.test(((e.closest('form').innerText \
        || '') + ' ' + (e.closest('form').action || '')))); if (login) return true; const limitRe = /hit your (usage )?limit|limit will reset|reached your [^.]{0,40}limit|out of (free )?messages|用量上限|额度已用完|已达[^。]{0,20}上限|使用上限/i;\
         return (typeof location !== 'undefined' && /[/](settings[/]usage|upgrade)([/]|$)/.test(location.pathname || '')) || Array.from(document.querySelectorAll('[role="alert"],[role="dialog"],[aria-live]')).some(e => wcClaudeH\
        ardShown(e) && limitRe.test(e.textContent || e.innerText || '')); } catch (err) { return false; } }; const wcClaudePick = () => { const eds = Array.from(document.querySelectorAll('div[contenteditable="true"]')); const re\
        j = {ariaDisabled: 0, inert: 0, ariaHidden: 0, hidden: 0, inlineDisplay: 0, inlineVisibility: 0, computedDisplay: 0, computedVisibility: 0}; const csOf = n => { try { return window.getComputedStyle ? window.getComputedSt\
        yle(n) : null; } catch (err) { return null; } }; const rows = eds.map((e, i) => { var hard = false; if (e.getAttribute('aria-disabled') === 'true') { rej.ariaDisabled++; hard = true; } var n = e; while (n) { if (n.hasAtt\
        ribute && n.hasAttribute('inert')) { rej.inert++; hard = true; break; } n = n.parentElement; } n = e; while (n) { if (n.getAttribute && n.getAttribute('aria-hidden') === 'true') { rej.ariaHidden++; hard = true; break; } \
        n = n.parentElement; } n = e; while (n) { if (n.hasAttribute && n.hasAttribute('hidden')) { rej.hidden++; hard = true; break; } n = n.parentElement; } n = e; while (n) { if (n.style && n.style.display === 'none') { rej.i\
        nlineDisplay++; hard = true; break; } n = n.parentElement; } n = e; while (n) { if (n.style && (n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) { rej.inlineVisibility++; hard = true; break; } n = n\
        .parentElement; } var selfDisp = false, ancDisp = false, selfVis = false, ancVis = false; n = e; while (n) { var cs1 = csOf(n); if (cs1 && cs1.display === 'none') { if (n === e) selfDisp = true; else ancDisp = true; } n \
        = n.parentElement; } if (selfDisp || ancDisp) rej.computedDisplay++; n = e; while (n) { var cs2 = csOf(n); if (cs2 && (cs2.visibility === 'hidden' || cs2.visibility === 'collapse')) { if (n === e) selfVis = true; else an\
        cVis = true; } n = n.parentElement; } if (selfVis || ancVis) rej.computedVisibility++; const score = (e.classList && e.classList.contains('ProseMirror') ? 2 : 0) + (/prompt|claude/i.test(e.getAttribute('aria-label') || '\
        ') ? 1 : 0); return {e: e, i: i, hard: hard, selfDisp: selfDisp, ancDisp: ancDisp, selfVis: selfVis, ancVis: ancVis, score: score}; }); const usable = rows.filter(r => !r.hard && !r.selfDisp && !r.ancDisp && !r.selfVis &\
        & !r.ancVis); const degraded = (!usable.length && wcClaudeDocHidden() && !wcClaudeBlocked()) ? rows.filter(r => !r.hard && (r.ancDisp || r.ancVis) && !r.selfDisp && !(r.selfVis && !r.ancVis) && r.score >= 3) : []; const \
        pool = usable.length ? usable : degraded; let best = null, bestScore = -1; pool.forEach(r => { if (r.score > bestScore) { best = r.e; bestScore = r.score; } }); return {ce: best, vis: usable.length, total: eds.length, ed\
        s: eds.length, usable: usable.length, degraded: usable.length ? 0 : degraded.length, rej: rej}; };
        """

    /// Page probe — same contract as Android: identity (href/path),
    /// composer presence + visibility, message count, the navigation
    /// stamp, and the page viewport size (a 0 viewport means the
    /// hosting view has no real size; see WebSeatHostView).
    public static let probe = """
        (() => { \(pickJS) const p = wcClaudePick(); const ce = p.ce; const vis = p.vis; \
        const msgs = document.querySelectorAll('[data-testid="assistant-message"], [data-testid="user-message"]').length; \
        const sendPresent = Array.from(document.querySelectorAll('button')).some(x => /发送消息|send message/i.test(x.getAttribute('aria-label') || '')); \
        const wcShown = e => { if (!e) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (!wcClaudeDocHidden() && typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; }; \
        const loginForm = Array.from(document.querySelectorAll('input[type="password"]')).some(wcShown) || Array.from(document.querySelectorAll('input[type="email"]')).some(e => wcShown(e) && !!e.closest('form') && /log in|sign in|continue with/i.test((e.closest('form').innerText || '') + ' ' + (e.closest('form').action || ''))); \
        const challenge = Array.from(document.querySelectorAll('iframe[src*="challenges.cloudflare.com" i], iframe[src*="turnstile" i], iframe[src*="hcaptcha.com" i], iframe[src*="recaptcha" i]')).some(wcShown); \
        const limitRe = /hit your (usage )?limit|limit will reset|reached your [^.]{0,40}limit|out of (free )?messages|用量上限|额度已用完|已达[^。]{0,20}上限|使用上限/i; \
        const limitPage = /[/](settings[/]usage|upgrade)([/]|$)/.test(location.pathname || '') || Array.from(document.querySelectorAll('[role="alert"],[role="dialog"],[aria-live]')).some(e => wcShown(e) && limitRe.test(e.textContent || e.innerText || '')); \
        const composerEnabled = !!ce && ce.getAttribute('aria-disabled') !== 'true'; \
        return JSON.stringify({href: location.href, path: location.pathname, composer: !!ce, anyComposer: p.total > 0, visComposer: vis > 0 || p.degraded > 0, degradedComposer: p.degraded > 0, composerEnabled: composerEnabled, loginForm: loginForm, challenge: challenge, limitPage: limitPage, readyState: document.readyState || '', sendPresent: sendPresent, msgs: msgs, msgsKnown: true, tok: window.__wcNavTok || '', iw: window.innerWidth, ih: window.innerHeight, edsCount: p.total, usableCount: p.usable, rejAriaDisabled: p.rej.ariaDisabled, rejInert: p.rej.inert, rejAriaHidden: p.rej.ariaHidden, rejHidden: p.rej.hidden, rejInlineDisplay: p.rej.inlineDisplay, rejInlineVisibility: p.rej.inlineVisibility, rejComputedDisplay: p.rej.computedDisplay, rejComputedVisibility: p.rej.computedVisibility}); })()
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
        if (!ce) return JSON.stringify({ok: false, err: 'no-usable-ce', vis: p.vis, total: p.total, usable: p.usable, degradedComposer: p.degraded, hasFocus: document.hasFocus()}); \
        ce.focus(); \
        const stuck = document.activeElement === ce || ce.contains(document.activeElement); \
        return JSON.stringify({ok: stuck || !document.hasFocus(), stuck: stuck, hasFocus: document.hasFocus(), vis: p.vis, total: p.total, usable: p.usable, degradedComposer: p.degraded}); })()
        """

    /// Send confirmation: path moved / user rows grew / composer
    /// cleared — any one of the three means the question left.
    public static let confirm = """
        (() => { \(pickJS) const ce = wcClaudePick().ce || document.querySelector('div[contenteditable="true"]'); \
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
        (() => { \(pickJS) const ce = wcClaudePick().ce || document.querySelector('div[contenteditable="true"]'); \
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
    // 358返修字段所有权（mirror Android）：本 Spec
    // 只声明本家真正使用的字段；他家字段与恒假
    // 分支/辅助逻辑已删除，本家判定值不变。
    private struct Spec {
        let composer: [String]
        let send: [String]
        let stop: [String]
        let replies: String
        var users: String = ""
        var rows: String = ""
        /// Row body selector for wcRowText.
        var rowText: String = ".markdown, .prose"
        /// Strict body extraction: only the configured
        /// rowText containers count.
        var strictRowText: Bool = false
        var countReliable: Bool = false
        // Strict-empty falls back to row visible text.
        var rowVisibleFallback: Bool = false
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
        let spec = spec()
        // netProbe is this leg's diagnostic toggle,
        // not a Spec field: default OFF for this
        // leg, overridable via netProbeOverride
        // (354 B4 probe-retirement shape).
        let netProbe = netProbeOverride ?? false
        // 359: degraded-context send fallback, mirror
        // Android wcSendBtnJs.
        let sendBtnLine =
            "const wcSendBtn = () => wcPick(\(jsList(spec.send))) || (wcClaudeDocHidden() && !wcClaudeBlocked() ? (Array.from(document.querySelectorAll(\(jsList(spec.send)).join(','))).find(x => !x.disabled && x.getAttribute('aria-disabled') !== 'true' && wcClaudeHardShown(x)) || null) : null);"
        // stopStrong mirrors wcStop; net diagnostic
        // probe only when netProbe toggle is on.
        let stopStrongLine = "const wcStopStrong = wcStop;"
        let netLine = netProbe
            ? "const wcNet = (() => { if (window.__wcNet) return window.__wcNet; const n = {convStarted: 0, convHeaders: 0, convBytes: 0, convPrepareStarted: 0, convPrepareHeaders: 0, convPrepareBytes: 0, streamGenerate: 0, fetchTotal: 0, xhrOpenTotal: 0}; window.__wcNet = n; try { const of = window.fetch; if (of && !of.__wcWrapped) { const wf = function(input, init) { n.fetchTotal++; let u = ''; let m = 'GET'; try { u = typeof input === 'string' ? input : (input && input.url) || ''; m = ((init && init.method) || (input && input.method) || 'GET').toUpperCase(); } catch (e) {} const isPrepare = m === 'POST' && /\\/backend-api\\/conversation\\/prepare(\\?|$)/.test(u); const isConv = m === 'POST' && /\\/backend-api\\/conversation(\\?|$)/.test(u); const isStream = u.indexOf('StreamGenerate') >= 0; if (isConv) n.convStarted++; if (isPrepare) n.convPrepareStarted++; if (isStream) n.streamGenerate++; return of.apply(this, arguments); }; wf.__wcWrapped = true; window.fetch = wf; } } catch (e) {} try { const xo = XMLHttpRequest.prototype.open; if (xo && !xo.__wcWrapped) { const wo = function() { n.xhrOpenTotal++; return xo.apply(this, arguments); }; wo.__wcWrapped = true; XMLHttpRequest.prototype.open = wo; } } catch (e) {} return n; })(); "
                + "const wcNetDiag = () => ({convStarted: wcNet.convStarted, convHeaders: wcNet.convHeaders, convBytes: wcNet.convBytes, convPrepareStarted: wcNet.convPrepareStarted, convPrepareHeaders: wcNet.convPrepareHeaders, convPrepareBytes: wcNet.convPrepareBytes, streamGenerate: wcNet.streamGenerate, fetchTotal: wcNet.fetchTotal, xhrOpenTotal: wcNet.xhrOpenTotal, vis: document.visibilityState, hook: window.fetch && window.fetch.__wcWrapped ? 1 : 0, xhr: window.XMLHttpRequest && XMLHttpRequest.prototype.open && XMLHttpRequest.prototype.open.__wcWrapped ? 1 : 0, xhrNative: window.XMLHttpRequest && XMLHttpRequest.prototype.open && /\\[native code\\]/.test(String(XMLHttpRequest.prototype.open)) ? 1 : 0}); "
                + "const wcSample = cs => { const q = sel => { try { return sel ? document.querySelectorAll(sel).length : 0; } catch (e) { return -1; } }; const stops = []; \(jsList(spec.stop)).forEach(sel => { try { document.querySelectorAll(sel).forEach(e => stops.push(e)); } catch (e) {} }); const a = wcAnchors(); return {primaryRows: q(wcRowsSel), fallbackRows: a.srAsst, turns: a.turns, markdown: a.mainMd, srAssistant: a.srAsst, generatingSr: wcGenerating() ? 1 : 0, stopCount: stops.length, stopDisabled: stops.filter(e => e.disabled || e.getAttribute('aria-disabled') === 'true').length, lastAssistantTextLength: cs && cs.length ? cs[cs.length - 1].length : 0, href: location.href}; };"
            : ""
        let extractNetJs = netProbe
            ? "net: wcNetDiag(), sample: wcSample(wcCs), " : ""
        let pre = """
        \(pickJS) \
        const wcVis = e => { if (!e || e.disabled || e.readOnly) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; }; \
        const wcPick = sels => { for (let i = 0; i < sels.length; i++) { const els = document.querySelectorAll(sels[i]); for (let j = 0; j < els.length; j++) { if (wcVis(els[j])) return els[j]; } } return null; }; \
        const wcComposer = () => wcClaudePick().ce; \
        const wcAnyComposer = () => wcClaudePick().ce; \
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
        const wcRole = el => { try { let n = el; while (n && n !== document.body) { if (n.matches && n.matches(wcUserMark)) return 'user'; if (wcUsersSel && n.matches && n.matches(wcUsersSel)) return 'user'; if (n.matches && n.matches(wcAsstMark)) return 'assistant'; if (wcRowsSel && n.matches && n.matches(wcRowsSel)) return 'assistant'; n = n.parentElement; } const turn = el.closest ? el.closest('[data-testid^="conversation-turn"], [data-turn]') : null; if (turn) { if (turn.querySelector(wcUserMark)) return 'user'; if (wcUsersSel && turn.querySelector(wcUsersSel)) return 'user'; if (turn.querySelector(wcAsstMark)) return 'assistant'; const sr = turn.querySelector('.sr-only, .visually-hidden'); if (sr && /(Claude|assistant|\\bAI\\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i.test(sr.textContent || '')) return 'assistant'; } } catch (e) {} return ''; }; \
        const wcSrAsst = /(Claude|assistant|\\bAI\\b|助手|模型).{0,24}(说|said|says|antwortet|répond|dice|diz|言|답)/i; const wcSrUser = /^\\s*(You|你|您|あなた|Du|Vous|Tú|Tu)[^\\n]{0,12}(said|说|says|sagte|dit|dijiste|disse|言|말)/i; const wcSrAnchors = () => Array.from(document.querySelectorAll('.sr-only, .visually-hidden')).map(el => { const t = (el.textContent || '').trim(); if (!t || t.length > 60) return null; const r = wcSrAsst.test(t) ? 'assistant' : wcSrUser.test(t) ? 'user' : ''; return r ? {el: el, role: r, text: ''} : null; }).filter(Boolean); const wcSrSegments = () => { const anchors = wcSrAnchors(); if (!anchors.length) return []; const mainEl = document.querySelector('main'); const root = (mainEl && anchors.every(x => mainEl.contains(x.el))) ? mainEl : document.body; const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT); let cur = null, n; while (n = w.nextNode()) { let p = n.parentElement; if (!p) continue; let a = anchors.find(x => x.el === p || x.el.contains(p)); if (a) { cur = a; continue; } if (!cur) continue; if (p.closest('form, nav, aside, header, footer, button, [role="button"], [role="toolbar"], [contenteditable], textarea, script, style, [hidden], [aria-hidden="true"], .sr-only, .visually-hidden')) continue; if ((p.style && (p.style.display === 'none' || p.style.visibility === 'hidden' || p.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(p); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) continue; let t = (n.nodeValue || '').trim(); if (/^(Claude|AI).*(犯错|出错|make mistakes|can make mistakes)/i.test(t)) continue; if (t) cur.text += (cur.text ? '\\n' : '') + t; } return anchors; }; let wcLevel = 'none'; const wcAnchors = () => { const q = sel => { try { return document.querySelectorAll(sel).length; } catch (e) { return -1; } }; const segs = wcSrSegments(); return {turns: q('[data-testid^="conversation-turn"]'), dataTurn: q('[data-turn]'), mainMd: q('main .markdown'), srOnly: q('.sr-only, .visually-hidden'), srAsst: segs.filter(x => x.role === 'assistant').length, srUser: segs.filter(x => x.role === 'user').length, segLens: segs.map(x => x.text.length)}; }; const wcCands = () => { wcLevel = 'none'; const out = []; const seen = new Set(); const push = t => { t = (t || '').trim(); if (t && !seen.has(t)) { seen.add(t); out.push(t); } }; const grab = (sel, needAsst) => { try { document.querySelectorAll(sel).forEach(el => { const r = wcRole(el); if (r === 'user') return; if (needAsst && r !== 'assistant') return; push(wcRowText(el)); }); } catch (e) {} }; if (wcRowsSel) { grab(wcRowsSel, true); if (out.length) { wcLevel = 'rows'; return out; } } grab(wcRepliesSel, !!wcRowsSel); if (out.length) { wcLevel = 'replies'; return out; } /* turn/main/sr levels stay reachable for no-rows providers, each still needs positive assistant evidence, zero candidates stays none. */ const turnSels = ['[data-turn="assistant"]', '[data-testid^="conversation-turn"]']; for (let ti = 0; ti < turnSels.length; ti++) { const sel = turnSels[ti]; try { document.querySelectorAll(sel).forEach(turn => { if (wcRole(turn) !== 'assistant') return; if (sel.indexOf('conversation-turn') >= 0 && !turn.querySelector('.markdown')) return; push(wcRowText(turn)); }); } catch (e) {} if (out.length) { wcLevel = 'turn'; return out; } } grab('main .markdown.prose, main .markdown', true); if (out.length) { wcLevel = 'main'; return out; } if (!(wcStrictRowText && wcRowsSel && document.querySelector(wcRowsSel))) { wcSrSegments().filter(x => x.role === 'assistant').forEach(x => push(x.text)); } if (out.length) wcLevel = 'sr'; return out; }; \
        const wcUsers = () => { const n = wcUsersSel ? document.querySelectorAll(wcUsersSel).length : 0; if (n > 0) return n; const turns = new Set(); document.querySelectorAll('[data-turn="user"], [data-testid^="conversation-turn"]').forEach(t => { if (wcRole(t) === 'user') turns.add(t); }); if (turns.size > 0) return turns.size; return wcSrAnchors().filter(x => x.role === 'user').length; }; \
        const wcRows = () => { const n = wcRowsSel ? document.querySelectorAll(wcRowsSel).length : 0; if (n > 0) return n; const sr = wcSrAnchors().filter(x => x.role === 'assistant').length; return sr > 0 ? sr : wcCands().length; }; \
        const wcShown = e => { if (!e) return false; var n = e; while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse'); } catch (err) { return false; } })())) return false; n = n.parentElement; } return true; }; \
        const wcGenerating = () => false; \
        const wcStopBtn = () => \(jsList(spec.stop)).some(sel => Array.from(document.querySelectorAll(sel)).some(wcShown)); \
        const wcStop = () => wcStopBtn() || wcGenerating(); \
        \(stopStrongLine) \
        \(netLine)
        """
        let editorStateJs =
            "const editorOk = true; const quillReachable = false; const quillLen = -1;"
        let confirmCe = "wcComposer()"
        let confirmEmptyJs = "!!ce && wcText(ce).length === 0"
        let confirmScript =
            "(() => { \(pre) const ce = \(confirmCe); return JSON.stringify({path: location.pathname, blocks: wcCands().length, users: wcUsers(), composerEmpty: \(confirmEmptyJs), composerPresent: !!ce, diag: wcDiag()}); })()"
        let sendScript = "(() => { \(pre) const b = wcSendBtn(); if (b && !b.disabled && b.getAttribute('aria-disabled') !== 'true') { b.click(); return 'clicked'; } return 'no-send-btn'; })()"
        let sendEnterScript = "(() => { \(pre) const ce = wcComposer(); if (!ce) return 'no-composer'; ce.focus(); ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); return 'enter'; })()"
        return WebSeatScriptSet(
            probe: "(() => { \(pre) const ce = wcAnyComposer(); const sendPresent = \(jsList(spec.send)).some(sel => !!document.querySelector(sel)); return JSON.stringify({href: location.href, path: location.pathname, composer: !!ce, visComposer: !!ce, sendPresent: sendPresent, msgs: wcCands().length, msgsKnown: \(spec.countReliable), tok: window.__wcNavTok || '', iw: window.innerWidth, ih: window.innerHeight}); })()",
            focusProbe: "(() => { \(pre) const ce = wcComposer(); if (!ce) return JSON.stringify({ok: false, err: 'no-composer'}); ce.focus(); return JSON.stringify({ok: document.activeElement === ce || ce.contains(document.activeElement) || !!(document.hasFocus && !document.hasFocus())}); })()",
            insertTemplate: """
            (() => { \(pre) const ce = wcComposer(); \
            if (!ce) return JSON.stringify({ok: false, err: 'no-composer'}); \
            const q = __WC_QUESTION_JSON__; ce.focus(); \
            const wcFoldWs = t => wcNorm(t).replace(/\\s+/g, ''); \
            const exact = () => wcFoldWs(wcText(ce)) === wcFoldWs(q); \
            const selectAll = () => { const sel = window.getSelection(); const range = document.createRange(); range.selectNodeContents(ce); sel.removeAllRanges(); sel.addRange(range); }; \
            if (exact()) { } else if (ce.tagName === 'TEXTAREA' || ce.tagName === 'INPUT') { \
            const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(ce), 'value').set; \
            setter.call(ce, q); ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true})); \
            } else { selectAll(); \
            try { document.execCommand('insertText', false, q); } catch (e) {} \
            if (!exact()) { try { const dt = new DataTransfer(); dt.setData('text/plain', q); selectAll(); ce.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})); } catch (e) {} } \
            if (!exact()) { try { selectAll(); ce.dispatchEvent(new InputEvent('beforeinput', {inputType: 'insertText', data: q, bubbles: true, cancelable: true})); } catch (e) {} } \
            if (!exact()) { ce.innerHTML = q.split('\\n').map(line => '<p>' + line.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;') + '</p>').join(''); ce.dispatchEvent(new InputEvent('input', {inputType: 'insertText', data: q, bubbles: true})); } } \
            \(editorStateJs) \
            const btn = wcSendBtn(); \
            const sendReady = !!btn && !btn.disabled && btn.getAttribute('aria-disabled') !== 'true'; \
            const ok = exact() && editorOk; \
            return JSON.stringify({ok: ok, exact: exact(), editorOk: editorOk, sendReady: sendReady, typed: q.length, composer_len: wcText(ce).length, send_disabled: !sendReady, quill_reachable: quillReachable, quill_len: quillLen, actual: wcText(ce).length, diag: wcDiag()}); })()
            """,
            send: sendScript,
            sendEnter: sendEnterScript,
            confirm: confirmScript,
            extract: "(() => { \(pre) const wcCs = wcCands(); return JSON.stringify({stop: wcStop(), stopStrong: wcStopStrong(), stopBtn: wcStopBtn(), generatingSr: wcGenerating(), \(extractNetJs)emptyPolls: 20, stallPolls: 2147483647, candidates: wcCs, rows: wcRows(), users: wcUsers(), level: wcLevel, anchors: wcAnchors(), diag: wcDiag(), path: location.pathname, href: location.href}); })()",
            health: "(() => { try { \(pre) return JSON.stringify({href: location.href, title: document.title, vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, eds: wcComposer() ? 1 : 0, body: (document.body ? document.body.textContent : '').slice(0, 200)}); } catch (e) { return JSON.stringify({err: '' + e}); } })()")
    }
}
