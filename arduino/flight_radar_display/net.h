#pragma once

#include <Arduino.h>
#include "config.h"
#include "display.h"
#include "flight_fetcher.h"
#include "weather_fetcher.h"
#include "spotify_fetcher.h"

// All network traffic runs in its own task on core 0, so loop() on core 1 can animate and
// react to touch without ever waiting for a server. Results are handed over by copy.

enum NetCommand : uint8_t { NET_PLAY, NET_PAUSE, NET_NEXT, NET_PREV, NET_REFRESH_FLIGHTS };

struct NetState {
  Flight        flights[MAX_FLIGHTS];
  int           flightCount;
  bool          feedOk;
  unsigned long flightsAt;      // millis() when the positions were received
  uint32_t      flightsVer;     // the *Ver counters change whenever new data is published
  Weather       weather;
  uint32_t      weatherVer;
  SpotifyTrack  track;
  unsigned long trackAt;        // millis() when track.progress_ms was correct
  uint32_t      trackVer;
};

static NetState          _net = {};
static SemaphoreHandle_t _netLock;
static QueueHandle_t     _netCmds;
static volatile bool     netPaused      = false;   // during a wireless update
static volatile bool     netWantFlights = true;
static volatile bool     netAsleep      = false;   // display is off: nothing to fetch for
static volatile uint32_t _netCmdsDone   = 0;
static uint32_t          _netCmdsSent   = 0;       // loop() only

static const unsigned long WEATHER_TTL_MS   = 600000UL;  // 10 min
static const unsigned long WEATHER_LAN_MS   =  60000UL;  // backend: cheap, and "rain in 10 min" must stay true
static const unsigned long WEATHER_RETRY_MS =  15000UL;
static const unsigned long SPOTIFY_POLL_MS  =   5000UL;
static const unsigned long FEED_GRACE_MS    =  60000UL;  // keep the last flights this long on errors
static const unsigned long SPOTIFY_GRACE_MS =  60000UL;  // same for the current track

struct NetGuard {
  NetGuard()  { xSemaphoreTake(_netLock, portMAX_DELAY); }
  ~NetGuard() { xSemaphoreGive(_netLock); }
};

// Bring progress_ms up to date; call before changing is_playing.
inline void settleProgress(SpotifyTrack &t, unsigned long &at) {
  unsigned long now = millis();
  if (t.is_playing) t.progress_ms = min(t.progress_ms + (uint32_t)(now - at), t.duration_ms);
  at = now;
}

// ── loop() side ───────────────────────────────────────────────────────────────
inline void netSend(NetCommand c) {
  if (xQueueSend(_netCmds, &c, 0) == pdTRUE) _netCmdsSent++;
}

// While a playback command is on its way, published track data may predate it.
inline bool netCommandPending() { return _netCmdsDone != _netCmdsSent; }

// ── Task side ─────────────────────────────────────────────────────────────────
static unsigned long _spotifyNext = 0, _flightsNext = 0, _weatherNext = 0;

static bool _reached(unsigned long t) { return (long)(millis() - t) >= 0; }

static void _netSpotify() {
  static SpotifyTrack t = {};
  static unsigned long lastOk = 0;
  bool ok = fetchNowPlaying(t);
  _spotifyNext = millis() + SPOTIFY_POLL_MS;
  if (ok) lastOk = millis();
  else if (millis() - lastOk < SPOTIFY_GRACE_MS) return;
  else t.valid = false;

  NetGuard g;
  _net.track = t;
  _net.trackAt = millis();
  _net.trackVer++;
}

static void _netFlights() {
  static Flight fresh[MAX_FLIGHTS];
  static unsigned long lastOk = 0;
  static bool everOk = false;
  int count = fetchFlights(fresh, MAX_FLIGHTS);
  _flightsNext = millis() + FETCH_INTERVAL_MS;
  if (count >= 0) { lastOk = millis(); everOk = true; }
  else if (everOk && millis() - lastOk < FEED_GRACE_MS) return;   // brief hiccup

  NetGuard g;
  _net.feedOk = count >= 0;
  _net.flightCount = max(count, 0);
  if (count > 0) memcpy(_net.flights, fresh, sizeof(fresh));
  _net.flightsAt = millis();
  _net.flightsVer++;
}

static void _netWeather() {
  static Weather w = {};
  bool ok = fetchWeather(w);
  _weatherNext = millis() + (!ok ? WEATHER_RETRY_MS : w.from_backend ? WEATHER_LAN_MS : WEATHER_TTL_MS);
  if (!ok) return;
  NetGuard g;
  _net.weather = w;
  _net.weatherVer++;
}

static void _netCommand(NetCommand c) {
  if (c == NET_REFRESH_FLIGHTS) { _flightsNext = millis(); return; }

  bool ok = c == NET_PLAY ? spotifyPlay() : c == NET_PAUSE ? spotifyPause()
          : c == NET_NEXT ? spotifyNext() : spotifyPrev();
  if (!ok) {
    _spotifyNext = millis();                 // show what Spotify is really doing
  } else if (c == NET_PLAY || c == NET_PAUSE) {
    _spotifyNext = millis() + SPOTIFY_POLL_MS;   // polling at once could report the old state
    NetGuard g;
    settleProgress(_net.track, _net.trackAt);
    _net.track.is_playing = c == NET_PLAY;
    _net.trackVer++;
  } else {
    _spotifyNext = millis() + 700;           // give Spotify a moment to switch
  }
}

static void _netTask(void *) {
  for (;;) {
    NetCommand c;
    // Sleeps here when idle; a touch command wakes it immediately.
    if (xQueueReceive(_netCmds, &c, pdMS_TO_TICKS(50)) == pdTRUE) {
      _netCommand(c);
      _netCmdsDone = _netCmdsDone + 1;
      continue;
    }
    if (netPaused || netAsleep || WiFi.status() != WL_CONNECTED) continue;
    if (imageLoadPending())                          imageLoad();
    else if (_reached(_spotifyNext))                 _netSpotify();
    else if (netWantFlights && _reached(_flightsNext)) _netFlights();
    else if (_reached(_weatherNext))                 _netWeather();   // also needed for sunset
  }
}

inline void netInit() {
  _netLock = xSemaphoreCreateMutex();
  _netCmds = xQueueCreate(8, sizeof(NetCommand));
  xTaskCreatePinnedToCore(_netTask, "net", 16384, nullptr, 1, nullptr, 0);
}
