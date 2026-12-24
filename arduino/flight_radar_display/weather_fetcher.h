#pragma once
#include <Arduino.h>

enum WeatherIcon {
  WEATHER_CLEAR,    // WMO 0,1 — clear / mainly clear
  WEATHER_PARTLY,   // WMO 2   — partly cloudy
  WEATHER_CLOUDY,   // WMO 3   — overcast
  WEATHER_FOG,      // WMO 45,48
  WEATHER_DRIZZLE,  // WMO 51-55
  WEATHER_RAIN,     // WMO 61-65, 80-82
  WEATHER_SNOW,     // WMO 71-77, 85-86
  WEATHER_STORM,    // WMO 95, 96, 99
  WEATHER_UNKNOWN
};

#define FORECAST_HOURS 6

struct HourForecast {
  uint8_t     hour;       // local time, 0-23
  int8_t      temp_c;
  uint8_t     rain_pct;   // chance of precipitation
  WeatherIcon icon;
  bool        is_night;
};

struct Weather {
  float       temp_c;
  float       feels_c;
  uint8_t     humidity;   // %
  uint8_t     wind_kmh;
  int         code;       // raw WMO code
  WeatherIcon icon;
  char        condition[28];
  bool        is_night;   // true when sun is below horizon
  float       moon_phase; // 0.0=new moon 0.25=first quarter 0.5=full 0.75=last quarter
  HourForecast hours[FORECAST_HOURS];   // starting with the next full hour
  uint8_t     hour_count;
  uint32_t    sunrise, sunset;          // unix time, today; 0 = unknown
  char        hint[40];                 // from the backend, e.g. "Rain in 20 min"
  bool        from_backend;             // radar-corrected; hint is authoritative even if empty
  bool        valid;
};

bool fetchWeather(Weather &out);
