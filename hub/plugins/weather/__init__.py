"""weather: Open-Meteo (no API key)."""
from __future__ import annotations

import config
import util
from registry import BasePlugin

GEO = "https://geocoding-api.open-meteo.com/v1/search"
FORECAST = "https://api.open-meteo.com/v1/forecast"

WMO = {
    0: "clear sky", 1: "mostly clear", 2: "partly cloudy", 3: "overcast", 45: "foggy", 48: "foggy",
    51: "light drizzle", 53: "drizzle", 55: "heavy drizzle", 56: "freezing drizzle", 57: "freezing drizzle",
    61: "light rain", 63: "rain", 65: "heavy rain", 66: "freezing rain", 67: "freezing rain",
    71: "light snow", 73: "snow", 75: "heavy snow", 77: "snow grains", 80: "light showers", 81: "showers",
    82: "violent showers", 85: "snow showers", 86: "heavy snow showers", 95: "thunderstorm",
    96: "thunderstorm with hail", 99: "thunderstorm with heavy hail",
}


async def geocode(name: str) -> dict | None:
    async with util.http_client() as c:
        r = await c.get(GEO, params={"name": name, "count": 1, "language": "en", "format": "json"})
    r.raise_for_status()
    res = (r.json().get("results") or [None])[0]
    return res


async def resolve_location(location: str | None) -> tuple[float, float, str]:
    if location:
        g = await geocode(location)
        if not g:
            raise ValueError(f"could not find a place called '{location}'")
        return g["latitude"], g["longitude"], g.get("name", location)
    lat, lon = config.env("HOME_LAT"), config.env("HOME_LON")
    label = config.env("HOME_LOCATION", "home")
    if lat and lon:
        return float(lat), float(lon), label
    if config.env("HOME_LOCATION"):
        g = await geocode(config.env("HOME_LOCATION"))
        if g:
            return g["latitude"], g["longitude"], g.get("name", label)
    raise ValueError("no default location configured; ask the user which city")


class Plugin(BasePlugin):
    name = "weather"
    description = "Current weather and today's forecast."
    tools = [
        {
            "name": "get_weather",
            "description": "Get current weather and today/tomorrow forecast for a place (defaults to the user's home).",
            "parameters": {
                "type": "object",
                "properties": {"location": {"type": "string", "description": "City name; omit for home."}},
            },
        }
    ]

    async def call(self, name, args, ctx):
        try:
            lat, lon, label = await resolve_location((args.get("location") or "").strip() or None)
        except ValueError as e:
            return {"error": str(e)}
        params = {
            "latitude": lat, "longitude": lon, "timezone": "auto", "forecast_days": 2,
            "current": "temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m",
            "daily": "weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max",
        }
        async with util.http_client() as c:
            r = await c.get(FORECAST, params=params)
        if r.status_code != 200:
            return {"error": f"weather service error {r.status_code}"}
        d = r.json()
        cur, daily = d["current"], d["daily"]
        desc = WMO.get(cur.get("weather_code"), "unknown conditions")
        res = {
            "location": label,
            "now": {
                "temp_c": round(cur["temperature_2m"]),
                "feels_like_c": round(cur["apparent_temperature"]),
                "humidity_pct": cur["relative_humidity_2m"],
                "wind_kmh": round(cur["wind_speed_10m"]),
                "conditions": desc,
            },
            "today": {
                "high_c": round(daily["temperature_2m_max"][0]),
                "low_c": round(daily["temperature_2m_min"][0]),
                "rain_chance_pct": daily["precipitation_probability_max"][0],
                "conditions": WMO.get(daily["weather_code"][0], "unknown"),
            },
        }
        if len(daily["time"]) > 1:
            res["tomorrow"] = {
                "high_c": round(daily["temperature_2m_max"][1]),
                "low_c": round(daily["temperature_2m_min"][1]),
                "rain_chance_pct": daily["precipitation_probability_max"][1],
                "conditions": WMO.get(daily["weather_code"][1], "unknown"),
            }
        ui = {
            "type": "text",
            "title": f"{label}: {res['now']['temp_c']}°C, {desc}",
            "subtitle": f"High {res['today']['high_c']}° / Low {res['today']['low_c']}°, "
            f"{res['today']['rain_chance_pct']}% chance of rain",
        }
        return {"result": res, "ui": ui}
