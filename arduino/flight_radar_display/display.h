#pragma once

#include <Arduino_GFX_Library.h>
#include <JPEGDEC.h>
#include <WiFi.h>
#include <HTTPClient.h>
#include <WiFiClientSecure.h>
#include <math.h>
#include "config.h"
#include "flight_fetcher.h"
#include "weather_fetcher.h"
#include "spotify_fetcher.h"

// ── Colours (RGB565, matching web: #000 bg / #f0a020 amber / #111 surface) ──
#define C_BG      0x0000   // #000000  background
#define C_SURFACE 0x1082   // #111111  card surface
#define C_BORDER  0x2104   // #1c1c1c  card border / separator
#define C_ACCENT  0xF504   // #f0a020  amber  (callsign, route codes)
#define C_TEXT    0xE71C   // #e2e2e2  primary text
#define C_DIM2    0x5ACB   // #5a5a5a  secondary text
#define C_DIM3    0x8C11   // #8a8a8a  tertiary text / aircraft type

// ── Weather colours ──────────────────────────────────────────────────────────
#define C_CLOUD   0xCE79   // #CCCCCC  cloud body
#define C_RAIN    0x4C96   // #4A90B0  rain drops
#define C_SNOW    0xE71C   // #E2E2E2  snow (reuses C_TEXT)
#define C_FOG     0x7BEF   // #787878  fog bars
#define C_STORM   0x4208   // #404040  storm cloud

// ── Layout ───────────────────────────────────────────────────────────────────
#define HEADER_H     60
#define CARD_X        4
#define CARD_W      312    // SCREEN_W - 2*CARD_X
#define CARD_PAD     10
#define CARD_R        6
#define GAP           4
#define IMAGE_H      108   // aircraft photo height inside primary card
#define PRIMARY_Y   (HEADER_H + GAP)
#define PRIMARY_H   214
#define COMPACT1_Y  (PRIMARY_Y + PRIMARY_H + GAP)
#define COMPACT_H    96
#define COMPACT2_Y  (COMPACT1_Y + COMPACT_H + GAP)
// Total: 60+4+214+4+96+4+96 = 478 ✓

// ── Hardware ─────────────────────────────────────────────────────────────────
// AXS15231B QSPI displays REQUIRE a canvas (frame buffer in PSRAM).
// Direct pixel writes to the display bus don't work — you must flush().
static Arduino_DataBus *_bus     = nullptr;
static Arduino_GFX     *_display = nullptr;
static Arduino_Canvas  *_gfx     = nullptr;

static SemaphoreHandle_t _imgLock = nullptr;

static int _blLevel = 255;   // 0 = off, 255 = full

inline void backlightSet(int level) {
  _blLevel = level;
  ledcWrite(LCD_BL, level);
}

// Move a little towards the target; called once per frame for a smooth change (~1.5 s).
inline void backlightApproach(int target) {
  if (_blLevel != target) backlightSet(_blLevel + constrain(target - _blLevel, -8, 8));
}

// Quick fade out or back in to the current level, used when switching screens.
inline void backlightFade(bool on) {
  for (int i = 1; i <= 16; i++) {
    ledcWrite(LCD_BL, _blLevel * (on ? i : 16 - i) / 16);
    delay(on ? 9 : 5);
  }
}

inline void displayInit() {
  if (!psramFound()) {
    Serial.println("[display] ERROR: PSRAM not found — canvas needs PSRAM. Check board settings.");
  }

  ledcAttach(LCD_BL, 5000, 8);
  ledcWrite(LCD_BL, 255);
  _imgLock = xSemaphoreCreateMutex();

  _bus     = new Arduino_ESP32QSPI(LCD_CS, LCD_CLK, LCD_D0, LCD_D1, LCD_D2, LCD_D3);
  _display = new Arduino_AXS15231B(_bus, GFX_NOT_DEFINED, 0, false, SCREEN_W, SCREEN_H);
  _gfx     = new Arduino_Canvas(SCREEN_W, SCREEN_H, _display, 0, 0, 0);

  if (!_gfx->begin(40000000UL)) {
    Serial.println("[display] begin() failed");
  }

  _gfx->fillScreen(C_BG);
  _gfx->flush();
}

// Set when something else drew over the screen and loop() has to repaint it.
static bool displayInvalidated = false;

// ── JPEG image loader ─────────────────────────────────────────────────────────
static JPEGDEC    _jpeg;
// Being decoded; only touched by the network task.
static uint16_t  *_decBuf  = nullptr;
static int        _decW, _decH;

// Collect each MCU block into a flat PSRAM pixel buffer (stride = _decW).
// Drawing happens once after decode — avoids all per-block stride/timing issues.
static int _jpegCb(JPEGDRAW *d) {
  if (!_decBuf) return 0;
  int cols = min((int)d->iWidth, _decW - (int)d->x);
  if (cols <= 0) return 1;
  for (int row = 0; row < (int)d->iHeight; row++) {
    if ((int)(d->y + row) >= _decH) break;
    memcpy(&_decBuf[(d->y + row) * _decW + d->x],
           d->pPixels + row * d->iWidth,
           cols * sizeof(uint16_t));
  }
  return 1;
}

// The screen asks for an image by URL; the network task downloads and decodes it and then
// swaps it in here (guarded by _imgLock). The last one is kept, so it redraws instantly.
static uint16_t *_imgBuf = nullptr;
static int       _imgBufW, _imgBufH;
static char      _imgUrl[320]  = {};         // what _imgBuf shows
static char      _imgWant[320] = {};         // what the screen wants
static unsigned long _imgRetryAt = 0;        // after a failure; 0 = right away
static volatile uint32_t imageVersion = 0;   // changes when a new image is ready

#define IMAGE_MAX_W SCREEN_W
#define IMAGE_MAX_H 280

// Draw the image centred in box (x,y,maxW,maxH). If it isn't loaded yet, request it and
// return false; imageVersion changes once it is there.
static bool _drawImage(const char *url, int x, int y, int maxW, int maxH) {
  if (!url || !url[0]) return false;
  xSemaphoreTake(_imgLock, portMAX_DELAY);
  bool ready = _imgBuf && strcmp(url, _imgUrl) == 0;
  if (ready) {
    int w = min(_imgBufW, maxW), h = min(_imgBufH, maxH);
    int dstX = x + (maxW - w) / 2;
    for (int row = 0; row < h; row++)
      for (int col = 0; col < w; col++)
        _gfx->writePixel(dstX + col, y + row, _imgBuf[row * _imgBufW + col]);
  }
  if (strcmp(url, _imgWant) != 0) {
    strlcpy(_imgWant, url, sizeof(_imgWant));
    _imgRetryAt = 0;
  }
  xSemaphoreGive(_imgLock);
  return ready;
}

// ── Called from the network task ──
static bool _decodeImage(const char *url, int maxW, int maxH);

inline bool imageLoadPending() {
  xSemaphoreTake(_imgLock, portMAX_DELAY);
  bool p = _imgWant[0] && strcmp(_imgWant, _imgUrl) != 0 &&
           (_imgRetryAt == 0 || (long)(millis() - _imgRetryAt) >= 0);
  xSemaphoreGive(_imgLock);
  return p;
}

