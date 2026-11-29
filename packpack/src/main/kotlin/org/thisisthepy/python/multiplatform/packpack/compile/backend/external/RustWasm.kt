package org.thisisthepy.python.multiplatform.packpack.compile.backend.external

import java.io.File

/**
 * Rust for `wasm32-emscripten` (#82), shared by the Cargo backend (a package's own crates) and the cross build
 * environment (a third-party sdist whose PEP 517 backend is maturin), so both build the same way.
 *
 * Owner, relayed by the team lead 2026-11-30: keep maturin, use no nightly toolchain. Stable Rust is given
 * `RUSTC_BOOTSTRAP=1`, which lets it accept the `-Z` options maturin adds for Emscripten
 * (`-Z link-native-libraries=no`) and the ones below. The runtime is CPython 3.15t with pthreads on PEP 783's
 * wasm exception ABI ([Emscripten.ABI_FLAGS]), so the Rust standard library is rebuilt for it (`build-std`,
 * through `CARGO_UNSTABLE_BUILD_STD`, which needs the `rust-src` component) with shared-memory atomics and
 * wasm exceptions; the prebuilt `wasm32-unknown-emscripten` std has neither.
 */
object RustWasm {
    /** Rust's triple for pypackpack's `wasm32-emscripten`. */
    const val RUST_TRIPLE: String = "wasm32-unknown-emscripten"

    private const val KEY: String = "wasm32_unknown_emscripten"

    /** What `CARGO_UNSTABLE_BUILD_STD` rebuilds. */
    const val BUILD_STD: String = "std,panic_abort"

    /**
     * Rust's flags for the runtime's ABI: shared-memory atomics (pthreads) and bulk memory, wasm exceptions for
     * unwinding (`-Z emscripten-wasm-eh`), and the same exception and longjmp ABI at the link as the C side.
     */
    val RUSTFLAGS: List<String> =
        listOf("-C", "target-feature=+atomics,+bulk-memory", "-Z", "emscripten-wasm-eh") +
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
