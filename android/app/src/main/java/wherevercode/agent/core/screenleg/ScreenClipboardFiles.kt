package wherevercode.agent.core.screenleg

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Clipboard + file operations for the screen leg (full phone control).
 *
 * Safety shape, same as the rest of the screen leg: only the coordinator
 * seat may dispatch (enforced server-side), every operation is audited
 * by root + path length only (never path or content), and file paths
 * are fenced inside one of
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
    const val MAX_SHARE_BYTES = 64L * 1024 * 1024

    val ACTIONS = setOf(
        "screen_clipboard_get", "screen_clipboard_set",
        "screen_file_list", "screen_file_read", "screen_file_write",
        "screen_file_mkdir", "screen_file_delete", "screen_file_move",
        "screen_file_share",
    )

    fun handle(context: Context, action: String, args: JSONObject,
               audit: (String, String, String) -> Unit): JSONObject {
        if (!strictArgsValid(action, args)) {
            return error("screen_bad_args", "$action 参数不合法")
        }
        return when (action) {
            "screen_clipboard_get" -> clipboardGet(context, audit)
            "screen_clipboard_set" -> clipboardSet(context, args, audit)
            else -> fileOp(context, action, args, audit)
        }
    }


    /** Exact keys + raw JSON types; opt* coercion never passes a
     *  confirm/overwrite gate or an integer bound. Mirrors server. */
    internal fun strictArgsValid(action: String, args: JSONObject): Boolean {
        val keys = mutableSetOf<String>()
        val it = args.keys()
        while (it.hasNext()) keys += it.next()
        fun keysOk(vararg allowed: String) = keys.all { it in allowed }
        fun strOk(key: String, max: Int): Boolean =
            !args.has(key) || (args.opt(key) is String &&
                (args.opt(key) as String).length <= max)
        fun intOk(key: String, lo: Long, hi: Long): Boolean {
            if (!args.has(key)) return true
            val v = when (val raw = args.opt(key)) {
                is Int -> raw.toLong()
                is Long -> raw
                else -> return false
            }
            return v in lo..hi
        }
        fun boolOk(key: String) =
            !args.has(key) || args.opt(key) is Boolean
        fun pathOk(key: String, required: Boolean): Boolean {
            if (!args.has(key)) return !required
            val v = args.opt(key) as? String ?: return false
            return v.length <= 1024 &&
                v.none { ch -> ch.code < 32 || ch.code == 127 } &&
                (!required || v.isNotBlank())
        }
        fun rootOk(): Boolean {
            if (!args.has("root")) return true
            val v = args.opt("root") as? String ?: return false
            return v.trim().lowercase() in setOf("", "app", "shared")
        }
        return when (action) {
            "screen_clipboard_get" -> keys.isEmpty()
            "screen_clipboard_set" -> keysOk("text") &&
                args.has("text") && strOk("text", MAX_CLIPBOARD_CHARS)
            "screen_file_list" -> keysOk("root", "path", "limit") &&
                rootOk() && pathOk("path", false) &&
                intOk("limit", 1, MAX_LIST_ENTRIES.toLong())
            "screen_file_read" ->
                keysOk("root", "path", "offset", "limit") &&
                rootOk() && pathOk("path", true) &&
                intOk("offset", 0, Long.MAX_VALUE) &&
                intOk("limit", 1, MAX_READ_BYTES.toLong())
            "screen_file_write" -> keysOk("root", "path",
                "content_base64", "append", "create_dirs", "confirm") &&
                rootOk() && pathOk("path", true) &&
                args.has("content_base64") &&
                strOk("content_base64", 8192) &&
                boolOk("append") && boolOk("create_dirs") &&
                boolOk("confirm")
            "screen_file_mkdir" -> keysOk("root", "path") &&
                rootOk() && pathOk("path", true)
            "screen_file_delete" ->
                keysOk("root", "path", "recursive", "confirm") &&
                rootOk() && pathOk("path", true) &&
                boolOk("recursive") && boolOk("confirm")
            "screen_file_move" -> keysOk("root", "path", "dest_path",
                "overwrite", "confirm") &&
                rootOk() && pathOk("path", true) &&
                pathOk("dest_path", true) &&
                boolOk("overwrite") && boolOk("confirm")
            "screen_file_share" -> keysOk("root", "path", "confirm") &&
                rootOk() && pathOk("path", true) && boolOk("confirm")
            else -> false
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
        if (text.length > MAX_CLIPBOARD_CHARS) {
            return error("screen_bad_args",
                "text 超过 $MAX_CLIPBOARD_CHARS 字符上限")
        }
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
        // Dangerous-operation confirmation gate (965): share/delete
        // always, move/write only when they would overwrite existing
        // content. Explicit confirm=true is required; the recursive /
        // overwrite flags alone no longer double as confirmation.
        // Read/list/mkdir/append/new-file write stay ungated so the
        // already-working paths do not change.
        val confirm = args.optBoolean("confirm", false)
        if (!confirm && ScreenFileConfirmGate.required(
                action,
                targetExists = ops.exists(path),
                destExists = ops.exists(args.optString("dest_path")),
                overwrite = args.optBoolean("overwrite", false),
                append = args.optBoolean("append", false))) {
            audit(action.removePrefix("screen_"),
                "root=$rootName path_len=${path.length}",
                "file_confirmation_required")
            return error("file_confirmation_required",
                "危险操作需确认：核对目标后带 confirm=true 重发")
                .put("needs_confirmation", true).put("root", rootName)
        }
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
            "screen_file_share" -> shareFile(context, ops, path)
            else -> return error("screen_unknown_action", "不支持的屏幕腿操作：$action")
        }
        val outcome = if (result.has("error")) result.optString("error") else "ok"
        audit(action.removePrefix("screen_"),
                "root=$rootName path_len=${path.length}", outcome)
        return result.put("root", rootName)
    }

    /**
     * Share one fenced file through the system chooser. The file is
     * staged into cache/screen-share/ (the only share-exposed
     * FileProvider path) and granted read-only to the target the
     * owner picks in the chooser; nothing is sent before that pick.
     * Audit (in fileOp) records root + path length only.
     */
    private fun shareFile(context: Context, ops: ScreenFileOps,
                          path: String): JSONObject {
        val plan = ops.shareTarget(path)
        if (plan.has("error")) return plan
        val src = ops.resolve(path)
            ?: return error("file_bad_path", "path 必须是根目录内的相对路径")
        val shareRoot = File(context.cacheDir, "screen-share")
        // Prune stale staged copies so shared content does not pile
        // up in cache; the fresh stage below is never pruned.
        val cutoff = System.currentTimeMillis() - 60 * 60 * 1000L
        shareRoot.listFiles()?.forEach { old ->
            if (old.lastModified() < cutoff) {
                ScreenFileOps.deleteTree(old)
            }
        }
        val stageDir = File(shareRoot, UUID.randomUUID().toString())
        if (!stageDir.mkdirs() && !stageDir.isDirectory) {
            return error("file_share_failed", "建分享暂存目录失败")
        }
        val staged = File(stageDir, src.name)
        try {
            src.inputStream().use { input ->
                FileOutputStream(staged).use { input.copyTo(it) }
            }
            check(staged.length() == src.length()) { "暂存文件大小不一致" }
        } catch (e: Exception) {
            ScreenFileOps.deleteTree(stageDir)
            return error("file_share_failed",
                "分享暂存失败（权限？）：${e.message}")
        }
        val uri = try {
            FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", staged)
        } catch (e: Exception) {
            ScreenFileOps.deleteTree(stageDir)
            return error("file_share_failed", "生成分享 URI 失败：${e.message}")
        }
        val mime = plan.optString("mime", "application/octet-stream")
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "分享文件").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(chooser)
        } catch (e: Exception) {
            ScreenFileOps.deleteTree(stageDir)
            return error("file_share_no_target",
                "打开系统分享面板失败：${e.message}")
        }
        return plan
            .put("chooser_launched", true)
            .put("needs_user_pick", true)
            .put("note", "已打开系统分享面板，目标由机主在面板选择；未选则不发送")
    }

    fun error(code: String, message: String): JSONObject =
        JSONObject().put("error", code).put("message", message)
}