inline void imageLoad() {
  static char url[sizeof(_imgWant)];
  xSemaphoreTake(_imgLock, portMAX_DELAY);
  strcpy(url, _imgWant);
  xSemaphoreGive(_imgLock);

  bool ok = _decodeImage(url, IMAGE_MAX_W, IMAGE_MAX_H);

  xSemaphoreTake(_imgLock, portMAX_DELAY);
  if (ok) {
    free(_imgBuf);
    _imgBuf  = _decBuf;
    _imgBufW = _decW;
    _imgBufH = _decH;
    _decBuf  = nullptr;
    strcpy(_imgUrl, url);
    imageVersion = imageVersion + 1;
  } else if (strcmp(url, _imgWant) == 0) {
    _imgRetryAt = millis() + 30000UL;
  }
  xSemaphoreGive(_imgLock);
}

// Download and decode into _decBuf. Uses ps_malloc — requires PSRAM.
static bool _decodeImage(const char *url, int maxW, int maxH) {
  // Use WiFiClientSecure for HTTPS image URLs (Spotify CDN), plain for HTTP
  bool isHttps = strncmp(url, "https://", 8) == 0;
  WiFiClientSecure secureClient;
  if (isHttps) secureClient.setInsecure();

  HTTPClient http;
  if (isHttps) http.begin(secureClient, url);
  else         http.begin(url);
  http.setTimeout(5000);
  http.setFollowRedirects(HTTPC_STRICT_FOLLOW_REDIRECTS);
  http.addHeader("User-Agent", "FlightRadar/1.0 ESP32");
  int code = http.GET();
  if (code != 200) {
    Serial.printf("[img] HTTP %d for %s\n", code, url);
    http.end();
    return false;
  }

  int len = http.getSize();
  if (len <= 0 || len > 300000) { http.end(); return false; }

  uint8_t *buf = (uint8_t*)ps_malloc(len);
  if (!buf) { Serial.println("[img] ps_malloc failed"); http.end(); return false; }

  WiFiClient *stream = http.getStreamPtr();
  int got = 0;
  unsigned long t0 = millis();
  while (got < len && millis() - t0 < 8000) {
    int av = stream->available();
    if (av > 0) got += stream->readBytes(buf + got, min(av, len - got));
    else delay(1);
  }
  http.end();

  if (got < len) { free(buf); return false; }

  if (!_jpeg.openRAM(buf, got, _jpegCb)) { free(buf); return false; }

  int iw = _jpeg.getWidth();
  int ih = _jpeg.getHeight();

  // Pick smallest power-of-2 scale that fits within the box
  // JPEG_SCALE_EIGHTH has a known chroma reconstruction bug in JPEGDEC that
  // produces 2 green pixels per row. Cap at QUARTER — 8MB PSRAM handles it.
  int flags = 0;
  if (iw > maxW * 2 || ih > maxH * 2) flags = JPEG_SCALE_QUARTER;
  else if (iw > maxW || ih > maxH)     flags = JPEG_SCALE_HALF;

  int scale = (flags == JPEG_SCALE_QUARTER) ? 4 :
              (flags == JPEG_SCALE_HALF)    ? 2 : 1;

  _decW = min(iw / scale, maxW);
  _decH = min(ih / scale, maxH);
  _decBuf  = (uint16_t*)ps_malloc(_decW * _decH * sizeof(uint16_t));
  if (!_decBuf) {
    Serial.println("[img] ps_malloc imgBuf failed");
    _jpeg.close(); free(buf); return false;
  }
  memset(_decBuf, 0, _decW * _decH * sizeof(uint16_t));

  bool decoded = _jpeg.decode(0, 0, flags);
  _jpeg.close();
  free(buf);
  if (!decoded) { free(_decBuf); _decBuf = nullptr; return false; }

  // JPEGDEC produces fully-saturated green (R<4, G>48, B<4) artifacts in some
  // decoded pixels. Real image greens always contain red/blue. Replace with
  // the left neighbour so the lines disappear without affecting real colours.
  for (int i = 0; i < _decW * _decH; i++) {
    uint16_t p = _decBuf[i];
    if (((p >> 11) & 0x1F) < 4 && ((p >> 5) & 0x3F) > 48 && (p & 0x1F) < 4)
      _decBuf[i] = (i > 0) ? _decBuf[i - 1] : 0x0000;
  }

  return true;
}

// ── Helpers ──────────────────────────────────────────────────────────────────

static void truncate(char *dst, const char *src, int maxChars) {
  strncpy(dst, src, maxChars);
  dst[maxChars] = 0;
}

// Map C3 xx UTF-8 sequences (U+00C0–U+00FF) to nearest ASCII.
// Covers all Latin-1 accented letters: umlauts, acute, grave, cedilla, etc.
static const char _c3map[64] = {
  'A','A','A','A','A','A','A','C', // C0-C7  À Á Â Ã Ä Å Æ Ç
  'E','E','E','E','I','I','I','I', // C8-CF  È É Ê Ë Ì Í Î Ï
  'D','N','O','O','O','O','O','x', // D0-D7  Ð Ñ Ò Ó Ô Õ Ö ×
  'O','U','U','U','U','Y','P','s', // D8-DF  Ø Ù Ú Û Ü Ý Þ ß
  'a','a','a','a','a','a','a','c', // E0-E7  à á â ã ä å æ ç
  'e','e','e','e','i','i','i','i', // E8-EF  è é ê ë ì í î ï
  'd','n','o','o','o','o','o','.', // F0-F7  ð ñ ò ó ô õ ö ÷
  'o','u','u','u','u','y','p','y', // F8-FF  ø ù ú û ü ý þ ÿ
};

// Copy src → dst, transliterating UTF-8 accented chars to ASCII, max dstSize-1 chars.
static void deAccent(char *dst, const char *src, size_t dstSize) {
  size_t di = 0;
  for (size_t si = 0; src[si] && di < dstSize - 1; ) {
    uint8_t b = (uint8_t)src[si];
    if (b < 0x80) {
      dst[di++] = (char)b; si++;
    } else if (b == 0xC3 && src[si + 1]) {
      uint8_t b2 = (uint8_t)src[si + 1];
      if (b2 >= 0x80 && b2 <= 0xBF) dst[di++] = _c3map[b2 - 0x80];
      si += 2;
    } else {
      si++;
      while ((uint8_t)src[si] >= 0x80 && (uint8_t)src[si] < 0xC0) si++;
    }
  }
  dst[di] = 0;
}

static const char *_compass(float deg) {
  static const char *names[] = {"N","NNE","NE","ENE","E","ESE","SE","SSE",
                                "S","SSW","SW","WSW","W","WNW","NW","NNW"};
  return names[((int)roundf(deg / 22.5f) % 16 + 16) % 16];
}

// "HH:MM" local time, or "--:--" before the first NTP sync.
static void _clockStr(char *dst, size_t len) {
  struct tm ti;
  if (!getLocalTime(&ti, 0) || !strftime(dst, len, "%H:%M", &ti)) snprintf(dst, len, "--:--");
}

