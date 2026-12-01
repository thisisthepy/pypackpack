package org.thisisthepy.python.multiplatform.packpack.dependency.backend

import org.thisisthepy.python.multiplatform.packpack.compile.extension.BUILD_TIMEOUT_ENV
import org.thisisthepy.python.multiplatform.packpack.compile.extension.COMPILE_CALL_TIMEOUT
import org.thisisthepy.python.multiplatform.packpack.compile.extension.CompileProcessResult
import org.thisisthepy.python.multiplatform.packpack.compile.extension.buildTimeout
import org.thisisthepy.python.multiplatform.packpack.compile.extension.runBuildProcess
import org.thisisthepy.python.multiplatform.packpack.compile.extension.runCompileProcess
import java.io.File
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #198: a whole-package build (an sdist through maturin, pip or uv) gets its own timeout, 30 minutes by default and
 * `PPP_BUILD_TIMEOUT_MINUTES` to change it, instead of the 5 minutes one compiler call gets. hf-xet's iOS sdist
 * was killed at 5 minutes in torchnative's CI (b-re-w/torchnative run 46553186016).
 */
class BuildTimeoutTest {
    @Test
    fun theBuildTimeoutIs30MinutesUnlessTheEnvironmentSaysOtherwise() {
        assertEquals(Duration.ofMinutes(30), buildTimeout(emptyMap()))
        assertEquals(Duration.ofMinutes(90), buildTimeout(mapOf(BUILD_TIMEOUT_ENV to "90")))
        assertEquals(Duration.ofMinutes(30), buildTimeout(mapOf(BUILD_TIMEOUT_ENV to " ")))
        for (bad in listOf("0", "-1", "ten", "1.5")) {
            val e = assertFailsWith<IllegalArgumentException>(bad) { buildTimeout(mapOf(BUILD_TIMEOUT_ENV to bad)) }
            assertTrue(BUILD_TIMEOUT_ENV in e.message.orEmpty() && bad in e.message.orEmpty(), e.message)
        }
    }

    @Test
    fun aBuildThatRunsPastItsTimeoutIsKilledAndTheMessageNamesTheVariable() {
        val result = runBuildProcess(listOf("sleep", "30"), File("."), emptyMap(), Duration.ofSeconds(1))
        assertNull(result.exitCode)
        assertTrue(result.output.startsWith("Timed out after 1 seconds") && BUILD_TIMEOUT_ENV in result.output, result.output)
    }

    @Test
    fun oneCompilerCallKeepsItsFiveMinutesAndItsMessage() {
        val result = runCompileProcess(listOf("sleep", "30"), File("."), emptyMap(), Duration.ofSeconds(1))
        assertNull(result.exitCode)
        assertTrue(result.output.startsWith("Timed out after 1 seconds") && BUILD_TIMEOUT_ENV !in result.output, result.output)
        assertEquals(Duration.ofMinutes(5), COMPILE_CALL_TIMEOUT)
    }

    /** The sdist builder and the cross-target installer run whole builds, so their default runner is [runBuildProcess]. */
    @Test
    fun theCrossBuildersDefaultToTheBuildRunner() {
        fun runnerOf(owner: Any): Any = owner.javaClass.getDeclaredField("run").apply { isAccessible = true }.get(owner)
        val expected: (List<String>, File, Map<String, String>) -> CompileProcessResult = ::runBuildProcess
        assertEquals(expected, runnerOf(CrossSdistBuilder()))
        assertEquals(expected, runnerOf(CrossTargetInstaller()))
    }
}
