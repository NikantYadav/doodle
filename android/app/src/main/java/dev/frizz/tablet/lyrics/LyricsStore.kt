package dev.frizz.tablet.lyrics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest

enum class CacheKind { SYNCED, PLAIN, INSTRUMENTAL, MISS }

/** [synced] holds the raw LRC text, [plain] the plain text. */
data class CacheEntry(val kind: CacheKind, val savedAt: Long, val synced: String? = null, val plain: String? = null) {
    override fun toString(): String = "CacheEntry($kind)"
}

/** Storage behind the lyrics cache (a directory on the device, a map in tests). */
interface LyricsStore {
    fun read(key: String): CacheEntry?
    fun write(key: String, e: CacheEntry)
}

class MemoryLyricsStore : LyricsStore {
    val map = HashMap<String, CacheEntry>()
    override fun read(key: String) = map[key]
    override fun write(key: String, e: CacheEntry) { map[key] = e }
}

/** Small on-disk cache in the app's cache directory: one JSON file per song, oldest files pruned beyond [maxFiles]. */
class FileLyricsStore(private val dir: File, private val maxFiles: Int = 150) : LyricsStore {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private fun file(key: String): File {
        val h = MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, "$h.json")
    }

    override fun read(key: String): CacheEntry? = try {
        val f = file(key)
        if (!f.isFile) null else {
            val o = json.parseToJsonElement(f.readText()) as? JsonObject ?: return null
            CacheEntry(
                kind = runCatching { CacheKind.valueOf((o["k"] as JsonPrimitive).content) }.getOrNull() ?: return null,
                savedAt = (o["t"] as? JsonPrimitive)?.longOrNull ?: 0L,
                synced = (o["s"] as? JsonPrimitive)?.contentOrNull, plain = (o["p"] as? JsonPrimitive)?.contentOrNull,
            ).also { f.setLastModified(System.currentTimeMillis()) }
        }
    } catch (_: Exception) { null }

    override fun write(key: String, e: CacheEntry) {
        try {
            dir.mkdirs()
            val o = buildJsonObject {
                put("k", e.kind.name); put("t", e.savedAt)
                e.synced?.let { put("s", it) }; e.plain?.let { put("p", it) }
            }
            val f = file(key)
            val tmp = File(dir, f.name + ".tmp")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
            val all = dir.listFiles { x -> x.name.endsWith(".json") } ?: return
            if (all.size > maxFiles) all.sortedBy { it.lastModified() }.take(all.size - maxFiles).forEach { it.delete() }
        } catch (_: Exception) {}
    }

    fun clear() { dir.listFiles()?.forEach { it.delete() } }
}
