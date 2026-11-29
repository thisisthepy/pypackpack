package org.thisisthepy.python.multiplatform.packpack.bundle

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

/**
 * Shared by the wheel bundler tests for the `bytecode` level (#192): the bundlers compile with the
 * interpreter under the nearest `<project>/.venv`, so a test links the host's real `python3` there,
 * as `ResourceBundlerTest.installVenvPython` does.
 */
internal fun installVenvPython(projectDir: File): File {
    val process = ProcessBuilder("which", "python3").redirectErrorStream(true).start()
    val path = process.inputStream.bufferedReader().readText().trim()
    require(process.waitFor() == 0 && path.isNotEmpty()) { "No 'python3' on PATH; cannot exercise the 'bytecode' level." }
    val venvBin = File(projectDir, ".venv/bin").apply { mkdirs() }
    val link = File(venvBin, "python3")
    if (!link.exists()) Files.createSymbolicLink(link.toPath(), File(path).toPath())
    return link
}

internal fun wheelEntries(archive: File): Set<String> = ZipFile(archive).use { zf -> zf.entries().asSequence().map { it.name }.toSet() }

internal fun wheelEntryBytes(archive: File, name: String): ByteArray =
    ZipFile(archive).use { zf -> zf.getInputStream(zf.getEntry(name) ?: error("entry not found: $name")).readBytes() }
