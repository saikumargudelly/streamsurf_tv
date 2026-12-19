package dev.veyra.tv.browser.filter

import dev.veyra.tv.browser.BuildConfig
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Versioned binary snapshot serializer for [FilterListAdBlockingEngine.RuleIndex].
 *
 * Skips full text parsing on cold start when the snapshot's schema version, app
 * [BuildConfig.VERSION_CODE], essential rule hash, asset length, and cached filter
 * file metadata (name, length, lastModified) all match. Enforces strict collection
 * length bounds (`0..100_000`) before allocating so corrupt files can never OOM.
 */
internal object RuleIndexSnapshot {

    const val SNAPSHOT_FILE_NAME = "rule_index.bin"
    const val SCHEMA_VERSION = 1
    const val MAX_COLLECTION_SIZE = 100_000
    private val MAGIC = byteArrayOf('V'.code.toByte(), 'R'.code.toByte(), 'I'.code.toByte(), 'D'.code.toByte(), 'X'.code.toByte())
    private const val IO_BUFFER_BYTES = 16 * 1024

    data class FileEntry(
        val name: String,
        val length: Long,
        val lastModified: Long
    )

    data class Fingerprint(
        val schemaVersion: Int = SCHEMA_VERSION,
        val appVersionCode: Int = BuildConfig.VERSION_CODE,
        val essentialRuleHash: Long,
        val assetLength: Long,
        val cachedFiles: List<FileEntry>
    )

    fun computeEssentialHash(rules: List<String>): Long {
        var h = -3750763034362895579L // FNV-1a 64-bit offset basis
        for (rule in rules) {
            for (ch in rule) {
                h = h xor ch.code.toLong()
                h *= 1099511628211L
            }
            h = h xor '\n'.code.toLong()
            h *= 1099511628211L
        }
        return h
    }

    fun buildFingerprint(
        essentialRules: List<String>,
        assetLength: Long,
        cachedRuleFiles: List<File>,
        schemaVersion: Int = SCHEMA_VERSION,
        appVersionCode: Int = BuildConfig.VERSION_CODE
    ): Fingerprint {
        val entries = cachedRuleFiles
            .sortedBy { it.name }
            .map { FileEntry(it.name, it.length(), it.lastModified()) }
        return Fingerprint(
            schemaVersion = schemaVersion,
            appVersionCode = appVersionCode,
            essentialRuleHash = computeEssentialHash(essentialRules),
            assetLength = assetLength,
            cachedFiles = entries
        )
    }

    fun snapshotFile(filtersDir: File): File = File(filtersDir, SNAPSHOT_FILE_NAME)

    fun deleteSnapshot(filtersDir: File) {
        try {
            val file = snapshotFile(filtersDir)
            if (file.exists()) file.delete()
        } catch (_: Throwable) {}
    }

