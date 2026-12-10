package org.thisisthepy.python.multiplatform.packpack.deploy

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.thisisthepy.python.multiplatform.packpack.utils.jsonString
import org.thisisthepy.python.multiplatform.packpack.utils.parseJson
import org.thisisthepy.python.multiplatform.packpack.utils.sha256Hex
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

/** One entry of a base version's patch ledger. */
data class PatchRecord(
    val number: Int,
    val newVersion: String,
    val archiveSha256: String,
    val archiveName: String,
)

/**
 * @param number the patch number the server assigned (or already had for this archive); `null` in a dry run
 * @param created `false` when the same archive was already recorded
 */
data class PatchRecordResult(
    val number: Int?,
    val created: Boolean,
    val uploaded: Int,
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
        val toSend = missing(blobs)
        if (dryRun) {
            return ArtifactUploadResult(upload.path, toSend.size, blobs.size, created = false, dryRun = true)
        }
        putBlobs(toSend)
        val published = send("PUT", upload.path, HttpRequest.BodyPublishers.ofByteArray(upload.manifest), "application/json", setOf(200, 201))
        return ArtifactUploadResult(upload.path, toSend.size, blobs.size, created = published.statusCode() == 201, dryRun = false)
    }

    /**
     * Records [archive] (a `patch` bundle, `*.whl.patch`) as the next patch of [packageName]'s [baseVersion] in
     * the server's ledger: uploads the archive blob when missing, then `POST /v1/patches/<name>/<base>`. The
     * server assigns the number. In a dry run only the missing-blob question is asked and [PatchRecordResult.number]
     * is `null`.
     */
    fun recordPatch(
        archive: File,
        packageName: String,
        baseVersion: String,
        newVersion: String,
        dryRun: Boolean,
    ): PatchRecordResult {
        require(archive.isFile) { "No patch archive at $archive. Build it first: pypackpack build <package> source patch" }
        val blob = ArtifactBlob(sha256Hex(archive), archive.length(), archive)
        val toSend = missing(listOf(blob))
        if (dryRun) return PatchRecordResult(null, created = false, uploaded = toSend.size, dryRun = true)
        putBlobs(toSend)
        val body =
            "{\"newVersion\": ${jsonString(newVersion)}, \"archiveSha256\": \"${blob.sha256}\", " +
                "\"archiveName\": ${jsonString(archive.name)}}"
        val response = send("POST", patchPath(packageName, baseVersion), HttpRequest.BodyPublishers.ofString(body), "application/json", setOf(200, 201))
        val number = (parseObject(response.body())["number"] as? Long)?.toInt()
            ?: throw ArtifactProtocolException("POST ${patchPath(packageName, baseVersion)} answered without a number: ${response.body().take(500)}")
        return PatchRecordResult(number, created = response.statusCode() == 201, uploaded = toSend.size, dryRun = false)
    }

    /** The patches recorded for [packageName]'s [baseVersion], by number; empty when there are none. */
    fun patchHistory(
        packageName: String,
        baseVersion: String,
    ): List<PatchRecord> {
        val answer = send("GET", patchPath(packageName, baseVersion), HttpRequest.BodyPublishers.noBody(), "application/json", setOf(200))
        return (parseObject(answer.body())["patches"] as? List<*>).orEmpty().map { entry ->
            val o = entry as? Map<*, *> ?: throw ArtifactProtocolException("Malformed patch entry: $entry")
            PatchRecord(
                number = (o["number"] as? Long)?.toInt() ?: throw ArtifactProtocolException("Patch entry without a number: $o"),
                newVersion = o["newVersion"] as? String ?: "",
                archiveSha256 = o["archiveSha256"] as? String ?: "",
                archiveName = o["archiveName"] as? String ?: "",
            )
        }.sortedBy { it.number }
    }

    /** Each base version of [packageName] that has patches, with its latest patch number. */
    fun patchBases(packageName: String): Map<String, Int> {
        val path = "/v1/patches/" + normalizeDistributionName(packageName).pathSegment()
        val answer = send("GET", path, HttpRequest.BodyPublishers.noBody(), "application/json", setOf(200))
        return (parseObject(answer.body())["baseVersions"] as? List<*>).orEmpty().associate { entry ->
            val o = entry as? Map<*, *> ?: throw ArtifactProtocolException("Malformed base entry: $entry")
            (o["baseVersion"] as? String ?: "") to ((o["latest"] as? Long)?.toInt() ?: 0)
        }
    }

    private fun patchPath(
        packageName: String,
        baseVersion: String,
    ) = "/v1/patches/" + normalizeDistributionName(packageName).pathSegment() + "/" + baseVersion.pathSegment()

    private fun parseObject(body: String): Map<*, *> =
        runCatching { parseJson(body) as? Map<*, *> }.getOrNull()
            ?: throw ArtifactProtocolException("The server answered something that is not a JSON object: ${body.take(500)}")

    /** Step 1: which of [blobs] the server lacks. */
    private fun missing(blobs: List<ArtifactBlob>): List<ArtifactBlob> {
        val query = blobs.joinToString(",", "{\"sha256\": [", "]}") { "\"${it.sha256}\"" }
        val answer = send("POST", "/v1/blobs/missing", HttpRequest.BodyPublishers.ofString(query), "application/json", setOf(200))
        val missing = (parseObject(answer.body())["missing"] as? List<*>).orEmpty().map { it.toString() }.toSet()
        return blobs.filter { it.sha256 in missing }
    }

    /** Step 2: upload [blobs], [PARALLEL_UPLOADS] at a time. */
    private fun putBlobs(blobs: List<ArtifactBlob>) {
        runBlocking(Dispatchers.IO) {
            val slots = Semaphore(PARALLEL_UPLOADS)
            blobs.map { blob ->
                async {
                    slots.withPermit {
                        send("PUT", "/v1/blobs/${blob.sha256}", HttpRequest.BodyPublishers.ofFile(blob.file.toPath()), "application/octet-stream", setOf(200, 201))
                    }
                }
            }.awaitAll()
        }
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
        private val REASONS =
            mapOf(
                401 to "missing or wrong token",
                409 to "already published differently; a published version is immutable, bump the version",
                422 to "it names a blob the server does not have",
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
