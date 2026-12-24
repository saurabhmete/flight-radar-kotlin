#include "weather_fetcher.h"
#include "config.h"

#include <WiFiClientSecure.h>
#include <HTTPClient.h>
#include <ArduinoJson.h>
#include <math.h>
#include <time.h>

// Moon phase 0.0=new 0.25=first quarter 0.5=full 0.75=last quarter
// Reference new moon: 2000-01-06 18:14 UTC (unix 947182440)
static float _moonPhase() {
  time_t now = time(nullptr);
  if (now < 946684800L) return 0.0f;  // NTP not synced yet
  float elapsed = (float)(now - 947182440L);
  float phase = fmodf(elapsed, 2551443.0f) / 2551443.0f;
  return (phase < 0) ? phase + 1.0f : phase;
}

static WeatherIcon _icon(int code) {
  if (code < 0)                              return WEATHER_UNKNOWN;
  if (code <= 1)                             return WEATHER_CLEAR;
  if (code == 2)                             return WEATHER_PARTLY;
  if (code == 3)                             return WEATHER_CLOUDY;
  if (code == 45 || code == 48)             return WEATHER_FOG;
  if (code >= 51 && code <= 57)             return WEATHER_DRIZZLE;
  if ((code >= 61 && code <= 67) ||
      (code >= 80 && code <= 82))           return WEATHER_RAIN;
  if ((code >= 71 && code <= 77) ||
      (code >= 85 && code <= 86))           return WEATHER_SNOW;
  if (code >= 95)                           return WEATHER_STORM;
  return WEATHER_UNKNOWN;
}

static const char* _condition(int code) {
  if (code == 0)                return "Clear Sky";
  if (code == 1)                return "Mainly Clear";
  if (code == 2)                return "Partly Cloudy";
  if (code == 3)                return "Overcast";
  if (code == 45 || code == 48) return "Foggy";
  if (code >= 51 && code <= 55) return "Drizzle";
  if (code == 56 || code == 57) return "Freezing Drizzle";
  if (code >= 61 && code <= 65) return "Rain";
  if (code == 66 || code == 67) return "Freezing Rain";
  if (code >= 71 && code <= 77) return "Snow";
  if (code >= 80 && code <= 82) return "Rain Showers";
  if (code >= 85 && code <= 86) return "Snow Showers";
  if (code >= 95)               return "Thunderstorm";
  return "Unknown";
}

static uint32_t _todayAt(const char *hhmm) {
  int h, m;
  struct tm ti;
  time_t now = time(nullptr);
  if (!hhmm || sscanf(hhmm, "%d:%d", &h, &m) != 2 || now < 946684800L) return 0;
  localtime_r(&now, &ti);
  ti.tm_hour = h; ti.tm_min = m; ti.tm_sec = 0; ti.tm_isdst = -1;
  return (uint32_t)mktime(&ti);
}

// The backend combines the forecast with rain radar, so it is preferred.
static bool _fetchFromBackend(Weather &out) {
  HTTPClient http;
  http.begin(String(API_HOST) + "/api/weather");
  http.setTimeout(8000);
  int code = http.GET();
  if (code != 200) {
    Serial.printf("[weather] backend HTTP %d\n", code);
    http.end();
    return false;
  }
  String payload = http.getString();
  http.end();

  JsonDocument doc;
  if (deserializeJson(doc, payload) || !doc["hint"].is<const char *>()) return false;  // older backend

  out.temp_c     = doc["temperature_c"] | 0.0f;
  out.feels_c    = doc["feels_like_c"]  | 0.0f;
  out.humidity   = doc["humidity"]      | 0;
  out.wind_kmh   = (uint8_t)min(255.0f, doc["wind_kmh"] | 0.0f);
  out.code       = doc["code"]          | 0;
  out.is_night   = !(doc["is_day"]      | true);
  out.icon       = _icon(out.code);
  strlcpy(out.condition, _condition(out.code), sizeof(out.condition));
  strlcpy(out.hint, doc["hint"] | "", sizeof(out.hint));
  out.moon_phase = doc["moon_phase"]    | 0.0f;
  out.sunrise    = _todayAt(doc["sunrise"] | "");
  out.sunset     = _todayAt(doc["sunset"]  | "");

  out.hour_count = 0;
  for (JsonObject h : doc["hourly"].as<JsonArray>()) {
    if (out.hour_count >= FORECAST_HOURS) break;
    HourForecast &f = out.hours[out.hour_count++];
    f.hour     = atoi(h["time"] | "0");
    f.temp_c   = (int8_t)roundf(h["temperature_c"] | 0.0f);
    f.rain_pct = h["rain_pct"] | 0;
    f.icon     = _icon(h["code"] | -1);
    f.is_night = !(h["is_day"] | true);
  }
  out.from_backend = true;
  out.valid        = true;
  Serial.printf("[weather] backend: %.1fC %s, radar %.1f mm/h, hint \"%s\"\n",
                out.temp_c, out.condition, doc["rain_mm_h"] | -1.0f, out.hint);
  return true;
}

