package wherevercode.agent.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream

class GithubReleaseUpdateSourceTest {
    private val body = """
        {"tag_name":"v309","published_at":"2026-12-16T14:00:00Z","assets":[
          {"name":"notes.txt","size":10,"browser_download_url":"https://example.com/notes.txt"},
          {"name":"wherevercode-309.apk","size":32000000,"updated_at":"2026-12-16T14:01:00Z",
           "browser_download_url":"https://github.com/huaerdaidai-gif/wherevercode-agent/releases/download/v309/wherevercode-309.apk",
           "digest":"sha256:abcd1234"}
        ]}
    """.trimIndent()

    @Test fun `parses apk asset with digest`() {
        val info = GithubReleaseUpdateSource.parseLatestRelease(body)
        assertEquals("wherevercode-309.apk", info.name)
        assertEquals(32000000L, info.sizeBytes)
        assertEquals("abcd1234", info.sha256Checksum)
        assertTrue(info.id.endsWith(".apk"))
    }

    @Test fun `no apk asset is not found`() {
        try {
            GithubReleaseUpdateSource.parseLatestRelease("""{"assets":[]}""")
            fail("expected NotFound")
        } catch (e: AppUpdateError.NotFound) { }
    }

    @Test fun `drive selection only when id configured`() {
        assertFalse(driveUpdateConfigured(""))
        assertFalse(driveUpdateConfigured("  "))
        assertTrue(driveUpdateConfigured("some-id"))
    }

    @Test fun `fetch and download through fake port`() {
        val port = object : GithubHttpPort {
            override fun getJson(url: String) = DriveHttpResponse(200, body)
            override fun download(url: String, out: java.io.OutputStream, onProgress: (Long, Long) -> Unit): Long {
                val bytes = "apk".toByteArray(); out.write(bytes); onProgress(3, 3); return 3
            }
        }
        val source = GithubReleaseUpdateSource(port)
        assertEquals("wherevercode-309.apk", source.fetchMetadata().name)
        val out = ByteArrayOutputStream()
        assertEquals(3L, source.downloadApk(out))
        assertEquals("apk", out.toString())
    }
}
