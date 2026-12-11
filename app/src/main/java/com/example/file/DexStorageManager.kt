package com.example.file

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * Manages streaming and temporary disk storage for DEX files to prevent OutOfMemoryError (OOM)
 * when parsing multi-dex APKs or large dex archives.
 */
object DexStorageManager {

    private var cacheDir: File? = null

    private val DEX_NAME_REGEX = Regex("^classes(\\d*)\\.dex$", RegexOption.IGNORE_CASE)

    /** classes.dex = 1, classes2.dex = 2 ... classes10.dex = 10 (numeric, not lexicographic). */
    private fun dexOrderKey(path: String): Int {
        val base = path.replace('\\', '/').substringAfterLast('/')
        val m = DEX_NAME_REGEX.find(base) ?: return Int.MAX_VALUE
        return m.groupValues[1].toIntOrNull() ?: 1
    }

    /** Class loader order: root classes.dex, classes2.dex, ... first; any other .dex afterwards. */
    fun <T> dexComparator(nameOf: (T) -> String): Comparator<T> =
        compareBy<T>(
            { if (nameOf(it).replace('\\', '/').trimStart('/').contains('/')) 1 else 0 },
            { dexOrderKey(nameOf(it)) },
            { nameOf(it) }
        )

    fun init(contextDir: File) {
        val dir = File(contextDir, "comparekit_dex_cache")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        cacheDir = dir
        clearCache()
    }

    private fun getOrCreateCacheDir(): File {
        val dir = cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp", "comparekit_dex_cache")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun clearCache() {
        DexParser.clearDexFileBytesCache()
        try {
            val dir = getOrCreateCacheDir()
            dir.listFiles()?.forEach { file ->
                try {
                    file.deleteRecursively()
                } catch (e: Exception) {
                    // ignore
                }
            }
        } catch (e: Exception) {
            // ignore
        }
    }

    /**
     * Streams DEX entries from a ZIP archive directly to temporary disk files.
     * If specificEntryName is provided, only extracts that specific DEX file.
     * Returns a list of temporary files on disk without holding byte arrays in heap memory.
     */
    fun streamZipDexToTempFiles(zipFile: File, prefix: String = "dex_", specificEntryName: String? = null): List<File> {
        if (!zipFile.exists() || !zipFile.isFile) return emptyList()
        val tempFiles = mutableListOf<File>()
        val targetDir = getOrCreateCacheDir()

        try {
            // Also clean up any legacy dex_cache that might have been accidentally created in zipFile's directory
            zipFile.parentFile?.let { parent ->
                val legacyCache = File(parent, "dex_cache")
                if (legacyCache.exists() && legacyCache.isDirectory) {
                    legacyCache.deleteRecursively()
                }
            }
        } catch (e: Exception) {
            // ignore
        }

        try {
            ZipFile(zipFile).use { zip ->
                val cleanSpecific = specificEntryName?.removePrefix("/")?.replace('\\', '/')
                val dexEntries = zip.entries().asSequence()
                    .filter { entry ->
                        if (entry.isDirectory) return@filter false
                        val name = entry.name.removePrefix("/").replace('\\', '/')
                        if (cleanSpecific != null && cleanSpecific.isNotEmpty()) {
                            name.equals(cleanSpecific, ignoreCase = true) || name.endsWith("/$cleanSpecific", ignoreCase = true)
                        } else {
                            name.matches(Regex("(?i)(.*classes\\d*\\.dex|.*\\.dex)"))
                        }
                    }
                    .sortedWith(dexComparator<java.util.zip.ZipEntry> { it.name })
                    .toList()

                for ((idx, entry) in dexEntries.withIndex()) {
                    val tempFile = File(targetDir, "${prefix}${idx}_${entry.name.substringAfterLast('/')}")
                    // The same temp path is reused for different APKs: never serve stale cached bytes.
                    DexParser.invalidateDexFile(tempFile)
                    tempFile.outputStream().buffered().use { out ->
                        zip.getInputStream(entry).use { inStream ->
                            inStream.copyTo(out, bufferSize = 64 * 1024)
                        }
                    }
                    tempFiles.add(tempFile)
                }
            }
        } catch (e: Exception) {
            // ignore
        }
        return tempFiles
    }

    /**
     * Collects all DEX files from a directory, or a specific DEX file if specificFileName is provided.
     */
    fun collectDirectoryDexFiles(dir: File, specificFileName: String? = null): List<File> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val cleanSpecific = specificFileName?.removePrefix("/")?.replace('\\', '/')
        return try {
            dir.walkTopDown()
                .filter { file ->
                    if (!file.isFile) return@filter false
                    // Exclude internal dex_cache directories
                    val path = file.absolutePath.replace('\\', '/')
                    if (path.contains("/dex_cache/") || path.contains("/comparekit_dex_cache/")) return@filter false
                    val relPath = file.relativeTo(dir).path.replace('\\', '/')
                    if (cleanSpecific != null && cleanSpecific.isNotEmpty()) {
                        relPath.equals(cleanSpecific, ignoreCase = true) || file.name.equals(cleanSpecific, ignoreCase = true)
                    } else {
                        file.name.lowercase().endsWith(".dex")
                    }
                }
                .sortedWith(dexComparator<File> { it.relativeTo(dir).path })
                .toList()
        } catch (e: Exception) {
            emptyList()
        }
    }
}

