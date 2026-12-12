package org.thisisthepy.python.multiplatform.packpack.deploy

import org.thisisthepy.python.multiplatform.packpack.deploy.ArtifactProtocolTest.Companion.sha256
import org.thisisthepy.python.multiplatform.packpack.deploy.reference.ReferenceArtifactServer
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The patch version ledger of the ppp artifact protocol v1 (SPEC *Package deployment*, #158): the server
 * numbers each base version's patches, against the reference server.
 */
class PatchLedgerTest {
    private val root: File = Files.createTempDirectory("ppp-ledger-").toFile().canonicalFile
    private val server = ReferenceArtifactServer(File(root, "store"), TOKEN).start()
    private val client = ArtifactProtocolClient(server.baseUrl, TOKEN)

    @AfterTest
    fun cleanup() {
        server.close()
        root.deleteRecursively()
    }

    private fun archive(name: String, text: String) = File(root, name).apply { writeText(text) }

    @Test
    fun recordPatch_numbersEachBaseVersionsPatchesFromOne() {
        val first = client.recordPatch(archive("p1.whl.patch", "one"), "Core_Pkg", "1.0.0", "1.0.1", dryRun = false)
        val second = client.recordPatch(archive("p2.whl.patch", "two"), "Core_Pkg", "1.0.0", "1.0.2", dryRun = false)
        val otherBase = client.recordPatch(archive("p3.whl.patch", "three"), "Core_Pkg", "2.0.0", "2.0.1", dryRun = false)

        assertEquals(listOf(1, 2, 1), listOf(first.number, second.number, otherBase.number))
        assertTrue(first.created && second.created)
        assertEquals("one", get("/v1/blobs/${sha256("one".toByteArray())}").body())
        assertEquals(
            listOf(
                PatchRecord(1, "1.0.1", sha256("one".toByteArray()), "p1.whl.patch"),
                PatchRecord(2, "1.0.2", sha256("two".toByteArray()), "p2.whl.patch"),
            ),
            client.patchHistory("core-pkg", "1.0.0"),
        )
        assertEquals(mapOf("1.0.0" to 2, "2.0.0" to 1), client.patchBases("Core_Pkg"))
    }

    @Test
    fun recordPatch_theSameArchiveAgainKeepsItsNumber() {
        val patch = archive("p1.whl.patch", "one")
        client.recordPatch(patch, "core", "1.0.0", "1.0.1", dryRun = false)

        val again = client.recordPatch(patch, "core", "1.0.0", "1.0.1", dryRun = false)

        assertEquals(1, again.number)
        assertFalse(again.created)
        assertEquals(0, again.uploaded)
        assertEquals(1, client.patchHistory("core", "1.0.0").size)
    }

    @Test
    fun recordPatch_aNewVersionAlreadyRecordedWithAnotherArchiveIsAConflict() {
        client.recordPatch(archive("p1.whl.patch", "one"), "core", "1.0.0", "1.0.1", dryRun = false)

        val error = assertFailsWith<ArtifactProtocolException> {
            client.recordPatch(archive("p1b.whl.patch", "other"), "core", "1.0.0", "1.0.1", dryRun = false)
        }

        assertTrue("409" in error.message.orEmpty(), error.message)
        assertEquals(1, client.patchHistory("core", "1.0.0").size)
    }

    @Test
    fun recordPatch_dryRunRecordsNothing() {
        val result = client.recordPatch(archive("p1.whl.patch", "one"), "core", "1.0.0", "1.0.1", dryRun = true)

        assertNull(result.number)
        assertEquals(1, result.uploaded)
        assertEquals(emptyList(), client.patchHistory("core", "1.0.0"))
        assertEquals(listOf("POST /v1/blobs/missing", "GET /v1/patches/core/1.0.0"), server.requests.toList())
    }

    @Test
    fun recordPatch_concurrentRecordsOnOneBaseGetDistinctNumbers() {
        val count = 8
        val start = CountDownLatch(1)
        val numbers = Collections.synchronizedList(mutableListOf<Int?>())
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        val threads = (1..count).map { i ->
            val patch = archive("p$i.whl.patch", "patch $i")
            thread {
                start.await()
                runCatching { client.recordPatch(patch, "core", "1.0.0", "1.0.$i", dryRun = false).number }
                    .onSuccess { numbers += it }.onFailure { failures += it }
            }
        }
        start.countDown()
        threads.forEach { it.join() }

        assertEquals(emptyList(), failures.toList())
        assertEquals((1..count).toList(), numbers.toList().map { it!! }.sorted())
        assertEquals((1..count).toList(), client.patchHistory("core", "1.0.0").map { it.number })
    }

    @Test
    fun recordPatch_theLedgerSurvivesAServerRestart() {
        val first = archive("p1.whl.patch", "one")
        client.recordPatch(first, "core", "1.0.0", "1.0.1", dryRun = false)
        client.recordPatch(archive("p2.whl.patch", "two"), "core", "1.0.0", "1.0.2", dryRun = false)
        server.close()

        ReferenceArtifactServer(File(root, "store"), TOKEN).start().use { restarted ->
            val again = ArtifactProtocolClient(restarted.baseUrl, TOKEN)

            assertEquals(listOf(1, 2), again.patchHistory("core", "1.0.0").map { it.number })
            assertEquals(1, again.recordPatch(first, "core", "1.0.0", "1.0.1", dryRun = false).number)
            assertEquals(3, again.recordPatch(archive("p3.whl.patch", "three"), "core", "1.0.0", "1.0.3", dryRun = false).number)
        }
    }

    @Test
    fun patchHistory_ofAnUnknownBaseIsEmpty() {
        assertEquals(emptyList(), client.patchHistory("core", "9.9.9"))
        assertEquals(emptyMap(), client.patchBases("core"))
    }

    @Test
    fun server_refusesAPatchWhoseArchiveBlobIsAbsent() {
        val response = request("POST", "/v1/patches/core/1.0.0", "{\"newVersion\": \"1.0.1\", \"archiveSha256\": \"${sha256("x".toByteArray())}\", \"archiveName\": \"x.whl.patch\"}")

        assertEquals(422, response.statusCode())
        assertEquals(emptyList(), client.patchHistory("core", "1.0.0"))
    }

    @Test
    fun server_managementPageListsPackagesBasesAndPatchesBehindTheToken() {
        client.recordPatch(archive("p1.whl.patch", "one"), "core", "1.0.0", "1.0.1", dryRun = false)

        val page = get("/manage")
        assertEquals(200, page.statusCode())
        assertTrue("text/html" in page.headers().firstValue("Content-Type").orElse(""))
        listOf("core", "1.0.0", "1.0.1", "p1.whl.patch").forEach { assertTrue(it in page.body(), "$it in ${page.body()}") }

        val anonymous = http.send(HttpRequest.newBuilder(URI.create(server.baseUrl + "/manage")).build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(401, anonymous.statusCode())
    }

    private val http = HttpClient.newHttpClient()

    private fun get(path: String) = request("GET", path, null)

    private fun request(method: String, path: String, body: String?): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder(URI.create(server.baseUrl + path))
                .header("Authorization", "Bearer $TOKEN")
                .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    companion object {
        const val TOKEN = "ledger-token"
    }
}
