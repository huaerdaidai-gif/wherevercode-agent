package wherevercode.agent.core.webseat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mozilla.javascript.Context

/**
 * 359 Doubao confirm latch: generated insert/send/confirm JS
 * runs in sequence (TYPE exact arms the baseline, SEND marks
 * clicked + installs the MutationObserver latch, CONFIRM
 * reads transition evidence) against a minimal DOM. Mirror
 * of the Node fixture in fixtures-359 and the iOS snippet
 * testDoubaoConfirmLatch359RealDOM. Positive: users lag 0
 * with composer cleared / generating newly present / new
 * empty receive row / latched clear. Negative: unsent draft
 * with only an old assistant row, never-typed empty
 * composer, typed-but-not-clicked, old generating.
 * 361 real-transition evidence (360 device sent+replied
 * yet confirm_unproven): prompt row / path change /
 * virtualised row swap / identical reply / reply text
 * replaced / placeholder-text clear confirm with a stale
 * draft; old identical prompt row, prompt row without a
 * click, and old-reply streaming extension never do.
 * Extract keeps duplicate reply candidates.
 */
class WebSeatDoubaoConfirm359RhinoTest {

    private fun sequence(
        onSendJs: String,
        stopBefore: Boolean = false,
        afterSendJs: String = "",
        preInsertJs: String = "",
        doSend: Boolean = true,
    ): JSONObject {
        val set = SiteSeatScripts.scriptSet("doubao")
        val insert = set.insert("359口令测试")
        val body = """
            var ce = el('div',
              {'class': 'ProseMirror', 'contenteditable': 'true',
               'data-placeholder': '发消息或按住说话'},
              ['359口令测试']);
            var btn = el('button', {'class': 'bg-dbx-fill-highlight', 'aria-label': '发送'}, []);
            btn.onClick = function () { $onSendJs };
            var kids = [mkRow('旧回复'), ce, btn];
            ${if (stopBefore) "kids.push(mkStop());" else ""}
            document.body = el('body', {}, kids);
        """.trimIndent()
        val cx = Context.enter()
        try {
            cx.languageVersion = Context.VERSION_ES6
            cx.optimizationLevel = -1
            val scope = cx.initStandardObjects()
            fun eval(js: String): String = Context.toString(
                cx.evaluateString(scope, js, "doubao359", 1, null))
            eval(DOM_STUB + "\n" + body)
            if (preInsertJs.isNotEmpty()) eval(preInsertJs)
            val ins = JSONObject(eval(insert))
            assertTrue(ins.toString(), ins.getBoolean("ok"))
            if (doSend) assertEquals("clicked", eval(set.send))
            eval("flushObservers();")
            if (afterSendJs.isNotEmpty()) {
                eval(afterSendJs)
                eval("flushObservers();")
            }
            return JSONObject(eval(set.confirm))
        } finally {
            Context.exit()
        }
    }

    private fun confirmOk(cf: JSONObject): Boolean =
        cf.getInt("users") > 0 || cf.getBoolean("composerEmpty") ||
            cf.getInt("blocks") > 1

    @Test
    fun clearedPlusGeneratingConfirmsUsersLagZero() {
        val cf = sequence(
            "ce.setText(''); document.body.appendChild(mkStop());")
        assertTrue(cf.getBoolean("composerEmpty"))
        assertEquals(0, cf.getInt("users"))
        assertTrue(cf.getBoolean("sentEvidence"))
        assertTrue(confirmOk(cf))
    }

    @Test
    fun staleDraftPlusNewGeneratingConfirms() {
        val cf = sequence("document.body.appendChild(mkStop());")
        assertFalse(cf.getBoolean("composerEmpty"))
        assertEquals("generating", cf.getString("evidenceKind"))
        assertEquals(1, cf.getInt("users"))
        assertTrue(confirmOk(cf))
    }

    @Test
    fun staleDraftPlusNewEmptyRowConfirms() {
        val cf = sequence(
            "document.body.appendChild(el('div', " +
                "{'data-testid': 'receive_message'}, []));")
        assertFalse(cf.getBoolean("composerEmpty"))
        assertEquals("row-added", cf.getString("evidenceKind"))
        assertEquals(2, cf.getInt("blocks"))
        assertEquals(2, cf.getInt("rowsNow"))
        assertTrue(confirmOk(cf))
    }

    @Test
    fun staleDraftPlusNewUserTurnConfirms360() {
        // 360: a new user turn with rows lagging is
        // transition evidence (users0 -> users).
        val cf = sequence(
            "document.body.appendChild(el('div', " +
                "{'data-turn': 'user'}, ['359口令测试']));")
        assertFalse(cf.getBoolean("composerEmpty"))
        assertEquals("user-added",
            cf.getString("evidenceKind"))
        assertTrue(cf.getBoolean("sentEvidence"))
        assertTrue(confirmOk(cf))
    }

