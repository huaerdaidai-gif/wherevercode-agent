package wherevercode.agent.core.webseat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mozilla.javascript.Context

/**
 * 359 Gemini submit machine, behaviour level: the
 * generated send/sendEnter scripts run verbatim in
 * Rhino against a minimal DOM, evaluated repeatedly
 * in one scope the way the consumer polls send (up
 * to 10 times, then sendEnter once). 357 shape:
 * mic button only, no send button in the DOM.
 * 356 shape: send button clicked, nothing submits.
 * Empty draft and generating must never fire; a
 * usable send button must not double-send with
 * Enter. Fixtures are guessed shapes; real-device
 * probe NOT_RUN. Mirror of the Node fixture in
 * fixture359/run-fixture.js (same scenarios).
 */
class WebSeatGemini359SubmitRhinoTest {

    /** Runs [steps] in one scope after [bodyJs]. Each
     * step is mutation JS (may be empty) then the
     * script to evaluate; parsed returns collect in
     * __outs. [tailJs] must evaluate to a JSON string
     * and may inspect fixture globals / __outs. */
    private fun runSteps(
        bodyJs: String,
        steps: List<Pair<String, String>>,
        tailJs: String,
    ): JSONObject {
        val cx = Context.enter()
        try {
            cx.languageVersion = Context.VERSION_ES6
            cx.optimizationLevel = -1
            val scope = cx.initStandardObjects()
            val sb = StringBuilder(DOM_STUB)
            sb.append("\n").append(bodyJs)
            sb.append("\nvar __outs = [];\n")
            for ((mutation, script) in steps) {
                if (mutation.isNotEmpty()) {
                    sb.append(mutation).append("\n")
                }
                sb.append("__outs.push(JSON.parse(")
                    .append(script).append("));\n")
            }
            sb.append(tailJs)
            val result = cx.evaluateString(
                scope, sb.toString(), "gemini-359", 1, null,
            )
            return JSONObject(Context.toString(result))
        } finally {
            Context.exit()
        }
    }

    private fun sendSteps(
        n: Int,
        mutations: Map<Int, String> = emptyMap(),
    ): List<Pair<String, String>> {
        val send = SiteSeatScripts.scriptSet("gemini").send
        return (0 until n).map { i ->
            (mutations[i] ?: "") to send
        }
    }

    private fun outs(out: JSONObject): JSONArray =
        out.getJSONArray("outs")

    private fun field(
        out: JSONObject, key: String,
    ): List<String> {
        val arr = outs(out)
        return (0 until arr.length()).map {
            arr.getJSONObject(it).get(key).toString()
        }
    }

    private fun geminiBody(
        draft: String,
        extra: String,
    ): String = """
        var ce = el('div',
          {'class': 'ql-editor', 'contenteditable': 'true'},
          ${if (draft.isEmpty()) "[]" else "['$draft']"});
        ce.offsetWidth = 0; ce.offsetHeight = 0;
        var host = el('rich-textarea', {}, [ce]);
        var quill = {text: '$draft\n', setCalls: [],
          cycles: [],
          getText: function () { return this.text; },
          setText: function (t, src) {
            this.setCalls.push(t + '|' + src);
            this.text = t;
          },
          getLength: function () {
            return this.text.length;
          },
          insertText: function (i, t, src) {
            this.cycles.push('ins' + i);
            this.text = this.text.slice(0, i) + t +
              this.text.slice(i);
          },
          deleteText: function (i, n, src) {
            this.cycles.push('del' + i);
            this.text = this.text.slice(0, i) +
              this.text.slice(i + n);
          },
          setSelection: function (i, n, src) {
            this.cycles.push('sel' + i);
          },
          focus: function () {
            this.cycles.push('focus');
          }};
        ce.__quill = quill;
        $extra
        """.trimIndent()