/**
 * Pure file operations fenced inside [root]; unit-testable on a temp dir.
 * Every failure is an explicit error object, never a silent empty reply.
 */
class ScreenFileOps(
    private val root: File,
    // Injectable so tests can force a source-delete failure after the swap
    // and prove the old destination is rolled back, not lost. Declared
    // before copyFile so existing trailing-lambda callers still bind it.
    private val deleteSource: (File) -> Boolean = { deleteTree(it) },
    // Injectable so tests can force a rollback rename failure and prove
    // the recoverable backup location is reported, never silently lost.
    private val renameFile: (File, File) -> Boolean =
        { from, to -> from.renameTo(to) },
    // Injectable so tests can force a staging-copy failure and prove the
    // old destination survives an overwrite attempt.
    private val copyFile: (File, File) -> Unit = { from, to ->
        from.inputStream().use { input ->
            FileOutputStream(to).use { input.copyTo(it) }
        }
    },
) {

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
        // Symlink policy: any symlink component under the root is refused,
        // whether it points outside (escape) or inside (would silently
        // redirect read/write/delete onto the target entity). Compare each
        // lexical prefix with its canonical form; a mismatch means a link.
        val parts = mutableListOf<String>()
        for (part in trimmed.split('/', '\\')) {
            when {
                part.isEmpty() || part == "." -> Unit
                part == ".." -> {
                    if (parts.isEmpty()) return null
                    parts.removeAt(parts.lastIndex)
                }
                else -> parts.add(part)
            }
        }
        var prefix = rootCanon
        for (part in parts) {
            prefix = File(prefix, part)
            if (prefix.canonicalPath != prefix.absolutePath) return null
        }
        return target
    }

    private fun rel(file: File): String =
        file.canonicalFile.path.removePrefix(root.canonicalFile.path)
            .removePrefix(File.separator)

    private fun badPath() = ScreenClipboardFiles.error(
        "file_bad_path", "path 必须是根目录内的相对路径（不许绝对路径或 .. 逃逸）")

    fun exists(path: String): Boolean =
        path.isNotBlank() && resolve(path)?.exists() == true

    /** Validate a share request inside the fence; no content read. */
    fun shareTarget(path: String): JSONObject {
        val file = resolve(path) ?: return badPath()
        if (file.path == root.canonicalFile.path) return badPath()
        if (!file.exists()) return ScreenClipboardFiles.error(
            "file_not_found", "不存在：$path")
        if (file.isDirectory) return ScreenClipboardFiles.error(
            "file_is_dir", "分享只许单个文件，不许目录：$path")
        val size = file.length()
        if (size > ScreenClipboardFiles.MAX_SHARE_BYTES) {
            return ScreenClipboardFiles.error("file_too_large_for_share",
                "文件超过分享上限 ${ScreenClipboardFiles.MAX_SHARE_BYTES} 字节：$path")
        }
        return JSONObject()
            .put("path", rel(file))
            .put("name", file.name)
            .put("size", size)
            .put("mime", mimeFor(file.name))
    }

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
            // Manual NOFOLLOW traversal: a symlink entry inside the tree
            // is unlinked itself, never descended into its target.
            val all = mutableListOf<File>()
            val stack = ArrayDeque<File>()
            stack.addLast(target)
            while (stack.isNotEmpty()) {
                val entry = stack.removeLast()
                all.add(entry)
                if (entry.isDirectory &&
                    !Files.isSymbolicLink(entry.toPath())) {
                    entry.listFiles()?.forEach { stack.addLast(it) }
                }
            }
            all.reverse()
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
        // Same canonical path: refuse before touching anything, otherwise
        // overwrite would delete the source itself.
        if (src.canonicalPath == dst.canonicalPath) {
            return ScreenClipboardFiles.error(
                "file_same_path", "源与目标是同一路径，拒绝移动：$path")
        }
        if (src.isDirectory &&
            dst.canonicalPath.startsWith(src.canonicalPath + File.separator)) {
            return ScreenClipboardFiles.error(
                "file_bad_path", "不许把目录移动到自身子目录：$destPath")
        }
        if (dst.exists() && !overwrite) return ScreenClipboardFiles.error(
            "file_exists", "目标已存在，确认后带 overwrite=true：$destPath")
        val parent = dst.parentFile ?: return badPath()
        if (!parent.exists() && !parent.mkdirs()) {
            return ScreenClipboardFiles.error(
                "file_permission_denied", "建目标父目录失败：$destPath")
        }
        // Safe replace, commit order chosen so no recursive delete ever
        // runs on the only copy of the source:
        // 1. Stage a verified copy beside the destination; src and any
        //    existing dst are untouched, so a copy failure keeps both.
        val stage = File(parent, ".screen-move-${UUID.randomUUID()}.tmp")
        try {
            stageCopy(src, stage)
        } catch (e: Exception) {
            deleteTreeQuietly(stage)
            return ScreenClipboardFiles.error(
                "file_move_failed",
                "移动暂存复制失败，源与旧目标均保留：${e.message}")
        }
        // 2. Atomically rename the source itself to a same-parent backup.
        //    From here the source data lives at srcBackup (plus the
        //    verified stage copy); nothing is recursively deleted yet,
        //    so any later failure can restore the source name intact.
        val srcParent = src.parentFile ?: return badPath()
        val srcBackup = File(srcParent,
            ".screen-move-src-${UUID.randomUUID()}.tmp")
        if (!renameFile(src, srcBackup)) {
            deleteTreeQuietly(stage)
            return ScreenClipboardFiles.error(
                "file_move_failed", "源暂存改名失败，未移动：$path")
        }
        // Restores the source name from its backup; on failure the
        // backup stays put and its name is the recoverable location.
        fun restoreSource(): String? =
            if (renameFile(srcBackup, src)) null
            else "源备份保留于 ${srcBackup.name}，请人工恢复"
        var backup: File? = null
        if (dst.exists()) {
            backup = File(parent, ".screen-move-old-${UUID.randomUUID()}.tmp")
            if (!renameFile(dst, backup)) {
                deleteTreeQuietly(stage)
                val note = restoreSource()
                return ScreenClipboardFiles.error(
                    "file_move_failed",
                    "旧目标暂存失败，未覆盖：$destPath" +
                        if (note == null) "，源已恢复" else "，$note")
            }
        }
        if (!renameFile(stage, dst)) {
            // Roll the old destination and the source name back before
            // reporting failure; keep any backup that could not return.
            val restored = backup?.let { renameFile(it, dst) } ?: true
            deleteTreeQuietly(stage)
            val note = restoreSource()
            val parts = mutableListOf(
                if (restored) "目标换位失败，旧目标已恢复：$destPath"
                else "目标换位失败且旧目标恢复失败，旧目标暂存于 ${backup?.name}")
            parts += note ?: "源已恢复"
            return ScreenClipboardFiles.error(
                "file_move_failed", parts.joinToString("，"))
        }
        // 3. Destination now holds the verified copy. Only now clean up
        //    the source backup: a partial recursive delete here can
        //    only damage that duplicate, never the sole source copy.
        val srcGone = try { deleteSource(srcBackup) } catch (_: Exception) { false }
        if (!srcGone) {
            // Roll back with the verified copy: move the new dst aside,
            // restore the old destination, then rename the verified
            // copy onto the source name so the source tree is whole
            // again even though its backup was partially deleted.
            val trash = File(parent, ".screen-move-new-${UUID.randomUUID()}.tmp")
            if (!renameFile(dst, trash)) {
                return ScreenClipboardFiles.error(
                    "file_move_failed",
                    "源备份清理失败且新目标无法移开回滚，目标保留新内容：$destPath" +
                        (if (backup != null)
                            "，旧目标备份保留于 ${backup.name}，请人工恢复" else "") +
                        "，源备份残留于 ${srcBackup.name}")
            }
            val restored = backup?.let { renameFile(it, dst) } ?: true
            if (!restored) {
                // Put the new destination back so the path is not left
                // empty, and keep both backups for manual recovery.
                val newBack = renameFile(trash, dst)
                return ScreenClipboardFiles.error(
                    "file_move_failed",
                    "源备份清理失败且旧目标恢复失败，旧目标备份保留于 ${backup?.name}" +
                        (if (newBack) "，目标保留新内容：$destPath"
                         else "，新内容暂存于 ${trash.name}") +
                        "，源备份残留于 ${srcBackup.name}")
            }
            if (!renameFile(trash, src)) {
                // Old destination is back; the whole source copy is the
                // verified trash tree, named here for manual recovery.
                return ScreenClipboardFiles.error(
                    "file_move_failed",
                    "源备份清理失败，已回滚旧目标，源完整副本暂存于 ${trash.name}" +
                        "，请人工恢复为 $path，源备份残留于 ${srcBackup.name}")
            }
            // Source name restored whole from the verified copy; the
            // partially deleted duplicate backup is now redundant.
            val leftover = if (deleteTree(srcBackup) || !srcBackup.exists())
                "" else "，源备份残留于 ${srcBackup.name}"
            return ScreenClipboardFiles.error(
                "file_move_failed",
                "源备份清理失败，已回滚旧目标并完整恢复源：$path$leftover")
        }
        val result = JSONObject().put("path", rel(dst)).put("moved", true)
        if (backup != null && !deleteTree(backup) && backup.exists()) {
            result.put("warning",
                "旧目标备份清理失败，保留于 ${backup.name}，可人工删除")
        }
        return result
    }

    /** Copy [src] (file or directory tree) to [stage] and verify sizes. */
    private fun stageCopy(src: File, stage: File) {
        // Symlink policy extends into the tree: any symlink entry, whether
        // it points inside or outside the root, refuses the whole move.
        // Traversal is manual and never follows links, so copyFile can
        // never read through a link to content outside the fence.
        check(!Files.isSymbolicLink(src.toPath())) {
            "源是符号链接，拒绝移动"
        }
        if (!src.isDirectory) {
            copyFile(src, stage)
            check(stage.length() == src.length()) { "暂存文件大小不一致" }
            return
        }
        val entries = mutableListOf<File>()
        val stack = ArrayDeque<File>()
        stack.addLast(src)
        while (stack.isNotEmpty()) {
            val entry = stack.removeLast()
            check(!Files.isSymbolicLink(entry.toPath())) {
                "目录树内含符号链接，拒绝移动：${entry.name}"
            }
            entries.add(entry)
            check(entries.size <= ScreenClipboardFiles.MAX_DELETE_ENTRIES) {
                "目录条目超过 ${ScreenClipboardFiles.MAX_DELETE_ENTRIES}，分批移动"
            }
            if (entry.isDirectory) {
                val children = entry.listFiles()
                    ?: throw IllegalStateException("读目录失败：${entry.name}")
                children.sortedBy { it.name }.asReversed()
                    .forEach { stack.addLast(it) }
            }
        }
        for (entry in entries) {
            // Lexical relative path only: canonicalPath would resolve a
            // link component and could place the copy outside the stage.
            val relPath = entry.path
                .removePrefix(src.path).removePrefix(File.separator)
            val target = if (relPath.isEmpty()) stage else File(stage, relPath)
            if (entry.isDirectory) {
                check(target.mkdirs() || target.isDirectory) { "建暂存目录失败" }
            } else {
                target.parentFile?.mkdirs()
                copyFile(entry, target)
                check(target.length() == entry.length()) { "暂存文件大小不一致" }
            }
        }
    }

    private fun deleteTreeQuietly(target: File) {
        try {
            deleteTree(target)
        } catch (_: Exception) {
            // Best-effort cleanup of our own staging files only.
        }
    }

    companion object {
        /**
         * Delete [target] without following symlinks: a link entry is
         * unlinked itself, its target entity is never touched. Returns
         * true only when every entry was deleted.
         */
        fun deleteTree(target: File): Boolean {
            if (Files.isSymbolicLink(target.toPath()) || !target.isDirectory) {
                return target.delete() || !target.exists()
            }
            val children = target.listFiles() ?: return false
            var ok = true
            for (child in children) {
                if (!deleteTree(child)) ok = false
            }
            return target.delete() && ok
        }
    }
}

