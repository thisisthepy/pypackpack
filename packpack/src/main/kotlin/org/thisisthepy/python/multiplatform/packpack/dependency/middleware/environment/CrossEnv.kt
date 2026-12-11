package org.thisisthepy.python.multiplatform.packpack.dependency.middleware.environment

import org.thisisthepy.python.multiplatform.packpack.utils.deleteWithoutFollowingLinks
import kotlinx.coroutines.runBlocking
import org.thisisthepy.python.multiplatform.packpack.dependency.backend.BackendInterface
import org.thisisthepy.python.multiplatform.packpack.dependency.backend.CrossSdistBuilder
import org.thisisthepy.python.multiplatform.packpack.dependency.backend.NoWheelForTargetException
import org.thisisthepy.python.multiplatform.packpack.dependency.backend.SdistAvailability
import org.thisisthepy.python.multiplatform.packpack.dependency.middleware.MarkerPolicy
import org.thisisthepy.python.multiplatform.packpack.utils.Platforms
import org.thisisthepy.python.multiplatform.packpack.utils.findProjectRoot
import org.thisisthepy.python.multiplatform.packpack.utils.readProjectName
import org.thisisthepy.python.multiplatform.packpack.utils.readWorkspaceMembers
import org.thisisthepy.python.multiplatform.packpack.utils.toml.TomlEditor
import org.thisisthepy.python.multiplatform.packpack.utils.toml.TomlValue
import java.io.File

private const val PYPROJECT_FILE = "pyproject.toml"