// Draw an "AMS ─────→ JFK" route row at (x,y) with total content width w
static void _drawRoute(int x, int y, const char *dep, const char *arr, int w) {
  if (!dep || !dep[0] || !arr || !arr[0]) return;

  int depW  = strlen(dep) * 12;  // textSize 2 → 12px per char
  int arrW  = strlen(arr) * 12;

  _gfx->setTextColor(C_ACCENT);
  _gfx->setTextSize(2);
  _gfx->setCursor(x, y);
  _gfx->print(dep);

  _gfx->setCursor(x + w - arrW, y);
  _gfx->print(arr);

  // Arrow line between the two codes
  int lx1 = x + depW + 5;
  int lx2 = x + w - arrW - 10;
  int ly  = y + 8;   // vertical midpoint of size-2 text

  if (lx2 > lx1 + 10) {
    _gfx->drawLine(lx1, ly, lx2, ly, C_DIM2);
    // Arrowhead (two short lines)
    _gfx->drawLine(lx2, ly, lx2 - 6, ly - 4, C_DIM3);
    _gfx->drawLine(lx2, ly, lx2 - 6, ly + 4, C_DIM3);
  }
}

// ── Mini radar (top-right of header) ─────────────────────────────────────────
#define RADAR_CX 280
#define RADAR_CY  34
#define RADAR_R   22

// Seconds for animations. Wraps hourly to keep float precision.
static float _animT() { return (millis() % 3600000UL) / 1000.0f; }

// Mix two RGB565 colours, f = 0..1
static uint16_t _mix(uint16_t a, uint16_t b, float f) {
  int r = (a >> 11) + (int)(((b >> 11) - (a >> 11)) * f);
  int g = ((a >> 5) & 63) + (int)((((b >> 5) & 63) - ((a >> 5) & 63)) * f);
  int l = (a & 31) + (int)(((b & 31) - (a & 31)) * f);
  return (uint16_t)(r << 11 | g << 5 | l);
}

// dataAt = millis() when the positions were received; planes keep moving from there.
static void _drawRadar(const Flight *f, int count, unsigned long dataAt) {
  const int cx = RADAR_CX, cy = RADAR_CY, r = RADAR_R;
  const uint16_t bg = 0x0841;
  _gfx->fillCircle(cx, cy, r, bg);

  // Rotating sweep with a fading tail, one turn every 4 s
  float head = _animT() * (float)M_PI / 2.0f;
  for (int i = 23; i >= 0; i--) {
    float a = head - i * 0.035f;
    _gfx->drawLine(cx, cy, cx + (int)roundf(sinf(a) * (r - 1)), cy - (int)roundf(cosf(a) * (r - 1)),
                   _mix(C_ACCENT, bg, 0.45f + 0.55f * i / 23));
  }

  // Outline, range rings at 1/4, 1/2 and 3/4 of full scale, cross-hairs
  for (int q = 1; q <= 4; q++) _gfx->drawCircle(cx, cy, r * q / 4, C_BORDER);
  _gfx->drawLine(cx - r, cy, cx + r, cy, C_BORDER);
  _gfx->drawLine(cx, cy - r, cx, cy + r, C_BORDER);

  float hours = min(millis() - dataAt, 60000UL) / 3600000.0f;
  for (int i = 0; i < count; i++) {
    float b = f[i].bearing * M_PI / 180.0f, h = f[i].heading * M_PI / 180.0f;
    float east  = f[i].distance_km * sinf(b) + f[i].speed * hours * sinf(h);
    float north = f[i].distance_km * cosf(b) + f[i].speed * hours * cosf(h);
    float px = east / radarRangeKm * r, py = north / radarRangeKm * r;
    float len = sqrtf(px * px + py * py);
    if (len > r - 3) { px *= (r - 3) / len; py *= (r - 3) / len; }
    _gfx->fillCircle(cx + (int)roundf(px), cy - (int)roundf(py), i == 0 ? 3 : 2, i == 0 ? C_ACCENT : C_TEXT);
  }

  _gfx->fillCircle(cx, cy, 1, C_TEXT);   // observer
}

// ── Splash screen ─────────────────────────────────────────────────────────────
inline void showSplash() {
  _gfx->fillScreen(C_BG);

  _gfx->setTextColor(C_DIM3);
  _gfx->setTextSize(1);
  _gfx->setCursor(8, 14);
  _gfx->print("F L I G H T  R A D A R");

  _gfx->setTextColor(C_ACCENT);
  _gfx->setTextSize(3);
  _gfx->setCursor(46, 200);
  _gfx->print("loading...");

  _gfx->setTextColor(C_DIM2);
  _gfx->setTextSize(1);
  _gfx->setCursor(60, 240);
  _gfx->print("connecting to WiFi");

  _gfx->flush();
}

inline void showStatus(const char *msg) {
  _gfx->setTextColor(C_DIM2);
  _gfx->setTextSize(1);
  _gfx->fillRect(60, 240, 200, 10, C_BG);
  _gfx->setCursor(60, 240);
  _gfx->print(msg);
  _gfx->flush();
}

// Shown while a wireless update is being written.
inline void showUpdateProgress(int pct) {
  _gfx->fillScreen(C_BG);
  _gfx->setTextColor(C_ACCENT);
  _gfx->setTextSize(2);
  _gfx->setCursor(100, 200);
  _gfx->print("Updating");
  _gfx->fillRoundRect(40, 236, 240, 8, 3, C_BORDER);
  if (pct > 2) _gfx->fillRoundRect(40, 236, 240 * pct / 100, 8, 3, C_ACCENT);
  _gfx->setTextColor(C_DIM3);
  _gfx->setTextSize(1);
  _gfx->setCursor(88, 256);
  _gfx->print("do not turn off power");
  _gfx->flush();
}

