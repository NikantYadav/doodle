package dev.frizz.tablet.wake

import android.content.Context
import java.io.File

data class WakeModelInfo(val id: String, val label: String, val custom: Boolean)

class LoadedWakeModel(val id: String, val bytes: ByteArray, val manifest: WakeManifest)

/** Bundled models (assets/wakewords/<id>.tflite + <id>.json) and the one user-imported custom model. */
object WakeModels {
    const val DEFAULT = "hey_jarvis"
    /** Settings value meaning "no wake word, tap-to-talk only". */
    const val OFF = "off"
    const val CUSTOM = "custom"
    private const val ASSET_DIR = "wakewords"

    private fun customDir(ctx: Context) = File(ctx.filesDir, "wakewords")
    private fun customTflite(ctx: Context) = File(customDir(ctx), "custom.tflite")
    private fun customJson(ctx: Context) = File(customDir(ctx), "custom.json")

    fun bundled(ctx: Context): List<WakeModelInfo> {
        val names = ctx.assets.list(ASSET_DIR)?.toSet() ?: emptySet()
        return names.filter { it.endsWith(".json") && it.removeSuffix(".json") + ".tflite" in names }
            .map { it.removeSuffix(".json") }
            .sorted()
            .map { id ->
                val label = try { load(ctx, id).manifest.wakeWord } catch (_: Exception) { id }
                WakeModelInfo(id, label, false)
            }
            .sortedWith(compareBy({ it.id != DEFAULT }, { it.label }))
    }

    fun customInfo(ctx: Context): WakeModelInfo? = try {
        val m = WakeManifest.parse(customJson(ctx).readText())
        if (customTflite(ctx).length() > 0) WakeModelInfo(CUSTOM, m.wakeWord, true) else null
    } catch (_: Exception) { null }

    /** Unknown ids (e.g. the old Porcupine "JARVIS") resolve to the default. */
    fun normalizeId(id: String): String = if (id == OFF || id == CUSTOM) id else id.lowercase().takeIf { it.matches(Regex("[a-z0-9_]+")) } ?: DEFAULT

    fun load(ctx: Context, id: String): LoadedWakeModel {
        if (id == CUSTOM) {
            val t = customTflite(ctx); val j = customJson(ctx)
            if (!t.exists() || !j.exists()) throw WakeModelException("Custom wake word files not imported yet")
            return LoadedWakeModel(id, t.readBytes(), WakeManifest.parse(j.readText()))
        }
        var useId = normalizeId(id)
        if (useId == OFF) useId = DEFAULT
        return try {
            read(ctx, useId)
        } catch (e: java.io.FileNotFoundException) {
            if (useId == DEFAULT) throw WakeModelException("Bundled wake word model missing")
            read(ctx, DEFAULT)
        }
    }

    private fun read(ctx: Context, id: String): LoadedWakeModel {
        val json = ctx.assets.open("$ASSET_DIR/$id.json").use { it.readBytes() }.toString(Charsets.UTF_8)
        val bytes = ctx.assets.open("$ASSET_DIR/$id.tflite").use { it.readBytes() }
        return LoadedWakeModel(id, bytes, WakeManifest.parse(json))
    }

    /**
     * Validates (TFL3 magic, manifest, and that TFLite actually loads it with the right tensor shapes) and only then
     * replaces the current custom model. Throws [WakeModelException] with a user-readable message.
     */
    fun importCustom(ctx: Context, tflite: ByteArray, json: String): WakeManifest {
        if (!WakeManifest.looksLikeTflite(tflite)) throw WakeModelException("The .tflite file is not a TFLite model (missing TFL3 header)")
        val manifest = WakeManifest.parse(json)
        MicroWakeEngine(tflite, manifest, WakeSensitivity.cutoffU8(manifest.probabilityCutoff)).close()
        val dir = customDir(ctx).apply { mkdirs() }
        File(dir, "custom.tflite.tmp").writeBytes(tflite)
        File(dir, "custom.json.tmp").writeText(json)
        File(dir, "custom.tflite.tmp").renameTo(customTflite(ctx))
        File(dir, "custom.json.tmp").renameTo(customJson(ctx))
        return manifest
    }
}
