package wherevercode.agent.localmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

class LocalModelCatalogTest {
    @Test
    fun `catalog has the three recommended models with license and https urls`() {
        assertEquals(
            listOf("minicpm5-1b-q4km", "lfm3-1.7b-q4km", "minicpm5-2b-q4km"),
            LocalModelCatalog.models.map { it.id },
        )
        for (spec in LocalModelCatalog.models) {
            assertTrue(spec.downloadUrl.startsWith("https://"))
            assertTrue(spec.fileName.endsWith(".gguf"))
            assertTrue(spec.approxSizeBytes > 0)
            assertTrue(spec.licenseName.isNotBlank())
            assertTrue(spec.licenseText.isNotBlank())
            assertNotNull(spec.expectedArchitecture)
        }
        val lfm = LocalModelCatalog.byId("lfm3-1.7b-q4km")!!
        assertEquals("lfm3", lfm.expectedArchitecture)
        assertEquals(64, lfm.sha256!!.length)
        for (spec in LocalModelCatalog.models) {
            assertNotNull(spec.exactSizeBytes)
            assertEquals(spec.exactSizeBytes, spec.approxSizeBytes)
            assertEquals(64, spec.sha256!!.length)
        }
        assertEquals(688_065_920L, LocalModelCatalog.byId("minicpm5-1b-q4km")!!.exactSizeBytes)
        assertEquals(1_561_318_368L, LocalModelCatalog.byId("minicpm5-2b-q4km")!!.exactSizeBytes)
    }

    @Test
    fun `custom spec rejects http non gguf and bad sha`() {
        assertNotNull(LocalModelCatalog.customSpecError("http://example.com/m.gguf"))
        assertNotNull(LocalModelCatalog.customSpecError("https://example.com/m.bin"))
        assertNotNull(LocalModelCatalog.customSpecError("https://example.com/m.gguf", "xyz"))
        assertNull(LocalModelCatalog.customSpecError("https://example.com/a/m-Q4_K_M.gguf"))
        val spec = LocalModelCatalog.customSpec("https://example.com/a/my model.gguf")!!
        assertEquals("my_model.gguf", spec.fileName)
        assertTrue(spec.id.startsWith("custom-"))
    }

    @Test
    fun `memory assessment blocks clearly too small devices and recommends by ram`() {
        val gb = 1024L * 1024 * 1024
        val twoB = LocalModelCatalog.byId("minicpm5-2b-q4km")!!
        assertEquals(
            MemoryVerdict.BLOCKED,
            LocalModelMemory.assess(twoB, 4 * gb).verdict,
        )
        assertEquals("minicpm5-1b-q4km", LocalModelMemory.recommend(4 * gb).id)
        assertEquals("lfm3-1.7b-q4km", LocalModelMemory.recommend(6 * gb).id)
        assertEquals("minicpm5-2b-q4km", LocalModelMemory.recommend(12 * gb).id)
    }

    @Test
    fun `custom actual size blocks on small ram`() {
        val gb = 1024L * 1024 * 1024
        val custom = LocalModelCatalog.customSpec("https://example.com/big.gguf")!!
        assertEquals(
            MemoryVerdict.BLOCKED,
            LocalModelMemory.assess(custom, 4 * gb, 3 * gb).verdict,
        )
        assertEquals(
            MemoryVerdict.BLOCKED,
            LocalModelMemory.assessActualSize(3 * gb, 4 * gb).verdict,
        )
    }
}

class GgufHeaderTest {
    @Test
    fun `parses architecture name and context skipping arrays`() {
        val info = GgufHeader.parse(ByteArrayInputStream(GgufTestBytes.gguf("lfm3")))
        assertEquals(3, info.version)
        assertEquals("lfm3", info.architecture)
        assertEquals("Test Model", info.name)
        assertEquals(131072L, info.contextLength)
        assertEquals(24L, info.blockCount)
        assertNull(GgufHeader.incompatibilityReason(info, "lfm3"))
    }

    @Test
    fun `rejects bad magic truncated and unsupported architecture`() {
        try {
            GgufHeader.parse(ByteArrayInputStream("NOPE12345678".toByteArray()))
            fail("bad magic should throw")
        } catch (expected: GgufParseException) {
        }
        try {
            GgufHeader.parse(
                ByteArrayInputStream(GgufTestBytes.gguf().copyOf(20)),
            )
            fail("truncated should throw")
        } catch (expected: GgufParseException) {
        }
        val info = GgufHeader.parse(
            ByteArrayInputStream(GgufTestBytes.gguf("unknown-arch")),
        )
        assertTrue(
            GgufHeader.incompatibilityReason(info, null)!!.contains("unknown-arch"),
        )
        val mismatch = GgufHeader.parse(ByteArrayInputStream(GgufTestBytes.gguf("llama")))
        assertTrue(
            GgufHeader.incompatibilityReason(mismatch, "lfm3")!!.contains("架构不符"),
        )
        val noArch = GgufHeader.parse(
            ByteArrayInputStream(GgufTestBytes.gguf(includeArchitecture = false)),
        )
        assertNotNull(GgufHeader.incompatibilityReason(noArch, null))
    }
}

