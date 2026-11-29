package org.thisisthepy.python.multiplatform.packpack.bundle

import org.thisisthepy.python.multiplatform.packpack.utils.findVenvInterpreter
import java.io.File

/**
 * The `bytecode` level of the wheel bundles (`single`, `fat`, `patch`; #192), the same step
 * `ResourceBundler` applies to a resource bundle: every `.py` in the payload becomes a sibling `.pyc`
 * (`compileall -b`) compiled by the interpreter under the nearest `<project>/.venv`; `debug` keeps the
 * `.py` beside it, `release` drops it.
 *
 * Wheels are byte-identical across runs over the same input, and `patch` diffs file hashes against a
 * `single` baseline, so the `.pyc` must not depend on when or where it was compiled:
 * `--invalidation-mode checked-hash` records the source hash instead of its mtime, and `-s` strips the
 * staging directory from the code objects' file names.
 */
internal object WheelBytecode {
    const val LEVEL = "bytecode"

    /**
     * Copies [payload] (wheel path to source file) into [stagingDir], compiles it, and returns the new
     * payload, whose files live under [stagingDir] until the caller deletes it. Entries for which
     * [keepAsSource] is true (third-party code in a `fat` wheel) are passed through unchanged.
     */
    fun compile(
        packageDir: File,
        payload: Map<String, File>,
        keepSource: Boolean,
        stagingDir: File,
        keepAsSource: (File) -> Boolean = { false },
    ): Map<String, File> {
        val (passThrough, toCompile) = payload.entries.partition { (_, file) -> keepAsSource(file) }
        if (toCompile.none { (path, _) -> path.endsWith(".py") }) return payload

        val python =
            findVenvInterpreter(packageDir) ?: throw IllegalStateException(
                "No Python interpreter found under a '.venv' above ${packageDir.absolutePath}. " +
                    "Run `pypackpack python install 3.15t` first to build the 'bytecode' level.",
            )
        stagingDir.deleteRecursively()
        stagingDir.mkdirs()
        val root = stagingDir.canonicalFile
        toCompile.forEach { (path, file) -> file.copyTo(File(root, path), overwrite = true) }

        val command =
            listOf(python.absolutePath, "-m", "compileall", "-q", "-b", "--invalidation-mode", "checked-hash", "-s", root.path, root.path)
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        val exit = process.waitFor()
        check(exit == 0) { "compileall failed (exit $exit) compiling ${root.path} with ${python.absolutePath}:\n$output" }

        val compiled = sortedMapOf<String, File>()
        passThrough.forEach { (path, file) -> compiled[path] = file }
        toCompile.forEach { (path, _) ->
            val staged = File(root, path)
            if (path.endsWith(".py")) {
                val pycPath = path.removeSuffix(".py") + ".pyc"
                compiled[pycPath] = File(root, pycPath).also { check(it.isFile) { "compileall wrote no $pycPath" } }
                if (keepSource) compiled[path] = staged
            } else {
                compiled[path] = staged
            }
        }
        return compiled
    }

    /** Where a wheel bundler stages its compiled payload; removed once the wheel is written. */
    fun stagingDir(packageDir: File, bundleType: BundleType, buildType: String): File =
        File(packageDir, "build/packpack/.bytecode-staging/${bundleType.id}/$buildType")
}