// ── Primary card (tall, first flight) ────────────────────────────────────────
static void _drawPrimaryCard(const Flight &f) {
  int cx = CARD_X, cy = PRIMARY_Y, cw = CARD_W, ch = PRIMARY_H;
  int px = cx + CARD_PAD;
  int pw = cw - CARD_PAD * 2;  // 292

  _gfx->fillRoundRect(cx, cy, cw, ch, CARD_R, C_SURFACE);
  _gfx->drawRoundRect(cx, cy, cw, ch, CARD_R, C_BORDER);

  // ── Aircraft image (top of card) ─────────────────────────────────────────
  bool hasImage = false;
  if (f.image_url[0]) {
    _gfx->fillRect(cx + 1, cy + 1, cw - 2, IMAGE_H - 1, 0x0841);
    hasImage = _drawImage(f.image_url, cx + 1, cy + 1, cw - 2, IMAGE_H - 1);
    if (!hasImage) {
      // Draw aircraft type text as fallback inside placeholder
      _gfx->setTextColor(C_DIM2);
      _gfx->setTextSize(1);
      _gfx->setCursor(cx + cw/2 - 20, cy + IMAGE_H/2 - 4);
      _gfx->print(f.aircraft[0] ? f.aircraft : "no image");
    }
    // Separator line between image and content
    _gfx->drawLine(cx, cy + IMAGE_H, cx + cw, cy + IMAGE_H, C_BORDER);
  }

  int y = cy + (f.image_url[0] ? IMAGE_H + 8 : 10);

  // ── Callsign (SIZE 3, amber) + icao24 (SIZE 1, dim) + aircraft type right ─
  _gfx->setTextColor(C_ACCENT);
  _gfx->setTextSize(3);
  _gfx->setCursor(px, y);
  char cs[12]; truncate(cs, f.callsign, 7);
  _gfx->print(cs);

  // icao24 hex code in small dim text right after the callsign
  if (f.icao24[0]) {
    int csW = strlen(cs) * 18;  // size-3 char is 18px wide
    _gfx->setTextColor(C_DIM2);
    _gfx->setTextSize(1);
    _gfx->setCursor(px + csW + 5, y + 16);
    _gfx->print(f.icao24);
  }

  // Aircraft type right-aligned (only when no image; image area already shows it)
  if (f.aircraft[0] && !f.image_url[0]) {
    _gfx->setTextColor(C_DIM3);
    _gfx->setTextSize(1);
    char ac[16]; truncate(ac, f.aircraft, 15);
    int acW = strlen(ac) * 6;
    _gfx->setCursor(cx + cw - CARD_PAD - acW, y + 16);
    _gfx->print(ac);
  }
  y += 28;

  // ── Operator name (SIZE 1, tertiary) ─────────────────────────────────────
  if (f.operator_name[0]) {
    _gfx->setTextColor(C_DIM3);
    _gfx->setTextSize(1);
    char op[40]; deAccent(op, f.operator_name, sizeof(op));
    _gfx->setCursor(px, y);
    _gfx->print(op);
    y += 10;
  }
  y += 2;

  // ── Route: AMS ──→ JFK ───────────────────────────────────────────────────
  if (f.origin[0] || f.destination[0]) {
    _drawRoute(px, y, f.origin[0] ? f.origin : "?", f.destination[0] ? f.destination : "?", pw);
  } else {
    _gfx->setTextColor(C_DIM2);
    _gfx->setTextSize(1);
    _gfx->setCursor(px, y + 4);
    _gfx->print("Route unknown");
  }
  y += 20;

  // Airport names (dim, SIZE 1)
  if (f.origin_name[0] || f.dest_name[0]) {
    _gfx->setTextColor(C_DIM2);
    _gfx->setTextSize(1);
    int halfChars = (pw / 2 - 4) / 6;

    char dn[24]; deAccent(dn, f.origin_name[0] ? f.origin_name : f.origin, sizeof(dn));
    dn[halfChars] = 0;
    _gfx->setCursor(px, y);
    _gfx->print(dn);

    char an[24]; deAccent(an, f.dest_name[0] ? f.dest_name : f.destination, sizeof(an));
    an[halfChars] = 0;
    int anW = strlen(an) * 6;
    _gfx->setCursor(cx + cw - CARD_PAD - anW, y);
    _gfx->print(an);
    y += 12;
  }
  y += 2;

  // ── Stats: altitude · speed · distance ───────────────────────────────────
  _gfx->setTextColor(C_DIM2);
  _gfx->setTextSize(1);
  _gfx->setCursor(px, y);

  char stats[60];
  int altFt = (int)f.altitude;
  int spd   = (int)f.speed;

  if (f.distance_km > 0.1f) {
    snprintf(stats, sizeof(stats), "%d ft | %d km/h | %.1f km",
             altFt, spd, f.distance_km);
  } else {
    snprintf(stats, sizeof(stats), "%d ft | %d km/h", altFt, spd);
  }
  _gfx->print(stats);
  y += 12;

  // ── Where to look ─────────────────────────────────────────────────────────
  if (f.elevation >= 0) {
    _gfx->setTextColor(C_ACCENT);
    _gfx->setTextSize(1);
    _gfx->setCursor(px, y);
    const char *trend = f.vertical_rate > 1.5f ? " | climbing" : f.vertical_rate < -1.5f ? " | descending" : "";
    char look[48];
    snprintf(look, sizeof(look), "Look %s | %.0fdeg up%s", _compass(f.bearing), f.elevation, trend);
    _gfx->print(look);
  }
}

// ── Compact card (shorter, flights 2 & 3) ────────────────────────────────────
static void _drawCompactCard(const Flight &f, int cardY) {
  int cx = CARD_X, cw = CARD_W, ch = COMPACT_H;
  int px = cx + CARD_PAD;
  int pw = cw - CARD_PAD * 2;

  _gfx->fillRoundRect(cx, cardY, cw, ch, CARD_R, C_SURFACE);
  _gfx->drawRoundRect(cx, cardY, cw, ch, CARD_R, C_BORDER);

  int y = cardY + 10;

  // ── Row 1: callsign (SIZE 2) + route (SIZE 1) + distance right ───────────
  _gfx->setTextColor(C_ACCENT);
  _gfx->setTextSize(2);
  char cs[10]; truncate(cs, f.callsign, 6);
  _gfx->setCursor(px, y);
  _gfx->print(cs);

  int csW = strlen(cs) * 12;

  // Route "FRA → LHR" in SIZE 1 after callsign
  if (f.origin[0] || f.destination[0]) {
    _gfx->setTextColor(C_ACCENT);
    _gfx->setTextSize(1);
    char route[14];
    snprintf(route, sizeof(route), "%s > %s",
             f.origin[0] ? f.origin : "?", f.destination[0] ? f.destination : "?");
    _gfx->setCursor(px + csW + 6, y + 4);
    _gfx->print(route);
  }

  // Distance right-aligned
  if (f.distance_km > 0.1f) {
    char dist[12];
    snprintf(dist, sizeof(dist), "%.1fkm", f.distance_km);
    int dW = strlen(dist) * 6;
    _gfx->setTextColor(C_DIM2);
    _gfx->setTextSize(1);
    _gfx->setCursor(cx + cw - CARD_PAD - dW, y + 4);
    _gfx->print(dist);
  }
  y += 22;

  // ── Row 2: operator · aircraft (SIZE 1) + altitude right ─────────────────
  _gfx->setTextColor(C_DIM3);
  _gfx->setTextSize(1);

  char meta[48]; meta[0] = 0;
  char _op[32]; deAccent(_op, f.operator_name, sizeof(_op));
  if (f.operator_name[0] && f.aircraft[0]) {
    snprintf(meta, sizeof(meta), "%s | %s", _op, f.aircraft);
  } else if (f.operator_name[0]) {
    snprintf(meta, sizeof(meta), "%s", _op);
  } else if (f.aircraft[0]) {
    snprintf(meta, sizeof(meta), "%s", f.aircraft);
  }

  // Truncate meta to leave room for altitude on the right
  int altFt = (int)f.altitude;
  char altStr[12]; snprintf(altStr, sizeof(altStr), "FL%d", altFt / 100);
  int altW  = strlen(altStr) * 6;
  int metaMaxChars = (pw - altW - 6) / 6;
  if ((int)strlen(meta) > metaMaxChars) meta[metaMaxChars] = 0;

  _gfx->setCursor(px, y);
  _gfx->print(meta);

  _gfx->setTextColor(C_DIM2);
  _gfx->setCursor(cx + cw - CARD_PAD - altW, y);
  _gfx->print(altStr);
}

