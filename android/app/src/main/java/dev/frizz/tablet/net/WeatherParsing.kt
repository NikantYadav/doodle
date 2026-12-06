package dev.frizz.tablet.net

import dev.frizz.tablet.service.Weather
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.contentOrNull
import kotlin.math.roundToInt

/** Parses the result object of the hub tool get_weather ({location, now:{temp_c, conditions}, today:{high_c, low_c}}). */
object WeatherParsing {
    fun parse(result: JsonObject?, now: Long): Weather? {
        result ?: return null
        val cur = result["now"] as? JsonObject ?: return null
        val temp = num(cur["temp_c"]) ?: return null
        val today = result["today"] as? JsonObject
        return Weather(
            tempC = temp,
            condition = (cur["conditions"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            highC = today?.let { num(it["high_c"]) },
            lowC = today?.let { num(it["low_c"]) },
            location = (result["location"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            fetchedAt = now,
        )
    }

    private fun num(e: kotlinx.serialization.json.JsonElement?): Int? =
        (e as? JsonPrimitive)?.doubleOrNull?.roundToInt()

    enum class Kind { CLEAR, PARTLY, CLOUDY, FOG, RAIN, SNOW, STORM }

    /** Maps the hub's condition text ("light rain", "partly cloudy", ...) to an icon kind. */
    fun kind(condition: String): Kind {
        val c = condition.lowercase()
        return when {
            "thunder" in c -> Kind.STORM
            "snow" in c -> Kind.SNOW
            "rain" in c || "drizzle" in c || "shower" in c -> Kind.RAIN
            "fog" in c -> Kind.FOG
            "partly" in c || "mostly clear" in c -> Kind.PARTLY
            "overcast" in c || "cloud" in c -> Kind.CLOUDY
            else -> Kind.CLEAR
        }
    }
}
