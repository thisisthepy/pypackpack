package org.thisisthepy.python.multiplatform.packpack.dependency.middleware

import org.thisisthepy.python.multiplatform.packpack.utils.deleteWithoutFollowingLinks
import kotlinx.coroutines.runBlocking
import org.thisisthepy.python.multiplatform.packpack.dependency.backend.BackendType
import org.thisisthepy.python.multiplatform.packpack.dependency.middleware.environment.CrossEnv
import org.thisisthepy.python.multiplatform.packpack.utils.Platforms
import org.thisisthepy.python.multiplatform.packpack.utils.findProjectRoot
import org.thisisthepy.python.multiplatform.packpack.utils.readWorkspaceMembers
import org.thisisthepy.python.multiplatform.packpack.utils.toml.TomlEditor
import org.thisisthepy.python.multiplatform.packpack.utils.toml.TomlValue
import java.io.File
import java.time.Year
import org.thisisthepy.python.multiplatform.packpack.dependency.backend.BackendInterface

private const val PYPROJECT_FILE = "pyproject.toml"
private const val VENV_DIR = ".venv"

/** Default middleware implementation */
class DefaultMiddleware : MiddlewareInterface {
    private lateinit var backend: BackendInterface
    private lateinit var crossEnv: CrossEnv

    /** Initialize middleware */
    override fun initialize() {
        if (!::backend.isInitialized) {
            backend = BackendInterface.create(BackendType.UV)
            backend.initialize()
        }
    }

    private fun crossEnvService(): CrossEnv {
        if (!::crossEnv.isInitialized) {
            crossEnv = CrossEnv()
            crossEnv.initialize(backend)
        }
        return crossEnv
    }

    /** Init Project */
    override fun initProject(
        path: String?,
        targets: List<String>?,
        extraArgs: Map<String, String>?,
    ): Result<String> {
        // An unknown target is refused before uv creates anything (docs/SPEC.md *Project creation*).
        if (!targets.isNullOrEmpty()) {
            runCatching { Platforms.normalizeTargetsOrThrow(targets, label = "platform") }
                .onFailure { return Result.failure(it) }
        }
        val targetDir = path?.let { File(it) } ?: File(System.getProperty("user.dir"))
        existingProjectRejection(targetDir)?.let { return Result.failure(IllegalStateException(it)) }
        val otherTools = otherPackagingToolFiles(targetDir)
        val uvArgs =
            (extraArgs?.toMutableMap() ?: mutableMapOf()).apply {
                putIfAbsent("bare", "")
                // A standalone project: without this, uv joins the nearest ancestor pyproject.toml
                // as a workspace member and writes [tool.uv.workspace] into that unrelated file.
                // A package inside a ppp workspace is created by `package add` (CrossEnv), not here.
                putIfAbsent("no-workspace", "")
            }
        val result = runBlocking { backend.initProject(path, uvArgs) }
        if (result.isFailure) return result

        val targetPlatforms: List<String>? = targets
        val projectDir = path?.let { File(it) } ?: File(System.getProperty("user.dir"))
        val pyprojectTomlPath: String = File(projectDir, "pyproject.toml").absolutePath
        val pyprojectTomlContent = File(pyprojectTomlPath).readText()
        val editor = TomlEditor(pyprojectTomlContent)

        if (!targetPlatforms.isNullOrEmpty()) {
            addPlatforms(editor, targetPlatforms)
        }

        val projectName = uvArgs["name"].takeUnless { it.isNullOrBlank() } ?: projectDir.name
        if (uvArgs.containsKey("package")) {
            // `uv init --bare --package` names uv_build as the backend but creates no module, and uv_build
            // looks in src/<name>/ by default. ppp's import package lives in src/main/<import name>/ (#188),
            // so point uv_build there and create it (#205).
            val importName = packageImportName(projectName)
            if (!editor.hasTable(UV_BUILD_BACKEND_TABLE)) editor.createTable(UV_BUILD_BACKEND_TABLE)
            editor.setValue(UV_BUILD_BACKEND_TABLE, "module-root", TomlValue.String("src/main"))
            editor.setValue(UV_BUILD_BACKEND_TABLE, "module-name", TomlValue.String(importName))
            File(projectDir, "src/main/$importName").mkdirs()
            writeFileIfMissing(File(projectDir, "src/main/$importName/__init__.py"), "")
        }

        File(pyprojectTomlPath).writeText(editor.toTomlString())
        writeInitScaffold(
            projectDir = projectDir,
            projectName = projectName,
            pythonVersion = uvArgs["python"].takeUnless { it.isNullOrBlank() },
        )

        if (otherTools.isEmpty()) return result
        val warning = otherPackagingToolsWarning(otherTools)
        return result.map { output -> listOf(output.trim(), warning).filter { it.isNotEmpty() }.joinToString("\n") }
    }