// ── Full render ───────────────────────────────────────────────────────────────
inline void renderFlights(const Flight *flights, int count, bool feedOk, unsigned long dataAt) {
  _gfx->fillScreen(C_BG);

  // ── Header ───────────────────────────────────────────────────────────────
  // Wordmark
  _gfx->setTextColor(C_DIM3);
  _gfx->setTextSize(1);
  _gfx->setCursor(8, 10);
  _gfx->print("F L I G H T  R A D A R");

  // Status line
  char statusLine[40], clock[8];
  _clockStr(clock, sizeof(clock));
  snprintf(statusLine, sizeof(statusLine), "%d overhead | %s", count, clock);
  _gfx->setTextColor(C_DIM2);
  _gfx->setCursor(8, 24);
  _gfx->print(statusLine);

  // Mini radar (top-right)
  _drawRadar(flights, count, dataAt);

  // Header separator
  _gfx->drawLine(0, HEADER_H - 1, SCREEN_W, HEADER_H - 1, C_BORDER);

  // ── Cards ─────────────────────────────────────────────────────────────────
  if (count == 0) {
    const char *msg = feedOk ? "No flights overhead" : "Flight data offline";
    _gfx->setTextColor(C_DIM3);
    _gfx->setTextSize(2);
    _gfx->setCursor((SCREEN_W - (int)strlen(msg) * 12) / 2, 220);
    _gfx->print(msg);
  }
  if (count >= 1) _drawPrimaryCard(flights[0]);
  if (count >= 2) _drawCompactCard(flights[1], COMPACT1_Y);
  if (count >= 3) _drawCompactCard(flights[2], COMPACT2_Y);
  _gfx->flush();
}

// One animation frame: only the radar moves.
inline void animateFlights(const Flight *flights, int count, unsigned long dataAt) {
  _drawRadar(flights, count, dataAt);
  _gfx->flush();
}

// ═══════════════════════════════════════════════════════════════════════════
// ── Weather screen (shown when no flights are overhead) ────────────────────
// ═══════════════════════════════════════════════════════════════════════════

// Cloud shape helper: three bumps + rounded base, centred at (cx,cy)
static void _wCloud(int cx, int cy, int w, int h, uint16_t col) {
  int r = h / 2;
  _gfx->fillCircle(cx - w / 4,  cy - r / 2, r * 2 / 3, col);
  _gfx->fillCircle(cx,           cy - r,     r,          col);
  _gfx->fillCircle(cx + w / 4,  cy - r / 2, r * 3 / 4,  col);
  _gfx->fillRoundRect(cx - w / 2, cy - r / 2, w, r + 4, 4, col);
}

// Moon phase: scanline terminator algorithm.
// phase 0=new 0.25=first quarter 0.5=full 0.75=last quarter
static void _drawMoon(int cx, int cy, int r, float phase) {
  uint16_t moonCol = 0xDEFB;   // warm off-white

  _gfx->fillCircle(cx, cy, r, C_BORDER);
  _gfx->drawCircle(cx, cy, r, C_DIM2);

  float phi = phase * 2.0f * M_PI;
  // Waxing (0–0.5): draw right of terminator. Waning (0.5–1): draw left.
  float txScale  = (phase <= 0.5f) ?  cosf(phi) : -cosf(phi);
  bool  litRight = (phase <= 0.5f);

  for (int dy = -r; dy <= r; dy++) {
    float hw_f = sqrtf((float)(r * r - dy * dy));
    int hw = (int)hw_f;
    if (hw == 0) continue;
    int tx = cx + (int)(txScale * hw_f);
    if (litRight) {
      int x0 = max(tx, cx - hw);
      if (cx + hw > x0) _gfx->drawFastHLine(x0, cy + dy, cx + hw - x0, moonCol);
    } else {
      int x1 = min(tx, cx + hw);
      if (x1 > cx - hw) _gfx->drawFastHLine(cx - hw, cy + dy, x1 - (cx - hw), moonCol);
    }
  }
}

// Sun: filled amber circle + 8 thick rays that slowly turn and breathe
static void _wSun(int cx, int cy, int r, float t) {
  int disk = r * 4 / 9;
  _gfx->fillCircle(cx, cy, disk, C_ACCENT);
  for (int i = 0; i < 8; i++) {
    float a   = i * M_PI / 4.0f + t * 0.25f;
    float len = r * (0.92f + 0.08f * sinf(t * 2.0f + (i % 2) * M_PI));
    float ca = cosf(a), sa = sinf(a);
    for (int k = -1; k <= 1; k++) {   // offset sideways for thickness at any angle
      float ox = -sa * k, oy = ca * k;
      _gfx->drawLine(cx + (int)roundf(ca * (disk + 5) + ox), cy + (int)roundf(sa * (disk + 5) + oy),
                     cx + (int)roundf(ca * len + ox),        cy + (int)roundf(sa * len + oy), C_ACCENT);
    }
  }
}

// Single snowflake asterisk: 3 crossing lines
static void _wFlake(int cx, int cy, int r, uint16_t col) {
  for (int i = 0; i < 3; i++) {
    float a = i * M_PI / 3.0f;
    int dx = (int)(cosf(a) * r), dy = (int)(sinf(a) * r);
    _gfx->drawLine(cx - dx, cy - dy, cx + dx, cy + dy, col);
    _gfx->drawLine(cx - dx + 1, cy - dy, cx + dx + 1, cy + dy, col);
  }
}

// Lightning bolt (two filled triangles forming a Z shape)
static void _wLightning(int cx, int cy, int w, int h) {
  _gfx->fillTriangle(cx - w / 2, cy - h / 2,
                     cx + w / 4, cy,
                     cx - w / 4, cy,          C_ACCENT);
  _gfx->fillTriangle(cx - w / 4, cy,
                     cx + w / 2, cy,
                     cx + w / 2 - 4, cy + h / 2, C_ACCENT);
}

// Area that is redrawn on every animation frame, between the title and the temperature
#define SCENE_Y   80
#define SCENE_H  178
#define SCENE_CX 160
#define SCENE_CY 170

// Repeatable pseudo-random number 0..1 for particle i
static float _rnd(int i, int salt) {
  uint32_t h = (uint32_t)i * 374761393u + (uint32_t)salt * 668265263u;
  h = (h ^ (h >> 13)) * 1274126177u;
  return ((h ^ (h >> 16)) & 0xFFFF) / 65536.0f;
}

static float _frac(float v) { return v - floorf(v); }

// Evenly spread 0..1 without looking regular (golden ratio), so particles don't clump.
static float _spread(int i) { return _frac((i + 0.5f) * 0.618034f); }

