#include "spotify_fetcher.h"
#include "config.h"
#include "flight_fetcher.h"

#include <WiFiClientSecure.h>
#include <HTTPClient.h>
#include <ArduinoJson.h>
#include <mbedtls/base64.h>

static char          _token[1024] = {};   // no documented length limit
static unsigned long _tokenExpiry = 0;

// ── Token management ─────────────────────────────────────────────────────────

bool spotifyRefreshToken() {
  // base64-encode "client_id:client_secret" for Basic auth
  char creds[256];
  snprintf(creds, sizeof(creds), "%s:%s", SPOTIFY_CLIENT_ID, SPOTIFY_CLIENT_SECRET);
  unsigned char b64[512];
  size_t b64len = 0;
  mbedtls_base64_encode(b64, sizeof(b64), &b64len,
                        (const unsigned char *)creds, strlen(creds));
  b64[b64len] = 0;

  WiFiClientSecure client;
  client.setInsecure();
  HTTPClient http;
  http.begin(client, "https://accounts.spotify.com/api/token");
  http.addHeader("Authorization", String("Basic ") + (char *)b64);
  http.addHeader("Content-Type", "application/x-www-form-urlencoded");

  String body = "grant_type=refresh_token&refresh_token=";
  body += SPOTIFY_REFRESH_TOKEN;

  int code = http.POST(body);
  if (code != 200) {
    Serial.printf("[spotify] token refresh HTTP %d\n", code);
    http.end();
    return false;
  }

  String payload = http.getString();
  http.end();

  JsonDocument doc;
  if (deserializeJson(doc, payload)) return false;

  const char *tok = doc["access_token"] | "";
  if (!tok[0]) return false;
  if (strlen(tok) >= sizeof(_token)) { Serial.println("[spotify] token too long"); return false; }

  strcpy(_token, tok);
  int expiresIn = doc["expires_in"] | 3600;
  _tokenExpiry  = millis() + (unsigned long)(expiresIn - 60) * 1000UL;

  Serial.println("[spotify] token OK");
  return true;
}

static bool _ensureToken() {
  if (_token[0] && millis() < _tokenExpiry) return true;

  // A refused login (e.g. a revoked refresh token) won't fix itself within seconds, and each
  // attempt blocks the display, so don't retry on every poll.
  static unsigned long failedAt = 0;
  if (failedAt != 0 && millis() - failedAt < 60000UL) return false;
  bool ok = spotifyRefreshToken();
  failedAt = ok ? 0 : millis();
  return ok;
}

// ── Now-playing ──────────────────────────────────────────────────────────────

bool fetchNowPlaying(SpotifyTrack &out) {
  if (!_ensureToken()) return false;

  WiFiClientSecure client;
  client.setInsecure();
  HTTPClient http;
  http.begin(client, "https://api.spotify.com/v1/me/player/currently-playing");
  http.addHeader("Authorization", String("Bearer ") + _token);
  http.setTimeout(3000);

  int code = http.GET();

  if (code == 204) {          // nothing playing
    http.end();
    out.valid      = false;
    out.is_playing = false;
    return true;
  }
  if (code != 200) {
    Serial.printf("[spotify] now-playing HTTP %d\n", code);
    if (code == 401) _token[0] = 0;   // get a new token on the next poll
    http.end();
    return false;
  }

  String payload = http.getString();
  http.end();

  JsonDocument doc;
  if (deserializeJson(doc, payload)) return false;

  out.is_playing  = doc["is_playing"] | false;
  out.progress_ms = doc["progress_ms"] | 0;

  JsonObject item = doc["item"];
  if (!item) { out.valid = false; return true; }

  out.duration_ms = item["duration_ms"] | 0;

  strncpy(out.title, item["name"] | "", sizeof(out.title) - 1);
  out.title[sizeof(out.title) - 1] = 0;

  JsonArray artists = item["artists"].as<JsonArray>();
  if (artists.size() > 0) {
    strncpy(out.artist, artists[0]["name"] | "", sizeof(out.artist) - 1);
    out.artist[sizeof(out.artist) - 1] = 0;
  }

  strncpy(out.album, item["album"]["name"] | "", sizeof(out.album) - 1);
  out.album[sizeof(out.album) - 1] = 0;

  // Spotify returns images largest-first [640, 300, 64].
  // Use the medium one, resized by the backend to exactly the art box height: decoding
  // 300 px directly would only fit at half scale (150 px).
  JsonArray images = item["album"]["images"].as<JsonArray>();
  out.art_url[0] = 0;
  if (images.size() > 0) {
    int idx = (images.size() >= 2) ? 1 : 0;   // prefer 300x300, fall back to 640
    buildProxiedImageUrl(out.art_url, sizeof(out.art_url), images[idx]["url"] | "", 280, 280);
  }

  out.valid = true;
  Serial.printf("[spotify] %s - %s  %lu/%lus  %s\n",
                out.artist, out.title,
                out.progress_ms / 1000, out.duration_ms / 1000,
                out.is_playing ? "playing" : "paused");
  return true;
}

// ── Playback controls ─────────────────────────────────────────────────────────

// Needs Spotify Premium; without it Spotify answers 403.
static bool _cmd(bool usePost, const char *path) {
  if (!_ensureToken()) return false;
  WiFiClientSecure client;
  client.setInsecure();
  HTTPClient http;
  http.begin(client, String("https://api.spotify.com/v1/me/player/") + path);
  http.setTimeout(4000);
  http.addHeader("Authorization", String("Bearer ") + _token);
  http.addHeader("Content-Length", "0");
  int code = usePost ? http.POST("") : http.PUT("");
  Serial.printf("[spotify] %s %s -> %d\n", usePost ? "POST" : "PUT", path, code);
  http.end();
  return code >= 200 && code < 300;
}

bool spotifyPlay()  { return _cmd(false, "play");     }
bool spotifyPause() { return _cmd(false, "pause");    }
bool spotifyNext()  { return _cmd(true,  "next");     }
bool spotifyPrev()  { return _cmd(true,  "previous"); }