    private val promptRowJs =
        "document.body.appendChild(el('div', " +
            "{'data-testid': 'union_message'}, [" +
            "el('div', {'data-testid': 'message_content'}, [" +
            "el('div', {'data-testid': 'message_text_content'}," +
            " ['359口令测试'])])]));"

    @Test
    fun promptRowConfirmsStaleDraft361() {
        // Real user row carries the prompt text while
        // users=0 and the draft still reads present.
        val cf = sequence(promptRowJs)
        assertFalse(cf.getBoolean("composerEmpty"))
        assertEquals("prompt-row", cf.getString("evidenceKind"))
        assertEquals(1, cf.getInt("users"))
        assertEquals(1, cf.getInt("promptRows"))
        assertEquals(0, cf.getInt("promptRowsBefore"))
        assertTrue(cf.getBoolean("sentEvidence"))
        assertTrue(confirmOk(cf))
    }

    @Test
    fun pathChangedConfirmsStaleDraft361() {
        val cf = sequence("location.pathname = '/chat/new361';")
        assertFalse(cf.getBoolean("composerEmpty"))
        assertEquals("path-changed", cf.getString("evidenceKind"))
        assertEquals("/chat/fixture", cf.getString("pathBefore"))
        assertTrue(confirmOk(cf))
    }

    @Test
    fun virtualisedRowSwapConfirms361() {
        // Row count flat: old row unmounts, new reply
        // row mounts (virtual list), draft stale.
        val cf = sequence(
            "document.querySelector(" +
                "'[data-testid=\"receive_message\"]').remove();" +
                "document.body.appendChild(mkRow('新回复'));")
        assertFalse(cf.getBoolean("composerEmpty"))
        assertEquals("row-added", cf.getString("evidenceKind"))
        assertEquals(1, cf.getInt("rowsNow"))
        assertEquals(2, cf.getInt("blocks"))
        assertTrue(confirmOk(cf))
    }

    @Test
    fun identicalReplyRowConfirms361() {
        // New reply repeats the old text verbatim;
        // text dedup must not swallow the block.
        val cf = sequence(
            "document.body.appendChild(mkRow('旧回复'));")
        assertEquals("row-added", cf.getString("evidenceKind"))
        assertEquals(2, cf.getInt("blocks"))
        assertTrue(confirmOk(cf))
    }

    @Test
    fun replyTextReplacedConfirms361() {
        // Same row element reused for the new reply:
        // text replaced and grown, draft stale.
        val cf = sequence(
            "document.querySelector(" +
                "'[data-testid=\"message_text_content\"]')" +
                ".setText('全新回复内容更长一些');")
        assertFalse(cf.getBoolean("composerEmpty"))
        assertEquals("reply-growth", cf.getString("evidenceKind"))
        assertEquals(2, cf.getInt("blocks"))
        assertTrue(cf.getInt("recvLen") >
            cf.getInt("recvLenBefore"))
        assertTrue(confirmOk(cf))
    }

    @Test
    fun placeholderTextClearConfirms361() {
        // Cleared editor carries placeholder text that
        // matches no attribute: composerEmpty stays
        // false, prompt-gone still confirms.
        val cf = sequence("ce.setText('有什么可以帮你？');")
        assertFalse(cf.getBoolean("composerEmpty"))
        assertEquals(
            "composer-cleared", cf.getString("evidenceKind"))
        assertEquals(1, cf.getInt("users"))
        assertTrue(confirmOk(cf))
    }

    @Test
    fun oldIdenticalPromptRowRejected361() {
        // Same prompt already in history at arm time;
        // click does nothing: never confirm.
        val cf = sequence("", preInsertJs = promptRowJs)
        assertFalse(cf.getBoolean("sentEvidence"))
        assertEquals(1, cf.getInt("promptRowsBefore"))
        assertFalse(confirmOk(cf))
    }

    @Test
    fun promptRowNotClickedRejected361() {
        val cf = sequence(
            "", afterSendJs = promptRowJs, doSend = false)
        assertFalse(cf.getBoolean("sentEvidence"))
        assertEquals(0, cf.getInt("armClicked"))
        assertFalse(confirmOk(cf))
    }

    @Test
    fun oldStreamingExtensionRejected361() {
        // Pre-click last reply merely extends (old
        // streaming) while the draft stays: no proof
        // this click sent anything.
        val cf = sequence(
            "document.querySelector(" +
                "'[data-testid=\"message_text_content\"]')" +
                ".setText('旧回复继续生成中');")
        assertFalse(cf.getBoolean("sentEvidence"))
        assertFalse(confirmOk(cf))
    }

