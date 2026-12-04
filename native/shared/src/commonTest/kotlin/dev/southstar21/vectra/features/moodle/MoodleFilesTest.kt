package dev.southstar21.vectra.features.moodle

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.io.readByteArray
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class MoodleFilesTest {
    private val dir = Path(SystemTemporaryDirectory, "vectra-files-test-${Random.nextLong().toULong()}").also { SystemFileSystem.createDirectories(it) }
    private val target = Path(dir, "Week 1.pptx")

    @AfterTest fun cleanUp() {
        SystemFileSystem.list(dir).forEach { SystemFileSystem.delete(it, mustExist = false) }
        SystemFileSystem.delete(dir, mustExist = false)
    }

    private fun material(fileName: String, url: String = "https://m.test/webservice/pluginfile.php/7/mod_resource/content/3/$fileName") =
        MoodleMaterial(1, "Slides", "resource", "https://m.test/mod/resource/view.php?id=1", fileName, 10, url, "")

    private fun api(status: HttpStatusCode = HttpStatusCode.OK, type: ContentType = ContentType.Application.OctetStream, body: ByteArray, seen: MutableList<String> = mutableListOf()) =
        MoodleApi(
            HttpClient(
                MockEngine { req ->
                    seen += req.url.toString()
                    respond(body, status, headersOf(HttpHeaders.ContentType, type.toString()))
                },
            ),
        )

    private fun read(path: Path) = SystemFileSystem.source(path).buffered().use { it.readByteArray() }

    @Test fun aFileIsStreamedToDiskWithTheKey() = runTest {
        val bytes = Random.nextBytes(200_000)
        val seen = mutableListOf<String>()
        var last = 0L
        api(body = bytes, seen = seen).downloadTo("https://m.test", "https://m.test/f.pptx", "key123", target, 1_000_000) { done, _ -> last = done }
        assertContentEquals(bytes, read(target))
        assertEquals(200_000, last)
        assertTrue(seen.single().contains("token=key123"))
        assertFalse(SystemFileSystem.exists(Path(dir, "Week 1.pptx.part")), "nothing half-written is left")
    }

    @Test fun aRefusedKeyIsAMoodleErrorAndLeavesNoFile() = runTest {
        val error = """{"error":"Invalid token","errorcode":"invalidtoken","message":"Invalid token - token not found"}""".encodeToByteArray()
        val e = assertFailsWith<MoodleException> {
            api(type = ContentType.Application.Json, body = error).downloadTo("https://m.test", "https://m.test/f.pptx", "bad", target, 1_000_000) { _, _ -> }
        }
        assertEquals("invalidtoken", e.code)
        assertFalse(SystemFileSystem.exists(target))
    }

    @Test fun tooLargeOrFailedDownloadsLeaveNoFile() = runTest {
        assertFailsWith<MoodleException> {
            api(body = ByteArray(5_000)).downloadTo("https://m.test", "https://m.test/f.pptx", "k", target, 1_000) { _, _ -> }
        }
        assertFailsWith<MoodleException> {
            api(status = HttpStatusCode.NotFound, body = ByteArray(10)).downloadTo("https://m.test", "https://m.test/f.pptx", "k", target, 1_000) { _, _ -> }
        }
        assertTrue(SystemFileSystem.list(dir).isEmpty())
    }

    @Test fun theKeyOnlyGoesToTheLinkedSiteOverHttps() = runTest {
        val seen = mutableListOf<String>()
        for (url in listOf("https://evil.test/f.pptx", "http://localhost.evil.test/f.pptx", "https://m.test:8443/f.pptx", "https://m.test@evil.test/f.pptx", "https://m.test.evil.test/f.pptx", "f.pptx")) {
            val e = assertFailsWith<MoodleException>(url) {
                api(body = ByteArray(10), seen = seen).download("https://m.test", url, "key123", 1_000)
            }
            assertEquals("foreignfile", e.code)
        }
        assertTrue(seen.isEmpty(), "nothing was requested with the key")
        assertEquals("https://M.test/f.pptx", MoodleApi.ownFileUrl("https://m.test/moodle", "https://M.test/f.pptx"))
        assertEquals("http://localhost:8080/f", MoodleApi.ownFileUrl("http://localhost:8080", "http://localhost:8080/f"))
    }

    @Test fun aFileLinkWrittenDifferentlyForTheSameSiteStillOpens() {
        // A site behind a proxy hands out http links: the key still only goes over https.
        assertEquals("https://m.test/pluginfile.php/f", MoodleApi.ownFileUrl("https://m.test", "http://m.test/pluginfile.php/f"))
        assertEquals("https://m.test/f", MoodleApi.ownFileUrl("https://m.test", "http://m.test:80/f"))
        assertEquals("https://m.test:443/f", MoodleApi.ownFileUrl("https://m.test", "https://m.test:443/f"))
        assertEquals("https://m.test./f", MoodleApi.ownFileUrl("https://m.test", "https://m.test./f"))
        // A site that is plain http already sends the key that way on every call.
        assertEquals("http://m.test/f", MoodleApi.ownFileUrl("http://m.test", "http://m.test/f"))
        for (url in listOf("http://localhost@evil.test/f", "http://evil.test/f", "https://m.test:80/f")) {
            assertEquals("foreignfile", assertFailsWith<MoodleException>(url) { MoodleApi.ownFileUrl("http://localhost", url) }.code)
        }
    }

    @Test fun anInMemoryDownloadStopsAtTheLimit() = runTest {
        val bytes = Random.nextBytes(3_000)
        assertContentEquals(bytes, api(body = bytes).download("https://m.test", "https://m.test/f.pdf", "k", 3_000))
        val e = assertFailsWith<MoodleException> { api(body = ByteArray(3_001)).download("https://m.test", "https://m.test/f.pdf", "k", 3_000) }
        assertEquals("toolarge", e.code)
        val error = """{"errorcode":"invalidtoken","message":"Invalid token"}""".encodeToByteArray()
        assertEquals("invalidtoken", assertFailsWith<MoodleException> { api(body = error).download("https://m.test", "https://m.test/f.pdf", "k", 3_000) }.code)
    }

    @Test fun fileNamesKeepTheirExtensionAndAreSafePaths() {
        assertEquals("Week 1.pptx", safeFileName(material("Week 1.pptx")))
        assertEquals("a_b_c.pdf", safeFileName(material("a/b\\c.pdf")))
        assertEquals("file", safeFileName(material("...").copy(name = "")))
        val long = safeFileName(material("x".repeat(300) + ".docx"))
        assertTrue(long.endsWith(".docx"))
        assertEquals(120, long.length)
    }

    @Test fun aChangedFileGetsANewCacheFolder() {
        val v3 = material("Week 1.pptx")
        val v4 = material("Week 1.pptx", "https://m.test/webservice/pluginfile.php/7/mod_resource/content/4/Week 1.pptx")
        assertEquals(cacheKey(v3), cacheKey(v3.copy(name = "Renamed")))
        assertNotEquals(cacheKey(v3), cacheKey(v4))
    }
}