// Drops fall from inside the cloud to the bottom of the scene.
static void _wRain(float t, int count, int len, float speed, uint16_t col) {
  const int top = SCENE_CY - 5, bottom = SCENE_Y + SCENE_H - 2;
  for (int i = 0; i < count; i++) {
    float p = _frac(t * speed * (0.8f + 0.4f * _rnd(i, 1)) + _rnd(i, 2));
    int y = top + (int)(p * (bottom - len - top));
    int x = SCENE_CX - 50 + (int)(_spread(i) * 108) - (int)(p * 22);
    _gfx->drawLine(x, y, x - len / 3, y + len, col);
    _gfx->drawLine(x + 1, y, x + 1 - len / 3, y + len, col);
  }
}

static void _wSnow(float t) {
  const int top = SCENE_CY - 5, bottom = SCENE_Y + SCENE_H - 8;
  for (int i = 0; i < 12; i++) {
    float p = _frac(t * 0.16f * (0.7f + 0.6f * _rnd(i, 1)) + _rnd(i, 2));
    int y = top + (int)(p * (bottom - top));
    int x = SCENE_CX - 54 + (int)(_spread(i) * 108) + (int)(6 * sinf(t * 1.5f + i));
    _wFlake(x, y, 3 + i % 3 * 2, C_SNOW);
  }
}

static void _wStars(float t) {
  for (int i = 0; i < 26; i++) {
    int x = 14 + (int)(_rnd(i, 4) * 292), y = SCENE_Y + 6 + (int)(_rnd(i, 5) * (SCENE_H - 12));
    float b = 0.5f + 0.5f * sinf(t * (0.8f + _rnd(i, 6) * 1.6f) + i);
    _gfx->fillCircle(x, y, i % 5 == 0 ? 1 : 0, _mix(C_BORDER, C_TEXT, b));
  }
}

// One frame of the animated weather picture. Clears its own area first.
static void _drawWeatherScene(const Weather &w, float t) {
  const int cx = SCENE_CX, cy = SCENE_CY, r = 65;
  const int drift = (int)roundf(7 * sinf(t * 0.5f));
  _gfx->fillRect(0, SCENE_Y, SCREEN_W, SCENE_H, C_BG);

  switch (w.icon) {
    case WEATHER_CLEAR:
      if (w.is_night) { _wStars(t); _drawMoon(cx, cy, 46, w.moon_phase); }
      else            _wSun(cx, cy, r + 8, t);
      break;

    case WEATHER_PARTLY:
      if (w.is_night) { _wStars(t); _drawMoon(cx + 24, cy - 22, 34, w.moon_phase); }
      else            _wSun(cx + 20, cy - 18, 52, t);
      _wCloud(cx - 14 + drift, cy + 24, 104, 46, C_CLOUD);
      break;

    case WEATHER_CLOUDY:
      _wCloud(cx + 34 - drift, cy - 14, 96, 44, C_FOG);
      _wCloud(cx - 10 + drift, cy + 18, 130, 60, C_CLOUD);
      break;

    case WEATHER_FOG:
      for (int i = 0; i < 6; i++) {
        int w2 = 150 - abs(i - 2) * 14;
        int x  = cx - w2 / 2 + (int)(14 * sinf(t * 0.6f + i * 1.1f));
        _gfx->fillRoundRect(x, cy - 44 + i * 16, w2, 8, 4, i % 2 ? C_FOG : C_DIM2);
      }
      break;

    case WEATHER_DRIZZLE:
      _wRain(t, 9, 7, 0.8f, C_RAIN);
      _wCloud(cx + drift, cy - 14, 130, 50, C_CLOUD);
      break;

    case WEATHER_RAIN:
      _wRain(t, 22, 15, 1.4f, C_RAIN);
      _wCloud(cx + drift, cy - 14, 130, 50, C_CLOUD);
      break;

    case WEATHER_SNOW:
      _wSnow(t);
      _wCloud(cx + drift, cy - 14, 130, 50, C_CLOUD);
      break;

    case WEATHER_STORM: {
      _wRain(t, 18, 15, 1.6f, C_RAIN);
      float p = fmodf(t, 4.0f);                       // a double flash every 4 s
      bool flash = p < 0.12f || (p > 0.22f && p < 0.5f);
      if (flash) _wLightning(cx + 6, cy + 42, 36, 66);
      _wCloud(cx + drift, cy - 14, 130, 50, flash ? C_CLOUD : C_DIM2);
      break;
    }

    default:
      _gfx->setTextColor(C_DIM2);
      _gfx->setTextSize(5);
      _gfx->setCursor(cx - 15, cy - 20);
      _gfx->print("?");
      break;
  }
}

static bool _isWet(WeatherIcon i) {
  return i == WEATHER_DRIZZLE || i == WEATHER_RAIN || i == WEATHER_SNOW || i == WEATHER_STORM;
}

// The one change worth knowing: when it starts, or when it stops. Empty if neither.
static void _rainHint(const Weather &w, char *dst, size_t len) {
  dst[0] = 0;
  bool wetNow = _isWet(w.icon);
  for (int i = 0; i < w.hour_count; i++) {
    const HourForecast &h = w.hours[i];
    bool wet = _isWet(h.icon) && h.rain_pct >= 50;
    if (!wetNow && wet) {
      snprintf(dst, len, "%s likely around %02d:00", h.icon == WEATHER_SNOW ? "Snow" : "Rain", h.hour);
      return;
    }
    if (wetNow && !_isWet(h.icon) && h.icon != WEATHER_UNKNOWN && h.rain_pct < 50) {
      snprintf(dst, len, "Dry from around %02d:00", h.hour);
      return;
    }
  }
  if (wetNow && w.hour_count) snprintf(dst, len, "Staying wet for the next hours");
}

// Small still version of the weather picture, about 28x24 px.
static void _drawMiniIcon(int cx, int cy, const HourForecast &h) {
  switch (h.icon) {
    case WEATHER_CLEAR:
      if (h.is_night) _drawMoon(cx, cy, 8, 0.12f); else _wSun(cx, cy, 13, 0);
      return;
    case WEATHER_PARTLY:
      if (h.is_night) _drawMoon(cx + 6, cy - 4, 6, 0.12f); else _gfx->fillCircle(cx + 6, cy - 4, 6, C_ACCENT);
      _wCloud(cx - 2, cy + 5, 24, 10, C_CLOUD);
      return;
    case WEATHER_CLOUDY: _wCloud(cx, cy + 3, 28, 12, C_CLOUD); return;
    case WEATHER_FOG:
      for (int i = 0; i < 4; i++) _gfx->fillRect(cx - 12 + (i % 2) * 3, cy - 7 + i * 5, 22, 2, C_FOG);
      return;
    case WEATHER_UNKNOWN:
      _gfx->setTextColor(C_DIM2); _gfx->setTextSize(2);
      _gfx->setCursor(cx - 5, cy - 7); _gfx->print("?");
      return;
    default: break;
  }
  _wCloud(cx, cy - 1, 26, 11, h.icon == WEATHER_STORM ? C_DIM2 : C_CLOUD);
  if (h.icon == WEATHER_STORM) { _wLightning(cx + 1, cy + 9, 8, 12); return; }
  for (int i = -1; i <= 1; i++) {
    int x = cx + i * 7;
    if (h.icon == WEATHER_SNOW) _gfx->fillCircle(x, cy + 9 + (i & 1) * 2, 1, C_SNOW);
    else {
      int len = h.icon == WEATHER_RAIN ? 6 : 3;
      _gfx->drawLine(x + 1, cy + 7, x - 1, cy + 7 + len, C_RAIN);
      _gfx->drawLine(x + 2, cy + 7, x,     cy + 7 + len, C_RAIN);
    }
  }
}

