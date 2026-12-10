package org.thisisthepy.python.multiplatform.packpack.deploy

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/** One file of an upload, named by its SHA-256 (lowercase hex). */
data class ArtifactBlob(
    val sha256: String,
    val size: Long,
    val file: File,
)

/**
 * One release: a manifest published at `<kind>/<coordinate...>` and the blobs it lists.
 *
 * @param kind `resources` (ResourceHub) or `weights` (BrainWave)
 */
class ArtifactUpload(
    val kind: String,
    val coordinate: List<String>,
    val manifest: ByteArray,
    val blobs: List<ArtifactBlob>,
) {
    /** The path after the base URL, each segment percent-encoded. */
    val path: String get() = "/v1/" + (listOf(kind) + coordinate).joinToString("/") { it.pathSegment() }
}

/**
 * @param uploaded blobs sent (in a dry run, the blobs that would be sent)
 * @param total distinct blobs the manifest lists
 * @param created `false` when the same manifest was already published
 */
data class ArtifactUploadResult(
    val path: String,
    val uploaded: Int,
    val total: Int,
    val created: Boolean,
    val dryRun: Boolean,
)

/** A server answered something other than the protocol's success. The message never holds the token. */
class ArtifactProtocolException(
    message: String,
) : RuntimeException(message)

/**
 * The client side of the ppp artifact protocol, version 1 (`docs/SPEC.md` *Package deployment*, #158):
 * ask which blobs are missing, upload those, publish the manifest. ResourceHub and BrainWave both speak it.
 */
class ArtifactProtocolClient(
    baseUrl: String,
    private val token: String,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build(),
) {
    private val base: String = baseUri(baseUrl).toString().trimEnd('/')

    fun upload(
        upload: ArtifactUpload,
        dryRun: Boolean,
    ): ArtifactUploadResult {
        val blobs = upload.blobs.distinctBy { it.sha256 }.sortedBy { it.sha256 }
        val query = blobs.joinToString(",", "{\"sha256\": [", "]}") { "\"${it.sha256}\"" }
        val answer = send("POST", "/v1/blobs/missing", HttpRequest.BodyPublishers.ofString(query), "application/json", setOf(200))
        val missing = HEX_64.findAll(answer.body()).map { it.value }.toSet()
        val toSend = blobs.filter { it.sha256 in missing }
        if (dryRun) {
            return ArtifactUploadResult(upload.path, toSend.size, blobs.size, created = false, dryRun = true)
        }
        runBlocking(Dispatchers.IO) {
            val slots = Semaphore(PARALLEL_UPLOADS)
            toSend.map { blob ->
                async {
                    slots.withPermit {
                        send("PUT", "/v1/blobs/${blob.sha256}", HttpRequest.BodyPublishers.ofFile(blob.file.toPath()), "application/octet-stream", setOf(200, 201))
                    }
                }
            }.awaitAll()
        }
        val published = send("PUT", upload.path, HttpRequest.BodyPublishers.ofByteArray(upload.manifest), "application/json", setOf(200, 201))
        return ArtifactUploadResult(upload.path, toSend.size, blobs.size, created = published.statusCode() == 201, dryRun = false)
    }

    private fun send(
        method: String,
        path: String,
        body: HttpRequest.BodyPublisher,
        contentType: String,
        expected: Set<Int>,
    ): HttpResponse<String> {
        val request =
            HttpRequest.newBuilder(URI.create(base + path))
                .header("Authorization", "Bearer $token")
                .header("Content-Type", contentType)
                .method(method, body)
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() !in expected) {
            val reason = REASONS[response.statusCode()]?.let { " ($it)" }.orEmpty()
            throw ArtifactProtocolException(
                "$method $path answered ${response.statusCode()}$reason: ${response.body().trim().take(500)}",
            )
        }
        return response
    }

    companion object {
        const val PARALLEL_UPLOADS = 4
        private val HEX_64 = Regex("\\b[0-9a-f]{64}\\b")
        private val REASONS =
            mapOf(
                401 to "missing or wrong token",
                409 to "a different manifest is already published there; a published version is immutable, bump the version",
                422 to "the manifest names a blob the server does not have",
            )
        private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1")

        /** `https://`, or `http://` to this machine; anything else is refused. */
        fun baseUri(url: String?): URI {
            require(!url.isNullOrBlank()) { "--publish-url is required: there is no default server for this deploy." }
            val uri = runCatching { URI(url.trim()) }.getOrNull()
            val ok =
                uri != null && uri.host != null &&
                    (uri.scheme == "https" || (uri.scheme == "http" && uri.host in LOCAL_HOSTS))
            require(ok) { "--publish-url '$url' must be an https:// URL (http:// only to localhost or 127.0.0.1)." }
            return uri!!
        }
    }
}

private fun String.pathSegment(): String = URLEncoder.encode(this, StandardCharsets.UTF_8).replace("+", "%20")

/** PEP 503 name normalization. */
internal fun normalizeDistributionName(name: String): String = name.lowercase().replace(Regex("[-_.]+"), "-")

/** A token from the environment; never from the command line, never printed. */
internal fun requireToken(
    env: (String) -> String?,
    variable: String,
    server: String,
): String =
    env(variable)?.takeIf { it.isNotBlank() }
        ?: throw IllegalStateException("$server needs a token: set $variable (it is read from the environment only).")

/** `resource` and `weight` deploys take no bundle type. */
internal fun requireNoBundleType(request: DeployRequest) {
    require(request.bundleType.isBlank()) {
        "'${request.deployType.id}' deploys take no bundle type, but '${request.bundleType}' was given."
    }
}

internal fun ArtifactUploadResult.describe(server: String): String =
    if (dryRun) {
        "Dry run: $server would receive $uploaded of $total blob(s) and publish $path"
    } else {
        "${if (created) "Published" else "Already published (identical)"} $path on $server: uploaded $uploaded of $total blob(s)"
    }
