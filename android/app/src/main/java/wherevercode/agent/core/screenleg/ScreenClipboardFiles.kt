package wherevercode.agent.core.screenleg

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Clipboard + file operations for the screen leg (full phone control).
 *
 * Safety shape, same as the rest of the screen leg: only the coordinator
 * seat may dispatch (enforced server-side), every operation is audited
 * by path only (never content), and file paths are fenced inside one of
 * two roots:
 *  - "app":    app external files dir (always writable, no permission)
 *  - "shared": shared storage root (/sdcard); without all-files access
 *              the OS refuses and the failure is reported explicitly,
 *              never faked as success.
 * Absolute paths and `..`/symlink escapes out of the root are refused.
 * Reads/writes are chunked because the command channel caps args at
 * 8000 chars and results at 60000 chars server-side.
 */
object ScreenClipboardFiles {

    const val MAX_CLIPBOARD_CHARS = 30000
    const val MAX_READ_BYTES = 32768
    const val MAX_WRITE_BYTES = 3800
    const val MAX_LIST_ENTRIES = 200
    const val MAX_DELETE_ENTRIES = 1000

    val ACTIONS = setOf(
        "screen_clipboard_get", "screen_clipboard_set",
        "screen_file_list", "screen_file_read", "screen_file_write",
        "screen_file_mkdir", "screen_file_delete", "screen_file_move",
    )

    fun handle(context: Context, action: String, args: JSONObject,
               audit: (String, String, String) -> Unit): JSONObject {
        return when (action) {
            "screen_clipboard_get" -> clipboardGet(context, audit)
            "screen_clipboard_set" -> clipboardSet(context, args, audit)
            else -> fileOp(context, action, args, audit)
        }
    }

    // ---- clipboard -------------------------------------------------

    private fun clipboard(context: Context): ClipboardManager? =
        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    /** Clipboard access is main-thread bound on some OEM builds. */
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var result: Result<T>? = null
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            result = runCatching(block)
            latch.countDown()
        }
        if (!latch.await(10, TimeUnit.SECONDS)) {
            throw IllegalStateException("clipboard main-thread timeout")
        }
        return result!!.getOrThrow()
    }

    private fun clipboardGet(context: Context,
                             audit: (String, String, String) -> Unit): JSONObject {
        val cm = clipboard(context)
            ?: return error("clipboard_unavailable", "剪贴板服务不可用")
        val clip = onMain { cm.primaryClip }
        // Android 10+: background apps cannot read the clipboard; the OS
        // hands back null/empty instead of an error. Say so explicitly
        // rather than reporting an empty clipboard as fact.
        if (clip == null || clip.itemCount == 0) {
            audit("clipboard_get", "", "empty_or_blocked")
            return JSONObject()
                .put("has_text", false)
                .put("text", JSONObject.NULL)
                .put("note", "剪贴板为空，或系统因后台限制拒绝读取（Android 10+ 仅前台 App/输入法可读）")
        }
        val item = clip.getItemAt(0)
        val text = item.coerceToText(context)?.toString()
        if (text == null) {
            audit("clipboard_get", "", "non_text")
            return JSONObject()
                .put("has_text", false)
                .put("text", JSONObject.NULL)
                .put("mime_types", JSONArray().apply {
                    val desc = clip.description
                    for (i in 0 until desc.mimeTypeCount) put(desc.getMimeType(i))
                })
                .put("note", "剪贴板内容不是文本")
        }
        val truncated = text.length > MAX_CLIPBOARD_CHARS
        audit("clipboard_get", "len=${text.length}", "ok")
        return JSONObject()
            .put("has_text", true)
            .put("text", if (truncated) text.substring(0, MAX_CLIPBOARD_CHARS) else text)
            .put("length", text.length)
            .put("truncated", truncated)
    }

    private fun clipboardSet(context: Context, args: JSONObject,
                             audit: (String, String, String) -> Unit): JSONObject {
        if (!args.has("text")) {
            return error("screen_bad_args", "text 必填（可为空字符串清空）")
        }
        val text = args.optString("text")
        val cm = clipboard(context)
            ?: return error("clipboard_unavailable", "剪贴板服务不可用")
        onMain {
            val clip = ClipData.newPlainText("wherevercode", text)
            if (Build.VERSION.SDK_INT >= 33) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                }
            }
            cm.setPrimaryClip(clip)
        }
        audit("clipboard_set", "len=${text.length}", "ok")
        return JSONObject().put("set", true).put("length", text.length)
    }

    // ---- files -----------------------------------------------------

    fun rootDir(context: Context, root: String): File? = when (root) {
        "app" -> context.getExternalFilesDir(null) ?: context.filesDir
        "shared" -> Environment.getExternalStorageDirectory()
        else -> null
    }

    private fun fileOp(context: Context, action: String, args: JSONObject,
                       audit: (String, String, String) -> Unit): JSONObject {
        val rootName = args.optString("root", "app").ifBlank { "app" }
        val root = rootDir(context, rootName)
            ?: return error("screen_bad_args", "root 只许 app/shared")
        val ops = ScreenFileOps(root)
        val path = args.optString("path")
        val result = when (action) {
            "screen_file_list" -> ops.list(path, args.optInt("limit", MAX_LIST_ENTRIES))
            "screen_file_read" -> ops.read(path, args.optLong("offset", 0),
                args.optInt("limit", MAX_READ_BYTES))
            "screen_file_write" -> {
                val b64 = args.optString("content_base64")
                val bytes = try {
                    java.util.Base64.getMimeDecoder().decode(b64)
                } catch (e: IllegalArgumentException) {
                    return error("screen_bad_args", "content_base64 不是合法 base64")
                }
                ops.write(path, bytes, args.optBoolean("append", false),
                    args.optBoolean("create_dirs", true))
            }
            "screen_file_mkdir" -> ops.mkdir(path)
            "screen_file_delete" -> ops.delete(path, args.optBoolean("recursive", false))
            "screen_file_move" -> ops.move(path, args.optString("dest_path"),
                args.optBoolean("overwrite", false))
            else -> return error("screen_unknown_action", "不支持的屏幕腿操作：$action")
        }
        val outcome = if (result.has("error")) result.optString("error") else "ok"
        audit(action.removePrefix("screen_"), "$rootName:$path", outcome)
        return result.put("root", rootName)
    }

    fun error(code: String, message: String): JSONObject =
        JSONObject().put("error", code).put("message", message)
}