class ResumableDownloaderTest {
    private fun tempPart(): File {
        val dir = Files.createTempDirectory("local-model-test").toFile()
        return File(dir, "m.part")
    }

    @Test
    fun `pause keeps part and resume sends range and appends`() {
        val payload = ByteArray(1000) { (it % 251).toByte() }
        val part = tempPart()
        val ranges = mutableListOf<Long>()
        var call = 0
        val downloader = ResumableDownloader { _, rangeStart ->
            ranges += rangeStart
            call++
            if (call == 1) {
                // 限速流：每次最多 100 字节，确保暂停在中途生效。
                val trickle = object : java.io.InputStream() {
                    private var pos = 0
                    override fun read(): Int =
                        if (pos < payload.size) payload[pos++].toInt() and 0xFF else -1
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (pos >= payload.size) return -1
                        val count = minOf(len, 100, payload.size - pos)
                        System.arraycopy(payload, pos, b, off, count)
                        pos += count
                        return count
                    }
                }
                DownloadResponse(200, payload.size.toLong(), null, trickle)
            } else {
                val rest = payload.copyOfRange(rangeStart.toInt(), payload.size)
                DownloadResponse(
                    206, rest.size.toLong(), payload.size.toLong(),
                    rangeStart, ByteArrayInputStream(rest),
                )
            }
        }
        // 首下在 300 字节后暂停：用进度回调翻转暂停开关。
        var pause = false
        val first = downloader.download(
            "https://example.com/m.gguf", part,
            expectedSizeBytes = payload.size.toLong(),
            shouldPause = { pause },
            onProgress = { downloaded, _ -> if (downloaded >= 300) pause = true },
        )
        assertEquals(DownloadOutcome.PAUSED, first.outcome)
        assertTrue(part.length() in 1 until payload.size.toLong())
        val second = downloader.download(
            "https://example.com/m.gguf", part,
            expectedSizeBytes = payload.size.toLong(),
        )
        assertEquals(DownloadOutcome.COMPLETED, second.outcome)
        assertTrue(ranges[1] > 0)
        assertEquals(payload.size.toLong(), part.length())
        assertTrue(payload.contentEquals(part.readBytes()))
    }

    @Test
    fun `resume with existing part appends only the rest`() {
        val payload = ByteArray(500) { it.toByte() }
        val part = tempPart()
        part.writeBytes(payload.copyOfRange(0, 200))
        var seenRange = -1L
        val downloader = ResumableDownloader { _, rangeStart ->
            seenRange = rangeStart
            val rest = payload.copyOfRange(200, payload.size)
            DownloadResponse(206, rest.size.toLong(), 500L, 200L, ByteArrayInputStream(rest))
        }
        val result = downloader.download(
            "https://example.com/m.gguf", part, expectedSizeBytes = 500,
        )
        assertEquals(200L, seenRange)
        assertEquals(DownloadOutcome.COMPLETED, result.outcome)
        assertTrue(payload.contentEquals(part.readBytes()))
    }

    @Test
    fun `server ignoring range restarts instead of appending`() {
        val payload = ByteArray(400) { (it * 3).toByte() }
        val part = tempPart()
        part.writeBytes(ByteArray(150) { 9 })
        val downloader = ResumableDownloader { _, _ ->
            DownloadResponse(200, payload.size.toLong(), null, ByteArrayInputStream(payload))
        }
        downloader.download("https://example.com/m.gguf", part, expectedSizeBytes = 400)
        assertTrue(payload.contentEquals(part.readBytes()))
    }

    @Test
    fun `incomplete stream throws and keeps part for resume`() {
        val part = tempPart()
        val downloader = ResumableDownloader { _, _ ->
            DownloadResponse(200, 1000, null, ByteArrayInputStream(ByteArray(100)))
        }
        try {
            downloader.download("https://example.com/m.gguf", part)
            fail("incomplete should throw")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("半成品已保留"))
        }
        assertEquals(100L, part.length())
    }

    @Test
    fun `approx size mismatch still completes when exact unknown`() {
        val payload = ByteArray(500) { it.toByte() }
        val part = tempPart()
        val downloader = ResumableDownloader { _, _ ->
            DownloadResponse(200, payload.size.toLong(), null, ByteArrayInputStream(payload))
        }
        // 约数 688 不作 exact：expected=0 时实际 500 仍下完。
        val result = downloader.download("https://example.com/m.gguf", part, expectedSizeBytes = 0)
        assertEquals(DownloadOutcome.COMPLETED, result.outcome)
        assertEquals(500L, part.length())
    }

    @Test
    fun `misaligned 206 throws and keeps part unchanged`() {
        val part = tempPart()
        part.writeBytes(ByteArray(200) { 7 })
        val downloader = ResumableDownloader { _, _ ->
            DownloadResponse(206, 300, 500L, 0L, ByteArrayInputStream(ByteArray(300)))
        }
        try {
            downloader.download("https://example.com/m.gguf", part, expectedSizeBytes = 500)
            fail("misaligned 206 should throw")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("错位"))
        }
        assertEquals(200L, part.length())
    }

    @Test
    fun `content range total parsing`() {
        assertEquals(1234L, ResumableDownloader.parseContentRangeTotal("bytes 100-199/1234"))
        assertEquals(1234L, ResumableDownloader.parseContentRangeTotal("bytes */1234"))
        assertNull(ResumableDownloader.parseContentRangeTotal("bytes 100-199/*"))
        assertNull(ResumableDownloader.parseContentRangeTotal(null))
        assertEquals(100L, ResumableDownloader.parseContentRangeStart("bytes 100-199/1234"))
        assertNull(ResumableDownloader.parseContentRangeStart("bytes */1234"))
    }
}

