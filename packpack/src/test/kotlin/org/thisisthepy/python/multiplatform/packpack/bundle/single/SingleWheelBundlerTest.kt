package org.thisisthepy.python.multiplatform.packpack.bundle.single

import org.junit.jupiter.api.io.TempDir
import org.thisisthepy.python.multiplatform.packpack.bundle.BundleRequest
import org.thisisthepy.python.multiplatform.packpack.bundle.BundleType
import org.thisisthepy.python.multiplatform.packpack.bundle.installVenvPython
import org.thisisthepy.python.multiplatform.packpack.bundle.wheelEntries
import org.thisisthepy.python.multiplatform.packpack.bundle.wheelEntryBytes
import org.thisisthepy.python.multiplatform.packpack.bundle.BundlerInterface
import org.thisisthepy.python.multiplatform.packpack.utils.Platforms
import java.io.File
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Specification tests for bundle type `single`.
 *
 * Spec source: `docs/SPEC.md` -> "Bundle Type" -> "`single`: Produces a wheel-like archive that
 * includes only the current package", plus the output-path convention
 * `<package>/build/packpack/<bundle type>/<build type>/<build level>` from the same document.
 *
 * The SPEC says nothing about wheel internals (destdir layout, filename/tag scheme, METADATA/WHEEL/
 * RECORD contents). Those choices -- and the reasoning behind each -- are written down in
 * `SingleWheelBundler`'s KDoc and pinned here, following the precedent `ResourceBundlerTest` set for
 * `resource`.
 *
 * Tests build a *synthetic* Meson destdir by hand (`writeDestdir`) instead of shelling out to a real
 * `meson`/`ninja` install, matching `ResourceBundlerTest`'s approach of writing fixture files directly
 * rather than invoking the tool it is downstream of. The destdir shapes used here (nested under
 * `usr/local/lib/python3.13/site-packages`, or under a bare `site-packages` with no prefix at all) were
 * chosen to match what a real `meson install --destdir=...` was observed to produce for a POSIX host
 * install (verified locally by running an actual `meson setup`/`compile`/`install` against a throwaway
 * C-extension project: the destdir nested the payload under `usr/local/lib/python3.13/site-packages`,
 * i.e. `<destdir>/<absolute prefix, leading slash stripped>/lib/pythonX.Y/site-packages`) plus the
 * no-prefix-nesting case a differently configured host/target could plausibly produce.
 */
class SingleWheelBundlerTest {
    @TempDir
    lateinit var tempDir: File

    private fun packageDir(
        name: String = "core",
        version: String = "0.1.0",
    ): File {
        val dir = File(tempDir, name)
        dir.mkdirs()
        File(dir, "pyproject.toml").writeText(
            """
            [project]
            name = "$name"
            version = "$version"
            """.trimIndent(),
        )
        return dir
    }

    /** Writes a file under `<pkg>/dist/<prefixSegments>/site-packages/<relativePath>`. */
    private fun writeDestdir(
        pkg: File,
        relativePath: String,
        content: ByteArray = "x".toByteArray(),
        prefix: String = "usr/local/lib/python3.13",
        target: String = org.thisisthepy.python.multiplatform.packpack.utils.Platforms.normalizeTarget("macos")!!,
        type: String = "debug",
        level: String = "instant",
    ) {
        val file = File(File(pkg, "dist/$target/$type/$level/$prefix/site-packages"), relativePath)
        file.parentFile.mkdirs()
        file.writeBytes(content)
    }

    private fun bundler() = BundlerInterface.create(BundleType.SINGLE)

    private fun zipEntryNames(whl: File): Set<String> = ZipFile(whl).use { zf -> zf.entries().asSequence().map { it.name }.toSet() }

    private fun zipEntryText(
        whl: File,
        entryName: String,
    ): String =
        ZipFile(whl).use { zf ->
            val entry = zf.getEntry(entryName) ?: error("entry not found: $entryName")
            zf.getInputStream(entry).bufferedReader().readText()
        }

