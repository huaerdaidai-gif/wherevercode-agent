package wherevercode.agent.core.webseat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mozilla.javascript.Context
import org.mozilla.javascript.ScriptableObject

/**
 * B2/B3 (4bf3312d): Android Rhino real-behaviour fixture for the
 * Doubao extract script — the generated JS actually runs against
 * a minimal DOM (selector engine below), mirroring the iOS
 * WKWebView fixture testDoubaoExtractStrictInRealDOM. Covers
 * user row / thinking row / missing+empty text / send_message
 * absent / visible stop, asserting candidates/level/users/
 * rows/anchors. B3: send_message is NOT a default users guess
 * (no desensitised real-DOM evidence), so users stays 0 even
 * when a send_message row is present; strict rows/text primary,
 * old replies/stop kept only as fallback selectors.
 */
class WebSeatDoubaoRhinoTest {

    private fun extract(bodyJs: String, provider: String = "doubao"): JSONObject {
        val script = SiteSeatScripts.scriptSet(provider).extract
        val cx = Context.enter()
        try {
            cx.languageVersion = Context.VERSION_ES6
            cx.optimizationLevel = -1
            val scope = cx.initStandardObjects()
            val result = cx.evaluateString(
                scope, DOM_STUB + "\n" + bodyJs + "\n" + script,
                "doubao-extract", 1, null,
            )
            return JSONObject(Context.toString(result))
        } finally {
            Context.exit()
        }
    }

    private fun confirm(bodyJs: String, provider: String = "doubao"): JSONObject {
        val script = SiteSeatScripts.scriptSet(provider).confirm
        val cx = Context.enter()
        try {
            cx.languageVersion = Context.VERSION_ES6
            cx.optimizationLevel = -1
            val scope = cx.initStandardObjects()
            val result = cx.evaluateString(
                scope, DOM_STUB + "\n" + bodyJs + "\n" + script,
                "doubao-confirm", 1, null,
            )
            return JSONObject(Context.toString(result))
        } finally {
            Context.exit()
        }
    }

    private fun candidates(ex: JSONObject): List<String> {
        val arr = ex.getJSONArray("candidates")
        return (0 until arr.length()).map { arr.getString(it) }
    }

    @Test
    fun thinkingRowWithoutTextYieldsZeroCandidates() {
        val ex = extract(
            """
            document.body = el('body', {}, [
              el('div', {'data-turn': 'user'}, [el('p', {}, ['用户问题'])]),
              el('div', {'data-testid': 'receive_message'}, [
                el('div', {'class': 'markdown'}, ['思考与工具文本'])]),
              el('footer', {}, [
                el('div', {'class': 'markdown'}, ['页脚文本'])]),
            ]);
            """.trimIndent(),
        )
        assertEquals(emptyList<String>(), candidates(ex))
        assertEquals("none", ex.getString("level"))
        // users via data-turn fallback (muse1 wcUsers); the
        // send_message guess itself is gone (case 3).
        assertEquals(1, ex.getInt("users"))
        assertEquals(1, ex.getInt("rows"))
        assertFalse(ex.getBoolean("stop"))
        val anchors = ex.getJSONObject("anchors")
        assertEquals(1, anchors.getInt("dataTurn"))
        assertEquals(0, anchors.getInt("srAsst"))
        assertEquals(0, anchors.getInt("srUser"))
    }

    @Test
    fun emptyTextNodeYieldsZeroCandidates() {
        val ex = extract(
            """
            document.body = el('body', {}, [
              el('div', {'data-testid': 'receive_message'}, [
                el('div', {'data-testid': 'message_content'}, [
                  el('div', {'data-testid': 'message_text_content'}, [])]),
                el('div', {'class': 'markdown'}, ['工具文本'])]),
            ]);
            """.trimIndent(),
        )
        assertEquals(emptyList<String>(), candidates(ex))
        assertEquals("none", ex.getString("level"))
        assertEquals(0, ex.getInt("users"))
        assertEquals(1, ex.getInt("rows"))
    }

    @Test
    fun positiveRowWithUserRowAndVisibleStop() {
        val ex = extract(
            """
            document.body = el('body', {}, [
              el('div', {'data-testid': 'send_message'}, [
                el('p', {}, ['用户问题'])]),
              el('div', {'data-testid': 'union_message'}, [
                el('div', {'data-testid': 'receive_message'}, [
                  el('div', {'data-testid': 'message_content'}, [
                    el('div', {'data-testid': 'message_text_content'},
                      ['豆包回复正文'])])])]),
              el('div', {'class': 'markdown'}, ['历史与页脚文本']),
              el('button', {'aria-label': '停止生成'}, ['停止']),
            ]);
            """.trimIndent(),
        )
        assertEquals(listOf("豆包回复正文"), candidates(ex))
        assertEquals("rows", ex.getString("level"))
        // B3: send_message present but not a users guess.
        assertEquals(0, ex.getInt("users"))
        assertEquals(1, ex.getInt("rows"))
        assertTrue(ex.getBoolean("stop"))
        val anchors = ex.getJSONObject("anchors")
        assertEquals(0, anchors.getInt("srAsst"))
        assertEquals(0, anchors.getInt("srUser"))
    }

    @Test
    fun sendMessageAbsentStillExtractsStrictRow() {
        val ex = extract(
            """
            document.body = el('body', {}, [
              el('div', {'data-testid': 'receive_message'}, [
                el('div', {'data-testid': 'message_text_content'},
                  ['无用户行回复'])]),
            ]);
            """.trimIndent(),
        )
        assertEquals(listOf("无用户行回复"), candidates(ex))
        assertEquals("rows", ex.getString("level"))
        assertEquals(0, ex.getInt("users"))
        assertEquals(1, ex.getInt("rows"))
        assertFalse(ex.getBoolean("stop"))
    }