    /**
     * Add dependencies to a package
     * @param packageName Package name (optional)
     * @param dependencies List of dependencies to add
     * @param targets List of target platforms (optional)
     * @param extraArgs Extra arguments (optional)
     * @return Success status
     */
    override fun addDependencies(
        packageName: String?,
        dependencies: List<String>,
        targets: List<String>?,
        extraArgs: Map<String, String>?,
    ): Boolean {
        if (dependencies.isEmpty()) {
            println("No dependencies specified")
            return false
        }
        if (dependencies.any { it.contains(';') }) {
            println("Dependency markers in package names are not allowed.")
            return false
        }

        return if (packageName.isNullOrBlank()) {
            addRootDependencies(dependencies, extraArgs)
        } else {
            crossEnvService()
                .addDependencies(packageName, dependencies, targets, extraArgs)
                .onFailure {
                    println("Failed to add dependencies for package '$packageName': ${it.message}")
                }.isSuccess
        }
    }

    /**
     * Remove dependencies from a package
     * @param packageName Package name (optional)
     * @param dependencies List of dependencies to remove
     * @param targets List of target platforms (optional)
     * @param extraArgs Extra arguments (optional)
     * @return Success status
     */
    override fun removeDependencies(
        packageName: String?,
        dependencies: List<String>,
        targets: List<String>?,
        extraArgs: Map<String, String>?,
    ): Boolean {
        if (dependencies.isEmpty()) {
            println("No dependencies specified")
            return false
        }
        if (dependencies.any { it.contains(';') }) {
            println("Dependency markers in package names are not allowed.")
            return false
        }

        return if (packageName.isNullOrBlank()) {
            removeRootDependencies(dependencies, extraArgs)
        } else {
            crossEnvService()
                .removeDependencies(packageName, dependencies, targets, extraArgs)
                .onFailure {
                    println("Failed to remove dependencies for package '$packageName': ${it.message}")
                }.isSuccess
        }
    }

    /**
     * Synchronize dependencies for a package
     * @param packageName Package name (optional)
     * @param targets List of target platforms (optional)
     * @param extraArgs Extra arguments (optional)
     * @return Success status
     */
    override fun syncDependencies(
        packageName: String?,
        targets: List<String>?,
        extraArgs: Map<String, String>?,
    ): Boolean {
        if (packageName.isNullOrBlank()) {
            return syncRootDependencies(extraArgs)
        }

        return crossEnvService()
            .syncDependencies(packageName, targets, extraArgs)
            .onFailure {
                println("Failed to sync package '$packageName': ${it.message}")
            }.isSuccess
    }

    /**
     * Show dependency tree for a package
     * @param packageName Package name (optional)
     * @param targets List of target platforms (optional)
     * @param extraArgs Extra arguments (optional)
     * @return Success status
     */
    override fun showDependencyTree(
        packageName: String?,
        targets: List<String>?,
        extraArgs: Map<String, String>?,
    ): Boolean {
        if (!packageName.isNullOrBlank()) {
            return crossEnvService()
                .showDependencyTree(packageName, targets, extraArgs)
                .onSuccess { println(it) }
                .onFailure {
                    println("Failed to show dependency tree for package '$packageName': ${it.message}")
                }.isSuccess
        }

        val normalizedTargets = normalizeTreeTargets(targets)

        return runCatching {
            val baseDir = findProjectRoot()
            val options = extraArgs.orEmpty()

            for (target in normalizedTargets) {
                val callArgs = options + mapOf("python-platform" to target)
                val result =
                    runBlocking { backend.showDependencyTree(null, callArgs, baseDir) }
                println(result.getOrThrow())
            }
        }.onFailure {
            println("Failed to show dependency tree: ${it.message}")
        }.isSuccess
    }

