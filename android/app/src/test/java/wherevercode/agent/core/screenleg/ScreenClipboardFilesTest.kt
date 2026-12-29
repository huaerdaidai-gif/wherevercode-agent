package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class ScreenClipboardFilesTest {

    private fun ops(): Pair<File, ScreenFileOps> {
        val root = Files.createTempDirectory("screen-files").toFile()
        return root to ScreenFileOps(root)
    }

    @Test
    fun `path fence refuses absolute and escape`() {
        val (_, ops) = ops()
        assertNull(ops.resolve("/etc/passwd"))
        assertNull(ops.resolve("../outside"))
        assertNull(ops.resolve("a/../../outside"))
        assertTrue(ops.resolve("a/b.txt") != null)
        assertTrue(ops.resolve("") != null)
    }

    @Test
    fun `write append read chunked roundtrip`() {
        val (_, ops) = ops()
        val w1 = ops.write("dir/a.bin", byteArrayOf(1, 2, 3), false, true)
        assertFalse(w1.has("error"))
        val w2 = ops.write("dir/a.bin", byteArrayOf(4, 5), true, true)
        assertEquals(5L, w2.getLong("size"))
        val r1 = ops.read("dir/a.bin", 0, 3)
        assertEquals(3, r1.getInt("bytes"))
        assertFalse(r1.getBoolean("eof"))
        assertEquals("AQID", r1.getString("content_base64"))
        val r2 = ops.read("dir/a.bin", 3, 100)
        assertTrue(r2.getBoolean("eof"))
        assertEquals(
            listOf<Byte>(4, 5),
            Base64.getDecoder().decode(r2.getString("content_base64")).toList())
        val r3 = ops.read("dir/a.bin", 99, 100)
        assertEquals(0, r3.getInt("bytes"))
        assertTrue(r3.getBoolean("eof"))
    }

    @Test
    fun `oversize chunk and missing parent are explicit errors`() {
        val (_, ops) = ops()
        val big = ops.write("a.bin",
            ByteArray(ScreenClipboardFiles.MAX_WRITE_BYTES + 1), false, true)
        assertEquals("file_chunk_too_large", big.getString("error"))
        val noParent = ops.write("no/dir/a.bin", byteArrayOf(1), false, false)
        assertEquals("file_not_found", noParent.getString("error"))
    }

    @Test
    fun `list mkdir move delete with guards`() {
        val (_, ops) = ops()
        assertTrue(ops.mkdir("d").getBoolean("created"))
        assertFalse(ops.mkdir("d").getBoolean("created"))
        ops.write("d/x.txt", "hi".toByteArray(), false, true)
        val listed = ops.list("", 10)
        assertEquals(1, listed.getInt("total"))
        assertEquals("d", listed.getJSONArray("entries")
            .getJSONObject(0).getString("name"))
        // Non-empty dir needs recursive; root itself is undeletable.
        assertEquals("file_not_empty",
            ops.delete("d", false).getString("error"))
        assertEquals("file_bad_path", ops.delete("", true).getString("error"))
        // Move refuses silent overwrite.
        ops.write("y.txt", "yo".toByteArray(), false, true)
        assertEquals("file_exists",
            ops.move("d/x.txt", "y.txt", false).getString("error"))
        val moved = ops.move("d/x.txt", "y.txt", true)
        assertFalse(moved.has("error"))
        assertEquals("hi", String(Base64.getDecoder().decode(
            ops.read("y.txt", 0, 10).getString("content_base64"))))
        assertEquals(1, ops.delete("d", true).getInt("deleted"))
        assertEquals("file_not_found",
            ops.read("d/x.txt", 0, 10).getString("error"))
    }

    @Test
    fun `move same path refused and file survives`() {
        val (root, ops) = ops()
        ops.write("a.txt", "keep".toByteArray(), false, true)
        assertEquals("file_same_path",
            ops.move("a.txt", "a.txt", true).getString("error"))
        assertEquals("file_same_path",
            ops.move("a.txt", "./a.txt", true).getString("error"))
        assertEquals("keep", File(root, "a.txt").readText())
    }

    @Test
    fun `move overwrite copy failure keeps old destination and source`() {
        val root = Files.createTempDirectory("screen-files").toFile()
        val failing = ScreenFileOps(root) { _, _ ->
            throw java.io.IOException("forced copy failure")
        }
        File(root, "src.txt").writeText("new")
        File(root, "dst.txt").writeText("old")
        val r = failing.move("src.txt", "dst.txt", true)
        assertEquals("file_move_failed", r.getString("error"))
        assertEquals("old", File(root, "dst.txt").readText())
        assertEquals("new", File(root, "src.txt").readText())
        // No staging leftovers beside the destination.
        assertEquals(setOf("src.txt", "dst.txt"),
            root.listFiles()!!.map { it.name }.toSet())
    }

    @Test
    fun `move directory overwrite replaces tree`() {
        val (root, ops) = ops()
        ops.write("src/inner.txt", "in".toByteArray(), false, true)
        ops.write("dst/stale.txt", "stale".toByteArray(), false, true)
        val r = ops.move("src", "dst", true)
        assertFalse(r.has("error"))
        assertEquals("in", File(root, "dst/inner.txt").readText())
        assertFalse(File(root, "dst/stale.txt").exists())
        assertFalse(File(root, "src").exists())
        assertEquals("file_bad_path",
            ops.move("dst", "dst/sub", true).getString("error"))
    }

    @Test
    fun `symlink components refused inside and outside`() {
        val (root, ops) = ops()
        ops.write("real.txt", "real".toByteArray(), false, true)
        val outside = Files.createTempDirectory("screen-outside").toFile()
        File(outside, "secret.txt").writeText("secret")
        val linkedIn = try {
            Files.createSymbolicLink(
                File(root, "link-in.txt").toPath(),
                File(root, "real.txt").toPath())
            Files.createSymbolicLink(
                File(root, "link-out.txt").toPath(),
                File(outside, "secret.txt").toPath())
            true
        } catch (e: Exception) { false }
        assumeTrue(linkedIn)
        assertNull(ops.resolve("link-in.txt"))
        assertNull(ops.resolve("link-out.txt"))
        assertEquals("file_bad_path",
            ops.read("link-out.txt", 0, 10).getString("error"))
        assertEquals("file_bad_path",
            ops.delete("link-in.txt", false).getString("error"))
        assertEquals("real", File(root, "real.txt").readText())
    }

    @Test
    fun `move tree with inner symlink refused inside and outside`() {
        val (root, ops) = ops()
        ops.write("real.txt", "real".toByteArray(), false, true)
        val outside = Files.createTempDirectory("screen-outside").toFile()
        File(outside, "secret.txt").writeText("secret")
        // src-in/src-out each hold a plain file plus one symlink entry.
        ops.write("src-in/plain.txt", "plain".toByteArray(), false, true)
        ops.write("src-out/plain.txt", "plain".toByteArray(), false, true)
        ops.write("dst/old.txt", "old".toByteArray(), false, true)
        val linked = try {
            Files.createSymbolicLink(
                File(root, "src-in/link.txt").toPath(),
                File(root, "real.txt").toPath())
            Files.createSymbolicLink(
                File(root, "src-out/link.txt").toPath(),
                File(outside, "secret.txt").toPath())
            true
        } catch (e: Exception) { false }
        assumeTrue(linked)
        for (src in listOf("src-in", "src-out")) {
            val r = ops.move(src, "dst", true)
            assertEquals("file_move_failed", r.getString("error"))
            // Source tree and old destination both untouched; linked
            // content (inside or outside) never copied into dst.
            assertEquals("plain", File(root, "$src/plain.txt").readText())
            assertTrue(Files.isSymbolicLink(File(root, "$src/link.txt").toPath()))
            assertEquals("old", File(root, "dst/old.txt").readText())
            assertFalse(File(root, "dst/link.txt").exists())
            assertFalse(File(root, "dst/plain.txt").exists())
        }
        assertEquals("secret", File(outside, "secret.txt").readText())
        // No staging leftovers beside the destination.
        assertEquals(setOf("real.txt", "src-in", "src-out", "dst"),
            root.listFiles()!!.map { it.name }.toSet())
    }

    @Test
    fun `move source delete failure rolls back old destination`() {
        val root = Files.createTempDirectory("screen-files").toFile()
        val failing = ScreenFileOps(root, deleteSource = { false })
        File(root, "src.txt").writeText("new")
        File(root, "dst.txt").writeText("old")
        val r = failing.move("src.txt", "dst.txt", true)
        assertEquals("file_move_failed", r.getString("error"))
        // Old destination restored, source kept, no backup/trash leftovers.
        assertEquals("old", File(root, "dst.txt").readText())
        assertEquals("new", File(root, "src.txt").readText())
        assertEquals(setOf("src.txt", "dst.txt"),
            root.listFiles()!!.map { it.name }.toSet())
        // Without an old destination the new copy is rolled back out.
        val r2 = failing.move("src.txt", "fresh.txt", false)
        assertEquals("file_move_failed", r2.getString("error"))
        assertFalse(File(root, "fresh.txt").exists())
        assertEquals("new", File(root, "src.txt").readText())
        assertEquals(setOf("src.txt", "dst.txt"),
            root.listFiles()!!.map { it.name }.toSet())
    }

    @Test
    fun `move partial source cleanup failure restores whole source and old destination`() {
        val root = Files.createTempDirectory("screen-files").toFile()
        // Realistic fault shape: delete at least one child of the source
        // backup, then fail. The source must come back whole (from the
        // verified copy), never reported intact while partially deleted.
        val partial = ScreenFileOps(root, deleteSource = { backup ->
            val victim = backup.walkTopDown()
                .firstOrNull { it.isFile }
            victim?.delete()
            false
        })
        File(root, "src").mkdirs()
        File(root, "src/a.txt").writeText("aaa")
        File(root, "src/b.txt").writeText("bbb")
        File(root, "dst").mkdirs()
        File(root, "dst/old.txt").writeText("old")
        val r = partial.move("src", "dst", true)
        assertEquals("file_move_failed", r.getString("error"))
        assertEquals("aaa", File(root, "src/a.txt").readText())
        assertEquals("bbb", File(root, "src/b.txt").readText())
        assertEquals("old", File(root, "dst/old.txt").readText())
        assertFalse(File(root, "dst/a.txt").exists())
        assertEquals(setOf("src", "dst"),
            root.listFiles()!!.map { it.name }.toSet())
        // Without an old destination the source is likewise whole and
        // no destination is left behind.
        val r2 = partial.move("src", "fresh", false)
        assertEquals("file_move_failed", r2.getString("error"))
        assertEquals("aaa", File(root, "src/a.txt").readText())
        assertEquals("bbb", File(root, "src/b.txt").readText())
        assertFalse(File(root, "fresh").exists())
        assertEquals(setOf("src", "dst"),
            root.listFiles()!!.map { it.name }.toSet())
    }

    @Test
    fun `move rollback rename failure names recoverable source copy`() {
        val root = Files.createTempDirectory("screen-files").toFile()
        // Source cleanup fails, then the rollback rename that would put
        // the verified copy back onto the source name also fails: the
        // error must name where the whole source copy is retained.
        val failing = ScreenFileOps(
            root,
            deleteSource = { false },
            renameFile = { from, to ->
                if (from.name.startsWith(".screen-move-new-") &&
                    to.name == "src") false
                else from.renameTo(to)
            })
        File(root, "src").mkdirs()
        File(root, "src/a.txt").writeText("aaa")
        File(root, "dst").mkdirs()
        File(root, "dst/old.txt").writeText("old")
        val r = failing.move("src", "dst", true)
        assertEquals("file_move_failed", r.getString("error"))
        // Old destination restored; source name absent but its whole
        // copy retained under the named staging tree, contents intact.
        assertEquals("old", File(root, "dst/old.txt").readText())
        assertFalse(File(root, "src").exists())
        val retained = root.listFiles()!!
            .filter { it.name.startsWith(".screen-move-new-") }
        assertEquals(1, retained.size)
        assertTrue(r.getString("message").contains(retained[0].name))
        assertEquals("aaa", File(retained[0], "a.txt").readText())
    }

    @Test
    fun `share target fenced file only with mime`() {
        val (_, ops) = ops()
        ops.write("docs/a.txt", "hi".toByteArray(), false, true)
        val plan = ops.shareTarget("docs/a.txt")
        assertFalse(plan.has("error"))
        assertEquals("a.txt", plan.getString("name"))
        assertEquals(2L, plan.getLong("size"))
        assertEquals("text/plain", plan.getString("mime"))
        assertEquals("file_is_dir",
            ops.shareTarget("docs").getString("error"))
        assertEquals("file_not_found",
            ops.shareTarget("nope.txt").getString("error"))
        assertEquals("file_bad_path",
            ops.shareTarget("../outside.txt").getString("error"))
        assertEquals("file_bad_path",
            ops.shareTarget("").getString("error"))
        assertEquals("application/octet-stream", mimeFor("x.bin"))
        assertEquals("image/jpeg", mimeFor("x.JPG"))
        assertTrue(ScreenClipboardFiles.ACTIONS.contains("screen_file_share"))
    }

    @Test
    fun `confirmation gate dangerous only`() {
        fun req(action: String, target: Boolean = false,
                dest: Boolean = false, overwrite: Boolean = false,
                append: Boolean = false) = ScreenFileConfirmGate.required(
            action, target, dest, overwrite, append)
        assertTrue(req("screen_file_share"))
        assertTrue(req("screen_file_delete"))
        assertTrue(req("screen_file_move", dest = true, overwrite = true))
        assertFalse(req("screen_file_move", dest = true))
        assertFalse(req("screen_file_move", overwrite = true))
        assertTrue(req("screen_file_write", target = true))
        assertFalse(req("screen_file_write", target = true, append = true))
        assertFalse(req("screen_file_write"))
        assertFalse(req("screen_file_list"))
        assertFalse(req("screen_file_read", target = true))
        assertFalse(req("screen_file_mkdir"))
    }

    @Test
    fun `strict args reject coercion and unknown keys`() {
        fun valid(action: String, json: String) =
            ScreenClipboardFiles.strictArgsValid(action, JSONObject(json))
        assertTrue(valid("screen_clipboard_get", "{}"))
        assertFalse(valid("screen_clipboard_get", "{\"junk\":1}"))
        assertTrue(valid("screen_clipboard_set", "{\"text\":\"\"}"))
        assertFalse(valid("screen_clipboard_set", "{\"text\":5}"))
        assertFalse(valid("screen_clipboard_set",
            JSONObject().put("text",
                "x".repeat(ScreenClipboardFiles.MAX_CLIPBOARD_CHARS + 1))
                .toString()))
        // A string "true" must never pass a confirm gate.
        assertFalse(valid("screen_file_delete",
            "{\"path\":\"a\",\"confirm\":\"true\"}"))
        assertFalse(valid("screen_file_write",
            "{\"path\":\"a\",\"content_base64\":\"eA==\"," +
                "\"append\":\"true\"}"))
        assertFalse(valid("screen_file_list",
            "{\"path\":\"\",\"limit\":\"5\"}"))
        assertFalse(valid("screen_file_read",
            "{\"path\":\"a\",\"offset\":-1}"))
        assertFalse(valid("screen_file_move", "{\"path\":\"a\"}"))
        assertFalse(valid("screen_file_share",
            "{\"path\":\"a\",\"junk\":1}"))
        assertTrue(valid("screen_file_move",
            "{\"path\":\"a\",\"dest_path\":\"b\"," +
                "\"overwrite\":true,\"confirm\":true}"))
    }
}