    @Test
    fun baselineNotResetOnRemark361() {
        // First click truly sends (new receive row),
        // clicked is then lost (throw path) and SEND
        // marks again: the arm baseline must not be
        // reset over the landed transition.
        val set = SiteSeatScripts.scriptSet("doubao")
        val cx = Context.enter()
        try {
            cx.languageVersion = Context.VERSION_ES6
            cx.optimizationLevel = -1
            val scope = cx.initStandardObjects()
            fun eval(js: String): String = Context.toString(
                cx.evaluateString(scope, js, "doubao361", 1, null))
            eval(
                DOM_STUB + """
                var ce = el('div',
                  {'class': 'ProseMirror',
                   'contenteditable': 'true',
                   'data-placeholder': '发消息或按住说话'},
                  ['359口令测试']);
                var btn = el('button',
                  {'class': 'bg-dbx-fill-highlight',
                   'aria-label': '发送'}, []);
                btn.onClick = function () {
                  if (!window.__sentOnce) {
                    window.__sentOnce = 1;
                    document.body.appendChild(mkRow('新回复'));
                  }
                };
                document.body = el('body', {},
                  [mkRow('旧回复'), ce, btn]);
                """.trimIndent())
            JSONObject(eval(set.insert("359口令测试")))
            assertEquals("clicked", eval(set.send))
            eval("window.__wcDbArm.clicked = 0;")
            assertEquals("clicked", eval(set.send))
            val cf = JSONObject(eval(set.confirm))
            assertEquals(
                "row-added", cf.getString("evidenceKind"))
            assertTrue(cf.getBoolean("sentEvidence"))
            assertTrue(confirmOk(cf))
        } finally {
            Context.exit()
        }
    }

    @Test
    fun extractKeepsDuplicateReplyCandidates361() {
        val set = SiteSeatScripts.scriptSet("doubao")
        val cx = Context.enter()
        try {
            cx.languageVersion = Context.VERSION_ES6
            cx.optimizationLevel = -1
            val scope = cx.initStandardObjects()
            fun eval(js: String): String = Context.toString(
                cx.evaluateString(scope, js, "doubao361", 1, null))
            eval(
                DOM_STUB + """
                document.body = el('body', {},
                  [mkRow('相同回复'), mkRow('相同回复')]);
                """.trimIndent())
            val ex = JSONObject(eval(set.extract))
            val cands = ex.getJSONArray("candidates")
            assertEquals(ex.toString(), 2, cands.length())
            assertEquals("相同回复", cands.getString(0))
            assertEquals("相同回复", cands.getString(1))
        } finally {
            Context.exit()
        }
    }

    @Test
    fun latchedClearSurvivesComposerRevert() {
        val cf = sequence(
            "ce.setText('');",
            afterSendJs = "ce.setText('359口令测试');")
        assertFalse(cf.getBoolean("composerEmpty"))
        assertEquals(
            "composer-cleared", cf.getString("evidenceKind"))
        assertTrue(confirmOk(cf))
    }

    @Test
    fun unsentDraftOldAssistantOnlyRejected() {
        val cf = sequence("")
        assertFalse(cf.getBoolean("sentEvidence"))
        assertFalse(cf.getBoolean("composerEmpty"))
        assertEquals(0, cf.getInt("users"))
        assertEquals(1, cf.getInt("blocks"))
        assertFalse(confirmOk(cf))
    }

    @Test
    fun oldGeneratingPlusDraftRejected() {
        val cf = sequence("", stopBefore = true)
        assertFalse(cf.getBoolean("sentEvidence"))
        assertTrue(cf.getBoolean("generating"))
        assertEquals(1, cf.getInt("generatingBefore"))
        assertFalse(confirmOk(cf))
    }

    @Test
    fun neverTypedEmptyComposerRejected() {
        val set = SiteSeatScripts.scriptSet("doubao")
        val cx = Context.enter()
        try {
            cx.languageVersion = Context.VERSION_ES6
            cx.optimizationLevel = -1
            val scope = cx.initStandardObjects()
            fun eval(js: String): String = Context.toString(
                cx.evaluateString(scope, js, "doubao359", 1, null))
            eval(
                DOM_STUB + """
                var ce = el('div',
                  {'class': 'ProseMirror',
                   'contenteditable': 'true'}, []);
                document.body = el('body', {}, [mkRow('旧回复'), ce]);
                window.__wcDbArm = {typed: 0, qLen: 0, rows0: 1,
                  blocks0: 1, users0: 0, stop0: 0, clicked: 1,
                  latch: '', obs: null, at: Date.now()};
                """.trimIndent())
            val cf = JSONObject(eval(set.confirm))
            assertFalse(cf.getBoolean("composerEmpty"))
            assertFalse(cf.getBoolean("sentEvidence"))
            assertFalse(confirmOk(cf))
        } finally {
            Context.exit()
        }
    }