    // 355: generating is diagnostics only, never confirm
    // evidence. ProseMirror empty editor carrying placeholder /
    // zero-width text must confirm as empty (354 first
    // round confirm_unproven while blocks had not grown);
    // a real draft stays non-empty even with a zero-size
    // stop present (generating is diagnostics, never a
    // false confirm), and the opt-in must not leak.
    @Test
    fun doubaoConfirmNormalizedEmptyPlaceholderAndZeroWidth() {
        val placeholder = confirm(
            """
            var ce = el('div',
              {'class': 'ProseMirror', 'contenteditable': 'true',
               'data-placeholder': '发消息或按住说话'},
              ['发消息或按住说话']);
            ce.offsetWidth = 0; ce.offsetHeight = 0;
            document.body = el('body', {}, [ce]);
            """.trimIndent(),
        )
        assertTrue(placeholder.getBoolean("composerPresent"))
        assertTrue(placeholder.getBoolean("composerEmpty"))
        assertFalse(placeholder.getBoolean("generating"))
        val zeroWidth = confirm(
            """
            var ce = el('div',
              {'class': 'ProseMirror', 'contenteditable': 'true'},
              ['\u200b\u00a0']);
            ce.offsetWidth = 0; ce.offsetHeight = 0;
            document.body = el('body', {}, [ce]);
            """.trimIndent(),
        )
        assertTrue(zeroWidth.getBoolean("composerEmpty"))
        assertEquals(0, zeroWidth.getInt("composerLenNorm"))
    }

    @Test
    fun doubaoConfirmDraftStaysNonEmptyWithZeroSizeStop() {
        val draft = confirm(
            """
            var ce = el('div',
              {'class': 'ProseMirror', 'contenteditable': 'true',
               'data-placeholder': '发消息或按住说话'},
              ['未发草稿']);
            ce.offsetWidth = 0; ce.offsetHeight = 0;
            var stop = el('button', {'aria-label': '停止生成'}, []);
            stop.offsetWidth = 0; stop.offsetHeight = 0;
            document.body = el('body', {}, [ce, stop]);
            """.trimIndent(),
        )
        assertTrue(draft.getBoolean("composerPresent"))
        assertFalse(draft.getBoolean("composerEmpty"))
        assertTrue(draft.getBoolean("generating"))
    }

    @Test
    fun grokConfirmPlaceholderNotNormalizedEmpty() {
        // Negative: confirmNormalizedEmpty must not leak.
        val out = confirm(
            """
            var ce = el('div',
              {'class': 'ProseMirror', 'contenteditable': 'true',
               'data-placeholder': 'Ask anything'},
              ['Ask anything']);
            document.body = el('body', {}, [ce]);
            """.trimIndent(), provider = "grok",
        )
        assertTrue(out.getBoolean("composerPresent"))
        assertFalse(out.getBoolean("composerEmpty"))
        assertFalse(out.has("generating"))
    }

    @Test
    fun doubaoExtractZeroSizeStopCountsAndEmptyPolls75() {
        val ex = extract(
            """
            var stop = el('button', {'aria-label': '停止生成'}, []);
            stop.offsetWidth = 0; stop.offsetHeight = 0;
            document.body = el('body', {}, [
              el('div', {'data-testid': 'receive_message'}, [
                el('div', {'data-testid': 'message_text_content'},
                  ['豆包回复正文'])]),
              stop,
            ]);
            """.trimIndent(),
        )
        assertEquals(listOf("豆包回复正文"), candidates(ex))
        assertTrue(ex.getBoolean("stop"))
        assertTrue(ex.getBoolean("stopStrong"))
        assertEquals(75, ex.getInt("emptyPolls"))
    }

    @Test
    fun gptZeroSizeStopAndGeneratingSrCountAsGenerating() {
        // 344 device shape: submitted, no assistant row yet,
        // stop control zero-size screen-off, sr status says
        // ChatGPT is responding. Must read as generating.
        val ex = extract(
            """
            var stop = el('button', {'data-testid': 'stop-button'}, []);
            stop.offsetWidth = 0; stop.offsetHeight = 0;
            document.body = el('body', {}, [
              el('div', {'data-message-author-role': 'user'},
                [el('p', {}, ['问题'])]),
              el('div', {'class': 'sr-only'}, ['ChatGPT 正在回应']),
              stop,
            ]);
            """.trimIndent(), provider = "gpt",
        )
        assertEquals(emptyList<String>(), candidates(ex))
        assertTrue(ex.getBoolean("stop"))
        assertEquals(150, ex.getInt("emptyPolls"))
    }

    @Test
    fun grokZeroSizeStopAndGptSrDoNotCountAsGenerating() {
        // Negative guard: GPT opt-ins must not leak to Grok.
        val ex = extract(
            """
            var stop = el('button', {'aria-label': 'Stop'}, []);
            stop.offsetWidth = 0; stop.offsetHeight = 0;
            document.body = el('body', {}, [
              el('div', {'class': 'sr-only'}, ['ChatGPT 正在回应']),
              stop,
            ]);
            """.trimIndent(), provider = "grok",
        )
        assertFalse(ex.getBoolean("stop"))
        assertEquals(20, ex.getInt("emptyPolls"))
    }

    private companion object {
        // Minimal DOM: element tree + selector engine covering
        // the selector shapes the generated prelude uses (tag,
        // .class, #id, [attr], [attr=v], [attr*=v], [attr^=v],
        // optional i flag, descendant combinator, comma groups).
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
            var document = {
              body: el('body', {}, []),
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