    @Test
    fun micOnlyAltEnterThenHostEnterNoDouble() {
        // 357: only the mic button exists; the send
        // button never toggles in (rAF frozen).
        val out = runSteps(
            geminiBody(
                "GEMINI359-OFF-OK",
                """
                var mic = el('button',
                  {'aria-label': 'Use microphone'}, []);
                document.body = el('body', {},
                  [host, mic]);
                """.trimIndent(),
            ),
            sendSteps(10),
            """
            JSON.stringify({outs: __outs,
              micClicks: mic.clicked || 0,
              ceEvents: ce.events.map(function (e) {
                return e.type; }),
              hostEvents: host.events.map(function (e) {
                return e.type +
                  (e.inputType ? ':' + e.inputType : '');
              }),
              cycles: quill.cycles,
              quillText: quill.text})
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                "no-send-btn", "no-send-btn", "no-send-btn",
                "no-send-btn", "no-send-btn", "no-send-btn",
                "no-send-btn", "no-send-btn", "no-send-btn",
                "no-send-btn",
            ),
            field(out, "r"),
        )
        assertEquals(
            listOf("2", "2", "2", "2", "3", "3", "3", "8", "8", "8"),
            field(out, "submit_stage"),
        )
        assertEquals(
            listOf("1", "0", "0", "0", "1", "0", "0", "0", "0", "0"),
            field(out, "alt_fired"),
        )
        // Exhaustion is unconfirmed, never clicked.
        assertTrue(field(out, "submit_evidence")
            .all { it == "0" })
        assertEquals(1, outs(out).getJSONObject(0)
            .getInt("force_sync"))
        // 357 diagnostic fields retained.
        assertEquals(0, outs(out).getJSONObject(0)
            .getInt("btn_send_label"))
        assertEquals(1, outs(out).getJSONObject(0)
            .getInt("btn_mic_label"))
        assertEquals(0, out.getInt("micClicks"))
        assertEquals(
            listOf(
                "input", "keydown", "keypress", "keyup",
                "input",
            ),
            (0 until out.getJSONArray("ceEvents").length())
                .map {
                    out.getJSONArray("ceEvents")
                        .getString(it)
                },
        )
        assertEquals(
            listOf(
                "input", "change", "input", "change",
                "beforeinput:insertParagraph", "keydown",
                "keypress", "keyup",
            ),
            (0 until out.getJSONArray("hostEvents").length())
                .map {
                    out.getJSONArray("hostEvents")
                        .getString(it)
                },
        )
        // Force-sync cycle is non-destructive.
        assertEquals(
            "GEMINI359-OFF-OK\n",
            out.getString("quillText"),
        )
        assertTrue(out.getJSONArray("cycles").length() >= 2)
    }

    @Test
    fun sendButtonClickEvidenceStopsNoEnter() {
        val out = runSteps(
            geminiBody(
                "hello359",
                """
                var btn = el('button',
                  {'aria-label': 'Send message'}, []);
                btn.offsetWidth = 0; btn.offsetHeight = 0;
                document.body = el('body', {},
                  [host, btn]);
                """.trimIndent(),
            ),
            // Click submits: composer empties before
            // the second poll.
            sendSteps(2, mapOf(1 to "ce.children = [];")),
            """
            JSON.stringify({outs: __outs,
              clicks: btn.clicked || 0,
              btnEvents: btn.events.map(function (e) {
                return e.type; }),
              ceEvents: ce.events.map(function (e) {
                return e.type; }),
              hostEvents: host.events.map(function (e) {
                return e.type; })})
            """.trimIndent(),
        )
        assertEquals(
            listOf("no-send-btn", "clicked"),
            field(out, "r"),
        )
        assertEquals(
            1,
            outs(out).getJSONObject(1)
                .getInt("submit_evidence"),
        )
        assertEquals(1, out.getInt("clicks"))
        assertEquals(
            listOf(
                "pointerdown", "mousedown", "pointerup",
                "mouseup", "click",
            ),
            (0 until out.getJSONArray("btnEvents").length())
                .map {
                    out.getJSONArray("btnEvents")
                        .getString(it)
                },
        )
        // No Enter anywhere: button path only.
        assertTrue(
            (0 until out.getJSONArray("ceEvents").length())
                .none {
                    out.getJSONArray("ceEvents")
                        .getString(it) == "keydown"
                },
        )
        assertTrue(
            (0 until out.getJSONArray("hostEvents").length())
                .none {
                    out.getJSONArray("hostEvents")
                        .getString(it) == "keydown"
                },
        )
    }

    @Test
    fun clickedButNotSubmittedEscalatesHostEnterOnce() {
        // 356: clicked, draft intact, no evidence for
        // the whole poll window.
        val send = SiteSeatScripts.scriptSet("gemini").send
        val enter =
            SiteSeatScripts.scriptSet("gemini").sendEnter
        val steps = sendSteps(10) + ("" to enter)
        val out = runSteps(
            geminiBody(
                "hello359",
                """
                var btn = el('button',
                  {'aria-label': 'Send message'}, []);
                document.body = el('body', {},
                  [host, btn]);
                """.trimIndent(),
            ),
            steps,
            """
            JSON.stringify({outs: __outs,
              clicks: btn.clicked || 0,
              hostKeys: host.events.filter(function (e) {
                return e.type === 'keydown';
              }).length,
              ceKeys: ce.events.filter(function (e) {
                return e.type === 'keydown';
              }).length})
            """.trimIndent(),
        )
        assertEquals(
            List(11) { "no-send-btn" },
            field(out, "r"),
        )
        assertEquals(1, out.getInt("clicks"))
        // Host Enter exactly once (eval 9); the
        // trailing sendEnter must not re-fire.
        assertEquals(1, out.getInt("hostKeys"))
        assertEquals(0, out.getInt("ceKeys"))
    }

    @Test
    fun emptyDraftNeverFires() {
        val enter =
            SiteSeatScripts.scriptSet("gemini").sendEnter
        val out = runSteps(
            geminiBody(
                "",
                """
                var btn = el('button',
                  {'aria-label': 'Send message'}, []);
                document.body = el('body', {},
                  [host, btn]);
                """.trimIndent(),
            ),
            sendSteps(3) + ("" to enter),
            """
            JSON.stringify({outs: __outs,
              clicks: btn.clicked || 0,
              ceKeys: ce.events.filter(function (e) {
                return e.type === 'keydown';
              }).length})
            """.trimIndent(),
        )
        assertEquals(
            List(4) { "no-send-btn" }, field(out, "r"),
        )
        assertEquals(0, out.getInt("clicks"))
        assertEquals(0, out.getInt("ceKeys"))
    }

    @Test
    fun generatingNeverFires() {
        val enter =
            SiteSeatScripts.scriptSet("gemini").sendEnter
        val out = runSteps(
            geminiBody(
                "hello359",
                """
                var btn = el('button',
                  {'aria-label': 'Send message'}, []);
                var stop = el('button',
                  {'aria-label': 'Stop response'}, []);
                document.body = el('body', {},
                  [host, btn, stop]);
                """.trimIndent(),
            ),
            sendSteps(3) + ("" to enter),
            """
            JSON.stringify({outs: __outs,
              clicks: btn.clicked || 0,
              ceKeys: ce.events.filter(function (e) {
                return e.type === 'keydown';
              }).length})
            """.trimIndent(),
        )
        assertEquals(
            List(4) { "no-send-btn" }, field(out, "r"),
        )
        assertEquals(0, out.getInt("clicks"))
        assertEquals(0, out.getInt("ceKeys"))
    }

    @Test
    fun enterModeFiresOnceOnly() {
        val enter =
            SiteSeatScripts.scriptSet("gemini").sendEnter
        val out = runSteps(
            geminiBody(
                "hello359",
                """
                var mic = el('button',
                  {'aria-label': 'Use microphone'}, []);
                document.body = el('body', {},
                  [host, mic]);
                """.trimIndent(),
            ),
            listOf("" to enter, "" to enter),
            """
            JSON.stringify({outs: __outs,
              ceEvents: ce.events.map(function (e) {
                return e.type + ':' + (e.key || '') +
                  ':' + (e.keyCode || 0);
              })})
            """.trimIndent(),
        )
        assertEquals(listOf("enter", "no-send-btn"), field(out, "r"))
        assertEquals(
            listOf(
                "keydown:Enter:13", "keypress:Enter:13",
                "keyup:Enter:13",
            ),
            (0 until out.getJSONArray("ceEvents").length())
                .map {
                    out.getJSONArray("ceEvents")
                        .getString(it)
                },
        )
    }

    @Test
    fun allAttemptsIneffectiveStaysUnconfirmed() {
        // Click, editor/host Enter and form submit all
        // fire but nothing submits: stage 8 unconfirmed,
        // never clicked, single trigger per stage.
        val out = runSteps(
            geminiBody(
                "hello359",
                """
                var btn = el('button',
                  {'aria-label': 'Send message'}, []);
                var form = el('form', {}, [host]);
                form.submits = 0;
                form.requestSubmit = function () {
                  form.submits += 1;
                };
                document.body = el('body', {},
                  [form, btn]);
                """.trimIndent(),
            ),
            sendSteps(14),
            """
            JSON.stringify({outs: __outs,
              btnClicks: btn.clicked || 0,
              submits: form.submits,
              hostKeys: host.events.filter(function (e) {
                return e.type === 'keydown';
              }).length})
            """.trimIndent(),
        )
        assertTrue(field(out, "r")
            .all { it == "no-send-btn" })
        assertEquals("8", field(out, "submit_stage").last())
        assertTrue(field(out, "submit_evidence")
            .all { it == "0" })
        assertEquals(1, out.getInt("btnClicks"))
        assertEquals(1, out.getInt("submits"))
        assertEquals(1, out.getInt("hostKeys"))
    }

    @Test
    fun composerRemovedAfterClickStaysUnconfirmed() {
        // B1: a missing composer is not send evidence.
        // Click fires, then the composer leaves the DOM
        // with no new user-query / stream / generating:
        // stage 8 unconfirmed, never clicked.
        val out = runSteps(
            geminiBody(
                "hello359",
                """
                var btn = el('button',
                  {'aria-label': 'Send message'}, []);
                document.body = el('body', {},
                  [host, btn]);
                """.trimIndent(),
            ),
            sendSteps(
                4,
                mapOf(
                    1 to "document.body.children = [btn];",
                ),
            ),
            """
            JSON.stringify({outs: __outs,
              btnClicks: btn.clicked || 0})
            """.trimIndent(),
        )
        assertTrue(field(out, "r")
            .all { it == "no-send-btn" })
        assertEquals(
            listOf("1", "8", "8", "8"),
            field(out, "submit_stage"),
        )
        assertTrue(field(out, "submit_evidence")
            .all { it == "0" })
        assertEquals(1, out.getInt("btnClicks"))
    }

    @Test
    fun stage9SurvivesTimeoutExpiry() {
        // B1-1: once evidence confirms the send
        // (stage 9), the 5000ms latch expiry must not
        // clear it. Age the latch far past the expiry
        // and keep polling: still clicked/stage 9,
        // with the composer emptied and then removed,
        // and no re-trigger.
        val out = runSteps(
            geminiBody(
                "hello359",
                """
                var btn = el('button',
                  {'aria-label': 'Send message'}, []);
                document.body = el('body', {},
                  [host, btn]);
                """.trimIndent(),
            ),
            sendSteps(
                5,
                mapOf(
                    1 to "ce.children = [];",
                    2 to "window.__wcGeminiSubmit.at -= 60000;",
                    3 to ("document.body.children = [btn];" +
                        "window.__wcGeminiSubmit.at -= 60000;"),
                    4 to "window.__wcGeminiSubmit.at -= 60000;",
                ),
            ),
            """
            JSON.stringify({outs: __outs,
              btnClicks: btn.clicked || 0,
              latchStage:
                window.__wcGeminiSubmit.stage})
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                "no-send-btn", "clicked", "clicked",
                "clicked", "clicked",
            ),
            field(out, "r"),
        )
        assertEquals(
            listOf("1", "9", "9", "9", "9"),
            field(out, "submit_stage"),
        )
        assertEquals(
            listOf("0", "1", "1", "1", "1"),
            field(out, "submit_evidence"),
        )
        assertEquals(1, out.getInt("btnClicks"))
        assertEquals(9, out.getInt("latchStage"))
    }


    // 361 transfer latch: insert arms a baseline,
    // send fires once (button click, draft residual
    // unless a mutation says otherwise), then the
    // mutation + confirm/extract steps judge real
    // transfer transitions. Composer is prefilled so
    // insert takes the exact path in this stub.
    private fun run361(
        prompt: String,
        defs: String,
        mainChildren: String,
        afterSend: List<Pair<String, String>>,
    ): JSONObject {
        val set = SiteSeatScripts.scriptSet("gemini")
        val children = if (mainChildren.isEmpty()) {
            "host"
        } else {
            "$mainChildren, host"
        }
        val body = geminiBody(
            prompt,
            """
            $defs
            var main = el('main', {}, [$children]);
            var btn = el('button',
              {'aria-label': 'Send message'}, []);
            document.body = el('body', {}, [main, btn]);
            function addChild(p, c) {
              c.parentElement = p; p.children.push(c);
            }
            function removeChild(p, c) {
              p.children = p.children.filter(
                function (x) { return x !== c; });
              c.parentElement = null;
            }
            var __moCb = null;
            function MutationObserver(cb) { __moCb = cb; }
            MutationObserver.prototype.observe =
              function () {};
            MutationObserver.prototype.disconnect =
              function () {};
            """.trimIndent(),
        )
        val steps = listOf(
            "" to set.insert(prompt),
            "" to set.send,
        ) + afterSend
        return runSteps(
            body, steps,
            "JSON.stringify({outs: __outs, " +
                "clicks: btn.clicked || 0})",
        )
    }

    private fun confirmStep(
        prompt: String,
        beforeUsers: Int,
        mutation: String = "",
    ): Pair<String, String> = mutation to
        SiteSeatScripts.scriptSet("gemini")
            .confirmFor(prompt, beforeUsers)

    @Test
    fun mainPromptLineNewConfirmsAndExtracts() {
        // 360 shape: no user-query ever, prompt lands
        // as a plain main line (whitespace-folded),
        // reply as model-response; composer residual.
        val out = run361(
            "NEW361Q",
            """
            var oldLine = el('div', {}, ['OLD361']);
            var promptLine = el('div', {}, ['NEW 361 Q']);
            var reply = el('model-response', {},
              ['REPLY361']);
            """.trimIndent(),
            "oldLine",
            listOf(
                confirmStep(
                    "NEW361Q", 0,
                    "addChild(main, promptLine);" +
                        "addChild(main, reply);",
                ),
                "" to SiteSeatScripts
                    .scriptSet("gemini").extract,
            ),
        )
        val confirm = outs(out).getJSONObject(2)
        assertTrue(confirm.getBoolean("userMatch"))
        assertEquals(1, confirm.getInt("users"))
        assertEquals(1, confirm.getInt("sawMain"))
        assertEquals(1, confirm.getInt("transferStrong"))
        assertEquals(1, out.getInt("clicks"))
        val extract = outs(out).getJSONObject(3)
        assertTrue(
            extract.getJSONArray("candidates").toString()
                .contains("REPLY361"),
        )
    }

    @Test
    fun oldPromptLineAloneNeverConfirms() {
        // Same prompt already in main at arm time and
        // nothing transfers: no confirm, users stay 0.
        val out = run361(
            "NEW361Q",
            "var promptLine = el('div', {}, ['NEW361Q']);",
            "promptLine",
            listOf(confirmStep("NEW361Q", 0)),
        )
        val confirm = outs(out).getJSONObject(2)
        assertTrue(!confirm.getBoolean("userMatch"))
        assertEquals(0, confirm.getInt("users"))
        assertEquals(0, confirm.getInt("sawMain"))
    }

    @Test
    fun modelGrowthAloneNeverConfirms() {
        // New model-response quoting the prompt, draft
        // residual, prompt nowhere outside composer /
        // model: model growth alone is not evidence.
        val out = run361(
            "NEW361Q",
            """
            var reply = el('model-response', {},
              ['NEW361Q quoted']);
            """.trimIndent(),
            "",
            listOf(
                confirmStep(
                    "NEW361Q", 0,
                    "addChild(main, reply);",
                ),
            ),
        )
        val confirm = outs(out).getJSONObject(2)
        assertTrue(!confirm.getBoolean("userMatch"))
        assertEquals(0, confirm.getInt("users"))
        assertEquals(1, confirm.getInt("sawModel"))
    }

    @Test
    fun composerEmptyAloneNeverConfirms() {
        val out = run361(
            "NEW361Q", "", "",
            listOf(
                confirmStep(
                    "NEW361Q", 0, "ce.children = [];",
                ),
            ),
        )
        val confirm = outs(out).getJSONObject(2)
        assertTrue(!confirm.getBoolean("userMatch"))
        assertEquals(0, confirm.getInt("users"))
        assertEquals(1, confirm.getInt("sawEmpty"))
    }

    @Test
    fun modelPlusEmptyWithoutPromptNeverConfirms() {
        // Model growth + composer emptied but the
        // prompt is positively nowhere outside the
        // composer: old-reply shape, never confirm.
        val out = run361(
            "NEW361Q",
            """
            var reply = el('model-response', {},
              ['REPLY361']);
            """.trimIndent(),
            "",
            listOf(
                confirmStep(
                    "NEW361Q", 0,
                    "addChild(main, reply);" +
                        "ce.children = [];",
                ),
            ),
        )
        val confirm = outs(out).getJSONObject(2)
        assertTrue(!confirm.getBoolean("userMatch"))
        assertEquals(0, confirm.getInt("users"))
        assertEquals(1, confirm.getInt("sawModel"))
        assertEquals(1, confirm.getInt("sawEmpty"))
    }

    @Test
    fun modelPlusEmptyPlusOldPromptConfirms() {
        // Prompt positively present in main (baseline
        // line), new model-response, composer emptied
        // after holding the draft: strong combo.
        val out = run361(
            "NEW361Q",
            """
            var promptLine = el('div', {}, ['NEW361Q']);
            var reply = el('model-response', {},
              ['REPLY361']);
            """.trimIndent(),
            "promptLine",
            listOf(
                confirmStep(
                    "NEW361Q", 0,
                    "addChild(main, reply);" +
                        "ce.children = [];",
                ),
            ),
        )
        val confirm = outs(out).getJSONObject(2)
        assertTrue(confirm.getBoolean("userMatch"))
        assertEquals(1, confirm.getInt("users"))
        assertEquals(0, confirm.getInt("sawMain"))
        assertEquals(1, confirm.getInt("sawModel"))
        assertEquals(1, confirm.getInt("sawEmpty"))
    }

    @Test
    fun transientDetachedPromptCapturedByObserver() {
        // Prompt line added and removed before the
        // observer callback runs (virtualised): the
        // added-node record still latches it, and
        // confirm passes with users=0 in current DOM.
        val out = run361(
            "NEW361Q",
            "var promptLine = el('div', {}, ['NEW361Q']);",
            "",
            listOf(
                confirmStep(
                    "NEW361Q", 0,
                    "addChild(main, promptLine);" +
                        "removeChild(main, promptLine);" +
                        "__moCb([{addedNodes: " +
                        "[promptLine]}]);",
                ),
            ),
        )
        val confirm = outs(out).getJSONObject(2)
        assertTrue(confirm.getBoolean("userMatch"))
        assertEquals(1, confirm.getInt("users"))
        assertEquals(1, confirm.getInt("sawMain"))
        assertEquals(
            0,
            confirm.getJSONObject("diag").getInt("users"),
        )
    }

    @Test
    fun virtualisedUserQueryIdentityConfirms() {
        // Count stays 1 (old row recycled out, new row
        // in): slice(beforeUsers) is empty, element
        // identity against the arm baseline confirms
        // and users maps to beforeUsers+1.
        val out = run361(
            "NEW361Q",
            """
            var oldUser = el('user-query', {},
              ['NEW361Q']);
            var newUser = el('user-query', {},
              ['NEW361Q']);
            """.trimIndent(),
            "oldUser",
            listOf(
                confirmStep(
                    "NEW361Q", 1,
                    "removeChild(main, oldUser);" +
                        "addChild(main, newUser);",
                ),
            ),
        )
        val confirm = outs(out).getJSONObject(2)
        assertTrue(confirm.getBoolean("userMatch"))
        assertEquals(2, confirm.getInt("users"))
        assertEquals(1, confirm.getInt("sawUser"))
    }

    @Test
    fun pathChangeAloneNeverConfirms() {
        val out = run361(
            "NEW361Q", "", "",
            listOf(
                confirmStep(
                    "NEW361Q", 0,
                    "location.pathname = '/app/new361';",
                ),
            ),
        )
        val confirm = outs(out).getJSONObject(2)
        assertTrue(!confirm.getBoolean("userMatch"))
        assertEquals(0, confirm.getInt("users"))
        assertEquals(1, confirm.getInt("sawPath"))
    }

    @Test
    fun transferStrongStopsEscalationNoDoubleSend() {
        // After the click, the prompt line lands in
        // main while the composer keeps its residual:
        // the next send poll sees transfer evidence,
        // returns clicked/stage 9, and never re-fires.
        val send = SiteSeatScripts.scriptSet("gemini").send
        val out = run361(
            "NEW361Q",
            "var promptLine = el('div', {}, ['NEW361Q']);",
            "",
            listOf(
                "addChild(main, promptLine);" to send,
                confirmStep("NEW361Q", 0),
            ),
        )
        val second = outs(out).getJSONObject(2)
        assertEquals("clicked", second.getString("r"))
        assertEquals(9, second.getInt("submit_stage"))
        assertEquals(1, second.getInt("submit_evidence"))
        assertEquals(1, out.getInt("clicks"))
        assertTrue(
            outs(out).getJSONObject(3)
                .getBoolean("userMatch"),
        )
    }

    private companion object {
        // Minimal DOM stub adapted from
        // WebSeatFourSeats346RhinoTest (selector
        // engine + event recording, no bubbling).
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
              e.click = function () { e.clicked += 1; e.events.push({type: 'click'}); };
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
            var document = {
              body: el('body', {}, []),
              title: 'fixture',
              readyState: 'complete',
              visibilityState: 'visible',
              hidden: false,
              activeElement: null,
              hasFocus: function () { return true; },
              querySelectorAll: function (sel) {
                return queryAll(document.body, sel, true);
              },
              querySelector: function (sel) {
                var r = queryAll(document.body, sel, true);
                return r.length ? r[0] : null;
              },
            };
            var window = {
              innerWidth: 400, innerHeight: 800,
              getComputedStyle: function (e) {
                return (e && e.__computed) ||
                  {display: 'block', visibility: 'visible'};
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
