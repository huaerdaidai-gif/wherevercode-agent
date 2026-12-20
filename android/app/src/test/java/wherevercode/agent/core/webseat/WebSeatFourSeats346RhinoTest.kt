package wherevercode.agent.core.webseat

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
    fun grokZeroSizeSendButtonNotClicked() {
        // Negative: sendAnySize must not leak to Grok.
        val out = run(
            """
            var btn = el('button', {'aria-label': 'Submit'}, []);
            btn.offsetWidth = 0; btn.offsetHeight = 0;
            document.body = el('body', {}, [btn]);
            """.trimIndent(),
            SiteSeatScripts.scriptSet("grok").send,
            "JSON.stringify({r: __r, clicks: btn.clicked || 0})",
        )
        assertEquals("no-send-btn", out.getString("r"))
        assertEquals(0, out.getInt("clicks"))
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
    fun grokZeroSizeComposerConfirmDoesNotOverflow() {
        // Negative: confirmAnyComposer must not leak to Grok.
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
        assertFalse(out.getBoolean("composerPresent"))
        assertFalse(out.getBoolean("composerEmpty"))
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
        assertEquals("clicked", sendDiag.getString("r"))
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
            SiteSeatScripts.scriptSet("gemini").confirm,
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
        assertEquals("clicked", inner(out).getString("r"))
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
            var quill = {text: '草稿问题\\n', setCalls: [],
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
        assertEquals("clicked", diag.getString("r"))
        assertTrue(diag.getBoolean("quill_reachable_before"))
        assertTrue(diag.getBoolean("quill_reachable_after"))
        assertFalse(diag.getBoolean("set_text_called"))
        assertFalse(diag.getBoolean("set_text_ok"))
        assertEquals(0, out.getJSONArray("setCalls").length())
        assertEquals(1, out.getInt("clicks"))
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
        assertEquals("clicked", diag.getString("r"))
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
            provider, confirmed, present, empty, attempt)
        // Draft provably unsent: both retries allowed.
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
        assertEquals(0, out.getInt("vis"))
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