/**
 * Pure file operations fenced inside [root]; unit-testable on a temp dir.
 * Every failure is an explicit error object, never a silent empty reply.
 */
class ScreenFileOps(private val root: File) {

    /** Resolve [path] inside root; null when it escapes or is absolute. */
    fun resolve(path: String): File? {
        val trimmed = path.trim()
        if (trimmed.startsWith("/") || trimmed.startsWith("\\")) return null
        val rootCanon = root.canonicalFile
        val target = if (trimmed.isEmpty() || trimmed == ".") rootCanon
            else File(rootCanon, trimmed).canonicalFile
        val rootPath = rootCanon.path
        if (target.path != rootPath &&
            !target.path.startsWith(rootPath + File.separator)) return null
        return target
    }

    private fun rel(file: File): String =
        file.canonicalFile.path.removePrefix(root.canonicalFile.path)
            .removePrefix(File.separator)

    private fun badPath() = ScreenClipboardFiles.error(
        "file_bad_path", "path 必须是根目录内的相对路径（不许绝对路径或 .. 逃逸）")

    fun list(path: String, limit: Int): JSONObject {
        val dir = resolve(path) ?: return badPath()
        if (!dir.exists()) return ScreenClipboardFiles.error(
            "file_not_found", "不存在：$path")
        if (!dir.isDirectory) return ScreenClipboardFiles.error(
            "file_not_dir", "不是目录：$path")
        val children = dir.listFiles()
            ?: return ScreenClipboardFiles.error(
                "file_permission_denied",
                "无权列目录（shared 根需全部文件访问权限）：$path")
        val cap = limit.coerceIn(1, ScreenClipboardFiles.MAX_LIST_ENTRIES)
        val sorted = children.sortedWith(
            compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
        val entries = JSONArray()
        sorted.take(cap).forEach { f ->
            entries.put(JSONObject()
                .put("name", f.name)
                .put("path", rel(f))
                .put("is_dir", f.isDirectory)
                .put("size", if (f.isDirectory) JSONObject.NULL else f.length())
                .put("modified_ms", f.lastModified()))
        }
        return JSONObject()
            .put("path", rel(dir))
            .put("entries", entries)
            .put("total", sorted.size)
            .put("truncated", sorted.size > cap)
    }

    fun read(path: String, offset: Long, limit: Int): JSONObject {
        val file = resolve(path) ?: return badPath()
        if (!file.exists()) return ScreenClipboardFiles.error(
            "file_not_found", "不存在：$path")
        if (file.isDirectory) return ScreenClipboardFiles.error(
            "file_is_dir", "是目录，用 screen_file_list：$path")
        if (offset < 0) return ScreenClipboardFiles.error(
            "screen_bad_args", "offset 不许为负")
        val size = file.length()
        val cap = limit.coerceIn(1, ScreenClipboardFiles.MAX_READ_BYTES)
        if (offset >= size) {
            return JSONObject().put("path", rel(file)).put("size", size)
                .put("offset", offset).put("bytes", 0)
                .put("content_base64", "").put("eof", true)
        }
        val want = minOf(cap.toLong(), size - offset).toInt()
        val buf = ByteArray(want)
        val got = try {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(offset)
                var read = 0
                while (read < want) {
                    val n = raf.read(buf, read, want - read)
                    if (n < 0) break
                    read += n
                }
                read
            }
        } catch (e: Exception) {
            return ScreenClipboardFiles.error(
                "file_permission_denied", "读取失败（权限？）：${e.message}")
        }
        return JSONObject()
            .put("path", rel(file))
            .put("size", size)
            .put("offset", offset)
            .put("bytes", got)
            .put("content_base64",
                java.util.Base64.getEncoder().encodeToString(buf.copyOf(got)))
            .put("eof", offset + got >= size)
    }

