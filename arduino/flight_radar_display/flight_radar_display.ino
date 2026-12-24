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
#include "net.h"
#include "touch.h"
#include "ota.h"

#ifndef NIGHT_BRIGHTNESS
#define NIGHT_BRIGHTNESS 60
#endif
#ifndef SLEEP_FROM
#define SLEEP_FROM  "00:00"
#define SLEEP_UNTIL "07:00"
#endif
#ifndef TIMEZONE
#define TIMEZONE "CET-1CEST,M3.5.0,M10.5.0/3"   // Germany; override in config.h
#endif

// ── State ─────────────────────────────────────────────────────────────────────
static const unsigned long WIFI_REBOOT_MS = 180000UL;  // 3 min offline -> reboot
static const unsigned long TOUCH_HOLD_MS  =  60000UL;  // a choice made by touch lasts this long
static const unsigned long PAUSE_HOLD_MS  =   8000UL;  // music screen stays this long after pausing on it
static const unsigned long FRAME_MS       =     50UL;  // 20 frames per second

enum DisplayMode { MODE_FLIGHTS, MODE_WEATHER, MODE_MUSIC, MODE_COUNT };

// loop()'s own copy of what the network task published
static NetState     state = {};
static uint32_t     seenImage = 0;

static DisplayMode  shownMode   = MODE_COUNT;   // nothing drawn yet
static bool         dirty       = true;         // redraw everything even if the mode is unchanged
static unsigned long lastFrame  = 0, lastWifiOk = 0;
static unsigned long frames     = 0, statsAt    = 0;   // for the log

// Something chosen by touch that falls back to automatic after a while.
struct Hold {
  unsigned long duration;
  bool          on;
  unsigned long since;
  void start()  { on = true; since = millis(); }
  bool active() { if (on && millis() - since >= duration) on = false; return on; }
};
static Hold         modeHold   = {TOUCH_HOLD_MS, false, 0};   // screen picked by swiping
static DisplayMode  heldMode;
static Hold         flightHold = {TOUCH_HOLD_MS, false, 0};   // flight picked by tapping its card
static char         heldIcao[8] = {};
static Hold         pauseHold  = {PAUSE_HOLD_MS, false, 0};   // time to press play again

static Hold         wakeHold   = {TOUCH_HOLD_MS, false, 0};   // full brightness after a touch
static bool         asleep     = false;

// ── Brightness ────────────────────────────────────────────────────────────────
static int parseMinutes(const char *hhmm) {
  int h = 0, m = 0;
  sscanf(hhmm, "%d:%d", &h, &m);
  return h * 60 + m;
}

static bool inSleepHours() {
  static const int from = parseMinutes(SLEEP_FROM), until = parseMinutes(SLEEP_UNTIL);
  struct tm ti;
  if (from == until || !getLocalTime(&ti, 0)) return false;
  int now = ti.tm_hour * 60 + ti.tm_min;
  return from < until ? (now >= from && now < until) : (now >= from || now < until);
}

static int wantedBrightness() {
  if (wakeHold.active()) return 255;
  // Don't switch off in the middle of a song.
  if (inSleepHours() && !(state.track.valid && state.track.is_playing)) return 0;
  uint32_t now = (uint32_t)time(nullptr);
  bool dark = state.weather.sunset != 0 && (now < state.weather.sunrise || now >= state.weather.sunset);
  return dark ? NIGHT_BRIGHTNESS : 255;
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
  char ip[40];
  snprintf(ip, sizeof(ip), "WiFi OK | %s", WiFi.localIP().toString().c_str());
  showStatus(ip);

  configTzTime(TIMEZONE, "pool.ntp.org", "time.nist.gov");
  struct tm ti;
  for (int i = 0; i < 20 && !getLocalTime(&ti, 0); i++) delay(500);

  netInit();
  otaInit();
  statsAt = millis();
  wakeHold.start();   // show something after a restart, even at night

  // Stay on the splash screen until there is something to show.
  for (t0 = millis(); millis() - t0 < 10000 && !_net.flightsVer; ) { otaLoop(); delay(20); }
}

// ── Mode selection ────────────────────────────────────────────────────────────
// Touch choice first, then: music if playing, flights if any, else weather.
static DisplayMode wantedMode() {
  if (modeHold.active()) return heldMode;
  if (state.track.valid && (state.track.is_playing || pauseHold.active())) return MODE_MUSIC;
  return state.flightCount > 0 ? MODE_FLIGHTS : MODE_WEATHER;
}

// Puts the tapped flight in the big card; the others keep their order (closest first).
static void applyHeldFlight() {
  if (!flightHold.active()) return;
  for (int i = 1; i < state.flightCount; i++) {
    if (strcmp(state.flights[i].icao24, heldIcao) != 0) continue;
    Flight picked = state.flights[i];
    for (int j = i; j > 0; j--) state.flights[j] = state.flights[j - 1];
    state.flights[0] = picked;
    return;
  }
}

