package org.thisisthepy.python.multiplatform.packpack.compile.backend.external

import org.thisisthepy.python.multiplatform.packpack.utils.Platforms
import java.io.File

/**
 * Rust for `wasm32-emscripten` (#82), shared by the Cargo backend (a package's own crates) and the cross build
 * environment (a third-party sdist whose PEP 517 backend is maturin), so both build the same way.
 *
 * Owner, relayed by the team lead 2026-11-30: keep maturin, use no nightly toolchain. Stable Rust is given
 * `RUSTC_BOOTSTRAP=1`, which lets it accept the unstable options maturin passes for Emscripten and
 * `build-std`. The runtime is CPython 3.15t with pthreads, so its memory is shared: the Rust standard library is
 * rebuilt (`CARGO_UNSTABLE_BUILD_STD`, which needs the `rust-src` component) with atomics and bulk memory, which
 * the prebuilt `wasm32-unknown-emscripten` std lacks. Without them the module fails to load ("mismatch in shared
 * state of memory", checked 2026-11-30 with Rust 1.98.0). Rust 1.98 already unwinds with wasm exceptions on
 * Emscripten (the module imports `__cpp_exception`, no `invoke_*`), the runtime's ABI ([Emscripten.ABI_FLAGS]),
 * which the link takes too.
 */
object RustWasm {
    /** Rust's triple for pypackpack's `wasm32-emscripten`. */
    const val RUST_TRIPLE: String = "wasm32-unknown-emscripten"

    private const val KEY: String = "wasm32_unknown_emscripten"

    /** What `CARGO_UNSTABLE_BUILD_STD` rebuilds. */
    const val BUILD_STD: String = "std,panic_abort"

    /** Rust's flags for the runtime: shared-memory atomics and bulk memory, and the C side's exception, longjmp and pthread link. */
    val RUSTFLAGS: List<String> =
        listOf("-C", "target-feature=+atomics,+bulk-memory") +
            (Emscripten.ABI_FLAGS + "-pthread").flatMap { listOf("-C", "link-arg=$it") }

    /**
     * The environment for building Rust for wasm against the target CPython whose `lib` directory is [pythonLib]
     * (it holds `python3.15t/_sysconfigdata_*.py`, which tells PyO3 the free-threaded ABI): `cc`, `c++` and `ar`
     * are Emscripten's, each a one-line script (Cargo and the `cc` crate take one executable).
     */
    fun environment(
        cc: File,
        cxx: File,
        ar: File,
        pythonLib: File,
        pythonVersion: String,
    ): Map<String, String> =
        linkedMapOf(
            "RUSTC_BOOTSTRAP" to "1",
            "CARGO_UNSTABLE_BUILD_STD" to BUILD_STD,
            "CARGO_TARGET_${KEY.uppercase()}_LINKER" to cc.absolutePath,
            "CARGO_TARGET_${KEY.uppercase()}_RUSTFLAGS" to RUSTFLAGS.joinToString(" "),
            "CC_$KEY" to cc.absolutePath,
            "CXX_$KEY" to cxx.absolutePath,
            "AR_$KEY" to ar.absolutePath,
            "PYO3_CROSS_LIB_DIR" to pythonLib.absolutePath,
            "PYO3_CROSS_PYTHON_VERSION" to pythonVersion,
            "PYO3_CROSS_PYTHON_IMPLEMENTATION" to "CPython",
            // maturin tags the wheel with PEP 783's platform (pyemscripten_2026_0_wasm32), not emscripten_<emcc version>.
            "MATURIN_PYEMSCRIPTEN_PLATFORM_VERSION" to Platforms.PYEMSCRIPTEN_PLATFORM_VERSION,
        )

    /** The target CPython's `lib` directory: the sibling of `include/` that holds `python3.Xt/_sysconfigdata_*.py`. */
    fun pythonLib(target: TargetPython): File = target.libDir ?: File(target.includeDir.parentFile.parentFile, "lib")

    /** A `#!/bin/sh` script at [file] that runs [command] with its own arguments appended. */
    fun wrapper(
        file: File,
        command: List<String>,
    ): File =
        file.apply {
            parentFile.mkdirs()
            writeText("#!/bin/sh\nexec ${command.joinToString(" ") { shellWord(it) }} \"\$@\"\n")
            setExecutable(true)
        }

    private fun shellWord(word: String): String =
        if (word.isNotEmpty() && word.all { it.isLetterOrDigit() || it in "-_./=+:,@%" }) word else "'" + word.replace("'", "'\\''") + "'"
}
