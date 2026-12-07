package dev.frizz.tablet.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/** One lrclib record. The large `lyricsfile` field is deliberately never read. */
data class LrcRecord(
    val trackName: String,
    val artistName: String,
    val albumName: String,
    val durationSec: Double?,
    val instrumental: Boolean,
    val plain: String?,
    val synced: String?,
) {
    val hasText: Boolean get() = !plain.isNullOrBlank() || !synced.isNullOrBlank()
    override fun toString(): String = "LrcRecord(${trackName.length} chars title)"     // never print lyric text
}

sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>
    /** The server answered "no such thing" (404 and other 4xx except 429). */
    data object NotFound : ApiResult<Nothing>
    /** Network failure, 429, 5xx: retry later with back-off. */
    data class Failure(val message: String) : ApiResult<Nothing>
}

interface LrcApi {
    suspend fun get(track: String, artist: String, album: String?, durationSec: Int?): ApiResult<LrcRecord>
    suspend fun search(track: String?, artist: String?, q: String?): ApiResult<List<LrcRecord>>
}

object LrcLibJson {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    fun record(o: JsonObject): LrcRecord = LrcRecord(
        trackName = o.str("trackName") ?: o.str("name").orEmpty(),
        artistName = o.str("artistName").orEmpty(),
        albumName = o.str("albumName").orEmpty(),
        durationSec = (o["duration"] as? JsonPrimitive)?.doubleOrNull,
        instrumental = (o["instrumental"] as? JsonPrimitive)?.booleanOrNull ?: false,
        plain = o.str("plainLyrics"),
        synced = o.str("syncedLyrics"),
    )

    fun parseRecord(body: String): LrcRecord? = try { (json.parseToJsonElement(body) as? JsonObject)?.let(::record) } catch (_: Exception) { null }

    fun parseList(body: String): List<LrcRecord> = try {
        (json.parseToJsonElement(body) as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::record) }
    } catch (_: Exception) { emptyList() }
}

/**
 * https://lrclib.net client. Uses its OWN OkHttp client (never the hub's: that one adds the device key) and a generic
 * User-Agent. Only track name, artist, album and duration are sent.
 */
class OkLrcApi(
    private val http: OkHttpClient = defaultHttp(),
    private val base: String = "https://lrclib.net",
) : LrcApi {
    companion object {
        const val USER_AGENT = "FrizzTablet/1.0 (lyrics display client)"
        private const val MAX_BODY = 3_000_000L
        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build()
    }

    private suspend fun fetch(path: String, params: List<Pair<String, String>>): ApiResult<String> = withContext(Dispatchers.IO) {
        try {
            val url = (base + path).toHttpUrl().newBuilder().also { b -> params.forEach { (k, v) -> b.addQueryParameter(k, v) } }.build()
            val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).header("Accept", "application/json").get().build()
            http.newCall(req).execute().use { r ->
                when {
                    r.isSuccessful -> {
                        val src = r.body?.source() ?: return@use ApiResult.NotFound
                        src.request(MAX_BODY + 1)
                        if (src.buffer.size > MAX_BODY) ApiResult.Failure("response too large")
                        else ApiResult.Ok(src.readUtf8())
                    }
                    r.code == 429 || r.code >= 500 -> ApiResult.Failure("HTTP ${r.code}")
                    else -> ApiResult.NotFound
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: IOException) { ApiResult.Failure(e.javaClass.simpleName)
        } catch (e: Exception) { ApiResult.Failure(e.javaClass.simpleName) }
    }

    override suspend fun get(track: String, artist: String, album: String?, durationSec: Int?): ApiResult<LrcRecord> {
        val p = ArrayList<Pair<String, String>>()
        p += "track_name" to track; p += "artist_name" to artist
        if (!album.isNullOrBlank()) p += "album_name" to album
        if (durationSec != null && durationSec > 0) p += "duration" to durationSec.toString()
        return when (val r = fetch("/api/get", p)) {
            is ApiResult.Ok -> LrcLibJson.parseRecord(r.value)?.let { ApiResult.Ok(it) } ?: ApiResult.NotFound
            is ApiResult.NotFound -> ApiResult.NotFound
            is ApiResult.Failure -> r
        }
    }

    override suspend fun search(track: String?, artist: String?, q: String?): ApiResult<List<LrcRecord>> {
        val p = ArrayList<Pair<String, String>>()
        if (!q.isNullOrBlank()) p += "q" to q
        else { if (!track.isNullOrBlank()) p += "track_name" to track; if (!artist.isNullOrBlank()) p += "artist_name" to artist }
        if (p.isEmpty()) return ApiResult.NotFound
        return when (val r = fetch("/api/search", p)) {
            is ApiResult.Ok -> ApiResult.Ok(LrcLibJson.parseList(r.value))
            is ApiResult.NotFound -> ApiResult.NotFound
            is ApiResult.Failure -> r
        }
    }
}