class LocalModelStoreTest {
    private fun store(): LocalModelStore =
        LocalModelStore(Files.createTempDirectory("local-model-store").toFile())

    private fun spec(sha256: String? = null, arch: String? = "llama") = LocalModelSpec(
        id = "test-model",
        displayName = "Test",
        fileName = "test.gguf",
        downloadUrl = "https://example.com/test.gguf",
        approxSizeBytes = 0,
        sha256 = sha256,
        licenseName = "Apache-2.0",
        licenseText = "text",
        licenseUrl = "https://example.com",
        expectedArchitecture = arch,
        paramsLabel = "1B",
        quantLabel = "Q4_K_M",
        sourceLabel = "test",
        minDeviceRamBytes = 0,
    )

    @Test
    fun `verify install enable switch and delete`() {
        val store = store()
        val bytes = GgufTestBytes.gguf("llama")
        store.partFile("test-model").writeBytes(bytes)
        val installed = store.verifyAndInstall(
            spec(sha256 = LocalModelCatalog.sha256Hex(bytes)),
        )
        assertEquals("llama", installed.architecture)
        assertTrue(store.isInstalled("test-model"))
        store.enable("test-model", "llama")
        assertEquals("test-model", store.activeId())
        store.delete("test-model")
        assertNull(store.activeId())
        assertTrue(!store.isInstalled("test-model"))
    }

    @Test
    fun `sha mismatch and incompatible architecture delete the part`() {
        val store = store()
        store.partFile("test-model").writeBytes(GgufTestBytes.gguf("llama"))
        try {
            store.verifyAndInstall(spec(sha256 = "0".repeat(64)))
            fail("sha mismatch should throw")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("SHA-256"))
        }
        assertEquals(0L, store.partBytes("test-model"))

        store.partFile("test-model").writeBytes(GgufTestBytes.gguf("unknown-arch"))
        try {
            store.verifyAndInstall(spec(arch = null))
            fail("incompatible arch should throw")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("拒绝启用"))
        }
        assertEquals(0L, store.partBytes("test-model"))
    }

    @Test
    fun `actual size memory block retains part and refuses enable`() {
        val store = store()
        val bytes = GgufTestBytes.gguf("llama")
        store.partFile("test-model").writeBytes(bytes)
        try {
            store.verifyAndInstall(spec(), totalRamBytes = 512L * 1024 * 1024)
            fail("small ram should block install")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("实际文件大小"))
        }
        assertEquals(bytes.size.toLong(), store.partBytes("test-model"))
        store.verifyAndInstall(spec())
        try {
            store.enable("test-model", "llama", 512L * 1024 * 1024)
            fail("small ram should block enable")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("拒绝启用"))
        }
        assertNull(store.activeId())
    }

    @Test
    fun `consent persists and pending custom spec round trips`() {
        val store = store()
        assertTrue(!store.hasConsent("x"))
        store.recordConsent("x")
        assertTrue(store.hasConsent("x"))
        val custom = LocalModelCatalog.customSpec("https://example.com/a/b.gguf")!!
        store.savePending(custom)
        assertEquals(custom.id, store.pendingSpec(custom.id)?.id)
        assertEquals(listOf(custom.id), store.listPendingCustom().map { it.id })
    }
}