    /** Add a new package to the workspace */
    override fun addPackage(
        packageName: String,
        path: String?,
        extraArgs: Map<String, String>?,
    ): Result<String> = crossEnvService().addPackage(packageName, path, extraArgs)

    /** Remove a package from the workspace */
    override fun removePackage(
        packageName: String,
        path: String?,
    ): Result<String> = crossEnvService().removePackage(packageName, path)

    /** Add target platforms to a package */
    override fun addTargets(
        packageName: String?,
        targets: List<String>,
    ): Result<String> = crossEnvService().addTargets(packageName, targets)

    /** Remove target platforms from a package */
    override fun removeTargets(
        packageName: String?,
        targets: List<String>,
    ): Result<String> = crossEnvService().removeTargets(packageName, targets)

    private fun addPlatforms(
        tomlEditor: TomlEditor,
        platforms: List<String>,
    ) {
        val tablePath = "tool.ppp.dependencies"
        val normalizedPlatforms = Platforms.normalizeTargetsOrThrow(platforms, label = "platform")

        // Create table if it doesn't exist
        if (!tomlEditor.hasTable(tablePath)) {
            tomlEditor.createTable(tablePath)
        }

        // Add to array with platform sorter
        tomlEditor.addToArray(
            tablePath = tablePath,
            key = "platforms",
            *normalizedPlatforms.toTypedArray(),
            sorter = { Platforms.sort(it) },
        )
    }

    override fun getToolVersion(): Result<String> = runBlocking { backend.getVersion() }

    override fun changePythonVersion(pythonVersion: String): Boolean {
        val projectRoot =
            findProjectRoot()
                ?: run {
                    println("Project root not found. Please initialize a project first.")
                    return false
                }

        // docs/SPEC.md *Cleaning up subpackage build directories on `python use`* (#159): each package's
        // Meson trees were configured against the old interpreter. Before the .venv goes, so a failure
        // leaves the project as it was.
        for (tree in compileTreesFor(projectRoot)) {
            if (tree.exists() && !tree.deleteWithoutFollowingLinks()) {
                println("Failed to remove the stale build directory ${tree.path}")
                return false
            }
        }

        val venvDir = File(projectRoot, VENV_DIR)

        if (venvDir.exists()) {
            println("Removing existing virtual environment...")
            if (!venvDir.deleteWithoutFollowingLinks()) {
                println("Failed to remove existing virtual environment")
                return false
            }
        }

        return runBlocking {
            backend
                .createVirtualEnvironment(venvDir.absolutePath, pythonVersion, workingDir = projectRoot)
                .onSuccess {
                    backend
                        .syncDependencies(venvDir.absolutePath, null, projectRoot)
                        .onSuccess {
                            println("Changed Python version to $pythonVersion")
                            println("Dependencies synchronized successfully")
                        }.onFailure { error ->
                            println("Failed to synchronize dependencies: ${error.message}")
                        }
                }.onFailure { error ->
                    println("Failed to change Python version to $pythonVersion: ${error.message}")
                }.isSuccess
        }
    }

    override fun listPythonVersions(): Boolean =
        runBlocking {
            backend
                .listPython()
                .onSuccess { output ->
                    println("Available Python versions:")
                    println(output)
                }.onFailure { error ->
                    println("Failed to list Python versions: ${error.message}")
                }.isSuccess
        }

    override fun findPythonVersion(pythonVersion: String): Boolean =
        runBlocking {
            backend
                .findPython(pythonVersion)
                .onSuccess { output ->
                    println("Found Python version:")
                    println(output)
                }.onFailure { error ->
                    println("Failed to find Python version $pythonVersion: ${error.message}")
                }.isSuccess
        }

    override fun installPythonVersion(pythonVersion: String, targetPlatform: String?): Result<String> =
        runBlocking {
            val targetPlatform = targetPlatform ?: Platforms.detectHostTarget()

            backend
                .installPython(pythonVersion, targetPlatform)
                .onSuccess {
                    println("Installed Python version $pythonVersion")
                }
        }

    override fun uninstallPythonVersion(pythonVersion: String): Boolean =
        runBlocking {
            backend
                .uninstallPython(pythonVersion)
                .onSuccess {
                    println("Uninstalled Python version $pythonVersion")
                }.onFailure { error ->
                    println("Failed to uninstall Python version $pythonVersion: ${error.message}")
                }.isSuccess
        }