class CrossEnv(
    /** Builds sdist-only dependencies for a cross target (docs/SPEC.md *Cross build environment*); a test seam. */
    private val crossBuilder: CrossSdistBuilder = CrossSdistBuilder(),
) {
    private lateinit var backend: BackendInterface

    private data class PackageSpec(
        val input: String,
        val name: String,
        val relativePath: String,
        val directory: File,
        val workspaceRoot: File,
    )

    fun initialize(backend: BackendInterface) {
        this.backend = backend
    }

    fun addPackage(
        packageName: String,
        path: String?,
        extraArgs: Map<String, String>?,
    ): Result<String> =
        runCatching {
            val workspaceRoot = resolveWorkspaceRootFromPath(path)
            val workspacePyproject = File(workspaceRoot, PYPROJECT_FILE)
            require(workspacePyproject.exists()) {
                "No pyproject.toml found in ${workspaceRoot.absolutePath}. Initialize a project first."
            }

            val packageSpec =
                resolvePackageSpec(
                    packageInput = packageName,
                    workspaceRoot = workspaceRoot,
                    matchWorkspaceMembers = false,
                )
            val packageDir = packageSpec.directory
            require(!packageDir.exists()) {
                "Package directory already exists: ${packageDir.absolutePath}"
            }
            require(packageDir.mkdirs()) {
                "Failed to create package directory: ${packageDir.absolutePath}"
            }

            val uvArgs =
                mutableMapOf(
                    "bare" to "",
                    "directory" to packageDir.absolutePath,
                )
            extraArgs?.forEach { (key, value) ->
                uvArgs[key] = value
            }

            runBlocking {
                backend.initProject(null, extraArgs = uvArgs, workingDir = workspaceRoot)
            }.getOrThrow()

            createPackageScaffold(packageSpec)

            syncWorkspaceTargetsToPackage(
                workspacePyproject = workspacePyproject,
                packagePyproject = File(packageDir, PYPROJECT_FILE),
            )

            "Package '${packageSpec.input}' created successfully at ${packageDir.absolutePath}"
        }

    fun removePackage(
        packageName: String,
        path: String?,
    ): Result<String> =
        runCatching {
            val workspaceRoot = resolveWorkspaceRootFromPath(path)
            val workspacePyproject = File(workspaceRoot, PYPROJECT_FILE)
            require(workspacePyproject.exists()) {
                "No pyproject.toml found in ${workspaceRoot.absolutePath}"
            }

            val packageSpec =
                resolvePackageSpec(
                    packageInput = packageName,
                    workspaceRoot = workspaceRoot,
                    matchWorkspaceMembers = false,
                )
            val packageDir = packageSpec.directory
            require(packageDir.exists()) {
                "Package directory not found: ${packageDir.absolutePath}"
            }

            val deleted = packageDir.deleteWithoutFollowingLinks()
            require(deleted) {
                "Failed to delete package directory: ${packageDir.absolutePath}"
            }

            val editor = TomlEditor(workspacePyproject.readText())
            val tablePath = "tool.uv.workspace"
            if (editor.hasTable(tablePath)) {
                editor.removeFromArray(tablePath = tablePath, key = "members", packageSpec.relativePath)
                workspacePyproject.writeText(editor.toTomlString())
            }

            "Package '${packageSpec.input}' removed successfully from ${workspaceRoot.absolutePath}"
        }

    fun addDependencies(
        packageName: String,
        dependencies: List<String>,
        targets: List<String>?,
        extraArgs: Map<String, String>?,
    ): Result<String> =
        runCatching {
            require(dependencies.isNotEmpty()) { "No dependencies specified" }
            require(dependencies.none { it.contains(';') }) {
                "Dependency markers in package names are not allowed. Use --target instead."
            }

            val packageSpec = resolvePackageSpec(packageName)
            val workspaceRoot = packageSpec.workspaceRoot
            val normalizedTargets = resolveCrossTargets(packageSpec, targets)
            checkUvVersionForTargets(normalizedTargets)
            val options = extraArgs.orEmpty()

            for (target in normalizedTargets) {
                val marker = MarkerPolicy.markerForTarget(target)
                val callArgs = options + mapOf("marker" to marker)
                runBlocking {
                    backend.addDependencies(packageSpec.name, dependencies, callArgs, workspaceRoot)
                }.getOrThrow()
            }

            "Added dependencies to package '${packageSpec.input}' for targets: ${normalizedTargets.joinToString(", ")}"
        }

    fun removeDependencies(
        packageName: String,
        dependencies: List<String>,
        targets: List<String>?,
        extraArgs: Map<String, String>?,
    ): Result<String> =
        runCatching {
            require(dependencies.isNotEmpty()) { "No dependencies specified" }
            require(dependencies.none { it.contains(';') }) {
                "Dependency markers in package names are not allowed. Use --target instead."
            }

            val packageSpec = resolvePackageSpec(packageName)
            val workspaceRoot = packageSpec.workspaceRoot
            val normalizedTargets = resolveCrossTargets(packageSpec, targets)
            val packageDir = packageSpec.directory
            val packagePyproject = File(packageDir, PYPROJECT_FILE)
            require(packagePyproject.exists()) {
                "No pyproject.toml found for package '${packageSpec.input}'"
            }

            val editor = TomlEditor(packagePyproject.readText())
            val entries = editor.getArray("project", "dependencies")
            val requested = dependencies.map { extractDependencyName(it) }.toSet()
            val targetKeys = normalizedTargets.map { MarkerPolicy.targetKeyForTarget(it) }.toSet()

            val filtered =
                entries.filterNot { entry ->
                    val depName = extractDependencyName(entry)
                    val marker = extractDependencyMarker(entry)
                    val markerTargetKey = marker?.let { MarkerPolicy.targetKeyFor(it) }
                    depName in requested && markerTargetKey != null && markerTargetKey in targetKeys
                }

            if (filtered.size == entries.size) {
                throw IllegalStateException("No matching target-scoped dependencies found to remove")
            }

            editor.setArray("project", "dependencies", filtered)
            packagePyproject.writeText(editor.toTomlString())

            runBlocking {
                backend.lockDependencies(workspaceRoot.absolutePath)
            }.getOrThrow()

            "Removed dependencies from package '${packageSpec.input}' for targets: ${normalizedTargets.joinToString(", ")}"
        }

    private companion object {
        /** Options for the per-target install that `uv sync` does not accept. */
        val TARGET_INSTALL_ONLY_OPTIONS = setOf("python-version", "only-binary")

        /** Options only `uv pip install` accepts (not `uv tree`). */
        val INSTALL_ONLY_OPTIONS = setOf("only-binary")
    }

    fun syncDependencies(
        packageName: String,
        targets: List<String>?,
        extraArgs: Map<String, String>?,
    ): Result<String> =
        runCatching {
            val packageSpec = resolvePackageSpec(packageName)
            val workspaceRoot = packageSpec.workspaceRoot
            val normalizedTargets = Platforms.normalizeTargetsOrThrow(targets, listOf(Platforms.detectHostTarget()))
            checkUvVersionForTargets(normalizedTargets)
            val options = extraArgs.orEmpty()

            // Target-install options exist only on some uv commands (#50): `uv sync` (the host
            // .venv) has neither, `uv tree` has --python-version, `uv pip install` has both.
            val syncArgs = options.filterKeys { it != "python-platform" && it !in TARGET_INSTALL_ONLY_OPTIONS }
            runBlocking {
                backend.syncDependencies("", syncArgs + mapOf("package" to packageSpec.name), workspaceRoot)
            }.getOrThrow()

            val installArgs = options.filterKeys { it != "python-platform" && it != "package" }
            for (target in normalizedTargets) {
                val treeArgs =
                    options.filterKeys { it !in INSTALL_ONLY_OPTIONS } +
                        mapOf("package" to packageSpec.name, "python-platform" to target)
                runBlocking {
                    backend.showDependencyTree(packageSpec.name, treeArgs, workspaceRoot)
                }.getOrThrow()

                // Preserve this target's install result in its own directory rather than only
                // verifying resolvability via `uv tree` above -- see docs/SPEC.md's "Not yet
                // implemented (target)" list ("A feature to preserve per-target install results in
                // separate environments during the sync step").
                val targetDir = crossEnvTargetDir(packageSpec.directory, target)
                installTargetBuildingSdists(packageSpec.directory, targetDir, target, installArgs)
            }

            "Synchronized package '${packageSpec.input}' for targets: ${normalizedTargets.joinToString(", ")}"
        }

    /**
     * Installs [target]'s dependencies into [targetDir]. A dependency with only an sdist is built for the
     * target in the cross environment and the install is repeated with `--find-links` to the built wheels;
     * a package that fails again after its wheel was built ends it (docs/SPEC.md *Cross build environment*).
     */
    private fun installTargetBuildingSdists(
        packageDir: File,
        targetDir: File,
        target: String,
        installArgs: Map<String, String>,
    ) {
        val built = mutableSetOf<String>()
        while (true) {
            val args =
                if (built.isEmpty()) installArgs
                else installArgs + ("find-links" to crossBuilder.wheelsDir(packageDir, target).absolutePath)
            val result = runBlocking { backend.installDependenciesToTarget(targetDir.absolutePath, target, args, packageDir) }
            val failure = result.exceptionOrNull() ?: return
            val missing = (failure as? NoWheelForTargetException)?.missing
            if (missing == null || missing.sdist != SdistAvailability.ONLY_SDIST || target == Platforms.detectHostTarget()) throw failure
            if (!built.add(missing.packageSpec)) {
                throw IllegalStateException(
                    "`${missing.packageSpec}` was built for $target in the cross environment, but uv still finds no wheel for it.",
                    failure,
                )
            }
            crossBuilder.buildFromPyPI(packageDir, target, missing.packageSpec).getOrElse {
                throw IllegalStateException("`${missing.packageSpec}` has only an sdist and building it for $target failed: ${it.message}", it)
            }
        }
    }

    fun showDependencyTree(
        packageName: String,
        targets: List<String>?,
        extraArgs: Map<String, String>?,
    ): Result<String> =
        runCatching {
            val packageSpec = resolvePackageSpec(packageName)
            val normalizedTargets = Platforms.normalizeTargetsOrThrow(targets, listOf(Platforms.detectHostTarget()))
            checkUvVersionForTargets(normalizedTargets)
            val baseDir = packageSpec.workspaceRoot
            val options = extraArgs.orEmpty()

            buildString {
                for ((index, target) in normalizedTargets.withIndex()) {
                    val callArgs = options + mapOf("python-platform" to target)
                    val output =
                        runBlocking {
                            backend.showDependencyTree(packageSpec.name, callArgs, baseDir)
                        }.getOrThrow()
                    append(output)
                    if (index != normalizedTargets.lastIndex) {
                        append("\n")
                    }
                }
            }
        }

    fun addTargets(
        packageName: String?,
        targets: List<String>,
    ): Result<String> =
        runCatching {
            require(targets.isNotEmpty()) { "No targets specified" }

            val packageSpec = packageName?.let { resolvePackageSpec(it) }
            val packageDir = packageSpec?.directory ?: resolveCurrentPackageDir()
            val workspaceRoot = packageSpec?.workspaceRoot ?: resolveWorkspaceRootFromPath(null)
            val packagePyproject = File(packageDir, PYPROJECT_FILE)
            require(packagePyproject.exists()) {
                "No pyproject.toml found in ${packageDir.absolutePath}"
            }

            val normalizedTargets = Platforms.normalizeTargetsOrThrow(targets)
            addTargetsToPackage(packagePyproject, normalizedTargets)
            val workspaceMembers = readWorkspaceMembers(packageDir)
            if (workspaceMembers.isEmpty() && (packageDir.canonicalFile != workspaceRoot.canonicalFile || readWorkspaceMembers(workspaceRoot).isEmpty())) {
                createTargetSourceFolders(packageDir, normalizedTargets)
            }
            workspaceMembers.forEach { member ->
                val memberPyproject = File(packageDir, member.replace('\\', '/')).resolve(PYPROJECT_FILE)
                addTargetsToPackage(memberPyproject, normalizedTargets)
                createTargetSourceFolders(memberPyproject.parentFile, normalizedTargets)
            }

            "Successfully added targets: ${Platforms.sort(normalizedTargets).joinToString(", ")}"
        }

    fun removeTargets(
        packageName: String?,
        targets: List<String>,
    ): Result<String> =
        runCatching {
            require(targets.isNotEmpty()) { "No targets specified" }

            val packageSpec = packageName?.let { resolvePackageSpec(it) }
            val packageDir = packageSpec?.directory ?: resolveCurrentPackageDir()
            val packagePyproject = File(packageDir, PYPROJECT_FILE)
            require(packagePyproject.exists()) {
                "No pyproject.toml found in ${packageDir.absolutePath}"
            }

            val normalizedTargets = Platforms.normalizeTargetsOrThrow(targets)
            removeTargetsFromPackage(packagePyproject, normalizedTargets)
            readWorkspaceMembers(packageDir).forEach { member ->
                val memberPyproject = File(packageDir, member.replace('\\', '/')).resolve(PYPROJECT_FILE)
                removeTargetsFromPackage(memberPyproject, normalizedTargets)
            }

            "Successfully removed targets: ${Platforms.sort(normalizedTargets).joinToString(", ")}"
        }

    /**
     * Where a target's dedicated dependency install directory lives: `<package>/build/crossenv/<canonical
     * target triple>`. The user-facing directory tree sketched in `docs/SPEC.md` (`build/crossenv/android_21_arm64`,
     * `windows_amd64`, ...) is illustrative, not a byte-exact contract -- those are legacy aliases
     * [Platforms] itself now maps away from (`TARGET_ALIASES`) -- so this uses the canonical triple
     * directly. That keeps the name collision-free (two targets can share a [Platforms.getPlatformFamily]
     * without sharing a triple, e.g. two Windows architectures) and traceable straight back to the
     * `--python-platform` value that produced it.
     */
    private fun crossEnvTargetDir(
        packageDir: File,
        target: String,
    ): File = File(packageDir, "build/crossenv/$target")

    private fun checkUvVersionForTargets(targets: List<String>) {
        if ("x86_64-pc-windows-msvc" !in targets) return
        val uvVersion = runBlocking { backend.getVersion() }.getOrNull() ?: return
        MarkerPolicy.requireUvForTargets(targets, uvVersion)
    }

    private fun resolveCrossTargets(
        packageSpec: PackageSpec,
        targets: List<String>?,
    ): List<String> {
        val targetInputs = if (targets.isNullOrEmpty()) readPackageDefaultTargets(packageSpec) else targets
        require(targetInputs.isNotEmpty()) {
            "No targets provided and no default package platforms configured"
        }
        return Platforms.normalizeTargetsOrThrow(targetInputs)
    }

    private fun readPackageDefaultTargets(packageSpec: PackageSpec): List<String> {
        val packagePyproject = File(packageSpec.directory, PYPROJECT_FILE)
        if (!packagePyproject.exists()) {
            return emptyList()
        }

        val editor = TomlEditor(packagePyproject.readText())
        return editor.getArray("tool.ppp.dependencies", "platforms")
    }

    private fun resolveWorkspaceRootFromPath(path: String?): File {
        val baseDir = path?.let { File(it) } ?: File(System.getProperty("user.dir"))
        require(baseDir.exists() && baseDir.isDirectory) {
            "Invalid path: ${baseDir.absolutePath}"
        }
        val pyproject = File(baseDir, PYPROJECT_FILE)
        return if (pyproject.exists()) {
            baseDir
        } else {
            findProjectRoot(baseDir)
                ?: throw IllegalStateException("No pyproject.toml found in current directory or parent directories")
        }
    }

    private fun resolveCurrentPackageDir(): File {
        val packageDir = File(System.getProperty("user.dir"))
        require(packageDir.exists() && packageDir.isDirectory) {
            "Invalid path: ${packageDir.absolutePath}"
        }
        return packageDir
    }

    private fun resolvePackageSpec(
        packageInput: String,
        workspaceRoot: File? = null,
        matchWorkspaceMembers: Boolean = workspaceRoot == null,
    ): PackageSpec {
        val resolvedWorkspaceRoot =
            workspaceRoot
                ?: findProjectRoot()
                ?: throw IllegalStateException("No pyproject.toml found in current directory or parent directories")
        val trimmed = packageInput.trim()
        require(trimmed.isNotEmpty()) { "Package name cannot be blank" }

        val normalizedInput = trimmed.replace('\\', '/').trimStart('/')
        require(normalizedInput.isNotEmpty()) { "Package name cannot be blank" }

        val relativePath =
            if (matchWorkspaceMembers && '/' !in normalizedInput) {
                val members = readWorkspaceMembers(resolvedWorkspaceRoot)
                if (members.isEmpty()) {
                    val rootDir = resolvedWorkspaceRoot.canonicalFile
                    val rootProjectName = readProjectName(rootDir)
                    if (
                        normalizedInput == "." ||
                        normalizedInput == rootDir.name ||
                        (rootProjectName != null && normalizedInput == rootProjectName)
                    ) {
                        val canonicalName = rootProjectName?.takeIf { it.isNotBlank() } ?: rootDir.name
                        require(canonicalName.isNotBlank()) { "Package name cannot be blank" }
                        return PackageSpec(
                            input = trimmed,
                            name = canonicalName,
                            relativePath = ".",
                            directory = rootDir,
                            workspaceRoot = resolvedWorkspaceRoot,
                        )
                    }
                }

                val memberMatch =
                    members
                        .filter { member ->
                            val normalizedMember = member.replace('\\', '/').trimStart('/')
                            normalizedMember == normalizedInput ||
                                File(normalizedMember).name == normalizedInput ||
                                readProjectName(File(resolvedWorkspaceRoot, normalizedMember)) == normalizedInput
                        }.distinct()

                when {
                    memberMatch.size == 1 -> {
                        memberMatch.single().replace('\\', '/').trimStart('/')
                    }

                    memberMatch.size > 1 -> {
                        throw IllegalArgumentException(
                            "Package name '$trimmed' is ambiguous. Use one of: ${memberMatch.joinToString(", ")}",
                        )
                    }

                    else -> {
                        normalizedInput
                    }
                }
            } else {
                normalizedInput
            }

        val packageDir = File(resolvedWorkspaceRoot, relativePath).normalize()
        val workspacePath = resolvedWorkspaceRoot.canonicalFile.toPath()
        val packagePath = packageDir.canonicalFile.toPath()
        require(packagePath.startsWith(workspacePath)) {
            "Package path must stay within workspace: $trimmed"
        }

        val canonicalName = packageDir.name
        require(canonicalName.isNotBlank()) { "Package name cannot be blank" }

        return PackageSpec(
            input = if (matchWorkspaceMembers) relativePath else trimmed,
            name = canonicalName,
            relativePath = relativePath,
            directory = packageDir,
            workspaceRoot = resolvedWorkspaceRoot,
        )
    }

    private fun createPackageScaffold(packageSpec: PackageSpec) {
        val packageDir = packageSpec.directory
        val importName = packageSpec.name.toImportName()

        writeFileIfMissing(
            File(packageDir, "README.md"),
            "# ${packageSpec.name}\n",
        )

        // The import package goes inside src/main (and src/<family>), the source roots the build and
        // bundle scanners read (#188). A flat src/main/__init__.py made `src` the root instead.
        writeFileIfMissing(
            File(packageDir, "src/main/$importName/__init__.py"),
            "",
        )

        writeFileIfMissing(
            File(packageDir, "src/test/test_import.py"),
            """
            import $importName

            def test_import():
                assert $importName is not None
            """.trimIndent() + "\n",
        )

        createDirectory(File(packageDir, "build"))
        createDirectory(File(packageDir, "build/crossenv"))
        createDirectory(File(packageDir, "build/packpack"))
    }

    private fun writeFileIfMissing(
        file: File,
        content: String,
    ) {
        file.parentFile?.mkdirs()
        if (!file.exists()) {
            file.writeText(content)
        }
    }

    private fun createDirectory(directory: File) {
        if (!directory.exists()) {
            require(directory.mkdirs()) {
                "Failed to create directory: ${directory.absolutePath}"
            }
        }
    }

    private fun String.toImportName(): String {
        val sanitized = replace(Regex("[^A-Za-z0-9_]"), "_")
        val withoutLeadingDigits = sanitized.replace(Regex("^[0-9]+"), "")
        return withoutLeadingDigits.ifBlank { "package_module" }
    }

    private fun syncWorkspaceTargetsToPackage(
        workspacePyproject: File,
        packagePyproject: File,
    ) {
        if (!workspacePyproject.exists() || !packagePyproject.exists()) {
            return
        }

        val workspaceEditor = TomlEditor(workspacePyproject.readText())
        val workspaceTargets = workspaceEditor.getArray("tool.ppp.dependencies", "platforms")
        if (workspaceTargets.isEmpty()) {
            return
        }

        val packageEditor = TomlEditor(packagePyproject.readText())
        val existingTargets = packageEditor.getArray("tool.ppp.dependencies", "platforms")
        if (existingTargets.isEmpty()) {
            addTargetsToPackage(packagePyproject, workspaceTargets)
            createTargetSourceFolders(packagePyproject.parentFile, workspaceTargets)
        }
    }

    private fun addTargetsToPackage(
        packagePyproject: File,
        targets: List<String>,
    ) {
        if (!packagePyproject.exists()) {
            return
        }

        val packageEditor = TomlEditor(packagePyproject.readText())
        val tablePath = "tool.ppp.dependencies"
        if (!packageEditor.hasTable(tablePath)) {
            packageEditor.createTable(tablePath)
        }

        packageEditor.addToArray(
            tablePath = tablePath,
            key = "platforms",
            *targets.toTypedArray(),
            sorter = { Platforms.sort(it) },
        )
        packagePyproject.writeText(packageEditor.toTomlString())
    }

    private fun createTargetSourceFolders(
        packageDir: File?,
        targets: List<String>,
    ) {
        if (packageDir == null) {
            return
        }
        targets
            .map { Platforms.getPlatformFamily(it) }
            .distinct()
            .forEach { family ->
                writeFileIfMissing(File(packageDir, familyInitPath(packageDir, family)), "")
            }
    }

    /**
     * Where `target add` puts a family's `__init__.py`: inside the import package
     * (`src/<family>/<import name>/`), like `src/main/<import name>/` (#188). A package that still has the
     * old flat `src/main/__init__.py`, or whose pyproject names no project, keeps the flat
     * `src/<family>/__init__.py`, so its build does not change.
     */
    private fun familyInitPath(
        packageDir: File,
        family: String,
    ): String {
        val name =
            File(packageDir, "pyproject.toml")
                .takeIf { it.isFile }
                ?.let { (TomlEditor(it.readText()).getValue("project", "name") as? TomlValue.String)?.value }
                ?.takeIf { it.isNotBlank() }
        if (name == null || File(packageDir, "src/main/__init__.py").isFile) {
            return "src/$family/__init__.py"
        }
        return "src/$family/${name.toImportName()}/__init__.py"
    }

    private fun removeTargetsFromPackage(
        packagePyproject: File,
        targets: List<String>,
    ) {
        if (!packagePyproject.exists()) {
            return
        }

        val packageEditor = TomlEditor(packagePyproject.readText())
        val tablePath = "tool.ppp.dependencies"
        if (!packageEditor.hasTable(tablePath)) {
            return
        }

        packageEditor.removeFromArray(
            tablePath = tablePath,
            key = "platforms",
            *targets.toTypedArray(),
        )
        packagePyproject.writeText(packageEditor.toTomlString())
    }

    private fun extractDependencyName(spec: String): String {
        val requirement = spec.substringBefore(';').trim()
        val match =
            Regex("^[A-Za-z0-9_.-]+")
                .find(requirement)
                ?: throw IllegalArgumentException("Invalid dependency spec: $spec")
        return match.value.lowercase()
    }

    private fun extractDependencyMarker(spec: String): String? {
        val index = spec.indexOf(';')
        if (index == -1) {
            return null
        }
        return spec.substring(index + 1).trim()
    }
}
