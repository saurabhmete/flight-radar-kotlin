/**
 * Flight Radar Display for JC3248W535C (ESP32-S3, 3.5" 320x480 QSPI IPS)
 *
 * Board:  ESP32S3 Dev Module
 * PSRAM:  OPI PSRAM (enabled)
 * Flash Size: 4MB
 * Partition Scheme: Minimal SPIFFS (1.9MB APP with OTA/128KB SPIFFS)
 * USB CDC on Boot: Enabled
 *
 * Libraries required (Library Manager):
 *   - Arduino_GFX  by moononournation  >= 1.5.0
 *   - ArduinoJson  by Benoit Blanchon  >= 7.x
 *   - JPEGDEC      by Larry Bank
 */

#include "config.h"
#include "display.h"
#include "wifi_client.h"
#include "flight_fetcher.h"
#include "weather_fetcher.h"
#include "spotify_fetcher.h"
#include "touch.h"
#include "ota.h"

#ifndef TIMEZONE
#define TIMEZONE "CET-1CEST,M3.5.0,M10.5.0/3"   // Germany; override in config.h
#endif

// ── State ─────────────────────────────────────────────────────────────────────
static const unsigned long WEATHER_TTL_MS     = 600000UL;  // 10 min
static const unsigned long WEATHER_RETRY_MS   =  15000UL;
static const unsigned long SPOTIFY_POLL_MS    =   5000UL;
static const unsigned long PROGRESS_RENDER_MS =   1000UL;
static const unsigned long FEED_GRACE_MS      =  60000UL;  // keep the last flights this long on errors
static const unsigned long SPOTIFY_GRACE_MS   =  60000UL;  // same for the music screen
static const unsigned long WIFI_REBOOT_MS     = 180000UL;  // 3 min offline -> reboot
static const unsigned long TOUCH_HOLD_MS      =  60000UL;  // a choice made by touch lasts this long

enum DisplayMode { MODE_FLIGHTS, MODE_WEATHER, MODE_MUSIC, MODE_COUNT };

static Flight       flights[MAX_FLIGHTS];
static int          flightCount = 0;
static bool         feedOk      = false;
static Weather      weather     = {};
static SpotifyTrack track       = {};

static DisplayMode  shownMode   = MODE_COUNT;   // nothing drawn yet
static bool         dirty       = true;         // redraw even if the mode is unchanged

static unsigned long lastFlightFetch, lastFlightOk, lastWeatherTry, lastWeatherOk;
static unsigned long lastSpotifyFetch, lastSpotifyOk, lastProgress, lastWifiOk;

// Something chosen by touch that falls back to automatic after TOUCH_HOLD_MS.
struct Hold {
  bool          on = false;
  unsigned long since = 0;
  void start()  { on = true; since = millis(); }
  bool active() { if (on && millis() - since >= TOUCH_HOLD_MS) on = false; return on; }
};
static Hold         modeHold;                   // screen picked by swiping
static DisplayMode  heldMode;
static Hold         flightHold;                 // flight picked by tapping its card
static char         heldIcao[8] = {};
static Hold         pauseHold;                  // stay on the music screen after pausing there

// 0 means "never", so the first call is always due.
static bool due(unsigned long last, unsigned long every) {
  return last == 0 || millis() - last >= every;
}

// ── Setup ─────────────────────────────────────────────────────────────────────
void setup() {
  Serial.begin(115200);
  unsigned long t0 = millis();
  while (!Serial && millis() - t0 < 3000) delay(10);
  delay(200);

  Serial.println("[boot] starting...");
  displayInit();
  showSplash();
  touchInit();

  wifiConnect(WIFI_SSID, WIFI_PASSWORD);
  lastWifiOk = millis();
  otaInit();
  char ip[40];
  snprintf(ip, sizeof(ip), "WiFi OK | %s", WiFi.localIP().toString().c_str());
  showStatus(ip);

  configTzTime(TIMEZONE, "pool.ntp.org", "time.nist.gov");
  struct tm ti;
  for (int i = 0; i < 20 && !getLocalTime(&ti, 0); i++) delay(500);

  spotifyRefreshToken();
}

// ── Mode selection ────────────────────────────────────────────────────────────
// Touch choice first, then: music if playing, flights if any, else weather.
static DisplayMode wantedMode() {
  if (modeHold.active()) return heldMode;
  if (track.valid && (track.is_playing || pauseHold.active())) return MODE_MUSIC;
  return flightCount > 0 ? MODE_FLIGHTS : MODE_WEATHER;
}

// Puts the tapped flight in the big card; the others keep their order (closest first).
static void applyHeldFlight() {
  if (!flightHold.active()) return;
  for (int i = 1; i < flightCount; i++) {
    if (strcmp(flights[i].icao24, heldIcao) != 0) continue;
    Flight picked = flights[i];
    for (int j = i; j > 0; j--) flights[j] = flights[j - 1];
    flights[0] = picked;
    return;
  }
}

