package app.shared

import app.morphe.patcher.Patcher
import app.morphe.patcher.PatcherConfig
import app.morphe.patcher.dex.BytecodeMode
import app.morphe.patcher.dex.DexVerifier
import app.morphe.patcher.patch.Patch
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking

/**
 * Configuration describing how to locally patch an app without any hardcoded machine paths.
 *
 * By default, all paths resolve relative to the repository root:
 * - Input:  `apps/<appKey>/apks/` (auto-detects `.xapk`, `.apkm`, `.zip`, or `.apk`)
 * - Output: `apps/<appKey>/output/unsigned/` (ready for `zipalign` + `apksigner`)
 * - Work:   `apps/<appKey>/work/` (automatically cleaned up unless `--keep-work` is passed)
 */
data class LocalPatchSpec(
    val appKey: String,
    val displayName: String,
    val packageName: String,
    val patches: Set<Patch<*>>,
    val ignoreCompatibility: Boolean = true,
    val nativeLibPath: String? = null,
    val nativeAnchors: List<Pair<String, Pair<String, String>>> = emptyList(),
)

/**
 * Shared, zero-hardcode local patch runner used by Into the Dead 2, True Surf, and Swellnet.
 *
 * Accepts either an archive bundle (`.xapk`, `.apkm`, `.zip`), a directory of split `.apk` files,
 * or a single base `.apk`. Extracts splits into an isolated working directory, applies Morphe
 * bytecode patches to the base APK, applies ARM64 native binary hex patches (if configured) to
 * whichever APK contains [LocalPatchSpec.nativeLibPath], and copies any remaining split APKs into
 * the output directory so `scripts/patch-app.sh` can align, sign, and install the full bundle.
 */
object LocalPatchRunner {