/**
 * Dangerous-operation confirmation gate, mirrored on iOS
 * (ScreenFileConfirmGate in ScreenFileOps.swift). Share and delete
 * always need explicit confirm=true; move/write need it only when
 * existing content would be overwritten. Everything else is ungated.
 */
object ScreenFileConfirmGate {
    fun required(action: String, targetExists: Boolean,
                 destExists: Boolean, overwrite: Boolean,
                 append: Boolean): Boolean = when (action) {
        "screen_file_share", "screen_file_delete" -> true
        "screen_file_move" -> overwrite && destExists
        "screen_file_write" -> targetExists && !append
        else -> false
    }
}

/** Pure extension -> MIME map (unit-testable; no Android stub). */
fun mimeFor(name: String): String =
    when (name.substringAfterLast('.', "").lowercase()) {
        "txt", "log" -> "text/plain"
        "md" -> "text/markdown"
        "csv" -> "text/csv"
        "html", "htm" -> "text/html"
        "json" -> "application/json"
        "xml" -> "application/xml"
        "pdf" -> "application/pdf"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "mp4" -> "video/mp4"
        "mov" -> "video/quicktime"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "zip" -> "application/zip"
        "apk" -> "application/vnd.android.package-archive"
        else -> "application/octet-stream"
    }
