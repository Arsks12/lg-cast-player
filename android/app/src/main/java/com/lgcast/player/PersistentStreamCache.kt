package com.lgcast.player

import com.google.gson.Gson
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class CacheStats(
    val usedBytes: Long,
    val fileCount: Int,
    val maxBytes: Long,
)

/**
 * Reusable persistent LRU + age-pruned chunk cache on flash storage (10 GB default cap).
 * Supports arbitrary seek/resume byte offsets via per-URL range floor lookups (O(log N)).
 */
class PersistentStreamCache(private val rootDir: File) {
    private data class Entry(
        val key: String,
        val urlHash: String,
        val offset: Long,
        val file: File,
        val size: Long,
        @Volatile var lastAccessMs: Long,
        @Volatile var lastModPersistMs: Long,
    )

    private val gson = Gson()
    private val entries = ConcurrentHashMap<String, Entry>()
    private val byUrl = ConcurrentHashMap<String, ConcurrentSkipListMap<Long, Entry>>()
    private val inFlightWrites = ConcurrentHashMap.newKeySet<String>()
    private val totalBytes = AtomicLong(0L)
    private val initialized = AtomicBoolean(false)
    private val evictLock = Any()

    @Volatile
    var maxBytes: Long = 10L * 1024L * 1024L * 1024L
        private set

    @Volatile
    var autoCleanDays: Int = 7
        private set

    fun configure(maxGb: Float, cleanDays: Int) {
        maxBytes = if (maxGb <= 0.0f) 0L else (maxGb.coerceIn(0.1f, 100.0f) * 1024.0 * 1024.0 * 1024.0).toLong()
        autoCleanDays = cleanDays.coerceAtLeast(0)
        ensureIndexed()
        pruneAndTrim()
    }

    fun isEnabled(): Boolean = maxBytes > 0L

    fun stats(): CacheStats {
        ensureIndexed()
        return CacheStats(
            usedBytes = totalBytes.get().coerceAtLeast(0L),
            fileCount = entries.size,
            maxBytes = maxBytes,
        )
    }

    fun saveMeta(url: String, info: UpstreamInfo) {
        if (!isEnabled() || info.size == null || !info.acceptRanges) return
        ensureIndexed()
        runCatching {
            val dir = File(rootDir, urlHash(url))
            if (!dir.exists()) dir.mkdirs()
            File(dir, "meta.json").writeText(gson.toJson(info), Charsets.UTF_8)
        }
    }

    fun loadMeta(url: String): UpstreamInfo? {
        if (!isEnabled()) return null
        ensureIndexed()
        return runCatching {
            val f = File(rootDir, "${urlHash(url)}/meta.json")
            if (!f.isFile) return null
            gson.fromJson(f.readText(Charsets.UTF_8), UpstreamInfo::class.java)
        }.getOrNull()
    }

    /** Exact chunk lookup (fast path for worker chunk hits). */
    fun get(url: String, offset: Long, expectedLen: Int): ByteArray? {
        if (!isEnabled() || expectedLen <= 0) return null
        ensureIndexed()
        val uHash = urlHash(url)
        val k = entryKey(uHash, offset, expectedLen)
        val entry = entries[k] ?: return null
        return readEntrySlice(entry, 0L, expectedLen)
    }

    /**
     * Arbitrary-offset slice lookup: finds any cached chunk covering `offset`
     * (i.e. entry.offset <= offset < entry.offset + entry.size) and reads up to `maxEnd`.
     */
    fun readCovering(url: String, offset: Long, maxEnd: Long): ByteArray? {
        if (!isEnabled() || offset > maxEnd) return null
        ensureIndexed()
        val map = byUrl[urlHash(url)] ?: return null
        val candidate = map.floorEntry(offset)?.value ?: return null
        val endOfEntry = candidate.offset + candidate.size - 1L
        if (offset > endOfEntry) return null
        val innerOff = offset - candidate.offset
        val avail = minOf(maxEnd, endOfEntry) - offset + 1L
        if (avail <= 0L) return null
        return readEntrySlice(candidate, innerOff, avail.toInt())
    }

    /** Returns the highest byte offset contiguously cached starting from `fromOffset`, or `fromOffset - 1` if none. */
    fun contiguousEnd(url: String, fromOffset: Long): Long {
        if (!isEnabled()) return fromOffset - 1L
        ensureIndexed()
        val map = byUrl[urlHash(url)] ?: return fromOffset - 1L
        var cursor = fromOffset
        while (true) {
            val e = map.floorEntry(cursor)?.value ?: break
            val eEnd = e.offset + e.size - 1L
            if (cursor > eEnd || !e.file.isFile) break
            cursor = eEnd + 1L
        }
        return cursor - 1L
    }

    private fun readEntrySlice(entry: Entry, innerOffset: Long, len: Int): ByteArray? {
        val f = entry.file
        if (!f.isFile || innerOffset < 0L || len <= 0 || innerOffset + len > f.length()) {
            removeEntry(entry.key)
            return null
        }
        return runCatching {
            val buf = ByteArray(len)
            RandomAccessFile(f, "r").use { raf ->
                if (innerOffset > 0L) raf.seek(innerOffset)
                raf.readFully(buf)
            }
            val now = System.currentTimeMillis()
            entry.lastAccessMs = now
            if (now - entry.lastModPersistMs >= 60_000L) {
                entry.lastModPersistMs = now
                f.setLastModified(now)
            }
            buf
        }.getOrNull()
    }