    fun run(spec: LocalPatchSpec, args: Array<String>) = runBlocking {
        val parsed = parseArgs(args)
        val repoRoot = resolveRepoRoot()
        val appDir = File(repoRoot, "apps/${spec.appKey}")

        val inputFile = parsed.input?.let(::File)
            ?: autoDetectInput(File(appDir, "apks"), spec.packageName)
            ?: error(
                "No input APK/XAPK/APKM/ZIP found in ${File(appDir, "apks").absolutePath}.\n" +
                    "Drop the original app bundle into apps/${spec.appKey}/apks/ or pass -Pinput=/path/to/file."
            )

        require(inputFile.exists()) { "Input path does not exist: ${inputFile.absolutePath}" }

        val outputRoot = parsed.output?.let(::File) ?: File(appDir, "output")
        val unsignedDir = File(outputRoot, "unsigned")
        val workDir = parsed.work?.let(::File) ?: File(appDir, "work")

        if (unsignedDir.exists()) unsignedDir.deleteRecursively()
        unsignedDir.mkdirs()
        if (workDir.exists()) workDir.deleteRecursively()
        workDir.mkdirs()

        println("============================================================")
        println("  ${spec.displayName} Local Patch Runner")
        println("  Package : ${spec.packageName}")
        println("  Input   : ${inputFile.absolutePath}")
        println("  Output  : ${unsignedDir.absolutePath}")
        println("============================================================")

        try {
            val splitApks = collectSplitApks(inputFile, File(workDir, "extracted"))
            require(splitApks.isNotEmpty()) {
                "No .apk files found inside ${inputFile.absolutePath}"
            }

            val baseApk = identifyBaseApk(splitApks, spec.packageName)
            println("Detected base APK : ${baseApk.name} (${splitApks.size} APK(s) total)")

            // 1. Run Morphe Patcher on base APK.
            val patcherTemp = File(workDir, "morphe_temp").apply { mkdirs() }
            val noopVerifier = object : DexVerifier {
                override fun verifyDexFile(dexFile: File) {}
                override fun verifyDexDirectory(dexDir: File) {}
                override fun verifyApkFile(apkFile: File) {}
            }

            val config = PatcherConfig(
                baseApk,
                patcherTemp,
                null,
                null,
                spec.ignoreCompatibility,
                emptySet(),
                BytecodeMode.FULL,
                noopVerifier
            )

            val patcher = Patcher(config)
            patcher.plusAssign(spec.patches)

            println("Applying ${spec.patches.size} Morphe patch(es)...")
            patcher.invoke().collect { progress ->
                val status = if (progress.exception == null) "OK" else "FAILED: ${progress.exception}"
                println("  -> ${progress.patch.name}: $status")
                progress.exception?.let { throw it }
            }

            val result = patcher.get()
            println("Patched DEX count : ${result.dexFiles.size}")

            val dexDir = File(patcherTemp, "patched/dex")
            val newDexFiles = dexDir.listFiles()?.associateBy { it.name } ?: emptyMap()

            // 2. Rebuild base APK (and patch native lib if it resides inside the base APK).
            val baseHasNativeLib = spec.nativeLibPath != null && zipContains(baseApk, spec.nativeLibPath)
            val baseOutFile = File(unsignedDir, baseApk.name)
            rewriteApk(
                inputApk = baseApk,
                outputApk = baseOutFile,
                replacementDexFiles = newDexFiles,
                nativeLibPath = if (baseHasNativeLib) spec.nativeLibPath else null,
                nativeAnchors = if (baseHasNativeLib) spec.nativeAnchors else emptyList(),
            )
            println("Wrote patched base APK: ${baseOutFile.name}")

            // 3. Process remaining split APKs (patch native .so split if applicable; copy others cleanly).
            var nativePatched = baseHasNativeLib
            val otherSplits = splitApks.filter { it.absolutePath != baseApk.absolutePath }
            for (split in otherSplits) {
                val outSplit = File(unsignedDir, split.name)
                if (spec.nativeLibPath != null && !nativePatched && zipContains(split, spec.nativeLibPath)) {
                    println("Patching native library inside split: ${split.name}")
                    rewriteApk(
                        inputApk = split,
                        outputApk = outSplit,
                        replacementDexFiles = emptyMap(),
                        nativeLibPath = spec.nativeLibPath,
                        nativeAnchors = spec.nativeAnchors,
                    )
                    nativePatched = true
                    println("Wrote patched native split: ${outSplit.name}")
                } else {
                    // Strip original META-INF signatures so every split can be cleanly re-signed together.
                    stripSignaturesAndCopyApk(split, outSplit)
                }
            }

            if (spec.nativeLibPath != null && !nativePatched) {
                println(
                    "WARNING: Native library ${spec.nativeLibPath} was not found in any APK.\n" +
                        "Make sure you provided the full XAPK/APKM/ZIP bundle (including arm64-v8a split)."
                )
            }

            println("Done! Unsigned APK set ready in: ${unsignedDir.absolutePath}")
            println("Next step: run `./scripts/patch-app.sh ${spec.appKey}` to zipalign & sign (add `--install` for ADB).")
        } finally {
            if (!parsed.keepWork && workDir.exists()) {
                workDir.deleteRecursively()
                println("Cleaned temporary work directory: ${workDir.name}")
            }
        }
    }

    private data class CliArgs(
        val input: String? = null,
        val output: String? = null,
        val work: String? = null,
        val keepWork: Boolean = false,
    )

