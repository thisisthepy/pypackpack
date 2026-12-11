package org.thisisthepy.python.multiplatform.packpack.deploy.weight

import org.thisisthepy.python.multiplatform.packpack.deploy.ArtifactBlob
import org.thisisthepy.python.multiplatform.packpack.deploy.ArtifactProtocolClient
import org.thisisthepy.python.multiplatform.packpack.deploy.ArtifactUpload
import org.thisisthepy.python.multiplatform.packpack.deploy.DeployInterface
import org.thisisthepy.python.multiplatform.packpack.deploy.DeployRequest
import org.thisisthepy.python.multiplatform.packpack.deploy.DeployResult
import org.thisisthepy.python.multiplatform.packpack.deploy.DeployType
import org.thisisthepy.python.multiplatform.packpack.deploy.describe
import org.thisisthepy.python.multiplatform.packpack.deploy.normalizeDistributionName
import org.thisisthepy.python.multiplatform.packpack.deploy.requireNoBundleType
import org.thisisthepy.python.multiplatform.packpack.deploy.requireToken
import org.thisisthepy.python.multiplatform.packpack.utils.sha256Hex
import org.thisisthepy.python.multiplatform.packpack.utils.toml.TomlEditor
import org.thisisthepy.python.multiplatform.packpack.utils.toml.TomlValue
import java.io.File

/**
 * ML weight deployment: every regular file under `<package>/weights/`, listed in a manifest this client
 * writes, uploaded with the ppp artifact protocol (`docs/SPEC.md` *Package deployment*, #158). Weights are
 * not per target, so a target, build type or build level is refused.
 *
 * @param env reads the token variable; the process environment by default. A seam for tests.
 */
open class WeightAPI(
    private val server: String,
    private val tokenVariable: String,
    private val env: (String) -> String?,
) : DeployInterface {
    override fun deploy(request: DeployRequest): Result<DeployResult> =
        runCatching {
            requireNoBundleType(request)
            val defaults = DeployRequest(request.packageDir)
            require(request.target == null && request.buildType == defaults.buildType && request.buildLevel == defaults.buildLevel) {
                "Weights are not per target: 'weight' deploys take no --target, --type or --level."
            }
            val client = ArtifactProtocolClient(
                ArtifactProtocolClient.baseUri(request.destination).toString(),
                requireToken(env, tokenVariable, server),
            )
            val (name, version) = projectNameAndVersion(request.packageDir)
            val root = File(request.packageDir, WEIGHT_ROOT)
            val files =
                root.walkTopDown()
                    .onEnter { it == root || !it.name.startsWith(".") }
                    .filter { it.isFile && !it.name.startsWith(".") }
                    .map { it.relativeTo(root).invariantSeparatorsPath to it }
                    .sortedBy { it.first }
                    .toList()
            check(files.isNotEmpty()) { "No weights to deploy: put the files under $root." }
            val blobs = files.map { (_, file) -> ArtifactBlob(sha256Hex(file), file.length(), file) }
            val normalized = normalizeDistributionName(name)
            val manifest = manifest(normalized, version, files.map { it.first }.zip(blobs))
            val result = client.upload(ArtifactUpload("weights", listOf(normalized, version), manifest.toByteArray(), blobs), request.dryRun)
            DeployResult(DeployType.WEIGHT, null, root, result.describe(server))
        }

    private fun projectNameAndVersion(packageDir: File): Pair<String, String> {
        val pyproject = File(packageDir, "pyproject.toml")
        check(pyproject.isFile) { "$pyproject is missing: a weight deploy takes its name and version from [project]." }
        val toml = TomlEditor(pyproject.readText())
        fun value(key: String) =
            (toml.getValue("project", key) as? TomlValue.String)?.value?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("$pyproject has no [project].$key; a weight deploy needs it.")
        return value("name") to value("version")
    }

    companion object {
        const val WEIGHT_ROOT = "weights"

        /** Sorted, no timestamp: the same files give the same bytes, so a repeated deploy is idempotent. */
        internal fun manifest(
            name: String,
            version: String,
            entries: List<Pair<String, ArtifactBlob>>,
        ): String =
            buildString {
                append("{\n  \"formatVersion\": 1,\n  \"bundleType\": \"weight\",\n")
                append("  \"packageName\": ${name.json()},\n  \"version\": ${version.json()},\n")
                append("  \"weightRoot\": \"$WEIGHT_ROOT\",\n  \"fileCount\": ${entries.size},\n  \"files\": [\n")
                append(
                    entries.joinToString(",\n") { (path, blob) ->
                        "    { \"path\": ${"$WEIGHT_ROOT/$path".json()}, \"size\": ${blob.size}, \"sha256\": \"${blob.sha256}\" }"
                    },
                )
                append("\n  ]\n}\n")
            }

        private fun String.json(): String =
            buildString {
                append('"')
                this@json.forEach { c ->
                    when {
                        c == '"' -> append("\\\"")
                        c == '\\' -> append("\\\\")
                        c < ' ' -> append("\\u%04x".format(c.code))
                        else -> append(c)
                    }
                }
                append('"')
            }
    }
}