    @Test
    fun create_returnsSingleWheelBundlerForSingleType() {
        assertTrue(BundlerInterface.create(BundleType.SINGLE) is SingleWheelBundler)
    }

    @Test
    fun bundle_writesWheelUnderConventionalOutputDirectory() {
        val pkg = packageDir()
        writeDestdir(pkg, "core/__init__.py", "VERSION = '0.1.0'\n".toByteArray())

        val result =
            bundler()
                .bundle(BundleRequest(packageDir = pkg, target = "macos"))
                .also { assertTrue(it.isSuccess, it.exceptionOrNull()?.stackTraceToString()) }
                .getOrThrow()

        assertEquals(
            File(pkg, "build/packpack/single/debug/instant").canonicalFile,
            result.outputDir.canonicalFile,
        )
        assertNotNull(result.artifactFile, "single bundle must produce a .whl artifact")
        assertTrue(result.artifactFile.isFile)
        assertEquals(result.outputDir.canonicalFile, result.artifactFile.parentFile.canonicalFile)
        assertEquals(BundleType.SINGLE, result.bundleType)
    }

    @Test
    fun bundle_wheelFilenameEncodesNamedVersionAndPlatformTag() {
        val pkg = packageDir(name = "My-Core", version = "1.2.3")
        writeDestdir(pkg, "my_core/__init__.py")

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos")).getOrThrow()

        // PEP 427 filename escaping: runs of -_. -> _, uppercase -> lowercase, for the *name* component.
        assertEquals("my_core-1.2.3-cp315-cp315t-macosx_11_0_arm64.whl", result.artifactFile!!.name)
    }

