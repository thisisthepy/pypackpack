package org.thisisthepy.python.multiplatform.packpack.deploy.frontend

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.default
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import org.thisisthepy.python.multiplatform.packpack.deploy.DeployInterface
import org.thisisthepy.python.multiplatform.packpack.deploy.DeployRequest
import org.thisisthepy.python.multiplatform.packpack.deploy.DeployType
import org.thisisthepy.python.multiplatform.packpack.utils.findWorkspaceRoot
import org.thisisthepy.python.multiplatform.packpack.utils.resolveWorkspacePackageDir
import java.io.File

/**
 * `deploy <package> [code|resource|weight] [<bundle type>]` (`docs/SPEC.md` *Package deployment*): `code
 * single|fat` goes to PyPI through `uv publish`, `resource` to ResourceHub and `weight` to BrainWave over the
 * ppp artifact protocol; `code binary|patch` (FastTrack) refuses. The seams ([deployerFor], [workspaceDir])
 * are for tests.
 */
class DeployCommand(
    private val deployerFor: (DeployType) -> DeployInterface = DeployInterface::create,
    private val workspaceDir: File = File(System.getProperty("user.dir")),
) : CliktCommand(name = "deploy") {
    override fun help(context: Context) = "Deploy a package artifact to an external deployment target."

    val packageName by argument(help = "Package name")
    val deployType by argument(help = "Deploy type (code/source, resource, weight)").default("code")
    val bundleType by argument(help = "Bundle type, code only: single or fat go to PyPI; binary (default) or patch to FastTrack").optional()

    val type by option("--type", help = "Specify the build type (default: debug)").default("debug")
    val level by option("--level", help = "Specify the build level (default: instant)").default("instant")
    val target by option("--target", help = "Specify the build target")
    val publishUrl by option("--publish-url", help = "Server URL: for code, uv publish --publish-url (e.g. TestPyPI); for resource and weight, the ResourceHub or BrainWave URL (required)")
    val dryRun by option("--dry-run", help = "Go through the upload without publishing (uv publish --dry-run; for resource and weight, only ask what is missing)").flag()

    override fun run() {
        val dt = DeployType.fromId(deployType)
            ?: fail("Unknown deploy type '$deployType'. Supported types: code (source), resource, weight.")
        val packageDir = runCatching { resolveWorkspacePackageDir(findWorkspaceRoot(workspaceDir), packageName) }
            .getOrElse { fail("Deploy failed for package '$packageName': ${it.message}") }

        if (dt != DeployType.CODE && bundleType != null) {
            fail("'${dt.id}' deploys take no bundle type, but '$bundleType' was given.")
        }
        val request = DeployRequest(
            packageDir = packageDir,
            deployType = dt,
            bundleType = if (dt == DeployType.CODE) bundleType ?: "binary" else bundleType.orEmpty(),
            target = target,
            buildType = type,
            buildLevel = level,
            destination = publishUrl,
            dryRun = dryRun,
        )
        val result = deployerFor(dt).deploy(request)
            .getOrElse { fail("Deploy failed for package '$packageName': ${it.message}") }
        echo(result.statusMessage)
    }

    private fun fail(message: String): Nothing = throw PrintMessage(message, statusCode = 1, printError = true)
}