    fun write(path: String, bytes: ByteArray, append: Boolean,
              createDirs: Boolean): JSONObject {
        if (bytes.size > ScreenClipboardFiles.MAX_WRITE_BYTES) {
            return ScreenClipboardFiles.error("file_chunk_too_large",
                "单片上限 ${ScreenClipboardFiles.MAX_WRITE_BYTES} 字节，" +
                    "大文件用 append=true 分片续写")
        }
        val file = resolve(path) ?: return badPath()
        if (file.path == root.canonicalFile.path) return badPath()
        if (file.isDirectory) return ScreenClipboardFiles.error(
            "file_is_dir", "目标是目录：$path")
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            if (!createDirs) return ScreenClipboardFiles.error(
                "file_not_found", "父目录不存在：$path")
            if (!parent.mkdirs()) return ScreenClipboardFiles.error(
                "file_permission_denied",
                "建父目录失败（shared 根需全部文件访问权限）：$path")
        }
        try {
            FileOutputStream(file, append).use { it.write(bytes) }
        } catch (e: Exception) {
            return ScreenClipboardFiles.error(
                "file_permission_denied", "写入失败（权限？）：${e.message}")
        }
        return JSONObject()
            .put("path", rel(file))
            .put("written", bytes.size)
            .put("append", append)
            .put("size", file.length())
    }

    fun mkdir(path: String): JSONObject {
        val dir = resolve(path) ?: return badPath()
        if (dir.exists()) {
            return if (dir.isDirectory) JSONObject()
                .put("path", rel(dir)).put("created", false)
            else ScreenClipboardFiles.error("file_exists", "已存在且不是目录：$path")
        }
        if (!dir.mkdirs()) return ScreenClipboardFiles.error(
            "file_permission_denied",
            "建目录失败（shared 根需全部文件访问权限）：$path")
        return JSONObject().put("path", rel(dir)).put("created", true)
    }

    fun delete(path: String, recursive: Boolean): JSONObject {
        val target = resolve(path) ?: return badPath()
        if (target.path == root.canonicalFile.path) {
            return ScreenClipboardFiles.error(
                "file_bad_path", "不许删除根目录本身")
        }
        if (!target.exists()) return ScreenClipboardFiles.error(
            "file_not_found", "不存在：$path")
        var count = 0
        if (target.isDirectory) {
            val all = target.walkBottomUp().toList()
            if (all.size > 1 && !recursive) {
                return ScreenClipboardFiles.error("file_not_empty",
                    "目录非空，确认后带 recursive=true：$path")
            }
            if (all.size > ScreenClipboardFiles.MAX_DELETE_ENTRIES) {
                return ScreenClipboardFiles.error("file_too_many",
                    "条目超过 ${ScreenClipboardFiles.MAX_DELETE_ENTRIES}，分批删：$path")
            }
            for (f in all) {
                if (!f.delete()) return ScreenClipboardFiles.error(
                    "file_permission_denied", "删除失败：${rel(f)}")
                count++
            }
        } else {
            if (!target.delete()) return ScreenClipboardFiles.error(
                "file_permission_denied", "删除失败：$path")
            count = 1
        }
        return JSONObject().put("path", rel(target)).put("deleted", count)
    }

    fun move(path: String, destPath: String, overwrite: Boolean): JSONObject {
        if (destPath.isBlank()) return ScreenClipboardFiles.error(
            "screen_bad_args", "dest_path 必填")
        val src = resolve(path) ?: return badPath()
        val dst = resolve(destPath) ?: return badPath()
        if (src.path == root.canonicalFile.path ||
            dst.path == root.canonicalFile.path) return badPath()
        if (!src.exists()) return ScreenClipboardFiles.error(
            "file_not_found", "不存在：$path")
        if (dst.exists()) {
            if (!overwrite) return ScreenClipboardFiles.error(
                "file_exists", "目标已存在，确认后带 overwrite=true：$destPath")
            val cleared = delete(destPath, recursive = true)
            if (cleared.has("error")) return cleared
        }
        dst.parentFile?.mkdirs()
        if (src.renameTo(dst)) {
            return JSONObject().put("path", rel(dst)).put("moved", true)
        }
        // Cross-filesystem fallback: copy then delete (files only).
        if (src.isDirectory) return ScreenClipboardFiles.error(
            "file_move_failed", "跨文件系统移动目录不支持：$path")
        try {
            src.inputStream().use { input ->
                FileOutputStream(dst).use { input.copyTo(it) }
            }
        } catch (e: Exception) {
            return ScreenClipboardFiles.error(
                "file_permission_denied", "移动复制失败：${e.message}")
        }
        if (!src.delete()) return ScreenClipboardFiles.error(
            "file_move_failed", "已复制到 $destPath 但源删除失败，未假报成功")
        return JSONObject().put("path", rel(dst)).put("moved", true)
    }
}
