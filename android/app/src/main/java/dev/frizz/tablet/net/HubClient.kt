package dev.frizz.tablet.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class HubException(message: String, val code: Int = 0, val retryAfterMs: Long? = null) : IOException(message)

/** Plain HTTPS client for the Frizz hub (see CONTRACT.md). */
class HubClient(
    private val baseUrlProvider: () -> String,
    private val keyProvider: () -> String,
    val http: OkHttpClient = defaultHttp(),
) {
    private fun base(): String {
        var u = baseUrlProvider().trim().trimEnd('/')
        if (u.isEmpty()) throw HubException("Hub URL not set")
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
        // People often paste ".../api" or ".../api/health"; the hub URL must be just the origin.
        u = u.replace(Regex("(/api)(/.*)?$"), "").trimEnd('/')
        return u
    }

    private fun req(path: String) = Request.Builder()
        .url(base() + path)
        .header("X-Frizz-Key", keyProvider().trim())
        .header("Accept", "application/json")

    private suspend fun exec(request: Request, client: OkHttpClient = http): String =
        withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (resp.code == 401) throw HubException("Hub rejected the device key (401)", 401)
                    if (!resp.isSuccessful) throw HubException("Hub error ${resp.code}: ${body.take(200)}", resp.code)
                    body
                }
            } catch (e: HubException) {
                throw e
            } catch (e: IOException) {
                throw HubException("Cannot reach hub: ${e.message}")
            }
        }

    suspend fun health(): String = exec(req("/api/health").get().build())

    /** [exclude] = key_id of a Gemini key that just failed; the hub prefers any other key. */
    suspend fun getSession(exclude: String? = null): SessionInfo {
        val q = if (exclude.isNullOrBlank()) "" else "?exclude=" + java.net.URLEncoder.encode(exclude, "UTF-8")
        return HubParsing.parseSession(exec(req("/api/session$q").get().build()))
    }

    /** Tells the hub that Gemini rejected key [keyId] (quota / rate limit / invalid) so it cools that key down. */
    suspend fun reportKey(keyId: String, error: String?, code: Int, model: String? = null) {
        val body = KeyErrors.buildReportBody(keyId, error, code, model).toRequestBody("application/json".toMediaType())
        val r = Request.Builder()
            .url(base() + "/api/keys/report")
            .header("X-Frizz-Key", keyProvider().trim())
            .post(body).build()
        exec(r)
    }

    suspend fun callTool(name: String, args: JsonObject): ToolResult {
        val body = HubParsing.buildToolBody(args).toRequestBody("application/json".toMediaType())
        val r = Request.Builder()
            .url(base() + "/api/tools/" + java.net.URLEncoder.encode(name, "UTF-8"))
            .header("X-Frizz-Key", keyProvider().trim())
            .post(body).build()
        return HubParsing.parseToolResult(exec(r, toolHttp))
    }

    suspend fun events(since: Long): EventsResponse =
        HubParsing.parseEvents(exec(req("/api/events?since=$since").get().build()))

    private val toolHttp: OkHttpClient by lazy {
        http.newBuilder().readTimeout(25, TimeUnit.SECONDS).build()
    }

    companion object {
        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
