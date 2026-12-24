package wherevercode.agent.localmodel

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** 一次 HTTP 响应的最小抽象，便于单测注入假服务器。 */
class DownloadResponse(
    val statusCode: Int,
    /** 本响应体长度（206 时为剩余长度）；-1 = 未知。 */
    val contentLength: Long,
    /** Content-Range 里的总长度；无则 null。 */
    val contentRangeTotal: Long?,
    val input: InputStream?,
    /** Content-Range 起始偏移；206 时必须等于已有半成品长度。 */
    val contentRangeStart: Long? = null,
    private val closer: () -> Unit = {},
) {
    fun close() {
        try {
            input?.close()
        } catch (_: Exception) {
        }
        try {
            closer()
        } catch (_: Exception) {
        }
    }
}

enum class DownloadOutcome { COMPLETED, PAUSED }

data class DownloadResult(
    val outcome: DownloadOutcome,
    val downloadedBytes: Long,
    val totalBytes: Long?,
)

/**
 * 断点续传下载器：半成品写 `<id>.part`，续传发 Range 请求。
 * - 断网/关 App/暂停后半成品保留，再次调用从已有字节续下；
 * - 服务器忽略 Range 返回 200 时截断重下，不拼接错位数据；
 * - 流提前结束（下载量 < 已知总量）抛 IOException，半成品保留可续。
 */
class ResumableDownloader(
    private val opener: (url: String, rangeStart: Long) -> DownloadResponse =
        { url, rangeStart -> openHttp(url, rangeStart) },
) {
    fun download(
        url: String,
        partFile: File,
        expectedSizeBytes: Long = 0L,
        shouldPause: () -> Boolean = { false },
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit = { _, _ -> },
    ): DownloadResult {
        partFile.parentFile?.mkdirs()
        var existing = if (partFile.exists()) partFile.length() else 0L
        if (expectedSizeBytes > 0 && existing == expectedSizeBytes) {
            onProgress(existing, expectedSizeBytes)
            return DownloadResult(DownloadOutcome.COMPLETED, existing, expectedSizeBytes)
        }
        if (expectedSizeBytes > 0 && existing > expectedSizeBytes) {
            // 半成品比期望还大：已损坏，删掉重下。
            partFile.delete()
            existing = 0L
        }
        val response = opener(url, existing)
        try {
            when {
                response.statusCode == 416 && existing > 0 -> {
                    // Range 不可满足：通常是已下完。总量对得上算完成，否则清掉重下。
                    val total = response.contentRangeTotal ?: expectedSizeBytes.takeIf { it > 0 }
                    if (total != null && existing == total) {
                        onProgress(existing, total)
                        return DownloadResult(DownloadOutcome.COMPLETED, existing, total)
                    }
                    partFile.delete()
                    throw IOException("服务器拒绝续传位置（416），半成品已清除，请重新下载")
                }
                response.statusCode == 200 -> {
                    // 服务器忽略 Range：从头写。
                    existing = 0L
                }
                response.statusCode == 206 -> {
                    if (response.contentRangeStart == null ||
                        response.contentRangeStart != existing
                    ) {
                        throw IOException(
                            "续传响应错位：Content-Range 起始 " +
                                "${response.contentRangeStart} != 已有 $existing 字节，" +
                                "半成品已保留，请重试",
                        )
                    }
                }
                else -> throw IOException("下载失败：HTTP ${response.statusCode}")
            }
            val input = response.input ?: throw IOException("下载失败：服务器无响应体")
            val total: Long? = when {
                response.contentRangeTotal != null -> response.contentRangeTotal
                response.contentLength >= 0 -> existing + response.contentLength
                expectedSizeBytes > 0 -> expectedSizeBytes
                else -> null
            }
            var downloaded = existing
            onProgress(downloaded, total)
            FileOutputStream(partFile, existing > 0).use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (shouldPause() && (total == null || downloaded < total)) {
                        out.flush()
                        out.fd.sync()
                        return DownloadResult(DownloadOutcome.PAUSED, downloaded, total)
                    }
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    if (total != null && downloaded + read > total) {
                        throw IOException(
                            "下载量超过总长 $total 字节，半成品已保留，请重试",
                        )
                    }
                    out.write(buffer, 0, read)
                    downloaded += read
                    onProgress(downloaded, total)
                }
                out.flush()
                out.fd.sync()
            }
            if (total != null && downloaded < total) {
                throw IOException(
                    "下载中断：已下 $downloaded / $total 字节，半成品已保留，可继续下载",
                )
            }
            if (expectedSizeBytes > 0 && downloaded != expectedSizeBytes) {
                throw IOException(
                    "下载大小不符：得到 $downloaded 字节，期望 $expectedSizeBytes 字节",
                )
            }
            return DownloadResult(DownloadOutcome.COMPLETED, downloaded, total)
        } finally {
            response.close()
        }
    }

    companion object {
        fun openHttp(url: String, rangeStart: Long): DownloadResponse {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 20_000
            connection.readTimeout = 60_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "WhereverCode-LocalModel/1")
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (rangeStart > 0) {
                connection.setRequestProperty("Range", "bytes=$rangeStart-")
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) {
                try {
                    connection.inputStream
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            return DownloadResponse(
                statusCode = status,
                contentLength = connection.contentLengthLong,
                contentRangeTotal = parseContentRangeTotal(
                    connection.getHeaderField("Content-Range"),
                ),
                contentRangeStart = parseContentRangeStart(
                    connection.getHeaderField("Content-Range"),
                ),
                input = stream,
                closer = { connection.disconnect() },
            )
        }

        /** 解析 Content-Range 起始偏移；无则 null。 */
        fun parseContentRangeStart(header: String?): Long? {
            if (header.isNullOrBlank()) return null
            val range = header.trim().removePrefix("bytes").trim()
            return range.substringBefore('-', "").trim().toLongOrNull()
                ?.takeIf { it >= 0 }
        }

        /** 解析 Content-Range 总长；无总长返回 null。 */
        fun parseContentRangeTotal(header: String?): Long? {
            if (header.isNullOrBlank()) return null
            val total = header.substringAfterLast('/', "").trim()
            return total.toLongOrNull()?.takeIf { it > 0 }
        }
    }
}