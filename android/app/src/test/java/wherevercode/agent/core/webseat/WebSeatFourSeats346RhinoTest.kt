package wherevercode.agent.core.webseat

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mozilla.javascript.Context

/**
 * 346 screen-off four-seat fixes, behaviour level: the
 * generated scripts run verbatim in Rhino against a minimal
 * DOM (selector engine + click/focus/event recording below).
 * Doubao/Gemini zero-size send+confirm opt-ins, Gemini Quill
 * re-sync + enter sequence + confirm-retry policy, GPT stop
 * selectors / generating sr / anchors diagnostics, Claude
 * usable-composer pick + degraded focus. Every opt-in has a
 * non-opt-in negative (Grok) so the fixes cannot leak.
 * Fixtures are guessed shapes; real-device probe NOT_RUN.
 */
class WebSeatFourSeats346RhinoTest {

    /** Runs [script] after [bodyJs]; [tailJs] must evaluate to
     * a JSON string and may inspect fixture globals / __r. */
    private fun run(
        bodyJs: String,
        script: String,
        tailJs: String = "JSON.stringify({r: __r})",
    ): JSONObject {
        val cx = Context.enter()
        try {
            cx.languageVersion = Context.VERSION_ES6
            cx.optimizationLevel = -1
            val scope = cx.initStandardObjects()
            val result = cx.evaluateString(
                scope,
                DOM_STUB + "\n" + bodyJs +
                    "\nvar __r = (" + script + ");\n" + tailJs,
                "four-seats-346", 1, null,
            )
            return JSONObject(Context.toString(result))
        } finally {
            Context.exit()
        }
    }

    private fun inner(out: JSONObject): JSONObject =
        JSONObject(out.getString("r"))

    // ---- Doubao sendAnySize / confirmAnyComposer ----

