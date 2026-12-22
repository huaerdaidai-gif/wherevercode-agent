package wherevercode.agent.core.webseat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mozilla.javascript.Context

/**
 * 359 GPT leg: health-gate composer is DOM evidence
 * (enabled, no explicit hidden mark) so a screen-off
 * ancestor computed anomaly no longer false-kills the
 * seat while the composer/assistant row exist in the
 * DOM; visComposer stays the computed diagnostic and
 * 356r send/stop computed exclusion is unchanged.
 * Visible login form / risk banner still close the
 * gate; explicitly hidden assistant rows are never
 * candidates; user-only pages yield zero candidates.
 * Mirror iOS testGpt359DomHealthAndExtract (snippet in
 * the 359 GPT report, merged by the integrator).
 * Fixtures are guessed shapes; real-device NOT_RUN.
 */
class WebSeatGpt359RhinoTest {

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
                "gpt-359", 1, null,
            )
            return JSONObject(Context.toString(result))
        } finally {
            Context.exit()
        }
    }

    private fun inner(out: JSONObject): JSONObject =
        JSONObject(out.getString("r"))

    private val ceJs =
        "var ce = el('div', {'id': 'prompt-textarea', " +
            "'contenteditable': 'true'}, []); " +
            "ce.offsetWidth = 0; ce.offsetHeight = 0; "

    // Stub el() sets children only; wcVisibleText walks
    // childNodes like the real DOM.
    private val fixJs =
        "function fix(e) { e.childNodes = e.children.map(" +
            "function (c) { if (c.tagName) { fix(c); " +
            "c.nodeType = 1; } else { c.nodeType = 3; } " +
            "return c; }); return e; } "

    @Test
    fun computedAnomalyComposerAndRowStillCount() {
        val body = ceJs + """
            var urow = el('div',
              {'data-message-author-role': 'user'},
              [el('p', {}, ['短口令问题'])]);
            var md = el('div', {'class': 'markdown'},
              ['GPT359-OK']);
            var row = el('div',
              {'data-message-author-role': 'assistant'},
              [md]);
            var wrap = el('div', {'class': 'css-gone'},
              [urow, row, ce]);
            wrap.__computed = {display: 'block',
              visibility: 'hidden'};
            document.body = el('body', {}, [wrap]);
            """.trimIndent()
        val gpt = GptSeatScripts.scriptSet()
        val probe = inner(run(body, gpt.probe))
        assertTrue(probe.getBoolean("composer"))
        assertTrue(probe.getBoolean("anyComposer"))
        assertFalse(probe.getBoolean("visComposer"))
        assertFalse(probe.getBoolean("loginForm"))
        assertFalse(probe.getBoolean("risk"))
        val extract = inner(run(body, gpt.extract))
        assertTrue(extract.toString().contains("GPT359-OK"))
        assertEquals(1, extract.getInt("rows"))
        assertEquals(1, extract.getInt("users"))
        val health = inner(run(body, gpt.health))
        assertEquals(1, health.getInt("eds"))
    }

    @Test
    fun computedHiddenPlainAssistantTextExtracted() {
        val body = fixJs + ceJs + """
            var para = el('p', {}, ['纯文本回复359']);
            para.__computed = {display: 'block',
              visibility: 'hidden'};
            var row = el('div',
              {'data-message-author-role': 'assistant'},
              [para]);
            var wrap = el('div', {}, [row, ce]);
            wrap.__computed = {display: 'block',
              visibility: 'hidden'};
            document.body = fix(el('body', {}, [wrap]));
            """.trimIndent()
        val extract = inner(run(
            body, GptSeatScripts.scriptSet().extract))
        assertTrue(extract.toString()
            .contains("纯文本回复359"))
    }

    @Test
    fun loginFormAndRiskCloseHealthGate() {
        val loginBody = ceJs + """
            var form = el('form', {}, [
              el('span', {}, ['Log in']),
              el('input', {'type': 'email'}, []),
              el('input', {'type': 'password'}, [])]);
            document.body = el('body', {}, [form, ce]);
            """.trimIndent()
        val gpt = GptSeatScripts.scriptSet()
        val login = inner(run(loginBody, gpt.probe))
        assertFalse(login.getBoolean("composer"))
        assertTrue(login.getBoolean("loginForm"))
        assertTrue(login.getBoolean("anyComposer"))
        val riskBody = ceJs + """
            var banner = el('div', {'role': 'alert'},
              ['Unusual activity detected']);
            document.body = el('body', {}, [banner, ce]);
            """.trimIndent()
        val risk = inner(run(riskBody, gpt.probe))
        assertFalse(risk.getBoolean("composer"))
        assertTrue(risk.getBoolean("risk"))
    }

    @Test
    fun userOnlyAndHiddenAssistantYieldNoCandidate() {
        val gpt = GptSeatScripts.scriptSet()
        val userOnly = inner(run(
            ceJs + """
            var urow = el('div',
              {'data-message-author-role': 'user'},
              [el('p', {}, ['只有用户行'])]);
            document.body = el('body', {}, [urow, ce]);
            """.trimIndent(), gpt.extract))
        assertEquals(0,
            userOnly.getJSONArray("candidates").length())
        assertEquals(0, userOnly.getInt("rows"))
        assertEquals(1, userOnly.getInt("users"))
        val wraps = listOf(
            "var wrap = el('div', {'hidden': ''}, [row]);",
            "var wrap = el('div', " +
                "{'aria-hidden': 'true'}, [row]);",
            "var wrap = el('div', {'inert': ''}, [row]);",
            "var wrap = el('div', {}, [row]); " +
                "wrap.style = {display: 'none'};",
        )
        for ((idx, wrap) in wraps.withIndex()) {
            val out = inner(run(
                ceJs + """
                var md = el('div', {'class': 'markdown'},
                  ['隐藏回复不应出现']);
                var row = el('div',
                  {'data-message-author-role': 'assistant'},
                  [md]);
                """.trimIndent() + wrap +
                    "document.body = el('body', {}," +
                    " [wrap, ce]);",
                gpt.extract))
            assertEquals("wrap $idx $out", 0,
                out.getJSONArray("candidates").length())
        }
    }

    @Test
    fun hiddenOrDisabledComposerClosesGate() {
        val gpt = GptSeatScripts.scriptSet()
        val bodies = listOf(
            "var wrap = el('div', {'hidden': ''}, [ce]); " +
                "document.body = el('body', {}, [wrap]);",
            "ce.attrs['aria-disabled'] = 'true'; " +
                "document.body = el('body', {}, [ce]);",
            "ce.disabled = true; " +
                "document.body = el('body', {}, [ce]);",
        )
        for ((idx, extra) in bodies.withIndex()) {
            val probe = inner(run(ceJs + extra, gpt.probe))
            assertFalse("case $idx $probe",
                probe.getBoolean("composer"))
            assertTrue("case $idx $probe",
                probe.getBoolean("anyComposer"))
            assertFalse("case $idx $probe",
                probe.getBoolean("composerEnabled"))
            // 360: rejection item is named by counts.
            assertEquals("case $idx $probe", 1,
                probe.getInt("gptCeTotal"))
            assertEquals("case $idx $probe", 0,
                probe.getInt("gptCeDom"))
            val rej = probe.getInt("gptRejDisabled") +
                probe.getInt("gptRejReadOnly") +
                probe.getInt("gptRejAriaDisabled") +
                probe.getInt("gptRejExplicitHidden")
            assertTrue("case $idx $probe", rej >= 1)
        }
        val absent = inner(run(
            "document.body = el('body', {}, " +
                "[el('div', {}, ['空页'])]);", gpt.probe))
        assertFalse(absent.getBoolean("composer"))
        assertFalse(absent.getBoolean("anyComposer"))
    }

    @Test
    fun stylesheetDisplayNoneComposerNotPicked() {
        // 360r B2: stylesheet display:none (self or
        // ancestor, incl. !important which surfaces as
        // computed display:none) must never be picked by
        // the explicit fallback; the computed-visibility
        // anomaly positive above stays picked.
        val gpt = GptSeatScripts.scriptSet()
        val bodies = listOf(
            "ce.__computed = {display: 'none', " +
                "visibility: 'visible'}; " +
                "document.body = el('body', {}, [ce]);",
            "var wrap = el('div', {}, [ce]); " +
                "wrap.__computed = {display: 'none', " +
                "visibility: 'visible'}; " +
                "document.body = el('body', {}, [wrap]);",
        )
        for ((idx, extra) in bodies.withIndex()) {
            val probe = inner(run(ceJs + extra, gpt.probe))
            assertFalse("case $idx $probe",
                probe.getBoolean("composer"))
            assertFalse("case $idx $probe",
                probe.getBoolean("composerEnabled"))
            assertTrue("case $idx $probe",
                probe.getBoolean("anyComposer"))
            assertEquals("case $idx $probe", 0,
                probe.getInt("gptCeDom"))
            assertTrue("case $idx $probe",
                probe.getInt("gptRejCssHidden") >= 1)
        }
    }

    @Test
    fun cssHiddenSendAndStopStillExcluded() {
        // 356r preserved: only the health gate and
        // extract candidates drop the computed check.
        val body = ceJs + """
            var btn = el('button',
              {'data-testid': 'send-button',
               'class': 'css-invis'}, []);
            btn.__computed = {display: 'block',
              visibility: 'hidden'};
            var stop = el('button',
              {'data-testid': 'stop-button',
               'class': 'css-gone'}, []);
            stop.__computed = {display: 'none',
              visibility: 'visible'};
            document.body = el('body', {},
              [ce, btn, stop]);
            """.trimIndent()
        val gpt = GptSeatScripts.scriptSet()
        val send = run(body, gpt.send,
            "JSON.stringify({r: __r, " +
                "clicks: btn.clicked || 0})")
        assertEquals("no-send-btn", send.getString("r"))
        assertEquals(0, send.getInt("clicks"))
        val extract = inner(run(body, gpt.extract))
        assertFalse(extract.getBoolean("stop"))
        assertFalse(extract.getBoolean("stopStrong"))
    }

    private companion object {
        // Minimal DOM stub, same shape as
        // WebSeatFourSeats346RhinoTest.DOM_STUB
        // (selector engine + computed style recording).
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
