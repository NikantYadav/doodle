package dev.frizz.tablet.live

import dev.frizz.tablet.net.FrizzJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

data class FunctionCall(val id: String, val name: String, val args: JsonObject)

data class FunctionResponse(val id: String, val name: String, val response: JsonObject)

/** One parsed server frame. A single frame may carry several fields (e.g. audio + transcription). */
data class ServerMessage(
    val setupComplete: Boolean = false,
    val audio: List<ByteArray> = emptyList(),
    val text: String? = null,
    val interrupted: Boolean = false,
    val turnComplete: Boolean = false,
    val generationComplete: Boolean = false,
    val inputTranscription: String? = null,
    val outputTranscription: String? = null,
    val toolCalls: List<FunctionCall> = emptyList(),
    val cancelledToolIds: List<String> = emptyList(),
    val goAway: Boolean = false,
    val goAwayTimeLeftMs: Long? = null,
    val resumptionHandle: String? = null,
    val error: String? = null,
)

/** Pure JSON builders/parsers for the Gemini Live (BidiGenerateContent) wire protocol. */
object LiveMessages {
    const val INPUT_MIME = "audio/pcm;rate=16000"
    const val SERVER_ERROR_PREFIX = "Server error: "

    fun buildSetup(setup: JsonObject): String =
        buildJsonObject { put("setup", setup) }.toString()

    fun buildAudioChunk(pcm: ByteArray, length: Int = pcm.size): String {
        val b64 = encodeBase64(pcm, length)
        return buildJsonObject {
            putJsonObject("realtimeInput") {
                putJsonObject("audio") {
                    put("data", b64)
                    put("mimeType", INPUT_MIME)
                }
            }
        }.toString()
    }

    /** One place to change if a model family wants `clientContent` turns instead: https://ai.google.dev/api/live (realtimeInput.text). */
    fun buildText(text: String): String =
        buildJsonObject { putJsonObject("realtimeInput") { put("text", text) } }.toString()

    fun buildAudioStreamEnd(): String =
        buildJsonObject { putJsonObject("realtimeInput") { put("audioStreamEnd", true) } }.toString()

    fun buildToolResponse(responses: List<FunctionResponse>): String =
        buildJsonObject {
            putJsonObject("toolResponse") {
                putJsonArray("functionResponses") {
                    responses.forEach { r ->
                        add(buildJsonObject {
                            put("id", r.id)
                            put("name", r.name)
                            put("response", r.response)
                        })
                    }
                }
            }
        }.toString()

    fun parseServerMessage(raw: String): ServerMessage {
        val root = try {
            FrizzJson.parseToJsonElement(raw).jsonObject
        } catch (e: Exception) {
            return ServerMessage(error = "Unparseable frame: ${e.message}")
        }
        var msg = ServerMessage(setupComplete = root.containsKey("setupComplete"))
        (root["error"] as? JsonObject)?.let { e ->
            val text = listOf("code", "status", "message").mapNotNull { k -> e[k]?.jsonPrimitive?.contentOrNull }
            msg = msg.copy(error = SERVER_ERROR_PREFIX + text.joinToString(" "))
        }

        (root["serverContent"] as? JsonObject)?.let { sc ->
            val audio = mutableListOf<ByteArray>()
            val texts = StringBuilder()
            ((sc["modelTurn"] as? JsonObject)?.get("parts") as? JsonArray)?.forEach { p ->
                val po = p as? JsonObject ?: return@forEach
                val inline = (po["inlineData"] ?: po["inline_data"]) as? JsonObject
                val data = inline?.get("data")?.jsonPrimitive?.contentOrNull
                val mime = (inline?.get("mimeType") ?: inline?.get("mime_type"))?.jsonPrimitive?.contentOrNull ?: ""
                if (data != null && (mime.isEmpty() || mime.startsWith("audio/"))) audio += decodeBase64(data)
                po["text"]?.jsonPrimitive?.contentOrNull?.let { texts.append(it) }
            }
            msg = msg.copy(
                audio = audio,
                text = texts.toString().ifEmpty { null },
                interrupted = sc["interrupted"].isTrue(),
                turnComplete = sc["turnComplete"].isTrue(),
                generationComplete = sc["generationComplete"].isTrue(),
                inputTranscription = transcriptText(sc["inputTranscription"]),
                outputTranscription = transcriptText(sc["outputTranscription"]),
            )
        }

        (root["toolCall"] as? JsonObject)?.let { tc ->
            val calls = (tc["functionCalls"] as? JsonArray)?.mapNotNull { f ->
                val fo = f as? JsonObject ?: return@mapNotNull null
                val name = fo["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                FunctionCall(
                    id = fo["id"]?.jsonPrimitive?.contentOrNull ?: name,
                    name = name,
                    args = fo["args"] as? JsonObject ?: JsonObject(emptyMap()),
                )
            } ?: emptyList()
            msg = msg.copy(toolCalls = calls)
        }

        (root["toolCallCancellation"] as? JsonObject)?.let { tc ->
            msg = msg.copy(
                cancelledToolIds = (tc["ids"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    ?: emptyList()
            )
        }

        (root["goAway"] as? JsonObject)?.let { g ->
            msg = msg.copy(goAway = true, goAwayTimeLeftMs = parseDurationMs(g["timeLeft"]))
        }

        (root["sessionResumptionUpdate"] as? JsonObject)?.let { s ->
            if (s["resumable"].isTrue()) {
                msg = msg.copy(resumptionHandle = s["newHandle"]?.jsonPrimitive?.contentOrNull)
            }
        }
        return msg
    }

    /** "3.5s" / "30s" (protobuf Duration JSON) -> millis. */
    fun parseDurationMs(e: JsonElement?): Long? {
        val s = (e as? JsonPrimitive)?.contentOrNull ?: return null
        return s.removeSuffix("s").toDoubleOrNull()?.let { (it * 1000).toLong() }
    }

    private fun transcriptText(e: JsonElement?): String? =
        ((e as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull

    private fun JsonElement?.isTrue(): Boolean =
        this != null && this !is JsonNull && (this as? JsonPrimitive)?.booleanOrNull == true

    // android.util.Base64 is stubbed in JVM unit tests; java.util.Base64 is not available below API 26
    // (minSdk is 26 so java.util.Base64 is fine on-device and in tests).
    fun encodeBase64(b: ByteArray, length: Int = b.size): String =
        java.util.Base64.getEncoder().encodeToString(if (length == b.size) b else b.copyOf(length))

    fun decodeBase64(s: String): ByteArray = java.util.Base64.getMimeDecoder().decode(s)
}