    fun put(url: String, offset: Long, data: ByteArray) {
        val cap = maxBytes
        if (cap <= 0L || data.isEmpty() || data.size.toLong() > cap) return
        ensureIndexed()

        val uHash = urlHash(url)
        val k = entryKey(uHash, offset, data.size)
        val existing = entries[k]
        if (existing != null && existing.file.isFile && existing.size == data.size.toLong()) {
            existing.lastAccessMs = System.currentTimeMillis()
            return
        }
        if (!inFlightWrites.add(k)) return
        try {
            if (totalBytes.get() + data.size > cap) {
                trimToCap((cap * 0.92).toLong())
            }
            val dir = File(rootDir, uHash)
            if (!dir.exists()) dir.mkdirs()
            val target = File(dir, "${offset}_${data.size}.chk")
            val tmp = File(dir, "${offset}_${data.size}.tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(data)
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            val now = System.currentTimeMillis()
            target.setLastModified(now)
            val entry = Entry(k, uHash, offset, target, data.size.toLong(), now, now)
            registerEntry(entry)
            if (totalBytes.get() > cap) {
                trimToCap((cap * 0.92).toLong())
            }
        } catch (_: Exception) {
        } finally {
            inFlightWrites.remove(k)
        }
    }

    fun pruneAndTrim() {
        ensureIndexed()
        val days = autoCleanDays
        val cap = maxBytes
        if (cap <= 0L) {
            clearAll()
            return
        }
        if (days > 0) {
            val cutoff = System.currentTimeMillis() - days.toLong() * 86_400_000L
            synchronized(evictLock) {
                val expired = entries.values.filter { it.lastAccessMs < cutoff }
                for (e in expired) {
                    removeEntryLocked(e.key)
                }
                cleanEmptyDirs()
            }
        }
        if (totalBytes.get() > cap) {
            trimToCap((cap * 0.92).toLong())
        }
    }

    fun clearAll() {
        synchronized(evictLock) {
            entries.clear()
            byUrl.clear()
            totalBytes.set(0L)
            runCatching { rootDir.deleteRecursively() }
            rootDir.mkdirs()
            initialized.set(true)
        }
    }

    private fun ensureIndexed() {
        if (initialized.get()) return
        synchronized(evictLock) {
            if (initialized.get()) return
            entries.clear()
            byUrl.clear()
            var sum = 0L
            if (!rootDir.exists()) rootDir.mkdirs()
            val dirs = rootDir.listFiles() ?: emptyArray()
            for (d in dirs) {
                if (!d.isDirectory) {
                    runCatching { d.delete() }
                    continue
                }
                val uHash = d.name
                val urlMap = byUrl.getOrPut(uHash) { ConcurrentSkipListMap() }
                val files = d.listFiles() ?: emptyArray()
                for (f in files) {
                    if (f.name == "meta.json" && f.isFile) continue
                    if (!f.isFile || !f.name.endsWith(".chk")) {
                        runCatching { f.delete() }
                        continue
                    }
                    val stem = f.name.removeSuffix(".chk")
                    val parts = stem.split('_')
                    val off = parts.getOrNull(0)?.toLongOrNull()
                    val len = parts.getOrNull(1)?.toIntOrNull()
                    val actualLen = f.length()
                    if (off == null || len == null || actualLen != len.toLong() || actualLen <= 0L) {
                        runCatching { f.delete() }
                        continue
                    }
                    val k = entryKey(uHash, off, len)
                    val lm = f.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
                    val e = Entry(k, uHash, off, f, actualLen, lm, lm)
                    entries[k] = e
                    urlMap[off] = e
                    sum += actualLen
                }
                if ((d.listFiles()?.size ?: 0) == 0) {
                    byUrl.remove(uHash)
                    runCatching { d.delete() }
                }
            }
            totalBytes.set(sum)
            initialized.set(true)
        }
    }

    private fun registerEntry(entry: Entry) {
        val prev = entries.put(entry.key, entry)
        if (prev != null) totalBytes.addAndGet(-prev.size)
        totalBytes.addAndGet(entry.size)
        byUrl.getOrPut(entry.urlHash) { ConcurrentSkipListMap() }[entry.offset] = entry
    }

    private fun trimToCap(targetBytes: Long) {
        synchronized(evictLock) {
            if (totalBytes.get() <= targetBytes) return
            val ordered = entries.values.sortedBy { it.lastAccessMs }
            for (e in ordered) {
                if (totalBytes.get() <= targetBytes) break
                removeEntryLocked(e.key)
            }
            cleanEmptyDirs()
        }
    }

    private fun removeEntry(key: String) {
        synchronized(evictLock) { removeEntryLocked(key) }
    }

    private fun removeEntryLocked(key: String) {
        val e = entries.remove(key) ?: return
        byUrl[e.urlHash]?.remove(e.offset, e)
        runCatching { e.file.delete() }
        totalBytes.set((totalBytes.get() - e.size).coerceAtLeast(0L))
    }

    private fun cleanEmptyDirs() {
        val dirs = rootDir.listFiles() ?: return
        for (d in dirs) {
            if (d.isDirectory && (d.listFiles()?.isEmpty() == true)) {
                byUrl.remove(d.name)
                runCatching { d.delete() }
            }
        }
    }

    private fun entryKey(urlHash: String, offset: Long, len: Int): String = "$urlHash:$offset:$len"

    private fun urlHash(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }
}
