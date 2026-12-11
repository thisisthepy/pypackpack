package org.thisisthepy.python.multiplatform.packpack.deploy

import org.thisisthepy.python.multiplatform.packpack.deploy.code.CodeAPI
import org.thisisthepy.python.multiplatform.packpack.deploy.resource.ResourceHubAPI
import org.thisisthepy.python.multiplatform.packpack.deploy.weight.BrainWaveAPI
import java.io.File

/**
 * The deploy types listed in `docs/SPEC.md` -> "Package deployment".
 *
 * [id] is the CLI spelling for deploy categories (code/source, resource, weight).
 */
enum class DeployType(
    val id: String,
) {
    CODE("code"),
    RESOURCE("resource"),
    WEIGHT("weight"),
    ;

    companion object {
        fun fromId(id: String): DeployType? = entries.firstOrNull {
            it.id.equals(id, ignoreCase = true) || (it == CODE && id.equals("source", ignoreCase = true))
        }
    }
}

/**
 * One deployment job request.
 *
 * @param packageDir the ppp package directory
 * @param deployType deployment category (`code`, `resource`, `weight`)
 * @param bundleType `binary` / `single` / etc. for `code`; empty for `resource` and `weight`, which take none
 * @param target platform target string
 * @param buildType `debug` / `release`
 * @param buildLevel `instant` / `bytecode` / `native` / `mixed`
 * @param destination the server's URL: for PyPI `uv publish --publish-url` (`null` is uv's default, PyPI); for
 *   ResourceHub and BrainWave the protocol's base URL, required
 * @param dryRun go through the upload without publishing anything (`uv publish --dry-run`; for ResourceHub and
 *   BrainWave, only ask which blobs are missing)
 */
data class DeployRequest(
    val packageDir: File,
    val deployType: DeployType = DeployType.CODE,
    val bundleType: String = "binary",
    val target: String? = null,
    val buildType: String = "debug",
    val buildLevel: String = "instant",
    val destination: String? = null,
    val dryRun: Boolean = false,
)

/**
 * What a deployer produced.
 */
data class DeployResult(
    val deployType: DeployType,
    val target: String?,
    val artifactFile: File? = null,
    val statusMessage: String = "",
)

/**
 * Factory pattern base interface for deployment.
 */
interface DeployInterface {
    fun deploy(request: DeployRequest): Result<DeployResult>

    companion object {
        fun create(type: DeployType): DeployInterface =
            when (type) {
                DeployType.CODE -> CodeAPI()
                DeployType.RESOURCE -> ResourceHubAPI()
                DeployType.WEIGHT -> BrainWaveAPI()
            }
    }
}

/**
 * Shared base for deployers where deployment target server is not decided yet.
 *
 * Kept as a failed [Result] rather than a `TODO()` so that a caller which reaches one of these
 * through the factory gets the same error channel as a genuine deployment failure.
 */
abstract class UnimplementedDeployer(
    private val type: DeployType,
    private val reason: String = "Deployment target server is not specified or decided yet (FastTrack). See docs/SPEC.md -> Package deployment.",
) : DeployInterface {
    override fun deploy(request: DeployRequest): Result<DeployResult> =
        Result.failure(
            NotImplementedError(
                "Deploy type '${type.id}' is not implemented yet. $reason",
            ),
        )
}