    private fun parseArgs(args: Array<String>): CliArgs {
        var input: String? = null
        var output: String? = null
        var work: String? = null
        var keepWork = false
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--input", "-i" -> {
                    input = args.getOrNull(++i)
                }
                "--output", "-o" -> {
                    output = args.getOrNull(++i)
                }
                "--work", "-w" -> {
                    work = args.getOrNull(++i)
                }
                "--keep-work" -> {
                    keepWork = true
                }
                else -> {
                    if (!args[i].startsWith("-") && input == null) {
                        input = args[i]
                    }
                }
            }
            i++
        }
        return CliArgs(input = input, output = output, work = work, keepWork = keepWork)
    }

    private fun resolveRepoRoot(): File {
        var dir = File(System.getProperty("user.dir")).canonicalFile
        repeat(4) {
            if (File(dir, "settings.gradle.kts").exists() && File(dir, "apps").exists()) {
                return dir
            }
            dir = dir.parentFile ?: return File(System.getProperty("user.dir")).canonicalFile
        }
        return File(System.getProperty("user.dir")).canonicalFile
    }

    private fun autoDetectInput(apksDir: File, packageName: String): File? {
        if (!apksDir.exists() || !apksDir.isDirectory) return null
        val files = apksDir.listFiles()?.filter { it.isFile && !it.name.startsWith(".") } ?: return null

        // Prefer full split bundle archives first (.xapk, .apkm, .zip), newest modified first.
        val bundle = files
            .filter { it.extension.lowercase() in setOf("xapk", "apkm", "zip") }
            .maxByOrNull { it.lastModified() }
        if (bundle != null) return bundle

        // Otherwise, if multiple split APKs were dropped directly into apks/, return the directory.
        val apks = files.filter { it.extension.equals("apk", ignoreCase = true) }
        if (apks.size > 1) return apksDir
        if (apks.size == 1) return apks.first()

        // Also check for an extracted subdirectory containing APKs.
        val subDirWithApks = apksDir.listFiles()?.firstOrNull { sub ->
            sub.isDirectory && (sub.listFiles()?.any { it.extension.equals("apk", ignoreCase = true) } == true)
        }
        if (subDirWithApks != null) return subDirWithApks

        // Fallback: look for a base apk matching package name.
        return files.firstOrNull { it.name.contains(packageName, ignoreCase = true) }
    }

    private fun collectSplitApks(input: File, extractDir: File): List<File> {
        if (input.isDirectory) {
            return input.listFiles()
                ?.filter { it.isFile && it.extension.equals("apk", ignoreCase = true) }
                ?.sortedBy { it.name }
                ?: emptyList()
        }

        if (input.extension.equals("apk", ignoreCase = true)) {
            return listOf(input)
        }

        // Archive bundle (.xapk, .apkm, .zip): extract all *.apk entries.
        extractDir.mkdirs()
        val extracted = mutableListOf<File>()
        ZipFile(input).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!entry.isDirectory && entry.name.endsWith(".apk", ignoreCase = true)) {
                    val outFile = File(extractDir, File(entry.name).name)
                    zip.getInputStream(entry).use { ins ->
                        FileOutputStream(outFile).use { outs -> ins.copyTo(outs) }
                    }
                    extracted += outFile
                }
            }
        }
        return extracted.sortedBy { it.name }
    }

    private fun identifyBaseApk(apks: List<File>, packageName: String): File {
        if (apks.size == 1) return apks.first()
        return apks.firstOrNull { it.name.equals("base.apk", ignoreCase = true) }
            ?: apks.firstOrNull { it.name.equals("$packageName.apk", ignoreCase = true) }
            ?: apks.firstOrNull {
                val lower = it.name.lowercase()
                !lower.startsWith("split_") && !lower.startsWith("config.")
            }
            ?: apks.maxBy { it.length() }
    }

    private fun zipContains(zipFile: File, entryPath: String): Boolean =
        ZipFile(zipFile).use { it.getEntry(entryPath) != null }

    private fun rewriteApk(
        inputApk: File,
        outputApk: File,
        replacementDexFiles: Map<String, File>,
        nativeLibPath: String?,
        nativeAnchors: List<Pair<String, Pair<String, String>>>,
    ) {
        ZipFile(inputApk).use { zipIn ->
            ZipOutputStream(FileOutputStream(outputApk)).use { zipOut ->
                val entries = zipIn.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name
                    if (isSignatureEntry(name)) continue
                    if (replacementDexFiles.containsKey(name)) continue

                    if (nativeLibPath != null && name == nativeLibPath) {
                        val bytes = zipIn.getInputStream(entry).readBytes()
                        applyNativeAnchors(bytes, name, nativeAnchors)
                        writeStoredEntry(zipOut, name, bytes)
                    } else if (name == "resources.arsc" || (name.endsWith(".so") && entry.method == ZipEntry.STORED)) {
                        val bytes = zipIn.getInputStream(entry).readBytes()
                        writeStoredEntry(zipOut, name, bytes)
                    } else {
                        zipOut.putNextEntry(ZipEntry(name))
                        zipIn.getInputStream(entry).copyTo(zipOut)
                        zipOut.closeEntry()
                    }
                }

                replacementDexFiles.toSortedMap().forEach { (fileName, file) ->
                    zipOut.putNextEntry(ZipEntry(fileName))
                    file.inputStream().use { it.copyTo(zipOut) }
                    zipOut.closeEntry()
                }
            }
        }
    }

    private fun stripSignaturesAndCopyApk(inputApk: File, outputApk: File) {
        ZipFile(inputApk).use { zipIn ->
            ZipOutputStream(FileOutputStream(outputApk)).use { zipOut ->
                val entries = zipIn.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name
                    if (isSignatureEntry(name)) continue

                    if (entry.method == ZipEntry.STORED) {
                        val bytes = zipIn.getInputStream(entry).readBytes()
                        writeStoredEntry(zipOut, name, bytes)
                    } else {
                        zipOut.putNextEntry(ZipEntry(name))
                        zipIn.getInputStream(entry).copyTo(zipOut)
                        zipOut.closeEntry()
                    }
                }
            }
        }
    }

    private fun applyNativeAnchors(
        bytes: ByteArray,
        libName: String,
        anchors: List<Pair<String, Pair<String, String>>>,
    ) {
        for ((label, patterns) in anchors) {
            val (findHex, replaceHex) = patterns
            val findBytes = hexToBytes(findHex)
            val replaceBytes = hexToBytes(replaceHex)
            require(findBytes.size == replaceBytes.size) {
                "Anchor length mismatch for $label: find=${findBytes.size} vs replace=${replaceBytes.size}"
            }

            val matches = findAllOffsets(bytes, findBytes)
            when (matches.size) {
                1 -> {
                    val offset = matches.first()
                    replaceBytes.copyInto(bytes, offset)
                    println("  -> Native patch [$label] applied to $libName @ 0x${offset.toString(16)}")
                }
                0 -> error(
                    "Native anchor NOT FOUND in $libName: $label\n" +
                        "Run `python3 scripts/verify-anchors.py` to inspect broken anchors for this app version."
                )
                else -> error(
                    "Native anchor AMBIGUOUS (${matches.size} matches) in $libName: $label"
                )
            }
        }
    }

    private fun isSignatureEntry(name: String): Boolean =
        name.startsWith("META-INF/") && (name.endsWith(".SF") || name.endsWith(".RSA") || name.endsWith(".DSA") || name.endsWith(".EC") || name.endsWith(".MF"))

    private fun writeStoredEntry(zipOut: ZipOutputStream, name: String, bytes: ByteArray) {
        val entry = ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            crc = CRC32().apply { update(bytes) }.value
        }
        zipOut.putNextEntry(entry)
        zipOut.write(bytes)
        zipOut.closeEntry()
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "")
        return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun findAllOffsets(haystack: ByteArray, needle: ByteArray): List<Int> {
        val offsets = mutableListOf<Int>()
        var i = 0
        val limit = haystack.size - needle.size
        while (i <= limit) {
            var match = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    match = false
                    break
                }
            }
            if (match) {
                offsets += i
                i += needle.size
            } else {
                i++
            }
        }
        return offsets
    }
}