// ── Touch ─────────────────────────────────────────────────────────────────────
static void handleMusicTap(int x, int y) {
  if (!track.valid) return;
  bool onButtons = y >= MUSIC_BTN_TOP;
  if (onButtons && (x < SCREEN_W / 3 || x >= SCREEN_W * 2 / 3)) {
    bool ok = x < SCREEN_W / 3 ? spotifyPrev() : spotifyNext();
    // Give Spotify a moment to switch, then poll instead of waiting the full interval.
    if (ok) lastSpotifyFetch = millis() - SPOTIFY_POLL_MS + 700;
    return;
  }
  bool ok = track.is_playing ? spotifyPause() : spotifyPlay();
  if (!ok) return;
  track.is_playing = !track.is_playing;
  if (!track.is_playing) pauseHold.start();
  lastSpotifyFetch = millis();   // an immediate poll could still report the old state
  lastProgress     = millis();
  dirty = true;
}

static void handleGesture(const Gesture &g) {
  if (g.type != GESTURE_TAP) {
    int step = g.type == GESTURE_SWIPE_LEFT ? 1 : MODE_COUNT - 1;
    heldMode = (DisplayMode)((shownMode % MODE_COUNT + step) % MODE_COUNT);
    modeHold.start();
    return;
  }
  if (g.y < HEADER_H) {          // header: back to automatic
    modeHold.on = flightHold.on = pauseHold.on = false;
    lastFlightFetch = 0;         // refetch restores closest-first order
    return;
  }
  if (modeHold.on) modeHold.start();   // still being used, so keep the chosen screen

  if (shownMode == MODE_MUSIC) {
    handleMusicTap(g.x, g.y);
  } else if (shownMode == MODE_FLIGHTS) {
    int i = g.y >= COMPACT2_Y ? 2 : g.y >= COMPACT1_Y ? 1 : 0;
    if (i == 0 || i >= flightCount) return;
    strlcpy(heldIcao, flights[i].icao24, sizeof(heldIcao));
    flightHold.start();
    applyHeldFlight();
    dirty = true;
  }
}

// ── Polling ───────────────────────────────────────────────────────────────────
static void pollSpotify() {
  char oldTitle[sizeof(track.title)], oldArtist[sizeof(track.artist)];
  strcpy(oldTitle, track.title);
  strcpy(oldArtist, track.artist);
  bool wasPlaying = track.is_playing, wasValid = track.valid;

  if (fetchNowPlaying(track)) lastSpotifyOk = millis();
  else if (millis() - lastSpotifyOk >= SPOTIFY_GRACE_MS) track.valid = false;

  lastSpotifyFetch = lastProgress = millis();
  if (shownMode == MODE_MUSIC &&
      (strcmp(oldTitle, track.title) || strcmp(oldArtist, track.artist) ||
       wasPlaying != track.is_playing || wasValid != track.valid)) dirty = true;
}

static void pollFlights() {
  static Flight fresh[MAX_FLIGHTS];
  int count = fetchFlights(fresh, MAX_FLIGHTS);
  lastFlightFetch = millis();

  if (count >= 0) {
    lastFlightOk = millis();
    feedOk = true;
    flightCount = count;
    memcpy(flights, fresh, sizeof(flights));
    applyHeldFlight();
  } else if (feedOk && millis() - lastFlightOk < FEED_GRACE_MS) {
    return;                      // brief hiccup: leave the screen as it is
  } else {
    feedOk = false;
    flightCount = 0;
  }
  if (shownMode != MODE_MUSIC) dirty = true;
}

static void pollWeather() {
  lastWeatherTry = millis();
  if (!fetchWeather(weather)) return;
  lastWeatherOk = millis();
  dirty = true;
}

// ── Loop ──────────────────────────────────────────────────────────────────────
void loop() {
  otaLoop();
  if (displayInvalidated) { displayInvalidated = false; dirty = true; }

  // The WiFi stack reconnects by itself; reboot only if it hasn't managed to for a while.
  if (WiFi.status() == WL_CONNECTED) lastWifiOk = millis();
  else if (millis() - lastWifiOk >= WIFI_REBOOT_MS) ESP.restart();

  // Respond to touch before starting anything that may block.
  Gesture g;
  bool touched = touchNext(g);
  if (touched) handleGesture(g);

  if (!touched) {
    if (due(lastSpotifyFetch, SPOTIFY_POLL_MS)) pollSpotify();
    if (wantedMode() != MODE_MUSIC && due(lastFlightFetch, FETCH_INTERVAL_MS)) pollFlights();
    if (wantedMode() == MODE_WEATHER && due(lastWeatherOk, WEATHER_TTL_MS) &&
        due(lastWeatherTry, WEATHER_RETRY_MS)) pollWeather();
  }

  DisplayMode mode = wantedMode();
  if (mode != shownMode || dirty) {
    shownMode = mode;
    dirty = false;
    switch (mode) {
      case MODE_MUSIC:   renderMusic(track);                      break;
      case MODE_FLIGHTS: renderFlights(flights, flightCount, feedOk); break;
      default:           renderWeather(weather, feedOk, flightCount); break;
    }
  } else if (mode == MODE_MUSIC && track.valid && track.is_playing &&
             millis() - lastProgress >= PROGRESS_RENDER_MS) {
    track.progress_ms = min(track.progress_ms + (uint32_t)(millis() - lastProgress), track.duration_ms);
    lastProgress = millis();
    renderMusicProgress(track);
  }
  delay(5);
}