static void _printCentred(int cx, int y, int size, uint16_t col, const char *s) {
  _gfx->setTextColor(col);
  _gfx->setTextSize(size);
  _gfx->setCursor(cx - ((int)strlen(s) * 6 - 1) * size / 2, y);
  _gfx->print(s);
}

// Bottom of the weather screen: one line on what changes, then the next hours side by side.
static void _drawForecast(const Weather &w) {
  if (!w.hour_count) return;
  _gfx->drawLine(20, 364, SCREEN_W - 20, 364, C_BORDER);

  char buf[40];
  if (w.from_backend) strlcpy(buf, w.hint, sizeof(buf));
  else                _rainHint(w, buf, sizeof(buf));
  _printCentred(SCREEN_W / 2, 374, 1, buf[0] ? C_ACCENT : C_DIM3, buf[0] ? buf : "Next hours");

  int colW = (SCREEN_W - 8) / w.hour_count;
  for (int i = 0; i < w.hour_count; i++) {
    const HourForecast &h = w.hours[i];
    int cx = 4 + colW * i + colW / 2;
    snprintf(buf, sizeof(buf), "%02d", h.hour);
    _printCentred(cx, 392, 1, C_DIM3, buf);
    _drawMiniIcon(cx, 418, h);
    snprintf(buf, sizeof(buf), "%d", h.temp_c);
    _printCentred(cx, 440, 2, C_TEXT, buf);
    snprintf(buf, sizeof(buf), "%d%%", h.rain_pct);
    _printCentred(cx, 462, 1, h.rain_pct >= 30 ? C_RAIN : C_DIM2, buf);
  }
}

// Full weather screen, shown when no flights are overhead or when picked by swiping.
// feedOk=false means we don't know what is overhead, so don't claim the area is clear.
inline void renderWeather(const Weather &w, bool feedOk, int flightCount) {
  _gfx->fillScreen(C_BG);

  // ── Header (same as flight screen) ─────────────────────────────────────
  _gfx->setTextColor(C_DIM3);
  _gfx->setTextSize(1);
  _gfx->setCursor(8, 10);
  _gfx->print("F L I G H T  R A D A R");

  _gfx->setTextColor(C_DIM2);
  _gfx->setCursor(8, 24);
  char statusLine[40], clock[8];
  _clockStr(clock, sizeof(clock));
  if (!feedOk)              snprintf(statusLine, sizeof(statusLine), "flight data offline | %s", clock);
  else if (flightCount > 0) snprintf(statusLine, sizeof(statusLine), "%d overhead | %s", flightCount, clock);
  else                      snprintf(statusLine, sizeof(statusLine), "no flights | %s", clock);
  _gfx->print(statusLine);

  // Moon phase in top-right when it's night (mirrors radar position on flight screen)
  // By day the empty radar keeps sweeping instead.
  if (w.is_night) _drawMoon(RADAR_CX, RADAR_CY, 20, w.moon_phase);
  else            _drawRadar(nullptr, 0, 0);

  _gfx->drawLine(0, HEADER_H - 1, SCREEN_W, HEADER_H - 1, C_BORDER);

  _gfx->setTextColor(C_DIM2);
  _gfx->setTextSize(1);
  _gfx->setCursor(115, 68);
  _gfx->print("CURRENT WEATHER");

  if (!w.valid) {
    _gfx->setTextColor(C_DIM2);
    _gfx->setTextSize(2);
    _gfx->setCursor(52, 220);
    _gfx->print("No weather data");
    _gfx->flush();
    return;
  }

  // ── Weather icon ────────────────────────────────────────────────────────
  _drawWeatherScene(w, _animT());

  // ── Temperature ─────────────────────────────────────────────────────────
  char tempBuf[8];
  int tempInt = (int)roundf(w.temp_c);
  snprintf(tempBuf, sizeof(tempBuf), "%d", tempInt);

  // Measure and centre
  int tempW = strlen(tempBuf) * 24 + 18;   // SIZE 4 = 24px/char, "C" in SIZE 3 = 18px
  int tempX = (SCREEN_W - tempW) / 2;

  _gfx->setTextColor(C_ACCENT);
  _gfx->setTextSize(4);
  _gfx->setCursor(tempX, 262);
  _gfx->print(tempBuf);

  _gfx->setTextColor(C_DIM3);
  _gfx->setTextSize(3);
  _gfx->setCursor(tempX + (int)strlen(tempBuf) * 24 + 2, 268);
  _gfx->print("C");

  // ── Condition string ────────────────────────────────────────────────────
  _gfx->setTextColor(C_TEXT);
  _gfx->setTextSize(2);
  int condW = strlen(w.condition) * 12;
  _gfx->setCursor((SCREEN_W - condW) / 2, 306);
  _gfx->print(w.condition);

  // ── Feels like ──────────────────────────────────────────────────────────
  char feelsBuf[24];
  snprintf(feelsBuf, sizeof(feelsBuf), "Feels like %dC", (int)roundf(w.feels_c));
  _gfx->setTextColor(C_DIM2);
  _gfx->setTextColor(C_TEXT);
  _gfx->setTextSize(1);
  int feelsW = strlen(feelsBuf) * 6;
  _gfx->setCursor((SCREEN_W - feelsW) / 2, 330);
  _gfx->print(feelsBuf);

  // ── Wind + Humidity ─────────────────────────────────────────────────────
  char statsBuf[36];
  snprintf(statsBuf, sizeof(statsBuf), "Wind %d km/h   Humidity %d%%",
           w.wind_kmh, w.humidity);
  int statsW = strlen(statsBuf) * 6;
  _gfx->setCursor((SCREEN_W - statsW) / 2, 344);
  _gfx->print(statsBuf);

  _drawForecast(w);

  _gfx->flush();
}

inline void animateWeather(const Weather &w) {
  if (!w.valid) return;
  _drawWeatherScene(w, _animT());
  if (!w.is_night) _drawRadar(nullptr, 0, 0);
  _gfx->flush();
}

// ═══════════════════════════════════════════════════════════════════════════
// ── Music screen ───────────────────────────────────────────────────────────
// ═══════════════════════════════════════════════════════════════════════════

// Layout (320x480):
//  y=  0– 59  header
//  y= 60–339  album art (280px tall, full width)
//  y=346–362  song title  (SIZE 2, centred)
//  y=368–376  artist      (SIZE 1, centred)
//  y=382–387  album name  (SIZE 1, dim, centred)
//  y=400–405  progress bar
//  y=409–417  time labels
//  y=430–474  previous / play-pause / next buttons

#define MUSIC_ART_Y   60
#define MUSIC_ART_H  280
#define MUSIC_BAR_Y  400
#define MUSIC_BAR_H    5
#define MUSIC_BAR_X   12
#define MUSIC_BAR_W  (SCREEN_W - 24)
#define MUSIC_BTN_TOP 420   // taps below this hit the buttons
#define MUSIC_BTN_Y  452