    private fun addRootDependencies(
        dependencies: List<String>,
        extraArgs: Map<String, String>?,
    ): Boolean {
        val projectRoot =
            findProjectRoot()
                ?: run {
                    println("Project root not found. Please initialize a project first.")
                    return false
                }

        return runBlocking {
            backend
                .addDependencies(null, dependencies, extraArgs, projectRoot)
                .onSuccess {
                    println("Added dependencies: ${dependencies.joinToString(", ")}")
                }.onFailure { error ->
                    println("Failed to add dependencies: ${error.message}")
                }.isSuccess
        }
    }

    private fun removeRootDependencies(
        dependencies: List<String>,
        extraArgs: Map<String, String>?,
    ): Boolean {
        val projectRoot =
            findProjectRoot()
                ?: run {
                    println("Project root not found. Please initialize a project first.")
                    return false
                }

        return runBlocking {
            backend
                .removeDependencies(null, dependencies, extraArgs, projectRoot)
                .onSuccess {
                    println("Removed dependencies: ${dependencies.joinToString(", ")}")
                }.onFailure { error ->
                    println("Failed to remove dependencies: ${error.message}")
                }.isSuccess
        }
    }

    private fun syncRootDependencies(extraArgs: Map<String, String>?): Boolean {
        val projectRoot =
            findProjectRoot()
                ?: run {
                    println("Project root not found. Please initialize a project first.")
                    return false
                }

        val venvDir = File(projectRoot, VENV_DIR)

        return runBlocking {
            backend
                .syncDependencies(venvDir.absolutePath, extraArgs, projectRoot)
                .onSuccess {
                    println("Dependencies synchronized successfully")
                }.onFailure { error ->
                    println("Failed to synchronize dependencies: ${error.message}")
                }.isSuccess
        }
    }

    private fun normalizeTreeTargets(targets: List<String>?): List<String> {
        val defaults = listOf(Platforms.detectHostTarget())
        return Platforms.normalizeTargetsOrThrow(targets, defaultTargets = defaults)
    }

    private fun writeInitScaffold(
        projectDir: File,
        projectName: String,
        pythonVersion: String?,
    ) {
        writeFileIfMissing(
            File(projectDir, ".gitignore"),
            """
            .venv/
            __pycache__/
            *.pyc
            *.pyo
            *.pyd
            .python-version
            build/
            dist/
            *.egg-info/
            """.trimIndent() + "\n",
        )

        writeFileIfMissing(
            File(projectDir, "README.md"),
            """
            # $projectName

            A Python project managed by pypackpack.

            Use ppp to manage dependencies, targets, and builds.
            """.trimIndent() + "\n",
        )

        writeFileIfMissing(
            File(projectDir, "LICENSE"),
            """
            Copyright (c) ${Year.now().value} $projectName

            All rights reserved.
            """.trimIndent() + "\n",
        )

        pythonVersion?.let { version ->
            File(projectDir, ".python-version").writeText("$version\n")
        }
    }

    private fun writeFileIfMissing(
        file: File,
        content: String,
    ) {
        if (!file.exists()) {
            file.writeText(content)
        }
    }
}

internal object MarkerPolicy {
    fun markerForTarget(target: String): String {
        val descriptor = Platforms.describeTarget(target)
        val system = descriptor.markerSystem
        val machine = descriptor.markerMachine
        return "platform_system == '$system' and platform_machine == '$machine'"
    }

