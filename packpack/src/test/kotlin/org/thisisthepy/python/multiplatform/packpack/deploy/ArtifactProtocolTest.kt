package org.thisisthepy.python.multiplatform.packpack.deploy

import org.thisisthepy.python.multiplatform.packpack.deploy.reference.ReferenceArtifactServer
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The ppp artifact protocol, version 1 (SPEC *Package deployment*, #158), against the reference server.
 */
class ArtifactProtocolTest {
    private val root: File = Files.createTempDirectory("ppp-artifact-").toFile().canonicalFile
    private val server = ReferenceArtifactServer(File(root, "store"), TOKEN).start()

    @AfterTest
    fun cleanup() {
        server.close()
        root.deleteRecursively()
    }

    private fun blob(name: String, text: String): ArtifactBlob {
        val file = File(root, "files/$name").apply { parentFile.mkdirs(); writeText(text) }
        return ArtifactBlob(sha256(text.toByteArray()), file.length(), file)
    }

    private fun upload(manifest: String, vararg blobs: ArtifactBlob) =
        ArtifactUpload("resources", listOf("core", "0.1.0", "aarch64-apple-darwin", "debug", "instant"), manifest.toByteArray(), blobs.toList())

    private fun client(token: String = TOKEN) = ArtifactProtocolClient(server.baseUrl, token)

    @Test
    fun upload_sendsOnlyTheMissingBlobsThenPublishesTheManifest() {
        val a = blob("a", "alpha")
        val b = blob("b", "beta")
        client().upload(ArtifactUpload("weights", listOf("other", "1"), "{\"a\":1}".toByteArray(), listOf(a)), dryRun = false)
        server.requests.clear()

        val result = client().upload(upload("{\"m\":1}", a, b), dryRun = false)

        assertEquals(1, result.uploaded)
        assertEquals(2, result.total)
        assertTrue(result.created)
        assertEquals(
            listOf(
                "POST /v1/blobs/missing",
                "PUT /v1/blobs/${b.sha256}",
                "PUT /v1/resources/core/0.1.0/aarch64-apple-darwin/debug/instant",
            ),
            server.requests.toList(),
        )
        assertEquals("{\"m\":1}", get("/v1/resources/core/0.1.0/aarch64-apple-darwin/debug/instant").body())
        assertEquals("beta", get("/v1/blobs/${b.sha256}").body())
    }

    @Test
    fun upload_repeatingTheSameManifestSucceedsAndUploadsNothing() {
        val a = blob("a", "alpha")
        client().upload(upload("{\"m\":1}", a), dryRun = false)

        val again = client().upload(upload("{\"m\":1}", a), dryRun = false)

        assertEquals(0, again.uploaded)
        assertFalse(again.created)
    }

    @Test
    fun upload_aDifferentManifestAtAPublishedCoordinateIsAConflict() {
        val a = blob("a", "alpha")
        client().upload(upload("{\"m\":1}", a), dryRun = false)

        val error = assertFailsWith<ArtifactProtocolException> { client().upload(upload("{\"m\":2}", a), dryRun = false) }
        assertTrue("409" in error.message.orEmpty(), error.message)
        assertTrue("immutable" in error.message.orEmpty(), error.message)
        assertEquals("{\"m\":1}", get("/v1/resources/core/0.1.0/aarch64-apple-darwin/debug/instant").body())
    }

    @Test
    fun upload_aWrongTokenFailsWith401AndStoresNothing() {
        val a = blob("a", "alpha")

        val error = assertFailsWith<ArtifactProtocolException> { client(token = "not-the-token-x7").upload(upload("{\"m\":1}", a), dryRun = false) }

        assertTrue("401" in error.message.orEmpty(), error.message)
        assertFalse("not-the-token-x7" in error.message.orEmpty(), "the token must not be printed: ${error.message}")
        assertEquals(404, get("/v1/blobs/${a.sha256}").statusCode())
    }

    @Test
    fun upload_dryRunAsksWhatIsMissingAndStoresNothing() {
        val a = blob("a", "alpha")

        val result = client().upload(upload("{\"m\":1}", a), dryRun = true)

        assertTrue(result.dryRun)
        assertEquals(1, result.uploaded)
        assertEquals(listOf("POST /v1/blobs/missing"), server.requests.toList())
        assertEquals(404, get("/v1/resources/core/0.1.0/aarch64-apple-darwin/debug/instant").statusCode())
    }

    @Test
    fun server_refusesABlobWhoseBytesDoNotMatchItsHash() {
        val response = request("PUT", "/v1/blobs/${sha256("alpha".toByteArray())}", "not alpha")

        assertEquals(400, response.statusCode())
        assertEquals(404, get("/v1/blobs/${sha256("alpha".toByteArray())}").statusCode())
    }

    @Test
    fun server_refusesAManifestThatNamesABlobItDoesNotHave() {
        val missing = sha256("never uploaded".toByteArray())

        val response = request("PUT", "/v1/weights/core/0.1.0", "{\"files\":[{\"sha256\":\"$missing\"}]}")

        assertEquals(422, response.statusCode())
        assertEquals(404, get("/v1/weights/core/0.1.0").statusCode())
    }

    @Test
    fun baseUrl_mustBeHttpsOrALocalHttpServer() {
        assertEquals(URI("https://hub.example/"), ArtifactProtocolClient.baseUri("https://hub.example/"))
        assertEquals(URI("http://127.0.0.1:8080"), ArtifactProtocolClient.baseUri("http://127.0.0.1:8080"))
        assertEquals(URI("http://localhost:1"), ArtifactProtocolClient.baseUri("http://localhost:1"))
        listOf(null, "", "http://hub.example", "ftp://hub.example", "hub.example").forEach { url ->
            val error = assertFailsWith<IllegalArgumentException>("$url") { ArtifactProtocolClient.baseUri(url) }
            assertTrue("--publish-url" in error.message.orEmpty(), error.message)
        }
    }

    private val http = HttpClient.newHttpClient()

    private fun get(path: String): HttpResponse<String> = request("GET", path, null)

    private fun request(method: String, path: String, body: String?): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder(URI.create(server.baseUrl + path))
                .header("Authorization", "Bearer $TOKEN")
                .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    companion object {
        const val TOKEN = "test-token"

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
