package dev.frizz.tablet.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class HubException(message: String, val code: Int = 0, val retryAfterMs: Long? = null) : IOException(message)

/** Plain HTTPS client for the Frizz hub (see CONTRACT.md). Every request carries the device key and, in guest mode, X-Frizz-Guest. */
class HubClient(
    private val baseUrlProvider: () -> String,
    private val keyProvider: () -> String,
    val http: OkHttpClient = defaultHttp(),
    private val guestProvider: () -> Boolean = { false },
) {
    private fun base(): String {
        var u = baseUrlProvider().trim().trimEnd('/')
        if (u.isEmpty()) throw HubException("Hub URL not set")
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
        // People often paste ".../api" or ".../api/health"; the hub URL must be just the origin.
        u = u.replace(Regex("(/api)(/.*)?$"), "").trimEnd('/')
        return u
    }

    /** The one request builder: key + guest header. */
    private fun builder(path: String): Request.Builder {
        val b = Request.Builder().url(base() + path).header("X-Frizz-Key", keyProvider().trim()).header("Accept", "application/json")
        if (guestProvider()) b.header("X-Frizz-Guest", "1")
        return b
    }

    private fun req(path: String) = builder(path)

    private fun json(body: String) = body.toRequestBody("application/json".toMediaType())

    class Reply(val body: String, val serverTiming: String?)

    private suspend fun execFull(request: Request, client: OkHttpClient = http): Reply =
        withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.code == 401) throw HubException("Hub rejected the device key (401)", 401)
                    if (!resp.isSuccessful) {
                        val ra = resp.header("Retry-After")?.trim()?.toLongOrNull()?.times(1000)
                        throw HubException("Hub error ${resp.code}: ${body.take(200)}", resp.code, ra)
                    }
                    Reply(body, resp.header("Server-Timing"))
                }
            } catch (e: HubException) {
                throw e
            } catch (e: IOException) {
                throw HubException("Cannot reach hub: ${e.message}")
            }
        }

    private suspend fun exec(request: Request, client: OkHttpClient = http): String = execFull(request, client).body

    suspend fun health(): String = exec(req("/api/health").get().build())

    /** [exclude] = key_id of a Gemini key that just failed; the hub prefers any other key. */
    suspend fun getSession(exclude: String? = null): SessionInfo {
        val q = if (exclude.isNullOrBlank()) "" else "?exclude=" + java.net.URLEncoder.encode(exclude, "UTF-8")
        val r = execFull(req("/api/session$q").get().build())
        return HubParsing.parseSession(r.body).copy(serverTiming = r.serverTiming)
    }

    /** Tells the hub that Gemini rejected key [keyId] (quota / rate limit / invalid) so it cools that key down. */
    suspend fun reportKey(keyId: String, error: String?, code: Int, model: String? = null) {
        exec(builder("/api/keys/report").post(json(KeyErrors.buildReportBody(keyId, error, code, model))).build())
    }

    suspend fun callTool(name: String, args: JsonObject): ToolResult {
        val r = builder("/api/tools/" + java.net.URLEncoder.encode(name, "UTF-8")).post(json(HubParsing.buildToolBody(args))).build()
        return HubParsing.parseToolResult(exec(r, toolHttp))
    }

    /** Names the song in [pcm] (raw PCM16 mono 16 kHz); the reply has the shape of a tool result. */
    suspend fun recognize(pcm: ByteArray): ToolResult {
        val body = pcm.toRequestBody("application/octet-stream".toMediaType())
        return HubParsing.parseToolResult(exec(builder("/api/recognize").post(body).build(), toolHttp))
    }

    /** [extra] = further query parameters, each starting with "&" (the LifeOS settings). */
    suspend fun events(since: Long, extra: String = ""): EventsResponse =
        HubParsing.parseEvents(exec(req("/api/events?since=$since$extra").get().build()))

    // ---- panels / apps -----------------------------------------------------------------------------

    suspend fun pinnedPanels(): List<Panel> {
        val o = FrizzJson.parseToJsonElement(exec(req("/api/panels").get().build())) as? JsonObject ?: return emptyList()
        return (o["pinned"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { PanelParsing.parse(it) } ?: emptyList()
    }

    suspend fun checkItem(panelId: String, section: Int, item: Int, done: Boolean) {
        val body = """{"section":$section,"item":$item,"done":$done}"""
        exec(builder("/api/panels/" + java.net.URLEncoder.encode(panelId, "UTF-8") + "/check").post(json(body)).build())
    }


    private val toolHttp: OkHttpClient by lazy { http.newBuilder().readTimeout(25, TimeUnit.SECONDS).build() }

    companion object {
        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