    /**
     * `sys.platform`-style spelling for each `platform.system()`-style
     * [Platforms.TargetDescriptor.markerSystem] value.
     *
     * `uv add --marker "<text from [markerForTarget]>"` does not persist that text verbatim into
     * `pyproject.toml`: it rewrites the `platform_system == '<value>'` clause into an equivalent
     * `sys_platform == '<value>'` clause and reorders the clauses alphabetically (verified by hand
     * against uv: `platform_system == 'Windows' and platform_machine == 'AMD64'` round-trips as
     * `platform_machine == 'AMD64' and sys_platform == 'win32'`; likewise Linux/Darwin/Android/
     * Emscripten). `iOS` was the one family that round-tripped unchanged in that same check, so
     * [targetKeyFor] treats both spellings as equivalent for every family rather than special-casing
     * iOS -- a future uv version normalizing it the same way should not silently break matching again.
     *
     * This is what made `removeDependencies` fail to find a target-scoped dependency it had itself
     * added (docs/SPEC.md's "remove --target" limitation, docs/issues/KNOWN_ISSUES.md): it compared the
     * literal text [markerForTarget] recomputes against whatever uv actually wrote, and those two
     * strings disagree.
     */
    private val SYS_PLATFORM_BY_MARKER_SYSTEM: Map<String, String> =
        mapOf(
            "Windows" to "win32",
            "Linux" to "linux",
            "Darwin" to "darwin",
            "Android" to "android",
            "Emscripten" to "emscripten",
            "iOS" to "ios",
        )

    private val MARKER_SYSTEM_BY_SYS_PLATFORM: Map<String, String> =
        SYS_PLATFORM_BY_MARKER_SYSTEM.entries.associate { (markerSystemValue, sysPlatformValue) ->
            sysPlatformValue to markerSystemValue
        }

    /**
     * Parses a persisted PEP 508 marker string (as read back from `project.dependencies`) into the
     * (family, machine) pair it constrains -- tolerant of both the `platform_system`/
     * `platform_machine` spelling [markerForTarget] writes and the `sys_platform`/`platform_machine`
     * spelling `uv add` actually persists (see [SYS_PLATFORM_BY_MARKER_SYSTEM]), and tolerant of
     * clause order. Returns null when the marker does not contain a recognizable system clause and
     * machine clause (e.g. hand-written markers outside this codebase's own convention).
     */
    fun targetKeyFor(markerText: String): Pair<String, String>? {
        val clauses =
            Regex("(platform_system|sys_platform|platform_machine)\\s*==\\s*'([^']*)'")
                .findAll(markerText)
                .associate { it.groupValues[1] to it.groupValues[2] }

        val machine = clauses["platform_machine"] ?: return null
        val system =
            clauses["platform_system"]
                ?: clauses["sys_platform"]?.let { MARKER_SYSTEM_BY_SYS_PLATFORM[it] }
                ?: return null

        return system to (LEGACY_MACHINE[system to machine] ?: machine)
    }

    /**
     * Machine values written before #49 or #107, which do not match their target under current uv,
     * mapped to the value [markerForTarget] writes now, so `remove --target` still finds those
     * entries.
     */
    private val LEGACY_MACHINE: Map<Pair<String, String>, String> =
        mapOf(
            ("Linux" to "arm64") to "aarch64",
            ("Android" to "arm64") to "aarch64",
            ("Windows" to "arm64") to "ARM64",
            ("Windows" to "x86_64") to "AMD64",
            ("Windows" to "i686") to "x86",
        )

    /** The (family, machine) key [targetKeyFor] would parse back out of [markerForTarget]'s own output. */
    fun targetKeyForTarget(target: String): Pair<String, String> {
        val descriptor = Platforms.describeTarget(target)
        return descriptor.markerSystem to descriptor.markerMachine
    }

    private val MIN_UV_FOR_WINDOWS_AMD64 = Triple(0, 13, 6)

    /**
     * Parses `uv --version` output (e.g. `uv 0.13.6` or `uv 0.12.3 (Homebrew 2026-08-07 aarch64-apple-darwin)`)
     * into `(major, minor, patch)`. Returns null if the output does not contain a recognizable version.
     */
    fun parseUvVersion(versionOutput: String): Triple<Int, Int, Int>? {
        val match = Regex("""\buv\s+(\d+)\.(\d+)\.(\d+)""").find(versionOutput) ?: return null
        return Triple(
            match.groupValues[1].toInt(),
            match.groupValues[2].toInt(),
            match.groupValues[3].toInt(),
        )
    }

    private fun isOlderThan(
        actual: Triple<Int, Int, Int>,
        minimum: Triple<Int, Int, Int>,
    ): Boolean {
        if (actual.first != minimum.first) return actual.first < minimum.first
        if (actual.second != minimum.second) return actual.second < minimum.second
        return actual.third < minimum.third
    }

