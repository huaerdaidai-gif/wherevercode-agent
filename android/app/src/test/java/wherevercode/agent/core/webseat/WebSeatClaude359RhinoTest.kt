package wherevercode.agent.core.webseat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mozilla.javascript.Context

/**
 * 359 Claude editor degraded tier (mirror iOS
 * ClaudeSeatScripts pickJS): strict usable unchanged;
 * tier 2 only when tier 1 empty + document hidden/
 * unfocused + no hard mark + computed display/
 * visibility rejection on an ancestor only + strong
 * identity (ProseMirror + prompt/claude label) + no
 * hard-shown login form / limit notice. Bright
 * documents and truly hidden editors stay dead.
 * Fixtures are guessed shapes; real-device NOT_RUN.
 */
class WebSeatClaude359RhinoTest {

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
                "claude-359", 1, null,
            )
            return JSONObject(Context.toString(result))
        } finally {
            Context.exit()
        }
    }

    private fun inner(out: JSONObject): JSONObject =
        JSONObject(out.getString("r"))

    private fun degradedBody(extra: String = ""): String = """
        var comp = el('div',
          {'class': 'ProseMirror',
           'contenteditable': 'true',
           'aria-label': 'Write your prompt to Claude'}, []);
        comp.offsetWidth = 0; comp.offsetHeight = 0;
        var wrap = el('div', {}, [comp]);
        wrap.__computed = {display: 'none',
          visibility: 'visible'};
        document.body = el('body', {}, [wrap]);
        document.visibilityState = 'hidden';
        document.hidden = true;
        document.__hasFocus = false;
        $extra
        """.trimIndent()

    @Test
    fun claudeAncestorComputedHiddenDocDegradedPick() {
        val probe = inner(run(
            degradedBody(), ClaudeSeatScripts.PROBE))
        assertTrue(probe.getBoolean("composer"))
        assertTrue(probe.getBoolean("visComposer"))
        assertTrue(probe.getBoolean("degradedComposer"))
        assertEquals(0, probe.getInt("usableCount"))
        assertEquals(1, probe.getInt("rejComputedDisplay"))
        val focus = inner(run(
            degradedBody(), ClaudeSeatScripts.FOCUS_PROBE))
        assertTrue(focus.getBoolean("ok"))
        assertEquals(1, focus.getInt("degradedComposer"))
        val insert = run(
            degradedBody(),
            ClaudeSeatScripts.insert("你好359"),
            "JSON.stringify({r: __r, " +
                "compText: comp.innerText})")
        assertTrue(inner(insert).getBoolean("ok"))
        assertTrue(insert.getString("compText")
            .contains("你好359"))
    }

    @Test
    fun claudeAncestorComputedBrightDocStaysDead() {
        val probe = inner(run(
            degradedBody(
                "document.visibilityState = 'visible';" +
                    "document.hidden = false;" +
                    "document.__hasFocus = true;"),
            ClaudeSeatScripts.PROBE))
        assertFalse(probe.getBoolean("composer"))
        assertFalse(probe.getBoolean("visComposer"))
        assertTrue(probe.getBoolean("anyComposer"))
        assertFalse(probe.getBoolean("degradedComposer"))
    }

    @Test
    fun claudeSelfDisplayNoneStaysDeadHiddenDoc() {
        val probe = inner(run(
            degradedBody(
                "comp.__computed = {display: 'none'," +
                    " visibility: 'visible'};"),
            ClaudeSeatScripts.PROBE))
        assertFalse(probe.getBoolean("composer"))
    }

    @Test
    fun claudeInertAncestorStaysDeadHiddenDoc() {
        val probe = inner(run(
            degradedBody(
                "wrap.attrs['inert'] = '';"),
            ClaudeSeatScripts.PROBE))
        assertFalse(probe.getBoolean("composer"))
        assertEquals(1, probe.getInt("rejInert"))
    }

    @Test
    fun claudeLoginAndLimitBlockDegradedPick() {
        val login = inner(run(
            degradedBody(
                "document.body.children.push(" +
                    "el('input', {type: 'password'}, []));" +
                    "document.body.children[1]" +
                    ".parentElement = document.body;"),
            ClaudeSeatScripts.PROBE))
        assertFalse(login.getBoolean("composer"))
        assertTrue(login.getBoolean("loginForm"))
        val limit = inner(run(
            degradedBody(
                "var alert = el('div', {role: 'alert'}," +
                    " [\"You've hit your usage limit.\"]);" +
                    "var aw = el('div', {}, [alert]);" +
                    "aw.__computed = {display: 'none'," +
                    " visibility: 'visible'};" +
                    "aw.parentElement = document.body;" +
                    "document.body.children.push(aw);"),
            ClaudeSeatScripts.PROBE))
        assertFalse(limit.getBoolean("composer"))
        assertTrue(limit.getBoolean("limitPage"))
    }

    @Test
    fun claudeNoEditorLoginPathStaysDead() {
        val probe = inner(run(
            """
            document.body = el('body', {},
              [el('div', {}, ['Log in'])]);
            document.visibilityState = 'hidden';
            document.__hasFocus = false;
            location.href = 'https://claude.ai/login';
            location.pathname = '/login';
            """.trimIndent(),
            ClaudeSeatScripts.PROBE))
        assertFalse(probe.getBoolean("composer"))
        assertFalse(probe.getBoolean("anyComposer"))
        assertEquals(0, probe.getInt("edsCount"))
    }

    @Test
    fun claudeChannelSetDegradedComposerAndSend() {
        val set = SiteSeatScripts.scriptSet("claude")
        val body = """
            var comp = el('div',
              {'class': 'ProseMirror',
               'contenteditable': 'true',
               'aria-label': 'Write your prompt to Claude'},
              []);
            var btn = el('button',
              {'aria-label': 'Send message'}, []);
            var inner2 = el('div', {}, [comp, btn]);
            var wrap = el('div', {}, [inner2]);
            wrap.__computed = {display: 'none',
              visibility: 'visible'};
            document.body = el('body', {}, [wrap]);
            document.visibilityState = 'hidden';
            document.__hasFocus = false;
            """.trimIndent()
        val probe = inner(run(body, set.probe))
        assertTrue(probe.getBoolean("composer"))
        assertTrue(probe.getBoolean("visComposer"))
        val send = run(
            body, set.send,
            "JSON.stringify({r: __r, " +
                "clicks: btn.clicked || 0})")
        assertEquals("clicked", send.getString("r"))
        assertEquals(1, send.getInt("clicks"))
        val bright = run(
            body + "document.visibilityState = 'visible';" +
                "document.__hasFocus = true;",
            set.send,
            "JSON.stringify({r: __r, " +
                "clicks: btn.clicked || 0})")
        assertEquals("no-send-btn", bright.getString("r"))
        assertEquals(0, bright.getInt("clicks"))
    }

    private companion object {
        // Minimal DOM stub, same shape as
        // WebSeatFourSeats346RhinoTest.DOM_STUB.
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