static bool _fetchDirect(Weather &out);

bool fetchWeather(Weather &out) {
  return _fetchFromBackend(out) || _fetchDirect(out);
}

static bool _fetchDirect(Weather &out) {
  char url[448];
  snprintf(url, sizeof(url),
    "https://api.open-meteo.com/v1/forecast"
    "?latitude=%.4f&longitude=%.4f"
    "&current=temperature_2m,apparent_temperature,relative_humidity_2m,"
    "wind_speed_10m,weather_code,is_day"
    "&hourly=temperature_2m,weather_code,precipitation_probability,is_day"
    "&daily=sunrise,sunset&forecast_days=1&forecast_hours=7"
    "&wind_speed_unit=kmh&timezone=auto&timeformat=unixtime",
    (double)OBSERVER_LAT, (double)OBSERVER_LON);

  Serial.println("[weather] GET " + String(url));

  WiFiClientSecure client;
  client.setInsecure();   // home network — skip cert verification

  HTTPClient http;
  http.begin(client, url);
  http.setTimeout(4000);

  int code = http.GET();
  if (code != 200) {
    Serial.printf("[weather] HTTP %d\n", code);
    http.end();
    return false;
  }

  String payload = http.getString();
  http.end();

  JsonDocument doc;
  DeserializationError err = deserializeJson(doc, payload);

  if (err) {
    Serial.printf("[weather] JSON error: %s\n", err.c_str());
    return false;
  }

  JsonObject cur = doc["current"];
  out.temp_c    = cur["temperature_2m"]        | 0.0f;
  out.feels_c   = cur["apparent_temperature"]   | 0.0f;
  out.humidity  = cur["relative_humidity_2m"]   | 0;
  out.wind_kmh  = (uint8_t)(cur["wind_speed_10m"].as<float>());
  out.code      = cur["weather_code"]           | 0;
  out.is_night  = (cur["is_day"] | 1) == 0;
  out.icon      = _icon(out.code);
  strncpy(out.condition, _condition(out.code), sizeof(out.condition) - 1);
  out.condition[sizeof(out.condition) - 1] = 0;
  out.moon_phase = _moonPhase();

  out.sunrise = doc["daily"]["sunrise"][0] | 0u;
  out.sunset  = doc["daily"]["sunset"][0]  | 0u;

  // Entry 0 is the current hour, which the screen already shows.
  JsonObject h = doc["hourly"];
  out.hour_count = 0;
  for (size_t i = 1; i < h["time"].size() && out.hour_count < FORECAST_HOURS; i++) {
    HourForecast &f = out.hours[out.hour_count++];
    time_t at = h["time"][i] | 0u;
    struct tm ti;
    localtime_r(&at, &ti);
    f.hour     = ti.tm_hour;
    f.temp_c   = (int8_t)roundf(h["temperature_2m"][i] | 0.0f);
    f.rain_pct = h["precipitation_probability"][i] | 0;
    f.icon     = _icon(h["weather_code"][i] | -1);
    f.is_night = (h["is_day"][i] | 1) == 0;
  }
  out.valid     = true;
  out.from_backend = false;
  out.hint[0]   = 0;

  Serial.printf("[weather] %.1fC feels %.1fC  wind %dkm/h  hum %d%%  code %d (%s)  night=%d  moon=%.2f\n",
                out.temp_c, out.feels_c, out.wind_kmh, out.humidity,
                out.code, out.condition, out.is_night, out.moon_phase);
  return true;
}
