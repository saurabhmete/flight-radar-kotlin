# Arduino – JC3248W535C Flight Display

ESP32-S3 3.5″ QSPI display that fetches nearby flights from the Kotlin backend and shows them as a live table.

## Hardware

| Spec | Value |
|------|-------|
| Module | JC3248W535C_I_Y (ESP32-S3-WROOM-1) |
| Display | 3.5″ IPS, 320 × 480, AXS15231B driver via QSPI |
| Touch | AXS15231B I²C (addr 0x3B) |
| Flash | 4 MB |
| PSRAM | 8 MB OPI |

### Pinout used

| Function | GPIO |
|----------|------|
| LCD CS | 45 |
| LCD CLK | 47 |
| LCD D0–D3 | 21, 48, 40, 39 |
| Backlight | 1 |
| Touch SDA | 4 |
| Touch SCL | 8 |
| Touch INT | 11 |
| Touch RST | 12 |

## Arduino IDE setup

1. **Add ESP32 board package**
   Preferences → Additional boards URL:
   ```
   https://raw.githubusercontent.com/espressif/arduino-esp32/gh-pages/package_esp32_index.json
   ```
   Boards Manager → install **esp32 by Espressif Systems** (≥ 3.x).

2. **Board settings** (Tools menu)
   | Setting | Value |
   |---------|-------|
   | Board | ESP32S3 Dev Module |
   | PSRAM | OPI PSRAM |
   | Flash Size | 4MB (16MB causes a crash loop) |
   | Partition Scheme | Minimal SPIFFS (1.9MB APP with OTA/128KB SPIFFS) |
   | USB CDC On Boot | Enabled |
   | Upload Speed | 921600 |

3. **Install libraries** (Library Manager)
   - `Arduino_GFX` by moononournation ≥ 1.5.0
   - `ArduinoJson` by Benoit Blanchon ≥ 7.x
   - `JPEGDEC` by Larry Bank

## Flashing

### Normal upload
1. Open `flight_radar_display/flight_radar_display.ino` in Arduino IDE.
2. Edit `config.h` — set `WIFI_SSID`, `WIFI_PASSWORD`, and `API_HOST` (your RPi IP or Tailscale hostname).
3. Connect the display via USB-C.
4. Click **Upload**.

### Stuck / blank screen — enter bootloader manually
1. Hold **BOOT** button.
2. Press and release **RESET**.
3. Release **BOOT**.
4. Upload from Arduino IDE or via esptool:
   ```bash
   pip install esptool
   esptool.py --chip esp32s3 erase_flash   # only if you want a clean slate
   ```

## Wireless updates

`flash.sh` builds with the right board settings and flashes. It uses the `arduino-cli` that ships with the Arduino IDE.

1. Set `OTA_PASSWORD` in `config.h` (8+ characters).
2. Flash **once over USB**, because the partition layout changes: `./flash.sh usb`
3. From then on:
   ```bash
   ./flash.sh ota                                   # on the home network
   ./flash.sh ota 192.168.x.x --via user@rpi        # from anywhere: Tailscale SSH to the Pi, which sends it on
   ```

The display listens on UDP 3232 and connects back to TCP 45454 on the sending machine, so allow that port if the Pi or Mac has a firewall. If `flight-display.local` doesn't resolve, use the IP address shown on the display at boot.

A new firmware has to run for 30 seconds before it is accepted. If it crashes or restarts earlier (including when it can't join the WiFi), the previous version comes back.

**Don't serve the firmware from the backend or commit it:** the binary contains the WiFi password and Spotify credentials, and the backend is public through Tailscale Funnel.

## Brightness

From sunset to sunrise the display dims to `NIGHT_BRIGHTNESS` (1-255). Between `SLEEP_FROM` and `SLEEP_UNTIL` it switches off and stops all network requests, unless music is playing. Any tap wakes it at full brightness for a minute. All three are optional settings in `config.h`; the defaults are 60, `00:00` and `07:00`.

## Touch

| Gesture | Where | Action |
|---|---|---|
| Swipe left / right | anywhere | Switch between flights, weather and music |
| Tap | a small flight card | Show that flight in the big card |
| Tap | album art or the centre button | Play / pause |
| Tap | left / right button | Previous / next track |
| Tap | header | Back to automatic |

Choices return to automatic after a minute; after pausing, the music screen closes after 8 seconds. Playback control needs Spotify Premium.

## Project structure

```
arduino/
└── flight_radar_display/
    ├── flight_radar_display.ino   # main sketch
    ├── config.h                   # WiFi, API, pin definitions
    ├── display.h                  # GFX init + rendering
    ├── net.h                     # background task for all network requests
    ├── touch.h                    # touch polling + gestures
    ├── ota.h                      # wireless updates + rollback
    ├── wifi_client.h              # WiFi connect helper
    ├── flight_fetcher.h           # Flight struct
    └── flight_fetcher.cpp         # HTTP + JSON parsing
```

## API used

```
GET /api/flights/nearby?limit=3
```
Returns `{ "status": "ok", "radar_range_km": 20, "flights": [ { callsign, altitude (m), velocity (m/s), ... } ] }`.
The sketch converts altitude → feet and velocity → km/h automatically.
