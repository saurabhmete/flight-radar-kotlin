#pragma once

#include <Arduino.h>
#include <Wire.h>
#include "config.h"

// AXS15231B touch. Polled from its own task so that taps made while loop() is blocked on
// HTTP are not lost. INT and RST are deliberately unused: polling works without them, and
// the touch controller shares its chip with the display.

enum GestureType : uint8_t { GESTURE_TAP, GESTURE_SWIPE_LEFT, GESTURE_SWIPE_RIGHT };

struct Gesture {
  GestureType   type;
  int16_t       x, y;    // where the finger went down
  unsigned long at;      // millis()
};

static QueueHandle_t _gestures = nullptr;

// Returns 1 = finger down (x,y set), 0 = no finger, -1 = I2C error.
static int _touchRead(int16_t &x, int16_t &y) {
  // The controller only answers after this command; bytes 6-7 are the reply length (8).
  static const uint8_t cmd[11] = {0xb5, 0xab, 0xa5, 0x5a, 0, 0, 0, 8, 0, 0, 0};
  Wire.beginTransmission(TOUCH_ADDR);
  Wire.write(cmd, sizeof(cmd));
  if (Wire.endTransmission() != 0) return -1;
  if (Wire.requestFrom((uint8_t)TOUCH_ADDR, (uint8_t)8) != 8) return -1;

  uint8_t d[8];
  for (uint8_t &b : d) b = Wire.read();
  if (d[1] != 1) return 0;   // exactly one finger; anything else is idle, multi-touch or noise
  x = ((d[2] & 0x0F) << 8) | d[3];
  y = ((d[4] & 0x0F) << 8) | d[5];
  return (x < SCREEN_W && y < SCREEN_H) ? 1 : 0;
}

static void _touchTask(void *) {
  bool down = false;
  int misses = 0, errors = 0;
  int16_t x = 0, y = 0, x0 = 0, y0 = 0, x1 = 0, y1 = 0;
  unsigned long t0 = 0;

  for (;;) {
    int r = _touchRead(x, y);
    if (r < 0) {
      if (++errors == 10) Serial.println("[touch] controller not responding");
      vTaskDelay(pdMS_TO_TICKS(errors >= 10 ? 1000 : 20));
      continue;
    }
    errors = 0;

    if (r == 1) {
      if (!down) { down = true; x0 = x; y0 = y; t0 = millis(); }
      x1 = x; y1 = y;
      misses = 0;
    } else if (down && ++misses >= 2) {   // two empty reads in a row = finger lifted
      down = false;
      int dx = x1 - x0, dy = y1 - y0;
      Gesture g = {GESTURE_TAP, x0, y0, millis()};
      bool valid = false;
      if (abs(dx) >= 60 && abs(dx) > 2 * abs(dy)) {
        g.type = dx < 0 ? GESTURE_SWIPE_LEFT : GESTURE_SWIPE_RIGHT;
        valid = true;
      } else if (abs(dx) < 25 && abs(dy) < 25 && millis() - t0 < 1000) {
        valid = true;
      }
      if (valid) {
        Serial.printf("[touch] gesture %d at %d,%d\n", g.type, g.x, g.y);
        xQueueSend(_gestures, &g, 0);
      }
    }
    vTaskDelay(pdMS_TO_TICKS(20));
  }
}

inline void touchInit() {
  Wire.begin(TOUCH_SDA, TOUCH_SCL, TOUCH_I2C_HZ);
  _gestures = xQueueCreate(4, sizeof(Gesture));
  xTaskCreatePinnedToCore(_touchTask, "touch", 4096, nullptr, 1, nullptr, 0);
}

// Next gesture, if any. Ones that waited too long behind a slow request are dropped:
// acting on them late would hit whatever is on screen by then.
inline bool touchNext(Gesture &g) {
  while (_gestures && xQueueReceive(_gestures, &g, 0) == pdTRUE)
    if (millis() - g.at < 5000) return true;
  return false;
}