static void _musicDrawProgress(const SpotifyTrack &t) {
  _gfx->fillRoundRect(MUSIC_BAR_X, MUSIC_BAR_Y, MUSIC_BAR_W, MUSIC_BAR_H, 2, C_BORDER);
  if (t.duration_ms > 0) {
    int filled = (int)((float)t.progress_ms / t.duration_ms * MUSIC_BAR_W);
    if (filled > 0)
      _gfx->fillRoundRect(MUSIC_BAR_X, MUSIC_BAR_Y, filled, MUSIC_BAR_H, 2, C_ACCENT);
  }
  _gfx->fillRect(MUSIC_BAR_X, 409, MUSIC_BAR_W, 8, C_BG);
  _gfx->setTextColor(C_DIM3); _gfx->setTextSize(1);
  char tL[12], tT[12];
  snprintf(tL, sizeof(tL), "%u:%02u", (unsigned)(t.progress_ms/60000), (unsigned)((t.progress_ms/1000)%60));
  snprintf(tT, sizeof(tT), "%u:%02u", (unsigned)(t.duration_ms/60000), (unsigned)((t.duration_ms/1000)%60));
  _gfx->setCursor(MUSIC_BAR_X, 409); _gfx->print(tL);
  _gfx->setCursor(MUSIC_BAR_X + MUSIC_BAR_W - (int)strlen(tT)*6, 409); _gfx->print(tT);
}

// Long titles scroll; short ones are centred.
static bool _musicDrawTitle(const SpotifyTrack &t) {
  char title[sizeof(t.title)];
  deAccent(title, t.title, sizeof(title));
  int w = strlen(title) * 12;
  bool scrolls = w > SCREEN_W - 8;

  _gfx->fillRect(0, 346, SCREEN_W, 16, C_BG);
  _gfx->setTextColor(C_TEXT); _gfx->setTextSize(2);
  _gfx->setTextWrap(false);
  if (!scrolls) {
    _gfx->setCursor((SCREEN_W - w) / 2, 346);
    _gfx->print(title);
  } else {
    int period = w + 60;                              // 60 px gap between repeats
    int offset = (int)(millis() / 25 % period);       // 40 px/s
    for (int x = 8 - offset; x < SCREEN_W; x += period) {
      _gfx->setCursor(x, 346);
      _gfx->print(title);
    }
  }
  _gfx->setTextWrap(true);
  return scrolls;
}

// Five bouncing bars in the header; flat while paused.
static void _musicDrawBars(bool playing) {
  const int x0 = 268, base = 48, maxH = 30;
  float t = _animT();
  _gfx->fillRect(x0, base - maxH, 44, maxH + 1, C_BG);
  for (int i = 0; i < 5; i++) {
    float v = playing ? 0.5f + 0.3f * sinf(t * (5.1f + i * 1.3f) + i * 2) + 0.2f * sinf(t * (9.7f - i) + i) : 0.0f;
    int h = 3 + (int)(v * (maxH - 3));
    _gfx->fillRect(x0 + i * 9, base - h, 6, h, playing ? C_ACCENT : C_DIM2);
  }
}

static void _musicDrawButtons(bool playing) {
  const int y = MUSIC_BTN_Y, l = SCREEN_W / 6, c = SCREEN_W / 2, r = SCREEN_W * 5 / 6;
  // Previous
  _gfx->fillTriangle(l + 9, y - 10, l + 9, y + 10, l - 7, y, C_TEXT);
  _gfx->fillRect(l - 11, y - 10, 3, 21, C_TEXT);
  // Next
  _gfx->fillTriangle(r - 9, y - 10, r - 9, y + 10, r + 7, y, C_TEXT);
  _gfx->fillRect(r + 9, y - 10, 3, 21, C_TEXT);
  // Play / pause
  _gfx->fillCircle(c, y, 22, C_ACCENT);
  if (playing) {
    _gfx->fillRect(c - 8, y - 9, 5, 19, C_BG);
    _gfx->fillRect(c + 4, y - 9, 5, 19, C_BG);
  } else {
    _gfx->fillTriangle(c - 6, y - 10, c - 6, y + 10, c + 11, y, C_BG);
  }
}

inline void renderMusic(const SpotifyTrack &t) {
  _gfx->fillScreen(C_BG);

  if (!t.valid) {   // only reachable by swiping here
    _gfx->setTextColor(C_DIM3); _gfx->setTextSize(1);
    _gfx->setCursor(8, 10); _gfx->print("F L I G H T  R A D A R");
    _gfx->drawLine(0, HEADER_H - 1, SCREEN_W, HEADER_H - 1, C_BORDER);
    _gfx->setTextSize(2);
    _gfx->setCursor(64, 220); _gfx->print("Nothing playing");
    _gfx->flush();
    return;
  }

  // ── Header ─────────────────────────────────────────────────────────────
  _gfx->setTextColor(C_DIM3); _gfx->setTextSize(1);
  _gfx->setCursor(8, 10); _gfx->print("F L I G H T  R A D A R");
  _gfx->setTextColor(t.is_playing ? C_ACCENT : C_DIM2);
  _gfx->setCursor(8, 24); _gfx->print(t.is_playing ? "NOW PLAYING" : "PAUSED");
  _gfx->drawLine(0, HEADER_H - 1, SCREEN_W, HEADER_H - 1, C_BORDER);

  // ── Album art (full width, 280px tall) ─────────────────────────────────
  _gfx->fillRect(0, MUSIC_ART_Y, SCREEN_W, MUSIC_ART_H, 0x0841);
  _drawImage(t.art_url, 0, MUSIC_ART_Y, SCREEN_W, MUSIC_ART_H);

  _musicDrawTitle(t);

  // ── Artist (SIZE 1, centred) ────────────────────────────────────────────
  _gfx->setTextColor(C_DIM2); _gfx->setTextSize(1);
  char artist[50]; deAccent(artist, t.artist, sizeof(artist));
  int artistW = strlen(artist) * 6;
  _gfx->setCursor(max(0, (SCREEN_W - artistW) / 2), 368);
  _gfx->print(artist);

  // ── Album (SIZE 1, dim, centred) ───────────────────────────────────────
  _gfx->setTextColor(C_DIM3); _gfx->setTextSize(1);
  char album[50]; deAccent(album, t.album, sizeof(album));
  int albumW = strlen(album) * 6;
  _gfx->setCursor(max(0, (SCREEN_W - albumW) / 2), 382);
  _gfx->print(album);

  // ── Progress bar + times ────────────────────────────────────────────────
  _musicDrawBars(t.is_playing);
  _musicDrawProgress(t);
  _musicDrawButtons(t.is_playing);

  _gfx->flush();
}

// One animation frame: bars, scrolling title and progress. t.progress_ms must be current.
inline void animateMusic(const SpotifyTrack &t) {
  _musicDrawBars(t.is_playing);
  _musicDrawTitle(t);
  _musicDrawProgress(t);
  _gfx->flush();
}
