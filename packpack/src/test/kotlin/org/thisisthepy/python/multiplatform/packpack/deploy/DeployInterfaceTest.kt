package org.thisisthepy.python.multiplatform.packpack.deploy

import org.thisisthepy.python.multiplatform.packpack.bundle.BundleRequest
import org.thisisthepy.python.multiplatform.packpack.bundle.BundleType
import org.thisisthepy.python.multiplatform.packpack.bundle.BundlerInterface
import org.thisisthepy.python.multiplatform.packpack.deploy.ArtifactProtocolTest.Companion.sha256
import org.thisisthepy.python.multiplatform.packpack.deploy.reference.ReferenceArtifactServer
import org.thisisthepy.python.multiplatform.packpack.deploy.resource.ResourceHubAPI
import org.thisisthepy.python.multiplatform.packpack.deploy.weight.BrainWaveAPI
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The deploy factory and the `resource` / `weight` deployers against the reference server (#158).
 */
class DeployInterfaceTest {
    private val root: File = Files.createTempDirectory("ppp-deploy-").toFile().canonicalFile
    private val packageDir = File(root, "core").apply {
        mkdirs()
        File(this, "pyproject.toml").writeText("[project]\nname = \"Core_Pkg\"\nversion = \"0.2.0\"\n")
    }
    private val server = ReferenceArtifactServer(File(root, "store"), TOKEN).start()

    @AfterTest
    fun cleanup() {
        server.close()
        root.deleteRecursively()
    }

    private val env = mapOf("PPP_RESOURCEHUB_TOKEN" to TOKEN, "PPP_BRAINWAVE_TOKEN" to TOKEN)

    private fun request(type: DeployType, vararg changes: (DeployRequest) -> DeployRequest) =
        changes.fold(DeployRequest(packageDir = packageDir, deployType = type, bundleType = "", destination = server.baseUrl)) { r, f -> f(r) }

    /** A resource bundle as `build <package> resource` lays it out, written by hand. */
    private fun resourceBundle(target: String = "aarch64-apple-darwin", files: Map<String, String> = mapOf("python/core/__init__.py" to "x = 1\n")): File {
        val dir = File(packageDir, "build/packpack/resource/debug/instant").apply { mkdirs() }
        files.forEach { (path, text) -> File(dir, path).apply { parentFile.mkdirs(); writeText(text) } }
        val entries = files.entries.sortedBy { it.key }.joinToString(",\n") { (path, text) ->
            "    { \"path\": \"$path\", \"size\": ${text.toByteArray().size}, \"sha256\": \"${sha256(text.toByteArray())}\" }"
        }
        File(dir, "resource-manifest.json").writeText(
            "{\n  \"formatVersion\": 1,\n  \"bundleType\": \"resource\",\n  \"packageName\": \"Core_Pkg\",\n  \"version\": \"0.2.0\",\n" +
                "  \"target\": \"$target\",\n  \"buildType\": \"debug\",\n  \"buildLevel\": \"instant\",\n  \"files\": [\n$entries\n  ]\n}\n",
        )
        return dir
    }

    @Test
    fun create_returnsTheResourceHubAndBrainWaveClients() {
        assertIs<ResourceHubAPI>(DeployInterface.create(DeployType.RESOURCE))
        assertIs<BrainWaveAPI>(DeployInterface.create(DeployType.WEIGHT))
    }

    @Test
    fun create_codeBinaryStillRefusesBecauseFastTrackIsAfter10() {
        val result = DeployInterface.create(DeployType.CODE).deploy(DeployRequest(packageDir = packageDir, bundleType = "binary"))

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("not implemented", ignoreCase = true))
    }

    @Test
    fun resource_uploadsTheBundleManifestVerbatimAndItsFiles() {
        val bundle = resourceBundle()

        val result = ResourceHubAPI(env::get).deploy(request(DeployType.RESOURCE)).getOrThrow()

        val coordinate = "/v1/resources/core-pkg/0.2.0/aarch64-apple-darwin/debug/instant"
        assertEquals(File(bundle, "resource-manifest.json").readText(), get(coordinate))
        assertEquals("x = 1\n", get("/v1/blobs/${sha256("x = 1\n".toByteArray())}"))
        assertTrue("ResourceHub" in result.statusMessage, result.statusMessage)
        assertTrue("1 of 1" in result.statusMessage, result.statusMessage)
    }

    @Test
    fun resource_deploysWhatTheResourceBundlerWrote() {
        listOf("src/main/core/__init__.py" to "x = 1\n", "src/main/core/sub/mod.py" to "y = \"two\"\n").forEach { (path, text) ->
            File(packageDir, path).apply { parentFile.mkdirs(); writeText(text) }
        }
        val bundle = BundlerInterface.create(BundleType.RESOURCE).bundle(BundleRequest(packageDir = packageDir, target = "macos")).getOrThrow()
        val manifest = bundle.manifestFile.readText()
        val target = Regex("\"target\": \"([^\"]+)\"").find(manifest)!!.groupValues[1]

        val result = ResourceHubAPI(env::get).deploy(request(DeployType.RESOURCE)).getOrThrow()

        assertEquals(manifest, get("/v1/resources/core-pkg/0.2.0/$target/debug/instant"))
        val hashes = Regex("\"sha256\": \"([0-9a-f]{64})\"").findAll(manifest).map { it.groupValues[1] }.toSet()
        assertEquals(2, hashes.size, manifest)
        hashes.forEach { assertEquals(200, status("/v1/blobs/$it")) }
        assertEquals(target, result.target)
        assertTrue("2 of 2" in result.statusMessage, result.statusMessage)
    }

    @Test
    fun resource_withoutABundleNamesTheBuildCommand() {
        val message = failure(ResourceHubAPI(env::get), request(DeployType.RESOURCE, { it.copy(buildType = "release") }))

        assertTrue("pypackpack build core resource --type release --level instant" in message, message)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun resource_aStaleBundleIsRefusedBeforeAnyRequest() {
        val bundle = resourceBundle()
        File(bundle, "python/core/__init__.py").writeText("x = 2\n")

        val message = failure(ResourceHubAPI(env::get), request(DeployType.RESOURCE))

        assertTrue("python/core/__init__.py" in message, message)
        assertTrue("--overwrite" in message, message)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun resource_aTargetOtherThanTheBundlesIsRefused() {
        resourceBundle(target = "aarch64-apple-darwin")

        val message = failure(ResourceHubAPI(env::get), request(DeployType.RESOURCE, { it.copy(target = "x86_64-unknown-linux-gnu") }))

        assertTrue("aarch64-apple-darwin" in message, message)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun resource_withoutTheTokenNamesTheVariableAndSendsNothing() {
        resourceBundle()

        val message = failure(ResourceHubAPI { null }, request(DeployType.RESOURCE))

        assertTrue("PPP_RESOURCEHUB_TOKEN" in message, message)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun resource_withoutAPublishUrlIsRefused() {
        resourceBundle()

        val message = failure(ResourceHubAPI(env::get), request(DeployType.RESOURCE, { it.copy(destination = null) }))

        assertTrue("--publish-url" in message, message)
    }

    @Test
    fun resourceAndWeight_takeNoBundleType() {
        resourceBundle()
        assertTrue("bundle type" in failure(ResourceHubAPI(env::get), request(DeployType.RESOURCE, { it.copy(bundleType = "single") })))
        assertTrue("bundle type" in failure(BrainWaveAPI(env::get), request(DeployType.WEIGHT, { it.copy(bundleType = "fat") })))
    }

    private fun weights(vararg files: Pair<String, String>) =
        files.forEach { (path, text) -> File(packageDir, "weights/$path").apply { parentFile.mkdirs(); writeText(text) } }

    @Test
    fun weight_uploadsEveryFileUnderWeightsWithASortedManifest() {
        weights("model/b.safetensors" to "bbb", "a.bin" to "aa", ".DS_Store" to "junk")

        val result = BrainWaveAPI(env::get).deploy(request(DeployType.WEIGHT)).getOrThrow()

        val expected =
            "{\n  \"formatVersion\": 1,\n  \"bundleType\": \"weight\",\n  \"packageName\": \"core-pkg\",\n  \"version\": \"0.2.0\",\n" +
                "  \"weightRoot\": \"weights\",\n  \"fileCount\": 2,\n  \"files\": [\n" +
                "    { \"path\": \"weights/a.bin\", \"size\": 2, \"sha256\": \"${sha256("aa".toByteArray())}\" },\n" +
                "    { \"path\": \"weights/model/b.safetensors\", \"size\": 3, \"sha256\": \"${sha256("bbb".toByteArray())}\" }\n" +
                "  ]\n}\n"
        assertEquals(expected, get("/v1/weights/core-pkg/0.2.0"))
        assertEquals("bbb", get("/v1/blobs/${sha256("bbb".toByteArray())}"))
        assertTrue("BrainWave" in result.statusMessage, result.statusMessage)
        assertTrue("2 of 2" in result.statusMessage, result.statusMessage)
    }

    @Test
    fun weight_withoutWeightsIsRefused() {
        val message = failure(BrainWaveAPI(env::get), request(DeployType.WEIGHT))

        assertTrue("weights" in message, message)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun weight_refusesTargetTypeAndLevelBecauseWeightsAreNotPerTarget() {
        weights("a.bin" to "aa")
        listOf<(DeployRequest) -> DeployRequest>(
            { it.copy(target = "aarch64-apple-darwin") },
            { it.copy(buildType = "release") },
            { it.copy(buildLevel = "native") },
        ).forEach { change ->
            val message = failure(BrainWaveAPI(env::get), request(DeployType.WEIGHT, change))
            assertTrue("not per target" in message, message)
        }
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun weight_withoutTheTokenNamesTheBrainWaveVariable() {
        weights("a.bin" to "aa")

        assertTrue("PPP_BRAINWAVE_TOKEN" in failure(BrainWaveAPI { null }, request(DeployType.WEIGHT)))
    }

    private fun failure(api: DeployInterface, request: DeployRequest): String {
        val result = api.deploy(request)
        assertTrue(result.isFailure, "must fail: $result")
        return result.exceptionOrNull()?.message.orEmpty()
    }

    private fun status(path: String): Int {
        val connection = java.net.URI.create(server.baseUrl + path).toURL().openConnection() as java.net.HttpURLConnection
        connection.setRequestProperty("Authorization", "Bearer $TOKEN")
        return connection.responseCode
    }

    private fun get(path: String): String {
        val connection = java.net.URI.create(server.baseUrl + path).toURL().openConnection() as java.net.HttpURLConnection
        connection.setRequestProperty("Authorization", "Bearer $TOKEN")
        return connection.inputStream.use { it.readBytes().decodeToString() }
    }

    companion object {
        const val TOKEN = "deploy-token"
    }
}