    @Test
    fun typedNotClickedEmptyRejected() {
        val set = SiteSeatScripts.scriptSet("doubao")
        val cx = Context.enter()
        try {
            cx.languageVersion = Context.VERSION_ES6
            cx.optimizationLevel = -1
            val scope = cx.initStandardObjects()
            fun eval(js: String): String = Context.toString(
                cx.evaluateString(scope, js, "doubao359", 1, null))
            eval(
                DOM_STUB + """
                var ce = el('div',
                  {'class': 'ProseMirror',
                   'contenteditable': 'true'}, ['359口令测试']);
                document.body = el('body', {}, [mkRow('旧回复'), ce]);
                """.trimIndent())
            JSONObject(eval(set.insert("359口令测试")))
            eval("ce.setText('');")
            val cf = JSONObject(eval(set.confirm))
            assertFalse(cf.getBoolean("composerEmpty"))
            assertFalse(cf.getBoolean("sentEvidence"))
            assertEquals(0, cf.getInt("armClicked"))
            assertFalse(confirmOk(cf))
        } finally {
            Context.exit()
        }
    }

    private companion object {
        // Minimal DOM + selector engine (same shapes as
        // WebSeatDoubaoRhinoTest) plus click/focus/observer
        // hooks the 359 sequence needs. Real MutationObserver
        // callbacks are microtasks; flushObservers() runs the
        // captured callbacks explicitly.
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
            function matchesSel(e, sel) {
              if (!e || !e.tagName) return false;
              return splitTop(sel, ',').some(function (g) {
                var parts = splitTop(g, ' \t');
                if (!matchPart(e, parts[parts.length - 1])) return false;
                var idx = parts.length - 2;
                var n = e.parentElement;
                while (idx >= 0 && n) {
                  if (matchPart(n, parts[idx])) idx--;
                  n = n.parentElement;
                }
                return idx < 0;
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
                offsetWidth: 100, offsetHeight: 20, style: {},
              };
              e.className = e.attrs['class'] || '';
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
              Object.defineProperty(e, 'innerText', {
                get: function () { return textOf(e); }});
              Object.defineProperty(e, 'textContent', {
                get: function () { return textOf(e); }});
              e.focus = function () {};
              e.click = function () {
                e.clicked = (e.clicked || 0) + 1;
                if (e.onClick) e.onClick();
              };
              e.dispatchEvent = function (ev) {
                if (e.onEvent) e.onEvent(ev);
                return true;
              };
              e.appendChild = function (c) {
                c.parentElement = e;
                e.children.push(c);
                return c;
              };
              e.remove = function () {
                if (e.parentElement) {
                  var i = e.parentElement.children.indexOf(e);
                  if (i >= 0) e.parentElement.children.splice(i, 1);
                  e.parentElement = null;
                }
              };
              e.setText = function (t) {
                e.children = t ? [{nodeValue: t, parentElement: e}] : [];
              };
              (children || []).forEach(function (c) {
                if (typeof c === 'string') {
                  e.children.push({nodeValue: c, parentElement: e});
                } else {
                  e.appendChild(c);
                }
              });
              return e;
            }
            function mkRow(text) {
              return el('div', {'data-testid': 'receive_message'}, [
                el('div', {'data-testid': 'message_text_content'},
                  [text])]);
            }
            function mkStop() {
              var b = el('button', {'aria-label': '停止生成'}, []);
              b.offsetWidth = 0; b.offsetHeight = 0;
              return b;
            }
            var observers = [];
            function MutationObserver(cb) {
              this.cb = cb; this.dead = false;
              observers.push(this);
            }
            MutationObserver.prototype.observe = function () {};
            MutationObserver.prototype.disconnect = function () {
              this.dead = true;
            };
            function flushObservers() {
              observers.filter(function (o) { return !o.dead; })
                .forEach(function (o) { o.cb([]); });
            }
            function KeyboardEvent(type, init) { this.type = type; }
            function InputEvent(type, init) { this.type = type; }
            var document = {
              body: el('body', {}, []),
              activeElement: null,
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
            };
            var window = {
              innerWidth: 400, innerHeight: 800,
              getComputedStyle: function () {
                return {display: 'block', visibility: 'visible'};
              },
              getSelection: function () {
                return {removeAllRanges: function () {},
                        addRange: function () {}};
              },
            };
            var getComputedStyle = window.getComputedStyle;
            var location = {
              href: 'https://www.doubao.com/chat/fixture',
              pathname: '/chat/fixture',
            };
            var NodeFilter = {SHOW_TEXT: 4};
        """.trimIndent()
    }
}