    fun save(
        targetFile: File,
        fingerprint: Fingerprint,
        index: FilterListAdBlockingEngine.RuleIndex
    ): Boolean {
        val tmpFile = File(targetFile.parentFile, "$SNAPSHOT_FILE_NAME.tmp")
        return try {
            targetFile.parentFile?.mkdirs()
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmpFile), IO_BUFFER_BYTES)).use { out ->
                out.write(MAGIC)
                out.writeInt(fingerprint.schemaVersion)
                out.writeInt(fingerprint.appVersionCode)
                out.writeLong(fingerprint.essentialRuleHash)
                out.writeLong(fingerprint.assetLength)
                out.writeInt(fingerprint.cachedFiles.size)
                for (entry in fingerprint.cachedFiles) {
                    out.writeUTF(entry.name)
                    out.writeLong(entry.length)
                    out.writeLong(entry.lastModified)
                }

                // 1. blockedDomains
                out.writeInt(index.blockedDomains.size)
                for (domain in index.blockedDomains) {
                    out.writeUTF(domain)
                }
                // 2. conditionalDomains
                out.writeInt(index.conditionalDomains.size)
                for ((domain, mask) in index.conditionalDomains) {
                    out.writeUTF(domain)
                    out.writeInt(mask)
                }
                // 3. exceptionDomains
                out.writeInt(index.exceptionDomains.size)
                for ((domain, mask) in index.exceptionDomains) {
                    out.writeUTF(domain)
                    out.writeInt(mask)
                }
                // 4. urlSubstrings
                out.writeInt(index.urlSubstrings.size)
                for (sub in index.urlSubstrings) {
                    out.writeUTF(sub)
                }
                // 5. cosmeticSelectors
                out.writeInt(index.cosmeticSelectors.size)
                for (sel in index.cosmeticSelectors) {
                    out.writeUTF(sel)
                }
                // 6. domainCosmeticSelectors
                out.writeInt(index.domainCosmeticSelectors.size)
                for ((host, arr) in index.domainCosmeticSelectors) {
                    out.writeUTF(host)
                    out.writeInt(arr.size)
                    for (sel in arr) {
                        out.writeUTF(sel)
                    }
                }
                // 7. domainCosmeticExceptions
                out.writeInt(index.domainCosmeticExceptions.size)
                for ((host, set) in index.domainCosmeticExceptions) {
                    out.writeUTF(host)
                    out.writeInt(set.size)
                    for (sel in set) {
                        out.writeUTF(sel)
                    }
                }
                out.flush()
            }
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            true
        } catch (_: Throwable) {
            try { tmpFile.delete() } catch (_: Throwable) {}
            false
        }
    }

    fun loadIfValid(
        file: File,
        expectedFingerprint: Fingerprint
    ): FilterListAdBlockingEngine.RuleIndex? {
        if (!file.isFile || file.length() <= MAGIC.size) return null
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(file), IO_BUFFER_BYTES)).use { input ->
                val magicBuf = ByteArray(MAGIC.size)
                input.readFully(magicBuf)
                if (!magicBuf.contentEquals(MAGIC)) return null

                val schemaVersion = input.readInt()
                val appVersionCode = input.readInt()
                val essentialHash = input.readLong()
                val assetLength = input.readLong()
                val cachedCount = readBoundedCount(input) ?: return null

                if (schemaVersion != expectedFingerprint.schemaVersion ||
                    appVersionCode != expectedFingerprint.appVersionCode ||
                    essentialHash != expectedFingerprint.essentialRuleHash ||
                    assetLength != expectedFingerprint.assetLength ||
                    cachedCount != expectedFingerprint.cachedFiles.size
                ) {
                    return null
                }

                for (i in 0 until cachedCount) {
                    val name = input.readUTF()
                    val length = input.readLong()
                    val lastMod = input.readLong()
                    val exp = expectedFingerprint.cachedFiles[i]
                    if (name != exp.name || length != exp.length || lastMod != exp.lastModified) {
                        return null
                    }
                }

                // 1. blockedDomains
                val blockedCount = readBoundedCount(input) ?: return null
                val blockedDomains = HashSet<String>(blockedCount)
                for (i in 0 until blockedCount) {
                    blockedDomains.add(input.readUTF())
                }

                // 2. conditionalDomains
                val condCount = readBoundedCount(input) ?: return null
                val conditionalDomains = HashMap<String, Int>(condCount)
                for (i in 0 until condCount) {
                    conditionalDomains[input.readUTF()] = input.readInt()
                }

                // 3. exceptionDomains
                val exCount = readBoundedCount(input) ?: return null
                val exceptionDomains = HashMap<String, Int>(exCount)
                for (i in 0 until exCount) {
                    exceptionDomains[input.readUTF()] = input.readInt()
                }

                // 4. urlSubstrings
                val subCount = readBoundedCount(input) ?: return null
                val urlSubstrings = Array(subCount) { input.readUTF() }

                // 5. cosmeticSelectors
                val cosCount = readBoundedCount(input) ?: return null
                val cosmeticSelectors = Array(cosCount) { input.readUTF() }

                // 6. domainCosmeticSelectors
                val domCosCount = readBoundedCount(input) ?: return null
                val domainCosmeticSelectors = HashMap<String, Array<String>>(domCosCount)
                for (i in 0 until domCosCount) {
                    val host = input.readUTF()
                    val selCount = readBoundedCount(input) ?: return null
                    domainCosmeticSelectors[host] = Array(selCount) { input.readUTF() }
                }

                // 7. domainCosmeticExceptions
                val domExCount = readBoundedCount(input) ?: return null
                val domainCosmeticExceptions = HashMap<String, Set<String>>(domExCount)
                for (i in 0 until domExCount) {
                    val host = input.readUTF()
                    val selCount = readBoundedCount(input) ?: return null
                    val set = HashSet<String>(selCount)
                    for (j in 0 until selCount) {
                        set.add(input.readUTF())
                    }
                    domainCosmeticExceptions[host] = set
                }

                FilterListAdBlockingEngine.RuleIndex(
                    blockedDomains = blockedDomains,
                    conditionalDomains = conditionalDomains,
                    exceptionDomains = exceptionDomains,
                    urlSubstrings = urlSubstrings,
                    cosmeticSelectors = cosmeticSelectors,
                    domainCosmeticSelectors = domainCosmeticSelectors,
                    domainCosmeticExceptions = domainCosmeticExceptions
                )
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readBoundedCount(input: DataInputStream): Int? {
        val count = input.readInt()
        return if (count in 0..MAX_COLLECTION_SIZE) count else null
    }
}