// ── New data from the network task ────────────────────────────────────────────
static void syncNet() {
  NetGuard g;
  if (_net.flightsVer != state.flightsVer) {
    state.flightsVer  = _net.flightsVer;
    state.flightCount = _net.flightCount;
    state.feedOk      = _net.feedOk;
    state.flightsAt   = _net.flightsAt;
    memcpy(state.flights, _net.flights, sizeof(state.flights));
    applyHeldFlight();
    if (shownMode != MODE_MUSIC) dirty = true;
  }
  if (_net.weatherVer != state.weatherVer) {
    state.weatherVer = _net.weatherVer;
    state.weather    = _net.weather;
    if (shownMode == MODE_WEATHER) dirty = true;
  }
  if (_net.trackVer != state.trackVer && !netCommandPending()) {
    const SpotifyTrack &a = state.track, &b = _net.track;
    bool changed = a.valid != b.valid || a.is_playing != b.is_playing || strcmp(a.title, b.title) ||
                   strcmp(a.artist, b.artist) || strcmp(a.art_url, b.art_url);
    if (shownMode == MODE_MUSIC && changed) dirty = true;
    state.trackVer = _net.trackVer;
    state.track    = _net.track;
    state.trackAt  = _net.trackAt;
  }
  if (imageVersion != seenImage) {
    seenImage = imageVersion;
    if (shownMode != MODE_WEATHER) dirty = true;
  }
}

// ── Touch ─────────────────────────────────────────────────────────────────────
static void handleMusicTap(int x, int y) {
  SpotifyTrack &track = state.track;
  if (!track.valid) return;
  if (y >= MUSIC_BTN_TOP && (x < SCREEN_W / 3 || x >= SCREEN_W * 2 / 3)) {
    netSend(x < SCREEN_W / 3 ? NET_PREV : NET_NEXT);
    return;
  }
  // Show the result right away; if Spotify refuses, the next poll puts it back.
  settleProgress(track, state.trackAt);
  track.is_playing = !track.is_playing;
  netSend(track.is_playing ? NET_PLAY : NET_PAUSE);
  if (!track.is_playing) {
    pauseHold.start();
    modeHold.on = false;   // leave the music screen soon even if it was opened by swiping
  }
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
    netSend(NET_REFRESH_FLIGHTS);   // restores closest-first order
    return;
  }
  if (modeHold.on) modeHold.start();   // still being used, so keep the chosen screen

  if (shownMode == MODE_MUSIC) {
    handleMusicTap(g.x, g.y);
  } else if (shownMode == MODE_FLIGHTS) {
    int i = g.y >= COMPACT2_Y ? 2 : g.y >= COMPACT1_Y ? 1 : 0;
    if (i == 0 || i >= state.flightCount) return;
    strlcpy(heldIcao, state.flights[i].icao24, sizeof(heldIcao));
    flightHold.start();
    applyHeldFlight();
    dirty = true;
  }
}

// ── Drawing ───────────────────────────────────────────────────────────────────
static void draw(DisplayMode mode, bool full) {
  if (mode == MODE_MUSIC) {
    SpotifyTrack now = state.track;
    unsigned long at = state.trackAt;
    settleProgress(now, at);
    if (full) renderMusic(now);
    else if (now.valid) animateMusic(now);
  } else if (mode == MODE_FLIGHTS) {
    if (full) renderFlights(state.flights, state.flightCount, state.feedOk, state.flightsAt);
    else      animateFlights(state.flights, state.flightCount, state.flightsAt);
  } else {
    if (full) renderWeather(state.weather, state.feedOk, state.flightCount);
    else      animateWeather(state.weather);
  }
}

// ── Loop ──────────────────────────────────────────────────────────────────────
void loop() {
  otaLoop();
  if (displayInvalidated) { displayInvalidated = false; dirty = true; }

  // The WiFi stack reconnects by itself; reboot only if it hasn't managed to for a while.
  // Not while asleep: with the router off at night, every reboot would light up the room.
  if (WiFi.status() == WL_CONNECTED || asleep) lastWifiOk = millis();
  else if (millis() - lastWifiOk >= WIFI_REBOOT_MS) ESP.restart();

  Gesture g;
  while (touchNext(g)) {
    wakeHold.start();
    if (!asleep) handleGesture(g);   // the touch that wakes the screen does nothing else
  }
  syncNet();

  int brightness = wantedBrightness();
  if (brightness == 0 && _blLevel == 0) asleep = true;
  else if (brightness > 0) asleep = false;
  if (asleep != netAsleep) {
    netAsleep = asleep;
    Serial.printf("[display] %s\n", asleep ? "asleep" : "awake");
    if (!asleep) { backlightSet(NIGHT_BRIGHTNESS); dirty = true; }   // light up at once, then brighten
  }
  if (asleep) { statsAt = millis(); frames = 0; delay(20); return; }

  DisplayMode mode = wantedMode();
  netWantFlights = mode != MODE_MUSIC;

  if (mode != shownMode) {
    backlightFade(false);
    shownMode = mode;
    dirty = false;
    lastFrame = millis();
    draw(mode, true);
    backlightFade(true);
  } else if (dirty || millis() - lastFrame >= FRAME_MS) {
    bool full = dirty;
    dirty = false;
    lastFrame = millis();
    backlightApproach(brightness);
    draw(mode, full);
    frames++;
  }

  if (millis() - statsAt >= 60000UL) {
    Serial.printf("[stat] %.1f fps | heap %u (lowest %u) | psram %u\n", frames * 1000.0f / (millis() - statsAt),
                  ESP.getFreeHeap(), ESP.getMinFreeHeap(), ESP.getFreePsram());
    frames = 0;
    statsAt = millis();
  }
  delay(2);
}