    @Test
    fun doubaoZeroSizeSendButtonClicked() {
        val out = run(
            """
            var btn = el('button',
              {'class': 'bg-dbx-fill-highlight'}, []);
            btn.offsetWidth = 0; btn.offsetHeight = 0;
            document.body = el('body', {}, [btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("doubao").send,
            "JSON.stringify({r: __r, clicks: btn.clicked || 0})",
        )
        assertEquals("clicked", out.getString("r"))
        assertEquals(1, out.getInt("clicks"))
    }

    @Test
    fun doubaoDisabledZeroSizeSendButtonNotPicked() {
        val disabled = run(
            """
            var btn = el('button',
              {'class': 'bg-dbx-fill-highlight'}, []);
            btn.offsetWidth = 0; btn.offsetHeight = 0;
            btn.disabled = true;
            document.body = el('body', {}, [btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("doubao").send,
            "JSON.stringify({r: __r, clicks: btn.clicked || 0})",
        )
        assertEquals("no-send-btn", disabled.getString("r"))
        assertEquals(0, disabled.getInt("clicks"))
        val ariaDisabled = run(
            """
            var btn = el('button',
              {'class': 'bg-dbx-fill-highlight',
               'aria-disabled': 'true'}, []);
            btn.offsetWidth = 0; btn.offsetHeight = 0;
            document.body = el('body', {}, [btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("doubao").send,
            "JSON.stringify({r: __r, clicks: btn.clicked || 0})",
        )
        assertEquals("no-send-btn", ariaDisabled.getString("r"))
        assertEquals(0, ariaDisabled.getInt("clicks"))
    }

    @Test
    fun grokZeroSizeSendButtonClickedDomOnly() {
        // 356: DOM presence counts at zero geometry.
        val out = run(
            """
            var btn = el('button', {'aria-label': 'Submit'}, []);
            btn.offsetWidth = 0; btn.offsetHeight = 0;
            document.body = el('body', {}, [btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("grok").send,
            "JSON.stringify({r: __r, clicks: btn.clicked || 0})",
        )
        assertEquals("clicked", out.getString("r"))
        assertEquals(1, out.getInt("clicks"))
    }

    @Test
    fun doubaoZeroSizeComposerConfirmEmptyAndDraft() {
        val empty = inner(run(
            """
            var ce = el('div',
              {'class': 'ProseMirror',
               'contenteditable': 'true'}, []);
            ce.offsetWidth = 0; ce.offsetHeight = 0;
            document.body = el('body', {}, [ce]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("doubao").confirm,
        ))
        assertTrue(empty.getBoolean("composerPresent"))
        assertTrue(empty.getBoolean("composerEmpty"))
        val draft = inner(run(
            """
            var ce = el('div',
              {'class': 'ProseMirror',
               'contenteditable': 'true'}, ['未发草稿']);
            ce.offsetWidth = 0; ce.offsetHeight = 0;
            document.body = el('body', {}, [ce]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("doubao").confirm,
        ))
        assertTrue(draft.getBoolean("composerPresent"))
        assertFalse(draft.getBoolean("composerEmpty"))
    }

    @Test
    fun grokZeroSizeComposerConfirmPresentDomOnly() {
        // 356: zero-size composer present+empty in DOM.
        val out = inner(run(
            """
            var ce = el('div',
              {'class': 'ProseMirror',
               'contenteditable': 'true'}, []);
            ce.offsetWidth = 0; ce.offsetHeight = 0;
            document.body = el('body', {}, [ce]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("grok").confirm,
        ))
        assertTrue(out.getBoolean("composerPresent"))
        assertTrue(out.getBoolean("composerEmpty"))
    }

    // ---- Gemini send / enter / confirm ----

    private fun geminiBody(draft: String): String = """
        var ce = el('div',
          {'class': 'ql-editor', 'contenteditable': 'true'},
          ['$draft']);
        ce.offsetWidth = 0; ce.offsetHeight = 0;
        var host = el('rich-textarea', {}, [ce]);
        var quill = {text: '', setCalls: [],
          getText: function () { return this.text; },
          setText: function (t, src) {
            this.setCalls.push(t + '|' + src); this.text = t;
          }};
        ce.__quill = quill;
        var btn = el('button',
          {'aria-label': 'Send message'}, []);
        btn.offsetWidth = 0; btn.offsetHeight = 0;
        document.body = el('body', {}, [host, btn]);
        """.trimIndent()

    @Test
    fun geminiZeroSizeSendResyncsQuillAndClicks() {
        val out = run(
            geminiBody("草稿问题"),
            SiteSeatScripts.scriptSet("gemini").send,
            """
            JSON.stringify({r: __r, clicks: btn.clicked || 0,
              setCalls: quill.setCalls,
              ceEvents: ce.events.map(function (e) {
                return e.type; }),
              hostEvents: host.events.map(function (e) {
                return e.type; })})
            """.trimIndent(),
        )
        val sendDiag = inner(out)
        assertEquals("no-send-btn", // 359 first poll: clicked, awaiting evidence
             sendDiag.getString("r"))
        assertTrue(sendDiag.getBoolean("quill_reachable_before"))
        assertTrue(sendDiag.getBoolean("quill_reachable_after"))
        assertTrue(sendDiag.getBoolean("set_text_called"))
        assertTrue(sendDiag.getBoolean("set_text_ok"))
        assertEquals(1, out.getInt("clicks"))
        val setCalls = out.getJSONArray("setCalls")
        assertEquals(1, setCalls.length())
        assertEquals("草稿问题\n|user", setCalls.getString(0))
        assertEquals(
            "input",
            out.getJSONArray("ceEvents").getString(0),
        )
        assertEquals(
            "input",
            out.getJSONArray("hostEvents").getString(0),
        )
        assertEquals(
            "change",
            out.getJSONArray("hostEvents").getString(1),
        )
    }

    @Test
    fun geminiEnterDispatchesKeySequenceOnZeroSizeComposer() {
        val out = run(
            geminiBody("草稿问题"),
            SiteSeatScripts.scriptSet("gemini").sendEnter,
            """
            JSON.stringify({r: __r,
              events: ce.events.map(function (e) {
                return e.type + ':' + e.key + ':' + e.code +
                  ':' + e.keyCode + ':' + e.which + ':' +
                  e.bubbles + ':' + e.cancelable;
              })})
            """.trimIndent(),
        )
        assertEquals("enter", inner(out).getString("r"))
        val events = out.getJSONArray("events")
        assertEquals(3, events.length())
        assertEquals(
            "keydown:Enter:Enter:13:13:true:true",
            events.getString(0),
        )
        assertEquals(
            "keypress:Enter:Enter:13:13:true:true",
            events.getString(1),
        )
        assertEquals(
            "keyup:Enter:Enter:13:13:true:true",
            events.getString(2),
        )
    }

    @Test
    fun geminiZeroSizeComposerConfirmPresent() {
        val out = inner(run(
            geminiBody("草稿问题"),
            SiteSeatScripts.scriptSet("gemini").confirmFor("草稿问题"),
        ))
        assertTrue(out.getBoolean("composerPresent"))
        assertFalse(out.getBoolean("composerEmpty"))
    }

    @Test
    fun geminiQuillOnContainerAncestorResyncsAndClicks() {
        // 351: __quill only on .ql-container ancestor; button
        // disabled until setText (350 shape: tries=10).
        val out = run(
            """
            var ce = el('div',
              {'class': 'ql-editor', 'contenteditable': 'true'},
              ['草稿问题']);
            ce.offsetWidth = 0; ce.offsetHeight = 0;
            var container = el('div',
              {'class': 'ql-container'}, [ce]);
            var host = el('rich-textarea', {}, [container]);
            var btn = el('button',
              {'aria-label': 'Send message'}, []);
            btn.offsetWidth = 0; btn.offsetHeight = 0;
            btn.disabled = true;
            var quill = {text: '', setCalls: [],
              getText: function () { return this.text; },
              setText: function (t, src) {
                this.setCalls.push(t + '|' + src);
                this.text = t; btn.disabled = false;
              }};
            container.__quill = quill;
            document.body = el('body', {}, [host, btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gemini").send,
            """
            JSON.stringify({r: __r, clicks: btn.clicked || 0,
              setCalls: quill.setCalls,
              ceEvents: ce.events.map(function (e) {
                return e.type + ':' + (e.inputType || '') +
                  ':' + (e.data || ''); })})
            """.trimIndent(),
        )
        assertEquals("no-send-btn", // 359 first poll: clicked, awaiting evidence
             inner(out).getString("r"))
        assertTrue(inner(out).getBoolean("set_text_called"))
        assertEquals(1, out.getInt("clicks"))
        assertEquals(1, out.getJSONArray("setCalls").length())
        assertEquals(
            "input:insertText:草稿问题",
            out.getJSONArray("ceEvents").getString(0),
        )
    }

    @Test
    fun geminiEnterResyncsQuillBeforeKeys() {
        val out = run(
            """
            var ce = el('div',
              {'class': 'ql-editor', 'contenteditable': 'true'},
              ['草稿问题']);
            var container = el('div',
              {'class': 'ql-container'}, [ce]);
            var host = el('rich-textarea', {}, [container]);
            var quill = {text: '', setCalls: [],
              getText: function () { return this.text; },
              setText: function (t, src) {
                this.setCalls.push(t);
                ce.events.push({type: 'quill-set'});
              }};
            container.__quill = quill;
            document.body = el('body', {}, [host]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gemini").sendEnter,
            """
            JSON.stringify({r: __r,
              events: ce.events.map(function (e) {
                return e.type; })})
            """.trimIndent(),
        )
        assertEquals("enter", inner(out).getString("r"))
        assertTrue(inner(out).getBoolean("set_text_called"))
        assertEquals(
            "quill-set",
            out.getJSONArray("events").getString(0),
        )
        assertEquals(
            "keydown",
            out.getJSONArray("events").getString(1),
        )
    }

    @Test
    fun geminiNoQuillDisabledButtonNeverForceClicked() {
        val out = run(
            """
            var ce = el('div',
              {'class': 'ql-editor', 'contenteditable': 'true'},
              ['草稿问题']);
            var host = el('rich-textarea', {}, [ce]);
            var btn = el('button',
              {'aria-label': 'Send message'}, []);
            btn.disabled = true;
            document.body = el('body', {}, [host, btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gemini").send,
            "JSON.stringify({r: __r, clicks: btn.clicked || 0})",
        )
        val noQuillDiag = inner(out)
        assertEquals("no-send-btn", noQuillDiag.getString("r"))
        assertFalse(noQuillDiag.getBoolean("quill_reachable_before"))
        assertFalse(noQuillDiag.getBoolean("quill_reachable_after"))
        assertFalse(noQuillDiag.getBoolean("set_text_called"))
        assertEquals(0, out.getInt("clicks"))
        // Non-leak: GPT/Doubao/Grok send has no Quill code.
        for (provider in listOf("gpt", "doubao", "grok")) {
            assertFalse(
                SiteSeatScripts.scriptSet(provider).send
                    .contains("__quill"))
            assertFalse(
                SiteSeatScripts.scriptSet(provider).sendEnter
                    .contains("__quill"))
        }
    }

    @Test
    fun geminiAlreadySyncedQuillDoesNotSetText() {
        // 351: model already equals the DOM draft -> resync
        // must not call setText (it would reset selection /
        // re-render), and the diag says so.
        val out = run(
            """
            var ce = el('div',
              {'class': 'ql-editor', 'contenteditable': 'true'},
              ['草稿问题']);
            var host = el('rich-textarea', {}, [ce]);
            var btn = el('button',
              {'aria-label': 'Send message'}, []);
            var quill = {text: '草稿问题\n', setCalls: [],
              getText: function () { return this.text; },
              setText: function (t, src) {
                this.setCalls.push(t); this.text = t;
              }};
            ce.__quill = quill;
            document.body = el('body', {}, [host, btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gemini").send,
            """
            JSON.stringify({r: __r, clicks: btn.clicked || 0,
              setCalls: quill.setCalls})
            """.trimIndent(),
        )
        val diag = inner(out)
        assertEquals("no-send-btn", // 359 first poll: clicked, awaiting evidence
             diag.getString("r"))
        assertTrue(diag.getBoolean("quill_reachable_before"))
        assertTrue(diag.getBoolean("quill_reachable_after"))
        assertFalse(diag.getBoolean("set_text_called"))
        assertFalse(diag.getBoolean("set_text_ok"))
        assertEquals(0, out.getJSONArray("setCalls").length())
        assertEquals(1, out.getInt("clicks"))
    }

    @Test
    fun geminiVisibleAriaDisabledSendDoesNotShadowFallback() {
        // 355: visible aria-disabled button shadowed the
        // any-size fallback (send_ready=0, click no-op).
        // The usable zero-size button must be clicked.
        val out = run(
            """
            var ce = el('div',
              {'class': 'ql-editor', 'contenteditable': 'true'},
              ['草稿问题']);
            ce.offsetWidth = 0; ce.offsetHeight = 0;
            var host = el('rich-textarea', {}, [ce]);
            var quill = {text: '草稿问题\n',
              getText: function () { return this.text; },
              setText: function (t) { this.text = t; }};
            ce.__quill = quill;
            var decoy = el('button',
              {'aria-label': 'Send message',
               'aria-disabled': 'true'}, []);
            decoy.offsetWidth = 40; decoy.offsetHeight = 40;
            var btn = el('button',
              {'aria-label': 'Send message'}, []);
            btn.offsetWidth = 0; btn.offsetHeight = 0;
            document.body = el('body', {}, [host, decoy, btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gemini").send,
            "JSON.stringify({r: __r, clicks: btn.clicked || 0," +
                " decoyClicks: decoy.clicked || 0})",
        )
        assertEquals("no-send-btn", // 359 first poll: clicked, awaiting evidence
             inner(out).getString("r"))
        assertEquals(1, out.getInt("clicks"))
        assertEquals(0, out.getInt("decoyClicks"))
    }

    @Test
    fun geminiAllAriaDisabledSendNeverForceClicked() {
        // 355 negative: no usable button -> no-send-btn,
        // never force-click an aria-disabled button.
        val out = run(
            """
            var ce = el('div',
              {'class': 'ql-editor', 'contenteditable': 'true'},
              ['草稿问题']);
            var host = el('rich-textarea', {}, [ce]);
            var btn = el('button',
              {'aria-label': 'Send message',
               'aria-disabled': 'true'}, []);
            btn.offsetWidth = 40; btn.offsetHeight = 40;
            document.body = el('body', {}, [host, btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gemini").send,
            "JSON.stringify({r: __r, clicks: btn.clicked || 0})",
        )
        assertEquals("no-send-btn", inner(out).getString("r"))
        assertEquals(0, out.getInt("clicks"))
        // Non-leak: the Gemini picker stays Gemini-only.
        assertTrue(
            SiteSeatScripts.scriptSet("gemini").send
                .contains("wcGeminiSendReady"))
        for (provider in listOf("gpt", "doubao", "grok")) {
            assertFalse(
                SiteSeatScripts.scriptSet(provider).send
                    .contains("wcGeminiSendReady"))
        }
    }

    // Mirror iOS testGeminiHiddenSendDecoysDoNotShadowFallback.
    @Test
    fun geminiHiddenSendDecoysDoNotShadowFallback() {
        // 355r G1: display:none / visibility:hidden /
        // hidden / aria-hidden decoys (sized, so wcVis
        // alone would pick them) must not shadow the
        // usable zero-size non-hidden fallback.
        val out = run(
            """
            var ce = el('div',
              {'class': 'ql-editor', 'contenteditable': 'true'},
              ['草稿问题']);
            ce.offsetWidth = 0; ce.offsetHeight = 0;
            var host = el('rich-textarea', {}, [ce]);
            var quill = {text: '草稿问题\n',
              getText: function () { return this.text; },
              setText: function (t) { this.text = t; }};
            ce.__quill = quill;
            var dDisplay = el('button',
              {'aria-label': 'Send message'}, []);
            dDisplay.offsetWidth = 40;
            dDisplay.offsetHeight = 40;
            dDisplay.style = {display: 'none'};
            var dVis = el('button',
              {'aria-label': 'Send message'}, []);
            dVis.offsetWidth = 40; dVis.offsetHeight = 40;
            dVis.style = {visibility: 'hidden'};
            var dHidden = el('button',
              {'aria-label': 'Send message', 'hidden': ''}, []);
            dHidden.offsetWidth = 40;
            dHidden.offsetHeight = 40;
            var dAria = el('button',
              {'aria-label': 'Send message',
               'aria-hidden': 'true'}, []);
            dAria.offsetWidth = 40; dAria.offsetHeight = 40;
            var btn = el('button',
              {'aria-label': 'Send message'}, []);
            btn.offsetWidth = 0; btn.offsetHeight = 0;
            document.body = el('body', {},
              [host, dDisplay, dVis, dHidden, dAria, btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gemini").send,
            "JSON.stringify({r: __r, clicks: btn.clicked || 0," +
                " decoys: (dDisplay.clicked || 0) +" +
                " (dVis.clicked || 0) +" +
                " (dHidden.clicked || 0) +" +
                " (dAria.clicked || 0)})",
        )
        assertEquals("no-send-btn", // 359 first poll: clicked, awaiting evidence
             inner(out).getString("r"))
        assertEquals(1, out.getInt("clicks"))
        assertEquals(0, out.getInt("decoys"))
    }

    // 356 screen-off DOM-only: zero geometry and blank
    // innerText (rendering throttled) must not hide a
    // composer/send/reply that exists in the DOM with
    // textContent. Mirror iOS
    // testScreenOffDomOnlyZeroSizeStillWorks.
    @Test
    fun screenOffDomOnlyZeroSizeStillWorks() {
        val body = """
            var md = el('div', {'class': 'markdown'},
              ['GPT355-OFF-OK']);
            md.offsetWidth = 0; md.offsetHeight = 0;
            var row = el('div',
              {'data-message-author-role': 'assistant'}, [md]);
            row.offsetWidth = 0; row.offsetHeight = 0;
            var ce = el('div',
              {'id': 'prompt-textarea',
               'contenteditable': 'true'}, []);
            ce.offsetWidth = 0; ce.offsetHeight = 0;
            var btn = el('button',
              {'data-testid': 'send-button'}, []);
            btn.offsetWidth = 0; btn.offsetHeight = 0;
            document.body = el('body', {}, [row, ce, btn]);
            """.trimIndent()
        val gpt = SiteSeatScripts.scriptSet("gpt")
        val probe = inner(run(body, gpt.probe))
        assertTrue(probe.getBoolean("composer"))
        assertTrue(probe.getBoolean("visComposer"))
        val extract = inner(run(body, gpt.extract))
        assertTrue(extract.toString()
            .contains("GPT355-OFF-OK"))
        val send = run(body, gpt.send,
            "JSON.stringify({r: __r, clicks: btn.clicked || 0})")
        assertEquals("clicked", send.getString("r"))
        assertEquals(1, send.getInt("clicks"))
        // Claude composer: zero-size DOM presence counts.
        val claudeBody = """
            var ce = el('div',
              {'class': 'ProseMirror',
               'contenteditable': 'true',
               'aria-label': 'Write a prompt to Claude'}, []);
            ce.offsetWidth = 0; ce.offsetHeight = 0;
            document.body = el('body', {}, [ce]);
            """.trimIndent()
        val claudeProbe = inner(run(
            claudeBody, ClaudeSeatScripts.PROBE))
        assertTrue(claudeProbe.getBoolean("composer"))
        assertTrue(claudeProbe.getBoolean("visComposer"))
    }

    // 356r: computed style + ancestor chain exclude
    // truly hidden (CSS class / ancestor hidden /
    // aria-hidden) while zero-size DOM still counts.
    // Mirror iOS testCssHiddenStopExcludedZeroSizeCounts.
    @Test
    fun cssHiddenStopExcludedZeroSizeCounts() {
        val gpt = SiteSeatScripts.scriptSet("gpt")
        val zeroStop = inner(run(
            """
            var btn = el('button',
              {'data-testid': 'stop-button'}, []);
            btn.offsetWidth = 0; btn.offsetHeight = 0;
            document.body = el('body', {}, [btn]);
            """.trimIndent(),
            gpt.extract,
        ))
        assertTrue(zeroStop.getBoolean("stop"))
        assertTrue(zeroStop.getBoolean("stopBtn"))
        assertTrue(zeroStop.getBoolean("stopStrong"))
        val wraps = listOf(
            "var btn = el('button', " +
                "{'data-testid': 'stop-button'}, []); " +
                "var wrap = el('div', {'hidden': ''}, [btn]); " +
                "document.body = el('body', {}, [wrap]);",
            "var btn = el('button', " +
                "{'data-testid': 'stop-button'}, []); " +
                "var wrap = el('div', " +
                "{'aria-hidden': 'true'}, [btn]); " +
                "document.body = el('body', {}, [wrap]);",
            "var btn = el('button', " +
                "{'data-testid': 'stop-button'}, []); " +
                "var wrap = el('div', " +
                "{'class': 'css-gone'}, [btn]); " +
                "wrap.__computed = {display: 'none', " +
                "visibility: 'visible'}; " +
                "document.body = el('body', {}, [wrap]);",
            "var btn = el('button', " +
                "{'data-testid': 'stop-button'}, []); " +
                "var wrap = el('div', " +
                "{'class': 'css-invis'}, [btn]); " +
                "wrap.__computed = {display: 'block', " +
                "visibility: 'hidden'}; " +
                "document.body = el('body', {}, [wrap]);",
            "var btn = el('button', " +
                "{'data-testid': 'stop-button', " +
                "'class': 'css-gone'}, []); " +
                "btn.__computed = {display: 'none', " +
                "visibility: 'visible'}; " +
                "document.body = el('body', {}, [btn]);",
            "var btn = el('button', " +
                "{'data-testid': 'stop-button', " +
                "'class': 'css-invis'}, []); " +
                "btn.__computed = {display: 'block', " +
                "visibility: 'hidden'}; " +
                "document.body = el('body', {}, [btn]);",
        )
        for ((idx, body) in wraps.withIndex()) {
            val out = inner(run(body, gpt.extract))
            assertFalse("wrap $idx $out",
                out.getBoolean("stop"))
            assertFalse("wrap $idx $out",
                out.getBoolean("stopBtn"))
            assertFalse("wrap $idx $out",
                out.getBoolean("stopStrong"))
        }
        // CSS-hidden composer/send never picked.
        val hiddenBody = """
            var ce = el('div',
              {'id': 'prompt-textarea',
               'contenteditable': 'true',
               'class': 'css-gone'}, []);
            ce.__computed = {display: 'none',
              visibility: 'visible'};
            var btn = el('button',
              {'data-testid': 'send-button',
               'class': 'css-invis'}, []);
            btn.__computed = {display: 'block',
              visibility: 'hidden'};
            document.body = el('body', {}, [ce, btn]);
            """.trimIndent()
        val probe = inner(run(hiddenBody, gpt.probe))
        assertFalse(probe.getBoolean("visComposer"))
        val send = run(hiddenBody, gpt.send,
            "JSON.stringify({r: __r, " +
                "clicks: btn.clicked || 0})")
        assertEquals("no-send-btn", send.getString("r"))
        assertEquals(0, send.getInt("clicks"))
        // Any-size fallback must not click CSS-hidden.
        val doubao = run(
            """
            var btn = el('button',
              {'class': 'bg-dbx-fill-highlight css-gone'},
              []);
            btn.offsetWidth = 0; btn.offsetHeight = 0;
            btn.__computed = {display: 'none',
              visibility: 'visible'};
            document.body = el('body', {}, [btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("doubao").send,
            "JSON.stringify({r: __r, " +
                "clicks: btn.clicked || 0})",
        )
        assertEquals("no-send-btn", doubao.getString("r"))
        assertEquals(0, doubao.getInt("clicks"))
    }

    // 357 diag only: Claude rejection counts per reason
    // (overlap counted under each) + Gemini button
    // inventory/visibility/rAF. Mirror iOS
    // testDiag357ClaudeRejAndGeminiButtons.
    @Test
    fun diag357ClaudeRejAndGeminiButtons() {
        val claude = inner(run(
            """
            function ed(attrs) {
              attrs = attrs || {};
              attrs['contenteditable'] = 'true';
              return el('div', attrs, []);
            }
            var eAd = ed({'aria-disabled': 'true'});
            var eInert = ed({});
            var wInert = el('div', {'inert': ''}, [eInert]);
            var eAh = ed({});
            var wAh = el('div', {'aria-hidden': 'true'}, [eAh]);
            var eHid = ed({'hidden': ''});
            var eId = ed({}); eId.style = {display: 'none'};
            var eIv = ed({});
            eIv.style = {visibility: 'collapse'};
            var eCd = ed({});
            eCd.__computed = {display: 'none',
              visibility: 'visible'};
            var eCv = ed({});
            eCv.__computed = {display: 'block',
              visibility: 'hidden'};
            var eBoth = ed({'aria-disabled': 'true'});
            eBoth.__computed = {display: 'none',
              visibility: 'visible'};
            document.body = el('body', {},
              [eAd, wInert, wAh, eHid, eId, eIv, eCd, eCv,
               eBoth]);
            """.trimIndent(),
            ClaudeSeatScripts.PROBE,
        ))
        assertFalse(claude.getBoolean("composer"))
        assertEquals(9, claude.getInt("edsCount"))
        assertEquals(0, claude.getInt("usableCount"))
        assertEquals(2, claude.getInt("rejAriaDisabled"))
        assertEquals(1, claude.getInt("rejInert"))
        assertEquals(1, claude.getInt("rejAriaHidden"))
        assertEquals(1, claude.getInt("rejHidden"))
        assertEquals(1, claude.getInt("rejInlineDisplay"))
        assertEquals(1, claude.getInt("rejInlineVisibility"))
        assertEquals(2, claude.getInt("rejComputedDisplay"))
        assertEquals(1, claude.getInt("rejComputedVisibility"))
        val parsed = WebSeatSession.parseProbe(claude.toString())
        assertEquals(2, parsed?.rejComputedDisplay)
        assertEquals(
            2, parsed?.claudeRejCounts()
                ?.get("claude_rej_computed_display"))

        val gem = run(
            """
            var requestAnimationFrame = function (cb) { cb(); };
            document.visibilityState = 'hidden';
            document.hidden = true;
            var ce = el('div',
              {'class': 'ql-editor',
               'contenteditable': 'true'}, ['草稿']);
            var host = el('rich-textarea', {}, [ce]);
            var send = el('button',
              {'aria-label': 'Send message'}, []);
            var mic = el('button',
              {'aria-label': 'Use microphone'}, []);
            var dis = el('button', {'type': 'submit'}, []);
            dis.disabled = true;
            var hid = el('button', {'hidden': ''}, []);
            var comp = el('button', {}, []);
            comp.__computed = {display: 'none',
              visibility: 'visible'};
            document.body = el('body', {},
              [host, send, mic, dis, hid, comp]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gemini").send,
            "JSON.stringify({r: __r, rafAfter: " +
                "(window.__wcRaf || {}).count || 0})",
        )
        val diag = inner(gem)
        assertEquals("no-send-btn", // 359 first poll: clicked, awaiting evidence
             diag.getString("r"))
        assertEquals(5, diag.getInt("btn_total"))
        assertEquals(1, diag.getInt("btn_send_label"))
        assertEquals(1, diag.getInt("btn_mic_label"))
        assertEquals(1, diag.getInt("btn_disabled"))
        assertEquals(1, diag.getInt("btn_hidden"))
        assertEquals(1, diag.getInt("btn_computed_hidden"))
        assertEquals(1, diag.getInt("btn_submit"))
        assertEquals(2, diag.getInt("visibility_state"))
        assertEquals(1, diag.getInt("doc_hidden"))
        assertEquals(0, diag.getInt("raf_count"))
        assertEquals(1, gem.getInt("rafAfter"))
        val counts = WebSeatDiagPolicy.parseSendResult(
            diag.toString()).second
        assertEquals(5, counts["btn_total"])
        assertEquals(2, counts["visibility_state"])
    }

    @Test
    fun diag357rGeminiRafKickPageLevelOnce() {
        // 357r B1: kicked latch is page-level. Consecutive
        // wcGeminiBtnDiag calls schedule rAF only once, even
        // after the callback completes; unavailable rAF is a
        // no-op. Mirror iOS
        // testDiag357rGeminiRafKickPageLevelOnce.
        val send = SiteSeatScripts.scriptSet("gemini").send
        fun body(rafJs: String) = """
            $rafJs
            var ce = el('div',
              {'class': 'ql-editor',
               'contenteditable': 'true'}, ['draft']);
            var host = el('rich-textarea', {}, [ce]);
            var btn = el('button',
              {'aria-label': 'Send message'}, []);
            document.body = el('body', {}, [host, btn]);
            """.trimIndent()

        // B1-1: callback stays pending across repeated
        // calls: schedules stay 1, pending 1, count 0, and
        // no second callback is ever registered. After the
        // callback runs, further calls still never schedule.
        val pending = run(
            body(
                "var rafSchedules = 0; var rafCbs = [];" +
                    " var requestAnimationFrame =" +
                    " function (cb) { rafSchedules++;" +
                    " rafCbs.push(cb); };"),
            send,
            "var __r2 = (" + send + ");" +
                " var __r3 = (" + send + ");" +
                " var __r4 = (" + send + ");" +
                " var __mid = rafSchedules;" +
                " var __midCbs = rafCbs.length;" +
                " rafCbs[0]();" +
                " var __r5 = (" + send + ");" +
                " var __r6 = (" + send + ");" +
                " JSON.stringify({r: __r, r2: __r2," +
                " r3: __r3, r4: __r4, r5: __r5, r6: __r6," +
                " midSchedules: __mid," +
                " midCallbacks: __midCbs," +
                " schedules: rafSchedules," +
                " callbacks: rafCbs.length})",
        )
        assertEquals(1, pending.getInt("midSchedules"))
        assertEquals(1, pending.getInt("midCallbacks"))
        assertEquals(1, pending.getInt("schedules"))
        assertEquals(1, pending.getInt("callbacks"))
        val p1 = inner(pending)
        assertEquals(0, p1.getInt("raf_kicked"))
        assertEquals(0, p1.getInt("raf_pending"))
        assertEquals(0, p1.getInt("raf_count"))
        for (key in listOf("r2", "r3", "r4")) {
            val diag = JSONObject(pending.getString(key))
            assertEquals(1, diag.getInt("raf_kicked"))
            assertEquals(1, diag.getInt("raf_pending"))
            assertEquals(0, diag.getInt("raf_count"))
        }
        for (key in listOf("r5", "r6")) {
            val diag = JSONObject(pending.getString(key))
            assertEquals(1, diag.getInt("raf_kicked"))
            assertEquals(0, diag.getInt("raf_pending"))
            assertEquals(1, diag.getInt("raf_count"))
        }
        assertEquals(
            1, WebSeatDiagPolicy.parseSendResult(
                pending.getString("r6")).second["raf_kicked"])

        // Callback completes synchronously on first call.
        val done = run(
            body(
                "var rafSchedules = 0;" +
                    " var requestAnimationFrame =" +
                    " function (cb) { rafSchedules++; cb(); };"),
            send,
            "var __r2 = (" + send + ");" +
                " JSON.stringify({r: __r, r2: __r2," +
                " schedules: rafSchedules})",
        )
        assertEquals(1, done.getInt("schedules"))
        val d2 = JSONObject(done.getString("r2"))
        assertEquals(1, d2.getInt("raf_kicked"))
        assertEquals(0, d2.getInt("raf_pending"))
        assertEquals(1, d2.getInt("raf_count"))

        // rAF unavailable: no throw, never kicked/pending.
        val none = run(
            body("var requestAnimationFrame = undefined;"),
            send,
            "var __r2 = (" + send + ");" +
                " JSON.stringify({r: __r, r2: __r2})",
        )
        for (key in listOf("r", "r2")) {
            val diag = JSONObject(none.getString(key))
            assertEquals("no-send-btn", // 359 first poll: clicked, awaiting evidence
             diag.getString("r"))
            assertEquals(0, diag.getInt("raf_kicked"))
            assertEquals(0, diag.getInt("raf_pending"))
            assertEquals(0, diag.getInt("raf_count"))
        }
    }

    @Test
    fun geminiOnlyHiddenSendNeverForceClicked() {
        // 355r G1 negative: only hidden buttons exist ->
        // no-send-btn, never force-click a hidden button.
        val out = run(
            """
            var ce = el('div',
              {'class': 'ql-editor', 'contenteditable': 'true'},
              ['草稿问题']);
            var host = el('rich-textarea', {}, [ce]);
            var dDisplay = el('button',
              {'aria-label': 'Send message'}, []);
            dDisplay.offsetWidth = 40;
            dDisplay.offsetHeight = 40;
            dDisplay.style = {display: 'none'};
            var dHidden = el('button',
              {'aria-label': 'Send message', 'hidden': ''}, []);
            dHidden.offsetWidth = 40;
            dHidden.offsetHeight = 40;
            var dAria = el('button',
              {'aria-label': 'Send message',
               'aria-hidden': 'true'}, []);
            dAria.offsetWidth = 40; dAria.offsetHeight = 40;
            document.body = el('body', {},
              [host, dDisplay, dHidden, dAria]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gemini").send,
            "JSON.stringify({r: __r, clicks:" +
                " (dDisplay.clicked || 0) +" +
                " (dHidden.clicked || 0) +" +
                " (dAria.clicked || 0)})",
        )
        assertEquals("no-send-btn", inner(out).getString("r"))
        assertEquals(0, out.getInt("clicks"))
        // Non-leak (G2): picker stays in the Gemini Spec.
        assertTrue(
            SiteSeatScripts.scriptSet("gemini").send
                .contains("wcGeminiSendReady"))
        for (provider in
            listOf("gpt", "claude", "doubao", "grok")) {
            assertFalse(
                SiteSeatScripts.scriptSet(provider).send
                    .contains("wcGeminiSendReady"))
        }
    }

    @Test
    fun geminiQuillOnHostSubtreeSiblingResyncs() {
        // 351: __quill hangs on a rich-textarea subtree node
        // that is neither ce nor its ancestor.
        val out = run(
            """
            var ce = el('div',
              {'class': 'ql-editor', 'contenteditable': 'true'},
              ['草稿问题']);
            var wrap = el('div', {'class': 'wrap'}, [ce]);
            var holder = el('div', {'class': 'ql-holder'}, []);
            var host = el('rich-textarea', {}, [wrap, holder]);
            var btn = el('button',
              {'aria-label': 'Send message'}, []);
            btn.disabled = true;
            var quill = {text: '', setCalls: [],
              getText: function () { return this.text; },
              setText: function (t, src) {
                this.setCalls.push(t + '|' + src);
                this.text = t; btn.disabled = false;
              }};
            holder.__quill = quill;
            document.body = el('body', {}, [host, btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gemini").send,
            """
            JSON.stringify({r: __r, clicks: btn.clicked || 0,
              setCalls: quill.setCalls})
            """.trimIndent(),
        )
        val diag = inner(out)
        assertEquals("no-send-btn", // 359 first poll: clicked, awaiting evidence
             diag.getString("r"))
        assertTrue(diag.getBoolean("quill_reachable_before"))
        assertTrue(diag.getBoolean("set_text_called"))
        assertTrue(diag.getBoolean("set_text_ok"))
        assertEquals(1, out.getJSONArray("setCalls").length())
        assertEquals(1, out.getInt("clicks"))
    }

    @Test
    fun geminiInsertReportsQuillDiag() {
        // 351 insert diag: quill_reachable/quill_len/sendReady
        // ride the TYPE result so the next round can tell a
        // Quill-unreachable insert from a disabled send.
        val out = run(
            """
            var ce = el('div',
              {'class': 'ql-editor ql-blank',
               'contenteditable': 'true'}, []);
            var container = el('div',
              {'class': 'ql-container'}, [ce]);
            var host = el('rich-textarea', {}, [container]);
            var btn = el('button',
              {'aria-label': 'Send message'}, []);
            btn.disabled = true;
            var quill = {text: '', setCalls: [],
              getText: function () { return this.text; },
              setText: function (t, src) {
                this.setCalls.push(t + '|' + src);
                this.text = t;
                ce.children = [{nodeValue: '插入问题',
                  parentElement: ce}];
                ce.attrs['class'] = 'ql-editor';
                btn.disabled = false;
              },
              setSelection: function () {}};
            container.__quill = quill;
            document.body = el('body', {}, [host, btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gemini").insert("插入问题"),
            """
            JSON.stringify({r: __r, setCalls: quill.setCalls})
            """.trimIndent(),
        )
        val ins = inner(out)
        assertTrue(ins.getBoolean("ok"))
        assertTrue(ins.getBoolean("exact"))
        assertTrue(ins.getBoolean("editorOk"))
        assertTrue(ins.getBoolean("sendReady"))
        assertTrue(ins.getBoolean("quill_reachable"))
        assertEquals(4, ins.getInt("quill_len"))
        assertEquals(1, out.getJSONArray("setCalls").length())
    }

    @Test
    fun gptMultilineInsertExactFoldsNewlines() {
        // 357 device: multiline ask lands as <p> per line,
        // textContent concatenates with no newline (typed 965
        // vs composer_len 962). exact must fold whitespace.
        val q = "第一行审查\n第二行内容\n第三行结论"
        val out = run(
            """
            var ce = el('div',
              {'id': 'prompt-textarea',
               'contenteditable': 'true'},
              [el('p', {}, ['第一行审查']),
               el('p', {}, ['第二行内容']),
               el('p', {}, ['第三行结论'])]);
            var btn = el('button',
              {'data-testid': 'send-button'}, []);
            document.body = el('body', {}, [ce, btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gpt").insert(q),
        )
        val ins = inner(out)
        assertTrue(ins.getBoolean("exact"))
        assertTrue(ins.getBoolean("ok"))
        // Negative: different non-whitespace text is not exact
        // (insert fallbacks append, still not equal).
        val bad = inner(run(
            """
            var ce = el('div',
              {'class': 'ProseMirror',
               'contenteditable': 'true'},
              [el('p', {}, ['完全不同的草稿'])]);
            document.body = el('body', {}, [ce]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("doubao").insert(q),
        ))
        assertFalse(bad.getBoolean("exact"))
    }

    @Test
    fun diagPolicyHrefClassLastProbeAndHeartbeat() {
        // hrefClass: every class, null probe is -1 (never the
        // previous snapshot's class).
        assertEquals(-1, WebSeatDiagPolicy.hrefClass(null))
        assertEquals(4, WebSeatDiagPolicy.hrefClass(""))
        assertEquals(4, WebSeatDiagPolicy.hrefClass("about:blank"))
        assertEquals(3, WebSeatDiagPolicy.hrefClass(
            "https://claude.ai/app-unavailable-in-region"))
        assertEquals(2, WebSeatDiagPolicy.hrefClass(
            "https://claude.ai/login"))
        assertEquals(1, WebSeatDiagPolicy.hrefClass(
            "https://claude.ai/new"))
        assertEquals(1, WebSeatDiagPolicy.hrefClass(
            "https://claude.com/chat/x"))
        assertEquals(0, WebSeatDiagPolicy.hrefClass(
            "https://example.com/"))
        // lastProbe parse: null/unparseable clears, valid keeps
        // anyComposer apart from usable composer.
        assertEquals(null, WebSeatSession.parseProbe(null))
        assertEquals(null, WebSeatSession.parseProbe("not-json"))
        val parsed = WebSeatSession.parseProbe(
            "{\"href\":\"https://claude.ai/new\"," +
                "\"composer\":false,\"anyComposer\":true," +
                "\"visComposer\":false,\"iw\":0,\"ih\":0}")
        assertEquals(false, parsed?.composer)
        assertEquals(true, parsed?.anyComposer)
        // Heartbeat diag: state change only; age -1 = never.
        assertTrue(WebSeatDiagPolicy.heartbeatShouldRecord(
            null, "ok_unhealthy:false"))
        assertFalse(WebSeatDiagPolicy.heartbeatShouldRecord(
            "ok_unhealthy:false", "ok_unhealthy:false"))
        assertTrue(WebSeatDiagPolicy.heartbeatShouldRecord(
            "ok_unhealthy:false", "fail:false:false:io_exception"))
        assertEquals(-1, WebSeatDiagPolicy.msSinceProbeLogin(0L, 1000L))
        assertEquals(500, WebSeatDiagPolicy.msSinceProbeLogin(500L, 1000L))
        // Send result parse: Gemini JSON, plain legacy, null.
        val gem = WebSeatDiagPolicy.parseSendResult(
            "{\"r\":\"clicked\",\"quill_reachable_before\":true," +
                "\"quill_reachable_after\":true," +
                "\"set_text_called\":true,\"set_text_ok\":false}")
        assertEquals("clicked", gem.first)
        assertEquals(1, gem.second["quill_reachable_before"])
        assertEquals(0, gem.second["set_text_ok"])
        assertEquals("clicked",
            WebSeatDiagPolicy.parseSendResult("clicked").first)
        assertEquals(null, WebSeatDiagPolicy.parseSendResult(null).first)
        assertEquals(1, WebSeatDiagPolicy.sendResultCode("clicked"))
        assertEquals(2, WebSeatDiagPolicy.sendResultCode("no-send-btn"))
        assertEquals(0, WebSeatDiagPolicy.sendResultCode(null))
    }

    @Test
    fun geminiConfirmRetryPolicy() {
        fun retry(
            provider: String = "gemini",
            confirmed: Boolean = false,
            present: Boolean = true,
            empty: Boolean = false,
            attempt: Int = 1,
        ) = WebSeatAskPolicy.geminiConfirmRetry(
            provider, confirmed, present, empty, attempt,
            reliableUnsentEvidence = true)
        // 354 B5: without reliable unsent evidence the
        // legacy gate is fail-closed (production default).
        assertFalse(WebSeatAskPolicy.geminiConfirmRetry(
            "gemini", false, true, false, 1))
        assertTrue(retry(attempt = 1))
        assertTrue(retry(attempt = 2))
        // Exhausted / not started.
        assertFalse(retry(attempt = 0))
        assertFalse(retry(attempt = 3))
        // Already confirmed, or composer empty (may have
        // submitted — duplicate guard), or composer gone.
        assertFalse(retry(confirmed = true))
        assertFalse(retry(empty = true))
        assertFalse(retry(present = false))
        // Gemini only.
        assertFalse(retry(provider = "doubao"))
        assertFalse(retry(provider = "gpt"))
        assertFalse(retry(provider = "grok"))
    }

    // ---- GPT stop / generating / anchors ----

    @Test
    fun gptRevertedTo345StopGeneratingAndAnchors() {
        // 347 widened GPT stop/generating and the short
        // screen-off probe stopped replying; GPT is back to
        // the 345 shape verbatim. The 347-only selector/sr
        // words must not count as generating, threshold is
        // 150 again, and there are no anchors diagnostics.
        val extract = SiteSeatScripts.scriptSet("gpt").extract
        assertFalse(extract.contains("停止流式传输"))
        assertFalse(extract.contains("正在思考"))
        assertFalse(extract.contains("stopRaw"))
        assertFalse(extract.contains("segLensRaw"))
        val out = inner(run(
            """
            var stop = el('button',
              {'aria-label': '停止流式传输'}, []);
            stop.offsetWidth = 0; stop.offsetHeight = 0;
            document.body = el('body', {}, [
              el('div', {'data-message-author-role': 'user'},
                [el('p', {}, ['问题'])]),
              el('div', {'class': 'sr-only'},
                ['ChatGPT 正在思考']),
              stop,
            ]);
            """.trimIndent(),
            extract,
        ))
        assertFalse(out.getBoolean("stop"))
        assertEquals(150, out.getInt("emptyPolls"))
        val anchors = out.getJSONObject("anchors")
        assertFalse(anchors.has("stopRaw"))
        assertFalse(anchors.has("segLensRaw"))
        assertFalse(anchors.has("genSr"))
    }

    @Test
    fun grokAnchorsUnchangedAndEmptyPolls20() {
        // Negative: GPT diagnostics / threshold must not leak.
        val out = inner(run(
            """
            document.body = el('body', {}, [
              el('div', {'class': 'sr-only'},
                ['ChatGPT 正在思考']),
            ]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("grok").extract,
        ))
        assertFalse(out.getBoolean("stop"))
        assertEquals(20, out.getInt("emptyPolls"))
        val anchors = out.getJSONObject("anchors")
        assertFalse(anchors.has("stopRaw"))
        assertFalse(anchors.has("segLensRaw"))
        assertFalse(anchors.has("genSr"))
    }


    // ---- 355 GPT risk circuit / draft clear ----

    private fun gptRiskBody(
        bannerJs: String,
        draft: String,
    ): String = """
        var ce = el('div',
          {'id': 'prompt-textarea',
           'contenteditable': 'true'}, ['$draft']);
        var btn = el('button',
          {'data-testid': 'send-button'}, []);
        $bannerJs
        document.body = el('body', {}, [banner, ce, btn]);
        """.trimIndent()

    private val gptBannerJs =
        "var banner = el('div', {'role': 'alert'}, " +
            "['Unusual activity has been detected. " +
            "Please try again later.']);"

    @Test
    fun gptRiskBannerInsertRefusesAndClearsDraft() {
        val out = run(
            gptRiskBody(gptBannerJs, "草稿残留"),
            SiteSeatScripts.scriptSet("gpt").insert("新问题"),
            "JSON.stringify({r: __r, ceText: ce.innerText, " +
                "clicks: btn.clicked || 0})",
        )
        val ins = inner(out)
        assertFalse(ins.getBoolean("ok"))
        assertEquals("risk-circuit", ins.getString("err"))
        assertTrue(ins.getBoolean("risk"))
        assertTrue(ins.getBoolean("draft_cleared"))
        assertEquals(0, ins.getInt("composer_len"))
        assertEquals("", out.getString("ceText"))
        assertEquals(0, out.getInt("clicks"))
    }

    @Test
    fun gptRiskSendEnterRefuseAndLatchNoBlindRetry() {
        val set = SiteSeatScripts.scriptSet("gpt")
        val sendOut = run(
            gptRiskBody(gptBannerJs, "待发问题"),
            set.send,
            "JSON.stringify({r: __r, " +
                "clicks: btn.clicked || 0, " +
                "ceText: ce.innerText})",
        )
        assertEquals("risk-circuit", sendOut.getString("r"))
        assertEquals(0, sendOut.getInt("clicks"))
        assertEquals("", sendOut.getString("ceText"))
        val enterOut = run(
            gptRiskBody(gptBannerJs, "待发问题"),
            set.sendEnter,
            "JSON.stringify({r: __r, " +
                "clicks: btn.clicked || 0, " +
                "ceText: ce.innerText, " +
                "keys: ce.events.filter(function (ev) { " +
                "return ev.type === 'keydown'; }).length})",
        )
        assertEquals("risk-circuit", enterOut.getString("r"))
        assertEquals(0, enterOut.getInt("clicks"))
        assertEquals(0, enterOut.getInt("keys"))
        assertEquals("", enterOut.getString("ceText"))
        // Banner gone but page-local latch (10 min) fresh: engine
        // retries still refuse, never a blind send.
        val latchedOut = run(
            gptRiskBody(
                "var banner = el('div', {}, []); " +
                    "window.__wcRiskCircuitAt = Date.now();",
                "待发问题"),
            set.send,
            "JSON.stringify({r: __r, " +
                "clicks: btn.clicked || 0, " +
                "ceText: ce.innerText})",
        )
        assertEquals("risk-circuit", latchedOut.getString("r"))
        assertEquals(0, latchedOut.getInt("clicks"))
        assertEquals("", latchedOut.getString("ceText"))
    }

    @Test
    fun gptRiskConfirmClearedComposerIsNotSentEvidence() {
        val out = inner(run(
            gptRiskBody(gptBannerJs, ""),
            SiteSeatScripts.scriptSet("gpt").confirm,
        ))
        assertTrue(out.getBoolean("risk"))
        assertTrue(out.getBoolean("composerPresent"))
        // Empty only because the breaker cleared it: must not
        // confirm as sent on composerEmpty alone.
        assertFalse(out.getBoolean("composerEmpty"))
        val probe = inner(run(
            gptRiskBody(gptBannerJs, ""),
            SiteSeatScripts.scriptSet("gpt").probe,
        ))
        assertTrue(probe.getBoolean("risk"))
        val extract = inner(run(
            gptRiskBody(gptBannerJs, ""),
            SiteSeatScripts.scriptSet("gpt").extract,
        ))
        assertTrue(extract.getBoolean("risk"))
    }

    @Test
    fun gptInsertClearsResidualDraftBeforeTyping() {
        val out = run(
            gptRiskBody(
                "var banner = el('div', {}, []);", "旧草稿残留"),
            SiteSeatScripts.scriptSet("gpt").insert("新问题"),
            "JSON.stringify({r: __r, ceText: ce.innerText})",
        )
        val ins = inner(out)
        assertTrue(ins.getBoolean("ok"))
        assertTrue(ins.getBoolean("exact"))
        assertFalse(ins.getBoolean("risk"))
        // Cleared first: question replaces, never appends.
        assertEquals("新问题", out.getString("ceText"))
    }

    @Test
    fun gptConversationOrHiddenBannerDoesNotTrip() {
        // Discussion text inside an assistant row is not a
        // risk banner; a hidden alert is not either.
        val rowOut = run(
            """
            var row = el('div',
              {'data-message-author-role': 'assistant'},
              [el('p', {}, ['Unusual activity 是什么'])]);
            var ce = el('div',
              {'id': 'prompt-textarea',
               'contenteditable': 'true'}, []);
            var btn = el('button',
              {'data-testid': 'send-button'}, []);
            document.body = el('body', {}, [row, ce, btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gpt").insert("继续问"),
        )
        val rowIns = inner(rowOut)
        assertTrue(rowIns.getBoolean("ok"))
        assertFalse(rowIns.getBoolean("risk"))
        val hiddenOut = run(
            gptRiskBody(
                "var banner = el('div', " +
                    "{'role': 'alert', 'hidden': ''}, " +
                    "['Unusual activity detected']);",
                ""),
            SiteSeatScripts.scriptSet("gpt").insert("继续问"),
        )
        val hiddenIns = inner(hiddenOut)
        assertTrue(hiddenIns.getBoolean("ok"))
        assertFalse(hiddenIns.getBoolean("risk"))
    }

    @Test
    fun gptHiddenAncestorBannerDoesNotTrip() {
        // 355 rework: banner itself visible but an ancestor
        // hides it (display/visibility/hidden/aria-hidden):
        // no circuit, draft kept, normal send still clicks.
        val wraps = listOf(
            "var inner = el('div', {'role': 'alert'}, " +
                "['Unusual activity detected']); " +
                "var banner = el('div', {}, [inner]); " +
                "banner.style = {display: 'none'};",
            "var inner = el('div', {'role': 'alert'}, " +
                "['Unusual activity detected']); " +
                "var banner = el('div', {}, [inner]); " +
                "banner.style = {visibility: 'hidden'};",
            "var inner = el('div', {'role': 'alert'}, " +
                "['Unusual activity detected']); " +
                "var banner = el('div', {'hidden': ''}, [inner]);",
            "var inner = el('div', {'role': 'alert'}, " +
                "['Unusual activity detected']); " +
                "var banner = el('div', " +
                "{'aria-hidden': 'true'}, [inner]);",
        )
        for ((idx, wrap) in wraps.withIndex()) {
            val probe = inner(run(
                gptRiskBody(wrap, "用户草稿"),
                SiteSeatScripts.scriptSet("gpt").probe,
            ))
            assertFalse("wrap $idx $probe", probe.getBoolean("risk"))
            val out = run(
                gptRiskBody(wrap, "用户草稿"),
                SiteSeatScripts.scriptSet("gpt").send,
                "JSON.stringify({r: __r, " +
                    "clicks: btn.clicked || 0, " +
                    "ceText: ce.innerText})",
            )
            assertEquals("clicked", out.getString("r"))
            assertEquals(1, out.getInt("clicks"))
            assertEquals("用户草稿", out.getString("ceText"))
        }
    }

    @Test
    fun riskCircuitDoesNotLeakToOtherSeats() {
        for (provider in listOf(
            "grok", "gemini", "doubao", "claude")) {
            val set = SiteSeatScripts.scriptSet(provider)
            for (script in listOf(
                set.probe, set.insert("问题"), set.send,
                set.sendEnter, set.confirm, set.extract)) {
                assertFalse(provider, script.contains("wcRisk"))
                assertFalse(
                    provider, script.contains("risk-circuit"))
            }
        }
        // Grok send still clicks with the same banner text.
        val out = run(
            """
            var banner = el('div', {'role': 'alert'},
              ['Unusual activity has been detected.']);
            var btn = el('button', {'aria-label': 'Submit'}, []);
            document.body = el('body', {}, [banner, btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("grok").send,
            "JSON.stringify({r: __r, clicks: btn.clicked || 0})",
        )
        assertEquals("clicked", out.getString("r"))
        assertEquals(1, out.getInt("clicks"))
    }

    // ---- Claude usable-composer pick / degraded focus ----

    private fun claudeBody(extra: String = ""): String = """
        var hidden = el('div',
          {'contenteditable': 'true',
           'aria-hidden': 'true'}, []);
        var comp = el('div',
          {'class': 'ProseMirror',
           'contenteditable': 'true',
           'aria-label': 'Write your prompt to Claude'}, []);
        document.body = el('body', {}, [hidden, comp]);
        $extra
        """.trimIndent()

    @Test
    fun claudeFocusPicksVisibleComposerPastHiddenFirst() {
        val out = run(
            claudeBody("document.__hasFocus = false;"),
            ClaudeSeatScripts.FOCUS_PROBE,
            """
            JSON.stringify({r: __r,
              activeIsComp: document.activeElement === comp,
              activeIsHidden: document.activeElement === hidden})
            """.trimIndent(),
        )
        val r = inner(out)
        assertTrue(r.getBoolean("ok"))
        assertTrue(r.getBoolean("stuck"))
        assertFalse(r.getBoolean("degraded"))
        assertFalse(r.getBoolean("docFocus"))
        assertEquals(2, r.getInt("eds"))
        assertEquals(1, r.getInt("vis"))
        assertTrue(out.getBoolean("activeIsComp"))
        assertFalse(out.getBoolean("activeIsHidden"))
    }

    @Test
    fun claudeFocusZeroSizeNotStuckScreenOffDegradedOk() {
        val out = inner(run(
            """
            var comp = el('div',
              {'class': 'ProseMirror',
               'contenteditable': 'true'}, []);
            comp.offsetWidth = 0; comp.offsetHeight = 0;
            comp.__noStick = true;
            document.body = el('body', {}, [comp]);
            document.__hasFocus = false;
            """.trimIndent(),
            ClaudeSeatScripts.FOCUS_PROBE,
        ))
        assertTrue(out.getBoolean("ok"))
        assertFalse(out.getBoolean("stuck"))
        assertTrue(out.getBoolean("degraded"))
        assertFalse(out.getBoolean("docFocus"))
        assertEquals(1, out.getInt("eds"))
        assertEquals(1, out.getInt("vis"))
    }

    @Test
    fun claudeFocusNotStuckWithDocumentFocusFails() {
        val out = inner(run(
            """
            var comp = el('div',
              {'class': 'ProseMirror',
               'contenteditable': 'true'}, []);
            comp.__noStick = true;
            document.body = el('body', {}, [comp]);
            """.trimIndent(),
            ClaudeSeatScripts.FOCUS_PROBE,
        ))
        assertFalse(out.getBoolean("ok"))
        assertFalse(out.getBoolean("stuck"))
        assertFalse(out.getBoolean("degraded"))
        assertTrue(out.getBoolean("docFocus"))
    }

    @Test
    fun claudeFocusOnlyHiddenComposerFails() {
        val out = inner(run(
            """
            var hidden = el('div',
              {'contenteditable': 'true',
               'aria-hidden': 'true'}, []);
            document.body = el('body', {}, [hidden]);
            document.__hasFocus = false;
            """.trimIndent(),
            ClaudeSeatScripts.FOCUS_PROBE,
        ))
        assertFalse(out.getBoolean("ok"))
        assertEquals("no-usable-ce", out.getString("err"))
        assertEquals(1, out.getInt("eds"))
        assertEquals(0, out.getInt("vis"))
    }

    @Test
    fun claudeInsertLandsInComposerNotHidden() {
        val out = run(
            claudeBody(),
            ClaudeSeatScripts.insert("你好Claude346"),
            """
            JSON.stringify({r: __r,
              compText: comp.innerText,
              hiddenText: hidden.innerText})
            """.trimIndent(),
        )
        assertTrue(inner(out).getBoolean("ok"))
        assertTrue(out.getString("compText").contains("你好Claude346"))
        assertEquals("", out.getString("hiddenText"))
    }

    @Test
    fun claudeProbeUsesUsablePick() {
        val both = inner(run(
            claudeBody(),
            ClaudeSeatScripts.PROBE,
        ))
        assertTrue(both.getBoolean("composer"))
        assertTrue(both.getBoolean("visComposer"))
        val hiddenOnly = inner(run(
            """
            var hidden = el('div',
              {'contenteditable': 'true',
               'aria-hidden': 'true'}, []);
            document.body = el('body', {}, [hidden]);
            """.trimIndent(),
            ClaudeSeatScripts.PROBE,
        ))
        assertFalse(hiddenOnly.getBoolean("composer"))
        assertFalse(hiddenOnly.getBoolean("visComposer"))
        // 351: login evidence separated from typing usability.
        assertTrue(hiddenOnly.getBoolean("anyComposer"))
    }

    // ---- 352 Gemini confirm evidence ----

    @Test
    fun geminiConfirmUserNodeMatchAndGenerating() {
        val out = inner(run(
            """
            var ce = el('div',
              {'class': 'ql-editor ql-blank',
               'contenteditable': 'true'}, ['\u200b\u00a0']);
            ce.offsetWidth = 0; ce.offsetHeight = 0;
            var host = el('rich-textarea', {}, [ce]);
            var uq = el('user-query', {}, ['352问题甲']);
            var stop = el('button',
              {'aria-label': 'Stop response'}, []);
            stop.offsetWidth = 0; stop.offsetHeight = 0;
            document.body = el('body', {}, [uq, host, stop]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gemini")
                .confirmFor("352问题甲"),
        ))
        // Normalized empty: ql-blank + zero-width/nbsp only.
        assertTrue(out.getBoolean("composerEmpty"))
        assertTrue(out.getBoolean("qlBlank"))
        assertEquals(0, out.getInt("composerLenNorm"))
        assertTrue(out.getBoolean("userMatch"))
        assertTrue(out.getBoolean("generating"))
        assertEquals(1, out.getInt("users"))
    }

    @Test
    fun geminiConfirmDraftNotEmptyNoMatch() {
        val out = inner(run(
            geminiBody("还没发出的草稿"),
            SiteSeatScripts.scriptSet("gemini")
                .confirmFor("还没发出的草稿"),
        ))
        assertFalse(out.getBoolean("composerEmpty"))
        assertFalse(out.getBoolean("qlBlank"))
        assertFalse(out.getBoolean("userMatch"))
        assertFalse(out.getBoolean("generating"))
    }

    @Test
    fun geminiConfirmPolicyStateMachine() {
        fun decide(
            users: Int = 0, match: Boolean = false,
            generating: Boolean = false,
            empty: Boolean = false,
            exhausted: Boolean = false,
        ) = GeminiConfirmPolicy.decide(
            beforeUsers = 0, users = users, userMatch = match,
            generating = generating, composerPresent = true,
            composerEmptyNorm = empty,
            pollsExhausted = exhausted)
        // Strong: new user node carrying the prompt.
        assertEquals(
            GeminiConfirmPolicy.State.SENT_CONFIRMED,
            decide(users = 1, match = true))
        // Match without growth (old identical question) is
        // not strong evidence.
        assertEquals(
            GeminiConfirmPolicy.State.SENT_UNCERTAIN,
            decide(users = 0, match = true))
        // Auxiliary signals never confirm alone.
        for (aux in listOf(
            decide(generating = true),
            decide(empty = true),
            decide(generating = true, empty = true),
        )) {
            assertEquals(
                GeminiConfirmPolicy.State.SENT_UNCERTAIN, aux)
        }
        // Exhausted + generating is uncertain, not failed.
        assertEquals(
            GeminiConfirmPolicy.State.SENT_UNCERTAIN,
            decide(generating = true, exhausted = true))
        // 354r3: exhausted + draft present + no growth is
        // uncertain without reliable unsent evidence
        // (hook-invisible send cannot be excluded); only
        // reliable evidence yields the resendable state.
        val noEvidence = decide(exhausted = true)
        assertEquals(
            GeminiConfirmPolicy.State.SENT_UNCERTAIN,
            noEvidence)
        assertFalse(GeminiConfirmPolicy.mayResend(noEvidence))
        val failed = GeminiConfirmPolicy.decide(
            beforeUsers = 0, users = 0, userMatch = false,
            generating = false, composerPresent = true,
            composerEmptyNorm = false, pollsExhausted = true,
            reliableUnsentEvidence = true)
        assertEquals(
            GeminiConfirmPolicy.State.SUBMIT_FAILED, failed)
        assertTrue(GeminiConfirmPolicy.mayResend(failed))
        // Exhausted + empty/grown = uncertain, never resend.
        val uncertain = decide(empty = true, exhausted = true)
        assertEquals(
            GeminiConfirmPolicy.State.SENT_UNCERTAIN, uncertain)
        assertFalse(GeminiConfirmPolicy.mayResend(uncertain))
        assertFalse(GeminiConfirmPolicy.mayResend(
            decide(users = 1, exhausted = true)))
    }

    @Test
    fun geminiRetryRechecksUsersMatchGenerating() {
        fun retry(
            users: Int = 0, match: Boolean = false,
            generating: Boolean = false,
        ) = WebSeatAskPolicy.geminiConfirmRetry(
            providerId = "gemini", confirmed = false,
            composerPresent = true, composerEmpty = false,
            attempt = 1, users = users, beforeUsers = 0,
            userMatch = match, generating = generating,
            reliableUnsentEvidence = true)
        assertTrue(retry())
        assertFalse(retry(users = 1))
        assertFalse(retry(match = true))
        assertFalse(retry(generating = true))
    }

    // ---- 352 Claude login three-state ----

    @Test
    fun claudeHiddenComposerIsLoggedInNotLogout() {
        // 351 shape: any=1 usable=0 vis=0 inner nonzero.
        val v = ClaudeLoginPolicy.classify(
            href = "https://claude.ai/new",
            anyComposer = true, visibleComposer = false,
            loginForm = false, challenge = false,
            readyState = "complete",
            innerWidth = 392, innerHeight = 872)
        assertEquals(ClaudeLoginPolicy.State.LOGGED_IN, v.state)
        assertEquals(
            ClaudeLoginPolicy.Reason.COMPOSER_HIDDEN, v.reason)
        assertFalse(v.strongNegative)
    }

    @Test
    fun claudeLoginFormAndUrlAreLoggedOut() {
        val form = ClaudeLoginPolicy.classify(
            href = "https://claude.ai/new",
            anyComposer = false, visibleComposer = false,
            loginForm = true, challenge = false,
            readyState = "complete",
            innerWidth = 392, innerHeight = 872)
        assertEquals(
            ClaudeLoginPolicy.State.LOGGED_OUT, form.state)
        assertTrue(form.strongNegative)
        val url = ClaudeLoginPolicy.classify(
            href = "https://claude.ai/login",
            anyComposer = true, visibleComposer = true,
            loginForm = false, challenge = false,
            readyState = "complete",
            innerWidth = 392, innerHeight = 872)
        assertEquals(
            ClaudeLoginPolicy.State.LOGGED_OUT, url.state)
    }

    @Test
    fun claudeUnknownNeverClearsPrevious() {
        val probeNull = ClaudeLoginPolicy.classify(
            href = null, anyComposer = false,
            visibleComposer = false, loginForm = false,
            challenge = false, readyState = "",
            innerWidth = 0, innerHeight = 0)
        assertEquals(
            ClaudeLoginPolicy.State.UNKNOWN, probeNull.state)
        assertEquals(
            ClaudeLoginPolicy.Reason.PROBE_NULL,
            probeNull.reason)
        assertEquals(
            ClaudeLoginPolicy.State.LOGGED_IN,
            ClaudeLoginPolicy.merge(
                ClaudeLoginPolicy.State.LOGGED_IN,
                probeNull.state))
        // Challenge widget + hidden composer coexisting is
        // not a strong negative: the hidden composer is
        // LOGGED_IN evidence on the Claude site.
        val challenge = ClaudeLoginPolicy.classify(
            href = "https://claude.ai/new",
            anyComposer = true, visibleComposer = false,
            loginForm = false, challenge = true,
            readyState = "complete",
            innerWidth = 392, innerHeight = 872)
        assertEquals(
            ClaudeLoginPolicy.State.LOGGED_IN, challenge.state)
        assertEquals(
            ClaudeLoginPolicy.Reason.COMPOSER_HIDDEN,
            challenge.reason)
        assertFalse(challenge.strongNegative)
        val loading = ClaudeLoginPolicy.classify(
            href = "https://claude.ai/new",
            anyComposer = false, visibleComposer = false,
            loginForm = false, challenge = false,
            readyState = "loading",
            innerWidth = 392, innerHeight = 872)
        assertEquals(
            ClaudeLoginPolicy.Reason.PAGE_LOADING,
            loading.reason)
    }

    @Test
    fun claudeProbeReportsLoginEvidence() {
        val hiddenOnly = inner(run(
            """
            var hidden = el('div',
              {'contenteditable': 'true',
               'aria-hidden': 'true'}, []);
            document.body = el('body', {}, [hidden]);
            """.trimIndent(),
            ClaudeSeatScripts.PROBE,
        ))
        assertTrue(hiddenOnly.getBoolean("anyComposer"))
        assertFalse(hiddenOnly.getBoolean("loginForm"))
        assertFalse(hiddenOnly.getBoolean("challenge"))
        assertEquals(
            "complete", hiddenOnly.getString("readyState"))
        val login = inner(run(
            """
            var pw = el('input', {'type': 'password'}, []);
            document.body = el('body', {}, [pw]);
            """.trimIndent(),
            ClaudeSeatScripts.PROBE,
        ))
        assertTrue(login.getBoolean("loginForm"))
        assertFalse(login.getBoolean("anyComposer"))
    }


    // ---- 355 Claude limit page vs invisible composer ----
    // (CI: Android compile/unit must really run on this head)

    @Test
    fun claudeLimitPageDistinctFromInvisibleComposer() {
        fun classify(
            href: String = "https://claude.ai/new",
            any: Boolean = true, visible: Boolean = false,
            form: Boolean = false, limit: Boolean = false,
        ) = ClaudeLoginPolicy.classify(
            href = href, anyComposer = any,
            visibleComposer = visible, loginForm = form,
            challenge = false, readyState = "complete",
            innerWidth = 392, innerHeight = 872,
            limitPage = limit)
        // any_composer=1 vis=0 + limit notice: UNKNOWN
        // LIMIT_PAGE, never LOGGED_OUT, never a quota
        // verdict, not a strong negative; merge keeps the
        // previous known LOGGED_IN.
        val limit = classify(limit = true)
        assertEquals(ClaudeLoginPolicy.State.UNKNOWN, limit.state)
        assertEquals(
            ClaudeLoginPolicy.Reason.LIMIT_PAGE, limit.reason)
        assertEquals(12, limit.reason.code)
        assertFalse(limit.strongNegative)
        assertEquals(
            ClaudeLoginPolicy.State.LOGGED_IN,
            ClaudeLoginPolicy.merge(
                ClaudeLoginPolicy.State.LOGGED_IN, limit.state))
        // Visible composer beside a limit notice is not ready.
        assertEquals(
            ClaudeLoginPolicy.Reason.LIMIT_PAGE,
            classify(visible = true, limit = true).reason)
        // Login form still wins over a limit notice.
        val form = classify(form = true, limit = true)
        assertEquals(
            ClaudeLoginPolicy.State.LOGGED_OUT, form.state)
        assertTrue(form.strongNegative)
        // Usage/upgrade path counts without the probe flag;
        // a chat path merely containing the word does not.
        assertEquals(
            ClaudeLoginPolicy.Reason.LIMIT_PAGE,
            classify(
                href = "https://claude.ai/settings/usage").reason)
        val chat = classify(
            href = "https://claude.ai/chat/upgrade-notes")
        assertEquals(ClaudeLoginPolicy.State.LOGGED_IN, chat.state)
        assertEquals(
            ClaudeLoginPolicy.Reason.COMPOSER_HIDDEN, chat.reason)
        // Off-site limit text never counts as Claude limit.
        val off = classify(
            href = "https://example.com/new", limit = true)
        assertEquals(
            ClaudeLoginPolicy.Reason.OFF_SITE, off.reason)
        // No limit notice: invisible composer stays the
        // 352 LOGGED_IN/COMPOSER_HIDDEN verdict.
        val hidden = classify()
        assertEquals(
            ClaudeLoginPolicy.State.LOGGED_IN, hidden.state)
        assertEquals(
            ClaudeLoginPolicy.Reason.COMPOSER_HIDDEN,
            hidden.reason)
    }

    @Test
    fun claudeProbeReportsLimitPageOnlyForVisibleNotice() {
        val limit = inner(run(
            """
            var hidden = el('div',
              {'contenteditable': 'true',
               'aria-hidden': 'true'}, []);
            var alert = el('div', {'role': 'alert'},
              ["You've hit your usage limit. " +
               "Your limit will reset at 3 PM."]);
            document.body = el('body', {}, [hidden, alert]);
            """.trimIndent(),
            ClaudeSeatScripts.PROBE,
        ))
        // 351 shape preserved in diag fields, plus limit.
        assertTrue(limit.getBoolean("anyComposer"))
        assertFalse(limit.getBoolean("visComposer"))
        assertTrue(limit.getBoolean("limitPage"))
        // Probe -> policy chain: UNKNOWN/LIMIT_PAGE.
        val verdict = ClaudeLoginPolicy.classify(
            href = "https://claude.ai/new",
            anyComposer = limit.getBoolean("anyComposer"),
            visibleComposer = limit.getBoolean("visComposer"),
            loginForm = limit.getBoolean("loginForm"),
            challenge = limit.getBoolean("challenge"),
            readyState = limit.getString("readyState"),
            innerWidth = 392, innerHeight = 872,
            limitPage = limit.getBoolean("limitPage"))
        assertEquals(
            ClaudeLoginPolicy.State.UNKNOWN, verdict.state)
        assertEquals(
            ClaudeLoginPolicy.Reason.LIMIT_PAGE, verdict.reason)
        // Negative: limit words inside a message row are
        // conversation content, not a limit page.
        val row = inner(run(
            """
            var hidden = el('div',
              {'contenteditable': 'true',
               'aria-hidden': 'true'}, []);
            var msg = el('div',
              {'data-testid': 'assistant-message'},
              ["You have hit your usage limit, he said."]);
            document.body = el('body', {}, [hidden, msg]);
            """.trimIndent(),
            ClaudeSeatScripts.PROBE,
        ))
        assertFalse(row.getBoolean("limitPage"))
        // Negative: a hidden alert does not count, and an
        // approaching-limit warning does not block.
        val hiddenAlert = inner(run(
            """
            var alert = el('div', {'role': 'alert', 'hidden': ''},
              ["You've hit your usage limit."]);
            document.body = el('body', {}, [alert]);
            """.trimIndent(),
            ClaudeSeatScripts.PROBE,
        ))
        assertFalse(hiddenAlert.getBoolean("limitPage"))
        val approaching = inner(run(
            """
            var alert = el('div', {'role': 'alert'},
              ["You are approaching your usage limit."]);
            document.body = el('body', {}, [alert]);
            """.trimIndent(),
            ClaudeSeatScripts.PROBE,
        ))
        assertFalse(approaching.getBoolean("limitPage"))
        // Negative: limit detection must not leak to Grok.
        assertFalse(
            SiteSeatScripts.scriptSet("grok").probe
                .contains("limitPage"))
    }

    @Test
    fun wakeScriptRestores351SharedDefault() {
        val out = run(
            "document.hidden = true;",
            WEB_SEAT_WAKE_SCRIPT,
            """
            var stopped = 0;
            var ev = {type: 'visibilitychange',
              stopImmediatePropagation: function () {
                stopped += 1; }};
            document.dispatchEvent(ev);
            JSON.stringify({r: __r, hidden: document.hidden,
              vis: document.visibilityState,
              listeners: document.__listeners.length,
              stopped: stopped})
            """.trimIndent(),
        )
        assertEquals("woke", out.getString("r"))
        assertFalse(out.getBoolean("hidden"))
        assertEquals("visible", out.getString("vis"))
        // 351 shared default: no capture interceptor, the
        // synthetic event is never swallowed.
        assertEquals(0, out.getInt("listeners"))
        assertEquals(0, out.getInt("stopped"))
        assertFalse(WEB_SEAT_WAKE_SCRIPT.contains("__wcVisHold"))
        assertFalse(
            WEB_SEAT_WAKE_SCRIPT.contains("addEventListener"))
    }

    @Test
    fun geminiConfirmSlicesHistoryAndQlBlankDraft() {
        // History same-prefix node before beforeUsers must
        // not match; draft text with lagging ql-blank is
        // not empty (AND, not OR).
        val out = inner(run(
            """
            var ce = el('div',
              {'class': 'ql-editor ql-blank',
               'contenteditable': 'true'}, ['还没发出的草稿']);
            var host = el('rich-textarea', {}, [ce]);
            var old = el('user-query', {}, ['352问题甲']);
            document.body = el('body', {}, [old, host]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("gemini")
                .confirmFor("352问题甲", beforeUsers = 1),
        ))
        assertFalse(out.getBoolean("userMatch"))
        assertTrue(out.getBoolean("qlBlank"))
        assertFalse(out.getBoolean("composerEmpty"))
    }

    @Test
    fun claudeVisibleLoginFormBeatsVisibleComposer() {
        // GPT B2: visible login form is highest priority —
        // visibleComposer + loginForm + challenge is
        // LOGGED_OUT, never LOGGED_IN.
        val v = ClaudeLoginPolicy.classify(
            href = "https://claude.ai/new",
            anyComposer = true, visibleComposer = true,
            loginForm = true, challenge = true,
            readyState = "complete",
            innerWidth = 392, innerHeight = 872)
        assertEquals(ClaudeLoginPolicy.State.LOGGED_OUT, v.state)
        assertEquals(
            ClaudeLoginPolicy.Reason.LOGIN_FORM, v.reason)
        // Visible composer + challenge, no login form:
        // still LOGGED_IN (resident widget is not logout).
        val resident = ClaudeLoginPolicy.classify(
            href = "https://claude.ai/new",
            anyComposer = true, visibleComposer = true,
            loginForm = false, challenge = true,
            readyState = "complete",
            innerWidth = 392, innerHeight = 872)
        assertEquals(
            ClaudeLoginPolicy.State.LOGGED_IN, resident.state)
        // Stale UNKNOWN merge expires.
        assertEquals(
            ClaudeLoginPolicy.State.UNKNOWN,
            ClaudeLoginPolicy.merge(
                ClaudeLoginPolicy.State.LOGGED_IN,
                ClaudeLoginPolicy.State.UNKNOWN,
                previousAgeMs =
                    ClaudeLoginPolicy.UNKNOWN_STALE_MS + 1))
    }

    @Test
    fun askWindowLockRenewalHardCap() {
        assertTrue(AskKeepAlivePolicy.mayRenew(0))
        assertTrue(AskKeepAlivePolicy.mayRenew(
            AskKeepAlivePolicy.ASK_WINDOW_LOCK_MAX_MS - 1))
        assertFalse(AskKeepAlivePolicy.mayRenew(
            AskKeepAlivePolicy.ASK_WINDOW_LOCK_MAX_MS))
    }

    @Test
    fun nonGeminiScriptsHaveNoGeminiConfirmEvidence() {
        // Negative: GPT/Doubao/Grok confirm must not carry
        // Gemini user-match/Quill evidence.
        for (provider in listOf("gpt", "doubao", "grok")) {
            val confirm = SiteSeatScripts
                .scriptSet(provider).confirm
            assertFalse(provider, confirm.contains("userMatch"))
            assertFalse(provider, confirm.contains("__quill"))
            assertFalse(
                provider, confirm.contains("__WC_QUESTION_JSON__"))
        }
    }

    // ---- 352 rework: Gemini confirm loop (fake host) ----

    private fun confirmSnap(
        present: Boolean = true,
        empty: Boolean = false,
        users: Int = 0,
        match: Boolean = false,
        generating: Boolean = false,
    ): String =
        "{\"composerPresent\":$present," +
            "\"composerEmpty\":$empty,\"users\":$users," +
            "\"userMatch\":$match,\"generating\":$generating," +
            "\"qlBlank\":$empty}"

    private class FakeConfirmHost(
        script: List<String?>,
    ) {
        private val queue = script.toMutableList()
        var evals = 0
        val resendAttempts = mutableListOf<Int>()
        val evalConfirm: suspend () -> String? = {
            evals += 1
            if (queue.isEmpty()) null else queue.removeAt(0)
        }
        val resend: suspend (Int) -> Unit = { attempt ->
            resendAttempts += attempt
        }
    }

    @Test
    fun geminiLoopNullTailNeverUsesStaleCacheOrResends() =
        runTest {
            // 11 fresh draft polls then evalString null: the
            // stale draft snapshot must not terminal-judge
            // SUBMIT_FAILED or authorise a re-send.
            val host = FakeConfirmHost(
                List(11) { confirmSnap() } + listOf(null))
            val outcome = runGeminiConfirmLoop(
                beforeUsers = 0,
                // 354r3 loop mechanics under reliable
                // unsent evidence; production default
                // false never resends.
                reliableUnsentEvidence = true,
                evalConfirm = host.evalConfirm,
                resend = host.resend,
                sleep = { },
            )
            assertFalse(outcome.confirmed)
            assertFalse(outcome.fresh)
            assertEquals(
                GeminiConfirmPolicy.State.SENT_UNCERTAIN,
                outcome.state)
            assertEquals(0, outcome.resends)
            assertTrue(host.resendAttempts.isEmpty())
            assertEquals(12, host.evals)
            // Same for the fresh pre-resend snapshot: null
            // vetoes the re-send the polls had authorised.
            val host2 = FakeConfirmHost(
                List(12) { confirmSnap() } + listOf(null))
            val outcome2 = runGeminiConfirmLoop(
                beforeUsers = 0,
                // 354r3 loop mechanics under reliable
                // unsent evidence; production default
                // false never resends.
                reliableUnsentEvidence = true,
                evalConfirm = host2.evalConfirm,
                resend = host2.resend,
                sleep = { },
            )
            assertEquals(
                GeminiConfirmPolicy.State.SENT_UNCERTAIN,
                outcome2.state)
            assertEquals(0, outcome2.resends)
            assertEquals(13, host2.evals)
        }

    @Test
    fun geminiLoopUncertainNeverResends() = runTest {
        // Empty composer extends polling to 24 and ends
        // SENT_UNCERTAIN (may already have submitted).
        val host = FakeConfirmHost(
            List(24) { confirmSnap(empty = true) })
        val outcome = runGeminiConfirmLoop(
            beforeUsers = 0,
            reliableUnsentEvidence = true,
            evalConfirm = host.evalConfirm,
            resend = host.resend,
            sleep = { },
        )
        assertFalse(outcome.confirmed)
        assertEquals(
            GeminiConfirmPolicy.State.SENT_UNCERTAIN,
            outcome.state)
        assertEquals(0, outcome.resends)
        assertEquals(24, host.evals)
    }

    @Test
    fun geminiLoopFreshSnapshotVetoesEveryResend() = runTest {
        // First re-send vetoed by a generating snapshot.
        val host = FakeConfirmHost(
            List(12) { confirmSnap() } +
                listOf(confirmSnap(generating = true)))
        val outcome = runGeminiConfirmLoop(
            beforeUsers = 0,
            reliableUnsentEvidence = true,
            evalConfirm = host.evalConfirm,
            resend = host.resend,
            sleep = { },
        )
        assertEquals(0, outcome.resends)
        assertEquals(
            GeminiConfirmPolicy.State.SENT_UNCERTAIN,
            outcome.state)
        // Second re-send also takes a fresh snapshot: after
        // one re-send and another SUBMIT_FAILED poll round,
        // a grown-user snapshot vetoes re-send two.
        val host2 = FakeConfirmHost(
            List(12) { confirmSnap() } +
                listOf(confirmSnap()) +
                List(12) { confirmSnap() } +
                listOf(confirmSnap(users = 1)))
        val outcome2 = runGeminiConfirmLoop(
            beforeUsers = 0,
            reliableUnsentEvidence = true,
            evalConfirm = host2.evalConfirm,
            resend = host2.resend,
            sleep = { },
        )
        assertEquals(1, outcome2.resends)
        assertEquals(listOf(1), host2.resendAttempts)
        assertEquals(26, host2.evals)
        assertFalse(outcome2.confirmed)
    }

    @Test
    fun geminiLoopResendsAtMostTwice() = runTest {
        val host = FakeConfirmHost(
            List(12) { confirmSnap() } +
                listOf(confirmSnap()) +
                List(12) { confirmSnap() } +
                listOf(confirmSnap()) +
                List(12) { confirmSnap() })
        val outcome = runGeminiConfirmLoop(
            beforeUsers = 0,
            reliableUnsentEvidence = true,
            evalConfirm = host.evalConfirm,
            resend = host.resend,
            sleep = { },
        )
        assertFalse(outcome.confirmed)
        assertEquals(
            GeminiConfirmPolicy.State.SUBMIT_FAILED,
            outcome.state)
        assertEquals(2, outcome.resends)
        assertEquals(listOf(1, 2), host.resendAttempts)
        assertEquals(38, host.evals)
    }

    @Test
    fun geminiLoopFreshSnapshotCanConfirmWithoutResend() =
        runTest {
            val host = FakeConfirmHost(
                List(12) { confirmSnap() } +
                    listOf(confirmSnap(
                        empty = true, users = 1, match = true)))
            val outcome = runGeminiConfirmLoop(
                beforeUsers = 0,
                // 354r3 loop mechanics under reliable
                // unsent evidence; production default
                // false never resends.
                reliableUnsentEvidence = true,
                evalConfirm = host.evalConfirm,
                resend = host.resend,
                sleep = { },
            )
            assertTrue(outcome.confirmed)
            assertEquals(
                GeminiConfirmPolicy.State.SENT_CONFIRMED,
                outcome.state)
            assertEquals(0, outcome.resends)
        }

    @Test
    fun geminiLoopResendThenAllNullFreshFalse() = runTest {
        // One authorised re-send, then every eval in the
        // next round returns null: fresh must read false,
        // not inherit the pre-resend snapshot's fresh.
        val host = FakeConfirmHost(
            List(12) { confirmSnap() } +
                listOf(confirmSnap()) +
                List(12) { null })
        val outcome = runGeminiConfirmLoop(
            beforeUsers = 0,
            reliableUnsentEvidence = true,
            evalConfirm = host.evalConfirm,
            resend = host.resend,
            sleep = { },
        )
        assertEquals(1, outcome.resends)
        assertFalse(outcome.fresh)
        assertEquals(
            GeminiConfirmPolicy.State.SENT_UNCERTAIN,
            outcome.state)
    }

    // ---- 352 rework: Claude host / challenge / TTL ----

    @Test
    fun claudeSiteJudgedByHostNotPrefix() {
        assertTrue(ClaudeSitePolicy.isClaudeSite(
            "https://claude.ai/new"))
        assertTrue(ClaudeSitePolicy.isClaudeSite(
            "https://www.claude.ai/new"))
        assertTrue(ClaudeSitePolicy.isClaudeSite(
            "https://claude.com/chat/x"))
        // Prefix lookalikes are not Claude.
        assertFalse(ClaudeSitePolicy.isClaudeSite(
            "https://claude.ai.evil.com/new"))
        assertFalse(ClaudeSitePolicy.isClaudeSite(
            "https://claude.ai@evil.com/new"))
        assertFalse(ClaudeSitePolicy.isClaudeSite(
            "https://evilclaude.ai/new"))
        assertFalse(ClaudeSitePolicy.isClaudeSite(
            "http://claude.ai/new"))
        assertFalse(ClaudeSitePolicy.isClaudeSite(null))
        // Same rule as iOS: trim + trailing dot accepted,
        // userinfo and illegal characters rejected.
        assertTrue(ClaudeSitePolicy.isClaudeSite(
            "  https://claude.ai./new  "))
        assertFalse(ClaudeSitePolicy.isClaudeSite(
            "https://user@claude.ai/new"))
        assertFalse(ClaudeSitePolicy.isClaudeSite(
            "https://claude.ai/new|<>"))
        assertEquals(0, WebSeatDiagPolicy.hrefClass(
            "https://claude.ai.evil.com/new"))
        assertEquals(1, WebSeatDiagPolicy.hrefClass(
            "https://www.claude.ai/new"))
        // A visible composer on a lookalike host is not
        // Claude login evidence.
        val evil = ClaudeLoginPolicy.classify(
            href = "https://claude.ai.evil.com/new",
            anyComposer = true, visibleComposer = true,
            loginForm = false, challenge = false,
            readyState = "complete",
            innerWidth = 392, innerHeight = 872)
        assertEquals(
            ClaudeLoginPolicy.State.UNKNOWN, evil.state)
        assertEquals(
            ClaudeLoginPolicy.Reason.OFF_SITE, evil.reason)
    }

    @Test
    fun claudeChallengeStrongOnlyWithNoComposer() {
        fun classify(
            href: String,
            anyComposer: Boolean,
            loginForm: Boolean = false,
        ) = ClaudeLoginPolicy.classify(
            href = href,
            anyComposer = anyComposer,
            visibleComposer = false,
            loginForm = loginForm,
            challenge = true,
            readyState = "complete",
            innerWidth = 392, innerHeight = 872)
        // No composer at all: strong negative, early stop.
        val bare = classify("https://claude.ai/new", false)
        assertEquals(
            ClaudeLoginPolicy.State.UNKNOWN, bare.state)
        assertEquals(
            ClaudeLoginPolicy.Reason.CHALLENGE, bare.reason)
        assertTrue(bare.strongNegative)
        // Hidden composer + visible login form + challenge:
        // LOGGED_OUT on both ends (mirror iOS table below);
        // never UNKNOWN merging over a stale LOGGED_IN.
        val mixed = classify(
            "https://claude.ai/new", true, loginForm = true)
        assertEquals(
            ClaudeLoginPolicy.State.LOGGED_OUT, mixed.state)
        assertEquals(
            ClaudeLoginPolicy.Reason.LOGIN_FORM, mixed.reason)
        assertTrue(mixed.strongNegative)
        // Hidden composer off-site + challenge: same.
        val offSite = classify("https://example.com/", true)
        assertEquals(
            ClaudeLoginPolicy.State.UNKNOWN, offSite.state)
        assertFalse(offSite.strongNegative)
    }

    /** Same input/output table as iOS
     *  testClaudeChallengeHiddenComposerAndHostParsing:
     *  both ends must agree row for row. */
    @Test
    fun claudeLoginClassifyTableMirrorIos() {
        data class Row(
            val href: String?, val any: Boolean,
            val visible: Boolean, val form: Boolean,
            val challenge: Boolean,
            val state: ClaudeLoginPolicy.State,
            val reason: ClaudeLoginPolicy.Reason,
        )
        val rows = listOf(
            Row("https://claude.ai/new", true, false,
                false, true,
                ClaudeLoginPolicy.State.LOGGED_IN,
                ClaudeLoginPolicy.Reason.COMPOSER_HIDDEN),
            Row("https://claude.ai/new", false, false,
                false, true,
                ClaudeLoginPolicy.State.UNKNOWN,
                ClaudeLoginPolicy.Reason.CHALLENGE),
            Row("https://claude.ai/new", true, false,
                true, true,
                ClaudeLoginPolicy.State.LOGGED_OUT,
                ClaudeLoginPolicy.Reason.LOGIN_FORM),
            Row("https://claude.ai/new", false, false,
                true, true,
                ClaudeLoginPolicy.State.LOGGED_OUT,
                ClaudeLoginPolicy.Reason.LOGIN_FORM),
            Row("https://claude.ai/new", true, true,
                true, true,
                ClaudeLoginPolicy.State.LOGGED_OUT,
                ClaudeLoginPolicy.Reason.LOGIN_FORM),
            Row("https://example.com/", true, false,
                false, true,
                ClaudeLoginPolicy.State.UNKNOWN,
                ClaudeLoginPolicy.Reason
                    .CHALLENGE_WITH_COMPOSER),
            Row("https://claude.ai/new", true, false,
                false, false,
                ClaudeLoginPolicy.State.LOGGED_IN,
                ClaudeLoginPolicy.Reason.COMPOSER_HIDDEN),
            Row(null, false, false, false, false,
                ClaudeLoginPolicy.State.UNKNOWN,
                ClaudeLoginPolicy.Reason.PROBE_NULL),
        )
        for (row in rows) {
            val v = ClaudeLoginPolicy.classify(
                href = row.href, anyComposer = row.any,
                visibleComposer = row.visible,
                loginForm = row.form,
                challenge = row.challenge,
                readyState = "complete",
                innerWidth = 392, innerHeight = 872)
            assertEquals(row.toString(), row.state, v.state)
            assertEquals(row.toString(), row.reason, v.reason)
        }
        // Illegal URI characters: not Claude, UNKNOWN
        // off-site, never throws or fakes logged-in.
        assertFalse(ClaudeSitePolicy.isClaudeSite(
            "https://claude.ai/new|<>"))
        val illegal = ClaudeLoginPolicy.classify(
            href = "https://claude.ai/new|<>",
            anyComposer = true, visibleComposer = true,
            loginForm = false, challenge = false,
            readyState = "complete",
            innerWidth = 392, innerHeight = 872)
        assertEquals(
            ClaudeLoginPolicy.State.UNKNOWN, illegal.state)
    }

    @Test
    fun claudeUnknownTtlIgnoresWallClockJumps() {
        // Stamps/ages are monotonic; wall time is not an
        // input, so jumping it either way cannot expire or
        // resurrect the known state inside the 600 s TTL.
        val lastStateAtMonotonicMs = 1_000_000L
        var wallMs = 1_700_000_000_000L
        wallMs += 10L * 24 * 3600 * 1000
        assertEquals(
            ClaudeLoginPolicy.State.LOGGED_IN,
            ClaudeLoginPolicy.merge(
                ClaudeLoginPolicy.State.LOGGED_IN,
                ClaudeLoginPolicy.State.UNKNOWN,
                previousAgeMs = ClaudeLoginPolicy.previousAgeMs(
                    lastStateAtMonotonicMs,
                    lastStateAtMonotonicMs + 600_000L)))
        wallMs -= 20L * 24 * 3600 * 1000
        assertEquals(
            ClaudeLoginPolicy.State.UNKNOWN,
            ClaudeLoginPolicy.merge(
                ClaudeLoginPolicy.State.LOGGED_IN,
                ClaudeLoginPolicy.State.UNKNOWN,
                previousAgeMs = ClaudeLoginPolicy.previousAgeMs(
                    lastStateAtMonotonicMs,
                    lastStateAtMonotonicMs + 600_001L)))
        assertEquals(
            Long.MAX_VALUE,
            ClaudeLoginPolicy.previousAgeMs(0L, 123_456L))
        assertTrue(wallMs != 1_700_000_000_000L)
    }

    @Test
    fun geminiRawConfirmPlaceholderGuard() {
        val gemini = SiteSeatScripts.scriptSet("gemini")
        // Raw Gemini confirm is a template: never evaluable
        // as-is.
        assertTrue(gemini.confirmHasPlaceholders)
        assertEquals(null, gemini.rawConfirmOrNull())
        val substituted = gemini.confirmFor("352问题甲", 1)
        assertFalse(substituted.contains("__WC_QUESTION_JSON__"))
        assertFalse(substituted.contains("__WC_BEFORE_USERS__"))
        assertTrue(substituted.contains("slice(1)"))
        // A question containing the placeholder strings is
        // not rewritten inside its JSON literal.
        val tricky = gemini.confirmFor(
            "__WC_BEFORE_USERS__ __WC_QUESTION_JSON__", 3)
        assertTrue(tricky.contains("slice(3)"))
        assertTrue(tricky.contains("__WC_BEFORE_USERS__"))
        // Non-Gemini confirm needs no substitution.
        val gpt = SiteSeatScripts.scriptSet("gpt")
        assertFalse(gpt.confirmHasPlaceholders)
        assertEquals(gpt.confirm, gpt.rawConfirmOrNull())
    }

    @Test
    fun sharedFiveGoldenBehaviourMatchesBaseline358() {
        // 358 返修阻断4：共享五家行为等价黄金夹具。
        // 期望值取拆分前基线 main
        // e0aa11a3cbf5e522ae7dd1c45a2d47537262bc9d
        // 在同一 DOM 夹具下执行五家 8 字段
        // (probe/focusProbe/insert/send/sendEnter/
        // confirm/extract/health) 的输出。删恒假死代码后
        // 生成脚本不再逐字相同；唯一已知惰性差异是 insert
        // 基线带 geminiDiag:null、现行共享模板省略该键
        // (解析端缺省与 null 等价，仅 Gemini 读它)。
        // 其余断言字段须与基线输出一致。真机 NOT_RUN。
        // 358返修B/C：每字段再断言输出对象键集合与基线
        // 完全一致（基线 8 字段返回对象键集合经对
        // e0aa11a3 构建代码核对：仅 insert 基线多
        // geminiDiag:null 一键，现行须严格 absent，
        // 不接受 null；其余 7 字段键集合基线=现行），
        // 且键集合内每个值都在下文逐项断言——即五家
        // 八字段完整输出（非抽样）对基线同夹具输出。
        val linkKids = """
            function linkKids(e) {
              e.nodeType = 1; e.childNodes = e.children;
              e.children.forEach(function(c) {
                if (c.tagName) linkKids(c); else c.nodeType = 3;
              });
            }
            linkKids(document.body);
            """.trimIndent()
        val fixtures = mapOf(
            "grok" to """
                var reply = el('div', {'class': 'markdown'},
                  ['黄金回复358']);
                var bubble = el('div',
                  {'class': 'message-bubble'}, [reply]);
                var main = el('main', {}, [bubble]);
                var ce = el('div',
                  {'class': 'ProseMirror',
                   'contenteditable': 'true'}, []);
                var sendBtn = el('button',
                  {'aria-label': 'Submit'}, []);
                var stopBtn = el('button',
                  {'aria-label': 'Stop'}, []);
                document.body = el('body', {},
                  [main, ce, sendBtn, stopBtn]);
                """.trimIndent(),
            "muse" to """
                var userMd = el('div', {'class': 'markdown'},
                  ['用户原话358']);
                var userRow = el('div',
                  {'data-message-author-role': 'user'}, [userMd]);
                var reply = el('div', {'class': 'markdown'},
                  ['黄金回复358']);
                var asstRow = el('div',
                  {'data-message-author-role': 'assistant'},
                  [reply]);
                var main = el('main', {}, [userRow, asstRow]);
                // Rhino const-in-loop limitation: the first
                // composer selector must match (see qwen).
                var ce = el('textarea',
                  {'aria-label': 'message input'}, []);
                ce._value = '';
                var taProto = {};
                Object.defineProperty(taProto, 'value', {
                  get: function() { return this._value || ''; },
                  set: function(v) { this._value = v; }});
                Object.setPrototypeOf(ce, taProto);
                var sendBtn = el('button',
                  {'aria-label': 'Send'}, []);
                var stopBtn = el('button',
                  {'aria-label': 'Stop'}, []);
                document.body = el('body', {},
                  [main, ce, sendBtn, stopBtn]);
                """.trimIndent(),
            "deepseek" to """
                var reply = el('div',
                  {'class': 'ds-markdown ds-markdown--block'},
                  ['黄金回复358']);
                var main = el('main', {}, [reply]);
                var ce = el('div',
                  {'id': 'chat-input',
                   'contenteditable': 'true'}, []);
                var sendBtn = el('div',
                  {'role': 'button', 'aria-label': '发送'}, []);
                var stopBtn = el('button',
                  {'aria-label': '停止'}, []);
                document.body = el('body', {},
                  [main, ce, sendBtn, stopBtn]);
                """.trimIndent(),
            "qwen" to """
                var reply = el('div', {'class': 'markdown'},
                  ['黄金回复358']);
                var row = el('div', {'data-role': 'assistant'},
                  [reply]);
                var main = el('main', {}, [row]);
                var ce = el('textarea',
                  {'placeholder': '千问输入'}, []);
                ce._value = '';
                var taProto = {};
                Object.defineProperty(taProto, 'value', {
                  get: function() { return this._value || ''; },
                  set: function(v) { this._value = v; }});
                Object.setPrototypeOf(ce, taProto);
                var sendBtn = el('button',
                  {'aria-label': '发送'}, []);
                var stopBtn = el('button',
                  {'aria-label': '停止'}, []);
                document.body = el('body', {},
                  [main, ce, sendBtn, stopBtn]);
                """.trimIndent(),
            "kimi" to """
                var reply = el('div', {'class': 'markdown'},
                  ['黄金回复358']);
                var seg = el('div',
                  {'class': 'segment-content-box'}, [reply]);
                var main = el('main', {}, [seg]);
                var ce = el('div',
                  {'class': 'chat-input-editor',
                   'contenteditable': 'true'}, []);
                var sendBtn = el('button',
                  {'class': 'send-button',
                   'aria-label': '发送'}, []);
                var stopBtn = el('button',
                  {'aria-label': '停止'}, []);
                document.body = el('body', {},
                  [main, ce, sendBtn, stopBtn]);
                """.trimIndent(),
        )
        // provider -> msgsKnown, users, diagRows, diagReplies,
        // diagRowText, visibleLen, kids, rowTextLen, role,
        // level, mainMd, healthBody
        val expected = mapOf(
            "grok" to listOf(
                false, 0, 0, 1, 1, -1, -1, -1, "",
                "replies", 1, "黄金回复358"),
            "muse" to listOf(
                true, 1, 1, 2, 2, 7, 1, 7, "assistant",
                "rows", 2, "用户原话358黄金回复358"),
            "deepseek" to listOf(
                false, 0, 0, 1, 0, -1, -1, -1, "",
                "replies", 0, "黄金回复358"),
            "qwen" to listOf(
                false, 0, 0, 1, 1, -1, -1, -1, "",
                "replies", 1, "黄金回复358"),
            "kimi" to listOf(
                false, 0, 0, 1, 1, -1, -1, -1, "",
                "replies", 1, "黄金回复358"),
        )
        fun assertKeys(
            provider: String, field: String,
            obj: JSONObject, expected: Set<String>) {
            val actual = mutableSetOf<String>()
            val it = obj.keys()
            while (it.hasNext()) actual.add(it.next())
            assertEquals(
                provider + " " + field + " key set",
                expected, actual)
        }
        fun assertDiag(provider: String, diag: JSONObject) {
            assertKeys(provider, "diag", diag, setOf(
                "composer", "send", "send_disabled", "stop",
                "users", "rows", "replies", "rowText",
                "strict", "fallback", "visibleLen", "kids",
                "rowTextLen", "role"))
            val exp = expected[provider]!!
            assertEquals(provider + " diag.composer",
                1, diag.getInt("composer"))
            assertEquals(provider + " diag.send",
                1, diag.getInt("send"))
            assertFalse(provider + " diag.send_disabled",
                diag.getBoolean("send_disabled"))
            assertEquals(provider + " diag.stop",
                1, diag.getInt("stop"))
            assertEquals(provider + " diag.users",
                exp[1], diag.getInt("users"))
            assertEquals(provider + " diag.rows",
                exp[2], diag.getInt("rows"))
            assertEquals(provider + " diag.replies",
                exp[3], diag.getInt("replies"))
            assertEquals(provider + " diag.rowText",
                exp[4], diag.getInt("rowText"))
            assertFalse(provider + " diag.strict",
                diag.getBoolean("strict"))
            assertFalse(provider + " diag.fallback",
                diag.getBoolean("fallback"))
            assertEquals(provider + " diag.visibleLen",
                exp[5], diag.getInt("visibleLen"))
            assertEquals(provider + " diag.kids",
                exp[6], diag.getInt("kids"))
            assertEquals(provider + " diag.rowTextLen",
                exp[7], diag.getInt("rowTextLen"))
            assertEquals(provider + " diag.role",
                exp[8], diag.getString("role"))
        }
        for ((provider, fixture) in fixtures) {
            val body = fixture + "\n" + linkKids
            val exp = expected[provider]!!
            val set = SiteSeatScripts.scriptSet(provider)

            val probe = inner(run(body, set.probe))
            assertKeys(provider, "probe", probe, setOf(
                "href", "path", "composer", "visComposer",
                "sendPresent", "msgs", "msgsKnown", "tok",
                "iw", "ih"))
            assertEquals(provider + " probe.href",
                "https://example.com/chat/fixture",
                probe.getString("href"))
            assertEquals(provider + " probe.path",
                "/chat/fixture", probe.getString("path"))
            assertTrue(provider + " probe.composer " + probe,
                probe.getBoolean("composer"))
            assertTrue(provider + " probe.visComposer",
                probe.getBoolean("visComposer"))
            assertTrue(provider + " probe.sendPresent",
                probe.getBoolean("sendPresent"))
            assertEquals(provider + " probe.msgs",
                1, probe.getInt("msgs"))
            assertEquals(provider + " probe.msgsKnown",
                exp[0], probe.getBoolean("msgsKnown"))
            assertEquals(provider + " probe.tok",
                "", probe.getString("tok"))
            // 宿主值只断言类型/取值域（B1，与 iOS 同口径）
            assertTrue(provider + " probe.iw",
                probe.get("iw") is Number)
            assertTrue(provider + " probe.ih",
                probe.get("ih") is Number)

            val focus = inner(run(body, set.focusProbe))
            assertKeys(provider, "focusProbe", focus,
                setOf("ok"))
            assertTrue(provider + " focus.ok",
                focus.getBoolean("ok"))

            val insert = inner(run(
                body,
                set.insertTemplate.replace(
                    "__WC_QUESTION_JSON__", "\"黄金问题358\"")))
            assertKeys(provider, "insert", insert, setOf(
                "ok", "exact", "editorOk", "sendReady",
                "typed", "composer_len", "send_disabled",
                "quill_reachable", "quill_len", "actual",
                "diag"))
            assertTrue(provider + " insert.ok",
                insert.getBoolean("ok"))
            assertTrue(provider + " insert.exact",
                insert.getBoolean("exact"))
            assertTrue(provider + " insert.editorOk",
                insert.getBoolean("editorOk"))
            assertTrue(provider + " insert.sendReady",
                insert.getBoolean("sendReady"))
            assertEquals(provider + " insert.typed",
                7, insert.getInt("typed"))
            assertEquals(provider + " insert.composer_len",
                7, insert.getInt("composer_len"))
            assertFalse(provider + " insert.send_disabled",
                insert.getBoolean("send_disabled"))
            assertFalse(provider + " insert.quill_reachable",
                insert.getBoolean("quill_reachable"))
            assertEquals(provider + " insert.quill_len",
                -1, insert.getInt("quill_len"))
            assertEquals(provider + " insert.actual",
                7, insert.getInt("actual"))
            // 358返修C：geminiDiag 严格 absent，
            // 基线 null 不再接受。
            assertFalse(
                provider + " insert.geminiDiag absent",
                insert.has("geminiDiag"))
            assertDiag(provider, insert.getJSONObject("diag"))

            val send = run(
                body, set.send,
                "JSON.stringify({r: __r, " +
                    "clicks: sendBtn.clicked || 0})")
            assertKeys(provider, "send", send,
                setOf("r", "clicks"))
            assertEquals(provider + " send",
                "clicked", send.getString("r"))
            assertEquals(provider + " send.clicks",
                1, send.getInt("clicks"))

            val enter = run(
                body, set.sendEnter,
                "JSON.stringify({r: __r, events: " +
                    "ce.events.map(function(e) { return " +
                    "e.type + ':' + (e.key || ''); })})")
            assertKeys(provider, "sendEnter", enter,
                setOf("r", "events"))
            assertEquals(provider + " sendEnter",
                "enter", enter.getString("r"))
            assertEquals(provider + " sendEnter.events",
                "keydown:Enter",
                enter.getJSONArray("events").getString(0))
            assertEquals(provider + " sendEnter.eventCount",
                1, enter.getJSONArray("events").length())

            val confirm = inner(run(body, set.confirm))
            assertKeys(provider, "confirm", confirm, setOf(
                "path", "blocks", "users", "rows",
                "composerPresent", "composerEmpty", "diag"))
            assertEquals(provider + " confirm.path",
                "/chat/fixture", confirm.getString("path"))
            assertEquals(provider + " confirm.blocks",
                1, confirm.getInt("blocks"))
            assertEquals(provider + " confirm.users",
                exp[1], confirm.getInt("users"))
            assertEquals(provider + " confirm.rows",
                1, confirm.getInt("rows"))
            assertTrue(provider + " confirm.composerPresent",
                confirm.getBoolean("composerPresent"))
            assertTrue(provider + " confirm.composerEmpty",
                confirm.getBoolean("composerEmpty"))
            assertDiag(provider, confirm.getJSONObject("diag"))

            val extract = inner(run(body, set.extract))
            assertKeys(provider, "extract", extract, setOf(
                "stop", "stopStrong", "stopBtn",
                "generatingSr", "emptyPolls", "stallPolls",
                "candidates", "users", "rows", "level",
                "anchors", "diag", "path", "href"))
            assertTrue(provider + " extract.stop",
                extract.getBoolean("stop"))
            assertTrue(provider + " extract.stopStrong",
                extract.getBoolean("stopStrong"))
            assertTrue(provider + " extract.stopBtn",
                extract.getBoolean("stopBtn"))
            assertFalse(provider + " extract.generatingSr",
                extract.getBoolean("generatingSr"))
            assertEquals(provider + " extract.emptyPolls",
                20, extract.getInt("emptyPolls"))
            assertEquals(provider + " extract.stallPolls",
                2147483647, extract.getInt("stallPolls"))
            assertEquals(provider + " extract.candidates",
                1, extract.getJSONArray("candidates").length())
            assertEquals(provider + " extract.candidate0",
                "黄金回复358",
                extract.getJSONArray("candidates").getString(0))
            assertEquals(provider + " extract.users",
                exp[1], extract.getInt("users"))
            assertEquals(provider + " extract.rows",
                1, extract.getInt("rows"))
            assertEquals(provider + " extract.level",
                exp[9], extract.getString("level"))
            val anchors = extract.getJSONObject("anchors")
            assertKeys(provider, "anchors", anchors, setOf(
                "turns", "dataTurn", "mainMd", "srOnly",
                "srAsst", "srUser", "segLens"))
            assertEquals(provider + " anchors.turns",
                0, anchors.getInt("turns"))
            assertEquals(provider + " anchors.dataTurn",
                0, anchors.getInt("dataTurn"))
            assertEquals(provider + " anchors.mainMd",
                exp[10], anchors.getInt("mainMd"))
            assertEquals(provider + " anchors.srOnly",
                0, anchors.getInt("srOnly"))
            assertEquals(provider + " anchors.srAsst",
                0, anchors.getInt("srAsst"))
            assertEquals(provider + " anchors.srUser",
                0, anchors.getInt("srUser"))
            assertEquals(provider + " anchors.segLens",
                0, anchors.getJSONArray("segLens").length())
            assertDiag(provider, extract.getJSONObject("diag"))
            assertEquals(provider + " extract.path",
                "/chat/fixture", extract.getString("path"))
            assertEquals(provider + " extract.href",
                "https://example.com/chat/fixture",
                extract.getString("href"))

            val health = inner(run(body, set.health))
            assertKeys(provider, "health", health, setOf(
                "href", "title", "vis", "focus", "iw", "ih",
                "eds", "body"))
            assertEquals(provider + " health.href",
                "https://example.com/chat/fixture",
                health.getString("href"))
            assertEquals(provider + " health.title",
                "fixture", health.getString("title"))
            assertTrue(provider + " health.vis",
                health.getString("vis") in
                    setOf("visible", "hidden"))
            assertTrue(provider + " health.focus",
                health.get("focus") is Boolean)
            assertTrue(provider + " health.iw",
                health.get("iw") is Number)
            assertTrue(provider + " health.ih",
                health.get("ih") is Number)
            assertEquals(provider + " health.eds",
                1, health.getInt("eds"))
            assertEquals(provider + " health.body",
                exp[11], health.getString("body"))
        }
    }

    private companion object {
        // Minimal DOM: element tree + selector engine (tag,
        // .class, #id, [attr], [attr=v], [attr*=v], [attr^=v],
        // optional i flag, descendant combinator, comma
        // groups) + click/focus/event recording, per-element
        // computed style, document.hasFocus/activeElement,
        // execCommand insert into the focused element.
        val DOM_STUB = """
            function splitTop(s, sep) {
              var out = [], cur = '', depth = 0, quote = '';
              for (var i = 0; i < s.length; i++) {
                var c = s[i];
                if (quote) { cur += c; if (c === quote) quote = ''; continue; }
                if (c === '"' || c === "'") { quote = c; cur += c; continue; }
                if (c === '[') depth++;
                if (c === ']') depth--;
                if (depth === 0 && sep.indexOf(c) >= 0) {
                  if (cur.trim()) out.push(cur.trim());
                  cur = '';
                } else cur += c;
              }
              if (cur.trim()) out.push(cur.trim());
              return out;
            }
            function matchPart(e, part) {
              if (part === '*') return true;
              var rest = part;
              var m = rest.match(/^[a-zA-Z][\w-]*/);
              if (m) {
                if (e.tagName !== m[0].toUpperCase()) return false;
                rest = rest.slice(m[0].length);
              }
              while (rest.length) {
                if (rest[0] === '.') {
                  m = rest.match(/^\.([\w-]+)/);
                  var cls = (e.attrs['class'] || '').split(/\s+/);
                  if (cls.indexOf(m[1]) < 0) return false;
                  rest = rest.slice(m[0].length);
                } else if (rest[0] === '#') {
                  m = rest.match(/^#([\w-]+)/);
                  if (e.attrs.id !== m[1]) return false;
                  rest = rest.slice(m[0].length);
                } else if (rest[0] === '[') {
                  var end = rest.indexOf(']');
                  var inner = rest.slice(1, end).trim();
                  m = inner.match(/^([\w-]+)\s*(?:([*^$]?=)\s*"?([^"]*?)"?\s*(i)?)?$/);
                  if (!m) return false;
                  var val = e.attrs[m[1]];
                  if (val === undefined) return false;
                  if (m[2]) {
                    var a = String(val), b = m[3];
                    if (m[4]) { a = a.toLowerCase(); b = b.toLowerCase(); }
                    if (m[2] === '=' && a !== b) return false;
                    if (m[2] === '*=' && a.indexOf(b) < 0) return false;
                    if (m[2] === '^=' && a.indexOf(b) !== 0) return false;
                    if (m[2] === '$=' &&
                        a.slice(a.length - b.length) !== b) return false;
                  }
                  rest = rest.slice(end + 1);
                } else return false;
              }
              return true;
            }
            function matchGroup(e, parts) {
              if (!matchPart(e, parts[parts.length - 1])) return false;
              var idx = parts.length - 2;
              var n = e.parentElement;
              while (idx >= 0 && n) {
                if (matchPart(n, parts[idx])) idx--;
                n = n.parentElement;
              }
              return idx < 0;
            }
            function matchesSel(e, sel) {
              if (!e || !e.tagName) return false;
              return splitTop(sel, ',').some(function (g) {
                return matchGroup(e, splitTop(g, ' \t'));
              });
            }
            function collect(e, out) {
              out.push(e);
              e.children.forEach(function (c) {
                if (c.tagName) collect(c, out);
              });
              return out;
            }
            function queryAll(root, sel, includeRoot) {
              var all = collect(root, []);
              if (!includeRoot) all = all.slice(1);
              return all.filter(function (e) { return matchesSel(e, sel); });
            }
            function textOf(e) {
              var parts = [];
              e.children.forEach(function (c) {
                parts.push(c.tagName ? textOf(c) : c.nodeValue);
              });
              return parts.join('');
            }
            function el(tag, attrs, children) {
              var e = {
                tagName: tag.toUpperCase(), attrs: attrs || {},
                children: [], parentElement: null,
                disabled: false, readOnly: false,
                offsetWidth: 100, offsetHeight: 20,
                clicked: 0, events: [],
              };
              e.className = e.attrs['class'] || '';
              e.classList = {contains: function (c) {
                return (e.attrs['class'] || '').split(/\s+/)
                  .indexOf(c) >= 0;
              }};
              e.getAttribute = function (k) {
                return e.attrs[k] === undefined ? null : e.attrs[k];
              };
              e.hasAttribute = function (k) { return k in e.attrs; };
              e.getBoundingClientRect = function () {
                return {width: e.offsetWidth, height: e.offsetHeight};
              };
              e.matches = function (sel) { return matchesSel(e, sel); };
              e.querySelectorAll = function (sel) {
                return queryAll(e, sel, false);
              };
              e.querySelector = function (sel) {
                var r = queryAll(e, sel, false);
                return r.length ? r[0] : null;
              };
              e.closest = function (sel) {
                var n = e;
                while (n) {
                  if (matchesSel(n, sel)) return n;
                  n = n.parentElement;
                }
                return null;
              };
              e.contains = function (o) {
                var n = o;
                while (n) {
                  if (n === e) return true;
                  n = n.parentElement;
                }
                return false;
              };
              e.click = function () { e.clicked += 1; };
              e.focus = function () {
                if (!e.__noStick) document.activeElement = e;
              };
              e.dispatchEvent = function (ev) {
                e.events.push(ev); return true;
              };
              Object.defineProperty(e, 'innerText', {
                get: function () { return textOf(e); }});
              Object.defineProperty(e, 'textContent', {
                get: function () { return textOf(e); }});
              var html = '';
              Object.defineProperty(e, 'innerHTML', {
                get: function () { return html; },
                set: function (v) {
                  html = v;
                  if (!v) e.children = [];
                }});
              (children || []).forEach(function (c) {
                if (typeof c === 'string') {
                  e.children.push({nodeValue: c, parentElement: e});
                } else {
                  c.parentElement = e;
                  e.children.push(c);
                }
              });
              return e;
            }
            function Event(type, opts) {
              opts = opts || {};
              this.type = type;
              this.bubbles = !!opts.bubbles;
              this.cancelable = !!opts.cancelable;
            }
            function InputEvent(type, opts) {
              Event.call(this, type, opts);
              opts = opts || {};
              this.inputType = opts.inputType || '';
              this.data = opts.data || null;
            }
            function KeyboardEvent(type, opts) {
              Event.call(this, type, opts);
              opts = opts || {};
              this.key = opts.key || '';
              this.code = opts.code || '';
              this.keyCode = opts.keyCode || 0;
              this.which = 0;
            }
            function ClipboardEvent(type, opts) {
              Event.call(this, type, opts);
              this.clipboardData =
                opts ? opts.clipboardData : null;
            }
            function DataTransfer() { this._data = {}; }
            DataTransfer.prototype.setData = function (k, v) {
              this._data[k] = v;
            };
            var document = {
              body: el('body', {}, []),
              title: 'fixture',
              readyState: 'complete',
              __listeners: [],
              addEventListener: function (type, fn, capture) {
                document.__listeners.push(
                  {type: type, fn: fn, capture: !!capture});
              },
              dispatchEvent: function (ev) {
                document.__listeners.slice().forEach(function (l) {
                  if (l.type === ev.type) l.fn(ev);
                });
                return true;
              },
              visibilityState: 'visible',
              activeElement: null,
              __hasFocus: true,
              hasFocus: function () { return document.__hasFocus; },
              querySelectorAll: function (sel) {
                return queryAll(document.body, sel, true);
              },
              querySelector: function (sel) {
                var r = queryAll(document.body, sel, true);
                return r.length ? r[0] : null;
              },
              createTreeWalker: function (root) {
                var texts = [];
                (function walk(e) {
                  e.children.forEach(function (c) {
                    if (c.tagName) walk(c); else texts.push(c);
                  });
                })(root);
                var i = 0;
                return {nextNode: function () {
                  return i < texts.length ? texts[i++] : null;
                }};
              },
              execCommand: function (cmd, ui, text) {
                var ce = document.activeElement;
                if (ce && cmd === 'delete') {
                  ce.children = []; return true;
                }
                if (ce && text) {
                  ce.children.push(
                    {nodeValue: text, parentElement: ce});
                }
                return true;
              },
              createRange: function () {
                return {
                  selectNodeContents: function (e) {},
                  collapse: function (b) {},
                };
              },
            };
            var window = {
              innerWidth: 400, innerHeight: 800,
              getComputedStyle: function (e) {
                return (e && e.__computed) ||
                  {display: 'block', visibility: 'visible'};
              },
              getSelection: function () {
                return {
                  removeAllRanges: function () {},
                  addRange: function (r) {},
                };
              },
            };
            var getComputedStyle = window.getComputedStyle;
            var location = {
              href: 'https://example.com/chat/fixture',
              pathname: '/chat/fixture',
            };
            var NodeFilter = {SHOW_TEXT: 4};
        """.trimIndent()
    }
}