    /**
     * Rejects `uv < 0.13.6` when [targets] contains `x86_64-pc-windows-msvc` (#107, #109).
     *
     * Since `uv 0.13.6` (astral-sh/uv#22935), `uv` evaluates `platform_machine` under
     * `--python-platform x86_64-pc-windows-msvc` as `AMD64`, matching Python's `platform.machine()`
     * on 64-bit x86 Windows. Under `uv < 0.13.6` it evaluated `platform_machine` as `x86_64`, so
     * the `platform_machine == 'AMD64'` marker [markerForTarget] writes would silently fail to
     * match during `sync` or `tree`.
     */
    fun requireUvForTargets(
        targets: Collection<String>,
        uvVersionOutput: String,
    ) {
        val canonicalTargets = targets.map { Platforms.normalizeTarget(it) ?: it }
        if ("x86_64-pc-windows-msvc" !in canonicalTargets) return
        val version = parseUvVersion(uvVersionOutput) ?: return
        if (isOlderThan(version, MIN_UV_FOR_WINDOWS_AMD64)) {
            val found = "${version.first}.${version.second}.${version.third}"
            throw IllegalStateException(
                "Target x86_64-pc-windows-msvc requires uv >= 0.13.6 (found uv $found): " +
                    "uv < 0.13.6 evaluates platform_machine as 'x86_64' instead of 'AMD64' " +
                    "(astral-sh/uv#22935) and would silently skip x86_64-pc-windows-msvc dependencies.",
            )
        }
    }
}

/** Where `pypackpack build` keeps a package's Meson trees (`compile/backend/DefaultBackend.compile`). */
private const val COMPILE_TREE_DIR = "build/packpack"

/**
 * The compile trees `python use` deletes (docs/SPEC.md *Cleaning up subpackage build directories on
 * `python use`*): `build/packpack` in each listed workspace member that exists inside [projectRoot], or in
 * [projectRoot] itself when it lists none. Glob members are not expanded.
 */
internal fun compileTreesFor(projectRoot: File): List<File> {
    val root = projectRoot.canonicalFile
    val members = readWorkspaceMembers(root)
    if (members.isEmpty()) return listOf(File(root, COMPILE_TREE_DIR))
    return members
        .filterNot { it.contains('*') }
        .map { File(root, it).canonicalFile }
        .filter { it.isDirectory && it.toPath().startsWith(root.toPath()) }
        .map { File(it, COMPILE_TREE_DIR) }
}

/** Files that show another packaging tool manages [dir] (docs/SPEC.md *Project creation*). */
private val OTHER_PACKAGING_TOOL_FILES = listOf("setup.py", "setup.cfg", "Pipfile", "poetry.lock", "pdm.lock", "environment.yml")

/**
 * `init` into a directory that already has a `pyproject.toml` is refused before uv runs, naming
 * whether it is already a ppp project (`[tool.ppp]`) or another tool's (`[tool.poetry]`, ...).
 */
internal fun existingProjectRejection(dir: File): String? {
    val pyproject = File(dir, "pyproject.toml")
    if (!pyproject.isFile) return null
    val text = pyproject.readText()
    val owner = when {
        Regex("""(?m)^\s*\[tool\.ppp[.\]]""").containsMatchIn(text) -> "it is already a pypackpack project"
        else -> Regex("""(?m)^\s*\[tool\.(poetry|pdm|hatch|flit|setuptools)[.\]]""").find(text)
            ?.let { "it is configured for ${it.groupValues[1]}" }
            ?: "a Python project already exists there"
    }
    return "${pyproject.path} exists: $owner. init creates a new project only; use target add / add in an existing pypackpack project."
}

internal fun otherPackagingToolFiles(dir: File): List<String> = OTHER_PACKAGING_TOOL_FILES.filter { File(dir, it).exists() }

internal fun otherPackagingToolsWarning(files: List<String>): String =
    "Warning: ${files.joinToString(", ")} in this directory belong to another packaging tool; pypackpack " +
        "uses pyproject.toml and uv and does not read them."

private const val UV_BUILD_BACKEND_TABLE = "tool.uv.build-backend"

/** The import name `init --package` gives a project name, as `package add` does (CrossEnv, #188). */
internal fun packageImportName(projectName: String): String =
    projectName
        .replace(Regex("[^A-Za-z0-9_]"), "_")
        .replace(Regex("^[0-9]+"), "")
        .ifBlank { "package_module" }
