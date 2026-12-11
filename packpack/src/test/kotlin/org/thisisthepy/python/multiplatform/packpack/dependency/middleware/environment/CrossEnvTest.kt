package org.thisisthepy.python.multiplatform.packpack.dependency.middleware.environment

import kotlinx.coroutines.runBlocking
import org.thisisthepy.python.multiplatform.packpack.bundle.BundleRequest
import org.thisisthepy.python.multiplatform.packpack.bundle.BundleType
import org.thisisthepy.python.multiplatform.packpack.bundle.BundlerInterface
import org.thisisthepy.python.multiplatform.packpack.compile.backend.external.Meson
import org.thisisthepy.python.multiplatform.packpack.dependency.backend.BackendInterface
import org.thisisthepy.python.multiplatform.packpack.dependency.backend.CrossSdistBuilder
import org.thisisthepy.python.multiplatform.packpack.dependency.backend.MissingWheel
import org.thisisthepy.python.multiplatform.packpack.dependency.backend.NoWheelForTargetException
import org.thisisthepy.python.multiplatform.packpack.dependency.backend.SdistAvailability
import org.thisisthepy.python.multiplatform.packpack.utils.toml.TomlEditor
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CrossEnvTest {
    @Test
    fun addTargetsSyncsWorkspaceMemberPackages() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["src/core", "packages/utils"]
            """.trimIndent(),
        ) { workspaceRoot ->
            File(workspaceRoot, "src/core").mkdirs()
            File(workspaceRoot, "src/core/pyproject.toml").writeText("[project]\nname = \"core\"\n")
            File(workspaceRoot, "packages/utils").mkdirs()
            File(workspaceRoot, "packages/utils/pyproject.toml").writeText(
                """
                [project]
                name = "utils"

                [tool.ppp.dependencies]
                platforms = ["aarch64-apple-darwin"]
                """.trimIndent(),
            )

            val crossEnv = CrossEnv()
            crossEnv.initialize(FakeBackend())

            crossEnv.addTargets(null, listOf("windows")).getOrThrow()

            assertEquals(
                listOf("x86_64-pc-windows-msvc"),
                readTargets(File(workspaceRoot, "src/core/pyproject.toml")),
            )
            assertFalse(File(workspaceRoot, "src/windows/__init__.py").exists())
            assertTrue(File(workspaceRoot, "src/core/src/windows/core/__init__.py").exists())
            assertEquals(
                listOf("x86_64-pc-windows-msvc", "aarch64-apple-darwin"),
                readTargets(File(workspaceRoot, "packages/utils/pyproject.toml")),
            )
            assertTrue(File(workspaceRoot, "packages/utils/src/windows/utils/__init__.py").exists())
        }
    }

    @Test
    fun addPackageCreatesSourceFoldersForInheritedWorkspaceTargets() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.ppp.dependencies]
            platforms = ["x86_64-pc-windows-msvc"]
            """.trimIndent(),
        ) { workspaceRoot ->
            val crossEnv = CrossEnv()
            crossEnv.initialize(FakeBackend())

            crossEnv.addPackage("src/core", null, null).getOrThrow()

            assertEquals(
                listOf("x86_64-pc-windows-msvc"),
                readTargets(File(workspaceRoot, "src/core/pyproject.toml")),
            )
            assertTrue(File(workspaceRoot, "src/core/src/windows/core/__init__.py").exists())
        }
    }

    @Test
    fun removeTargetsSyncsWorkspaceMemberPackages() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.ppp.dependencies]
            platforms = ["x86_64-pc-windows-msvc", "aarch64-apple-darwin"]

            [tool.uv.workspace]
            members = ["src/core"]
            """.trimIndent(),
        ) { workspaceRoot ->
            File(workspaceRoot, "src/core").mkdirs()
            File(workspaceRoot, "src/core/pyproject.toml").writeText(
                """
                [project]
                name = "core"

                [tool.ppp.dependencies]
                platforms = ["x86_64-pc-windows-msvc", "aarch64-apple-darwin"]
                """.trimIndent(),
            )

            val crossEnv = CrossEnv()
            crossEnv.initialize(FakeBackend())

            crossEnv.removeTargets(null, listOf("windows")).getOrThrow()

            assertEquals(
                listOf("aarch64-apple-darwin"),
                readTargets(File(workspaceRoot, "src/core/pyproject.toml")),
            )
        }
    }

    @Test
    fun removeDependenciesMatchesUvNormalizedMarkerText() {
        // `MarkerPolicy.markerForTarget("windows")` writes `platform_system == 'Windows' and
        // platform_machine == 'AMD64'` via `uv add --marker <text>`. Real uv does not persist
        // that text verbatim: it rewrites the `platform_system` clause into an equivalent
        // `sys_platform` clause and reorders the clauses alphabetically, so pyproject.toml ends
        // up holding `platform_machine == 'AMD64' and sys_platform == 'win32'` -- exactly what
        // this fixture pre-seeds below. `removeDependencies` must still find this entry when
        // asked to remove the same target it was added for (see docs/SPEC.md's "remove --target"
        // limitation and docs/issues/KNOWN_ISSUES.md).
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["src/core"]
            """.trimIndent(),
        ) { workspaceRoot ->
            File(workspaceRoot, "src/core").mkdirs()
            File(workspaceRoot, "src/core/pyproject.toml").writeText(
                """
                [project]
                name = "core"
                dependencies = [
                    "requests>=2.34.2 ; platform_machine == 'AMD64' and sys_platform == 'win32'",
                ]
                """.trimIndent(),
            )

            val crossEnv = CrossEnv()
            crossEnv.initialize(FakeBackend())

            crossEnv.removeDependencies("core", listOf("requests"), listOf("windows"), null).getOrThrow()

            val remaining =
                TomlEditor(File(workspaceRoot, "src/core/pyproject.toml").readText())
                    .getArray("project", "dependencies")
            assertTrue(remaining.isEmpty())
        }
    }

    @Test
    fun removeDependenciesDoesNotMatchAWrongTargetsNormalizedMarker() {
        // Companion to the test above: a marker that normalizes to a *different* target (macOS)
        // must still be left alone when removing for "windows", so the fix can't just accept any
        // sys_platform-shaped marker -- it has to compare the actual (family, machine) pair.
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["src/core"]
            """.trimIndent(),
        ) { workspaceRoot ->
            File(workspaceRoot, "src/core").mkdirs()
            File(workspaceRoot, "src/core/pyproject.toml").writeText(
                """
                [project]
                name = "core"
                dependencies = [
                    "requests>=2.34.2 ; platform_machine == 'arm64' and sys_platform == 'darwin'",
                ]
                """.trimIndent(),
            )

            val crossEnv = CrossEnv()
            crossEnv.initialize(FakeBackend())

            val result = crossEnv.removeDependencies("core", listOf("requests"), listOf("windows"), null)
            assertTrue(result.isFailure)

            val remaining =
                TomlEditor(File(workspaceRoot, "src/core/pyproject.toml").readText())
                    .getArray("project", "dependencies")
            assertEquals(1, remaining.size)
        }
    }

    @Test
    fun syncDependenciesInstallsPerTargetCrossenvDirectories() {
        // docs/SPEC.md's "Not yet implemented (target)" list names two related gaps: no dedicated
        // venv/install-directory per CrossEnv target, and no step during `sync` that preserves
        // per-target install results. This is the `sync`-side half: for each resolved target,
        // `syncDependencies` should also install that target's dependencies into a dedicated
        // directory under `<package>/build/crossenv/<target>`, not just verify resolvability via
        // `uv tree` as it did before.
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["src/core"]
            """.trimIndent(),
        ) { workspaceRoot ->
            File(workspaceRoot, "src/core").mkdirs()
            File(workspaceRoot, "src/core/pyproject.toml").writeText("[project]\nname = \"core\"\n")

            val backend = FakeBackend()
            val crossEnv = CrossEnv()
            crossEnv.initialize(backend)

            crossEnv.syncDependencies("core", listOf("windows"), null).getOrThrow()

            assertEquals(1, backend.targetInstallCalls.size)
            val call = backend.targetInstallCalls.single()
            assertEquals(
                File(workspaceRoot, "src/core/build/crossenv/x86_64-pc-windows-msvc").absolutePath,
                File(call.targetDir).absolutePath,
            )
            assertEquals("x86_64-pc-windows-msvc", call.pythonPlatform)
            assertEquals(File(workspaceRoot, "src/core").absolutePath, call.workingDir?.absolutePath)
        }
    }

    /**
     * docs/SPEC.md *Cross build environment*: uv reports an sdist-only dependency, `sync` builds it in the
     * cross environment and repeats the install with `--find-links` to the built wheels. A package that fails
     * again after its wheel was built ends the sync naming it; a package with no sdist fails as before.
     */
    @Test
    fun syncBuildsAnSdistOnlyDependencyInTheCrossEnvironmentAndRetries() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["src/core"]
            """.trimIndent(),
        ) { workspaceRoot ->
            File(workspaceRoot, "src/core").mkdirs()
            File(workspaceRoot, "src/core/pyproject.toml").writeText("[project]\nname = \"core\"\n")
            val target = "aarch64-linux-android"
            fun onlySdist(spec: String) = Result.failure<String>(
                NoWheelForTargetException(MissingWheel(spec, target, SdistAvailability.ONLY_SDIST), IllegalStateException("uv")),
            )
            val builds = mutableListOf<Pair<String, String>>()
            val builder = object : CrossSdistBuilder() {
                override fun buildFromPyPI(packageDir: File, canonicalTarget: String, packageSpec: String, recipeDirs: List<File>): Result<File> {
                    builds += canonicalTarget to packageSpec
                    return Result.success(File(wheelsDir(packageDir, canonicalTarget), "x.whl"))
                }
            }

            val backend = FakeBackend()
            backend.targetInstallResults += onlySdist("pkg-a==1.0")
            backend.targetInstallResults += onlySdist("pkg-b==2.0")
            val crossEnv = CrossEnv(builder)
            crossEnv.initialize(backend)
            crossEnv.syncDependencies("core", listOf(target), null).getOrThrow()

            assertEquals(listOf(target to "pkg-a==1.0", target to "pkg-b==2.0"), builds)
            assertEquals(3, backend.targetInstallCalls.size)
            assertEquals(null, backend.targetInstallCalls[0].extraArgs["find-links"])
            val wheels = File(workspaceRoot, "src/core/build/packpack/cross/$target/wheels").absolutePath
            assertEquals(wheels, backend.targetInstallCalls[1].extraArgs["find-links"]?.let { File(it).absolutePath })
            assertEquals(wheels, backend.targetInstallCalls[2].extraArgs["find-links"]?.let { File(it).absolutePath })

            val again = FakeBackend()
            again.targetInstallResults += onlySdist("pkg-a==1.0")
            again.targetInstallResults += onlySdist("pkg-a==1.0")
            val stuck = CrossEnv(builder).apply { initialize(again) }.syncDependencies("core", listOf(target), null)
            assertTrue("still finds no wheel" in stuck.exceptionOrNull()?.message.orEmpty(), stuck.exceptionOrNull()?.message)

            val noSdist = FakeBackend()
            noSdist.targetInstallResults += Result.failure(
                NoWheelForTargetException(MissingWheel("pkg-c==1.0", target, SdistAvailability.NO_SDIST), IllegalStateException("uv")),
            )
            builds.clear()
            val refused = CrossEnv(builder).apply { initialize(noSdist) }.syncDependencies("core", listOf(target), null)
            assertTrue(refused.exceptionOrNull() is NoWheelForTargetException)
            assertTrue(builds.isEmpty(), "no sdist: nothing to build")
        }
    }

    @Test
    fun syncDependenciesRefusesUvOlderThan0136ForX8664Windows() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["src/core"]
            """.trimIndent(),
        ) { workspaceRoot ->
            File(workspaceRoot, "src/core").mkdirs()
            File(workspaceRoot, "src/core/pyproject.toml").writeText("[project]\nname = \"core\"\n")

            val backend = FakeBackend(uvVersion = "uv 0.13.5")
            val crossEnv = CrossEnv()
            crossEnv.initialize(backend)

            val result = crossEnv.syncDependencies("core", listOf("windows"), null)
            assertTrue(result.isFailure, "Expected syncDependencies to fail on uv 0.13.5 for windows")
            val message = result.exceptionOrNull()?.message.orEmpty()
            assertTrue("0.13.6" in message && "AMD64" in message, message)
            assertTrue(backend.targetInstallCalls.isEmpty(), "Should fail before invoking target install")
        }
    }

    @Test
    fun syncDependenciesSendsTargetInstallOptionsOnlyToTheUvCommandsThatHaveThem() {
        // #50: `ppp core sync --target … --python-version 3.13 --only-binary :all:` forwarded both
        // to `uv sync` too, which has neither flag. --python-version selects the runtime's wheels
        // (uv tree, uv pip install); --only-binary exists on uv pip install only.
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["src/core"]
            """.trimIndent(),
        ) { workspaceRoot ->
            File(workspaceRoot, "src/core").mkdirs()
            File(workspaceRoot, "src/core/pyproject.toml").writeText("[project]\nname = \"core\"\n")
            val backend = FakeBackend()
            val crossEnv = CrossEnv()
            crossEnv.initialize(backend)

            val options = mapOf("python-version" to "3.13", "only-binary" to ":all:", "index-url" to "https://example.com/simple")
            crossEnv.syncDependencies("core", listOf("aarch64-linux-android"), options).getOrThrow()

            assertEquals(mapOf("index-url" to "https://example.com/simple", "package" to "core"), backend.syncArgs.single())
            val tree = backend.treeArgs.single()
            assertEquals("3.13", tree["python-version"])
            assertEquals(null, tree["only-binary"])
            val install = backend.targetInstallCalls.single().extraArgs
            assertEquals("3.13", install["python-version"])
            assertEquals(":all:", install["only-binary"])
            assertEquals("https://example.com/simple", install["index-url"])
        }
    }

    @Test
    fun printResolvedPackageSpecContents() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["src/core", "packages/utils"]
            """.trimIndent(),
        ) {
            val crossEnv = CrossEnv()
            crossEnv.initialize(FakeBackend())

            val resolver =
                CrossEnv::class.java
                    .getDeclaredMethod("resolvePackageSpec", String::class.java, File::class.java, Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }

            listOf("core", "src/core", "packages/utils").forEach { packageInput ->
                val packageSpec = resolver.invoke(crossEnv, packageInput, null, true)
                println("packageInput=$packageInput")
                println(packageSpec)
            }
        }
    }

    @Test
    fun addTargetsUsesPackageNameInsteadOfPackagePath() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["src/core"]
            """.trimIndent(),
        ) { workspaceRoot ->
            File(workspaceRoot, "src/core").mkdirs()
            File(workspaceRoot, "src/core/pyproject.toml").writeText("[project]\nname = \"core\"\n")

            val crossEnv = CrossEnv()
            crossEnv.initialize(FakeBackend())

            crossEnv.addTargets("core", listOf("windows")).getOrThrow()

            assertEquals(
                listOf("x86_64-pc-windows-msvc"),
                readTargets(File(workspaceRoot, "src/core/pyproject.toml")),
            )
            assertTrue(File(workspaceRoot, "src/core/src/windows/core/__init__.py").exists())
            assertFalse(File(workspaceRoot, "src/windows/__init__.py").exists())
        }
    }

    @Test
    fun syncDependenciesResolvesSingleProjectWithoutUvWorkspace() {
        withWorkspace(
            """
            [project]
            name = "torchnative"
            version = "0.1.0"
            """.trimIndent(),
        ) { workspaceRoot ->
            val backend = FakeBackend()
            val crossEnv = CrossEnv()
            crossEnv.initialize(backend)

            crossEnv.syncDependencies("torchnative", listOf("macos"), null).getOrThrow()

            assertEquals(mapOf("package" to "torchnative"), backend.syncArgs.single())
            assertEquals("torchnative", backend.treeArgs.single()["package"])
            assertEquals(1, backend.targetInstallCalls.size)
            val call = backend.targetInstallCalls.single()
            assertEquals(
                File(workspaceRoot, "build/crossenv/aarch64-apple-darwin").canonicalPath,
                File(call.targetDir).canonicalPath,
            )
            assertEquals("aarch64-apple-darwin", call.pythonPlatform)
            assertEquals(workspaceRoot.canonicalPath, call.workingDir?.canonicalPath)
        }
    }

    @Test
    fun removeTargetsUsesPackageNameInsteadOfPackagePath() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["src/core"]
            """.trimIndent(),
        ) { workspaceRoot ->
            File(workspaceRoot, "src/core").mkdirs()
            File(workspaceRoot, "src/core/pyproject.toml").writeText(
                """
                [project]
                name = "core"

                [tool.ppp.dependencies]
                platforms = ["x86_64-pc-windows-msvc", "aarch64-apple-darwin"]
                """.trimIndent(),
            )

            val crossEnv = CrossEnv()
            crossEnv.initialize(FakeBackend())

            crossEnv.removeTargets("core", listOf("windows")).getOrThrow()

            assertEquals(
                listOf("aarch64-apple-darwin"),
                readTargets(File(workspaceRoot, "src/core/pyproject.toml")),
            )
        }
    }

    // docs/SPEC.md *Per-package target dependency management*: `<package> add` runs `uv add --package
    // <name> --marker <marker>` once per target, with each target's marker, at the workspace root.
    @Test
    fun addDependenciesRunsUvAddOncePerTargetWithThatTargetsMarker() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["src/core"]
            """.trimIndent(),
        ) { workspaceRoot ->
            File(workspaceRoot, "src/core").mkdirs()
            File(workspaceRoot, "src/core/pyproject.toml").writeText(
                "[project]\nname = \"core\"\n\n[tool.ppp.dependencies]\nplatforms = [\"x86_64-pc-windows-msvc\", \"aarch64-linux-android\"]\n",
            )
            val backend = FakeBackend()
            val crossEnv = CrossEnv()
            crossEnv.initialize(backend)

            // No --target: the package's platforms.
            crossEnv.addDependencies("core", listOf("numpy"), null, mapOf("index-url" to "https://example.com/simple")).getOrThrow()

            assertEquals(
                listOf("x86_64-pc-windows-msvc", "aarch64-linux-android").map { target ->
                    FakeBackend.AddCall(
                        "core",
                        listOf("numpy"),
                        mapOf("index-url" to "https://example.com/simple", "marker" to org.thisisthepy.python.multiplatform.packpack.dependency.middleware.MarkerPolicy.markerForTarget(target)),
                        File(workspaceRoot.absolutePath),
                    )
                }.map { it.copy(workingDir = it.workingDir?.canonicalFile) },
                backend.addCalls.map { it.copy(workingDir = it.workingDir?.canonicalFile) },
            )

            // An explicit --target replaces the defaults.
            backend.addCalls.clear()
            crossEnv.addDependencies("core", listOf("six"), listOf("linux"), null).getOrThrow()
            assertEquals(
                listOf(org.thisisthepy.python.multiplatform.packpack.dependency.middleware.MarkerPolicy.markerForTarget("x86_64-unknown-linux-gnu")),
                backend.addCalls.map { it.extraArgs["marker"] },
            )
        }
    }

    @Test
    fun addDependenciesWithoutTargetsOrPlatformsOrWithAMarkerIsRefusedBeforeUv() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["src/core"]
            """.trimIndent(),
        ) { workspaceRoot ->
            File(workspaceRoot, "src/core").mkdirs()
            File(workspaceRoot, "src/core/pyproject.toml").writeText("[project]\nname = \"core\"\n")
            val backend = FakeBackend()
            val crossEnv = CrossEnv()
            crossEnv.initialize(backend)

            val noTargets = crossEnv.addDependencies("core", listOf("numpy"), null, null).exceptionOrNull()?.message.orEmpty()
            assertTrue("No targets provided" in noTargets, noTargets)
            val marker = crossEnv.addDependencies("core", listOf("numpy; sys_platform == 'linux'"), listOf("linux"), null)
                .exceptionOrNull()?.message.orEmpty()
            assertTrue("--target" in marker, marker)
            assertTrue(backend.addCalls.isEmpty())
        }
    }

    // docs/SPEC.md *Adding/removing packages*: `package remove` deletes the directory and its workspace member.
    @Test
    fun removePackageDeletesItsDirectoryAndWorkspaceMember() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["packages/core", "packages/utils"]
            """.trimIndent(),
        ) { workspaceRoot ->
            File(workspaceRoot, "packages/core/src/main").mkdirs()
            File(workspaceRoot, "packages/core/pyproject.toml").writeText("[project]\nname = \"core\"\n")
            File(workspaceRoot, "packages/utils").mkdirs()
            val crossEnv = CrossEnv()
            crossEnv.initialize(FakeBackend())

            crossEnv.removePackage("packages/core", null).getOrThrow()

            assertFalse(File(workspaceRoot, "packages/core").exists())
            assertTrue(File(workspaceRoot, "packages/utils").exists())
            assertEquals(
                listOf("packages/utils"),
                TomlEditor(File(workspaceRoot, "pyproject.toml").readText()).getArray("tool.uv.workspace", "members"),
            )

            val missing = crossEnv.removePackage("packages/core", null).exceptionOrNull()?.message.orEmpty()
            assertTrue("not found" in missing, missing)
        }
    }

    // docs/SPEC.md *Per-package target dependency management*, `tree`: one `uv tree --package <name>
    // --python-platform <target>` per target, outputs in order; the host when no target is given.
    @Test
    fun showDependencyTreeRunsUvTreePerTargetAndDefaultsToTheHost() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["src/core"]
            """.trimIndent(),
        ) { workspaceRoot ->
            File(workspaceRoot, "src/core").mkdirs()
            File(workspaceRoot, "src/core/pyproject.toml").writeText("[project]\nname = \"core\"\n")
            val backend = FakeBackend()
            val crossEnv = CrossEnv()
            crossEnv.initialize(backend)

            val output = crossEnv.showDependencyTree("core", listOf("linux", "aarch64-linux-android"), null).getOrThrow()
            assertEquals("tree:x86_64-unknown-linux-gnu\ntree:aarch64-linux-android", output)
            assertEquals<List<String?>>(listOf("core", "core"), backend.treePackages)

            backend.treeArgs.clear()
            crossEnv.showDependencyTree("core", null, null).getOrThrow()
            assertEquals(
                listOf(org.thisisthepy.python.multiplatform.packpack.utils.Platforms.detectHostTarget()),
                backend.treeArgs.map { it["python-platform"] },
            )
        }
    }

    private fun readTargets(pyproject: File): List<String> {
        return TomlEditor(pyproject.readText()).getArray("tool.ppp.dependencies", "platforms")
    }

    @Test
    fun addPackageScaffoldsTheImportPackageInsideSrcMain() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.ppp.dependencies]
            platforms = ["aarch64-linux-android", "arm64-apple-ios"]
            """.trimIndent(),
        ) { workspaceRoot ->
            val crossEnv = CrossEnv()
            crossEnv.initialize(FakeBackend())

            crossEnv.addPackage("packages/my-core", null, null).getOrThrow()

            val pkg = File(workspaceRoot, "packages/my-core")
            assertTrue(File(pkg, "src/main/my_core/__init__.py").isFile)
            assertTrue(File(pkg, "src/android/my_core/__init__.py").isFile)
            assertTrue(File(pkg, "src/ios/my_core/__init__.py").isFile)
            assertFalse(File(pkg, "src/main/__init__.py").exists())
            assertFalse(File(pkg, "src/android/__init__.py").exists())
            assertTrue(File(pkg, "src/test/test_import.py").readText().contains("import my_core"))
        }
    }

    @Test
    fun aScaffoldedPackageBuildsAsItsImportPackageAndBundlesOnlyItsFamily() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.ppp.dependencies]
            platforms = ["aarch64-linux-android", "arm64-apple-ios"]
            """.trimIndent(),
        ) { workspaceRoot ->
            val crossEnv = CrossEnv()
            crossEnv.initialize(FakeBackend())
            crossEnv.addPackage("packages/core", null, null).getOrThrow()
            val pkg = File(workspaceRoot, "packages/core")

            assertEquals(
                File(pkg, "src/main").canonicalPath,
                Meson.resolvePythonSourceRoot(pkg)?.canonicalPath,
            )

            val result =
                BundlerInterface
                    .create(BundleType.RESOURCE)
                    .bundle(BundleRequest(packageDir = pkg, target = "aarch64-linux-android"))
                    .getOrThrow()
            val python = File(result.outputDir, "python")
            val top = python.listFiles().orEmpty().map { it.name }.sorted()
            assertEquals(listOf("core"), top, "top level of the Android bundle")
            assertTrue(File(python, "core/__init__.py").isFile)
        }
    }

    @Test
    fun targetAddKeepsFlatFamilyFoldersForAnOldFlatPackage() {
        withWorkspace(
            """
            [project]
            name = "root"

            [tool.uv.workspace]
            members = ["packages/core"]
            """.trimIndent(),
        ) { workspaceRoot ->
            val pkg = File(workspaceRoot, "packages/core")
            pkg.mkdirs()
            File(pkg, "pyproject.toml").writeText("[project]\nname = \"core\"\n")
            File(pkg, "src/main").mkdirs()
            File(pkg, "src/main/__init__.py").writeText("")

            val crossEnv = CrossEnv()
            crossEnv.initialize(FakeBackend())
            crossEnv.addTargets(null, listOf("aarch64-linux-android")).getOrThrow()

            assertTrue(File(pkg, "src/android/__init__.py").isFile)
            assertFalse(File(pkg, "src/android/core").exists())
        }
    }

    private fun withWorkspace(
        pyprojectContent: String,
        block: (File) -> Unit,
    ) {
        val testWorkDir = File("build/tmp/crossenv-test")
        testWorkDir.mkdirs()
        val tempRoot = Files.createTempDirectory(testWorkDir.toPath(), "workspace-").toFile()
        val oldUserDir = System.getProperty("user.dir")
        try {
            File(tempRoot, "pyproject.toml").writeText(pyprojectContent)
            System.setProperty("user.dir", tempRoot.absolutePath)
            block(tempRoot)
        } finally {
            System.setProperty("user.dir", oldUserDir)
            tempRoot.deleteRecursively()
        }
    }

    private class FakeBackend(
        private val uvVersion: String = "uv 0.13.6",
    ) : BackendInterface {
        companion object {
            var lastInitPath: String? = null
            var lastInitExtraArgs: Map<String, String> = emptyMap()
        }

        /** Results the next `installDependenciesToTarget` calls return, in order; success once empty. */
        val targetInstallResults = ArrayDeque<Result<String>>()

        data class TargetInstallCall(
            val targetDir: String,
            val pythonPlatform: String,
            val workingDir: File?,
            val extraArgs: Map<String, String> = emptyMap(),
        )

        data class AddCall(
            val packageName: String?,
            val dependencies: List<String>,
            val extraArgs: Map<String, String>,
            val workingDir: File?,
        )

        val addCalls = mutableListOf<AddCall>()
        val treePackages = mutableListOf<String?>()
        val targetInstallCalls = mutableListOf<TargetInstallCall>()
        val syncArgs = mutableListOf<Map<String, String>>()
        val treeArgs = mutableListOf<Map<String, String>>()

        override fun initialize() = Unit

        override suspend fun getVersion(): Result<String> = Result.success(uvVersion)

        override suspend fun isToolInstalled(): Boolean = true

        override suspend fun installTool(): Result<String> = Result.success("ok")

        override suspend fun createVirtualEnvironment(
            path: String,
            pythonVersion: String?,
            extraArgs: Map<String, String>?,
            workingDir: File?,
        ): Result<String> = Result.success("ok")

        override suspend fun initProject(
            path: String?,
            extraArgs: Map<String, String>?,
            workingDir: File?,
        ): Result<String> {
            lastInitPath = path
            lastInitExtraArgs = extraArgs ?: emptyMap()
            val directory = extraArgs?.get("directory")
            val packageDir =
                when {
                    !path.isNullOrBlank() && workingDir != null -> File(workingDir, path)
                    !path.isNullOrBlank() -> File(path)
                    !directory.isNullOrBlank() -> File(directory)
                    workingDir != null -> workingDir
                    else -> return Result.failure(IllegalArgumentException("path or working dir required"))
                }
            packageDir.mkdirs()
            File(packageDir, "pyproject.toml").writeText("[project]\nname = \"${packageDir.name}\"\n")
            return Result.success("ok")
        }

        override suspend fun addDependencies(
            packageName: String?,
            dependencies: List<String>,
            extraArgs: Map<String, String>?,
            workingDir: File?,
        ): Result<String> {
            addCalls += AddCall(packageName, dependencies, extraArgs.orEmpty(), workingDir)
            return Result.success("ok")
        }

        override suspend fun removeDependencies(
            packageName: String?,
            dependencies: List<String>,
            extraArgs: Map<String, String>?,
            workingDir: File?,
        ): Result<String> = Result.success("ok")

        override suspend fun syncDependencies(
            venvPath: String,
            extraArgs: Map<String, String>?,
            workingDir: File?,
        ): Result<String> {
            syncArgs += extraArgs.orEmpty()
            return Result.success("ok")
        }

        override suspend fun installDependenciesToTarget(
            targetDir: String,
            pythonPlatform: String,
            extraArgs: Map<String, String>?,
            workingDir: File?,
            requirements: List<String>?,
        ): Result<String> {
            targetInstallCalls += TargetInstallCall(targetDir, pythonPlatform, workingDir, extraArgs.orEmpty())
            return targetInstallResults.removeFirstOrNull() ?: Result.success("ok")
        }

        override suspend fun showDependencyTree(
            packageName: String?,
            extraArgs: Map<String, String>?,
            workingDir: File?,
        ): Result<String> {
            treeArgs += extraArgs.orEmpty()
            treePackages += packageName
            return Result.success("tree:${extraArgs?.get("python-platform")}")
        }

        override suspend fun lockDependencies(projectRoot: String): Result<String> = Result.success("ok")

        override fun listPython(): Result<String> = Result.success("ok")

        override fun findPython(pythonVersion: String): Result<String> = Result.success("ok")

        override suspend fun installPython(
            pythonVersion: String,
            targetPlatform: String?,
            installDir: File?,
        ): Result<String> = Result.success("ok")

        override fun uninstallPython(pythonVersion: String): Result<String> = Result.success("ok")
    }
}