    @Test
    fun bundle_locatesSitePackagesUnderPosixPrefixNesting() {
        val pkg = packageDir()
        writeDestdir(pkg, "core/__init__.py", prefix = "usr/local/lib/python3.13", target = "x86_64-unknown-linux-gnu")

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "linux")).getOrThrow()

        assertTrue(zipEntryNames(result.artifactFile!!).contains("core/__init__.py"))
    }

    @Test
    fun bundle_locatesSitePackagesWithNoPrefixNesting() {
        val pkg = packageDir()
        writeDestdir(pkg, "core/__init__.py", prefix = "", target = "x86_64-unknown-linux-gnu")

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "linux")).getOrThrow()

        assertTrue(zipEntryNames(result.artifactFile!!).contains("core/__init__.py"))
    }

    @Test
    fun bundle_failsWhenNoCompiledOutputExists() {
        val pkg = packageDir()
        // No dist/ directory at all -- `pypackpack build` was never run.

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos"))

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("build"), result.exceptionOrNull()?.message)
    }

    @Test
    fun bundle_failsWhenDestdirHasNoSitePackagesDirectory() {
        val pkg = packageDir()
        File(pkg, "dist/aarch64-apple-darwin/debug/instant/usr/local/lib/python3.13").mkdirs()
        File(pkg, "dist/aarch64-apple-darwin/debug/instant/usr/local/lib/python3.13/not-site-packages.txt").writeText("x")

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos"))

        assertTrue(result.isFailure)
        assertTrue(
            result.exceptionOrNull()?.message.orEmpty().contains("site-packages"),
            result.exceptionOrNull()?.message,
        )
    }

    @Test
    fun bundle_wheelContainsMetadataWheelAndRecord() {
        val pkg = packageDir(name = "core", version = "0.1.0")
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-apple-darwin")

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos")).getOrThrow()
        val entries = zipEntryNames(result.artifactFile!!)

        assertTrue(entries.contains("core/__init__.py"), entries.toString())
        assertTrue(entries.contains("core-0.1.0.dist-info/METADATA"), entries.toString())
        assertTrue(entries.contains("core-0.1.0.dist-info/WHEEL"), entries.toString())
        assertTrue(entries.contains("core-0.1.0.dist-info/RECORD"), entries.toString())
    }

    @Test
    fun bundle_manifestIsWrittenToFilesystemAndMatchesArchiveContent() {
        val pkg = packageDir(name = "core", version = "0.1.0")
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-apple-darwin")

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos")).getOrThrow()
        val manifestFile = result.manifestFile

        assertTrue(manifestFile.isFile, "manifest not written: $manifestFile")

        val entries = zipEntryNames(result.artifactFile!!)
        val recordEntry = entries.firstOrNull { it.endsWith(".dist-info/RECORD") }
        assertNotNull(recordEntry, "RECORD not found in archive")

        val archiveContent = zipEntryText(result.artifactFile!!, recordEntry!!)
        assertEquals(archiveContent, manifestFile.readText())
    }

    @Test
    fun bundle_metadataDeclaresNameAndVersion() {
        val pkg = packageDir(name = "core", version = "0.1.0")
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-apple-darwin")

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos")).getOrThrow()
        val metadata = zipEntryText(result.artifactFile!!, "core-0.1.0.dist-info/METADATA")

        assertTrue(metadata.contains("Name: core"), metadata)
        assertTrue(metadata.contains("Version: 0.1.0"), metadata)
        assertTrue(metadata.lines().first().startsWith("Metadata-Version:"), metadata)
    }

    @Test
    fun bundle_wheelFileDeclaresTagAndRootIsPurelib() {
        val pkg = packageDir(name = "core", version = "0.1.0")
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-apple-darwin")
        writeDestdir(pkg, "core/_ext.cpython-313-darwin.so")

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos")).getOrThrow()
        val wheel = zipEntryText(result.artifactFile!!, "core-0.1.0.dist-info/WHEEL")

        assertTrue(wheel.contains("Wheel-Version:"), wheel)
        assertTrue(wheel.contains("Tag: cp315-cp315t-macosx_11_0_arm64"), wheel)
        assertTrue(wheel.contains("Root-Is-Purelib: false"), wheel)
    }

    @Test
    fun bundle_rootIsPurelibTrueWhenNoNativeExtensionPresent() {
        val pkg = packageDir(name = "core", version = "0.1.0")
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-apple-darwin")

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos")).getOrThrow()
        val wheel = zipEntryText(result.artifactFile!!, "core-0.1.0.dist-info/WHEEL")

        assertTrue(wheel.contains("Root-Is-Purelib: true"), wheel)
    }

    @Test
    fun bundle_recordListsFilesWithSha256HashesAndSizeButNotItself() {
        val pkg = packageDir(name = "core", version = "0.1.0")
        val content = "VERSION = '0.1.0'\n".toByteArray()
        writeDestdir(pkg, "core/__init__.py", content)

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos")).getOrThrow()
        val record = zipEntryText(result.artifactFile!!, "core-0.1.0.dist-info/RECORD")
        val lines = record.trim().lines()

        val initLine = lines.first { it.startsWith("core/__init__.py,") }
        val parts = initLine.split(",")
        assertEquals(3, parts.size, initLine)
        assertTrue(parts[1].startsWith("sha256="), initLine)
        assertEquals(content.size.toString(), parts[2], initLine)

        val recordLine = lines.first { it.startsWith("core-0.1.0.dist-info/RECORD,") }
        assertEquals("core-0.1.0.dist-info/RECORD,,", recordLine)
    }

    @Test
    fun bundle_excludesPycacheAndDotfilesButKeepsNativeExtensions() {
        val pkg = packageDir()
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-apple-darwin")
        writeDestdir(pkg, "core/_ext.cpython-313-darwin.so")
        writeDestdir(pkg, "core/__pycache__/__init__.cpython-313.pyc")
        writeDestdir(pkg, "core/.DS_Store")

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos")).getOrThrow()
        val entries = zipEntryNames(result.artifactFile!!)

        assertTrue(entries.contains("core/_ext.cpython-313-darwin.so"), entries.toString())
        assertFalse(entries.any { it.contains("__pycache__") }, entries.toString())
        assertFalse(entries.any { it.contains(".DS_Store") }, entries.toString())
    }

    @Test
    fun bundle_isDeterministicAcrossRuns() {
        val pkg = packageDir()
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-apple-darwin")
        writeDestdir(pkg, "core/b.py")
        writeDestdir(pkg, "core/a.py")

        val first = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos", overwrite = true)).getOrThrow()
        val firstBytes = first.artifactFile!!.readBytes()
        val second = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos", overwrite = true)).getOrThrow()
        val secondBytes = second.artifactFile!!.readBytes()

        assertTrue(firstBytes.contentEquals(secondBytes), "wheel bytes must be reproducible across runs")
    }

    /** `--overwrite` clears the output without following a link out of it (#96). */
    @Test
    fun bundle_overwriteDoesNotFollowALinkOutOfTheOutput() {
        val pkg = packageDir()
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-apple-darwin")
        val first = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos")).getOrThrow()
        val keep = linkOutside(first.outputDir, File(pkg.parentFile, "outside-${pkg.name}"))

        bundler().bundle(BundleRequest(packageDir = pkg, target = "macos", overwrite = true)).getOrThrow()

        assertEquals("keep", keep.readText())
    }

    /** `<dir>/link` -> an outside directory holding `keep.txt` (#96). */
    private fun linkOutside(dir: File, outside: File): File {
        outside.mkdirs()
        File(outside, "keep.txt").writeText("keep")
        dir.mkdirs()
        java.nio.file.Files.createSymbolicLink(File(dir, "link").toPath(), outside.toPath())
        return File(outside, "keep.txt")
    }

    @Test
    fun bundle_refusesToOverwriteExistingOutputUnlessAsked() {
        val pkg = packageDir()
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-apple-darwin")
        bundler().bundle(BundleRequest(packageDir = pkg, target = "macos")).getOrThrow()

        val second = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos"))

        assertTrue(second.isFailure)
        assertTrue(second.exceptionOrNull()?.message.orEmpty().contains("--overwrite"))
    }

    @Test
    fun bundle_acceptsAllBuildLevelsAndRejectsUnknownLevel() {
        listOf("instant", "bytecode", "mixed", "native").forEach { level ->
            val pkg = packageDir(name = "core-$level")
            installVenvPython(pkg)
            writeDestdir(pkg, "core/__init__.py", target = "aarch64-apple-darwin", level = level)

            val result =
                bundler()
                    .bundle(BundleRequest(packageDir = pkg, target = "macos", buildLevel = level))
                    .also { assertTrue(it.isSuccess, "level=$level: ${it.exceptionOrNull()?.stackTraceToString()}") }
                    .getOrThrow()

            assertEquals(
                File(pkg, "build/packpack/single/debug/$level").canonicalFile,
                result.outputDir.canonicalFile,
            )
            assertTrue(result.artifactFile!!.isFile)
        }

        val pkg = packageDir(name = "core-unknown")
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-apple-darwin")
        val rejected = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos", buildLevel = "unknown"))
        assertTrue(rejected.isFailure)
        assertTrue(rejected.exceptionOrNull()?.message.orEmpty().contains("unknown"))
    }

    @Test
    fun bundle_rejectsUnknownTarget() {
        val pkg = packageDir()
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-apple-darwin")

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "definitely-not-a-target"))

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("definitely-not-a-target"))
    }

    /**
     * Platform tag per target family. Standards-based where a standard exists (PEP 425/600/656 for
     * Windows/macOS/manylinux/musllinux); PEP 730/738 for iOS/Android (accepted PEPs, not our
     * invention); for wasm, PEP 783's `pyemscripten_2026_0_wasm32`, the platform tag python-multiplatform's
     * 3.15t runtime reports from its own sysconfig (its build-cpython.sh, built on that unwinding ABI); `cp315t`
     * keeps the wheel apart from Pyodide's GIL wheels (#82; team lead 2026-11-27). See `SingleWheelBundler`
     * KDoc for the citations and the floor-version assumptions spelled out per family.
     */
    @Test
    fun bundle_platformTagPerFamily() {
        assertEquals("pyemscripten_2026_0_wasm32", Platforms.wasmPlatformTag("wasm32"))
        assertEquals("5.0.3", Platforms.EMSDK_VERSION)
        val cases =
            mapOf(
                "x86_64-pc-windows-msvc" to "win_amd64",
                "aarch64-pc-windows-msvc" to "win_arm64",
                "i686-pc-windows-msvc" to "win32",
                "x86_64-apple-darwin" to "macosx_10_9_x86_64",
                "aarch64-apple-darwin" to "macosx_11_0_arm64",
                "x86_64-unknown-linux-gnu" to "linux_x86_64",
                "aarch64-unknown-linux-gnu" to "linux_aarch64",
                "riscv64-unknown-linux" to "linux_riscv64",
                "x86_64-unknown-linux-musl" to "musllinux_1_2_x86_64",
                "aarch64-unknown-linux-musl" to "musllinux_1_2_aarch64",
                "x86_64-manylinux2014" to "manylinux_2_17_x86_64",
                "x86_64-manylinux_2_28" to "manylinux_2_28_x86_64",
                "aarch64-manylinux_2_17" to "manylinux_2_17_aarch64",
                "aarch64-linux-android" to "android_24_arm64_v8a",
                "x86_64-linux-android" to "android_24_x86_64",
                "arm64-apple-ios" to "ios_13_0_arm64_iphoneos",
                "arm64-apple-ios-simulator" to "ios_14_0_arm64_iphonesimulator",
                "x86_64-apple-ios-simulator" to "ios_13_0_x86_64_iphonesimulator",
                "wasm32-emscripten" to "pyemscripten_2026_0_wasm32",
            )

        cases.forEach { (target, expectedTag) ->
            val pkg = packageDir(name = "tagcheck-${target.hashCode()}")
            
            // Normalize target just like the bundler does internally
            val normalizedTarget = org.thisisthepy.python.multiplatform.packpack.utils.Platforms.normalizeTarget(target) ?: "aarch64-apple-darwin"
            writeDestdir(pkg, "core/__init__.py", target = normalizedTarget)

            val result =
                bundler()
                    .bundle(BundleRequest(packageDir = pkg, target = target))
                    .also { assertTrue(it.isSuccess, "target=$target: ${it.exceptionOrNull()?.stackTraceToString()}") }
                    .getOrThrow()

            val artifactFile = result.artifactFile!!
            assertTrue(
                artifactFile.name.endsWith("-$expectedTag.whl"),
                "target=$target expected tag '$expectedTag' in filename '${artifactFile.name}'",
            )
        }
    }

    /**
     * `BundleRequest.minSdk` is `toolchain`'s per-variant Android min SDK/API level
     * (`f60bc3b` in `toolchain`), which had nowhere to go before this field existed. The Android PEP
     * 738 wheel tag (`android_<api-level>_<abi>`) is where it now lands: previously the api-level
     * segment was hardcoded to `21` because `Platforms.kt`'s `TARGET_ALIASES` collapses
     * `android_21_*`/`android_24_*` onto one canonical target, so no finer distinction survived the
     * target string. This is the actual, behavior-changing consumer of the field.
     */
    @Test
    fun bundle_androidPlatformTagUsesDeclaredMinSdkWhenProvided() {
        val pkg = packageDir(name = "minsdk-declared")
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-linux-android")

        val result =
            bundler()
                .bundle(BundleRequest(packageDir = pkg, target = "aarch64-linux-android", minSdk = 24))
                .also { assertTrue(it.isSuccess, it.exceptionOrNull()?.stackTraceToString()) }
                .getOrThrow()

        assertTrue(
            result.artifactFile!!.name.endsWith("-android_24_arm64_v8a.whl"),
            "expected declared minSdk 24 in tag, got '${result.artifactFile!!.name}'",
        )
    }

    /**
     * Undeclared minSdk: the API level every Android extension is linked for (`ANDROID_API_LEVEL`, the
     * NDK's `<triple>24-clang`, Cargo.kt), not PEP 738's lower tag floor, so the wheel never claims a
     * device its binary cannot load on (#118).
     */
    @Test
    fun bundle_androidPlatformTagFallsBackToTheLinkedApiLevelWhenMinSdkIsNotDeclared() {
        val pkg = packageDir(name = "minsdk-undeclared")
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-linux-android")

        val result =
            bundler()
                .bundle(BundleRequest(packageDir = pkg, target = "aarch64-linux-android"))
                .getOrThrow()

        assertTrue(
            result.artifactFile!!.name.endsWith("-android_24_arm64_v8a.whl"),
            "expected the linked API level 24 in tag, got '${result.artifactFile!!.name}'",
        )
    }

    /** A declared minSdk between PEP 738's floor and the linked level is still taken as declared. */
    @Test
    fun bundle_androidPlatformTagKeepsADeclaredMinSdkBelowTheLinkedLevel() {
        val pkg = packageDir(name = "minsdk-21")
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-linux-android")

        val result =
            bundler()
                .bundle(BundleRequest(packageDir = pkg, target = "aarch64-linux-android", minSdk = 21))
                .getOrThrow()

        assertTrue(result.artifactFile!!.name.endsWith("-android_21_arm64_v8a.whl"), result.artifactFile!!.name)
    }

    @Test
    fun bundle_rejectsMinSdkBelowThePep738Floor() {
        val pkg = packageDir()
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-linux-android")

        val result =
            bundler().bundle(BundleRequest(packageDir = pkg, target = "aarch64-linux-android", minSdk = 16))

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("21"), result.exceptionOrNull()?.message)
    }

    @Test
    fun bundle_rejectsMinSdkDeclaredForANonAndroidTarget() {
        val pkg = packageDir()
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-apple-darwin")

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos", minSdk = 24))

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("macos"), result.exceptionOrNull()?.message)
    }

    @Test
    fun bundle_tagsFollowTheTargetInterpreterVersionAndBuild() {
        val expected =
            mapOf(
                null to "cp315-cp315t",
                "3.15t" to "cp315-cp315t",
                "3.15.0" to "cp315-cp315",
                "3.14.7" to "cp314-cp314",
            )
        for ((version, tags) in expected) {
            val pkg = packageDir(name = "core", version = "0.1.0")
            writeDestdir(pkg, "core/__init__.py")
            val result =
                bundler()
                    .bundle(BundleRequest(packageDir = pkg, target = "macos", pythonVersion = version, overwrite = true))
                    .getOrThrow()
            assertEquals("core-0.1.0-$tags-macosx_11_0_arm64.whl", result.artifactFile!!.name, "pythonVersion=$version")
            assertTrue(zipEntryText(result.artifactFile!!, "core-0.1.0.dist-info/WHEEL").contains("Tag: $tags-macosx_11_0_arm64"))
        }
    }

    @Test
    fun bundle_refusesAnUnparsablePythonVersion() {
        val pkg = packageDir()
        writeDestdir(pkg, "core/__init__.py")
        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos", pythonVersion = "latest"))
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("latest"))
    }

    @Test
    fun bundle_rendersFullPep621MetadataAndCopiesLicenseFiles() {
        val pkg = packageDir(name = "core", version = "0.1.0")
        File(pkg, "README.md").writeText("# Core\n\nFull description.\n")
        File(pkg, "LICENSE").writeText("Apache License 2.0\n")
        File(pkg, "pyproject.toml").writeText(
            """
            [project]
            name = "core"
            version = "0.1.0"
            description = "Core runtime package"
            readme = { file = "README.md", content-type = "text/markdown" }
            license = "Apache-2.0"
            license-files = ["LICENSE"]
            requires-python = ">=3.13"
            dependencies = ["numpy>=2.0"]
            authors = [{ name = "thisisthepy" }]
            keywords = ["ml", "python"]
            classifiers = ["License :: OSI Approved :: Apache Software License"]

            [project.urls]
            Homepage = "https://example.com"

            [project.optional-dependencies]
            cpu = []
            npu = ["openvino; sys_platform == 'linux'"]
            """.trimIndent(),
        )
        writeDestdir(pkg, "core/__init__.py", target = "aarch64-apple-darwin")

        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos")).getOrThrow()
        val wheelFile = result.artifactFile!!
        val metadata = zipEntryText(wheelFile, "core-0.1.0.dist-info/METADATA")
        val entries = zipEntryNames(wheelFile)
        val record = zipEntryText(wheelFile, "core-0.1.0.dist-info/RECORD")

        assertTrue(metadata.contains("Metadata-Version: 2.4"), metadata)
        assertTrue(metadata.contains("Summary: Core runtime package"), metadata)
        assertTrue(metadata.contains("Keywords: ml,python"), metadata)
        assertTrue(metadata.contains("Author: thisisthepy"), metadata)
        assertTrue(metadata.contains("License-Expression: Apache-2.0"), metadata)
        assertTrue(metadata.contains("License-File: LICENSE"), metadata)
        assertTrue(metadata.contains("Classifier: License :: OSI Approved :: Apache Software License"), metadata)
        assertTrue(metadata.contains("Requires-Python: >=3.13"), metadata)
        assertTrue(metadata.contains("Project-URL: Homepage, https://example.com"), metadata)
        assertTrue(metadata.contains("Requires-Dist: numpy>=2.0"), metadata)
        assertTrue(metadata.contains("Provides-Extra: cpu"), metadata)
        assertTrue(metadata.contains("Provides-Extra: npu"), metadata)
        assertTrue(metadata.contains("Requires-Dist: openvino; (sys_platform == 'linux') and extra == 'npu'"), metadata)
        assertTrue(metadata.contains("Description-Content-Type: text/markdown"), metadata)
        assertTrue(metadata.contains("\n\n# Core\n\nFull description.\n"), metadata)

        assertTrue(entries.contains("core-0.1.0.dist-info/licenses/LICENSE"), entries.toString())
        assertEquals("Apache License 2.0\n", zipEntryText(wheelFile, "core-0.1.0.dist-info/licenses/LICENSE"))
        assertTrue(record.lines().any { it.startsWith("core-0.1.0.dist-info/licenses/LICENSE,sha256=") }, record)
    }

    @Test
    fun bundle_derivesAbi3AndAbi3tWheelTagsFromPayloadExtensions() {
        val abi3Pkg = packageDir(name = "torch", version = "2.5.0")
        File(abi3Pkg, "pyproject.toml").writeText(
            """
            [project]
            name = "torch"
            version = "2.5.0"
            requires-python = ">=3.13"
            """.trimIndent(),
        )
        writeDestdir(abi3Pkg, "torch/__init__.py", target = "aarch64-apple-darwin")
        writeDestdir(abi3Pkg, "torch/_C.abi3.so", target = "aarch64-apple-darwin")

        val abi3Result = bundler().bundle(BundleRequest(packageDir = abi3Pkg, target = "macos")).getOrThrow()
        assertEquals("torch-2.5.0-cp313-abi3-macosx_11_0_arm64.whl", abi3Result.artifactFile!!.name)
        assertTrue(
            zipEntryText(abi3Result.artifactFile!!, "torch-2.5.0.dist-info/WHEEL")
                .contains("Tag: cp313-abi3-macosx_11_0_arm64"),
        )

        val abi3tPkg = packageDir(name = "core", version = "0.1.0")
        writeDestdir(abi3tPkg, "core/__init__.py", target = "aarch64-apple-darwin")
        writeDestdir(abi3tPkg, "core/_fast.abi3t.so", target = "aarch64-apple-darwin")

        val abi3tResult = bundler().bundle(BundleRequest(packageDir = abi3tPkg, target = "macos")).getOrThrow()
        assertEquals("core-0.1.0-cp315-abi3.abi3t-macosx_11_0_arm64.whl", abi3tResult.artifactFile!!.name)
        assertTrue(
            zipEntryText(abi3tResult.artifactFile!!, "core-0.1.0.dist-info/WHEEL")
                .contains("Tag: cp315-abi3.abi3t-macosx_11_0_arm64"),
        )
    }

    // --- bytecode level (#192): the wheel carries the .pyc, not only the source ----------------------

    private fun bytecodeWheel(type: String, run: Int = 0): File {
        val pkg = packageDir(name = "core-bc-$type-$run")
        installVenvPython(pkg)
        writeDestdir(pkg, "core/__init__.py", "".toByteArray(), target = "aarch64-apple-darwin", type = type, level = "bytecode")
        writeDestdir(pkg, "core/api.py", "def ping():\n    return 'pong'\n".toByteArray(), target = "aarch64-apple-darwin", type = type, level = "bytecode")
        // What meson's install leaves beside the sources: it must not reach the wheel.
        writeDestdir(pkg, "core/__pycache__/api.cpython-315.pyc", target = "aarch64-apple-darwin", type = type, level = "bytecode")
        return bundler()
            .bundle(BundleRequest(packageDir = pkg, target = "macos", buildType = type, buildLevel = "bytecode"))
            .getOrThrow()
            .artifactFile!!
    }

    @Test
    fun bundle_bytecodeLevelReleaseShipsOnlyThePyc() {
        val wheel = bytecodeWheel("release")
        val names = wheelEntries(wheel)
        assertTrue("core/api.pyc" in names, names.toString())
        assertTrue("core/__init__.pyc" in names, names.toString())
        assertFalse("core/api.py" in names, names.toString())
        assertFalse(names.any { "__pycache__" in it }, names.toString())
        val record = names.single { it.endsWith(".dist-info/RECORD") }
        assertTrue(String(wheelEntryBytes(wheel, record)).contains("core/api.pyc,sha256="))
        // PEP 552: flags word 3 = hash-based and checked. A timestamp pyc (flags 0) would embed when the
        // staged copy was written, so two builds of the same source would differ.
        val pyc = wheelEntryBytes(wheel, "core/api.pyc")
        val flags = (pyc[4].toInt() and 0xff) or ((pyc[5].toInt() and 0xff) shl 8)
        assertEquals(3, flags, "core/api.pyc is not a checked-hash pyc")
    }

    @Test
    fun bundle_bytecodeLevelDebugKeepsTheSourceBesideThePyc() {
        val names = wheelEntries(bytecodeWheel("debug"))
        assertTrue("core/api.pyc" in names, names.toString())
        assertTrue("core/api.py" in names, names.toString())
    }

    @Test
    fun bundle_bytecodeLevelIsDeterministicAcrossRuns() {
        // Same name in both runs (the wheel name and dist-info carry it), separate directories.
        val first = bytecodeWheel("release", run = 1).readBytes()
        val second = File(tempDir, "again").let { dir ->
            dir.mkdirs()
            val old = tempDir
            tempDir = dir
            try { bytecodeWheel("release", run = 1).readBytes() } finally { tempDir = old }
        }
        assertTrue(first.contentEquals(second), "two bytecode builds of the same input differ")
    }

    @Test
    fun bundle_bytecodeLevelFailsClearlyWithoutAVenvInterpreter() {
        val pkg = packageDir(name = "core-novenv")
        writeDestdir(pkg, "core/api.py", target = "aarch64-apple-darwin", level = "bytecode")
        val result = bundler().bundle(BundleRequest(packageDir = pkg, target = "macos", buildLevel = "bytecode"))
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains(".venv"), result.exceptionOrNull()?.message)
    }

}
