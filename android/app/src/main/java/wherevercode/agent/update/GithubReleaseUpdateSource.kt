package wherevercode.agent.update

import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Public GitHub repo whose Releases carry the APK (public build default source). */
const val GITHUB_UPDATE_REPO = "huaerdaidai-gif/wherevercode-agent"
const val GITHUB_LATEST_RELEASE_URL =
    "https://api.github.com/repos/$GITHUB_UPDATE_REPO/releases/latest"

/** True when this build carries a (private, per-build) Drive update file id. */
fun driveUpdateConfigured(fileId: String = DRIVE_APK_FILE_ID): Boolean = fileId.isNotBlank()

interface GithubHttpPort {
    fun getJson(url: String): DriveHttpResponse
    fun download(url: String, out: OutputStream, onProgress: (Long, Long) -> Unit): Long
}

class UrlConnectionGithubHttpPort(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 60_000,
) : GithubHttpPort {
    override fun getJson(url: String): DriveHttpResponse {
        val c = open(url)
        try {
            c.setRequestProperty("Accept", "application/vnd.github+json")
            val status = c.responseCode
            val stream = if (status < 400) c.inputStream else c.errorStream
            return DriveHttpResponse(status, stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "")
        } finally { c.disconnect() }
    }

    override fun download(url: String, out: OutputStream, onProgress: (Long, Long) -> Unit): Long {
        val c = open(url)
        try {
            c.setRequestProperty("Accept", "application/octet-stream")
            val status = c.responseCode
            if (status !in 200..299) throw DriveHttpStatusException(status, "")
            val total = c.contentLengthLong
            var done = 0L
            val buf = ByteArray(64 * 1024)
            c.inputStream.use { input ->
                var read: Int
                while (input.read(buf).also { read = it } != -1) {
                    out.write(buf, 0, read); done += read; onProgress(done, total)
                }
            }
            out.flush(); return done
        } finally { c.disconnect() }
    }

    private fun open(url: String): HttpURLConnection {
        require(url.startsWith("https://")) { "GitHub update source only allows https" }
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true // release asset 302 -> storage, https only
            setRequestProperty("User-Agent", "WhereverCode-Android (app-update)")
        }
    }
}

/**
 * GitHub Releases update source (no auth, public repo). Used when the build
 * has no Drive file id configured, so public builds can still check updates
 * and never embed a private Drive id.
 */
class GithubReleaseUpdateSource(
    private val http: GithubHttpPort,
    private val latestReleaseUrl: String = GITHUB_LATEST_RELEASE_URL,
) {
    @Volatile private var assetDownloadUrl: String? = null

    fun fetchMetadata(): DriveFileInfo {
        val response = try {
            http.getJson(latestReleaseUrl)
        } catch (e: IOException) {
            throw AppUpdateError.Transport("连接 GitHub 失败（网络错误），可稍后重试。")
        }
        when (response.status) {
            200 -> Unit
            404 -> throw AppUpdateError.NotFound("GitHub 上还没有发布版（Releases 为空）。")
            429, in 500..599 -> throw AppUpdateError.Transport("GitHub 暂不可用（HTTP ${response.status}），可稍后重试。")
            else -> throw AppUpdateError.Transport("读取 GitHub 发布信息失败（HTTP ${response.status}）。")
        }
        val info = try {
            parseLatestRelease(response.body)
        } catch (e: AppUpdateError) { throw e } catch (_: Exception) {
            throw AppUpdateError.Transport("GitHub 返回了无法解析的发布信息。")
        }
        assetDownloadUrl = info.id
        return info
    }

    fun downloadApk(out: OutputStream, onProgress: (Long, Long) -> Unit = { _, _ -> }): Long {
        val url = assetDownloadUrl ?: fetchMetadata().id
        return try {
            http.download(url, out, onProgress)
        } catch (e: DriveHttpStatusException) {
            throw AppUpdateError.Transport("从 GitHub 下载更新包失败（HTTP ${e.status}）。")
        } catch (e: IOException) {
            throw AppUpdateError.Transport("下载更新包时网络中断，可稍后重试。")
        }
    }

    companion object {
        /** Pick the APK asset from a releases/latest payload; id carries download URL. */
        fun parseLatestRelease(body: String): DriveFileInfo {
            val json = JSONObject(body)
            val assets = json.optJSONArray("assets")
                ?: throw AppUpdateError.NotFound("GitHub 最新发布没有附件。")
            var best: JSONObject? = null
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name", "")
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                if (best == null || name.contains("wherevercode", ignoreCase = true)) best = a
            }
            val asset = best ?: throw AppUpdateError.NotFound("GitHub 最新发布没有 APK 附件。")
            val digest = asset.optString("digest", "")
            return DriveFileInfo(
                id = asset.optString("browser_download_url", ""),
                name = asset.optString("name", ""),
                sizeBytes = asset.optLong("size", 0L),
                modifiedTime = asset.optString("updated_at", json.optString("published_at", "")),
                md5Checksum = null,
                sha256Checksum = digest.removePrefix("sha256:").ifBlank { null }
                    ?.takeIf { digest.startsWith("sha256:") },
            )
        }
    }
}
