package org.thisisthepy.python.multiplatform.packpack.deploy.resource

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
import java.io.File

/**
 * Resource deployment: the `resource` bundle that `pypackpack build <package> resource` made, uploaded with
 * the ppp artifact protocol (`docs/SPEC.md` *Package deployment*, #158). The manifest is sent byte for byte;
 * every file it lists is hashed again first, so a stale bundle is refused before any request.
 *
 * @param env reads the token variable; the process environment by default. A seam for tests.
 */
open class ResourceAPI(
    private val server: String,
    private val tokenVariable: String,
    private val env: (String) -> String?,
) : DeployInterface {
    override fun deploy(request: DeployRequest): Result<DeployResult> =
        runCatching {
            requireNoBundleType(request)
            val client = ArtifactProtocolClient(
                ArtifactProtocolClient.baseUri(request.destination).toString(),
                requireToken(env, tokenVariable, server),
            )
            val bundleDir = File(request.packageDir, "build/packpack/resource/${request.buildType}/${request.buildLevel}")
            val build =
                "pypackpack build ${request.packageDir.name} resource --type ${request.buildType} --level ${request.buildLevel}" +
                    (request.target?.let { " --target $it" } ?: "")
            val manifestFile = File(bundleDir, MANIFEST_FILE_NAME)
            check(manifestFile.isFile) { "No resource bundle in $bundleDir to deploy. Build it first: $build" }
            val manifest = manifestFile.readBytes()
            val text = manifest.decodeToString()
            val name = field(text, "packageName", manifestFile)
            val version = field(text, "version", manifestFile)
            val target = field(text, "target", manifestFile)
            if (request.target != null) {
                require(request.target == target) {
                    "The resource bundle in $bundleDir is for $target, not ${request.target}. Rebuild it: $build --overwrite"
                }
            }
            val blobs =
                FILE_ENTRY.findAll(text).map { match ->
                    val path = match.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\")
                    val sha256 = match.groupValues[3]
                    val file = File(bundleDir, path)
                    check(file.isFile && sha256Hex(file) == sha256) {
                        "The resource bundle is stale: $path ${if (file.isFile) "changed" else "is missing"} since it was built. " +
                            "Rebuild it: $build --overwrite"
                    }
                    ArtifactBlob(sha256, match.groupValues[2].toLong(), file)
                }.toList()
            val upload =
                ArtifactUpload(
                    "resources",
                    listOf(normalizeDistributionName(name), version, target, request.buildType, request.buildLevel),
                    manifest,
                    blobs,
                )
            val result = client.upload(upload, request.dryRun)
            DeployResult(DeployType.RESOURCE, target, manifestFile, result.describe(server))
        }

    private fun field(
        text: String,
        key: String,
        file: File,
    ): String =
        Regex("\"$key\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(text)?.groupValues?.get(1)
            ?: throw IllegalStateException("$file has no \"$key\"; rebuild the bundle with --overwrite.")

    private companion object {
        /** `ResourceBundler`'s manifest file name. */
        const val MANIFEST_FILE_NAME = "resource-manifest.json"

        val FILE_ENTRY =
            Regex("\\{\\s*\"path\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"\\s*,\\s*\"size\"\\s*:\\s*(\\d+)\\s*,\\s*\"sha256\"\\s*:\\s*\"([0-9a-f]{64})\"\\s*}")
    }
}
