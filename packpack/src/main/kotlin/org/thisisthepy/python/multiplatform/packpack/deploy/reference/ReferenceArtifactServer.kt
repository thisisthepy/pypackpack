package org.thisisthepy.python.multiplatform.packpack.deploy.reference

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.thisisthepy.python.multiplatform.packpack.utils.jsonString
import org.thisisthepy.python.multiplatform.packpack.utils.parseJson
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The reference server of the ppp artifact protocol, version 1 (`docs/SPEC.md` *Package deployment*, #158):
 * what ResourceHub and BrainWave answer. Blobs and manifests are stored under [storeDir]; one bearer [token]
 * is accepted. It exists so the deploy clients have something real to talk to until those servers do; no
 * `pypackpack` command starts it.
 *
 * Kinds and their coordinates: `resources/<name>/<version>/<target>/<build type>/<build level>` and
 * `weights/<name>/<version>`. The patch ledger is `patches/<name>/<base version>`, and `GET /manage` is the
 * management page.
 */
class ReferenceArtifactServer(
    private val storeDir: File,
    private val token: String,
    private val host: String = "127.0.0.1",
    private val port: Int = 0,
) : AutoCloseable {
    private var server: HttpServer? = null
    private var executor: ExecutorService? = null

    /** `METHOD raw-path` of every request, in arrival order. */
    val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())

    val baseUrl: String
        get() = "http://$host:${checkNotNull(server) { "not started" }.address.port}"

    fun start(): ReferenceArtifactServer {
        val pool = Executors.newFixedThreadPool(4)
        server =
            HttpServer.create(InetSocketAddress(host, port), 0).apply {
                createContext("/") { exchange ->
                    try {
                        handle(exchange)
                    } finally {
                        exchange.close()
                    }
                }
                setExecutor(pool)
                start()
            }
        executor = pool
        return this
    }

    override fun close() {
        server?.stop(0)
        executor?.shutdownNow()
        server = null
        executor = null
    }

    private val blobDir get() = File(storeDir, "blobs")

    private fun handle(exchange: HttpExchange) {
        val method = exchange.requestMethod
        val path = exchange.requestURI.rawPath
        requests += "$method $path"
        val body = exchange.requestBody.readBytes()
        if (exchange.requestHeaders.getFirst("Authorization") != "Bearer $token") {
            return exchange.reply(401, error("missing or wrong token"))
        }
        val segments = path.trim('/').split('/')
        if (segments == listOf("manage") && method == "GET") return managementPage(exchange)
        if (segments.size < 2 || segments[0] != "v1" || segments.any { it.isEmpty() || it == "." || it == ".." || '\\' in it }) {
            return exchange.reply(404, error("no such path"))
        }
        when {
            segments[1] == "patches" && segments.size == 3 && method == "GET" -> patchBases(exchange, segments[2])
            segments[1] == "patches" && segments.size == 4 -> patches(exchange, method, segments[2], segments[3], body)
            segments == listOf("v1", "blobs", "missing") && method == "POST" -> {
                val missing = HEX.findAll(body.decodeToString()).map { it.value }.distinct().sorted().filterNot { File(blobDir, it).isFile }
                exchange.reply(200, missing.joinToString(", ", "{\"missing\": [", "]}") { "\"$it\"" }.toByteArray())
            }
            segments.size == 3 && segments[1] == "blobs" && HEX.matches(segments[2]) -> blob(exchange, method, segments[2], body)
            segments[1] in KIND_DEPTH && segments.size == 2 + KIND_DEPTH.getValue(segments[1]) -> manifest(exchange, method, segments.drop(1), body)
            else -> exchange.reply(404, error("no such path"))
        }
    }

    private fun blob(
        exchange: HttpExchange,
        method: String,
        sha256: String,
        body: ByteArray,
    ) {
        val file = File(blobDir, sha256)
        when (method) {
            "GET" -> if (file.isFile) exchange.reply(200, file.readBytes()) else exchange.reply(404, error("no such blob"))
            "PUT" ->
                when {
                    sha256(body) != sha256 -> exchange.reply(400, error("the body's SHA-256 is not $sha256"))
                    file.isFile -> exchange.reply(200, ByteArray(0))
                    else -> synchronized(this) {
                        blobDir.mkdirs()
                        File(blobDir, "$sha256.part").apply { writeBytes(body) }.renameTo(file)
                        exchange.reply(201, ByteArray(0))
                    }
                }
            else -> exchange.reply(405, error("GET or PUT"))
        }
    }

    private fun manifest(
        exchange: HttpExchange,
        method: String,
        coordinate: List<String>,
        body: ByteArray,
    ) {
        val file = File(storeDir, "manifests/" + coordinate.joinToString("/") + "/manifest.json")
        when (method) {
            "GET" -> if (file.isFile) exchange.reply(200, file.readBytes()) else exchange.reply(404, error("not published"))
            "PUT" -> synchronized(this) {
                val absent = MANIFEST_BLOB.findAll(body.decodeToString()).map { it.groupValues[1] }.distinct().filterNot { File(blobDir, it).isFile }.toList()
                when {
                    file.isFile && file.readBytes().contentEquals(body) -> exchange.reply(200, ByteArray(0))
                    file.isFile -> exchange.reply(409, error("a different manifest is already published at ${coordinate.joinToString("/")}"))
                    absent.isNotEmpty() -> exchange.reply(422, error("missing blobs: ${absent.joinToString(", ")}"))
                    else -> {
                        file.parentFile.mkdirs()
                        file.writeBytes(body)
                        exchange.reply(201, ByteArray(0))
                    }
                }
            }
            else -> exchange.reply(405, error("GET or PUT"))
        }
    }

    private fun ledgerFile(
        name: String,
        base: String,
    ) = File(storeDir, "patches/$name/$base/ledger.tsv")

    /** The ledger's rows: number, new version, archive SHA-256, archive name (tab-separated). */
    private fun ledger(file: File): List<List<String>> =
        if (file.isFile) file.readLines().filter { it.isNotBlank() }.map { it.split('\t') } else emptyList()

    private fun patches(
        exchange: HttpExchange,
        method: String,
        name: String,
        base: String,
        body: ByteArray,
    ) {
        val file = ledgerFile(name, base)
        when (method) {
            "GET" -> exchange.reply(200, historyJson(name, base, ledger(file)).toByteArray())
            "POST" -> synchronized(this) {
                val request = runCatching { parseJson(body.decodeToString()) as? Map<*, *> }.getOrNull()
                val newVersion = request?.get("newVersion") as? String
                val sha256 = request?.get("archiveSha256") as? String
                val archiveName = request?.get("archiveName") as? String
                if (newVersion.isNullOrBlank() || sha256 == null || !HEX.matches(sha256) || archiveName.isNullOrBlank() ||
                    listOf(newVersion, archiveName).any { v -> v.any { it < ' ' } }
                ) {
                    return exchange.reply(400, error("expected newVersion, archiveSha256 and archiveName"))
                }
                val rows = ledger(file)
                val same = rows.firstOrNull { it[2] == sha256 && it[1] == newVersion }
                when {
                    same != null -> exchange.reply(200, "{\"number\": ${same[0]}}".toByteArray())
                    rows.any { it[1] == newVersion } -> exchange.reply(409, error("$newVersion is already recorded on base $base with another archive"))
                    !File(blobDir, sha256).isFile -> exchange.reply(422, error("missing blobs: $sha256"))
                    else -> {
                        val number = rows.size + 1
                        file.parentFile.mkdirs()
                        file.appendText(listOf(number.toString(), newVersion, sha256, archiveName).joinToString("\t") + "\n")
                        exchange.reply(201, "{\"number\": $number}".toByteArray())
                    }
                }
            }
            else -> exchange.reply(405, error("GET or POST"))
        }
    }

    private fun historyJson(
        name: String,
        base: String,
        rows: List<List<String>>,
    ): String =
        "{\"packageName\": ${jsonString(decode(name))}, \"baseVersion\": ${jsonString(decode(base))}, \"patches\": [" +
            rows.joinToString(", ") { (number, newVersion, sha256, archiveName) ->
                "{\"number\": $number, \"newVersion\": ${jsonString(newVersion)}, \"archiveSha256\": \"$sha256\", \"archiveName\": ${jsonString(archiveName)}}"
            } + "]}"

    private fun bases(name: String): List<Pair<String, List<List<String>>>> =
        File(storeDir, "patches/$name").listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }
            .map { it.name to ledger(File(it, "ledger.tsv")) }.filter { it.second.isNotEmpty() }

    private fun patchBases(
        exchange: HttpExchange,
        name: String,
    ) {
        val entries = bases(name).joinToString(", ") { (base, rows) -> "{\"baseVersion\": ${jsonString(decode(base))}, \"latest\": ${rows.size}}" }
        exchange.reply(200, "{\"packageName\": ${jsonString(decode(name))}, \"baseVersions\": [$entries]}".toByteArray())
    }

    /** The management page: every package's base versions and their patches, as HTML. */
    private fun managementPage(exchange: HttpExchange) {
        val rows =
            File(storeDir, "patches").listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }.flatMap { pkg ->
                bases(pkg.name).flatMap { (base, ledger) ->
                    ledger.map { (number, newVersion, sha256, archiveName) ->
                        listOf(decode(pkg.name), decode(base), number, newVersion, archiveName, sha256)
                    }
                }
            }
        val html =
            buildString {
                append("<!DOCTYPE html>\n<html><head><meta charset=\"utf-8\"><title>ppp patch ledger</title></head><body>\n")
                append("<h1>Patch ledger</h1>\n<table>\n<tr><th>Package</th><th>Base version</th><th>Patch</th><th>New version</th><th>Archive</th><th>SHA-256</th></tr>\n")
                rows.forEach { row -> append("<tr>" + row.joinToString("") { "<td>${it.html()}</td>" } + "</tr>\n") }
                append("</table>\n</body></html>\n")
            }
        exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        val bytes = html.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun String.html() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun decode(segment: String) = URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8)

    private fun HttpExchange.reply(
        status: Int,
        body: ByteArray,
    ) {
        responseHeaders.add("Content-Type", if (status in 200..299 && body.isNotEmpty() && body[0] != '{'.code.toByte()) "application/octet-stream" else "application/json")
        sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        if (body.isNotEmpty()) responseBody.use { it.write(body) }
    }

    private fun error(message: String): ByteArray = "{\"error\": \"${message.replace("\"", "'")}\"}".toByteArray()

    private companion object {
        val HEX = Regex("[0-9a-f]{64}")
        val MANIFEST_BLOB = Regex("\"sha256\"\\s*:\\s*\"([0-9a-f]{64})\"")
        val KIND_DEPTH = mapOf("resources" to 5, "weights" to 2)

        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
