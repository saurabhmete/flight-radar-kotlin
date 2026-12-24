#pragma once

#include <ArduinoOTA.h>
#include <esp_ota_ops.h>
#include "config.h"
#include "display.h"
#include "net.h"

// Wireless updates, pushed with arduino/flash.sh. Only enabled when config.h sets OTA_PASSWORD.
// The firmware contains WiFi and Spotify credentials, so it must never be served by the
// backend, which is reachable from the internet.

#ifndef OTA_HOSTNAME
#define OTA_HOSTNAME "flight-display"
#endif

static const unsigned long OTA_CONFIRM_MS = 30000UL;

// Tells the Arduino core not to approve a new image at boot. otaLoop() approves it after it
// has run for a while; if it crashes or reboots before that, the bootloader restores the old one.
extern "C" bool verifyRollbackLater() { return true; }

inline void otaInit() {
#ifdef OTA_PASSWORD
  if (strlen(OTA_PASSWORD) < 8) {
    Serial.println("[ota] disabled: OTA_PASSWORD needs at least 8 characters");
    return;
  }
  ArduinoOTA.setHostname(OTA_HOSTNAME);
  ArduinoOTA.setPassword(OTA_PASSWORD);
  ArduinoOTA.onStart([]() { netPaused = true; backlightSet(255); showUpdateProgress(0); });
  ArduinoOTA.onProgress([](unsigned int done, unsigned int total) {
    static int last = -1;
    int pct = total ? (int)((uint64_t)done * 100 / total) : 0;
    if (pct / 5 != last / 5 || last < 0) { last = pct; showUpdateProgress(pct); }
  });
  ArduinoOTA.onError([](ota_error_t e) {
    Serial.printf("[ota] error %u\n", e);
    netPaused = false;
    displayInvalidated = true;   // the old firmware keeps running, so redraw its screen
  });
  ArduinoOTA.begin();
  Serial.printf("[ota] ready: %s.local\n", OTA_HOSTNAME);
#endif
}

inline void otaLoop() {
#ifdef OTA_PASSWORD
  ArduinoOTA.handle();
#endif
  static bool confirmed = false;
  if (!confirmed && millis() >= OTA_CONFIRM_MS) {
    confirmed = true;
    esp_ota_mark_app_valid_cancel_rollback();
  }
}
