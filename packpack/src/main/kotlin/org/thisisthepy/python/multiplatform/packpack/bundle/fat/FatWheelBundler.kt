package org.thisisthepy.python.multiplatform.packpack.bundle.fat

import org.thisisthepy.python.multiplatform.packpack.compile.backend.external.ANDROID_API_LEVEL
import org.thisisthepy.python.multiplatform.packpack.utils.deleteWithoutFollowingLinks
import org.thisisthepy.python.multiplatform.packpack.bundle.BundleRequest
import org.thisisthepy.python.multiplatform.packpack.bundle.BundleResult
import org.thisisthepy.python.multiplatform.packpack.bundle.BundleType
import org.thisisthepy.python.multiplatform.packpack.bundle.WheelBytecode
import org.thisisthepy.python.multiplatform.packpack.bundle.BundlerInterface
import org.thisisthepy.python.multiplatform.packpack.bundle.PythonTags
import org.thisisthepy.python.multiplatform.packpack.bundle.RenderedWheelMetadata
import org.thisisthepy.python.multiplatform.packpack.bundle.WheelMetadata
import org.thisisthepy.python.multiplatform.packpack.utils.Platforms
import org.thisisthepy.python.multiplatform.packpack.utils.readWorkspaceMembers
import org.thisisthepy.python.multiplatform.packpack.utils.toml.TomlEditor
import org.thisisthepy.python.multiplatform.packpack.utils.toml.TomlValue
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Bundle type `fat`: a `.whl` archive that includes the current package together with its
 * dependencies.
 *
 * ## What the SPEC actually says
 *
 * `docs/SPEC.md` states exactly one sentence about this bundle type -- *"`fat`: Produces a
 * wheel-like archive that includes the current package together with its dependencies"* -- plus the
 * same output path convention (`<package>/build/packpack/<bundle type>/<build type>/<build level>`)
 * every other bundle type uses.
 *
 * ## Where "dependencies" comes from -- the part the SPEC does not say
 *
 * A dependency listed in the package's `pyproject.toml` `project.dependencies` is vendored from one
 * of two places:
 *
 * - **Workspace-local**: its declared name matches another package in the same workspace
 *   (`tool.uv.workspace.members`, read via [readWorkspaceMembers], matched against each member's own
 *   declared `project.name` -- `CrossEnv.resolvePackageSpec` already does very similar member
 *   matching for `pypackpack <package>` commands, this is the read-only analogue for `bundle`). That
 *   matched sibling package must already have been built (`pypackpack build <sibling>`), exactly
 *   like this package itself.
 * - **Third-party**: found as a `<name>-<version>.dist-info` directory under
 *   `<package>/build/crossenv/<canonicalTarget>`, the per-target install directory
 *   `CrossEnv.syncDependencies` (`dependency/middleware/environment/CrossEnv.kt`) populates via
 *   `UVBackend.installDependenciesToTarget` (`uv pip install -r pyproject.toml --target ...
 *   --python-platform ...`). That subsystem did not exist when this class was first written -- this
 *   KDoc used to say so, and `docs/SPEC.md`'s "Per-package target dependency management" -> "Not yet
 *   implemented (target)" list named it explicitly -- but it is real now (see `CrossEnv`,
 *   `UVBackend`, `BackendInterface.installDependenciesToTarget`), so this bundler consumes it rather
 *   than continuing to refuse every non-workspace dependency. `pypackpack <package> sync --target
 *   <target>` must have been run first; if the crossenv directory for the requested target is
 *   missing (or missing a specific dependency), `bundle` fails naming it and pointing at that
 *   command, rather than silently shipping a "fat" wheel that is missing part of what it claims to
 *   include.
 *
 * ## Everything else
 *
 * Once the payload (own package files plus each vendored sibling's files, merged by relative path)
 * is assembled, this class is deliberately identical to [SingleWheelBundler][org.thisisthepy.python.multiplatform.packpack.bundle.single.SingleWheelBundler]:
 * same destdir-lookup algorithm (per package), same tag derivation from payload extensions and target
 * interpreter (`PythonTags`), same per-family platform tag scheme (PEP 425/600/656/730/738), same
 * PEP 621 `METADATA` / `WHEEL` / `RECORD` shape via `WheelMetadata`, same determinism (sorted
 * entries, fixed 1980-01-01 zip timestamp), and the same `instant`/`bytecode`/`mixed`/`native` build
 * levels.
 *
 * A vendored sibling package contributes its `dist/site-packages` contents directly (same exclusions
 * as the primary package: `__pycache__/`, `*.pyc`/`*.pyo`, dot-entries) with **no dist-info of its
 * own** -- it is flattened into this wheel's `site-packages`, not nested as an independently
 * installed distribution, which is what "fat"/vendored bundling means as opposed to a dependency
 * resolver's normal multi-distribution install. A file path collision between the primary package
 * and a vendored dependency (or between two vendored dependencies) fails loudly rather than letting
 * one silently overwrite the other.
 */
class FatWheelBundler : BundlerInterface {
    private companion object {
        val SUPPORTED_BUILD_LEVELS = setOf("instant", "bytecode", "mixed", "native")
        const val SITE_PACKAGES_DIR_NAME = "site-packages"
        const val WHEEL_VERSION = "1.0"
        const val GENERATOR = "pypackpack 0.1.0"
        const val ANDROID_MIN_SDK_FLOOR = 21
        const val DETERMINISTIC_ZIP_TIME_MS = 315532800000L

        val EXCLUDED_DIRECTORY_NAMES = setOf("__pycache__")
        val EXCLUDED_EXTENSIONS = setOf("pyc", "pyo")
        val NATIVE_EXTENSION_EXTENSIONS = setOf("so", "pyd", "dylib")
    }

    override fun bundle(request: BundleRequest): Result<BundleResult> =
        runCatching {
            val packageDir = request.packageDir.canonicalFile
            require(packageDir.isDirectory) { "Package directory not found: ${packageDir.absolutePath}" }

            val pyproject = File(packageDir, "pyproject.toml")
            require(pyproject.isFile) { "pyproject.toml not found in ${packageDir.absolutePath}" }

            require(request.buildLevel in SUPPORTED_BUILD_LEVELS) {
                "Unsupported build level '${request.buildLevel}' for bundle type " +
                    "'${BundleType.FAT.id}'. Supported build levels: " +
                    "${SUPPORTED_BUILD_LEVELS.joinToString(", ") { "'$it'" }}."
            }
            require(request.buildType.isNotBlank()) { "Build type cannot be blank" }

            val canonicalTarget =
                Platforms.normalizeTarget(request.target)
                    ?: throw IllegalArgumentException(Platforms.unsupportedTargetMessage(request.target))
            val descriptor = Platforms.describeTarget(canonicalTarget)
            Platforms.requireValidMinSdk(request.minSdk, descriptor.family)
            require(request.minSdk == null || request.minSdk >= ANDROID_MIN_SDK_FLOOR) {
                "Android wheel tag (PEP 738) requires minSdk >= $ANDROID_MIN_SDK_FLOOR (its own floor), " +
                    "was ${request.minSdk}."
            }

            val editor = TomlEditor(pyproject.readText())
            val packageName = (editor.getValue("project", "name") as? TomlValue.String)?.value ?: packageDir.name
            val version = (editor.getValue("project", "version") as? TomlValue.String)?.value ?: "0.0.0"
            val requiresPython = (editor.getValue("project", "requires-python") as? TomlValue.String)?.value

            val ownPayload = collectPayload(locateSitePackages(packageDir, packageName, canonicalTarget, request.buildType, request.buildLevel))
            val dependencyPayload = collectDependencyPayload(packageDir, editor, packageName, canonicalTarget, request.buildType, request.buildLevel)

            val merged = mergePayloads(ownPayload, dependencyPayload)
            require(merged.isNotEmpty()) {
                "No installed files found for package '$packageName'. Run `pypackpack build $packageName` first."
            }
            // At bytecode the package's and its workspace members' code is compiled; third-party code from
            // the crossenv ships as source, as in the resource bundle (#192).
            val staging = WheelBytecode.stagingDir(packageDir, BundleType.FAT, request.buildType)
            val crossenvRoot = File(packageDir, "build/crossenv").canonicalPath + File.separator
            val payload =
                if (request.buildLevel == WheelBytecode.LEVEL) {
                    WheelBytecode.compile(packageDir, merged, keepSource = request.buildType != "release", stagingDir = staging) {
                        it.canonicalPath.startsWith(crossenvRoot)
                    }
                } else {
                    merged
                }

            val escapedName = packageName.wheelEscaped()
            val platformTag = platformTag(canonicalTarget, descriptor.family, request.minSdk)
            val tags = PythonTags.forPayload(request.pythonVersion, payload.keys, requiresPython, PythonTags.configuredRustAbi(editor))
            val distInfoDir = "$escapedName-$version.dist-info"
            val wheelFileName = "$escapedName-$version-${tags.pythonTag}-${tags.abiTag}-$platformTag.whl"
            val rootIsPurelib = payload.keys.none { it.substringAfterLast('.', "") in NATIVE_EXTENSION_EXTENSIONS }
            val renderedMetadata = WheelMetadata.render(packageDir, editor, packageName, version, distInfoDir)

            val outputDir = resolveOutputDir(request, packageDir)
            prepareOutputDir(outputDir, request.overwrite)
            val artifactFile = File(outputDir, wheelFileName)

            writeWheel(
                artifactFile = artifactFile,
                payload = payload,
                distInfoDir = distInfoDir,
                renderedMetadata = renderedMetadata,
                platformTag = platformTag,
                tags = tags,
                rootIsPurelib = rootIsPurelib,
            )
            staging.deleteRecursively()

            BundleResult(
                bundleType = BundleType.FAT,
                outputDir = outputDir,
                manifestFile = File(outputDir, "$distInfoDir/RECORD"),
                fileCount = payload.size,
                artifactFile = artifactFile,
            )
        }

    // --- Dependency resolution (workspace-local + crossenv-installed third-party; see class KDoc) -

    /**
     * Reads `project.dependencies` and vendors each entry from one of two sources:
     *
     * - A **workspace-local** dependency (its declared name matches another package in the same
     *   `tool.uv.workspace.members`, matched via [readWorkspaceMembers] against each member's own
     *   `project.name`) is vendored from that sibling's own already-built payload, exactly as
     *   before this method grew a second source.
     * - A **third-party** dependency is vendored from `<package>/build/crossenv/<canonicalTarget>`,
     *   the per-target install directory [CrossEnv.syncDependencies][org.thisisthepy.python.multiplatform.packpack.dependency.middleware.environment.CrossEnv.syncDependencies]
     *   now populates via `uv pip install -r pyproject.toml --target ... --python-platform ...`
     *   (this is the subsystem the class KDoc used to say did not exist). That directory holds one
     *   `<name>-<version>.dist-info/` per installed distribution, **declared or transitive** --
     *   `requests` pulls in `urllib3`/`certifi`/etc. without any of those appearing in
     *   `project.dependencies` itself -- so once at least one declared dependency resolves to a
     *   third-party name, every dist-info found there (other than one matching a workspace member
     *   or this package's own name) is vendored, not just the ones named directly. Each
     *   distribution's own file list comes from its `RECORD` (excluding the dist-info directory's
     *   own entries), which is how `pip`/`uv` themselves know which installed files belong to which
     *   distribution -- an install-directory-wide file walk would not have that attribution, since
     *   directories are flat and unprefixed by owning package.
     *
     * Fails naming every declared dependency that is neither a workspace member nor found in the
     * target's crossenv directory (including when that directory does not exist at all, which
     * likely means `pypackpack <package> sync --target <target>` was never run).
     */
    private fun collectDependencyPayload(
        packageDir: File,
        editor: TomlEditor,
        ownPackageName: String,
        canonicalTarget: String,
        buildType: String,
        buildLevel: String,
    ): Map<String, File> {
        val dependencyNames = editor.getArray("project", "dependencies").map { extractDependencyName(it) }
        if (dependencyNames.isEmpty()) return emptyMap()

        val workspaceRoot = findWorkspaceRootOrNull(packageDir)
        val members =
            workspaceRoot?.let { root ->
                readWorkspaceMembers(root).mapNotNull { relative ->
                    val memberDir = File(root, relative).canonicalFile
                    val memberPyproject = File(memberDir, "pyproject.toml")
                    if (!memberPyproject.isFile) return@mapNotNull null
                    val memberName =
                        (TomlEditor(memberPyproject.readText()).getValue("project", "name") as? TomlValue.String)
                            ?.value ?: memberDir.name
                    memberName to memberDir
                }
            }.orEmpty()

        val crossenvDir = File(packageDir, "build/crossenv/$canonicalTarget")
        val thirdPartyDistInfos: Map<String, File> =
            if (crossenvDir.isDirectory) {
                crossenvDir
                    .listFiles()
                    .orEmpty()
                    .filter { it.isDirectory && it.name.endsWith(".dist-info") }
                    .associateBy { distInfoPackageName(it.name).normalizedForMatch() }
            } else {
                emptyMap()
            }

        val unresolved = mutableListOf<String>()
        val payload = sortedMapOf<String, File>()
        var usesThirdParty = false

        for (depName in dependencyNames) {
            val match = members.firstOrNull { (memberName, _) -> memberName.normalizedForMatch() == depName.normalizedForMatch() }
            if (match != null) {
                val (memberName, memberDir) = match
                val memberPayload = collectPayload(locateSitePackages(memberDir, memberName, canonicalTarget, buildType, buildLevel))
                require(memberPayload.isNotEmpty()) {
                    "Dependency '$memberName' (workspace member at ${memberDir.absolutePath}) has no compiled " +
                        "output. Run `pypackpack build $memberName` first."
                }
                mergeInto(payload, memberPayload, memberName)
                continue
            }

            if (depName.normalizedForMatch() in thirdPartyDistInfos) {
                usesThirdParty = true
                continue
            }

            unresolved += depName
        }

        require(unresolved.isEmpty()) {
            "Cannot bundle type 'fat': ${unresolved.joinToString(", ")} " +
                (if (unresolved.size == 1) "is" else "are") +
                " not workspace-local package(s) and " +
                (if (unresolved.size == 1) "was" else "were") +
                " not found under ${crossenvDir.absolutePath}. Run `pypackpack $ownPackageName sync " +
                "--target $canonicalTarget` first to install third-party dependencies for this target, " +
                "or make ${if (unresolved.size == 1) "it" else "them"} a workspace member instead."
        }

        if (usesThirdParty) {
            val excludedNames = (members.map { (name, _) -> name } + ownPackageName).map { it.normalizedForMatch() }.toSet()
            for ((normalizedName, distInfoDir) in thirdPartyDistInfos) {
                if (normalizedName in excludedNames) continue
                val depPayload = collectThirdPartyPayload(crossenvDir, distInfoDir)
                require(depPayload.isNotEmpty()) {
                    "Distribution at ${distInfoDir.absolutePath} has no files listed in its RECORD outside " +
                        "its own dist-info; refusing to vendor an empty payload."
                }
                mergeInto(payload, depPayload, distInfoDir.name)
            }
        }

        return payload
    }

    /** The package name portion of a `<name>-<version>.dist-info` directory name. */
    private fun distInfoPackageName(distInfoDirName: String): String =
        distInfoDirName.removeSuffix(".dist-info").substringBeforeLast('-')

    /**
     * A distribution's own files per its `RECORD` (paths relative to the crossenv target
     * directory, i.e. the install root), excluding the entries that belong to the dist-info
     * directory itself.
     */
    private fun collectThirdPartyPayload(
        crossenvDir: File,
        distInfoDir: File,
    ): Map<String, File> {
        val record = File(distInfoDir, "RECORD")
        require(record.isFile) {
            "Missing RECORD in ${distInfoDir.absolutePath}; cannot determine which installed files belong " +
                "to this distribution."
        }
        val distInfoPrefix = "${distInfoDir.name}/"

        return record
            .readLines()
            .mapNotNull { line -> line.substringBefore(',').trim().takeIf { it.isNotEmpty() } }
            .filterNot { it.startsWith(distInfoPrefix) }
            .map { relativePath -> relativePath to File(crossenvDir, relativePath) }
            .filter { (_, file) -> file.isFile && !file.isExcludedFile() }
            .toMap()
            .toSortedMap()
    }

    private fun mergeInto(
        payload: MutableMap<String, File>,
        additions: Map<String, File>,
        sourceLabel: String,
    ) {
        for ((path, file) in additions) {
            require(!payload.containsKey(path)) {
                "File path collision while vendoring dependency '$sourceLabel': '$path' is already provided " +
                    "by another source in this fat bundle."
            }
            payload[path] = file
        }
    }

    private fun findWorkspaceRootOrNull(startDir: File): File? {
        var current: File? = startDir.canonicalFile
        while (current != null) {
            if (readWorkspaceMembers(current).isNotEmpty()) return current
            current = current.parentFile
        }
        return null
    }

    private fun mergePayloads(
        own: Map<String, File>,
        dependencies: Map<String, File>,
    ): Map<String, File> {
        val merged = sortedMapOf<String, File>()
        merged.putAll(own)
        for ((path, file) in dependencies) {
            require(!merged.containsKey(path)) {
                "File path collision while vendoring dependencies: '$path' is provided by both the package " +
                    "itself and a vendored dependency."
            }
            merged[path] = file
        }
        return merged
    }

    private fun extractDependencyName(spec: String): String {
        val requirement = spec.substringBefore(';').trim()
        val match =
            Regex("^[A-Za-z0-9_.-]+")
                .find(requirement)
                ?: throw IllegalArgumentException("Invalid dependency spec: $spec")
        return match.value
    }

    /** pip/PEP 503 normalization: case-insensitive, `-`/`_`/`.` runs are equivalent. */
    private fun String.normalizedForMatch(): String = lowercase().replace(Regex("[-_.]+"), "-")

    // --- Payload location & collection (mirrors SingleWheelBundler; see class KDoc) ---------------

    private fun locateSitePackages(
        packageDir: File,
        packageName: String,
        canonicalTarget: String,
        buildType: String,
        buildLevel: String,
    ): File {
        val destdir = File(packageDir, "dist/${canonicalTarget}/${buildType}/${buildLevel}")
        require(destdir.isDirectory) {
            "No compiled output found under ${destdir.absolutePath}. Run `pypackpack build $packageName --type $buildType --level $buildLevel --target $canonicalTarget` first."
        }
        val matches =
            destdir
                .walkTopDown()
                .filter { it.isDirectory && it.name == SITE_PACKAGES_DIR_NAME }
                .toList()

        require(matches.isNotEmpty()) {
            "No '$SITE_PACKAGES_DIR_NAME' directory found under ${destdir.absolutePath}. " +
                "Expected a Meson destdir install; run `pypackpack build $packageName` first."
        }
        require(matches.size == 1) {
            "Multiple '$SITE_PACKAGES_DIR_NAME' directories found under ${destdir.absolutePath}: " +
                matches.joinToString(", ") { it.absolutePath } + ". Refusing to guess which one to bundle."
        }
        return matches.single()
    }

    private fun collectPayload(sitePackages: File): Map<String, File> =
        sitePackages
            .walkTopDown()
            .onEnter { directory -> !directory.isExcludedDirectory() }
            .filter { it.isFile && !it.isExcludedFile() }
            .associateBy { file ->
                sitePackages
                    .toPath()
                    .relativize(file.toPath())
                    .toString()
                    .replace(File.separatorChar, '/')
            }.toSortedMap()

    private fun File.isExcludedDirectory(): Boolean = name in EXCLUDED_DIRECTORY_NAMES || name.startsWith(".")

    private fun File.isExcludedFile(): Boolean = extension.lowercase() in EXCLUDED_EXTENSIONS || name.startsWith(".")

    private fun String.wheelEscaped(): String = replace(Regex("[-_.]+"), "_").lowercase()

    private fun resolveOutputDir(
        request: BundleRequest,
        packageDir: File,
    ): File {
        val conventional =
            File(
                packageDir,
                "build/packpack/${BundleType.FAT.id}/${request.buildType}/${request.buildLevel}",
            )
        val target = request.outputDir ?: conventional
        target.mkdirs()
        return target.canonicalFile
    }

    private fun prepareOutputDir(
        outputDir: File,
        overwrite: Boolean,
    ) {
        val existingWheel = outputDir.listFiles()?.any { it.extension == "whl" } ?: false
        if (existingWheel) {
            require(overwrite) {
                "Bundle output already exists: ${outputDir.absolutePath}. Use --overwrite to replace it."
            }
            outputDir.listFiles()?.forEach { it.deleteWithoutFollowingLinks() }
        }
        check(outputDir.mkdirs() || outputDir.isDirectory) {
            "Failed to create bundle output: ${outputDir.absolutePath}"
        }
    }

    // --- Platform tag computation (identical to SingleWheelBundler) -------------------------------

    private fun rawArch(canonicalTarget: String): String = canonicalTarget.substringBefore('-')

    private fun platformTag(
        canonicalTarget: String,
        family: String,
        minSdk: Int?,
    ): String =
        when (family) {
            "windows" -> windowsPlatformTag(canonicalTarget)
            "macos" -> macosPlatformTag(canonicalTarget)
            "ios" -> iosPlatformTag(canonicalTarget)
            "android" -> androidPlatformTag(canonicalTarget, minSdk)
            "wasm" -> wasmPlatformTag(canonicalTarget)
            "linux" -> linuxPlatformTag(canonicalTarget)
            else -> throw IllegalArgumentException("No wheel platform tag scheme for target family '$family' ($canonicalTarget)")
        }

    private fun windowsPlatformTag(canonicalTarget: String): String =
        when (rawArch(canonicalTarget)) {
            "x86_64" -> "win_amd64"
            "aarch64" -> "win_arm64"
            "i686" -> "win32"
            else -> throw IllegalArgumentException("Unsupported Windows arch in target: $canonicalTarget")
        }

    private fun macosPlatformTag(canonicalTarget: String): String =
        when (val arch = rawArch(canonicalTarget)) {
            "aarch64" -> "macosx_11_0_arm64"
            "x86_64" -> "macosx_10_9_x86_64"
            else -> throw IllegalArgumentException("Unsupported macOS arch in target: $canonicalTarget ($arch)")
        }

    private fun iosPlatformTag(canonicalTarget: String): String {
        val arch = rawArch(canonicalTarget)
        val sdk = if (canonicalTarget.contains("simulator")) "iphonesimulator" else "iphoneos"
        // Rust's `aarch64-apple-ios-sim` cannot go below iOS 14.0, so the Cargo backend's arm64
        // simulator extensions are 14.0 binaries; the tag must not claim 13.0 (#118).
        val floor = if (sdk == "iphonesimulator" && arch == "arm64") "14_0" else "13_0"
        return "ios_${floor}_${arch}_$sdk"
    }

    private fun androidPlatformTag(
        canonicalTarget: String,
        minSdk: Int?,
    ): String {
        val abi =
            when (val arch = rawArch(canonicalTarget)) {
                "aarch64" -> "arm64_v8a"
                "x86_64" -> "x86_64"
                else -> throw IllegalArgumentException("Unsupported Android arch in target: $canonicalTarget ($arch)")
            }
        // Undeclared: the level every Android extension is linked for (Cargo.kt's ANDROID_API_LEVEL,
        // the NDK's `<triple>24-clang`), not PEP 738's lower floor (#118).
        val apiLevel = minSdk ?: ANDROID_API_LEVEL
        return "android_${apiLevel}_$abi"
    }

    private fun wasmPlatformTag(canonicalTarget: String): String {
        val suffix = canonicalTarget.substringAfter('-')
        if (suffix != "emscripten") {
            throw IllegalArgumentException("Unsupported wasm target (expected 'wasm32-emscripten'): $canonicalTarget")
        }
        return Platforms.wasmPlatformTag(rawArch(canonicalTarget))
    }

    private fun linuxPlatformTag(canonicalTarget: String): String {
        val arch = rawArch(canonicalTarget)
        val suffix = canonicalTarget.substringAfter('-')
        return when {
            suffix == "manylinux2014" -> "manylinux_2_17_$arch"
            suffix.startsWith("manylinux_") -> "manylinux_${suffix.removePrefix("manylinux_")}_$arch"
            suffix.contains("musl") -> "musllinux_1_2_$arch"
            else -> "linux_$arch"
        }
    }

    // --- Wheel archive writing (identical to SingleWheelBundler) ----------------------------------

    private fun writeWheel(
        artifactFile: File,
        payload: Map<String, File>,
        distInfoDir: String,
        renderedMetadata: RenderedWheelMetadata,
        platformTag: String,
        tags: PythonTags,
        rootIsPurelib: Boolean,
    ) {
        val wheelFile = renderWheelFile(platformTag, tags, rootIsPurelib)

        val recordRows = mutableListOf<Triple<String, String, Long>>()

        ZipOutputStream(artifactFile.outputStream().buffered()).use { zip ->
            payload.toSortedMap().forEach { (relativePath, source) ->
                val bytes = source.readBytes()
                writeDeterministicEntry(zip, relativePath, bytes)
                recordRows += Triple(relativePath, sha256UrlSafe(bytes), bytes.size.toLong())
            }

            renderedMetadata.licenseFiles.toSortedMap().forEach { (entryPath, source) ->
                val bytes = source.readBytes()
                writeDeterministicEntry(zip, entryPath, bytes)
                recordRows += Triple(entryPath, sha256UrlSafe(bytes), bytes.size.toLong())
            }

            val metadataBytes = renderedMetadata.metadataText.toByteArray(Charsets.UTF_8)
            writeDeterministicEntry(zip, "$distInfoDir/METADATA", metadataBytes)
            recordRows += Triple("$distInfoDir/METADATA", sha256UrlSafe(metadataBytes), metadataBytes.size.toLong())

            val wheelBytes = wheelFile.toByteArray(Charsets.UTF_8)
            writeDeterministicEntry(zip, "$distInfoDir/WHEEL", wheelBytes)
            recordRows += Triple("$distInfoDir/WHEEL", sha256UrlSafe(wheelBytes), wheelBytes.size.toLong())

            val record = renderRecord(recordRows.sortedBy { it.first }, "$distInfoDir/RECORD")
            val recordBytes = record.toByteArray(Charsets.UTF_8)
            writeDeterministicEntry(zip, "$distInfoDir/RECORD", recordBytes)

            val manifestFile = File(artifactFile.parentFile, "$distInfoDir/RECORD")
            manifestFile.parentFile.mkdirs()
            manifestFile.writeBytes(recordBytes)
        }
    }

    private fun writeDeterministicEntry(
        zip: ZipOutputStream,
        name: String,
        bytes: ByteArray,
    ) {
        val entry = ZipEntry(name)
        entry.time = DETERMINISTIC_ZIP_TIME_MS
        entry.method = ZipEntry.DEFLATED
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun sha256UrlSafe(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return "sha256=" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    private fun renderWheelFile(
        platformTag: String,
        tags: PythonTags,
        rootIsPurelib: Boolean,
    ): String =
        buildString {
            appendLine("Wheel-Version: $WHEEL_VERSION")
            appendLine("Generator: $GENERATOR")
            appendLine("Root-Is-Purelib: ${if (rootIsPurelib) "true" else "false"}")
            appendLine("Tag: ${tags.pythonTag}-${tags.abiTag}-$platformTag")
        }

    private fun renderRecord(
        rows: List<Triple<String, String, Long>>,
        recordSelfPath: String,
    ): String =
        buildString {
            rows.forEach { (path, hash, size) -> appendLine("$path,$hash,$size") }
            appendLine("$recordSelfPath,,")
        }
}
